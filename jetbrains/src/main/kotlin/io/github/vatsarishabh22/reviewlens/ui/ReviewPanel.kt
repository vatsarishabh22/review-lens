package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.BrowserUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.content.ContentFactory
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.awt.BorderLayout
import java.awt.CardLayout
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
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
 * The Review tool window: where the code is and "Reviewing as" above the PR list and one PR's detail before a review, and
 * above its changed files during one.
 */
class ReviewPanel(private val project: Project, private val toolWindow: ToolWindow, private val signIn: (String) -> SignIn? = ReviewHosts::signIn) : JPanel(CardLayout()), Disposable {

    private val service = ReviewService.of(project)
    private val cards = JPanel(CardLayout())
    private val repositoryLine = RepositoryLine { service.isActive }
    private val accountRow = AccountRow(::signOut, { login, via -> use(login, via) }, { exitReview(project) }, { service.isActive },
        { ReviewService.signOutWaits(project)?.let(::waitLine) },
        connects = { server -> signIn(server)?.hostName?.takeUnless { service.isActive } }, onConnect = ::connectNew) { service.lost != null }
    private val listCard = SignInCard({ project.isDisposed }, ::signedIn, { use(it, null) }, ::storedAs, heard = { s, l -> signInChanged(s, l, git) },
        onBack = { login, code -> use(login, null) { read -> sayNotice(read); code() } }, signIn = signIn, onFailed = { t, w -> signInFailed(project, t, w) })
    /** The first open's question (spec/gitlab.md, Signing in, step 7), above the list and a pull request's page alike. */
    private val asks: SignInCard = SignInCard({ project.isDisposed }, { s, l, t -> signedIn(s, l, t, answers = l.equals(listing?.question?.takeUnless { it.beforeList }?.git?.login, ignoreCase = true)) }, ::answer, ::storedAs, heard = { s, l -> signInChanged(s, l, git) }, onFailed = { t, w -> signInFailed(project, t, w) }, onConnect = ::connectNew)
    private val list = PrListView(::openDetail, ::loadList, listCard, project.name, ::reviewOn, ::serverRuns, Linking(), ::openStep) { says(null) }
    private val detail = PrDetailView(project, { show(LIST) }, ::openPr)
    private val files = ChangedFilesView(project, this)
    /** A review that couldn't be opened: why, and Exit ([unopenedCard]). */
    private val unopened = JPanel(BorderLayout())
    /** Everything but the "Connect a new account" screen, which stands in its place. */
    private val home = JPanel(BorderLayout())
    private val connect = ConnectScreen({ project.isDisposed }, { listing?.row }, Connecting(), signIn)
    private var connecting = false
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
    /** Whether the list on its way was asked for before a sign-in since: the one it offers is done, and it is read again. */
    private var readBefore = false
    /** Whether the list on its way was asked for before you picked another website, or said what its server runs: never shown, the new one's is. */
    private var readElsewhere = false
    /** How many such answers were given: a list read before the last one is another website's. */
    private var websitePicks = 0

    init {
        cards.add(list, LIST); cards.add(detail, DETAIL); cards.add(files, FILES); cards.add(unopened, UNOPENED)
        home.add(stack(repositoryLine, accountRow, asks), BorderLayout.NORTH); home.add(cards)
        add(home, HOME); add(connect, CONNECT)
        service.onChanged(this, ::refresh)
        refresh()
    }

    private fun refresh() {
        val active = service.isActive
        if (service.active != null) question(null)
        val stuck = service.unopened
        if (connecting && (active || stuck != null)) { connect.leave(); connecting(false) } // the sign-in goes on, its end a balloon
        if (stuck != null) {
            accountRow.show(null); says(null) // it goes as nobody, and nothing read says where
            unopened.removeAll(); unopened.add(unopenedCard(project, service.git ?: return, stuck), BorderLayout.NORTH)
            show(UNOPENED); unopened.revalidate(); unopened.repaint()
            wasActive = null // once exited, a fresh list
            return
        }
        if (active) {
            if (wasActive != true) listCard.offer(null, null, unit()) // hidden once a review shows; a sign-in under way goes on (spec step 2)
            // a review has no list read: where it is, and who it goes as, from its pick, read again after every load (a sign-in lost or back, a switch)
            if (wasActive != true || service.loads != loadsSeen) showReviewer()
            loadsSeen = service.loads
            files.refresh()
            show(FILES)
        } else if (wasActive != false) { // first paint, or the review just ended: back to a fresh list
            show(LIST)
            loadList()
        } else detail.busyChanged()
        wasActive = active
    }

