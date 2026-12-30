package io.github.vatsarishabh22.reviewlens.host.http

import com.intellij.openapi.diagnostic.logger
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.ServerAnswer
import io.github.vatsarishabh22.reviewlens.core.waited
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** A server asked what it is, naming no account (spec/gitlab.md, Picking the host, step 4). */
object SignedOutCall {
    /**
     * The IDE's own client without its authenticator: with one, the JDK throws a 401 away that carries no challenge and
     * answers a call made signed out, as every GitLab's does (measured on five). ponytail: a proxy that asks for a
     * password then answers for the server, so what it runs is asked of you.
     */
    internal val client: HttpClient by lazy { HostHttp.builder().build() }

    /**
     * What [host] answers at [path] within [timeoutMs]; null when another host answered (a redirect to a company's sign-in
     * page). Throws when it gave no answer. Off EDT.
     */
    fun ask(host: String, path: String, timeoutMs: Int, root: String = "https://$host", client: HttpClient = this.client): ServerAnswer? {
        // a name only SSH takes (`git_lab.acme.com`): the JDK throws on it
        val request = try { HttpRequest.newBuilder(URI("$root$path")).header("User-Agent", "Review-Lens").GET().build() }
            catch (e: Exception) { logger<SignedOutCall>().info("$host not asked: $e"); throw CliException("$host isn't a web address", unsent = true) }
        val call = client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        val answer = try { call.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS) }
            catch (e: TimeoutException) { call.cancel(true); throw CliException("$host didn't answer in ${waited(timeoutMs)}", timedOut = true) }
            catch (e: ExecutionException) { logger<SignedOutCall>().info("$host not asked: ${e.cause}"); throw HostHttp.neverSent(e.cause, host) ?: CliException("$host's answer was cut off") }
        return if (answer.uri().authority != URI(root).authority) null else ServerAnswer(answer.statusCode(), { answer.headers().firstValue(it).orElse(null) }, answer.body())
    }
}
