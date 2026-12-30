package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.signin.Lender
import io.github.vatsarishabh22.reviewlens.host.signin.OwnAccount
import io.github.vatsarishabh22.reviewlens.host.signin.TokenAccount
import io.github.vatsarishabh22.reviewlens.host.signin.chooseAccount
import io.github.vatsarishabh22.reviewlens.host.signin.ownOn
import java.util.concurrent.ConcurrentHashMap

/**
 * GitLab as a [HostKind] (spec/gitlab.md, Picking the host): gitlab.com by name, any other server but github.com when
 * glab holds a token for it, or it answers as GitLab does; the account chosen, on origin's project. GitLab forks list their own MRs for now.
 */
object GitLabKind : HostKind {
    override val unit = ReviewUnit.MR
    override val name = "GitLab"
    override val badge = HostBadge("GL", 0xe2622b)
    override val signInApp = SignInApp("gitlab.com", "GitLab", "https://gitlab.com", "https://gitlab.com/api/v4", "/oauth/authorize_device", "/oauth/token",
        "b6b70d7c0d4360015f8e14d73c2c3acb3f7507411a36f4848f55ecf697042922", "api", "username", "https://gitlab.com/-/user_settings/applications", picksAccount = false)
    override val sshNames = mapOf("altssh.gitlab.com" to "gitlab.com")
    override val tokenStart = Regex("glpat-|gloas-")

    /** Its own version call: 401 signed out (five servers, measured). The status counts, as another's API answers 404 there with a `message` too. */
    override val sign = ServerSign("/api/v4/version") { a -> a.status in setOf(200, 401) && runCatching { JsonParser.parseString(a.body).asJsonObject }.getOrNull()?.let { it.has("message") || it.has("version") } == true }

    /** The blank form; its name can't be filled in from the address (GitLab's source). */
    override fun newRepository(server: String, name: String) = NewPage("https://$server/projects/new#blank_project", name = null)

    override val tokens = object : PersonalTokens {
        override fun on(server: String) = "https://$server/-/user_settings/personal_access_tokens".let { PastedToken(server, "glpat-…", signInApp.scope, "$it?name=Review+Lens&scopes=${signInApp.scope}", it) }
        override fun loginOf(server: String, token: String) = loginOf(GitLabApi(server, token))
    }

