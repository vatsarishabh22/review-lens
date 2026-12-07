package io.github.vatsarishabh22.reviewlens.host.signin

import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.UncheckedAccount
import java.util.concurrent.ConcurrentHashMap

/**
 * Whose a CLI's token is, as [hostName]'s `user` read [who] says (spec/gitlab.md, Signing in, step 7): gh's and glab's
 * plain token stands for an account only once this says so. The last answer per [tool] and [host] is kept.
 */
class TokenAccount(private val tool: String, private val hostName: String, private val host: String, private val who: (String, Int) -> String?) {
    /** [token]'s account within [left] milliseconds; null when the host answers 401 (a dead token); unknown is said, never null. */
    fun of(token: String, left: Int): String? {
        val key = "$tool $host"
        val kept = keyOf(token)
        checked[key]?.takeIf { it.first == kept }?.let { return it.second }
        if (left <= 0) throw unchecked("$hostName wasn't asked in time", timedOut = true)
        val its = try { who(token, left) } catch (e: CliException) {
            if (e.refused) return null
            throw unchecked(e.message.orEmpty())
        }
        return (its ?: throw unchecked("$hostName's answer named no account")).also { checked[key] = kept to it }
    }

    private fun unchecked(why: String, timedOut: Boolean = false) = UncheckedAccount("Couldn't tell which account $tool's token is: $why", timedOut)

    companion object {
        /** Each tool and host's last token checked (by [keyOf], never the token) and its account: one pair, kept until another is checked. */
        private val checked = ConcurrentHashMap<String, Pair<String, String>>()

        /** Which token an answer is kept for, without keeping the token: a SHA-256 prefix, as a hash code can collide. */
        fun keyOf(token: String): String =
            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray()), 0, 8)
    }
}
