package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.JsonObject
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.signin.OwnAccount
import io.github.vatsarishabh22.reviewlens.host.signin.SignInApp
import io.github.vatsarishabh22.reviewlens.host.signin.TokenAccount
import io.github.vatsarishabh22.reviewlens.host.signin.noToken
import io.github.vatsarishabh22.reviewlens.host.signin.ownAccount
import io.github.vatsarishabh22.reviewlens.host.signin.standInUnasked
import io.github.vatsarishabh22.reviewlens.host.signin.tokensFor
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * GitLab as a [HostKind] (spec/gitlab.md, Picking the host): gitlab.com by name, any other server but github.com when
 * glab holds a token for it; glab's account, on origin's project. GitLab forks list their own MRs for now.
 */
object GitLabKind : HostKind {
    override val unit = ReviewUnit.MR
    override val name = "GitLab"

    /**
     * Each server's answer this session. ponytail: a glab sign-in to a new server shows after an IDE restart, and a glab that
     * fails (a stuck prompt past 3 s) leaves a company GitLab to GitHub's words until the next pick; both end with the sign-in,
     * whose signed-out `/api/v4/version` probe tells the server's kind apart from whether an account is signed in.
     */
    private val known = ConcurrentHashMap<String, Boolean>()

    // 3 s: glab answered in 0.58 to 1.7 s (measured); a prompt nobody answers holds a company GitHub server's list load that long, never 10 s
    override fun claims(server: String) = claims(server, known) { GlabToken(it).token(3_000) != null }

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
    override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?): Pick =
        // a list compares glab's account itself, with its words, so only a review's pick checks the first token; a token
        // renewed after a 401 is checked for every pick, a list's included, as a review goes on with the list's pick
        listPick(connect(git, server, remembered, { ownAccount(server, remembered = remembered) }, cliFor(server, remembered, list), cliFor(server, remembered, false)), list)

    /** glab's token by the login asked: one standing in for an ended own account (not remembered) is checked first, as no list read compares it. */
    internal fun cliFor(server: String, remembered: String?, list: Boolean): (String?) -> GlabToken = { login -> glab(server, login, list && login == remembered) }

    /** [pick] marked [Pick.unchecked] when a [list] took glab's token as the remembered account without asking GitLab whose it is. */
    internal fun listPick(pick: Pick, list: Boolean) = pick.copy(unchecked = list && pick.cli != null && pick.remembered != null)

    /** glab's token as [remembered]: a [list] leaves the first one unchecked, as its read names the account. */
    internal fun glab(server: String, remembered: String?, list: Boolean) = GlabToken(server, remembered, checkFirst = !list)

    /**
     * [connect] with Review Lens's own account ([ownRead]), used when it is the [remembered] one or none is, and [cli],
     * glab's token, asked only otherwise (as GitHubKind's); glab holds one account, so whose it is the list's read says.
     */
    internal fun connect(git: GitClient, server: String, remembered: String?, ownRead: () -> OwnAccount?, cli: (String?) -> TokenSource, checked: (String?) -> TokenSource = cli): Pick {
        // a keychain that didn't answer or refused is said, as GitHubKind does; glab's token is then checked to be the
        // remembered account's before it is used, a list's too: another's would show that account as signed out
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
        val tokens = tokensFor(own, remembered, if (unread == null) cli else checked)
        val token = try {
            tokens.token(10_000)
        } catch (e: Exception) {
            unread?.let { return it }
            if (ours) return Pick(null, e.message) // our own store didn't answer: said, no card, never glab's
            if (standsIn != null) return standInUnasked(e, none, noTokenWhy(e)) ?: none // glab holds none for the ended account: its card
            if (e is OtherAccount) return none.copy(why = e.message) // GitLab says glab holds another: nothing holds the account, its card
            if (e is UncheckedAccount) return Pick(null, e.message, remembered = remembered, unanswered = true) // glab's token may be the account: said, no card
            return noToken(e, none, noTokenWhy(e))
        } ?: return unread ?: if (none.signIn != null) none else none.copy(why = "Sign in to GitLab with glab auth login")
        val project = git.originUrl()?.let(::remotePath) ?: return Pick(null)
        return none.copy(host = GitLabClient(GitLabApi(server, token, tokens = tokens), project), cli = "glab".takeUnless { ours },
            account = own?.login?.takeIf { ours }, standsIn = standsIn)
    }

    /** Why glab gave no token: not installed, or stuck on a prompt; else its own words. */
    internal fun noTokenWhy(e: Exception): String = when {
        e.message.orEmpty().contains("Cannot run program") -> "Install glab and sign in (glab auth login)"
        (e as? CliException)?.timedOut == true -> "${e.message}; check for a keychain prompt"
        else -> "glab gave no token: ${e.message}"
    }
}

/**
 * glab's token for [host], each read stopped after the milliseconds given (10 s at most). Every read runs in one folder (the
 * home folder), so the claim and the account read the same config. Never logged: runCli logs a failure's stderr only.
 */
class GlabToken(
    private val host: String,
    /** The account the token must be (the repository's, spec/gitlab.md, Signing in, step 7); null takes glab's whoever it is. */
    private val login: String? = null,
    /** Whether the first token is checked too, not only a renewed one: a list's read checks it itself, with its own words. */
    internal val checkFirst: Boolean = true,
    private val who: (String, Int) -> String? = { token, ms -> (GitLabApi(host, token).get("user", ms) as? JsonObject)?.get("username")?.takeIf { it.isJsonPrimitive }?.asString },
    /** glab's token, read within the milliseconds given. */
    private val read: (Int) -> String = { ms -> runCli(Path.of(System.getProperty("user.home")), "glab", "config", "get", "token", "--host", host, timeoutMs = ms) },
    /** One glab call that renews an expired OAuth token, within the milliseconds given. */
    private val renew: (Int) -> Unit = { ms -> runCli(Path.of(System.getProperty("user.home")), "glab", "api", "--hostname", host, "user", timeoutMs = ms) },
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
        if (login == null || !checkFirst) return if (account.dead(token)) renewed(token, left(until)) else token
        val holds = account.of(token, left(until)) ?: return renewed(token, left(until))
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
     * then the token again; the transport drops it when it's the refused one.
     */
    override fun renewed(refused: String, timeoutMs: Int): String? {
        val start = System.nanoTime()
        runCatching { renew(minOf(timeoutMs, 10_000)) }
        val left = timeoutMs - ((System.nanoTime() - start) / 1_000_000).toInt()
        if (left <= 0) return null
        val until = System.nanoTime() / 1_000_000 + minOf(left, 10_000)
        // a 401 may refuse the call, not the token (a second approve): GitLab's `user` read says which, so a dead one isn't picked again
        val now = checkedToken(minOf(left, 10_000)) // glab may hold another account by now
        if (now == refused) runCatching { account.of(refused, left(until), fresh = true) }
        return now
    }
}