    /** Whose [api]'s token is, once GitLab says it holds the scope a review is posted with: its `user` read answers a read-only token too (measured). */
    internal fun loginOf(api: GitLabApi): String {
        // a GitLab too old to have the call says 404: its scopes can't be told, so they are not held against it
        val self = try { api.get("personal_access_tokens/self", TOKEN_MS) as? JsonObject } catch (e: CliException) { if (e.refused || e.unsent || e.timedOut) throw e else null }
        val scopes = self?.get("scopes")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }
        if (scopes != null && signInApp.scope !in scopes) throw CliException("That token can't post your review: it has ${scopes.joinToString(" and ")}, and Review Lens needs ${signInApp.scope}")
        return whose(api, TOKEN_MS) ?: throw CliException("${api.host} didn't say whose that token is")
    }

    /** The account GitLab's `user` read names; null when its answer names none. */
    internal fun whose(api: GitLabApi, timeoutMs: Int): String? = (api.get("user", timeoutMs) as? JsonObject)?.get("username")?.takeIf { it.isJsonPrimitive }?.asString

    /** How long a pasted token's check may take. */
    private const val TOKEN_MS = 15_000

    /**
     * Each server's answer this session, by the computer whose glab gave it. ponytail: a glab sign-in to a server that names no kind ([sign])
     * shows after an IDE restart; until then the page asks.
     */
    private val known = ConcurrentHashMap<Machine, MutableMap<String, Boolean>>()

    // 3 s: glab answered in 0.58 to 1.7 s (measured); a prompt nobody answers holds a company GitHub server's list load that long, never 10 s
    override fun claims(server: String, on: Machine) = claims(server, known.computeIfAbsent(on) { ConcurrentHashMap() }) { GlabToken(on, it).token(3_000) != null }

    /**
     * [server] is GitLab's: gitlab.com is, github.com never asks glab, any other is [glabKnows] it, its answer [kept]; a glab
     * that failed (a prompt nobody answered, not installed) gave none, so the next pick asks again, as a pick's miss is never kept.
     */
    internal fun claims(server: String, kept: MutableMap<String, Boolean>, glabKnows: (String) -> Boolean): Boolean = when (server) {
        "gitlab.com" -> true
        "github.com" -> false
        else -> kept[server] ?: runCatching { glabKnows(server) }.getOrNull()?.also { kept[server] = it } ?: false
    }

    /**
     * Review Lens's own account on [server], else glab's, on origin's project; no token: the branch list, with the sign-in card.
     */
    override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick =
        // a list compares glab's account itself, with its words, so only a review's pick checks the first token; a token
        // renewed after a 401 is checked for every pick, a list's included, as a review goes on with the list's pick
        // nor does a project with no remote yet: there is no list of it to name the account
        (list && remotes.isNotEmpty()).let { named -> clis(git.machine, server, remembered, named).let { (cli, checked) -> listPick(connect(git, server, remembered, { ownOn(server, remembered) }, cli, checked, via, remotes.isEmpty()), named) } }

    /** glab's token as a pick asks it, and checked: one and the same for a review, so it is asked once and never taken unchecked. */
    internal fun clis(on: Machine, server: String, remembered: String?, list: Boolean): Pair<(String?) -> GlabToken, (String?) -> GlabToken> =
        cliFor(on, server, remembered, false).let { checked -> (if (list) cliFor(on, server, remembered, true) else checked) to checked }

    /** glab's token by the login asked: one standing in for an ended own account (not remembered) is checked first, as no list read compares it. */
    internal fun cliFor(on: Machine, server: String, remembered: String?, list: Boolean): (String?) -> GlabToken = { login -> glab(on, server, login, list && login == remembered) }

    /** [pick] marked [Pick.unchecked] when a [list] took glab's token as the remembered account without asking GitLab whose it is. */
    internal fun listPick(pick: Pick, list: Boolean) = pick.copy(unchecked = list && pick.cli != null && pick.remembered != null)

    /** glab's token as [remembered]: a [list] leaves the first one unchecked, as its read names the account. */
    internal fun glab(on: Machine, server: String, remembered: String?, list: Boolean) = GlabToken(on, server, remembered, checkFirst = !list)

    /**
     * [connect] as the account [chooseAccount] picks from Review Lens's own ([ownRead]) and glab's ([cli]): glab holds one,
     * so whose it is the list's read says, except with our own store unread ([checked]: another's would show as signed out).
     */
    internal fun connect(git: GitClient, server: String, remembered: String?, ownRead: () -> OwnAccount?, cli: (String?) -> TokenSource, checked: (String?) -> TokenSource = cli, via: String? = null, noRemote: Boolean = false): Pick =
        chooseAccount(server, remembered, ownRead, Lender("glab", cli, checked), via) { token, tokens, found ->
            val api = GitLabApi(server, token, tokens = tokens)
            if (noRemote) return@chooseAccount found.copy(finder = GitLabRepositories(api))
            val project = git.originUrl()?.let(::remotePath) ?: return@chooseAccount Pick(null)
            found.copy(host = GitLabClient(api, project) { git.changedLines(it, PushedFiles.RENAMED_AT) })
        }
}

/**
 * glab's token for [host], each read stopped after the milliseconds given (10 s at most). Every read runs in one folder (the
 * home folder of the project's computer), so the claim and the account read the same config. Never logged: runCli logs a failure's stderr only.
 */
