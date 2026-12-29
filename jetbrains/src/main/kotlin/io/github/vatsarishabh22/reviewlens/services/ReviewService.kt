package io.github.vatsarishabh22.reviewlens.services

import com.intellij.ide.projectView.ProjectView
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorNotifications
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * The review in progress in this checkout, if any: its scope, changed files and ticks. The host keeps the rest: its
 * Viewed sync is [HostViewed], its threads [HostThreads]; blame is [ReviewBlame].
 */
@Service(Service.Level.PROJECT)
class ReviewService(private val project: Project, cs: CoroutineScope) : Disposable {

    init {
        // a threads reload (Finish, a write) redraws every view of the review, as a load does
        HostThreads.of(project).onChanged(this) { fireChanged() }
    }

    override fun dispose() = Unit

    /**
     * What a start, a re-scope, Finish, Exit, the load on opening, an account switch or the load after a sign-in change is
     * busy with, as [ReviewService.busy] holds it; [busy] is its words. An account switch ([ACCOUNT]) is no review.
     * The load after a sign-in change ([SIGN_IN]) is no switch you made, so it says what it does.
     */
    enum class Ending(val busy: String) { LOADING("Loading…"), SWITCHING("Switching…"), POSTING("Posting…"), EXITING("Exiting…"), ACCOUNT("Switching account…"),
        SIGN_IN("Checking your sign-in…") }

    /** Start, re-scope, Finish, Exit, the load on opening, an account switch and the load after a sign-in change each claim it, so none runs under another and one click does it once. */
    val busy = Busy(::stateChanged)

    val ending get() = busy.ending

    /** Whether the re-scope menu of [key] opens: still this review, and nothing but a sign-in's load holds it (a pick then says what does). */
    fun rescopes(key: String): Boolean = meta?.target?.key == key && ending.let { it == null || it == Ending.SIGN_IN }

    /** The reviewer's own tabs (file URLs), which a tick never closes. */
    var openBefore: Set<String> = emptySet(); private set

    /** Remembers the tabs open now as the reviewer's own: at Start, and after a restart, when which were is not known. */
    fun rememberOpenTabs() { openBefore = FileEditorManager.getInstance(project).openFiles.map { it.url }.toSet() }

    @Volatile var git: GitClient? = null; internal set
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var active: ActiveReview? = null; private set
    @Volatile var meta: ReviewMeta? = null; private set
    /** Why the review the checkout is on ([active]) isn't open; null when it is, or there is none. Only Exit works on it. */
    @Volatile var unopened: Unopened? = null; private set
    @Volatile var changes: List<FileChange> = emptyList(); private set
    /** Every tracked path at the review's checkout, for the panel's whole-project view. */
    @Volatile var trackedFiles: List<String> = emptyList(); private set

    /** The host's name for UI text: the review's pick's kind, else the checkout's last pick ([ReviewHosts.nameOf]). */
    val hostName get() = account?.name ?: ReviewHosts.nameOf(git)
    val isActive get() = meta != null

    /**
     * The account the review is signed out of (spec/gitlab.md, step 7), null while it is signed in; in memory only. Once set
     * nothing asks the host or a tool for this review, and only a switch to another account ([switched]) or its end clears it.
     */
    @Volatile var lost: InUse? = null; private set

    /** The review last left signed out, by key, and its scope then: its next Start on that scope says all is back ([ReviewFlow]). */
    var leftSignedOut: Pair<String, ScopeRange>? = null

    /** The pick the review's last load made, by the review's key: whom its calls go as. Written only by [reload] and [switched]. */
    @Volatile private var held: Pair<String, Pick>? = null

    /** Whom the review goes as: the pick its last load made; null outside a review, on a branch, or when the pick failed. */
    val account: Pick? get() = held?.second

    /**
     * Whether the review goes as [login] on [server]: its pick names it, its pick named nobody on that server (a prompt nobody
     * answered), or it is lost as it. A sign-in of it loads the review again (spec/gitlab.md, step 7).
     */
    fun goesAs(server: String, login: String): Boolean =
        namedAs(server, login) || account?.let { it.host == null && it.server == server && it.inUse(emptyList()) == null } == true

    /** Whether the review's own pick names [login] on [server], or it was lost as it: what a Sign out may remember for its checkout. */
    private fun namedAs(server: String, login: String): Boolean = account?.let { ReviewHosts.names(it, server, login) } == true ||
        lost?.let { it.server == server && it.login.equals(login, ignoreCase = true) } == true

    /**
     * The host a review's call goes to (a thread write, Finish's read and post): the load's while still usable (not refused,
     * the remembered account, no sign-in change waiting to load), else picked again for this call; one that answers loads
     * the review again, owed while a step holds it. A signed-out review ([lost]) has none, nor picks one. Picks: off EDT.
     */
    fun callHost(): ReviewHost {
        lost?.let { throw CliException("${it.login} is signed out", unsent = true) }
        val g = git ?: throw CliException("No review in progress")
        val target = meta?.target ?: throw CliException("No review in progress")
        val usable = working(g, target)?.takeIf { !accountLoadOwed() }?.host
        return ReviewHosts.onRepositoryOf(g, usable ?: pickAgain(g, target), target)
    }

