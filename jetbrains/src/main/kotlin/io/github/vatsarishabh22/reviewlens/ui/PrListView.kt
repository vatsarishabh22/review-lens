package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionToolbar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.impl.ActionButton
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.text.StringUtil.escapeXmlEntities as escapeXml
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.event.DocumentEvent

/**
 * "Waiting on you" over "Other open", filtered by the search box; picking a row opens its detail. Real components, not
 * a JList's painted stamps: a stack is a [StackCard] that scrolls on its own.
 */
class PrListView(
    private val onPick: (ListedTarget) -> Unit, onRefresh: () -> Unit, private val onListFrom: (SwitchRow) -> Unit,
    /** The sign-in card, when Review Lens can sign in to origin's server itself; [onSignOut] forgets the account on a server. */
    private val signInCard: SignInCard, private val onSignOut: (String, String) -> Unit,
    /** The open project reviewing now, if any: Sign out waits until its review ends. */
    private val reviewing: () -> String?,
) : JPanel(BorderLayout()) {

    /** What the last listing's host calls a review: the list's words follow it. */
    private var unit = ReviewUnit.PR
    private val refresh: ActionButton
    private val search = SearchTextField(false).apply { textEditor.emptyText.text = "Search pull requests" }
    private val rows = ScrollStack(JBUI.Borders.emptyBottom(8))
    private val empty = mutedLabel("Loading pull requests…", small = false).apply { border = JBUI.Borders.empty(16, 12) }
    private var all: List<ListedTarget> = emptyList()
    private var stacks: List<List<ListedTarget>> = emptyList()
    private var progress: Map<String, ReviewProgress> = emptyMap()
    private var stackKeys: Map<Int, String> = emptyMap()
    private var counts: Map<String, Int> = emptyMap()
    /** Each stack card's scroll, by its bottom PR, kept while the same listing is drawn again (search, counts arriving). */
    private var scrolled: Map<Int, Int> = emptyMap()
    /** Branches stand in when the host could not list PRs (no account for it, offline, not a GitHub repo): say so. */
    private val fallbackNote = mutedLabel("").apply {
        border = JBUI.Borders.empty(0, 12, 4, 12); isVisible = false
    }
    /** In a fork: which repository is listed, and its switch (spec/README.md, Forks). */
    private val repoWhat = mutedLabel()
    private val repoName = JBLabel().apply { font = JBFont.small().asBold() }
    // a borderless button holding the two lines, so the keyboard reaches the switch too
    private val repoLine = object : JButton() {
        // a button sizes itself by its own text; this one by the lines it holds, as wide as the panel
        override fun getPreferredSize(): Dimension = layout.preferredLayoutSize(this)
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }.apply {
        layout = BorderLayout(); add(stack(repoWhat, repoName))
        isContentAreaFilled = false; isBorderPainted = false; isVisible = false
        border = JBUI.Borders.empty(6, 12, 0, 12); cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
    private var switchRows: List<SwitchRow> = emptyList()
    /** "Reviewing as <account> ▾": whoever the list was read as; Sign out only for Review Lens's own (spec/gitlab.md, Signing in). */
    private val accountName = JBLabel().apply { font = JBFont.small().asBold() }
    // a borderless button, as the repository line, so the keyboard reaches Sign out too
    private val accountLine = object : JButton() {
        override fun getPreferredSize(): Dimension = layout.preferredLayoutSize(this)
        override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
    }.apply {
        layout = BorderLayout(); add(row(mutedLabel("Reviewing as"), accountName, mutedLabel("▾"), gap = 4))
        isContentAreaFilled = false; isBorderPainted = false; isVisible = false
        border = JBUI.Borders.empty(6, 12, 0, 12); cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
    private var signedIn: Reviewer? = null
    private var listed: String? = null

    init {
        // IntelliJ's own toolbar button (hover highlight, tooltip): a bare icon was easy to miss
        val action = object : DumbAwareAction("Refresh", "List the pull requests again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = onRefresh()
            override fun update(e: AnActionEvent) { e.presentation.description = "List the ${unit.noun}s again" }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }
        refresh = ActionButton(action, action.templatePresentation.clone(), ActionPlaces.TOOLWINDOW_CONTENT, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE)
            .apply { cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) }
        val bar = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            border = JBUI.Borders.empty(6, 10, 6, 6)
            add(search); add(refresh, BorderLayout.EAST)
        }
        repoLine.addActionListener { repoPopup() }
        accountLine.addActionListener { accountPopup() }
        add(stack(accountLine, repoLine, signInCard, bar, fallbackNote), BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(rows, true).apply { horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER })
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = rebuild()
        })
        showEmpty()
    }

    /** The list's words follow [unit]: the search box, Refresh's tooltip, the empty line. */
    private fun named(unit: ReviewUnit) {
        this.unit = unit; search.textEditor.emptyText.text = "Search ${unit.noun}s"; refresh.update()
    }

    fun loading(unit: ReviewUnit) {
        named(unit)
        all = emptyList(); stacks = emptyList(); fallbackNote.isVisible = false; repoLine.isVisible = false; accountLine.isVisible = false
        empty.text = "Loading ${unit.noun}s…"; showEmpty()
    }

    fun failed(unit: ReviewUnit) {
        named(unit)
        all = emptyList(); stacks = emptyList(); fallbackNote.isVisible = false; repoLine.isVisible = false; accountLine.isVisible = false
        signInCard.offer(null, null, unit) // an old offer never sits above a list that failed outright
        empty.text = "Couldn't list ${unit.noun}s"; showEmpty()
    }

    /** [progress] per target key, for PRs this reviewer started before (the "Resume" pill). */
    fun show(listing: Listing, progress: Map<String, ReviewProgress>) {
        named(listing.unit)
        all = listing.targets; stacks = listing.stacks; stackKeys = listing.stackKeys; counts = emptyMap(); this.progress = progress
        scrolled = emptyMap() // a new listing opens each stack at its next PR
        listed = listing.listed; switchRows = switchRows(listing.switch, listing.listed)
        val what = switchRows.takeIf { it.isNotEmpty() && listing.listed != null }?.let { repoLineText(listing.switch.fork, listing.listed, listing.branchesOnly, unit) }
        repoLine.isVisible = what != null
        what?.let { repoWhat.text = "$it ▾"; repoName.text = listing.listed; repoLine.toolTipText = listing.listed
            repoLine.accessibleContext.accessibleName = "${repoWhat.text} ${listing.listed}" }
        signInCard.offer(listing.signIn, listing.account, listing.unit)
        signedIn = listing.host?.let { host -> rowAccount(listing.account, listing.viewer, listing.cli)?.let { (login, tool) -> Reviewer(host.server, login, tool) } }
        accountLine.isVisible = signedIn != null
        accountName.text = signedIn?.login.orEmpty()
        accountLine.accessibleContext.accessibleName = "Reviewing as ${accountName.text}"
        // the card says why branches stand in; a reason it doesn't carry (an old gh) still shows
        fallbackNote.isVisible = listing.branchesOnly && (listing.signIn == null || listing.why != null)
        fallbackNote.text = "${listing.why ?: "Couldn't get ${unit.noun}s from ${listing.hostName}"} · showing branches"
        fallbackNote.toolTipText = fallbackNote.text // GitHub's reason can be longer than the panel is wide
        empty.text = if (listing.branchesOnly) "No branches to review" else "No open ${unit.noun}s"
        rebuild()
    }

    /** The reviews' progress again, once the host said what changed since them. */
    fun progress(progress: Map<String, ReviewProgress>) {
        this.progress = progress
        rebuild()
    }

    /** Stacked PRs' own sizes, as they arrive. */
    fun counts(counts: Map<String, Int>) {
        this.counts = counts
        rebuild()
    }

    /** A PR's own file count: the host's, except a stacked PR's, which is what it adds on top of its parent. */
    fun ownFiles(t: ListedTarget): Int? {
        val pr = t.pr ?: return null
        return stackKeys[pr.number]?.let { counts[it] } ?: pr.changedFiles.takeIf { !stacked(t) }
    }

    /** Whether the list counts [t]'s own files, not the host's: a PR still built on its parent's head. */
    fun stacked(t: ListedTarget) = t.pr?.number?.let { it in stackKeys } == true

    /** "Signed in to <server>": Sign out, greyed while an open project reviews (its review keeps its account). */
    private fun accountPopup() {
        val (server, login, cli) = signedIn ?: return
        val (item, enabled) = accountItem(login, cli, reviewing())
        JBPopupFactory.getInstance().createListPopup(object : BaseListPopupStep<String>("Signed in to $server", listOf(item)) {
            override fun isSelectable(value: String) = enabled
            override fun onChosen(selectedValue: String, finalChoice: Boolean): PopupStep<*>? {
                onSignOut(server, login)
                return FINAL_CHOICE
            }
        }).showUnderneathOf(accountLine)
    }

    /** Who the list was read as on [server]; [cli], the tool whose sign-in it is (null: Review Lens's own). */
    private data class Reviewer(val server: String, val login: String, val cli: String?)

    companion object {
        /**
         * Who the row names, and the tool whose sign-in it is (null: Review Lens's own): Review Lens's own [account] always, so
         * Sign out stays reachable when the list fails; else the [viewer] the list was read as, through [cli]; else no row.
         */
        fun rowAccount(account: String?, viewer: String?, cli: String?): Pair<String, String?>? =
            account?.let { it to null } ?: viewer?.let { it to cli }

        /**
         * The account menu's item and whether it can be picked: another tool's sign-in says how to sign out of it there,
         * never here; Review Lens's own is Sign out, greyed, saying where, while [reviewing] names an open project in review.
         */
        fun accountItem(login: String, cli: String?, reviewing: String?): Pair<String, Boolean> = when {
            cli != null -> "$login is $cli's sign-in: sign out with $cli auth logout" to false
            reviewing != null -> "Sign out of $login (exit the review in $reviewing first)" to false
            else -> "Sign out of $login" to true
        }
    }

    /** "Pull requests from": [switchRows], a tick on the listed one; a greyed row can't be picked, the popup staying open, as in the prototype. */
    private fun repoPopup() {
        JBPopupFactory.getInstance().createListPopup(object : BaseListPopupStep<SwitchRow>("${unit.heading}s from", switchRows) {
            override fun isSelectable(value: SwitchRow) = value.enabled
            override fun getTextFor(value: SwitchRow): String {
                val tick = if (value.repo.equals(listed, ignoreCase = true)) "✓" else "&nbsp;&nbsp;"
                // one line: the platform's list popup sizes each row for one (two were clipped, seen in the sandbox)
                return "<html>$tick&nbsp;<b>${escapeXml(value.name)}</b>&nbsp;&nbsp;<small>${value.note}</small></html>"
            }
            override fun onChosen(selectedValue: SwitchRow, finalChoice: Boolean): PopupStep<*>? {
                onListFrom(selectedValue) // even the listed one: a pick is remembered, so a later upstream doesn't move it
                return FINAL_CHOICE
            }
        }).showUnderneathOf(repoLine)
    }

    private fun showEmpty() {
        rows.removeAll(); rows.add(empty); rows.revalidate(); rows.repaint()
    }

    private fun rebuild() {
        scrolled = scrolled + rows.components.filterIsInstance<StackCard>().mapNotNull { c -> c.scrolled?.let { c.bottom to it } }
        rows.removeAll()
        listSections(all, stacks, search.text).forEach { section ->
            rows.add(row(sectionLabel(section.title)).apply { border = JBUI.Borders.empty(10, 12, 4, 12) })
            section.stacks.forEach { stack ->
                rows.add(StackCard(stack.map { StackRow(it, progress[it.target.key], ownFiles(it)) }, scrolled[stack.first().pr!!.number], onPick))
            }
            section.rows.forEach { rows.add(PrRow(it, progress[it.target.key], ownFiles(it), onPick)) }
        }
        if (rows.componentCount == 0) showEmpty() else { rows.revalidate(); rows.repaint() }
    }
}

