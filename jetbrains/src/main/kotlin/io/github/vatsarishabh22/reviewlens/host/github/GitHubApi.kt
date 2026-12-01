package io.github.vatsarishabh22.reviewlens.host.github

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.EnvironmentUtil
import com.intellij.util.net.ssl.CertificateManager
import io.github.vatsarishabh22.reviewlens.core.CliException
import java.net.Authenticator
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketAddress
import java.net.ProxySelector
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.UnresolvedAddressException
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLHandshakeException

/**
 * GitHub's API over HTTPS as the viewer ([token]), on github.com or a GitHub Enterprise server ([host]). The JDK client,
 * because it never sends a POST twice: `HttpURLConnection` (under IntelliJ's `HttpRequests`) re-sent one on a dropped
 * keep-alive connection, measured, and a re-sent Finish posts twice. The IDE's proxy and trusted certificates apply.
 */
class GitHubApi(
    val host: String, token: String,
    private val rest: String = apiRoots(host).first,
    private val graphqlUrl: String = apiRoots(host).second,
    private val http: HttpClient = ideClient,
    /**
     * gh's token for [host] now, read in at most the milliseconds given: read again once when GitHub answers 401 (a token
     * revoked, a new sign-in mid-review), within the call's own time.
     */
    private val reread: ((Int) -> String?)? = null,
) {
    @Volatile private var token = token

    /**
     * One GraphQL call's `data`, waiting at most [waitMs] of its [timeoutMs]. An error in a 200 is GitHub saying no when it
     * has a `type` (`NOT_FOUND`), or `locations`/`extensions`, which every error raised before running carries (parse,
     * field, variable, measured), and nothing came back beside it ([ran]); one with none of the three is GitHub's
     * documented "may be the result of a timeout", and either may have landed.
     */
    fun graphql(body: String, timeoutMs: Int, waitMs: Int = timeoutMs): JsonObject {
        val answer = send(HttpRequest.newBuilder(URI(graphqlUrl)).POST(HttpRequest.BodyPublishers.ofString(body)), timeoutMs, waitMs) as? JsonObject ?: throw unread()
        if (answer.has("errors")) {
            val reason = githubRefusal(answer.toString()) ?: "GitHub refused the call"
            val typed = (answer.get("errors") as? JsonArray)?.all { e -> listOf("type", "locations", "extensions").any { (e as? JsonObject)?.has(it) == true } } == true
            throw if (typed && !ran(answer)) CliException(reason) else stopped(reason)
        }
        return answer.get("data")?.takeIf { it.isJsonObject }?.asJsonObject ?: throw unread()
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
            if (left <= 0) throw stopped("GitHub didn't answer in ${timeoutMs / 1000} s")
            val data = graphql(graphqlBody(query, variables + ("endCursor" to cursor)), timeoutMs, left)
            pages += data
            val info = data.at(connection)?.getAsJsonObject("pageInfo")
            cursor = info?.get("endCursor")?.takeUnless { it.isJsonNull }?.asString
        } while (info?.get("hasNextPage")?.asBoolean == true && cursor != null)
        return pages
    }

    /** A REST read, [path] under the API root (`repos/acme/shop/compare/a...b`). */
    fun get(path: String, timeoutMs: Int): JsonElement = send(HttpRequest.newBuilder(URI("$rest/$path")).GET(), timeoutMs)

    /**
     * Sends one call, stopped after [waitMs] however the answer trickles in (spec rule 7: [timeoutMs] is the limit it says).
     * Every failure is one of three: never sent (nothing happened on GitHub), refused (GitHub said no), or `timedOut` (it may
     * have reached GitHub and no whole answer came back, so a write is read back before anything is undone).
     */
    private fun send(request: HttpRequest.Builder, timeoutMs: Int, waitMs: Int = timeoutMs, again: Boolean = false): JsonElement {
        // this call's own token and deadline: another call may swap the token meanwhile, and a re-send waits only what is left
        val sent = token
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        val call = http.sendAsync(request.setHeader("Authorization", "bearer $sent").setHeader("Accept", "application/vnd.github+json")
            .setHeader("X-GitHub-Api-Version", "2022-11-28").setHeader("User-Agent", "Review-Lens").setHeader("Content-Type", "application/json").build(),
            HttpResponse.BodyHandlers.ofString())
        val response = try {
            call.get(waitMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            call.cancel(true)
            logger<GitHubApi>().info("GitHub call stopped after $waitMs ms")
            throw stopped("GitHub didn't answer in ${timeoutMs / 1000} s")
        } catch (e: InterruptedException) {
            call.cancel(true)
            Thread.currentThread().interrupt()
            throw stopped("Stopped before GitHub answered")
        } catch (e: ExecutionException) {
            val cause = e.cause
            logger<GitHubApi>().info("GitHub call failed: $cause")
            // never sent: no connection, or no secure one (an untrusted certificate, often a company proxy's)
            if (cause is ConnectException || cause is HttpConnectTimeoutException || cause is UnknownHostException || cause?.cause is UnresolvedAddressException) throw CliException("Can't reach $host", unsent = true)
            if (cause is SSLHandshakeException) throw CliException("Can't connect securely to $host: the IDE doesn't trust its certificate", unsent = true)
            // a proxy that refused the tunnel never passed the call on (the JDK's words, measured on a 403 to CONNECT)
            if (cause?.message.orEmpty().startsWith("Tunnel failed")) throw CliException("Your proxy refused the connection to $host", unsent = true)
            throw stopped("GitHub's answer was cut off")
        }
        val body = response.body()
        // GitHub failed or its gateway gave up waiting: the call may have done its work, or still finish there
        if (response.statusCode() >= 500) throw stopped("GitHub didn't finish answering (${response.statusCode()})")
        // a 401 did nothing on GitHub, a write too: sent once more with gh's token now, when it isn't the one refused (a
        // call refused alongside may have read it already), the read and the re-send both within this call's time
        fun left() = ((deadline - System.nanoTime()) / 1_000_000).toInt()
        val reading = left()
        if (response.statusCode() == 401 && !again && reading > 0) (reread?.invoke(reading) ?: token).takeIf { it != sent }?.let { now ->
            token = now
            left().let { resend -> if (resend > 0) return send(request, timeoutMs, resend, again = true) } // else never sent again: nothing happened
        }
        if (response.statusCode() == 407) throw CliException("Your proxy asks for a password: set it in the IDE's proxy settings", unsent = true) // the proxy's, before any call (measured)
        if (response.statusCode() !in 200..299) throw CliException(githubRefusal(body) ?: "GitHub answered ${response.statusCode()}", stdout = body)
        return runCatching { JsonParser.parseString(body) }.getOrNull()?.takeUnless { it.isJsonNull } ?: throw unread()
    }

    private fun stopped(reason: String) = CliException(reason, stderr = reason, timedOut = true)

    /** A 200 whose answer can't be read: the call reached GitHub, so what it did there is unknown. */
    private fun unread() = stopped("GitHub's answer couldn't be read")

    private companion object {
        // the IDE installs its proxy settings as the JDK defaults (measured in the sandbox), and the shell's proxy stands in
        // when they name none; its authenticator answers a proxy's 407 only, as GitHub's 401 carries no challenge (measured)
        val ideClient: HttpClient by lazy {
            HttpClient.newBuilder().proxy(ShellProxySelector(ProxySelector.getDefault(), EnvironmentUtil::getValue)).apply { Authenticator.getDefault()?.let(::authenticator) }
                .sslContext(CertificateManager.getInstance().sslContext).connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build()
        }
    }
}

