package io.github.vatsarishabh22.reviewlens

import com.intellij.credentialStore.ACCESS_TO_KEY_CHAIN_DENIED
import com.intellij.credentialStore.CANNOT_UNLOCK_KEYCHAIN
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.CredentialStore
import com.intellij.credentialStore.Credentials
import com.sun.net.httpserver.HttpServer
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.signin.*
import io.github.vatsarishabh22.reviewlens.services.ReviewTargets
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Review Lens's own sign-in (spec/gitlab.md, Signing in) against a local server answering as GitHub (200) or GitLab (400) do, measured. */
class SignInTest {
    private class MapVault : Vault {
        val map = HashMap<String, String>()
        override fun get(key: String) = synchronized(map) { map[key] }
        override fun set(key: String, value: String?) { synchronized(map) { if (value == null) map.remove(key) else map[key] = value } }
    }

    private val servers = mutableListOf<HttpServer>()
    @After fun stop() = servers.forEach { it.stop(0) }

    /** A server whose token endpoint answers [token] in turn (status to body), the last one repeated; /user names [login]. */
    private fun server(vararg token: Pair<Int, String>, login: String = "octo", field: String = "login", tokenCalls: AtomicInteger = AtomicInteger(), delayMs: Long = 0): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        fun answer(ex: com.sun.net.httpserver.HttpExchange, status: Int, body: String) {
            val bytes = body.toByteArray(); ex.sendResponseHeaders(status, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
        }
        for (path in SignInApp.entries.map { it.codePath }) s.createContext(path) { answer(it, 200, """{"device_code":"dev","user_code":"AB12-CD34","verification_uri":"https://example.test/device","interval":5,"expires_in":899}""") }
        for (path in SignInApp.entries.map { it.tokenPath }) s.createContext(path) { ex ->
            val n = tokenCalls.getAndIncrement()
            Thread.sleep(delayMs)
            val (status, body) = token[minOf(n, token.size - 1)]
            answer(ex, status, body)
        }
        s.createContext("/user") { answer(it, 200, """{"$field":"$login"}""") }
        s.start(); servers += s
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun flow(root: String, vault: MapVault, app: SignInApp = SignInApp.GITHUB, slept: MutableList<Long> = mutableListOf()) = DeviceFlow(app, Accounts(vault), HttpClient.newHttpClient(), root, root, sleep = { slept += it })

    private fun code(expiresInS: Int = 899) = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, expiresInS)

    @Test(timeout = 20_000)
    fun `GitHub answers in 200s, pending, slow down to its interval, then the pair is stored under the server and the account`() {
        val vault = MapVault()
        val root = server(200 to """{"error":"authorization_pending"}""", 200 to """{"error":"slow_down","interval":15}""",
            200 to """{"access_token":"gho_a","refresh_token":"ghr_a","expires_in":28800}""")
        val slept = mutableListOf<Long>()
        val end = flow(root, vault, SignInApp.GITHUB, slept).await(code()) { false }
        assertEquals(SignInEnd.SignedIn("octo"), end)
        assertEquals("octo", Accounts(vault).account("github.com"))
        assertEquals(Tokens("gho_a", "ghr_a"), Accounts(vault).tokens("github.com", "octo"))
        // 5 s, 5 s, then the 15 s GitHub named (more than the 5 s a nameless slow down adds), in quarter seconds
        assertEquals((5 + 5 + 15) * 4, slept.size)
    }

    @Test(timeout = 20_000)
    fun `GitLab answers in 400s and its slow down names no interval, so 5 s more`() {
        val vault = MapVault()
        val root = server(400 to """{"error":"authorization_pending"}""", 400 to """{"error":"slow_down"}""",
            200 to """{"access_token":"glo","refresh_token":"glr","expires_in":7200}""", login = "lab", field = "username")
        val slept = mutableListOf<Long>()
        assertEquals(SignInEnd.SignedIn("lab"), flow(root, vault, SignInApp.GITLAB, slept).await(code()) { false })
        assertEquals((5 + 5 + 10) * 4, slept.size)
        assertEquals("lab", Accounts(vault).account("gitlab.com"))
    }

    @Test(timeout = 20_000)
    fun `a code ends, run out, cancelled on the host's page, stopped here, or past its time`() {
        assertEquals(SignInEnd.Expired, flow(server(200 to """{"error":"expired_token"}"""), MapVault(), SignInApp.GITHUB).await(code()) { false })
        assertEquals(SignInEnd.Expired, flow(server(400 to """{"error":"invalid_grant"}"""), MapVault(), SignInApp.GITLAB).await(code()) { false })
        assertEquals(SignInEnd.Denied, flow(server(400 to """{"error":"access_denied"}"""), MapVault(), SignInApp.GITLAB).await(code(expiresInS = 3)) { false })
        assertEquals(SignInEnd.Stopped, flow(server(200 to """{"error":"authorization_pending"}"""), MapVault(), SignInApp.GITHUB).await(code()) { true })
        assertEquals(SignInEnd.Expired, flow(server(200 to """{"error":"authorization_pending"}"""), MapVault(), SignInApp.GITHUB).await(code(expiresInS = 0)) { false })
    }

    @Test
    fun `a renewal is renewed, refused in either host's words, or unanswered`() {
        fun renew(vararg answer: Pair<Int, String>) = flow(server(*answer), MapVault(), SignInApp.GITHUB).refresh("old")
        assertEquals(Renewal.Renewed(Tokens("new", "newr")), renew(200 to """{"access_token":"new","refresh_token":"newr"}"""))
        assertEquals(Renewal.Refused, renew(200 to """{"error":"incorrect_client_credentials"}"""))
        assertEquals(Renewal.Refused, renew(400 to """{"error":"invalid_grant"}"""))
        assertEquals(Renewal.NoAnswer, renew(502 to "Bad gateway"))
        assertEquals(Renewal.NoAnswer, DeviceFlow(SignInApp.GITHUB, Accounts(MapVault()), HttpClient.newHttpClient(), "http://127.0.0.1:1", "http://127.0.0.1:1") {}.refresh("old"))
    }

    private fun signedIn(vault: MapVault, access: String = "a1") = Accounts(vault).save("github.com", "octo", Tokens(access, "r1"))
    private fun token(root: String, vault: MapVault) = SignedInToken("github.com", "octo", flow(root, vault, SignInApp.GITHUB), Accounts(vault)) { Thread(it).start() }

    @Test
    fun `a refused token is renewed once and the new pair stored at once`() {
        val vault = MapVault().also { signedIn(it) }
        val calls = AtomicInteger()
        val root = server(200 to """{"access_token":"a2","refresh_token":"r2"}""", tokenCalls = calls)
        assertEquals("a2", token(root, vault).renewed("a1", 5_000))
        assertEquals(Tokens("a2", "r2"), Accounts(vault).tokens("github.com", "octo"))
        // refused again with the old token, by a call sent before the renewal: the stored one, no second refresh
        assertEquals("a2", token(root, vault).renewed("a1", 5_000))
        assertEquals(1, calls.get())
    }

    @Test
    fun `two calls refused at once share one renewal`() {
        val vault = MapVault().also { signedIn(it) }
        val calls = AtomicInteger()
        val root = server(200 to """{"access_token":"a2","refresh_token":"r2"}""", tokenCalls = calls, delayMs = 300)
        val got = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val done = CountDownLatch(2)
        repeat(2) { Thread { got += token(root, vault).renewed("a1", 5_000); done.countDown() }.start() }
        done.await(10, TimeUnit.SECONDS)
        assertEquals(listOf("a2", "a2"), got)
        assertEquals(1, calls.get())
    }

    @Test
    fun `a renewal outlives a caller that gives up, and is stored`() {
        val vault = MapVault().also { signedIn(it) }
        val root = server(200 to """{"access_token":"a2","refresh_token":"r2"}""", delayMs = 600)
        assertNull(token(root, vault).renewed("a1", 200))
        Thread.sleep(1_200)
        assertEquals(Tokens("a2", "r2"), Accounts(vault).tokens("github.com", "octo"))
    }

    @Test
    fun `a refused renewal drops the pair and keeps the account, so the card names it`() {
        val vault = MapVault().also { signedIn(it) }
        assertNull(token(server(200 to """{"error":"incorrect_client_credentials"}"""), vault).renewed("a1", 5_000))
        assertNull(Accounts(vault).tokens("github.com", "octo"))
        assertEquals(OwnAccount("octo", null), ownAccount("github.com", Accounts(vault)))
    }

