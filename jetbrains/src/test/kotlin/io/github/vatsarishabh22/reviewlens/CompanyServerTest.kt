package io.github.vatsarishabh22.reviewlens

import com.sun.net.httpserver.HttpServer
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.host.UnsupportedWebsites
import io.github.vatsarishabh22.reviewlens.host.github.GitHubApi
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabApi
import io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind
import io.github.vatsarishabh22.reviewlens.host.http.SignedOutCall
import io.github.vatsarishabh22.reviewlens.host.signin.*
import io.github.vatsarishabh22.reviewlens.services.Listing
import io.github.vatsarishabh22.reviewlens.services.ReviewTargets
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.file.Files

/** A company's own server (spec/gitlab.md, Picking the host, step 4, and A company's server): what it runs, and the token pasted for it. */
class CompanyServerTest {
    private val dir = Files.createTempDirectory("rl-company").toRealPath().also { d -> check(ProcessBuilder("git", "init", "-q").directory(d.toFile()).start().waitFor() == 0) }
    private val git = GitClient(dir)
    private val file = dir.resolve("ide/servers.json")
    private val before = Triple(ReviewHosts.kinds, ReviewHosts.askServer, ReviewHosts.serverKinds)
    private val asked = mutableListOf<String>()
    private var answer: (String) -> ServerAnswer? = { null }
    private val servers = mutableListOf<HttpServer>()

