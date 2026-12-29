package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** Runs the lifecycle against a real throwaway git repo: the reviewer's work must survive every path. */
class ReviewLifecycleTest {

    private val repo: Path = Files.createTempDirectory("review-lens-test")
    private fun sh(vararg cmd: String): String {
        val p = ProcessBuilder(*cmd).directory(repo.toFile()).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "${cmd.joinToString(" ")}: $out" }
        return out.trim()
    }
    private fun git(vararg args: String) = sh("git", "-c", "user.name=t", "-c", "user.email=t@t", *args)
    private fun read(name: String) = Files.readString(repo.resolve(name))
    private fun write(name: String, text: String) = Files.writeString(repo.resolve(name), text)

    private val target = ReviewTarget("pr-7", "#7 add feature", 7, "feat", "origin/main")

    /** main: app.py=v1. PR head: app.py=v2 plus new.py. Reviewer is on feat/my-work. */
    private fun setUp(): String {
        git("init", "-q", "-b", "main")
        write("app.py", "v1\n"); git("add", "."); git("commit", "-qm", "base")
        git("checkout", "-qb", "pr"); write("app.py", "v2\n"); write("new.py", "n\n"); git("add", "."); git("commit", "-qm", "pr")
        val head = git("rev-parse", "HEAD")
        git("checkout", "-q", "main"); git("checkout", "-qb", "feat/my-work")
        return head
    }

    @Test
    fun `dirty work is parked for the review and restored exactly on exit`() {
        val head = setUp()
        write("app.py", "my edit\n"); git("add", "app.py") // staged
        write("notes.md", "mine\n") // untracked
        Files.createDirectories(repo.resolve(".idea")); write(".idea/workspace.xml", "ide") // the open IDE's own files
        val lifecycle = ReviewLifecycle(GitClient(repo))

        val review = lifecycle.start(target, head)
        assertEquals("review/pr-7", git("branch", "--show-current"))
        assertEquals("v2\n", read("app.py"))
        assertFalse(Files.exists(repo.resolve("notes.md")))
        assertEquals("ide", read(".idea/workspace.xml")) // never parked
        assertEquals("feat/my-work", review.originalRef)

        assertEquals(Restored.RESTORED, lifecycle.exit().restored)
        assertEquals("feat/my-work", git("branch", "--show-current"))
        assertEquals("my edit\n", read("app.py"))
        assertEquals("mine\n", read("notes.md"))
        assertEquals("M  app.py", git("status", "--porcelain").lines().first()) // still staged
        assertEquals("ide", read(".idea/workspace.xml"))
        assertEquals("", git("stash", "list"))
        assertNull(lifecycle.active())
    }

    @Test
    fun `a clean checkout reviews without stashing`() {
        val head = setUp()
        Files.createDirectories(repo.resolve(".idea")); write(".idea/workspace.xml", "ide") // IDE files alone are not "work"
        val lifecycle = ReviewLifecycle(GitClient(repo))
        assertNull(lifecycle.start(target, head).stashMessage)
        assertEquals(Restored.NOTHING_TO_RESTORE, lifecycle.exit().restored)
        assertEquals("feat/my-work", git("branch", "--show-current"))
    }

    @Test
    fun `a failed checkout puts the reviewer back where they were with their work`() {
        setUp()
        write("app.py", "my edit\n")
        val lifecycle = ReviewLifecycle(GitClient(repo))
        try {
            lifecycle.start(target, "0000000000000000000000000000000000000bad")
            fail("expected the checkout to fail")
        } catch (_: CliException) {
        }
        assertEquals("feat/my-work", git("branch", "--show-current"))
        assertEquals("my edit\n", read("app.py"))
        assertEquals("", git("stash", "list"))
        assertNull(lifecycle.active())
    }

    @Test
    fun `a second start is refused while a review is active`() {
        val head = setUp()
        val lifecycle = ReviewLifecycle(GitClient(repo))
        lifecycle.start(target, head)
        val error = runCatching { lifecycle.start(target, head) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().startsWith("Already reviewing #7"))
        assertEquals("review/pr-7", git("branch", "--show-current"))
    }

    @Test
    fun `start reports parking before checkout, and only parks dirty work`() {
        val head = setUp()
        write("app.py", "mine\n")
        val steps = mutableListOf<StartStep>()
        ReviewLifecycle(GitClient(repo)).start(target, head) { steps += it }
        assertEquals(listOf(StartStep.PARK, StartStep.CHECKOUT), steps)
    }

    @Test
    fun `dirty files list tracked edits and untracked files but not the IDE folder`() {
        setUp()
        write("app.py", "mine\n"); write("notes.md", "n\n")
        Files.createDirectories(repo.resolve(".idea")); write(".idea/workspace.xml", "x")
        assertEquals(listOf(" M app.py", "?? notes.md"), GitClient(repo).dirtyFiles())
    }

    /** main and the PR both track .idea/misc.xml; the PR changes it. */
    private fun setUpIde(): String {
        git("init", "-q", "-b", "main")
        Files.createDirectories(repo.resolve(".idea")); write(".idea/misc.xml", "base\n"); write("app.py", "v1\n"); git("add", "."); git("commit", "-qm", "base")
        git("checkout", "-qb", "pr"); write(".idea/misc.xml", "pr\n"); write("app.py", "v2\n"); git("commit", "-qam", "pr")
        val head = git("rev-parse", "HEAD")
        git("checkout", "-q", "main"); git("checkout", "-qb", "feat/my-work")
        return head
    }

    @Test
    fun `a tracked IDE settings file you edited, which the PR also changes, is parked and back after exit`() {
        val head = setUpIde()
        write(".idea/misc.xml", "mine\n")
        val lifecycle = ReviewLifecycle(GitClient(repo))
        lifecycle.start(target, head) // used to fail: "would be overwritten by checkout: .idea/misc.xml"
        assertEquals("pr\n", read(".idea/misc.xml"))
        val exited = lifecycle.exit()
        assertEquals(Restored.RESTORED, exited.restored)
        assertEquals("mine\n", read(".idea/misc.xml"))
        assertNull(exited.changedStash)
        assertEquals("", git("stash", "list"))
    }

    @Test
    fun `exit after the IDE rewrote a tracked settings file goes home, keeping the rewrite in its own stash`() {
        val head = setUpIde()
        write("app.py", "my edit\n")
        val lifecycle = ReviewLifecycle(GitClient(repo))
        lifecycle.start(target, head)
        write(".idea/misc.xml", "ide rewrote\n") // the open IDE, during the review
        write(".idea/modules.xml", "m\n"); git("add", ".idea/modules.xml") // and a settings file it staged: in neither commit, so it doesn't block
        val exited = lifecycle.exit() // used to fail and leave the reviewer on review/pr-7
        assertEquals("feat/my-work", git("branch", "--show-current"))
        assertEquals(Restored.RESTORED, exited.restored)
        assertEquals("my edit\n", read("app.py"))
        assertEquals("base\n", read(".idea/misc.xml"))
        assertEquals(listOf(".idea/misc.xml"), exited.changedDuringReview)
        assertEquals("review-lens: changed during review of #7 add feature", exited.changedStash)
        assertTrue(git("stash", "list").endsWith("review-lens: changed during review of #7 add feature")) // kept, never applied
        assertEquals("ide rewrote", git("show", "stash@{0}:.idea/misc.xml")) // sh() trims
        assertEquals("m\n", read(".idea/modules.xml")) // carried across, still staged
        assertTrue(git("status", "--porcelain").contains("A  .idea/modules.xml"))
    }

    @Test
    fun `re-scoping after the IDE rewrote a tracked settings file still moves`() {
        val head = setUpIde()
        val base = git("rev-parse", "main")
        val lifecycle = ReviewLifecycle(GitClient(repo))
        lifecycle.start(target, base)
        write(".idea/misc.xml", "ide rewrote\n")
        lifecycle.moveTo(head)
        assertEquals("pr\n", read(".idea/misc.xml"))
    }

    @Test
    fun `commits carry author and time, newest first`() {
        val head = setUp()
        val base = git("rev-parse", "main")
        val commits = GitClient(repo).commits(base, head)
        assertEquals(1, commits.size)
        assertEquals("pr", commits[0].subject)
        assertEquals("t", commits[0].author)
        assertTrue(commits[0].time > 1_700_000_000)
    }

    @Test
    fun `parking works when the repo ignores the IDE folder but tracks files in it`() {
        setUp()
        // The JetBrains plugin template's shape: `.idea` in .gitignore, yet some .idea files committed (on main, so the PR has them too).
        git("checkout", "-q", "main")
        Files.createDirectories(repo.resolve(".idea")); write(".idea/gradle.xml", "g1\n"); write("keep.txt", "k\n")
        write(".gitignore", ".idea\n"); git("add", ".gitignore", "keep.txt"); git("add", "-f", ".idea/gradle.xml"); git("commit", "-qm", "ide")
        git("checkout", "-qb", "pr2"); write("app.py", "v2\n"); git("commit", "-qam", "pr2")
        val head = git("rev-parse", "HEAD")
        git("checkout", "-q", "-B", "feat/my-work", "main")
        write(".idea/gradle.xml", "g2\n"); write(".idea/workspace.xml", "w\n")
        write("app.py", "mine\n"); write("notes.md", "n\n"); git("mv", "keep.txt", "kept.txt")
        val lifecycle = ReviewLifecycle(GitClient(repo))
        lifecycle.start(target, head)
        assertEquals("v2\n", read("app.py"))
        assertEquals("g1\n", read(".idea/gradle.xml")) // a tracked .idea edit is the reviewer's work: parked like any file
        assertEquals("w\n", read(".idea/workspace.xml")) // the IDE's untracked scratch never moves
        assertEquals(Restored.RESTORED, lifecycle.exit().restored)
        assertEquals("mine\n", read("app.py"))
        assertEquals("n\n", read("notes.md"))
        assertTrue(git("status", "--short").contains("R  keep.txt -> kept.txt"))
        assertEquals("g2\n", read(".idea/gradle.xml"))
        assertEquals("", git("stash", "list"))
    }

    @Test
    fun `resume progress counts viewed files in the review's own scope, at their current version`() {
        val head = setUp()
        val git = GitClient(repo)
        val range = ScopeRange(git("rev-parse", "main"), head)
        val app = git.changes(range).first { it.path == "app.py" }
        saved(git, ReviewMeta(target, range, "All commits (1)", mapOf("app.py" to app.newBlob, "gone.py" to "x")))
        val listed = ListedTarget(target, "t", null) // no gh: the PR's head is unknown
        assertEquals(ReviewProgress(1, 2), ReviewTargets(git).progress(listed)) // app.py of {app.py, new.py}; a stale path does not count
        saved(git, ReviewMeta(target, range, "All commits (1)", mapOf("app.py" to "old-blob")))
        assertEquals(ReviewProgress(0, 2, ticked = true), ReviewTargets(git).progress(listed)) // changed since viewed: still ticked
    }

    @Test
    fun `an approval the host no longer counts isn't said, and one it says nothing of is`() {
        val head = setUp(); val git = GitClient(repo)
        fun label(verdict: Verdict, approved: Boolean?): String {
            saved(git, ReviewMeta(target, ScopeRange(git("rev-parse", "main"), head), "All commits (1)", verdict = verdict))
            return ReviewTargets(git).progress(ListedTarget(target, "t", PullRequest(1, "t", "h", head, "main", Person("a", "a"), approved = approved)))!!.label
        }
        assertEquals(listOf("✓ Approved · 0 of 2 viewed", "✓ Approved · 0 of 2 viewed", "Resume · 0 of 2 viewed"), listOf(true, null, false).map { label(Verdict.APPROVE, it) })
        assertEquals("only an approval is taken back so", "✓ Changes requested · 0 of 2 viewed", label(Verdict.REQUEST_CHANGES, false))
        assertEquals("what you posted stays saved", Verdict.APPROVE, label(Verdict.APPROVE, false).let { ReviewMeta.load(git, target.key)!!.verdict })
    }

    @Test
    fun `a review that posted or drafted without a tick still shows, and one only opened does not`() {
        val head = setUp()
        val git = GitClient(repo)
        val range = ScopeRange(git("rev-parse", "main"), head)
        fun at(sha: String) = ListedTarget(target, "t", PullRequest(1, "t", "feature", sha, "main", Person("asha", "asha")))
        val moved = "0123456789abcdef0123456789abcdef01234567"
        saved(git, ReviewMeta(target, range, "All commits (1)", seenHead = head))
        assertNull("only opened", ReviewTargets(git).progress(at(head)))
        assertNull("only opened, then a push: no claim of a review", ReviewTargets(git).progress(at(moved)))
        saved(git, ReviewMeta(target, range, "All commits (1)", seenHead = head, verdict = Verdict.COMMENT))
        assertEquals("Commented · 0 of 2 viewed", ReviewTargets(git).progress(at(head))!!.label)
        assertEquals("🔄 New commits since your review", ReviewTargets(git).progress(at(moved))!!.label)
        saved(git, ReviewMeta(target, range, "All commits (1)", seenHead = head, drafts = listOf(Draft("app.py", 1, "b", "q"))))
        assertEquals("Resume · 1 draft", ReviewTargets(git).progress(at(head))!!.label)
        assertFalse("drafts alone don't make a push news", ReviewTargets(git).progress(at(moved))!!.newCommits)
        val opened = ReviewMeta(target, range, "All commits (1)", seenHead = head)
        for (started in listOf(opened.copy(summary = "looks good"), opened.copy(typing = listOf(Typing(Draft("app.py", 1, "b", "half")))))) {
            saved(git, started)
            assertEquals("Resume · 0 of 2 viewed", ReviewTargets(git).progress(at(head))?.label)
        }
    }

    @Test
    fun `a fully viewed review reads as done until the PR's head on GitHub moves past it`() {
        val head = setUp()
        val git = GitClient(repo)
        val range = ScopeRange(git("rev-parse", "main"), head)
        saved(git, ReviewMeta(target, range, "All commits (1)", git.changes(range).associate { it.path to it.newBlob }, seenHead = head, verdict = Verdict.APPROVE))
        fun at(sha: String) = ListedTarget(target, "t", PullRequest(1, "t", "feature", sha, "main", Person("asha", "asha")))
        assertEquals("✓ Reviewed · approved", ReviewTargets(git).progress(at(head))!!.label)
        assertEquals("🔄 New commits since your review", ReviewTargets(git).progress(at("0123456789abcdef0123456789abcdef01234567"))!!.label)
    }

    @Test
    fun `starting a review remembers the head it started on, for the next since-your-last-review`() {
        val head = setUp()
        val session = ReviewSession(GitClient(repo))
        git("update-ref", "refs/remotes/origin/main", "main")
        val loaded = session.local(target, head)
        session.begin(loaded, resolveScope(loaded.start, loaded.commits, emptyList()), "All commits (1)")
        assertEquals(head, ReviewMeta.load(GitClient(repo), target.key)!!.seenHead)
    }

    @Test
    fun `re-scoping keeps the ticks and the ones GitHub has not confirmed yet`() {
        val head = setUp()
        val git = GitClient(repo)
        val session = ReviewSession(git)
        git("update-ref", "refs/remotes/origin/main", "main")
        val loaded = session.local(target, head)
        val range = resolveScope(loaded.start, loaded.commits, emptyList())
        session.begin(loaded, range, "All commits (1)")
        saved(git, ReviewMeta.load(git, target.key)!!.copy(reviewed = mapOf("app.py" to "b"), unsent = mapOf("app.py" to true)))
        session.begin(loaded, range, "Commit abc1234")
        val meta = ReviewMeta.load(git, target.key)!!
        assertEquals("Commit abc1234" to mapOf("app.py" to "b"), meta.scopeLabel to meta.reviewed)
        assertEquals(mapOf("app.py" to true), meta.unsent)
    }

    /** The review's file as a test sets it up: written the one way the plugin writes it. */
    private fun saved(git: GitClient, meta: ReviewMeta) = ReviewMeta.change(git, meta.target.key) { meta }
}