/** One heading of the list and what sits under it: whole stacks first, then the PRs (or branches) in none. */
data class ListSection(val title: String, val stacks: List<List<ListedTarget>>, val rows: List<ListedTarget>)

/**
 * "Waiting on you" over "Other open" (or "Branches" without the host), filtered by [query]. A stack stays whole: shown
 * when any PR in it matches, in Waiting on you when any PR in it asks for you. Empty sections are left out.
 */
fun listSections(all: List<ListedTarget>, stacks: List<List<ListedTarget>>, query: String): List<ListSection> {
    val q = query.trim().lowercase()
    val matches = { t: ListedTarget -> q.isEmpty() || q in "${t.target.ref.orEmpty()} ${t.title} ${t.pr?.author?.name}".lowercase() }
    val shown = all.filter(matches)
    if (shown.none { it.pr != null }) return listOf(ListSection("Branches", emptyList(), shown)).filter { it.rows.isNotEmpty() }
    val stacked = stacks.flatten().toSet()
    val (waiting, other) = stacks.filter { it.any(matches) }.partition { stack -> stack.any { it.requested } }
    return listOf(
        ListSection("Waiting on you", waiting, shown.filter { it.requested && it !in stacked }),
        ListSection("Other open", other, shown.filter { !it.requested && it !in stacked }),
    ).filter { it.stacks.isNotEmpty() || it.rows.isNotEmpty() }
}