    @Before fun fakes() {
        // neither tool knows any server here
        fun quiet(k: HostKind) = object : HostKind by k { override fun claims(server: String, on: Machine) = false; override fun held(server: String, on: Machine) = emptyList<HeldAccount>()
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) = Pick(null, signIn = server, remembered = remembered) }
        ReviewHosts.kinds = listOf(quiet(GitLabKind), quiet(GitHubKind))
        ReviewHosts.askServer = { s, path -> asked += "$s$path"; answer(path) }
        ReviewHosts.serverKinds = ServerKinds { file }
    }

    @After fun clean() {
        ReviewHosts.kinds = before.first; ReviewHosts.askServer = before.second; ReviewHosts.serverKinds = before.third
        ReviewHosts.picked.remove(git.root); servers.forEach { it.stop(0) }; dir.toFile().deleteRecursively()
    }

    private fun remote(name: String, url: String) = check(ProcessBuilder("git", "remote", "add", name, url).directory(dir.toFile()).start().waitFor() == 0)
    private fun says(status: Int, body: String, vararg headers: Pair<String, String>) = ServerAnswer(status, { h -> headers.firstOrNull { it.first == h }?.second }, body)
    private fun Pick.said() = runs?.let { "${it.kind} ${it.asks} ${it.other} ${it.why}" }

    private val gitlab = "/api/v4/version"; private val github = "/api/v3/meta"

    @Test
    fun `a server is told by what it answers signed out, as measured on real ones`() {
        val id = "X-GitHub-Request-Id" to "2363:1EF2E8"
        val answers = mapOf(
            "GitLab, signed out" to says(401, """{"message":"401 Unauthorized"}"""), "GitLab, open" to says(200, """{"version":"18.5.7","revision":"x"}"""),
            "api.github.com" to says(404, """{"message":"Not Found","status":"404"}""", id), "github.com" to says(404, "Not Found", id), "Enterprise" to says(200, """{"installed_version":"3.17.0"}""", id),
            "bitbucket.org" to says(404, """{"type":"error","error":{"message":"Resource not found"}}"""), "Gitea" to says(404, "Not found."), "a sign-in page" to says(200, "<html>Sign in</html>"), "a proxy" to says(401, "[]"))
        assertEquals(mapOf("GitLab, signed out" to listOf("GitLab"), "GitLab, open" to listOf("GitLab"), "api.github.com" to listOf("GitHub"), "github.com" to listOf("GitHub"), "Enterprise" to listOf("GitHub"),
            "bitbucket.org" to emptyList(), "Gitea" to emptyList(), "a sign-in page" to emptyList(), "a proxy" to emptyList()),
            answers.mapValues { (_, a) -> ReviewHosts.kinds.filter { it.sign!!.shows(a) }.map { it.name } })
    }

    @Test
    fun `the project's own server is asked once, for a list only, and kept for every project`() {
        remote("origin", "git@git.acme.test:acme/shop.git"); remote("zdeploy", "https://deploy.acme.test/shop.git")
        answer = { if (it == gitlab) says(401, """{"message":"401 Unauthorized"}""") else null }
        assertEquals("a review never asks", "null true false null []", "${ReviewHosts.now(git).said()} $asked")
        ReviewHosts.picked.clear()
        val list = ReviewHosts.forList(git)
        assertEquals("GitLab false false null git.acme.test MR [git.acme.test$gitlab]", "${list.said()} ${list.signIn} ${list.unit} $asked")
        assertEquals("acme/shop git.acme.test (GitLab)", ReviewHosts.place(git, list, null)?.let { "${it.repository} ${it.host}" })
        ReviewHosts.serverKinds = ServerKinds { file } // the IDE restarted
        assertEquals("GitLab 1", "${ReviewHosts.forList(git).runs?.kind} ${asked.size}")
        assertEquals("a public server has nothing to say", null, GitClient(dir).let { remote("hub", "git@github.com:a/b.git"); WebsiteChoice(it).choose("hub"); ReviewHosts.forList(it).runs })
    }

    @Test
    fun `a server that can't be reached or shows no one kind is asked of you, and asked again next time`() {
        remote("origin", "https://git.acme.test/acme/shop.git")
        answer = { throw CliException("Can't reach git.acme.test", unsent = true) }
        assertEquals("not a second call to one that doesn't answer", "null true false Can't reach git.acme.test 1", "${ReviewHosts.forList(git).said()} ${asked.size}")
        answer = { says(200, "<html>") }
        assertEquals("null true false null 3 false", "${ReviewHosts.forList(git).said()} ${asked.size} ${Files.exists(file)}")
        assertEquals(listOf("GitLab", "GitHub Enterprise"), ReviewHosts.forList(git).runs!!.choices.map { it.words })
        answer = { p -> if (p == github) says(200, "{}", "X-GitHub-Request-Id" to "1") else says(404, "") }
        assertEquals("GitHub", ReviewHosts.forList(git).runs?.kind)
    }

    @Test
    fun `your answer is the last word, none of them included, and leaves a way back`() {
        remote("origin", "https://git.acme.test/acme/shop.git")
        ReviewHosts.serverRuns(git, "git.acme.test", "GitHub")
        assertEquals("GitHub PR git.acme.test", ReviewHosts.forList(git).let { "${it.runs?.kind} ${it.unit} ${it.signIn}" })
        ReviewHosts.serverRuns(git, "git.acme.test", null); asked.clear()
        assertEquals("null false true null null []", ReviewHosts.forList(git).let { "${it.said()} ${it.signIn} $asked" })
        ReviewHosts.serverRuns(git, "git.acme.test", "GitLab")
        assertEquals("GitLab MR", ReviewHosts.forList(git).let { "${it.runs?.kind} ${it.unit}" })
        assertEquals("the whole page while it is asked, never once it isn't", listOf(true, true, false), listOf<(Listing) -> Boolean>({ it.settingUp }).flatMap { up ->
            fun list(kind: String?, other: Boolean = false) = ReviewTargets(git, { Pick(null, server = "git.acme.test", signIn = "git.acme.test".takeIf { kind != null }, runs = ServerRuns("git.acme.test", emptyList(), kind, other = other)) }).list()
            listOf(up(list(null)), up(list("GitLab")), up(list(null, other = true))) })
    }

    @Test
    fun `a website known by its name to be none of them is never asked about, nor you, whatever was kept`() {
        val names = listOf("bitbucket.org", "altssh.bitbucket.org", "dev.azure.com", "ssh.dev.azure.com", "acme.visualstudio.com", "vs-ssh.visualstudio.com", "codeberg.org", "gitea.com", "git.acme.test", "bitbucket.org.acme.test", "acme.visualstudio.com.test")
        assertEquals(listOf("Bitbucket", "Bitbucket", "Azure DevOps", "Azure DevOps", "Azure DevOps", "Azure DevOps", "Codeberg", "Gitea", null, null, null), names.map(UnsupportedWebsites::nameOf))
        remote("origin", "git@ssh.dev.azure.com:v3/acme/shop/shop")
        answer = { says(401, "{\"message\":\"401 Unauthorized\"}") }
        assertEquals("null false true null Azure DevOps [] false", ReviewHosts.forList(git).let { "${it.said()} ${it.runs?.website} $asked ${Files.exists(file)}" })
        ReviewHosts.serverKinds.say("ssh.dev.azure.com", "GitLab") // an answer kept before its name was known
        val (gl, gh) = ReviewHosts.kinds; ReviewHosts.kinds = listOf(object : HostKind by gl { override fun claims(server: String, on: Machine) = true }, gh)
        assertEquals("null false true null", ReviewHosts.forList(git).said())
        assertEquals("not supported by your word: no name to give", "true null", ReviewHosts.let { h -> h.kinds = listOf(gl, gh); remote("own", "https://git.acme.test/a/b.git"); WebsiteChoice(git).choose("own"); h.serverRuns(git, "git.acme.test", null); h.forList(git).runs.let { "${it?.other} ${it?.website}" } })
        remote("hub", "https://github.com/acme/shop.git"); WebsiteChoice(git).choose("hub")
        assertEquals("a website that is supported is a click away, and back", listOf("github.com", "ssh.dev.azure.com"), ReviewHosts.forList(git).websites?.all?.map { it.server })
    }

    @Test
    fun `a server on a port of its own is asked, signed in to and called there, never on the usual port, where another service may answer`() {
        val connected = mutableListOf<String>()
        ReviewHosts.kinds = ReviewHosts.kinds.map { k -> object : HostKind by k { override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) =
            Pick(null, signIn = server).also { connected += "$server ${remotes.map { it.name }}" } } }
        answer = { if (it == gitlab) says(401, """{"message":"401 Unauthorized"}""") else null }
        ReviewHosts.serverKinds.say("git.acme.test", "GitHub") // the usual port's
        remote("origin", "https://git.acme.test:8443/acme/shop.git")
        val list = ReviewHosts.forList(git)
        assertEquals("GitLab git.acme.test:8443 [git.acme.test:8443$gitlab] [git.acme.test:8443 [origin]]", "${list.runs?.kind} ${list.signIn} $asked $connected")
        assertEquals("acme/shop git.acme.test:8443 (GitLab)", ReviewHosts.place(git, list, null)?.let { "${it.repository} ${it.host}" })
        assertEquals("the token's page", "https://git.acme.test:8443/-/user_settings/personal_access_tokens", list.runs?.token?.newPage?.substringBefore('?'))
        assertEquals("each port keeps its own kind", listOf("GitHub", "GitLab"), listOf("git.acme.test", "git.acme.test:8443").map { ReviewHosts.serverKinds.of(it) })
        check(ProcessBuilder("git", "remote", "set-url", "origin", "https://gitlab.com:8443/acme/shop.git").directory(dir.toFile()).start().waitFor() == 0)
        assertEquals("never gitlab.com's own sign-in", "gitlab.com:8443 true", ReviewHosts.forList(git).let { "${it.signIn} ${it.runs?.token != null}" })
        check(ProcessBuilder("git", "remote", "set-url", "origin", "https://git.acme.test:443/acme/shop.git").directory(dir.toFile()).start().waitFor() == 0)
        assertEquals("the usual port, written", "GitHub git.acme.test", ReviewHosts.forList(git).let { "${it.runs?.kind} ${it.signIn}" })
    }

    @Test
    fun `a call to a server on a port of its own reaches that port, and gh's accounts there are its own`() {
        val gh = Files.createDirectories(dir.resolve("gh")); Files.writeString(gh.resolve("hosts.yml"), "git.acme.test:\n    users:\n        usual:\n    user: usual\ngit.acme.test:8443:\n    users:\n        me:\n    user: me\n")
        val here = Machine(variable = { if (it == "GH_CONFIG_DIR") gh.toString() else null })
        assertEquals(listOf(listOf("usual"), listOf("me")), listOf("git.acme.test", "git.acme.test:8443").map { s -> GitHubKind.held(s, here).map { it.login } })
        val hits = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { servers += it }
        server.createContext("/") { x -> hits += "${x.requestHeaders.getFirst("Host").substringAfter(":")} ${x.requestURI}"; val b = "{}".toByteArray(); x.sendResponseHeaders(200, b.size.toLong()); x.responseBody.use { it.write(b) } }; server.start()
        val at = "127.0.0.1:${server.address.port}"
        assertEquals(200, SignedOutCall.ask(at, gitlab, 5_000, root = "http://$at", client = HttpClient.newHttpClient())?.status)
        assertEquals(listOf("${server.address.port} $gitlab"), hits)
    }

    @Test
    fun `a request names a website known by its name, or none, and nothing else`() {
        assertEquals("https://github.com/vatsarishabh22/review-lens/issues/new?title=Support%20Azure%20DevOps&body=I%20review%20on%20Azure%20DevOps%20and%20would%20like%20Review%20Lens%20to%20work%20with%20it.", UnsupportedWebsites.requestPage("Azure DevOps"))
        assertEquals("https://github.com/vatsarishabh22/review-lens/issues/new?title=Support%20another%20website&body=Which%20website%20is%20it%3F%20This%20page%20is%20public%2C%20so%20leave%20out%20your%20company%27s%20address.", UnsupportedWebsites.requestPage(null))
    }

    @Test
    fun `what you said while the server was asked stays`() {
        remote("origin", "https://git.acme.test/acme/shop.git")
        for ((yours, then) in listOf("GitHub" to "GitHub false", null to "null true")) {
            Files.deleteIfExists(file)
            answer = { ReviewHosts.serverRuns(git, "git.acme.test", yours); says(401, """{"message":"401 Unauthorized"}""") }
            assertEquals(then, ReviewHosts.forList(git).runs.let { "${it?.kind} ${it?.other}" })
        }
    }

    @Test
    fun `what you said of a server beats a tool that knows it`() {
        remote("origin", "https://git.acme.test/acme/shop.git")
        val (gl, gh) = ReviewHosts.kinds; ReviewHosts.kinds = listOf(object : HostKind by gl { override fun claims(server: String, on: Machine) = true }, gh)
        val by = mutableListOf(ReviewHosts.forList(git).runs?.kind)
        ReviewHosts.serverRuns(git, "git.acme.test", "GitHub"); by += ReviewHosts.forList(git).runs?.kind
        assertEquals("[GitLab, GitHub] []", "$by $asked")
    }

    @Test
    fun `two accounts on a server are asked about, though what it runs couldn't be kept`() {
        remote("origin", "https://git.acme.test/acme/shop.git"); Files.createDirectories(file)
        answer = { says(401, """{"message":"401 Unauthorized"}""") }
        val two = listOf("asha", "ravi").map { HeldAccount(it, listOf("glab")) }
        ReviewHosts.kinds = ReviewHosts.kinds.map { k -> object : HostKind by k { override fun held(server: String, on: Machine) = two } }
        assertEquals("null [asha, ravi]", ReviewHosts.forList(git).let { "${it.host} ${it.question?.value?.held?.map { a -> a.login }}" })
    }

    @Test
    fun `a review goes on where nobody knows the server any more, by its own words`() {
        remote("origin", "https://git.acme.test/acme/shop.git")
        fun mine() = ReviewHosts.now(git, ReviewTarget.forPr(5, "t", "h", "main", null, "git.acme.test", "acme/shop", unit = ReviewUnit.MR)).name
        assertEquals("GitLab []", "${mine()} $asked")
        ReviewHosts.serverRuns(git, "git.acme.test", "GitHub")
        assertEquals("nor by a wrong answer given since", "GitLab", mine())
    }

    @Test
    fun `a file that can't be read or written says so, and a damaged one is asked again`() {
        Files.createDirectories(file)
        assertEquals("Review Lens couldn't read what your servers run", assertThrows(CliException::class.java) { ServerKinds { file }.say("a.test", "GitLab") }.message)
        assertEquals(null, ServerKinds { file }.of("a.test"))
        Files.delete(file); Files.writeString(file, "{\"servers\":")
        ServerKinds { file }.say("a.test", "GitLab"); ServerKinds { file }.say("b.test", "GitHub"); ServerKinds { file }.say("a.test", "GitHub")
        assertEquals("GitHub GitHub null", ServerKinds { file }.let { "${it.of("a.test")} ${it.of("b.test")} ${it.of("c.test")}" })
    }

    private val seen = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** A server answering each path with a status, a body and headers; what it was sent is in [seen]. */
    private fun serve(vararg at: Pair<String, Triple<Int, String, Map<String, String>>>): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); servers += s
        s.createContext("/") { x ->
            seen += "${x.requestURI.path} ${x.requestHeaders.getFirst("Authorization")}"
            val (status, body, headers) = at.toMap()[x.requestURI.path] ?: Triple(404, "{\"message\":\"404 Not Found\"}", emptyMap())
            headers.forEach { (k, v) -> x.responseHeaders.add(k, v) }
            if (status == 0) Thread.sleep(3_000)
            val bytes = body.toByteArray(); x.sendResponseHeaders(if (status == 0) 200 else status, if (bytes.isEmpty()) -1 else bytes.size.toLong()); x.responseBody.use { it.write(bytes) }
        }
        s.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }; s.start()
        return "http://127.0.0.1:${s.address.port}"
    }
    private fun at(status: Int, body: String = "", vararg headers: Pair<String, String>) = Triple(status, body, headers.toMap())
    private val client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).build()

    @Test(timeout = 20_000)
    fun `only the server's own answer counts, within its time`() {
        val login = serve("/login" to at(200, """{"message":"Sign in"}"""))
        val root = serve("/here" to at(302, "", "Location" to "/there"), "/there" to at(401, "{}", "X-A" to "b"), "/sso" to at(302, "", "Location" to "$login/login"), "/slow" to at(0))
        fun ask(path: String, r: String = root) = runCatching { SignedOutCall.ask("git.acme.test", path, 1_000, r, client)?.let { "${it.status} ${it.header("x-a")} ${it.body}" } }.getOrElse { it.message }
        assertEquals(listOf("401 b {}", null, "git.acme.test didn't answer in 1 s", "Can't reach git.acme.test"), listOf(ask("/here"), ask("/sso"), ask("/slow"), ask("/x", "http://127.0.0.1:1")))
        assertEquals("a name only SSH takes", "git_lab.acme.test isn't a web address", why { SignedOutCall.ask("git_lab.acme.test", "/x", 1_000, client = client) })
        assertEquals("no account is named to it", emptyList<String>(), seen.filterNot { it.endsWith(" null") })
    }

    /** The JDK drops a 401 with no challenge when its client has an authenticator, as the IDE's own does (seen in PyCharm). */
    @Test(timeout = 20_000)
    fun `a 401 with no challenge is an answer, though the IDE has a proxy's password to give`() {
        val root = serve("/v" to at(401, """{"message":"401 Unauthorized"}"""))
        val with = HttpClient.newBuilder().authenticator(object : java.net.Authenticator() {}).build()
        assertEquals("git.acme.test's answer was cut off", why { SignedOutCall.ask("git.acme.test", "/v", 5_000, root, with) })
        assertEquals("401", why { SignedOutCall.ask("git.acme.test", "/v", 5_000, root, client)!!.status })
    }

    private fun <T> why(call: () -> T) = runCatching(call).fold({ "$it" }, { it.message.orEmpty() })

    @Test
    fun `a GitLab token is taken once it can post, its reader's token never`() {
        val user = "/api/v4/user" to at(200, """{"username":"asha"}"""); val self = "/api/v4/personal_access_tokens/self"
        fun login(vararg a: Pair<String, Triple<Int, String, Map<String, String>>>) = serve(*a).let { root -> why { GitLabKind.loginOf(GitLabApi("git.acme.test", "glpat-secret", root, client)) } }
        assertEquals("asha", login(user, self to at(200, """{"scopes":["read_user","api"]}""")))
        assertEquals("That token can't post your review: it has read_api and read_user, and Review Lens needs api", login(user, self to at(200, """{"scopes":["read_api","read_user"]}""")))
        assertEquals("a GitLab without the call can't tell its scopes", "asha", login(user))
        assertEquals("Token was revoked. You have to re-authorize from the user.", login(user, self to at(401, """{"error":"invalid_token","error_description":"Token was revoked. You have to re-authorize from the user."}""")))
        assertEquals("a server in trouble is no old one", "GitLab didn't finish answering (502)", login(user, self to at(502)))
        assertEquals("git.acme.test didn't say whose that token is", login("/api/v4/user" to at(200, "{}")))
    }

    @Test
    fun `a GitHub Enterprise token is taken by the scopes its answer names, a fine-grained one names none`() {
        fun login(vararg h: Pair<String, String>) = serve("/user" to at(200, """{"login":"asha"}""", *h)).let { root -> why { GitHubKind.loginOf(GitHubApi("ghe.acme.test", "ghp_secret", root, "$root/graphql", client), "ghe.acme.test") } }
        assertEquals(listOf("asha", "asha", "That token can't post your review: it has gist and read:org, and Review Lens needs repo", "That token can't post your review: it has no scope, and Review Lens needs repo"),
            listOf(login("X-OAuth-Scopes" to "read:org, repo"), login(), login("X-OAuth-Scopes" to "gist, read:org"), login("X-OAuth-Scopes" to " ")))
    }

    @Test
    fun `each kind's token page opens with the scope filled in`() = assertEquals(listOf(
        "glpat-… api https://git.acme.test/-/user_settings/personal_access_tokens?name=Review+Lens&scopes=api https://git.acme.test/-/user_settings/personal_access_tokens",
        "ghp_… repo https://git.acme.test/settings/tokens/new?description=Review+Lens&scopes=repo https://git.acme.test/settings/tokens"),
        listOf(GitLabKind, GitHubKind).map { k -> k.tokens!!.on("git.acme.test").let { "${it.example} ${it.scope} ${it.newPage} ${it.listPage}" } })

    @Test
    fun `a pasted token is kept once the server took it, for its account alone, and gone once refused`() {
        val vault = java.util.concurrent.ConcurrentHashMap<String, String>(); val calls = mutableListOf<String>()
        val accounts = Accounts(object : Vault { override fun get(key: String) = vault[key]; override fun set(key: String, value: String?) { if (value == null) vault.remove(key) else vault[key] = value } })
        fun kind(says: () -> String) = object : PersonalTokens { override fun on(server: String) = error("not asked"); override fun loginOf(server: String, token: String): String { calls += token; return says() } }
        val refused = kind { throw CliException("401 Unauthorized", refused = true) }
        assertEquals("git.acme.test refused that token. Check that you copied all of it and that it hasn't expired", why { refused.signIn("git.acme.test", "glpat-1", accounts) })
        assertEquals("Can't reach git.acme.test", why { kind { throw CliException("Can't reach git.acme.test", unsent = true) }.signIn("git.acme.test", "glpat-1", accounts) })
        calls.clear()
        for (junk in listOf(" ", "glpat 1", "glpat-1\nglpat-2", "glpat-é", "glpat\u200b-1")) assertEquals("never in the words, never sent", "That isn't a token: copy it again from git.acme.test", why { refused.signIn("git.acme.test", junk, accounts) })
        assertEquals("[] []", "$calls ${accounts.held("git.acme.test")}")
        assertEquals("Cancel meanwhile keeps nothing", "null []", "${kind { "asha" }.signIn("git.acme.test", "glpat-1", accounts) { true }} ${accounts.held("git.acme.test")}"); calls.clear()
        assertEquals("asha", kind { "asha" }.signIn("git.acme.test", "  glpat-1\n", accounts))
        var says: () -> String = { "asha" }
        fun own() = ownAccount("git.acme.test", { kind { says() }.renewal("git.acme.test", it) }, accounts, "asha")!!
        val own = own()
        assertEquals("[glpat-1] [asha] glpat-1 []", "$calls ${accounts.held("git.acme.test")} ${own.tokens!!.token(1_000)} ${accounts.held("other.test")}")
        // a 401 on a call, the server asked whose it is: still asha's, in trouble, short of a scope, then refused there too
        assertEquals("no other token", listOf("glpat-1", null, null), listOf({ "asha" }, { throw CliException("GitLab didn't finish answering (502)", timedOut = true) }, { throw CliException("That token can't post your review") }).map { says = it; own().tokens!!.renewed("glpat-1", 5_000) })
        // a call right after an answer asks anew: the one answered is off the list by then, else it gave its old answer again
        @Suppress("UNCHECKED_CAST") val going = SignedInToken::class.java.getDeclaredField("renewals").apply { isAccessible = true }.get(null) as Map<String, java.util.concurrent.CompletableFuture<String?>>
        val off = java.util.concurrent.CompletableFuture<Boolean>()
        says = { going.getValue("git.acme.test asha").whenComplete { _, _ -> off.complete("git.acme.test asha" !in going) }; "asha" }
        own().tokens!!.renewed("glpat-1", 5_000); assertEquals("answered once off the list", true, off.get(5, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("kept through them", "glpat-1 1", "${own().tokens!!.token(1_000)} ${vault.size}")
        says = { throw CliException("Token was revoked", refused = true) }
        assertEquals(null, own().tokens!!.renewed("glpat-1", 5_000))
        assertEquals("the card asks for a new one, naming the account", "asha null 0", own().let { "${it.login} ${it.tokens} ${vault.size}" })
    }

    @Test
    fun `what the server runs is kept before its token, whose page a Sign out opens`() {
        assertEquals(null, ReviewHosts.accessPage("git.acme.test"))
        assertEquals("That isn't a token: copy it again from git.acme.test", why { ReviewHosts.signInWith("not one", "git.acme.test", "GitLab") { false } })
        assertEquals("https://git.acme.test/-/user_settings/personal_access_tokens", ReviewHosts.accessPage("git.acme.test"))
    }
}
