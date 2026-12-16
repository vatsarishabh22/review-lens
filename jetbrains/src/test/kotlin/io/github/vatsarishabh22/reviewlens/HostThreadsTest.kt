package io.github.vatsarishabh22.reviewlens

import com.intellij.openapi.util.Disposer
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.github.*
import io.github.vatsarishabh22.reviewlens.services.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The review's threads on the host: read at load and again, and the immediate writes with what each says on its way. */
class HostThreadsTest {
    private val calls = mutableListOf<String>()
    private var refuse: String? = null
    private var number: Int? = 7
    /** The PR's repository when it isn't origin's: origin's #7 and the parent's #7 are two reviews. */
    private var repo: String? = null
    private var answer: List<ReviewThread>? = emptyList()
    private var slot: ReviewSlot? = null
    /** What happens while the host is still answering: the reviewer may move on to another review. */
    private var whileReading: () -> Unit = {}
    private lateinit var threads: HostThreads

    // a host that records each call and what the views were told meanwhile
    private val host = object : ReviewHost, ThreadSync, FinishSync {
        override val name = "TestHost"
        override fun openPullRequests() = OpenReviews(emptyList())
        override fun headRef(number: Int) = ""
        override val repository = "acme/shop"
        override val server = "github.com"
        override fun on(repository: String) = this
        override fun reviewThreads(number: Int): List<ReviewThread> { calls += "reload"; whileReading(); return answer ?: throw CliException("offline") }
        override fun reviewSlot(number: Int): ReviewSlot = slot ?: throw CliException("not read here")
        override fun submitReview(number: Int, commit: String, summary: String, verdict: Verdict, comments: List<Draft>, replies: List<Draft>) = Unit
        override fun changedFiles(from: String, to: String) = 0
        override fun resolveThread(threadId: String, resolved: Boolean) = record("resolve $threadId $resolved", threadId)
        override fun editComment(commentId: String, body: String) = record("edit $commentId $body", commentId)
        override fun deleteComment(commentId: String) = record("delete $commentId", commentId)
        override val threads: ThreadSync get() = this
        override val finish: FinishSync get() = this
        override val checks: ChecksSource? = null
        override val viewed: ViewedSync? = null
        private fun record(call: String, id: String) {
            calls += "$call while ${this@HostThreadsTest.threads.pending[id]}"
            refuse?.let { throw CliException(it) }
        }
    }

    private fun review() = number?.let { ReviewTarget.forPr(it, "t", "h", ReviewTarget.baseOn("main", repo), repo, "github.com", unit = ReviewUnit.PR) }
    private fun threads() = HostThreads({ host }, ::review, { it() }, { it() }).also { threads = it }

    @Test
    fun `a host that can't be had mid-review refuses the write and frees it, and a reload says it failed`() {
        var signedOut = false
        var rechecked = 0
        val t = HostThreads({ if (signedOut) throw CliException("Sign in to this repository's host") else host }, ::review, { it() }, { it() }) { rechecked++ }.also { threads = it }
        t.edit(comment, "kept") {}
        assertEquals("a write that went out asks nothing of the sign-in", 0, rechecked)
        signedOut = true
        var refused: Throwable? = null
        t.edit(comment, "new") { refused = it }
        assertEquals("the box gets its text back with why", "Sign in to this repository's host", refused?.message)
        assertEquals("a failed write asks once whether the review's sign-in is lost (spec/gitlab.md, step 7)", 1, rechecked)
        assertEquals("nothing is left saying Saving…", emptyMap<String, String>(), t.pending)
        assertFalse("a reload that can't reach the host says so, never throws", t.reload())
        assertEquals("a reload whose pick failed asks nothing more: picking again owns that", 1, rechecked)
    }

    @Test
    fun `a host without threads or Finish leaves them not read, never a failed read, and refuses a write with why`() {
        val bare = object : ReviewHost by host {
            override val threads: ThreadSync? = null
            override val finish: FinishSync? = null
        }
        answer = listOf(thread)
        slot = GitHubSlot("PR_1", "h", null, false)
        val t = HostThreads({ bare }, ::review, { it() }, { it() }).also { threads = it }
        t.load()
        assertNull("not read, so the reviewer's posted drafts keep showing", t.threads)
        assertTrue("nothing failed: no threads to fetch, no slot to read", t.reload())
        assertNull(t.slot)
        var refused: Throwable? = null
        t.resolve(thread, true) { refused = it }
        assertEquals("TestHost keeps no threads here", refused?.message)
        assertEquals("the host's own calls were never made", emptyList<String>(), calls)
    }