/** A PR (or branch) outside any stack: avatar, title, number, author, files, and where your review stands. */
private class PrRow(listed: ListedTarget, progress: ReviewProgress?, files: Int?, onPick: (ListedTarget) -> Unit) : PickRow(BorderLayout(JBUI.scale(10), 0)) {
    init {
        val pr = listed.pr
        val title = JBLabel(listed.title).apply { font = JBFont.label().asBold() }
        val meta = mutableListOf<JComponent>()
        if (pr != null) {
            meta += mutedLabel(listed.target.unit.ref(pr.number)); meta += mutedLabel(pr.author.name)
            files?.let { meta += mutedLabel(files(it)) }
        }
        if (progress != null) meta += if (progress.done) Pill(progress.label, ReviewColors.okSoft, ReviewColors.ok)
            else Pill(progress.label, ReviewColors.review, ReviewColors.reviewFg)
        // still asked, whatever was done: the host clears the request when it has your review
        if (listed.requested) meta += Pill("Review requested", ReviewColors.accentSoft, ReviewColors.accent)
        val text = JPanel(BorderLayout(0, JBUI.scale(2))).apply {
            isOpaque = false
            add(title, BorderLayout.NORTH)
            if (meta.isNotEmpty()) add(row(*meta.toTypedArray()))
        }
        val avatar = JBLabel(if (pr != null) AvatarIcon(pr.author.name, pr.author.login) else AllIcons.Vcs.Branch).apply {
            verticalAlignment = JBLabel.TOP
            border = JBUI.Borders.emptyTop(2)
        }
        border = JBUI.Borders.empty(8, 12)
        add(avatar, BorderLayout.WEST)
        add(text)
        pickOn({ onPick(listed) }, text, title)
    }

