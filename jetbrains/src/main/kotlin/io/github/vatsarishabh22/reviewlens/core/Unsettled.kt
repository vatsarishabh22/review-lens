package io.github.vatsarishabh22.reviewlens.core

/**
 * A Finish on its way to the host, saved before it goes, that nobody has settled yet: a call stopped unanswered, or the IDE
 * closed meanwhile (spec/README.md, An unsettled Finish). The comments and replies [sent], as the drafts keep them; the account
 * it went [by]; your comments [known] to be there before it with the words of one of them; the [summary] it carried.
 * [resent]: it was sent again, and the host still keeps some of it unpublished.
 */
data class Unsettled(val by: String? = null, val sent: List<Draft>, val known: List<String>, val summary: String? = null, val resent: Boolean? = null) {

    /** Which of [sent] show among [threads], each comment there standing for one of them, and this Finish without those: a later read never takes the same comment for another. [only]: that comment alone. */
    fun landed(threads: List<ReviewThread>, only: String? = null): Pair<List<Draft>, Unsettled> {
        val there = yours(threads).filter { it.id !in known && (only == null || it.id == only) }
        val left = there.associate { it.id to it.words }.toMutableMap()
        val taken = mutableSetOf<String>()
        val landed = sent.filter { draft ->
            val at = there.firstOrNull { it.holds(draft, left.getValue(it.id)) } ?: return@filter false
            left[at.id] = "\n\n${left[at.id]}\n\n".replaceFirst("\n\n${words(draft.body)}\n\n", "\n\n").trim()
            taken.add(at.id); true
        }
        return landed to copy(sent = sent.minusEach(landed), known = known + taken)
    }

    /** One of your comments on the host: [first] in its thread, or a reply. */
    private class Yours(val id: String, val thread: ReviewThread, val first: Boolean, val words: String) {
        /** Whether what is [left] of it is [draft]'s: a comment's whole text, or a paragraph of a reply, as replies to one thread may go as one. */
        fun holds(draft: Draft, left: String) = words(draft.body).let { words ->
            if (draft.replyTo == null) first && thread.path == draft.path && left == words
            else thread.id == draft.replyTo && "\n\n$words\n\n" in "\n\n$left\n\n"
        }
    }

    companion object {
        /** [sent] going out now as [by], [there] being the host's threads before it, after [before] if that one is unsettled still. */
        fun going(by: String?, sent: List<Draft>, there: List<ReviewThread>, summary: String, before: Unsettled?): Unsettled {
            val same = yours(there).filter { mine -> sent.any { mine.holds(it, mine.words) } }.map { it.id }
            val open = before?.sent.orEmpty()
            return Unsettled(by, open + sent, (before?.known.orEmpty() + same).distinct(), summary.ifBlank { null }, true.takeIf { open.isNotEmpty() })
        }

        private fun yours(threads: List<ReviewThread>) = threads.flatMap { t -> t.comments.mapIndexedNotNull { i, c -> if (c.mine) Yours(c.id, t, i == 0, words(c.body)) else null } }

        /**
         * [body] as every host gives it back: GitLab writes a suggestion's reach into it, runs and removes a line that is a
         * command, and drops blank ends and `\r` (measured). Taken out of both sides, so it costs no match on GitHub; a text
         * of such lines only is held as written, never as nothing.
         */
        private fun words(body: String) = body.replace("\r\n", "\n").replace(REACH, "$1").replace(COMMAND, "").trim().ifEmpty { body.trim() }
        private val REACH = Regex("(?m)^([ \\t]*`{3,}suggestion):[-+0-9]+")
        private val COMMAND = Regex("(?m)^/[a-z_]+.*\n?")
    }
}

/** What a read of the host said of an unsettled Finish: which comments of it are [posted], and which are pending [again]. */
data class Settled(val posted: List<Draft>, val again: List<Draft>)

/**
 * This review once [threads], read with nothing of yours unpublished on the host, are held against its unsettled Finish: what
 * shows there is posted. The rest is pending again only when the read is [final]: one right after a stopped call proves what
 * landed, never what won't. Its summary can't be read back: it stays, for the Finish box to say.
 * [only]: by that comment of yours alone.
 */
fun ReviewMeta.settled(threads: List<ReviewThread>, final: Boolean, only: String? = null): Pair<ReviewMeta, Settled> {
    val now = uncertain ?: return this to Settled(emptyList(), emptyList())
    val (landed, open) = now.landed(threads, only)
    val rest = open.sent
    val left = if (!final && rest.isNotEmpty()) open
        else now.copy(sent = emptyList(), known = emptyList(), resent = null).takeIf { it.summary != null }
    return posted(landed).copy(uncertain = left) to Settled(landed, if (final) rest else emptyList())
}

/** This review with each of [sent] posted, one draft for each. */
fun ReviewMeta.posted(sent: List<Draft>): ReviewMeta {
    val left = sent.toMutableList()
    return copy(drafts = drafts?.map { if (left.remove(it)) it.copy(posted = true) else it })
}

/** Without each of [others], once for each time it is there. */
fun List<Draft>.minusEach(others: List<Draft>): List<Draft> = others.toMutableList().let { left -> filterNot { left.remove(it) } }
