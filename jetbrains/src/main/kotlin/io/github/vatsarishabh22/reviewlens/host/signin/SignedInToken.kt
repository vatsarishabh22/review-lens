package io.github.vatsarishabh22.reviewlens.host.signin

import com.intellij.util.concurrency.AppExecutorUtil
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.Pick
import io.github.vatsarishabh22.reviewlens.core.TokenSource
import io.github.vatsarishabh22.reviewlens.core.UncheckedAccount
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Review Lens's own token for [login] on [server] (spec/gitlab.md, Signing in, step 4). One renewal at a time per
 * server and account in this IDE, whatever window or call asks: it spends a single-use refresh token, and runs to the end
 * on its own thread, stored even when every caller gave up waiting.
 */
class SignedInToken(
    private val server: String, private val login: String,
    /** Renews a pair the server refused: may use the network. */
    private val renewal: (Tokens) -> Renewal, private val accounts: Accounts = Accounts.ide,
    private val run: (Runnable) -> Unit = { AppExecutorUtil.getAppExecutorService().execute(it) },
) : TokenSource {
    private val key = "$server $login"

    override fun token(timeoutMs: Int): String? = accounts.tokens(server, login)?.access

    override fun renewed(refused: String, timeoutMs: Int): String? {
        val mine = CompletableFuture<String?>()
        val running = renewals.putIfAbsent(key, mine)
        if (running == null) try {
            // out of the map before it is answered: a call right after the answer starts its own, never reads this one's again
            run(Runnable { val done = runCatching { renew(refused) }; renewals.remove(key, mine); done.fold(mine::complete, mine::completeExceptionally) })
        } catch (e: Throwable) { // not scheduled: no renewal, and none left waiting in the map for later calls
            renewals.remove(key, mine); mine.complete(null)
        }
        return try {
            (running ?: mine).get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (e: ExecutionException) { // the keychain refused, or didn't answer: said, never read as signed out (spec step 6)
            (e.cause as? CliException)?.let { throw UncheckedAccount(it.message.orEmpty()) }
        } catch (e: Exception) {
            null // a timeout too: the renewal goes on and stores, and the next call reads its pair
        }
    }

    private fun renew(refused: String): String? {
        // read again first: another call, window or version of this IDE sharing the entry may have renewed already
        val row = accounts.row(server, login) ?: return null
        val now = accounts.tokens(row) ?: return null
        if (now.access != refused) return now.access
        return when (val renewal = renewal(now)) {
            is Renewal.Renewed -> renewal.tokens.takeIf { accounts.renewed(row.id, it) }?.access
            // refused: another window or IDE may have stored a new pair a moment ago, kept; else the pair is gone, the account stays.
            // ponytail: two IDEs renewing in one second can still both spend it; an in-process lock can't close that. The loser
            // reads the winner's pair: reusing a spent refresh token is refused and leaves the new pair working (measured, both hosts)
            Renewal.Refused -> if (accounts.endIf(row, now)) null else accounts.tokens(server, login)?.access
            Renewal.NoAnswer -> null
            Renewal.StillTaken -> now.access // the refused one: no replacement, the call's own refusal stands
        }
    }

    private companion object {
        /** Renewals in flight, for every project window of this IDE. ponytail: two IDEs renewing in the same second can still both spend it; the loser reads the winner's pair once. */
        val renewals = ConcurrentHashMap<String, CompletableFuture<String?>>()
    }
}

/**
 * Review Lens's own sign-in on a server: the account and its token source, or the account alone when its pair is gone, with
 * [unkept], said once above its card, when the keychain didn't keep it; null when never signed in there.
 */
data class OwnAccount(val login: String, val tokens: SignedInToken?, val unkept: String? = null)

/**
 * The token a kind uses (spec/gitlab.md, Signing in, step 7): Review Lens's own pair when it holds one; else [cli]'s, asked
 * by name for the [remembered] account, or for [own]'s login when its pair is gone (the same login standing in), so the
 * CLI's active account, maybe another, is never taken for it.
 */
fun tokensFor(own: OwnAccount?, remembered: String?, cli: (String?) -> TokenSource): TokenSource = own?.tokens ?: cli(remembered ?: own?.login)

/**
 * The pick when gh's or glab's token couldn't be had ([e]; spec/gitlab.md, Signing in, step 7): a tool stuck on a prompt
 * couldn't be asked, so why is said and, with an account remembered, no card names it signed out; one not installed, too
 * old or holding no account has no token, so the card ([none]).
 */
fun noToken(e: Exception, none: Pick): Pick = when {
    (e as? CliException)?.timedOut != true -> none
    none.remembered != null -> Pick(null, TokenAccount.stuckWhy(e), remembered = none.remembered, unanswered = true)
    else -> none.copy(why = TokenAccount.stuckWhy(e), unanswered = true)
}

/**
 * The pick when the tool standing in for [none]'s ended own account couldn't be asked ([e]: stuck on a prompt, or its
 * token's account not told): said, naming that account, never its card or lost (spec/gitlab.md, step 7: a tool
 * that couldn't be asked loses nothing). Null for any other failure, which leaves the account's card.
 */
fun standInUnasked(e: Exception, none: Pick): Pick? = when {
    e is UncheckedAccount -> e.message
    (e as? CliException)?.timedOut == true -> TokenAccount.stuckWhy(e)
    else -> null
}?.let { Pick(null, it, remembered = none.remembered, standsIn = none.account, unanswered = true) }

/**
 * Review Lens's own account on [server], a refused pair renewed by [renewal]: the [remembered] one, null when this IDE isn't signed in to it, else the last signed in; from the
 * store (it may ask the OS keychain: off EDT). Listed with no entry, it is listed as ended: a keychain that refused to save
 * it (locked, its prompt cancelled) tells nobody, so every pick says it until a list shows it ([Accounts.said]). Found again, it is back.
 */
fun ownAccount(server: String, renewal: (Tokens) -> Renewal, accounts: Accounts = Accounts.ide, remembered: String? = null): OwnAccount? {
    val row = accounts.row(server, remembered) ?: return null
    if (accounts.tokens(row) != null) {
        if (row.ended) { runCatching { accounts.mark(row.id, ended = false) }; accounts.said(server, row.login) }
        return OwnAccount(row.login, SignedInToken(server, row.login, renewal, accounts))
    }
    // no longer listed (null): a newer sign-in replaced it, or a Sign out took it, while its entry was read. A list that can't
    // be written now fails no pick, and blames no keychain: a refused renewal it couldn't note looks the same
    val was = runCatching { accounts.mark(row.id, ended = true) }.getOrElse { return OwnAccount(row.login, null) } ?: return ownAccount(server, renewal, accounts, remembered)
    return OwnAccount(row.login, null, "Your keychain didn't keep your sign-in as ${row.login}".takeIf { accounts.unkept(row, now = !was.ended) })
}
