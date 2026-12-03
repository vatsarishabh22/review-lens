package io.github.vatsarishabh22.reviewlens.host.github

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.signin.OwnAccount
import io.github.vatsarishabh22.reviewlens.host.signin.SignInApp
import io.github.vatsarishabh22.reviewlens.host.signin.ownAccount
import io.github.vatsarishabh22.reviewlens.host.signin.tokensFor
import java.util.concurrent.ConcurrentHashMap

/**
 * GitHub as a [HostKind]: gh's account for origin's host, the repository gh works on, and for a list the one it lists
 * with origin's fork for the header's switch (spec/README.md, Forks).
 */
object GitHubKind : HostKind {
    override val unit = ReviewUnit.PR

    /** Each origin's fork answer this session, by account: a fork's parent doesn't change; null inside when it isn't one. */
    private class Looked(val fork: Fork?)
    private val forks = ConcurrentHashMap<String, Looked>()

    /** On every server: gh says whether it knows one, as before GitLab (spec/gitlab.md, Picking the host). */
    override fun claims(server: String) = true

    /** The account gh is signed in as on [server], on gh's repository; for a [list], on the repository it lists, with origin's fork. */
    override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean): Pick =
        connect(git, server, remotes, list, { ownAccount(server) }) { GhToken(git, server) }

    /**
     * [connect] with Review Lens's own account on [server] ([ownRead]) (spec/gitlab.md, Signing in) and [cli], gh's token, asked only
     * when there is none: an own account whose pair is gone gets the card naming it, never gh's account.
     */
    internal fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, ownRead: () -> OwnAccount?, cli: () -> TokenSource): Pick {
        // a keychain that didn't answer is said, never read as "not signed in": that would fall to gh's account
        val own = try { ownRead() } catch (e: CliException) { return Pick(null, e.message) }
        val none = Pick(null, signIn = SignInApp.of(server)?.server, account = own?.login)
        val tokens = tokensFor(own, cli) ?: return none
        val token = try {
            tokens.token(10_000)
        } catch (e: Exception) { // no account for the host, or gh not installed ("Cannot run program"), too old or stuck
            if (own != null) return Pick(null, e.message) // our own store didn't answer: said, no card, never gh's
            noTokenWhy(e)?.let { return none.copy(why = it) }
            null
        } ?: return none
        val gh = ghDefaultRepo(remotes) ?: return Pick(null) // no remote names a repository: the branches, no card
        val api = GitHubApi(server, token, tokens = tokens)
        val tool = "gh".takeIf { own == null }
        if (!list) return Pick(GitHubClient(api, gh), signIn = none.signIn, account = own?.login, cli = tool)
        val origin = git.originUrl()?.let(::remotePath)
        val looked = origin?.let(GitHubRepo::of)?.let { forkOf("$server/${it.path.lowercase()}/${token.hashCode()}") { GitHubClient(api, it).fork() } }
        val (repo, switch) = listedOf(gh, ghChose(remotes, gh, origin), looked, ListedPick(git).repo(), origin)
        return Pick(GitHubClient(api, repo), switch = switch, signIn = none.signIn, account = own?.login, cli = tool)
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
}

/** gh's token for [host]; each read stopped after the milliseconds given (10 s at most), as a keychain prompt nobody answers would hold it. */
class GhToken(private val git: GitClient, private val host: String) : TokenSource {
    // never logged: runCli logs only a failure's stderr
    override fun token(timeoutMs: Int): String? =
        runCli(git.root, "gh", "auth", "token", "--hostname", host, timeoutMs = minOf(timeoutMs, 10_000)).ifEmpty { null }

    /** gh's token now: a new sign-in meanwhile replaces the refused one (the transport drops it when it's the same). */
    override fun renewed(refused: String, timeoutMs: Int): String? = token(timeoutMs)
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
