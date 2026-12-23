package io.github.vatsarishabh22.reviewlens.host.github

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.TokenSource
import io.github.vatsarishabh22.reviewlens.core.waited
import io.github.vatsarishabh22.reviewlens.host.http.HostDialect
import io.github.vatsarishabh22.reviewlens.host.http.HostHttp
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest

/**
 * GitHub's API as the viewer ([token]), on github.com or a GitHub Enterprise server ([host]): its GraphQL rules on the
 * shared transport ([HostHttp]), which re-sends a call GitHub answers 401 once with [tokens]' replacement.
 */
class GitHubApi(
    val host: String, token: String,
    private val rest: String = apiRoots(host).first,
    private val graphqlUrl: String = apiRoots(host).second,
    http: HttpClient? = null,
    tokens: TokenSource? = null,
) {
    private val transport = HostHttp(host, token, GitHubDialect, tokens, http)

    /** [HostHttp.refused]. */
    val refused get() = transport.refused

    /**
     * One GraphQL call's `data`, waiting at most [waitMs] of its [timeoutMs]. An error in a 200 is GitHub saying no when it
     * has a `type` (`NOT_FOUND`), or `locations`/`extensions`, which every error raised before running carries (parse,
     * field, variable, measured), and nothing came back beside it ([ran]); one with none of the three is GitHub's
     * documented "may be the result of a timeout", and either may have landed.
     */
    fun graphql(body: String, timeoutMs: Int, waitMs: Int = timeoutMs): JsonObject {
        val answer = transport.send(HttpRequest.newBuilder(URI(graphqlUrl)).POST(HttpRequest.BodyPublishers.ofString(body)), timeoutMs, waitMs) as? JsonObject ?: throw transport.unread()
        if (answer.has("errors")) {
            val reason = githubRefusal(answer.toString()) ?: "GitHub refused the call"
            val typed = (answer.get("errors") as? JsonArray)?.all { e -> listOf("type", "locations", "extensions").any { (e as? JsonObject)?.has(it) == true } } == true
            throw if (typed && !ran(answer)) CliException(reason) else transport.stopped(reason)
        }
        return answer.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: throw transport.unread()
    }

    /**
     * Whether anything came back beside the call's errors: a value (an id) anywhere in `data`, so one of several aliased
     * writes went through (two Viewed ticks, one refused, measured: `m0:{pullRequest:{id}}, m1:null`). A refused write
     * answers null, or an object of nulls, and a refused read the same (measured: a missing PR answers
     * `repository:{pullRequest:null}`), so neither ran; every write therefore asks for an id.
     */
    private fun ran(answer: JsonObject): Boolean {
        fun valued(e: JsonElement?): Boolean = when {
            e == null || e.isJsonNull -> false
            e.isJsonObject -> e.asJsonObject.entrySet().any { valued(it.value) }
            e.isJsonArray -> e.asJsonArray.any(::valued)
            else -> true
        }
        // the viewer's login answers whatever happened to the operation, so it never says the operation ran
        return answer.get("data")?.takeIf { it.isJsonObject }?.asJsonObject?.entrySet()?.any { (k, v) -> k != "viewer" && valued(v) } ?: false
    }

    /**
     * Every page of a GraphQL [query] whose [connection] (a path in `data`, like `repository.pullRequest.files`) has
     * `pageInfo{hasNextPage endCursor}` and takes `$endCursor`, all within one [timeoutMs] (spec rule 7: one read).
     */
    fun pages(query: String, variables: Map<String, Any?>, connection: String, timeoutMs: Int): List<JsonObject> {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val pages = mutableListOf<JsonObject>()
        var cursor: String? = null
        do {
            val left = ((deadline - System.nanoTime()) / 1_000_000).toInt()
            if (left <= 0) throw transport.stopped("GitHub didn't answer in ${waited(timeoutMs)}")
            val data = graphql(graphqlBody(query, variables + ("endCursor" to cursor)), timeoutMs, left)
            pages += data
            val info = data.at(connection)?.getAsJsonObject("pageInfo")
            cursor = info?.get("endCursor")?.takeUnless { it.isJsonNull }?.asString
        } while (info?.get("hasNextPage")?.asBoolean == true && cursor != null)
        return pages
    }

    /** A REST read, [path] under the API root (`repos/acme/shop/compare/a...b`). */
    fun get(path: String, timeoutMs: Int): JsonElement = transport.send(HttpRequest.newBuilder(URI("$rest/$path")).GET(), timeoutMs)
}

/** GitHub's headers and refusal words on the shared transport. */
internal object GitHubDialect : HostDialect {
    override val name = "GitHub"
    override fun headers(token: String) = listOf("Authorization" to "bearer $token", "Accept" to "application/vnd.github+json", "X-GitHub-Api-Version" to "2022-11-28")
    override fun refusal(body: String) = githubRefusal(body)
}

/**
 * The REST and GraphQL roots for [host]: github.com and Cloud with data residency (`<tenant>.ghe.com`) at `api.<host>`, a
 * GitHub Enterprise server under `/api`, as GitHub documents them; ponytail: unmeasured beyond github.com, no server to try.
 */
fun apiRoots(host: String): Pair<String, String> =
    if (host == "github.com" || host.endsWith(".ghe.com")) "https://api.$host" to "https://api.$host/graphql" else "https://$host/api/v3" to "https://$host/api/graphql"

/** The object at a dotted [path] (`repository.pullRequest`), or null where GitHub answered null or nothing. */
fun JsonObject.at(path: String): JsonObject? = path.split('.').fold(this as JsonObject?) { o, key -> o?.get(key)?.takeIf { it.isJsonObject }?.asJsonObject }