    /** Shows [listing]'s question, none for null: nothing else while it is asked before the list, the branches once an answer was refused; Start waits for either. */
    private fun question(listing: Listing?) {
        val q = listing?.question
        asks.ask(q, listing?.unit ?: unit(), listing?.repository ?: listing?.listed, listing?.runs)
        cards.isVisible = q?.beforeList != true || asks.refusing || listing.unlinked != null // with no remote the page has the way back to another website
        detail.asked = q != null
    }

    /** The question again when a sign-in took it off the panel and the switch after it didn't happen. */
    private fun askAgain() { if (listing?.question != null && !asks.isVisible) question(listing) }

    /** The question's answer: the switch to [login], a refusal said in the question itself. */
    private fun answer(login: String) = use(login, null, onRefused = { asks.refuse(login, it); cards.isVisible = true }, answered = true)

    /** Opens the "Connect a new account" screen (spec/gitlab.md, Signing in, step 7) for [server], with a code on its way. */
    private fun connectNew(server: String) {
        if (service.isActive || service.unopened != null) return // a review began since the menu opened
        connecting(true)
        connect.open(server, unit())
    }

    private fun connecting(on: Boolean) {
        connecting = on
        (layout as CardLayout).show(this, if (on) CONNECT else HOME)
        show(card)
    }

    /** What the connect screen's account and clicks do: nothing switches but by [use]. */
    private inner class Connecting : ConnectScreen.Events {
        override fun stored(server: String, login: String, title: String, shown: Boolean) =
            background(project, "Signing in to $server", {
                // no git: a repository signed out of the account stays so, as nothing switches by itself
                signInChanged(server, login, null) { p, lost, waited, left -> if (p == project) notify(project, title, signedInLine(ReviewService.of(p).isActive, lost, waited, left)) }.first
            }, current = { true }) { reviews ->
                if (project in reviews) return@background
                if (!shown) notify(project, title, accountRow.login?.takeIf { service.isActive }?.let { "This review goes on as $it." } ?: signedInLine(reviewing = false, lost = false, waited = 0))
                if (!service.isActive) listAgain()
            }

        override fun heard(server: String, login: String) { signInChanged(server, login, null) }
        override fun failed(title: String, text: String) { signInFailed(project, title, text) }
        override fun close() = connecting(false)

        override fun use(login: String) {
            close()
            if (listing?.question?.beforeList == true) { asks.choose(login); answer(login) } else use(login, HeldAccount.OWN)
        }

        override fun remove(server: String, login: String) {
            close()
            background(project, "Removing $login", { ReviewService.removeUnused(project, server, login) }, current = { true }) { removed ->
                if (!removed) { notify(project, "$login stays in this IDE", "Another repository or window may be using it. To remove it later, sign out there."); return@background }
                val open = ReviewHosts.accessPage(server)?.let { page -> NotificationAction.createSimple("Open $hostName settings") { BrowserUtil.browse(page) } }
                notify(project, "$login removed", "Its sign-in is removed from this IDE. To end Review Lens's access on $hostName, revoke it there.", actions = listOfNotNull(open).toTypedArray())
                if (!service.isActive) listAgain()
            }
        }
    }

    /** Lists PRs (or branches) and which of them this reviewer has started before. */
    fun loadList() = whenListed {}

    /** The first line names [place], the last list's switch on it while that list is of the same place (a review's own). */
    private fun says(place: Place?) = repositoryLine.show(place, listing?.takeIf { place != null && it.place == place }?.let(::choices).orEmpty())

