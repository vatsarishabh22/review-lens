package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonObject
import io.github.vatsarishabh22.reviewlens.core.*
import java.net.URLEncoder

/**
 * Finish review on [project]'s merge requests (spec/gitlab.md, Finish review on GitLab): GitLab has no one call for it, so
 * each comment and reply is made a draft, an approval is given, and one note publishes the lot. [changedLines]: what changed
 * between two commits, as the checkout's git says; [threads]: which are resolved now.
 */
internal class GitLabFinish(
    private val api: GitLabApi, private val project: String,
    private val changedLines: (ScopeRange) -> Map<String, LineChanges>, private val threads: ThreadSync,
) : FinishSync {
    // ponytail: the newest 100 pushes and 100 of your drafts; a comment on an older push waits, as one written inside a push does
    override fun reviewSlot(number: Int) = GitLabSlot(api.get("${mr(number)}/versions?per_page=100", READ_TIMEOUT_MS).asJsonArray.mapNotNull { pushOf(it.asJsonObject) }, draftsOn(number).map { it.str("discussion_id") })

    /** A refusal at any step deletes the drafts this call made and takes back its approval, so nothing posts by halves, and throws GitLab's reason. */
    override fun submitReview(number: Int, commit: String, summary: String, verdict: Verdict, comments: List<Draft>, replies: List<Draft>) {
        val slot = reviewSlot(number)
        slot.refusal(verdict, summary, Outbox(comments, replies), commit)?.let { throw CliException(it) }
        val push = slot.pushes.firstOrNull { it.head == commit } // none only with no comment to place ([GitLabSlot.held])
        val lines = if (push == null || comments.isEmpty()) emptyMap() else changedLines(ScopeRange(push.base, commit))
        // GitLab refuses a reply that says so from someone who may not resolve: theirs opens the thread again
        val resolved = if (replies.isEmpty()) emptySet() else threads.reviewThreads(number).filter { it.resolved && it.canResolve }.map { it.id }.toSet()
        val attempt = Attempt(number)
        try {
            comments.forEach { attempt.comment(it, commentBody(it, push!!, lines[it.path])) }
            replies.groupBy { it.replyTo!! }.forEach { (thread, all) -> attempt.draft(replyBody(thread, all, thread in resolved)) }
            if (verdict == Verdict.APPROVE) attempt.approve(commit)
            // an approval with nothing to say is whole already: a note would only add GitLab's "left review comments"
            if (verdict != Verdict.APPROVE || summary.isNotBlank() || comments.size + replies.size + slot.started > 0) attempt.publish(verdict, summary)
        } catch (thrown: Exception) {
            throw attempt.undone(thrown as? CliException ?: attempt.unread())
        }
    }

    /** What one Finish has put on merge request [number] so far, and how it is taken back. */
    private inner class Attempt(private val number: Int) {
        private val drafts = mutableSetOf<Long>()
        private var approved = false

        /** Something may still land or stay whatever is deleted now, so nothing is. */
        private var loose = false

        /** Makes one draft; its answer. */
        fun draft(body: Map<String, Any?>): JsonObject = post("draft_notes", body).also { drafts += it.long("id") ?: throw unread() }

        /** [draft] for the new comment [c]; one GitLab can't place, which publishing leaves behind without a word (measured), is refused. */
        fun comment(c: Draft, body: Map<String, Any?>) {
            if (draft(body).str("line_code") == null) throw CliException("GitLab can't place your comment on ${c.path} ${span(c.startLine, c.line)}: write it on another line, or delete it")
        }

        /** Approves [commit] and no later push, unless you approved already: GitLab refuses a second one. */
        fun approve(commit: String) {
            if ((api.get("${mr(number)}/approvals", READ_TIMEOUT_MS) as? JsonObject)?.get("user_has_approved")?.takeUnless { it.isJsonNull }?.asBoolean == true) return
            try {
                api.post("${mr(number)}/approve", mapOf("sha" to commit), WRITE_TIMEOUT_MS)
                approved = true
            } catch (e: CliException) {
                approved = e.timedOut // it may have landed: taken back too
                if (e.status == 409) throw CliException(GitLabSlot.LATEST_ONLY)
                if (!e.refused) throw e
                api.get("user", READ_TIMEOUT_MS) // the same 401 as for a token GitLab won't take: answered, you are signed in
                throw CliException("GitLab refused the approval (401)")
            }
        }

        /** Publishes every draft with [summary] and [verdict]'s word by one note, GitLab's command on its first line. */
        fun publish(verdict: Verdict, summary: String) {
            val word = if (verdict == Verdict.REQUEST_CHANGES) "requested_changes" else "reviewed"
            val note = try { post("notes", mapOf("body" to "$COMMAND $word\n\n$summary".trim())) } catch (e: CliException) {
                // stopped unanswered: a publish lands whole or not at all, and only one that landed takes the drafts (measured)
                if (e.timedOut && drafts.isNotEmpty() && left()?.isEmpty() == true) return
                throw e
            }
            if (note.str("body")?.startsWith(COMMAND) == true) { // a command GitLab doesn't know is posted as text, the drafts not (measured)
                loose = !done { api.delete("${mr(number)}/notes/${note.long("id")}", WRITE_TIMEOUT_MS) }
                throw CliException("GitLab didn't run its $COMMAND command")
            }
            // one left behind, or no telling: the rest is posted, so no undo, and never said as nothing posted
            if (drafts.isNotEmpty() && left()?.isEmpty() != true) { loose = true; throw CliException("GitLab may have left some comments as drafts") }
        }

        /** Takes back what this attempt did, and says why it failed ([e]); can't tell when something may be left or still land. */
        fun undone(e: CliException): CliException {
            val gone = !loose && (drafts.map { done { api.delete("${mr(number)}/draft_notes/$it", WRITE_TIMEOUT_MS) } } +
                (!approved || done(orStatus = 404) { api.post("${mr(number)}/unapprove", emptyMap(), WRITE_TIMEOUT_MS) })).all { it }
            return finishFailure(e, gone, GitLabKind.name)
        }

        /** An answer that can't be read: what the call did is unknown. */
        fun unread(): CliException { loose = true; return CliException("GitLab's answer couldn't be read", timedOut = true) }

        private fun post(what: String, body: Map<String, Any?>): JsonObject = try {
            api.post("${mr(number)}/$what", body, WRITE_TIMEOUT_MS) as? JsonObject ?: throw unread()
        } catch (e: CliException) { loose = e.timedOut; throw e }

        /** This attempt's drafts still on GitLab; null when it doesn't say, a full page of them included. */
        private fun left(): Set<Long>? = runCatching { draftsOn(number) }.getOrNull()?.takeIf { it.size < PAGE }?.mapNotNull { it.long("id") }?.intersect(drafts)

        private fun done(orStatus: Int? = null, call: () -> Unit) = runCatching(call).fold({ true }, { orStatus != null && (it as? CliException)?.status == orStatus })
    }

    /** Your drafts on merge request [number], those begun on GitLab's page too. */
    private fun draftsOn(number: Int): List<JsonObject> = api.get("${mr(number)}/draft_notes?per_page=$PAGE", READ_TIMEOUT_MS).asJsonArray.map { it.asJsonObject }

    private fun mr(number: Int) = "projects/${URLEncoder.encode(project, Charsets.UTF_8)}/merge_requests/$number"

    private companion object {
        const val COMMAND = "/submit_review"
        const val PAGE = 100
    }
}

