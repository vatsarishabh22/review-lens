package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.JSeparator
import javax.swing.SwingConstants
import javax.swing.UIManager
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent

/**
 * Finish review: summary and verdict go to GitHub as one review, or "Mark as reviewed" posts nothing; either way the
 * review then ends. Shown under [anchor], or centred in the window when there is none (the "All files viewed" balloon).
 * It opens at once and reads the threads again inside, so a thread resolved or deleted since the review loaded is said
 * before anything posts; Submit waits for that read, Mark as reviewed doesn't (it posts nothing).
 */
fun showFinishReview(project: Project, anchor: JComponent?) {
    if (!refusedBusy(project, "Finish review")) openFinishReview(project, anchor)
}

/** What the Finish popup says: its fine print, the drafts warning (only when nothing is posted), and the button. */
data class FinishWords(val fineprint: String, val keep: String?, val submit: String)

/**
 * The words for finishing with [verdict] (null: Mark as reviewed): what goes out ([outbox], plus the [started] comments
 * of a review begun on the host's website), or why it is [held]; the [waiting] comments of other scopes; files viewed.
 */
fun finishWords(verdict: Verdict?, outbox: Outbox, started: Int, held: String?, waiting: Int, viewed: Int, total: Int, host: String): FinishWords {
    val fromHost = "${draftsText(started, 0)} you started on $host"
    val posting = when {
        held != null -> held
        outbox.size > 0 -> "${outbox.text} will be posted with it, as one review." + if (started > 0) " So ${if (started == 1) "is" else "are"} the $fromHost." else ""
        started > 0 -> "The $fromHost will be posted with it."
        else -> "No inline comments yet."
    }
    val later = if (waiting > 0) " $waiting more ${if (waiting == 1) "waits for the scope it was" else "wait for the scopes they were"} written in." else ""
    // with nothing posted, the warning says what happens to the drafts instead of "will be posted"
    val keep = if (verdict == null && outbox.size > 0) "Your ${outbox.text} won't be posted; ${if (outbox.size > 1) "they're" else "it's"} kept for next time." else null
    return FinishWords((if (keep != null) "" else "$posting$later ") + "$viewed of $total files viewed.", keep, if (verdict == null) "Finish review" else "Submit to $host")
}

/** What an unsettled Finish says in place of "will be posted", and whether it may be sent [again]; else Submit waits for it. */
data class Hold(val words: String, val again: Boolean = false)

/**
 * How [last], a Finish not known to have reached [host], stands (spec/README.md, An unsettled Finish): null when nothing of it
 * is unsettled. [slot] is as the read since says it, that read [checked]; [viewer] is who a Finish goes as now, [outbox] what was written since.
 */
fun holdOf(last: Unsettled?, slot: ReviewSlot?, checked: Boolean?, viewer: String?, outbox: Outbox, host: String): Hold? = when {
    last == null || last.sent.isEmpty() -> null
    last.by != null && viewer != null && !last.by.equals(viewer, ignoreCase = true) -> Hold("Your last Finish went as ${last.by}, and only that account sees what is unpublished on $host. Switch back to ${last.by} to finish.")
    checked == null -> Hold("Checking what your last Finish posted…")
    !checked || slot == null -> Hold("Couldn't read from $host what your last Finish posted. Open Finish review again to check.")
    !slot.open -> Hold("Your last Finish doesn't show on $host yet. Open Finish review again to check once more.")
    last.resent == true -> Hold("$host still keeps some of your last Finish unpublished. Publish or delete it on $host, then open Finish review again.")
    slot.started == 0 -> Hold("Your last Finish stopped: a review of yours waits on $host with no comments in it. Write a summary and send it again, or delete it on $host.", again = true)
    else -> (if (slot.started > 1) "wait" to "them" else "waits" to "it").let { (wait, it) ->
        Hold("Your last Finish stopped: ${draftsText(slot.started, 0)} of yours $wait on $host unpublished. Send again publishes $it and adds no comment twice." +
            if (outbox.size > 0) " ${outbox.text} you wrote since will be posted too." else "", again = true)
    }
}

/** What a check of your last Finish found on [host]; null when there was nothing to find. */
fun settledNote(settled: Settled?, host: String): String? = settled?.let { s ->
    fun text(drafts: List<Draft>) = draftsText(drafts.count { it.replyTo == null }, drafts.count { it.replyTo != null })
    listOfNotNull(text(s.posted).takeIf { it.isNotEmpty() }?.let { "Your last Finish did post $it on $host." }, text(s.again).takeIf { it.isNotEmpty() }?.let { "Your last Finish didn't post $it: pending again." })
        .joinToString(" ").ifEmpty { null }
}

