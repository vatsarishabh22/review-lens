package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.BrowserUtil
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
    /** Looks for the repository you are [making] on the host's page: [ended] hears it, null for none, or [failed] that it couldn't look, said in a balloon. */
    fun lookFor(making: Making, failed: () -> Unit, ended: (Created?) -> Unit)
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

    /** A repository's address to paste, [given] in it already, with why it can't be used ([why]) and a [note] under it. */
    protected fun address(connects: Connects, given: String = "", why: String? = null, note: String? = null, back: () -> Unit): JComponent {
        val field = JBTextField(given).apply { emptyText.text = "https://"; accessibleContext.accessibleName = "The repository's address"; maximumSize = Dimension(Int.MAX_VALUE, preferredSize.height) }
        val refused = wrappingText(why?.let { "$it." }.orEmpty(), JBFont.small()).apply { foreground = ReviewColors.del; isVisible = why != null }
        fun say(reason: String) { refused.text = "$reason."; refused.isVisible = true; revalidate(); repaint() }
        fun go() = if (field.text.isBlank()) say("Paste an address first") else connects.paste(field.text, ::say)
        field.addActionListener { go() }
        return card(title("Paste the repository's address"), fine("Copy it from your browser."), vgap(3), field, vgap(3), refused, *listOfNotNull(note?.let(::fine)).toTypedArray(),
            SignInCard.buttons(SignInCard.primary("Continue") { go() }, back(back)))
    }
}

/** "This project isn't connected to a website yet": the websites [at] offers, a company's own server by its address, and the ones no kind here is. */
internal class WhereCard(private val at: Unlinked, private val connects: Connects) : TurningCard() {
    init { websites() }

    private fun websites() = turn(card(title("This project isn't connected to a website yet"), fine("Where do you keep it, or where do you want to?"),
        *sites(at.offered.map { w -> Triple(w.name, w.badge) { connects.to(w.server) } } + Triple("My company's own server", null, ::company) + Triple("Another website", null, ::others))))

