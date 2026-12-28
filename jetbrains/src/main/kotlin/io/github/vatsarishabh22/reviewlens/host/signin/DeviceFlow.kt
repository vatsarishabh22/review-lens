package io.github.vatsarishabh22.reviewlens.host.signin

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.http.HostHttp
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** A host's OAuth app for the device sign-in (spec/gitlab.md, Signing in): a public client, no secret ships. */
enum class SignInApp(
    val server: String, val hostName: String, val site: String, val api: String,
    val codePath: String, val tokenPath: String, val clientId: String, val scope: String, val loginField: String,
    /** Where you revoke what you approved: only the host can end it everywhere. */
    val accessPage: String,
    /** Whether the page that takes the code lets you choose the account (both seen). */
    val picksAccount: Boolean,
) {
    GITHUB("github.com", "GitHub", "https://github.com", "https://api.github.com", "/login/device/code", "/login/oauth/access_token",
        "Ov23liJhGEuX2IddUX2Y", "repo read:org", "login", "https://github.com/settings/applications", picksAccount = true),
    GITLAB("gitlab.com", "GitLab", "https://gitlab.com", "https://gitlab.com/api/v4", "/oauth/authorize_device", "/oauth/token",
        "b6b70d7c0d4360015f8e14d73c2c3acb3f7507411a36f4848f55ecf697042922", "api", "username", "https://gitlab.com/-/user_settings/applications", picksAccount = false);

    companion object {
        fun of(server: String) = entries.firstOrNull { it.server == server }
    }
}

/** How a renewal ended: a new pair, a refusal (the refresh token is spent or revoked), or no answer (the pair is kept). */
sealed interface Renewal {
    data class Renewed(val tokens: Tokens) : Renewal
    data object Refused : Renewal
    data object NoAnswer : Renewal
}

/**
 * The device sign-in and the renewal for [app], at [site] and [api] (a local server in tests). GitHub answers every
 * step with a 200, a refusal too, and GitLab with a 400, so the `error` word decides, never the status (measured).
 */