    /** The line's menu on [listing]: a part for each thing there is to choose, the website, then the repository in a fork. */
    private fun choices(listing: Listing): List<LineChoice> =
        listing.websites?.let { w -> w.all.map { LineChoice("Review this project on", it.place.host, it.address, ticked = it == w.used) { reviewOn(it) } } }.orEmpty() +
            switchRows(listing.switch, listing.listed).map { LineChoice("${listing.unit.heading}s from", it.name, it.note, it.repo.equals(listing.listed, ignoreCase = true), it.enabled) { listFrom(it) } }

    /** Your answer to which website you review on, or the menu's pick (spec/gitlab.md, Setting up a project): remembered, then its list. */
    private fun reviewOn(website: Website) {
        val answers = listing?.websites?.answered == false
        settle("Switching to ${website.place.host}", "Changing the website", { service.reviewOn(it, website) }) {
            if (!answers) notify(project, "Reviewing on ${website.place.host}", "Remembered for this project.")
        }
    }

    /** Your answer to what a company's [server] runs, a kind's name or null for none of them (spec/gitlab.md, Setting up a project): remembered for every project on it, then its list. */
    private fun serverRuns(server: String, kind: String?) = settle("Remembering what $server runs", "Changing what $server runs", { service.serverRuns(it, server, kind) })

    /** The setup page's answers for a project with no remote (spec/gitlab.md, Setting up a project, No remote). */
    private inner class Linking : Connects {
        override fun to(server: String?) = head(server?.let(::Destination))

        private fun head(to: Destination?) = settle("Choosing a website", "Choosing a website", { service.headFor(it, to) })

        override fun paste(address: String, refused: (String) -> Unit) {
            val git = git ?: return
            background(project, "Reading the address", { ReviewHosts.destination(git, address) }, current = { true }) { to ->
                if (to == null) refused("That isn't a repository's address: copy it from your browser") else head(to)
            }
        }

        override fun connect(repository: RemoteRepository, ended: (Boolean) -> Unit) {
            val git = git ?: return ended(false)
            val to = listing?.unlinked?.to ?: return ended(false); val finder = listing?.finder ?: return ended(false)
            background(project, "Connecting to ${repository.path}", { ReviewHosts.addressOf(git, to.server, repository, finder) },
                // another website, account or list since: nothing is written for a card that is gone
                current = { listing?.finder === finder }, failed = { ended(false) }) { url ->
                if (url == null) return@background ended(true)
                settle("Connecting to ${repository.path}", "Connecting the project", { service.connect(it, url, to) }, failed = { ended(false) }) {
                    notify(project, "This project is connected to ${repository.path}", "Its reviews show here from now on. Nothing was uploaded.")
                }
            }
        }

        override fun lookFor(making: Making, failed: () -> Unit, ended: (Created?) -> Unit) {
            val finder = listing?.finder ?: return failed(); val at = listing?.unlinked ?: return failed()
            background(project, "Looking for your new repository", { finder.created(making, at.name, at.found?.viewer?.takeIf { at.new?.name != null }) }, current = { listing?.finder === finder }, failed = failed, then = ended)
        }

        override fun use(login: String) = use(login, null)

        override fun another(server: String) = signIn(server)?.let { { connectNew(server) } }
    }

    /** Opens the IDE's own [window], the step towards the first upload that the card named for [upload] (null: git itself); the list follows what you do there. */
    private fun openStep(window: IdeWindow, upload: FirstUpload?) {
        val git = git
        background(project, "Opening the ${window.words} window", {
            ideReadsGit(project)
            git?.firstUpload()
        }, current = { !service.isActive }) { now ->
            if (now != upload) return@background listAgain() // another branch, or a commit, since: the card names the step again
            if (git != null) follow(upload, end = null) { git.firstUpload() } else follow(false, end = true) { GitClient.isNear(project.basePath!!) }
            openIdeWindow(project, window, this)
        }
    }

    /** What reads git while you are in the IDE's window; one at a time. */
    private var following: ScheduledFuture<*>? = null

