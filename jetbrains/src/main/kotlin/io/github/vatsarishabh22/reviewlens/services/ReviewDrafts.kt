package io.github.vatsarishabh22.reviewlens.services

import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*

/**
 * The review's draft comments and summary, and posting them; the drafts are saved in [ReviewMeta.drafts] through
 * [ReviewService.update], the summary in [ReviewMeta.summary] by its review's key, as its box can outlive the review.
 */
@Service(Service.Level.PROJECT)
class ReviewDrafts(private val project: Project) : Disposable {

    private val review = ReviewService.of(project) // held: [dispose] can't look a service up

    /** The Finish summary as its box holds it, by its review's key, until it is saved or posted. */
    @Volatile private var typed: Pair<String, String>? = null

    /** The review whose saved summary couldn't be read when its box opened: what is typed there never replaces it. */
    @Volatile private var unread: String? = null

    /** The summary of review [key]: what its box held last, else what is saved; null when that can't be read. */
    fun summary(key: String): String? {
        unread = null
        typed?.takeIf { it.first == key }?.let { return it.second }
        return runCatching { review.git?.let { ReviewMeta.load(it, key) }?.summary.orEmpty() }
            .onFailure { thisLogger().warn("Finish summary not read", it); unread = key }.getOrNull()
    }

    fun typeSummary(key: String, text: String) { typed = key to text }

    /**
     * The summary's box closes: what it held is saved with its own review, whichever is under way now, else given back in a
     * notice; a failed save keeps it for its box too, but never where the saved one couldn't be read.
     */
    fun keepSummary() {
        val text = typed?.second ?: return
        val why = saveSummary() ?: return
        if (text.isNotBlank()) notify(project, "Your summary wasn't saved", "$why. Copy it to keep it.", NotificationType.WARNING, copyText(project, text))
    }

    /** Saves what the summary's box held; why it couldn't, else null. */
    private fun saveSummary(): String? {
        val (key, text) = typed ?: return null
        val unreadable = couldNot("read")
        if (unread == key) return unreadable.also { typed = null }
        return runCatching { ReviewMeta.change(review.git!!, key) { it!!.copy(summary = text.ifBlank { null }) } }
            .onSuccess { typed = null }.onFailure { thisLogger().warn("Finish summary not saved", it) }.exceptionOrNull()?.let { (it as? CliException)?.message ?: unreadable } // the file gone: nothing to add it to
    }

    /** The project closes, its Finish box maybe still open. */
    override fun dispose() { saveSummary() }

    /** Comments on [change]'s file as this scope shows it; posted ones stay visible as "on <host>" until the host's own threads are loaded. */
    fun on(change: FileChange): List<Draft> = mine().filter { it.path == change.path && it.blob == change.newBlob }

    /** [ownComments] of this review. */
    fun mine(): List<Draft> = ownComments(review.meta?.drafts.orEmpty(), HostThreads.of(project).threads)

    /** [pendingReplies] to [thread]. */
    fun repliesTo(thread: ReviewThread): List<Draft> = pendingReplies(review.meta?.drafts.orEmpty(), thread)

    /** What Finish review would post now: comments on the versions this scope shows, and replies to threads GitHub still has. */
    fun outbox(): Outbox = review.meta?.drafts.orEmpty().let { Outbox(toPost(it, review.changes), repliesToPost(it, HostThreads.of(project).threads)) }

    fun add(change: FileChange, line: Int, body: String, startLine: Int? = null) = update(NOT_SAVED) { it + Draft(change.path, line, change.newBlob, body, startLine = startLine) }

    /** A reply to [thread], shown under [change]'s line [line]; posted with the review, into the thread. */
    fun reply(change: FileChange, line: Int, thread: ReviewThread, body: String) = update(NOT_SAVED) { it + Draft(change.path, line, change.newBlob, body, replyTo = thread.id) }

    /** Replaces a pending comment's text, keeping its line and its place among the drafts. Each change says whether it was made ([update]). */
    fun edit(draft: Draft, body: String) = changePending(draft, NOT_SAVED) { it.copy(body = body) }

