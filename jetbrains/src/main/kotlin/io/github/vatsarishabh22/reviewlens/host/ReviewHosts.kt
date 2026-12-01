package io.github.vatsarishabh22.reviewlens.host

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.github.*
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * What a pick found: the [host] (none means the branch list), [why] there is none when the user can act on it (an old
 * `gh`), and for a list, what the header's [switch] offers (spec/README.md, Forks).
 */
data class Pick(val host: ReviewHost?, val why: String? = null, val switch: Switch = Switch())

/**
 * Picks a checkout's host as spec/gitlab.md says: `origin`'s host, then the account signed in to it (`gh`'s, read once
 * per pick and kept in memory only). GitHub is the only one yet; none means the branch list. Two picks, two jobs: a
 * review's calls need the account only, as each names its own repository ([forReview]); only a list load ([forList])
 * decides which repository is listed. Remembered per checkout; the list picks again on every load, so signing in or out
 * shows there.
 */
object ReviewHosts {
    private val picked = ConcurrentHashMap<Path, Pick>()

    /** Each origin's fork answer this session, by account: a fork's parent doesn't change; null inside when it isn't one. */
    private class Looked(val fork: Fork?)
    private val forks = ConcurrentHashMap<String, Looked>()

    /**
     * The host and account for [git]'s calls; a pick that found none is tried again, as a review never reloads the list (a
     * keychain prompt allowed since, a sign-in). ponytail: two calls at once may both pick; a pick is a `gh auth token`,
     * so a lock isn't worth it. A miss is never kept, so the next call after a prompt is allowed works (measured: 1.8 s);
     * while a prompt waits, each call waits out gh's 10 s (measured: a reload 20 s, a Finish's reads 20 s). Keeping a miss
     * per action would save 10 to 20 s in that rare state, at the cost of an action passed through every service.
     */
    fun of(git: GitClient): ReviewHost? = picked[git.root]?.host ?: pick(git, list = false).also { picked[git.root] = it }.host

    /**
     * The picked host's [ReviewHost.name] for UI text, read without picking (picking runs `ssh`/`gh`, never on EDT). The PR
     * list and a restored review pick first, so the fallback shows only before either has run.
     */
    fun nameOf(git: GitClient?): String = git?.let { picked[it.root]?.host?.name } ?: "your code host"

    /** [of] for a call that can't go on without the host; the balloon's title already says which call. */
    fun required(git: GitClient): ReviewHost = of(git) ?: throw notSignedIn(git)

    /**
     * [required] for the review of [target], naming its own repository (spec/README.md, Forks): whatever the list shows
     * now (a switch, an upstream added, a lookup that failed), its threads, Viewed and Finish reach the PR it was started on.
     */
    fun forReview(git: GitClient, target: ReviewTarget): ReviewHost = onRepositoryOf(git, required(git), target)

    /**
     * [host] naming [target]'s repository: its own, else origin's. Origin naming none (removed, renamed or a local path
     * since the review started), or another than when the PR was listed (`gh repo fork --remote` points it at your fork),
     * is refused, never followed: that repository's #7 is another pull request.
     */
    fun onRepositoryOf(git: GitClient, host: ReviewHost, target: ReviewTarget): ReviewHost {
        target.repo?.let { return host.on(it) }
        val now = git.originUrl()?.let(::remotePath) ?: throw CliException("Can't tell which repository this review is on: `origin` no longer names one")
        target.origin?.takeUnless { it.equals(now, ignoreCase = true) }?.let { throw CliException("This review is on $it, but `origin` now names $now: point `origin` back to $it, or exit the review") }
        return host.on(now)
    }

    /** The repository [target] is in (`acme/shop`): its own, else origin's when listed, else origin's now; null for a local-path origin. */
    fun repositoryOf(git: GitClient, target: ReviewTarget): String? = target.repo ?: target.origin ?: git.originUrl()?.let(::remotePath)

    /** No host for [git]: the reason the last pick found (an old `gh`), else sign in. */
    fun notSignedIn(git: GitClient) = noHost(picked[git.root]?.why)

    /** A list load's pick, whole: the host naming the repository to list, origin's fork and why there is no host. */
    fun forList(git: GitClient): Pick = pick(git, list = true).also { picked[git.root] = it }

    /**
     * Where [repo] is fetched from (spec/README.md, Forks): the remote on origin's host that names it, with its own URL and
     * credentials, by name so git rewrites its URL once; else origin's URL with the path swapped; null for a local origin.
     */
    fun fetchSource(git: GitClient, repo: String): String? =
        originsHost(git)?.second?.firstOrNull { remotePath(it.url).equals(repo, ignoreCase = true) }?.name ?: git.originUrl()?.let { withPath(it, repo) }

