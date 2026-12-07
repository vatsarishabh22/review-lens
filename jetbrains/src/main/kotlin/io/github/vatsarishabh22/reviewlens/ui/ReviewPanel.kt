package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.openapi.Disposable
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.awt.BorderLayout
import java.awt.CardLayout
import javax.swing.JPanel

const val TOOL_WINDOW_ID = "Review"

class ReviewToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ReviewPanel(project, toolWindow)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }
}

/**
 * The Review tool window: "Reviewing as" above the PR list and one PR's detail before a review, and above its changed
 * files during one.
 */
class ReviewPanel(private val project: Project, private val toolWindow: ToolWindow) : JPanel(BorderLayout()), Disposable {

    private val service = ReviewService.of(project)
    private val cards = JPanel(CardLayout())
    private val accountRow = AccountRow(::signOut, ::use, ::reviewing) { service.isActive }
    private val list = PrListView(::openDetail, ::loadList, ::listFrom, SignInCard({ project.isDisposed }, ::signedIn, ::signOut, ::use))
    private val detail = PrDetailView(project, { show(LIST) }, ::openPr)
    private val files = ChangedFilesView(project, this)
    private var git: GitClient? = null
    private var progress: Map<String, ReviewProgress> = emptyMap()
    private var listing: Listing? = null

    /** What origin's kind of host calls a review, as the last pick said. */
    private fun unit() = ReviewHosts.unitOf(git)

    /** The screen shown, so the header is named again once the list's host is known. */
    private var card = LIST
    private var wasActive: Boolean? = null
    /** Waiting on the listing in flight; once it is in, they wait on its host counts ([counted]), and a new load may start. */
    private val waiting = Waiters()
    private var counted = Waiters()

    init {
        cards.add(list, LIST); cards.add(detail, DETAIL); cards.add(files, FILES)
        add(accountRow, BorderLayout.NORTH); add(cards)
        service.onChanged(this, ::refresh)
        refresh()
    }

    private fun refresh() {
        val active = service.isActive
        if (active) {
            if (wasActive != true) showReviewer() // a review has no list read: who it goes as, from its pick
            files.refresh()
            show(FILES)
        } else if (wasActive != false) { // first paint, or the review just ended: back to a fresh list
            show(LIST)
            loadList()
        } else detail.busyChanged()
        wasActive = active
    }

    /** Lists PRs (or branches) and which of them this reviewer has started before. */
    fun loadList() = whenListed {}

    /** "Reviewing as" during a review: the account its calls go as ([ReviewHosts.inUse]). */
    private fun showReviewer() {
        val git = gitHere() ?: return
        val read = ++reviewerReads
        // the newest read only: an older one (made before a switch) landing late would name the old account; a failed read hides
        // the row, never a balloon, as it only names who reviews
        background(project, "Reading who reviews", { runCatching { ReviewHosts.inUse(git) }.getOrNull() }, current = { service.isActive && read == reviewerReads }, then = accountRow::show)
    }

    /** How many reads of who reviews were started (EDT only): [showReviewer] keeps the newest's answer. */
    private var reviewerReads = 0

    /** The switch to [login] (spec/gitlab.md, Signing in, step 7), then the list or the review's row as it. */
    private fun use(login: String) {
        val git = gitHere() ?: return
        // the row says "Switching to…" only once the switch holds the busy state: a refused one leaves it as the step under way left it
        val started = switchAccount(project, git, login, accountRow.login) { listing ->
            // only the switch ends "Switching to…", naming whom its own read was made as: answers landing meanwhile waited (AccountRow.show)
            accountRow.switched(listing?.inUse)
            when {
                listing == null -> Unit
                service.isActive -> showReviewer()
                // the switch's own read is shown, after a load already on its way (read as the old account; it shows briefly)
                waiting.busy -> waiting.add { whenListed(listing) {} }
                else -> whenListed(listing) {}
            }
        }
        if (started) accountRow.switching(login)
    }

    /** The checkout: the last listing's, else the review's (a review restored at startup has no listing); never found here, as that runs git. */
    private fun gitHere(): GitClient? = git ?: service.git

