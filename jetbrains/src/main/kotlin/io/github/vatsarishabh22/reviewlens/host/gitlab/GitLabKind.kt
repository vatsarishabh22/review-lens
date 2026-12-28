package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonObject
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.signin.Lender
import io.github.vatsarishabh22.reviewlens.host.signin.OwnAccount
import io.github.vatsarishabh22.reviewlens.host.signin.TokenAccount
import io.github.vatsarishabh22.reviewlens.host.signin.chooseAccount
import io.github.vatsarishabh22.reviewlens.host.signin.ownAccount
import java.util.concurrent.ConcurrentHashMap

/**
 * GitLab as a [HostKind] (spec/gitlab.md, Picking the host): gitlab.com by name, any other server but github.com when
 * glab holds a token for it; glab's account, on origin's project. GitLab forks list their own MRs for now.
 */
object GitLabKind : HostKind {
    override val unit = ReviewUnit.MR
    override val name = "GitLab"
    override val badge = HostBadge("GL", 0xe2622b)
    override val signInApp = SignInApp("gitlab.com", "GitLab", "https://gitlab.com", "https://gitlab.com/api/v4", "/oauth/authorize_device", "/oauth/token",
        "b6b70d7c0d4360015f8e14d73c2c3acb3f7507411a36f4848f55ecf697042922", "api", "username", "https://gitlab.com/-/user_settings/applications", picksAccount = false)
    override val sshNames = mapOf("altssh.gitlab.com" to "gitlab.com")
    override val tokenStart = Regex("glpat-|gloas-")

    /**
     * Each server's answer this session, by the computer whose glab gave it. ponytail: a glab sign-in to a new server shows after an IDE restart, and a glab that
     * fails (a stuck prompt past 3 s) leaves a company GitLab to GitHub's words until the next pick; both end with the sign-in,
     * whose signed-out `/api/v4/version` probe tells the server's kind apart from whether an account is signed in.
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
     * Review Lens's own account on [server] (gitlab.com), else glab's, on origin's project; no token: the branch list, with
     * the sign-in card where Review Lens signs in itself, else glab's words.
     */
    override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick =
        // a list compares glab's account itself, with its words, so only a review's pick checks the first token; a token
        // renewed after a 401 is checked for every pick, a list's included, as a review goes on with the list's pick
        clis(git.machine, server, remembered, list).let { (cli, checked) -> listPick(connect(git, server, remembered, { appOn(server)?.let { ownAccount(it, remembered = remembered) } }, cli, checked, via), list) }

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
    internal fun connect(git: GitClient, server: String, remembered: String?, ownRead: () -> OwnAccount?, cli: (String?) -> TokenSource, checked: (String?) -> TokenSource = cli, via: String? = null): Pick =
        chooseAccount(appOn(server), remembered, ownRead, Lender("glab", cli, checked, ::noTokenWhy, "Sign in to GitLab with glab auth login"), via) { token, tokens, found ->
            val project = git.originUrl()?.let(::remotePath) ?: return@chooseAccount Pick(null)
            found.copy(host = GitLabClient(GitLabApi(server, token, tokens = tokens), project))
        }

    /** Why glab gave no token: not installed, or stuck on a prompt; else its own words. */
    internal fun noTokenWhy(e: Exception): String = when {
        e.message.orEmpty().contains("Cannot run program") -> "Install glab and sign in (glab auth login)"
        (e as? CliException)?.timedOut == true -> TokenAccount.stuckWhy(e)
        else -> "glab gave no token: ${e.message}"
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
    private val who: (String, Int) -> String? = { token, ms -> (GitLabApi(host, token).get("user", ms) as? JsonObject)?.get("username")?.takeIf { it.isJsonPrimitive }?.asString },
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
