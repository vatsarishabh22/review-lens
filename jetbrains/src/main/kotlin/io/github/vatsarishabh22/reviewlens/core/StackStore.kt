package io.github.vatsarishabh22.reviewlens.core

import com.intellij.openapi.diagnostic.logger

/**
 * `.git/review-lens/stacks.json` (spec/README.md, Stacks): the parents the last list saw, and each stacked PR's own file
 * count by `<parent head>..<head>`, which two commit ids fix, so a count never goes stale: a push makes a new key. Runs
 * CLIs: call off EDT.
 */
class StackStore(git: GitClient) {
    /**
     * The file's shape, by listed repository and its server ([at], lower case `github.com/acme/shop`), so switching a fork's list
     * between it and its parent, or to a copy on another website, keeps each: [seen], PR number → its parent then; [counts], stack key → files. A file from 0.1.5 (one unnamed
     * repository's `parents`, flat `counts`) reads as empty: whose notes they were is unknown, and read against the
     * wrong repository's PR numbers they would make up a stack. Gson leaves a missing map null, hence the nullable fields.
     */
    private data class Saved(val seen: Map<String, Map<Int, SeenParent>>? = null, val counts: Map<String, Map<String, Int>>? = null)

    private val file = ProjectFile(git, "stacks.json", "what the last lists saw", Saved::class.java)

    /** The notes; none with a file that can't be read, as they are a cache. */
    private fun saved(): Saved = runCatching { file.read() }.getOrNull() ?: Saved()

    /** The counts kept for [repo]'s list ([at], any case). */
    fun counts(repo: String): Map<String, Int> = saved().counts?.get(repo.lowercase()).orEmpty()

    /** What the last list of [repo] ([at], any case) saw; none for a local origin, which lists no PRs. */
    fun parentsIn(repo: String?): Map<Int, SeenParent> = repo?.let { saved().seen?.get(it.lowercase()) }.orEmpty()

    /**
     * Each open PR's parent by the exact fact and the notes ([stackView]), writing down what it saw for the next list of
     * [repo]; another repository's notes are kept apart, as its PR numbers name other PRs (spec/README.md, Forks).
     */
    fun observe(prs: List<PullRequest>, repo: String): Map<Int, StackParent> = update { saved ->
        val all = saved.seen.orEmpty()
        stackView(prs, all[repo.lowercase()].orEmpty()).let { saved.copy(seen = all + (repo.lowercase() to it.seen)) to it.parents }
    }

    /**
     * The counts for [repo]'s [keys]: kept ones as they are, the rest asked of [compare] all at once; a key it can't answer
     * is left out. Saves only [keys]'s counts for [repo], so the keys of PRs that moved on drop out and another
     * repository's stay.
     */
    fun fill(repo: String, keys: Collection<String>, compare: (from: String, to: String) -> Int): Map<String, Int> {
        val kept = counts(repo).filterKeys { it in keys }
        val counts = kept + askAll(keys.filter { it !in kept }) { key -> compare(key.substringBefore(".."), key.substringAfter("..")) }
        update { saved -> saved.copy(counts = saved.counts.orEmpty() + (repo.lowercase() to counts)) to Unit }
        return counts
    }

    /**
     * One change of the file ([ProjectFile.change]: a list's notes and a count fill run on different threads). It is a cache of
     * what lists saw: one that can't be read or written is skipped, and the result still returned.
     */
    private fun <T> update(change: (Saved) -> Pair<Saved, T>): T {
        var made: Pair<Saved, T>? = null
        runCatching { file.change { now -> change(now ?: Saved()).also { made = it }.first.let { it.copy(seen = it.seen.orEmpty(), counts = it.counts.orEmpty()) } } }
            .onFailure { logger<StackStore>().info("stacks.json skipped", it) }
        return (made ?: change(Saved())).second
    }

    companion object {
        /** The listed repository as this file names it: a copy on another website has the same path, and its #7 is another review. */
        fun at(server: String, repository: String) = "$server/$repository"

        /**
         * Each stacked PR's key, for a PR still built on its parent's head: the bottom PR, a moved one and one stacked the
         * host's way compare with their base, whose count the host gives.
         */
        fun keys(prs: List<PullRequest>, parents: Map<Int, StackParent>): Map<Int, String> {
            val heads = prs.associate { it.number to it.headSha }
            return prs.mapNotNull { pr ->
                parents[pr.number]?.takeUnless { it.moved || it.onBranch }?.let { heads[it.number] }?.let { pr.number to "$it..${pr.headSha}" }
            }.toMap()
        }
    }
}
