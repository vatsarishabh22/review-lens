package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.BrowserUtil
import com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.ui.SignInRun.Companion.asks
import io.github.vatsarishabh22.reviewlens.ui.SignInRun.Companion.copyButton
import io.github.vatsarishabh22.reviewlens.ui.SignInRun.Companion.minutes
import io.github.vatsarishabh22.reviewlens.ui.SignInRun.Companion.toClipboard
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.SwingConstants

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
    /** Signs in to a company's server with a pasted token: the token, the server, the kind it runs, whether Cancel was pressed ([ReviewHosts.signInWith]). */
    private val paste: (token: String, server: String, kind: String, stopped: () -> Boolean) -> String? = ReviewHosts::signInWith,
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
    /** On a company's server, what it runs: its token is pasted here, instead of a code. */
    private var runs: ServerRuns? = null
    /** The form for that token, while it shows. */
    private var form: TokenCard? = null
    /** The first open's question this card asks ([ask]), the account selected, and why the one last picked can't be used. */
    private var question: FirstQuestion? = null
    private var chosen: String? = null
    /** The question last asked: one that comes back, a sign-in having taken it off the card, comes as it was. */
    private var asked1st: FirstQuestion? = null
    private var refused: String? = null
    private var unit = ReviewUnit.PR
    /** Whether the card shows the offer, not a code or how a sign-in ended: only the offer names the repository. */
    private var atOffer = false
    /** This card's latest sign-in, shown or not: a new one, or Cancel, ends it. EDT only. */
    private var run: SignInRun? = null
    /** Whether the card shows a sign-in: its ask for a code, or the code. */
    private val signingIn get() = run?.shown == true

    init { isOpaque = false; border = JBUI.Borders.empty(8, 10, 4, 10); isVisible = false }

    /**
     * Shows the offer for [server] (null hides the card); [account], the one it asks for, as the row would name it
     * ([InUse]), or [signedOut], whom you signed out as here; and [others], held beside that one, to switch to; [runs] on a company's server.
     */
    fun offer(server: String?, account: String?, unit: ReviewUnit, repository: String? = null, others: List<String> = emptyList(), signedOut: String? = null, runs: ServerRuns? = null) {
        // a reload with the same offer keeps what the card shows (the code, "The code ran out", "Couldn't sign in"); a new
        // repository name only redraws the offer itself, never a wait in flight
        if (server != null && server == this.server && account == this.account && others == this.others && signedOut == this.signedOut && runs == this.runs && isVisible) {
            if (repository != this.repository) { this.repository = repository; if (atOffer) showOffer() }
            return
        }
        question = null
        run?.hide(); form?.leave(); form = null // never ends it: its end is a balloon
        this.server = server; this.account = account; this.unit = unit; this.repository = repository; this.others = others; this.signedOut = signedOut; this.runs = runs
        isVisible = server != null
        if (server != null) showOffer()
    }

    /** Asks a repository's first open's [q] (spec/gitlab.md, step 7), null for none; the same accounts again change nothing shown, though git's became known: the selection, a refusal and a code stay. */
    fun ask(q: FirstQuestion?, unit: ReviewUnit, repository: String?, runs: ServerRuns? = null) {
        if (q == question) return
        if (q?.beforeList == true && q.copy(git = null) == question?.copy(git = null)) { question = q; return }
        offer(null, null, unit)
        question = q ?: return
        this.runs = runs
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
    fun choose(login: String) { chosen = login; refused = null; if (question != null && !signingIn) showOffer() }

    /** Whether an account picked couldn't be used: from then on, what can go on without one shows too. */
    var refusing = false; private set

    /** The account picked, [login], can't be used here: the question stays, with the host's [reason]. */
    fun refuse(login: String, reason: String) {
        // ponytail: told by the hosts' own words (GitHubApi's, GitLabWire's); a typed fact beside CliException.refused if they change
        val unseen = listOf("Could not resolve to a Repository", "did not return this project").any { it in reason }
        refused = if (unseen && question?.beforeList == true) "$login can't see ${repository ?: "this repository"}: $reason. Pick another account." else "$reason."
        refusing = true
        if (!signingIn) showOffer() // a code asked for meanwhile stays; its Cancel shows this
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
            buttons(*listOfNotNull(go, JButton("Connect a new account…").apply { isOpaque = false; addActionListener { if (runs?.token != null) showForm() else onConnect(q.server) } }.takeIf { flow != null || runs?.token != null }).toTypedArray())), below)
    }

    private val flow get() = server?.let(signIn)
    private val hostName get() = flow?.hostName ?: server ?: "the host"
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
        if (runs?.token != null) return showForm()
        val why = "Review Lens lists the ${unit.short}s waiting on you and posts your review as you${if (unit.viewedOnHost) ", and syncs Viewed" else ""}."
        show(card(bold("Sign in to $hostName to see ${unit.noun}s"), fine(why), vgap(8), row(primary("Sign in with $hostName") { begin() })))
    }

    private fun begin() {
        if (runs?.token != null) return showForm()
        val at = server ?: return
        val flow = flow ?: return
        atOffer = false
        stop()
        val asked = asked
        show(card(line("Asking $hostName for a code…").apply { icon = AnimatedIcon.Default() }))
        run = SignInRun(flow, gone, object : SignInRun.Screen {
            override fun code(code: DeviceCode) = showCode(flow, code)
            override fun signedIn(login: String, shown: Boolean) = if (shown) signedIn(login) else onSignedIn(at, login, title(flow.hostName, login, asked)) // never a card over the newer one on screen
            override fun ended(title: String, why: String, again: String) = show(card(bold(title), fine(why), vgap(5), buttons(primary(again) { begin() }, cancelButton())))
            override fun failed(title: String, text: String) = onFailed(title, text)
            override fun heard(login: String) = heard(at, login)
        }).also { it.begin() }
    }

    /** The token's form (spec/gitlab.md, Setting up a project, A company's server), for the account asked for when there is one. */
    private fun showForm() {
        val runs = runs ?: return; val token = runs.token ?: return
        atOffer = false
        val at = runs.server; val asked = asked
        show(TokenCard(token, if (asked == null) "Connect to $at to see ${unit.noun}s" else "Connect to $at as $asked", plain = asked == null && question == null, { pasted, stopped -> paste(pasted, at, runs.kind!!, stopped) }, gone, object : TokenCard.Events {
            override fun signedIn(login: String, shown: Boolean) = if (shown) signedIn(login) else onSignedIn(at, login, title(at, login, asked))
            override fun heard(login: String) = heard(at, login)
            override fun failed(why: String) = onFailed("Couldn't connect to $at", "$why.")
            override val back = { showOffer() }.takeIf { asked != null || question != null }
        }))
    }

    private fun showCode(flow: SignIn, code: DeviceCode) {
        code.toClipboard()
        val wait = fine("The code is copied. It works for ${code.minutes} minutes.")
        val spin = JBLabel(AnimatedIcon.Default()).apply { isVisible = false; verticalAlignment = SwingConstants.TOP }
        val open = primary("Open ${code.verificationUri.removePrefix("https://")}") {
            BrowserUtil.browse(code.verificationUri)
            spin.isVisible = true; wait.text = "Waiting for you to approve in the browser…"
        }
        val codeLine = JBLabel(code.userCode).apply { font = JBFont.create(Font(Font.MONOSPACED, Font.BOLD, 20)) }
        show(card(bold("Enter this code on $hostName"), vgap(3), buttons(codeLine, copyButton(code)), vgap(2), buttons(open, cancelButton()), vgap(3), JPanel(BorderLayout(JBUI.scale(4), 0)).apply { isOpaque = false; add(spin, BorderLayout.WEST); add(wait) }),
            below = asks(flow, unit))
    }

    private fun signedIn(got: String) {
        val at = server ?: return
        // the browser approved as another account: kept, but the card asks (prototype: the mismatch card), nothing moves
        mismatched(asked, got)?.let { onStoredAs(at, got); return mismatch(it, got) }
        val title = title(hostName, got, null) // before the card forgets its server, which names the host
        offer(null, null, unit)
        onSignedIn(at, got, title)
    }

    private fun title(host: String, login: String, asked: String?) = "Signed in to $host as $login" + (mismatched(asked, login)?.let { ", not $it" }.orEmpty())

    /** "You signed in as <got>, not <wanted>": sign in again as [wanted], or use [got] on purpose (the switch). */
    private fun mismatch(wanted: String, got: String) = show(card(bold("You signed in as $got, not $wanted"),
        fine("${if (runs == null) "The browser was signed in to $got" else "That token is $got's"}. ${if (question != null) "git uses $wanted for this repository" else "You review ${repository ?: "this repository"} as $wanted"}. Sign in again as $wanted, or use $got on purpose."),
        vgap(5), buttons(primary("Sign in again as $wanted") { begin() }, JButton("Use $got here").apply { isOpaque = false; addActionListener { onUse(got) } })))

    /** Ends this card's sign-in, shown or not (Cancel, or a new one). */
    fun stop() { run?.cancel(); run = null }

    private fun cancelButton() = JButton("Cancel").apply { isOpaque = false; addActionListener { stop(); showOffer() } }
    private fun bold(text: String) = wrappingText(text, JBFont.label().asBold())
    private fun line(text: String) = JBLabel(text).apply { font = JBFont.small(); foreground = ReviewColors.muted }
    // a step of the setup page asks for any account: plain, as nothing is wrong yet
    private fun card(vararg parts: JComponent) = framed(*parts, plain = asked == null && question == null)

    private fun show(card: JComponent, below: String? = null) {
        form?.leave(); form = card as? TokenCard
        removeAll()
        add(stack(card, *(below?.let { arrayOf(vgap(6), fine(it)) } ?: emptyArray())))
        revalidate(); repaint()
    }

    companion object {
        /** Buttons, or the code and its Copy, side by side, the next line taking what the panel is too narrow for (prototype: .btns): two naming accounts often don't fit. */
        internal fun primary(text: String, act: () -> Unit) = JButton(text).apply { putClientProperty(DarculaButtonUI.DEFAULT_STYLE_KEY, true); isOpaque = false; addActionListener { act() } }

        /** A card's frame, in the review's colours unless [plain]. */
        internal fun framed(vararg parts: JComponent, plain: Boolean) = stack(*parts).apply {
            isOpaque = true; background = if (plain) ReviewColors.surface else ReviewColors.review
            border = JBUI.Borders.compound(RoundedLineBorder(if (plain) ReviewColors.line else ReviewColors.reviewLine, JBUI.scale(8)), JBUI.Borders.empty(10, 12))
        }

        internal fun buttons(vararg all: JComponent) = JPanel(WrapLayout(FlowLayout.LEFT, 0, 0)).apply {
            isOpaque = false
            // the gaps are each button's own: the layout's would indent the first from the card's text
            all.forEach { b -> add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.empty(3, 0, 3, 8); add(b) }) }
        }

        /** The account the card asked for when the browser approved [got] instead (case aside); null when it asked for none or got it. */
        internal fun mismatched(wanted: String?, got: String): String? = wanted?.takeUnless { it.equals(got, ignoreCase = true) }
    }
}
