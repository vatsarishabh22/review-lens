package io.github.vatsarishabh22.reviewlens.core

import java.security.MessageDigest

data class Commit(val sha: String, val subject: String, val author: String = "", val time: Long = 0) {
    val label get() = "${sha.take(7)}  $subject"
}

/** The review shows changes from [from] to [to]; the checkout sits at the PR head. */
data class ScopeRange(val from: String, val to: String)

/**
 * What a host calls one review: GitHub's pull request `#7` (key `pr-7`), GitLab's merge request `!5` (key `mr-5`;
 * spec/gitlab.md, What's the same). Each host names its own; a saved review's is read from its key.
 */
enum class ReviewUnit(
    val prefix: String, private val sign: String, val short: String, val noun: String,
    /** Whether the host keeps Viewed checkboxes for this kind of review; GitLab keeps them in the browser only (spec/gitlab.md). */
    val viewedOnHost: Boolean,
) {
    PR("pr", "#", "PR", "pull request", viewedOnHost = true),
    MR("mr", "!", "MR", "merge request", viewedOnHost = false);

    /** How the host names review [number] in text: `#7`, `!5`. */
    fun ref(number: Int) = "$sign$number"

    /** The noun opening a sentence: "Pull request". */
    val heading get() = noun.replaceFirstChar(Char::uppercaseChar)
}

/**
 * What is under review: a PR (listed by the host) or a plain remote branch (no host account). [repo] is the listed repository's full path when it isn't `origin`'s (a fork's parent): its
 * [base] is then the branch's bare name, fetched into a private ref, as no `origin/` ref holds it (spec/README.md, Forks).
 */
data class ReviewTarget(val key: String, val label: String, val prNumber: Int?, val head: String, val base: String, val repo: String? = null,
                        /** For a PR of origin's own (no [repo]): origin's repository when it was listed, so a review never follows origin moved. */
                        val origin: String? = null,
                        /** The project's own remote when it was listed, unless that is `origin`: say [ownRemote]. */
                        val remote: String? = null,
                        /** For a PR: the server it was listed on (`gitlab.com`), so a mirror with the same path never gets its calls; null when saved before 0.2.0. */
                        val server: String? = null) {
    /** The remote this review is fetched from when it is in the project's own repository (no [repo]). */
    val ownRemote get() = remote ?: GitClient.REMOTE

    /** The base branch's name on its repository (`main`). */
    val baseBranch get() = if (repo == null) base.removePrefix("$ownRemote/") else base

    /** The reviewed branch's name, without the project's own remote (`feat/export`). */
    val headBranch get() = head.removePrefix("$ownRemote/")

    /** This target on base [branch], kept on the repository it is in. */
    fun onBase(branch: String) = copy(base = baseOn(branch, repo, ownRemote))

    /** The host's kind of review, read from its key, so a saved review is named right with no host signed in; a branch has none and falls back to [ReviewUnit.PR]: say [called]. */
    val unit get() = ReviewUnit.entries.firstOrNull { key.startsWith("${it.prefix}-") } ?: ReviewUnit.PR

    /** What is under review, in a sentence: "PR", "MR", or "branch". */
    val called get() = if (reviewable) unit.short else "branch"

    /** The same as a heading: "Pull request", "Merge request", or "Branch". */
    val heading get() = if (reviewable) unit.heading else "Branch"

    /** How the host names this review in text (`#7`, `!5`), or null for a branch. */
    val ref get() = prNumber?.let { unit.ref(it) }

    /** The key of review [number] in this one's repository, its stack parent's. */
    fun keyOf(number: Int) = key.replaceFirst("${unit.prefix}-$prNumber", "${unit.prefix}-$number")

    /** A review on the host: Finish posts to it and Viewed syncs with it; a branch has neither. */
    val reviewable get() = prNumber != null

    companion object {
        /**
         * Review [number]'s key: `pr-7` (`mr-7` for [unit] MR) in the repository of the remote called `origin`, `pr-7-<code>` in [repo] on [server]
         * (spec/README.md, The state), so a review of another repository never shares a saved review with origin's of the same number.
         */
        fun keyOf(number: Int, repo: String? = null, server: String? = null, unit: ReviewUnit): String {
            if (repo == null) return "${unit.prefix}-$number"
            val sha = MessageDigest.getInstance("SHA-1").digest("${requireNotNull(server)}/$repo".lowercase().toByteArray())
            return "${unit.prefix}-$number-" + sha.take(4).joinToString("") { "%02x".format(it) }
        }

        // [key] names the state file `.git/review-lens/<key>.json`: the pr- and branch- prefixes keep a branch named
        // "active" or "pr-7" from overwriting the review in progress or another PR's state.
        fun forPr(number: Int, title: String, head: String, base: String, repo: String? = null, server: String? = null, origin: String? = null, remote: String = GitClient.REMOTE, unit: ReviewUnit) =
            // a remote of another name: with the code, as `origin` may be added later for another repository (your fork)
            ReviewTarget(keyOf(number, repo ?: origin.takeIf { remote != GitClient.REMOTE }, server, unit), "${unit.ref(number)} $title", number, head, base, repo, origin.takeIf { repo == null },
                remote.takeIf { repo == null && it != GitClient.REMOTE }, server)

        /** [ReviewTarget.base] for [branch]: `origin/<branch>` on the project's own [remote], or the bare name in another repository ([repo]). */
        fun baseOn(branch: String, repo: String?, remote: String = GitClient.REMOTE) = if (repo == null) "$remote/$branch" else branch

        fun forBranch(remoteBranch: String, base: String, remote: String = GitClient.REMOTE) = ReviewTarget(
            // another remote's name stays in the key, so `origin` added later keeps its own branch of that name apart
            "branch-" + remoteBranch.removePrefix("${GitClient.REMOTE}/").replace(Regex("[^A-Za-z0-9._-]"), "_"), remoteBranch, null, remoteBranch, base,
            remote = remote.takeIf { it != GitClient.REMOTE })
    }
}

