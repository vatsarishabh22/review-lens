package io.github.vatsarishabh22.reviewlens.core

import com.google.gson.Gson
import java.nio.file.Files

/** `.git/review-lens/account.json` (spec/gitlab.md, Signing in, step 7): the account this checkout lists and reviews as. */
class AccountFile(private val git: GitClient) {
    /** The file's shape. */
    private class Saved(val server: String? = null, val login: String? = null)

    private val file get() = git.gitDir.resolve("review-lens/account.json")

    /** The login remembered for [server]; null when none is, the file blank, unreadable or naming another server (origin moved). */
    fun login(server: String): String? = runCatching { Gson().fromJson(Files.readString(file), Saved::class.java) }.getOrNull()
        ?.takeIf { it.server.equals(server, ignoreCase = true) }?.login?.takeIf { it.isNotBlank() }

    /** Remembers [login] on [server] only while none is remembered there, so a list never replaces a pick; whether it wrote. */
    fun rememberIfNone(server: String, login: String): Boolean = synchronized(LOCK) {
        if (login.isBlank() || login(server) != null) return false
        remember(server, login)
        true
    }

    /** Remembers [login] on [server] whatever was: the switch, your click (spec/gitlab.md, Signing in, step 7). */
    fun remember(server: String, login: String) = synchronized(LOCK) { writeWhole(file, Gson().toJson(Saved(server, login))) }

    /** Forgets [login] on [server] when the file names it (your Sign out, spec/gitlab.md, step 7); whether it did. */
    fun forget(server: String, login: String): Boolean = synchronized(LOCK) {
        login(server).equals(login, ignoreCase = true).also { if (it) Files.deleteIfExists(file) }
    }

    private companion object {
        /** One writer at a time, so a list's check-then-write never lands over a switch's write made between the two. */
        val LOCK = Any()
    }
}
