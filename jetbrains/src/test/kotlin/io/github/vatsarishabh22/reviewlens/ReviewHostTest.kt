package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*
import io.github.vatsarishabh22.reviewlens.host.github.*
import io.github.vatsarishabh22.reviewlens.services.*
import io.github.vatsarishabh22.reviewlens.ui.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Which host a checkout talks to, from `origin`'s URL (spec/gitlab.md, "Picking the host"), and fetching a review's head. */
class ReviewHostTest {
    @Test
    fun `GitHub, which claims every server, is the last kind asked`() = assertSame(GitHubKind, ReviewHosts.kinds.last())

    @Test
    fun `a pick carries the claiming kind's unit, whatever its connect put in, signed in or not`() {
        fun kind(u: ReviewUnit) = object : HostKind {
            override val unit = u
            override fun claims(server: String) = server == "gitlab.com" || u == ReviewUnit.PR
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?) = Pick(null)
        }
        val kinds = listOf(kind(ReviewUnit.MR), kind(ReviewUnit.PR))
        assertEquals(ReviewUnit.MR, ReviewHosts.connect(kinds, "gitlab.com") { Pick(null) }.unit)
        assertEquals(ReviewUnit.PR, ReviewHosts.connect(kinds, "github.com") { Pick(null, unit = ReviewUnit.MR) }.unit)
        assertEquals("no kind claims: GitHub's words", ReviewUnit.PR, ReviewHosts.connect(kinds.take(1), "example.org") { error("never asked") }.unit)
    }

    // its own client: the IDE's needs a running IDE, which this plain test doesn't start
    private val github = GitHubClient(GitHubApi("github.com", "", http = java.net.http.HttpClient.newHttpClient()), GitHubRepo("acme", "shop"))

    // Every "GitHub" the UI shows comes from the host's name (another host's name must show through); before any host is picked the text stays neutral.
    @Test
    fun `the UI says the picked host's name, and a neutral word before one is picked`() {
        assertEquals("GitHub", github.name)
        assertEquals("your code host", ReviewHosts.nameOf(null))
        assertEquals("on GitLab", CommentLook.POSTED.label("GitLab"))
        assertEquals("GitLab sync failed · kept on this laptop", HostViewed.Status.FAILED.text("GitLab"))
    }

    @Test
    fun `the host in every remote URL shape as written, SSH ones marked so an alias can be resolved`() {
        assertEquals(RemoteHost("github.com", false), remoteHost("https://github.com/acme/shop.git"))
        assertEquals(RemoteHost("GitHub.com", false), remoteHost("https://GitHub.com/acme/shop.git"))
        assertEquals(RemoteHost("GITHUB.COM", true), remoteHost("git@GITHUB.COM:acme/shop.git"))
        assertEquals(RemoteHost("github.example.com", false), remoteHost("https://token@github.example.com:8443/acme/shop"))
        assertEquals(RemoteHost("github.com", true), remoteHost("ssh://git@github.com:22/acme/shop.git"))
        assertEquals(RemoteHost("github.com", true), remoteHost("git@github.com:acme/shop.git"))
        assertEquals(RemoteHost("github-personal", true), remoteHost("git@github-personal:acme/shop.git"))
        listOf("/srv/git/shop.git", "../origin.git", "file:///srv/git/shop.git", "C:/repos/shop").forEach { assertNull(it, remoteHost(it)) }
    }

    @Test
    fun `the repository path in every remote URL shape`() {
        listOf("https://github.com/acme/shop.git", "https://token@github.example.com:8443/acme/shop", "ssh://git@github.com:22/acme/shop.git/",
            "git@github.com:acme/shop.git", "git@github-personal:acme/shop").forEach { assertEquals(it, "acme/shop", remotePath(it)) }
        assertEquals("group/sub/app", remotePath("https://gitlab.com/group/sub/app.git"))
        listOf("/srv/git/shop.git", "file:///srv/git/shop.git", "C:/repos/shop").forEach { assertNull(it, remotePath(it)) }
    }

    @Test
    fun `remotes are git remote -v's fetch URLs with their markers, a dotted name kept whole, a marker without a remote dropped`() {
        val urls = "origin\tgit@github.com:me/shop.git (fetch)\norigin\tgit@github.com:me/push.git (push)\nmy.fork\thttps://github.com/x/shop (fetch)\nmy.fork\thttps://github.com/x/shop (push)\n"
        val markers = "remote.my.fork.gh-resolved base\nremote.ghost.gh-resolved base\n"
        assertEquals(listOf(Remote("my.fork", "https://github.com/x/shop", "base"), Remote("origin", "git@github.com:me/shop.git")), parseRemotes(urls, markers))
        assertEquals(emptyList<Remote>(), parseRemotes("", ""))
        assertEquals("a partial clone's filter after (fetch), measured", listOf(Remote("origin", "https://github.com/x/shop")),
            parseRemotes("origin\thttps://github.com/x/shop (fetch) [blob:none]\norigin\thttps://github.com/x/shop (push)\n", ""))
    }

    /** gh reads a remote's URL as git uses it, measured: `gh:cli/cli` under `url."https://github.com/".insteadOf gh:` is cli/cli. */
    @Test
    fun `a remote's URL is read with insteadOf applied, as gh reads it`() {
        val dir = Files.createTempDirectory("review-lens-insteadof")
        fun git(vararg args: String) = check(ProcessBuilder("git", *args).directory(dir.toFile()).start().waitFor() == 0)
        git("init", "-q"); git("config", "url.https://github.com/.insteadOf", "gh:"); git("remote", "add", "origin", "gh:acme/shop")
        val client = GitClient(dir)
        assertEquals(listOf(Remote("origin", "https://github.com/acme/shop")), parseRemotes(client.remoteUrls(), client.remoteMarkers()))
    }

    /** gh 2.103.3's pick, measured in a scratch checkout (release log 2026-11-26). */
    @Test
    fun `the repository is the one gh would pick`() {
        fun r(name: String, repo: String, resolved: String? = null) = Remote(name, "https://github.com/$repo.git", resolved)
        assertEquals(GitHubRepo("b", "b"), ghDefaultRepo(listOf(r("github", "b/b"), r("origin", "a/a"))))
        assertEquals(GitHubRepo("c", "c"), ghDefaultRepo(listOf(r("github", "b/b"), r("origin", "a/a"), r("upstream", "c/c"))))
        assertEquals(GitHubRepo("a", "a"), ghDefaultRepo(listOf(r("origin", "a/a"), r("zeta", "b/b"))))
        assertEquals(GitHubRepo("c", "c"), ghDefaultRepo(listOf(r("alpha", "c/c"), r("zeta", "b/b"))))
        assertEquals("set-default wins: base names its remote", GitHubRepo("b", "b"), ghDefaultRepo(listOf(r("fork", "b/b", "base"), r("upstream", "c/c"))))
        assertEquals("or the repository itself", GitHubRepo("d", "d"), ghDefaultRepo(listOf(r("origin", "a/a", "d/d"), r("upstream", "c/c"))))
        assertEquals("with its host, as gh reads one (measured)", GitHubRepo("d", "d"), ghDefaultRepo(listOf(r("origin", "a/a", "github.com/d/d"))))
        assertEquals("a name in any case, measured", GitHubRepo("c", "c"), ghDefaultRepo(listOf(r("origin", "a/a"), r("Upstream", "c/c"))))
        assertEquals("two markers: the higher-ranked remote's, measured", GitHubRepo("c", "c"), ghDefaultRepo(listOf(r("origin", "a/a", "a/a"), r("upstream", "b/b", "c/c"))))
        assertNull(ghDefaultRepo(listOf(Remote("origin", "/srv/git/shop.git"))))
        assertNull("a GitLab subgroup path is no GitHub repository", ghDefaultRepo(listOf(Remote("origin", "https://gitlab.com/group/sub/app.git"))))
    }

    /** ssh matches a `Host` alias in its case (measured: `ssh -G GitHub-Work` gave github.com, `github-work` itself). */
    @Test
    fun `an SSH alias is resolved as written, and any host compared in lower case, as gh reads it`() {
        val ssh = { alias: String -> if (alias == "GitHub-Work") "github.com" else alias } // ssh -G, case-sensitive
        assertEquals("github.com", resolvedHost(remoteHost("git@GitHub-Work:acme/shop.git")!!, ssh))
        assertEquals("github.com", resolvedHost(remoteHost("git@GITHUB.COM:acme/shop.git")!!, ssh))
        assertEquals("github.com", resolvedHost(remoteHost("https://GitHub.com/acme/shop.git")!!, ssh))
        assertEquals("an unknown alias, lowered", "github-work", resolvedHost(remoteHost("git@github-WORK:acme/shop.git")!!, ssh))
    }

    @Test
    fun `GitHub's SSH over port 443 is github_com, other hosts stay as they are`() {
        assertEquals("github.com", sshHost("ssh.github.com"))
        assertEquals("GitLab's SSH over 443 is gitlab.com", "gitlab.com", sshHost("altssh.gitlab.com"))
        assertEquals("github.example.com", sshHost("github.example.com"))
    }

    @Test
    fun `a gh too old for auth token is told apart from one with no account`() {
        val old = "Update gh to 2.17 or later to reach GitHub"
        assertEquals(old, GitHubKind.noTokenWhy(CliException("unknown flag: --hostname"))) // an unknown subcommand given --hostname, measured on gh 2.103
        assertEquals(old, GitHubKind.noTokenWhy(CliException("unknown command \"token\" for \"gh auth\"")))
        assertEquals("gh didn't answer in 10 s; check for a keychain prompt", GitHubKind.noTokenWhy(CliException("gh didn't answer in 10 s", timedOut = true)))
        assertEquals("no account: sign in", null, GitHubKind.noTokenWhy(CliException("no oauth token found for github.com")))
    }

    @Test
    fun `gh is asked for an account's token by name, and its plain token only when it is that account`() {
        val git = GitClient(Files.createTempDirectory("review-lens-gh"))
        val asked = mutableListOf<Pair<List<String>, Int>>()
        var checks = 0
        // gh answering by name with [named], else refusing with [refuse]; its plain token [plain], which GitHub says is [whose]'s
        fun gh(login: String?, refuse: String = "", named: String = "", plain: String = "", whose: () -> String? = { null }, timedOut: Boolean = false) =
            GhToken(git, "github.com", login, { args, ms ->
                asked += args to ms
                if ("--user" in args) named.ifEmpty { throw CliException(refuse, timedOut = timedOut) } else plain
            }, { _, _ -> checks++; whose() })
        assertEquals("tok-a", gh("Vats", named = "tok-a").token(30_000))
        assertEquals(listOf("auth", "token", "--hostname", "github.com", "--user", "Vats") to 10_000, asked.single()) // exact case (measured)
        assertEquals("asked by name: no check", 0, checks)
        // gh before 2.40, a GH_TOKEN (measured on 2.103: --user ignores it), an account gh doesn't hold: the plain token, checked
        assertEquals("tok-b", gh("Vats", "unknown flag: --user", plain = "tok-b", whose = { "vats" }).token(30_000))
        assertEquals(listOf("auth", "token", "--hostname", "github.com"), asked.last().first)
        assertNull("another account's token is none: the card, never posting as it",
            gh("Vats", "no oauth token found for github.com account Vats", plain = "tok-c", whose = { "Work" }).token(30_000))
        checks = 0
        assertNull("the last answer is kept: no second check", gh("Vats", "unknown flag: --user", plain = "tok-c").token(30_000))
        assertEquals(0, checks)
        // tok-Aa and tok-BB have one hashCode: the answer is kept by the token itself
        assertEquals("tok-Aa".hashCode(), "tok-BB".hashCode())
        assertEquals("tok-Aa", gh("Vats", "unknown flag: --user", plain = "tok-Aa", whose = { "Vats" }).token(30_000))
        assertNull(gh("Vats", "unknown flag: --user", plain = "tok-BB", whose = { "Work" }).token(30_000))
        assertNull("a 401 on the check: a dead token, none",
            gh("Vats", "unknown flag: --user", plain = "tok-d", whose = { throw CliException("Bad credentials", refused = true) }).token(30_000))
        assertEquals("not a 401 (a 403, a rate limit): said, never read as dead",
            "Couldn't tell which account gh's token is: API rate limit exceeded",
            assertThrows(UncheckedAccount::class.java) { gh("Vats", "unknown flag: --user", plain = "tok-e", whose = { throw CliException("API rate limit exceeded") }).token(30_000) }.message)
        assertEquals("Couldn't tell which account gh's token is: GitHub's answer named no account",
            assertThrows(UncheckedAccount::class.java) { gh("Vats", "unknown flag: --user", plain = "tok-f").token(30_000) }.message)
        asked.clear()
        assertThrows("a stuck gh is not asked again", CliException::class.java) { gh("Vats", "gh didn't answer in 10 s", timedOut = true).token(30_000) }
        assertEquals(1, asked.size)
        assertEquals("renewal: gh's by-name token is the refused one, so the plain token, checked",
            "tok-h", gh("Vats", named = "tok-dead", plain = "tok-h", whose = { "Vats" }).renewed("tok-dead", 30_000))
        checks = 0
        assertNull("renewal: the plain token is the refused one too, so none, GitHub not asked",
            gh("Vats", "unknown flag: --user", plain = "tok-dead2", whose = { "Vats" }).renewed("tok-dead2", 30_000))
        assertEquals(0, checks)
        asked.clear()
        assertEquals("no login: gh's active account, as before", "tok-i", gh(null, plain = "tok-i").token(30_000))
        assertEquals("its whole limit, no rounding", listOf("auth", "token", "--hostname", "github.com") to 10_000, asked.single())
        assertEquals(listOf("auth", "token", "--hostname", "github.com") to 3_000, asked.also { gh(null, plain = "x").token(3_000) }.last())
    }

    @Test
    fun `whose token it is comes from GitHub's user read, through the real transport`() {
        fun answer(status: Int, body: String): Result<String?> {
            val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { x -> x.sendResponseHeaders(status, body.length.toLong()); x.responseBody.use { it.write(body.toByteArray()) } }
                start()
            }
            try {
                val api = GitHubApi("github.com", "t", rest = "http://127.0.0.1:${server.address.port}", http = java.net.http.HttpClient.newHttpClient())
                return runCatching { GhToken.loginOf(api, 5_000) }
            } finally { server.stop(0) }
        }
        assertEquals("vatsarishabh22", answer(200, """{"login":"vatsarishabh22","id":1}""").getOrThrow())
        assertTrue("a 401 is a dead token", (answer(401, """{"message":"Bad credentials"}""").exceptionOrNull() as CliException).refused)
        assertFalse("a 403 is not", (answer(403, """{"message":"API rate limit exceeded"}""").exceptionOrNull() as CliException).refused)
        assertNull("no login named", answer(200, """{"id":1}""").getOrThrow())
        assertNull("not an object", answer(200, "[1]").getOrThrow())
    }

    @Test
    fun `a failed check of gh's token is said with no card, another account's token offers the card`() {
        val git = GitClient(Files.createTempDirectory("review-lens-gh"))
        fun pick(source: TokenSource) = GitHubKind.connect(git, "github.com", emptyList(), list = true, null, { null }) { source }
        fun source(read: () -> String?) = object : TokenSource {
            override fun token(timeoutMs: Int) = read()
            override fun renewed(refused: String, timeoutMs: Int) = read()
        }
        val unchecked = pick(source { throw UncheckedAccount("Couldn't tell which account gh's token is: GitHub didn't answer in 3 s") })
        assertEquals(listOf(null, null, "Couldn't tell which account gh's token is: GitHub didn't answer in 3 s"), listOf(unchecked.host, unchecked.signIn, unchecked.why))
        val none = pick(source { null })
        assertEquals(listOf(null, "github.com", null), listOf(none.host, none.signIn, none.why))
    }

    @Test
    fun `a call that needs the host says why there is none, sign in only when nothing else is known`() {
        assertEquals("Update gh to 2.17 or later to reach GitHub", noHost("Update gh to 2.17 or later to reach GitHub").message)
        assertEquals("Sign in to this repository's host", noHost(null).message)
    }

    @Test
    fun `account_json is read only for origin's server, and a list never replaces it`() {
        val dir = Files.createTempDirectory("review-lens-account")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        val file = AccountFile(GitClient(dir))
        val path = dir.resolve(".git/review-lens/account.json")
        assertNull("nothing yet", file.login("github.com"))
        assertTrue(file.rememberIfNone("github.com", "Octo"))
        assertEquals("as the host spells it, server in any case", "Octo", file.login("GitHub.com"))
        assertFalse("a list never replaces it", file.rememberIfNone("github.com", "work"))
        assertEquals("Octo", file.login("github.com"))
        assertNull("another server: origin moved", file.login("gitlab.com"))
        for (text in listOf("", "{", "[1]", """{"server":"github.com","login":""}""", """{"server":"github.com"}""")) {
            Files.writeString(path, text)
            assertNull("read as nothing remembered: $text", file.login("github.com"))
        }
        assertTrue("so the next list writes it", file.rememberIfNone("github.com", "Octo"))
        assertFalse("a blank login is never written", AccountFile(GitClient(dir)).also { Files.delete(path) }.rememberIfNone("github.com", " "))
    }

    @Test
    fun `a server Review Lens can't sign in to names the remembered account gh doesn't hold, and a gh that couldn't be asked is said, never that`() {
        val dir = Files.createTempDirectory("review-lens-account")
        for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "https://example.invalid/me/shop.git"))) check(ProcessBuilder(c).directory(dir.toFile()).start().waitFor() == 0)
        val git = GitClient(dir)
        fun pick(server: String = "example.invalid", token: () -> String?) = GitHubKind.connect(git, server, emptyList(), list = true, remembered = "octo", ownRead = { null }) {
            object : TokenSource { override fun token(timeoutMs: Int) = token(); override fun renewed(refused: String, timeoutMs: Int): String? = null }
        }
        // gh holds no account there: no host, and the note names the account
        assertEquals(listOf(null, "octo", "octo isn't signed in to gh: sign in with gh auth login"), pick { null }.let { listOf(it.host, it.remembered, it.why) })
        // gh stuck on a keychain prompt, or not installed: said as such, and no card names octo as signed out, on github.com too
        assertEquals(listOf("gh didn't answer in 10 s; check for a keychain prompt", null, "octo"), pick("github.com") { throw CliException("gh didn't answer in 10 s", timedOut = true) }.let { listOf(it.why, it.signIn, it.remembered) })
        assertEquals("a clean empty answer on github.com is signed out: the card", "github.com", pick("github.com") { null }.signIn)
        assertEquals("Install gh and sign in (gh auth login)", pick { throw CliException("Cannot run program \"gh\": error=2") }.why)
        // glab the same on gitlab.com: stuck with an account remembered is said, never the card naming it signed out
        val stuck = io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(git, "gitlab.com", "octo", { null }) {
            object : TokenSource { override fun token(timeoutMs: Int): String? = throw CliException("glab didn't answer in 10 s", timedOut = true); override fun renewed(refused: String, timeoutMs: Int): String? = null }
        }
        assertEquals(listOf(null, "octo"), listOf(stuck.signIn, stuck.remembered))
    }

    @Test
    fun `a pick made before the file is no longer used once a list remembers the account, so the next call picks as it`() {
        val dir = Files.createTempDirectory("review-lens-account")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        val git = GitClient(dir)
        try {
            ReviewHosts.picked[git.root] = Pick(github, unit = ReviewUnit.MR)
            assertEquals("before: the pick is current", github, ReviewHosts.current(git)?.host)
            ReviewHosts.remember(git, "github.com", "octo")
            assertEquals("made as nobody, now the file names octo: not used", null, ReviewHosts.current(git))
            assertEquals("kept for its kind's words", ReviewUnit.MR, ReviewHosts.unitOf(git))
            ReviewHosts.picked[git.root] = Pick(github, remembered = "octo")
            ReviewHosts.remember(git, "github.com", "work")
            assertEquals("already remembered: the pick stands", github, ReviewHosts.current(git)?.host)
        } finally { ReviewHosts.picked.remove(git.root) }
    }

    @Test
    fun `a list writes who it was read as only while none is remembered, and lists nothing as another account`() {
        val dir = Files.createTempDirectory("review-lens-list")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        fun reads(viewer: String?) = object : ReviewHost by github { override fun openPullRequests() = OpenReviews(emptyList(), viewer = viewer) }
        fun listed(pick: Pick): String {
            val written = mutableListOf<String>()
            val l = ReviewTargets(GitClient(dir), { pick }, remember = { server, login -> written += "$server $login" }, held = { _, _, _ -> emptyList() }).list()
            return "branches ${l.branchesOnly}, card ${l.signIn}, names ${l.remembered} in ${l.repository}, why ${l.why}, row ${l.viewer}, written $written"
        }
        assertEquals(listOf(
            "branches false, card null, names null in null, why null, row me, written [github.com me]",
            "branches false, card null, names null in null, why null, row null, written []",
            "branches false, card null, names me in null, why null, row Me, written []",
            "branches true, card gitlab.com, names me in acme/shop, why null, row work, written []",
            "branches true, card null, names me in acme/shop, why glab is signed in as work, not me: sign in as me with glab auth login, row work, written []",
            "branches true, card null, names me in acme/shop, why Couldn't tell which account GitHub listed this repository as, row null, written []",
        ), listOf(
            listed(Pick(reads("me"), cli = "gh")),
            listed(Pick(reads(null), cli = "gh")),
            listed(Pick(reads("Me"), cli = "gh", remembered = "me")),
            listed(Pick(reads("work"), cli = "glab", signIn = "gitlab.com", remembered = "me")),
            listed(Pick(reads("work"), cli = "glab", remembered = "me")),
            listed(Pick(reads(null), cli = "gh", remembered = "me")),
        ))
    }

    @Test
    fun `an ssh config alias names its real host`() {
        assertEquals("github.com", parseSshHostname("user git\nhostname github.com\nport 22\n"))
        assertNull(parseSshHostname("user git\nport 22\n"))
    }

    @Test
    fun `a checkout whose origin is a local path has no host, so the list shows branches`() {
        val dir = Files.createTempDirectory("review-lens-host")
        fun git(vararg args: String) = check(ProcessBuilder("git", *args).directory(dir.toFile()).start().waitFor() == 0)
        git("init", "-q"); git("remote", "add", "origin", "/srv/git/shop.git")
        assertNull(ReviewHosts.forList(GitClient(dir)).host)
    }

    @Test
    fun `a host that can't list its PRs says its own reason over the branches`() {
        val dir = Files.createTempDirectory("review-lens-list")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        val refused = object : ReviewHost by github { override fun openPullRequests() = throw CliException("Bad credentials") }
        val listing = ReviewTargets(GitClient(dir), pick = { Pick(refused) }, held = { _, _, _ -> emptyList() }).list()
        assertTrue(listing.branchesOnly)
        assertEquals("Bad credentials", listing.why)
    }

    @Test
    fun `the list says who it was read as, and through which tool`() {
        val dir = Files.createTempDirectory("review-lens-list")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        val reads = object : ReviewHost by github { override fun openPullRequests() = OpenReviews(emptyList(), viewer = "me") }
        fun listed(pick: Pick) = ReviewTargets(GitClient(dir), pick = { pick }, held = { _, _, _ -> emptyList() }).list().let { "viewer ${it.viewer}, cli ${it.cli}, account ${it.account}" }
        assertEquals("viewer me, cli gh, account null", listed(Pick(reads, cli = "gh")))
        assertEquals("viewer me, cli null, account me", listed(Pick(reads, account = "me")))
        assertEquals("a list that failed names nobody", "viewer null, cli null, account null",
            listed(Pick(object : ReviewHost by github { override fun openPullRequests() = throw CliException("offline") }, cli = "gh")))
    }

    @Test
    fun `a refusal on Review Lens's own account loads once more, whole, from a new pick`() {
        val dir = Files.createTempDirectory("review-lens-list")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        val refused = object : ReviewHost by github { override fun openPullRequests() = throw CliException("Bad credentials", refused = true) }
        val works = object : ReviewHost by github { override fun openPullRequests() = OpenReviews(emptyList()) }
        fun listed(again: Pick): String {
            var picks = 0
            val l = ReviewTargets(GitClient(dir), pick = { if (picks++ == 0) Pick(refused, signIn = "github.com", account = "me") else again }, held = { _, _, _ -> emptyList() }).list()
            return "picks $picks, branches ${l.branchesOnly}, card ${l.signIn}, account ${l.account}, host ${l.host != null}, why ${l.why}"
        }
        // gone: the card names the account, alone (no note, no "Reviewing as")
        assertEquals("picks 2, branches true, card github.com, account me, host false, why null", listed(Pick(null, signIn = "github.com", account = "me")))
        // kept and refused again (the renewal got no answer): the reason, no card
        assertEquals("picks 2, branches true, card null, account me, host true, why Bad credentials", listed(Pick(refused, signIn = "github.com", account = "me")))
        // renewed meanwhile: it lists
        assertEquals("picks 2, branches false, card null, account me, host true, why null", listed(Pick(works, signIn = "github.com", account = "me")))
        // gh's token refused: one load, the card alone
        var picks = 0
        val l = ReviewTargets(GitClient(dir), pick = { picks++; Pick(refused, signIn = "github.com") }, held = { _, _, _ -> emptyList() }).list()
        assertEquals("1 github.com null null", "$picks ${l.signIn} ${l.account} ${l.why}")
    }

    @Test
    fun `a review keeps its account while loaded, starting or restoring, so Sign out waits`() {
        val rows = listOf(false, true).flatMap { loaded -> (listOf<ReviewService.Ending?>(null) + ReviewService.Ending.entries).map { e -> "${if (loaded) "loaded" else "none"} ${e ?: "idle"} -> ${ReviewService.reviewing(loaded, e)}" } }
        assertEquals(listOf("none idle -> false", "none LOADING -> true", "none SWITCHING -> true", "none POSTING -> false", "none EXITING -> false", "none ACCOUNT -> false",
            "loaded idle -> true", "loaded LOADING -> true", "loaded SWITCHING -> true", "loaded POSTING -> true", "loaded EXITING -> true", "loaded ACCOUNT -> true"), rows)
    }

    @Test
    fun `the account menu signs out only Review Lens's own sign-in, greyed while an open project reviews`() {
        val rows = listOf(null, "gh", "glab").flatMap { cli -> listOf(null, "shop").map { r ->
            io.github.vatsarishabh22.reviewlens.ui.AccountRow.accountItem("me", cli, r).let { (text, on) -> "${cli ?: "own"} ${r ?: "idle"} -> $text ${if (on) "[on]" else "[off]"}" } } }
        assertEquals(listOf(
            "own idle -> Sign out of me [on]",
            "own shop -> Sign out of me (exit the review in shop first) [off]",
            "gh idle -> me is gh's sign-in: sign out with gh auth logout [off]",
            "gh shop -> me is gh's sign-in: sign out with gh auth logout [off]",
            "glab idle -> me is glab's sign-in: sign out with glab auth logout [off]",
            "glab shop -> me is glab's sign-in: sign out with glab auth logout [off]",
        ), rows)
    }

    @Test
    fun `a review's head is fetched from the host's ref into its own private ref`() {
        val origin = Files.createTempDirectory("review-lens-origin")
        val work = Files.createTempDirectory("review-lens-work")
        fun git(dir: java.nio.file.Path, vararg args: String) =
            ProcessBuilder("git", "-c", "user.name=t", "-c", "user.email=t@t", *args).directory(dir.toFile()).start().let { p ->
                p.inputStream.bufferedReader().readText().trim().also { check(p.waitFor() == 0) { args.joinToString(" ") } }
            }
        git(origin, "init", "-q", "-b", "main"); git(origin, "commit", "-q", "--allow-empty", "-m", "base")
        git(origin, "commit", "-q", "--allow-empty", "-m", "pr")
        val head = git(origin, "rev-parse", "HEAD")
        git(origin, "update-ref", "refs/pull/7/head", head); git(origin, "reset", "-q", "--hard", "HEAD~1")
        git(work, "init", "-q"); git(work, "remote", "add", "origin", origin.toString())
        val ref = GitClient(work).fetchReview(github.headRef(7), "pr-7", "main")
        assertEquals("refs/review-lens/pr-7", ref)
        assertEquals(head, git(work, "rev-parse", ref))
    }
}
