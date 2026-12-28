package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTextPane
import javax.swing.SwingConstants
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

/** One step: its mark beside its title, and a line down to the next unless it is the [last]. */
internal class Step(mark: Icon, title: String, vararg body: JComponent, private val last: Boolean = false, later: Boolean = false) : JPanel(BorderLayout(JBUI.scale(10), 0)) {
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

    internal companion object { const val MARK = 22 }
}

/** A step's mark: done, or its number, filled for the one to do now. */
internal class StepMark(private val number: Int?, private val now: Boolean) : Icon {
    override fun getIconWidth() = JBUI.scale(Step.MARK)
    override fun getIconHeight() = JBUI.scale(Step.MARK)
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) = drawn(g, x, y) { g2 ->
        val s = iconWidth
        if (number == null) return@drawn tick(g2, s)
        g2.color = if (now) ReviewColors.accent else ReviewColors.chip
        g2.fillOval(0, 0, s, s)
        centred(g2, "$number", s, s * 0.5f, if (now) Color.WHITE else ReviewColors.muted)
    }

    companion object { val DONE = StepMark(null, false); fun of(number: Int, now: Boolean) = StepMark(number, now) }
}

/** Small muted text that wraps, plain but for its bold runs. */
internal fun styled(vararg runs: Pair<String, Boolean>, font: Font = JBFont.small(), color: Color = ReviewColors.muted, center: Boolean = false) = object : JTextPane() {
    // as wrappingText's: its caret never scrolls a page to it
    override fun scrollRectToVisible(rect: Rectangle) = Unit
}.apply {
    isEditable = false; isFocusable = false; isOpaque = false; border = null; this.font = font; alignmentX = Component.LEFT_ALIGNMENT
    for ((text, bold) in runs) styledDocument.insertString(styledDocument.length, text, SimpleAttributeSet().also {
        StyleConstants.setBold(it, bold); StyleConstants.setFontSize(it, font.size); StyleConstants.setFontFamily(it, font.family); StyleConstants.setForeground(it, if (bold) ReviewColors.text else color)
    })
    if (center) styledDocument.setParagraphAttributes(0, styledDocument.length, SimpleAttributeSet().also { StyleConstants.setAlignment(it, StyleConstants.ALIGN_CENTER) }, false)
}

internal fun drawn(g: Graphics, x: Int, y: Int, paint: (Graphics2D) -> Unit) {
    val g2 = g.create() as Graphics2D
    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
    g2.translate(x, y)
    try { paint(g2) } finally { g2.dispose() }
}

/** A white tick in a green disc [s] wide. */
internal fun tick(g2: Graphics2D, s: Int) {
    g2.color = ReviewColors.ok; g2.fillOval(0, 0, s, s)
    g2.color = Color.WHITE; g2.stroke = BasicStroke(s * 0.1f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    g2.drawPolyline(intArrayOf((s * .3).toInt(), (s * .44).toInt(), (s * .7).toInt()), intArrayOf((s * .52).toInt(), (s * .66).toInt(), (s * .37).toInt()), 3)
}

internal fun centred(g2: Graphics2D, text: String, s: Int, size: Float, color: Color) {
    g2.color = color; g2.font = JBFont.label().deriveFont(Font.BOLD, size)
    g2.drawString(text, (s - g2.fontMetrics.stringWidth(text)) / 2, (s - g2.fontMetrics.height) / 2 + g2.fontMetrics.ascent)
}
