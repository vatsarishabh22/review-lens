package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.ServerRuns
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * "What does git.acme.com run?" (spec/gitlab.md, Setting up a project, A company's server): a button for each of [runs]' choices,
 * [onAnswer] with its name, null for something else; it says why when the server didn't, never when [again], your own click on "Not GitLab?".
 */
internal class ServerCard(runs: ServerRuns, again: Boolean, onAnswer: (String?) -> Unit) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        val why = if (again) "" else (runs.why ?: "Review Lens couldn't tell") + ". "
        val choices = runs.choices.map<_, JComponent> { c -> SignInCard.primary(c.words) { onAnswer(c.name) } } + JButton("Something else").apply { isOpaque = false; addActionListener { onAnswer(null) } }
        add(SignInCard.framed(wrappingText("What does ${runs.server} run?", JBFont.label().asBold()), fine("${why}Your team's review page shows it."), vgap(5), SignInCard.buttons(*choices.toTypedArray()), plain = true))
    }
}

/** A server no kind here is (the prototype's "isn't supported yet"), above the branches; [onBack] asks again what it runs. */
internal class UnsupportedCard(runs: ServerRuns, onBack: () -> Unit) : JPanel(BorderLayout()) {
    init {
        isOpaque = false; border = JBUI.Borders.empty(8, 10, 4, 10)
        add(SignInCard.framed(wrappingText("This website isn't supported yet", JBFont.label().asBold()),
            fine("Review Lens works with ${runs.choices.joinToString(" and ") { it.name }} today. ${runs.server}'s branches are below."),
            vgap(5), SignInCard.buttons(JButton("Back").apply { isOpaque = false; addActionListener { onBack() } }), plain = true))
    }
}

/** A card's small print. */
internal fun fine(text: String) = wrappingText(text, JBFont.small()).apply { foreground = ReviewColors.muted }
