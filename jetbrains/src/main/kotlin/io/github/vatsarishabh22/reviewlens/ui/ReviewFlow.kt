package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationsManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.components.serviceIfCreated
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.services.*
import javax.swing.Timer

/**
 * Runs [work] off EDT with a progress bar, then [then] on EDT; failures surface as an error balloon, never a dialog,
 * and [failed] lets the caller put its UI back. Neither runs once [current] says what the work was for is gone (the
 * reviewer moved to another PR or review meanwhile), so an answer never lands on what is on screen now. Every caller
 * says what its work belongs to: `{ true }` only for work that must finish whatever happens (posting, exiting).
 * [inReview]: the work is about the review under way, so its failure is a [ReviewNotice] and Exit expires it.
 */
fun <T> background(project: Project, title: String, work: () -> T, current: () -> Boolean, failed: () -> Unit = {}, inReview: Boolean = false, then: (T) -> Unit = {}) {
    // not cancellable: no work here checks the indicator, so a cancel would only drop a result that still happened
    object : Task.Backgroundable(project, title, false) {
        private var result: Result<T>? = null
        override fun run(indicator: ProgressIndicator) {
            result = runCatching(work)
        }
        override fun onSuccess() {
            if (!current()) return
            result!!.onSuccess(then).onFailure {
                if (inReview) notifyInReview(project, "$title failed", it.message.orEmpty(), NotificationType.ERROR)
                else notify(project, "$title failed", it.message.orEmpty(), NotificationType.ERROR)
                failed()
            }
        }
    }.queue()
}

/** The busy state for [step], doing [ending]; null when refused, said with what held it at that moment. */
private fun claimed(project: Project, ending: ReviewService.Ending, step: String): Busy.Claim? =
    ReviewService.of(project).busy.claim(ending) { sayBusy(project, it, step) }

/**
 * Parks the reviewer's work, checks the PR out here, and opens the first file to review, or the one whose
 * comment was being typed when this review last ended.
 * [progress] hears each stage on EDT; [failed] runs after the error balloon.
 */
fun beginReview(
    project: Project, session: ReviewSession, loaded: LoadedTarget, range: ScopeRange, label: String,
    progress: (StartStep) -> Unit = {}, failed: () -> Unit = {},
) {
    val service = ReviewService.of(project)
    val wasActive = service.isActive
    // Finish, Exit and another re-scope wait for this one: the checkout and the saved review change under it. Busy with
    // one of them already: refused, and the caller hears it
    val claim = claimed(project, ReviewService.Ending.SWITCHING, "Start review") ?: return failed()
    if (!wasActive) service.rememberOpenTabs()
    val onEdt = { step: StartStep -> ApplicationManager.getApplication().invokeLater({ progress(step) }, project.disposed) }
    // always current: nothing else can run on the review until it releases its claim
    background(project, "Starting review of ${loaded.target.label}", {
        session.begin(loaded, range, label, onEdt).also { afterCheckout(project, session.git, claim) }
    }, current = { true }, failed = { service.busy.release(claim); failed() }, inReview = wasActive) { review -> // a re-scope's failure is the review's
        service.busy.release(claim)
        refreshViews(project)
        ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.activate(null)
        service.unopened?.let { return@background sayUnopened(project, it) }
        if (wasActive || !CommentInlays.of(project).openWaiting()) service.nextUnreviewed(null)?.let { openChange(project, it) }
        if (wasActive) return@background
        // left signed out and now back on the scope it had: that all of it is back is the news
        val back = service.leftSignedOut == review.target.key to range
        service.leftSignedOut = null
        notify(project, if (back) "Picked up where you left off" else "Reviewing ${review.target.label}",
            (if (back) "Your viewed files, comments, summary and picked commits are back. " else "") +
                if (review.stashMessage != null) "Your changes on ${review.originalRef} are parked. Exit review brings them back."
                else "Read-only. Exit review takes you back to ${review.originalRef}.", NotificationType.INFORMATION, ActionManager.getInstance().getAction(EXIT_REVIEW))
    }
}

/**
 * Ends the review with [verdict] posted to GitHub as one review, or with nothing posted (null: Mark as reviewed), then
 * exits and shows the PR list for the next one. On a refusal the comments stay drafts and the review stays open.
 */
