package io.github.vatsarishabh22.reviewlens.host.github

import com.google.gson.JsonObject
import com.intellij.util.system.OS
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.signin.Lender
import io.github.vatsarishabh22.reviewlens.host.signin.OwnAccount
import io.github.vatsarishabh22.reviewlens.host.signin.TokenAccount
import io.github.vatsarishabh22.reviewlens.host.signin.chooseAccount
import io.github.vatsarishabh22.reviewlens.host.signin.ownOn
import java.net.http.HttpHeaders
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * GitHub as a [HostKind]: gh's account for origin's host, the repository gh works on, and for a list the one it lists
 * with origin's fork for the header's switch (spec/README.md, Forks).
 */
object GitHubKind : HostKind {
    override val name = "GitHub"
    override val badge = HostBadge("GH", 0x57606a)
    override val unit = ReviewUnit.PR

    override val signInApp = SignInApp("github.com", "GitHub", "https://github.com", "https://api.github.com", "/login/device/code", "/login/oauth/access_token",
        "Ov23liJhGEuX2IddUX2Y", "repo read:org", "login", "https://github.com/settings/applications", picksAccount = true)
    override val sshNames = mapOf("ssh.github.com" to "github.com")

    /** At most 39 characters, so never 40 hex digits (an old token). `Hi octo! You've successfully…`; a deploy key's greeting names a repository, so no account. */
    override val gitLogin = GitLogin(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,38}"), Regex("^Hi ([^/!\\s]+)!", RegexOption.MULTILINE))
    override val tokenStart = Regex("gh[a-z]_|github_pat_")

    /** Each origin's fork answer this session, by account: a fork's parent doesn't change; null inside when it isn't one. */
    private class Looked(val fork: Fork?)
    private val forks = ConcurrentHashMap<String, Looked>()

    /** By name, or a server gh holds an account on. */
    override fun claims(server: String, on: Machine) = appOn(server) != null || held(server, on).isNotEmpty()
    override val serverName = "GitHub Enterprise"

    /** Every answer names the request, a 404 too (github.com, measured; an Enterprise server's `meta` from GitHub's docs). */
    override val sign = ServerSign("/api/v3/meta") { it.header("X-GitHub-Request-Id") != null }

    /** A name GitHub takes as it is: letters, digits, `.`, `_` and `-`. It would change any other itself, and which one it made then isn't known here. */
    override fun newRepository(server: String, name: String) = name.replace(Regex("[^A-Za-z0-9._-]+"), "-").let { NewPage("https://$server/new?name=$it&visibility=private", it) }

    override val tokens = object : PersonalTokens {
        override fun on(server: String) = PastedToken(server, "ghp_…", SCOPE, "https://$server/settings/tokens/new?description=Review+Lens&scopes=$SCOPE", "https://$server/settings/tokens")
        override fun loginOf(server: String, token: String) = loginOf(GitHubApi(server, token), server)
    }

    /** The scope a review is listed and posted with. */
    private const val SCOPE = "repo"

    /** Whose [api]'s token is on [server], a classic one only with [SCOPE]: the header names its scopes; a fine-grained one has none (GitHub's docs, no server to try). */
    internal fun loginOf(api: GitHubApi, server: String): String {
        var scopes: List<String>? = null
        val login = GhToken.loginOf(api, 15_000) { h -> scopes = h.firstValue("X-OAuth-Scopes").orElse(null)?.split(",")?.map(String::trim)?.filter(String::isNotEmpty) }
        scopes?.let { if (SCOPE !in it) throw CliException("That token can't post your review: it has ${it.joinToString(" and ").ifEmpty { "no scope" }}, and Review Lens needs $SCOPE") }
        return login ?: throw CliException("$server didn't say whose that token is")
    }

    /** The [remembered] account on [server] (else gh's), on gh's repository; for a [list], on the repository it lists, with origin's fork. */
    override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick =
        connect(git, server, marked(remotes, git.remoteSettings(MARKER)), list, remembered, { ownOn(server, remembered) }, { login -> GhToken(git, server, login) }, via)

