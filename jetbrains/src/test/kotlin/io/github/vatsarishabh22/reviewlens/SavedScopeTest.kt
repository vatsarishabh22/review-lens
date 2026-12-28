package io.github.vatsarishabh22.reviewlens

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.UIUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.ListedTarget
import io.github.vatsarishabh22.reviewlens.services.ReviewService
import io.github.vatsarishabh22.reviewlens.ui.PrDetailView
import java.nio.file.Files
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JRadioButton
import javax.swing.JToggleButton

/** The scope a review's page selects before you pick one (spec/README.md, Scope), on a branch review and a local origin: no host. */
class SavedScopeTest : BasePlatformTestCase() {
    private val root = Files.createTempDirectory("review-lens-scope")
    private val repo = root.resolve("work")
    private lateinit var git: GitClient
    private val target = ReviewTarget.forBranch("origin/feat", "origin/main")

    private fun sh(vararg args: String) = check(ProcessBuilder("git", "-c", "user.name=t", "-c", "user.email=t@t", *args).directory(repo.toFile()).start().waitFor() == 0) { args.joinToString(" ") }
    private fun commit(name: String) { Files.writeString(repo.resolve("a.kt"), name); sh("add", "."); sh("commit", "-qm", name) }
    private fun push() = sh("push", "-qf", "origin", "main", "feat")

    override fun setUp() {
        super.setUp()
        Files.createDirectories(repo)
        sh("init", "-q", "--bare", "../origin.git"); sh("init", "-q", "-b", "main"); sh("remote", "add", "origin", "../origin.git")
        commit("base"); sh("checkout", "-qb", "feat"); listOf("c1", "c2", "c3").forEach(::commit); push()
        git = GitClient(repo)
    }

    override fun tearDown() = try { root.toFile().deleteRecursively(); Unit } finally { super.tearDown() }

    private fun sha(ref: String) = git.revParse(ref)
    private fun saved(from: String, to: String, label: String) = ReviewMeta.change(git, target.key) { ReviewMeta(target, ScopeRange(from, to), label, seenHead = sha("feat")) }

    /** The page's ticked scope, top to bottom: A all commits, S since your last review, then each commit's place (0 = newest). */
    private fun PrDetailView.chosen(): String {
        val controls = UIUtil.findComponentsOfType(this as JComponent, JToggleButton::class.java)
        return controls.filterIsInstance<JRadioButton>().mapIndexedNotNull { i, r -> "AS"[i].takeIf { r.isSelected } }.joinToString("") +
            controls.filterIsInstance<JCheckBox>().mapIndexedNotNull { i, c -> i.takeIf { c.isSelected } }.joinToString("")
    }

    private fun page(progress: ReviewProgress? = null): PrDetailView = PrDetailView(project, {}, {}).also { it.open(git, ListedTarget(target, "t", null), progress, false, null); settle(it) }

    private fun settle(view: PrDetailView) {
        val end = System.currentTimeMillis() + 10_000
        while (UIUtil.findComponentsOfType(view as JComponent, JRadioButton::class.java).isEmpty() && System.currentTimeMillis() < end) { PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(20) }
    }

    fun `test a review started again selects the commits it was on, a whole or a new one all of them`() {
        assertEquals("never started", "A", page().chosen())
        saved(sha("main"), sha("feat"), "All commits (3)"); assertEquals("A", page().chosen())
        saved("${sha("feat~2")}^", sha("feat~1"), "2 of 3 commits"); assertEquals("12", page().chosen())
        saved(sha("feat~2"), sha("feat"), "Since your last review (2)"); assertEquals("01", page().chosen())
    }

    fun `test new commits to review win over the last picks, which come back when the host says nothing changed, and a pick by hand beats both`() {
        saved("${sha("feat~1")}^", sha("feat~1"), "Commit x")
        commit("c4"); push()
        val moved = ReviewProgress(1, 1, headMoved = true)
        val view = page(moved)
        assertEquals("new commits", "S", view.chosen())
        view.progress(mapOf(target.key to moved.copy(changedSince = 0))); assertEquals("a rebase after all", "2", view.chosen())
        view.progress(mapOf(target.key to moved.copy(changedSince = 1))); assertEquals("S", view.chosen())
        UIUtil.findComponentsOfType(view as JComponent, JCheckBox::class.java)[0].doClick()
        view.progress(mapOf(target.key to moved.copy(changedSince = 0))); assertEquals("by hand", "0", view.chosen())
        assertEquals("nothing ticked: a push is no news", "2", page(ReviewProgress(0, 1, headMoved = true)).chosen())
    }

    fun `test new commits that can't be offered on their own select all commits, never the last picks alone`() {
        saved("${sha("feat~2")}^", sha("feat~2"), "Commit x")
        sh("commit", "-q", "--amend", "-m", "c3 again"); push() // the head last seen is gone, the pick still there
        assertEquals("A", page(ReviewProgress(1, 1, headMoved = true)).chosen())
    }

    fun `test commits pushed after the list loaded are what's selected, never the last picks without a word`() {
        saved("${sha("feat~2")}^", sha("feat~1"), "2 of 3 commits")
        commit("c4"); push()
        val view = page(ReviewProgress(1, 1)) // the list's: read before the push
        assertEquals("S", view.chosen())
        assertNotNull(UIUtil.findComponentsOfType(view as JComponent, JButton::class.java).singleOrNull { it.text == "Review new commits" })
        view.progress(mapOf(target.key to ReviewProgress(1, 1))); assertEquals("the list again, as old", "S", view.chosen())
    }

