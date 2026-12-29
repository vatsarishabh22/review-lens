package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ui.AnimatedIcon
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.UnsupportedWebsites
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JRadioButton
import javax.swing.event.DocumentEvent

/** What the cards connecting a project ask of the panel (spec/gitlab.md, Setting up a project, No remote). */
interface Connects {
    /** Your pick of a server to connect to; null to choose again. */
    fun to(server: String?)
    /** A repository's address, pasted; [refused] hears why it is none. */
    fun paste(address: String, refused: (String) -> Unit)
    /** Connects the project to [repository]; [ended] hears whether it holds other code, or false when it failed, said in a balloon. Not called once connected. */
    fun connect(repository: RemoteRepository, ended: (otherCode: Boolean) -> Unit)
    /** Goes on as [login], another account held there. */
    fun use(login: String)
    /** Signs in as somebody else on [server]; null where Review Lens has no sign-in of its own. */
    fun another(server: String): (() -> Unit)?
}

/** A card whose content follows your clicks in it. */
internal abstract class TurningCard : JPanel(BorderLayout()) {
    init { isOpaque = false }

    protected fun turn(content: JComponent) { removeAll(); add(content); revalidate(); repaint() }

    protected fun card(vararg parts: JComponent) = SignInCard.framed(*parts, plain = true)
    protected fun title(text: String) = wrappingText(text, JBFont.label().asBold())
    protected fun back(act: () -> Unit) = JButton("Back").apply { isOpaque = false; addActionListener { act() } }
    protected fun link(text: String, act: () -> Unit) = ActionLink(text) { act() }.apply { font = JBFont.small() }

    /** A repository's address to paste, [given] in it already, with why it can't be used ([why]). */
    protected fun address(connects: Connects, given: String = "", why: String? = null, back: () -> Unit): JComponent {
        val field = JBTextField(given).apply { emptyText.text = "https://"; accessibleContext.accessibleName = "The repository's address"; maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height) }
        val refused = wrappingText(why?.let { "$it." }.orEmpty(), JBFont.small()).apply { foreground = ReviewColors.del; isVisible = why != null }
        fun say(reason: String) { refused.text = "$reason."; refused.isVisible = true; revalidate(); repaint() }
        fun go() = if (field.text.isBlank()) say("Paste an address first") else connects.paste(field.text, ::say)
        field.addActionListener { go() }
        return card(title("Paste the repository's address"), fine("Copy it from your browser."), vgap(3), field, vgap(3), refused,
            SignInCard.buttons(SignInCard.primary("Continue") { go() }, back(back)))
    }
}

/** "This project isn't connected to a website yet": the websites [at] offers, a company's own server by its address, and the ones no kind here is. */
internal class WhereCard(private val at: Unlinked, private val connects: Connects) : TurningCard() {
    init { websites() }

    private fun websites() = turn(card(title("This project isn't connected to a website yet"), fine("Where do you keep it?"),
        *sites(at.offered.map { w -> Triple(w.name, w.badge) { connects.to(w.server) } } + Triple("My company's own server", null, ::company) + Triple("Another website", null, ::others))))

    private fun company() = turn(address(connects, back = ::websites))

    private fun others() = turn(card(title("Which website?"),
        *sites(UnsupportedWebsites.names.map { n -> Triple(n, null) { unsupported(n) } } + Triple("Another one", null) { unsupported(null) }), vgap(8), SignInCard.buttons(back(::websites))))

    private fun unsupported(name: String?) = turn(UnsupportedCard(ServerRuns("", at.offered.map { KindName(it.name, it.name) }, other = true, website = name), alone = true, onBack = ::others))

    private fun sites(all: List<Triple<String, HostBadge?, () -> Unit>>) = all.flatMap { (name, badge, go) -> listOf(vgap(8), site(name, HostBadgeIcon(badge), go)) }.toTypedArray()

    private fun site(name: String, badge: Icon, go: () -> Unit) = JButton(name, badge).apply {
        isOpaque = false; horizontalAlignment = JButton.LEFT; margin = JBUI.insets(0, 10); iconTextGap = JBUI.scale(8); maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height); addActionListener { go() }
    }
}

/**
 * "Your repositories on <host>": the ones [at] found, the project's namesake first and selected, or the one a pasted address names; and
 * what stands in the way: [why] none was found, or the one picked holding other code.
 */
internal class RepositoryCard(private val at: Unlinked, private val why: String?, private val unit: ReviewUnit, private val connects: Connects) : TurningCard() {
    private val to = at.to!!
    private val all = at.found?.all.orEmpty().sortedByDescending { namesake(it) }
    private var chosen = all.firstOrNull { namesake(it) || to.path != null }

    init { if (at.found == null) pasted(why) else repositories() }

    private fun namesake(r: RemoteRepository) = r.name.equals(at.folder, ignoreCase = true)