    @Test
    fun `the threads read for one #7 never show on another repository's #7, even when its read fails`() {
        answer = listOf(thread)
        val t = threads()
        t.load()
        assertEquals(listOf(thread), t.threads)
        repo = "acme/parent"
        answer = null // the parent's #7 can't be read
        t.load()
        assertNull("the fork's #7 threads aren't the parent's #7's", t.threads)
        repo = null
        assertEquals("back on the first #7, its threads are still there", listOf(thread), t.threads)
        answer = listOf(thread)
        val forks = GitHubSlot("PR_fork7", "h", null, false).also { slot = it }
        assertTrue(t.reload())
        repo = "acme/parent"
        assertNull("nor its pending-review slot", t.slot)
        repo = null
        assertEquals(forks, t.slot)
        whileReading = { repo = "acme/parent" } // the reviewer moves to the parent's #7 while the fork's #7 is read
        assertFalse("a read of the #7 left behind is no read of the one under way", t.reload())
    }
    private val comment = ThreadComment("me", "old", id = "C1", canEdit = true, canDelete = true, mine = true)
    private val thread = ReviewThread("T1", "a.py", 3, 3, false, "h", false, null, "u", true, listOf(comment))

    @Test
    fun `each write says what it is doing until the host answers, then the threads are read again`() {
        val t = threads()
        var redraws = 0
        t.onChanged(Disposer.newDisposable()) { redraws++ }
        t.edit(comment, "new") { error("not refused") }
        t.delete(comment) { error("not refused") }
        t.resolve(thread, true) { error("not refused") }
        t.resolve(thread, false) { error("not refused") }
        assertEquals(listOf("edit C1 new while Saving…", "reload", "delete C1 while Deleting…", "reload",
            "resolve T1 true while Resolving…", "reload", "resolve T1 false while Unresolving…", "reload"), calls)
        assertEquals(emptyMap<String, String>(), t.pending)
        assertEquals("a redraw when each starts, when its threads come back, and when it ends", 12, redraws)
    }

    @Test
    fun `a read again the host refused (401) asks once whether the review's sign-in is lost`() {
        val asked = mutableListOf<String?>()
        val refusing = object : ReviewHost by host {
            override val threads: ThreadSync = object : ThreadSync by host {
                override fun reviewThreads(number: Int): List<ReviewThread> = throw CliException("Bad credentials", refused = true)
            }
        }
        assertFalse(HostThreads({ refusing }, ::review, { it() }, { it() }) { asked += it.message }.also { threads = it }.reload())
        assertEquals(listOf("Bad credentials"), asked)
    }

    @Test
    fun `a write the host refused (401) reads the threads back on a pick made again, never on its dead token`() {
        val dead = object : ReviewHost by host {
            override val refused = true
            override val threads: ThreadSync = object : ThreadSync by host {
                override fun editComment(commentId: String, body: String) = throw CliException("Bad credentials", refused = true)
                override fun reviewThreads(number: Int): List<ReviewThread> { calls += "read on the dead token"; return emptyList() }
            }
        }
        val picks = mutableListOf<ReviewHost>(dead, host)
        HostThreads({ picks.removeAt(0) }, ::review, { it() }, { it() }).also { threads = it }.edit(comment, "new") {}
        assertEquals(listOf("reload"), calls)
    }

    @Test
    fun `a refusal comes back with the host's reason, after the threads are read again`() {
        val t = threads()
        refuse = "Not Found"
        var reason: String? = null
        t.edit(comment, "new") { reason = it.message; calls += "refused" }
        assertEquals(listOf("edit C1 new while Saving…", "reload", "refused"), calls)
        assertEquals("Not Found", reason)
        assertNull(t.pending["C1"])
    }

    @Test
    fun `threads load for a review on the host, and a branch review reads none`() {
        val t = threads()
        answer = listOf(thread)
        t.load()
        assertEquals(listOf(thread), t.threads)
        number = null
        t.load()
        assertNull(t.threads)
        assertEquals("a branch review never asks the host", listOf("reload"), calls)
    }