    /** Lists again each time [read], asked of git on this computer, has changed from [was], until it is [end]; it stops looking after five minutes, when Refresh is still there. */
    private fun <T> follow(was: T, end: T, read: () -> T) {
        following?.cancel(false)
        val until = System.nanoTime() + TimeUnit.MINUTES.toNanos(5); var last = was
        // ponytail: git is read every 2 s; the Git plugin's own change event would need a dependency on it
        lateinit var mine: ScheduledFuture<*>
        mine = AppExecutorUtil.getAppScheduledExecutorService().scheduleWithFixedDelay({
            val now = runCatching(read).getOrDefault(last)
            if (now == end || System.nanoTime() > until) mine.cancel(false)
            if (now != last) ApplicationManager.getApplication().invokeLater({ if (following === mine && !service.isActive) listAgain() }, ModalityState.nonModal(), project.disposed)
            last = now
        }, 2, 2, TimeUnit.SECONDS)
        following = mine
    }

    /** One of the setup page's answers, [doing] it off EDT with [take] (false: a review or a switch holds it, said as [what]), [then] the list it leads to. */
    private fun settle(doing: String, what: String, take: (GitClient) -> Boolean, failed: () -> Unit = {}, then: () -> Unit = {}) {
        val git = git ?: return
        if (service.isActive) return // a review began since the menu opened
        background(project, doing, { take(git) }, current = { true }, failed = failed) { picked ->
            if (!picked) {
                // what held it may be done by now: then the pick goes through, as a click never vanishes without a word
                if (!service.isActive && !refusedBusy(project, what)) settle(doing, what, take, failed, then) else failed()
                return@background
            }
            then()
            readElsewhere = waiting.busy; websitePicks++
            if (service.isActive) return@background
            listCard.offer(null, null, unit()); question(null) // the other website's; a sign-in under way goes on, its end a balloon
            show(LIST); list.loading(unit(), answered = true); listAgain()
        }
    }

    /** During a review: where it is, its own repository, and "Reviewing as", the account its calls go as, its own pick ([ReviewService.account]). */
    private fun showReviewer() {
        val read = ++reviewerReads
        // the newest read only: an older one (made before a switch) landing late would name the old account; a failed read hides
        // the row, never a balloon, as it only names who reviews
        background(project, "Reading who reviews", {
            val git = service.git; val target = service.meta?.target
            runCatching { if (git != null && target != null) ReviewHosts.place(git, target) else null }.getOrNull() to runCatching { ReviewHosts.reviewer(git, service.account, service.lost) }.getOrNull()
        }, current = { service.isActive && read == reviewerReads }) { (place, inUse) ->
            says(place); accountRow.show(inUse)
            sayHandover(inUse)
        }
    }

    /** gh or glab standing in for Review Lens's ended sign-in of the same account: said once ([Handover]). */
    private fun sayHandover(inUse: InUse?) {
        val u = Handover.ide.toSay(inUse) ?: return
        notify(project, "Review Lens's sign-in for ${u.login} is gone", "${u.cli} is signed in as ${u.login} too, so nothing else changes.")
    }

    /** Whether the last listing knows [login] works here ([Listing.worksAs]); null when it can't say. */
    fun worksAs(login: String): Boolean? = listing?.worksAs(login)

    /** How many reads of who reviews were started (EDT only): [showReviewer] keeps the newest's answer. */
    private var reviewerReads = 0

    /** The switch to [login] through [via], null any sign-in of it (spec/gitlab.md, Signing in, step 7), then the list or the review's row as it; [noSignIn] when none of it works. */
    private fun use(login: String, via: String?, onRefused: ((String) -> Unit)? = null, answered: Boolean = false, noSignIn: ((Listing) -> Unit)? = null) {
        val git = gitHere() ?: return
        // the row says "Switching to…" only once the switch holds the busy state: a refused one leaves it as the step under way left it
        val started = switchAccount(project, git, login, via, accountRow.login, noSignIn, onRefused) { listing ->
            // only the switch ends "Switching to…", naming whom its own read was made as: answers landing meanwhile waited (AccountRow.show)
            accountRow.switched(listing?.row)
            // with no remote yet, the page itself names the account
            if (answered) (listing?.repository ?: listing?.listed)?.let { notify(project, "Reviewing $it as $login", "Remembered for this repository.") }
            when {
                listing == null -> askAgain()
                service.isActive -> showReviewer()
                // the switch's own read is shown, after a load already on its way (read as the old account; it shows briefly)
                waiting.busy -> websitePicks.let { at -> waiting.add { if (at == websitePicks) whenListed(listing) {} } }
                else -> whenListed(listing) {}
            }
        }
        if (started) accountRow.switching(login) else askAgain()
    }

