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
 * The account a checkout on [server] goes as, the one choice for every kind of host (spec/gitlab.md, Signing in, step 7):
 * Review Lens's own ([ownRead]), used when it is the [remembered] one or none is; else the [lender]'s, asked only then: an
 * own account whose pair is gone goes on through the lender when it holds that login, else gets the card naming it.
 * [connect] makes the kind's pick from the token, its source and the pick naming the account; no token, a pick without a host.
 */
fun chooseAccount(server: String, remembered: String?, ownRead: () -> OwnAccount?, lender: Lender, connect: (String, TokenSource, Pick) -> Pick): Pick {
    // a keychain that didn't answer or refused is said, never read as "not signed in": that would fall to the lender's
    // account. Only the remembered account is still asked of it, by name and checked: said when it doesn't hold it
    var unread: Pick? = null
    val own = try { ownRead() } catch (e: CliException) {
        unread = Pick(null, e.message, remembered = remembered, unanswered = true)
        if (remembered == null) return unread
        null
    }?.takeIf { remembered == null || it.login.equals(remembered, ignoreCase = true) }
    // a store that couldn't be read is why, should the lender's token be refused too: no card, as nobody is known signed out
    val none = Pick(null, why = unread?.why, signIn = SignInApp.of(server)?.server.takeIf { unread == null }, account = own?.login, remembered = remembered)
    val ours = own?.tokens != null
    val standsIn = own?.login?.takeUnless { ours }
    val tokens = tokensFor(own, remembered, if (unread == null) lender.token else lender.checked)
    val token = try {
        tokens.token(10_000)
    } catch (e: Exception) { // no account for the host, or the tool not installed ("Cannot run program"), too old or stuck
        unread?.let { return it }
        if (ours) return Pick(null, e.message) // our own store didn't answer: said, no card, never the lender's
        if (standsIn != null) return standInUnasked(e, none, lender.why(e)) ?: none // the lender holds none for the ended account: its card
        if (e is OtherAccount) return none.copy(why = e.message) // the host says the lender holds another: nothing holds the account, its card
        if (e is UncheckedAccount) return Pick(null, e.message, remembered = remembered, unanswered = true) // its token may be the account: said, no card
        return noToken(e, none, lender.why(e))
    } ?: return unread ?: if (none.signIn != null) none else none.copy(why = lender.noAccount) // the card, naming the account
    return connect(token, tokens, none.copy(cli = lender.name.takeUnless { ours }, account = own?.login?.takeIf { ours }, standsIn = standsIn))
}
