package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListSeparator
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.text.StringUtil.escapeXmlEntities as escapeXml
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import javax.swing.JButton

/**
 * "Repository: acme/shop on GitLab", the panel's first line (spec/gitlab.md, Setting up a project): plain text, and with
 * something to choose a menu, whatever the [LineChoice]s are, greyed [inReview].
 */
class RepositoryLine(private val inReview: () -> Boolean) : JButton() {
    private val badge = JBLabel()
    // the one part that gives way: a long name ends in "…", the host after it stays
    private val repository = JBLabel().apply { font = JBFont.small().asBold(); minimumSize = Dimension(0, 0) }
    private val host = mutedLabel()
    private var rows: List<LineChoice> = emptyList()

    // a button sizes itself by its own text; this one by the line it holds, as wide as the panel
    override fun getPreferredSize(): Dimension = layout.preferredLayoutSize(this)
    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    init {
        // a borderless button, as the account's row under it, so the keyboard reaches the switch too
        layout = BorderLayout(); add(row(badge, mutedLabel("Repository:"), repository, host, gap = 4))
        isContentAreaFilled = false; isBorderPainted = false; isVisible = false
        border = JBUI.Borders.empty(6, 12, 0, 12)
        addActionListener { popup() }
    }

    /** Names [place], null hiding the line, and offers [rows]: with none it is text, not a button. */
    fun show(place: Place?, rows: List<LineChoice>) {
        this.rows = rows
        isVisible = place != null
        if (place == null) return
        badge.icon = HostBadgeIcon(place.badge); repository.text = place.repository
        host.text = "on ${place.host}" + if (rows.isEmpty()) "" else " ▾"
        isEnabled = rows.isNotEmpty(); isFocusable = isEnabled
        cursor = if (isEnabled) Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) else Cursor.getDefaultCursor()
        toolTipText = "${place.repository} on ${place.host}"
        getAccessibleContext().accessibleName = "Repository: $toolTipText"
    }

    /** The rows as they can be picked now: none [inReview], which keeps its repository. */
    internal fun choices(): List<LineChoice> = if (inReview()) rows.map(LineChoice::greyed) else rows

    /** [choices], each part under its title, a tick on the one in use; a greyed row can't be picked, the popup staying open, as in the prototype. */
    private fun popup() {
        val choices = choices()
        val popup = JBPopupFactory.getInstance().createListPopup(object : BaseListPopupStep<LineChoice>(null, choices) {
            override fun isSelectable(value: LineChoice) = value.enabled
            override fun getSeparatorAbove(value: LineChoice) = ListSeparator(value.part).takeIf { value === choices.first { it.part == value.part } }
            override fun getTextFor(value: LineChoice) = value.html
            override fun onChosen(selectedValue: LineChoice, finalChoice: Boolean): PopupStep<*>? {
                selectedValue.pick() // even the ticked one: a pick is remembered, so a later upstream doesn't move it
                return FINAL_CHOICE
            }
        })
        if (inReview()) popup.setAdText("Exit this review first to change it.", javax.swing.SwingConstants.LEFT)
        popup.showUnderneathOf(this)
    }
}

/** One row of the line's menu, under its [part]'s title; one not [enabled] is shown greyed. What it stands for is only [pick]'s to know. */
class LineChoice(val part: String, val name: String, val note: String, val ticked: Boolean, val enabled: Boolean = true, val pick: () -> Unit) {
    fun greyed() = LineChoice(part, name, note, ticked, enabled = false, pick)

    /** The row as drawn, on one line: the platform's list popup sizes each row for one (two were clipped, seen in the sandbox). */
    val html get() = "<html>${if (ticked) "✓" else "&nbsp;&nbsp;"}&nbsp;<b>${escapeXml(name)}</b>&nbsp;&nbsp;<small>${escapeXml(note)}</small></html>"
}

/**
 * A row of a fork's switch: [repo] null when the fork's parent can't be read; [default] for the host's tool's own, which
 * [forgets] your pick; a row not [enabled] is shown greyed.
 */
data class SwitchRow(val name: String, val note: String, val repo: String?, val default: ToolDefault? = null, val enabled: Boolean = repo != null) {
    val forgets get() = default != null
}

/**
 * What the switch offers (spec/README.md, Forks): the fork's parent and the fork, or while the lookup gets no answer your
 * pick greyed ([listed]); the host's tool's choice of a third repository beside either. None for a repository that isn't a fork.
 */
fun switchRows(switch: Switch, listed: String?): List<SwitchRow> {
    val third = listOfNotNull(switch.toolDefault?.let { SwitchRow(it.repo, "${it.name} (${it.setBy})", it.repo, default = it) })
    val f = switch.fork
    return when {
        f != null -> listOf(SwitchRow(f.parent ?: "Its parent", f.parent?.let { "The repository this fork was made from" } ?: "The fork's parent can't be read", f.parent),
            SwitchRow(f.origin, "This fork", f.origin)) + third
        switch.unconfirmed && listed != null -> listOf(SwitchRow(listed, "Fork not looked up yet", listed, enabled = false)) + third
        else -> emptyList()
    }
}
