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
 * [GitClient.REMOTE] when there is one, else of those naming a repository on a server `upstream`, else the first by name
 * (a deploy remote sorts before it); else the first.
 */
fun ownRemote(remotes: List<Remote>): Remote? {
    val onServer = remotes.filter { remotePath(it.url) != null }
    return remotes.firstOrNull { it.name == GitClient.REMOTE } ?: onServer.firstOrNull { it.name == "upstream" } ?: onServer.firstOrNull() ?: remotes.firstOrNull()
}

/** The repository path in a remote URL (`acme/shop` from `git@github.com:acme/shop.git`), or null for a local path. */
fun remotePath(url: String): String? {
    val path = Regex("^[a-z+]+://[^/]+/(.+)$").find(url)?.groupValues?.get(1)
        ?: Regex("^(?:[^@/]+@)?[^/:]+:(?![/\\\\])(.+)$").find(url)?.groupValues?.get(1) ?: return null
    return path.trim('/').removeSuffix(".git").ifEmpty { null }
}

/** A remote's host [name], an `https://` address's own port with it (`git.acme.com:8443`), and whether it is reached over SSH (so it may be an `~/.ssh/config` alias). */
data class RemoteHost(val name: String, val ssh: Boolean)

/**
 * The host in a remote URL as written: `https://`, `ssh://` and scp-like `git@host:owner/repo`; null for a local path
 * or `file://`. An `https://` address on another port is another server: every call goes to that port, never to what answers on the
 * usual one. SSH's port, and plain HTTP's, says nothing of it. Its case is kept, as ssh matches an alias's `Host` line case-sensitively (measured: `GitHub-Work`
 * resolved, `github-work` didn't); [resolvedHost] lowercases.
 */
fun remoteHost(url: String): RemoteHost? {
    // file:///path has no host to match; a scp-like URL is `host:path` with no slash after the colon (`C:/` and `C:\` are paths)
    Regex("^([a-z+]+)://(?:[^@/]*@)?([^/:]+)(?::0*(\\d+))?").find(url)?.destructured?.let { (scheme, host, port) ->
        return RemoteHost(if (scheme == "https" && port !in setOf("", "443")) "$host:$port" else host, scheme.contains("ssh"))
    }
    return Regex("^(?:[^@/]+@)?([^/:]+):(?![/\\\\])").find(url)?.let { RemoteHost(it.groupValues[1], true) }
}

/** The host [remote] reaches, an SSH alias resolved by [ssh] as written, then in lower case, as gh reads one (`GitHub.com` is github.com). */
fun resolvedHost(remote: RemoteHost, ssh: (String) -> String): String = (if (remote.ssh) ssh(remote.name) else remote.name).lowercase()

/** The `hostname` line of `ssh -G` output. */
fun parseSshHostname(output: String): String? =
    output.lineSequence().firstOrNull { it.startsWith("hostname ") }?.removePrefix("hostname ")?.trim()?.ifEmpty { null }
