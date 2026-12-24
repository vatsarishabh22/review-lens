package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationType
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
    private val accountRow = AccountRow(::signOut, ::use, ::signInHere, { service.isActive }) { service.lost != null }
    private val listCard = SignInCard({ project.isDisposed }, ::signedIn, ::signOut, ::use, ::storedAs, onFailed = { t, w -> signInFailed(project, t, w) })
    /** The sign-in inside a review whose sign-in is lost (prototype: authCard): the code, never the offer. */
    private val reviewCard = SignInCard({ project.isDisposed }, ::signedIn, ::signOut, ::use, ::storedAs, onFailed = { t, w -> signInFailed(project, t, w) })
    private val list = PrListView(::openDetail, ::loadList, ::listFrom, listCard)
    private val detail = PrDetailView(project, { show(LIST) }, ::openPr)
    private val files = ChangedFilesView(project, this, reviewCard)
    private var git: GitClient? = null
    private var progress: Map<String, ReviewProgress> = emptyMap()
    private var listing: Listing? = null

    /** What origin's kind of host calls a review, as the last pick said. */
    private fun unit() = ReviewHosts.unitOf(git)

    /** The screen shown, so the header is named again once the list's host is known. */
    private var card = LIST
    private var wasActive: Boolean? = null
    /** The review loads the row last read after ([ReviewService.loads]): who reviews is read again after each. */
    private var loadsSeen = -1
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
            if (wasActive != true) listCard.offer(null, null, unit()) // hidden once a review shows; a sign-in under way goes on (spec step 2)
            // a review has no list read: who it goes as, from its pick, read again after every load (a sign-in lost or back, a switch)
            if (wasActive != true || service.loads != loadsSeen) showReviewer()
            loadsSeen = service.loads
            if (service.lost == null && reviewCard.isVisible) reviewCard.offer(null, null, unit())
            files.refresh()
            show(FILES)
        } else if (wasActive != false) { // first paint, or the review just ended: back to a fresh list
            reviewCard.offer(null, null, unit()) // hidden with the review; a sign-in under way goes on (spec step 2)
            show(LIST)
            loadList()
        } else detail.busyChanged()
        wasActive = active
    }

    /** Lists PRs (or branches) and which of them this reviewer has started before. */
    fun loadList() = whenListed {}

    /** "Reviewing as" during a review: the account its calls go as, the review's own pick ([ReviewService.account]). */
    private fun showReviewer() {
        val read = ++reviewerReads
        // the newest read only: an older one (made before a switch) landing late would name the old account; a failed read hides
        // the row, never a balloon, as it only names who reviews
        background(project, "Reading who reviews", { runCatching { ReviewHosts.inUse(service.account) }.getOrNull() }, current = { service.isActive && read == reviewerReads }) { inUse ->
            accountRow.show(inUse)
            sayHandover(inUse)
        }
    }

    /** gh or glab standing in for Review Lens's ended sign-in of the same account: said once ([Handover]). */
    private fun sayHandover(inUse: InUse?) {
        val u = Handover.ide.toSay(inUse) ?: return
        notify(project, "Review Lens's sign-in for ${u.login} is gone", "${u.cli} is signed in as ${u.login} too, so nothing else changes.")
    }

    /** "Sign in again as <login>" from the row or Finish: inside the review, else the list's card, straight at the code. */
    fun signInHere(inUse: InUse) {
        (if (service.isActive) reviewCard else listCard).signInAs(inUse.server, inUse.login, service.meta?.target?.unit ?: unit(), service.meta?.target?.repo ?: listing?.listed)
    }

    /** How many reads of who reviews were started (EDT only): [showReviewer] keeps the newest's answer. */
    private var reviewerReads = 0

    /** The switch to [login] (spec/gitlab.md, Signing in, step 7), then the list or the review's row as it. */
    private fun use(login: String) {
        val git = gitHere() ?: return
        // the row says "Switching to…" only once the switch holds the busy state: a refused one leaves it as the step under way left it
        val started = switchAccount(project, git, login, accountRow.login) { listing ->
            // only the switch ends "Switching to…", naming whom its own read was made as: answers landing meanwhile waited (AccountRow.show)
            accountRow.switched(listing?.row)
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

    /**
     * Review Lens signed in as [login] (spec/gitlab.md, Signing in): a review whose sign-in was lost as it loads again and
     * sends what waited; else listed again as that account. A stand-in for it is said again after its next end ([Handover]).
     */
    private fun signedIn(server: String, login: String, title: String) {
        // what the load found, never what the click assumed: a Finish may have ended the review while it waited
        background(project, "Signing in to $server", { signInChanged(server, login) { p, lost, waited -> if (p == project) notify(project, title, signedInLine(ReviewService.of(p).isActive, lost, waited)) } },
            current = { true }) { reviews ->
            if (project in reviews) return@background
            notify(project, title, signedInLine(reviewing = false, lost = false, waited = 0))
            if (!service.isActive) listAgain()
        }
    }

    /** The mismatch card's: [login] stored though another was asked for; the other windows' reviews hear it, off EDT. */
    private fun storedAs(server: String, login: String) = background(project, "Signing in to $server", { signInChanged(server, login) }, current = { true })

    /**
     * [login] on [server] signed in, asked for or not (the mismatch card's): its handover may be said again, and the open
     * reviews going as it load again ([ReviewService.signInChanged]); [then] hears each load. Its forgets write account.json: off EDT.
     */
    private fun signInChanged(server: String, login: String, then: (Project, lost: Boolean, waited: Int) -> Unit = { _, _, _ -> }): List<Project> {
        // another account's pair forgotten by it: this window's review says what it went on with, as your Sign out of it
        return ReviewPanel.signInChanged(server, login, project, { p, out, lost, tool -> if (p == project) signOutHeard(out, lost, tool) }, then)
    }

    /**
     * Forgets [login] on [server] off EDT (the password store may ask the keychain), in every repository: each open review
     * whose pick names it loads again, as gh's or glab's same login, else with its sign-in lost (spec/gitlab.md, step 7);
     * outside a review this repository forgets it only once the list read after shows its card.
     */
    private fun signOut(server: String, login: String) {
        val git = gitHere()
        background(project, "Signing out of $server", {
            // this window says what its review loaded as, through the tool it goes on with, or that its ticks wait
            ReviewService.signedOut(project, server, login, { ReviewHosts.signOut(server, login) }) { p, lost, tool -> if (p == project) signOutHeard(login, lost, tool) }
        }, current = { true }, failed = { if (!service.isActive) listAgain() }) { (done, reviews) ->
            // the account changed meanwhile: the list shows who is signed in now; a review's pick is its own, never the hidden list's
            if (!done) { notify(project, "$login was no longer signed in", "The account changed meanwhile; the list shows who is signed in now."); if (!service.isActive) listAgain(); return@background }
            when {
                project in reviews -> Unit
                service.isActive -> notify(project, "Signed out of Review Lens as $login", "In every repository.")
                // outside a review, the list read again says: another tool's same login works, the card names it (forgotten
                // here), or neither (a list that failed, a CLI that didn't answer), which forgets nothing
                else -> listAgain { ok ->
                    val read = listing.takeIf { ok }
                    val goesOn = read?.goesOnAs(login)
                    when {
                        goesOn != null -> signedOutWords(login, goesOn, reviewing = false)
                        read?.cardFor(login) == true -> {
                            // said once it's so: a review opened or opening meanwhile keeps its account, and says itself that it's lost
                            git?.let { g -> background(project, "Forgetting $login here", { service.forgetOutsideReview(g, server, login) }, current = { true }) { forgot ->
                                if (forgot) { signedOutWords(login, null, reviewing = false); listAgain() } else notify(project, "Signed out of Review Lens as $login", "In every repository.")
                            } }
                        }
                        else -> notify(project, "Signed out of Review Lens as $login", "In every repository.")
                    }
                }
            }
        }
    }

    /**
     * What this window's review found once your click ended [login]'s sign-in: said, and with the review ended by then (Exit
     * under way at the click) listed again, as the list its end started still read the account that load forgot since.
     */
    internal fun signOutHeard(login: String, lost: ReviewService.Lost?, tool: String?) {
        signedOutWords(login, tool.takeIf { lost == null }, reviewing = service.isActive, service.meta?.target?.unit?.viewedOnHost != false)
        if (!service.isActive) listAgain()
    }

    /** "Signed out of Review Lens as <login>" (prototype: said()), or [tool]'s same login going on for it. */
    private fun signedOutWords(login: String, tool: String?, reviewing: Boolean, viewedOnHost: Boolean = true) = signedOutLines(login, tool, reviewing, viewedOnHost).let { (t, b) -> notify(project, t, b) }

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
    private fun listAgain(then: (Boolean) -> Unit = {}) { if (waiting.busy) waiting.add { whenListed(then = then) } else whenListed(then = then) }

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
                if (!service.isActive) { accountRow.show(listing.row); sayHandover(listing.inUse) }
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
        toolWindow.stripeTitle = when (card) { LIST -> "${unit().heading}s"; DETAIL -> detail.heading; else -> "Review" }
    }

    override fun dispose() = Unit

    companion object {
        /** A sign-in no card shows any more failed: a warning, as nothing was kept. */
        internal fun signInFailed(project: Project, title: String, text: String) = notify(project, title, text, NotificationType.WARNING)

        /**
         * [login] on [server] signed in, from any card, its window open or closed: gh's stand-in for it may be said again after
         * its next end ([Handover]), and the open reviews hear it ([ReviewService.signInChanged]).
         */
        fun signInChanged(server: String, login: String, here: Project? = null, ended: (Project, String, ReviewService.Lost?, String?) -> Unit = { _, _, _, _ -> },
                          then: (Project, lost: Boolean, waited: Int) -> Unit = { _, _, _ -> }): List<Project> {
            Handover.ide.clear(server, login)
            return ReviewService.signInChanged(server, login, here, ended, then)
        }

        /** The project's Review panel, once its tool window was opened. */
        fun of(project: Project): ReviewPanel? =
            ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.contentManager?.contents?.firstNotNullOfOrNull { it.component as? ReviewPanel }

        /** Sign out's notice ([signedOutWords]): [tool]'s same login going on, else the review it found (its ticks kept where the host has no [viewedOnHost] boxes), else the repository. */
        internal fun signedOutLines(login: String, tool: String?, reviewing: Boolean, viewedOnHost: Boolean = true): Pair<String, String> = when {
            tool != null -> "Review Lens's sign-in for $login is gone" to "$tool is signed in as $login too, so nothing else changes."
            reviewing && !viewedOnHost -> "Signed out of Review Lens as $login" to "The review keeps going; ticks stay on this laptop."
            reviewing -> "Signed out of Review Lens as $login" to "The review keeps going: ticks wait until you sign in again or pick another account in the account row."
            else -> "Signed out of Review Lens as $login" to "In every repository. This one picks its account again."
        }

        /** Signing in again's second line, from what the load found: the review going on (and its waited ticks sent), else kept. */
        internal fun signedInLine(reviewing: Boolean, lost: Boolean, waited: Int): String = when {
            !reviewing || lost -> "Kept in your IDE's password store."
            waited == 0 -> "The review goes on."
            else -> "The review goes on: $waited ${if (waited == 1) "tick that waited is" else "ticks that waited are"} being sent."
        }

        /**
         * "gh stands in for Review Lens's ended sign-in" said once per server and account in this IDE, and again only after that
         * account signs in again (spec/gitlab.md, step 7): kept in the IDE's settings ([ide]), so a restart doesn't say it again.
         */
        internal class Handover(private val isSet: (String) -> Boolean, private val put: (String, Boolean) -> Unit) {
            private fun key(server: String, login: String) = "review-lens.handover.$server.${login.lowercase()}"

            /** Whether it is to be said now; marks it said. */
            @Synchronized
            fun once(server: String, login: String): Boolean = key(server, login).let { k -> if (isSet(k)) false else { put(k, true); true } }

            fun clear(server: String, login: String) = put(key(server, login), false)

            /** [inUse] when it is a stand-in ([InUse.handover]) not said yet, marked said; else null, nothing used up. */
            fun toSay(inUse: InUse?): InUse? = inUse?.takeIf { it.handover && once(it.server, it.login) }

            companion object {
                val ide = Handover({ PropertiesComponent.getInstance().isValueSet(it) }) { k, said ->
                    PropertiesComponent.getInstance().let { p -> if (said) p.setValue(k, "said") else p.unsetValue(k) }
                }
            }
        }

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