/**
 * The IDE's proxy ([ide]), else the shell's `HTTPS_PROXY` (or `https_proxy`) as gh used it: the IDE answers DIRECT on its
 * default setting even with the variable set (measured in the sandbox), and git, run with the shell's environment, goes
 * through it. [env] reads the shell's environment. A closed set, anything else is the IDE's answer: an `http://` (or
 * bare `host:port`) proxy, for an `https` call to a host that isn't loopback, `NO_PROXY` entries matched as a host or a
 * domain (`.d` below d only, a port ignored), names in any case, the first variable set and not empty. ponytail: the
 * JDK client speaks to HTTP proxies only (a `socks5://` or `https://` one is logged and skipped); a proxy password in the
 * URL is not sent, the IDE's own settings carry one; an IDE proxy whose "No proxy for" list names the host answers DIRECT
 * there too, so the shell's proxy is used for it.
 */
internal class ShellProxySelector(private val ide: ProxySelector, private val env: (String) -> String?) : ProxySelector() {
    private val skipped = java.util.concurrent.atomic.AtomicBoolean()

    override fun select(uri: URI): List<Proxy> {
        val chosen = ide.select(uri)
        if (chosen.any { it.type() != Proxy.Type.DIRECT }) return chosen
        fun first(vararg names: String) = names.firstNotNullOfOrNull { env(it)?.trim()?.ifEmpty { null } }
        val host = uri.host?.lowercase()?.takeIf { uri.scheme.equals("https", ignoreCase = true) && it != "localhost" && !it.startsWith("127.") && it != "[::1]" } ?: return chosen
        val raw = first("HTTPS_PROXY", "https_proxy") ?: return chosen
        val noProxy = first("NO_PROXY", "no_proxy").orEmpty().lowercase().split(',').map { it.trim().substringBefore(':') }.filter(String::isNotEmpty)
        if (noProxy.any { it == "*" || it.removePrefix("*").let { d -> if (d.startsWith('.')) host.endsWith(d) else host == d || host.endsWith(".$d") } }) return chosen
        val proxy = runCatching { URI(if ("://" in raw) raw else "http://$raw") }.getOrNull()?.takeIf { it.host != null && it.scheme.equals("http", ignoreCase = true) }
            ?: return chosen.also { if (skipped.compareAndSet(false, true)) logger<GitHubApi>().info("HTTPS_PROXY isn't an http:// proxy, not used: ${raw.substringAfterLast('@')}") }
        return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxy.host, if (proxy.port > 0) proxy.port else 80)))
    }

    override fun connectFailed(uri: URI, address: SocketAddress, e: java.io.IOException) = ide.connectFailed(uri, address, e)
}

/**
 * The REST and GraphQL roots for [host]: github.com and Cloud with data residency (`<tenant>.ghe.com`) at `api.<host>`, a
 * GitHub Enterprise server under `/api`, as GitHub documents them; ponytail: unmeasured beyond github.com, no server to try.
 */
fun apiRoots(host: String): Pair<String, String> =
    if (host == "github.com" || host.endsWith(".ghe.com")) "https://api.$host" to "https://api.$host/graphql" else "https://$host/api/v3" to "https://$host/api/graphql"

/** The object at a dotted [path] (`repository.pullRequest`), or null where GitHub answered null or nothing. */
fun JsonObject.at(path: String): JsonObject? = path.split('.').fold(this as JsonObject?) { o, key -> o?.get(key)?.takeIf { it.isJsonObject }?.asJsonObject }
