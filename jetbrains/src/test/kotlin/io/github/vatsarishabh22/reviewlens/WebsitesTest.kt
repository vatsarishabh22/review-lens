package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import io.github.vatsarishabh22.reviewlens.host.signin.ServerKinds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** A project on two websites or more (spec/gitlab.md, Setting up a project), and what each checkout remembers of each website (spec/README.md, One writer per store). */
class WebsitesTest {
    private val dir = Files.createTempDirectory("rl-websites").also { d -> check(ProcessBuilder("git", "init", "-q").directory(d.toFile()).start().waitFor() == 0) }
    private val git = GitClient(dir)
    private val kinds = ReviewHosts.kinds
    private val state = dir.resolve(".git/review-lens")
    /** Who each server was connected as, in order: none while the question stands. */
    private val connected = mutableListOf<String>()
    /** How often a provider was asked whether a server is its own, which may run its tool. */
    private var askedKnown = 0

    private val asks = ReviewHosts.askServer; private val said = ReviewHosts.serverKinds
    /** The servers asked what they run, signed out: none answers. */
    private val probed = mutableListOf<String>()
    @org.junit.Before fun offline() { ReviewHosts.askServer = { s, _ -> probed += s; null }; ReviewHosts.serverKinds = ServerKinds { state.resolve("../ide/servers.json") } }
    @After fun clean() { ReviewHosts.kinds = kinds; ReviewHosts.askServer = asks; ReviewHosts.serverKinds = said; ReviewHosts.picked.remove(git.root); dir.toFile().deleteRecursively() }