fun finishReview(project: Project, summary: String, verdict: Verdict?, failed: (String) -> Unit) {
    val service = ReviewService.of(project)
    val finished = service.meta?.target?.takeIf { it.prNumber != null } ?: return
    val claim = claimed(project, ReviewService.Ending.POSTING, "Finish review") ?: return
    if (verdict == null) return ReviewDrafts.of(project).forgetDoubt().let { endReview(project, claim, finished, "Marked as reviewed. Nothing was posted to ${service.hostName}.") }
    // the host's refusal is the popup's to say, where the click was: caught here, so no second balloon says it too
    // a refusal may be the sign-in lost (a 401 no renewal replaced): the review then says so, its row and Finish ask
    background(project, "Posting your review", { runCatching { ReviewDrafts.of(project).submit(summary, verdict) }.onFailure(service::recheck) }, current = { true }) { result ->
        result.onSuccess { sent ->
            endReview(project, claim, finished, "${verdict.posted} on ${service.hostName}${if (sent.isEmpty()) "" else " with $sent"}.")
        }.onFailure { service.busy.release(claim); failed("${it.message}. Your comments are kept as drafts.") }
    }
}


/** A tick from the file's own tab (⌥R, its Viewed button) moves on and closes the tab, unless it was yours or holds a comment. */
fun viewedFromFile(project: Project, change: FileChange, file: VirtualFile?) {
    val service = ReviewService.of(project)
    val ticking = service.badge(change) != Badge.REVIEWED
    service.toggleReviewed(change)
    if (!ticking || service.badge(change) != Badge.REVIEWED) return // an untick, saved or not, or a tick that couldn't be
    service.nextUnreviewed(change.path)?.let { openChange(project, it) }
    if (file != null && file.url !in service.openBefore && !CommentInlays.of(project).holdsText(change.path)) FileEditorManager.getInstance(project).closeFile(file)
}

/**
 * "Reviewing as" → [login] through [via] (null: any sign-in of it; spec/gitlab.md, Signing in, step 7): the list is read as [login] (one pick), and nothing
 * moves unless it lists the repository as [login], and an open review's own repository too when it is another (a fork's
 * parent: [seesReview]), said in the host's words, still as before; then the ticks
 * are queued for it, the account written with that pick and an open review loaded again as it, under one claim. [done]
 * hears on EDT the list read as [login] once it switched (the panel shows it, no second read), else null. [noSignIn] runs, with
 * that list, in place of the refusal's balloon when no sign-in of [login] works and Review Lens can make one; [onRefused] in place of any refusal's. The account it
 * goes as already, through its other sign-in: nothing is queued, as the host knows what that account viewed.
 */
fun switchAccount(project: Project, git: GitClient, login: String, via: String?, from: String?, noSignIn: ((Listing) -> Unit)? = null, onRefused: ((String) -> Unit)? = null, done: (Listing?) -> Unit): Boolean {
    val service = ReviewService.of(project)
    // saved reviews are written and an open one loaded again as the new account: Start, Finish and Exit wait, and the
    // switch waits for them, from the list too
    // refused (another step under way): its balloon says so, and nothing here touches the row that step left
    val claim = claimed(project, ReviewService.Ending.ACCOUNT, "\"Reviewing as\"") ?: return false
    val reviewing = service.isActive
    var reloaded: Throwable? = null
    var changed = false // the account's other sign-in, picked in the menu
    background(project, "Switching to $login", {
        var pick: Pick? = null
        var listing: Listing? = null
        val since = ReviewHosts.forgetCount()
        val refused = switchSteps(
            // picked on each load: a 401 on Review Lens's own token loads once more on a fresh pick, which tells gone from renewed
            { ReviewTargets(git, { ReviewHosts.pickAs(git, login, via).also { pick = it } }, remember = { _, _, _ -> }).list().also { listing = it }.let { it.refusal(login, via) ?: otherSignIn(pick, login, via) }
                ?: service.meta?.takeIf { reviewing }?.let { meta -> pick?.host?.let { seesReview(git, it, meta.target, listing?.listed, login) } } },
            {
                val server = pick!!.let { it.host?.server ?: it.server!! }
                val same = ReviewHosts.goesAs(git, server, login) && (service.account == null || service.goesAs(server, login))
                changed = same && via != null && ReviewHosts.viaInUse(git, server, login, service.account) != via
                service.carry(claim, git, listing!!.heads, same)
            },
            { ReviewHosts.switchTo(git, pick!!, since, via); if (reviewing) service.switched() },
            // switched once written: a load that fails after it is said on its own, the review going on as the new account
            { if (reviewing) runCatching { service.reload(claim) }.onFailure { reloaded = it } })
        refused to listing
    }, current = { true }, failed = { service.busy.release(claim); done(null) }, inReview = reviewing) { (refused, listing) -> // in a review, said as its refusals are
        service.busy.release(claim)
        if (refused != null && noSignIn != null && listing?.signIn != null) noSignIn(listing)
        else if (refused != null && onRefused != null) onRefused(refused.trimEnd('.'))
        else refused?.let { notifyInReview(project, "Not switched to $login", "${it.trimEnd('.')}.${from?.takeIf { service.lost == null }?.let { f -> " Still reviewing as $f." }.orEmpty()}", NotificationType.WARNING) }
        // picked in the menu: the row names only the account, so nothing else shows what changed
        if (refused == null && changed) notify(project, "$login now goes through $via here", "Remembered for this repository. Nothing else changes.")
        reloaded?.let { notifyInReview(project, "Reviewing as $login", "The review couldn't be loaded again: ${it.message.orEmpty().trimEnd('.')}. Exit and resume it to load it as $login.", NotificationType.WARNING) }
        done(listing.takeIf { refused == null })
    }
    return true
}

