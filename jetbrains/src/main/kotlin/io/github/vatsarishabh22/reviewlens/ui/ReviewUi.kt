package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.keymap.KeymapUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.EditorTextField
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.scale.JBUIScale
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextPane
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.border.Border
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

/**
 * Every colour the plugin paints, in one place. Each is a JBColor, resolved when painted, never when a component is built:
 * the platform repaints on a theme or editor-scheme switch, so nothing of ours has to listen for one.
 */
object ReviewColors {
    val accent = JBColor(0x3574f0, 0x3574f0)
    val accentSoft = JBColor(0xe6eeff, 0x25324d)
    val review = JBColor(0xfff6e5, 0x3a3220)
    val reviewLine = JBColor(0xf2d9a6, 0x5c4b22)
    val reviewFg = JBColor(0x6b4e00, 0xf0d28c)
    val add = JBColor(0x3b9b46, 0x5fb865)
    val del = JBColor(0xb0303b, 0xf08f8f)
    val mod = JBColor(0x6c9bd2, 0x6c9bd2)
    val ok = JBColor(0x3b9b46, 0x5fb865)
    /** The "✓ Reviewed" pill behind [ok] text. */
    val okSoft = JBColor(0xe3f3e5, 0x253a28)
    val star = JBColor(0xe5a50a, 0xf2c55c)
    /** A suggested change's removed and added lines, as the prototype's diff colours. */
    val delSoft = JBColor(0xfbe9e9, 0x402629)
    val addSoft = JBColor(0xe9f5e6, 0x253a28)
    /** Someone else's open review thread. */
    val other = JBColor(0x7a5af5, 0xa78bfa)
    val otherSoft = JBColor(0xefeaff, 0x2e2747)
    val warn = JBColor(0xc27c0e, 0xe0a63a)
    val chip = JBColor(0xebecf0, 0x393b40)
    val flash = JBColor(0xf8d79a, 0x6b5320)
    /** The badge of a server no provider is sure of. */
    val unknownHost = JBColor(0x8b8f98, 0x8b8f98)
    val muted: Color = JBColor.lazy { UIUtil.getContextHelpForeground() }
    val line: Color = JBColor.lazy { JBColor.border() }
    val text: Color = JBColor.lazy { UIUtil.getLabelForeground() }
    /** The panel and bars around the editor: theme surfaces, like the platform's own editor banners. */
    val surface: Color = JBColor.lazy { JBUI.CurrentTheme.ToolWindow.background() }
    /** Inside the editor (the comment cards): the editor scheme, which can differ from the theme (light UI, dark editor). */
    val editorBackground: Color = JBColor.lazy { EditorColorsManager.getInstance().globalScheme.defaultBackground }
    val editorText: Color = JBColor.lazy { EditorColorsManager.getInstance().globalScheme.defaultForeground }

    fun status(status: Char): Color = when (status) { 'A' -> add; 'D' -> del; else -> mod }
}

private val AVATAR_COLORS = listOf(0xc2185b, 0x00897b, 0xef6c00, 0x3949ab, 0x7b61c9, 0x2e7d32, 0x6d4c41).map(::Color)

/** A filled circle with initials, coloured by a stable hash of [key] (the login), like GitHub's fallback avatars. */
class AvatarIcon(name: String, key: String, private val size: Int = 24) : Icon {
    private val initials = name.split(' ', '-', '_').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase() }.ifEmpty { "?" }
    private val color = AVATAR_COLORS[Math.floorMod(key.hashCode(), AVATAR_COLORS.size)]

    override fun getIconWidth() = JBUI.scale(size)
    override fun getIconHeight() = JBUI.scale(size)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val s = iconWidth
        g2.color = color
        g2.fillOval(x, y, s, s)
        g2.color = Color.WHITE
        g2.font = JBFont.label().deriveFont(Font.BOLD, s * 0.4f)
        val fm = g2.fontMetrics
        g2.drawString(initials, x + (s - fm.stringWidth(initials)) / 2, y + (s - fm.height) / 2 + fm.ascent)
        g2.dispose()
    }
}

/** A provider's two letters on its colour; "?" on grey while no provider is sure. */
class HostBadgeIcon(private val badge: HostBadge?) : Icon {
    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = JBUI.scale(16)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        val s = iconWidth
        val text = badge?.text ?: "?"
        g2.color = badge?.let { Color(it.color) } ?: ReviewColors.unknownHost
        g2.fillRoundRect(x, y, s, s, s / 2, s / 2)
        g2.color = Color.WHITE
        g2.font = JBFont.label().deriveFont(Font.BOLD, s * 0.5f)
        val fm = g2.fontMetrics
        g2.drawString(text, x + (s - fm.stringWidth(text)) / 2, y + (s - fm.height) / 2 + fm.ascent)
        g2.dispose()
    }
}