    private fun company() = turn(address(connects, note = "Not there yet? Create it on your company's website first, with no README.", back = ::websites))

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
 * what stands in the way: [why] none was found, or the one picked holding other code. With no namesake there, making a new one on the
 * host's own page comes first ([browse]).
 */
internal class RepositoryCard(private val at: Unlinked, private val why: String?, private val unit: ReviewUnit, private val connects: Connects,
                              /** With the host's page opened for a new repository, what was there before, whatever was listed since; [onMaking] keeps it, null once you turned away. */
                              making: Making? = null, private val onMaking: (Making?) -> Unit = {}, private val browse: (String) -> Unit = { BrowserUtil.browse(it) }) : TurningCard() {
    private val to = at.to!!
    private val all = at.found?.all.orEmpty().sortedByDescending { it.isNamed(at.name) }
    /** The host's page for a new repository; none beside a pasted address, which names one that is there. */
    private val page = at.new?.takeIf { to.path == null }
    private val named = all.any { it.isNamed(at.name) }
    private var made = making ?: Making(all.map { it.path }.toSet())

    init { if (at.found == null) pasted(why) else if (page != null && making != null) await(page) else if (page != null && !named) create(page) else repositories() }

    /** The whole list again, from the one address a list was read for. */
    private fun mine() = if (to.path == null && at.found != null) repositories() else connects.to(to.server)

    private fun pasted(why: String? = null) = turn(address(connects, given = to.ssh ?: to.path?.let { "https://${to.server}/$it" }.orEmpty(), why = why, back = ::mine))

    private fun pasteLink() = link("Paste an address") { pasted() }
    private fun mineLink() = link("Choose one of my repositories", ::mine)
    private fun newLink() = page?.let { link("Create a new one") { create(it) } }

    private fun repositories() { onMaking(null); choose(if (to.path == null) "Your repositories on ${at.host}" else "Is this the one?", all, all.firstOrNull { it.isNamed(at.name) || to.path != null },
        if (to.path == null) listOfNotNull(newLink(), pasteLink()) else listOf(mineLink())) { r -> "Same name as this project".takeIf { r.isNamed(at.name) } } }

    /** "Create on <host>": what its page asks, and the one box to leave off. */
    private fun create(page: NewPage) { onMaking(null); turn(card(title(if (named) "Create a new repository on ${at.host}" else "None of your ${if (all.size >= RepositoryFinder.MOST) "last ${all.size} " else ""}repositories on ${at.host} is called ${at.name}"),
        fine("${at.host} opens its own page in your browser, where you choose the name, who can see it and the rest.${if (page.name != null) " The name and Private are already filled in." else ""}"), vgap(3),
        wrappingText("Leave the README box off. You already have the files, and a README made there blocks your first upload.", JBFont.small()), vgap(5),
        SignInCard.buttons(*listOfNotNull(SignInCard.primary("Create on ${at.host}") { open(page) }, back(::mine).takeIf { named }).toTypedArray()),
        *(if (named) emptyArray() else arrayOf(vgap(3), SignInCard.buttons(mineLink(), pasteLink()))))) }

    private fun open(page: NewPage) { browse(page.url); onMaking(made); await(page) }

    private fun await(page: NewPage) = look(page, "Create the repository in your browser", "When ${at.host} shows your new repository, come back here.", "I created it", link("Open the page again") { browse(page.url) })

    /** [title] and [why], with [again], which looks for the new repository. */
    private fun look(page: NewPage, title: String, why: String, again: String, vararg links: JComponent) {
        val wait = waiting("Looking…")
        lateinit var buttons: List<JButton>
        fun busy(on: Boolean) { wait.isVisible = on; (buttons + links).forEach { it.isEnabled = !on }; revalidate(); repaint() }
        val go = SignInCard.primary(again) { busy(true); connects.lookFor(made, failed = { busy(false) }) { found(page, it) } }
        buttons = listOf(go, back { create(page) })
        turn(card(title(title), fine(why), vgap(5), SignInCard.buttons(*buttons.toTypedArray()), wait, vgap(3), SignInCard.buttons(*links)))
    }

    private fun found(page: NewPage, created: Created?) {
        if (created == null) return look(page, "No new repository found", "A new repository can take a minute to show here: look again, or paste its address. You are signed in here as ${at.found!!.viewer}. Check that your browser uses the same account on ${at.host}.", "Look again", mineLink(), pasteLink())
        val r = created.repository
        if (created.empty) return choose("Is this the one you created?", listOf(r), r, listOf(mineLink())) { "New and empty" }
        look(page, "${r.path} already has files in it", "It was probably created with a README. ${at.host} would refuse your upload, so this project isn't connected to it. Create another one with the README box off, or empty this one on ${at.host} and look again.",
            "Look again", link("Create another one") { made = made.copy(refused = made.refused + r.path); open(page) }, mineLink())
    }

    private fun waiting(text: String) = JBLabel(text, AnimatedIcon.Default(), JBLabel.LEFT).apply { font = JBFont.small(); foreground = ReviewColors.muted; isVisible = false }

    /** One of [among] to connect to, [first] selected, each with its [note]; [ways] lead elsewhere. */
    private fun choose(title: String, among: List<RemoteRepository>, first: RemoteRepository?, ways: List<JComponent>, note: (RemoteRepository) -> String?) {
        val wait = waiting("Connecting…")
        var chosen = first
        lateinit var picks: List<JRadioButton>
        var sought = ""
        val go = SignInCard.primary("Connect") { }
        // never one the search hides: what is connected is what you see selected
        fun allow() { go.isEnabled = !wait.isVisible && chosen?.path?.contains(sought, ignoreCase = true) == true }
        fun busy(on: Boolean) { wait.isVisible = on; allow(); (picks + ways).forEach { it.isEnabled = !on }; revalidate(); repaint() }
        val group = ButtonGroup()
        val rows = among.map { r -> r to pick(r, r == first, note(r), group) { chosen = r; allow() } }
        allow()
        picks = rows.map { it.second.first }
        go.addActionListener { chosen?.let { r -> busy(true); connects.connect(r) { otherCode -> busy(false); if (otherCode) otherCode(r) } } }
        val body = when {
            among.isEmpty() -> listOf(vgap(4), fine("There are none yet."))
            among.size <= MANY -> rows.flatMap { listOf(vgap(8), it.second.second) }
            else -> listOf(vgap(8), many(rows.map { (r, row) -> r.path to row.second }) { sought = it; allow() })
        }
        turn(card(title(title), *body.toTypedArray(), vgap(8),
            *(if (among.isEmpty()) emptyArray() else arrayOf(SignInCard.buttons(go), wait, vgap(3), fine("This only connects the project. Nothing is uploaded."))),
            vgap(3), SignInCard.buttons(*ways.toTypedArray())))
    }

    /** One repository's row and the button in it, which a click anywhere on it presses. */
    private fun pick(r: RemoteRepository, selected: Boolean, note: String?, group: ButtonGroup, onPick: () -> Unit): Pair<JRadioButton, JComponent> {
        val button = JRadioButton().apply { isSelected = selected; isOpaque = false; group.add(this); accessibleContext.accessibleName = r.path; addActionListener { onPick() } }
        val onRow = object : MouseAdapter() { override fun mouseClicked(e: MouseEvent) = button.doClick() }
        val words = stack(wrappingText(r.path, JBFont.label().asBold()), *listOfNotNull(note?.let(::fine)).toTypedArray())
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
        fine("It shares no history with this project, so its ${unit.noun}s don't belong here. Nothing was changed."), vgap(5), SignInCard.buttons(SignInCard.primary("Choose another", ::mine)), *listOfNotNull(newLink()?.let { SignInCard.buttons(it) }).toTypedArray()))

    private companion object {
        /** Rows a card shows whole, and how tall the list is with more. */
        const val MANY = 6
        const val SHOWN = 260
    }
}
