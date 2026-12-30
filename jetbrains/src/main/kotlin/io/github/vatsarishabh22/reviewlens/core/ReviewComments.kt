package io.github.vatsarishabh22.reviewlens.core


/**
 * An inline comment written during a review. [line] (1-based) counts in the file version [blob], the one the scope
 * showed, so a draft stays on the line it was written for. [posted] once Finish review sent it ("on <host>").
 * A reply has [replyTo], the GitHub thread it answers; its path, line and blob are the thread's, for listing it.
 */
data class Draft(val path: String, val line: Int, val blob: String, val body: String, val posted: Boolean = false, val replyTo: String? = null, val startLine: Int? = null)

/**
 * A comment or reply still in its box when the review ended: [draft] as typed; [was], the pending comment's words when it
 * edits one; [comment], the posted comment's id on the host when it edits that, in the thread [draft] names.
 */
data class Typing(val draft: Draft, val was: String? = null, val comment: String? = null)

/** Where a comment sits, as the lists say it: `line 15`, or `lines 15–17` for one on several lines. */
fun span(startLine: Int?, line: Int) = if (startLine == null) "line $line" else "lines $startLine–$line"

/** GitHub takes a comment on several lines only inside one block of the diff: every line within 3 of a [changed] one (1-based). */
fun inOneDiffBlock(changed: Set<Int>, from: Int, to: Int) = (from..to).all { n -> changed.any { kotlin.math.abs(it - n) <= 3 } }

/** A comment's body in order: its text, and each ` ```suggestion ` block's lines (a "suggested change"; none = delete the lines), with the lines [Suggestion.reach] it replaces around the comment's own when its header says (GitLab's `suggestion:-2+0`). */
sealed interface BodyPart {
    data class Text(val markdown: String) : BodyPart
    data class Suggestion(val lines: List<String>, val reach: Pair<Int, Int>? = null) : BodyPart {
        /** The lines it replaces, in a comment on [startLine] (null: one line) to [line]: a header counts from the last one. */
        fun replaces(startLine: Int?, line: Int): IntRange = reach?.let { (up, down) -> maxOf(1, line - up)..line + down } ?: (startLine ?: line)..line
    }
}

fun bodyParts(body: String): List<BodyPart> {
    val parts = mutableListOf<BodyPart>()
    var at = 0
    fun text(until: Int) = body.substring(at, until).trim().takeIf { it.isNotEmpty() }?.let { parts += BodyPart.Text(it) }
    for (m in SUGGESTION.findAll(body)) {
        text(m.range.first)
        val (up, down) = m.groupValues.slice(3..4).map(String::toIntOrNull)
        val lines = m.groupValues[5].removeSuffix("\n").takeIf { it.isNotEmpty() }?.split('\n').orEmpty()
        val inset = m.groupValues[1].length
        parts += BodyPart.Suggestion(lines.map { l -> l.drop(l.take(inset).takeWhile { it == ' ' || it == '\t' }.length) }, if (up == null && down == null) null else (up ?: 0) to (down ?: 0))
        at = m.range.last + 1
    }
    text(body.length)
    return parts
}

/** The block Suggest a change puts in the box: the covered [lines] as they are now, for the reviewer to edit. */
fun suggestionBlock(lines: List<String>) = "```suggestion\n" + lines.joinToString("\n") + "\n```"

/** [body] with each suggestion that names no lines of its own saying it replaces the [above] lines over the comment's last one too: GitLab's plain block replaces only that one (measured). */
fun suggestionsReaching(above: Int, body: String) = SUGGESTION.replace(body) { m ->
    if (m.groups[3] ?: m.groups[4] != null) m.value else m.value.replaceFirst("suggestion", "suggestion:-$above+0")
}

/** A fenced block as GitLab and GitHub read it: it ends at a line of at least as many backticks as began it, so it may hold a shorter one; either half of the header stands alone, and inside a list item its own indent is no part of its lines (measured on GitLab). ponytail: one 4 spaces in outside a list is code to them, a suggestion here. */
private val SUGGESTION = Regex("^([ \\t]*)(`{3,})suggestion(?::(?:-(\\d{1,3}))?(?:\\+(\\d{1,3}))?)?[^\\n`]*\\n([\\s\\S]*?)^[ \\t]*\\2`*[ \\t]*$", RegexOption.MULTILINE)

/**
 * The three ways a review can end; [done] how the PR list says it was posted, [posted] how the finish message does,
 * [final] whether the host takes it as the reviewer's answer whatever was read (a comment isn't one).
 */
enum class Verdict(val label: String, val hint: String, val done: String, val posted: String, val final: Boolean) {
    COMMENT("Comment", "Feedback without a verdict", "commented", "Commented", false),
    APPROVE("Approve", "Ready to merge", "approved", "Approved", true),
    REQUEST_CHANGES("Request changes", "Must be addressed before merging", "changes requested", "Requested changes", true),
}

/** Your comments (not replies) the lists show: pending ones, and posted ones while the host's [threads] aren't loaded. */
fun ownComments(drafts: List<Draft>, threads: List<ReviewThread>?): List<Draft> = drafts.filter { it.replyTo == null && (!it.posted || threads == null) }

/** Your pending replies to [thread], shown inside its card and under its row. */
fun pendingReplies(drafts: List<Draft>, thread: ReviewThread): List<Draft> = drafts.filter { !it.posted && it.replyTo == thread.id }

/** The comments Finish review sends: pending ones written on the file versions this scope shows; the rest wait for their scope. */
fun toPost(drafts: List<Draft>, changes: List<FileChange>): List<Draft> {
    val blobs = changes.associate { it.path to it.newBlob }
    return drafts.filter { !it.posted && it.replyTo == null && blobs[it.path] == it.blob }
}

/** The replies Finish review sends: every pending one whose thread GitHub still has ([threads] null: not known, so try). */
fun repliesToPost(drafts: List<Draft>, threads: List<ReviewThread>?): List<Draft> =
    drafts.filter { draft -> !draft.posted && draft.replyTo != null && (threads == null || threads.any { it.id == draft.replyTo }) }

/** What Finish review would post now; the bar's badge, the popup and the post itself all read this one value. */
data class Outbox(val comments: List<Draft>, val replies: List<Draft>) {
    val size get() = comments.size + replies.size
    val text get() = draftsText(comments.size, replies.size)
}

/** "2 comments and 1 reply", or "" when there are neither. */
fun draftsText(comments: Int, replies: Int): String = listOfNotNull(
    comments.takeIf { it > 0 }?.let { "$it comment${if (it > 1) "s" else ""}" },
    replies.takeIf { it > 0 }?.let { "$it repl${if (it > 1) "ies" else "y"}" },
).joinToString(" and ")

/** What Exit says it kept: " 1 comment and 1 reply kept as drafts for next time.", the [unfinished] ones too; "" when nothing is waiting. */
fun keptText(drafts: List<Draft>, unfinished: Int): String {
    val waiting = drafts.filter { !it.posted }
    val text = draftsText(waiting.count { it.replyTo == null }, waiting.count { it.replyTo != null })
    return (if (text.isEmpty()) "" else " $text kept as drafts for next time.") + when (unfinished) {
        0 -> ""
        1 -> " Your unfinished comment is kept too."
        else -> " Your $unfinished unfinished comments are kept too."
    }
}
