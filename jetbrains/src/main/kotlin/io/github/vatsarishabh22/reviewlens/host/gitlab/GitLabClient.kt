package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import io.github.vatsarishabh22.reviewlens.core.*
import java.net.URLEncoder

/**
 * GitLab over its API ([api]) for [project] (`group/sub/app`): origin's, or a review's own through [on]. List, open and
 * read for now (spec/gitlab.md): threads, Finish, checks and Viewed come in later pieces, so they are null and the
 * services read them as not read.
 */
class GitLabClient(private val api: GitLabApi, private val project: String) : ReviewHost {
    override val name get() = GitLabKind.name
    override val repository get() = project
    override val server get() = api.host
    override val refused get() = api.refused

    /** [repository] on this account; a path with no group isn't a GitLab project, so it is refused, never this one in its place. */
    override fun on(repository: String): ReviewHost =
        if (repository.equals(project, ignoreCase = true)) this
        else repository.takeIf { '/' in it.trim('/') }?.let { GitLabClient(api, it) } ?: throw CliException("$repository isn't a GitLab project")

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

    override val threads: ThreadSync? get() = null
    override val finish: FinishSync? get() = null
    override val checks: ChecksSource? get() = null
    override val viewed: ViewedSync? get() = null

    private fun read(query: String) = api.query(query, mapOf("p" to project), READ_TIMEOUT_MS)
}

/** Spec rule 7: a read waits 30 s at most. */
private const val READ_TIMEOUT_MS = 30_000
