package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.PastedToken
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.event.DocumentEvent

/**
 * A company's server's sign-in (spec/gitlab.md, Setting up a project, A company's server): its page that makes a token, then the
 * token pasted here. "Connect" runs [signIn] off EDT, whose failure's words show in the card, the token still there; its login goes to
 * [on], with whether this card still shows ([leave]).
 */
internal class TokenCard(token: PastedToken, title: String, plain: Boolean, private val signIn: (token: String, stopped: () -> Boolean) -> String?, private val gone: () -> Boolean, private val on: Events) : JPanel(BorderLayout()) {
    /** What the card asks of the one showing it, on EDT but [heard]. */
    interface Events {
        fun signedIn(login: String, shown: Boolean)
        /** Signed in as [login], its window closed meanwhile. Off EDT. */
        fun heard(login: String)
        /** Failed with the card gone: its words. */
        fun failed(why: String)
        /** What "Cancel" goes back to; null: no such button. */
        val back: (() -> Unit)?
    }

    private val field = JBPasswordField().apply { emptyText.text = token.example; accessibleContext.accessibleName = "Token"; isOpaque = false; alignmentX = LEFT_ALIGNMENT; maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height) }
    private val open = JButton("Open ${token.server}").apply { isOpaque = false; addActionListener { BrowserUtil.browse(token.newPage) } }
    private val connect = JButton("Connect").apply { isOpaque = false; addActionListener { connect() } }
    private val wait = JBLabel("Asking ${token.server}…", AnimatedIcon.Default(), JBLabel.LEFT).apply { font = JBFont.small(); foreground = ReviewColors.muted; isVisible = false }
    private val refused = wrappingText("", JBFont.small()).apply { foreground = ReviewColors.del; isVisible = false }
    private var shown = true
    /** Cancel was pressed: a token on its way isn't kept. */
    @Volatile private var cancelled = false

    init {
        isOpaque = false
        field.addActionListener { connect() }
        field.document.addDocumentListener(object : DocumentAdapter() { override fun textChanged(e: DocumentEvent) = next() })
        val cancel = on.back?.let { back -> JButton("Cancel").apply { isOpaque = false; addActionListener { cancelled = true; back() } } }
        add(SignInCard.framed(wrappingText(title, JBFont.label().asBold()), vgap(6),
            part(1, fine("First, create a token there. The page opens with the right settings filled in: the ${token.scope} scope."), SignInCard.buttons(open)), vgap(6),
            part(2, fine("Then paste it here"), vgap(3), field, vgap(3), refused, wait, SignInCard.buttons(*listOfNotNull(connect, cancel).toTypedArray())), vgap(3),
            fine("Kept in your IDE's password store, never in the project."), plain = plain))
        next()
    }

    private fun part(number: Int, vararg parts: JComponent) = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
        isOpaque = false
        add(JPanel(BorderLayout()).apply { isOpaque = false; add(JBLabel(StepMark.of(number, now = false)), BorderLayout.NORTH) }, BorderLayout.WEST); add(stack(*parts))
    }

    /** The button to press next is the blue one: the page until a token is here. */
    private fun next() {
        refused.isVisible = false // said of the token before
        val here = field.password.isNotEmpty()
        for ((b, blue) in listOf(open to !here, connect to here)) { b.putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, blue); b.repaint() }
    }

    /** No longer shown: a token on its way is still kept once its server takes it. */
    fun leave() { shown = false }

    private fun connect() {
        if (!connect.isEnabled) return
        val pasted = String(field.password)
        if (pasted.isBlank()) return refuse("Paste a token first")
        busy(true)
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val got = runCatching { signIn(pasted) { cancelled } }
            app.invokeLater({ land(got) }, ModalityState.any())
        }
    }

    private fun land(got: Result<String?>) {
        val login = got.getOrNull()
        if (login == null && cancelled) return
        if (gone()) { if (login != null) ApplicationManager.getApplication().executeOnPooledThread { on.heard(login) }; return }
        busy(false)
        if (login != null) { field.text = ""; return on.signedIn(login, shown) }
        val why = got.exceptionOrNull()?.message ?: "The token couldn't be checked"
        if (shown) refuse(why) else on.failed(why)
    }

    private fun busy(on: Boolean) { connect.isEnabled = !on; field.isEnabled = !on; wait.isVisible = on; if (on) refused.isVisible = false; revalidate(); repaint() }

    private fun refuse(why: String) { refused.text = "$why."; refused.isVisible = true; revalidate(); repaint(); field.requestFocusInWindow() }
}