/** ⭐ not viewed · ✅ viewed · 🔄 changed since viewed, drawn like the prototype's icons. */
class BadgeIcon(private val badge: Badge) : Icon {
    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = JBUI.scale(16)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.translate(x, y)
        JBUIScale.scale(1f).toDouble().let { g2.scale(it, it) }
        when (badge) {
            Badge.TODO -> {
                g2.color = ReviewColors.star
                g2.fill(polygon(8.0, 1.2, 10.1, 5.6, 14.9, 6.2, 11.4, 9.5, 12.3, 14.3, 8.0, 12.0, 3.7, 14.3, 4.6, 9.5, 1.1, 6.2, 5.9, 5.6))
            }
            Badge.REVIEWED -> {
                g2.color = ReviewColors.ok
                g2.fill(RoundRectangle2D.Double(1.5, 1.5, 13.0, 13.0, 6.0, 6.0))
                g2.color = Color.WHITE
                g2.stroke = BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.draw(Path2D.Double().apply { moveTo(4.5, 8.2); lineTo(6.8, 10.5); lineTo(11.5, 5.6) })
            }
            Badge.CHANGED_SINCE -> {
                g2.color = ReviewColors.warn
                g2.stroke = BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.drawArc(3, 3, 10, 10, 50, 300)
                g2.draw(Path2D.Double().apply { moveTo(13.0, 2.5); lineTo(13.0, 5.5); lineTo(10.0, 5.5) })
            }
        }
        g2.dispose()
    }

    private fun polygon(vararg xy: Double) = Path2D.Double().apply {
        moveTo(xy[0], xy[1]); for (i in 2 until xy.size step 2) lineTo(xy[i], xy[i + 1]); closePath()
    }
}

/** A folder's box, as the prototype draws it: ✅ when all its files are viewed, "–" when some are, an empty box when none. */
class FolderMark(private val viewed: Int, private val total: Int) : Icon {
    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = JBUI.scale(16)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        if (allViewed(viewed, total)) return BadgeIcon(Badge.REVIEWED).paintIcon(c, g, x, y)
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.translate(x, y)
        JBUIScale.scale(1f).toDouble().let { g2.scale(it, it) }
        if (viewed > 0) {
            g2.color = ReviewColors.accent
            g2.stroke = BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2.draw(Line2D.Double(4.5, 8.0, 11.5, 8.0))
        } else {
            g2.color = ReviewColors.star
            g2.stroke = BasicStroke(1.3f)
            g2.draw(RoundRectangle2D.Double(2.0, 2.0, 12.0, 12.0, 6.0, 6.0))
        }
        g2.dispose()
    }
}

/** A small rounded label: "Review requested", "Resume · …", branch chips. */
class Pill(text: String, private val fill: Color, fg: Color, mono: Boolean = false) : JBLabel(text) {
    init {
        foreground = fg
        font = if (mono) JBFont.create(Font(Font.MONOSPACED, Font.PLAIN, 11)) else JBFont.small().asBold()
        border = JBUI.Borders.empty(1, 6)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = fill
        g2.fillRoundRect(0, 0, width, height, JBUI.scale(if (font.isBold) 18 else 8), JBUI.scale(if (font.isBold) 18 else 8))
        g2.dispose()
        super.paintComponent(g)
    }
}

/** The thin green bar under the review title. */
class ProgressStrip : JComponent() {
    var fraction = 0.0
        set(value) { field = value.coerceIn(0.0, 1.0); repaint() }

    init { alignmentX = LEFT_ALIGNMENT }

    override fun getPreferredSize() = Dimension(JBUI.scale(100), JBUI.scale(6))
    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, JBUI.scale(6))

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val h = height
        g2.color = ReviewColors.chip
        g2.fillRoundRect(0, 0, width, h, h, h)
        g2.color = ReviewColors.ok
        g2.fillRoundRect(0, 0, (width * fraction).toInt(), h, h, h)
        g2.dispose()
    }
}

/**
 * How a comment reads wherever it is drawn (its card in the editor, its row in the Comments tab): someone's thread by
 * its state on the host, or one of your drafts. The one place a state gets its words and colours.
 */
