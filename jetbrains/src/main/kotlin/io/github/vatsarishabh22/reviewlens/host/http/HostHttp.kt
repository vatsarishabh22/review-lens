package io.github.vatsarishabh22.reviewlens.host.http

import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.EnvironmentUtil
import com.intellij.util.net.ssl.CertificateManager
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.OtherAccount
import io.github.vatsarishabh22.reviewlens.core.TokenSource
import io.github.vatsarishabh22.reviewlens.core.UncheckedAccount
import io.github.vatsarishabh22.reviewlens.core.waited
import java.net.Authenticator
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.UnresolvedAddressException
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLHandshakeException

/** What differs between hosts on the wire: how a call is signed and labelled, and the host's own words for a refusal. */
interface HostDialect {
    /** The host's name in failure words: "GitHub didn't answer in 30 s". */
    val name: String

    /** The headers that sign and label a call made with [token]. */
    fun headers(token: String): List<Pair<String, String>>

    /** The host's own words in a refusal's [body], or null when it gave none. */
    fun refusal(body: String): String?
}

/**
 * A host's API over HTTPS as one account ([token]) on [host]. The JDK client, because it never sends a POST twice:
 * `HttpURLConnection` (under IntelliJ's `HttpRequests`) re-sent one on a dropped keep-alive connection, measured, and a
 * re-sent Finish posts twice. The IDE's proxy and trusted certificates apply. A call the host answers 401 is sent once
 * more with [tokens]' replacement (a token revoked, expired or renewed mid-review), within the call's own time.
 */
