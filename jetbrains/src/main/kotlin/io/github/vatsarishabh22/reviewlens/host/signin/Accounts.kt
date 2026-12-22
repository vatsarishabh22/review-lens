package io.github.vatsarishabh22.reviewlens.host.signin

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.CredentialStore
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.util.SystemInfo
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.waited

/** Where secrets are kept: the IDE's password store, or a map in a test. Reads may ask the OS keychain: off EDT. */
interface Vault {
    fun get(key: String): String?
    fun set(key: String, value: String?)
}

/**
 * [vault] with every read and write stopped after [timeoutMs]: a keychain prompt nobody answers (macOS asks again after an
 * IDE update) would hold a list load for good. A timeout is a failure of its own, never "nothing stored": read as empty it
 * would fall back to gh's account or drop a good pair. A keychain call can't be stopped, so one per key runs at a time and
 * the next caller waits on it, never strands another thread.
 */
class BoundedVault(
    private val vault: Vault, private val timeoutMs: Long = 10_000,
    private val run: (Runnable) -> Unit = { com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().execute(it) },
) : Vault {
    private val calls = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String?>>()

    override fun get(key: String): String? = bounded("get $key") { vault.get(key) }
    override fun set(key: String, value: String?) { bounded("set $key") { vault.set(key, value); null } }

    private fun bounded(call: String, body: () -> String?): String? {
        val mine = java.util.concurrent.CompletableFuture<String?>()
        val running = calls.putIfAbsent(call, mine)
        if (running == null) try {
            run(Runnable { try { mine.complete(body()) } catch (e: Throwable) { mine.completeExceptionally(e) } finally { calls.remove(call, mine) } })
        } catch (e: Throwable) {
            calls.remove(call, mine); throw e
        }
        return try {
            (running ?: mine).get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            throw CliException("Your keychain didn't answer in ${waited(timeoutMs.toInt())}; check for a keychain prompt", timedOut = true)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }
}

/**
 * The IDE's password store (the OS keychain, or the IDE's own encrypted file, as the user set it); [store] is a fake in a test.
 * [certain]: an entry with no password, which is never stored here, is the keychain refusing (Deny, or left locked). Only on a
 * Mac: on Linux the IDE answers a lookup that found nothing, slowly, the same way; Windows has no keychain to refuse.
 * A refusal is kept here just over a minute from the first one and not read again meanwhile: the IDE keeps its own a minute
 * from the last read (measured), so a list refreshed or files ticked more often would never be asked again.
 */
class IdeVault(
    private val store: () -> CredentialStore = { PasswordSafe.instance }, private val certain: Boolean = SystemInfo.isMac,
    private val now: () -> Long = System::nanoTime,
) : Vault {
    private val refusedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun at(key: String) = CredentialAttributes(generateServiceName("Review Lens", key))
    override fun get(key: String): String? {
        if (refusedAt[key]?.let { now() - it < 61_000_000_000 } != true) {
            val entry = store().get(at(key)) ?: return null
            entry.getPasswordAsString()?.let { return it }
            if (!certain) return null
            refusedAt[key] = now()
        }
        throw CliException("Your keychain didn't let Review Lens read its sign-in; wait a minute, then refresh to be asked again")
    }
    override fun set(key: String, value: String?) = store().set(at(key), value?.let { Credentials(null, it) })
}

/** An account's token pair; a refresh spends [refresh] once (spec/gitlab.md, Signing in, step 4). */
data class Tokens(val access: String, val refresh: String?)

/**
 * The accounts Review Lens signed in as, by server. The pair is kept under the server and the account, so a second
 * account on one server fits beside it; the server's account outlives its pair, so a refused renewal asks you to sign
 * in again as that account, never falls back to another tool's.
 */
class Accounts(private val vault: Vault) {
    /** The account signed in on [server], with or without its pair. */
    fun account(server: String): String? = vault.get("account $server")

    fun tokens(server: String, login: String): Tokens? = vault.get("token $server $login")?.let { raw ->
        runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()?.let { o ->
            o.get("access")?.takeIf { it.isJsonPrimitive }?.asString?.let { Tokens(it, o.get("refresh")?.takeIf { r -> r.isJsonPrimitive }?.asString) }
        }
    }

    /**
     * A sign-in: [login] becomes the server's account, and an account signed in before it on this server is forgotten, last,
     * so a keychain failing partway never loses the account in use (spec/gitlab.md, Signing in, step 3). The account's write
     * is waited for, [waiting] told while another sign-in holds the server and at each timeout: once asked it may land at any
     * moment, so a timeout never ends it; a keychain that doesn't keep it, or any other failure, is said.
     */
    fun save(server: String, login: String, tokens: Tokens, waiting: () -> Unit = {}) {
        // one sign-in at a time on a server, across its keychain wait; another waits here, told so. The store's lock is only
        // held for a check and its write, so no renewal or Sign out waits on the keychain behind a sign-in.
        // ponytail: a prompt nobody ever answers holds this thread and the server's gate until the IDE closes; a Cancel that
        // gives up waiting (saying the sign-in may still land) if that ever matters
        val gate = gateOf(server)
        if (!gate.tryLock()) { waiting(); while (!gate.tryLock(10, java.util.concurrent.TimeUnit.SECONDS)) waiting() }
        var added: String? = null // the account whose pair only this sign-in put there: one in use keeps its new pair, as it works
        try {
            val (before, kept) = synchronized(lockOf(server)) {
                val before = account(server)
                // the store's own spelling for the same account, whatever case the host gave: one pair per account
                (before to (before?.takeIf { it.equals(login, ignoreCase = true) } ?: login)).also { write(server, it.second, tokens) }
            }
            added = kept.takeIf { it != before }
            var again = false
            while (true) try {
                // a timed-out write keeps going, and asking again waits on it (BoundedVault); read back, as the call joined may
                // be another's (a Sign out still writing); any other failure is said
                vault.set("account $server", kept)
                val made = synchronized(lockOf(server)) {
                    // a Sign out that dropped this pair meanwhile wins (its forget of the account may have joined this write):
                    // finished here, said
                    if (tokens(server, kept) == null) { vault.set("account $server", null); throw CliException("Signed out while this sign-in was being saved") }
                    account(server) == kept
                }
                if (made) {
                    // a forget that fails leaves the sign-in made
                    before?.takeIf { it != kept }?.let { runCatching { drop(server, it) }.onFailure { e -> logger<Accounts>().info("the account before not forgotten", e) } }
                    return
                }
                // asked again after a read-back that didn't match: a second is a keychain that doesn't keep it, said
                if (again) throw CliException("Your keychain didn't keep the sign-in")
                again = true
            } catch (e: CliException) { if (!e.timedOut) throw e; waiting() }
        } catch (e: Throwable) {
            // its own pair only: another IDE on this keychain may have saved one meanwhile; a failure here never hides the first
            added?.let { login -> runCatching { dropIf(server, login, tokens) }.onFailure { logger<Accounts>().info("the failed sign-in's pair not taken back", it) } }
            throw e
        } finally { gate.unlock() }
    }

    /**
     * A renewal's new pair, kept only while [login] is still the server's account: a Sign out, or another account's sign-in,
     * while the renewal was on its way wins. False when it was not kept.
     */
    fun renewed(server: String, login: String, tokens: Tokens): Boolean = synchronized(lockOf(server)) {
        // the store's own spelling, whatever case the caller had: one pair per account
        account(server)?.takeIf { it.equals(login, ignoreCase = true) }?.also { write(server, it, tokens) } != null
    }

    /** The pair is gone (a refused renewal); the account stays, so the card names it. */
    fun drop(server: String, login: String) = synchronized(lockOf(server)) { vault.set("token $server $login", null) }

    /** [drop], only while the pair is still [expected]: one saved meanwhile (another window's sign-in) is kept. True when dropped. */
    fun dropIf(server: String, login: String, expected: Tokens): Boolean = synchronized(lockOf(server)) {
        (tokens(server, login) == expected).also { if (it) drop(server, login) }
    }

    /**
     * Forgets [login] on [server], only while it is still the server's account: a stale menu never signs out another. A
     * store that couldn't be read had nothing removed: thrown as [CliException.unsent].
     */
    fun signOut(server: String, login: String): Boolean = synchronized(lockOf(server)) {
        val now = try { account(server) } catch (e: CliException) { throw CliException(e.message.orEmpty(), timedOut = e.timedOut, unsent = true) }
        now?.takeIf { it.equals(login, ignoreCase = true) }?.also {
            drop(server, it); vault.set("account $server", null)
            // the forget may have joined a sign-in's write of the same account still on its way (BoundedVault): asked again
            if (account(server) == it) vault.set("account $server", null)
        } != null
    }

    private fun write(server: String, login: String, tokens: Tokens) =
        vault.set("token $server $login", JsonObject().apply { addProperty("access", tokens.access); addProperty("refresh", tokens.refresh) }.toString())

    companion object {
        val ide by lazy { Accounts(BoundedVault(IdeVault())) }
        /**
         * Every store write on a server, one at a time: a check and its write never straddle a Sign out. Never held across a
         * sign-in's keychain wait (its gate is); per server, so one server's slow keychain write holds no other's.
         */
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
        private fun lockOf(server: String) = locks.computeIfAbsent(server) { Any() }
        /** One sign-in per server at a time, held across its keychain wait (spec/gitlab.md, Signing in, step 3). */
        private val gates = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()
        private fun gateOf(server: String) = gates.computeIfAbsent(server) { java.util.concurrent.locks.ReentrantLock() }
    }
}
