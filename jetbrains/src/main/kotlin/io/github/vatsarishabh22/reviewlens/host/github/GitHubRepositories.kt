package io.github.vatsarishabh22.reviewlens.host.github

import com.google.gson.JsonElement
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.http.*

/** What [api]'s account can open on GitHub (spec/gitlab.md, Setting up a project, No remote). */
internal class GitHubRepositories(private val api: GitHubApi) : RepositoryFinder {
    override fun recent() = readAs(api.host, ::viewer) { api.get("user/repos?sort=pushed&per_page=${RepositoryFinder.MOST}", LIST_MS).asJsonArray.map(::repository) }

    override fun at(path: String): Repositories {
        // a page's address goes on below the repository: `acme/shop/pull/7`
        val repo = GitHubRepo.of(path.split('/').take(2).joinToString("/")) ?: throw CliException("$path doesn't name a repository on ${api.host}")
        return readOne(api.host, repo.path, ::viewer) { read(repo.path) }
    }

    override fun takes(repository: RemoteRepository, commits: List<String>): Boolean {
        // a commit only a fork of it has answers too (measured): that fork shares its history all the same
        for (commit in commits) try { api.get("repos/${repository.path}/git/commits/$commit", CALL_MS); return true }
            catch (e: CliException) { when (e.status) { 409 -> return true /* empty (measured) */; 404 -> Unit; else -> throw e } }
        // a repository gone, or not this account's to see, answers 404 for its commits too
        if (read(repository.path) == null) throw gone(repository.path, api.host)
        return false
    }

    override fun isEmpty(repository: RemoteRepository) = api.isEmpty(repository.path, CALL_MS)

    private fun read(path: String) = found { repository(api.get("repos/$path", CALL_MS)) }

    private fun repository(json: JsonElement) = json.asJsonObject.let { RemoteRepository(it.get("full_name").asString, it.get("ssh_url")?.takeUnless(JsonElement::isJsonNull)?.asString) }

    private fun viewer() = GhToken.loginOf(api, CALL_MS)

    private companion object {
        /** A list of 25 took 2.3 s, a single read 0.5 to 0.9 s (measured). */
        const val LIST_MS = 20_000
        const val CALL_MS = 15_000
    }
}
