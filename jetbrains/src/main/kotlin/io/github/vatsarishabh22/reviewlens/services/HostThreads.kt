package io.github.vatsarishabh22.reviewlens.services

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.text.StringUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The review's threads on the host and the viewer's slot there: read at load, read again before Finish, and changed at
 * once (edit or delete a posted comment, resolve or reopen a thread; spec: posted is public, so these can't wait for
 * Finish). Each write runs off EDT, then the threads are read again so the views show what the host now has. The views
 * only draw: [pending] says what is on its way, [onChanged] when to redraw.
 */
@Service(Service.Level.PROJECT)
class HostThreads internal constructor(
    private val host: () -> ReviewHost,
    /** The PR under review, or null (none, or a branch review). */
    private val review: () -> ReviewTarget?,
    private val pool: (() -> Unit) -> Unit,
    private val onEdt: (() -> Unit) -> Unit,
    /** A write or a read again failed: a refused one (401) loads the review again ([ReviewService.recheck]), off EDT. */
    private val recheck: (Throwable) -> Unit = {},
) {
    constructor(project: Project) : this(
        host = { ReviewService.of(project).callHost() },
        review = { ReviewService.of(project).meta?.target?.takeIf { it.prNumber != null } },
        pool = { ApplicationManager.getApplication().executeOnPooledThread(it) },
        onEdt = { ApplicationManager.getApplication().invokeLater(it, project.disposed) },
        recheck = { ReviewService.of(project).recheck(it) },
    )

    /** Everyone's threads on the review, read at load; null for a branch review or when the host didn't answer. */
    val threads: List<ReviewThread>? get() = threadsRead?.takeIf { it.first == review()?.key }?.second
    /** The viewer's slot as Finish review last read it; null when it wasn't read or the host didn't answer. */
    val slot: ReviewSlot? get() = slotRead?.takeIf { it.first == review()?.key }?.second

    // each answer carries the key of the PR it was read for (origin's #7 and a parent's #7 are two), so one never shows
    // for another and a failed read needn't clear it
    @Volatile private var threadsRead: Pair<String, List<ReviewThread>>? = null
    @Volatile private var slotRead: Pair<String, ReviewSlot>? = null

    private val writing = ConcurrentHashMap<String, String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** What each comment or thread on its way to the host says meanwhile ("Saving…"), by its id. */
    val pending: Map<String, String> get() = HashMap(writing)

    fun onChanged(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    /** At load: the review's threads, or none. The loader redraws; runs the host's CLI: off EDT. */
    fun load(on: () -> ReviewHost = host) {
        val ticket = ticket()
        val target = review() ?: return
        val number = target.prNumber ?: return
        keep(target, ticket, fetch(number, on).getOrNull(), null)
    }

    /**
     * Reads the threads and the viewer's slot again (Finish review does, so a thread resolved or deleted meanwhile, or a
     * review started on the host's website, is said before anything posts). Off EDT. False when either read failed: the
     * last ones stay, and the caller says they may be old.
     */
    fun reload(on: () -> ReviewHost = host): Boolean {
        val ticket = ticket()
        val target = review() ?: return false
        val number = target.prNumber ?: return false
        // one pick for both reads: a review whose pick no longer works picks again, and a stuck keychain waits once, not per read
        val picked = runCatching(on)
        // a host without Finish has no slot to read, one without threads none to fetch: neither is a failed read
        val read = picked.mapCatching { it.finish?.reviewSlot(number) }.onFailure { thisLogger().info("Host pending review not read", it) }
        val fetched = fetch(number) { picked.getOrThrow() }
        // a refused read (401) is the review's sign-in lost, as for a write, so Finish's Submit already knows; asked once per reload
        listOf(read, fetched).firstNotNullOfOrNull { (it.exceptionOrNull() as? CliException)?.takeIf(CliException::refused) }?.let(recheck)
        val current = keep(target, ticket, fetched.getOrNull(), read.getOrNull())
        if (current && fetched.getOrNull() != null) changed()
        return current && read.isSuccess && fetched.isSuccess
    }

    private var started = 0L
    private var threadsWritten = 0L
    private var slotWritten = 0L

    /** Numbers each read as it starts, so the answers can be put back in that order whatever order they land in. */
    private fun ticket() = synchronized(this) { ++started }

    /**
     * Writes what read [ticket] got for PR [target] only while that PR is still the review under way (an answer that
     * lands after the reviewer moved on is dropped), and only when no read started after it was written already (two
     * reads of one PR, a Finish check and the one after an edit, land in either order). The threads and the slot each
     * keep their own newest: a newer read that brought only one of them never drops the other from an older read that
     * brought it. One lock for every write. True while the PR is the one under way: a read overtaken still read it fine.
     */
    private fun keep(target: ReviewTarget, ticket: Long, threads: List<ReviewThread>?, slot: ReviewSlot?): Boolean = synchronized(this) {
        (review()?.key == target.key).also { current ->
            if (current && threads != null && ticket > threadsWritten) { threadsRead = target.key to threads; threadsWritten = ticket }
            if (current && slot != null && ticket > slotWritten) { slotRead = target.key to slot; slotWritten = ticket }
        }
    }

    /** [change]'s threads, each with the line it sits under in the file at [scopeEnd], or null when it is only listed. */
    fun threadsOn(change: FileChange, scopeEnd: String?): List<Pair<ReviewThread, Int?>> {
        val end = scopeEnd ?: return emptyList()
        return threads.orEmpty().filter { it.path == change.path }.map { it to it.lineAt(end) }
    }

    /** [saved] hears on EDT that the host took it; [failed] gets its refusal, so the caller can reopen the box with [body]: nothing typed is lost. */
    fun edit(comment: ThreadComment, body: String, saved: () -> Unit = {}, failed: (Throwable) -> Unit) = write(comment.id, "Saving…", failed, saved) { it.editComment(comment.id, body) }

    fun delete(comment: ThreadComment, failed: (Throwable) -> Unit) = write(comment.id, "Deleting…", failed) { it.deleteComment(comment.id) }

    fun resolve(thread: ReviewThread, resolved: Boolean, failed: (Throwable) -> Unit) =
        write(thread.id, if (resolved) "Resolving…" else "Unresolving…", failed) { it.resolveThread(thread.id, resolved) }

    /** The review's threads, null inside when the host keeps none (so they stay "not read" and your posted drafts keep showing); a failure when the read failed. */
    private fun fetch(number: Int, on: () -> ReviewHost = host): Result<List<ReviewThread>?> =
        runCatching { on().threads?.reviewThreads(number)?.map(::withOurLineEnds) }.onFailure { thisLogger().info("Host review threads not loaded", it) }

    /** One write per thread or comment at a time: a second, while the first is on its way, is refused with why. */
    private fun write(id: String, saying: String, failed: (Throwable) -> Unit, done: () -> Unit = {}, call: (ThreadSync) -> Unit) {
        writing.putIfAbsent(id, saying)?.let { return failed(IllegalStateException("It is still ${it.lowercase().removeSuffix("…")}: wait for that to finish.")) }
        changed()
        pool {
            val picked = runCatching(host)
            val sent = picked.mapCatching { h -> call(h.threads ?: throw CliException("${h.name} keeps no threads here")) }
            // a 401 no renewal replaced is the review's sign-in lost (spec/gitlab.md, step 7), as for Finish
            sent.exceptionOrNull()?.let(recheck)
            // read back on the write's own pick, none when it found no host; a refused one's token is done, so picked again
            reload(if (picked.getOrNull()?.refused == true) host else { { picked.getOrThrow() } })
            onEdt {
                writing -= id
                sent.fold({ done() }, failed)
                changed()
            }
        }
    }

    /** Listeners redraw, so they always hear it on EDT, whichever thread changed what. */
    private fun changed() = onEdt { listeners.forEach { it() } }

    companion object {
        fun of(project: Project): HostThreads = project.service()
    }
}

/** [thread] with \n in every comment, whatever host it came from: one typed on Windows holds \r\n, which no editor document takes, so its Edit would open no box. */
private fun withOurLineEnds(thread: ReviewThread) = thread.copy(comments = thread.comments.map { it.copy(body = StringUtil.convertLineSeparators(it.body)) })