enum class CommentLook(private val words: String, val fill: Color, val fg: Color, val stripe: Color) {
    OPEN("open", ReviewColors.otherSoft, ReviewColors.other, ReviewColors.other),
    RESOLVED("resolved", ReviewColors.okSoft, ReviewColors.ok, ReviewColors.ok),
    OUTDATED("outdated", ReviewColors.chip, ReviewColors.muted, ReviewColors.line),
    POSTED("on %s", ReviewColors.accentSoft, ReviewColors.accent, ReviewColors.accent),
    PENDING("Pending", ReviewColors.review, ReviewColors.reviewFg, ReviewColors.reviewLine);

    /** Its words; a posted draft names the host it is on. */
    fun label(host: String) = words.format(host)

    companion object {
        fun of(state: ThreadState): CommentLook = of(RemarkKind.of(state))
        fun of(kind: RemarkKind): CommentLook = when (kind) {
            RemarkKind.OPEN -> OPEN; RemarkKind.RESOLVED -> RESOLVED; RemarkKind.OUTDATED -> OUTDATED; RemarkKind.POSTED -> POSTED; RemarkKind.PENDING -> PENDING
        }
    }
}

/** A vertical stack that tracks its scroll pane's width, so wrapped text reflows and long titles end in "…" instead of scrolling sideways. */
open class ScrollStack(border: Border) : JPanel(), Scrollable {
    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        this.border = border
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
    override fun getScrollableUnitIncrement(r: Rectangle, o: Int, d: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(r: Rectangle, o: Int, d: Int) = r.height
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}

/** A list row you click to open: a hand cursor, a shade while the pointer is over it, and a pick from anywhere on it. */
abstract class PickRow(layout: LayoutManager) : JPanel(layout) {
    protected var hover = false
        private set

    init {
        isOpaque = false
        alignmentX = LEFT_ALIGNMENT
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }

    /** [onPick] on a click on this row or any of [parts] (labels take their own clicks); the shade follows the pointer. */
    protected fun pickOn(onPick: () -> Unit, vararg parts: JComponent) {
        val mouse = object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) = onPick()
            override fun mouseEntered(e: MouseEvent) { hover = true; repaint() }
            override fun mouseExited(e: MouseEvent) {
                if (!contains(SwingUtilities.convertPoint(e.component, e.point, this@PickRow))) { hover = false; repaint() }
            }
        }
        (listOf(this) + parts).forEach { it.addMouseListener(mouse) }
    }

    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
}


fun mutedLabel(text: String = "", small: Boolean = true) = JBLabel(text).apply {
    foreground = ReviewColors.muted
    if (small) font = JBFont.small()
}

fun sectionLabel(text: String) = JBLabel(text.uppercase()).apply {
    foreground = ReviewColors.muted
    font = JBFont.small().asBold()
}

/** Plain text that wraps to the panel's width (no HTML, so nothing from a PR body can render as markup). */
fun wrappingText(text: String, font: Font = JBFont.label()) = object : JBTextArea(text) {
    // display only: its caret (the look and feel's own) scrolls itself into view as it is shown, so a list of these (a
    // PR's 31 commits) dragged the panel to its bottom as it loaded; text nobody edits never asks to be scrolled to
    override fun scrollRectToVisible(rect: Rectangle) = Unit
}.apply {
    isEditable = false
    isFocusable = false
    lineWrap = true
    wrapStyleWord = true
    isOpaque = false
    border = null
    this.font = font
    alignmentX = Component.LEFT_ALIGNMENT
}

/** "⌥N" on a Mac, "Alt+N" elsewhere: the keys [action] has in the user's own keymap, as this system writes them; "" with none. */
fun keysOf(action: String): String = KeymapUtil.getFirstKeyboardShortcutText(action)

/** [keysOf] after a tooltip's words: " (⌥N)"; "" with none. */
fun keyHint(action: String): String = keysOf(action).let { if (it.isEmpty()) "" else " ($it)" }

fun vgap(height: Int): JComponent = Box.createVerticalStrut(JBUI.scale(height)) as JComponent

/** Children top to bottom, each as wide as the panel. */
fun stack(vararg parts: JComponent) = JPanel().apply {
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    isOpaque = false
    alignmentX = Component.LEFT_ALIGNMENT
    parts.forEach { it.alignmentX = Component.LEFT_ALIGNMENT; add(it) }
}

/** A wrapping bold title with a muted suffix (the PR number), plain text only. */
fun titleText(title: String, suffix: String?, font: Font) = JTextPane().apply {
    isEditable = false
    isFocusable = false
    isOpaque = false
    border = null
    this.font = font
    alignmentX = Component.LEFT_ALIGNMENT
    val bold = SimpleAttributeSet().also { StyleConstants.setBold(it, true); StyleConstants.setFontSize(it, font.size); StyleConstants.setFontFamily(it, font.family) }
    styledDocument.insertString(0, title, bold)
    if (suffix != null) {
        val muted = SimpleAttributeSet(bold).also { StyleConstants.setBold(it, false); StyleConstants.setForeground(it, ReviewColors.muted) }
        styledDocument.insertString(styledDocument.length, "  $suffix", muted)
    }
}