/** GitLab's [ReviewSlot]: the MR's [pushes], newest first, and the [drafts] you have on it, which publishing posts too, each as the thread it answers (null: none). */
internal data class GitLabSlot(val pushes: List<Push>, val drafts: List<String?>) : ReviewSlot {
    override val started get() = drafts.size
    override val open get() = drafts.isNotEmpty()

    override fun denied(verdict: Verdict, scopeEnd: String) = if (verdict == Verdict.APPROVE && scopeEnd != pushes.firstOrNull()?.head) LATEST_ONLY else null

    override fun held(outbox: Outbox, scopeEnd: String): String? {
        if (outbox.comments.isNotEmpty() && pushes.none { it.head == scopeEnd })
            return "GitLab takes new comments only on the last commit of a push, and this scope ends inside one. Review up to the latest push to post yours."
        if (outbox.replies.any { restId(it.replyTo!!) in drafts })
            return "You have an unpublished reply on GitLab to a thread you reply to here, and GitLab keeps one a thread. Publish or delete that one first."
        // a longer one would replace only the last of its lines, the rest left in twice (measured)
        return outbox.comments.firstOrNull { c -> bodyParts(c.body).any { it is BodyPart.Suggestion && (it.reach?.first ?: (c.line - (c.startLine ?: c.line))) > SUGGESTED_ABOVE } }?.let {
            "GitLab takes a suggestion for up to $SUGGESTED_ABOVE lines above its own, and yours on ${it.path} ${span(it.startLine, it.line)} is for more. Suggest fewer lines, or delete it."
        }
    }

    companion object {
        const val LATEST_ONLY = "GitLab approves only the latest push. Review up to it to approve."
        private const val SUGGESTED_ABOVE = 100
    }
}
