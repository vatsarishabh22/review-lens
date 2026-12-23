package io.github.vatsarishabh22.reviewlens.host.github

import com.google.gson.JsonObject
import com.intellij.util.EnvironmentUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.signin.OwnAccount
import io.github.vatsarishabh22.reviewlens.host.signin.SignInApp
import io.github.vatsarishabh22.reviewlens.host.signin.TokenAccount
import io.github.vatsarishabh22.reviewlens.host.signin.noToken
import io.github.vatsarishabh22.reviewlens.host.signin.ownAccount
import io.github.vatsarishabh22.reviewlens.host.signin.standInUnasked
import io.github.vatsarishabh22.reviewlens.host.signin.tokensFor
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap

/**
 * GitHub as a [HostKind]: gh's account for origin's host, the repository gh works on, and for a list the one it lists
 * with origin's fork for the header's switch (spec/README.md, Forks).
 */
object GitHubKind : HostKind {
    override val name = "GitHub"
    override val unit = ReviewUnit.PR

    /** Each origin's fork answer this session, by account: a fork's parent doesn't change; null inside when it isn't one. */
    private class Looked(val fork: Fork?)
    private val forks = ConcurrentHashMap<String, Looked>()

    /** On every server: gh says whether it knows one, as before GitLab (spec/gitlab.md, Picking the host). */
    override fun claims(server: String) = true

