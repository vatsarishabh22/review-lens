package io.github.vatsarishabh22.reviewlens.core

/** A remote: its [name], [url], and the repository `gh repo set-default` chose there ([resolved]: `base` or `owner/repo`). */
data class Remote(val name: String, val url: String, val resolved: String? = null)

/** [GitClient.remoteUrls]' fetch lines (`name<TAB>url (fetch)`) as [Remote]s, in name order. */
fun parseRemotes(urls: String): List<Remote> =
    // a partial clone prints its filter after it: `origin<TAB>url (fetch) [blob:none]` (git 2.54, measured)
    urls.lines().mapNotNull { Regex("^(\\S+)\t(.+) \\(fetch\\)(?: \\[[^]]*])?$").find(it) }
        .map { Remote(it.groupValues[1], it.groupValues[2]) }.sortedBy { it.name }

/**
 * The project's own remote among [remotes] (spec/gitlab.md, Setting up a project), whose repository is listed and reviewed:
 * the one [chosen] between two websites while it is there, else [GitClient.REMOTE] when there is one, else of those naming a repository on a server `upstream`, else the first by name
 * (a deploy remote sorts before it); else the first.
 */
fun ownRemote(remotes: List<Remote>, chosen: String? = null): Remote? {
    val onServer = remotes.filter { remotePath(it.url) != null }
    return remotes.firstOrNull { it.name == chosen } ?: remotes.firstOrNull { it.name == GitClient.REMOTE } ?: onServer.firstOrNull { it.name == "upstream" } ?: onServer.firstOrNull() ?: remotes.firstOrNull()
}

/** The repository path in a remote URL (`acme/shop` from `git@github.com:acme/shop.git`), or null for a local path. */
fun remotePath(url: String): String? {
    val path = Regex("^[a-z+]+://[^/]+/(.+)$").find(url)?.groupValues?.get(1)
        ?: Regex("^(?:[^@/]+@)?[^/:]+:(?![/\\\\])(.+)$").find(url)?.groupValues?.get(1) ?: return null
    return path.trim('/').removeSuffix(".git").ifEmpty { null }
}
