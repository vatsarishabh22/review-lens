package io.github.vatsarishabh22.reviewlens.core

/**
 * What a pick found: the [host] (none means the branch list), [why] there is none when the user can act on it (an old
 * `gh`), and for a list, what the header's [switch] offers (spec/README.md, Forks).
 */
data class Pick(val host: ReviewHost?, val why: String? = null, val switch: Switch = Switch(),
                /** Said once above the sign-in card: the keychain didn't keep the account's sign-in. Every pick carries it until a list shows it. */
                val notice: String? = null,
                /** What the claiming kind calls a review, known with no account signed in; GitHub's words when no kind claimed origin. */
                val unit: ReviewUnit = ReviewUnit.PR,
                /** The server when Review Lens can sign in to it itself (spec/gitlab.md, Signing in): the card is offered with no host, or when the host refuses the token. */
                val signIn: String? = null,
                /** Review Lens's own account when it is the one in use: the one reviewing, or, with no host, the one to sign in as again. */
                val account: String? = null,
                /** The tool whose sign-in [host] uses (gh, glab); null for Review Lens's own. */
                val cli: String? = null,
                /** The checkout's remembered account ([AccountFile]), whoever's token stands for it; null while none is. */
                val remembered: String? = null,
                /** A list's token not checked to be [remembered]'s (glab's: the list's read checks it): a review never takes it. */
                val unchecked: Boolean = false,
                /** Review Lens's own account whose pair is gone, when [cli] holds the same login and goes on for it (spec step 7). */
                val standsIn: String? = null,
                /** Origin's server, known with no host: the row names the account there even when nothing can be sent. */
                val server: String? = null,
                /** The tool couldn't be asked whose token it holds (a prompt nobody answered, the host silent): not signed out, unknown. */
                val unanswered: Boolean = false,
                /** With [unanswered], the tool that couldn't be asked; null for Review Lens's own sign-in. */
                val asked: String? = null,
                /** The claiming kind's name ("GitHub"), known with no host: a lost review's words still name it. */
                val name: String? = null,
                /** Whom you signed out as in this checkout ([AccountFile.signedOut]): no account is used, nobody was asked. */
                val signedOut: String? = null,
                /** What a list's first open asks, known once read ([FirstQuestion]); with no [host], asked before any account was used. */
                val question: Lazy<FirstQuestion?>? = null,
                /** For a list, the websites there are to choose from; null with one. Not answered: asked before any account was used. */
                val websites: Websites? = null,
                /** On a company's own server, what it runs, known or to be asked, or the public website it is that no kind works with; null on a public one of theirs. */
                val runs: ServerRuns? = null,
                /** For a list of a project with no remote: how far connecting it has come, and once an account is known there, what [finder] finds with it, in [host]'s place. */
                val unlinked: Unlinked? = null, val finder: RepositoryFinder? = null) {
    /** Why a call finds no host, in the words the list would use. */
    val said: String? get() = why ?: notice

    /** Which sign-in the pick goes through, as `account.json` names it. */
    val via: String get() = cli ?: HeldAccount.OWN

    /**
     * Who "Reviewing as" names for this pick (spec/gitlab.md, Signing in, steps 5 and 7), the one rule for the list and a
     * review: Review Lens's own [account] when in use, else the [viewer] a list was read as, else the [remembered] one,
     * else the one [cli] [standsIn] for, else whom you [signedOut] as here; with no host, that account not signed in. [signedIn] false also when a read named
     * another account or refused the token. A stand-in ([InUse.handover]) only once known to be that account's: a checked
     * token, or an [unchecked] one the [viewer] read names. Null with no account to name, or no server known.
     */
    fun inUse(held: List<HeldAccount>, viewer: String? = null, signedIn: Boolean = true): InUse? {
        val server = host?.server ?: this.server ?: return null
        val known = signedIn && host != null
        return InUse(server, account ?: viewer ?: remembered ?: standsIn ?: signedOut ?: return null, cli ?: asked, held, known,
            handover = standsIn != null && known && (!unchecked || viewer.equals(standsIn, ignoreCase = true)), unanswered = unanswered && host == null)
    }
}

/**
 * One kind of code host (GitHub, GitLab): the picker asks each registered kind in turn whether it [claims] origin's
 * server, and the one that does [connect]s the checkout (spec/gitlab.md, Picking the host).
 */
interface HostKind {
    /** What this kind of host calls one review (`#7` pull request, `!5` merge request). */
    val unit: ReviewUnit

    /** The host's name in the UI's words ("GitHub", "GitLab"), the same as its [ReviewHost.name]. */
    val name: String

    /** Its mark before the repository's name. */
    val badge: HostBadge

    /** Whether [server] (origin's host, an SSH alias resolved) is surely this kind's, as the CLIs [on] the project's computer know it: never a guess, as the UI says so. */
    fun claims(server: String, on: Machine): Boolean

    /** Its name on a company's own server, where that is another product. */
    val serverName: String get() = name

    /** How a company's server is told to be this kind's, signed out; null: only you or a CLI can say. */
    val sign: ServerSign? get() = null

    /** How a company's server of this kind takes a pasted token; null: the CLI's sign-in only. */
    val tokens: PersonalTokens? get() = null