    /** The [remembered] account on [server] (else gh's), on gh's repository; for a [list], on the repository it lists, with origin's fork. */
    override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?): Pick =
        connect(git, server, remotes, list, remembered, { ownAccount(server, remembered = remembered) }) { login -> GhToken(git, server, login) }

    /**
     * [connect] with Review Lens's own account on [server] ([ownRead]) (spec/gitlab.md, Signing in), used when it is the
     * [remembered] one or none is, and [cli], gh's token by the login given ([tokensFor]), asked only otherwise: an own
     * account whose pair is gone goes on through gh when gh holds that login, else gets the card naming it.
     */
    internal fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, ownRead: () -> OwnAccount?, cli: (String?) -> TokenSource): Pick {
        // a keychain that didn't answer or refused is said, never read as "not signed in": that would fall to gh's account.
        // Only the remembered account is still asked of gh, by its name: said when gh doesn't hold it
        var unread: Pick? = null
        val own = try { ownRead() } catch (e: CliException) {
            unread = Pick(null, e.message, remembered = remembered, unanswered = true)
            if (remembered == null) return unread
            null
        }?.takeIf { remembered == null || it.login.equals(remembered, ignoreCase = true) }
        // a store that couldn't be read is why, should the tool's token be refused too: no card, as nobody is known signed out
        val none = Pick(null, why = unread?.why, signIn = SignInApp.of(server)?.server.takeIf { unread == null }, account = own?.login, remembered = remembered)
        val ours = own?.tokens != null
        val standsIn = own?.login?.takeUnless { ours }
        val tokens = tokensFor(own, remembered, cli)
        val token = try {
            tokens.token(10_000)
        } catch (e: Exception) { // no account for the host, or gh not installed ("Cannot run program"), too old or stuck
            unread?.let { return it }
            if (ours) return Pick(null, e.message) // our own store didn't answer: said, no card, never gh's
            if (standsIn != null) return standInUnasked(e, none, noTokenWhy(e)) ?: none // gh holds none for the ended account: its card
            if (e is OtherAccount) return none.copy(why = e.message) // the host says gh holds another: nothing holds the account, its card
            if (e is UncheckedAccount) return Pick(null, e.message, remembered = remembered, unanswered = true) // gh's token may be the account: said, no card
            return noToken(e, none, noTokenWhy(e) ?: noAccount(remembered))
        } ?: return unread ?: if (none.signIn != null) none else none.copy(why = noAccount(remembered)) // the card, naming the account
        val gh = ghDefaultRepo(remotes) ?: return Pick(null) // no remote names a repository: the branches, no card
        val api = GitHubApi(server, token, tokens = tokens)
        val tool = "gh".takeUnless { ours }
        val found = none.copy(cli = tool, account = own?.login?.takeIf { ours }, standsIn = standsIn)
        if (!list) return found.copy(host = GitHubClient(api, gh))
        val origin = git.originUrl()?.let(::remotePath)
        val looked = origin?.let(GitHubRepo::of)?.let { forkOf("$server/${it.path.lowercase()}/${TokenAccount.keyOf(token)}") { GitHubClient(api, it).fork() } }
        val (repo, switch) = listedOf(gh, ghChose(remotes, gh, origin), looked, ListedPick(git).repo(), origin)
        return found.copy(host = GitHubClient(api, repo), switch = switch)
    }

    /** gh's accounts on [server], from its `hosts.yml`: `gh auth status` would check every token online (spec/gitlab.md, step 7). */
    override fun held(server: String): List<HeldAccount> =
        ghUsers(runCatching { Files.readString(ghConfigDir().resolve("hosts.yml")) }.getOrDefault(""), server).map { HeldAccount(it, listOf("gh")) }

    /**
     * gh's config folder as gh finds it (`gh help environment`): `GH_CONFIG_DIR`, else `XDG_CONFIG_HOME/gh`, else
     * `%AppData%/GitHub CLI` on Windows, else `~/.config/gh`, read from the environment gh itself is run with (the login
     * shell's: an IDE opened from the Dock lacks the profile's variables in its own).
     */
    internal fun ghConfigDir(env: (String) -> String? = EnvironmentUtil::getValue, windows: Boolean = System.getProperty("os.name").startsWith("Windows")): Path {
        env("GH_CONFIG_DIR")?.takeIf { it.isNotBlank() }?.let { return Paths.get(it) }
        env("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }?.let { return Paths.get(it, "gh") }
        if (windows) env("AppData")?.takeIf { it.isNotBlank() }?.let { return Paths.get(it, "GitHub CLI") }
        return Paths.get(System.getProperty("user.home"), ".config", "gh")
    }

    /**
     * The logins under [server]'s `users:` in gh's `hosts.yml` [yaml] (gh 2.103, measured), in the file's order; none when
     * the file has no such block. Only the keys are read: a token stored beside them is never touched.
     */
    internal fun ghUsers(yaml: String, server: String): List<String> {
        fun indent(line: String) = line.length - line.trimStart().length
        val lines = yaml.lines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        val top = lines.indexOfFirst { indent(it) == 0 && it.substringBefore(':').trim().trim('"', '\'').equals(server, ignoreCase = true) }
        if (top < 0) return emptyList()
        val block = lines.drop(top + 1).takeWhile { indent(it) > 0 }
        val users = block.indexOfFirst { it.trim() == "users:" }.takeIf { it >= 0 } ?: return emptyList()
        val inside = block.drop(users + 1).takeWhile { indent(it) > indent(block[users]) }
        val level = inside.minOfOrNull(::indent) ?: return emptyList()
        return inside.filter { indent(it) == level }.map { it.trim().substringBefore(':').trim().trim('"', '\'') }.filter { it.isNotEmpty() }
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

    /** What to do where gh holds no account and Review Lens can't sign in itself. */
    private fun noAccount(remembered: String?) = remembered?.let { "$it isn't signed in to gh: sign in with gh auth login" } ?: "Sign in with gh auth login"

    /**
     * Why `gh auth token` gave no token, when the user can act on it; null for no account, so sign in. A gh before 2.17
     * has no `auth token --hostname` ("unknown flag: --hostname", or "unknown command" for `token`, measured on 2.103).
     */

    internal fun noTokenWhy(e: Exception): String? = when {
        e.message.orEmpty().startsWith("unknown ") -> "Update gh to 2.17 or later to reach GitHub"
        e.message.orEmpty().startsWith("Cannot run program") -> "Install gh and sign in (gh auth login)"
        (e as? CliException)?.timedOut == true -> "${e.message}; check for a keychain prompt" // a prompt nobody answers
        else -> null
    }
}

/**
 * gh's token for [host]: [login]'s, asked by name (`--user`, exact case, spec/gitlab.md, Signing in, step 7), else gh's
 * active account's. When gh can't give [login]'s by name (gh before 2.40, a `GH_TOKEN`, an account it doesn't hold, the
 * token just refused), its plain token is handed out only once [who] says it is [login]'s; another account's, or a token
 * GitHub answers 401, is none. Every read shares the milliseconds given (10 s at most), as a keychain prompt nobody
 * answers would hold it; a read with none left isn't made. [run] runs gh with these arguments.
 */
class GhToken(git: GitClient, private val host: String, private val login: String? = null,
              private val run: (List<String>, Int) -> String = { args, ms -> runCli(git.root, "gh", *args.toTypedArray(), timeoutMs = ms) },
              private val who: (String, Int) -> String? = { token, ms -> loginOf(GitHubApi(host, token), ms) }) : TokenSource {
    private val account = TokenAccount("gh", "GitHub", host, who)
    // never logged: runCli logs only a failure's stderr
    override fun token(timeoutMs: Int): String? = read(timeoutMs, refused = null)

    /**
     * gh's token now: a new sign-in meanwhile replaces the refused one. With none, GitHub is asked once whose the refused
     * one is, in the time left: only one it refuses there too is dead, never taken by a pick made again (spec step 7).
     */
    override fun renewed(refused: String, timeoutMs: Int): String? {
        val until = now() + minOf(timeoutMs, 10_000)
        return read(timeoutMs, refused) ?: null.also { runCatching { account.of(refused, (until - now()).toInt(), fresh = true) } }
    }

    private fun read(timeoutMs: Int, refused: String?): String? {
        val ms = minOf(timeoutMs, 10_000)
        val until = now() + ms
        fun ask(vararg by: String, limit: Int = (until - now()).toInt()): String? {
            if (limit <= 0) throw CliException("gh didn't answer in ${waited(ms)}", timedOut = true)
            return run(listOf("auth", "token", "--hostname", host) + by, limit).ifEmpty { null }
        }
        // no account to check by: a token GitHub refused for good is never handed out again (spec/gitlab.md, step 7)
        if (login == null) return ask(limit = ms)?.takeUnless { it == refused || account.dead(it) }
        val named = try { ask("--user", login, limit = ms) } catch (e: CliException) { if (e.timedOut) throw e else null }
        if (named != null && named != refused && !account.dead(named)) return named
        val token = ask()?.takeIf { it != refused } ?: return null // the token GitHub just refused: none, not asked again
        return token.takeIf { account.of(token, (until - now()).toInt()).equals(login, ignoreCase = true) }
    }

    companion object {
        private fun now() = System.nanoTime() / 1_000_000

        /** The account GitHub's `user` read names; null when its answer names none. */
        internal fun loginOf(api: GitHubApi, timeoutMs: Int): String? =
            (api.get("user", timeoutMs) as? JsonObject)?.get("login")?.takeIf { it.isJsonPrimitive }?.asString
    }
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