    /** Review Lens signed in (spec/gitlab.md, Signing in): listed again as that account. */
    private fun signedIn(title: String) {
        notify(project, title, "Kept in your IDE's password store.")
        listAgain()
    }

    /**
     * The open project whose review keeps Sign out greyed, if any: a review moves to another account only through "Reviewing
     * as" (its calls hold the account's token, and after Sign out gh's account would be picked).
     */
    private fun reviewing(): String? = com.intellij.openapi.project.ProjectManager.getInstance().openProjects
        .firstOrNull { !it.isDisposed && ReviewService.of(it).reviewing }?.name

    /** Forgets [login] on [server] off EDT (the password store may ask the keychain), then lists again. */
    private fun signOut(server: String, login: String) {
        // checked at the click, for the menu and the ended card alike: a review keeps its account
        reviewing()?.let { return notify(project, "Sign out of $login waits", "Exit the review in $it first, or switch it to another account in \"Reviewing as\".") }
        background(project, "Signing out of $server", { ReviewHosts.signOut(server, login) }, current = { true }) { done ->
            if (done) notify(project, "Signed out of $login", "Its token is removed from your IDE's password store.")
            else notify(project, "$login was no longer signed in", "The account changed meanwhile; the list shows who is signed in now.")
            listAgain()
        }
    }

    /**
     * The fork header's switch: [row]'s repository remembered for this checkout (`listed.json`), or the pick forgotten for
     * gh's default, then listed when it isn't already (spec/README.md, Forks).
     */
    private fun listFrom(row: SwitchRow) {
        val git = git ?: return
        background(project, "Switching to ${row.name}", { ListedPick(git).pick(row.repo.takeUnless { row.forgets }) }, current = { true }) {
            notify(project, "${unit().heading}s on ${row.name}", if (row.forgets) "gh's default: your pick is forgotten." else "Remembered for this project.")
            if (!row.repo.equals(listing?.listed, ignoreCase = true)) listAgain()
        }
    }

    /**
     * Lists again after a pick a load on its way may have read before: as soon as that load is in, never joining it nor
     * waiting on its "changed since" checks.
     */
    private fun listAgain() { if (waiting.busy) waiting.add { whenListed {} } else whenListed {} }

    /**
     * Runs [then] (on EDT) once a listing started now, or the one already in flight, came in (true) or failed; [listed], a
     * list already read (the switch's), is shown instead of reading one.
     */
    fun whenListed(listed: Listing? = null, then: (Boolean) -> Unit) {
        if (!waiting.add { listed -> if (listed) counted.add(then) else then(false) }) return
        // a review's row is the review's (showReviewer): a list landing during it never touches it
        list.loading(unit()); if (!service.isActive) accountRow.show(null)
        // always current: the newest list is always the one to show, and every waiter must hear
        background(project, "Listing ${unit().noun}s", {
            val git = git ?: GitClient.forProject(project.basePath!!)
            val source = ReviewTargets(git)
            val listing = listed ?: source.list()
            Triple(git, listing, listing.targets.mapNotNull { t -> source.progress(t)?.let { t.target.key to it } }.toMap())
        }, current = { true }, failed = { list.failed(unit()); waiting.settle(false) }) { (git, listing, progress) ->
            this.git = git
            this.progress = progress
            this.listing = listing
            // the next load may start once this list is in; those waiting (a Finish's next PR) hear once its counts are in
            // too; whatever throws, neither is left hanging (a second settle reaches no one)
            // ponytail: a Finish reads the panel's newest listing; if a second load lands before this one's counts, it may
            // read pills still waiting on theirs (a link to a PR only rebased); per-listing answers if that ever shows
            val counts = Waiters().also { counted = it }
            try {
                list.show(listing, progress)
                if (!service.isActive) accountRow.show(listing.inUse)
                show(card) // the header's words follow the host just picked
                fillStackCounts(git, listing)
                waiting.settle(true)
                fillChangedSince(git, listing) { counts.settle(true) }
            } catch (e: Throwable) { waiting.settle(true); counts.settle(true); throw e }
        }
    }