    /** The review of [target]'s held pick while its host may still be used ([ReviewHosts.usable]): not refused, the remembered account, the review's server. */
    private fun working(g: GitClient, target: ReviewTarget?): Pick? = held?.takeIf { (k, p) -> k == target?.key && p.host != null && ReviewHosts.usable(g, p, target) }?.second

    /**
     * Asked as a tick is made, answered as its turn comes, the review maybe ended since: whether the pick it goes on may no
     * longer be used ([ReviewHosts.usable]), as only a file says that another IDE signed out or switched here.
     */
    @Synchronized
    fun leaving(): () -> Boolean {
        val g = git; val p = held?.second
        return { g != null && p?.host != null && !ReviewHosts.usable(g, p) }
    }

    /**
     * A pick made again for a call: its host, after asking for the load that recovers the review ([Owed.recover]); no host
     * is the call's failure, and one that finds the account lost loads the review again, so it says so (a stuck keychain loses nothing).
     */
    private fun pickAgain(g: GitClient, target: ReviewTarget): ReviewHost {
        val p = ReviewHosts.fresh(g, target)
        // a sign-in load owed or running already answers whether it is lost
        if (!accountLoadOwed() && ReviewHosts.lostOf(p) != null) reloadAccount()
        return (p.host ?: throw noHost(p.said)).also { owe(Owed(recover = true)) }
    }

    /** A load for a sign-in change waits or runs: the held pick is the one it replaces. */
    private fun accountLoadOwed() = busy.ending == Ending.SIGN_IN || owing

    /** Whether a load is owed to a sign-in change, a failed one waiting for the next step's end included. */
    internal val owing get() = synchronized(owed) { owed.isNotEmpty() }

    /** How many loads ran: the panel reads who reviews again after each. */
    @Volatile var loads = 0; private set

    /**
     * A load owed to a sign-in change ([reloadAccount]), and who hears it. [recover]: asked by a call that picked again
     * ([pickAgain]), so a load that ran meanwhile may have done it. [drop]: a Sign out's, whose old answer is dropped at
     * once, so any load until it runs answers nothing ([reload]).
     */
    private class Owed(val then: (InUse?, Int) -> Unit = { _, _ -> }, val recover: Boolean = false, val drop: Boolean = false)

    /** The loads owed to a sign-in change, run as one once the step holding the review lets go. */
    private val owed = mutableListOf<Owed>()

    /**
     * A failed load's claim and how many loads it left owed: its own end runs nothing, so it waits for the next step's
     * end or a sign-in change owed since (a call's ask joins nothing), never running again at once (guarded by [owed]).
     */
    private var parked: Pair<Busy.Claim, Int>? = null

    /** The one lane the owed loads run on, one at a time, each under the claim it was handed. */
    private val lane = Channel<Busy.Claim>(Channel.UNLIMITED)