    @Test
    fun `a reload says it read only when both the slot and the threads came back`() {
        val t = threads()
        slot = GitHubSlot("PR_1", "h", null, false)
        assertTrue(t.reload())
        answer = null
        assertFalse("threads offline: what the popup shows is old", t.reload())
        answer = emptyList(); val read = GitHubSlot("PR_1", "h", null, false).also { slot = it }; t.reload(); slot = null
        assertFalse("slot unread: Submit would judge with an old one", t.reload())
        assertEquals("the last slot read stays, rather than none", read, t.slot)
        number = null
        assertFalse("a branch review reads nothing", t.reload())
    }

    @Test
    fun `a failed reload keeps the threads shown and redraws nothing`() {
        val t = threads()
        answer = listOf(thread)
        t.load()
        var redraws = 0
        t.onChanged(Disposer.newDisposable()) { redraws++ }
        answer = null
        t.reload()
        assertEquals(listOf(thread), t.threads)
        assertEquals(0, redraws)
    }

    @Test
    fun `a thread sits under its line only in the version the host anchored it to`() {
        val t = threads()
        answer = listOf(thread)
        t.load()
        val change = FileChange("a.py", null, 'M', "b2", 1, 0)
        assertEquals(listOf(thread to 3), t.threadsOn(change, "h"))
        assertEquals(listOf(thread to null), t.threadsOn(change, "older"))
        assertEquals(emptyList<Pair<ReviewThread, Int?>>(), t.threadsOn(change, null))
    }

    @Test
    fun `threads and slot read for a review the reviewer has since left are dropped, not shown as the next one's`() {
        val t = threads()
        answer = listOf(thread)
        t.load()
        val pending = GitHubSlot("PR_7", "h7", null, false)
        slot = pending
        answer = emptyList()
        whileReading = { number = 9 } // Finish's re-read of #7 lands after #9 began
        assertFalse(t.reload())
        assertNull("#7's threads, read before or after, never show while #9 is under way", t.threads)
        assertNull(t.slot)
        whileReading = {}
        t.load()
        assertEquals(emptyList<ReviewThread>(), t.threads)
    }

    @Test
    fun `a load for a review the reviewer has since left doesn't replace the next one's threads`() {
        val t = threads()
        answer = listOf(thread)
        whileReading = { number = 9 }
        t.load()
        assertNull(t.threads)
    }

    @Test
    fun `two reads of one review land in either order, and the one started last wins`() {
        val t = threads()
        val older = thread.copy(id = "T-old")
        val newer = thread.copy(id = "T-new")
        slot = GitHubSlot("PR_7", "h7", null, false)
        answer = listOf(older)
        // while Finish's read waits on the host, an edit's read starts after it and lands first
        whileReading = { whileReading = {}; answer = listOf(newer); assertTrue(t.reload()); answer = listOf(older) }
        assertTrue("an overtaken read of the review under way still read it fine", t.reload())
        assertEquals(listOf(newer), t.threads)
    }

    @Test
    fun `a second write to a thread while the first is on its way is refused with why, and the first lands`() {
        val held = mutableListOf<() -> Unit>()
        threads = HostThreads({ host }, ::review, { held += it }, { it() })
        val failures = mutableListOf<String>()
        threads.resolve(thread, true) { failures += it.message.orEmpty() }
        threads.resolve(thread, false) { failures += it.message.orEmpty() }
        assertEquals(listOf("It is still resolving: wait for that to finish."), failures)
        held.single()()
        assertEquals("resolve T1 true while Resolving…", calls.first())
        assertNull(threads.pending["T1"])
    }

    @Test
    fun `a newer read that fails never drops an older one that read fine`() {
        threads()
        answer = listOf(thread)
        var nested = false
        // while the older read waits on the host, a newer one starts and fails (offline), landing first
        whileReading = { if (!nested) { nested = true; val good = answer; answer = null; threads.reload(); answer = good } }
        threads.reload()
        assertEquals(listOf(thread), threads.threads)
    }

    @Test
    fun `a newer read that brought only the slot never drops the threads an older one read`() {
        threads()
        answer = listOf(thread)
        slot = GitHubSlot("PR_7", "h-old", null, false)
        var nested = false
        // the newer read gets the slot but not the threads (offline), and lands first
        whileReading = { if (!nested) { nested = true; val good = answer; answer = null; slot = GitHubSlot("PR_7", "h-new", null, false); threads.reload(); answer = good } }
        threads.reload()
        assertEquals(listOf(thread), threads.threads)
        assertEquals("the older slot never replaces the newer one", "h-new", (threads.slot as GitHubSlot).head)
    }
}
