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
 * here, queued in [ReviewMeta.unsent], and says so once per session. The ticks themselves are [ReviewService]'s.
 */
@Service(Service.Level.PROJECT)
class HostViewed internal constructor(
    /** The review's own host ([ReviewHosts.forReview]), the route every call of a review takes. */
    private val hostFor: (GitClient, ReviewTarget) -> ReviewHost,
    private val pool: (() -> Unit) -> Unit,
    private val warn: (title: String, text: String) -> Unit,
    /** Milliseconds on a clock that never jumps, for how long a call has waited. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    constructor(project: Project) : this(
        hostFor = ReviewHosts::forReview,
        // one at a time, in click order: a tick and an untick sent close together must reach the host as made
        pool = AppExecutorUtil.createBoundedApplicationPoolExecutor("Review Lens viewed sync", 1).let { serial -> { serial.execute(it) } },
        warn = { title, text -> notify(project, title, text, NotificationType.WARNING) },
    )

    /** Where the checklist lives right now, for the panel's one-line status. */
    enum class Status(private val words: String) {
        HOST("Synced with %s"), LOCAL("Viewed kept on this laptop"), FAILED("%s sync failed · kept on this laptop");
        fun text(host: String) = words.format(host)
    }

    @Volatile var status = Status.LOCAL; private set
    /** The review on the host, known once it answered at load: ticks go there, never to a newer pick. */
    @Volatile private var synced: Synced? = null
    /** The review's files on the host, read at load; null when unknown (a branch, or the host didn't answer). */
    @Volatile private var hostFiles: Set<String>? = null
    private val failureShown = AtomicBoolean()

    /** What a load heard from the host: kept by [adopt] only while that load holds the busy state, so a stale one changes nothing. */
    data class View(val synced: Synced?, val hostFiles: Set<String>?, val status: Status, val failure: Failure? = null)

    /** The host's [id] for a review and the [sync] that read it, on the review's own repository. */
    data class Synced(val id: String, val sync: ViewedSync)

    /** Why [host] couldn't be reached: said once per session, by the load that is kept ([adopt]). */
    data class Failure(val host: String, val error: Throwable)
    /** A call made and not answered yet: the review it is for, the paths it carries, when it was made. */
    private data class Call(val reviewId: String, val paths: Set<String>, val made: Long)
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
    fun answer(git: GitClient, meta: ReviewMeta, changes: List<FileChange>): Pair<ReviewMeta, View> {
        val local = View(null, null, Status.LOCAL)
        val number = meta.target.prNumber ?: return meta to local
        if (!meta.target.unit.viewedOnHost) return meta.copy(unsent = null) to local
        // no host yet, or one that keeps no Viewed: ticks queue for when the review's own host answers
        return runCatching {
            val sync = hostFor(git, meta.target).viewed ?: throw CliException("This host keeps no Viewed checkboxes")
            sync.viewedStates(number).let { Synced(it.pullRequestId, sync) to it }
        }.fold(
            onSuccess = { (synced, states) -> syncViewed(meta, states.files, changes) to View(synced, states.files.keys, Status.HOST) },
            onFailure = { meta to View(null, null, Status.FAILED, Failure(ReviewHosts.nameOf(git), it)) },
        )
    }

    /** Keeps what the load holding the busy state heard ([answer]). */
    fun adopt(view: View) {
        synced = view.synced
        hostFiles = view.hostFiles
        status = view.status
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
    fun send(git: GitClient, ticks: Map<String, Boolean>, done: (Map<String, Boolean>?) -> Unit) {
        val (id, sync) = synced ?: return
        val call = Call(id, ticks.keys, clock())
        synchronized(inFlight) { inFlight.addLast(call) }
        pool {
            val sent = runCatching { sync.setViewed(id, ticks) }
            val later = synchronized(inFlight) { inFlight.remove(call); current().flatMap { it.paths }.toSet() }
            // a call for a review since left only answers that review's next load: its ticks stay in its unsent queue,
            // and its failure is that review's, never the status of the one under way
            if (id == synced?.id) {
                sent.onFailure { status = Status.FAILED; warnOnce(Failure(ReviewHosts.nameOf(git), it)) }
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

    private fun current() = inFlight.filter { it.reviewId == synced?.id }

    /**
     * Says once per session that the ticks stay on the laptop, so a failed sync is never silent: sent later when the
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
