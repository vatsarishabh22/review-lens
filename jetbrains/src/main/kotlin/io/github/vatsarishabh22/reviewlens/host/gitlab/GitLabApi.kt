package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.TokenSource
import io.github.vatsarishabh22.reviewlens.host.http.HostDialect
import io.github.vatsarishabh22.reviewlens.host.http.HostHttp
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest

/**
 * GitLab's API as the viewer ([token]) on [host] (gitlab.com or a self-managed server), on the shared transport, which
 * re-sends a call GitLab answers 401 once with [tokens]' replacement. ponytail: the API at the server's root; a server
 * installed under a subfolder (glab's `subfolder`) isn't reached.
 */
class GitLabApi(
    val host: String, token: String,
    private val root: String = "https://$host",
    http: HttpClient? = null,
    tokens: TokenSource? = null,
) {
    private val transport = HostHttp(host, token, GitLabDialect, tokens, http)

    /** [HostHttp.refused]. */
    val refused get() = transport.refused

    /**
     * A GraphQL read's `data`. Any error in a 200 is GitLab saying no to the read (a field or a variable it refused),
     * which did nothing. ponytail: reads only; a write (Finish) must tell a refusal from a call that may have landed.
     */
    fun query(query: String, variables: Map<String, Any?>, timeoutMs: Int): JsonObject {
        val body = Gson().toJson(mapOf("query" to query, "variables" to variables))
        val answer = transport.send(HttpRequest.newBuilder(URI("$root/api/graphql")).POST(HttpRequest.BodyPublishers.ofString(body)), timeoutMs) as? JsonObject ?: throw transport.unread()
        if (answer.get("errors")?.takeIf { it.isJsonArray }?.asJsonArray?.isEmpty == false) throw CliException(gitlabRefusal(answer.toString()) ?: "GitLab refused the read")
        return answer.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: throw transport.unread()
    }

    /** A REST read, [path] under `/api/v4` (`projects/acme%2Fshop/repository/compare?…`). */
    fun get(path: String, timeoutMs: Int): JsonElement = transport.send(HttpRequest.newBuilder(URI("$root/api/v4/$path")).GET(), timeoutMs)
}

/** GitLab's headers and refusal words on the shared transport; an OAuth token and a personal one both go as Bearer (measured). */
internal object GitLabDialect : HostDialect {
    override val name = "GitLab"
    override fun headers(token: String) = listOf("Authorization" to "Bearer $token")
    override fun refusal(body: String) = gitlabRefusal(body)
}
