package io.github.vatsarishabh22.reviewlens.services

import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The review's Viewed ticks on the host (README, Viewed sync): the host's answer folded in at load, each tick sent as
 * it is made. A host that keeps no Viewed checkboxes (GitLab) leaves the ticks on this laptop; a failed sync keeps them
 * here, queued in [ReviewMeta.unsent], and says so once per review. The ticks themselves are [ReviewService]'s.
 */
@Service(Service.Level.PROJECT)
class HostViewed internal constructor(
    private val pool: (() -> Unit) -> Unit,
    private val warn: (title: String, text: String) -> Unit,
    /** Milliseconds on a clock that never jumps, for how long a call has waited. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** A send refused (401): the sign-in changed, so the review loads again ([ReviewService.reloadAccount]). */
    private val onRefused: () -> Unit = {},
    /** Taken as a tick is made: whether, once its turn comes, the repository's account changed under it ([ReviewService.leaving]). That reads a file: on the send's own thread. */
    private val leaving: () -> () -> Boolean = { { false } },
) {
    constructor(project: Project) : this(
        // one at a time, in click order: a tick and an untick sent close together must reach the host as made
        pool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Review Lens viewed sync", 1).let { serial -> { serial.execute(it) } },
        warn = { title, text -> notifyInReview(project, title, text, NotificationType.WARNING) },
        onRefused = { ReviewService.of(project).reloadAccount() },
        leaving = { ReviewService.of(project).leaving() },
    )

    /** Where the checklist lives right now, for the panel's one-line status. */
    enum class Status(private val words: String) {
        HOST("Synced with %s"), LOCAL("Viewed kept on this laptop"), FAILED("%s sync failed · kept on this laptop");
        fun text(host: String) = words.format(host)
    }

    @Volatile var status = Status.LOCAL; private set
    /** The review on the host, known once it answered at load: ticks go there, never to a newer pick. */
    @Volatile private var synced: Synced? = null
    /** Held while the load's answer is adopted or dropped, so a refused tick never drops a newer load's answer. */
    private val answerLock = Any()
    /** The review's files on the host, read at load; null when unknown (a branch, or the host didn't answer). */
    @Volatile private var hostFiles: Set<String>? = null
    private val failureShown = AtomicBoolean()

    /** What a load heard from the host: kept by [adopt] only while that load holds the busy state, so a stale one changes nothing. */
    data class View(val synced: Synced?, val hostFiles: Set<String>?, val status: Status, val failure: Failure? = null, val viewer: String? = null)

    /** The host's [id] for a review and the [sync] that read it, on the review's own repository; [host] names it in what is said. */
    data class Synced(val id: String, val sync: ViewedSync, val host: String) {
        /** Set by an account switch or your Sign out ([drop]): a call made under this answer and still waiting its turn never goes out, however many switches follow. */
        @Volatile var dropped = false
    }

    /** Why [host] couldn't be reached: said once per review, by the load that is kept ([adopt]). */
    data class Failure(val host: String, val error: Throwable)
    /**
     * A call made and not answered yet: the load's answer it went out under ([synced], one per load, so a call sent as
     * an account since switched from never confirms the new one's queue), the paths it carries, when it was made.
     */
    private class Call(val synced: Synced, val paths: Set<String>, val made: Long)
    /** This review's unanswered calls, oldest first; [shown] once one waited [SHOW_SENDING_MS], until none is left. */
    private val inFlight = ArrayDeque<Call>()
    private var shown = false

    /**
     * At load: [meta] with the host's ticks folded in (the host wins for its files), and what the host said, for [adopt];
     * a branch review stays local. The review's own kind says whether its host keeps Viewed at all ([ReviewUnit.viewedOnHost]),
     * never origin's host now: a merge request's ticks stay here and its queue is dropped (spec: `unsent` always empty for
     * `mr-`), and a pull request's queue waits for its own host even while origin names another. Keeps and sends nothing
     * itself: what is left queued goes through [send]. Runs the host's CLI: off EDT.
     */
    fun answer(git: GitClient, meta: ReviewMeta, changes: List<FileChange>, pick: Pick?): Pair<ReviewMeta, View> {
        val local = View(null, null, Status.LOCAL)
        val number = meta.target.prNumber ?: return meta to local
        if (!meta.target.unit.viewedOnHost) return meta.copy(unsent = null) to local
        // no host yet, or one that keeps no Viewed: ticks queue for when the review's own host answers
        return runCatching {
            val host = ReviewHosts.forReview(git, pick, meta.target)
            val sync = host.viewed ?: throw CliException("This host keeps no Viewed checkboxes")
            sync.viewedStates(number).let { Synced(it.pullRequestId, sync, host.name) to it }
        }.fold(
            onSuccess = { (synced, states) -> syncViewed(meta, states.files, changes) to View(synced, states.files.keys, Status.HOST, viewer = states.viewer) },
            // a lost sign-in is no failure to say: the load's own pick tells (ReviewService.heard), one pick per load
            onFailure = { meta to View(null, null, Status.FAILED, Failure(pick?.name ?: ReviewHosts.nameOf(git), it)) },
        )
    }

    /**
     * Keeps what the load holding the busy state heard ([answer]), an empty view when it found no review: a call still out
     * for a review since ended goes, and answers nobody. A [fresh] review (another, or none) has its own failure to say.
     */
    fun adopt(view: View, fresh: Boolean) {
        if (fresh) failureShown.set(false)
        synchronized(answerLock) {
            synced = view.synced
            hostFiles = view.hostFiles
            status = view.status
        }
        view.failure?.let(::warnOnce)
    }

    /** [meta]'s queued ticks the host has a Viewed box for, the rule [sends] applies to one tick. */
    fun sendable(meta: ReviewMeta): Map<String, Boolean> = meta.unsent.orEmpty().filterKeys { path -> sends(meta, path) }

    /**
     * Whether [change]'s tick goes to the host: a file the host lists, or any file while the list is unknown (the next
     * load sorts it out). A scope file the review's net change doesn't include has no Viewed box there.
     */
    fun sends(meta: ReviewMeta?, change: FileChange): Boolean = sends(meta, change.path)

    private fun sends(meta: ReviewMeta?, path: String) = meta?.target?.reviewable == true && localOnly(meta, path) == null

    /** Why [meta]'s tick on [change] stays on this laptop, or null when it goes to the host; a branch review has no host to name. */
    fun localOnly(meta: ReviewMeta?, change: FileChange): LocalOnly? = localOnly(meta, change.path)

    private fun localOnly(meta: ReviewMeta?, path: String): LocalOnly? = when {
        meta?.target?.reviewable != true -> null
        !meta.target.unit.viewedOnHost -> LocalOnly.HOST_KEEPS_NONE
        !listed(path) -> LocalOnly.NOT_LISTED
        else -> null
    }

    /** Why a tick isn't sent: this kind of review has no Viewed boxes on its host (GitLab), or none for this file (not in the review's net change). */
    enum class LocalOnly { HOST_KEEPS_NONE, NOT_LISTED }

    /**
     * Sends [ticks] off EDT in one call. Nothing goes before the host answered at load. [done] hears the ticks the host
     * took that may leave the queue, or null when it refused them: calls go one at a time in click order, so a path in a
     * call still out was flipped again since, and only that later call can confirm what is queued for it.
     */
    fun send(ticks: Map<String, Boolean>, done: (Map<String, Boolean>?) -> Unit) {
        val under = synced ?: return
        val (id, sync) = under
        val call = Call(under, ticks.keys, clock())
        synchronized(inFlight) { inFlight.addLast(call) }
        val left = leaving()
        pool {
            // dropped while it waited its turn (the account switched, or you signed out): nothing goes as the old account; the ticks stay queued
            if (under.dropped) { synchronized(inFlight) { inFlight.remove(call) }; return@pool }
            // not this answer's account any more: as a refusal, dropped and loaded again, its ticks queued
            if (left()) { synchronized(inFlight) { inFlight.remove(call) }; if (dropIf(under)) onRefused(); return@pool done(null) }
            val sent = runCatching { sync.setViewed(id, ticks) }
            val later = synchronized(inFlight) { inFlight.remove(call); current().flatMap { it.paths }.toSet() }
            // a call under a load since replaced (a review since left, a reload, an account switched from) only answers
            // the next load: its ticks stay queued, and its failure is never the status of the load under way
            if (under === synced) {
                // refused (401): this answer's token is done, so it is dropped and the review loads again as the new pick
                // (lost, or gh's same login going on); its ticks wait, never a balloon. The tick line itself never picks: a waiting tick asks ([ReviewService.asksIfBack])
                sent.onFailure { e -> if ((e as? CliException)?.refused == true) { if (dropIf(under)) onRefused() } else { synchronized(answerLock) { if (under === synced) status = Status.FAILED }; warnOnce(Failure(under.host, e)) } }
                done(if (sent.isSuccess) ticks - later else null)
            }
        }
    }

    /** Whether [path]'s tick is still on its way to the host, in this review. */
    fun sending(path: String) = synchronized(inFlight) { current().any { path in it.paths } }

    /**
     * The distinct files whose ticks are on their way, for the panel's "Sending n…": said once a call has waited
     * [SHOW_SENDING_MS], so a quick answer never flickers, and kept until none is left, so a young call behind an
     * answered one doesn't blink it off; 0 otherwise.
     */
    fun waiting(): Int = synchronized(inFlight) {
        val calls = current()
        shown = calls.isNotEmpty() && (shown || clock() - calls.first().made >= SHOW_SENDING_MS)
        if (shown) calls.flatMap { it.paths }.toSet().size else 0
    }

    /** A file the host lists for the review, so it has a Viewed box there; any while the list is unknown. */
    private fun listed(path: String) = hostFiles?.contains(path) != false

    private fun current() = inFlight.filter { it.synced === synced }

    /**
     * The files the account switched from marks viewed on the host for [meta]'s review now, at the review's version there
     * (a file changed since it was viewed is no longer VIEWED): the switch's carry for the open review, read through [sync],
     * the old account's (the answer [drop] returned, so a call confirmed before the drop is in it and one confirmed after
     * stays queued). Null when the host didn't answer. Network: off EDT, outside any lock.
     */
    fun viewedOnHost(sync: ViewedSync, meta: ReviewMeta): Set<String>? {
        val number = meta.target.prNumber ?: return null
        return runCatching { sync.viewedStates(number).files.filterValues { it == ViewedState.VIEWED }.keys }.getOrNull()
    }

    /**
     * Forgets the host's answer as the account is about to change (spec/gitlab.md: the switch, step 7; your Sign out,
     * step 5): nothing goes out as the old account from now on, and a call still out as it confirms nothing; the next
     * load answers as the new one.
     * The answer dropped, for [viewedOnHost]; null when none was loaded.
     */
    fun drop(): Synced? = synchronized(answerLock) {
        synced.also {
            it?.dropped = true
            // a call waiting from an earlier load (a reload since) holds the same old account's token: none goes out either
            synchronized(inFlight) { inFlight.forEach { call -> call.synced.dropped = true } }
            synced = null
            hostFiles = null
            status = Status.LOCAL
        }
    }

    /** [drop] only while [under] is still the load's answer; whether it did. A newer load adopted meanwhile is its own: left whole, and no load is asked again. */
    internal fun dropIf(under: Synced): Boolean = synchronized(answerLock) { (synced === under).also { if (it) drop() } }

    /**
     * Says once per review that the ticks stay on the laptop, so a failed sync is never silent: sent later when the
     * host couldn't be reached or didn't answer, and the host's own reason when it said no, as trying again won't help.
     */
    private fun warnOnce(failure: Failure) {
        if (!failureShown.compareAndSet(false, true)) return // the pool's send and a load can fail at once
        thisLogger().info("Host viewed sync failed", failure.error)
        val name = failure.host
        val e = failure.error
        val reason = e.message.orEmpty().trimEnd('.').ifEmpty { "$name gave no reason" }
        // an answer that isn't a CliException (one the parse refused) still came back: trying again won't change it
        when {
            e !is CliException || (!e.timedOut && !e.unsent) -> warn("$name didn't take your viewed ticks", "$reason. They are kept on this laptop.")
            // never sent: the reason (an old gh, a keychain prompt, no network) is the step to take
            else -> warn("Can't reach $name right now", "${if (e.unsent) "$reason. " else ""}Your viewed ticks are kept on this laptop and sent when $name is back.")
        }
    }

    companion object {
        const val SHOW_SENDING_MS = 500L

        fun of(project: Project): HostViewed = project.service()
    }
}
