package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationType
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.Key
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Cursor
import java.util.function.Function
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.SwingConstants

/**
 * Above every editor during a review: the review bar (what, scope ▾, read-only, Prev, Next unviewed, Exit) and the
 * file bar (path, File / Diff, Viewed). Rebuilt by EditorNotifications whenever the review changes or an edit is refused.
 */
class ReviewBanner : EditorNotificationProvider, DumbAware {

    override fun collectNotificationData(project: Project, file: VirtualFile): Function<in FileEditor, out JComponent?>? {
        val service = ReviewService.of(project)
        val meta = service.meta ?: return null
        val path = service.relativePath(file) ?: return null // IDE pages, scratches, files outside the repo
        val change = service.changeFor(file)
        return Function { editor ->
            // The bars belong to the tab. The platform also hands over a text editor nested in another (a Markdown or
            // AsciiDoc split view) when it finishes loading, and a nested editor's bar is never shown; when that comes
            // first, the tab's own editor is never asked. So skip it, and ask again now that its tab has loaded.
            if (editor !in FileEditorManager.getInstance(project).getAllEditors(file)) {
                EditorNotifications.getInstance(project).updateNotifications(file)
                return@Function null
            }
            stack(reviewBar(project, meta, change), fileBar(project, editor, file, path, change))
        }
    }

