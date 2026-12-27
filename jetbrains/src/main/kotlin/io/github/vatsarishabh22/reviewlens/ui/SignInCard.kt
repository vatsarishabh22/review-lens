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
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.atomic.AtomicReference
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.SwingConstants
import javax.swing.Timer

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
    /** "Use <other> here": the switch to another account (spec/gitlab.md, Signing in, step 7). */
    private val onUse: (String) -> Unit,
    /** Signed in as another account than asked (the mismatch card): stored, so the other windows' reviews going as it hear it; this card stays. */
    private val onStoredAs: (server: String, login: String) -> Unit,
    /** The server's own sign-in, if Review Lens has one there. */
    private val signIn: (String) -> SignIn? = ReviewHosts::signIn,
    /** A sign-in stored after the project closed: the other windows' reviews hear it, as the panel would have told them. */
    private val heard: (server: String, login: String) -> Unit = { s, l -> ReviewPanel.signInChanged(s, l, null) },
    /** "Sign in as <whom you signed out as>": the switch back, or the code given when no sign-in of it works. */
    private val onBack: (login: String, code: () -> Unit) -> Unit = { l, _ -> onUse(l) },
    /** A sign-in no card shows any more whose ask for the code or the token failed: the balloon's title and its words. */
    private val onFailed: (title: String, text: String) -> Unit,
    /** "Connect a new account…" under the first open's question, on a server. */
    private val onConnect: (String) -> Unit = {},
) : JPanel(BorderLayout()) {
    private var server: String? = null
    private var account: String? = null
    private var repository: String? = null
    private var others: List<String> = emptyList()
    private var signedOut: String? = null
    /** The first open's question this card asks ([ask]), the account selected, and why the one last picked can't be used. */
    private var question: FirstQuestion? = null
    private var chosen: String? = null
    /** The question last asked: one that comes back, a sign-in having taken it off the card, comes as it was. */
    private var asked1st: FirstQuestion? = null
    private var refused: String? = null
    private var unit = ReviewUnit.PR
    /** Whether the card shows the offer, not a code or how a sign-in ended: only the offer names the repository. */
    private var atOffer = false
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
     * Shows the offer for [server] (null hides the card); [account], the one it asks for, as the row would name it
     * ([InUse]), or [signedOut], whom you signed out as here; and [others], held beside that one, to switch to.
     */
    fun offer(server: String?, account: String?, unit: ReviewUnit, repository: String? = null, others: List<String> = emptyList(), signedOut: String? = null) {
        // a reload with the same offer keeps what the card shows (the code, "The code ran out", "Couldn't sign in"); a new
        // repository name only redraws the offer itself, never a wait in flight
        if (server != null && server == this.server && account == this.account && others == this.others && signedOut == this.signedOut && isVisible) {
            if (repository != this.repository) { this.repository = repository; if (atOffer) showOffer() }
            return
        }
        question = null
        waiting.set(null) // stops showing a sign-in, never ends it
        this.server = server; this.account = account; this.unit = unit; this.repository = repository; this.others = others; this.signedOut = signedOut
        isVisible = server != null
        if (server != null) showOffer()
    }

    /** Asks a repository's first open's [q] (spec/gitlab.md, step 7), null for none; the same accounts again change nothing shown, though git's became known: the selection, a refusal and a code stay. */
    fun ask(q: FirstQuestion?, unit: ReviewUnit, repository: String?) {
        if (q == question) return
        if (q?.beforeList == true && q.copy(git = null) == question?.copy(git = null)) { question = q; return }
        offer(null, null, unit)
        question = q ?: return
        if (q.copy(git = null) != asked1st?.copy(git = null)) {
            // an account connected meanwhile joins the list: the one selected stays selected, with why it was refused
            val stays = asked1st?.let { it.beforeList && it.server == q.server } == true && q.held.any { it.login == chosen }
            if (!stays) { chosen = q.selected.login; refused = null; refusing = false }
        }
        asked1st = q
        server = q.server; account = q.git?.login.takeUnless { q.beforeList }; this.repository = repository
        isVisible = true
        showOffer()
    }

    /** Selects [login] in the question, as a click on it would. */
    fun choose(login: String) { chosen = login; refused = null; if (question != null && waiting.get() == null) showOffer() }

    /** Whether an account picked couldn't be used: from then on, what can go on without one shows too. */
    var refusing = false; private set

    /** The account picked, [login], can't be used here: the question stays, with the host's [reason]. */
    fun refuse(login: String, reason: String) {
        // ponytail: told by the hosts' own words (GitHubApi's, GitLabWire's); a typed fact beside CliException.refused if they change
        val unseen = listOf("Could not resolve to a Repository", "did not return this project").any { it in reason }
        refused = if (unseen && question?.beforeList == true) "$login can't see ${repository ?: "this repository"}: $reason. Pick another account." else "$reason."
        refusing = true
        if (waiting.get() == null) showOffer() // a code asked for meanwhile stays; its Cancel shows this
    }

    private fun showQuestion(q: FirstQuestion, below: String?) {
        val why = listOfNotNull(refused?.let { wrappingText(it, JBFont.small()).apply { foreground = ReviewColors.del } })
        if (!q.beforeList) return show(card(bold("Review as ${q.selected.login}?"),
            fine("git uses ${q.git?.login} for this repository (${q.git?.by}), but you're signed in as ${q.selected.login}. What you post here goes out under the name you choose. Review Lens remembers it for this repository."),
            *why.toTypedArray(), vgap(5), buttons(primary("Sign in as ${q.git?.login}") { begin() }, JButton("Review as ${q.selected.login}").apply { isOpaque = false; addActionListener { onUse(q.selected.login) } })))
        val go = primary("Review as $chosen") { chosen?.let(onUse) }
        val group = ButtonGroup()
        val rows = q.held.flatMap<_, JComponent> { a ->
            val pick = JRadioButton().apply { isSelected = a.login == chosen; isOpaque = false; group.add(this); accessibleContext.accessibleName = a.login
                addActionListener { chosen = a.login; go.text = "Review as ${a.login}"; refused = null; why.forEach { it.isVisible = false } } }
            val name = JBLabel(a.login, AvatarIcon(a.login, a.login, 18), SwingConstants.LEFT).apply { addMouseListener(object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) = pick.doClick() }) }
            listOf(row(pick, name, gap = 4), fine("from ${a.from.joinToString(" and ")}" + if (a.login.equals(q.git?.login, ignoreCase = true)) " · git connects here as this account" else "").apply { border = JBUI.Borders.emptyLeft(28) })
        }
        show(card(bold("Which account reviews this repository?"), fine("You're signed in to more than one. Review Lens remembers your answer for this repository; change it any time in \"Reviewing as\"."),
            *why.toTypedArray(), vgap(4), *rows.toTypedArray(), vgap(5),
            buttons(*listOfNotNull(go, flow?.let { JButton("Connect a new account…").apply { isOpaque = false; addActionListener { onConnect(q.server) } } }).toTypedArray())), below)
    }

    private val flow get() = server?.let(signIn)
    private val hostName get() = flow?.hostName ?: "the host"
    /** The account this card asks for; null when any will do. */
    private val asked get() = account ?: signedOut

    private fun showOffer() {
        atOffer = true
        val below = "Without signing in, the panel lists this repository's branches to review."
        question?.let { return showQuestion(it, below.takeIf { _ -> it.beforeList && refusing }) }
        val use = others.map { o -> JButton("Use $o here").apply { isOpaque = false; addActionListener { onUse(o) } } }.toTypedArray()
        // you signed out here (prototype: "You're signed out here"): back at once through a sign-in that still works; else a
        // code, or where Review Lens can't sign in itself the switch's reason
        signedOut?.let { left -> return show(card(bold("You're signed out here"),
            fine("Review Lens uses no account in ${repository ?: "this repository"}. Sign in to see its ${unit.noun}s."),
            vgap(5), buttons(primary("Sign in as $left") { onBack(left) { if (atOffer && signedOut == left) begin() } }, *use)), below) }
        // one card for an account with no sign-in, wherever it shows (prototype: lostCard). A sign-in as another leaves it; only a switch moves on
        val login = asked
        if (login != null) return show(card(bold("$login is signed out"),
            fine("You review ${repository ?: "this repository"} as $login. Sign in again to see its ${unit.noun}s."),
            vgap(5), buttons(primary("Sign in again as $login") { begin() }, *use)), below)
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
        val mine = Wait(at, flow, asked).also { latest = it }
        waiting.compareAndSet(asking, mine)
        CopyPasteManager.getInstance().setContents(StringSelection(code.userCode))
        val wait = line("The code is copied. It works for ${minutes(code)} minutes.")
        val open = primary("Open ${code.verificationUri.removePrefix("https://")}") {
            BrowserUtil.browse(code.verificationUri)
            wait.icon = AnimatedIcon.Default(); wait.text = "Waiting for you to approve in the browser…"
        }
        val codeLine = JBLabel(code.userCode).apply { font = JBFont.create(Font(Font.MONOSPACED, Font.BOLD, 20)) }
        // as wide as its longest word, so the row never jumps
        val copy = JButton("Copy again").apply { isOpaque = false; preferredSize = preferredSize; text = "Copy" }
        val again = Timer(COPIED_MS) { copy.text = "Copy again" }.apply { isRepeats = false }
        copy.addActionListener { CopyPasteManager.getInstance().setContents(StringSelection(code.userCode)); copy.text = "Copied"; again.restart() }
        val cancel = cancelButton()
        show(card(bold("Enter this code on $hostName"), vgap(6), row(codeLine, copy), vgap(8), row(open, cancel), vgap(6), wait),
            below = "Review Lens asks for the ${if (flow.hostName == "GitLab") "api" else "repo"} scope: to list ${unit.short}s and post your review${if (unit.viewedOnHost) " and sync Viewed" else ""}. The token is kept in your IDE's password store.")
        ApplicationManager.getApplication().executeOnPooledThread {
            val app = ApplicationManager.getApplication()
            // ponytail: a closed window's card and project stay held until this ends (a code lives 15 min at most); a weak
            // reference if that ever matters
            val end = runCatching { flow.await(code) { mine.cancelled || closing || app.isDisposed } }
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
        mismatched(asked, end.login)?.let { onStoredAs(at, end.login); return mismatch(it, end.login) }
        val title = title(hostName, end.login, null) // before the card forgets its server, which names the host
        offer(null, null, unit)
        onSignedIn(at, end.login, title)
    }

    private fun title(host: String, login: String, asked: String?) = "Signed in to $host as $login" + (mismatched(asked, login)?.let { ", not $it" }.orEmpty())

    /** "You signed in as <got>, not <wanted>": sign in again as [wanted], or use [got] on purpose (the switch). */
    private fun mismatch(wanted: String, got: String) = show(card(bold("You signed in as $got, not $wanted"),
        fine("The browser was signed in to $got. ${if (question != null) "git uses $wanted for this repository" else "You review ${repository ?: "this repository"} as $wanted"}. Sign in again as $wanted, or use $got on purpose."),
        vgap(5), buttons(primary("Sign in again as $wanted") { begin() }, JButton("Use $got here").apply { isOpaque = false; addActionListener { onUse(got) } })))

    private fun failed(reason: String) {
        waiting.set(null)
        show(card(bold("Couldn't sign in to $hostName"), fine("$reason, so nothing was kept. Approving again takes a new code."), vgap(8), row(primary("Try again") { begin() }, cancelButton())))
    }

    /** A code's life in whole minutes, rounded up: GitHub's 899 s is "15 minutes". */
    private fun minutes(code: DeviceCode) = (code.expiresInS + 59) / 60

    /** Ends this card's sign-in, shown or not (Cancel, or a new one); its thread notices within a quarter second. */
    fun stop() { latest?.cancelled = true; latest = null; waiting.set(null) }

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

    /** The IDE is closing, its last "can exit?" passed (an exit cancelled at its confirmation is not): every sign-in stops. */
    class Closing : AppLifecycleListener { override fun appWillBeClosed(isRestart: Boolean) { closing = true } }

    companion object {
        @Volatile internal var closing = false

        /** How long Copy says "Copied". */
        internal const val COPIED_MS = 2_000

        /** Buttons side by side, the next line taking what the panel is too narrow for (prototype: .btns): two naming accounts often don't fit. */
        internal fun buttons(vararg all: JButton) = JPanel(WrapLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            // the gaps are each button's own: the layout's would indent the first from the card's text
            all.forEach { b -> add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(3, 0, 3, 8); add(b) }) }
        }

        /** The account the card asked for when the browser approved [got] instead (case aside); null when it asked for none or got it. */
        internal fun mismatched(wanted: String?, got: String): String? = wanted?.takeUnless { it.equals(got, ignoreCase = true) }
    }

    private fun later(run: () -> Unit) = ApplicationManager.getApplication().invokeLater(run, ModalityState.any()) { gone() }

    /** Like [later], never dropped: a stored sign-in is heard even when the project closed meanwhile (spec step 3). */
    private fun landed(run: () -> Unit) = ApplicationManager.getApplication().invokeLater(run, ModalityState.any())
}
