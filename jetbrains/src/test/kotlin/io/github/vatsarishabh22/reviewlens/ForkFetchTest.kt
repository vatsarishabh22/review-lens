package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*
import io.github.vatsarishabh22.reviewlens.services.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * A fork's checkout listing its parent's PRs (spec/README.md, Forks): the parent is 3 commits ahead on main and PR 7
 * adds 2. Both are local repositories behind a real SSH URL (`git@fakehost:me/shop`), served by a stand-in for ssh.
 */
class ForkFetchTest {
    private val root: Path = Files.createTempDirectory("review-lens-fork")

    private fun git(dir: Path, vararg args: String): String =
        ProcessBuilder("git", "-c", "user.name=t", "-c", "user.email=t@t", *args).directory(dir.toFile()).redirectErrorStream(true).start().let { p ->
            p.inputStream.bufferedReader().readText().trim().also { check(p.waitFor() == 0) { "${args.joinToString(" ")}: $it" } }
        }

    private val work: GitClient = run {
        val parent = Files.createDirectories(root.resolve("acme/shop"))
        git(parent, "init", "-q", "-b", "main"); git(parent, "commit", "-q", "--allow-empty", "-m", "base")
        Files.createDirectories(root.resolve("me"))
        git(root, "clone", "-q", "--bare", parent.toString(), root.resolve("me/shop").toString()) // the fork, made before the parent moved on
        repeat(3) { git(parent, "commit", "-q", "--allow-empty", "-m", "parent main ${it + 1}") }
        git(parent, "checkout", "-q", "-b", "feat"); git(parent, "commit", "-q", "--allow-empty", "-m", "pr A"); git(parent, "commit", "-q", "--allow-empty", "-m", "pr B")
        git(parent, "update-ref", "refs/pull/7/head", "HEAD")
        git(parent, "checkout", "-q", "-b", "feat2"); git(parent, "commit", "-q", "--allow-empty", "-m", "pr C") // PR 8, stacked on PR 7
        git(parent, "update-ref", "refs/pull/8/head", "HEAD"); git(parent, "checkout", "-q", "main")
        // ssh's last argument is the command, `git-upload-pack 'me/shop'`: run it on the local copy of that path
        val ssh = root.resolve("ssh.sh")
        Files.writeString(ssh, "#!/bin/sh\nfor last; do :; done\nprintf '%s\\n' \"\$last\" >> $root/ssh.log\nexec sh -c \"$(printf '%s' \"\$last\" | sed \"s#'#'$root/#\")\"\n")
        ssh.toFile().setExecutable(true)
        val dir = Files.createDirectories(root.resolve("work"))
        git(dir, "init", "-q"); git(dir, "config", "core.sshCommand", ssh.toString())
        git(dir, "remote", "add", "origin", "git@fakehost:me/shop"); git(dir, "fetch", "-q", "origin")
        GitClient(dir)
    }

    @After
    fun cleanUp() = root.toFile().deleteRecursively().let { }

    private val host = listing("acme/shop")

    /** A host whose list is [repository]'s PRs. */
    private fun listing(repository: String) = object : ReviewHost {
        override val name = "TestHost"
        override val repository = repository
        override val server = "github.com"
        override fun openPullRequests() = emptyList<PullRequest>()
        override fun headRef(number: Int) = "pull/$number/head"
        override fun reviewThreads(number: Int) = emptyList<ReviewThread>()
        override fun reviewSlot(number: Int): ReviewSlot = throw CliException("not read here")
        override fun submitReview(number: Int, commit: String, summary: String, verdict: Verdict, comments: List<Draft>, replies: List<Draft>) = Unit
        override fun checks(number: Int) = Checks(ChecksState.NONE)
        override fun changedFiles(from: String, to: String) = 0
        override fun resolveThread(threadId: String, resolved: Boolean) = Unit
        override fun editComment(commentId: String, body: String) = Unit
        override fun deleteComment(commentId: String) = Unit
        override val viewed: ViewedSync? = null
    }

    private val session = ReviewSession(work) { host }
    private val repo = listedRepo(work.originUrl(), host.repository)
    private val target = ReviewTarget.forPr(7, "t", "feat", ReviewTarget.baseOn("main", repo), repo, host.server)
    private val own = listOf("pr B", "pr A")

    @Test
    fun `a parent's PR is fetched from the parent, its base too, so only its own commits show`() {
        assertEquals("acme/shop", repo)
        val forkMain = work.revParse("refs/remotes/origin/main")
        assertEquals(own, session.load(target).commits.map { it.subject }) // its base from the fork's main: 5, the parent's 3 in them
        assertEquals("origin's refs belong to the fork", forkMain, work.revParse("refs/remotes/origin/main"))
    }

    @Test
    fun `origin's PR and the parent's PR of the same number keep apart`() {
        val mine = ReviewTarget.forPr(7, "t", "feat", ReviewTarget.baseOn("main", null))
        assertEquals("pr-7", mine.key) // as every review saved before forks: those fetched origin's pull/7/head
        assertEquals("pr-7-fe4abaed", target.key) // SHA-1 of github.com/acme/shop
        assertNotEquals(mine.key, target.key)
    }

    @Test
    fun `a parent named by a remote of its own is fetched through it, else at origin's URL with the path swapped`() {
        session.load(target)
        assertEquals("swapped, the way origin is reached", "git-upload-pack 'acme/shop'", log().last())
        git(work.root, "remote", "add", "upstream", "ssh://git@fakehost/acme/shop") // its own URL, and its credentials
        session.load(target)
        assertEquals("git-upload-pack '/acme/shop'", log().last())
        git(work.root, "remote", "set-url", "upstream", "ssh://git@elsewhere.example/acme/shop") // another host: a mirror, not the one listed
        assertEquals("git@fakehost:acme/shop", ReviewHosts.fetchSource(work, "acme/shop"))
    }

