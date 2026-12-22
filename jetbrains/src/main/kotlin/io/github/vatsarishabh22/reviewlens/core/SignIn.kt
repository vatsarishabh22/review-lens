package io.github.vatsarishabh22.reviewlens.core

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

    /** A new code; throws with the reason when the host gives none. */
    fun code(): DeviceCode

    /**
     * Waits for [code] to be approved, asking at the host's interval, until it ends or [stopped] says so; a signed-in account
     * is stored, [saving] told while the keychain is still asked to keep it.
     */
    fun await(code: DeviceCode, saving: () -> Unit = {}, stopped: () -> Boolean): SignInEnd
}
