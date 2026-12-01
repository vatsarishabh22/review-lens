package io.github.vatsarishabh22.reviewlens.core

import com.google.gson.GsonBuilder
import com.intellij.openapi.diagnostic.logger
import java.nio.file.Files

/**
 * `.git/review-lens/stacks.json` (spec/README.md, Stacks): the parents the last list saw, and each stacked PR's own file
 * count by `<parent head>..<head>`, which two commit ids fix, so a count never goes stale: a push makes a new key. Runs
 * CLIs: call off EDT.
 */
class StackStore(private val git: GitClient) {
    /**
     * The file's shape, by listed repository (lower case `acme/shop`), so switching a fork's list between it and its parent
     * keeps both: [seen], PR number → its parent then; [counts], stack key → files. A file from 0.1.5 (one unnamed
     * repository's `parents`, flat `counts`) reads as empty: whose notes they were is unknown, and read against the
     * wrong repository's PR numbers they would make up a stack. Gson leaves a missing map null, hence the nullable fields.
     */
    private data class Saved(val seen: Map<String, Map<Int, SeenParent>>? = null, val counts: Map<String, Map<String, Int>>? = null)

    private val file get() = git.gitDir.resolve("review-lens/stacks.json")

    private fun saved(): Saved = runCatching { GSON.fromJson(Files.readString(file), Saved::class.java) }.getOrNull() ?: Saved()

    /** The counts kept for [repo]'s list (`acme/shop`, any case). */
    fun counts(repo: String): Map<String, Int> = saved().counts?.get(repo.lowercase()).orEmpty()

    /** What the last list of [repo] (`acme/shop`, any case) saw; none for a local origin, which lists no PRs. */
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
     * One read-modify-write at a time (a list's notes and a count fill run on different threads), the file replaced
     * whole by a move, so a reader never sees it half written and neither write drops the other's half. The file is
     * a cache of what lists saw: one that can't be written is logged and skipped, and the result still returned.
     */
    private fun <T> update(change: (Saved) -> Pair<Saved, T>): T = synchronized(LOCK) {
        val (next, result) = change(saved())
        runCatching { writeWhole(file, GSON.toJson(next.copy(seen = next.seen.orEmpty(), counts = next.counts.orEmpty()))) }
            .onFailure { logger<StackStore>().info("stacks.json not written", it) }
        result
    }

    companion object {
        private val GSON = GsonBuilder().setPrettyPrinting().create()

        // ponytail: one lock for every repository's file; writes are rare and quick, so a lock per file isn't worth it
        private val LOCK = Any()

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
