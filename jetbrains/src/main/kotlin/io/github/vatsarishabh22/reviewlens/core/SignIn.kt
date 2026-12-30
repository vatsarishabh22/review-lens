package io.github.vatsarishabh22.reviewlens.core

/** A host's OAuth app for the device sign-in (spec/gitlab.md, Signing in): a public client, no secret ships. */
data class SignInApp(
    val server: String, val hostName: String, val site: String, val api: String,
    val codePath: String, val tokenPath: String, val clientId: String, val scope: String, val loginField: String,
    /** Where you revoke what you approved: only the host can end it everywhere. */
    val accessPage: String,
    /** Whether the page that takes the code lets you choose the account (both seen). */
    val picksAccount: Boolean,
)

/** The code a device sign-in shows (spec/gitlab.md, Signing in): [userCode] entered at [verificationUri]. */
data class DeviceCode(val userCode: String, val verificationUri: String, val deviceCode: String, val intervalS: Int, val expiresInS: Int)

/** How a device sign-in ended. */
sealed interface SignInEnd {
    data class SignedIn(val login: String) : SignInEnd
    /** Nobody approved the code in time. */
    data object Expired : SignInEnd
    /** Cancel was pressed on the host's page. */
    data object Denied : SignInEnd
    /** Stopped here: Cancel in the card, a new sign-in on it, or the IDE closing. */
    data object Stopped : SignInEnd
}

/** Review Lens's own sign-in to one server, a device code approved in the browser. Both calls use the network: off EDT. */
interface SignIn {
    /** The host's name in the card's words ("GitHub"). */
    val hostName: String

    /** What the approval asks for, in the host's own words, a space between two ("repo read:org"). */
    val scope: String

    /** Whether the host's page lets you choose the account; else it connects the one the browser is signed in to. */
    val picksAccount: Boolean

    /** A new code; throws with the reason when the host gives none. */
    fun code(): DeviceCode

    /**
     * Waits for [code] to be approved, asking at the host's interval, until it ends or [stopped] says so; a signed-in account
     * is stored.
     */
    fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd
}
