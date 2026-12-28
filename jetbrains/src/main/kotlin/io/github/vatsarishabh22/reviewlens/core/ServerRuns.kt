package io.github.vatsarishabh22.reviewlens.core

/** A kind of host as the setup page offers it for a company's own server: its [HostKind.name], and that product's name in [words] ("GitHub Enterprise"). */
data class KindName(val name: String, val words: String)

/**
 * What a company's own [server] runs (spec/gitlab.md, Picking the host, step 4), for the setup page to ask or change, one of
 * [choices]: the [kind] once known, and how it takes a [token]; [other] when it is none of them, as you said or as the public [website] it is known to be; else [why] it couldn't be asked, when it couldn't.
 */
data class ServerRuns(val server: String, val choices: List<KindName>, val kind: String? = null, val token: PastedToken? = null, val other: Boolean = false, val website: String? = null, val why: String? = null) {
    /** Whether you are still to say what it runs. */
    val asks get() = kind == null && !other
}

/** What a server answered a call made signed out: its [status], its headers by name, and its [body]. */
class ServerAnswer(val status: Int, val header: (String) -> String?, val body: String)

/** How a kind's servers are told signed out: what one answers at [path], or anywhere, that is only that kind's ([shows]). */
class ServerSign(val path: String, val shows: (ServerAnswer) -> Boolean)

/** A personal access token to paste for [server]: how one starts ([example]), the scope it needs, the page that makes one, that scope filled in, and the page that lists yours. */
data class PastedToken(val server: String, val example: String, val scope: String, val newPage: String, val listPage: String)

/** How a kind's servers take a personal access token (spec/gitlab.md, Setting up a project, A company's server). */
interface PersonalTokens {
    fun on(server: String): PastedToken

    /** Whose [token] [server] says it is; throws with the reason when it refuses it, can't be reached, or the token can't post a review. Off EDT. */
    fun loginOf(server: String, token: String): String
}