    /** A stacked PR's own size: the kept ones at once, the rest from the host, all at once, while the list is already up. */
    private fun fillStackCounts(git: GitClient, listing: Listing) {
        val repo = listing.listed?.takeIf { listing.stackKeys.isNotEmpty() } ?: return
        val counts = StackStore(git)
        list.counts(counts.counts(repo))
        background(project, "Counting stacked ${listing.unit.noun}s", {
            listing.host?.let { host -> counts.fill(repo, listing.stackKeys.values, host::changedFiles) }
        }, current = { this.listing === listing }) { filled ->
            if (filled != null) list.counts(filled)
        }
    }

    /**
     * For each PR you ticked files on whose head moved, how many of those files the host marks changed since, asked
     * while the list is already up: it then says "🔄 k files changed since your review", or nothing new for a rebase.
     */
    private fun fillChangedSince(git: GitClient, listing: Listing, done: () -> Unit) {
        val moved = listing.targets.filter { progress[it.target.key]?.asksHost == true }
        if (moved.isEmpty()) return done()
        // always current: every waiter must hear, so the listing is checked inside
        background(project, "Checking what changed since your reviews", {
            // ponytail: one call per moved PR, all at once; one aliased query if many PRs move between lists.
            // Quiet when the host can't be asked: the pills just keep "New commits"
            val viewed = runCatching { listing.host?.viewed }.getOrNull()
            val targets = ReviewTargets(git)
            if (viewed == null) emptyMap() else askAll(moved) { targets.changedSince(it, viewed) }.mapKeys { it.key.target.key }
        }, current = { true }, failed = done) { changed ->
            try {
                if (this.listing === listing && changed.isNotEmpty()) {
                    progress = progress.mapValues { (key, p) -> changed[key]?.let { p.copy(changedSince = it) } ?: p }
                    list.progress(progress)
                    detail.progress(progress)
                }
            } finally { done() }
        }
    }

    /** The PR to review after [finished], when [finished] sits in a stack of the last listing; null otherwise. */
    fun nextInStackAfter(finished: String): ListedTarget? = listing?.let { nextAfter(it.stacks, progress, finished) }

    /** Opens PR [number]'s detail, as the last listing has it (one repository), where Start review says what it parks first. */
    fun openPr(number: Int) {
        listing?.targets?.find { it.pr?.number == number }?.let(::openDetail)
    }

    /** Opens the detail of the PR keyed [key] when the last listing has it (a Finish's next PR, never another repository's); false when it hasn't. */
    fun openKeyed(key: String): Boolean = listing?.targets?.find { it.target.key == key }?.also(::openDetail) != null

    private fun openDetail(listed: ListedTarget) {
        detail.open(git ?: return, listed, progress[listed.target.key], list.stacked(listed), list.ownFiles(listed))
        show(DETAIL)
    }

    /** Shows a screen and names it in the tool window header, as the prototype does (the stripe title is the header's text). */
    private fun show(card: String) {
        this.card = card
        (cards.layout as CardLayout).show(cards, card)
        toolWindow.stripeTitle = when (card) { LIST -> "${unit().heading}s"; DETAIL -> unit().heading; else -> "Review" }
    }

    override fun dispose() = Unit

    companion object {
        /** The project's Review panel, once its tool window was opened. */
        fun of(project: Project): ReviewPanel? =
            ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.contentManager?.contents?.firstNotNullOfOrNull { it.component as? ReviewPanel }

        private const val LIST = "list"
        private const val DETAIL = "detail"
        private const val FILES = "files"
    }
}

/** Callers waiting on one load in flight: the first starts it, and [settle] answers each of them once. */
class Waiters {
    private val waiting = mutableListOf<(Boolean) -> Unit>()

    /** Whether a load is on its way. */
    val busy get() = waiting.isNotEmpty()

    /** Adds [then]; true when it is the first, so the caller starts the load. */
    fun add(then: (Boolean) -> Unit): Boolean {
        waiting += then
        return waiting.size == 1
    }

    /** Tells everyone waiting whether the load came in ([ok]); the next [add] starts a new one. */
    fun settle(ok: Boolean) = waiting.toList().also { waiting.clear() }.forEach { it(ok) }
}