    /** A provider as a package of its own would add one: nothing else in the plugin knows it. */
    private fun provider(called: String, on: String, letters: String) = object : HostKind {
        override val unit = if (called == "GitHub") ReviewUnit.PR else ReviewUnit.MR
        override val name = called
        override val badge = HostBadge(letters, 0)
        override val signInApp = SignInApp(on, called, "https://$on", "https://$on/api", "/code", "/token", "id", "api", "username", "https://$on/apps", picksAccount = false)
        override fun claims(server: String, on2: Machine) = (server == on).also { askedKnown++ }
        override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick {
            connected += "$server ${remotes.map { it.name }} $remembered"
            return Pick(java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, m, _ -> when (m.name) { "getServer" -> server; "getRefused" -> false; "getName" -> called; else -> null } } as ReviewHost, remembered = remembered)
        }
    }

    private fun remotes(vararg urls: Pair<String, String>) {
        ReviewHosts.kinds = listOf(provider("GitLab", "gitlab.com", "GL"), provider("Bitbucket", "bitbucket.org", "BB"), provider("GitHub", "github.com", "GH"))
        urls.forEach { (n, u) -> check(ProcessBuilder("git", "remote", "add", n, u).directory(dir.toFile()).start().waitFor() == 0) }
    }

    private fun Websites?.said() = this?.let { w -> w.all.joinToString { (if (it == w.used) "*" else "") + "${it.place.host} ${it.address} ${it.remote}" } + if (w.answered) "" else " ?" }

    private fun website(server: String) = ReviewHosts.forList(git).websites!!.all.single { it.server == server }

    @Test
    fun `a project on two websites is asked which before any account is used, and every list follows the answer`() {
        remotes("origin" to "git@github.com:acme/invoices.git", "gitlab" to "https://gitlab.com/acme/invoices.git")
        val first = ReviewHosts.forList(git)
        assertEquals("null *GitHub github.com/acme/invoices origin, GitLab gitlab.com/acme/invoices gitlab ? []", "${first.host} ${first.websites.said()} $connected")
        ReviewHosts.reviewOn(git, website("gitlab.com"))
        assertEquals("the words of the website picked, before its list", listOf(ReviewUnit.MR, "GitLab"), listOf(ReviewHosts.unitOf(git), ReviewHosts.nameOf(git)))
        val next = ReviewHosts.forList(git)
        assertEquals("gitlab.com GitHub github.com/acme/invoices origin, *GitLab gitlab.com/acme/invoices gitlab [gitlab.com [gitlab] null]", "${next.host?.server} ${next.websites.said()} $connected")
        assertEquals("every fetch too", listOf("gitlab", "https://gitlab.com/acme/invoices.git"), listOf(git.ownRemoteName(), git.originUrl()))
        assertEquals("a switch of account keeps the menu", next.websites, ReviewHosts.pickAs(git, "me").websites)
        check(ProcessBuilder("git", "remote", "rename", "gitlab", "copy").directory(dir.toFile()).start().waitFor() == 0)
        assertEquals("a remote that is gone is no answer", "*GitHub github.com/acme/invoices origin, GitLab gitlab.com/acme/invoices copy ?", ReviewHosts.forList(git).websites.said())
    }

    private fun point(remote: String, url: String) = check(ProcessBuilder("git", "remote", "set-url", remote, url).directory(dir.toFile()).start().waitFor() == 0)

    @Test
    fun `what you picked is a website, so a project that moves there whole is reviewed on origin, not the old copy`() {
        remotes("origin" to "git@github.com:acme/shop.git", "lab" to "https://gitlab.com/old/shop.git", "heroku" to "https://git.heroku.com/app.git")
        fun now() = ReviewHosts.forList(git).let { "${git.ownRemoteName()} ${it.host?.server} ${it.websites.said()}" }
        ReviewHosts.reviewOn(git, website("gitlab.com")); remotes("alice" to "https://gitlab.com/alice/shop.git")
        assertEquals("a colleague's fork beside it changes nothing", "lab gitlab.com GitHub github.com/acme/shop origin, *GitLab gitlab.com/old/shop lab", now())
        check(ProcessBuilder("git", "remote", "remove", "alice").directory(dir.toFile()).start().waitFor() == 0)
        val two = "lab gitlab.com GitHub github.com/acme/shop origin, *GitLab gitlab.com/old/shop lab"; assertEquals(two, now())
        for (url in listOf("https://gitlab.com/acme/shop.git", "git@GitLab.com:acme/shop.git")) { // the team moves
            point("origin", url); assertEquals("origin", git.ownRemoteName())
        }
        point("origin", "git@gitlab.com:Old/shop.git"); assertEquals("one repository: its drafts are kept under the remote you picked", "lab gitlab.com null", now())
        point("origin", "https://gitlab.com/acme/shop.git"); assertEquals("origin gitlab.com null", now())
        remotes("hub" to "git@github.com:me/shop.git")
        assertEquals("the same with two websites left, in the menu too", "origin gitlab.com GitHub github.com/me/shop hub, *GitLab gitlab.com/acme/shop origin", now())
        check(ProcessBuilder("git", "remote", "remove", "hub").directory(dir.toFile()).start().waitFor() == 0)
        point("origin", "git@github.com:acme/shop.git"); assertEquals("moved back: your answer was never lost", two, now())
        point("lab", "https://github.com/old/shop.git"); assertEquals("the other way round", "origin github.com null", now())
        point("lab", "/Volumes/usb/shop.git"); assertEquals("your pick is a copy on a disk now", "origin github.com null", now())
        remotes("two" to "https://gitlab.com/acme/shop.git"); assertEquals("asked again, never moved in silence", "origin null GitHub github.com/acme/shop origin, GitLab gitlab.com/acme/shop two ?", now().replace("*", ""))
    }

    @Test
    fun `a project on one website asks no provider's tool about it`() {
        remotes("origin" to "git@github.com:acme/invoices.git", "mine" to "https://github.com/me/invoices.git", "backup" to "/Volumes/usb/b.git")
        assertEquals("null github.com 0", ReviewHosts.forList(git).let { "${it.websites} ${it.host?.server} $askedKnown" })
    }

    @Test
    fun `a deploy server beside a copy on a disk is no second website, so no tool is asked what it is`() {
        remotes("origin" to "/Volumes/usb/shop.git", "heroku" to "https://git.heroku.com/app.git")
        assertEquals("null null 0", ReviewHosts.forList(git).let { "${it.websites} ${it.host?.server} $askedKnown" })
    }

    @Test
    fun `a review never waits on the question, on the website the rule picks`() {
        remotes("origin" to "git@github.com:acme/invoices.git", "gitlab" to "https://gitlab.com/acme/invoices.git")
        ReviewHosts.forList(git)
        assertEquals("github.com null", ReviewHosts.now(git).let { "${it.host?.server} ${it.websites}" })
        assertEquals("nor a switch of account", "github.com", ReviewHosts.pickAs(git, "me").host?.server)
    }

    @Test
    fun `only websites whose provider is known count, each once, and a provider added later is one more`() {
        remotes("origin" to "git@github.com:acme/invoices.git", "heroku" to "https://git.heroku.com/app.git", "backup" to "/Volumes/usb/b.git", "mine" to "ssh://git@ssh.github.com:443/me/invoices.git")
        ReviewHosts.kinds = ReviewHosts.kinds.map { k -> if (k.name != "GitHub") k else object : HostKind by k { override val sshNames = mapOf("ssh.github.com" to "github.com") } }
        assertEquals("a deploy server, a disk, a second repository on GitHub: nothing to ask", "null github.com", ReviewHosts.forList(git).let { "${it.websites.said()} ${it.host?.server}" })
        remotes("zeta" to "https://gitlab.com/z/invoices.git", "upstream" to "https://gitlab.com/acme/invoices.git", "bb" to "https://bitbucket.org/acme/invoices.git")
        ReviewHosts.kinds = ReviewHosts.kinds.map { k -> if (k.name != "GitHub") k else object : HostKind by k { override val sshNames = mapOf("ssh.github.com" to "github.com") } }
        assertEquals("one row a website, through its own remote there", "Bitbucket bitbucket.org/acme/invoices bb, *GitHub github.com/acme/invoices origin, GitLab gitlab.com/acme/invoices upstream ?", ReviewHosts.forList(git).websites.said())
        ReviewHosts.reviewOn(git, website("bitbucket.org")); connected.clear()
        assertEquals("a new provider's list, with no other line changed", "Bitbucket bitbucket.org [bitbucket.org [bb] null]", ReviewHosts.forList(git).let { "${it.name} ${it.host?.server} $connected" })
        AccountFile(git).remember("bitbucket.org", "me", "bb"); ListedPick(git).pick("bitbucket.org", "me/invoices")
        assertEquals(listOf("me", "me/invoices", null), listOf(AccountFile(git).login("bitbucket.org"), ListedPick(git).repo("bitbucket.org"), ListedPick(git).repo("github.com")))
    }

    @Test
    fun `the project's own remote counts whoever runs it, so there is always a way there and back`() {
        remotes("heroku" to "https://git.heroku.com/app.git", "work" to "git@github.com:acme/shop.git")
        assertEquals("no origin: the first by name may be a deploy server", "*git.heroku.com git.heroku.com/app heroku, GitHub github.com/acme/shop work ?", ReviewHosts.forList(git).websites.said())
        remotes("zcompany" to "https://git.acme.test/acme/shop.git") // not the one the rule picks
        val company = provider("GitLab", "git.acme.test", "GL"); val others = ReviewHosts.kinds; ReviewHosts.kinds = listOf(company) + others
        ReviewHosts.reviewOn(git, website("git.acme.test")); ReviewHosts.kinds = others // its tool signed out, the IDE restarted
        assertEquals("*git.acme.test git.acme.test/acme/shop zcompany, git.heroku.com git.heroku.com/app heroku, GitHub github.com/acme/shop work", ReviewHosts.forList(git).websites.said())
    }

    @Test
    fun `leaving a company server nobody is signed in to leaves a way back to it`() {
        remotes("origin" to "https://git.acme.test/acme/shop.git", "gitlab" to "https://gitlab.com/acme/shop.git")
        ReviewHosts.reviewOn(git, website("gitlab.com"))
        assertEquals("git.acme.test git.acme.test/acme/shop origin, *GitLab gitlab.com/acme/shop gitlab", ReviewHosts.forList(git).websites.said())
        ReviewHosts.reviewOn(git, website("git.acme.test"))
        assertEquals("*git.acme.test git.acme.test/acme/shop origin, GitLab gitlab.com/acme/shop gitlab", ReviewHosts.forList(git).websites.said())
    }

    @Test
    fun `a review stays on its own website, whichever the project is on now`() {
        remotes("origin" to "git@github.com:acme/invoices.git", "gitlab" to "https://gitlab.com/acme/invoices.git")
        val seven = ReviewTarget.forPr(7, "t", "h", "origin/main", null, "github.com", "acme/invoices", unit = ReviewUnit.PR)
        val fork = ReviewTarget.forPr(7, "t", "h", "main", "up/invoices", "github.com", unit = ReviewUnit.PR)
        ReviewHosts.reviewOn(git, website("gitlab.com")); ReviewHosts.forList(git)
        assertEquals(listOf("github.com", "github.com", "gitlab.com"), listOf(ReviewHosts.now(git, seven), ReviewHosts.now(git, fork), ReviewHosts.forList(git)).map { it.host?.server })
        assertEquals("fetched from there too", "git@github.com:up/invoices", ReviewHosts.fetchSource(git, "up/invoices", fork)?.removeSuffix(".git"))
        ReviewHosts.forList(git); check(ProcessBuilder("git", "remote", "remove", "origin").directory(dir.toFile()).start().waitFor() == 0)
        assertEquals("its remote gone: said, never \"sign in\"", "This review is on github.com, but `origin` isn't any more: point it back there, or exit the review",
            assertThrows(CliException::class.java) { ReviewHosts.required(git, seven) }.message)
    }

    @Test
    fun `a pull request of a fork's parent stays on the fork's website, whose remote has another name`() {
        remotes("origin" to "https://gitlab.com/acme/invoices.git", "hub" to "git@github.com:me/invoices.git")
        val parents = ReviewTarget.forPr(7, "t", "h", "main", "up/invoices", "github.com", unit = ReviewUnit.PR)
        ReviewHosts.reviewOn(git, website("gitlab.com"))
        assertEquals("github.com git@github.com:up/invoices", "${ReviewHosts.now(git, parents).host?.server} ${ReviewHosts.fetchSource(git, "up/invoices", parents)?.removeSuffix(".git")}")
    }

    @Test
    fun `a branch of either website is read as it is there now, against the main branch its remote has`() {
        fun sh(at: java.nio.file.Path, vararg a: String) = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", *a)).directory(at.toFile()).redirectErrorStream(true).start().let { p -> p.inputStream.bufferedReader().readText().also { check(p.waitFor() == 0) { it } }.trim() }
        val there = Files.createTempDirectory("rl-there"); sh(there, "init", "-q", "-b", "master"); sh(there, "commit", "-q", "--allow-empty", "-m", "base"); sh(there, "checkout", "-qb", "feat")
        try {
            sh(dir, "remote", "add", "origin", "$there"); sh(dir, "remote", "add", "copy", "$there"); sh(dir, "fetch", "-q", "--all")
            runCatching { sh(dir, "symbolic-ref", "-d", "refs/remotes/copy/HEAD") }
            assertEquals("copy/master", git.defaultBase("copy"))
            sh(there, "commit", "-q", "--allow-empty", "-m", "pushed since")
            val branch = ReviewTarget.forBranch("origin/feat", "copy/master", "copy")
            assertEquals(listOf("pushed since"), io.github.vatsarishabh22.reviewlens.services.ReviewSession(git) { error("no host") }.load(branch).commits.map { it.subject })
        } finally { there.toFile().deleteRecursively() }
    }

    @Test
    fun `an origin on a disk still asks between the two websites beside it`() {
        remotes("origin" to "/srv/invoices.git", "github" to "git@github.com:acme/invoices.git", "gitlab" to "https://gitlab.com/acme/invoices.git")
        assertEquals("*GitHub github.com/acme/invoices github, GitLab gitlab.com/acme/invoices gitlab ?", ReviewHosts.forList(git).websites.said())
    }

    @Test
    fun `there and back leaves each website its account, Sign out, fork's pick and stack notes`() {
        remotes("origin" to "git@github.com:acme/invoices.git", "gitlab" to "https://gitlab.com/acme/invoices.git")
        val file = AccountFile(git); val stacks = StackStore(git); val notes = mapOf(2 to SeenParent(1, "a"))
        fun pr(n: Int, vararg commits: String) = PullRequest(n, "t", "b$n", commits.last(), "main", Person("a", "a"), commits = commits.toList())
        file.remember("github.com", "octo", "gh"); ListedPick(git).pick("github.com", "me/invoices"); ReviewHosts.signOutHere(git, "github.com", "octo")
        stacks.observe(listOf(pr(1, "a"), pr(2, "a", "c")), StackStore.at("github.com", "acme/invoices"))
        ReviewHosts.reviewOn(git, website("gitlab.com")); ReviewHosts.forList(git)
        ReviewHosts.remember(git, "gitlab.com", "lena", "glab"); ListedPick(git).pick("gitlab.com", "x/y"); ListedPick(git).pick("gitlab.com", null)
        assertEquals("GitLab's !2 is another review than GitHub's #2", emptyMap<Int, StackParent>(), stacks.observe(listOf(pr(1, "z"), pr(2, "a", "q")), StackStore.at("gitlab.com", "acme/invoices")))
        ReviewHosts.reviewOn(git, website("github.com")); connected.clear()
        val back = ReviewHosts.forList(git)
        assertEquals("still signed out there: no tool is asked in silence", "null octo []", "${back.host} ${back.signedOut} $connected")
        assertEquals(listOf("octo", "gh", "lena", "me/invoices", notes), listOf(file.signedOut("github.com"), file.leftVia("github.com", "octo"), file.login("gitlab.com"), ListedPick(git).repo("github.com"), stacks.parentsIn("github.com/acme/invoices")))
        assertTrue("an account left on the other website still counts as this folder's", ReviewHosts.javaClass.getDeclaredMethod("names", java.nio.file.Path::class.java, String::class.java, String::class.java).apply { isAccessible = true }.invoke(ReviewHosts, dir, "gitlab.com", "lena") as Boolean)
    }

    @Test
    fun `a remote's address is shown in the menu as it is written, never read as markup`() =
        assertEquals("<html>✓&nbsp;<b>a&amp;b</b>&nbsp;&nbsp;<small>git.test/&lt;b&gt;x</small></html>", io.github.vatsarishabh22.reviewlens.ui.LineChoice("p", "a&b", "git.test/<b>x", ticked = true) {}.html)

    @Test
    fun `changes made at once are all kept`() {
        val go = CountDownLatch(1); val servers = List(24) { "s$it.test" }
        servers.map { s -> thread { go.await(); AccountFile(git).remember(s, "me", "gh"); ListedPick(git).pick(s, "a/b") } }.also { go.countDown() }.forEach { it.join() }
        assertEquals(servers.toSet() to servers.toSet(), servers.filter { AccountFile(git).login(it) == "me" }.toSet() to servers.filter { ListedPick(git).repo(it) == "a/b" }.toSet())
    }

    @Test
    fun `a file that can't be read is never written over, and the website is asked again`() {
        remotes("origin" to "git@github.com:acme/invoices.git", "gitlab" to "https://gitlab.com/acme/invoices.git")
        Files.createDirectories(state.resolve("account.json")); Files.createDirectories(state.resolve("website.json"))
        assertEquals("Couldn't read this repository's account (.git/review-lens/account.json)", assertThrows(CliException::class.java) { AccountFile(git).remember("github.com", "me", null) }.message)
        assertEquals("Couldn't read which website you review on (.git/review-lens/website.json)", assertThrows(CliException::class.java) { ReviewHosts.reviewOn(git, website("gitlab.com")) }.message)
        assertEquals(false, ReviewHosts.forList(git).websites!!.answered)
        Files.delete(state.resolve("website.json")); Files.writeString(state.resolve("website.json"), "{\"remote\":")
        ReviewHosts.reviewOn(git, website("gitlab.com"))
        assertEquals("a damaged one is asked for again, and written whole", "gitlab", WebsiteChoice(git).remote())
    }

    @Test
    fun `what a checkout remembers is yours alone to read, and holds no token`() {
        assumeTrue("Windows has no such permissions", "posix" in dir.fileSystem.supportedFileAttributeViews())
        remotes("origin" to "git@github.com:acme/invoices.git", "gitlab" to "https://gitlab.com/acme/invoices.git")
        ReviewHosts.reviewOn(git, website("github.com"))
        val token = object : TokenSource { override fun token(timeoutMs: Int) = "gho_secret"; override fun renewed(refused: String, timeoutMs: Int) = null }
        val pick = GitHubKind.connect(git, "github.com", listOf(Remote("origin", "git@github.com:acme/invoices.git")), false, null, { null }, { token })
        assertTrue("the token is in use", pick.host != null)
        ReviewHosts.remember(git, "github.com", "octo", pick.via); ListedPick(git).pick("github.com", "me/invoices"); StackStore(git).fill("github.com/acme/invoices", listOf("a..b")) { _, _ -> 1 }
        val files = Files.list(state).use { it.toList() }.sorted()
        assertEquals(listOf("account.json", "listed.json", "stacks.json", "website.json").map { "$it rw------- false" }, files.map { "${it.fileName} ${PosixFilePermissions.toString(Files.getPosixFilePermissions(it))} ${"gho_" in Files.readString(it)}" })
    }
}
