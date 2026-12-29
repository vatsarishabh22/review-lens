package io.github.vatsarishabh22.reviewlens.host.gitlab

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.TokenSource
import io.github.vatsarishabh22.reviewlens.host.http.HostDialect
import io.github.vatsarishabh22.reviewlens.host.http.HostHttp
import java.net.URI
import java.net.URLEncoder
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
     * A GraphQL read's `data`, stopped after [waitMs] ([HostHttp.send]). Any error in a 200 is GitLab saying no to the read (a
     * field, a variable or an id it refused), which did nothing.
     */
    fun query(query: String, variables: Map<String, Any?>, timeoutMs: Int, waitMs: Int = timeoutMs): JsonObject {
        val answer = answer(query, variables, timeoutMs, waitMs)
        if (answer.errors()?.isEmpty == false) throw CliException(refusal(answer))
        return answer.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: throw transport.unread()
    }

    /** Every page of a GraphQL [query] that takes `$endCursor`, its `pageInfo` found by [info]. */
    fun pages(query: String, variables: Map<String, Any?>, timeoutMs: Int, info: (JsonObject) -> JsonObject?): List<JsonObject> =
        transport.pages(timeoutMs, info) { after, left -> query(query, variables + ("endCursor" to after), timeoutMs, left) }

    /** GraphQL reads that are one read together (spec/README.md, rule 7): all of them within one [timeoutMs]. */
    fun oneRead(timeoutMs: Int): (query: String, variables: Map<String, Any?>) -> JsonObject {
        val until = System.nanoTime() + timeoutMs * 1_000_000L
        return { read, variables -> query(read, variables, timeoutMs, ((until - System.nanoTime()) / 1_000_000).toInt()) }
    }

    /**
     * Runs the one GraphQL mutation [field] of [mutation]. A refusal, nothing changed: an error naming its `path` or
     * `locations` with [field] null, or [field]'s own `errors` list, both in a 200 (measured). Any other error may have
     * landed (spec/README.md, rule 7): the answer beside it, or a path that goes on below [field], says the mutation ran
     * (the path of one refused before it ran starts with `mutation`, measured).
     */
    fun mutate(field: String, mutation: String, variables: Map<String, Any?>, timeoutMs: Int) {
        val answer = answer(mutation, variables, timeoutMs, timeoutMs)
        val done = answer.get("data")?.takeIf { it.isJsonObject }?.asJsonObject?.get(field)?.takeUnless { it.isJsonNull }
        val errors = answer.errors()
        if (errors?.isEmpty == false) {
            val before = errors.all { e ->
                val path = (e as? JsonObject)?.get("path") as? JsonArray
                if (path == null) (e as? JsonObject)?.has("locations") == true else path.size() == 1 || path.firstOrNull()?.asString == "mutation"
            }
            throw if (done == null && before) CliException(refusal(answer)) else transport.stopped(refusal(answer))
        }
        val said = (done as? JsonObject)?.errors() ?: throw transport.unread()
        if (!said.isEmpty) throw CliException(refusal(done))
    }

    private fun answer(query: String, variables: Map<String, Any?>, timeoutMs: Int, waitMs: Int): JsonObject {
        val body = Gson().toJson(mapOf("query" to query, "variables" to variables))
        return transport.send(HttpRequest.newBuilder(URI("$root/api/graphql")).POST(HttpRequest.BodyPublishers.ofString(body)), timeoutMs, waitMs) as? JsonObject ?: throw transport.unread()
    }
    private fun JsonObject.errors() = get("errors")?.takeIf { it.isJsonArray }?.asJsonArray
    /** GitLab's words for the `errors` of [answer] alone: the comments read beside them may say anything ("retry after 30 s"). */
    private fun refusal(answer: JsonObject) = gitlabRefusal(Gson().toJson(mapOf("errors" to answer.errors()))) ?: "GitLab refused the call"

    /** A REST read, [path] under `/api/v4` (`projects/acme%2Fshop/repository/compare?…`). */
    fun get(path: String, timeoutMs: Int): JsonElement = transport.send(rest(path).GET(), timeoutMs)

    /** A REST write of [body] to [path]. */
    fun post(path: String, body: Map<String, Any?>, timeoutMs: Int): JsonElement = transport.send(rest(path).POST(HttpRequest.BodyPublishers.ofString(Gson().toJson(body))), timeoutMs)

    fun delete(path: String, timeoutMs: Int) { transport.send(rest(path).DELETE(), timeoutMs) }

    private fun rest(path: String) = HttpRequest.newBuilder(URI("$root/api/v4/$path"))

    /** GitLab's answer about [project] (`acme/team/shop`). */
    fun project(project: String, timeoutMs: Int): JsonObject = get("projects/${URLEncoder.encode(project, Charsets.UTF_8)}", timeoutMs).asJsonObject

    /** Whether [project] has no commit. */
    fun isEmpty(project: String, timeoutMs: Int): Boolean = project(project, timeoutMs).get("empty_repo")?.asBoolean == true
}

/** GitLab's headers and refusal words on the shared transport; an OAuth token and a personal one both go as Bearer (measured). */
internal object GitLabDialect : HostDialect {
    override val name = "GitLab"
    override fun headers(token: String) = listOf("Authorization" to "Bearer $token")
    override fun refusal(body: String) = gitlabRefusal(body)
}
