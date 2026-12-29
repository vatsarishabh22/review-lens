package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.http.*
import java.net.URLEncoder

/** What [api]'s account can open on GitLab (spec/gitlab.md, Setting up a project, No remote). */
internal class GitLabRepositories(private val api: GitLabApi) : RepositoryFinder {
    override fun recent() = readAs(api.host, ::viewer) { api.get("projects?membership=true&order_by=last_activity_at&per_page=${RepositoryFinder.MOST}&simple=true", LIST_MS).asJsonArray.map(::repository) }

    // a page's address goes on after `/-/`: `acme/shop/-/merge_requests/7`
    override fun at(path: String) = path.substringBefore("/-/").let { project -> readOne(api.host, project, ::viewer) { read(project)?.let(::repository) } }

    override fun takes(repository: RemoteRepository, commits: List<String>): Boolean {
        for (commit in commits) try { api.get("${called(repository.path)}/repository/commits/$commit", CALL_MS); return true }
            catch (e: CliException) { if (e.status != 404) throw e }
        // an empty project, or one gone, answers 404 for a commit too (measured)
        return (read(repository.path) ?: throw gone(repository.path, api.host)).get("empty_repo")?.asBoolean == true
    }

    override fun isEmpty(repository: RemoteRepository) = api.isEmpty(repository.path, CALL_MS)

    private fun read(path: String): JsonObject? = found { api.project(path, CALL_MS) }

    private fun called(path: String) = "projects/${URLEncoder.encode(path, Charsets.UTF_8)}"

    private fun repository(json: JsonElement) = json.asJsonObject.let { RemoteRepository(it.get("path_with_namespace").asString, it.get("ssh_url_to_repo")?.takeUnless(JsonElement::isJsonNull)?.asString) }

    private fun viewer() = GitLabKind.whose(api, CALL_MS)

    private companion object {
        const val LIST_MS = 20_000
        const val CALL_MS = 15_000
    }
}
