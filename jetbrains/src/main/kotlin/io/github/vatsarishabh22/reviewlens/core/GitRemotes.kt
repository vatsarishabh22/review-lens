package io.github.vatsarishabh22.reviewlens.core

/** A remote: its [name], [url], and the repository `gh repo set-default` chose there ([resolved]: `base` or `owner/repo`). */
data class Remote(val name: String, val url: String, val resolved: String? = null)

/** [GitClient.remoteUrls]' fetch lines (`name<TAB>url (fetch)`) and [GitClient.remoteMarkers]' lines as [Remote]s, in name order. */
fun parseRemotes(urls: String, markers: String): List<Remote> {
    val resolved = markers.lines().mapNotNull { line ->
        val (key, value) = line.split(' ', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
        Regex("^remote\\.(.+)\\.gh-resolved$").find(key)?.let { it.groupValues[1] to value }
    }.toMap()
    // a partial clone prints its filter after it: `origin<TAB>url (fetch) [blob:none]` (git 2.54, measured)
    return urls.lines().mapNotNull { Regex("^(\\S+)\t(.+) \\(fetch\\)(?: \\[[^]]*])?$").find(it) }
        .map { Remote(it.groupValues[1], it.groupValues[2], resolved[it.groupValues[1]]) }.sortedBy { it.name }
}

/** The repository path in a remote URL (`acme/shop` from `git@github.com:acme/shop.git`), or null for a local path. */
fun remotePath(url: String): String? {
    val path = Regex("^[a-z+]+://[^/]+/(.+)$").find(url)?.groupValues?.get(1)
        ?: Regex("^(?:[^@/]+@)?[^/:]+:(?![/\\\\])(.+)$").find(url)?.groupValues?.get(1) ?: return null
    return path.trim('/').removeSuffix(".git").ifEmpty { null }
}