    init {
        cs.launch(Dispatchers.IO) {
            for (claim in lane) try { runOwed(claim) } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                // the lane outlives any one load: a throw outside the load's own catch (after its release) frees the review
                thisLogger().error("Owed load failed outside its catch", e); busy.release(claim)
            }
        }
    }

    /**
     * The review loaded again because its sign-in changed (spec/gitlab.md, step 7): a new one, signed out, or a
     * call refused (401); one signed out already stays so. Silent; while another step holds the review it is owed and runs once that step lets go, never
     * dropped. [then] hears on EDT whether it is lost now and how many waiting ticks it sent. [drop]: a Sign out's, the old
     * answer dropped with the owe under the publish lock, so no tick goes on the removed token after it and no load between adopts it.
     */
    fun reloadAccount(drop: Boolean = false, then: (InUse?, Int) -> Unit = { _, _ -> }) = owe(Owed(then, drop = drop))

    private fun owe(load: Owed) {
        // a call's ask joins nothing already owed: the load waiting answers it, a failed one's at the next step's end (spec step 7)
        synchronized(this) { if (load.drop) HostViewed.of(project).drop(); synchronized(owed) { if (load.recover && owed.isNotEmpty()) return; owed += load } }
        // the answer went: its sync line says so now, even while another step holds the review and no load publishes
        if (load.drop) fireChanged()
        busy.claim(Ending.SIGN_IN)?.let(lane::trySend)
    }

    /**
     * A failed thread write, Finish, or Finish's check for new comments loads the review again, lost or as a stand-in:
     * refused (401), or, while not lost, any failure once the held host was refused (a 401 inside it: Finish's undo refused
     * too says "can't tell"). Any other loads nothing, nor any once the review ended (a write still out at Exit): no review
     * is left to load as anyone.
     */
    fun recheck(e: Throwable) { if (isActive && ((e as? CliException)?.refused == true || lost == null && held?.second?.host?.refused == true)) reloadAccount() }

    /** The busy state changed: a load owed to a sign-in change runs as soon as nothing holds the review, a failed one's own end aside. */
    private fun stateChanged(freed: Busy.Claim?) {
        fireChanged()
        if (busy.ending == null && synchronized(owed) { owed.isNotEmpty() && parked?.takeIf { it.first === freed }?.second != owed.size })
            busy.claim(Ending.SIGN_IN)?.let(lane::trySend)
    }

    /** Runs on the lane: every load owed, as one under [claim]. */
    private fun runOwed(claim: Busy.Claim) {
        // taken whole, the catch right after it: anything that throws from here is a failed load, owed again
        val all = synchronized(owed) { owed.toList().also { owed.clear() } }
        var waited = 0
        var skipped = false
        val e = runCatching {
            // nothing owed (another run took it first), or only calls' asks while a load since left the review on a working
            // pick: nothing is left to recover
            if (!runsLoad(all.size, all.all { it.recover }, git?.let { working(it, meta?.target) } != null)) { skipped = true; return@runCatching }
            // dropped under the claim: nothing more goes out on the token that changed, and this load answers as the new pick
            HostViewed.of(project).drop()
            val handed = reload(claim, fresh = true)
            // what the load handed the host, after its list (a tick on a file without a Viewed box there waited for
            // nothing); its Viewed read failed (offline): nothing went out, so the notice names none sent
            waited = sentAfter(handed, HostViewed.of(project).status)
        // a cancellation too (blocking code's, a ProcessCanceledException): rethrown, it would hold the review for good
        }.onFailure { if (it !is CancellationException) thisLogger().warn("Review not loaded again after its sign-in changed", it) }.exceptionOrNull()
        // failed: owed again before the release, so no call or load ever finds nothing owed and its calls still pick again;
        // parked unless a sign-in change was owed meanwhile (a call's ask is none), so its own end runs nothing: the next
        // step's end or a sign-in change owed since runs it; said each time, its words once it loads
        if (e != null) synchronized(owed) { parked = (claim to owed.size + all.size).takeIf { owed.all { it.recover } }; owed.addAll(0, all) }
        val now = lost // this load's own: once released, another step's load may change it before the words are said
        busy.release(claim)
        if (skipped) return
        ApplicationManager.getApplication().invokeLater({
            if (e != null) notifyInReview(project, "Couldn't load the review again",
                "Your account changed, and reading the review ${if (e is CancellationException) "was cancelled" else "failed: ${e.message ?: e.javaClass.simpleName}"}. It loads again when your next step ends.", NotificationType.WARNING)
            else all.forEach { it.then(now, waited) }
        }, project.disposed)
    }

    /**
     * Your Sign out of [g]'s repository, leaving [login], whether it did: written while nothing holds the window, so no
     * review opens as the account in between; never under one. A tick of a review since left, still waiting its turn, stays queued ([HostViewed.drop]).
     */
    private fun signOutHere(g: GitClient, server: String, login: String): Boolean =
        busy.whileFree { !isActive && true.also { ReviewHosts.signOutHere(g, server, login); HostViewed.of(project).drop() } } == true

    /** Your pick of [website] for [g], whether it was made: never under a review, nor while one opens or an account switch is under way, whose list would land after it. */
    fun reviewOn(g: GitClient, website: Website): Boolean = busy.whileFree { !isActive && true.also { ReviewHosts.reviewOn(g, website) } } == true

    /** Your answer to what [g]'s [server] runs, a kind's name or null for none, whether it was taken: as [reviewOn]. */
    fun serverRuns(g: GitClient, server: String, kind: String?): Boolean = busy.whileFree { !isActive && true.also { ReviewHosts.serverRuns(g, server, kind) } } == true

    /** Your pick of where [g], which has no remote, is to be connected, null to choose again, whether it was taken: as [reviewOn]. */
    fun headFor(g: GitClient, to: Destination?): Boolean = busy.whileFree { !isActive && true.also { ReviewHosts.headFor(g, to) } } == true

    /** Connects [g], which has no remote, to [url], found for going [to], whether it did: as [reviewOn]. */
    fun connect(g: GitClient, url: String, to: Destination): Boolean = busy.whileFree { !isActive && true.also { ReviewHosts.connect(g, url, to) } } == true

    /** The "is signed out" balloon while its review stays signed out: it ends with that. */
    @Volatile private var lostWarning: Notification? = null

    /** Reads the password store and gh's own file for who else could go on: off EDT, no call. */
    private fun sayLost(now: InUse) {
        val others = git?.let { ReviewHosts.held(it, now.server, null, null) }.orEmpty().any { !it.login.equals(now.login, ignoreCase = true) }
        lostWarning = notify(project, "${now.login} is signed out", signedOutLine(hostName, others), NotificationType.ERROR, ActionManager.getInstance().getAction(EXIT_REVIEW))
    }

    private fun endLostWarning() { lostWarning?.let { n -> lostWarning = null; ApplicationManager.getApplication().invokeLater(n::expire) } }

    /**
     * Another account was picked for the open review and written (its switch's step): it goes as that one from now on, signed
     * out no more, whatever its load then finds. Its pick only names the account: with no host held, the load and every
     * call pick again.
     */
    @Synchronized
    fun switched() {
        lost = null; endLostWarning()
        held = meta?.target?.key?.let { k -> git?.let { g -> ReviewHosts.current(g)?.let { p ->
            // named by the file just written: a sign-in change since dropped what the pick said, and a load that then fails brings none
            val server = p.host?.server ?: p.server
            k to p.copy(host = null, server = server, remembered = p.remembered ?: server?.let(AccountFile(g)::login))
        } } }
    }

    /**
     * Review [r] as saved with its scope's changes, or why it can't be opened: its file unreadable, empty or gone, or git
     * without its commits. One already on screen stays there: this throws, publishing nothing.
     */
    private fun opened(git: GitClient, r: ActiveReview): Pair<Pair<ReviewMeta, List<FileChange>>?, Unopened?> {
        fun not(e: CliException, why: String, file: Path? = null) = if (isActive) throw e else null to Unopened(r, why, file)
        val unread = couldNot("read")
        val saved = try { ReviewMeta.load(git, r.target.key) } catch (e: CliException) { return not(e, unread, ReviewMeta.fileFor(git, r.target.key)) }
            ?: return not(CliException(unread), unread)
        // git's own words are in the log (runCli)
        return try { (saved to git.changes(saved.range)) to null } catch (e: CliException) { not(e, "Git couldn't read this review's commits") }
    }

    /**
     * Re-reads which review is active and recomputes its changes, for the step holding [by]: only the load on opening and
     * the checkouts of Start, re-scope and Exit, so two never overlap, and one whose claim was since replaced publishes
     * nothing. A load for a sign-in change ([fresh]) picks again; another keeps the review's pick while it is usable; a
     * signed-out review's ([lost]) keeps the pick that found it so, picking nothing. None
     * answers while a Sign out's load is owed, a sign-in's included when the click came after its pick (its ticks wait for
     * it). The queued ticks it handed the host, by the host's list as it answered. A review not open yet, or switching to
     * the account, is reached by no sign-in change of it, so a load picks again, before it publishes, when one since may
     * have ended its pick (spec/gitlab.md, Signing in, step 5). Runs git: off EDT.
     */
    fun reload(by: Busy.Claim, fresh: Boolean = false): Int {
        val git = git ?: project.basePath?.let { runCatching { GitClient.forProject(it) }.getOrNull() }?.also { git = it } ?: return 0
        val review = ReviewLifecycle(git).active()
        val (open, stuck) = review?.let { opened(git, it) } ?: (null to null)
        val read = open?.first
        val changed = open?.second.orEmpty()
        // whose sign-in the review goes on with, picked once and given to the load's calls: a host answering, the account
        // lost, or neither known (a CLI that didn't answer); a branch sends nothing and picks nothing
        val key = read?.target?.takeIf { it.reviewable }?.key
        val out = held?.takeIf { (k, _) -> lost != null && k == key }?.second
        fun again() = out ?: runCatching { ReviewHosts.fresh(git, read?.target) }.getOrNull()
        var since = ReviewHosts.forgetCount() // before the pick: a sign-in change after it may have ended the account picked
        var pick = key?.let { if (fresh || out != null) again() else working(git, read.target) ?: runCatching { ReviewHosts.now(git, read.target) }.getOrNull() }
        var reads = 0
        fun answer() = read?.let { reads++; it to HostViewed.of(project).answer(git, it, changed, pick) }
        var heard = answer()
        // refused (401): picked again and the new pick read, up to 3 such reads a load (the read by name below is one more), so
        // the load never holds a pick it didn't read; past them, a pick says whether the account is lost, else the refused
        // pick stays held and a call or a waiting tick picks again (askIfBack). Every answer goes through it
        fun checked() {
            // or its tool stuck after a 401: another sign-in of the account may work
            while (key != null && (refused(heard?.second?.second) || pick?.host?.refused == true)) {
                val next = again()
                if (next?.host == null || reads >= 3) { if (next?.host == null) pick = next; return }
                pick = next; heard = answer()
            }
        }
        checked()
        // a review going as an account with none remembered remembers it first, gh's by the viewer its Viewed read named
        // (spec step 7): Review Lens's own pick carries what the file names then, so it stays the review's usable pick; a
        // tool's (asked for nobody, or a stand-in) is picked again by name and Viewed read on it, so nothing goes on a
        // nameless token
        fun named() = pick?.inUse(emptyList(), viewer = heard?.second?.second?.viewer)?.takeIf { pick?.remembered == null && busy.holds(by) }?.let { u ->
            ReviewHosts.remember(git, u.server, u.login, pick?.via)
            if (pick?.cli == null) pick = pick?.copy(remembered = AccountFile(git).login(u.server)) else { pick = again(); heard = answer(); checked() }
        }
        named()
        val tracked = if (read != null) git.trackedFiles() else emptyList()
        // published under update()'s lock, from the file as it is then, so a tick saved meanwhile stays on screen; what is
        // still queued joins the tick line under the same lock, so a tick made from now on queues behind it, as clicked
        var handed = 0
        var nowLost: InUse? = null
        /** Publishes the load; false, publishing nothing, when a sign-in change since the pick may have ended it. */
        fun publish(): Boolean = synchronized(this) {
            if (!busy.holds(by)) return true
            // not open yet: any change since; open: one that ended this pick's account (a switch's), never another's, which
            // leaves it working
            if (key != null && if (isActive) pick?.let { ReviewHosts.endedSince(since, it) } == true else ReviewHosts.forgetCount() != since) return false
            val lostNow = pick?.let(ReviewHosts::lostOf)
            // a review that ended reads as ended before its files go: a redraw in between never takes them for out of scope
            if (heard == null) meta = null
            changes = changed
            trackedFiles = tracked
            // every load answers for the review it publishes, none once it ended: a tick still out for one gone answers
            // nobody; a load while a Sign out's is owed answers nothing: the Sign out dropped that answer, and its own load
            // picks again, so no tick goes on the removed token
            val waits = synchronized(owed) { owed.any { it.drop } }
            HostViewed.of(project).adopt(heard?.second?.second?.takeIf { !waits }?.let { heard(it, lostNow) } ?: HostViewed.View(null, null, HostViewed.Status.LOCAL),
                fresh = review?.target?.key != active?.target?.key)
            active = review
            unopened = stuck
            // a file that can't take it keeps nothing back: the review shows, Exit works, and the next save has it
            meta = heard?.let { (read, answer) -> try { ReviewMeta.foldIn(git, read, answer.first) } catch (e: CliException) {
                ReviewMeta.owe(git, read.target.key) { if (it == read) answer.first else it }
                runCatching { ReviewMeta.load(git, read.target.key) }.getOrNull() ?: answer.first // a draft saved meanwhile is newer, and stays
            } }
            // another failure (offline) keeps what was known
            val (kept, said) = lostAfterLoad(lost, read?.target?.reviewable, lostNow, pick?.host != null)
            lost = kept
            // the review ended (Exit): the warning goes with its loss
            if (kept == null) endLostWarning()
            held = key?.let { k -> pick?.let { k to it } }
            loads++
            meta?.let(HostViewed.of(project)::sendable)?.takeIf { it.isNotEmpty() }?.let { handed = it.size; send(it) }
            nowLost = said
            true
        }
        while (!publish()) {
            since = ReviewHosts.forgetCount(); reads = 0
            pick = again(); heard = answer(); checked(); named()
        }
        if (!busy.holds(by)) return 0 // replaced meanwhile: it published nothing
        // the load's own threads read goes on the load's pick, never picking again
        HostThreads.of(project).load { ReviewHosts.forReview(git, pick, read?.target ?: throw CliException("No review in progress")) }
        fireChanged()
        nowLost?.let(::sayLost)
        return handed
    }

    fun relativePath(file: VirtualFile): String? = git?.within(file.path)

    fun changeFor(file: VirtualFile): FileChange? = relativePath(file)?.let { path -> changes.find { it.path == path } }

    fun badge(change: FileChange): Badge = badgeOf(meta?.reviewed.orEmpty(), change)

    fun reviewedCount() = changes.count { badge(it) == Badge.REVIEWED }

    /** Unreviewed files under [dir] ("" = the whole repository), for folder badges. */
    fun pendingUnder(dir: String) = changes.count { (dir.isEmpty() || it.path.startsWith("$dir/")) && badge(it) != Badge.REVIEWED }

    @Synchronized
    fun toggleReviewed(change: FileChange) = setReviewed(listOf(change), badge(change) != Badge.REVIEWED)

    /** A folder's box: ticks its [files] (the ones directly in it), or unticks them all when all are viewed ([folderTick]). */
    @Synchronized
    fun toggleFolder(files: List<FileChange>) = folderTick(files, meta?.reviewed.orEmpty()).let { (changed, viewed) -> setReviewed(changed, viewed) }

    /** Marks [files] viewed, or un-marks them, here at once; the ones the host lists go there in one call in the background. Callers hold the lock. */
    private fun setReviewed(files: List<FileChange>, viewed: Boolean) {
        val current = meta ?: return
        // A PR tick is queued even when the host is unreachable now, so the next load sends it instead of erasing it.
        val sent = files.filter { HostViewed.of(project).sends(current, it) }.associate { it.path to viewed }
        val saved = updateOrSay("Viewed isn't saved") { m ->
            m.copy(reviewed = if (viewed) m.reviewed + files.associate { it.path to it.newBlob } else m.reviewed - files.map { it.path }.toSet(),
                unsent = if (sent.isEmpty()) m.unsent else m.unsent.orEmpty() + sent)
        }
        if (!saved) return
        // the last tick is the moment to finish: say so once, with the way to do it
        if (viewed && current.target.reviewable && reviewedCount() == changes.size) notify(project, "All ${changes.size} files viewed",
            "Finish the review to post a verdict, or mark it reviewed without posting.", NotificationType.INFORMATION,
            ActionManager.getInstance().getAction(FINISH_REVIEW))
        if (sent.isNotEmpty()) send(sent)
        askIfBack(sent)
    }

    /** A check of the account in flight ([askIfBack]): one at a time, as a gh stuck on a prompt waits 10 s per pick. */
    private val asking = AtomicBoolean()

    /**
     * A tick that waits because the review's held pick was refused (a load that ended on a 401), or that pick has no host
     * (a keychain or tool that couldn't be asked), asks once, on its own thread, whether the account works again: a pick
     * that answers loads the review again ([pickAgain]), which sends what waited. A signed-out review ([lost]) asks nobody.
     */
    private fun askIfBack(sent: Map<String, Boolean>) {
        val g = git ?: return
        val target = meta?.target ?: return
        if (!asksIfBack(lost, sent, asking.get(), held?.second?.let { it.host?.refused != false } == true) || !asking.compareAndSet(false, true)) return
        ApplicationManager.getApplication().executeOnPooledThread { try { runCatching { pickAgain(g, target) } } finally { asking.set(false) } }
    }

    /**
     * Before the account is switched (spec/gitlab.md, Signing in, step 7): the old account's answer dropped, so nothing
     * more goes out as it, then the ticks queued to be sent as the new one. The open review carries file by file what the
     * old account marks viewed on the host at its version now, read through the dropped answer ([HostViewed.viewedOnHost]:
     * a push since leaves a changed file out, a tick unconfirmed at the drop stays queued; with none, through the review's
     * pick); when that couldn't be read, it takes the saved reviews' rule: every saved review whose scope ends at its head
     * in [heads] ([ReviewMeta.carryAll]). The [same] account through its other sign-in is only dropped: the host knows what
     * it viewed, and a file you unticked there since would be ticked again.
     * Only for the switch holding [by]. The tick lock is held for the drop only: the read and the carry run the network
     * and git, and a tick on the EDT must never wait on them ([ReviewMeta.change] keeps the files' writes in order).
     */
    fun carry(by: Busy.Claim, git: GitClient, heads: Map<String, String>, same: Boolean = false) {
        val viewed = HostViewed.of(project)
        val (dropped, open) = synchronized(this) {
            if (!busy.holds(by)) return
            viewed.drop() to meta?.let { it to changes }
        }
        if (same) return
        // no answer to drop (a Sign out dropped it already, or the load's read failed): read as the old account through the
        // review's usable pick, which sends nothing; none (lost, refused), or a repository it can't name, leaves the saved rule
        val read = dropped?.sync ?: open?.let { (saved, _) -> runCatching { ReviewHosts.forReview(git, working(git, saved.target), saved.target).viewed }.getOrNull() }
        val old = open?.let { (saved, _) -> read?.let { viewed.viewedOnHost(it, saved) } }
        val carried = open?.takeIf { old != null }
        carried?.let { (saved, scope) -> ReviewMeta.change(git, saved.target.key) { (it ?: saved).carried(scope, only = old) } }
        ReviewMeta.carryAll(git, heads - setOfNotNull(carried?.first?.target?.key), git.originUrl()?.let(::remotePath))
    }

    /** [ticks] to the host through the one tick line ([HostViewed.send]); its answer confirms them, in the review they are for. */
    private fun send(ticks: Map<String, Boolean>) {
        val key = meta?.target?.key ?: return
        HostViewed.of(project).send(ticks) { took -> took?.let { confirmSent(key, it) }; fireChanged() }
        // the panel says "Sending…" once the call has waited this long: redraw then
        AppExecutorUtil.getAppScheduledExecutorService().schedule({ if (HostViewed.of(project).waiting() > 0) fireChanged() }, HostViewed.SHOW_SENDING_MS, TimeUnit.MILLISECONDS)
    }

    /** The host took [sent], ticks of review [key] ([confirmedIn]). */
    @Synchronized
    private fun confirmSent(key: String, sent: Map<String, Boolean>) {
        runCatching { updateHappened { confirmedIn(it, key, sent) } }.onFailure { thisLogger().warn("A sent tick's answer not saved", it) }
    }

    /** Every change to the saved review: written at once (it survives exit and a crash), then the editor and panel redraw; false when no review is loaded. */
    @Synchronized
    fun update(change: (ReviewMeta) -> ReviewMeta): Boolean {
        val current = meta ?: return false
        // built on what the file holds now, so a change saved meanwhile by a re-scope or a load is kept; published under
        // the lock reload() publishes under
        meta = ReviewMeta.change(git!!, current.target.key) { change(it ?: current) }
        fireChanged()
        return true
    }

    /** The commit this window shows, checked out at its last load: what its comments are placed on, whatever another IDE on this folder picked since. */
    val scopeEnd: String? get() = active?.head ?: meta?.range?.to

    /** [update] for what happened already (a Finish posted): a file that can't be saved throws, the change kept all the same ([ReviewMeta.owe]). */
    @Synchronized
    fun updateHappened(change: (ReviewMeta) -> ReviewMeta) {
        try { update(change) } catch (e: CliException) {
            meta = meta?.let(change)?.also { ReviewMeta.owe(git!!, it.target.key, change) }
            fireChanged()
            throw e
        }
    }

    /** [update] from a click: a file that can't be saved changes nothing and is said, titled [unsaved] and ended by [more]. */
    fun updateOrSay(unsaved: String, more: String = "", change: (ReviewMeta) -> ReviewMeta): Boolean = try { update(change) } catch (e: CliException) {
        notifyInReview(project, unsaved, "${e.message}.$more", NotificationType.WARNING)
        false
    }

    /** The file before [before] in path order, wrapping around. */
    fun previous(before: String?): FileChange? = changes.getOrNull(previousIndex(changes.size, changes.indexOfFirst { it.path == before }))

    /** The first file after [after] (in path order, wrapping around) that is not reviewed yet. */
    fun nextUnreviewed(after: String?): FileChange? {
        val start = changes.indexOfFirst { it.path == after } + 1
        return (changes.drop(start) + changes.take(start)).firstOrNull { badge(it) != Badge.REVIEWED && it.path != after }
    }

    fun onChanged(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private fun fireChanged() = ApplicationManager.getApplication().invokeLater({
        listeners.forEach { it() }
        EditorNotifications.getInstance(project).updateAllNotifications()
        ProjectView.getInstance(project).refresh()
    }, project.disposed)

    companion object {
        fun of(project: Project): ReviewService = project.service()

        private fun openProjects() = ProjectManager.getInstance().openProjects.filter { !it.isDisposed }

        /** How a Sign out ended: it [waits] for this window's review (false) or one still opening here (true), nothing changed; or it is done, [last] when the account's sign-in left the IDE too, [kept] why it couldn't, [unread] why nobody could tell if it should, so nothing was removed. */
        data class SignedOut(val waits: Boolean? = null, val last: Boolean = false, val kept: String? = null, val unread: String? = null)

        /**
         * What a Sign out clicked in [here]'s window waits for (spec/gitlab.md, step 5): its review (false), or one still opening
         * (true); null when nothing holds it, an account switch included, which refuses the click ([signedOut]). Another repository's review never does. Read at the menu and
         * again at the click.
         */
        fun signOutWaits(here: Project): Boolean? = of(here).let { r -> synchronized(r) { holdsSignOut(r.isActive, r.ending, here = true, goesAs = true) } }

        /**
         * Whether another window than [here]'s keeps [login]'s sign-in on [server] in the IDE, though no repository's file names
         * it: a review as it, or one still opening or switching account, whose account isn't known yet.
         */
        private fun usedElsewhere(here: Project, server: String, login: String): Boolean =
            (openProjects() - here).any { p -> of(p).let { r -> synchronized(r) { holdsSignOut(r.isActive, r.ending, here = false, r.goesAs(server, login)) } } != null }

        /**
         * Whether a window holds a Sign out, or the sign-in it would take out of the IDE, and by a review still opening or switching account (true), whose account isn't
         * known yet, or an open one (false): any in the window clicked in ([here]), as Sign out is for the list, in another
         * only one that [goesAs] it.
         */
        internal fun holdsSignOut(active: Boolean, ending: Ending?, here: Boolean, goesAs: Boolean): Boolean? = when {
            active && (here || goesAs) -> false
            active -> true.takeIf { ending == Ending.ACCOUNT }
            else -> true.takeIf { ending == Ending.LOADING || ending == Ending.SWITCHING || !here && ending == Ending.ACCOUNT }
        }

        /**
         * Your Sign out of [git]'s repository in [here]'s window, leaving [login] on [server] (spec/gitlab.md, step 5): refused
         * while a review holds it ([signOutWaits]); else this repository only, and when it was the [last] to use Review Lens's
         * own sign-in of the account, and no window goes as it, [remove] takes that out of the IDE ([removed]). Throws only
         * with nothing changed: once the repository is signed out, what fails after it is told ([SignedOut.unread], [SignedOut.kept]). Off EDT.
         */
        fun signedOut(here: Project, git: GitClient, server: String, login: String, last: () -> Boolean = { ReviewHosts.lastUse(git, server, login) },
                      remove: () -> Boolean = { ReviewHosts.signOut(server, login) }): SignedOut {
            if (!of(here).signOutHere(git, server, login)) return SignedOut(waits = signOutWaits(here) ?: true)
            val alone = runCatching(last).onFailure { thisLogger().warn("A Sign out couldn't tell who else uses the account", it) }.getOrElse { return SignedOut(unread = it.message ?: it.javaClass.simpleName) }
            return runCatching {
                if (!alone || usedElsewhere(here, server, login)) return SignedOut()
                removed(server, login, remove)
            }.onFailure { thisLogger().warn("A sign-in stayed in the IDE", it) }
                .fold({ SignedOut(last = true) }, { SignedOut(kept = it.message ?: it.javaClass.simpleName) })
        }

        /**
         * "Remove it" for an account just connected (spec/gitlab.md, step 7): out of the IDE, unless a repository or another
         * window than [here]'s uses it (false). Off EDT.
         */
        fun removeUnused(here: Project, server: String, login: String): Boolean {
            if (ReviewHosts.inUseAnywhere(server, login) || usedElsewhere(here, server, login)) return false
            removed(server, login) { ReviewHosts.signOut(server, login) }
            return true
        }

        /**
         * [login]'s sign-in on [server] taken by [remove], whether the store held it: the cache's picks naming it go, so the
         * list and Start pick again, and a review that opened as it meanwhile loads again (owed while a step holds it), its
         * Viewed answer dropped at once so no tick goes on the removed token after it. One that fails partway may have taken
         * the sign-in already: forgotten and loaded again all the same, its failure going on to the caller.
         * A review still starting or restored (not open yet) picks again by itself before it opens ([reload]).
         */
        internal fun removed(server: String, login: String, remove: () -> Boolean): Boolean {
            val removed = runCatching(remove)
            // forgotten before the open reviews are read: one opening now either is among them, or sees the count moved and picks again
            ReviewHosts.forgetPicksNaming(server, login)
            if (removed.getOrElse { true }) reviewsGoingAs(server, login).forEach { p ->
                // remembered when nothing is (spec step 7), from the review, never through the pick cache: its next pick asks gh
                // or glab for it by name, never whoever they hold
                of(p).let { r -> r.takeIf { it.namedAs(server, login) }?.git?.let { ReviewHosts.remember(it, server, login, r.account?.via) }; r.reloadAccount(drop = true) }
            }
            return removed.getOrThrow()
        }

        /** The open projects whose review goes as [login] on [server] ([goesAs]), read under the lock a load opens one under. */
        fun reviewsGoingAs(server: String, login: String) = openProjects().filter { p -> of(p).let { synchronized(it) { it.isActive && it.goesAs(server, login) } } }

        /**
         * [login] on [server] signed in, asked for or not (the mismatch card's): every open review whose pick names it, or a
         * stand-in for it, loads again as the new sign-in, one signed out of it staying so ([reload]); [then] hears each load.
         * A review going as another account is untouched: the IDE keeps both. The reviews loading as [login].
         */
        fun signInChanged(server: String, login: String, then: (Project, lost: Boolean, waited: Int) -> Unit = { _, _, _ -> }): List<Project> {
            ReviewHosts.forgetPicksNaming(server, login)
            return reviewsGoingAs(server, login).onEach { p -> of(p).reloadAccount { lost, waited -> then(p, lost != null, waited) } }
        }

        /** Whether a run of [owed] loads loads the review: nothing owed runs nothing, nor do only calls' asks ([recoverOnly]) while the held pick is [working]. */
        internal fun runsLoad(owed: Int, recoverOnly: Boolean, working: Boolean): Boolean = owed > 0 && !(recoverOnly && working)

        /** Whether a tick asks if the account works again: its pick [refused] or with no host, never signed out ([lost]); a tick [sent] that waits for it, no ask in flight. */
        internal fun asksIfBack(lost: InUse?, sent: Map<String, Boolean>, asking: Boolean, refused: Boolean = false): Boolean =
            lost == null && refused && sent.isNotEmpty() && !asking

        /** The signed-out balloon's words, naming the switch too while [others] could go on. */
        internal fun signedOutLine(host: String, others: Boolean) = "Keep reviewing: your work is kept on this laptop, but nothing is sent to $host. " +
            if (others) "To continue, switch account at the top of the Review panel, or exit and sign in." else "Exit and sign in to continue."

        /** Ticks said sent after a sign-in change: the [waited] ones, only when the load took the host's answer ([HostViewed.Status.HOST]). */
        internal fun sentAfter(waited: Int, status: HostViewed.Status): Int = if (status == HostViewed.Status.HOST) waited else 0

        /** Whether the load's Viewed read was refused (401): its pick's token is done. */
        internal fun refused(view: HostViewed.View?): Boolean = (view?.failure?.error as? CliException)?.refused == true

        /** What the load heard, kept: a failure that was the sign-in lost ([lostNow]) is no balloon, its ticks wait. */
        internal fun heard(view: HostViewed.View, lostNow: InUse?): HostViewed.View =
            if (lostNow != null && view.failure != null) view.copy(status = HostViewed.Status.LOCAL, failure = null) else view

        /**
         * The lost sign-in after a load ([reviewable] null: no review; false: a branch, which sends nothing and is never
         * lost), from its pick: [lostNow] the account it lost, said when it is new;
         * none when its pick has a host ([hosted]); otherwise (a CLI that didn't answer) what was known. And the one to say.
         */
        internal fun lostAfterLoad(before: InUse?, reviewable: Boolean?, lostNow: InUse?, hosted: Boolean): Pair<InUse?, InUse?> = when {
            reviewable != true -> null to null
            lostNow != null -> lostNow to lostNow.takeIf { !it.login.equals(before?.login, ignoreCase = true) }
            hosted -> null to null
            else -> before to null
        }
    }
}

