package io.github.vatsarishabh22.reviewlens.ui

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
 * "Set up reviews for <project>" (spec/gitlab.md, Setting up a project): the steps to a first review, the question which website
 * or the sign-in [card] in the one to do now, and [refresh], as a tool may have signed in meanwhile. Once they are behind you, the card alone, as it asks for an account again.
 */
class SetupPage(private val project: String, private val card: SignInCard, private val refresh: JComponent, private val onWebsite: (Website) -> Unit, private val onBranches: () -> Unit) : JPanel(BorderLayout()) {
    /** [place] null while which of the [websites] is still to be said, or said again. */
    private data class Shown(val place: Place?, val unit: ReviewUnit, val why: String?, val websites: Websites?)
    private var shown: Shown? = null
    /** The card's own margin above a list; a step has its own. */
    private val margin = card.border

    /** Whether the steps show, in the list's place. */
    val settingUp get() = shown != null

    init { isOpaque = false; add(card) }

    /** Shows [listing]'s steps, or the card alone. */
    fun show(listing: Listing) {
        val now = Shown(listing.place, listing.unit, listing.why, listing.websites).takeIf { listing.settingUp }
        // the question "Change" opened stays while the list is read again
        if (now?.websites == null || shown != now.copy(place = null)) show(now)
    }

    /** Takes the steps away once the card in them is done: a step with nothing in it asks nothing. The question which website stays, with what you selected, until it is answered. */
    fun leaveIfDone() { if (!card.isVisible && shown?.place != null) leave() }

    fun leave() = show(null)

    private fun show(now: Shown?) {
        if (now == shown) return // the card stays where it is, with the button in focus
        shown = now; card.border = margin.takeIf { now == null }
        removeAll(); add(if (now == null) card else steps(now))
        revalidate(); repaint()
    }

    private fun steps(at: Shown) = stack(*listOfNotNull(
        JPanel(BorderLayout()).apply {
            isOpaque = false
            add(wrappingText("Set up reviews for $project", JBFont.label().biggerOn(3f).asBold())); add(refresh, BorderLayout.EAST)
        },
        styled("You do this once for this project." to false),
        at.why?.let { vgap(8) }, at.why?.let { styled("$it." to false) },
        vgap(16),
        *(if (at.place != null) told(at, at.place) else asked(at.websites!!)),
        vgap(16),
        row(mutedLabel("No account?"), ActionLink("Review a branch instead") { onBranches() }.apply { font = JBFont.small() }, gap = 4),
    ).toTypedArray()).apply { border = JBUI.Borders.empty(14, 16) }

    /** Which website is known: the account is next. */
    private fun told(at: Shown, place: Place) = arrayOf(
        Step(StepMark.DONE, "Where is the code?", row(*listOfNotNull<JComponent>(JBLabel(HostBadgeIcon(place.badge)),
            // as in the line that stands here later: a long name ends in "…", the host after it stays
            JBLabel(place.repository).apply { font = JBFont.small().asBold(); minimumSize = Dimension(0, 0); toolTipText = text }, mutedLabel("on ${place.host}"),
            at.websites?.let { ActionLink("Change") { show(at.copy(place = null)) }.apply { font = JBFont.small() } }).toTypedArray(), gap = 4)),
        Step(StepMark.of(2, now = true), "Who are you on ${place.host}?", card),
        Step(StepMark.of(3, now = false), "Start reviewing", styled("${at.unit.heading}s waiting for you show here." to false), last = true, later = true))

    private fun asked(websites: Websites) = arrayOf(
        Step(StepMark.of(1, now = true), "Where is the code?", WebsiteCard(websites, onWebsite)),
        Step(StepMark.of(2, now = false), "Who are you there?", later = true),
        Step(StepMark.of(3, now = false), "Start reviewing", styled("Reviews waiting for you show here." to false), last = true, later = true))
}