    private fun log() = Files.readAllLines(root.resolve("ssh.log"))

    @Test
    fun `a stacked parent's head is kept under its own repository's key, never origin's PR of that number`() {
        val mine = work.revParse("refs/remotes/origin/main")
        work.pin(work.reviewRef("pr-7"), mine) // origin's own PR 7, reviewed before
        val child = ReviewTarget.forPr(8, "t", "feat2", ReviewTarget.baseOn("feat", repo), repo, host.server)
        assertEquals(listOf("pr C"), session.load(child, StackParent(7)).commits.map { it.subject })
        assertEquals("origin's PR 7 untouched", mine, work.revParse(work.reviewRef("pr-7")))
    }

    @Test
    fun `the scope menu and a restored review read the same base, with no network`() {
        val head = session.load(target).head
        assertEquals("the scope menu", own, session.local(target, head).commits.map { it.subject })
        val restored = rebased(target, listOf(PullRequest(7, "t", "feat", head, "main", Person("a", "A"))))
        assertEquals("rebased stays on the parent", target, restored)
        assertEquals("a restored review", own, session.local(restored, head).commits.map { it.subject })
    }

    @Test
    fun `a PR of origin's own repository reads origin's base, whatever was fetched for a fork before`() {
        val head = session.load(target).head // leaves refs/review-lens/pr-7-into behind
        val mine = ReviewTarget.forPr(7, "t", "feat", ReviewTarget.baseOn("main", null))
        assertEquals("main", mine.baseBranch)
        // origin's main is the fork's, 3 behind: read by name as before, never the parent's copy left in pr-7-into
        assertEquals(listOf("pr B", "pr A", "parent main 3", "parent main 2", "parent main 1"), session.local(mine, head).commits.map { it.subject })
    }

    @Test
    fun `the listed repository is kept only when it isn't origin's`() {
        assertEquals(null, listedRepo("git@github.com:Acme/Shop.git", "acme/shop"))
        assertEquals(null, listedRepo("https://github.com/acme/shop", "acme/shop"))
        assertEquals(null, listedRepo("/srv/git/shop.git", "acme/shop"))
        assertEquals(null, listedRepo(null, "acme/shop"))
        assertEquals("acme/shop", listedRepo("git@github-personal:me/shop.git", "acme/shop"))
    }

    @Test
    fun `a parent is reached the way origin is, only the path swapped`() {
        assertEquals("https://token@github.example.com:8443/acme/shop", withPath("https://token@github.example.com:8443/me/shop", "acme/shop"))
        assertEquals("ssh://git@github.com:22/acme/shop.git/", withPath("ssh://git@github.com:22/me/shop.git/", "acme/shop"))
        assertEquals("git@github.com:acme/shop.git", withPath("git@github.com:me/shop.git", "acme/shop"))
        assertEquals("git@github-personal:acme/shop.git", withPath("git@github-personal:me/shop.git", "acme/shop"))
        assertEquals("https://github.com/acme/shop", withPath("https://github.com/shop/shop", "acme/shop"))
        assertEquals(null, withPath("/srv/git/shop.git", "acme/shop"))
    }

    @Test
    fun `a review's host calls name the repository it was started on, or refuse`() {
        ReviewHosts.sameRepository(work, host, target)
        val moved = assertThrows(CliException::class.java) { ReviewHosts.sameRepository(work, listing("me/shop"), target) }
        assertEquals("This review is on acme/shop, and the list now shows me/shop. Exit the review and start it again", moved.message)
        val mine = ReviewTarget.forPr(7, "t", "feat", "origin/main")
        ReviewHosts.sameRepository(work, listing("me/shop"), mine)
        assertEquals("This review is on me/shop, and the list now shows acme/shop. Exit the review and start it again",
            assertThrows(CliException::class.java) { ReviewHosts.sameRepository(work, host, mine) }.message)
    }

    @Test
    fun `the review's repository is compared itself, in any case, whichever remote names it`() {
        ReviewHosts.sameRepository(work, listing("Acme/Shop"), target)
        git(work.root, "remote", "set-url", "origin", "git@fakehost:acme/shop") // upstream gone, origin now the parent
        ReviewHosts.sameRepository(work, host, target)
        assertThrows(RepositoryMoved::class.java) { ReviewHosts.sameRepository(work, listing("me/shop"), target) }
    }

    @Test
    fun `offline, a review reads the stack the last list saw only when that list was of its repository`() {
        fun pr(n: Int, commits: List<String>) = PullRequest(n, "t", "b$n", commits.last(), "main", Person("a", "A"), commits = commits)
        StackStore(work).observe(listOf(pr(6, listOf("a")), pr(7, listOf("a", "b"))), "acme/shop") // the parent's #7 sits on its #6
        val offline = ReviewSession(work) { throw CliException("Can't reach github.com") }
        assertEquals(StackParent(6), offline.current(target).second)
        val mine = ReviewTarget.forPr(7, "t", "feat", "origin/main") // origin's #7 is another PR
        assertEquals(null, offline.current(mine).second)
    }

    @Test
    fun `a restored review whose repository is no longer listed keeps what it saved`() {
        val elsewhere = ReviewSession(work) { t -> listing("me/shop").also { ReviewHosts.sameRepository(work, it, t) } }
        assertEquals(target, elsewhere.current(target).first)
    }
}