/**
 * Turns the commits picked in the scope popup into a range. [commits] are newest first, as `git log` lists them.
 * No pick, or every commit, means the whole PR from [mergeBase]; a contiguous pick covers oldest-picked^..newest-picked.
 */
fun resolveScope(mergeBase: String, commits: List<Commit>, picked: Collection<Commit>): ScopeRange {
    require(commits.isNotEmpty()) { "Nothing to review: the branch has no commits beyond its base" }
    if (picked.isEmpty() || picked.size == commits.size) return ScopeRange(mergeBase, commits.first().sha)
    val indexes = picked.map { commits.indexOf(it) }
    return ScopeRange("${commits[indexes.max()].sha}^", commits[indexes.min()].sha)
}

/**
 * The scope list's checked commit indexes after the reviewer clicks [index] (0 = newest). A scope is one git range, so
 * checking fills the gap to the other picks, and unchecking a middle commit keeps only the part newer than it.
 */
fun toggleScope(picked: Set<Int>, index: Int): Set<Int> = when {
    index !in picked -> (picked + index).let { (it.min()..it.max()).toSet() }
    else -> picked.filter { it < index }.toSet().ifEmpty { picked - index }
}

/** The index before [index] in a list of [size], wrapping to the last; -1 (not in the list) also starts from the last. */
fun previousIndex(size: Int, index: Int): Int = if (index <= 0) size - 1 else index - 1

/**
 * "Since your last review": the commits pushed after [seenHead] up to the PR head. Null when nothing is new, or when
 * [seenHead] is no longer in the PR's history (a force-push rewrote it).
 */
fun sinceLastReview(head: String, commits: List<Commit>, seenHead: String?): Pair<ScopeRange, String>? {
    val newCommits = commits.indexOfFirst { it.sha == seenHead } // commits are newest first, so the index counts what's new
    if (seenHead == null || newCommits <= 0) return null
    return ScopeRange(seenHead, head) to "Since your last review ($newCommits)"
}

/**
 * The saved scope ([range] and its [label]) as picks among [commits] now (0 = newest), selected at the next Start: the
 * commits picked, or those "Since your last review" covered. None for a whole review, whose start may be a listed
 * commit once its stack changed, once an end of the pick is gone (a force-push), or when they are every commit now.
 */
fun savedPicks(range: ScopeRange, label: String, commits: List<Commit>): Set<Int> {
    val newest = commits.indexOfFirst { it.sha == range.to }
    val from = commits.indexOfFirst { it.sha == range.from.removeSuffix("^") }
    if (label.startsWith(ALL_COMMITS) || newest < 0 || from < 0) return emptySet()
    return (newest..if (range.from.endsWith("^")) from else from - 1).toSet().takeIf { it.size < commits.size }.orEmpty()
}

private const val ALL_COMMITS = "All commits"

fun scopeLabel(commits: List<Commit>, picked: Collection<Commit>): String = when {
    picked.isEmpty() || picked.size == commits.size -> "$ALL_COMMITS (${commits.size})"
    picked.size == 1 -> "Commit ${picked.first().sha.take(7)}"
    else -> "${picked.size} of ${commits.size} commits"
}
