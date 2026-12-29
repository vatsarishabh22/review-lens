package io.github.vatsarishabh22.reviewlens

import com.intellij.credentialStore.ACCESS_TO_KEY_CHAIN_DENIED
import com.intellij.credentialStore.CANNOT_UNLOCK_KEYCHAIN
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.CredentialStore
import com.intellij.credentialStore.Credentials
import com.intellij.util.system.OS
import com.sun.net.httpserver.HttpServer
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.signin.*
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind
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
        for (path in listOf(GitHubKind.signInApp, GitLabKind.signInApp).map { it.codePath }) s.createContext(path) { answer(it, 200, """{"device_code":"dev","user_code":"AB12-CD34","verification_uri":"https://example.test/device","interval":5,"expires_in":899}""") }
        for (path in listOf(GitHubKind.signInApp, GitLabKind.signInApp).map { it.tokenPath }) s.createContext(path) { ex ->
            val n = tokenCalls.getAndIncrement()
            Thread.sleep(delayMs)
            val (status, body) = token[minOf(n, token.size - 1)]
            answer(ex, status, body)
        }
        s.createContext("/user") { answer(it, 200, """{"$field":"$login"}""") }
        s.start(); servers += s
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun flow(root: String, vault: MapVault, app: SignInApp = GitHubKind.signInApp, slept: MutableList<Long> = mutableListOf()) = DeviceFlow(app, Accounts(vault), HttpClient.newHttpClient(), root, root, sleep = { slept += it })

    private fun code(expiresInS: Int = 899) = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, expiresInS)

    @Test(timeout = 20_000)
    fun `GitHub answers in 200s, pending, slow down to its interval, then the pair is stored and the account listed`() {
        val vault = MapVault()
        val root = server(200 to """{"error":"authorization_pending"}""", 200 to """{"error":"slow_down","interval":15}""",
            200 to """{"access_token":"gho_a","refresh_token":"ghr_a","expires_in":28800}""")
        val slept = mutableListOf<Long>()
        val end = flow(root, vault, GitHubKind.signInApp, slept).await(code()) { false }
        assertEquals(SignInEnd.SignedIn("octo"), end)
        assertEquals("octo", Accounts(vault).row("github.com")?.login)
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
        assertEquals(SignInEnd.SignedIn("lab"), flow(root, vault, GitLabKind.signInApp, slept).await(code()) { false })
        assertEquals((5 + 5 + 10) * 4, slept.size)
        assertEquals("lab", Accounts(vault).row("gitlab.com")?.login)
    }

    @Test(timeout = 20_000)
    fun `a code ends, run out, cancelled on the host's page, stopped here, or past its time`() {
        assertEquals(SignInEnd.Expired, flow(server(200 to """{"error":"expired_token"}"""), MapVault(), GitHubKind.signInApp).await(code()) { false })
        assertEquals(SignInEnd.Expired, flow(server(400 to """{"error":"invalid_grant"}"""), MapVault(), GitLabKind.signInApp).await(code()) { false })
        assertEquals(SignInEnd.Denied, flow(server(400 to """{"error":"access_denied"}"""), MapVault(), GitLabKind.signInApp).await(code(expiresInS = 3)) { false })
        assertEquals(SignInEnd.Stopped, flow(server(200 to """{"error":"authorization_pending"}"""), MapVault(), GitHubKind.signInApp).await(code()) { true })
        assertEquals(SignInEnd.Expired, flow(server(200 to """{"error":"authorization_pending"}"""), MapVault(), GitHubKind.signInApp).await(code(expiresInS = 0)) { false })
    }

    @Test
    fun `a renewal is renewed, refused in either host's words, or unanswered`() {
        fun renew(vararg answer: Pair<Int, String>) = flow(server(*answer), MapVault(), GitHubKind.signInApp).refresh("old")
        assertEquals(Renewal.Renewed(Tokens("new", "newr")), renew(200 to """{"access_token":"new","refresh_token":"newr"}"""))
        assertEquals(Renewal.Refused, renew(200 to """{"error":"incorrect_client_credentials"}"""))
        assertEquals(Renewal.Refused, renew(400 to """{"error":"invalid_grant"}"""))
        assertEquals(Renewal.NoAnswer, renew(502 to "Bad gateway"))
        assertEquals(Renewal.NoAnswer, DeviceFlow(GitHubKind.signInApp, Accounts(MapVault()), HttpClient.newHttpClient(), "http://127.0.0.1:1", "http://127.0.0.1:1") {}.refresh("old"))
    }

    private fun signedIn(vault: MapVault, access: String = "a1") = Accounts(vault).save("github.com", "octo", Tokens(access, "r1"))
    private fun token(root: String, vault: MapVault) = SignedInToken("github.com", "octo", flow(root, vault, GitHubKind.signInApp)::renewal, Accounts(vault)) { Thread(it).start() }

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
        s.createContext(GitHubKind.signInApp.tokenPath) { ex ->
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
            // a company server: a pasted token's account, as any other
            "git.acme.dev never -> gh/glab", "git.acme.dev pair -> own token of me", "git.acme.dev account only -> card: sign in as me",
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
            Pick(null, "gh didn't answer in 10 s; check for a keychain prompt", standsIn = "me", unanswered = true, asked = "gh"),
            Pick(null, unchecked.message, standsIn = "me", unanswered = true, asked = "gh"),
            Pick(null, "glab didn't answer in 10 s; check for a keychain prompt", standsIn = "me", unanswered = true, asked = "glab"),
            Pick(null, unchecked.message, standsIn = "me", unanswered = true, asked = "glab"),
        ), listOf(
            io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, "github.com", emptyList(), true, null, { ended }, failing(CliException("gh didn't answer in 10 s", timedOut = true))),
            io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, "github.com", emptyList(), true, null, { ended }, failing(unchecked)),
            io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", null, { ended }, failing(CliException("glab didn't answer in 10 s", timedOut = true))),
            io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", null, { ended }, failing(unchecked)),
        ))
        // glab's real token for the ended account with GitLab unreachable: its account can't be told, the same couldn't check
        val offline = { login: String? -> io.github.vatsarishabh22.reviewlens.host.gitlab.GlabToken(Machine.LOCAL, "gitlab.com", login, who = { _, _ -> throw CliException("Can't reach gitlab.com", unsent = true) }, read = { "glab-token" }) }
        val glOffline = io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(nowhere, "gitlab.com", null, { ended }, offline)
        assertEquals(listOf(null, null, "me", true), listOf(glOffline.host, glOffline.signIn, glOffline.standsIn, glOffline.unanswered))
        // signed in, but no remote names a repository: the branches, and no card saying the sign-in ended
        val vault = MapVault().also { signedIn(it) }
        assertEquals(Pick(null), io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(nowhere, "github.com", listOf(Remote("origin", "https://github.com/acme")), true, null, { ownAccount("github.com", Accounts(vault)) }, cli))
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
        fun accounts(timeoutMs: Long = 2_000) = Accounts(BoundedVault(IdeVault({ this }, if (certain) OS.macOS else OS.Linux), timeoutMs) { Thread(it).start() })
    }
    private val refusedWords = "Your Mac's keychain is locked, or access was denied, so Review Lens can't read your sign-in. Wait a minute, then refresh, and enter your Mac password if it asks"

    private val unanswered = "Your keychain hasn't answered. If a password window is open, enter your " +
        (if (OS.CURRENT == OS.macOS) "Mac password there and choose Always Allow if it's offered" else "password there") + ", then refresh"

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
            for ((what, refusal) in listOf("account " to ACCESS_TO_KEY_CHAIN_DENIED, "account " to CANNOT_UNLOCK_KEYCHAIN)) {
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
    fun `a sign-in the keychain didn't give is never removed, and is back once it does, a renewal under way meanwhile kept`() {
        // off a Mac: an unlock you cancelled is answered as a lookup that found nothing (measured on Linux), or as nothing at all
        val rows = listOf(ACCESS_TO_KEY_CHAIN_DENIED, null).map { answer ->
            val store = RefusingStore(certain = false); val a = store.accounts()
            fun read() = ownAccount("github.com", a, "octo")!!.let { "${it.tokens?.token(1_000)} ${it.unkept}" }
            a.save("github.com", "octo", Tokens("a", "r")); val id = a.row("github.com", "octo")!!.id
            store.refusal = answer; store.refuses = "account "
            val locked = "${read()}, ".also { a.said("github.com", "octo") } + "${read()}, held ${a.held("github.com")}"
            store.refuses = null
            val open = "${read()}, held ${a.held("github.com")}"
            store.refuses = "account "; read(); val kept = a.renewed(id, Tokens("a2", "r2")); store.refuses = null
            "$locked | $open | renewed $kept ${read()}, held ${a.held("github.com")}"
        }
        val said = "Your keychain didn't keep your sign-in as octo"
        assertEquals(List(2) { "null $said, null null, held [] | a null, held [octo] | renewed true a2 null, held [octo]" }, rows)
    }

    @Test(timeout = 20_000)
    fun `a sign-in the keychain refuses never stops the repository's own account, nor names it signed out when the tool's is refused`() {
        val rows = listOf("github.com", "gitlab.com").flatMap { server -> listOf("personal", "work").map { held ->
            val store = RefusingStore(); val accounts = store.accounts()
            accounts.save(server, held, Tokens("a", "r")); store.refuses = "account "
            val asked = mutableListOf<String?>()
            val cli = { login: String? -> asked += login; object : TokenSource { override fun token(timeoutMs: Int) = "tok"; override fun renewed(refused: String, timeoutMs: Int): String? = null } }
            val dir = java.nio.file.Files.createTempDirectory("review-lens-rule")
            for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "git@$server:me/shop.git"))) check(ProcessBuilder(c).directory(dir.toFile()).start().waitFor() == 0)
            val own = { ownAccount(server, accounts, "work") }
            val p = if (server == "github.com") io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(GitClient(dir), server, listOf(Remote("origin", "git@github.com:me/shop.git")), false, "work", own, cli)
                else io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(GitClient(dir), server, "work", own, cli)
            // the tool's token turns out revoked (a 401): the keychain is why, never a card naming the account signed out
            val card = ReviewTargets(GitClient(dir), { p }).signInOffered(p, CliException("Bad credentials", refused = true))
            "$server, $held's refused: ${if (p.host != null) "lists" else "no host"} through ${p.cli} as ${p.remembered}, asked $asked, on a 401 ${if (card == null) "no card" else "card"} ${p.why}"
        } }
        // the list says whose sign-in it is without the keychain, so another's entry is never read; its own unread is why, so nobody is known signed out
        assertEquals(listOf("github.com" to "gh", "gitlab.com" to "glab").flatMap { (s, t) -> listOf("personal" to "card null", "work" to "no card $refusedWords").map { (held, on401) ->
            "$s, $held's refused: lists through $t as work, asked [work], on a 401 $on401" } }.joinToString("\n"), rows.joinToString("\n"))
    }

    @Test(timeout = 10_000)
    fun `a refusal is kept a minute from the first one, not read again meanwhile, so no caller starts the IDE's own minute again`() {
        val store = RefusingStore(); var now = 0L; var read = 0
        val vault = IdeVault({ read++; store }, OS.macOS) { now }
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
    fun `a sign-in and a Sign out read nothing from the keychain, so one that refuses, or never answers, stops neither`() {
        val store = RefusingStore(); val accounts = store.accounts(timeoutMs = 300)
        accounts.save("github.com", "octo", Tokens("a", "r"))
        store.refuses = "Review Lens"
        accounts.save("github.com", "other", Tokens("b", "s")); accounts.renewed(accounts.row("github.com", "other")!!.id, Tokens("b2", "s2"))
        store.hangsMs = 5_000
        assertEquals(true, accounts.signOut("github.com", "octo"))
        assertEquals("other, renewed, alone", listOf(listOf("other"), 1, true), listOf(accounts.held("github.com"), store.held.size, "b2" in store.held.values.single()))
    }

    @Test(timeout = 20_000)
    fun `a keychain that refuses or doesn't answer while a token is renewed is said, never a refused sign-in`() {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> ex.sendResponseHeaders(401, -1); ex.close() }
        s.start(); servers += s
        val rows = listOf("refused", "no answer", "pair gone").map { row ->
            val store = RefusingStore(); val accounts = store.accounts(timeoutMs = 1_000)
            accounts.save("github.com", "octo", Tokens("a", "r"))
            when (row) { "refused" -> store.refuses = "account "; "no answer" -> store.hangsMs = 2_000; else -> accounts.drop("github.com", "octo") }
            val source = SignedInToken("github.com", "octo", DeviceFlow(GitHubKind.signInApp, accounts, HttpClient.newHttpClient())::renewal, accounts) { Thread(it).start() }
            val http = io.github.vatsarishabh22.reviewlens.host.http.HostHttp("127.0.0.1", "a", bearer, source, HttpClient.newHttpClient())
            val e = org.junit.Assert.assertThrows(CliException::class.java) { http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:${s.address.port}/")), 5_000) }
            "$row: ${e.message}, sign-in refused ${e.refused} ${http.refused}"
        }
        assertEquals(listOf("refused: $refusedWords, sign-in refused false false",
            "no answer: ${unanswered}, sign-in refused false false",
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
    fun `a renewal finishing after Sign out, or after a newer sign-in as the account, is not kept, and one after another account's is (A-B-A)`() {
        val vault = MapVault().also { signedIn(it) }
        val accounts = Accounts(vault)
        val first = accounts.row("github.com", "octo")!!.id
        accounts.save("github.com", "rishabh", Tokens("y", "ry"))
        assertEquals("another account's sign-in: octo's renewal lands", listOf(true, "a2", "y"),
            listOf(accounts.renewed(first, Tokens("a2", "r2")), accounts.tokens("github.com", "octo")?.access, accounts.tokens("github.com", "rishabh")?.access))
        accounts.signOut("github.com", "octo")
        accounts.save("github.com", "Octo", Tokens("a3", "r3"))
        assertEquals("out and in again meanwhile: the new sign-in stays", listOf(false, "a3"), listOf(accounts.renewed(first, Tokens("old", "old")), accounts.tokens("github.com", "octo")?.access))
        accounts.signOut("github.com", "OCTO"); accounts.signOut("github.com", "rishabh")
        assertEquals("nothing left in the keychain", emptyMap<String, String>(), vault.map)
    }

    @Test
    fun `Sign out while a renewal is on its way stays signed out`() {
        val vault = MapVault().also { signedIn(it) }
        val root = server(200 to """{"access_token":"a2","refresh_token":"r2"}""", delayMs = 400)
        val renewing = Thread { token(root, vault).renewed("a1", 5_000) }.apply { start() }
        Thread.sleep(150)
        Accounts(vault).signOut("github.com", "octo")
        renewing.join(5_000)
        assertNull(Accounts(vault).row("github.com")?.login)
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
        val e = org.junit.Assert.assertThrows(CliException::class.java) { DeviceFlow(GitHubKind.signInApp, Accounts(MapVault()), HttpClient.newHttpClient(), "http://127.0.0.1:1", "http://127.0.0.1:1") {}.code() }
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
        val rows = MapRows().apply { write(listOf("github.com", "gitlab.com").map { KeptAccount(it, it, "octo") }) }
        val accounts = Accounts(BoundedVault(stuck, timeoutMs = 300) { Thread(it).start() }, rows)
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
    fun `a refused renewal never ends a sign-in made meanwhile, and a Sign out touches only its account`() {
        val vault = MapVault().also { signedIn(it) }
        val accounts = Accounts(vault)
        val seen = accounts.row("github.com", "octo")!!
        accounts.save("github.com", "octo", Tokens("a2", "r2")) // another window signed in again
        assertEquals(false, accounts.endIf(seen, Tokens("a1", "r1")))
        assertEquals(Tokens("a2", "r2"), accounts.tokens("github.com", "octo"))
        // another version of this IDE, sharing the entry, renewed it a moment ago
        val now = accounts.row("github.com", "octo")!!
        assertEquals(listOf(false, true), listOf(accounts.endIf(now, Tokens("a1", "r1")), accounts.endIf(now, Tokens("a2", "r2"))))
        assertEquals("ended, its card names it", OwnAccount("octo", null), ownAccount("github.com", accounts, "octo"))
        accounts.save("github.com", "work", Tokens("w", "rw"))
        assertEquals(listOf(false, true, listOf("work")), listOf(accounts.signOut("gitlab.com", "work"), accounts.signOut("github.com", "octo"), accounts.held("github.com")))
    }

    @Test(timeout = 20_000)
    fun `Cancel while the last answer is on its way keeps nothing`() {
        val vault = MapVault()
        var polls = 0
        val root = server(200 to """{"access_token":"gho_a","refresh_token":"ghr_a"}""")
        // stopped turns true once the token answer has been asked for: the check before saving sees it
        val end = flow(root, vault, GitHubKind.signInApp).await(code()) { polls++ > 20 }
        assertEquals(SignInEnd.Stopped, end)
        assertEquals(emptyMap<String, String>(), vault.map)
    }

    @Test
    fun `odd answers from the host are read safely`() {
        assertEquals(Renewal.NoAnswer, flow(server(200 to """{"error":null}"""), MapVault(), GitHubKind.signInApp).refresh("old"))
        assertEquals(Renewal.NoAnswer, flow(server(200 to """{"error":{"x":1}}"""), MapVault(), GitHubKind.signInApp).refresh("old"))
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext(GitHubKind.signInApp.codePath) { ex -> val b = """{"device_code":"d","user_code":"U","verification_uri":"https://x","interval":0,"expires_in":60}""".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        s.start(); servers += s
        assertEquals(1, flow("http://127.0.0.1:${s.address.port}", MapVault(), GitHubKind.signInApp).code().intervalS)
    }

    @Test
    fun `a renewal that can't be scheduled leaves nothing waiting for later calls`() {
        val vault = MapVault().also { signedIn(it) }
        val refused = SignedInToken("github.com", "octo", flow(server(200 to "{}"), vault, GitHubKind.signInApp)::renewal, Accounts(vault)) { throw java.util.concurrent.RejectedExecutionException() }
        assertNull(refused.renewed("a1", 2_000))
        // a later call schedules its own: the map was left empty
        assertEquals("a2", token(server(200 to """{"access_token":"a2","refresh_token":"r2"}"""), vault).renewed("a1", 5_000))
    }

    @Test
    fun `sign out forgets the account and its pair`() {
        val vault = MapVault().also { signedIn(it) }
        Accounts(vault).signOut("github.com", "octo")
        assertNull(ownAccount("github.com", Accounts(vault)))
        assertEquals(emptyMap<String, String>(), vault.map)
    }

    /**
     * The OS keychain as the IDE keeps it (measured on its own wrapper): a save is kept in memory and returns at once, a read
     * gives that value until the save is through ([land]), one the keychain [refuses] is then gone, and nobody is told.
     */
    private class QueuedStore : CredentialStore {
        val held = LinkedHashMap<String, String>(); val order = mutableListOf<String>()
        private val waiting = LinkedHashMap<String, String?>()
        @Volatile var refuses: (String) -> Boolean = { false }
        private fun key(a: CredentialAttributes) = a.serviceName.substringAfter("— ")
        @Synchronized override fun get(attributes: CredentialAttributes): Credentials? = key(attributes).let { k -> if (k in waiting) waiting[k] else held[k] }?.let { Credentials(null, it) }
        @Synchronized override fun set(attributes: CredentialAttributes, credentials: Credentials?) { key(attributes).let { waiting.remove(it); waiting[it] = credentials?.getPasswordAsString() } }
        @Synchronized fun land() { waiting.forEach { (k, v) -> if (!refuses(k)) { order += k; if (v == null) held.remove(k) else held[k] = v } }; waiting.clear() }
        fun accounts() = Accounts(BoundedVault(IdeVault({ this }, OS.macOS), 2_000) { Thread(it).start() })
    }

    @Test(timeout = 20_000)
    fun `a sign-in is stored whole, and the entry it replaces goes last`() {
        val rows = listOf(null, "me", "OCTO").map { before ->
            val store = QueuedStore(); val a = store.accounts(); before?.let { a.save("github.com", it, Tokens("b", "rb")) }; store.land(); store.order.clear()
            val old = before?.let { "account " + a.row("github.com", it)!!.id }
            a.save("github.com", "octo", Tokens("n", "rn")); store.land()
            "$before: signed in ${a.held("github.com")}, entries ${store.held.size}, in order ${store.order.map { if (it == old) "old" else "new" }}"
        }
        assertEquals(listOf("null: signed in [octo], entries 1, in order [new]", "me: signed in [octo, me], entries 2, in order [new]",
            "OCTO: signed in [octo], entries 1, in order [new, old]").joinToString("\n"), rows.joinToString("\n"))
    }

    @Test(timeout = 30_000)
    fun `sign-ins and Sign outs at once leave every account whole or absent, no entry without its account`() {
        val odd = (1..60).mapNotNull { round ->
            val store = QueuedStore(); val a = store.accounts(); a.save("github.com", "me", Tokens("m", "rm")); val me = a.row("github.com")!!.id; val go = CountDownLatch(1)
            val steps = listOf<() -> Any?>({ a.save("github.com", "octo", Tokens("o", "ro")) }, { a.signOut("github.com", "me") }, { a.save("github.com", "work", Tokens("w", "rw")) },
                { a.signOut("github.com", "octo") }, { a.renewed(me, Tokens("m2", "rm2")) }, { store.land() })
            steps.map { java.util.concurrent.CompletableFuture.runAsync({ go.await(); it() }, { r -> Thread(r).start() }) }.also { go.countDown() }.forEach { it.get(5, TimeUnit.SECONDS) }
            store.land()
            val held = a.held("github.com")
            "round $round: $held, entries ${store.held.size}".takeIf { "work" !in held || "me" in held || held.size != store.held.size || held.any { a.tokens("github.com", it) == null } }
        }
        assertEquals(emptyList<String>(), odd)
    }

    @Test(timeout = 10_000)
    fun `two saves of one entry at once end with the later one`() {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        val slow = object : Vault { override fun get(key: String) = map[key]; override fun set(key: String, value: String?) { Thread.sleep(300); map[key] = value!! } }
        val vault = BoundedVault(slow, timeoutMs = 5_000) { Thread(it).start() }
        val first = Thread { vault.set("k", "first") }.apply { start() }; Thread.sleep(100)
        vault.set("k", "later"); first.join()
        assertEquals("later", map["k"])
    }

    @Test(timeout = 20_000)
    fun `a read after a save never gives what a read begun before it found`() {
        val release = CountDownLatch(1); val began = CountDownLatch(1); val first = java.util.concurrent.atomic.AtomicBoolean(true)
        val map = java.util.concurrent.ConcurrentHashMap(mapOf("k" to "old"))
        val vault = BoundedVault(object : Vault {
            override fun get(key: String): String? = map[key].also { if (first.getAndSet(false)) { began.countDown(); release.await() } }
            override fun set(key: String, value: String?) { map[key] = value!! }
        }, timeoutMs = 5_000) { Thread(it).start() }
        try {
            val before = java.util.concurrent.CompletableFuture.supplyAsync { vault.get("k") }; began.await()
            vault.set("k", "new")
            assertEquals("new", java.util.concurrent.CompletableFuture.supplyAsync { vault.get("k") }.let { runCatching { it.get(1, TimeUnit.SECONDS) }.getOrElse { "waits on the old read" } })
            release.countDown(); before.get()
        } finally { release.countDown() }
        // nor what one just ended found: many in a row, as a load's reads are
        val quick = BoundedVault(object : Vault { override fun get(key: String) = map[key]; override fun set(key: String, value: String?) { map[key] = value!! } }, timeoutMs = 5_000) { Thread(it).start() }
        assertEquals(0, (1..500).count { n -> quick.set("k", "$n"); quick.get("k") != "$n" })
    }

    @Test(timeout = 20_000)
    fun `a keychain read that hangs for one account holds no other's sign-in, nor a Sign out`() {
        val release = CountDownLatch(1); val map = MapVault(); var stuck = ""
        val a = Accounts(BoundedVault(object : Vault by map { override fun get(key: String): String? { if (stuck.isNotEmpty() && stuck in key) release.await(); return map.get(key) } }, timeoutMs = 5_000) { Thread(it).start() })
        a.save("github.com", "octo", Tokens("o", "ro")); stuck = a.row("github.com", "octo")!!.id
        try {
            Thread { runCatching { a.tokens("github.com", "octo") } }.start(); Thread.sleep(300)
            val b = java.util.concurrent.CompletableFuture.supplyAsync { a.save("github.com", "lab", Tokens("l", "rl")); a.signOut("github.com", "octo"); "${a.held("github.com")} ${a.tokens("github.com", "lab")?.access}" }
            assertEquals("[lab] l", runCatching { b.get(1, TimeUnit.SECONDS) }.getOrNull())
        } finally { release.countDown() }
    }

    @Test(timeout = 20_000)
    fun `a sign-in the keychain didn't save is said from the next read of it until a list showed it, and nothing else is`() {
        fun read(a: Accounts, remembered: String? = null) = ownAccount("github.com", a, remembered)?.let { it.unkept ?: "${it.login}${if (it.tokens == null) " without its pair" else ""}" } ?: "nobody"
        val all = { _: String -> true }
        val rows = listOf<Triple<String, String?, (QueuedStore, Accounts) -> String>>(
            Triple("saved", null) { s, a -> s.land(); read(a) },
            Triple("refused, nobody before", null) { s, a -> s.refuses = all; "${read(a)} | ".also { s.land() } + "${read(a)} | ".also { a.said("github.com", "octo") } + read(a) },
            Triple("refused, me before", "me") { s, a -> s.refuses = all; s.land(); "${read(a, "octo")} | ${read(a)}" },
            Triple("refused, a repository of another account", null) { s, a -> s.refuses = all; s.land(); "${read(a, "work")} | ${read(a, "octo")}" },
            Triple("signed out here", null) { s, a -> s.land(); a.signOut("github.com", "octo"); s.land(); read(a) },
            Triple("its renewal refused by the host", null) { s, a -> s.land(); a.endIf(a.row("github.com", "octo")!!, Tokens("n", "rn")); s.land(); read(a) },
            Triple("renewed", null) { s, a -> s.land(); a.renewed(a.row("github.com", "octo")!!.id, Tokens("n2", "rn2")); s.land(); read(a) },
            Triple("another signed in after", null) { s, a -> s.land(); a.save("github.com", "work", Tokens("w", "rw")); s.land(); "${read(a)} | ${read(a, "octo")}" },
        ).map { (name, before, then) -> val s = QueuedStore(); val a = s.accounts(); before?.let { a.save("github.com", it, Tokens("b", "rb")); s.land() }; a.save("github.com", "octo", Tokens("n", "rn")); "$name: ${then(s, a)}" }
        val said = "Your keychain didn't keep your sign-in as octo"
        assertEquals(listOf("saved: octo", "refused, nobody before: octo | $said | octo without its pair", "refused, me before: $said | me",
            "refused, a repository of another account: nobody | $said", "signed out here: nobody",
            "its renewal refused by the host: octo without its pair", "renewed: octo", "another signed in after: work | octo").joinToString("\n"), rows.joinToString("\n"))
    }

    @Test
    fun `a keychain read right after another asks again, never taking the answer of the one just over`() {
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val vault = BoundedVault(object : Vault { override fun get(key: String) = "${asked.incrementAndGet()}"; override fun set(key: String, value: String?) = Unit })
        assertEquals(emptyList<Int>(), (1..20_000).filter { vault.get("k") != "$it" }.take(5))
    }

    /** What the screens say of each host is what its own sign-in asks for and its own page does (both pages seen). */
    @Test
    fun `each host's sign-in says the scopes it asks for and whether its page picks the account`() =
        assertEquals(listOf("GitHub [repo read:org] true", "GitLab [api] false"), listOf(GitHubKind.signInApp, GitLabKind.signInApp).map { DeviceFlow(it, Accounts(MapVault())) }.map { "${it.hostName} [${it.scope}] ${it.picksAccount}" })

    /** Written out, as one wrong character shows only as "The code ran out": a failed poll is asked again until then. */
    @Test
    fun `each host's sign-in app, letter for letter`() = assertEquals(listOf(
        listOf("github.com", "GitHub", "https://github.com", "https://api.github.com", "/login/device/code", "/login/oauth/access_token",
            "Ov23liJhGEuX2IddUX2Y", "repo read:org", "login", "https://github.com/settings/applications", "true"),
        listOf("gitlab.com", "GitLab", "https://gitlab.com", "https://gitlab.com/api/v4", "/oauth/authorize_device", "/oauth/token",
            "b6b70d7c0d4360015f8e14d73c2c3acb3f7507411a36f4848f55ecf697042922", "api", "username", "https://gitlab.com/-/user_settings/applications", "false")),
        listOf(GitHubKind.signInApp, GitLabKind.signInApp).map { listOf(it.server, it.hostName, it.site, it.api, it.codePath, it.tokenPath, it.clientId, it.scope, it.loginField, it.accessPage, "${it.picksAccount}") })
}

/** [ownAccount] by the app of the kind that signs in to [server], as each kind asks it. */
internal fun ownAccount(server: String, accounts: Accounts = Accounts.ide, remembered: String? = null): OwnAccount? =
    listOf(GitHubKind, GitLabKind).firstNotNullOfOrNull { it.appOn(server) }.let { app -> ownAccount(server, { pair -> app?.let { DeviceFlow(it, accounts).renewal(pair) } ?: Renewal.Refused }, accounts, remembered) }