    /** The whole list again, from the one address a list was read for. */
    private fun mine() = if (to.path == null && at.found != null) repositories() else connects.to(to.server)

    private fun pasted(why: String? = null) = turn(address(connects, given = to.ssh ?: to.path?.let { "https://${to.server}/$it" }.orEmpty(), why = why, back = ::mine))

    private fun repositories() {
        val wait = JBLabel("Connecting…", AnimatedIcon.Default(), JBLabel.LEFT).apply { font = JBFont.small(); foreground = ReviewColors.muted; isVisible = false }
        lateinit var picks: List<JRadioButton>
        val way = if (to.path == null) link("Paste an address") { pasted() } else link("Choose one of my repositories", ::mine)
        var sought = ""
        val go = SignInCard.primary("Connect") { }
        // never one the search hides: what is connected is what you see selected
        fun allow() { go.isEnabled = !wait.isVisible && chosen?.path?.contains(sought, ignoreCase = true) == true }
        fun busy(on: Boolean) { wait.isVisible = on; allow(); (picks + way).forEach { it.isEnabled = !on }; revalidate(); repaint() }
        val group = ButtonGroup()
        val rows = all.map { r -> r to pick(r, group) { chosen = r; allow() } }
        allow()
        picks = rows.map { it.second.first }
        go.addActionListener { chosen?.let { r -> busy(true); connects.connect(r) { otherCode -> busy(false); if (otherCode) otherCode(r) } } }
        val body = when {
            all.isEmpty() -> listOf(vgap(4), fine("There are none yet."))
            all.size <= MANY -> rows.flatMap { listOf(vgap(8), it.second.second) }
            else -> listOf(vgap(8), many(rows.map { (r, row) -> r.path to row.second }) { sought = it; allow() })
        }
        turn(card(title(if (to.path == null) "Your repositories on ${at.host}" else "Is this the one?"), *body.toTypedArray(), vgap(8),
            *(if (all.isEmpty()) emptyArray() else arrayOf(SignInCard.buttons(go), wait, vgap(3), fine("This only connects the project. Nothing is uploaded."))),
            vgap(6), way))
    }

    /** One repository's row and the button in it, which a click anywhere on it presses. */
    private fun pick(r: RemoteRepository, group: ButtonGroup, onPick: () -> Unit): Pair<JRadioButton, JComponent> {
        val button = JRadioButton().apply { isSelected = r == chosen; isOpaque = false; group.add(this); accessibleContext.accessibleName = r.path; addActionListener { onPick() } }
        val onRow = object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) = button.doClick() }
        val words = stack(wrappingText(r.path, JBFont.label().asBold()), *listOfNotNull(fine("Same name as this project").takeIf { namesake(r) }).toTypedArray())
        val box = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            isOpaque = false; border = JBUI.Borders.compound(RoundedLineBorder(ReviewColors.line, JBUI.scale(8)), JBUI.Borders.empty(6, 8)); cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            add(button, BorderLayout.WEST); add(JPanel(GridBagLayout()).apply { isOpaque = false; add(words, GridBagConstraints().apply { fill = GridBagConstraints.HORIZONTAL; weightx = 1.0 }) })
        }
        (listOf(box) + words.components).forEach { it.addMouseListener(onRow) }
        return button to box
    }

    /** More [rows] than a card holds: a search over them ([onSearch]), scrolling on their own, so "Connect" stays in sight. */
    private fun many(rows: List<Pair<String, JComponent>>, onSearch: (String) -> Unit): JComponent {
        val list = ScrollStack(JBUI.Borders.empty())
        rows.forEach { (_, row) -> list.add(JPanel(BorderLayout()).apply { isOpaque = false; border = JBUI.Borders.emptyBottom(6); add(row) }) }
        val search = SearchTextField(false).apply { textEditor.emptyText.text = "Search ${rows.size} repositories" }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                val sought = search.text.trim(); onSearch(sought)
                rows.forEachIndexed { i, (path, _) -> list.getComponent(i).isVisible = path.contains(sought, ignoreCase = true) }; list.revalidate(); list.repaint()
            }
        })
        val scroll = ScrollPaneFactory.createScrollPane(list, true).apply { preferredSize = Dimension(0, JBUI.scale(SHOWN)); maximumSize = Dimension(Int.MAX_VALUE, JBUI.scale(SHOWN)) }
        return stack(search, vgap(6), scroll)
    }

    private fun otherCode(r: RemoteRepository) = turn(card(title("${r.path} holds other code"),
        fine("It shares no history with this project, so its ${unit.noun}s don't belong here. Nothing was changed."), vgap(5), SignInCard.buttons(SignInCard.primary("Choose another", ::mine))))

    private companion object {
        /** Rows a card shows whole, and how tall the list is with more. */
        const val MANY = 6
        const val SHOWN = 260
    }
}
