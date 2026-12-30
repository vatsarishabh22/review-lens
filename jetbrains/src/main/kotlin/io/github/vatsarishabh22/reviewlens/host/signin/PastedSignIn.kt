package io.github.vatsarishabh22.reviewlens.host.signin

import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.HostKind
import io.github.vatsarishabh22.reviewlens.core.PersonalTokens
import io.github.vatsarishabh22.reviewlens.core.appOn

/**
 * Signs in to [server] with a [pasted] personal access token (spec/gitlab.md, Setting up a project, A company's server): kept
 * in [accounts] once the server says whose it is, never before, nor once [stopped]. The account's login, null when stopped; throws with the reason. Off EDT.
 */
fun PersonalTokens.signIn(server: String, pasted: String, accounts: Accounts = Accounts.ide, stopped: () -> Boolean = { false }): String? {
    val token = pasted.trim()
    // checked before any call: the JDK's words for a character no header takes would name the token
    if (token.isEmpty() || token.any { it !in '!'..'~' }) throw CliException("That isn't a token: copy it again from $server")
    val login = try { loginOf(server, token) }
        catch (e: CliException) { if (e.refused) throw CliException("$server refused that token. Check that you copied all of it and that it hasn't expired") else throw e }
    if (stopped()) return null
    accounts.save(server, login, Tokens(token, refresh = null))
    return login
}

/**
 * After a 401 on a pasted token, which nothing renews: whether [server] still says whose it is. It may have refused the call
 * alone (GitLab answers a second approve 401), and a token taken away can't be shown to you again.
 */
internal fun PersonalTokens.renewal(server: String, pair: Tokens): Renewal =
    try { loginOf(server, pair.access); Renewal.StillTaken } catch (e: CliException) { if (e.refused) Renewal.Refused else Renewal.NoAnswer }

/** Review Lens's own account on [server], a server of this kind: signed in to by its app, else by a pasted token. */
fun HostKind.ownOn(server: String, remembered: String?): OwnAccount? {
    val app = appOn(server)
    return ownAccount(server, { pair -> if (app != null) DeviceFlow(app).renewal(pair) else tokens?.renewal(server, pair) ?: Renewal.Refused }, remembered = remembered)
}