    @Test
    fun `no answer keeps the pair`() {
        val vault = MapVault().also { signedIn(it) }
        assertNull(token(server(502 to "down"), vault).renewed("a1", 5_000))
        assertEquals(Tokens("a1", "r1"), Accounts(vault).tokens("github.com", "octo"))
    }

    @Test
    fun `refused because another IDE spent it a moment ago, its pair is read, not dropped (A-B-A)`() {
        val vault = MapVault().also { signedIn(it) }
        // the other IDE renews (a1 -> a2) while this one's refresh with r1 is on its way, then the host refuses r1
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext(SignInApp.GITHUB.tokenPath) { ex ->
            Accounts(vault).save("github.com", "octo", Tokens("a2", "r2"))
            val bytes = """{"error":"incorrect_client_credentials"}""".toByteArray(); ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
        }
        s.start(); servers += s
        assertEquals("a2", token("http://127.0.0.1:${s.address.port}", vault).renewed("a1", 5_000))
        assertEquals(Tokens("a2", "r2"), Accounts(vault).tokens("github.com", "octo"))
    }

    @Test
    fun `who reviews, by server and what the store holds`() {
        val rows = listOf("github.com", "gitlab.com", "git.acme.dev").flatMap { server ->
            listOf("never", "pair", "account only").map { held ->
                val vault = MapVault()
                if (held != "never") Accounts(vault).save(server, "me", Tokens("a", "r"))
                if (held == "account only") Accounts(vault).drop(server, "me")
                val own = ownAccount(server, Accounts(vault))
                "$server $held -> " + when { own == null -> "gh/glab"; own.tokens == null -> "card: sign in as ${own.login}"; else -> "own token of ${own.login}" }
            }
        }
        assertEquals(listOf(
            "github.com never -> gh/glab", "github.com pair -> own token of me", "github.com account only -> card: sign in as me",
            "gitlab.com never -> gh/glab", "gitlab.com pair -> own token of me", "gitlab.com account only -> card: sign in as me",
            // a company server: Review Lens can't sign in there itself (a pasted token, next piece)
            "git.acme.dev never -> gh/glab", "git.acme.dev pair -> gh/glab", "git.acme.dev account only -> gh/glab",
        ), rows)
    }

    @Test
    fun `the token a kind uses, and whether gh or glab is asked at all`() {
        val cli = object : TokenSource { override fun token(timeoutMs: Int) = "cli"; override fun renewed(refused: String, timeoutMs: Int) = null }
        val rows = listOf("never", "pair", "account only").map { held ->
            val vault = MapVault()
            if (held != "never") Accounts(vault).save("github.com", "me", Tokens("own", "r"))
            if (held == "account only") Accounts(vault).drop("github.com", "me")
            var asked = "never"
            val tokens = tokensFor(ownAccount("github.com", Accounts(vault)), null) { login -> asked = login ?: "its active account"; cli }
            "$held -> ${tokens.token(1_000)}, cli asked $asked"
        }
        // an ended pair asks the CLI for that same login by name, never its active account (spec step 7)
        assertEquals(listOf("never -> cli, cli asked its active account", "pair -> own, cli asked never", "account only -> cli, cli asked me"), rows)
    }

    private val nowhere = GitClient(java.nio.file.Path.of("/nonexistent-review-lens-test"))

