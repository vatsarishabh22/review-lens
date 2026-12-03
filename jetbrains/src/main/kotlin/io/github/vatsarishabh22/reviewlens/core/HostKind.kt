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
                /** The account Review Lens signed in as on this server: the one reviewing, or, with no host, the one to sign in as again. */
                val account: String? = null,
                /** The tool whose sign-in [host] uses (gh, glab); null for Review Lens's own, the only one it can sign out of. */
                val cli: String? = null)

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
     * every call names, and for a [list] the one it lists and its header's switch. No account: a [Pick] without a host.
     */
    fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean): Pick
}

/**
 * Where an account's token for one server comes from (gh's today; glab's and the plugin's own sign-in next). Both reads
 * run a CLI or the network: call off EDT, within the milliseconds given.
 */
interface TokenSource {
    /** The account's token now; null when it has none to give. Throws with the reason the user can act on (a CLI too old, a prompt nobody answered). */
    fun token(timeoutMs: Int): String?

    /**
     * Another token than [refused], which the server just answered 401 to (revoked, expired, a new sign-in meanwhile);
     * null when there is none. The transport treats a throw, or the refused token handed back, as no replacement. A
     * source whose renewal spends something single-use (a refresh token) renews once for however many calls were refused
     * with the same token.
     */
    fun renewed(refused: String, timeoutMs: Int): String?
}