    /** What [read] found the keychain didn't keep, above the card, and said by that: never under a review's files. */
    private fun sayNotice(read: Listing) {
        val said = read.notice ?: return
        list.note(said)
        ReviewHosts.said(read.signIn ?: return, read.inUse?.login ?: return)
    }

    /** The checkout: the last listing's, else the review's (a review restored at startup has no listing); never found here, as that runs git. */
    private fun gitHere(): GitClient? = git ?: service.git

    /**
     * Review Lens signed in as [login] (spec/gitlab.md, Signing in), from the list, though a review may have begun since: one
     * going as it loads again; else listed again as that account. A stand-in for it is said again after its next end ([Handover]).
     */
    private fun signedIn(server: String, login: String, title: String) = signedIn(server, login, title, answers = false)

    /** [signedIn]; as the account the first open's question asks to sign in as, it [answers] it: the same switch, or the question is back with a balloon. */
    private fun signedIn(server: String, login: String, title: String, answers: Boolean) {
        // what the load found, never what the click assumed: a Finish may have ended the review while it waited
        val git = gitHere()
        readBefore = waiting.busy
        if (listing?.settingUp == true) list.loading(unit()) // the page's last step is the list
        background(project, "Signing in to $server", {
            signInChanged(server, login, git) { p, lost, waited, left -> if (p == project) notify(project, title, signedInLine(ReviewService.of(p).isActive, lost, waited, left)) }
        },
            current = { true }, failed = { askAgain(); if (listing?.signIn != null && !service.isActive) listAgain() }) { (reviews, left) ->
            if (project in reviews) return@background
            cards.isVisible = true // the question went with its sign-in
            notify(project, title, signedInLine(reviewing = false, lost = false, waited = 0, left))
            if (answers && !service.isActive) return@background use(login, null, onRefused = { notify(project, "Not switched to $login", "$it.", NotificationType.WARNING) })
            if (!service.isActive) listAgain()
        }
    }

    /** The mismatch card's: [login] stored though another was asked for; the other windows' reviews hear it, off EDT. */
    private fun storedAs(server: String, login: String) = background(project, "Signing in to $server", { signInChanged(server, login, gitHere()) }, current = { true })

    /**
     * Signs this repository out, leaving [login] on [server] (spec/gitlab.md, Signing in, step 5), off EDT (it reads the
     * account's other repositories), unless a review holds it, one maybe begun since the menu opened; then its list.
     */
    private fun signOut(server: String, login: String) {
        val git = gitHere() ?: return
        background(project, "Signing out", { ReviewService.signedOut(project, git, server, login) to git.originUrl()?.let(::remotePath) },
            current = { true }, failed = { if (!service.isActive) listAgain() }) { (done, repository) ->
            done.waits?.let { notify(project, "Sign out waits", waitText(it)); return@background }
            val page = if (done.last) ReviewHosts.accessPage(server) else null
            val open = page?.let { NotificationAction.createSimple("Open $hostName settings") { BrowserUtil.browse(it) } }
            notify(project, "Signed out of this repository", signedOutText(login, repository, hostName, done), actions = listOfNotNull(open).toTypedArray())
            // to the list, its card the way back: a pull request's page would still offer Start as nobody
            if (!service.isActive) { show(LIST); listAgain() }
        }
    }

    private val hostName get() = ReviewHosts.nameOf(git)