    private fun reviewBar(project: Project, meta: ReviewMeta, change: FileChange?): JComponent {
        val service = ReviewService.of(project)
        val what = JBLabel("Reviewing ${meta.target.ref ?: meta.target.label}").apply {
            font = JBFont.label().asBold(); foreground = ReviewColors.reviewFg
        }
        val scope = flat(meta.scopeLabel, AllIcons.General.ArrowDown, iconRight = true) { scopeMenu(project, meta, it) }
            .apply { isEnabled = service.ending == null; toolTipText = greyedBy(service.ending, "Re-scope") }
        val lock = JBLabel(if (ReadOnlyFlash.of(project).on) "Read-only while reviewing. Exit review to edit." else "Read-only", AllIcons.Diff.Lock, SwingConstants.LEFT)
            .apply { font = JBFont.small(); foreground = ReviewColors.reviewFg }
        val prev = flat("Prev", AllIcons.Actions.Back) { service.previous(change?.path)?.let { openChange(project, it) } }
        val next = flat("Next unviewed", AllIcons.Actions.Forward, iconRight = true) {
            service.nextUnreviewed(change?.path)?.let { openChange(project, it) }
                ?: notifyInReview(project, "Every file is viewed", if (meta.target.reviewable) "Finish the review when you're ready." else "Exit the review when you're done.")
        }.apply { toolTipText = "Next unviewed file${keyHint("ReviewLens.NextFile")}" }
        val finish = finishButton(project)
        val exit = exitButton(project, AllIcons.Actions.Exit).flatLook()
        return JPanel(BorderLayout()).apply {
            background = if (ReadOnlyFlash.of(project).on) ReviewColors.flash else ReviewColors.review
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(ReviewColors.reviewLine), JBUI.Borders.empty(3, 12, 3, 8))
            add(row(what, scope, gap = 6), BorderLayout.WEST)
            add(lock.apply { border = JBUI.Borders.emptyLeft(6) }) // centre: a long flash message truncates, never overlaps Prev
            add(row(*listOfNotNull(prev, next, finish, exit).toTypedArray(), gap = 0), BorderLayout.EAST)
        }
    }

    private fun fileBar(project: Project, editor: FileEditor, file: VirtualFile, path: String, change: FileChange?): JComponent {
        val diffShown = editor is ReviewDiffEditor
        val service = ReviewService.of(project)
        val crumb = SimpleColoredComponent().apply {
            isOpaque = false
            path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { append("$it/", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES) }
            append(path.substringAfterLast('/'), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            if (change == null) append("   not changed in this scope", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        val bar = JPanel(BorderLayout()).apply {
            background = ReviewColors.surface
            border = JBUI.Borders.compound(JBUI.Borders.customLineBottom(ReviewColors.line), JBUI.Borders.empty(2, 12, 2, 8))
            add(crumb)
        }
        if (change == null) return bar
        val view = panel {
            row {
                segmentedButton(listOf(false, true)) { text = if (it) "Diff" else "File" }.apply {
                    selectedItem = diffShown
                    // Each view (File, Diff) has its own bar, so this control always shows its own view: after asking for
                    // the other one it snaps back, or coming back here would show a stale choice and swallow the next click.
                    whenItemSelected { diff -> if (diff != diffShown) { showView(project, file, diff); selectedItem = diffShown } }
                }
            }
        }.apply { isOpaque = false; toolTipText = keysOf("ReviewLens.ShowDiff").ifEmpty { null } }
        val toggle = JButton("Viewed").apply {
            isOpaque = false
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addActionListener { viewedFromFile(project, change, file) }
        }
        fun show() {
            val viewed = service.badge(change) == Badge.REVIEWED
            toggle.icon = if (viewed) BadgeIcon(Badge.REVIEWED) else BOX
            toggle.toolTipText = viewedTip(viewed, HostViewed.of(project).localOnly(service.meta, change), service.meta?.target?.unit ?: ReviewUnit.PR, service.hostName)
            toggle.foreground = if (viewed) ReviewColors.ok else ReviewColors.text
        }
        show()
        // The platform rebuilds this bar ~220 ms after a change (measured); the button repaints at once instead,
        // for a click and for ⌥R alike. One listener per tab: a rebuilt bar replaces it, closing the tab ends it.
        editor.getUserData(LIVE_VIEWED)?.let(Disposer::dispose)
        val live = Disposer.newDisposable().also { Disposer.register(editor, it); editor.putUserData(LIVE_VIEWED, it) }
        service.onChanged(live) { show() }
        bar.add(row(view, toggle, gap = 8), BorderLayout.EAST)
        return bar
    }

    /** One line of the scope menu and what picking it does. */
    private class ScopeItem(val label: String, val ticked: Boolean, val pick: () -> Unit)

    /**
     * All commits, "Since your last review", then each commit; picking one re-scopes the review in place. The last line
     * fetches the PR again, so commits pushed after the review started show up (and move the checkout to the new head).
     */
    private fun scopeMenu(project: Project, meta: ReviewMeta, anchor: JComponent, fetch: Boolean = false) {
        if (fetch && refusedSignedOut(project, { "Can't check for new commits: $it is signed out" }, "Exit and sign in, then try again.")) return
        val service = ReviewService.of(project)
        val git = service.git ?: return
        val head = service.active?.head ?: return
        val session = ReviewSession(git)
        // the same review only, and a sign-in's load meanwhile still lets the menu open: a pick then says what holds the
        // review (beginReview's claim); a Finish or an Exit begun meanwhile is said instead, so the click never vanishes without a word
        background(project, if (fetch) "Checking ${service.hostName} for new commits" else "Listing commits", {
            if (fetch) session.current(meta.target).let { (target, parent) -> session.load(target, parent) } else session.local(meta.target, head, meta.parentHead)
        }, current = { service.meta?.target?.key == meta.target.key }, inReview = true) { loaded ->
            if (!service.rescopes(meta.target.key)) { service.ending?.let { sayBusy(project, it, "Re-scope") }; return@background }
            fun scope(range: ScopeRange, label: String) = beginReview(project, session, loaded, range, label)
            val all = scopeLabel(loaded.commits, emptyList())
            val items = buildList {
                add(ScopeItem(all, meta.scopeLabel == all) { scope(resolveScope(loaded.start, loaded.commits, emptyList()), all) })
                sinceLastReview(loaded.head, loaded.commits, meta.seenHead)?.let { (range, label) ->
                    add(ScopeItem(label, meta.scopeLabel == label) { scope(range, label) })
                }
                loaded.commits.forEach { c ->
                    val label = scopeLabel(loaded.commits, listOf(c))
                    add(ScopeItem(c.label, meta.scopeLabel == label) { scope(resolveScope(loaded.start, loaded.commits, listOf(c)), label) })
                }
                add(ScopeItem("Check ${ReviewService.of(project).hostName} for new commits…", false) { scopeMenu(project, meta, anchor, fetch = true) })
            }
            if (fetch && loaded.head == head) notifyInReview(project, "No new commits", "${meta.target.label} has nothing newer than what you're reviewing.")
            // a stacked PR that can only compare with its base says why: the menu below lists its parent's commits too
            if (fetch) loaded.note?.let { notifyInReview(project, "${meta.target.label} is compared with its base", it, NotificationType.WARNING) }
            JBPopupFactory.getInstance().createPopupChooserBuilder(items)
                .setRenderer(object : SimpleListCellRenderer<ScopeItem>() {
                    // the factory shortcuts (create) are scheduled for removal in 2026.2; customize is the class's own hook
                    override fun customize(list: JList<out ScopeItem>, item: ScopeItem, index: Int, selected: Boolean, focused: Boolean) {
                        text = (if (item.ticked) "✓  " else "    ") + item.label
                    }
                })
                .setItemChosenCallback { it.pick() }
                .createPopup()
                .showUnder(anchor, project)
        }
    }

    /** A borderless button in the review bar's colour. */
    private fun flat(text: String, icon: Icon, iconRight: Boolean = false, onClick: (JComponent) -> Unit): JButton =
        JButton(text, icon).flatLook(iconRight).apply { addActionListener { onClick(this) } }

    /** The review bar's look: text on the bar's colour, no button chrome. */
    private fun JButton.flatLook(iconRight: Boolean = false) = apply {
        isContentAreaFilled = false; isBorderPainted = false; isOpaque = false; isFocusable = false
        foreground = ReviewColors.reviewFg
        border = JBUI.Borders.empty(2, 4)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        if (iconRight) horizontalTextPosition = SwingConstants.LEFT
    }

    private companion object {
        val LIVE_VIEWED = Key.create<com.intellij.openapi.Disposable>("review-lens.liveViewed")

        /** The empty box of an unticked "Viewed". */
        val BOX: Icon = object : Icon {
            override fun getIconWidth() = JBUI.scale(16)
            override fun getIconHeight() = JBUI.scale(16)
            override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
                val g2 = g.create() as Graphics2D
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = ReviewColors.muted
                g2.drawRoundRect(x + JBUI.scale(2), y + JBUI.scale(2), JBUI.scale(12), JBUI.scale(12), JBUI.scale(5), JBUI.scale(5))
                g2.dispose()
            }
        }
    }
}

/** The Viewed button's tooltip; [localOnly] says why the host won't take this tick on a review called a [unit]. */
fun viewedTip(viewed: Boolean, localOnly: HostViewed.LocalOnly?, unit: ReviewUnit, hostName: String, key: String = keyHint("ReviewLens.MarkReviewed")): String =
    (if (viewed) "Viewed — click to unmark" else "Mark viewed") + key + when (localOnly) {
        HostViewed.LocalOnly.HOST_KEEPS_NONE -> ". ${unit.heading}s keep Viewed in the browser only, so it's ticked here only."
        HostViewed.LocalOnly.NOT_LISTED -> ". Not in the ${unit.short}'s files on $hostName (its net change is empty), so it's ticked here only."
        null -> ""
    }
