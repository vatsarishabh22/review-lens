package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ui.AnimatedIcon
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.awt.BorderLayout
import java.awt.Dimension
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * "Set up reviews for <project>" (spec/gitlab.md, Setting up a project): the steps to a first review, the question which website, what a company's server runs,
 * or the sign-in [card] in the one to do now, and [refresh], as a tool may have signed in meanwhile. Once they are behind you, the card alone, as it asks for an account again.
 */
class SetupPage(private val project: String, private val card: SignInCard, private val refresh: JComponent, private val onWebsite: (Website) -> Unit,
                /** What a company's server runs, a kind's name or null for none here. */
                private val onServer: (String, String?) -> Unit,
                /** A question is asked again, by a click: the page may have taken the branches' place. */
                private val onAgain: () -> Unit,
                /** What connects a project with no remote. */
                private val connects: Connects, private val onBranches: () -> Unit) : JPanel(BorderLayout()) {
    /** [place] null while which of the [websites] is still to be said, or said again; [reask]: what its server [runs] is to be said again. */
    private data class Shown(val place: Place?, val unit: ReviewUnit, val why: String?, val websites: Websites?, val runs: ServerRuns?, val unlinked: Unlinked? = null, /** Whether a sign-in is offered. */ val signs: Boolean = false,
                             /** With no remote: whether an account there is in use, and the others held. */ val known: Boolean = false, val others: List<String> = emptyList(), /** Which account is asked, above the page. */ val asksWho: Boolean = false,
                             val reask: Boolean = false, /** Whether your answer is being looked up. */ val waits: Boolean = false) {
        /** Whether what the server runs is the question now. */
        val asksKind get() = (place != null || unlinked != null) && runs != null && (runs.asks || reask)
        /** A server no kind here is: its card stands over the branches, no step. */
        val unsupported get() = place != null && runs?.other == true && !reask
        /** With no remote, the step to do now: the website, the account there, or the repository. */
        val connecting get() = if (unlinked?.to == null || asksKind || runs?.other == true) 1 else if (signs || !known) 2 else 3
    }
    private var shown: Shown? = null
    /** The repositories there were when the host's page for a new one was opened, and where and as whom: the list may be read again meanwhile. */
    private var making: Set<String>? = null
    private var madeFor: Pair<Destination?, String?>? = null
    /** The card's own margin above a list; a step has its own. */
    private val margin = card.border

    /** Whether the steps show, in the list's place. */
    val settingUp get() = shown?.unsupported == false

    init { isOpaque = false; add(card) }

    /** Shows [listing]'s steps, or the card alone. */
    fun show(listing: Listing) {
        val now = Shown(listing.place, listing.unit, listing.why, listing.websites, listing.runs, listing.unlinked, listing.signIn != null, listing.finder != null,
            listing.held.map { it.login }.filterNot { it.equals(listing.unlinked?.found?.viewer, ignoreCase = true) }.takeIf { listing.unlinked?.found != null }.orEmpty(), listing.question != null).takeIf { listing.settingUp || it.unsupported }
        // the question "Change", "Not GitLab?" or "Back" opened stays while the list is read again
        if (now == null || shown != now.copy(place = null) && shown != now.copy(reask = true)) show(now)
    }

    /** Takes the steps away once the card in them is done: a step with nothing in it asks nothing. A question stays, with what you selected, until it is answered. */
    fun leaveIfDone() {
        // with no remote the page goes on, once its card is done
        shown?.takeIf { it.unlinked != null }?.let { if (it.connecting == 3 || it.connecting == 2 && !card.isVisible) awaitNext(); return }
        if (!card.isVisible && shown?.let { it.place != null && !it.asksKind } == true) leave()
    }

    /** Your answer is behind you: the page goes too, but for a project with no remote, whose next step it shows. */
    fun answered() { if (shown?.unlinked != null) awaitNext() else leave() }

    private fun awaitNext() { shown?.let { show(it.copy(waits = true)) } }

    fun leave() = show(null)

    private fun show(now: Shown?) {
        if (now == shown) return // the card stays where it is, with the button in focus
        shown = now; card.border = margin.takeIf { now == null }
        removeAll(); add(if (now == null) card else if (now.unsupported) UnsupportedCard(now.runs!!, onBack = { reask(now) }) else steps(now))
        revalidate(); repaint()
    }

    private fun steps(at: Shown) = stack(*listOfNotNull(
        JPanel(BorderLayout()).apply {
            isOpaque = false
            add(wrappingText("Set up reviews for $project", JBFont.label().biggerOn(3f).asBold())); add(refresh, BorderLayout.EAST)
        },
        styled("You do this once for this project." to false),
        *at.why?.takeUnless { at.unlinked != null && at.connecting == 3 }?.let { arrayOf(vgap(8), styled("$it." to false)) }.orEmpty(),
        vgap(16),
        *(if (at.unlinked != null) connecting(at, at.unlinked) else if (at.asksKind) askedKind(at) else if (at.place != null) told(at, at.place) else asked(at.websites!!)),
        // a project with no remote has no branches but yours
        *(if (at.unlinked != null) emptyArray() else arrayOf(vgap(16), row(mutedLabel("No account?"), ActionLink("Review a branch instead") { onBranches() }.apply { font = JBFont.small() }, gap = 4))),
    ).toTypedArray()).apply { border = JBUI.Borders.empty(14, 16) }

    /** "Not GitLab?", or "Back" from a server none is: asked again, above the branches no more. */
    private fun reask(at: Shown) { show(at.copy(reask = true)); onAgain() }

    /** Which website is known: the account is next. */
    private fun told(at: Shown, place: Place) = arrayOf(
        Step(StepMark.DONE, "Where is the code?", row(*listOfNotNull<JComponent>(JBLabel(HostBadgeIcon(place.badge)),
            // as in the line that stands here later: a long name ends in "…", the host after it stays
            JBLabel(place.repository).apply { font = JBFont.small().asBold(); minimumSize = Dimension(0, 0); toolTipText = text }, mutedLabel("on ${place.host}"),
            change(at)).toTypedArray(), gap = 4),
            // on its own line: beside a long name and server it would be cut
            *listOfNotNull(notThat(at)).toTypedArray()),
        Step(StepMark.of(2, now = true), "Who are you on ${at.runs?.server ?: place.host}?", card),
        Step(StepMark.of(3, now = false), "Start reviewing", styled("${at.unit.heading}s waiting for you show here." to false), last = true, later = true))

    /** A project with no remote: the website, you there, which repository, and then the list. */
    private fun connecting(at: Shown, u: Unlinked): Array<Step> {
        val now = at.connecting
        fun body(card: () -> JComponent) = if (at.waits) JBLabel("One moment…", AnimatedIcon.Default(), JBLabel.LEFT).apply { font = JBFont.small(); foreground = ReviewColors.muted } else card()
        val again = u.to?.let { link("Change") { connects.to(null) } }
        val where = if (now > 1) Step(StepMark.DONE, "Where is the code?", row(JBLabel(HostBadgeIcon(u.badge)), mutedLabel("On ${u.host}"), again!!, gap = 4),
                *listOfNotNull(notThat(at)).toTypedArray())
            else Step(StepMark.of(1, now = true), "Where is the code?", body {
                if (at.asksKind) stack(ServerCard(at.runs!!, at.reask) { onServer(at.runs.server, it) }, vgap(6), again!!)
                else if (at.runs?.other == true) UnsupportedCard(at.runs, alone = true, onBack = { if (at.runs.website == null) reask(at) else connects.to(null) })
                else WhereCard(u, connects)
            })
        val who = when {
            now < 2 -> Step(StepMark.of(2, now = false), "Who are you there?", later = true)
            now == 2 -> Step(StepMark.of(2, now = true), "Who are you on ${at.runs?.server ?: u.host}?", body { if (at.signs) card else fine(if (at.asksWho) "Choose your account above." else "No account could be read there. Refresh to ask again.") })
            else -> Step(StepMark.DONE, "Who are you there?", *listOfNotNull<JComponent>(u.found?.let { styled(it.viewer to true) }, *at.others.map { o -> link("Use $o") { connects.use(o) } }.toTypedArray(), connects.another(u.to!!.server)?.let { link("Use another account", it) }).toTypedArray())
        }
        val which = if (now < 3) Step(StepMark.of(3, now = false), "Which repository is it?", later = true)
            else Step(StepMark.of(3, now = true), "Which repository is it?", body { RepositoryCard(u, at.why, at.unit, connects, making.takeIf { madeFor == u.to to u.found?.viewer }, onMaking = { making = it; madeFor = u.to to u.found?.viewer }) })
        return arrayOf(where, who, which, Step(StepMark.of(4, now = false), "Start reviewing", styled("${if (now > 1) "${at.unit.heading}s" else "Reviews"} waiting for you show here." to false), last = true, later = true))
    }

    private fun notThat(at: Shown) = at.runs?.kind?.let { link("Not $it?") { reask(at) } }

    private fun link(text: String, act: () -> Unit) = ActionLink(text) { act() }.apply { font = JBFont.small() }

    private fun change(at: Shown) = at.websites?.let { link("Change") { show(at.copy(place = null)) } }

    private fun askedKind(at: Shown) = at.runs!!.let { runs -> first(ServerCard(runs, at.reask) { onServer(runs.server, it) }, *listOfNotNull(change(at)).toTypedArray()) }

    private fun asked(websites: Websites) = first(WebsiteCard(websites, onWebsite))

    /** The first step is the one to do now: [body]. */
    private fun first(vararg body: JComponent) = arrayOf(
        Step(StepMark.of(1, now = true), "Where is the code?", *body),
        Step(StepMark.of(2, now = false), "Who are you there?", later = true),
        Step(StepMark.of(3, now = false), "Start reviewing", styled("Reviews waiting for you show here." to false), last = true, later = true))
}