    /**
     * The repository line's switch in a fork: [row]'s repository remembered for this checkout (`listed.json`), or the pick forgotten for
     * the host's tool's default, then listed when it isn't already (spec/README.md, Forks).
     */
    private fun listFrom(row: SwitchRow) {
        val git = git ?: return; val server = listing?.host?.server ?: return
        background(project, "Switching to ${row.name}", { ListedPick(git).pick(server, row.repo.takeUnless { row.forgets }) }, current = { true }) {
            notify(project, "${unit().heading}s on ${row.name}", row.default?.let { "${it.name}: your pick is forgotten." } ?: "Remembered for this project.")
            // a list on its way may have read the pick before this one: listed again after it, whatever shows now
            if (waiting.busy || !row.repo.equals(listing?.listed, ignoreCase = true)) listAgain()
        }
    }

    /**
     * Lists again after a pick a load on its way may have read before: as soon as that load is in, never joining it nor
     * waiting on its "changed since" checks.
     */
    private fun listAgain() { if (waiting.busy) waiting.add { loadList() } else loadList() }

    /**
     * Runs [then] (on EDT) once a listing started now, or the one already in flight, came in (true) or failed; [listed], a
     * list already read (the switch's), is shown instead of reading one.
     */
    fun whenListed(listed: Listing? = null, then: (Boolean) -> Unit) {
        if (!waiting.add { listed -> if (listed) counted.add(then) else then(false) }) return
        // a review's row is the review's (showReviewer): a list landing during it never touches it
        // the line stays while the list is read again: the repository rarely changed, and a pick made meanwhile lists again
        list.loading(unit()); if (service.active == null) accountRow.show(null)
        // always current: the newest list is always the one to show, and every waiter must hear
        background<Triple<GitClient, Listing, Map<String, ReviewProgress>>?>(project, "Listing ${unit().noun}s", {
            val git = git ?: project.basePath!!.let { base -> if (GitClient.isNear(base)) GitClient.forProject(base) else return@background null }
            val source = ReviewTargets(git)
            val listing = listed ?: source.list()
            Triple(git, listing, listing.targets.mapNotNull { t -> source.progress(t)?.let { t.target.key to it } }.toMap())
        }, current = { true }, failed = { readBefore = false; readElsewhere = false; if (service.active == null) { askAgain(); says(null) }; list.failed(unit()); waiting.settle(false) }) { read ->
            if (read == null) { readBefore = false; readElsewhere = false; if (service.active == null) says(null); list.failed(unit(), noGit = true); show(card); waiting.settle(false); return@background }
            val (git, listing, progress) = read
            this.git = git
            if (readElsewhere) { readElsewhere = false; readBefore = false; waiting.settle(false); return@background } // those waiting hear, the new website's list first
            this.progress = progress
            // a pull request's page never stays under another repository's name (a pick, an account that sees another)
            if (card == DETAIL && this.listing?.place != listing.place) card = LIST
            this.listing = listing
            // the next load may start once this list is in; those waiting (a Finish's next PR) hear once its counts are in
            // too; whatever throws, neither is left hanging (a second settle reaches no one)
            // ponytail: a Finish reads the panel's newest listing; if a second load lands before this one's counts, it may
            // read pills still waiting on theirs (a link to a PR only rebased); per-listing answers if that ever shows
            val counts = Waiters().also { counted = it }
            try {
                list.show(listing, progress); if (service.active == null) sayNotice(listing)
                if (readBefore && listing.signIn != null) { listCard.offer(null, null, unit()); list.loading(unit()) }
                readBefore = false
                if (service.active == null) { says(listing.place.takeUnless { list.settingUp }); accountRow.show(listing.row); question(listing); sayHandover(listing.inUse) }
                show(card) // the header's words follow the host just picked
                fillStackCounts(git, listing)
                waiting.settle(true)
                fillChangedSince(git, listing) { counts.settle(true) }
            } catch (e: Throwable) { waiting.settle(true); counts.settle(true); throw e }
        }
    }

