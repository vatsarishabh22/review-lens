package io.github.vatsarishabh22.reviewlens.core

import com.google.gson.Gson
import java.nio.file.Files
import java.nio.file.Path

/** The review this checkout is in: what to go back to, and the stash holding the reviewer's own work (if any). */
data class ActiveReview(
    val target: ReviewTarget,
    val head: String,
    val reviewBranch: String,
    val originalRef: String,
    val stashMessage: String?,
)

/**
 * A [review] whose record says how to go back, but which couldn't be opened: [why], and its own [file] when that is what
 * can't be read (it stays as it is, and Start is refused while it is there); null when starting it again works.
 */
data class Unopened(val review: ActiveReview, val why: String, val file: Path?)

/** The visible stages of starting a review, reported as each begins. */
enum class StartStep { PARK, CHECKOUT }

/** What exit did with the reviewer's own work. */
enum class Restored { NOTHING_TO_RESTORE, RESTORED, KEPT_IN_STASH, STASH_MISSING }

/** How a review ended: the reviewer's work, and tracked files written during the review, parked under [changedStash]. */
data class Exited(val restored: Restored, val changedDuringReview: List<String> = emptyList(), val changedStash: String? = null)

/**
 * Same-window review: park the reviewer's work, check the PR out on a local `review/…` branch, and on exit go back to
 * the original branch and restore the work. State lives in `.git/review-lens/active.json`, outside the working tree,
 * so a crash mid-review can be resumed or exited cleanly. Runs git: call off EDT.
 */
class ReviewLifecycle(private val git: GitClient) {

    val stateFile: Path by lazy { git.gitDir.resolve("review-lens/active.json") }

    /** The review this checkout is on, null with none; a record that can't be read, an empty one too, throws: never taken as no review, as parked work may wait under it. */
    fun active(): ActiveReview? = readSaved(stateFile, ActiveReview::class.java) { it.target.parts() + listOf(it.head, it.reviewBranch, it.originalRef) } ?: if (Files.exists(stateFile)) throw CliException(couldNot("read")) else null

    fun start(target: ReviewTarget, head: String, progress: (StartStep) -> Unit = {}): ActiveReview {
        active()?.let { error("Already reviewing ${it.target.label}. Exit that review first.") }
        val original = git.currentRef()
        val stash = if (git.isDirty()) "review-lens: parked from $original for ${target.label}" else null
        val review = ActiveReview(target, head, "review/${target.key}", original, stash)
        save(review) // before touching git, so a crash at any later point still knows how to get back
        try {
            stash?.let { progress(StartStep.PARK); git.stash(it) }
            progress(StartStep.CHECKOUT)
            git.checkoutBranchAt(review.reviewBranch, head)
        } catch (e: Exception) {
            runCatching { if (git.currentRef() != original) git.checkout(original) }
            stash?.let(git::restoreStash)
            Files.deleteIfExists(stateFile)
            throw e
        }
        return review
    }

    /** Moves an active review to a new head (new commits pushed, or a fresh fetch) without touching the parked work. */
    fun moveTo(head: String): ActiveReview {
        val review = active() ?: error("No review in progress")
        checkWritable()
        parkChangedDuringReview(review, head)
        git.checkoutBranchAt(review.reviewBranch, head)
        return review.copy(head = head).also(::save)
    }

    fun exit(): Exited {
        val review = active() ?: return Exited(Restored.NOTHING_TO_RESTORE)
        checkWritable()
        val changed = parkChangedDuringReview(review, review.originalRef)
        git.checkout(review.originalRef)
        val restored = when (review.stashMessage?.let(git::restoreStash)) {
            null -> if (review.stashMessage == null) Restored.NOTHING_TO_RESTORE else Restored.STASH_MISSING
            true -> Restored.RESTORED
            false -> Restored.KEPT_IN_STASH
        }
        Files.deleteIfExists(stateFile)
        return Exited(restored, changed, changedStashName(review).takeIf { changed.isNotEmpty() })
    }

    /**
     * Tracked files written during the (read-only) review that would block the checkout to [target], the IDE rewriting
     * its settings for one. Not the reviewer's work, but never discarded: parked under their own name, never applied.
     */
    private fun parkChangedDuringReview(review: ActiveReview, target: String): List<String> =
        git.blockingCheckout(target).also { if (it.isNotEmpty()) git.stashPaths(changedStashName(review), it) }

    private fun changedStashName(review: ActiveReview) = "review-lens: changed during review of ${review.target.label}"

    private fun save(review: ActiveReview) = orSay("write") { writeWhole(stateFile, Gson().toJson(review)) }

    /**
     * Before a step moves the checkout: in a folder that can't be written its record could neither follow nor go, so nothing
     * moves. Tried with a file, as [writeWhole] writes one: Windows' own answer can be a wrong no on a network drive.
     */
    private fun checkWritable() = orSay("write") { Files.delete(Files.createTempFile(stateFile.parent, "active", ".tmp")) }
}
