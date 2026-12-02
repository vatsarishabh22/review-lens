package io.github.vatsarishabh22.reviewlens.services

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*

/** A row of the panel's list: a PR from the host, or a remote branch when the host can't list PRs ([pr] is null); [parent] in a stack. */
data class ListedTarget(val target: ReviewTarget, val title: String, val pr: PullRequest?, val parent: StackParent? = null) {
    val requested get() = pr?.requested == true
}

/**
 * The panel's rows; [branchesOnly] when the host could not list PRs, so the panel says why it shows branches (even none);
 * [stacks]: the rows built on one another, each bottom first; [stackKeys]: a stacked PR's key in [StackStore].
 */
data class Listing(
    val targets: List<ListedTarget>, val branchesOnly: Boolean, val hostName: String,
    val stacks: List<List<ListedTarget>> = emptyList(), val stackKeys: Map<Int, String> = emptyMap(),
    /** Why the host listed nothing, when the user can act on it ("Update gh …"). */
    val why: String? = null,
    /** What the header's switch offers, and [listed], the repository shown (spec/README.md, Forks). */
    val switch: Switch = Switch(), val listed: String? = null,
    /** The host that listed these PRs: what follows from the list (counts, changed since) asks it, never a newer pick. */
    val host: ReviewHost? = null,
    /** What origin's kind of host calls a review, signed in or not. */
    val unit: ReviewUnit = ReviewUnit.PR,
)

/** What the Review panel lists: open PRs, or remote branches when this repo has no reachable GitHub. Runs CLIs: call off EDT. */
class ReviewTargets(
    private val git: GitClient,
    /** The list's pick, whole ([ReviewHosts.forList]). */
    private val pick: () -> Pick = { ReviewHosts.forList(git) },
) {

    /** Lists from one pick, so the host, fork and reason shown are one load's. */
    fun list(): Listing {
        // picked again on every load, so signing in or out shows; no host signed in for origin, or no answer: branches stand in
        val picked = pick()
        val host = picked.host
        val answer = host?.let { runCatching { it.openPullRequests() } }
        val prs = answer?.getOrNull()
        // the host's own reason (a refused token, an untrusted certificate) is one the user can act on
        if (prs == null) return Listing(branches(), branchesOnly = true, host?.name ?: ReviewHosts.nameOf(null), why = picked.why ?: (answer?.exceptionOrNull() as? CliException)?.message,
            switch = picked.switch, listed = host?.repository, host = host, unit = picked.unit)
        // what this list sees is written down, so a parent pushed to before the next list is said to have moved, not guessed
        val parents = StackStore(git).observe(prs, host.repository)
        val repo = listedRepo(git.originUrl(), host.repository)
        val targets = prs.map { pr ->
            ListedTarget(ReviewTarget.forPr(pr.number, pr.title, pr.head, ReviewTarget.baseOn(pr.base, repo), repo, host.server, host.repository, picked.unit), pr.title, pr, parents[pr.number])
        }
        val byNumber = targets.associateBy { it.pr!!.number }
        val stacks = stacks(prs, parents).map { stack -> stack.map { byNumber.getValue(it.number) } }
        return Listing(targets, branchesOnly = false, host.name, stacks, StackStore.keys(prs, parents), switch = picked.switch, listed = host.repository, host = host, unit = picked.unit)
    }

    /**
     * Progress of a review this reviewer started (a tick, a pending draft or a posted verdict), counted in its own saved
     * scope and against the PR's head now; null when it was only opened.
     */
    fun progress(listed: ListedTarget): ReviewProgress? {
        val meta = ReviewMeta.load(git, listed.target.key) ?: return null
        val drafts = meta.drafts.orEmpty().count { !it.posted }
        if (meta.reviewed.isEmpty() && meta.verdict == null && drafts == 0) return null
        val changes = runCatching { git.changes(meta.range) }.getOrNull() ?: return null
        return ReviewProgress(meta.viewedNow(changes).size, changes.size, meta.verdict, meta.headMoved(listed.pr?.headSha), drafts, meta.reviewed.isNotEmpty())
    }

    /** For a review whose head moved, how many of the files you viewed the host marks changed since; null when it can't say. Runs the host's CLI. */
    fun changedSince(listed: ListedTarget, viewed: ViewedSync): Int? {
        val number = listed.pr?.number ?: return null
        val meta = ReviewMeta.load(git, listed.target.key) ?: return null
        val changes = git.changes(meta.range)
        return changedSince(meta.viewedNow(changes).map { it.path }, changes.map { it.path }, viewed.viewedStates(number).files, meta.unsent)
    }

    private fun branches(): List<ListedTarget> {
        val base = git.defaultBase()
        return git.remoteBranches().filter { it != base }.map {
            ListedTarget(ReviewTarget.forBranch(it, base), it.removePrefix("${GitClient.REMOTE}/"), null)
        }
    }
}