    /** Removes a pending comment; the way out when GitHub refuses one, which would otherwise block every Finish review. */
    fun delete(draft: Draft) = changePending(draft, "Your comment wasn't deleted" to "") { null }

    /** Whether [draft] still waits for Finish: not posted or deleted since, its review not ended. */
    fun waits(draft: Draft): Boolean = !draft.posted && draft in review.meta?.drafts.orEmpty()

    /** [draft] made what [to] says, null deletes it; refused and said when it no longer [waits], by the file too, as another IDE on this folder may have posted it. */
    private fun changePending(draft: Draft, unsaved: Pair<String, String>, to: (Draft) -> Draft?): Boolean {
        var found = false
        // the first one only: two comments may say the same on one line
        val saved = waits(draft) && update(unsaved) { drafts -> val at = drafts.indexOf(draft); found = at >= 0; drafts.mapIndexedNotNull { i, it -> if (i == at) to(it) else it } }
        if (waits(draft) && !saved) return false // it couldn't be changed now, which [update] said
        if (!found) notifyInReview(project, "That comment is no longer pending", "It was posted or deleted, or its review ended, so it can't be edited or deleted here.", NotificationType.WARNING)
        return found
    }

    /**
     * Posts the pending comments and replies with [summary] and [verdict] as one GitHub review, remembers [verdict], and
     * returns what went ("1 comment and 1 reply"). Once posted it never fails: a file that can't be saved then is said, as after a restart its
     * drafts read as pending again. Calls the host: call off EDT.
     */
    fun submit(summary: String, verdict: Verdict): String {
        // read first: another IDE on this folder may have posted some of them; and a file that can't be saved fails here, as
        // once posted, the drafts it still holds would post again
        review.update { it }
        val meta = review.meta ?: error("No review in progress")
        val number = meta.target.prNumber ?: error("Only a ${ReviewHosts.unitOf(review.git).noun} can be reviewed on its host")
        if (ReviewLifecycle(review.git!!).active()?.head != review.scopeEnd) throw CliException("This review was changed in another IDE. Exit and start it again here")
        val sending = outbox() // the comments on the files as this window shows them, so they post on its commit ([ReviewService.scopeEnd]), the one checked out
        val host = review.callHost()
        (host.finish ?: throw CliException("${host.name} takes no review here")).submitReview(number, review.scopeEnd!!, summary, verdict, sending.comments, sending.replies)
        val sent = (sending.comments + sending.replies).toSet()
        typed = null // posted: the box closing after this saves nothing back
        // a saved summary its box couldn't show didn't go: it stays
        val kept = unread == meta.target.key
        try { review.updateHappened { m -> m.copy(drafts = m.drafts?.map { if (it in sent) it.copy(posted = true) else it }, summary = m.summary.takeIf { kept }, verdict = verdict) } } catch (e: CliException) {
            notify(project, "Posted on ${host.name}, but not saved here", "${e.message}." +
                if (sent.isEmpty()) "" else " If these comments still show as pending later, delete them, or Finish will post them again.", NotificationType.WARNING)
        }
        return sending.text
    }

    /**
     * A change to the drafts; true when made. Refused, with a notice, while Finish posts them: a draft changed meanwhile
     * would post as it was and then stay pending, to post again. A file that can't be saved changes nothing: said, titled and
     * ended by [unsaved]. EDT, as Finish's claim is.
     */
    private fun update(unsaved: Pair<String, String>, change: (List<Draft>) -> List<Draft>): Boolean {
        if (review.ending == ReviewService.Ending.POSTING) return !refusedBusy(project, "Changing a comment")
        return review.updateOrSay(unsaved.first, unsaved.second) { it.copy(drafts = change(it.drafts.orEmpty())) }
    }

    companion object {
        private val NOT_SAVED = "Your comment isn't saved yet" to " Your text is still in the box."

        fun of(project: Project): ReviewDrafts = project.service()
    }
}