/** Why [pick], made as [login] through [via], isn't it, the account's other sign-in standing in: the one picked couldn't be asked, in its own words, or gave no token. */
internal fun otherSignIn(pick: Pick?, login: String, via: String?): String? =
    if (via != null && pick?.host != null && pick.via != via) pick.why ?: "$via has no working sign-in for $login" else null

/**
 * The switch's steps in their one order: nothing after a [refusal]; the ticks queued ([carry]) before the account is
 * written ([write]), so a stop between the two loses none; then the [reload], whether they worked or not. The
 * refusal, or null once switched.
 */
internal fun switchSteps(refusal: () -> String?, carry: () -> Unit, write: () -> Unit, reload: () -> Unit): String? =
    // loaded again even when the carry or the write fails: the carry drops the old account's answer, only a load brings one back
    refusal() ?: run { try { carry(); write() } finally { reload() }; null }

/**
 * Why [host], picked as [login], can't see [target]'s repository, read before anything moves (the carry drops the old
 * account's answer); null when it can. The list already read [listed]; another (a fork's parent) costs one read.
 */
internal fun seesReview(git: GitClient, host: ReviewHost, target: ReviewTarget, listed: String?, login: String): String? {
    val on = try { ReviewHosts.onRepositoryOf(git, host, target) } catch (e: CliException) { return e.message }
    if (on.repository.equals(listed, ignoreCase = true)) return null
    val read = try { on.openPullRequests() } catch (e: Exception) { return "${host.name} didn't show ${on.repository} to $login: ${e.message.orEmpty().trimEnd('.')}" }
    return if (read.viewer.equals(login, ignoreCase = true)) null else "${host.name} read ${on.repository} as ${read.viewer ?: "no account"}, not $login"
}

/** Goes back to the reviewer's branch and restores their parked work; the review can be resumed later. */
fun exitReview(project: Project) {
    val service = ReviewService.of(project)
    val claim = claimed(project, ReviewService.Ending.EXITING, "Exit") ?: return
    val total = service.changes.size
    endReview(project, claim, null, if (allViewed(service.reviewedCount(), total)) "All $total files reviewed." else "")
}

/**
 * The one way a review ends: back to the original branch, parked work restored, `active.json` gone, under [claim]
 * (Exit's, or Finish's handed on) until its own completion. [finished] is the PR a Finish ended (null for Exit): it
 * titles the balloon instead of "Back on <branch>" and offers the next PR of its stack; [said] leads the message.
 */
