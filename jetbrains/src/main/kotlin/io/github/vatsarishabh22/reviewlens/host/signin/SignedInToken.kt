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
 * Review Lens's own token for [login] on the flow's server (spec/gitlab.md, Signing in, step 4). One renewal at a time per
 * server and account in this IDE, whatever window or call asks: it spends a single-use refresh token, and runs to the end
 * on its own thread, stored even when every caller gave up waiting.
 */
class SignedInToken(
    private val server: String, private val login: String,
    private val flow: DeviceFlow, private val accounts: Accounts = Accounts.ide,
    private val run: (Runnable) -> Unit = { AppExecutorUtil.getAppExecutorService().execute(it) },
) : TokenSource {
    private val key = "$server $login"

    override fun token(timeoutMs: Int): String? = accounts.tokens(server, login)?.access

    override fun renewed(refused: String, timeoutMs: Int): String? {
        val mine = CompletableFuture<String?>()
        val running = renewals.putIfAbsent(key, mine)
        if (running == null) try {
            run(Runnable { try { mine.complete(renew(refused)) } catch (e: Throwable) { mine.completeExceptionally(e) } finally { renewals.remove(key, mine) } })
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
        // read again first: another call, window or IDE sharing the keychain may have renewed already
        val now = accounts.tokens(server, login) ?: return null
        if (now.access != refused) return now.access
        // a pair without a refresh token can't be renewed: a 401 on it is a refusal
        val renewal = now.refresh?.let(flow::refresh) ?: Renewal.Refused
        return when (renewal) {
            is Renewal.Renewed -> renewal.tokens.takeIf { accounts.renewed(server, login, it) }?.access
            // refused: another window or IDE may have stored a new pair a moment ago, kept; else the pair is gone, the account stays.
            // ponytail: two IDEs renewing in one second can still both spend it; an in-process lock can't close that. The loser
            // reads the winner's pair: reusing a spent refresh token is refused and leaves the new pair working (measured, both hosts)
            Renewal.Refused -> if (accounts.dropIf(server, login, now)) null else accounts.tokens(server, login)?.access
            Renewal.NoAnswer -> null
        }
    }

    private companion object {
        /** Renewals in flight, for every project window of this IDE. ponytail: two IDEs renewing in the same second can still both spend it; the loser reads the winner's pair once. */
        val renewals = ConcurrentHashMap<String, CompletableFuture<String?>>()
    }
}

/** Review Lens's own sign-in on [server]: the account and its token source, or the account alone when its pair is gone; null when never signed in there. */
data class OwnAccount(val login: String, val tokens: SignedInToken?)

/**
 * The token a kind uses (spec/gitlab.md, Signing in, step 7): Review Lens's own pair when it holds one; else [cli]'s, asked
 * by name for the [remembered] account, or for [own]'s login when its pair is gone (the same login standing in), so the
 * CLI's active account, maybe another, is never taken for it.
 */
fun tokensFor(own: OwnAccount?, remembered: String?, cli: (String?) -> TokenSource): TokenSource = own?.tokens ?: cli(remembered ?: own?.login)

/**
 * The pick when gh's or glab's token couldn't be had ([e]; spec/gitlab.md, Signing in, step 7): a tool stuck on a prompt
 * couldn't be asked, so [why] is said and, with an account remembered, no card names it signed out; one not installed, too
 * old or holding no account has no token, so the card ([none]) where Review Lens signs in itself, else [why].
 */
fun noToken(e: Exception, none: Pick, why: String?): Pick = when {
    (e as? CliException)?.timedOut == true -> if (none.remembered != null) Pick(null, why, remembered = none.remembered, unanswered = true) else none.copy(why = why, unanswered = true)
    none.signIn != null -> none
    else -> none.copy(why = why)
}

/**
 * The pick when the tool standing in for [none]'s ended own account couldn't be asked ([e]: stuck on a prompt, or its
 * token's account not told): said ([why]), naming that account, never its card or lost (spec/gitlab.md, step 7: a tool
 * that couldn't be asked loses nothing). Null for any other failure, which leaves the account's card.
 */
fun standInUnasked(e: Exception, none: Pick, why: String?): Pick? = when {
    e is UncheckedAccount -> e.message
    (e as? CliException)?.timedOut == true -> why
    else -> null
}?.let { Pick(null, it, remembered = none.remembered, standsIn = none.account, unanswered = true) }

/** [server]'s own account, null when another is [remembered] (its pair isn't read), from the store (it may ask the OS keychain: off EDT). */
fun ownAccount(server: String, accounts: Accounts = Accounts.ide, remembered: String? = null): OwnAccount? {
    val app = SignInApp.of(server) ?: return null
    fun asked(login: String) = remembered == null || login.equals(remembered, ignoreCase = true)
    val login = accounts.account(server)?.takeIf(::asked)
    val pair = login?.let { accounts.tokens(server, it) }
    // another account's repository never hears, or uses up, what is said of this one
    accounts.lastSaved(server)?.takeIf { asked(it) && (it != login || pair == null) }?.let { accounts.checkSaved(server) }
    return login?.let { OwnAccount(it, pair?.let { _ -> SignedInToken(server, it, DeviceFlow(app, accounts), accounts) }) }
}
