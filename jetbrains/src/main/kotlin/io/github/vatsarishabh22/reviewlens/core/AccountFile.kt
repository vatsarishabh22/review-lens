package io.github.vatsarishabh22.reviewlens.core

import com.google.gson.Gson
import com.intellij.openapi.diagnostic.logger

/**
 * `.git/review-lens/account.json` (spec/gitlab.md, Signing in, steps 5 and 7): the account this checkout lists and reviews
 * as, through which sign-in of it, or that you signed out here.
 */
class AccountFile(private val git: GitClient) {
    /** The file's shape; [via] and [out] absent until known. */
    private class Saved(val server: String? = null, val login: String? = null, val via: String? = null, val out: Boolean? = null)

    private val file get() = git.gitDir.resolve("review-lens/account.json")

    /** What the file says for [server]; null with no file, or one blank, damaged or naming another server (origin moved). Throws when it is there but can't be read: never taken as nothing remembered. */
    private fun saved(server: String): Saved? {
        val text = readIfThere(file) { "Couldn't read this repository's account (.git/review-lens/account.json)" } ?: return null
        return runCatching { Gson().fromJson(text, Saved::class.java) }.getOrNull()?.takeIf { it.server.equals(server, ignoreCase = true) && !it.login.isNullOrBlank() }
    }

    private fun write(saved: Saved) = try { writeWhole(file, Gson().toJson(saved)) }
        catch (e: java.io.IOException) { logger<AccountFile>().info("account.json not written", e); throw CliException("Couldn't save this repository's account (.git/review-lens/account.json)") }

    /** The login remembered for [server]; null when none is, or you signed out here ([signedOut]). */
    fun login(server: String): String? = saved(server)?.takeIf { it.out != true }?.login

    /** Which sign-in of [login] this checkout uses ("Review Lens", "gh", "glab"); null while the file doesn't say. */
    fun via(server: String): String? = saved(server)?.takeIf { it.out != true }?.via?.takeIf { it.isNotBlank() }

    /** Whom you signed out as here, so no account is used; null while signed in, or never. */
    fun signedOut(server: String): String? = saved(server)?.takeIf { it.out == true }?.login

    /** Which sign-in of [login] this checkout used until you signed out here; null when it didn't leave that one. */
    fun leftVia(server: String, login: String): String? = saved(server)?.takeIf { it.out == true && it.login.equals(login, ignoreCase = true) }?.via

    /**
     * Remembers [login] through [via] on [server] only while nothing is there, so a list never replaces a pick or your Sign
     * out; a file naming the same login with no `via` gets it. Whether it wrote.
     */
    fun rememberIfNone(server: String, login: String, via: String?): Boolean = synchronized(LOCK) {
        val now = saved(server)
        if (login.isBlank() || now != null && (now.out == true || now.via != null || via == null || !now.login.equals(login, ignoreCase = true))) return false
        remember(server, now?.login ?: login, via)
        true
    }

    /** Remembers [login] through [via] on [server] whatever was: the switch, your click (spec/gitlab.md, Signing in, step 7). */
    fun remember(server: String, login: String, via: String?) = synchronized(LOCK) { write(Saved(server, login, via)) }

    /** Your Sign out of this repository, leaving [login], and the sign-in of it used here, as the ones to come back as (step 5). Throws, writing nothing, when the file can't be read. */
    fun signOut(server: String, login: String) = synchronized(LOCK) {
        write(Saved(server, login, saved(server)?.takeIf { it.login.equals(login, ignoreCase = true) }?.via, out = true))
    }

    private companion object {
        /** One writer at a time, so a list's check-then-write never lands over a switch's write made between the two. */
        val LOCK = Any()
    }
}