    /** origin's host (an SSH alias resolved to its real name) and the remotes on it, as gh reads them; null for a local origin. */
    private fun originsHost(git: GitClient): Pair<String, List<Remote>>? {
        val aliases = HashMap<String, String>()
        fun hostOf(remote: RemoteHost) = resolvedHost(remote) { alias -> aliases.getOrPut(alias) { sshHostname(git.root, alias) } }
        val host = hostOf(remoteHost(git.originUrl() ?: return null) ?: return null)
        return host to parseRemotes(git.remoteUrls(), git.remoteMarkers()).filter { r -> remoteHost(r.url)?.let(::hostOf) == host }
    }

    /** gh's token for [host] now; stopped after [timeoutMs] (10 s at most), as a keychain prompt nobody answers would hold it. */
    private fun ghToken(git: GitClient, host: String, timeoutMs: Int = 10_000) =
        runCli(git.root, "gh", "auth", "token", "--hostname", host, timeoutMs = minOf(timeoutMs, 10_000)).ifEmpty { null }

    /** The host and account for [git], on gh's repository; for a [list], on the repository it lists, with origin's fork. */
    private fun pick(git: GitClient, list: Boolean): Pick {
        val none = Pick(null)
        val (host, remotes) = originsHost(git) ?: return none
        // the token is gh's account for this host; never logged (runCli logs only a failure's stderr)
        val token = try {
            ghToken(git, host)
        } catch (e: Exception) { // no account for the host, or gh not installed ("Cannot run program"), too old or stuck
            noTokenWhy(e)?.let { return Pick(null, it) }
            null
        } ?: return none
        val gh = ghDefaultRepo(remotes) ?: return none
        val api = GitHubApi(host, token, reread = { left -> runCatching { ghToken(git, host, left) }.getOrNull() })
        if (!list) return Pick(GitHubClient(api, gh))
        val origin = git.originUrl()?.let(::remotePath)
        val looked = origin?.let(GitHubRepo::of)?.let { forkOf("$host/${it.path.lowercase()}/${token.hashCode()}") { GitHubClient(api, it).fork() } }
        val (repo, switch) = listedOf(gh, ghChose(remotes, gh, origin), looked, ListedPick(git).repo(), origin)
        return Pick(GitHubClient(api, repo), switch = switch)
    }

    /**
     * origin's fork answer ([lookup], under its own short time limit), asked whatever gh chose, so the header can switch
     * from any list of the fork or its parent. Kept by [key] (host, path, account: another account may read a parent this
     * one can't) only when it is final: a parent, or not a fork. A failure, or a parent this account can't read, is asked
     * again at the next list.
     */
    internal fun forkOf(key: String, lookup: () -> Fork?): Result<Fork?> {
        forks[key]?.let { return Result.success(it.fork) }
        return runCatching(lookup).onSuccess { if (it == null || it.parent != null) forks[key] = Looked(it) }
    }

    /**
     * The repository to list and its header's switch (spec/README.md, Forks): [listedRepo] from the fork lookup ([looked],
     * null for a local origin), except your [pick] as it is while the lookup got no answer, which leaves the list
     * unconfirmed whatever it shows; gh's [gh] offered beside the rest when it is none of them.
     */
    internal fun listedOf(gh: GitHubRepo, chose: Boolean, looked: Result<Fork?>?, pick: String?, origin: String?): Pair<GitHubRepo, Switch> {
        val fork = looked?.getOrNull()
        val unconfirmed = looked?.isFailure == true
        val repo = pick?.takeIf { unconfirmed }?.let(GitHubRepo::of) ?: listedRepo(gh, chose, fork, pick, origin)
        val ghDefault = gh.path.takeIf { p -> listOfNotNull(origin, fork?.parent, repo.path.takeIf { unconfirmed }).none { it.equals(p, ignoreCase = true) } }
        return repo to Switch(fork, ghDefault, unconfirmed)
    }

    /** Whether gh chose [gh] over [origin]'s own repository: a `set-default` marker (even one naming origin), or a remote ranked above it. */
    internal fun ghChose(remotes: List<Remote>, gh: GitHubRepo, origin: String?) = remotes.any { it.resolved != null } || !gh.path.equals(origin, ignoreCase = true)

    /**
     * The repository to list (spec/README.md, Forks): your [pick] when it names [origin] (known without a lookup) or
     * [fork]'s parent; else gh's [gh] when gh [chose] it (a marker, or a remote ranked above origin); else the fork's
     * parent; else origin, [gh].
     */
    internal fun listedRepo(gh: GitHubRepo, chose: Boolean, fork: Fork?, pick: String?, origin: String?): GitHubRepo {
        listOfNotNull(origin, fork?.parent).firstOrNull { it.equals(pick, ignoreCase = true) }?.let(GitHubRepo::of)?.let { return it }
        if (chose || fork == null) return gh
        return fork.parent?.let(GitHubRepo::of) ?: gh
    }

