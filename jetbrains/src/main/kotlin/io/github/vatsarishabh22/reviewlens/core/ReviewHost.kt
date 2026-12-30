package io.github.vatsarishabh22.reviewlens.core

/**
 * The code host a review talks to: its open reviews and where their heads are fetched from (spec/README.md; GitLab's is
 * spec/gitlab.md). GitHub's is `host/github/GitHubClient`. Everything else in a review is plain git and never asks the
 * host. A group of calls the host doesn't have is null ([threads], [finish], [checks], [viewed]): the services read it as
 * not read, never as a failed read, so a host never answers "not built yet". Calls go over the network and block: call
 * off EDT.
 */
interface ReviewHost {
    /** How the UI names the host: "Submit to GitHub". */
    val name: String

    /** The host's name (`github.com`), which with [repository] names the repository across hosts (a state key's code). */
    val server: String

    /** Whether a call was answered 401 with no token to replace it: the pick is made again, never this one reused (spec step 7). */
    val refused: Boolean get() = false

    /** The same host and account, naming [repository] (`acme/shop`) instead: a review's calls name its own repository. */
    fun on(repository: String): ReviewHost

    /** The full path of the repository every call names (`acme/shop`): the listed one for a list's host, a review's own through [on]. */
    val repository: String

    /** The open reviews, and who the host read them as. */
    fun openPullRequests(): OpenReviews

    /** Whether nothing was ever uploaded to [repository]; false where the host can't say. */
    fun isEmpty(): Boolean = false

    /** The refspec source that fetches review [number]'s head (`pull/7/head` on GitHub). */
    fun headRef(number: Int): String

    /** How many files [to] changes on top of [from] (two commits), counted by the host without fetching either: a stacked review's own count. */
    fun changedFiles(from: String, to: String): Int

    /**
     * How the files of review [number] stand at its [head] since you [viewed] some of your review's [scope]: DISMISSED for one of
     * those changed since, and a path outside [scope] for a file your review hasn't. By the host's own ticks where it keeps
     * them, else none: it can't say. Throws when it can't be asked.
     */
    fun viewedSince(number: Int, head: String, scope: List<FileChange>, viewed: List<FileChange>): Map<String, ViewedState> =
        this.viewed?.viewedStates(number)?.files.orEmpty()

    /** Everyone's threads on a review and the writes to them that can't wait for Finish; null where the host has none yet. */
    val threads: ThreadSync?

    /** What the host will take on a review and the one-call Finish that posts it; null where the host has none yet. */
    val finish: FinishSync?

    /** A review's checks; null where the host has none yet. */
    val checks: ChecksSource?

    /** The host's own "Viewed" checkboxes, or null where it keeps none to sync with (GitLab): ticks then stay on this laptop. */
    val viewed: ViewedSync?
}

/** A host's review threads (spec/README.md, Threads). */
interface ThreadSync {
    fun reviewThreads(number: Int): List<ReviewThread>

    /** Resolves thread [threadId], or reopens it, on the host at once; a refusal throws the host's reason. */
    fun resolveThread(threadId: String, resolved: Boolean)

    /** Replaces posted comment [commentId]'s text, or deletes it, on the host at once; a refusal throws the host's reason. */
    fun editComment(commentId: String, body: String)
    fun deleteComment(commentId: String)
}

/** A host's Finish review (spec/README.md, Finish). */
interface FinishSync {
    /** What the host will take on review [number] now; read again each time Finish opens. */
    fun reviewSlot(number: Int): ReviewSlot

    /** Posts [comments], [replies], [summary] and [verdict] as one review at [commit]; a refusal undoes what it added and throws the host's reason, and one that can't be undone or told is a [CantTell]. */
    fun submitReview(number: Int, commit: String, summary: String, verdict: Verdict, comments: List<Draft>, replies: List<Draft>)
}

/** A Finish that may have reached [host], whole or in part: it stays unsettled ([ReviewMeta.uncertain]) until a read says. */
class CantTell(host: String) : CliException("Review Lens can't tell what reached $host")

/** Why a Finish on [host] failed ([e]), once what it had sent is taken back; not all [undone]: nobody can tell what is there. */
fun finishFailure(e: CliException, undone: Boolean, host: String): CliException = when {
    !undone -> CantTell(host)
    e.timedOut -> CliException("${e.message.orEmpty().trimEnd('.')}. Nothing was posted")
    else -> e
}

/** A host's checks on a review's head (spec/README.md, Checks). */
interface ChecksSource {
    fun checks(number: Int): Checks
}

/**
 * The host's answer to "what will you take on this review now": the rules, their data and their words are the host's
 * own (`GitHubSlot`, `GitLabSlot`). Pure, so the Finish popup can ask on every keystroke on EDT.
 */
interface ReviewSlot {
    /** Comments the viewer began on the host's website, which Finish posts with theirs. */
    val started: Int

    /** Whether something of the viewer's waits unpublished on the host: what a Finish that stopped left, or begun on the website. */
    val open: Boolean

