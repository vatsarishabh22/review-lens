package io.github.vatsarishabh22.reviewlens.host.gitlab

import io.github.vatsarishabh22.reviewlens.core.*
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * GitLab as a [HostKind] (spec/gitlab.md, Picking the host): gitlab.com by name, any other server but github.com when
 * glab holds a token for it; glab's account, on origin's project. GitLab forks list their own MRs for now.
 */
object GitLabKind : HostKind {
    override val unit = ReviewUnit.MR

    /**
     * Each server's answer this session. ponytail: a glab sign-in to a new server shows after an IDE restart, and a glab that
     * fails (a stuck prompt past 3 s) leaves a company GitLab to GitHub's words until the next pick; both end with the sign-in,
     * whose signed-out `/api/v4/version` probe tells the server's kind apart from whether an account is signed in.
     */
    private val known = ConcurrentHashMap<String, Boolean>()

    // 3 s: glab answered in 0.58 to 1.7 s (measured); a prompt nobody answers holds a company GitHub server's list load that long, never 10 s
    override fun claims(server: String) = claims(server, known) { GlabToken(it).token(3_000) != null }

    /**
     * [server] is GitLab's: gitlab.com is, github.com never asks glab, any other is [glabKnows] it, its answer [kept]; a glab
     * that failed (a prompt nobody answered, not installed) gave none, so the next pick asks again, as a pick's miss is never kept.
     */
    internal fun claims(server: String, kept: MutableMap<String, Boolean>, glabKnows: (String) -> Boolean): Boolean = when (server) {
        "gitlab.com" -> true
        "github.com" -> false
        else -> kept[server] ?: runCatching { glabKnows(server) }.getOrNull()?.also { kept[server] = it } ?: false
    }

    /** glab's account on [server], on origin's project; no glab or no token: the branch list, saying what to do. */
    override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean): Pick {
        val tokens = GlabToken(server)
        val token = try {
            tokens.token(10_000)
        } catch (e: Exception) {
            return Pick(null, noTokenWhy(e))
        } ?: return Pick(null, "Sign in to GitLab with glab auth login")
        val project = git.originUrl()?.let(::remotePath) ?: return Pick(null)
        return Pick(GitLabClient(GitLabApi(server, token, tokens = tokens), project))
    }

    /** Why glab gave no token: not installed, or stuck on a prompt; else its own words. */
    internal fun noTokenWhy(e: Exception): String = when {
        e.message.orEmpty().contains("Cannot run program") -> "Install glab and sign in (glab auth login)"
        (e as? CliException)?.timedOut == true -> "${e.message}; check for a keychain prompt"
        else -> "glab gave no token: ${e.message}"
    }
}

/**
 * glab's token for [host], each read stopped after the milliseconds given (10 s at most). Every read runs in one folder (the
 * home folder), so the claim and the account read the same config. Never logged: runCli logs a failure's stderr only.
 */
class GlabToken(private val host: String) : TokenSource {
    private val dir = Path.of(System.getProperty("user.home"))

    override fun token(timeoutMs: Int): String? =
        runCli(dir, "glab", "config", "get", "token", "--host", host, timeoutMs = minOf(timeoutMs, 10_000)).ifEmpty { null }

    /**
     * After a 401: one glab call, which renews an expired OAuth token (measured: its expiry moved to the call plus 2 h),
     * then the token again; the transport drops it when it's the refused one.
     */
    override fun renewed(refused: String, timeoutMs: Int): String? {
        val start = System.nanoTime()
        runCatching { runCli(dir, "glab", "api", "--hostname", host, "user", timeoutMs = minOf(timeoutMs, 10_000)) }
        val left = timeoutMs - ((System.nanoTime() - start) / 1_000_000).toInt()
        return if (left > 0) token(left) else null
    }
}
