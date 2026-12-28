package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton

/** "Which one do you review on?" (spec/gitlab.md, Setting up a project): one row for each of [websites], the one used now selected, and [onPick] at the click. */
internal class WebsiteCard(websites: Websites, onPick: (Website) -> Unit) : JPanel(BorderLayout()) {
    private var chosen = websites.used

    init {
        isOpaque = false
        val go = SignInCard.primary(says(chosen)) { onPick(chosen) }
        val group = ButtonGroup()
        val rows = websites.all.flatMap<_, JComponent> { w ->
            val pick = JRadioButton().apply {
                isSelected = w == chosen; isOpaque = false; group.add(this); accessibleContext.accessibleName = "${w.place.host}, ${w.address}"
                addActionListener { chosen = w; go.text = says(w) }
            }
            val onRow = object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) = pick.doClick() }
            // a long address wraps, every letter of it shown: it is how the two are told apart
            val words = stack(JBLabel(w.place.host).apply { font = JBFont.label().asBold() }, wrappingText(w.address, JBFont.small()).apply { foreground = ReviewColors.muted })
            val box = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                isOpaque = false; border = JBUI.Borders.compound(RoundedLineBorder(ReviewColors.line, JBUI.scale(8)), JBUI.Borders.empty(6, 8))
                add(row(pick, JBLabel(HostBadgeIcon(w.place.badge)), gap = 4), BorderLayout.WEST); add(words)
            }
            (listOf(box) + words.components).forEach { it.addMouseListener(onRow) }
            listOf(vgap(8), box)
        }
        val count = if (websites.all.size == 2) "two" else "${websites.all.size}"
        add(SignInCard.framed(wrappingText("This project is on $count websites. Which one do you review on?", JBFont.label().asBold()), *rows.toTypedArray(), vgap(8),
            SignInCard.buttons(go), vgap(3), wrappingText("You can change it later.", JBFont.small()).apply { foreground = ReviewColors.muted }, plain = true))
    }

    private fun says(w: Website) = "Review on ${w.place.host}"
}