private fun endReview(project: Project, claim: Busy.Claim, finished: ReviewTarget?, said: String) {
    val service = ReviewService.of(project)
    val git = service.git
    val branch = service.active?.originalRef
    if (git == null || branch == null) return service.busy.release(claim) // nothing to exit
    service.busy.hand(claim, ReviewService.Ending.EXITING)
    closeFinishReview(project) // once handed on: while it posts, the popup stays
    val meta = service.meta
    val out = service.lost
    // ticks on functions this scope no longer changes go now (kept across re-scopes until Exit); unknown until searched.
    // A failed save loses only those ticks, never the exit
    runCatching { project.serviceIfCreated<ImpactService>()?.functions()?.let { keys -> service.update { it.keepChecked(keys) } } }
        .onFailure { logger<ReviewService>().warn("Impact ticks not trimmed at exit", it) }
    background(project, "Exiting review", {
        ReviewLifecycle(git).exit().also { afterCheckout(project, git, claim) }
    }, current = { true }, failed = { service.busy.release(claim) }) { exited ->
        service.busy.release(claim)
        refreshViews(project)
        CommentInlays.of(project).letGo() // saves the comment being typed, before what was kept is said
        if (out != null) service.leftSignedOut = meta?.let { it.target.key to it.range }
        val drafts = keptText(meta?.drafts.orEmpty(), unfinished = runCatching { meta?.let { ReviewMeta.load(git, it.target.key) }?.typing }.getOrNull().orEmpty().size)
        NotificationsManager.getNotificationsManager().getNotificationsOfType(Notification::class.java, project)
            .filter(::endsWithReview).forEach(Notification::expire)
        val title = finished?.let { "Finished ${it.ref}" } ?: "Back on $branch"
        val lead = if (said.isEmpty()) "" else "$said "
        exited.changedStash?.let { stash ->
            val files = exited.changedDuringReview.joinToString(", ")
            notify(project, "Changed during the review", "$files changed while you reviewed (the IDE rewrites its settings). Kept in the stash \"$stash\", not applied.", NotificationType.WARNING)
        }
        var told = false
        // [works]: whether the list knows the account this review was signed out of works again; null when it can't say
        fun say(nextPr: ListedTarget?, works: Boolean? = null) {
            if (told) return
            told = true
            val kept = drafts + if (out == null || finished != null) "" else " " + keptReview(meta?.target?.ref ?: "this one", out.login, works)
            val next = listOfNotNull(nextPr?.let { nextAction(project, it) }).toTypedArray()
            when (exited.restored) {
                Restored.RESTORED -> notify(project, title, "${lead}Your parked changes are restored.$kept", NotificationType.INFORMATION, *next)
                Restored.NOTHING_TO_RESTORE -> notify(project, title, "${lead}Nothing was parked, so nothing to restore.$kept", NotificationType.INFORMATION, *next)
                Restored.KEPT_IN_STASH -> notify(project, "$title: your changes need a hand", "${lead}Your parked changes didn't apply cleanly, so they are still safe in the stash \"review-lens: parked from $branch…\". Resolve the conflicts, or run git stash pop.$kept", NotificationType.WARNING)
                Restored.STASH_MISSING -> notify(project, title, "${lead}The parked stash was not found; it may have been popped by hand.$kept", NotificationType.WARNING, *next)
            }
        }
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)
        val toList = finished != null || out != null // a finish, or a review left to sign in, brings the PR list forward
        if (!toList || toolWindow == null || exited.restored == Restored.KEPT_IN_STASH) {
            if (toList) toolWindow?.activate(null) // whatever it says
            return@background say(null)
        }
        // said once the list ending the review loads is in (about a second), so a stacked PR's next one comes from today's
        // list, even after a restart that never showed it, and it knows whether you are signed in again; a list that
        // fails or is slower than NEXT_WAIT_MS gives the balloon without them, never no balloon
        Timer(NEXT_WAIT_MS) { say(null) }.apply { isRepeats = false }.start()
        toolWindow.activate {
            val panel = ReviewPanel.of(project) ?: return@activate say(null)
            panel.whenListed { listed -> if (listed) say(finished?.let { panel.nextInStackAfter(it.key) }, out?.let { panel.worksAs(it.login) }) else say(null) }
        }
    }
}

/** What Exit says of a review [ref] left signed out of [login]: whether that account [works] again, null when nobody could say. */
internal fun keptReview(ref: String, login: String, works: Boolean?): String = "Your review of $ref is kept" + when (works) {
    false -> ": sign in as $login to continue it."
    true -> ": open it to continue."
    null -> "."
}

/** How long that balloon waits for the list before it is said without "Review #n next →". */
private const val NEXT_WAIT_MS = 5_000

/** "Review #n next →" in a Finish balloon: PR [number]'s detail; a click from the log once another review began does nothing. */
private fun nextAction(project: Project, next: ListedTarget): AnAction = NotificationAction.createSimpleExpiring("Review ${next.target.ref} next →") {
    if (ReviewService.of(project).isActive) return@createSimpleExpiring
    ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID)?.activate(null)
    if (ReviewPanel.of(project)?.openKeyed(next.target.key) == false)
        notify(project, "${next.target.ref} isn't in the list shown now", "The list shows another repository: switch it back to open ${next.target.ref}.")
}