class DeviceFlow(
    private val app: SignInApp,
    private val accounts: Accounts = Accounts.ide,
    /** The IDE's client unless given, built on the first call (it needs the IDE running). */
    http: HttpClient? = null,
    private val site: String = app.site,
    private val api: String = app.api,
    private val sleep: (Long) -> Unit = Thread::sleep,
) : SignIn {
    private val http by lazy { http ?: HostHttp.ideClient }
    override val hostName = app.hostName
    override val scope = app.scope
    override val picksAccount = app.picksAccount

    override fun code(): DeviceCode {
        val answer = post(app.codePath, "client_id" to app.clientId, "scope" to app.scope)
        fun text(name: String) = answer.get(name)?.takeIf { it.isJsonPrimitive }?.asString
        fun required(name: String) = text(name) ?: throw CliException(refusal(answer, "${app.hostName} gave no sign-in code"))
        // the interval may be left out: 5 s then (RFC 8628, 3.2); the rest the host always names (both measured)
        return DeviceCode(required("user_code"), required("verification_uri"), required("device_code"),
            maxOf(1, text("interval")?.toIntOrNull() ?: 5), required("expires_in").toIntOrNull() ?: throw CliException("${app.hostName} gave no sign-in code"))
    }

    override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd {
        var interval = code.intervalS
        val deadline = System.nanoTime() + code.expiresInS * 1_000_000_000L
        while (true) {
            // asked at the host's interval, a Cancel noticed within a quarter second
            repeat(interval * 4) { if (stopped()) return SignInEnd.Stopped; sleep(250) }
            if (stopped()) return SignInEnd.Stopped
            if (System.nanoTime() > deadline) return SignInEnd.Expired
            // no answer (offline a moment) is asked again at the next interval, until the code runs out
            val answer = runCatching { post(app.tokenPath, "client_id" to app.clientId, "device_code" to code.deviceCode, "grant_type" to DEVICE_GRANT) }.getOrNull() ?: continue
            when (val error = word(answer, "error")) {
                null -> {
                    val tokens = tokensOf(answer) ?: throw CliException("${app.hostName} gave no token")
                    // asked twice: the code is spent, so a lost answer here would mean approving a new one
                    val login = runCatching { login(tokens.access) }.getOrElse { login(tokens.access) }
                    // Cancel pressed while this last answer was on its way: nothing kept
                    if (stopped()) return SignInEnd.Stopped
                    accounts.save(app.server, login, tokens)
                    return SignInEnd.SignedIn(login)
                }
                "authorization_pending" -> {}
                // GitHub names the new interval (10, then 15 s), GitLab names none (measured)
                "slow_down" -> interval = maxOf(1, word(answer, "interval")?.toIntOrNull() ?: (interval + 5))
                // GitLab answers a code that ran out with invalid_grant, not the standard's expired_token (measured)
                "expired_token", "invalid_grant" -> return SignInEnd.Expired
                "access_denied" -> return SignInEnd.Denied
                else -> throw CliException(refusal(answer, "${app.hostName} refused the sign-in ($error)"))
            }
        }
    }

    /** One renewal with [refresh] and the client id alone (no secret: 200 on both hosts, measured). */
    fun refresh(refresh: String): Renewal {
        val answer = try {
            post(app.tokenPath, "client_id" to app.clientId, "grant_type" to "refresh_token", "refresh_token" to refresh)
        } catch (e: Exception) {
            return Renewal.NoAnswer
        }
        return when (word(answer, "error")) {
            null -> tokensOf(answer)?.let(Renewal::Renewed) ?: Renewal.NoAnswer
            // a spent refresh token, or the app revoked (GitHub's words in a 200, GitLab's in a 400; both measured);
            // bad_refresh_token is GitHub's documented word for an expired one (docs, not measured)
            "incorrect_client_credentials", "invalid_grant", "bad_refresh_token" -> Renewal.Refused
            else -> Renewal.NoAnswer
        }
    }

    /** The account [access] belongs to. */
    fun login(access: String): String {
        val request = HttpRequest.newBuilder(java.net.URI.create("$api/user")).timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer $access").header("Accept", "application/json").header("User-Agent", "Review-Lens").GET().build()
        val response = sent { http.send(request, HttpResponse.BodyHandlers.ofString()) }
        if (response.statusCode() != 200) throw CliException("${app.hostName} didn't say who signed in (${response.statusCode()})")
        return runCatching { JsonParser.parseString(response.body()).asJsonObject.get(app.loginField).asString }.getOrNull()
            ?: throw CliException("${app.hostName} didn't say who signed in")
    }

    private fun tokensOf(answer: JsonObject) = answer.get("access_token")?.takeIf { it.isJsonPrimitive }?.asString
        ?.let { Tokens(it, answer.get("refresh_token")?.takeIf { r -> r.isJsonPrimitive }?.asString) }

    /** A call's failure in plain words: no answer in time (it may have been sent), or the server not reached. */
    private fun <T> sent(call: () -> T): T = try {
        call()
    } catch (e: java.net.http.HttpTimeoutException) {
        throw CliException("${app.hostName} didn't answer in 30 s", timedOut = true)
    } catch (e: java.io.IOException) {
        throw CliException("Can't reach ${app.server}", unsent = true)
    }

    /** A text field of the host's answer, or null when absent, null or not text. */
    private fun word(answer: JsonObject, name: String) = answer.get(name)?.takeIf { it.isJsonPrimitive }?.asString

    private fun refusal(answer: JsonObject, fallback: String) = answer.get("error_description")?.takeIf { it.isJsonPrimitive }?.asString ?: fallback

    /** A form POST; any answer whose body is a JSON object, whatever its status. */
    private fun post(path: String, vararg fields: Pair<String, String>): JsonObject {
        val form = fields.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        val request = HttpRequest.newBuilder(java.net.URI.create("$site$path")).timeout(Duration.ofSeconds(30))
            .header("Accept", "application/json").header("Content-Type", "application/x-www-form-urlencoded").header("User-Agent", "Review-Lens")
            .POST(HttpRequest.BodyPublishers.ofString(form)).build()
        val response = sent { http.send(request, HttpResponse.BodyHandlers.ofString()) }
        return runCatching { JsonParser.parseString(response.body()).asJsonObject }.getOrNull()
            ?: throw CliException("${app.hostName} answered ${response.statusCode()}")
    }

    private companion object {
        const val DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"
    }
}