    /**
     * Why `gh auth token` gave no token, when the user can act on it; null for no account, so sign in. A gh before 2.17
     * has no `auth token --hostname` ("unknown flag: --hostname", or "unknown command" for `token`, measured on 2.103).
     */
    internal fun noTokenWhy(e: Exception): String? = when {
        e.message.orEmpty().startsWith("unknown ") -> "Update gh to 2.17 or later to reach GitHub"
        (e as? CliException)?.timedOut == true -> "${e.message}; check for a keychain prompt" // a prompt nobody answers
        else -> null
    }

    /** What ssh connects to for [alias]: an `~/.ssh/config` Host alias (`github-personal`) names its real HostName. */
    private fun sshHostname(root: Path, alias: String): String =
        runCatching { parseSshHostname(runCli(root, "ssh", "-G", alias, timeoutMs = 10_000)) }.getOrNull()?.let(::sshHost) ?: alias
}

/** The failure of a call that needs a host none was picked for: [why] when the pick said one (an old `gh`), else sign in. */
fun noHost(why: String?) = CliException(why ?: "Sign in to this repository's host", unsent = true)

/** A remote's host [name], and whether it is reached over SSH (so it may be an `~/.ssh/config` alias). */
data class RemoteHost(val name: String, val ssh: Boolean)

/**
 * The host in a remote URL as written: `https://`, `ssh://` and scp-like `git@host:owner/repo`; null for a local path
 * or `file://`. Its case is kept, as ssh matches an alias's `Host` line case-sensitively (measured: `GitHub-Work`
 * resolved, `github-work` didn't); [resolvedHost] lowercases.
 */
fun remoteHost(url: String): RemoteHost? {
    // file:///path has no host to match; a scp-like URL is `host:path` with no slash after the colon (C:/ is a path)
    Regex("^([a-z+]+)://(?:[^@/]*@)?([^/:]+)").find(url)?.let { return RemoteHost(it.groupValues[2], it.groupValues[1].contains("ssh")) }
    return Regex("^(?:[^@/]+@)?([^/:]+):(?!/)").find(url)?.let { RemoteHost(it.groupValues[1], true) }
}

/** The host [remote] reaches, an SSH alias resolved by [ssh] as written, then in lower case, as gh reads one (`GitHub.com` is github.com). */
fun resolvedHost(remote: RemoteHost, ssh: (String) -> String): String = (if (remote.ssh) ssh(remote.name) else remote.name).lowercase()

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
        ?: Regex("^(?:[^@/]+@)?[^/:]+:(?!/)(.+)$").find(url)?.groupValues?.get(1) ?: return null
    return path.trim('/').removeSuffix(".git").ifEmpty { null }
}

/**
 * The repository `gh` works on in a checkout with these [remotes] (all on one host), the remotes ranked `upstream`,
 * `github`, `origin` in any case, then the rest by name: the first one `gh repo set-default` marked (`gh-resolved`: `base`
 * names its remote, `owner/repo` or `host/owner/repo` the repository), else the first that names a repository (gh 2.103.3,
 * measured). Null when none does.
 */
fun ghDefaultRepo(remotes: List<Remote>): GitHubRepo? {
    val rank = listOf("upstream", "github", "origin")
    val ranked = remotes.sortedWith(compareBy({ rank.indexOf(it.name.lowercase()).let { i -> if (i < 0) rank.size else i } }, { it.name }))
    ranked.firstNotNullOfOrNull { r ->
        if (r.resolved == "base") remotePath(r.url)?.let(GitHubRepo::of) else r.resolved?.split('/')?.takeLast(2)?.joinToString("/")?.let(GitHubRepo::of)
    }?.let { return it }
    return ranked.firstNotNullOfOrNull { remotePath(it.url)?.let(GitHubRepo::of) }
}

/**
 * The repository a list of [repository]'s PRs keeps in its targets: null when it is [originUrl]'s own (any case, a
 * `.git` suffix or not), or when origin is a local path, which names no repository on a host.
 */
fun listedRepo(originUrl: String?, repository: String): String? {
    val origin = originUrl?.let(::remotePath) ?: return null
    return repository.takeUnless { it.equals(origin, ignoreCase = true) }
}

/**
 * [url] with its repository path swapped for [path], keeping the scheme, user, host or SSH alias, port and `.git`, so a
 * fork's parent is reached the way origin is (spec/README.md, Forks); null for a local path.
 */
fun withPath(url: String, path: String): String? {
    val old = remotePath(url) ?: return null
    val at = url.lastIndexOf(old)
    return url.substring(0, at) + path + url.substring(at + old.length)
}


/** The host an SSH HostName serves: GitHub's SSH over port 443 (`ssh.github.com`, GitHub's documented setup) is github.com. */
fun sshHost(hostname: String): String = if (hostname == "ssh.github.com") "github.com" else hostname

/** The `hostname` line of `ssh -G` output. */
fun parseSshHostname(output: String): String? =
    output.lineSequence().firstOrNull { it.startsWith("hostname ") }?.removePrefix("hostname ")?.trim()?.ifEmpty { null }