    @Test
    fun `a host from gh or glab names that tool, one from Review Lens's own sign-in names none`() {
        val dir = java.nio.file.Files.createTempDirectory("review-lens-kind")
        for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "git@gitlab.com:me/shop.git"))) check(ProcessBuilder(c).directory(dir.toFile()).start().waitFor() == 0)
        val git = GitClient(dir)
        val cli = { _: String? -> object : TokenSource { override fun token(timeoutMs: Int) = "cli"; override fun renewed(refused: String, timeoutMs: Int) = null } }
        val vault = MapVault().also { signedIn(it) }
        val remotes = listOf(Remote("origin", "git@github.com:me/shop.git"))
        fun gh(own: () -> OwnAccount?) = io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(git, "github.com", remotes, false, null, own, cli).let { "${it.host != null} ${it.cli} ${it.account}" }
        fun gl(own: () -> OwnAccount?) = io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(git, "gitlab.com", null, own, cli).let { "${it.host != null} ${it.cli} ${it.account}" }
        assertEquals(listOf("true gh null", "true null octo", "true glab null"),
            listOf(gh { null }, gh { ownAccount("github.com", Accounts(vault)) }, gl { null }))
    }

    /** spec/gitlab.md step 7: own, remembered and what gh holds, every combination, through the real connect. */
    @Test
    fun `the remembered account picks the source, the row and the card`() {
        val remotes = listOf(Remote("origin", "git@github.com:me/shop.git"))
        val git = GitClient(java.nio.file.Files.createTempDirectory("review-lens-rule"))
        val other = MapVault().also { Accounts(it).save("github.com", "other", Tokens("o1", "r1")) }
        val owns = listOf("none" to { null }, "octo" to { ownAccount("github.com", Accounts(MapVault().also { signedIn(it) })) },
            "octo, pair gone" to { OwnAccount("octo", null) }, "unread" to { throw CliException("Your keychain didn't answer") }, "other" to { ownAccount("github.com", Accounts(other)) })
        // gh by name holds octo and work, its active account work; stuck behind a prompt; or not installed
        val ghs = listOf("octo" to listOf("octo", "work"), "work" to listOf("work"), "none" to emptyList(), "stuck" to null, "unchecked" to null, "missing" to null)
        val rows = owns.flatMap { (own, read) -> listOf(null, "Octo").flatMap { remembered -> ghs.map { (gh, holds) ->
            var asked = "-"
            val cli = { login: String? -> asked = login ?: "active"; object : TokenSource {
                override fun token(timeoutMs: Int): String? = when (gh) {
                    "stuck" -> throw CliException("gh didn't answer in 10 s", timedOut = true)
                    "unchecked" -> throw UncheckedAccount("Couldn't tell which account gh's token is: offline")
                    "missing" -> throw CliException("Cannot run program \"gh\": error=2")
                    else -> (if (login == null) holds!!.lastOrNull() else holds!!.firstOrNull { it.equals(login, ignoreCase = true) })?.let { "gh-$it" }
                }
                override fun renewed(refused: String, timeoutMs: Int) = null } }
            val p = io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(git, "github.com", remotes, false, remembered, read, cli).copy(server = "github.com")
            val source = if (p.host == null) "none" else p.cli ?: "own"
            val row = p.inUse(emptyList())?.let { "${it.login}${if (it.signedIn) "" else if (it.unanswered) " couldn't check" else " not signed in"}${if (it.handover) " (gh stands in)" else ""}" }
            val card = p.signIn?.takeIf { p.host == null }?.let { "card ${p.account?.let { "ended $it" } ?: p.remembered ?: "sign in"}" } ?: if (p.why != null) "said" else "no card"
            "own $own, remembered $remembered, gh $gh (asked $asked) -> $source, row $row, $card${if (io.github.vatsarishabh22.reviewlens.host.ReviewHosts.lostOf(p) != null) ", lost" else ""}"
        } } }
        // an ended own account goes on through gh only when gh holds its login; gh that couldn't be asked loses nothing (couldn't
        // check, no card); every other ended row keeps its card (spec step 7)
        assertEquals(listOf(
            "own none, remembered null, gh octo (asked active) -> gh, row null, no card",
            "own none, remembered null, gh work (asked active) -> gh, row null, no card",
            "own none, remembered null, gh none (asked active) -> none, row null, card sign in",
            "own none, remembered null, gh stuck (asked active) -> none, row null, card sign in",
            "own none, remembered null, gh unchecked (asked active) -> none, row null, said",
            "own none, remembered null, gh missing (asked active) -> none, row null, card sign in",
            "own none, remembered Octo, gh octo (asked Octo) -> gh, row Octo, no card",
            "own none, remembered Octo, gh work (asked Octo) -> none, row Octo not signed in, card Octo, lost",
            "own none, remembered Octo, gh none (asked Octo) -> none, row Octo not signed in, card Octo, lost",
            "own none, remembered Octo, gh stuck (asked Octo) -> none, row Octo couldn't check, said",
            "own none, remembered Octo, gh unchecked (asked Octo) -> none, row Octo couldn't check, said",
            "own none, remembered Octo, gh missing (asked Octo) -> none, row Octo not signed in, card Octo, lost",
            "own octo, remembered null, gh octo (asked -) -> own, row octo, no card",
            "own octo, remembered null, gh work (asked -) -> own, row octo, no card",
            "own octo, remembered null, gh none (asked -) -> own, row octo, no card",
            "own octo, remembered null, gh stuck (asked -) -> own, row octo, no card",
            "own octo, remembered null, gh unchecked (asked -) -> own, row octo, no card",
            "own octo, remembered null, gh missing (asked -) -> own, row octo, no card",
            "own octo, remembered Octo, gh octo (asked -) -> own, row octo, no card",
            "own octo, remembered Octo, gh work (asked -) -> own, row octo, no card",
            "own octo, remembered Octo, gh none (asked -) -> own, row octo, no card",
            "own octo, remembered Octo, gh stuck (asked -) -> own, row octo, no card",
            "own octo, remembered Octo, gh unchecked (asked -) -> own, row octo, no card",
            "own octo, remembered Octo, gh missing (asked -) -> own, row octo, no card",
            "own octo, pair gone, remembered null, gh octo (asked octo) -> gh, row octo (gh stands in), no card",
            "own octo, pair gone, remembered null, gh work (asked octo) -> none, row octo not signed in, card ended octo, lost",
            "own octo, pair gone, remembered null, gh none (asked octo) -> none, row octo not signed in, card ended octo, lost",
            "own octo, pair gone, remembered null, gh stuck (asked octo) -> none, row octo couldn't check, said",
            "own octo, pair gone, remembered null, gh unchecked (asked octo) -> none, row octo couldn't check, said",
            "own octo, pair gone, remembered null, gh missing (asked octo) -> none, row octo not signed in, card ended octo, lost",
            "own octo, pair gone, remembered Octo, gh octo (asked Octo) -> gh, row Octo (gh stands in), no card",
            "own octo, pair gone, remembered Octo, gh work (asked Octo) -> none, row octo not signed in, card ended octo, lost",
            "own octo, pair gone, remembered Octo, gh none (asked Octo) -> none, row octo not signed in, card ended octo, lost",
            "own octo, pair gone, remembered Octo, gh stuck (asked Octo) -> none, row Octo couldn't check, said",
            "own octo, pair gone, remembered Octo, gh unchecked (asked Octo) -> none, row Octo couldn't check, said",
            "own octo, pair gone, remembered Octo, gh missing (asked Octo) -> none, row octo not signed in, card ended octo, lost",
            // the store couldn't be read: gh only by the repository's account's name (the reason kept, shown should its list fail), else said, nothing lost
            "own unread, remembered null, gh octo (asked -) -> none, row null, said",
            "own unread, remembered null, gh work (asked -) -> none, row null, said",
            "own unread, remembered null, gh none (asked -) -> none, row null, said",
            "own unread, remembered null, gh stuck (asked -) -> none, row null, said",
            "own unread, remembered null, gh unchecked (asked -) -> none, row null, said",
            "own unread, remembered null, gh missing (asked -) -> none, row null, said",
            "own unread, remembered Octo, gh octo (asked Octo) -> gh, row Octo, said",
            "own unread, remembered Octo, gh work (asked Octo) -> none, row Octo couldn't check, said",
            "own unread, remembered Octo, gh none (asked Octo) -> none, row Octo couldn't check, said",
            "own unread, remembered Octo, gh stuck (asked Octo) -> none, row Octo couldn't check, said",
            "own unread, remembered Octo, gh unchecked (asked Octo) -> none, row Octo couldn't check, said",
            "own unread, remembered Octo, gh missing (asked Octo) -> none, row Octo couldn't check, said",
            "own other, remembered null, gh octo (asked -) -> own, row other, no card",
            "own other, remembered null, gh work (asked -) -> own, row other, no card",
            "own other, remembered null, gh none (asked -) -> own, row other, no card",
            "own other, remembered null, gh stuck (asked -) -> own, row other, no card",
            "own other, remembered null, gh unchecked (asked -) -> own, row other, no card",
            "own other, remembered null, gh missing (asked -) -> own, row other, no card",
            "own other, remembered Octo, gh octo (asked Octo) -> gh, row Octo, no card",
            "own other, remembered Octo, gh work (asked Octo) -> none, row Octo not signed in, card Octo, lost",
            "own other, remembered Octo, gh none (asked Octo) -> none, row Octo not signed in, card Octo, lost",
            "own other, remembered Octo, gh stuck (asked Octo) -> none, row Octo couldn't check, said",
            "own other, remembered Octo, gh unchecked (asked Octo) -> none, row Octo couldn't check, said",
            "own other, remembered Octo, gh missing (asked Octo) -> none, row Octo not signed in, card Octo, lost",
        ).joinToString("\n"), rows.joinToString("\n"))
        val glOther = MapVault().also { Accounts(it).save("gitlab.com", "other", Tokens("o1", "r1")) }
        val glab = { _: String? -> object : TokenSource { override fun token(timeoutMs: Int) = "glab"; override fun renewed(refused: String, timeoutMs: Int) = null } }
        assertEquals("GitLab: own other, Octo remembered -> glab's, whose it is the list read says", "glab",
            io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(GitClient(java.nio.file.Files.createTempDirectory("review-lens-rule").also { d ->
                for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "git@gitlab.com:me/shop.git"))) check(ProcessBuilder(c).directory(d.toFile()).start().waitFor() == 0) }), "gitlab.com", "Octo", { ownAccount("gitlab.com", Accounts(glOther)) }, glab).cli)
    }

    @Test
    fun `an own account whose pair is gone gets the card naming it when gh or glab, asked by its login, hold none`() {
        val asked = mutableListOf<String?>()
        // the CLI holds another account only: asked for "me" by name, it has none, so nothing stands in
        val cli = { login: String? -> asked += login; object : TokenSource { override fun token(timeoutMs: Int) = if (login == null) "cli" else null; override fun renewed(refused: String, timeoutMs: Int) = null } }
        val ended = OwnAccount("me", null)
        assertEquals(Pick(null, signIn = "github.com", account = "me"),
            io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, "github.com", emptyList(), true, null, { ended }, cli))
        assertEquals(Pick(null, signIn = "gitlab.com", account = "me"),
            io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", null, { ended }, cli))
        assertEquals(listOf("me", "me"), asked)
        // the CLI standing in couldn't be asked (a prompt nobody answered, its token's account not told): said, naming the
        // ended account, never its card or lost (spec step 7, "a tool that couldn't be asked loses nothing")
        fun failing(e: Exception) = { _: String? -> object : TokenSource { override fun token(timeoutMs: Int): String? = throw e; override fun renewed(refused: String, timeoutMs: Int) = null } }
        val unchecked = UncheckedAccount("Couldn't tell which account the token is: offline")
        assertEquals(listOf(
            Pick(null, "gh didn't answer in 10 s; check for a keychain prompt", standsIn = "me", unanswered = true),
            Pick(null, unchecked.message, standsIn = "me", unanswered = true),
            Pick(null, "glab didn't answer in 10 s; check for a keychain prompt", standsIn = "me", unanswered = true),
            Pick(null, unchecked.message, standsIn = "me", unanswered = true),
        ), listOf(
            io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, "github.com", emptyList(), true, null, { ended }, failing(CliException("gh didn't answer in 10 s", timedOut = true))),
            io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, "github.com", emptyList(), true, null, { ended }, failing(unchecked)),
            io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", null, { ended }, failing(CliException("glab didn't answer in 10 s", timedOut = true))),
            io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", null, { ended }, failing(unchecked)),
        ))
        // glab's real token for the ended account with GitLab unreachable: its account can't be told, the same couldn't check
        val offline = { login: String? -> io.github.vatsarishabh22.reviewlens.host.gitlab.GlabToken("gitlab.com", login, who = { _, _ -> throw CliException("Can't reach gitlab.com", unsent = true) }, read = { "glab-token" }) }
        val glOffline = io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", null, { ended }, offline)
        assertEquals(listOf(null, null, "me", true), listOf(glOffline.host, glOffline.signIn, glOffline.standsIn, glOffline.unanswered))
        // signed in, but no remote names a repository: the branches, and no card saying the sign-in ended
        val vault = MapVault().also { signedIn(it) }
        assertEquals(Pick(null), io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, "github.com", emptyList(), true, null, { ownAccount("github.com", Accounts(vault)) }, cli))
    }

    @Test
    fun `the card shows with no host or a refused token, never for another failure`() {
        val host = io.github.vatsarishabh22.reviewlens.host.github.GitHubClient(
            io.github.vatsarishabh22.reviewlens.host.github.GitHubApi("github.com", "t", http = HttpClient.newHttpClient()),
            io.github.vatsarishabh22.reviewlens.host.github.GitHubRepo("acme", "shop"))
        val failures = listOf("none" to null, "refused 401" to CliException("x", refused = true), "offline" to CliException("Can't reach", unsent = true), "5xx" to CliException("didn't finish", timedOut = true))
        val rows = listOf("no host" to Pick(null, signIn = "github.com"), "host" to Pick(host, signIn = "github.com"), "own host" to Pick(host, signIn = "github.com", account = "me"), "company host" to Pick(host)).flatMap { (what, pick) ->
            failures.map { (fail, e) -> "$what, $fail -> ${ReviewTargets(nowhere, { pick }).signInOffered(pick, e) ?: "no card"}" }
        }
        assertEquals(listOf(
            "no host, none -> github.com", "no host, refused 401 -> github.com", "no host, offline -> github.com", "no host, 5xx -> github.com",
            "host, none -> no card", "host, refused 401 -> github.com", "host, offline -> no card", "host, 5xx -> no card",
            // Review Lens's own account still picked with its pair: a renewal that got no answer, so no card
            "own host, none -> no card", "own host, refused 401 -> no card", "own host, offline -> no card", "own host, 5xx -> no card",
            "company host, none -> no card", "company host, refused 401 -> no card", "company host, offline -> no card", "company host, 5xx -> no card",
        ), rows)
    }

    /** The IDE's password store as the platform answers it: a refused read is an entry with no password (measured). */
    private class RefusingStore(private val missing: Credentials? = null, private val certain: Boolean = true) : CredentialStore {
        val held = java.util.concurrent.ConcurrentHashMap<String, String>()
        @Volatile var refuses: String? = null
        @Volatile var refusal: Credentials? = ACCESS_TO_KEY_CHAIN_DENIED
        @Volatile var hangsMs = 0L
        override fun get(attributes: CredentialAttributes): Credentials? {
            Thread.sleep(hangsMs)
            return if (refuses?.let { it in attributes.serviceName } == true) refusal else held[attributes.serviceName]?.let { Credentials(null, it) } ?: missing
        }
        override fun set(attributes: CredentialAttributes, credentials: Credentials?) { credentials?.getPasswordAsString()?.let { held[attributes.serviceName] = it } ?: held.remove(attributes.serviceName) }
        fun accounts(timeoutMs: Long = 2_000) = Accounts(BoundedVault(IdeVault({ this }, certain), timeoutMs) { Thread(it).start() })
    }
    private val refusedWords = "Your keychain didn't let Review Lens read its sign-in; wait a minute, then refresh to be asked again"

    @Test(timeout = 20_000)
    fun `a keychain that refuses a read is said, never read as signed out, and nothing it holds is lost`() {
        var asked = 0
        val cli = { _: String? -> asked++; object : TokenSource { override fun token(timeoutMs: Int): String? = null; override fun renewed(refused: String, timeoutMs: Int): String? = null } }
        fun pick(server: String, accounts: Accounts, remembered: String?): String {
            asked = 0
            val p = if (server == "github.com") io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, server, emptyList(), true, remembered, { ownAccount(server, accounts, remembered) }, cli)
                else io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, server, remembered, { ownAccount(server, accounts, remembered) }, cli)
            return "${if (p.signIn == null) "no card" else "card"}, ${p.why}, cli asked $asked"
        }
        for (server in listOf("github.com", "gitlab.com")) for (remembered in listOf(null, "octo")) {
            for ((what, refusal) in listOf("account " to ACCESS_TO_KEY_CHAIN_DENIED, "token " to ACCESS_TO_KEY_CHAIN_DENIED, "account " to CANNOT_UNLOCK_KEYCHAIN)) {
                val store = RefusingStore(); val accounts = store.accounts()
                accounts.save(server, "octo", Tokens("a", "r"))
                store.refuses = what; store.refusal = refusal
                assertEquals("$server, ${what}refused, remembered $remembered", "no card, $refusedWords, cli asked ${if (remembered == null) 0 else 1}", pick(server, accounts, remembered))
            }
            val never = RefusingStore().accounts()
            assertEquals("$server, never signed in, remembered $remembered", "card, null, cli asked 1", pick(server, never, remembered))
            never.save(server, "octo", Tokens("a", "r")); never.signOut(server, "octo")
            assertEquals("$server, signed out, remembered $remembered", "card, null, cli asked 1", pick(server, never, remembered))
            // Linux: a lookup that found nothing, but slowly, is answered as a refusal too (the platform's libsecret store): read as nothing
            val linux = RefusingStore(missing = ACCESS_TO_KEY_CHAIN_DENIED, certain = false).accounts()
            assertEquals("$server, a slow lookup finds nothing, remembered $remembered", "card, null, cli asked 1", pick(server, linux, remembered))
            linux.save(server, "octo", Tokens("a", "r"))
            assertEquals("$server, a first sign-in there", "octo", ownAccount(server, linux)?.login)
        }
    }

    @Test(timeout = 20_000)
    fun `another account's sign-in the keychain refuses never stops the repository's own account`() {
        val rows = listOf("github.com", "gitlab.com").flatMap { server -> listOf("account ", "token ").map { what ->
            val store = RefusingStore(); val accounts = store.accounts()
            accounts.save(server, "personal", Tokens("a", "r")); store.refuses = what
            val asked = mutableListOf<String?>()
            val cli = { login: String? -> asked += login; object : TokenSource { override fun token(timeoutMs: Int) = "tok"; override fun renewed(refused: String, timeoutMs: Int): String? = null } }
            val dir = java.nio.file.Files.createTempDirectory("review-lens-rule")
            for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "git@$server:me/shop.git"))) check(ProcessBuilder(c).directory(dir.toFile()).start().waitFor() == 0)
            val own = { ownAccount(server, accounts, "work") }
            val p = if (server == "github.com") io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(GitClient(dir), server, listOf(Remote("origin", "git@github.com:me/shop.git")), false, "work", own, cli)
                else io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(GitClient(dir), server, "work", own, cli)
            // the tool's token turns out revoked (a 401): the keychain is why, never a card naming the account signed out
            val card = ReviewTargets(GitClient(dir), { p }).signInOffered(p, CliException("Bad credentials", refused = true))
            "$server, personal's ${what}refused: ${if (p.host != null) "lists" else "no host"} through ${p.cli} as ${p.remembered}, asked $asked, on a 401 ${if (card == null) "no card" else "card"} ${p.why}"
        } }
        assertEquals(listOf("github.com" to "gh", "gitlab.com" to "glab").flatMap { (s, t) -> listOf("account ", "token ").map {
            // whose sign-in it is couldn't be read, or it is known to be another's, whose pair is then never read
            "$s, personal's ${it}refused: lists through $t as work, asked [work], on a 401 " + if (it == "account ") "no card $refusedWords" else "card null" } }.joinToString("\n"), rows.joinToString("\n"))
    }

    @Test(timeout = 10_000)
    fun `a refusal is kept a minute from the first one, not read again meanwhile, so no caller starts the IDE's own minute again`() {
        val store = RefusingStore(); var now = 0L; var read = 0
        val vault = IdeVault({ read++; store }, true) { now }
        vault.set("account s.test", "octo"); vault.set("account other.test", "me"); read = 0
        fun ask(key: String = "account s.test") = "${runCatching { vault.get(key) }.getOrElse { if (it.message == refusedWords) "refused" else "$it" }} $read"
        store.refuses = "account s.test"
        val rows = mutableListOf("0 s ${ask()}")
        store.refuses = null
        for (s in listOf(30L, 60L, 61L)) { now = s * 1_000_000_000; rows += "$s s ${ask()}" }
        rows += "another server's ${ask("account other.test")}"
        assertEquals(listOf("0 s refused 1", "30 s refused 1", "60 s refused 1", "61 s octo 2", "another server's me 3"), rows)
    }

    @Test(timeout = 20_000)
    fun `glab standing in while the keychain can't be read is checked first, so another account's is never listed or named signed out`() {
        val asked = mutableListOf<String>()
        fun source(kind: String, holds: String) = { login: String? -> asked += "$kind $login"; object : TokenSource {
            override fun token(timeoutMs: Int): String = if (kind == "checked" && !holds.equals(login, ignoreCase = true)) throw OtherAccount("glab", holds, login.orEmpty()) else "tok"
            override fun renewed(refused: String, timeoutMs: Int): String? = null } }
        val p = io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", "work", { throw CliException("unread") }, source("unchecked", "other"), source("checked", "other"))
        assertEquals("no host, no card, unread, asked [checked work]", "${if (p.host == null) "no host" else "host"}, ${if (p.signIn == null) "no card" else "card"}, ${p.why}, asked $asked")
    }

    @Test(timeout = 20_000)
    fun `a sign-in or a Sign out the keychain refuses to read for is said and leaves the account in use whole`() {
        val store = RefusingStore(); val accounts = store.accounts()
        accounts.save("github.com", "octo", Tokens("a", "r"))
        val before = store.held.toMap(); store.refuses = "Review Lens"
        val said = listOf({ accounts.save("github.com", "other", Tokens("b", "s")) }, { accounts.signOut("github.com", "octo") }).map { runCatching { it() }.exceptionOrNull()?.message }
        val out = listOf(0L, 1_000L).map { hangs -> store.hangsMs = hangs; (runCatching { store.accounts(timeoutMs = 300).signOut("github.com", "octo") }.exceptionOrNull() as? CliException)?.unsent }
        store.hangsMs = 0
        assertEquals("a Sign out refused, or not answered, at its first read says nothing was done", listOf(true, true), out)
        assertEquals("said twice, the keychain as it was", "${listOf(refusedWords, refusedWords)} $before", "$said ${store.held.toMap()}")
    }

    @Test(timeout = 20_000)
    fun `a keychain that refuses or doesn't answer while a token is renewed is said, never a refused sign-in`() {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> ex.sendResponseHeaders(401, -1); ex.close() }
        s.start(); servers += s
        val rows = listOf("refused", "no answer", "pair gone").map { row ->
            val store = RefusingStore(); val accounts = store.accounts(timeoutMs = 1_000)
            accounts.save("github.com", "octo", Tokens("a", "r"))
            when (row) { "refused" -> store.refuses = "token "; "no answer" -> store.hangsMs = 2_000; else -> accounts.drop("github.com", "octo") }
            val source = SignedInToken("github.com", "octo", DeviceFlow(SignInApp.GITHUB, accounts, HttpClient.newHttpClient()), accounts) { Thread(it).start() }
            val http = io.github.vatsarishabh22.reviewlens.host.http.HostHttp("127.0.0.1", "a", bearer, source, HttpClient.newHttpClient())
            val e = org.junit.Assert.assertThrows(CliException::class.java) { http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:${s.address.port}/")), 5_000) }
            "$row: ${e.message}, sign-in refused ${e.refused} ${http.refused}"
        }
        assertEquals(listOf("refused: $refusedWords, sign-in refused false false",
            "no answer: Your keychain didn't answer in 1 s; check for a keychain prompt, sign-in refused false false",
            "pair gone: GitHub answered 401, sign-in refused true true").joinToString("\n"), rows.joinToString("\n"))
    }

    @Test
    fun `a 401 the source can't replace is a refused sign-in, a 403 is not`() {
        fun call(status: Int): CliException {
            val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            s.createContext("/") { ex -> ex.sendResponseHeaders(status, -1); ex.close() }
            s.start(); servers += s
            val dialect = object : io.github.vatsarishabh22.reviewlens.host.http.HostDialect {
                override val name = "GitHub"
                override fun headers(token: String) = listOf("Authorization" to "Bearer $token")
                override fun refusal(body: String): String? = null
            }
            val renewing = object : TokenSource { override fun token(timeoutMs: Int) = "a"; override fun renewed(refused: String, timeoutMs: Int) = "b" }
            val http = io.github.vatsarishabh22.reviewlens.host.http.HostHttp("127.0.0.1", "a", dialect, renewing, HttpClient.newHttpClient())
            return org.junit.Assert.assertThrows(CliException::class.java) {
                http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:${s.address.port}/")), 5_000)
            }
        }
        assertEquals(true, call(401).refused)
        assertEquals(false, call(403).refused)
    }

    private val bearer = object : io.github.vatsarishabh22.reviewlens.host.http.HostDialect {
        override val name = "GitHub"
        override fun headers(token: String) = listOf("Authorization" to "Bearer $token")
        override fun refusal(body: String): String? = null
    }

    @Test
    fun `a transport refused once is no longer refused when a later call is answered, a success or another no`() {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex ->
            val status = if (ex.requestHeaders.getFirst("Authorization") != "Bearer b") 401 else if (ex.requestURI.path == "/gone") 404 else 200
            val body = "{}".toByteArray(); ex.sendResponseHeaders(status, if (status == 200) body.size.toLong() else -1); if (status == 200) ex.responseBody.write(body); ex.close()
        }
        s.start(); servers += s
        // the first 401 finds no replacement; by the next call another tool's sign-in renewed it, and the host reads it
        fun after(path: String): List<Pair<Boolean, Boolean>> {
            var renewals = 0
            val later = object : TokenSource { override fun token(timeoutMs: Int) = "a"; override fun renewed(refused: String, timeoutMs: Int) = if (renewals++ == 0) null else "b" }
            val http = io.github.vatsarishabh22.reviewlens.host.http.HostHttp("127.0.0.1", "a", bearer, later, HttpClient.newHttpClient())
            fun call(p: String) = runCatching { http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:${s.address.port}$p")), 5_000) }.isSuccess to http.refused
            return listOf(call("/"), call(path))
        }
        assertEquals("refused, then through or answered 404, and no longer refused",
            listOf(listOf(false to true, true to false), listOf(false to true, false to false)), listOf(after("/"), after("/gone")))
    }

    @Test
    fun `a 401 that came with no time left to ask for a renewal is no refusal, and keeps a refusal already marked`() {
        // a client whose 401 arrives 300 ms on: past a 200 ms call's whole time (a slow host answering at the deadline), in time for a 5 s one
        val late = object : HttpClient() {
            override fun cookieHandler() = java.util.Optional.empty<java.net.CookieHandler>()
            override fun connectTimeout() = java.util.Optional.empty<java.time.Duration>()
            override fun followRedirects() = HttpClient.Redirect.NEVER
            override fun proxy() = java.util.Optional.empty<java.net.ProxySelector>()
            override fun sslContext(): javax.net.ssl.SSLContext = javax.net.ssl.SSLContext.getDefault()
            override fun sslParameters() = javax.net.ssl.SSLParameters()
            override fun authenticator() = java.util.Optional.empty<java.net.Authenticator>()
            override fun version() = HttpClient.Version.HTTP_1_1
            override fun executor() = java.util.Optional.empty<java.util.concurrent.Executor>()
            override fun <T> send(r: java.net.http.HttpRequest, h: java.net.http.HttpResponse.BodyHandler<T>): java.net.http.HttpResponse<T> = throw UnsupportedOperationException()
            override fun <T> sendAsync(r: java.net.http.HttpRequest, h: java.net.http.HttpResponse.BodyHandler<T>, p: java.net.http.HttpResponse.PushPromiseHandler<T>?) = sendAsync(r, h)
            @Suppress("UNCHECKED_CAST")
            override fun <T> sendAsync(r: java.net.http.HttpRequest, h: java.net.http.HttpResponse.BodyHandler<T>): java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<T>> {
                Thread.sleep(300)
                val response = object : java.net.http.HttpResponse<String> {
                    override fun statusCode() = 401; override fun request() = r; override fun previousResponse() = java.util.Optional.empty<java.net.http.HttpResponse<String>>()
                    override fun headers() = java.net.http.HttpHeaders.of(emptyMap()) { _, _ -> true }; override fun body() = ""
                    override fun sslSession() = java.util.Optional.empty<javax.net.ssl.SSLSession>(); override fun uri() = r.uri(); override fun version() = HttpClient.Version.HTTP_1_1
                }
                return java.util.concurrent.CompletableFuture.completedFuture(response as java.net.http.HttpResponse<T>)
            }
        }
        val asked = mutableListOf<String>()
        val renewing = object : TokenSource { override fun token(timeoutMs: Int) = "a"; override fun renewed(refused: String, timeoutMs: Int) = null.also { asked += refused } }
        val http = io.github.vatsarishabh22.reviewlens.host.http.HostHttp("127.0.0.1", "a", bearer, renewing, late)
        fun call(ms: Int) = org.junit.Assert.assertThrows(CliException::class.java) { http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:1/")), ms) }.refused to http.refused
        val first = call(200); val askedFirst = "$asked"
        val refused = call(5_000)
        val again = call(200)
        assertEquals("late: never asked, no refusal; in time: asked, refused; late again: no refusal, the mark kept",
            listOf<Any>("[]", false to false, true to true, false to true, "[a]"), listOf(askedFirst, first, refused, again, "$asked"))
    }

    @Test
    fun `a refused transport whose token a renewal replaced with no time left to send again is no longer refused`() {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> ex.sendResponseHeaders(401, -1); ex.close() }
        s.start(); servers += s
        // the first 401 finds no replacement; the next one's renewal answers a new token after the call's whole second is spent
        var renewals = 0
        val slow = object : TokenSource { override fun token(timeoutMs: Int) = "a"; override fun renewed(refused: String, timeoutMs: Int) = if (renewals++ == 0) null else "b".also { Thread.sleep(1_500) } }
        val http = io.github.vatsarishabh22.reviewlens.host.http.HostHttp("127.0.0.1", "a", bearer, slow, HttpClient.newHttpClient())
        fun call() = org.junit.Assert.assertThrows(CliException::class.java) {
            http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:${s.address.port}/")), 1_000)
        }.refused to http.refused
        assertEquals("refused, then replaced too late to send again: the next call goes with the new token", listOf(true to true, false to false), listOf(call(), call()))
    }

    @Test
    fun `a 401 whose token was renewed with no time left to send again is no refusal`() {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> ex.sendResponseHeaders(401, -1); ex.close() }
        s.start(); servers += s
        val dialect = object : io.github.vatsarishabh22.reviewlens.host.http.HostDialect {
            override val name = "GitHub"
            override fun headers(token: String) = listOf("Authorization" to "Bearer $token")
            override fun refusal(body: String): String? = null
        }
        // the renewal answers a new token, but only after the call's whole second is spent
        val slow = object : TokenSource { override fun token(timeoutMs: Int) = "a"; override fun renewed(refused: String, timeoutMs: Int) = "b".also { Thread.sleep(1_500) } }
        val http = io.github.vatsarishabh22.reviewlens.host.http.HostHttp("127.0.0.1", "a", dialect, slow, HttpClient.newHttpClient())
        val e = org.junit.Assert.assertThrows(CliException::class.java) {
            http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:${s.address.port}/")), 1_000)
        }
        assertEquals("the call and the transport: a replaced token is no refusal", listOf(false, false), listOf(e.refused, http.refused))
    }

    @Test
    fun `a renewal finishing after Sign out, or after another account signed in, is not kept (A-B-A)`() {
        val vault = MapVault().also { signedIn(it) }
        val accounts = Accounts(vault)
        accounts.signOut("github.com", "octo")
        assertEquals(false, accounts.renewed("github.com", "octo", Tokens("a2", "r2")))
        assertNull(accounts.account("github.com"))
        assertEquals(emptyMap<String, String>(), vault.map)
        // octo, then rishabh signs in, then octo's renewal lands: rishabh stays, octo's token is gone
        signedIn(vault)
        accounts.save("github.com", "rishabh", Tokens("y", "ry"))
        assertNull(accounts.tokens("github.com", "octo"))
        assertEquals(false, accounts.renewed("github.com", "octo", Tokens("a2", "r2")))
        assertEquals("rishabh", accounts.account("github.com"))
        assertNull(accounts.tokens("github.com", "octo"))
    }

    @Test
    fun `Sign out while a renewal is on its way stays signed out`() {
        val vault = MapVault().also { signedIn(it) }
        val root = server(200 to """{"access_token":"a2","refresh_token":"r2"}""", delayMs = 400)
        val renewing = Thread { token(root, vault).renewed("a1", 5_000) }.apply { start() }
        Thread.sleep(150)
        Accounts(vault).signOut("github.com", "octo")
        renewing.join(5_000)
        assertNull(Accounts(vault).account("github.com"))
        assertEquals(emptyMap<String, String>(), vault.map)
    }

    @Test
    fun `a pair with no refresh token is dropped on a 401, so the card names the account`() {
        val vault = MapVault().also { Accounts(it).save("github.com", "octo", Tokens("a1", null)) }
        assertNull(token(server(200 to "{}"), vault).renewed("a1", 5_000))
        assertEquals(OwnAccount("octo", null), ownAccount("github.com", Accounts(vault)))
    }

    @Test
    fun `a host that can't be reached says so in plain words`() {
        val e = org.junit.Assert.assertThrows(CliException::class.java) { DeviceFlow(SignInApp.GITHUB, Accounts(MapVault()), HttpClient.newHttpClient(), "http://127.0.0.1:1", "http://127.0.0.1:1") {}.code() }
        assertEquals("Can't reach github.com", e.message)
    }

    /** A vault whose every call hangs, as a keychain prompt nobody answers holds `PasswordSafe`. */
    private class StuckVault : Vault {
        val release = CountDownLatch(1)
        override fun get(key: String): String? { release.await(); return null }
        override fun set(key: String, value: String?) { release.await() }
    }

    @Test(timeout = 10_000)
    fun `a keychain that doesn't answer is said, never read as signed out, so gh or glab are never asked`() {
        val stuck = StuckVault()
        val accounts = Accounts(BoundedVault(stuck, timeoutMs = 300) { Thread(it).start() })
        val e = org.junit.Assert.assertThrows(CliException::class.java) { ownAccount("github.com", accounts) }
        assertEquals(true, e.timedOut)
        var asked = 0
        val cli = { _: String? -> asked++; object : TokenSource { override fun token(timeoutMs: Int) = "cli"; override fun renewed(refused: String, timeoutMs: Int) = null } }
        val gh = io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, "github.com", emptyList(), true, null, { ownAccount("github.com", accounts) }, cli)
        assertEquals("a pick with no host names no tool", null, gh.cli)
        val gl = io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", null, { ownAccount("gitlab.com", accounts) }, cli)
        assertEquals("no host, no card, keychain said, cli asked 0", "${if (gh.host == null && gl.host == null) "no host" else "host"}, ${if (gh.signIn == null && gl.signIn == null) "no card" else "card"}, ${if (gh.why == e.message && gl.why?.contains("keychain") == true) "keychain said" else "${gh.why} / ${gl.why}"}, cli asked $asked")
        stuck.release.countDown()
    }

    @Test(timeout = 10_000)
    fun `one keychain call per key at a time, the next caller waits on it`() {
        val started = AtomicInteger()
        val slow = object : Vault {
            override fun get(key: String): String? { started.incrementAndGet(); Thread.sleep(400); return "v" }
            override fun set(key: String, value: String?) {}
        }
        val vault = BoundedVault(slow, timeoutMs = 2_000) { Thread(it).start() }
        val got = java.util.Collections.synchronizedList(mutableListOf<String?>())
        val threads = List(3) { Thread { got += vault.get("k") }.apply { start() } }
        threads.forEach { it.join() }
        assertEquals(listOf("v", "v", "v") to 1, got.toList() to started.get())
    }

    @Test
    fun `a refused renewal never drops a pair saved meanwhile, and Sign out names its account`() {
        val vault = MapVault().also { signedIn(it) }
        val accounts = Accounts(vault)
        val seen = Tokens("a1", "r1")
        accounts.save("github.com", "octo", Tokens("a2", "r2")) // another window signed in again
        assertEquals(false, accounts.dropIf("github.com", "octo", seen))
        assertEquals(Tokens("a2", "r2"), accounts.tokens("github.com", "octo"))
        assertEquals(true, accounts.dropIf("github.com", "octo", Tokens("a2", "r2")))
        // a stale menu's Sign out of octo while work is the account: nothing forgotten
        accounts.save("github.com", "work", Tokens("w", "rw"))
        assertEquals(false, accounts.signOut("github.com", "octo"))
        assertEquals("work", accounts.account("github.com"))
        assertEquals(true, accounts.signOut("github.com", "work"))
        assertNull(accounts.account("github.com"))
    }

    @Test(timeout = 20_000)
    fun `Cancel while the last answer is on its way keeps nothing`() {
        val vault = MapVault()
        var polls = 0
        val root = server(200 to """{"access_token":"gho_a","refresh_token":"ghr_a"}""")
        // stopped turns true once the token answer has been asked for: the check before saving sees it
        val end = flow(root, vault, SignInApp.GITHUB).await(code()) { polls++ > 20 }
        assertEquals(SignInEnd.Stopped, end)
        assertEquals(emptyMap<String, String>(), vault.map)
    }

    @Test
    fun `odd answers from the host are read safely`() {
        assertEquals(Renewal.NoAnswer, flow(server(200 to """{"error":null}"""), MapVault(), SignInApp.GITHUB).refresh("old"))
        assertEquals(Renewal.NoAnswer, flow(server(200 to """{"error":{"x":1}}"""), MapVault(), SignInApp.GITHUB).refresh("old"))
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext(SignInApp.GITHUB.codePath) { ex -> val b = """{"device_code":"d","user_code":"U","verification_uri":"https://x","interval":0,"expires_in":60}""".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        s.start(); servers += s
        assertEquals(1, flow("http://127.0.0.1:${s.address.port}", MapVault(), SignInApp.GITHUB).code().intervalS)
    }

    @Test
    fun `a renewal that can't be scheduled leaves nothing waiting for later calls`() {
        val vault = MapVault().also { signedIn(it) }
        val refused = SignedInToken("github.com", "octo", flow(server(200 to "{}"), vault, SignInApp.GITHUB), Accounts(vault)) { throw java.util.concurrent.RejectedExecutionException() }
        assertNull(refused.renewed("a1", 2_000))
        // a later call schedules its own: the map was left empty
        assertEquals("a2", token(server(200 to """{"access_token":"a2","refresh_token":"r2"}"""), vault).renewed("a1", 5_000))
    }

    @Test
    fun `sign out forgets the account and its pair, so gh or glab stand in again`() {
        val vault = MapVault().also { signedIn(it) }
        Accounts(vault).signOut("github.com", "octo")
        assertNull(ownAccount("github.com", Accounts(vault)))
        assertEquals(emptyMap<String, String>(), vault.map)
    }

    /**
     * A keychain whose writes to [stuck] wait until released, then land: a prompt answered late. Each test below uses a
     * server of its own and releases in `finally`, as the store's lock is per server and app-wide: a write left waiting
     * would hold it for every later test.
     */
    private class LateVault(private val stuck: String, private val drops: Boolean = false) : Vault {
        val map = HashMap<String, String>()
        val release = CountDownLatch(1)
        override fun get(key: String) = synchronized(map) { map[key] }
        override fun set(key: String, value: String?) {
            if (key == stuck) { if (drops) return; release.await() }
            synchronized(map) { if (value == null) map.remove(key) else map[key] = value }
        }
    }

    private fun late(vault: Vault) = Accounts(BoundedVault(vault, timeoutMs = 200) { Thread(it).start() })

    @Test(timeout = 20_000)
    fun `a sign-in whose keychain fails partway never loses the account in use, and its account write is waited for until it lands`() {
        val rows = listOf("token", "account", "forget").map { step ->
            val server = "partway-$step.test"
            val inner = LateVault(when (step) { "token" -> "token $server other"; "account" -> "account $server"; else -> "token $server me" })
                .apply { map["account $server"] = "me"; map["token $server me"] = """{"access":"m","refresh":"rm"}""" }
            try {
                val waits = AtomicInteger()
                val ended = java.util.concurrent.CompletableFuture<String>()
                Thread { ended.complete(runCatching { late(inner).save(server, "other", Tokens("o", "ro")) { waits.incrementAndGet() } }.fold({ "signed in" }, { "failed" })) }.start()
                // a second past the 200 ms bound: a write still waited for has not ended
                val early = runCatching { ended.get(1, TimeUnit.SECONDS) }.getOrElse { "waiting" }
                val then = synchronized(inner.map) { "account ${inner.map["account $server"]}, me's pair ${if (inner.map.containsKey("token $server me")) "kept" else "gone"}" }
                inner.release.countDown()
                "$step stuck: $early ($then, told waiting ${if (waits.get() > 0) "yes" else "no"}), then ${ended.get(5, TimeUnit.SECONDS)}"
            } finally { inner.release.countDown() }
        }
        assertEquals(listOf(
            "token stuck: failed (account me, me's pair kept, told waiting no), then failed",
            "account stuck: waiting (account me, me's pair kept, told waiting yes), then signed in",
            "forget stuck: signed in (account other, me's pair kept, told waiting no), then signed in",
        ).joinToString("\n"), rows.joinToString("\n"))
    }

    @Test
    fun `a sign-in as the same account spelled another way keeps the store's spelling, one pair`() {
        val vault = MapVault().also { Accounts(it).save("github.com", "Octo", Tokens("a1", "r1")) }
        Accounts(vault).save("github.com", "octo", Tokens("a2", "r2"))
        assertEquals("account Octo, pairs [token github.com Octo]", "account ${vault.map["account github.com"]}, pairs ${vault.map.keys.filter { it.startsWith("token") }}")
    }

    @Test(timeout = 20_000)
    fun `a store write stuck on one server's keychain holds no other server's store writes`() {
        // the pair is written under the store's lock: stuck there with a long bound, lock-a's lock is held for its while
        val inner = LateVault("token lock-a.test octo").apply { map["account lock-b.test"] = "lab"; map["token lock-b.test lab"] = """{"access":"l","refresh":"rl"}""" }
        val accounts = Accounts(BoundedVault(inner, timeoutMs = 5_000) { Thread(it).start() })
        try {
            Thread { runCatching { accounts.save("lock-a.test", "octo", Tokens("o", "ro")) } }.start()
            Thread.sleep(300)
            val renewal = java.util.concurrent.CompletableFuture.supplyAsync { accounts.renewed("lock-b.test", "lab", Tokens("l2", "rl2")) }
            assertEquals("lock-b's renewal kept while lock-a's pair write is stuck", true, runCatching { renewal.get(1, TimeUnit.SECONDS) }.getOrNull())
        } finally { inner.release.countDown() }
    }

    @Test(timeout = 30_000)
    fun `a sign-in waiting on the keychain holds no renewal, refused renewal or Sign out on its server back`() {
        val rows = linkedMapOf<String, (Accounts, String) -> Any?>(
            "renewal" to { a, s -> a.renewed(s, "me", Tokens("m2", "rm2")) },
            "refused renewal" to { a, s -> a.dropIf(s, "me", Tokens("m", "rm")) },
            "Sign out" to { a, s -> a.signOut(s, "me") },
        ).flatMap { (name, entrant) -> listOf(true, false).map { lands ->
            val s = "wait-${name.replace(' ', '-')}-$lands.test".lowercase()
            val inner = LateVault("account $s").apply { map["account $s"] = "me"; map["token $s me"] = """{"access":"m","refresh":"rm"}""" }
            val a = late(inner)
            try {
                val signIn = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { a.save(s, "other", Tokens("o", "ro")) }.isSuccess }
                Thread.sleep(300) // the sign-in's account write is waited for
                val got = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { entrant(a, s) }.fold({ "$it" }, { it.message }) }
                val now = runCatching { got.get(1, TimeUnit.SECONDS) }.getOrElse { "still waiting" }
                if (lands) inner.release.countDown()
                val signedIn = if (lands) signIn.get(5, TimeUnit.SECONDS) else signIn.isDone
                "$name, ${if (lands) "lands" else "never lands"}: $now; signed in $signedIn; account ${synchronized(inner.map) { inner.map["account $s"] }}, me's pair ${if (synchronized(inner.map) { inner.map.containsKey("token $s me") }) "kept" else "gone"}"
            } finally { inner.release.countDown() }
        } }
        val said = "Your keychain didn't answer in 200 ms; check for a keychain prompt"
        assertEquals(listOf(
            "renewal, lands: true; signed in true; account other, me's pair gone",
            "renewal, never lands: true; signed in false; account me, me's pair kept",
            "refused renewal, lands: true; signed in true; account other, me's pair gone",
            "refused renewal, never lands: true; signed in false; account me, me's pair gone",
            "Sign out, lands: $said; signed in true; account other, me's pair gone",
            "Sign out, never lands: $said; signed in false; account me, me's pair gone",
        ).joinToString("\n"), rows.joinToString("\n"))
    }

    @Test(timeout = 20_000)
    fun `a renewal never waits on a sign-in's keychain wait, however long the keychain's bound`() {
        // a 5 s bound: a renewal held behind the sign-in's account write would wait for all of it
        val inner = LateVault("account long.test").apply { map["account long.test"] = "me"; map["token long.test me"] = """{"access":"m","refresh":"rm"}""" }
        val a = Accounts(BoundedVault(inner, timeoutMs = 5_000) { Thread(it).start() })
        try {
            Thread { runCatching { a.save("long.test", "other", Tokens("o", "ro")) } }.start()
            Thread.sleep(300)
            val renewal = java.util.concurrent.CompletableFuture.supplyAsync { a.renewed("long.test", "me", Tokens("m2", "rm2")) }
            assertEquals("renewed within 1 s", true, runCatching { renewal.get(1, TimeUnit.SECONDS) }.getOrNull())
        } finally { inner.release.countDown() }
    }

    @Test(timeout = 30_000)
    fun `a second sign-in on a server waits its turn, told so, and leaves nothing stray`() {
        val rows = listOf("me", "third").map { second ->
            val s = "second-$second.test"
            val inner = LateVault("account $s").apply { map["account $s"] = "me"; map["token $s me"] = """{"access":"m","refresh":"rm"}""" }
            val a = late(inner)
            try {
                Thread { runCatching { a.save(s, "other", Tokens("o", "ro")) } }.start()
                Thread.sleep(300)
                val told = java.util.concurrent.atomic.AtomicInteger()
                val after = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { a.save(s, second, Tokens("x", "rx")) { told.incrementAndGet() } }.isSuccess }
                val now = runCatching { after.get(1, TimeUnit.SECONDS) }.getOrElse { "waiting" }
                inner.release.countDown()
                val ended = after.get(5, TimeUnit.SECONDS)
                "as $second: $now (told ${if (told.get() > 0) "yes" else "no"}), then signed in $ended; account ${inner.map["account $s"]}, pairs ${inner.map.keys.filter { it.startsWith("token") }.map { it.substringAfterLast(' ') }.sorted()}"
            } finally { inner.release.countDown() }
        }
        assertEquals(listOf(
            "as me: waiting (told yes), then signed in true; account me, pairs [me]",
            "as third: waiting (told yes), then signed in true; account third, pairs [third]",
        ).joinToString("\n"), rows.joinToString("\n"))
    }

    @Test(timeout = 20_000)
    fun `a sign-in on one server never waits at another server's gate`() {
        val inner = LateVault("account gate-a.test")
        try {
            val a = late(inner)
            Thread { runCatching { a.save("gate-a.test", "octo", Tokens("o", "ro")) } }.start()
            Thread.sleep(300)
            val b = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { a.save("gate-b.test", "lab", Tokens("l", "rl")) }.isSuccess }
            assertEquals("gate-b's sign-in done while gate-a's waits", true, runCatching { b.get(1, TimeUnit.SECONDS) }.getOrNull())
        } finally { inner.release.countDown() }
    }

    @Test(timeout = 20_000)
    fun `an approved sign-in tells the card while the keychain keeps it waiting, then ends signed in, Cancel pressed meanwhile`() {
        val root = server(200 to """{"access_token":"gho_a","refresh_token":"ghr_a","expires_in":28800}""")
        val inner = LateVault("account github.com")
        try {
            val flow = DeviceFlow(SignInApp.GITHUB, late(inner), HttpClient.newHttpClient(), root, root, sleep = {})
            val told = CountDownLatch(1)
            val cancelled = java.util.concurrent.atomic.AtomicBoolean()
            // Cancel pressed once the card says it waits: the write was asked, so it is never taken back
            val end = java.util.concurrent.CompletableFuture.supplyAsync { flow.await(code(), { cancelled.set(true); told.countDown() }) { cancelled.get() } }
            assertEquals("told saving", true, told.await(5, TimeUnit.SECONDS))
            inner.release.countDown()
            assertEquals(SignInEnd.SignedIn("octo"), end.get(5, TimeUnit.SECONDS))
        } finally { inner.release.countDown() }
    }

    @Test(timeout = 20_000)
    fun `a sign-in after a Sign out whose keychain write still hangs ends with its own account stored`() {
        val inner = LateVault("account join.test").apply { map["account join.test"] = "me"; map["token join.test me"] = """{"access":"m","refresh":"rm"}""" }
        try {
            val accounts = late(inner)
            // the Sign out's forget of the account timed out and is still on its way
            assertEquals(true, runCatching { accounts.signOut("join.test", "me") }.isFailure)
            val signedIn = java.util.concurrent.CompletableFuture.supplyAsync { accounts.save("join.test", "other", Tokens("o", "ro")) }
            Thread.sleep(300); inner.release.countDown()
            signedIn.get(5, TimeUnit.SECONDS)
            assertEquals("account other", "account ${inner.map["account join.test"]}")
        } finally { inner.release.countDown() }
    }

    @Test(timeout = 30_000)
    fun `a Sign out while a sign-in again as the same account waits on the keychain wins, both said, nothing left half`() {
        val rows = listOf(true, false).map { inTime ->
            val s = "again-$inTime.test"
            val inner = LateVault("account $s").apply { map["account $s"] = "me"; map["token $s me"] = """{"access":"m","refresh":"rm"}""" }
            val a = late(inner)
            try {
                val signIn = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { a.save(s, "me", Tokens("m2", "rm2")) }.fold({ "signed in" }, { it.message }) }
                Thread.sleep(300) // the sign-in's account write is waited for
                val out = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { a.signOut(s, "me") }.fold({ "signed out $it, account then ${synchronized(inner.map) { inner.map["account $s"] }}" }, { "failed" }) }
                // the keychain answers while the Sign out still waits on it, or after it gave up
                // once the Sign out dropped the pair it holds the store's lock and waits on the keychain
                if (inTime) { while (synchronized(inner.map) { inner.map.containsKey("token $s me") }) Thread.sleep(5); inner.release.countDown() } else Thread.sleep(400)
                inner.release.countDown()
                val said = "Sign out ${out.get(5, TimeUnit.SECONDS)}, sign-in ${signIn.get(5, TimeUnit.SECONDS)}"
                "${if (inTime) "in time" else "late"}: $said; account ${synchronized(inner.map) { inner.map["account $s"] }}, pairs ${synchronized(inner.map) { inner.map.keys.filter { it.startsWith("token") }.size }}"
            } finally { inner.release.countDown() }
        }
        val lost = "Signed out while this sign-in was being saved"
        assertEquals(listOf(
            "in time: Sign out signed out true, account then null, sign-in $lost; account null, pairs 0",
            "late: Sign out failed, sign-in $lost; account null, pairs 0",
        ).joinToString("\n"), rows.joinToString("\n"))
    }

    @Test(timeout = 20_000)
    fun `a keychain that never keeps the account ends the sign-in failed, said, never asked forever`() {
        val inner = LateVault("account drop.test", drops = true)
        val e = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { late(inner).save("drop.test", "octo", Tokens("o", "ro")) }.exceptionOrNull() }.get(5, TimeUnit.SECONDS)
        assertEquals("Your keychain didn't keep the sign-in", e?.message)
    }

    @Test(timeout = 20_000)
    fun `a sign-in the keychain fails takes back the pair it stored, never another's or the account in use`() {
        class Row(val name: String, val before: String?, val raced: Boolean = false, val stuckPair: Boolean = false, val refuses: Boolean = false)
        val rows = listOf(Row("nobody before", null), Row("another before", "me"), Row("the same before, the write refused", "octo", refuses = true), Row("nobody before, the write refused", null, refuses = true),
            Row("another IDE saved its own pair meanwhile", null, raced = true), Row("the pair can't be taken back", null, stuckPair = true)).map { row ->
            val map = mutableMapOf<String, String>()
            row.before?.let { map["account s.test"] = it; map["token s.test $it"] = "old" }
            // the account's write is lost, or refused
            val vault = object : Vault {
                override fun get(key: String) = map[key]
                override fun set(key: String, value: String?) {
                    if (key.startsWith("account")) {
                        if (row.raced) map["token s.test octo"] = """{"access":"theirs"}"""
                        if (row.refuses) throw IllegalStateException("the keychain refused")
                    } else if (value != null) map[key] = value
                    else { if (row.stuckPair) throw IllegalStateException("locked"); map.remove(key) }
                }
            }
            val said = runCatching { Accounts(vault).save("s.test", "octo", Tokens("o", "ro")) }.exceptionOrNull()?.message
            val pairs = map.filterKeys { it.startsWith("token") }.map { (k, v) -> "${k.substringAfterLast(' ')} ${if (v == "old") "old" else if ("theirs" in v) "theirs" else "new"}" }
            "${row.name}: $said; account ${map["account s.test"]}, pairs $pairs"
        }
        val lost = "Your keychain didn't keep the sign-in"
        assertEquals(listOf("nobody before: $lost; account null, pairs []", "another before: $lost; account me, pairs [me old]",
            "the same before, the write refused: the keychain refused; account octo, pairs [octo new]", "nobody before, the write refused: the keychain refused; account null, pairs []",
            "another IDE saved its own pair meanwhile: $lost; account null, pairs [octo theirs]", "the pair can't be taken back: $lost; account null, pairs [octo new]").joinToString("\n"), rows.joinToString("\n"))
    }
}