    /** [connect] as the account [chooseAccount] picks from Review Lens's own ([ownRead]) and gh's by the login given ([cli]). */
    internal fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, ownRead: () -> OwnAccount?, cli: (String?) -> TokenSource, via: String? = null): Pick =
        chooseAccount(server, remembered, ownRead, Lender("gh", cli), via) { token, tokens, found ->
            val api = GitHubApi(server, token, tokens = tokens)
            if (remotes.isEmpty()) return@chooseAccount found.copy(finder = GitHubRepositories(api))
            val gh = ghDefaultRepo(remotes) ?: return@chooseAccount Pick(null) // no remote names a repository: the branches, no card
            if (!list) return@chooseAccount found.copy(host = GitHubClient(api, gh))
            val origin = git.originUrl()?.let(::remotePath)
            val looked = origin?.let(GitHubRepo::of)?.let { forkOf("$server/${it.path.lowercase()}/${TokenAccount.keyOf(token)}") { GitHubClient(api, it).fork() } }
            val (repo, switch) = listedOf(gh, ghChose(remotes, gh, origin), looked, ListedPick(git).repo(server), origin)
            found.copy(host = GitHubClient(api, repo), switch = switch)
        }

    /** gh's accounts on [server], from its `hosts.yml`: `gh auth status` would check every token online (spec/gitlab.md, step 7). */
    override fun held(server: String, on: Machine): List<HeldAccount> =
        ghUsers(runCatching { Files.readString(ghConfigDir(on).resolve("hosts.yml")) }.getOrDefault(""), server).map { HeldAccount(it, listOf("gh")) }

    /** None of gh's while [env] holds a token for it, the only one gh then gives, whoever its file names. */
    override fun counted(server: String, held: List<HeldAccount>, env: (String) -> String?): List<HeldAccount> =
        if (ghTokens(server).all { env(it).isNullOrBlank() }) held else held.map { it.copy(from = it.from - "gh") }.filter { it.from.isNotEmpty() }

    /** The variables gh reads a token for [server] from: one pair for github.com and `ghe.com`, one for a company's own server. */
    private fun ghTokens(server: String) = (if (server == "github.com" || server.endsWith(".ghe.com")) "" else "ENTERPRISE_").let { listOf("GH_${it}TOKEN", "GITHUB_${it}TOKEN") }

    /**
     * gh's config folder as gh finds it (`gh help environment`): `GH_CONFIG_DIR`, else `XDG_CONFIG_HOME/gh`, else
     * `%AppData%/GitHub CLI` on Windows, else `~/.config/gh`, read from the environment gh itself is run with (the login
     * shell's: an IDE opened from the Dock lacks the profile's variables in its own).
     */
    internal fun ghConfigDir(on: Machine): Path {
        fun folder(name: String) = on.variable(name)?.takeIf { it.isNotBlank() }?.let(on.path)
        return folder("GH_CONFIG_DIR") ?: folder("XDG_CONFIG_HOME")?.resolve("gh")
            ?: folder("AppData")?.takeIf { on.os == OS.Windows }?.resolve("GitHub CLI") ?: on.path(on.home).resolve(".config/gh")
    }

    /**
     * The logins under [server]'s `users:` in gh's `hosts.yml` [yaml] (gh 2.103, measured), in the file's order; none when
     * the file has no such block. Only the keys are read: a token stored beside them is never touched.
     */
    internal fun ghUsers(yaml: String, server: String): List<String> {
        fun indent(line: String) = line.length - line.trimStart().length
        val lines = yaml.lines().filter { it.isNotBlank() && !it.trimStart().startsWith("#") }
        val top = lines.indexOfFirst { indent(it) == 0 && it.substringBeforeLast(':').trim().trim('"', '\'').equals(server, ignoreCase = true) }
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
        val default = gh.path.takeIf { p -> listOfNotNull(origin, fork?.parent, repo.path.takeIf { unconfirmed }).none { it.equals(p, ignoreCase = true) } }
        return repo to Switch(fork, default?.let { ToolDefault(it, "gh's default", "gh repo set-default") }, unconfirmed)
    }

    /** The setting `gh repo set-default` marks a remote with. */
    internal const val MARKER = "gh-resolved"

    /** [remotes] with what each is marked: [markers] are the `remote.<name>.gh-resolved <value>` lines. */
    internal fun marked(remotes: List<Remote>, markers: String): List<Remote> {
        val resolved = markers.lines().mapNotNull { line ->
            val (key, value) = line.split(' ', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            Regex("^remote\\.(.+)\\.$MARKER$").find(key)?.let { it.groupValues[1] to value }
        }.toMap()
        return remotes.map { it.copy(resolved = resolved[it.name]) }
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
     * one is, in the time left: only one it refuses there too is dead, never taken by a pick made again (spec step 7). A gh
     * that didn't answer is said ([TokenAccount.stuck]), unless the token still works: the host's own refusal then stands.
     */
    override fun renewed(refused: String, timeoutMs: Int): String? {
        val until = now() + timeoutMs
        fun works() = account.works(refused, minOf(until - now(), 10_000).toInt())
        var given = 0 // the time the last read got: a first one, slow, may leave the next too little
        val token = try { read(timeoutMs, refused) { given = it } } catch (e: CliException) {
            if (!e.timedOut) throw e
            return if (works()) refused else throw account.stuck(e, given)
        }
        return token ?: null.also { works() }
    }

    private fun read(timeoutMs: Int, refused: String?, asked: (Int) -> Unit = {}): String? {
        val ms = minOf(timeoutMs, 10_000)
        val until = now() + ms
        fun ask(vararg by: String, limit: Int = (until - now()).toInt()): String? {
            asked(limit)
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
        internal fun loginOf(api: GitHubApi, timeoutMs: Int, headers: (HttpHeaders) -> Unit = {}): String? =
            (api.get("user", timeoutMs, headers) as? JsonObject)?.get("login")?.takeIf { it.isJsonPrimitive }?.asString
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