/** After a checkout outside the IDE's own git calls, by the step holding [claim]: reload changed files and the changes view, then the review. */
private fun afterCheckout(project: Project, git: GitClient, claim: Busy.Claim) {
    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(git.root)?.let { VfsUtil.markDirtyAndRefresh(false, true, true, it) }
    VcsDirtyScopeManager.getInstance(project).markEverythingDirty()
    ReviewService.of(project).reload(claim)
}

/**
 * Whether [n] goes when the review ends: it offers Exit or Finish review ("Reviewing…", "All files viewed"), steps the ended
 * review no longer has, or is about the review under way ([ReviewNotice]: "Can't reach…", a busy refusal, a step of the
 * review that failed); every other notice (a sign-in, a Sign out, a handover) stays.
 */
internal fun endsWithReview(n: Notification) = n is ReviewNotice || n.groupId == TITLE && n.actions.any { it is ExitReviewAction || it is FinishReviewAction }

/** Opens a changed file in the editor; a deleted file has nothing to open, so it shows its diff. */
fun openChange(project: Project, change: FileChange) {
    if (change.status == 'D') return showDiff(project, change)
    openPath(project, change.path, missing = { showDiff(project, change) })
}

/**
 * Opens the repository file at [path], the one way every view opens a file, at [line] (1-based) when given, with
 * [columns] of that line selected when given; [missing] runs when it isn't on disk, [opened] once it shows.
 */
fun openPath(project: Project, path: String, missing: () -> Unit = {}, line: Int? = null, columns: IntRange? = null, opened: () -> Unit = {}) {
    val file = ReviewService.of(project).git?.root?.resolve(path) ?: return
    // A VFS lookup can hit disk, which is not allowed on EDT: find the file in the background, open it on EDT.
    ReadAction.nonBlocking<VirtualFile?> { LocalFileSystem.getInstance().findFileByNioFile(file) }
        .finishOnUiThread(ModalityState.defaultModalityState()) { found ->
            if (found == null) return@finishOnUiThread missing()
            // no line: the caret stays where the reviewer left it
            (if (line == null) OpenFileDescriptor(project, found) else OpenFileDescriptor(project, found, line - 1, columns?.first ?: 0).apply { setScrollType(ScrollType.CENTER) }).navigate(true)
            if (line != null && columns != null) FileEditorManager.getInstance(project).selectedTextEditor?.let { editor ->
                val start = editor.caretModel.offset
                editor.selectionModel.setSelection(start, start + columns.count())
            }
            opened()
            ReviewBlame.of(project).blameText(found, 0) // starts the blame early so it is ready when the editor paints
        }
        .expireWith(ReviewService.of(project))
        .submit(AppExecutorUtil.getAppExecutorService())
}

/** The file at the scope's base vs at `<to>`, read off EDT, handed to [then] on EDT. */
fun loadDiff(project: Project, change: FileChange, then: (SimpleDiffRequest) -> Unit) {
    val meta = ReviewService.of(project).meta ?: return
    val git = ReviewService.of(project).git ?: return
    background(project, "Loading diff", {
        git.show(meta.range.from, change.oldPath ?: change.path) to git.show(meta.range.to, change.path)
    }, current = { ReviewService.of(project).meta?.range == meta.range }) { (before, after) ->
        val factory = DiffContentFactory.getInstance()
        val fileType = FileTypeManager.getInstance().getFileTypeByFileName(change.name)
        val base = factory.create(project, before, fileType)
        // a deleted file has no tab: the impact map puts its removed functions above this side
        if (change.status == 'D') base.document.putUserData(ImpactInlays.DELETED_FILE, change.path)
        then(SimpleDiffRequest("${change.path} · ${meta.scopeLabel}", base,
            factory.create(project, after, fileType), "Base ${meta.range.from.take(9)}", "${meta.target.called.replaceFirstChar(Char::uppercaseChar)} ${meta.range.to.take(9)}"))
    }
}

/** A deleted file has no tab to flip, so its diff opens in IntelliJ's diff viewer. */
fun showDiff(project: Project, change: FileChange) = loadDiff(project, change) { DiffManager.getInstance().showDiff(project, it) }
