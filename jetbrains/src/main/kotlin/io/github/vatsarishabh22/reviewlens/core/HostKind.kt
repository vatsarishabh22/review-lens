package io.github.vatsarishabh22.reviewlens.core

/**
 * What a pick found: the [host] (none means the branch list), [why] there is none when the user can act on it (an old
 * `gh`), and for a list, what the header's [switch] offers (spec/README.md, Forks).
 */
data class Pick(val host: ReviewHost?, val why: String? = null, val switch: Switch = Switch(),
                /** What the claiming kind calls a review, known with no account signed in; GitHub's words when no kind claimed origin. */
                val unit: ReviewUnit = ReviewUnit.PR,
                /** The server when Review Lens can sign in to it itself (spec/gitlab.md, Signing in): the card is offered with no host, or when the host refuses the token. */
                val signIn: String? = null,
                /** Review Lens's own account when it is the one in use: the one reviewing, or, with no host, the one to sign in as again. */
                val account: String? = null,
                /** The tool whose sign-in [host] uses (gh, glab); null for Review Lens's own, the only one it can sign out of. */
                val cli: String? = null,
                /** The checkout's remembered account ([AccountFile]), whoever's token stands for it; null while none is. */
                val remembered: String? = null,
                /** A list's token not checked to be [remembered]'s (glab's: the list's read checks it): a review never takes it. */
                val unchecked: Boolean = false) {
    /**
     * Who "Reviewing as" names for this pick (spec/gitlab.md, Signing in, steps 5 and 7), the one rule for the list and a
     * review: Review Lens's own [account] when in use, else the [viewer] a list was read as, else the [remembered] one,
     * through [cli]; [signedIn] false only when a read named another account. Null with no host or no account.
     */
    fun inUse(held: List<HeldAccount>, viewer: String? = null, signedIn: Boolean = true): InUse? {
        val server = host?.server ?: return null
        return InUse(server, account ?: viewer ?: remembered ?: return null, cli, held, signedIn)
    }
}

/**
 * One kind of code host (GitHub; GitLab next): the picker asks each registered kind in turn whether it [claims] origin's
 * server, and the first that does [connect]s the checkout (spec/gitlab.md, Picking the host).
 */
interface HostKind {
    /** What this kind of host calls one review (`#7` pull request, `!5` merge request). */
    val unit: ReviewUnit

    /** Whether [server] (origin's host, an SSH alias resolved) is this kind's. */
    fun claims(server: String): Boolean

    /**
     * The host for [git] on [server], whose [remotes] are the ones on that server: the account's token, the repository
     * every call names, and for a [list] the one it lists and its header's switch, as the [remembered] account (spec/gitlab.md,
     * Signing in, step 7; null while none is). No account: a [Pick] without a host.
     */
    fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?): Pick

    /**
     * The accounts this kind's CLI holds for [server], read without the network, for the switch's menu (spec/gitlab.md,
     * Signing in, step 7); none when it can't tell offline.
     */
    fun held(server: String): List<HeldAccount> = emptyList()
}

/** An account [login] that can be picked in "Reviewing as", and the sign-ins holding it ("Review Lens", "gh"). */
data class HeldAccount(val login: String, val from: List<String>) {
    companion object {
        /** Review Lens's own sign-in, as a source in the menu ("from Review Lens"). */
        const val OWN = "Review Lens"
    }
}

/**
 * The account [login] a checkout reviews as on [server], through [cli] (null: Review Lens's own), and every one [held]
 * there; not [signedIn] when [login] is only the remembered one, a list read naming nobody or another account.
 */
data class InUse(val server: String, val login: String, val cli: String?, val held: List<HeldAccount>, val signedIn: Boolean = true)

/**
 * A token was found but whose it is couldn't be told (the host didn't answer): said, never read as signed out. [timedOut]
 * when no time was left to ask: after a 401 that is no replacement, so the call stays a refusal (HostHttp's renewal).
 */
class UncheckedAccount(message: String, val timedOut: Boolean = false) : RuntimeException(message)

/** A tool or host ([by]) holding [holds] where [wanted] is the account: what to run, with [tool]'s login command when one signs in. */
fun notTheAccount(by: String, holds: String, wanted: String, tool: String? = by) =
    "$by is signed in as $holds, not $wanted: sign in as $wanted${tool?.let { " with $it auth login" }.orEmpty()}"

/**
 * Where an account's token for one server comes from (gh's today; glab's and the plugin's own sign-in next). Both reads
 * run a CLI or the network: call off EDT, within the milliseconds given.
 */
interface TokenSource {
    /** The account's token now; null when it has none to give. Throws with the reason the user can act on (a CLI too old, a prompt nobody answered). */
    fun token(timeoutMs: Int): String?

    /**
     * Another token than [refused], which the server just answered 401 to (revoked, expired, a new sign-in meanwhile);
     * null when there is none. The transport treats a throw, or the refused token handed back, as no replacement, except
     * [UncheckedAccount] with time left to ask: the call then fails with its words, not marked refused. A
     * source whose renewal spends something single-use (a refresh token) renews once for however many calls were refused
     * with the same token.
     */
    fun renewed(refused: String, timeoutMs: Int): String?
}