/** Components left to right with a gap between them (none before the first), left-aligned in a vertical stack. */
fun row(vararg parts: JComponent, gap: Int = 8) = JPanel().apply {
    layout = BoxLayout(this, BoxLayout.X_AXIS)
    isOpaque = false
    alignmentX = Component.LEFT_ALIGNMENT
    parts.forEachIndexed { i, part ->
        if (i > 0) add(Box.createHorizontalStrut(JBUI.scale(gap)))
        part.alignmentY = Component.CENTER_ALIGNMENT
        add(part)
    }
    add(Box.createHorizontalGlue())
}

/** The comment box's height before it grows with its text. */
val COMMENT_BOX_MIN get() = JBUI.scale(64)

/**
 * The comment box's field, wherever it opens: under a line here, or in the Comments tab's edit popup. An
 * EditorTextField (a small editor of its own), not a text area: Enter and Backspace act on it, never on the read-only file.
 */
fun commentField(project: Project, text: String, placeholder: String, width: Int): EditorTextField =
    EditorTextField(EditorFactory.getInstance().createDocument(text), project, PlainTextFileType.INSTANCE, false, false).apply {
        setPlaceholder(placeholder)
        setShowPlaceholderWhenFocused(true)
        // wraps like prose: no wrap arrows, no hanging indent
        addSettingsProvider { it.settings.isUseSoftWraps = true; it.settings.isPaintSoftWraps = false; it.settings.isUseCustomSoftWrapIndent = true; it.settings.customSoftWrapIndent = 0; it.setBorder(JBUI.Borders.empty(8, 10))
            it.setVerticalScrollbarVisible(true) } // past its tallest the text scrolls instead of disappearing
        preferredSize = Dimension(width, COMMENT_BOX_MIN)
    }

/** The pending-comment count on Finish review: a translucent white pill, as in the prototype. */
internal class CountIcon(private val count: Int) : Icon {
    private val font get() = JBFont.small().asBold()
    override fun getIconWidth() = JBUI.scale(10 + 7 * "$count".length)
    override fun getIconHeight() = JBUI.scale(16)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.color = Color(255, 255, 255, 64)
        g2.fillRoundRect(x, y + JBUI.scale(1), iconWidth, iconHeight - JBUI.scale(2), JBUI.scale(14), JBUI.scale(14))
        g2.color = Color.WHITE
        g2.font = font
        val fm = g2.fontMetrics
        g2.drawString("$count", x + (iconWidth - fm.stringWidth("$count")) / 2, y + (iconHeight + fm.ascent - fm.descent) / 2)
        g2.dispose()
    }
}

/** Finish review with the pending-comment count, for the review bar and the Review panel; greyed while the review ends. Null for a branch: nowhere to post. */
fun finishButton(project: Project): JButton? {
    val service = ReviewService.of(project)
    if (service.meta?.target?.reviewable != true) return null
    val pending = ReviewDrafts.of(project).outbox().size
    return JButton("Finish review", if (pending > 0) CountIcon(pending) else null).apply {
        putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
        isOpaque = false; isFocusable = false
        horizontalTextPosition = SwingConstants.LEFT
        isEnabled = service.ending == null
        toolTipText = greyedBy(service.ending, "Finish review")
        addActionListener { showFinishReview(project, this) }
    }
}

/** Exit, for the review bar, the Review panel and a review that couldn't be opened: "Exiting…" with a spinner while it exits, greyed while the review posts. */
fun exitButton(project: Project, icon: Icon? = null, text: String = "Exit"): JButton {
    val service = ReviewService.of(project)
    val exiting = service.ending == ReviewService.Ending.EXITING
    return JButton(if (exiting) ReviewService.Ending.EXITING.busy else text, if (exiting) AnimatedIcon.Default.INSTANCE else icon).apply {
        toolTipText = greyedBy(service.ending, "Exit") ?: "Back to ${service.active?.originalRef}"
        isEnabled = service.ending == null
        addActionListener { exitReview(project) }
    }
}

/** Shows this popup under [anchor], or centred when the button is gone (its bar was rebuilt while the popup's content was read): never at the screen's corner. */
fun JBPopup.showUnder(anchor: JComponent?, project: Project) = if (anchor != null && anchor.isShowing) showUnderneathOf(anchor) else showCenteredInCurrentWindow(project)