    /** Why [verdict] can't end this review from a scope ending at [scopeEnd] whatever is written (greys its choice), or null. */
    fun denied(verdict: Verdict, scopeEnd: String): String?

    /** Why the [outbox] can't post from a scope ending at [scopeEnd] whatever the verdict (said in place of "will be posted"), or null. */
    fun held(outbox: Outbox, scopeEnd: String): String?

    /** Why the host won't take this review as it is now (greys Submit), or null: [held], [denied], then a review that says nothing. */
    fun refusal(verdict: Verdict, summary: String, outbox: Outbox, scopeEnd: String): String? = held(outbox, scopeEnd) ?: denied(verdict, scopeEnd)
        ?: if (verdict != Verdict.APPROVE && summary.isBlank() && outbox.size + started == 0) "Add a summary or an inline comment to post a ${verdict.label.lowercase()} review." else null
}

enum class ChecksState { NONE, RUNNING, FAILING, PASSED }

/** One check as every host's is read: each host only says which of its own words mean which (spec/README.md, Checks). */
enum class CheckResult { FAILED, RUNNING, PASSED }

data class Checks(val state: ChecksState, val failing: Int = 0) {
    val text get() = when (state) {
        ChecksState.NONE -> ""
        ChecksState.RUNNING -> "Checks running"
        ChecksState.FAILING -> if (failing == 1) "1 check failing" else "$failing checks failing"
        ChecksState.PASSED -> "Checks passed"
    }

    companion object {
        /** The one line for a review's checks, the same on every host: any failure wins over running, running over passed. */
        fun of(results: List<CheckResult>): Checks {
            val failing = results.count { it == CheckResult.FAILED }
            return when {
                results.isEmpty() -> Checks(ChecksState.NONE)
                failing > 0 -> Checks(ChecksState.FAILING, failing)
                CheckResult.RUNNING in results -> Checks(ChecksState.RUNNING)
                else -> Checks(ChecksState.PASSED)
            }
        }
    }
}

/** GitHub's own per-viewer state of a PR file; DISMISSED = "new changes since last viewed" (our 🔄). */
enum class ViewedState { VIEWED, UNVIEWED, DISMISSED }

/** A review's Viewed states, and the [viewer] the host read them as (its login), null when it named nobody. */
data class ViewedStates(val pullRequestId: String, val files: Map<String, ViewedState>, val viewer: String? = null)

/** A host's per-viewer "Viewed" checkboxes on a review's files. */
interface ViewedSync {
    fun viewedStates(number: Int): ViewedStates
    /** Ticks (true) or unticks each file of [ticks] in one call; none is no call. A refusal throws and may leave some applied: sending again is harmless. */
    fun setViewed(reviewId: String, ticks: Map<String, Boolean>)
}

/** Someone on the host as the UI shows them: [name] in text, [login] seeds their avatar. */
data class Person(val login: String, val name: String)

/**
 * An open review on the host in the host's neutral words; each host maps its own answer to it. [head] is the branch
 * under review and [headSha] its commit on the host now (a review whose head moved on shows "New commits since your
 * review"); [requested]: the host asks the viewer to review it ("Waiting on you"); [commits]: its commit ids, oldest
 * first, for finding its stack (null when the host didn't say: its lookup failed, or the PR is past what it lists);
 * [fromFork]: opened from another repository, so its [head] is a branch there, never one this repository's PRs can be
 * based on; [files]: where an attached file's `/uploads/…` link in its text opens, null where the host writes whole links.
 */
data class PullRequest(
    val number: Int, val title: String, val head: String, val headSha: String, val base: String, val author: Person,
    val body: String = "", val additions: Int = 0, val deletions: Int = 0, val changedFiles: Int = 0, val updatedAt: String = "",
    val requested: Boolean = false, val commits: List<String>? = null, val fromFork: Boolean = false, val files: String? = null,
    /** Whether the host counts an approval of the viewer's now; null when it doesn't say. */
    val approved: Boolean? = null,
)

/**
 * A fork's two repositories, for the list header's switch (spec/README.md, Forks): [origin]'s full path and its
 * [parent]'s, null when the viewer can't read it (deleted, private to another account).
 */
data class Fork(val origin: String, val parent: String?)

/**
 * What the list header's switch can offer (spec/README.md, Forks): origin's [fork], null when it isn't one or the lookup
 * got no answer; the host's tool's choice of a third repository ([toolDefault]); [unconfirmed] while the lookup gets no answer, so the
 * listed repository (your pick, or the tool's) isn't confirmed as the fork or its parent.
 */
data class Switch(val fork: Fork? = null, val toolDefault: ToolDefault? = null, val unconfirmed: Boolean = false)

/** The [repo] a host's own tool is set to, in its kind's words: whose default it is ([name], "gh's default"), and the command that sets it ([setBy]). */
data class ToolDefault(val repo: String, val name: String, val setBy: String)

/** A list read: the open reviews, and the [viewer] the host answered as (its login), null when it named nobody. */
data class OpenReviews(val items: List<PullRequest>, val viewer: String? = null)