/**
 * The one busy state. A step [claim]s it and only that claim releases it or hands it on, so an older step's end (an
 * Exit finishing after a new Start began) never clears a newer one's. [changed] runs on every change, hearing the claim a release freed.
 */
class Busy(private val changed: (freed: Claim?) -> Unit) {
    /** A step's hold on the state: a token, so only [hand] and [release] change what it holds. */
    class Claim

    private var held: Claim? = null
    @Volatile var ending: ReviewService.Ending? = null; private set

    /** The busy state for [ending], or null when another step holds it, which [refused] hears as it was then. */
    fun claim(ending: ReviewService.Ending, refused: (ReviewService.Ending) -> Unit = {}): Claim? {
        // decided under the lock, said outside it: neither callback runs while holding it
        val mine = Claim()
        val holder = synchronized(this) { this.ending ?: run { this.ending = ending; held = mine; null } }
        if (holder != null) { refused(holder); return null }
        changed(null)
        return mine
    }

    /** [claim] now does [ending] (Finish's posting becomes its exit), while it still holds the state. */
    fun hand(claim: Claim, ending: ReviewService.Ending) {
        if (synchronized(this) { (held === claim).also { if (it) this.ending = ending } }) changed(null)
    }

    /** [run]'s answer, no step able to claim the state meanwhile (keep it short: a claim waits for it); null, not run, while one holds it. */
    @Synchronized
    fun <T> whileFree(run: () -> T): T? = if (ending == null) run() else null

    /** Whether [claim] still holds the state. */
    @Synchronized
    fun holds(claim: Claim) = held === claim

    /** Frees the state, if [claim] still holds it. */
    fun release(claim: Claim) {
        if (synchronized(this) { (held === claim).also { if (it) { held = null; ending = null } } }) changed(claim)
    }
}
