package io.github.vatsarishabh22.reviewlens.host.signin

import io.github.vatsarishabh22.reviewlens.core.*

/** The tool a kind of host borrows a sign-in from (gh, glab): how its token is asked, and its words when it gives none. */
class Lender(
    val name: String,
    /** Its token as the login given, or whoever it holds with none. */
    val token: (String?) -> TokenSource,
    /** [token], always checked to be that login's before it is used: for when Review Lens's own store couldn't be read. */
    val checked: (String?) -> TokenSource = token,
    /** Why it gave no token, when it failed. */
    val why: (Exception) -> String,
    /** What to do when it holds no account and Review Lens can't sign in itself. */
    val noAccount: String,
)

/**
 * The account a checkout goes as on a server Review Lens signs in to by [app] (null: it can't), the one choice for every kind of host (spec/gitlab.md, Signing in, step 7):
 * Review Lens's own ([ownRead]), used when it is the [remembered] one or none is; else the [lender]'s, asked only then: an
 * own account whose pair is gone goes on through the lender when it holds that login, else gets the card naming it.
 * A checkout whose file says it goes [via] the lender stays on its sign-in of the account while that works; else Review
 * Lens's own of the same account stands in, by the order above.
 * [connect] makes the kind's pick from the token, its source and the pick naming the account; no token, a pick without a host.
 */
fun chooseAccount(app: SignInApp?, remembered: String?, ownRead: () -> OwnAccount?, lender: Lender, via: String? = null, connect: (String, TokenSource, Pick) -> Pick): Pick {
    // asked checked: another account's token must fall to our own sign-in of this one, not be found out by the list's read
    val lent = if (via == lender.name && remembered != null) lender.checked(remembered).let { it to runCatching { it.token(10_000) } } else null
    lent?.second?.getOrNull()?.let { return connect(it, lent.first, Pick(null, signIn = app?.server, remembered = remembered, cli = lender.name)) }
    // a keychain that didn't answer or refused is said, never read as "not signed in": that would fall to the lender's
    // account. Only the remembered account is still asked of it, by name and checked: said when it doesn't hold it
    var unread: Pick? = null
    val own = try { ownRead() } catch (e: CliException) {
        unread = Pick(null, e.message, remembered = remembered, unanswered = true)
        if (remembered == null) return unread
        null
    }?.takeIf { remembered == null || it.login.equals(remembered, ignoreCase = true) }
    // a store that couldn't be read is why, should the lender's token be refused too: no card, as nobody is known signed out
    val none = Pick(null, why = unread?.why, notice = own?.unkept, signIn = app?.server.takeIf { unread == null }, account = own?.login, remembered = remembered)
    val ours = own?.tokens != null
    val standsIn = own?.login?.takeUnless { ours }
    val tokens = tokensFor(own, remembered, if (unread == null) lender.token else lender.checked)
    // nothing of ours to go on with, and the lender's token another account's, or not told: a list takes it unchecked, as its
    // own read names whose it is, so the row stays and offers that account
    val named = unread == null && lender.token !== lender.checked && lent?.second?.exceptionOrNull().let { it is OtherAccount || it is UncheckedAccount }
    val token = try {
        // the lender just asked isn't asked twice: one stuck on a prompt would wait again
        if (lent != null && !ours && !named) lent.second.getOrThrow() else tokens.token(10_000)
    } catch (e: Exception) { // no account for the host, or the tool not installed ("Cannot run program"), too old or stuck
        unread?.let { return it }
        if (ours) return Pick(null, e.message, account = own?.login, remembered = remembered, unanswered = true) // our own store didn't answer this time: said, no card, never the lender's
        if (standsIn != null) return standInUnasked(e, none, lender.why(e))?.copy(asked = lender.name) ?: none // the lender holds none for the ended account: its card
        if (e is OtherAccount) return none.copy(why = e.message) // the host says the lender holds another: nothing holds the account, its card
        if (e is UncheckedAccount) return Pick(null, e.message, remembered = remembered, unanswered = true, asked = lender.name) // its token may be the account: said, no card
        return noToken(e, none, lender.why(e)).let { if (it.unanswered) it.copy(asked = lender.name) else it }
    } ?: return unread ?: if (none.signIn != null) none else none.copy(why = lender.noAccount) // the card, naming the account
    // the lender the checkout goes through couldn't be asked: why another sign-in stands in, never that it doesn't work
    val unasked = lent?.second?.exceptionOrNull()?.let { e -> if (e is UncheckedAccount) e.message else if ((e as? CliException)?.timedOut == true) lender.why(e as CliException) else null }
    return connect(token, tokens, none.copy(why = none.why ?: unasked.takeIf { ours }, cli = lender.name.takeUnless { ours }, account = own?.login?.takeIf { ours }, standsIn = standsIn))
}
