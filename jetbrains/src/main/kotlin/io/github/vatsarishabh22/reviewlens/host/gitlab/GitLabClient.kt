package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import io.github.vatsarishabh22.reviewlens.core.*
import java.net.URLEncoder

/**
 * GitLab over its API ([api]) for [project] (`group/sub/app`): origin's, or a review's own through [on]. [changedLines] reads
 * the checkout's changed lines between two commits, for where a comment goes ([GitLabFinish]).
 */
class GitLabClient(private val api: GitLabApi, private val project: String, private val changedLines: (ScopeRange) -> Map<String, LineChanges>) : ReviewHost, ThreadSync, ChecksSource {
    override val name get() = GitLabKind.name
    override val repository get() = project
    override val server get() = api.host
    override val refused get() = api.refused

    /** [repository] on this account; a path with no group isn't a GitLab project, so it is refused, never this one in its place. */
    override fun on(repository: String): ReviewHost =
        if (repository.equals(project, ignoreCase = true)) this
        else repository.takeIf { '/' in it.trim('/') }?.let { GitLabClient(api, it, changedLines) } ?: throw CliException("$repository isn't a GitLab project")

    override fun isEmpty() = api.isEmpty(project, READ_TIMEOUT_MS)

    override fun headRef(number: Int) = "refs/merge-requests/$number/head"

    /**
     * Open MRs from four reads run alongside; a failed commits, counts or reviewers read leaves its part unknown, and only the
     * MRs' own read fails the list (16 reads at once answered 200 all 32 times, measured, so no read waits for another).
     */
    override fun openPullRequests(): OpenReviews {
        val pool = ApplicationManager.getApplication()
        val (commits, counts, reviewers) = listOf(COMMIT_IDS_QUERY, COUNTS_QUERY, REVIEWERS_QUERY).map { q -> pool.executeOnPooledThread<JsonObject?> { runCatching { read(q) }.getOrNull() } }
        return gitlabList(read(MERGE_REQUESTS_QUERY), commits.get(), counts.get(), reviewers.get())
    }

    /**
     * Files [to] changes on top of where it left [from] (GitLab's compare from their merge base, as GitHub's `...`); no cap
     * up to 2,092 files, measured. A compare GitLab cut short (`compare_timeout`) leaves the count unknown.
     */
    override fun changedFiles(from: String, to: String): Int {
        val answer = api.get("projects/${URLEncoder.encode(project, Charsets.UTF_8)}/repository/compare?from=$from&to=$to", READ_TIMEOUT_MS).asJsonObject
        if (answer.get("compare_timeout")?.asBoolean == true) throw CliException("GitLab's compare was cut short")
        return answer.getAsJsonArray("diffs")?.size() ?: 0
    }

    override val threads: ThreadSync get() = this
    override val finish: FinishSync get() = GitLabFinish(api, project, changedLines, this)
    override val checks: ChecksSource get() = this
    override val viewed: ViewedSync? get() = null

    /** Everyone's threads on the diff of MR [number], every page. */
    override fun reviewThreads(number: Int): List<ReviewThread> =
        parseDiscussions(api.pages(DISCUSSIONS_QUERY, mapOf("p" to project, "n" to "$number"), READ_TIMEOUT_MS, ::discussionsPage))

    override fun checks(number: Int): Checks = parsePipeline(api.query(PIPELINE_QUERY, mapOf("p" to project, "n" to "$number"), READ_TIMEOUT_MS))

    /**
     * GitLab keeps no Viewed ticks, so each file you [viewed] is held against git's id of it at [head] (spec/gitlab.md, Files
     * changed since your review). A renamed file's old name counts as a file of the MR only when there is one again.
     * ponytail: a submodule has no id there, so a viewed one always counts as changed; its commit is in `repository.tree`.
     */
    override fun viewedSince(number: Int, head: String, scope: List<FileChange>, viewed: List<FileChange>): Map<String, ViewedState> {
        val read = api.oneRead(READ_TIMEOUT_MS)
        val files = PushedFiles.paths(read(PushedFiles.QUERY, mapOf("p" to project, "n" to "$number")), head)
        val left = scope.mapNotNull { it.oldPath }.toSet()
        val ids = mutableMapOf<String, String>()
        for (paths in (viewed.map { it.path } + left).distinct().chunked(PushedFiles.IDS_AT_ONCE))
            ids += PushedFiles.ids(read(PushedFiles.IDS_QUERY, mapOf("p" to project, "ref" to head, "paths" to paths)))
        return files.filter { it !in left || it in ids }.associateWith { ViewedState.UNVIEWED } +
            viewed.associate { it.path to if (it.isAt(ids[it.path])) ViewedState.VIEWED else ViewedState.DISMISSED }
    }

    override fun resolveThread(threadId: String, resolved: Boolean) = api.mutate("discussionToggleResolve", RESOLVE, mapOf("id" to threadId, "resolve" to resolved), WRITE_TIMEOUT_MS)
    override fun editComment(commentId: String, body: String) = api.mutate("updateNote", EDIT_NOTE, mapOf("id" to commentId, "body" to body), WRITE_TIMEOUT_MS)
    override fun deleteComment(commentId: String) = api.mutate("destroyNote", DELETE_NOTE, mapOf("id" to commentId), WRITE_TIMEOUT_MS)

    private fun read(query: String) = api.query(query, mapOf("p" to project), READ_TIMEOUT_MS)
}

/** Spec rule 7: a read waits 30 s at most, a write 60 s. */
internal const val READ_TIMEOUT_MS = 30_000
internal const val WRITE_TIMEOUT_MS = 60_000