    fun `test the host's word on what changed goes with the head the list saw, never with one pushed since`() {
        saved("${sha("feat~2")}^", sha("feat~1"), "2 of 3 commits")
        val seen = sha("feat"); commit("c4"); push()
        fun chosen(listed: String) = PrDetailView(project, {}, {}).also {
            it.open(git, ListedTarget(target, "t", PullRequest(1, "t", "feat", listed, "main", Person("asha", "asha"), updatedAt = "2026-01-01T00:00:00Z")), ReviewProgress(1, 1, headMoved = true, changedSince = 0), false, null); settle(it)
        }.chosen()
        assertEquals("none of your files changed: said of the head before the push, then of this one", listOf("S", "23"), listOf(chosen(seen), chosen(sha("feat"))))
    }

    fun `test a side branch merged since between the last picks selects all commits, never one the range leaves out`() {
        sh("checkout", "-q", "-B", "feat", "main")
        fun on(file: String, day: Int) { Files.writeString(repo.resolve(file), file); sh("add", "."); dated(day, "commit", "-qm", file) }
        on("one", 1); on("two", 2); on("three", 4)
        saved("${sha("feat~1")}^", sha("feat"), "2 of 3 commits"); assertEquals("before", "01", page().also { push() }.let { page().chosen() })
        sh("checkout", "-qb", "side", "main"); on("side", 3); sh("checkout", "-q", "feat"); dated(5, "merge", "-q", "--no-edit", "side"); push()
        assertEquals("A", page().chosen())
    }

    /** git with its commit dated 2026-01-[day]: `git log` orders side branches by date. */
    private fun dated(day: Int, vararg args: String) = check(ProcessBuilder("git", "-c", "user.name=t", "-c", "user.email=t@t", *args).directory(repo.toFile())
        .apply { environment() += mapOf("GIT_AUTHOR_DATE" to "2026-01-0${day}T10:00:00Z", "GIT_COMMITTER_DATE" to "2026-01-0${day}T10:00:00Z") }.start().waitFor() == 0)

    /** The review [view]'s Start began, read by [then], then ended. */
    private fun started(view: PrDetailView, then: (ReviewService) -> Unit) {
        val service = ReviewService.of(project)
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, repo.toString(), repo.toRealPath().toString())
        service.git = git
        try {
            UIUtil.findComponentsOfType(view as JComponent, JButton::class.java).single { it.text == "Start review" }.doClick()
            val end = System.currentTimeMillis() + 10_000
            while ((!service.isActive || service.busy.ending != null) && System.currentTimeMillis() < end) { PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(20) }
            then(service)
        } finally {
            runCatching { ReviewLifecycle(git).exit() }
            service.busy.claim(ReviewService.Ending.LOADING)?.let { service.reload(it); service.busy.release(it) }
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); service.git = null
        }
    }

    fun `test the last scope starts again on its own range, though a merged side branch sits among its commits`() {
        sh("checkout", "-q", "-B", "feat", "main")
        fun on(file: String) { Files.writeString(repo.resolve(file), file); sh("add", "."); sh("commit", "-qm", file) }
        on("one"); on("two"); val seen = sha("HEAD")
        sh("checkout", "-qb", "side", "main"); on("side"); sh("checkout", "-q", "feat"); on("three"); sh("merge", "-q", "--no-edit", "side"); push()
        saved(seen, sha("feat"), "Since your last review (3)"); sh("checkout", "-q", "main")
        started(page()) { assertEquals(listOf("side", "three"), it.changes.map { c -> c.path }) }
    }

    fun `test a pick by hand starts on itself, never on the last scope`() {
        saved("${sha("feat~2")}^", sha("feat~2"), "Commit x"); sh("checkout", "-q", "main")
        val view = page()
        UIUtil.findComponentsOfType(view as JComponent, JCheckBox::class.java)[2].doClick() // the last pick let go
        UIUtil.findComponentsOfType(view as JComponent, JCheckBox::class.java)[0].doClick()
        started(view) { assertEquals(ScopeRange("${sha("feat")}^", sha("feat")), it.meta!!.range) }
    }

    fun `test a pick a force-push dropped selects all commits, and Try again selects the picks too`() {
        saved("${sha("feat~1")}^", sha("feat~1"), "Commit x")
        val away = root.resolve("origin.git"); Files.move(away, root.resolve("gone.git"))
        val view = PrDetailView(project, {}, {}); view.open(git, ListedTarget(target, "t", null), null, false, null)
        fun retry() = UIUtil.findComponentsOfType(view as JComponent, ActionLink::class.java).singleOrNull { it.text == "Try again" }
        val end = System.currentTimeMillis() + 10_000
        while (retry() == null && System.currentTimeMillis() < end) { PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); Thread.sleep(20) }
        Files.move(root.resolve("gone.git"), away); retry()!!.doClick(); settle(view)
        assertEquals("after a retry", "1", view.chosen())
        sh("reset", "-q", "--hard", "main"); listOf("n1", "n2").forEach(::commit); push()
        assertEquals("the pick is gone", "A", page().chosen())
    }
}
