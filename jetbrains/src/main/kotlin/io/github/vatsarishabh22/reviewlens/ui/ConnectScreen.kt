package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.JBColor
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.WrapLayout
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.datatransfer.StringSelection
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextPane
import javax.swing.SwingConstants
import javax.swing.Timer
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

/**
 * "Connect a new account" (spec/gitlab.md, Signing in, step 7; the prototype's screen of that name): in the panel's place,
 * naming no account you have until the browser approves one. It signs in beside those and switches nothing. Its wait runs on
 * its own thread: Back ends it, a review that takes the screen away doesn't, and its end is then told to [on].
 */
class ConnectScreen(
    private val gone: () -> Boolean,
    /** Who reviews this repository; null while that isn't settled (the first open's question). */
    private val now: () -> InUse?,
    private val on: Events,
    private val signIn: (String) -> SignIn? = ReviewHosts::signIn,
    /** The accounts Review Lens itself holds on a server. Reads a file: off EDT. */
    private val own: (String) -> List<String> = ReviewHosts::own,
    private val browse: (String) -> Unit = { BrowserUtil.browse(it) },
) : JPanel(BorderLayout()) {
    /** What the screen asks of the panel; all on EDT but [heard]. */
    interface Events {
        /** An account is signed in and stored; [title] says it in a balloon when it isn't [shown] here. */
        fun stored(server: String, login: String, title: String, shown: Boolean)
        /** The same, its window closed meanwhile: the other windows' reviews hear it. Off EDT. */
        fun heard(server: String, login: String)
        /** Failed with the screen gone. */
        fun failed(title: String, text: String)
        fun use(login: String)
        fun remove(server: String, login: String)
        fun close()
    }

    /** One sign-in, from its code to its end: [cancelled] by Back or a newer one, [shown] until the screen is taken away. EDT, but [cancelled] read by its thread. */
    private class Run(val server: String, val flow: SignIn, val unit: ReviewUnit) { @Volatile var cancelled = false; var shown = true }

    private var run: Run? = null
    private val page = Page()

    init {
        add(JBScrollPane(page).apply { border = JBUI.Borders.empty(); horizontalScrollBarPolicy = JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER })
    }

    /** Asks [server] for a code and shows it; an earlier one still waiting ends. */
    fun open(server: String, unit: ReviewUnit) {
        val mine = Run(server, signIn(server) ?: return on.close(), unit)
        stop(); run = mine
        val host = mine.flow.hostName
        draw(FaceIcon(), "New $host account", "Approve it once in your browser", note("Asking $host for a code…").apply { icon = AnimatedIcon.Default(); horizontalAlignment = SwingConstants.CENTER })
        pooled {
            val held = runCatching { own(server) }.getOrDefault(emptyList())
            val code = runCatching { mine.flow.code() }
            later {
                if (mine.cancelled) return@later
                code.fold({ if (mine.shown) showCode(mine, it, sent = false); wait(mine, it, held) }, { failed(mine, it.message ?: "$host gave no sign-in code") })
            }
        }
    }

    /** A review takes the panel: the sign-in goes on, no longer shown. */
    fun leave() { run?.shown = false }

    /** Ends the sign-in that waits; its thread notices within a quarter second. */
    fun stop() { run?.cancelled = true; run = null }

    private fun wait(mine: Run, code: DeviceCode, held: List<String>) = pooled {
        val app = ApplicationManager.getApplication()
        val end = runCatching { mine.flow.await(code) { mine.cancelled || SignInCard.closing || app.isDisposed } }
        // never dropped: an account stored is heard even with its window closed
        app.invokeLater({ land(mine, end, code, held) }, ModalityState.any())
    }

    private fun land(mine: Run, end: Result<SignInEnd>, code: DeviceCode, held: List<String>) {
        val host = mine.flow.hostName
        val got = (end.getOrNull() as? SignInEnd.SignedIn)?.login
        if (gone()) { if (got != null) pooled { on.heard(mine.server, got) }; return }
        // approved as Back was clicked: stored all the same, so it is said
        val shown = mine.shown && !mine.cancelled
        if (got != null) {
            // Review Lens's own when it reviews here, though its list couldn't be read
            val here = now()?.takeIf { it.cli == null }?.login
            if (shown) if ((held + listOfNotNull(here)).any { it.equals(got, ignoreCase = true) }) alreadyHeld(mine, got) else connected(mine, got)
            return on.stored(mine.server, got, "Signed in to $host as $got", shown)
        }
        if (mine.cancelled) return
        end.onFailure { return failed(mine, it.message ?: "$host refused the sign-in") }
        if (!shown) return
        val site = code.verificationUri.removePrefix("https://").substringBefore('/')
        when (end.getOrNull()) {
            SignInEnd.Expired -> ended(mine, "The code ran out", "Nobody approved it on $site in ${minutes(code)} minutes. A new code starts the sign-in again.", "Get a new code")
            SignInEnd.Denied -> ended(mine, "Sign-in was cancelled on $host", "Cancel was pressed on $site, so Review Lens got no token.", "Sign in again")
            else -> Unit
        }
    }

    private fun showCode(mine: Run, code: DeviceCode, sent: Boolean) {
        val host = mine.flow.hostName
        val site = code.verificationUri.removePrefix("https://")
        if (!sent) copy(code)
        val open = JButton(if (sent) "Open ${site.substringBefore('/')} again" else "Open $site").apply { addActionListener { browse(code.verificationUri); if (!sent) showCode(mine, code, sent = true) } }
        if (!sent) open.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true)
        // GitHub's page lets you choose the account; GitLab's takes the one the browser is signed in to (both seen)
        val hint = if (mine.unit.viewedOnHost) styled("If ${site.substringBefore('/')} shows an account you already use, choose " to false, "Use a different account" to true, " there." to false)
            else styled("${site.substringBefore('/')} connects the account you're signed in to there, so switch to the new one first." to false)
        val scope = if (mine.unit.viewedOnHost) "repo" else "api"
        draw(FaceIcon(), "New $host account", "Approve it once in your browser",
            Step(StepMark.DONE, "Your code is copied", codeBox(code), note("It works for ${minutes(code)} minutes.")),
            Step(if (sent) StepMark.DONE else StepMark.of(2, now = true), "Enter it on $host as the new account", hint, wide(open)),
            if (sent) Step(AnimatedIcon.Default(), "Waiting for your approval…", last = true) else Step(StepMark.of(3, now = false), "Your new account appears here", last = true, later = true),
            vgap(16), foot("Review Lens asks for the $scope scope: to list ${mine.unit.short}s and post your review${if (mine.unit.viewedOnHost) " and sync Viewed" else ""}. The token is kept in your IDE's password store."))
    }

    /** [got] is new to Review Lens: who reviews here is unchanged until you say so. */
    private fun connected(mine: Run, got: String) {
        val at = now()
        val same = at?.login.equals(got, ignoreCase = true)
        // gh or glab only stood in for the sign-in that ended: the repository is back on Review Lens's by itself
        if (same && at?.handover == true) return draw(FaceIcon(got), "$got is connected", "This repository uses Review Lens's sign-in again.", wide(primary("Done") { on.close() }), back = false)
        val who = at?.let {
            if (same) card(JBLabel(AvatarIcon(it.login, it.login, 22)), styled("This repository still uses ${it.cli}'s sign-in of it" to false))
            else card(JBLabel(AvatarIcon(it.login, it.login, 22)), stack(styled("This repository is still reviewed as" to false), wrappingText(it.login, JBFont.label().asBold())))
        }
        val parts = listOfNotNull(who, who?.let { vgap(14) },
            wide(primary(if (same) "Use the new sign-in here" else "Review as $got here") { on.use(got) }), vgap(6),
            wide(JButton("Done").apply { addActionListener { on.close() } }), vgap(12),
            Wrapped().apply { add(note("Not the account you meant?")); add(ActionLink("Remove it") { on.remove(mine.server, got) }.apply { font = JBFont.small() }) })
        draw(FaceIcon(got), "$got is connected", if (at == null) "You can now choose it for this repository." else null, *parts.toTypedArray(), back = false)
    }

    private fun alreadyHeld(mine: Run, got: String) = again(mine, FaceIcon(got), "$got was already connected",
        "Nothing changed. " + if (mine.unit.viewedOnHost) "For a different one, choose Use a different account on ${mine.server}." else "For a different one, sign in to ${mine.server} as it first.", "Get a new code")

    private fun failed(mine: Run, reason: String) {
        val title = "Couldn't sign in to ${mine.flow.hostName}"
        if (mine.shown) ended(mine, title, "$reason, so nothing was kept. Approving again takes a new code.", "Try again")
        else on.failed(title, "$reason, so nothing was kept.")
    }

    private fun ended(mine: Run, title: String, why: String, again: String) = again(mine, FaceIcon(bad = true), title, why, again)

    private fun again(mine: Run, face: Icon, title: String, why: String, again: String) =
        draw(face, title, why, wide(primary(again) { open(mine.server, mine.unit) }))

    private fun draw(face: Icon, title: String, sub: String?, vararg body: JComponent, back: Boolean = true) {
        page.removeAll()
        if (back) page.add(row(ActionLink("Back") { stop(); on.close() }.apply { icon = AllIcons.Actions.Back; accessibleContext.accessibleName = "Back" }))
        val face56 = JBLabel(face).apply { horizontalAlignment = SwingConstants.CENTER; maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height) }
        page.add(stack(*listOfNotNull(vgap(8), face56, vgap(10), styled(title to true, font = JBFont.label().biggerOn(3f), color = ReviewColors.text, center = true),
            sub?.let { vgap(3) }, sub?.let { styled(it to false, center = true) }, vgap(16), *body).toTypedArray()))
        page.revalidate(); page.repaint()
    }

    private fun codeBox(code: DeviceCode): JComponent {
        val text = JBLabel(code.userCode).apply { font = JBFont.create(Font(Font.MONOSPACED, Font.BOLD, 19)) }
        // as wide as its longest word, so the row never jumps
        val copy = JButton("Copy again").apply { isOpaque = false; preferredSize = preferredSize; this.text = "Copy" }
        val again = Timer(SignInCard.COPIED_MS) { copy.text = "Copy again" }.apply { isRepeats = false }
        copy.addActionListener { copy(code); copy.text = "Copied"; again.restart() }
        return CodeBox(text, copy)
    }

    private fun copy(code: DeviceCode) = CopyPasteManager.getInstance().setContents(StringSelection(code.userCode))
    private fun minutes(code: DeviceCode) = (code.expiresInS + 59) / 60
    private fun pooled(work: () -> Unit) { ApplicationManager.getApplication().executeOnPooledThread(work) }
    private fun later(work: () -> Unit) = ApplicationManager.getApplication().invokeLater(work, ModalityState.any()) { gone() }

    private fun note(text: String) = mutedLabel(text)
    private fun primary(text: String, act: () -> Unit) = JButton(text).apply { putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true); addActionListener { act() } }
    private fun wide(button: JButton) = button.apply { isOpaque = false; maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height) }
    private fun card(icon: JComponent, text: JComponent) = Boxed(BorderLayout(JBUI.scale(10), 0)).apply { add(icon, BorderLayout.WEST)
        add(JPanel(GridBagLayout()).apply { isOpaque = false; add(text, GridBagConstraints().apply { fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 }) }) // beside the icon's middle
    }
    private fun foot(text: String) = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        border = JBUI.Borders.compound(JBUI.Borders.customLineTop(ReviewColors.line), JBUI.Borders.emptyTop(12))
        add(JBLabel(AllIcons.Diff.Lock).apply { verticalAlignment = SwingConstants.TOP }, BorderLayout.WEST); add(styled(text to false))
    }

    /** Small muted text that wraps, plain but for its bold runs. */
    private fun styled(vararg runs: Pair<String, Boolean>, font: Font = JBFont.small(), color: Color = ReviewColors.muted, center: Boolean = false) = JTextPane().apply {
        isEditable = false; isFocusable = false; isOpaque = false; border = null; this.font = font; alignmentX = Component.LEFT_ALIGNMENT
        for ((text, bold) in runs) styledDocument.insertString(styledDocument.length, text, SimpleAttributeSet().also {
            StyleConstants.setBold(it, bold); StyleConstants.setFontSize(it, font.size); StyleConstants.setFontFamily(it, font.family); StyleConstants.setForeground(it, if (bold) ReviewColors.text else color)
        })
        if (center) styledDocument.setParagraphAttributes(0, styledDocument.length, SimpleAttributeSet().also { StyleConstants.setAlignment(it, StyleConstants.ALIGN_CENTER) }, false)
    }

    /** The screen's content, at most a readable width and centred in a wider panel. */
    private class Page : ScrollStack(JBUI.Borders.empty()) {
        override fun getInsets(): Insets = maxOf(JBUI.scale(16), (width - JBUI.scale(348)) / 2).let { Insets(JBUI.scale(10), it, JBUI.scale(16), it) }
    }

    /** A rounded box on the theme's field colour, as wide as the panel. */
    private open class Boxed(layout: BorderLayout) : JPanel(layout) {
        init { background = JBColor.lazy { UIUtil.getTextFieldBackground() }; border = JBUI.Borders.compound(RoundedLineBorder(ReviewColors.line, JBUI.scale(8)), JBUI.Borders.empty(8, 12)) }
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    /** The code with its [copy] beside it, or under it in a panel too narrow for both: a code is never cut. */
    private class CodeBox(private val code: JComponent, private val copy: JComponent) : Boxed(BorderLayout(JBUI.scale(8), JBUI.scale(4))) {
        init { add(code); add(copy, BorderLayout.EAST) }
        override fun doLayout() {
            val at = if (width - insets.left - insets.right < code.preferredSize.width + copy.preferredSize.width + JBUI.scale(8)) BorderLayout.SOUTH else BorderLayout.EAST
            if ((layout as BorderLayout).getConstraints(copy) != at) { remove(copy); add(copy, at); revalidate() }
            super.doLayout()
        }
    }

    /** A centred line that goes on to a second one in a narrow panel, measured again once its width is known: nothing in it is lost. */
    private class Wrapped : JPanel(WrapLayout(FlowLayout.CENTER, JBUI.scale(4), 0)) {
        init { isOpaque = false }
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
        override fun doLayout() {
            super.doLayout()
            if (layout.preferredLayoutSize(this).height != height) revalidate()
        }
    }

    /** One step: its mark beside its title, and a line down to the next unless it is the [last]. */
    private class Step(mark: Icon, title: String, vararg body: JComponent, private val last: Boolean = false, later: Boolean = false) : JPanel(BorderLayout(JBUI.scale(10), 0)) {
        init {
            isOpaque = false; alignmentX = LEFT_ALIGNMENT
            border = JBUI.Borders.emptyBottom(if (last) 0 else 16)
            add(JBLabel(mark).apply { verticalAlignment = SwingConstants.TOP; horizontalAlignment = SwingConstants.CENTER; preferredSize = Dimension(JBUI.scale(MARK), JBUI.scale(MARK)) }, BorderLayout.WEST)
            val name = wrappingText(title, if (later) JBFont.label() else JBFont.label().asBold()).apply { if (later) foreground = ReviewColors.muted; border = JBUI.Borders.emptyTop(2) }
            add(stack(name, *body.flatMap { listOf(vgap(7), it) }.toTypedArray()))
        }

        override fun paintComponent(g: Graphics) {
            super.paintComponent(g)
            if (last) return
            g.color = ReviewColors.line
            val x = JBUI.scale(MARK) / 2
            g.drawLine(x, JBUI.scale(MARK + 4), x, height - JBUI.scale(4))
        }
    }

    /** A step's mark: done, or its number, filled for the one to do now. */
    private class StepMark(private val number: Int?, private val now: Boolean) : Icon {
        override fun getIconWidth() = JBUI.scale(MARK)
        override fun getIconHeight() = JBUI.scale(MARK)
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) = drawn(g, x, y) { g2 ->
            val s = iconWidth
            if (number == null) return@drawn tick(g2, s)
            g2.color = if (now) ReviewColors.accent else ReviewColors.chip
            g2.fillOval(0, 0, s, s)
            centred(g2, "$number", s, s * 0.5f, if (now) Color.WHITE else ReviewColors.muted)
        }

        companion object { val DONE = StepMark(null, false); fun of(number: Int, now: Boolean) = StepMark(number, now) }
    }

    /** The screen's face: an empty place for an account to come, the [login] once connected, or a failure ([bad]). */
    private class FaceIcon(private val login: String? = null, private val bad: Boolean = false) : Icon {
        override fun getIconWidth() = JBUI.scale(62)
        override fun getIconHeight() = JBUI.scale(60)
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) = drawn(g, x, y) { g2 ->
            val s = JBUI.scale(56)
            g2.translate(JBUI.scale(3), JBUI.scale(1))
            if (login != null) {
                AvatarIcon(login, login, 56).paintIcon(c, g2, 0, 0)
                g2.translate(s - JBUI.scale(18), s - JBUI.scale(18))
                val badge = JBUI.scale(20)
                g2.color = UIUtil.getPanelBackground(); g2.fillOval(-JBUI.scale(2), -JBUI.scale(2), badge + JBUI.scale(4), badge + JBUI.scale(4))
                return@drawn tick(g2, badge)
            }
            g2.color = if (bad) ReviewColors.review else ReviewColors.accentSoft
            g2.fillOval(0, 0, s, s)
            g2.color = if (bad) ReviewColors.reviewLine else ReviewColors.accent
            val dash = floatArrayOf(JBUI.scale(4).toFloat(), JBUI.scale(3).toFloat())
            g2.stroke = if (bad) BasicStroke(JBUI.scale(1.5f)) else BasicStroke(JBUI.scale(1.5f), BasicStroke.CAP_BUTT, BasicStroke.JOIN_ROUND, 1f, dash, 0f)
            g2.drawOval(0, 0, s, s)
            centred(g2, if (bad) "!" else "+", s, s * 0.42f, if (bad) ReviewColors.warn else ReviewColors.accent)
        }
    }

    private companion object {
        const val MARK = 22

        fun drawn(g: Graphics, x: Int, y: Int, paint: (Graphics2D) -> Unit) {
            val g2 = g.create() as Graphics2D
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.translate(x, y)
            try { paint(g2) } finally { g2.dispose() }
        }

        /** A white tick in a green disc [s] wide. */
        fun tick(g2: Graphics2D, s: Int) {
            g2.color = ReviewColors.ok; g2.fillOval(0, 0, s, s)
            g2.color = Color.WHITE; g2.stroke = BasicStroke(s * 0.1f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2.drawPolyline(intArrayOf((s * .3).toInt(), (s * .44).toInt(), (s * .7).toInt()), intArrayOf((s * .52).toInt(), (s * .66).toInt(), (s * .37).toInt()), 3)
        }

        fun centred(g2: Graphics2D, text: String, s: Int, size: Float, color: Color) {
            g2.color = color; g2.font = JBFont.label().deriveFont(Font.BOLD, size)
            g2.drawString(text, (s - g2.fontMetrics.stringWidth(text)) / 2, (s - g2.fontMetrics.height) / 2 + g2.fontMetrics.ascent)
        }
    }
}
