package io.github.vatsarishabh22.reviewlens.host.signin

import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.UncheckedAccount
import java.util.concurrent.ConcurrentHashMap

/**
 * Whose a CLI's token is, as [hostName]'s `user` read [who] says (spec/gitlab.md, Signing in, step 7): gh's and glab's
 * plain token stands for an account only once this says so. The last answer per [tool] and [host] is kept.
 */
class TokenAccount(private val tool: String, private val hostName: String, private val host: String, private val who: (String, Int) -> String?) {
    /**
     * [token]'s account within [left] milliseconds; null when the host answers 401 (a dead token, never handed out again);
     * unknown is said, never null. [fresh] asks the host even when an answer is kept: after a 401, which may refuse the
     * call rather than the token (GitLab answers a second approve 401), only the host's `user` read tells them apart.
     */
    fun of(token: String, left: Int, fresh: Boolean = false): String? {
        val key = "$tool $host"
        val kept = keyOf(token)
        if ("$key $kept" in dead) return null
        if (!fresh) checked[key]?.takeIf { it.first == kept }?.let { return it.second }
        if (left <= 0) throw unchecked("$hostName wasn't asked in time", timedOut = true)
        val its = try { who(token, left) } catch (e: CliException) {
            if (e.refused) { dead += "$key $kept"; return null }
            throw unchecked(e.message.orEmpty())
        }
        return (its ?: throw unchecked("$hostName's answer named no account")).also { checked[key] = kept to it }
    }

    /**
     * What a tool that timed out ([e]) tells a refused call: it couldn't be asked, never that the account is signed out. [given]
     * under [ANSWERS_MS] milliseconds it may only have been cut short: no time left, and no word of a prompt.
     */
    fun stuck(e: CliException, given: Int) =
        if (given < ANSWERS_MS) unchecked(e.message.orEmpty(), timedOut = true) else UncheckedAccount(stuckWhy(e), askAgain = true)

    /** Whether the host still says whose the [refused] token is: it then refused the call, not the token. Asked fresh. */
    fun works(refused: String, left: Int) = runCatching { of(refused, left, fresh = true) }.getOrNull() != null

    private fun unchecked(why: String, timedOut: Boolean = false) = UncheckedAccount("Couldn't tell which account $tool's token is: $why", timedOut)

    /** Whether the host answered [token] 401 when asked whose it is: a pick made again never takes it (spec step 7). */
    fun dead(token: String) = "$tool $host ${keyOf(token)}" in dead

    companion object {
        /** What to do about a tool that timed out, whoever asked it. */
        fun stuckWhy(e: Exception) = "${e.message}; check for a keychain prompt"

        /** A tool given this long that didn't answer is stuck: glab answers in 0.58 to 1.7 s, gh sooner (measured). */
        const val ANSWERS_MS = 2_000

        /** Each tool and host's last token checked (by [keyOf], never the token) and its account: one pair, kept until another is checked. */
        private val checked = ConcurrentHashMap<String, Pair<String, String>>()
        /** Each tool and host's tokens the host answered 401 when asked whose they are (by [keyOf]): a few a session at most. */
        private val dead: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** Which token an answer is kept for, without keeping the token: a SHA-256 prefix, as a hash code can collide. */
        fun keyOf(token: String): String =
            java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(token.toByteArray()), 0, 8)
    }
}