    override fun paintComponent(g: Graphics) {
        if (hover) { g.color = ReviewColors.chip; g.fillRect(0, 0, width, height) }
        super.paintComponent(g)
    }
}

/**
 * A row of the header's switch: [repo] null when the fork's parent can't be read; [forgets] for gh's default, which
 * forgets your pick; a row not [enabled] is shown greyed.
 */
data class SwitchRow(val name: String, val note: String, val repo: String?, val forgets: Boolean = false, val enabled: Boolean = repo != null)

/**
 * What the switch offers (spec/README.md, Forks): the fork's parent and the fork, or while the lookup gets no answer your
 * pick greyed ([listed]); gh's choice of a third repository beside either. None for a repository that isn't a fork.
 */
fun switchRows(switch: Switch, listed: String?): List<SwitchRow> {
    val gh = listOfNotNull(switch.ghDefault?.let { SwitchRow(it, "gh's default (gh repo set-default)", it, forgets = true) })
    val f = switch.fork
    return when {
        f != null -> listOf(SwitchRow(f.parent ?: "Its parent", f.parent?.let { "The repository this fork was made from" } ?: "The fork's parent can't be read", f.parent),
            SwitchRow(f.origin, "This fork (origin)", f.origin)) + gh
        switch.unconfirmed && listed != null -> listOf(SwitchRow(listed, "Fork not looked up yet", listed, enabled = false)) + gh
        else -> emptyList()
    }
}

/**
 * The header line in a fork, over the listed repository's full path: which of the two it is (spec/README.md, Forks).
 * When it is neither (gh's choice of a third, a parent that can't be read named by an `upstream`) or its PRs couldn't be
 * had ([branchesOnly], the note under it saying why), it names only where they come from, so the switch is always there.
 */
fun repoLineText(fork: Fork?, listed: String?, branchesOnly: Boolean = false, unit: ReviewUnit = ReviewUnit.PR): String = "${unit.heading}s " + when {
    fork == null || branchesOnly || listOfNotNull(fork.origin, fork.parent).none { it.equals(listed, ignoreCase = true) } -> "from"
    fork.parent != null && fork.parent.equals(listed, ignoreCase = true) -> "on the parent of this fork"
    fork.parent == null -> "on this fork · its parent can't be read"
    else -> "on this fork"
}