/** Said of a [last] Finish whose comments are settled or can be sent [again], or that had none: its verdict, or its summary while the box holds the same [summary], may be posted, and neither can be read back. */
fun summaryDoubt(last: Unsettled?, summary: String, host: String, again: Boolean = false): String? = when {
    last == null || last.sent.isNotEmpty() && !again -> null
    last.summary == null && last.sent.isEmpty() -> "Your last Finish may have reached $host. Check there before you send it again."
    last.summary == summary.trim() -> "Your last Finish may have posted this summary. Check $host before you send it again."
    else -> null
}

/** What changed on [host] under your pending replies: a thread resolved meanwhile (the reply still posts; from someone who may not resolve it, it may open the thread again), or one deleted (it waits). */
fun replyNotes(replies: List<Draft>, threads: List<ReviewThread>?, host: String): List<String> {
    if (threads == null) return emptyList()
    val byId = threads.associateBy { it.id }
    val replied = replies.filter { !it.posted && it.replyTo != null }
    val resolved = replied.mapNotNull { byId[it.replyTo] }.filter { it.resolvedByOther }.distinct().map {
        "${it.resolvedBy ?: "Someone"} resolved a thread you replied to since the review loaded. ${it.replyPosts}"
    }
    val gone = replied.count { it.replyTo !in byId }
    return resolved + listOfNotNull(gone.takeIf { it > 0 }?.let {
        if (it == 1) "1 reply is on a thread that's gone from $host. It won't post and stays as a draft."
        else "$it replies are on threads that are gone from $host. They won't post and stay as drafts."
    })
}

/** Why choice [choice] (null: Mark as reviewed) can't be picked now, or null: the one lock its radio and Submit both read. */
fun choiceLock(choice: Verdict?, markLocked: String?, slot: ReviewSlot?, scopeEnd: String): String? = if (choice == null) markLocked else slot?.denied(choice, scopeEnd)

/**
 * Why Submit can't go with [verdict] now (said on hover), or null: first the choice's own lock ([choiceLock]), which can
 * close while it stays picked (a file unticked with the popup open); then the host's comments being read again, then an
 * unsettled Finish that has to wait ([hold]), then the host's refusal of that review.
 */
fun submitBlocker(verdict: Verdict?, markLocked: String?, slot: ReviewSlot?, checked: Boolean?, summary: String, outbox: Outbox, scopeEnd: String, host: String, hold: Hold? = null): String? =
    choiceLock(verdict, markLocked, slot, scopeEnd) ?: when {
        verdict == null -> null
        checked == null -> "Waiting for $host's latest comments"
        hold?.again == false -> hold.words
        else -> slot?.refusal(verdict, summary, outbox, scopeEnd)
    }

