package io.github.vatsarishabh22.reviewlens.host.github

import com.sun.net.httpserver.HttpServer
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.Fork
import io.github.vatsarishabh22.reviewlens.core.TokenSource
import io.github.vatsarishabh22.reviewlens.host.http.ShellProxySelector
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.Collections
import kotlin.concurrent.thread

/** GitHubApi against a local server: refusals, pages, the wall-clock stop, and a write never sent twice. */
class GitHubApiTest {
    private val token = "tok-secret-1"
    private val bodies = Collections.synchronizedList(mutableListOf<String>())
    private val auth = Collections.synchronizedList(mutableListOf<String?>())
    private lateinit var server: HttpServer

    /** A server answering each call with the next of [answers] (status to body). */
    private fun serve(vararg answers: Pair<Int, String>): GitHubApi {
        val queue = ArrayDeque(answers.toList())
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                bodies += x.requestBody.readAllBytes().decodeToString(); auth += x.requestHeaders.getFirst("Authorization")
                val (status, body) = synchronized(queue) { queue.removeFirst() }
                x.sendResponseHeaders(status, body.length.toLong()); x.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
        return api("http://127.0.0.1:${server.address.port}")
    }

    // its own client: the IDE's needs a running IDE, which this plain test doesn't start
    private fun api(root: String) = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient())

    /** A server's own pool, shut down after the test so a handler left waiting never outlives it. */
    private var pool: java.util.concurrent.ExecutorService? = null

    @After
    fun stop() {
        if (::server.isInitialized) server.stop(0)
        pool?.shutdownNow()
    }

    /** A token source that reads as gh does ([read] given the time left): a renewal is whatever it reads, the refused token too. */
    private fun gh(read: (Int) -> String?) = object : TokenSource {
        override fun token(timeoutMs: Int) = read(timeoutMs)
        override fun renewed(refused: String, timeoutMs: Int) = read(timeoutMs)
    }

    private fun fails(call: () -> Unit): CliException = try { call(); throw AssertionError("no failure") } catch (e: CliException) { e }

    @Test
    fun `a GraphQL refusal sent with a 200 throws GitHub's reason, the token in no message`() {
        // a refused write answers null beside its error (measured 2026-11-30: resolve, delete and submit on a bogus id, alone or aliased)
        val api = serve(200 to """{"data":{"submitPullRequestReview":null},"errors":[{"type":"NOT_FOUND","message":"Could not resolve to a PullRequest with the number of 999."}]}""")
        val e = fails { api.graphql(graphqlBody("query{x}", emptyMap()), 5_000) }
        assertEquals("Could not resolve to a PullRequest with the number of 999.", e.message)
        assertFalse(e.timedOut)
        assertEquals("bearer $token", auth.single())
        assertFalse(token in e.message.orEmpty() + e.stdout + e.stderr)
    }

    /**
     * GitHub's documented answer when a call ran out of time on its side: a 200, an error with no `type`. The refusals are
     * api.github.com's own answers (2026-11-28): every error raised before running carries `locations`.
     */
    @Test
    fun `a GraphQL error GitHub raised before running is a refusal, one with no type or location may have reached GitHub`() {
        listOf(
            """{"errors":[{"path":["query","viewer","nope"],"extensions":{"code":"undefinedField","typeName":"User","fieldName":"nope"},"locations":[{"line":1,"column":9}],"message":"Field 'nope' doesn't exist on type 'User'"}]}""",
            """{"errors":[{"locations":[{"line":1,"column":8}],"message":"Expected NAME, actual: (none) (\"\") at [1, 8]"}]}""",
            """{"errors":[{"extensions":{"value":"x","problems":[{"path":[],"explanation":"Could not coerce value \"x\" to Int"}]},"locations":[{"line":1,"column":7}],"message":"Variable ${'$'}n of type Int! was provided invalid value"}]}""",
        ).forEach { body ->
            assertFalse(body, fails { serve(200 to body).graphql("{}", 5_000) }.timedOut)
            server.stop(0)
        }
        val untyped = """{"data":null,"errors":[{"message":"Something went wrong while executing your query. This may be the result of a timeout, or it could be a GitHub bug."}]}"""
        val e = fails { serve(200 to untyped).graphql("{}", 5_000) }
        assertTrue(e.timedOut)
        assertTrue(e.message!!.startsWith("Something went wrong"))
        server.stop(0)
        val mixed = """{"errors":[{"type":"NOT_FOUND","message":"a"},{"message":"b"}]}"""
        assertTrue("one untyped error is enough", fails { serve(200 to mixed).graphql("{}", 5_000) }.timedOut)
        server.stop(0)
        // measured on rl-thread-test#1 (2026-12-01): two Viewed ticks in one call, one on a path not in the PR
        val partly = """{"data":{"m0":{"pullRequest":{"id":"PR_kwDOVPuvWc8AAAABJW6xFw"}},"m1":null},"errors":[{"type":"UNPROCESSABLE","path":["m1"],"locations":[{"line":1,"column":116}],"message":"Filepath must be part of pull request"}]}"""
        assertTrue("an id came back beside the error: it ran", fails { serve(200 to partly).graphql("{}", 5_000) }.timedOut)
        server.stop(0)
        // measured the same day: a read of a missing PR answers an object of nulls, nothing came back, so a refusal
        val missing = """{"data":{"repository":{"pullRequest":null}},"errors":[{"type":"NOT_FOUND","path":["repository","pullRequest"],"locations":[{"line":1,"column":64}],"message":"Could not resolve to a PullRequest with the number of 999."}]}"""
        assertFalse("an object of nulls is no answer", fails { serve(200 to missing).graphql("{}", 5_000) }.timedOut)
    }

    @Test
    fun `a Viewed tick that comes back without the PR's id is refused, never confirmed`() {
        // composed: GitHub answered every refused tick measured so far with an error beside it; rule 7 holds without one
        val nulled = serve(200 to """{"data":{"m0":{"pullRequest":{"id":"PR_1"}},"m1":{"pullRequest":null}}}""")
        val e = fails { GitHubClient(nulled, GitHubRepo("acme", "shop")).setViewed("PR_1", mapOf("a.py" to true, "b.py" to true)) }
        assertEquals("GitHub didn't take the Viewed tick on b.py", e.message)
        assertFalse(e.timedOut)
        server.stop(0)
        GitHubClient(serve(200 to """{"data":{"m0":{"pullRequest":{"id":"PR_1"}}}}"""), GitHubRepo("acme", "shop")).setViewed("PR_1", mapOf("a.py" to true))
    }

    @Test
    fun `the Viewed read sent asks who it is read as, and names them or nobody`() {
        fun answer(viewer: String) = 200 to """{"data":{"viewer":$viewer,"repository":{"pullRequest":{"id":"PR_1","files":{"pageInfo":{"hasNextPage":false},"nodes":[]}}}}}"""
        val client = GitHubClient(serve(answer("""{"login":"me"}"""), answer("null")), GitHubRepo("acme", "shop"))
        val viewers = List(2) { client.viewedStates(1).viewer }
        assertEquals("asked, named", "true [me, null]", "${"viewer{login}" in bodies.first()} $viewers")
    }

    @Test
    fun `a read refused beside the viewer's login is a refusal, the login being no sign the read ran`() {
        // composed: the list and threads queries ask viewer{login}; an org's SAML refusal of the repository beside it
        val saml = """{"data":{"viewer":{"login":"me"},"repository":null},"errors":[{"type":"FORBIDDEN","path":["repository"],"locations":[{"line":1,"column":30}],"message":"Resource protected by organization SAML enforcement."}]}"""
        val e = fails { serve(200 to saml).graphql("{}", 5_000) }
        assertFalse(e.timedOut)
        assertEquals("Resource protected by organization SAML enforcement.", e.message)
    }

    @Test
    fun `the API roots on github_com, a data residency tenant and an Enterprise server`() {
        assertEquals("https://api.github.com" to "https://api.github.com/graphql", apiRoots("github.com"))
        assertEquals("https://api.acme.ghe.com" to "https://api.acme.ghe.com/graphql", apiRoots("acme.ghe.com"))
        assertEquals("https://git.acme.com/api/v3" to "https://git.acme.com/api/graphql", apiRoots("git.acme.com"))
    }

    @Test
    fun `a REST refusal throws GitHub's message`() {
        val api = serve(401 to """{"message":"Bad credentials","status":"401"}""")
        assertEquals("Bad credentials", fails { api.get("user", 5_000) }.message)
    }

    @Test
    fun `pages follow the cursor until GitHub says there are no more`() {
        fun page(more: Boolean, cursor: String?, path: String) =
            200 to """{"data":{"repository":{"pullRequest":{"files":{"pageInfo":{"hasNextPage":$more,"endCursor":${cursor?.let { "\"$it\"" } ?: "null"}},"nodes":[{"path":"$path"}]}}}}}"""
        val api = serve(page(true, "c1", "a"), page(false, "c2", "b"))
        val pages = api.pages("query", mapOf("number" to 1), "repository.pullRequest.files", 5_000)
        assertEquals(listOf("a", "b"), pages.map { it.at("repository.pullRequest.files")!!.getAsJsonArray("nodes")[0].asJsonObject["path"].asString })
        assertEquals(listOf(false, true), bodies.map { "\"endCursor\":\"c1\"" in it })
    }

    /** Spec rule 7: one limit for the whole read, as `gh --paginate` had, never one per page. */
    @Test
    fun `a read of several pages is stopped at one limit for all of them`() {
        var served = 0
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                x.requestBody.readAllBytes(); Thread.sleep(400)
                val page = """{"data":{"x":{"pageInfo":{"hasNextPage":${++served < 4},"endCursor":"c"}}}}""" // 4 pages of 0.4 s: each in time, all not
                x.sendResponseHeaders(200, page.length.toLong()); x.responseBody.use { it.write(page.toByteArray()) }
            }
            start()
        }
        val started = System.nanoTime()
        val e = fails { api("http://127.0.0.1:${server.address.port}").pages("query", emptyMap(), "x", 1_000) }
        val took = (System.nanoTime() - started) / 1_000_000
        assertTrue(e.timedOut)
        assertTrue("stopped near the one limit, took $took ms", took < 1_600)
        assertEquals("GitHub didn't answer in 1 s", e.message)
    }

    @Test
    fun `a call is stopped at its limit however slowly the answer trickles in`() {
        val socket = ServerSocket(0)
        thread(isDaemon = true) {
            socket.accept().use { c ->
                c.getInputStream().read(ByteArray(4096))
                val out = c.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n".toByteArray()); out.flush()
                repeat(100) { out.write(' '.code); out.flush(); Thread.sleep(100) } // a byte each 100 ms: no read ever waits long
            }
        }
        val started = System.nanoTime()
        val e = fails { api("http://127.0.0.1:${socket.localPort}").graphql("{}", 1_000) }
        val took = (System.nanoTime() - started) / 1_000_000
        socket.close()
        assertTrue(e.timedOut)
        assertEquals("GitHub didn't answer in 1 s", e.message)
        assertTrue("stopped near its limit, took $took ms", took < 3_000)
    }

    @Test
    fun `a server that can't be reached is no write, nothing happened on GitHub`() {
        val port = ServerSocket(0).use { it.localPort }
        val e = fails { api("http://127.0.0.1:$port").graphql("{}", 5_000) }
        assertEquals("Can't reach github.com", e.message)
        assertFalse(e.timedOut)
        assertTrue("never sent: trying later may work", e.unsent)
    }

    @Test
    fun `a server error, a gateway that gave up, or a 200 that can't be read, may have reached GitHub`() {
        listOf(500 to """{"message":"Server Error"}""", 502 to "<html>Bad gateway</html>", 504 to "", 200 to "not json", 200 to """{"data":null}""").forEach { (status, body) ->
            val e = fails { serve(status to body).graphql("{}", 5_000) }
            assertTrue("$status $body", e.timedOut)
            server.stop(0)
        }
        assertFalse("a 4xx is GitHub saying no", fails { serve(422 to """{"message":"Unprocessable Entity"}""").graphql("{}", 5_000) }.timedOut)
    }

    /**
     * A certificate the client doesn't trust, refused in the handshake before anything is sent. The JDK's own trust here,
     * as the IDE's test mode accepts any certificate (measured).
     */
    @Test
    fun `an untrusted certificate is a call never sent, said as such`() {
        val dir = java.nio.file.Files.createTempDirectory("rl-tls")
        val store = dir.resolve("self.p12").toString()
        val keytool = java.nio.file.Path.of(System.getProperty("java.home"), "bin", "keytool").toString()
        ProcessBuilder(keytool, "-genkeypair", "-alias", "s", "-keyalg", "RSA", "-dname", "CN=127.0.0.1", "-validity", "2", "-storetype", "PKCS12",
            "-keystore", store, "-storepass", "secret1", "-keypass", "secret1").inheritIO().start().waitFor()
        val keys = java.security.KeyStore.getInstance("PKCS12").apply { java.io.FileInputStream(store).use { load(it, "secret1".toCharArray()) } }
        val ssl = javax.net.ssl.SSLContext.getInstance("TLS").apply {
            init(javax.net.ssl.KeyManagerFactory.getInstance("SunX509").apply { init(keys, "secret1".toCharArray()) }.keyManagers, null, null)
        }
        val https = com.sun.net.httpserver.HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            httpsConfigurator = com.sun.net.httpserver.HttpsConfigurator(ssl)
            createContext("/") { x -> bodies += x.requestBody.readAllBytes().decodeToString(); x.sendResponseHeaders(200, 2); x.responseBody.use { it.write("{}".toByteArray()) } }
            start()
        }
        try {
            val root = "https://127.0.0.1:${https.address.port}"
            val jdkTrust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as java.security.KeyStore?) }
            val strict = java.net.http.HttpClient.newBuilder().sslContext(javax.net.ssl.SSLContext.getInstance("TLS").apply { init(null, jdkTrust.trustManagers, null) }).build()
            val e = fails { GitHubApi("github.com", token, root, "$root/graphql", strict).graphql("{}", 5_000) }
            assertEquals("Can't connect securely to github.com: the IDE doesn't trust its certificate", e.message)
            assertFalse(e.timedOut)
            assertEquals("nothing reached the server", emptyList<String>(), bodies.toList())
        } finally {
            https.stop(0)
        }
    }

    /** The case that made this the JDK client: a dropped keep-alive connection, where HttpURLConnection sent the write again (measured). */
    @Test
    fun `a write cut off after it was sent is sent once and can't be told`() {
        val socket = ServerSocket(0)
        val received = Collections.synchronizedList(mutableListOf<String>())
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val c = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    c.use {
                        val input = it.getInputStream().bufferedReader()
                        var served = 0
                        while (true) {
                            val headers = generateSequence { input.readLine() }.takeWhile { line -> line.isNotEmpty() }.toList() // every header, or the body read starts inside them
                            val length = headers.firstOrNull { line -> line.startsWith("Content-Length:", ignoreCase = true) }?.substringAfter(':')?.trim()?.toInt() ?: break
                            received += CharArray(length).also { buf -> input.read(buf) }.concatToString()
                            if (++served == 2) break // the second write on this connection: read, then dropped unanswered
                            it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 11\r\n\r\n{\"data\":{}}".toByteArray())
                        }
                    }
                }
            }
        }
        val api = api("http://127.0.0.1:${socket.localPort}")
        api.graphql("""{"n":1}""", 5_000)
        val e = fails { api.graphql("""{"n":2}""", 5_000) }
        Thread.sleep(300)
        socket.close()
        assertTrue(e.timedOut)
        assertEquals(listOf("""{"n":1}""", """{"n":2}"""), received.toList())
    }

    /** The IDE answers DIRECT on its default setting even with HTTPS_PROXY set (measured in the sandbox); gh used the variable. */
    @Test
    fun `the shell's HTTPS_PROXY stands in when the IDE names no proxy, NO_PROXY hosts skipped`() {
        val direct = object : java.net.ProxySelector() {
            override fun select(uri: java.net.URI) = listOf(java.net.Proxy.NO_PROXY)
            override fun connectFailed(uri: java.net.URI, sa: java.net.SocketAddress, e: java.io.IOException) = Unit
        }
        fun via(env: Map<String, String>, url: String = "https://api.github.com/graphql") =
            ShellProxySelector(direct, env::get).select(java.net.URI(url)).single().address()?.toString()
        assertEquals("proxy.corp/<unresolved>:3128", via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128")))
        assertEquals("proxy.corp/<unresolved>:3128", via(mapOf("https_proxy" to "proxy.corp:3128")))
        assertEquals("proxy.corp/<unresolved>:80", via(mapOf("HTTPS_PROXY" to "http://proxy.corp")))
        assertEquals(null, via(emptyMap()))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to "localhost, .github.com")))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "no_proxy" to "*")))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to "git.acme.com"), "https://git.acme.com/api/v3"))
        assertEquals("proxy.corp/<unresolved>:3128", via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to "hub.com")))
        // as Go reads them: an empty variable hides nothing, any case, a leading dot only below the domain
        assertEquals("proxy.corp/<unresolved>:3128", via(mapOf("HTTPS_PROXY" to "", "https_proxy" to "http://proxy.corp:3128")))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to " ", "no_proxy" to "github.com")))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to "API.GitHub.com")))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to "*.github.com")))
        assertEquals("proxy.corp/<unresolved>:3128", via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to ".github.com"), "https://github.com/api/v3"))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to "github.com"), "https://github.com/api/v3"))
        // the closed set: only an http:// proxy, only for an https call to a host that isn't loopback; a port in NO_PROXY ignored
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "socks5://127.0.0.1:1080")))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "https://proxy.corp")))
        assertEquals("proxy.corp/<unresolved>:3128", via(mapOf("HTTPS_PROXY" to "HTTP://proxy.corp:3128")))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128"), "http://api.github.com/graphql"))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128"), "https://localhost:8443/graphql"))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128"), "https://127.0.0.1:8443/graphql"))
        assertEquals(null, via(mapOf("HTTPS_PROXY" to "http://proxy.corp:3128", "NO_PROXY" to "api.github.com:443")))
        val ide = object : java.net.ProxySelector() {
            override fun select(uri: java.net.URI) = listOf(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress.createUnresolved("ide.proxy", 8080)))
            override fun connectFailed(uri: java.net.URI, sa: java.net.SocketAddress, e: java.io.IOException) = Unit
        }
        assertEquals("the IDE's own proxy wins", "ide.proxy/<unresolved>:8080",
            ShellProxySelector(ide, mapOf("HTTPS_PROXY" to "http://proxy.corp:3128")::get).select(java.net.URI("https://api.github.com")).single().address().toString())
    }

    /** A proxy's no is said as the proxy's, and never as "may have reached GitHub": the call never left it (measured: 407, 403). */
    @Test
    fun `a proxy that refuses the call is never sent, and says so`() {
        for ((answer, said) in listOf("407 Proxy Authentication Required" to "Your proxy asks for a password: set it in the IDE's proxy settings",
            "403 Forbidden" to "Your proxy refused the connection to github.example")) {
            java.net.ServerSocket(0, 5, java.net.InetAddress.getLoopbackAddress()).use { proxy ->
                kotlin.concurrent.thread { proxy.accept().use { c -> c.getInputStream().read(ByteArray(4096)); c.getOutputStream().write("HTTP/1.1 $answer\r\nContent-Length: 0\r\n\r\n".toByteArray()) } }
                val http = java.net.http.HttpClient.newBuilder().proxy(java.net.ProxySelector.of(java.net.InetSocketAddress("127.0.0.1", proxy.localPort))).build()
                val e = assertThrows(CliException::class.java) { GitHubApi("github.example", "t", http = http).get("repos/acme/shop", 5_000) }
                assertEquals(said, e.message)
                assertFalse(answer, e.timedOut)
                assertTrue(answer, e.unsent)
            }
        }
    }

    /** One call says whether origin is a fork and names its parent; null when it isn't one (measured shapes, 2026-11-30). */
    @Test
    fun `a fork names its parent, one it can't read is null, and a repository that isn't a fork has none`() {
        val api = serve(200 to """{"data":{"repository":{"isFork":true,"parent":{"nameWithOwner":"github-education-resources/GitHubGraduation-2022"}}}}""",
            200 to """{"data":{"repository":{"isFork":true,"parent":null}}}""", 200 to """{"data":{"repository":{"isFork":false,"parent":null}}}""")
        val client = GitHubClient(api, GitHubRepo("vatsarishabh22", "GitHubGraduation-2022"))
        assertEquals(Fork("vatsarishabh22/GitHubGraduation-2022", "github-education-resources/GitHubGraduation-2022"), client.fork())
        assertEquals(Fork("vatsarishabh22/GitHubGraduation-2022", null), client.fork())
        assertEquals(null, client.fork())
    }

    /** A source that can't renew (gh gone, a keychain that refused; a stuck one says so: ReviewHostTest) leaves a 401 a refusal: the call did nothing, never may-have-landed. */
    @Test
    fun `a 401 whose token source throws on renewal stays a refusal, sent once`() {
        serve(401 to """{"message":"Bad credentials"}""")
        val root = "http://127.0.0.1:${server.address.port}"
        val api = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient(),
            tokens = gh { _ -> throw CliException("Cannot run program \"gh\"") })
        val e = fails { api.graphql("{}", 5_000) }
        assertEquals("Bad credentials", e.message)
        assertFalse("nothing reached GitHub's side of the call", e.timedOut)
        assertTrue("still marked refused: the card", e.refused)
        assertEquals(1, auth.size)
    }

    /** gh's token found but GitHub couldn't say whose it is: the call fails with that, unmarked, so no card (spec/gitlab.md step 7). */
    @Test
    fun `a 401 whose renewal can't tell whose token it is fails with that, never read as signed out`() {
        serve(401 to """{"message":"Bad credentials"}""")
        val root = "http://127.0.0.1:${server.address.port}"
        val api = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient(),
            tokens = gh { _ -> throw io.github.vatsarishabh22.reviewlens.core.UncheckedAccount("Couldn't tell which account gh's token is: offline", askAgain = true) })
        val e = fails { api.graphql("{}", 5_000) }
        assertEquals("Couldn't tell which account gh's token is: offline", e.message)
        assertEquals("not refused, not may-have-landed: a write reads it as nothing posted", listOf(false, false), listOf(e.refused, e.timedOut))
        assertTrue("its pick is made again before the next call: the prompt may be answered by then", api.refused)
        assertTrue("a tick waits and says so, never that GitHub said no", e.unsent)
        assertEquals(1, auth.size)
    }

    /** A 401 whose renewal is another account's token: no replacement for this one, so the call stays refused and the review is lost, said by who the tool holds. */
    @Test
    fun `a 401 whose renewal is another account's token stays a refusal naming who the tool holds, so the card shows`() {
        serve(401 to """{"message":"Bad credentials"}""")
        val root = "http://127.0.0.1:${server.address.port}"
        val api = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient(),
            tokens = gh { _ -> throw io.github.vatsarishabh22.reviewlens.core.OtherAccount("glab", "bob", "alice") })
        val e = fails { api.graphql("{}", 5_000) }
        assertEquals("glab is signed in as bob, not alice: sign in as alice with glab auth login", e.message)
        assertEquals(listOf(true, 1), listOf(e.refused, auth.size))
    }

    /** A 401 late in the call's time: no time was left to ask whose gh's token is, so it is no replacement and the call stays refused. */
    @Test
    fun `a 401 whose renewal had no time left to check stays a refusal, so the card shows`() {
        serve(401 to """{"message":"Bad credentials"}""")
        val root = "http://127.0.0.1:${server.address.port}"
        val api = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient(),
            tokens = gh { _ -> throw io.github.vatsarishabh22.reviewlens.core.UncheckedAccount("Couldn't tell which account gh's token is: GitHub wasn't asked in time", timedOut = true) })
        val e = fails { api.graphql("{}", 5_000) }
        assertTrue("refused: the card", e.refused)
    }

    /** A token revoked mid-review: gh's token is read again once on a 401, and the call sent once more with it. */
    @Test
    fun `a 401 is sent once more with gh's token now, and said when the token didn't change`() {
        val bad = """{"message":"Bad credentials"}"""
        var now = "t2"
        serve(401 to bad, 200 to """{"data":{"x":1}}""", 401 to bad, 401 to bad)
        val root = "http://127.0.0.1:${server.address.port}"
        val api = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient(), tokens = gh { _ -> now })
        assertEquals(1, api.graphql(graphqlBody("query{x}", emptyMap()), 5_000).get("x").asInt)
        assertEquals(listOf("bearer $token", "bearer t2"), auth.toList())
        now = "t2" // gh still has the token GitHub refused: said once, never sent again
        assertEquals("Bad credentials", fails { api.graphql(graphqlBody("query{x}", emptyMap()), 5_000) }.message)
        assertEquals(3, auth.size)
    }

    /** spec/gitlab.md step 7: a sign-in lost mid-review: a 401 nothing replaced drops the review's pick, so the next call picks again. */
    @Test
    fun `a 401 no renewal replaced drops the cached pick, and one a renewal replaced keeps it`() {
        val bad = """{"message":"Bad credentials"}"""
        serve(401 to bad, 401 to bad, 200 to """{"data":{"x":1}}""")
        val root = "http://127.0.0.1:${server.address.port}"
        val git = io.github.vatsarishabh22.reviewlens.core.GitClient(java.nio.file.Files.createTempDirectory("review-lens-lost"))
        check(ProcessBuilder("git", "init", "-q").directory(git.root.toFile()).start().waitFor() == 0)
        fun picked(renewal: String?): Pair<Boolean, Boolean> {
            val api = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient(), tokens = gh { _ -> renewal })
            io.github.vatsarishabh22.reviewlens.host.ReviewHosts.picked[git.root] = io.github.vatsarishabh22.reviewlens.core.Pick(GitHubClient(api, GitHubRepo("acme", "shop")))
            val failed = runCatching { api.graphql("{}", 5_000) }.isFailure
            return failed to (io.github.vatsarishabh22.reviewlens.host.ReviewHosts.current(git) != null)
        }
        try {
            assertEquals("refused, nothing replaced it: the pick is dropped", true to false, picked(null))
            assertEquals("refused, then sent again with the renewed token: the pick stays", false to true, picked("t2"))
        } finally { io.github.vatsarishabh22.reviewlens.host.ReviewHosts.picked.remove(git.root) }
    }

    /** Two calls refused at once after a sign-in: the second finds the token already swapped by the first and still re-sends. */
    @Test
    fun `two calls refused at once both re-send with the new token`() {
        val retried = java.util.concurrent.CountDownLatch(1)
        val refusals = java.util.concurrent.atomic.AtomicInteger()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = java.util.concurrent.Executors.newCachedThreadPool().also { pool = it }
            createContext("/") { x ->
                x.requestBody.readAllBytes(); val bearer = x.requestHeaders.getFirst("Authorization"); auth += bearer
                // the second refusal waits until the first call's re-send arrived, so it finds the token swapped
                val (status, body) = if (bearer == "bearer $token") { if (refusals.incrementAndGet() == 2) retried.await(5, java.util.concurrent.TimeUnit.SECONDS); 401 to "{}" }
                    else { retried.countDown(); 200 to """{"data":{"x":1}}""" }
                x.sendResponseHeaders(status, body.length.toLong()); x.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
        val root = "http://127.0.0.1:${server.address.port}"
        val renewals = java.util.concurrent.atomic.AtomicInteger()
        val api = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient(), tokens = gh { _ -> renewals.incrementAndGet(); "t2" })
        val answers = Collections.synchronizedList(mutableListOf<Int>())
        listOf(thread { answers += api.graphql("{}", 5_000).get("x").asInt }, thread { answers += api.graphql("{}", 5_000).get("x").asInt }).forEach { it.join() }
        assertEquals(listOf(1, 1), answers)
        assertEquals(2, auth.count { it == "bearer t2" })
        assertEquals("the second refusal takes the token the first put in, never renewing again (a refresh token is spent once)", 1, renewals.get())
    }

    /** Spec rule 7: the re-read and the re-send wait within the call's one limit, never a new one. */
    @Test
    fun `a 401's token re-read gets only the call's time left, and one that outlasts it is said, never sent again`() {
        serve(401 to """{"message":"Bad credentials"}""", 200 to """{"data":{"x":1}}""")
        val root = "http://127.0.0.1:${server.address.port}"
        var given = 0
        val api = GitHubApi("github.com", token, rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient(), tokens = gh { left -> given = left; Thread.sleep(3_500); "t2" })
        val e = fails { api.graphql("{}", 3_000) }
        assertTrue("the re-read is told the time left, $given ms", given in 1..3_000)
        assertEquals("Bad credentials", e.message)
        assertFalse("nothing happened on GitHub", e.timedOut)
        assertEquals(1, auth.size)
    }
}