class GlabToken(
    private val on: Machine,
    private val host: String,
    /** The account the token must be (the repository's, spec/gitlab.md, Signing in, step 7); null takes glab's whoever it is. */
    private val login: String? = null,
    /** Whether the first token is checked too, not only a renewed one: a list's read checks it itself, with its own words. */
    internal val checkFirst: Boolean = true,
    private val who: (String, Int) -> String? = { token, ms -> GitLabKind.whose(GitLabApi(host, token), ms) },
    /** glab's token, read within the milliseconds given. */
    private val read: (Int) -> String = { ms -> runCli(on.path(on.home), "glab", "config", "get", "token", "--host", host, timeoutMs = ms) },
    /** One glab call that renews an expired OAuth token, within the milliseconds given. */
    private val renew: (Int) -> Unit = { ms -> runCli(on.path(on.home), "glab", "api", "--hostname", host, "user", timeoutMs = ms) },
) : TokenSource {
    private val account = TokenAccount("glab", "GitLab", host, who)

    /**
     * glab's token, checked first when [checkFirst]: a token GitLab refuses (glab's OAuth token expires after 2 h) is renewed
     * once, as after a 401 ([renewed]), within the same time; one that is another account's is said by name ([OtherAccount]).
     */
    override fun token(timeoutMs: Int): String? {
        val ms = minOf(timeoutMs, 10_000)
        val until = System.nanoTime() / 1_000_000 + ms
        val token = read(ms).ifEmpty { null } ?: return null
        // a dead token is renewed again, never dropped: one renewal that failed (glab stuck up to its 10 s) isn't the last
        if (login == null || !checkFirst) return if (account.dead(token)) renewOnce(token, left(until)) else token
        val holds = account.of(token, left(until)) ?: return renewOnce(token, left(until))
        // glab holds one account: its token is used only once GitLab says it is [login]'s, never another's in silence
        if (!holds.equals(login, ignoreCase = true)) throw OtherAccount("glab", holds, login)
        return token
    }

    private fun left(until: Long) = (until - System.nanoTime() / 1_000_000).toInt()

    /** glab's token, taken only once GitLab says it is [login]'s (any, with no [login]); null when it is refused, said when another's. */
    private fun checkedToken(timeoutMs: Int): String? {
        val until = System.nanoTime() / 1_000_000 + timeoutMs
        val token = read(timeoutMs).ifEmpty { null } ?: return null
        if (login == null) return token.takeUnless { account.dead(it) }
        val holds = account.of(token, left(until)) ?: return null
        // as [token]'s check: another account is named, never a plain "isn't signed in"
        if (!holds.equals(login, ignoreCase = true)) throw OtherAccount("glab", holds, login)
        return token
    }

    /**
     * After a 401: one glab call, which renews an expired OAuth token (measured: its expiry moved to the call plus 2 h),
     * then the token again; the transport drops it when it's the refused one. A glab that didn't answer is said ([TokenAccount.stuck]).
     */
    override fun renewed(refused: String, timeoutMs: Int): String? =
        try { renewOnce(refused, timeoutMs) } catch (e: CliException) { throw if (e.timedOut) account.stuck(e, timeoutMs) else e }

    /** [renewed], a glab that didn't answer thrown as it is: a pick says so and names nobody signed out (chooseAccount). */
    private fun renewOnce(refused: String, timeoutMs: Int): String? {
        val until = System.nanoTime() / 1_000_000 + timeoutMs
        fun left() = minOf(left(until), 10_000)
        var stuck: RuntimeException? = null
        // a call cut short (under [TokenAccount.ANSWERS_MS]) blames no prompt, whoever asked
        fun <T> asked(ms: Int, call: (Int) -> T): T? = try { call(ms) } catch (e: CliException) { if (!e.timedOut) throw e; stuck = if (ms < TokenAccount.ANSWERS_MS) account.stuck(e, ms) else e; null }
        runCatching { asked(left(), renew) } // any other failure leaves the token as it is
        val now = if (left() > 0) asked(left(), ::checkedToken) else null // glab may hold another account by now
        if (now != null && now != refused) return now
        // a 401 may refuse the call, not the token (a second approve): GitLab's `user` read says which, so a dead one isn't picked again
        val works = (now != null || stuck != null) && account.works(refused, left())
        return if (works) refused else stuck?.let { throw it } ?: now
    }
}