    /** A stacked PR's own size: the kept ones at once, the rest from the host, all at once, while the list is already up. */
    private fun fillStackCounts(git: GitClient, listing: Listing) {
        val host = listing.host?.takeIf { listing.stackKeys.isNotEmpty() } ?: return
        val repo = StackStore.at(host.server, host.repository)
        val counts = StackStore(git)
        list.counts(counts.counts(repo))
        background(project, "Counting stacked ${listing.unit.noun}s", {
            counts.fill(repo, listing.stackKeys.values, host::changedFiles)
        }, current = { this.listing === listing }) { list.counts(it) }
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
        if (service.unopened != null) return // an old balloon's link: Exit comes first
        if (connecting) { connect.leave(); connecting(false) } // a balloon's "Review #8 next": shown, not opened behind that screen
        detail.open(git ?: return, listed, progress[listed.target.key], list.stacked(listed), list.ownFiles(listed))
        show(DETAIL)
    }

    /** Shows a screen and names it in the tool window header, as the prototype does (the stripe title is the header's text). */
    private fun show(card: String) {
        this.card = card
        (cards.layout as CardLayout).show(cards, card)
        toolWindow.stripeTitle = if (connecting) "Connect a new account" else when (card) { LIST -> if (listing?.settingUp == true || list.noGit) "Review" else "${unit().heading}s"; DETAIL -> detail.heading; else -> "Review" }
    }

    override fun dispose() { following?.cancel(false) }

    companion object {
        /** A sign-in no card shows any more failed: a warning, as nothing was kept. */
        internal fun signInFailed(project: Project, title: String, text: String) = notify(project, title, text, NotificationType.WARNING)

        /**
         * [login] on [server] signed in, from any card, its window open or closed: gh's stand-in for it may be said again after
         * its next end ([Handover]), [git], the card's repository, back on it when it was signed out of it, and the open reviews
         * going as it hear it ([ReviewService.signInChanged]). Those, and why the repository stayed signed out. Off EDT.
         */
        fun signInChanged(server: String, login: String, git: GitClient?, then: (Project, lost: Boolean, waited: Int, left: String?) -> Unit = { _, _, _, _ -> }): Pair<List<Project>, String?> {
            Handover.ide.clear(server, login)
            // written before any pick is made again
            val left = git?.let { ReviewHosts.signedInHere(it, server, login) }
            return ReviewService.signInChanged(server, login) { p, lost, waited -> then(p, lost, waited, left) } to left
        }

        /** The project's Review panel, once its tool window was opened. */
        fun of(project: Project): ReviewPanel? =
            ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.contentManager?.contents?.firstNotNullOfOrNull { it.component as? ReviewPanel }

        /** What Sign out [did]: this [repository] only, or the last one using [login], whose sign-in then left the IDE too, or why it stayed. */
        internal fun signedOutText(login: String, repository: String?, host: String, did: ReviewService.Companion.SignedOut): String {
            val here = "Review Lens no longer uses $login in ${repository ?: "this repository"}"
            return when {
                did.unread != null -> "$here. Nothing else changed: ${did.unread.trimEnd('.')}."
                did.kept != null -> "$here, but its sign-in is still in this IDE: ${did.kept.trimEnd('.')}."
                did.last -> "No other repository uses Review Lens's sign-in for $login, so it is removed from this IDE too. To end Review Lens's access on $host, revoke it there."
                else -> "$here. Your other repositories aren't affected."
            }
        }

        /** Why the menu's Sign out waits: this window's review, or one still [opening]. */
        internal fun waitLine(opening: Boolean): String = if (opening) "a review is opening here" else "exit this review first"

        /** [waitLine] for a click that came after the review. */
        internal fun waitText(opening: Boolean): String = if (opening) "A review is opening here. Try again in a moment." else "Exit this review first."

        /** Signing in's second line, from what the load found: the review going on (and its waited ticks sent), else kept; and why the repository was [left] signed out. */
        internal fun signedInLine(reviewing: Boolean, lost: Boolean, waited: Int, left: String? = null): String = when {
            !reviewing || lost -> "Kept in your IDE's password store."
            waited == 0 -> "The review goes on."
            else -> "The review goes on: $waited ${if (waited == 1) "tick that waited is" else "ticks that waited are"} being sent."
        } + left?.let { " $it." }.orEmpty()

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

        private const val HOME = "home"
        private const val CONNECT = "connect"
        private const val LIST = "list"
        private const val DETAIL = "detail"
        private const val FILES = "files"
        private const val UNOPENED = "unopened"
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