private fun openFinishReview(project: Project, anchor: JComponent?) {
    // one Finish popup a project: Find Action or the shortcut while it shows brings that one forward, never a second
    project.getUserData(OPEN_FINISH)?.takeUnless { it.isDisposed }?.let { open ->
        IdeFocusManager.getInstance(project).requestFocus(open.content, true)
        return
    }
    val service = ReviewService.of(project)
    val host = service.hostName
    val threads = HostThreads.of(project)
    val drafts = ReviewDrafts.of(project)
    // the review it opened on: its summary is that one's, whatever is under way when the popup closes
    val key = service.meta?.target?.key ?: return
    val saved = drafts.summary(key)
    val summary = JBTextArea(saved.orEmpty(), 4, 0).apply {
        lineWrap = true; wrapStyleWord = true; font = JBFont.label(); emptyText.text = "Leave a summary (optional)"
    }
    // the threads read again, for what changed since the review loaded: null while reading, false when it failed
    var checked: Boolean? = if (service.meta?.target?.reviewable == true) null else true
    val group = ButtonGroup()
    // null is "Mark as reviewed": nothing goes to the host, so none of its rules apply
    val choices = (Verdict.entries + null).associateWith { v -> JRadioButton(v?.label ?: "Mark as reviewed", v == Verdict.COMMENT).apply { isOpaque = false; group.add(this) } }
    // what the last check of an unsettled Finish found, said while the box is open
    var settled: String? = null
    var popup: JBPopup? = null
    var content: JComponent? = null
    val verdict = { choices.entries.first { it.value.isSelected }.key }
    val cancel = JButton("Cancel").apply { addActionListener { popup?.cancel() }; cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) }
    val submit = JButton("Submit to $host").apply { putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true); cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) }
    val fineprint = wrappingText("", JBFont.small()).apply { foreground = ReviewColors.muted }
    val check = JBLabel("Checking $host for new comments…", AnimatedIcon.Default.INSTANCE, SwingConstants.LEFT).apply { font = JBFont.small(); foreground = ReviewColors.muted }
    val notes = stack()
    val keep = wrappingText("", JBFont.small()).apply { foreground = ReviewColors.warn }
    val refused = wrappingText("", JBFont.small()).apply { foreground = ReviewColors.warn; isVisible = false }
    val markHint = mutedLabel("")
    // every redraw reads the review as it is now: the threads read again, a tick or a draft since the popup opened
    var outbox = drafts.outbox()
    val update = {
        // while it posts, what goes is on its way ([ReviewMeta.uncertain]): the box keeps saying it as it was, no Finish to settle yet
        val posting = service.ending == ReviewService.Ending.POSTING
        val last = service.meta?.uncertain.takeUnless { posting }
        if (!posting) outbox = drafts.outbox()
        val scopeEnd = service.scopeEnd.orEmpty()
        val viewed = service.reviewedCount()
        // Mark as reviewed records the files viewed, so before every one is it would record nothing
        val markLocked = if (allViewed(viewed, service.changes.size)) null else "View every file first: $viewed of ${service.changes.size} viewed"
        // drafts written on another scope's version of a file go out only from that scope: say so, never skip them silently
        val waiting = service.meta?.drafts.orEmpty().count { !it.posted && it.replyTo == null } - outbox.comments.size - last?.sent.orEmpty().count { it.replyTo == null }
        markHint.text = markLocked ?: "Nothing is posted to $host"
        val v = verdict()
        val slot = threads.slot
        val idle = service.ending == null
        val busy = greyedBy(service.ending, "Finish review")
        // signed out: a verdict has nobody to go as (prototype: submitPop); Mark as reviewed posts nothing, so goes on
        val signedOut = service.lost?.takeIf { v != null }
        val hold = holdOf(last, slot, checked, drafts.viewer, outbox, host)
        // a review started on the host's website is adopted, and a held one, or an unsettled Finish, is said in place of "will be posted"
        val said = finishWords(v, outbox, slot?.started ?: 0, signedOut?.let { "${it.login} is signed out, so this can't be submitted yet. Your comments and summary are kept." } ?: hold?.takeUnless { it.again }?.words ?: slot?.held(outbox, scopeEnd) ?: hold?.words, waiting, viewed, service.changes.size, host)
        choices.forEach { (c, radio) ->
            radio.toolTipText = choiceLock(c, markLocked, slot, scopeEnd) ?: busy // why it is greyed, on hover
            radio.isEnabled = radio.toolTipText == null
        }
        val blocker = submitBlocker(v, markLocked, slot, checked, summary.text, outbox, scopeEnd, host, hold).takeIf { signedOut == null }
        submit.isEnabled = blocker == null && idle
        submit.toolTipText = blocker ?: busy // a greyed-out Submit says why on hover
        submit.text = if (posting) ReviewService.Ending.POSTING.busy else if (signedOut != null) "Exit to sign in" else if (v != null && hold?.again == true) "Send again" else said.submit
        submit.icon = if (posting) AnimatedIcon.Default.INSTANCE else null
        cancel.isEnabled = !posting
        // marked as reviewed posts nothing, so a summary has nowhere to go; a sign-in's load starts by itself, so it never takes the box typed in
        summary.isEnabled = v != null && (idle || service.ending == ReviewService.Ending.SIGN_IN)
        keep.text = said.keep.orEmpty()
        keep.isVisible = said.keep != null
        fineprint.text = said.fineprint
        check.isVisible = checked != true && service.lost == null
        if (checked == false) { check.text = "Couldn't check $host for new comments. Your review goes as it is."; check.icon = null; check.foreground = ReviewColors.warn }
        notes.removeAll()
        if (checked != null) (listOfNotNull(settled, summaryDoubt(last, summary.text, host, hold?.again == true)) + replyNotes(service.meta?.drafts.orEmpty(), threads.threads, host)).forEach { note ->
            notes.add(wrappingText(note, JBFont.small()).apply { foreground = ReviewColors.warn; setSize(JBUI.scale(356), Short.MAX_VALUE.toInt()) }); notes.add(vgap(6))
        }
        listOf(fineprint, keep, refused).forEach { it.setSize(JBUI.scale(356), Short.MAX_VALUE.toInt()) }
        content?.let(::fitWidth)
        popup?.pack(false, true) // the notes and the drafts warning come and go
    }
    // the threads and the slot read again, an unsettled Finish held against them, [final] on opening only
    fun check(final: Boolean) {
        checked = null
        val last = service.meta?.uncertain
        // the same review only: a failure landing after Exit's sweep would never be expired
        background(project, "Checking $host for new comments", { threads.reload().let { read -> read to if (read && popup?.isDisposed != true) runCatching { drafts.settle(last, final) }.getOrNull() else null } }, current = { popup?.isDisposed == false && service.meta?.target?.key == key }, inReview = true) { (read, found) ->
            checked = read
            settled = settledNote(found, host) ?: settled
            update()
        }
    }
    submit.addActionListener {
        // signing in is for the list: the review exits, this popup with it, its summary kept
        if (service.lost != null && verdict() != null) return@addActionListener exitReview(project)
        refused.isVisible = false
        finishReview(project, summary.text.trim(), verdict()) { reason ->
            // the host said no: say why here, where the click was; the comments are still drafts
            refused.text = reason
            refused.isVisible = true
            if (service.meta?.uncertain != null) check(final = false)
            update()
        }
    }
    summary.document.addDocumentListener(object : DocumentAdapter() {
        override fun textChanged(e: DocumentEvent) { drafts.typeSummary(key, summary.text); update() }
    })
    choices.values.forEach { it.addActionListener { update() } }
    update()
    // the hint is its own muted label under the radio, so its colour follows the theme like every other label
    fun option(v: Verdict?, radio: JRadioButton) = listOf(radio, (v?.hint?.let { mutedLabel(it) } ?: markHint).apply { border = EmptyBorder(0, textIndent(radio), 0, 0) }, vgap(4))
    content = stack(
        JBLabel("Finish your review").apply { font = JBFont.label().asBold() }, vgap(4),
        fineprint, vgap(6),
        check, notes, vgap(4),
        *(if (saved != null) emptyArray() else arrayOf(wrappingText("Couldn't read your saved summary, so this box is empty. The saved one won't be changed.", JBFont.small())
            .apply { foreground = ReviewColors.warn; setSize(JBUI.scale(356), Short.MAX_VALUE.toInt()) }, vgap(6))),
        JBScrollPane(summary), vgap(8),
        *choices.filterKeys { it != null }.flatMap { (v, radio) -> option(v, radio) }.toTypedArray(),
        JSeparator(), vgap(6),
        *option(null, choices.getValue(null)).toTypedArray(),
        keep, refused, vgap(8),
        JPanel(FlowLayout(FlowLayout.RIGHT, JBUI.scale(8), 0)).apply { isOpaque = false; add(cancel); add(submit) },
    ).apply { border = JBUI.Borders.empty(12); fitWidth(this) }
    popup = JBPopupFactory.getInstance().createComponentPopupBuilder(content, summary)
        .setRequestFocus(true).setFocusable(true).setCancelOnClickOutside(true)
        .setCancelOnWindowDeactivation(false) // switching to another app and back keeps it open
        .setCancelCallback { service.ending != ReviewService.Ending.POSTING } // while it posts, the popup stays: it is where the answer shows
        .createPopup()
    project.putUserData(OPEN_FINISH, popup)
    Disposer.register(popup) { drafts.keepSummary(); if (project.getUserData(OPEN_FINISH) === popup) project.putUserData(OPEN_FINISH, null) }
    service.onChanged(popup) { if (!popup.isDisposed) update() } // posting, exiting, a refusal: the one ending state redraws it
    popup.showUnder(anchor, project)
    if (checked == null) check(final = true)
}

/** The review ends: its Finish popup goes with it, the summary saved unless it was posted. */
internal fun closeFinishReview(project: Project) { project.getUserData(OPEN_FINISH)?.cancel() }

private val OPEN_FINISH = Key.create<JBPopup>("review-lens.finishPopup")

/** The popup's fixed width, its height whatever the visible parts need. */
private fun fitWidth(content: JComponent) {
    content.preferredSize = null
    content.preferredSize = Dimension(JBUI.scale(380), content.preferredSize.height)
}

/** Where a radio button's label starts, so a hint under it lines up with the label in every theme. */
private fun textIndent(radio: JRadioButton): Int =
    radio.insets.left + ((radio.icon ?: UIManager.getIcon("RadioButton.icon"))?.iconWidth ?: 0) + radio.iconTextGap
