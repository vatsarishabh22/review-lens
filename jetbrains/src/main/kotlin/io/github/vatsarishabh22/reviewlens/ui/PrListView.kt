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
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Graphics
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.event.DocumentEvent

/**
 * "Waiting on you" over "Other open", filtered by the search box; picking a row opens its detail. Real components, not
 * a JList's painted stamps: a stack is a [StackCard] that scrolls on its own.
 */
class PrListView(
    private val onPick: (ListedTarget) -> Unit, onRefresh: () -> Unit,
    /** The sign-in card, when Review Lens can sign in to origin's server itself; in the setup page before a first account. */
    private val signInCard: SignInCard,
    /** The project's name, in the setup page's title. */
    private val project: String,
    /** The setup page's answer: the website to review on. */
    onWebsite: (Website) -> Unit = {},
    onServer: (String, String?) -> Unit = { _, _ -> },
    /** What connects a project with no remote, in the setup page. */
    connects: Connects,
    /** Opens a window of the IDE's, the step before the first upload the card names, null where the project has no git. */
    private val onStep: (IdeWindow, FirstUpload?) -> Unit = { _, _ -> },
    /** The setup page took the branches' place, by a click in it. */
    onSettingUp: () -> Unit = {},
) : JPanel(BorderLayout()) {

    /** What the last listing's host calls a review: the list's words follow it. */
    private var unit = ReviewUnit.PR
    private val refresh: ActionButton
    private val search = SearchTextField(false).apply { textEditor.emptyText.text = "Search pull requests" }
    private val rows = ScrollStack(JBUI.Borders.emptyBottom(8))
    private val empty = mutedLabel("Loading pull requests…", small = false).apply { border = JBUI.Borders.empty(16, 12) }
    /** What stands in the empty list's place before a first upload, and right after it. */
    private var instead: JComponent? = null
    /** Whether the project is in no git repository, as the last load found. */
    var noGit = false; private set
    /** Where the first upload was asked for: once a branch is there, the list says so until a review opens. */
    private var uploading: Place? = null
    private var all: List<ListedTarget> = emptyList()
    private var stacks: List<List<ListedTarget>> = emptyList()
    private var progress: Map<String, ReviewProgress> = emptyMap()
    private var stackKeys: Map<Int, String> = emptyMap()
    private var counts: Map<String, Int> = emptyMap()
    /** Each stack card's scroll, by its bottom PR, kept while the same listing is drawn again (search, counts arriving). */
    private var scrolled: Map<Int, Int> = emptyMap()
    /** Branches stand in when the host could not list PRs (no account for it, offline, not a GitHub repo): say so, whole, as it ends with what to do. */
    private val fallbackNote = wrappingText("", JBFont.small()).apply {
        foreground = ReviewColors.muted; border = JBUI.Borders.empty(0, 12, 4, 12); isVisible = false
    }
    /** Said once above the sign-in card ([note]). */
    private val notice = wrappingText("", JBFont.small()).apply {
        foreground = ReviewColors.muted; border = JBUI.Borders.empty(8, 12, 0, 12); isVisible = false
    }

    private val page: SetupPage
    /** Whether the setup page shows, not the list. */
    val settingUp get() = page.settingUp
    /** "Review a branch instead": the branches show under the setup page. */
    private var branches = false
    private val bar = JPanel(BorderLayout(JBUI.scale(4), 0))
    /** What stands above the rows: fixed over a list, scrolling with the taller setup page. */
    private val head: JComponent

    init {
        // IntelliJ's own toolbar button (hover highlight, tooltip): a bare icon was easy to miss
        val action = object : DumbAwareAction("Refresh", "List the pull requests again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = onRefresh()
            override fun update(e: AnActionEvent) { e.presentation.description = "List the ${unit.noun}s again" }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }
        refresh = ActionButton(action, action.templatePresentation.clone(), ActionPlaces.TOOLWINDOW_CONTENT, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE)
            .apply { cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) }
        page = SetupPage(project, signInCard, refresh, onWebsite, onServer, onAgain = { lay(); onSettingUp() }, connects) { branches = !branches; lay() }
        bar.border = JBUI.Borders.empty(6, 10, 6, 6)
        bar.add(search)
        head = stack(notice, page, bar, fallbackNote)
        add(head, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(rows, true).apply { horizontalScrollBarPolicy = JScrollPane.HORIZONTAL_SCROLLBAR_NEVER })
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = rebuild()
        })
        lay()
    }

    /** The list's words follow [unit]: the search box, Refresh's tooltip, the empty line. */
    private fun named(unit: ReviewUnit) {
        this.unit = unit; search.textEditor.emptyText.text = "Search ${unit.noun}s"; refresh.update()
    }

    /** The list is on its way; [answered], the page's question which website is behind you. */
    fun loading(unit: ReviewUnit, answered: Boolean = false) {
        named(unit)
        all = emptyList(); stacks = emptyList(); fallbackNote.isVisible = false; note(null); instead = null; noGit = false
        empty.text = "Loading ${unit.noun}s…"; if (answered) page.answered() else page.leaveIfDone(); lay()
    }

    /** The list couldn't be read, the project being in no git repository at all when [noGit]. */
    fun failed(unit: ReviewUnit, noGit: Boolean = false) {
        named(unit)
        instead = if (noGit) UploadCards.noGit { onStep(it, null) } else null
        this.noGit = noGit
        all = emptyList(); stacks = emptyList(); fallbackNote.isVisible = false
        note(null); signInCard.offer(null, null, unit) // an old offer never sits above a list that failed outright
        empty.text = "Couldn't list ${unit.noun}s"; page.leave(); lay()
    }

    /** [progress] per target key, for PRs this reviewer started before (the "Resume" pill). */
    fun show(listing: Listing, progress: Map<String, ReviewProgress>) {
        named(listing.unit)
        all = listing.targets; stacks = listing.stacks; stackKeys = listing.stackKeys; counts = emptyMap(); this.progress = progress
        scrolled = emptyMap() // a new listing opens each stack at its next PR
        // the card's other accounts: each held beside the one it names
        val login = listing.inUse?.login
        val others = if (login == null) emptyList() else listing.held.map { it.login }.filterNot { it.equals(login, ignoreCase = true) }
        signInCard.offer(listing.signIn, login.takeIf { listing.signedOut == null }, listing.unit, listing.repository, others, listing.signedOut, listing.runs)
        page.show(listing)
        // the card says why branches stand in; a reason it doesn't carry (an old gh) still shows, on the setup page itself
        fallbackNote.isVisible = !page.settingUp && listing.branchesOnly && listing.question?.beforeList != true && listing.runs?.other != true && (listing.signIn == null || listing.why != null)
        fallbackNote.text = "${listing.why ?: "Couldn't get ${unit.noun}s from ${listing.hostName}"} · showing branches"
        if (listing.upload != null) uploading = listing.place else if (!listing.branchesOnly && all.isNotEmpty()) uploading = null
        val host = listing.place?.host ?: listing.hostName
        instead = listing.upload?.let { up -> UploadCards.next(project, host, up) { onStep(it, up) } } ?: if (listing.uploaded && uploading != null && uploading == listing.place) UploadCards.done(host, unit) else null
        empty.text = if (listing.branchesOnly) "No branches to review" else "No open ${unit.noun}s"
        lay()
    }

    /** [said] above the card ([Listing.notice]), or nothing (null), as each load starts. */
    fun note(said: String?) { notice.text = said?.let { "$it." }.orEmpty(); notice.isVisible = said != null }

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

    /** Puts [head] where the setup page or the list wants it, and the rows under it. */
    private fun lay() {
        bar.isVisible = !page.settingUp || branches; search.isVisible = instead == null // nothing to search beside a card
        if (page.settingUp != (head.parent === rows)) { if (page.settingUp) rows.add(head, 0) else add(head, BorderLayout.NORTH) }
        if (!page.settingUp && refresh.parent !== bar) bar.add(refresh, BorderLayout.EAST) // the page had it by its title
        revalidate(); repaint() // the rows' own ends at their scroll pane
        rebuild()
    }

    private fun rebuild() {
        scrolled = scrolled + rows.components.filterIsInstance<StackCard>().mapNotNull { c -> c.scrolled?.let { c.bottom to it } }
        rows.components.filter { it !== head }.forEach(rows::remove)
        if (page.settingUp && !branches) { rows.revalidate(); rows.repaint(); return }
        val above = rows.componentCount
        listSections(all, stacks, search.text).forEach { section ->
            rows.add(row(sectionLabel(section.title)).apply { border = JBUI.Borders.empty(10, 12, 4, 12) })
            section.stacks.forEach { stack ->
                rows.add(StackCard(stack.map { StackRow(it, progress[it.target.key], ownFiles(it)) }, scrolled[stack.first().pr!!.number], onPick))
            }
            section.rows.forEach { rows.add(PrRow(it, progress[it.target.key], ownFiles(it), onPick)) }
        }
        if (rows.componentCount == above) rows.add(instead ?: empty)
        rows.revalidate(); rows.repaint()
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

