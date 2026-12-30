package io.github.vatsarishabh22.reviewlens.core

/** `.git/review-lens/listed.json` (spec/README.md, Forks): the repository picked in a fork's menu, for each server. */
class ListedPick(git: GitClient) {
    /** The file's shape. */
    private class Saved(val repos: Map<String, String>? = null)

    private val file = ProjectFile(git, "listed.json", "which repository you picked", Saved::class.java)

    /** The full path of the repository picked on [server] (`acme/shop`); null before any pick, or when it can't be read. */
    fun repo(server: String): String? = runCatching { file.read()?.repos?.get(server.lowercase()) }.getOrNull()

    /** Remembers [repo] on [server]; null forgets the pick there, so gh's choice is listed again. */
    fun pick(server: String, repo: String?) {
        file.change { now -> Saved(now?.repos.orEmpty().let { if (repo == null) it - server.lowercase() else it + (server.lowercase() to repo) }) }
    }
}
