package io.github.vatsarishabh22.reviewlens.host

import com.intellij.util.execution.ParametersListUtil

/**
 * How ssh is asked who git connects to [url] as (spec/gitlab.md, Picking the host, step 2): its own user, host or alias and
 * port, and git's own [command] (`GIT_SSH_COMMAND`, `core.sshCommand`), so with the key git uses; null for a URL not over
 * SSH, or a command that isn't plain ssh with options (a wrapper, a shell's words): a guess could name another account.
 * `~` there is [home]. Nothing is typed for it and it waits on no prompt.
 */
fun sshGreeting(url: String, home: String, command: String? = null): List<String>? {
    val (to, port) = Regex("^ssh://([^/:]+)(?::(\\d+))?/").find(url)?.let { it.groupValues[1] to it.groupValues[2] }
        ?: Regex("^([^/:]+):(?![/\\\\])").find(url)?.let { it.groupValues[1] to "" } ?: return null
    val ssh = command?.takeIf { it.isNotBlank() }?.let { c -> ParametersListUtil.parse(c, false, true).map { if (it.startsWith("~/")) home + it.drop(1) else it } } ?: listOf("ssh")
    if (ssh.first().substringAfterLast('/').substringAfterLast('\\') !in setOf("ssh", "ssh.exe") || ssh.any { arg -> arg.any { it in "$`;|&<>()" } }) return null
    return ssh + listOf("-T", "-n", "-o", "BatchMode=yes", "-o", "ConnectTimeout=5") + (if (port.isEmpty()) emptyList() else listOf("-p", port)) + listOf("--", to)
}

/** The ssh git runs, in git's own order (measured): `GIT_SSH_COMMAND`, `core.sshCommand` ([configured]), then the program `GIT_SSH` names, quoted as its folder may have spaces; null for plain ssh. */
fun gitSsh(env: (String) -> String?, configured: () -> String?): String? = env("GIT_SSH_COMMAND") ?: configured() ?: env("GIT_SSH")?.takeIf { it.isNotBlank() }?.let { "\"$it\"" }

/** The account GitHub's greeting names (`Hi octo! You've successfully…`); null for a deploy key's, which names a repository, or any other answer. */
fun greeted(said: String): String? = Regex("^Hi ([^/!\\s]+)!", RegexOption.MULTILINE).find(said)?.groupValues?.get(1)?.takeIf(::isLogin)

/** The account written as the user of an HTTPS [url]; null with none, a token there, a word that stands for one, or a password beside it: a token's user may be any word. */
fun urlUser(url: String): String? = Regex("^https?://([^@/:]+)@").find(url)?.groupValues?.get(1)?.takeIf { isLogin(it) && it !in setOf("git", "oauth2", "x-access-token") }

/** A login's shape on GitHub: at most 39 characters, and none of its tokens' (`ghp_…`, `github_pat_…`, 40 hex digits). */
private fun isLogin(name: String) = name.length <= 39 && Regex("[A-Za-z0-9][A-Za-z0-9_-]*").matches(name) && !Regex("^(gh[a-z]_|github_pat_|glpat-|gloas-).*").matches(name)