class HostHttp(
    private val host: String, token: String,
    private val dialect: HostDialect,
    private val tokens: TokenSource? = null,
    /** A test's client; null is the IDE's ([ideClient]), taken at the first call, as it needs the IDE running. */
    client: HttpClient? = null,
) {
    private val http by lazy { client ?: ideClient }
    @Volatile private var token = token
    private val renewing = Any()
    /** The last answered call was a 401 nothing replaced, or whose tool was stuck: the pick holding this transport is made again (spec step 7); any other answer clears it, except a 401 on the same token that had no time to ask. */
    @Volatile var refused = false; private set

    /**
     * Sends one call, stopped after [waitMs] however the answer trickles in (spec rule 7: [timeoutMs] is the limit it says).
     * Every failure is one of three: never sent (nothing happened on the host), refused (the host said no), or `timedOut` (it
     * may have reached the host and no whole answer came back, so a write is read back before anything is undone). A good answer's [headers] are handed over too.
     */
    fun send(request: HttpRequest.Builder, timeoutMs: Int, waitMs: Int = timeoutMs, headers: (HttpHeaders) -> Unit = {}): JsonElement = attempt(request, timeoutMs, waitMs, again = false, headers)

    private fun attempt(request: HttpRequest.Builder, timeoutMs: Int, waitMs: Int, again: Boolean, headers: (HttpHeaders) -> Unit): JsonElement {
        // this call's own token and deadline: another call may swap the token meanwhile, and a re-send waits only what is left
        val sent = token
        val deadline = System.nanoTime() + waitMs * 1_000_000L
        dialect.headers(sent).forEach { (k, v) -> request.setHeader(k, v) }
        val call = http.sendAsync(request.setHeader("User-Agent", "Review-Lens").setHeader("Content-Type", "application/json").build(), HttpResponse.BodyHandlers.ofString())
        val response = try {
            call.get(waitMs.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            call.cancel(true)
            logger<HostHttp>().info("${dialect.name} call stopped after $waitMs ms")
            throw stopped("${dialect.name} didn't answer in ${waited(timeoutMs)}")
        } catch (e: InterruptedException) {
            call.cancel(true)
            Thread.currentThread().interrupt()
            throw stopped("Stopped before ${dialect.name} answered")
        } catch (e: ExecutionException) {
            val cause = e.cause
            logger<HostHttp>().info("${dialect.name} call failed: $cause")
            throw neverSent(cause, host) ?: stopped("${dialect.name}'s answer was cut off")
        }
        val body = response.body()
        // the host failed or its gateway gave up waiting: the call may have done its work, or still finish there
        if (response.statusCode() >= 500) throw stopped("${dialect.name} didn't finish answering (${response.statusCode()})")
        // a 401 did nothing on the host, a write too: sent once more with the token a call refused alongside already put
        // here, else the source's replacement, asked one call at a time (a refresh token is spent once), the read and the
        // re-send both within this call's time; a source that throws or hands back the refused token has no replacement,
        // so the call stays a refusal, never a may-have-landed; one that couldn't tell whose its token is says so, the call no refusal, a stuck tool's pick made again
        fun left() = ((deadline - System.nanoTime()) / 1_000_000).toInt()
        val reading = left()
        var other: String? = null
        if (response.statusCode() == 401 && !again && reading > 0) synchronized(renewing) {
            token.takeIf { it != sent } ?: renewal(sent, reading) { other = it }?.takeIf { it != sent }?.also { token = it }
        }?.let {
            left().let { resend -> if (resend > 0) return attempt(request, timeoutMs, resend, again = true, headers) } // else never sent again: nothing happened
        }
        if (response.statusCode() == 407) throw CliException("Your proxy asks for a password: set it in the IDE's proxy settings", unsent = true) // the proxy's, before any call (measured)
        // a 401 still here got no other token: marked, so the list can offer a sign-in where one exists; the words stay the host's.
        // One whose token was replaced with no time left to send again is no refusal: the next call goes with the new token; nor
        // is one with no time left to ask for a replacement, as one might have answered
        val refusal = response.statusCode() == 401 && token == sent && (again || reading > 0)
        refused = refusal || refused && response.statusCode() == 401 && token == sent
        if (response.statusCode() !in 200..299) throw CliException(other ?: dialect.refusal(body) ?: "${dialect.name} answered ${response.statusCode()}", stdout = body, refused = refusal, status = response.statusCode())
        headers(response.headers())
        if (response.statusCode() == 204) return JsonNull.INSTANCE // a whole answer with nothing to read: GitLab's to a delete
        return runCatching { JsonParser.parseString(body) }.getOrNull()?.takeUnless { it.isJsonNull } ?: throw unread()
    }

    /**
     * [tokens]' replacement for [refused]; any throw is none, but an [UncheckedAccount] is the call's failure: said, no card,
     * unless no time was left to ask, which is no replacement: the call stays the refusal it was. One that asks again (a stuck
     * tool) marks this transport refused all the same, so the next call picks again, and the call as never sent: it waits. An [OtherAccount] leaves it
     * a refusal too, [said] in its words (spec/gitlab.md, Signing in, step 7).
     */
    private fun renewal(refused: String, ms: Int, said: (String?) -> Unit): String? = try { tokens?.renewed(refused, ms) }
        catch (e: OtherAccount) { said(e.message); null }
        catch (e: UncheckedAccount) { if (e.timedOut) null else { if (e.askAgain) this.refused = true; throw CliException(e.message.orEmpty(), unsent = e.askAgain) } } catch (e: Exception) { null }

    /**
     * Every page of a GraphQL read, all within one [timeoutMs] (spec rule 7: one read): [page] asks for the one after a
     * cursor in the time left, [info] is the `pageInfo{hasNextPage endCursor}` in what it answered.
     */
    fun pages(timeoutMs: Int, info: (JsonObject) -> JsonObject?, page: (after: String?, leftMs: Int) -> JsonObject): List<JsonObject> {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        val pages = mutableListOf<JsonObject>()
        var cursor: String? = null
        do {
            val left = ((deadline - System.nanoTime()) / 1_000_000).toInt()
            if (left <= 0) throw stopped("${dialect.name} didn't answer in ${waited(timeoutMs)}")
            pages += page(cursor, left)
            val next = info(pages.last())
            cursor = next?.get("endCursor")?.takeUnless { it.isJsonNull }?.asString
        } while (next?.get("hasNextPage")?.asBoolean == true && cursor != null)
        return pages
    }

    /** A failure after the call may have reached the host. */
    fun stopped(reason: String) = CliException(reason, stderr = reason, timedOut = true)

    /** A 200 whose answer can't be read: the call reached the host, so what it did there is unknown. */
    fun unread() = stopped("${dialect.name}'s answer couldn't be read")

    companion object {
        /** The failure of a call that never reached [host]: no connection, or no secure one (an untrusted certificate, often a company proxy's); null when it may have. */
        internal fun neverSent(cause: Throwable?, host: String): CliException? = when {
            cause is ConnectException || cause is HttpConnectTimeoutException || cause is UnknownHostException || cause?.cause is UnresolvedAddressException -> "Can't reach $host"
            cause is SSLHandshakeException -> "Can't connect securely to $host: the IDE doesn't trust its certificate"
            // a proxy that refused the tunnel never passed the call on (the JDK's words, measured on a 403 to CONNECT)
            cause?.message.orEmpty().startsWith("Tunnel failed") -> "Your proxy refused the connection to $host"
            else -> null
        }?.let { CliException(it, unsent = true) }

        // the IDE installs its proxy settings as the JDK defaults (measured in the sandbox), and the shell's proxy stands in
        // when they name none; its authenticator answers a proxy's 407 only, as GitHub's 401 carries no challenge (measured)
        /** The client every host's calls go through. */
        val ideClient: HttpClient by lazy { builder().apply { Authenticator.getDefault()?.let(::authenticator) }.build() }

        /** The IDE's proxy and trusted certificates, signing in to nothing. */
        internal fun builder(): HttpClient.Builder = HttpClient.newBuilder().proxy(ShellProxySelector(ProxySelector.getDefault(), EnvironmentUtil::getValue))
            .sslContext(CertificateManager.getInstance().sslContext).connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL)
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
            ?: return chosen.also { if (skipped.compareAndSet(false, true)) logger<HostHttp>().info("HTTPS_PROXY isn't an http:// proxy, not used: ${raw.substringAfterLast('@')}") }
        return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxy.host, if (proxy.port > 0) proxy.port else 80)))
    }

    override fun connectFailed(uri: URI, address: SocketAddress, e: java.io.IOException) = ide.connectFailed(uri, address, e)
}
