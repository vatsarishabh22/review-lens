package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import java.awt.BorderLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The card a list shows when Review Lens can sign in to origin's server itself (spec/gitlab.md, Signing in; the prototype's
 * sign-in card): the offer, then the code, waiting while it's approved in the browser, and how it ended. The wait runs on
 * its own thread and claims no review's busy state; Cancel, a new listing or [gone] (the project closed) stop it.
 */
class SignInCard(
    private val gone: () -> Boolean,
    /** Signed in: the balloon's title ("Signed in to GitHub as me"). */
    private val onSignedIn: (String) -> Unit,
    /** Sign out of an account whose sign-in ended, so gh's or glab's account is used again. */
    private val onSignOut: (String, String) -> Unit,
    /** "Use <other> here": the switch to another account (spec/gitlab.md, Signing in, step 7). */
    private val onUse: (String) -> Unit,
) : JPanel(BorderLayout()) {
    private var server: String? = null
    private var account: String? = null
    private var remembered: String? = null
    private var repository: String? = null
    private var other: String? = null
    private var unit = ReviewUnit.PR
    /** Whether the card shows the offer, not a code or how a sign-in ended: only the offer names the repository. */
    private var atOffer = false
    /** The wait in flight, stopped by swapping it out. */
    private val waiting = AtomicReference<Any?>(null)

    init { isOpaque = false; border = JBUI.Borders.empty(8, 10, 4, 10); isVisible = false }

    /**
     * Shows the offer for [server] (null hides the card); [account], Review Lens's own whose sign-in ended; [remembered],
     * the repository's account, and [other], one held beside it to switch to.
     */
    fun offer(server: String?, account: String?, unit: ReviewUnit, remembered: String? = null, repository: String? = null, other: String? = null) {
        // a reload with the same offer keeps what the card shows (the code, "The code ran out", "Couldn't sign in"); a new
        // repository name only redraws the offer itself, never a wait in flight
        if (server != null && server == this.server && account == this.account && remembered == this.remembered && other == this.other && isVisible) {
            if (repository != this.repository) { this.repository = repository; if (atOffer) showOffer() }
            return
        }
        stop()
        this.server = server; this.account = account; this.unit = unit; this.remembered = remembered; this.repository = repository; this.other = other
        isVisible = server != null
        if (server != null) showOffer()
    }

    private val flow get() = server?.let(ReviewHosts::signIn)
    private val hostName get() = flow?.hostName ?: "the host"

    private fun showOffer() {
        atOffer = true
        val below = "Without signing in, the panel lists this repository's branches to review."
        val ended = account
        if (ended != null) return show(card(bold("Your sign-in as $ended ended"),
            // Sign out forgets the token, not the repository's account: what reviews next is the switch's, in "Reviewing as"
            fine("$hostName no longer takes Review Lens's token for $ended: it was revoked on $server, or unused for 6 months. Sign in again as $ended, or sign out and pick another account in \"Reviewing as\"."),
            // one above the other: two buttons naming the account don't fit side by side (seen in the sandbox)
            vgap(8), row(primary("Sign in again as $ended") { begin() }), vgap(6),
            row(JButton("Sign out of $ended").apply { isOpaque = false; addActionListener { onSignOut(server!!, ended) } })), below)
        // the repository's account with no sign-in (prototype: lostCard); a sign-in as another leaves it, only a switch moves on
        remembered?.let { gone -> return show(card(bold("$gone isn't signed in"),
            fine("You review ${repository ?: "this repository"} as $gone. It was signed out in another window, or its sign-in ended."),
            vgap(8), row(primary("Sign in again as $gone") { begin() }),
            // one above the other, as the ended card's: two buttons naming accounts don't fit side by side
            *other?.let { o -> arrayOf(vgap(6), row(JButton("Use $o here").apply { isOpaque = false; addActionListener { onUse(o) } })) }.orEmpty()), below) }
        val why = "This repository's origin is on $server. Signed in, Review Lens lists the ${unit.short}s waiting on you and posts your review as you${if (unit.viewedOnHost) ", and syncs Viewed" else ""}."
        show(card(bold("Sign in to $hostName to see ${unit.noun}s"), fine(why), vgap(8), row(primary("Sign in with $hostName") { begin() })), below)
    }

    private fun begin() {
        val flow = flow ?: return
        atOffer = false
        val mine = Any().also { stop(); waiting.set(it) }
        show(card(line("Asking $hostName for a code…").apply { icon = AnimatedIcon.Default() }))
        ApplicationManager.getApplication().executeOnPooledThread {
            val code = runCatching { flow.code() }
            later { if (waiting.get() === mine) code.fold({ showCode(flow, it, mine) }, { failed(it.message ?: "$hostName gave no sign-in code") }) }
        }
    }

    private fun showCode(flow: SignIn, code: DeviceCode, mine: Any) {
        CopyPasteManager.getInstance().setContents(StringSelection(code.userCode))
        val wait = line("The code is copied. It works for ${minutes(code)} minutes.")
        val open = primary("Open ${code.verificationUri.removePrefix("https://")}") {
            BrowserUtil.browse(code.verificationUri)
            wait.icon = AnimatedIcon.Default(); wait.text = "Waiting for you to approve in the browser…"
        }
        val codeLine = JBLabel(code.userCode).apply { font = JBFont.create(Font(Font.MONOSPACED, Font.BOLD, 20)) }
        val copy = JButton("Copy").apply { isOpaque = false; addActionListener { CopyPasteManager.getInstance().setContents(StringSelection(code.userCode)) } }
        val cancel = JButton("Cancel").apply { isOpaque = false; addActionListener { stop(); showOffer() } }
        show(card(bold("Enter this code on $hostName"), vgap(6), row(codeLine, copy), vgap(8), row(open, cancel), vgap(6), wait),
            below = "Review Lens asks for the ${if (flow.hostName == "GitLab") "api" else "repo"} scope: to list ${unit.short}s and post your review${if (unit.viewedOnHost) " and sync Viewed" else ""}. The token is kept in your IDE's password store.")
        ApplicationManager.getApplication().executeOnPooledThread {
            val end = runCatching { flow.await(code) { waiting.get() !== mine || gone() } }
            later {
                // a sign-in that was stored is always said, even when the card has moved on meanwhile
                if (waiting.get() !== mine) { (end.getOrNull() as? SignInEnd.SignedIn)?.let { signedIn(it) }; return@later }
                waiting.set(null)
                end.fold({ ended(it, code) }, { failed(it.message ?: "$hostName refused the sign-in") })
            }
        }
    }

    private fun ended(end: SignInEnd, code: DeviceCode) = when (end) {
        is SignInEnd.SignedIn -> signedIn(end)
        SignInEnd.Expired -> show(card(bold("The code ran out"), fine("Nobody approved it on ${code.verificationUri.removePrefix("https://").substringBefore('/')} in ${minutes(code)} minutes. A new code starts the sign-in again."),
            vgap(8), row(primary("Get a new code") { begin() }, cancelButton())))
        SignInEnd.Denied -> show(card(bold("Sign-in was cancelled on $hostName"), fine("Cancel was pressed on ${server}, so Review Lens got no token."),
            vgap(8), row(primary("Sign in again") { begin() }, cancelButton())))
        SignInEnd.Stopped -> Unit
    }

    private fun signedIn(end: SignInEnd.SignedIn) {
        // another account than the one the card named can approve: said, and the account rule's mismatch card comes later
        val title = "Signed in to $hostName as ${end.login}" + ((account ?: remembered)?.takeIf { !it.equals(end.login, ignoreCase = true) }?.let { ", not $it" } ?: "")
        offer(null, null, unit)
        onSignedIn(title)
    }

    private fun failed(reason: String) {
        waiting.set(null)
        show(card(bold("Couldn't sign in to $hostName"), fine("$reason, so nothing was kept. Approving again takes a new code."), vgap(8), row(primary("Try again") { begin() }, cancelButton())))
    }

    /** A code's life in whole minutes, rounded up: GitHub's 899 s is "15 minutes". */
    private fun minutes(code: DeviceCode) = (code.expiresInS + 59) / 60

    /** Stops the wait in flight; its thread notices within a quarter second. */
    fun stop() = waiting.set(null)

    private fun cancelButton() = JButton("Cancel").apply { isOpaque = false; addActionListener { stop(); showOffer() } }
    private fun primary(text: String, act: () -> Unit) = JButton(text).apply { putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true); isOpaque = false; addActionListener { act() } }
    private fun bold(text: String) = wrappingText(text, JBFont.label().asBold())
    private fun fine(text: String) = wrappingText(text, JBFont.small()).apply { foreground = ReviewColors.muted }
    private fun line(text: String) = JBLabel(text).apply { font = JBFont.small(); foreground = ReviewColors.muted }
    private fun card(vararg parts: JComponent) = stack(*parts).apply {
        isOpaque = true; background = ReviewColors.review
        border = JBUI.Borders.compound(RoundedLineBorder(ReviewColors.reviewLine, JBUI.scale(8)), JBUI.Borders.empty(10, 12))
    }

    private fun show(card: JComponent, below: String? = null) {
        removeAll()
        add(stack(card, *(below?.let { arrayOf(vgap(6), fine(it)) } ?: emptyArray())))
        revalidate(); repaint()
    }

    private fun later(run: () -> Unit) = ApplicationManager.getApplication().invokeLater(run, ModalityState.any()) { gone() }
}
