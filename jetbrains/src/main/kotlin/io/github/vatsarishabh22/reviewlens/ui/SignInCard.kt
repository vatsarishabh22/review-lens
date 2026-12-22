package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.AppLifecycleListener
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
import com.intellij.util.ui.WrapLayout
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * The card a list shows when Review Lens can sign in to origin's server itself (spec/gitlab.md, Signing in; the prototype's
 * sign-in card): the offer, then the code, waiting while it's approved in the browser, and how it ended. The wait runs on
 * its own thread and claims no review's busy state; only Cancel, a new sign-in on this card or the IDE closing stop it
 * (spec/gitlab.md, Signing in, step 2): a card that moves on only stops showing it, and its end is said in a balloon.
 */
class SignInCard(
    private val gone: () -> Boolean,
    /** Signed in on a server as an account, and the balloon's title ("Signed in to GitHub as me"). */
    private val onSignedIn: (server: String, login: String, title: String) -> Unit,
    /** Sign out of an account whose sign-in ended, so gh's or glab's account is used again. */
    private val onSignOut: (String, String) -> Unit,
    /** "Use <other> here": the switch to another account (spec/gitlab.md, Signing in, step 7). */
    private val onUse: (String) -> Unit,
    /** Signed in as another account than asked (the mismatch card): stored, so the other windows' reviews going as it hear it; this card stays. */
    private val onStoredAs: (server: String, login: String) -> Unit,
    /** The server's own sign-in, if Review Lens has one there. */
    private val signIn: (String) -> SignIn? = ReviewHosts::signIn,
    /** A sign-in stored after the project closed: the other windows' reviews hear it, as the panel would have told them. */
    private val heard: (server: String, login: String) -> Unit = { s, l -> ReviewPanel.signInChanged(s, l) },
    /** A sign-in no card shows any more whose ask for the code or the token failed: the balloon's title and its words. */
    private val onFailed: (title: String, text: String) -> Unit,
) : JPanel(BorderLayout()) {
    private var server: String? = null
    private var account: String? = null
    private var remembered: String? = null
    private var repository: String? = null
    private var other: String? = null
    private var unit = ReviewUnit.PR
    /** Whether the card shows the offer, not a code or how a sign-in ended: only the offer names the repository. */
    private var atOffer = false
    /** Opened straight at the code ([signInAs], in a review): Cancel hides it, as there is no offer behind it. */
    private var direct = false
    /** What the card shows: the ask for a code (its code is dropped when the card moves on), or a [Wait]; null for neither. */
    private val waiting = AtomicReference<Any?>(null)
    /** This card's latest sign-in, shown or not: a new one, or Cancel, ends it. EDT only. */
    private var latest: Ask? = null

    /** A sign-in under way, shown or not, until Cancel or a new one on this card ends it. */
    private open class Ask { @Volatile var cancelled = false }

    /** One sign-in from its code to its end, apart from what the card shows: where, how and as whom it was asked. */
    private class Wait(val server: String, val flow: SignIn, val asked: String?) : Ask()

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
        waiting.set(null) // stops showing a sign-in, never ends it
        this.server = server; this.account = account; this.unit = unit; this.remembered = remembered; this.repository = repository; this.other = other
        direct = false
        isVisible = server != null
        if (server != null) showOffer()
    }

    /** Straight to the code for signing in as [login] on [server]: the review's lost sign-in (prototype: authCard), from the row or Finish. */
    fun signInAs(server: String, login: String, unit: ReviewUnit, repository: String?) {
        stop()
        this.server = server; this.account = null; this.unit = unit; this.remembered = login; this.repository = repository; this.other = null
        direct = true
        isVisible = true
        begin()
    }

    private val flow get() = server?.let(signIn)
    private val hostName get() = flow?.hostName ?: "the host"

    private fun showOffer() {
        atOffer = true
        val below = "Without signing in, the panel lists this repository's branches to review."
        // one card for an account with no sign-in, wherever it shows (prototype: lostCard): Review Lens's own whose pair is
        // gone says why and offers Sign out, which forgets the token, not the repository's account; the repository's account
        // with no sign-in offers another held beside it. A sign-in as another leaves it; only a switch moves on
        val ended = account
        val login = ended ?: remembered
        if (login != null) return show(card(bold("$login isn't signed in"),
            fine("You review ${repository ?: "this repository"} as $login. " + if (ended != null) "$hostName no longer takes Review Lens's token for it: revoked on $server, or unused for 6 months."
                else "It was signed out in another window, or its sign-in ended."),
            vgap(5), buttons(primary("Sign in again as $login") { begin() },
                if (ended != null) JButton("Sign out of $ended").apply { isOpaque = false; addActionListener { onSignOut(server!!, ended) } }
                else other?.let { o -> JButton("Use $o here").apply { isOpaque = false; addActionListener { onUse(o) } } })), below)
        val why = "This repository's origin is on $server. Signed in, Review Lens lists the ${unit.short}s waiting on you and posts your review as you${if (unit.viewedOnHost) ", and syncs Viewed" else ""}."
        show(card(bold("Sign in to $hostName to see ${unit.noun}s"), fine(why), vgap(8), row(primary("Sign in with $hostName") { begin() })), below)
    }

    private fun begin() {
        val flow = flow ?: return
        atOffer = false
        val mine = Ask().also { stop(); latest = it; waiting.set(it) }
        val noCode = "${flow.hostName} gave no sign-in code"
        show(card(line("Asking $hostName for a code…").apply { icon = AnimatedIcon.Default() }))
        ApplicationManager.getApplication().executeOnPooledThread {
            val code = runCatching { flow.code() }
            later {
                if (waiting.get() === mine) code.fold({ showCode(flow, it, mine) }, { failed(it.message ?: noCode) })
                else if (!mine.cancelled) code.onFailure { onFailed("Couldn't sign in to ${flow.hostName}", "${it.message ?: noCode}, so nothing was kept.") }
            }
        }
    }

    private fun showCode(flow: SignIn, code: DeviceCode, asking: Any) {
        val at = server ?: return
        val mine = Wait(at, flow, account ?: remembered).also { latest = it }
        waiting.compareAndSet(asking, mine)
        CopyPasteManager.getInstance().setContents(StringSelection(code.userCode))
        val wait = line("The code is copied. It works for ${minutes(code)} minutes.")
        val open = primary("Open ${code.verificationUri.removePrefix("https://")}") {
            BrowserUtil.browse(code.verificationUri)
            wait.icon = AnimatedIcon.Default(); wait.text = "Waiting for you to approve in the browser…"
        }
        val codeLine = JBLabel(code.userCode).apply { font = JBFont.create(Font(Font.MONOSPACED, Font.BOLD, 20)) }
        val copy = JButton("Copy").apply { isOpaque = false; addActionListener { CopyPasteManager.getInstance().setContents(StringSelection(code.userCode)) } }
        val cancel = cancelButton()
        show(card(bold("Enter this code on $hostName"), vgap(6), row(codeLine, copy), vgap(8), row(open, cancel), vgap(6), wait),
            below = "Review Lens asks for the ${if (flow.hostName == "GitLab") "api" else "repo"} scope: to list ${unit.short}s and post your review${if (unit.viewedOnHost) " and sync Viewed" else ""}. The token is kept in your IDE's password store.")
        ApplicationManager.getApplication().executeOnPooledThread {
            val app = ApplicationManager.getApplication()
            // ponytail: a closed window's card and project stay held until this ends (a code lives 15 min at most); a weak
            // reference if that ever matters
            val end = runCatching { flow.await(code, { later { if (waiting.get() === mine) saving() } }) { mine.cancelled || closing || app.isDisposed } }
            landed { land(mine, end, code) }
        }
    }

    /**
     * [wait]'s end, whatever the card shows now: the card's own when it still shows it; else a balloon (signed in, or its
     * ask for the token failed; a code that ran out or was cancelled says nothing); with the window closed, the other windows hear it.
     */
    private fun land(wait: Wait, end: Result<SignInEnd>, code: DeviceCode) {
        val got = end.getOrNull() as? SignInEnd.SignedIn
        // no card or balloon, but the other windows' reviews hear the change, off EDT
        if (gone()) { got?.let { ApplicationManager.getApplication().executeOnPooledThread { heard(wait.server, it.login) } }; return }
        if (waiting.get() === wait) { waiting.set(null); return end.fold({ ended(it, code) }, { failed(it.message ?: "$hostName refused the sign-in") }) }
        // never a card over the newer one on screen
        if (got != null) onSignedIn(wait.server, got.login, title(wait.flow.hostName, got.login, wait.asked))
        else end.exceptionOrNull()?.let { onFailed("Couldn't sign in to ${wait.flow.hostName}", "${it.message ?: "${wait.flow.hostName} refused the sign-in"}, so nothing was kept.") }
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
        val at = server ?: return
        // the browser approved as another account: kept, but the card asks (prototype: the mismatch card), nothing moves
        mismatched(account ?: remembered, end.login)?.let { onStoredAs(at, end.login); return mismatch(it, end.login) }
        val title = title(hostName, end.login, null) // before the card forgets its server, which names the host
        offer(null, null, unit)
        onSignedIn(at, end.login, title)
    }

    private fun title(host: String, login: String, asked: String?) = "Signed in to $host as $login" + (asked?.takeIf { !it.equals(login, ignoreCase = true) }?.let { ", not $it" } ?: "")

    /** "You signed in as <got>, not <wanted>": sign in again as [wanted], or use [got] on purpose (the switch). */
    private fun mismatch(wanted: String, got: String) = show(card(bold("You signed in as $got, not $wanted"),
        fine("The browser was signed in to $got. You review ${repository ?: "this repository"} as $wanted. Sign in again as $wanted, or use $got on purpose."),
        vgap(5), buttons(primary("Sign in again as $wanted") { begin() }, JButton("Use $got here").apply { isOpaque = false; addActionListener { onUse(got) } })))

    /** The host approved, and the keychain is still asked to keep it (spec step 3): no Cancel, as nothing stops the write now. */
    private fun saving() = show(card(bold("Saving your sign-in"),
        fine("$hostName approved it. Your keychain hasn't answered yet: check for a keychain prompt. The sign-in is kept as soon as it does."),
        vgap(6), line("Waiting for your keychain…").apply { icon = AnimatedIcon.Default() }))

    private fun failed(reason: String) {
        waiting.set(null)
        show(card(bold("Couldn't sign in to $hostName"), fine("$reason, so nothing was kept. Approving again takes a new code."), vgap(8), row(primary("Try again") { begin() }, cancelButton())))
    }

    /** A code's life in whole minutes, rounded up: GitHub's 899 s is "15 minutes". */
    private fun minutes(code: DeviceCode) = (code.expiresInS + 59) / 60

    /** Ends this card's sign-in, shown or not (Cancel, or a new one); its thread notices within a quarter second. */
    fun stop() { latest?.cancelled = true; latest = null; waiting.set(null) }

    private fun cancelButton() = JButton("Cancel").apply { isOpaque = false; addActionListener { stop(); if (direct) offer(null, null, unit) else showOffer() } }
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

    /** The IDE is closing, its last "can exit?" passed (an exit cancelled at its confirmation is not): every sign-in stops. */
    class Closing : AppLifecycleListener { override fun appWillBeClosed(isRestart: Boolean) { closing = true } }

    companion object {
        @Volatile internal var closing = false

        /** Buttons side by side, the next line taking what the panel is too narrow for (prototype: .btns): two naming accounts often don't fit. */
        internal fun buttons(vararg all: JButton?) = JPanel(WrapLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            // the gaps are each button's own: the layout's would indent the first from the card's text
            all.filterNotNull().forEach { b -> add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(3, 0, 3, 8); add(b) }) }
        }

        /** The account the card asked for when the browser approved [got] instead (case aside); null when it asked for none or got it. */
        internal fun mismatched(wanted: String?, got: String): String? = wanted?.takeUnless { it.equals(got, ignoreCase = true) }
    }

    private fun later(run: () -> Unit) = ApplicationManager.getApplication().invokeLater(run, ModalityState.any()) { gone() }

    /** Like [later], never dropped: a stored sign-in is heard even when the project closed meanwhile (spec step 3). */
    private fun landed(run: () -> Unit) = ApplicationManager.getApplication().invokeLater(run, ModalityState.any())
}
