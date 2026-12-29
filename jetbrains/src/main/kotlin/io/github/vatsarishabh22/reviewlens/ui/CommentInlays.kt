package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.actionSystem.CommonShortcuts
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.impl.EditorComponentImpl
import com.intellij.ui.BrowserHyperlinkListener
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import javax.swing.JEditorPane
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import com.intellij.openapi.Disposable
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.EditorEmbeddedComponentManager
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.util.Disposer
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.openapi.wm.IdeFocusManager
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.ui.UIUtil
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.ui.EditorTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Inline comments during a PR review, as the prototype draws them: a "+" in the gutter of the changed line under the
 * mouse, a comment box under that line, everyone's GitHub threads and your drafts as cards under their lines, and one
 * strip above line 1 counting the threads this version can't place. The box and cards are Swing components embedded
 * in the editor (EditorEmbeddedComponentManager, public, what JetBrains' notebooks build on).
 */
@Service(Service.Level.PROJECT)
class CommentInlays(private val project: Project) : Disposable {
    private val review = ReviewService.of(project) // held: [dispose] can't look a service up
    private val host get() = review.hostName

    /**
     * The open comment box; its field outlives re-renders so typing survives a refresh. An EditorTextField (a small
     * editor of its own), not a text area: Enter and Backspace then act on it, never on the read-only file around it.
     */
    private class Box(
        /** The review it was opened in: where its text is kept once that one ends. */
        val key: String,
        val change: FileChange, val line: Int, val text: EditorTextField, val editing: Draft? = null, val thread: ReviewThread? = null, val posted: ThreadComment? = null, val startLine: Int? = null,
        /** Reopened after the host didn't confirm the edit. */
        val unconfirmed: Boolean = false,
    ) {
        /** Opened by a click and not drawn yet: the caret goes into it as it is. */
        var fresh = false
        /** Its copy in the file, when it came back from there ([takeBack]) or was written ([kept]): gone once the box is done with ([forget]). */
        var saved: Typing? = null
    }

    private var box: Box? = null

    /** The comment box on [path] holds text not added yet: its tab stays open whatever else happens. */
    fun holdsText(path: String) = box?.let { it.change.path == path && it.text.text.isNotBlank() } == true
    private val plus = HashMap<Editor, RangeHighlighter>()
    private val blocks = HashMap<Editor, List<Inlay<*>>>()
    /** What each editor's blocks were built from: a refresh that changes none of it (a tick, a sync) leaves them, and the box's focus, alone. */
    private val shown = HashMap<Editor, Any>()
    /** The posted comment whose Delete is waiting for "Delete" in its card. */
    private var confirming: String? = null
    /** Resolved threads the reviewer unfolded, by URL. */
    private val unfolded = HashSet<String>()
    /** The comments waiting in a closed file already said ([next]). */
    private val pointed = HashSet<Typing>()
    /** The Comments tab's open edits, each saving itself once its review ended ([keepAtEnd]). */
    private val edits = LinkedHashSet<() -> Unit>()

    init {
        val factory = EditorFactory.getInstance()
        factory.eventMulticaster.addEditorMouseMotionListener(object : EditorMouseMotionListener {
            override fun mouseMoved(e: EditorMouseEvent) = hover(e.editor, e.logicalPosition.line)
        }, this)
        factory.addEditorFactoryListener(object : EditorFactoryListener {
            override fun editorCreated(event: EditorFactoryEvent) = SwingUtilities.invokeLater { takeBack(); editors().forEach(::render) }
            override fun editorReleased(event: EditorFactoryEvent) {
                plus.remove(event.editor); blocks.remove(event.editor); shown.remove(event.editor)
            }
        }, this)
        ReviewService.of(project).onChanged(this) { letGo(); takeBack(); editors().forEach(::render) }
        HostThreads.of(project).onChanged(this) { editors().forEach(::render) }
    }

    private fun editors() = EditorFactory.getInstance().allEditors.filter { it.project == project && it.editorKind == EditorKind.MAIN_EDITOR }

    /** The PR file [editor] shows, when it is one this review changed; branch reviews have nowhere to post. */
    private fun changeIn(editor: Editor): FileChange? {
        val service = ReviewService.of(project)
        if (editor.project != project || editor.editorKind != EditorKind.MAIN_EDITOR || service.meta?.target?.reviewable != true) return null
        return FileDocumentManager.getInstance().getFile(editor.document)?.let(service::changeFor)
    }

    /** Moves the single "+" to [line] (0-based) when the review changed it, else hides it. */
    private fun hover(editor: Editor, line: Int) {
        val file = FileDocumentManager.getInstance().getFile(editor.document)
        val target = line.takeIf { changeIn(editor) != null && file != null && it in ReviewGutter.of(project).changedLines(file) }
        val current = plus[editor]
        if (current != null && current.isValid && editor.document.getLineNumber(current.startOffset) == target) return
        current?.let(editor.markupModel::removeHighlighter)
        plus.remove(editor)
        if (target == null) return
        plus[editor] = editor.markupModel.addLineHighlighter(target, HighlighterLayer.LAST, null).apply {
            gutterIconRenderer = PlusRenderer(target + 1) { comment(editor, target + 1) }
        }
    }

    /**
     * Opens the comment box under [line] (1-based), or inside [thread]'s card as a reply, empty or holding the pending
     * [editing] draft, or in place of your [posted] comment to edit it on GitHub; [text] when it reopens after a refusal. One box at a time.
     */
    private fun open(editor: Editor, line: Int, editing: Draft? = null, thread: ReviewThread? = null, posted: ThreadComment? = null, text: String? = null, startLine: Int? = null, unconfirmed: Boolean = false) {
        val change = changeIn(editor) ?: return
        if (box?.text?.text?.isNotBlank() == true) return backToBox()
        box?.let(::forget) // emptied: nothing of it is wanted
        box = newBox(change, line, text ?: editing?.body ?: posted?.body.orEmpty(), editing, thread, posted, startLine, unconfirmed)?.apply { fresh = true } ?: return
        editors().forEach(::render)
    }

    /** A comment box holding [text], drawn by [render] in its file's editors; null when no review is under way. */
    private fun newBox(change: FileChange, line: Int, text: String, editing: Draft?, thread: ReviewThread?, posted: ThreadComment? = null, startLine: Int? = null, unconfirmed: Boolean = false): Box? {
        val key = ReviewService.of(project).meta?.target?.key ?: return null
        val placeholder = when {
            posted != null -> "Edit your comment…"
            thread != null -> "Reply to ${thread.comments[0].author}…"
            else -> "Comment on ${span(startLine ?: editing?.startLine, line)}…"
        }
        val field = commentField(project, text, placeholder, WIDTH)
        DumbAwareAction.create { save() }.registerCustomShortcutSet(CommonShortcuts.getCtrlEnter(), field)
        DumbAwareAction.create { close() }.registerCustomShortcutSet(CommonShortcuts.ESCAPE, field)
        field.addDocumentListener(object : DocumentListener { override fun documentChanged(event: DocumentEvent) = grow(field) })
        return Box(key, change, line, field, editing, thread, posted, startLine, unconfirmed)
    }

    /**
     * The "+" on [line]: a comment on the selected lines when the selection covers several and [line] is one of them,
     * else on [line]. Several lines stay inside one block of the diff, all GitHub takes, so a selection beyond it falls back to
     * [line] and says why.
     */
    private fun comment(editor: Editor, line: Int) {
        val lines = selectedLines(editor)?.takeIf { line in it && it.first < it.last } ?: return open(editor, line)
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return open(editor, line)
        val changed = ReviewGutter.of(project).changedLines(file).map { it + 1 }.toSet()
        if (!inOneDiffBlock(changed, lines.first, lines.last)) {
            notifyInReview(project, "Commenting on line $line", "A comment on several lines stays inside one block of the diff: changed lines and the 3 around them.")
            return open(editor, line)
        }
        open(editor, lines.last, startLine = lines.first)
    }

    /** The lines (1-based) the editor's selection covers; a selection ending at a line's start doesn't take that line. */
    private fun selectedLines(editor: Editor): IntRange? {
        val selection = editor.selectionModel.takeIf { it.hasSelection() } ?: return null
        val document = editor.document
        val end = selection.selectionEnd.let { if (it > selection.selectionStart && document.getLineStartOffset(document.getLineNumber(it)) == it) it - 1 else it }
        return document.getLineNumber(selection.selectionStart) + 1..document.getLineNumber(end) + 1
    }

    /** Lines [from]..[to] (1-based) of [change] as the open editor shows them: what a suggestion replaces. */
    private fun linesOf(change: FileChange, from: Int, to: Int): List<String> {
        val document = editors().firstOrNull { changeIn(it)?.path == change.path }?.document ?: return emptyList()
        return (from..to).filter { it in 1..document.lineCount }.map { document.getText(TextRange(document.getLineStartOffset(it - 1), document.getLineEndOffset(it - 1))) }
    }

    /** One box at a time, never by throwing away what is typed in it: show the open box again, focused, and say why. */
    private fun backToBox() {
        val open = box ?: return
        val shown = editors().firstOrNull { changeIn(it)?.path == open.change.path }
        if (shown == null) openPath(project, open.change.path, line = threadLine(open) ?: open.line) // its file was closed: open it there
        else {
            shown.scrollingModel.scrollTo(LogicalPosition(lineOf(open, shown) - 1, 0), ScrollType.CENTER)
            IdeFocusManager.getInstance(project).requestFocus(open.text, true)
        }
        notifyInReview(project, "Finish this comment first", "Add it or cancel it, then start another.")
    }

    private fun close() {
        box?.let(::forget)
        box = null
        next()
    }

    /** The box is done with: one that waited behind it comes back, or its closed file is said, once, with the way to it. */
    private fun next() {
        takeBack()
        editors().forEach(::render)
        if (box != null) return
        val draft = review.meta?.typing.orEmpty().firstOrNull { !unanswered(it) && shownAt(it.draft.path) != null && pointed.add(it) }?.draft ?: return
        val name = draft.path.substringAfterLast('/')
        ReviewNotice("Your unfinished comment is in $name", "Open it to go on typing.", NotificationType.INFORMATION)
            .addAction(NotificationAction.createSimpleExpiring("Open $name") { openAt(draft.path, draft.line) }).notify(project)
    }

    /** Adds the box's comment (or saves the edited draft); an empty box stays open. */
    private fun save() {
        val open = box ?: return
        val body = open.text.text.trim()
        if (body.isEmpty()) return
        if (gone(open)) return copy(open)
        if (open.posted != null && notSent()) return // the box stays, its text in it
        box = null
        val comments = ReviewDrafts.of(project)
        if (open.posted != null) {
            kept(open, body) // until the host has it: the editor may close before it answers
            ReviewDrafts.of(project).handled(open.posted.id)
            HostThreads.of(project).edit(open.posted, body, saved = { forget(open); next() }) { refused(it, "Couldn't save the edit"); reopen(open, body) }
            return
        }
        val made = when {
            open.editing != null -> comments.edit(open.editing, body)
            open.thread != null -> comments.reply(open.change, open.line, open.thread, body)
            else -> comments.add(open.change, open.line, body, open.startLine)
        }
        // refused (Finish posting, a file that can't be saved): the box comes back as it was; for a draft no longer pending, as a
        // new comment, so the text is never lost and Save can succeed
        if (made) { forget(open); next() } else reopen(open, body, stillEditing = open.editing?.let(comments::waits) == true)
    }

    /** The box grows with its text from [COMMENT_BOX_MIN] to [MAX_BOX], then scrolls; the embedded block is resized so the line below moves with it. */
    private fun grow(field: EditorTextField) {
        val editor = field.editor ?: return
        val lines = editor.offsetToVisualPosition(editor.document.textLength).line + 1
        val height = (lines * editor.lineHeight + JBUI.scale(16)).coerceIn(COMMENT_BOX_MIN, MAX_BOX)
        if (field.preferredSize.height == height) return
        field.preferredSize = Dimension(WIDTH, height)
        var block: Component = field
        while (block.parent != null && block.parent !is EditorComponentImpl) block = block.parent
        if (block.parent == null) return
        block.size = Dimension(block.width, block.preferredSize.height)
        block.revalidate()
    }

    /** Rebuilds [editor]'s comment blocks (one per line with threads, drafts or the open box) when what they show changed. */
    private fun render(editor: Editor) {
        val ex = editor as? EditorEx
        val change = ex?.let(::changeIn)
        if (ex == null || change == null) {
            blocks.remove(editor)?.forEach(Disposer::dispose); shown.remove(editor)
            return
        }
        val drafts = ReviewDrafts.of(project).on(change).groupBy { it.line }
        val threads = HostThreads.of(project).threadsOn(change, review.scopeEnd)
        val placed = threads.mapNotNull { (thread, line) -> line?.let { it to thread } }.groupBy({ it.first }, { it.second })
        val listedOnly = threads.count { it.second == null }
        val open = box?.takeIf { it.change.path == change.path }
        // in its thread's card while one is placed, on whatever line; else a card of its own at its line, never hidden
        val inThread = open?.takeIf { threadLine(it) != null }
        val own = open?.takeIf { inThread == null }
        val ownLine = own?.let { lineOf(it, editor) }
        val replies = placed.values.flatten().associate { it.id to ReviewDrafts.of(project).repliesTo(it) }
        val key = listOf(change, drafts, placed, replies, listedOnly, open, ownLine, open?.let(::gone), unfolded.toSet(), HostThreads.of(project).pending, confirming, editor.document.lineCount)
        if (shown[editor] == key && editor in blocks) return
        shown[editor] = key
        val typing = open != null && (open.fresh || UIUtil.isFocusAncestor(open.text))
        blocks.remove(editor)?.forEach(Disposer::dispose)
        val manager = EditorEmbeddedComponentManager.getInstance()
        fun at(offset: Int, above: Boolean) = EditorEmbeddedComponentManager.Properties(EditorEmbeddedComponentManager.ResizePolicy.none(), null, !above, above, 0, offset)
        val lines = ((drafts.keys + placed.keys).filter { it in 1..editor.document.lineCount } + listOfNotNull(ownLine)).toSortedSet() // an empty file has no lines, its box still stands
        blocks[editor] = lines.mapNotNull { line ->
            manager.addComponent(ex, block(editor, line, drafts[line].orEmpty(), placed[line].orEmpty(), inThread, own?.takeIf { ownLine == line }),
                at(editor.document.getLineEndOffset(line - 1), false))
        } + listOfNotNull(listedOnly.takeIf { it > 0 }?.let { manager.addComponent(ex, outdatedStrip(it), at(0, true)) })
        open?.fresh = false
        open?.text?.let { SwingUtilities.invokeLater { grow(it) } } // a box with text opens at its full height
        // just opened, or rebuilt while you type (a thread moved, someone resolved it): the caret is in the box
        if (typing) open?.text?.let { SwingUtilities.invokeLater { IdeFocusManager.getInstance(project).requestFocus(it, true) } }
    }

    private fun block(editor: Editor, line: Int, drafts: List<Draft>, threads: List<ReviewThread>, inThread: Box?, own: Box?): JComponent {
        val cards = threads.map { threadCard(editor, line, it, inThread?.takeIf { box -> box.hangsOn(it) }) } +
            listOfNotNull(mineCard(editor, line, drafts, own?.takeIf { it.thread == null }), own?.takeIf { it.thread != null }?.let(::looseCard))
        val column = stack(*cards.flatMapIndexed { i, card -> if (i == 0) listOf(card) else listOf(vgap(6), card) }.toTypedArray())
        // the width is fixed here, the height left to the cards, so a growing box moves the line below it
        val width = WIDTH // inside a JPanel, WIDTH would be Swing's ImageObserver.WIDTH (1)
        return object : JPanel(BorderLayout()) { override fun getPreferredSize() = Dimension(width, super.getPreferredSize().height) }.apply {
            isOpaque = false; border = JBUI.Borders.empty(2, 0, 6, 0)
            cursor = Cursor.getDefaultCursor() // the editor shows its text cursor over everything inside it; the cards are not text to type in
            add(column)
        }
    }

    /**
     * Someone's GitHub thread: open ones show the conversation, your pending replies and a Reply bar (or the reply [open]
     * box); resolved ones fold to one line until clicked, unless you have a reply waiting on them.
     */
    private fun threadCard(editor: Editor, line: Int, thread: ReviewThread, open: Box?): JComponent {
        val drafts = ReviewDrafts.of(project)
        val mine = drafts.repliesTo(thread)
        val look = CommentLook.of(thread.state)
        fun author(i: Int) = if (i == 0 && thread.mine || thread.comments[i].mine) "You" else thread.comments[i].author
        fun bold(text: String) = JBLabel(text).apply { font = JBFont.label().asBold(); foreground = ReviewColors.editorText }
        val card = if (thread.resolved && thread.url !in unfolded && mine.isEmpty() && open == null) {
            val more = thread.comments.size - 1
            JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                border = JBUI.Borders.empty(6, 12)
                isOpaque = false
                add(row(Pill(look.label(host), look.fill, look.fg), bold(author(0))), BorderLayout.WEST)
                add(mutedLabel(previewLine(thread.comments[0].body)))
                add(mutedLabel(if (more > 0) "+$more ▸" else "▸"), BorderLayout.EAST)
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                toolTipText = "Show the resolved thread"
                addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) { unfolded += thread.url; editors().forEach(::render) } })
            }
        } else {
            val head = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(row(bold(author(0)), Pill(look.label(host), look.fill, look.fg)), BorderLayout.WEST)
                add(row(*listOfNotNull(
                    ActionLink("Fold") { unfolded -= thread.url; editors().forEach(::render) }.takeIf { thread.resolved && mine.isEmpty() && open == null },
                    *postedLinks(editor, line, thread, thread.comments[0], open).toTypedArray(),
                    resolveLink(thread),
                    ActionLink("Open on $host ↗") { BrowserUtil.browse(thread.url) },
                ).onEach { it.font = JBFont.small() }.toTypedArray(), gap = 12), BorderLayout.EAST)
            }
            val replies = thread.comments.drop(1).mapIndexed { i, reply ->
                val who = JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(bold(author(i + 1)), BorderLayout.WEST)
                    add(row(*postedLinks(editor, line, thread, reply, open).toTypedArray(), gap = 12), BorderLayout.EAST)
                }
                stack(who, vgap(2), postedBody(editor, thread, line, reply, open, JBUI.scale(40)), *listOfNotNull(confirmRow(thread, reply)).toTypedArray()).apply {
                    isOpaque = true; background = ReviewColors.surface
                    border = JBUI.Borders.compound(JBUI.Borders.customLineTop(ReviewColors.line), JBUI.Borders.empty(6, 28, 6, 12))
                }
            }
            fun indented(part: JComponent) = part.apply {
                isOpaque = true; background = ReviewColors.surface
                border = JBUI.Borders.compound(JBUI.Borders.customLineTop(ReviewColors.line), JBUI.Borders.empty(6, 28, 6, 12))
            }
            val pending = mine.filter { it != open?.editing }.map { draft ->
                indented(stack(JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(row(bold("You"), CommentLook.PENDING.let { Pill(it.label(host), it.fill, it.fg) }), BorderLayout.WEST)
                    add(row(ActionLink("Edit") { open(editor, line, draft, thread) }, ActionLink("Delete") { drafts.delete(draft) }).apply {
                        components.filterIsInstance<ActionLink>().forEach { it.font = JBFont.small() }
                    }, BorderLayout.EAST)
                }, vgap(2), text(draft.body).apply { foreground = ReviewColors.editorText }))
            }
            // Reply is offered only on open threads, so a reply waiting on one someone else resolved means they did it since
            val typed = open != null && open.posted == null
            val raced = (thread.resolvedByOther && (mine.isNotEmpty() || typed)).takeIf { it }?.let {
                val who = thread.resolvedBy ?: "Someone"
                indented(wrappingText(if (typed) "$who resolved this thread. ${thread.replyPosts}"
                    else "$who resolved this after you replied. ${thread.replyPosts}", JBFont.small())
                    .apply { foreground = ReviewColors.warn; setSize(WIDTH - JBUI.scale(40), Short.MAX_VALUE.toInt()) })
            }
            val tail = when {
                open != null && open.posted == null -> boxPanel(open, "Reply").apply { border = JBUI.Borders.customLineTop(ReviewColors.line) }
                !thread.resolved -> replyBar { open(editor, line, null, thread) }
                else -> null
            }
            stack(stack(head, vgap(2), postedBody(editor, thread, line, thread.comments[0], open, JBUI.scale(24)), *listOfNotNull(confirmRow(thread, thread.comments[0])).toTypedArray())
                .apply { border = JBUI.Borders.empty(8, 12) },
                *replies.toTypedArray(), *pending.toTypedArray(), *listOfNotNull(raced, tail).toTypedArray())
        }
        return card.apply {
            isOpaque = true
            background = ReviewColors.editorBackground
            border = JBUI.Borders.compound(RoundedLineBorder(ReviewColors.line, JBUI.scale(8)), JBUI.Borders.customLine(look.stripe, 0, 3, 0, 0), border)
        }
    }

    /** Edit and Delete on a comment GitHub lets you change; "Saving…" / "Deleting…" while it goes; nothing while it's in the box. */
    private fun postedLinks(editor: Editor, line: Int, thread: ReviewThread, comment: ThreadComment, open: Box?): List<JComponent> {
        HostThreads.of(project).pending[comment.id]?.let { return listOf(mutedLabel(it)) }
        if (open?.posted?.id == comment.id) return emptyList()
        return listOfNotNull(
            ActionLink("Edit") { open(editor, line, thread = thread, posted = comment) }.takeIf { comment.canEdit },
            ActionLink("Delete") { confirming = comment.id; editors().forEach(::render) }.takeIf { comment.canDelete },
        ).onEach { it.font = JBFont.small() }
    }

    /** A comment's text, or the box editing it. */
    private fun postedBody(editor: Editor, thread: ReviewThread, line: Int, comment: ThreadComment, open: Box?, inset: Int): JComponent =
        if (open?.posted?.id == comment.id) boxPanel(open, "Save") else commentBody(editor, comment.body, thread.startLine, line, inset, thread.files)

    /**
     * A comment's body: its text, and each suggestion as the lines it covers ([startLine]..[line] of this file, or those its header says) removed and
     * the suggested ones added. [plain] for your drafts, written as plain text.
     */
    private fun commentBody(editor: Editor, body: String, startLine: Int?, line: Int, inset: Int, files: String? = null, plain: Boolean = false): JComponent {
        fun prose(text: String): JComponent = if (plain) text(text).apply { foreground = ReviewColors.editorText } else markdown(text, inset, files)
        val parts = bodyParts(body)
        if (parts.none { it is BodyPart.Suggestion }) return prose(body)
        val document = editor.document
        fun old(lines: IntRange) = lines.filter { it in 1..document.lineCount }.map { document.getText(TextRange(document.getLineStartOffset(it - 1), document.getLineEndOffset(it - 1))) }
        return stack(*parts.flatMapIndexed { i, part ->
            val shown = when (part) {
                is BodyPart.Text -> prose(part.markdown)
                is BodyPart.Suggestion -> part.replaces(startLine, line).let { r -> suggestion(editor, old(r), part.lines, span(r.first.takeIf { it != r.last }, r.last)) }
            }
            if (i == 0) listOf(shown) else listOf(vgap(6), shown)
        }.toTypedArray())
    }

    /** "Suggested change · lines 24–26", then the [old] lines struck out and the [new] ones added, in the editor's font. */
    private fun suggestion(editor: Editor, old: List<String>, new: List<String>, where: String): JComponent {
        val font = editor.colorsScheme.getFont(EditorFontType.PLAIN).deriveFont(JBUI.scaleFontSize(12f).toFloat())
        fun line(sign: String, text: String, fill: java.awt.Color) = JBLabel("$sign $text").apply {
            this.font = font; foreground = ReviewColors.editorText; isOpaque = true; background = fill; border = JBUI.Borders.empty(0, 8)
            maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height) // the colour spans the card, not just the text
        }
        val head = mutedLabel("Suggested change · $where").apply {
            isOpaque = true; background = ReviewColors.surface
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(ReviewColors.line), JBUI.Borders.empty(3, 8))
        }
        return stack(head, *old.map { line("-", it, ReviewColors.delSoft) }.toTypedArray(), *new.map { line("+", it, ReviewColors.addSoft) }.toTypedArray()).apply {
            border = RoundedLineBorder(ReviewColors.line, JBUI.scale(6))
        }
    }

    /** "Delete … on <host>?" with Cancel and Delete, under the comment whose Delete was clicked. */
    private fun confirmRow(thread: ReviewThread, comment: ThreadComment): JComponent? {
        if (confirming != comment.id) return null
        // measured on GitHub: deleting a thread's first comment leaves its replies, so the question promises no more than this one
        val question = if (thread.comments.firstOrNull()?.id == comment.id) "Delete this comment on $host?" else "Delete this reply on $host?"
        return JPanel(BorderLayout()).apply {
            isOpaque = false; border = JBUI.Borders.emptyTop(6)
            add(JBLabel(question).apply { foreground = ReviewColors.warn; font = JBFont.small() }, BorderLayout.WEST)
            add(row(ActionLink("Cancel") { confirming = null; editors().forEach(::render) }, ActionLink("Delete") {
                confirming = null
                if (notSent()) editors().forEach(::render) // no write to redraw it: the question goes
                else ReviewDrafts.of(project).handled(comment.id).also { HostThreads.of(project).delete(comment) { refused(it, "Couldn't delete the comment") } }
            }, gap = 12).apply { components.filterIsInstance<ActionLink>().forEach { it.font = JBFont.small() } }, BorderLayout.EAST)
        }
    }

    /** Resolve on an open thread, Unresolve on a resolved one, when GitHub lets this viewer; "Resolving…" while it goes. */
    private fun resolveLink(thread: ReviewThread): JComponent? {
        HostThreads.of(project).pending[thread.id]?.let { return mutedLabel(it) }
        val resolve = !thread.resolved
        if (if (resolve) !thread.canResolve else !thread.canUnresolve) return null
        return ActionLink(if (resolve) "Resolve" else "Unresolve") { if (!notSent()) HostThreads.of(project).resolve(thread, resolve) { refused(it, if (resolve) "Couldn't resolve the thread" else "Couldn't reopen the thread") } }
            .apply { toolTipText = if (resolve) "Resolves the conversation on $host now" else "Reopens the conversation on $host now" }
    }

    /** Resolving a thread or changing a posted comment while the review is signed out: said, nothing asked. */
    private fun notSent() = refusedSignedOut(project, { "Not sent: $it is signed out" }, "Nothing changed on $host. Exit and sign in, then try again.")

    private fun refused(error: Throwable, title: String) = notifyInReview(project, title, error.message ?: "$host didn't answer", NotificationType.WARNING)

    /** Whether this box can stand in [thread]'s card: its own thread, still holding the comment being edited. */
    private fun Box.hangsOn(thread: ReviewThread) = this.thread?.id == thread.id && (posted == null || thread.comments.any { it.id == posted.id })

    /** The line [open]'s thread sits under now, whose card then holds it; null when it has none on this version. */
    private fun threadLine(open: Box): Int? = HostThreads.of(project).threadsOn(open.change, review.scopeEnd).firstOrNull { (thread, line) -> line != null && open.hangsOn(thread) }?.second

    /** The line [open] stands on now in [editor]: its thread's, else its own, the last one when the file is shorter. */
    private fun lineOf(open: Box, editor: Editor): Int = threadLine(open) ?: open.line.coerceIn(1, editor.document.lineCount.coerceAtLeast(1))

    /** Whether what [open] would post to was deleted on the host: only once a read lacks it, never while the threads weren't read. */
    private fun gone(open: Box) = open.thread != null && HostThreads.of(project).threads?.none { open.hangsOn(it) } == true

    /** The box of a thread this version can't show under its line, in a card of its own that says why: its text stays in sight. */
    private fun looseCard(open: Box): JComponent {
        val first = open.thread!!.comments[0]
        val head = stack(JBLabel(looseTitle(if (open.thread.mine || first.mine) null else first.author, open.posted != null)).apply { font = JBFont.label().asBold(); foreground = ReviewColors.editorText },
            vgap(2), mutedLabel("“${previewLine(first.body)}”")).apply { border = JBUI.Borders.empty(8, 12) }
        val why = wrappingText(looseWhy(gone(open), open.posted != null, open.unconfirmed, host), JBFont.small()).apply { foreground = ReviewColors.warn; setSize(WIDTH - JBUI.scale(24), Short.MAX_VALUE.toInt()) }
        val said = JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.compound(JBUI.Borders.customLineTop(ReviewColors.line), JBUI.Borders.empty(8, 12)); add(why) }
        return stack(head, said, boxPanel(open, if (open.posted != null) "Save" else "Reply")).apply {
            isOpaque = true; background = ReviewColors.editorBackground; border = RoundedLineBorder(ReviewColors.line, JBUI.scale(8))
        }
    }

    /** What [open] holds, on the clipboard, and the box closed: nothing is left to post it to. A pending reply being edited waits with these words, never its old ones: the box stays while it can't take them. */
    private fun copy(open: Box) {
        val body = open.text.text.trim()
        toClipboard(project, body)
        val drafts = ReviewDrafts.of(project)
        if (open.editing != null && !drafts.edit(open.editing, body) && drafts.waits(open.editing)) return
        close()
    }

    /**
     * A box whose file the review no longer shows has no line to stand on. Its review ended: its text is kept for the next
     * Start ([takeBack]); its file left the scope, or the picked commits delete it: into a notice, never held out of sight.
     * So does a new comment once they show another version of its file: added there, no Finish of this scope would post it.
     */
    internal fun letGo() {
        edits.toList().forEach { it() } // all of them, before Exit counts what was kept
        val open = box ?: return
        val shown = shownAt(open.change.path) // before whether it ended: the ending load writes the two the other way round
        val ended = review.meta?.target?.key != open.key
        val moved = shown != null && open.thread == null && open.editing == null && shown.newBlob != open.change.newBlob
        if (!ended && shown != null && !moved) return
        box = null
        val body = typedIn(open)
        if (ended && body != null && kept(open, body)) return
        forget(open)
        body?.let {
            keepText(it, if (ended) ENDED else if (moved) otherVersion(open.change) else notShown(open.change.path), edit = open.editing != null || open.posted != null, open.unconfirmed)
        }
    }

    /**
     * The Comments tab's Edit of [draft], a box of its own whose [text] this keeps when its review ends or the project closes
     * with it open, as [letGo] does for the editor's box, and by it; it then [close]s. Until [parent], the box, is gone.
     */
    internal fun keepAtEnd(parent: Disposable, draft: Draft, text: () -> String, close: () -> Unit) {
        val key = review.meta?.target?.key ?: return
        fun keep() {
            val body = typedIn(text(), draft.body)
            if (body != null && !store(key, null, Typing(draft.copy(body = body), was = draft.body))) keepText(body, ENDED, edit = true)
            close()
        }
        val ended = { if (review.meta?.target?.key != key) keep() }
        edits += ended
        Disposer.register(parent) { edits -= ended }
        ApplicationManager.getApplication().messageBus.connect(parent).subscribe(ProjectCloseListener.TOPIC, object : ProjectCloseListener {
            override fun projectClosing(closing: Project) { if (closing == project) keep() }
        })
    }

    /** The words in [open] that nothing else holds: null when empty, or an edit left as it was (its comment still says it). */
    private fun typedIn(open: Box) = typedIn(open.text.text, open.editing?.body ?: open.posted?.body)

    private fun typedIn(text: String, was: String?) = text.trim().takeIf { it.isNotEmpty() && it != was?.trim() }

    /** The file at [path] as the scope shows it, or null: outside it, or deleted by it. */
    private fun shownAt(path: String) = review.changes.find { it.path == path && it.status != 'D' }

    private fun otherVersion(change: FileChange) = "The commits you picked show another version of ${change.name}."

    /** Why the scope shows no file at [path]. */
    private fun notShown(path: String) = path.substringAfterLast('/').let { name ->
        if (review.changes.any { it.path == path }) "The commits you picked delete $name." else "$name isn't in the commits you picked."
    }

    /**
     * Whether [body], typed in [open], is saved for when its box can stand again: its review ended, the project closes, or
     * it is an edit of a posted comment on its way. Beside whatever else waits there; a file that can't be written keeps
     * nothing, and it goes into a notice.
     */
    private fun kept(open: Box, body: String): Boolean {
        val draft = open.editing?.copy(body = body) ?: Draft(open.change.path, open.line, open.change.newBlob, body, replyTo = open.thread?.id, startLine = open.startLine)
        val typing = Typing(draft, was = open.editing?.body, comment = open.posted?.id)
        return store(open.key, open.saved, typing).also { if (it) open.saved = typing }
    }

    /** [open] is done with (added, cancelled, copied, emptied): its copy in the file goes too, so it never comes back. */
    private fun forget(open: Box) { if (open.saved != null) store(open.key, open.saved, null) }

    /** Makes [typing] what review [key]'s file keeps of a box, in place of its own copy ([saved]) only, never another box's; whether it was written. */
    private fun store(key: String, saved: Typing?, typing: Typing?): Boolean {
        val change = { m: ReviewMeta -> m.retyped(saved, typing) }
        return runCatching {
            // through the service while the review is on, so what it holds in memory loses the copy as well
            if (review.meta?.target?.key != key || !review.update(change)) ReviewMeta.change(review.git!!, key) { change(it!!) }
            true
        }.onFailure { thisLogger().warn("Comment being typed not saved", it) }.getOrDefault(false)
    }

    /**
     * The first of the comments being typed when this review last ended that has a place now, back in its box: a comment on
     * the version it was written on, a reply on its thread wherever that is now (waiting while no read brought the threads),
     * an edit as an edit while its comment is pending, else a new one, an edit of a posted comment on that comment. It stays
     * saved until its file is open, so never out of sight, and takes no caret: you may be typing elsewhere. Its copy stays in
     * the file until the box is done with ([forget]), so a crash loses nothing; the next one then comes. What has no place
     * here goes into a notice, never on a guessed line.
     */
    private fun takeBack() { if (box == null) review.meta?.typing.orEmpty().firstOrNull(::takenBack) }

    /** Whether [typing] waits for the host: a read of its thread, or the answer to its own Save. */
    private fun unanswered(typing: Typing) = HostThreads.of(project).let { typing.draft.replyTo != null && it.threads == null || typing.comment != null && typing.comment in it.pending }

    /** Whether [typing] is back in its box; one the host already says, or with no place here, leaves the file. */
    private fun takenBack(typing: Typing): Boolean {
        if (unanswered(typing)) return false
        val draft = typing.draft
        val threads = HostThreads.of(project).threads
        val change = shownAt(draft.path)
        val thread = threads?.find { it.id == draft.replyTo }
        val posted = typing.comment?.let { id -> thread?.comments?.find { it.id == id } }
        // its Save landed, unheard: the editor closed, or the answer never came
        if (posted != null && posted.body.trim() == draft.body) return false.also { taken(typing) }
        val lost = when {
            typing.comment != null && posted == null -> "This comment was deleted on $host."
            posted?.canEdit == false -> "$host doesn't let you edit this comment now."
            draft.replyTo != null && thread == null -> "The thread you were replying to was deleted on $host."
            change == null -> notShown(draft.path)
            thread == null && change.newBlob != draft.blob -> otherVersion(change)
            else -> null
        }
        if (lost == null && editors().none { changeIn(it)?.path == draft.path }) return false
        val editing = review.meta?.drafts?.find { typing.was != null && it == draft.copy(body = typing.was) }
        if (lost == null) { box = newBox(change!!, draft.line, draft.body, editing, thread, posted, startLine = draft.startLine)?.apply { saved = typing }; return box != null }
        // the notice holds it only once it left the file: a review ended meanwhile, or a failed write, keeps it saved
        if (taken(typing)) keepText(draft.body, lost, edit = typing.was != null || typing.comment != null)
        return false
    }

    /** [typing] out of the file; false when the review ended or the file can't be written. */
    private fun taken(typing: Typing): Boolean =
        runCatching { review.update { it.retyped(typing, null) } }.onFailure { thisLogger().warn("Kept comment not taken back", it) }.getOrDefault(false)

    /**
     * At Start: opens the file of the first comment being typed when this review last ended, the caret in its box; false
     * when there is none.
     */
    fun openWaiting(): Boolean {
        takeBack()
        val open = box
        val waiting = review.meta?.typing.orEmpty().firstOrNull { shownAt(it.draft.path) != null }?.draft
        openAt(open?.change?.path ?: waiting?.path ?: return false, open?.let { threadLine(it) ?: it.line } ?: waiting?.line)
        return true
    }

    /** Opens [path] at [line], where a comment waits, the caret in its box. */
    private fun openAt(path: String, line: Int?) = openPath(project, path, line = line) {
        takeBack(); editors().forEach(::render)
        box?.text?.let { SwingUtilities.invokeLater { IdeFocusManager.getInstance(project).requestFocus(it, true) } }
    }

    /** [body] in a notice to copy: a plain one, as a review's own is expired at Exit. */
    private fun keepText(body: String, why: String, edit: Boolean, unconfirmed: Boolean = false) {
        val title = when {
            unconfirmed -> "Your edit isn't confirmed on $host"
            edit -> "Your edit wasn't saved"
            else -> "Your comment wasn't added"
        }
        notify(project, title, "$why Copy it to keep it.",
            NotificationType.WARNING, copyText(project, body))
    }

    /** A refused save reopens its box with the text, so nothing typed is lost; as an edit of its draft while [stillEditing]. */
    private fun reopen(was: Box, body: String, stillEditing: Boolean = true) {
        val editor = editors().firstOrNull { changeIn(it)?.path == was.change.path }
        // its review just ended, its file was closed meanwhile, or another box holds text (a posted edit is refused seconds
        // later): it waits with what was kept, else goes into a notice to copy, so nothing typed is ever lost
        val waits = review.meta?.target?.key != was.key || editor == null || box?.text?.text?.isNotBlank() == true
        if (waits && kept(was, body)) return next()
        if (editor == null || waits) return keepText(body, "Its box couldn't open again here.", edit = was.editing != null || was.posted != null, unconfirmed = was.posted != null).also { forget(was) }
        // its comment gone, it would be a new one: never on another version than its line was picked on
        if (!stillEditing && was.thread == null && changeIn(editor)?.newBlob != was.change.newBlob) return keepText(body, otherVersion(was.change), edit = was.editing != null).also { forget(was) }
        open(editor, was.line, editing = was.editing?.takeIf { stillEditing }, thread = was.thread, posted = was.posted, text = body, startLine = was.startLine ?: was.editing?.startLine, unconfirmed = was.posted != null)
        box?.saved = was.saved
    }

    /** A comment body as GitHub renders it (markdown, links open in the browser), sized to the card's width less [inset]; its attached files are under [files]. */
    private fun markdown(body: String, inset: Int, files: String?) = JEditorPane().apply {
        putClientProperty(JEditorPane.HONOR_DISPLAY_PROPERTIES, true)
        font = JBFont.label(); foreground = ReviewColors.editorText
        isEditable = false; isOpaque = false; isFocusable = false; border = null
        addHyperlinkListener(BrowserHyperlinkListener.INSTANCE)
        editorKit = markdownKit(); text = markdownHtml(body, files).orEmpty()
        setSize(WIDTH - inset, Short.MAX_VALUE.toInt())
    }

    /** Above line 1: the threads on this file the version shown can't place (on another push, on removed lines or on the whole file). */
    private fun outdatedStrip(count: Int): JComponent {
        val threads = if (count == 1) "1 thread on this file isn't" else "$count threads on this file aren't"
        val show = ActionLink("Show in Comments") {
            val window = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return@ActionLink
            window.activate { UIUtil.findComponentOfType(window.component, ChangedFilesView::class.java)?.showComments() }
        }.apply { font = JBFont.small() }
        val strip = row(JBLabel("$threads on a line of this version.", AllIcons.General.Balloon, JBLabel.LEFT)
            .apply { foreground = ReviewColors.muted; font = JBFont.small() }, show).apply {
            border = JBUI.Borders.empty(4, 10)
            isOpaque = true; background = ReviewColors.surface
        }
        return JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(2, 0, 4, 0); cursor = Cursor.getDefaultCursor(); add(strip) }
    }

    /** Your drafts on [line] and the open box, in one card; null when there are neither. */
    private fun mineCard(editor: Editor, line: Int, drafts: List<Draft>, open: Box?): JComponent? {
        if (drafts.isEmpty() && open == null) return null
        val comments = ReviewDrafts.of(project)
        val parts = drafts.filter { it != open?.editing }.map { draft -> // the draft being edited shows as the box instead
            val state = if (draft.posted) mutedLabel(CommentLook.POSTED.label(host)) else CommentLook.PENDING.let { Pill(it.label(host), it.fill, it.fg) }
            val who = JPanel(BorderLayout()).apply {
                isOpaque = false
                add(row(*listOfNotNull(JBLabel("You").apply { font = JBFont.label().asBold(); foreground = ReviewColors.editorText }, state,
                    draft.startLine?.let { mutedLabel(span(it, draft.line)) }).toTypedArray()), BorderLayout.WEST)
                if (!draft.posted) add(row(
                    ActionLink("Edit") { open(editor, line, draft) }.apply { font = JBFont.small() },
                    ActionLink("Delete") { comments.delete(draft) }.apply { font = JBFont.small() },
                ), BorderLayout.EAST)
            }
            stack(who, vgap(2), commentBody(editor, draft.body, draft.startLine, line, JBUI.scale(24), plain = true)).apply { border = JBUI.Borders.empty(8, 12) }
        }.toMutableList<JComponent>()
        if (open != null) parts += boxPanel(open, "Add comment")
        parts.drop(1).forEach { it.border = JBUI.Borders.compound(JBUI.Borders.customLineTop(ReviewColors.line), it.border) }
        val card = stack(*parts.toTypedArray()).apply {
            isOpaque = true
            background = ReviewColors.editorBackground
            border = RoundedLineBorder(ReviewColors.line, JBUI.scale(8))
        }
        return card
    }

    /** The open box with Cancel and [verb] (Save when editing), and the keys that do the same. */
    private fun boxPanel(open: Box, verb: String): JComponent {
        val gone = gone(open)
        val add = JButton(if (gone) "Copy text" else if (open.editing != null || open.posted != null) "Save" else verb).apply {
            putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
            addActionListener { save() }
        }
        val cancel = JButton("Cancel").apply { addActionListener { close() } }
        // a suggestion for the lines this comment covers: the author commits it from GitHub (replies and posted edits have no lines of their own here)
        val suggest = if (open.thread != null || open.posted != null) null else JButton("Suggest a change").apply {
            val first = open.startLine ?: open.editing?.startLine ?: open.line
            toolTipText = "Puts ${span(first.takeIf { it != open.line }, open.line)} into a suggestion block to edit; the author commits it from $host"
            addActionListener {
                val typed = open.text.text.trimEnd()
                open.text.text = (if (typed.isEmpty()) "" else "$typed\n") + suggestionBlock(linesOf(open.change, first, open.line))
                IdeFocusManager.getInstance(project).requestFocus(open.text, true)
            }
        }
        listOfNotNull(add, cancel, suggest).forEach { it.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) }
        val actions = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            background = ReviewColors.surface
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(ReviewColors.line), JBUI.Borders.empty(6, 10))
            // an edit of a posted comment goes to GitHub at once; everything else waits for Finish review
            add(mutedLabel(if (gone) "Esc cancel" else "${if (open.posted != null) "Saved on $host at once" else "Posted when you finish the review"} · ${KeymapUtil.getShortcutsText(CommonShortcuts.getCtrlEnter().shortcuts)} ${verb.lowercase().substringBefore(' ')} · Esc cancel"))
            add(row(cancel, add, gap = 8), BorderLayout.EAST)
            suggest?.let { add(it, BorderLayout.WEST) }
        }
        return JPanel(BorderLayout()).apply { isOpaque = false; add(open.text); add(actions, BorderLayout.SOUTH) }
    }

    /** The prototype's "Reply…" bar at the foot of an open thread: looks like an empty box, opens the real one. */
    private fun replyBar(onClick: () -> Unit): JComponent {
        val bar = mutedLabel("Reply…", small = false).apply {
            border = JBUI.Borders.compound(RoundedLineBorder(ReviewColors.line, JBUI.scale(6)), JBUI.Borders.empty(4, 10))
            isOpaque = false
        }
        return JPanel(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.compound(JBUI.Borders.customLineTop(ReviewColors.line), JBUI.Borders.empty(6, 12))
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            add(bar)
            addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) = onClick() })
        }
    }

    /** A wrapping, selectable comment text sized for the card's width. */
    private fun text(body: String) = wrappingText(body).apply { setSize(WIDTH - JBUI.scale(24), Short.MAX_VALUE.toInt()) }

    /** The project closes with the review still open: the next load brings the text back. */
    override fun dispose() { box?.let { open -> typedIn(open)?.let { kept(open, it) } ?: forget(open) } }

    /** The prototype's "+": an accent square with a white plus; clicking opens the comment box. */
    private class PlusRenderer(private val line: Int, private val onClick: () -> Unit) : GutterIconRenderer() {
        override fun getIcon(): Icon = PLUS
        override fun getTooltipText() = "Comment on line $line"
        override fun isNavigateAction() = true
        override fun getClickAction(): AnAction = DumbAwareAction.create { onClick() }
        override fun equals(other: Any?) = other is PlusRenderer && other.line == line
        override fun hashCode() = line
    }

    companion object {
        private const val ENDED = "The review ended with this text still in its box."
        private val WIDTH get() = JBUI.scale(620)
        private val MAX_BOX get() = JBUI.scale(260)

        private val PLUS: Icon = object : Icon {
            override fun getIconWidth() = JBUI.scale(16)
            override fun getIconHeight() = JBUI.scale(16)
            override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = ReviewColors.accent
                g2.fillRoundRect(x, y, iconWidth, iconHeight, JBUI.scale(4), JBUI.scale(4))
                g2.color = Color.WHITE
                val mid = JBUI.scale(8); val arm = JBUI.scale(4); val t = JBUI.scale(2)
                g2.fillRect(x + mid - arm, y + mid - t / 2, arm * 2, t)
                g2.fillRect(x + mid - t / 2, y + mid - arm, t, arm * 2)
                g2.dispose()
            }
        }

        fun of(project: Project): CommentInlays = project.service()

        /** The loose card's title: a reply to [author], in your own thread (null), or your posted comment being [edit]ed. */
        internal fun looseTitle(author: String?, edit: Boolean) = if (edit) "Your edited comment" else author?.let { "Your reply to $it" } ?: "Your reply in your own thread"

        /** Why the box stands alone and what to do, on any [host]: what it posts to is [gone], or isn't on this version; an edit [unconfirmed] may have landed (a call that timed out). */
        internal fun looseWhy(gone: Boolean, edit: Boolean, unconfirmed: Boolean, host: String): String {
            val elsewhere = "This thread isn't on the version you're reading."
            return when {
                gone && edit -> "This comment was deleted on $host, so there is nothing left to edit. Copy your text to keep it."
                gone -> "This thread was deleted on $host, so your reply has nowhere to go. Copy your text to keep it."
                unconfirmed -> "Your edit isn't confirmed on $host. Save sends it again. $elsewhere"
                edit -> "$elsewhere You can still save your edit."
                else -> "$elsewhere You can still reply."
            }
        }
    }
}