    /** The page on [server] that makes a new repository, [name] filled in where it takes one; null: none known, so none is offered. */
    fun newRepository(server: String, name: String): NewPage? = null

    /**
     * The host for [git] on [server], whose [remotes] are the ones on that server: the account's token, the repository
     * every call names, and for a [list] the one it lists and its header's switch, as the [remembered] account (spec/gitlab.md,
     * Signing in, step 7; null while none is) through the sign-in [via] names (null: any). No account: a [Pick] without a host.
     * With no [remotes], a project not connected yet: a [Pick.finder] in the host's place.
     */
    fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick

    /**
     * The accounts this kind's CLI holds for [server] [on] the project's computer, read without the network, for the switch's menu (spec/gitlab.md,
     * Signing in, step 7); none when it can't tell offline.
     */
    fun held(server: String, on: Machine): List<HeldAccount> = emptyList()

    /** Those of [held] a first open counts, [env] being the project's computer's variables: all, unless one there overrules the CLI's accounts. */
    fun counted(server: String, held: List<HeldAccount>, env: (String) -> String?): List<HeldAccount> = held

    /** The other names its servers answer SSH under (port 443), each with the server it is; every kind is asked, before one [claims]. */
    val sshNames: Map<String, String> get() = emptyMap()

    /** How git names an account of this kind (spec/gitlab.md, Picking the host, steps 2 and 3); null: git isn't asked. */
    val gitLogin: GitLogin? get() = null

    /** How this kind's tokens start: such a word is never shown as an account's name, on any kind's server. */
    val tokenStart: Regex? get() = null

    /** Review Lens's own app on the one server of this kind it signs in to; null: the CLI's sign-in only. */
    val signInApp: SignInApp? get() = null
}

/** This kind's [HostKind.signInApp] when it is [server]'s. */
fun HostKind.appOn(server: String): SignInApp? = signInApp?.takeIf { it.server == server }

/** A login's whole [shape] on a kind of host, and the [greeting] ssh gets there, its first group the account's name. */
class GitLogin(val shape: Regex, val greeting: Regex)

/** An account [login] that can be picked in "Reviewing as", and the sign-ins holding it ("Review Lens", "gh"). */
data class HeldAccount(val login: String, val from: List<String>) {
    companion object {
        /** Review Lens's own sign-in, as a source in the menu ("from Review Lens"). */
        const val OWN = "Review Lens"
    }
}

/**
 * The account [login] a checkout reviews as on [server], through [cli] (null: Review Lens's own; the one that couldn't be asked when [unanswered]), and every one [held]
 * there; not [signedIn] when [login] is only the remembered one, a list read naming nobody or another account; a
 * [handover] when [cli] stands in for Review Lens's own sign-in of [login], which ended (spec/gitlab.md, step 7); [unanswered]
 * when not [signedIn] only because the tool couldn't be asked.
 */
data class InUse(val server: String, val login: String, val cli: String?, val held: List<HeldAccount>, val signedIn: Boolean = true, val handover: Boolean = false,
                 val unanswered: Boolean = false)

/**
 * A token was found but whose it is couldn't be told (the host didn't answer), or the keychain holding it couldn't be
 * read: said, never read as signed out. [timedOut] when no time was left to ask: after a 401 that is no replacement, so
 * the call stays a refusal (HostHttp's renewal). [askAgain] for a tool stuck on a prompt: the next call picks again, as it may
 * be answered by then; never for Review Lens's own keychain, where a pick could raise another password window.
 */
class UncheckedAccount(message: String, val timedOut: Boolean = false, val askAgain: Boolean = false) : RuntimeException(message)

/**
 * A tool's token the host says is another account's, not the one asked for: no token for it (spec/gitlab.md, step 7), so
 * a review loses that account's sign-in, its words naming who the tool holds; never "couldn't tell" ([UncheckedAccount]).
 */
class OtherAccount(by: String, holds: String, wanted: String) : RuntimeException(notTheAccount(by, holds, wanted))

/** A tool or host ([by]) holding [holds] where [wanted] is the account: what to run, with [tool]'s login command when one signs in. */
fun notTheAccount(by: String, holds: String, wanted: String, tool: String? = by) =
    "$by is signed in as $holds, not $wanted: sign in as $wanted${tool?.let { " with $it auth login" }.orEmpty()}"

/**
 * Where an account's token for one server comes from (gh's, glab's, or Review Lens's own sign-in). Both reads
 * run a CLI or the network: call off EDT, within the milliseconds given.
 */
interface TokenSource {
    /** The account's token now; null when it has none to give. Throws with the reason the user can act on (a CLI too old, a prompt nobody answered). */
    fun token(timeoutMs: Int): String?

    /**
     * Another token than [refused], which the server just answered 401 to (revoked, expired, a new sign-in meanwhile);
     * null when there is none. The transport treats a throw, or the refused token handed back, as no replacement, except
     * [UncheckedAccount] with time left to ask: the call then fails with its words, not marked refused (a stuck tool's pick is made again). An [OtherAccount]
     * leaves the call refused, in its words. A source whose renewal spends something single-use (a refresh token) renews
     * once for however many calls were refused with the same token.
     */
    fun renewed(refused: String, timeoutMs: Int): String?
}
