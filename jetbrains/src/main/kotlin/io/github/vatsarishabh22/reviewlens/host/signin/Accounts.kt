package io.github.vatsarishabh22.reviewlens.host.signin

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.CredentialStore
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.util.SystemInfo
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.waited

/** Where secrets are kept: the IDE's password store, or a map in a test. Reads may ask the OS keychain: off EDT. */
interface Vault {
    fun get(key: String): String?
    fun set(key: String, value: String?)
}

/**
 * [vault] with every read stopped after [timeoutMs]: a keychain prompt nobody answers (macOS asks again after an
 * IDE update) would hold a list load for good. A timeout is a failure of its own, never "nothing stored": read as empty it
 * would fall back to gh's account or drop a good pair. A keychain call can't be stopped, so one per key runs at a time and
 * the next caller waits on it, never strands another thread. A write goes straight through: the IDE keeps it in memory,
 * saves in the background, in order, and gives it back to the next read (measured; its password file the same).
 */
class BoundedVault(
    private val vault: Vault, private val timeoutMs: Long = 10_000,
    private val run: (Runnable) -> Unit = { com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().execute(it) },
) : Vault {
    private val calls = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String?>>()

    override fun set(key: String, value: String?) {
        vault.set(key, value)
        calls.remove(key) // a read begun before this found the old value: the next one asks again
    }

    override fun get(key: String): String? {
        val mine = java.util.concurrent.CompletableFuture<String?>()
        val running = calls.putIfAbsent(key, mine)
        if (running == null) try {
            run(Runnable { try { mine.complete(vault.get(key)) } catch (e: Throwable) { mine.completeExceptionally(e) } finally { calls.remove(key, mine) } })
        } catch (e: Throwable) {
            calls.remove(key, mine); throw e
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
    /** The account each server's last sign-in here saved, until this IDE forgets it: the keychain may still refuse it, telling nobody ([checkSaved]). */
    private val saved = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The account signed in on [server], with or without its pair. */
    fun account(server: String): String? = vault.get("account $server")

    fun tokens(server: String, login: String): Tokens? = vault.get("token $server $login")?.let { raw ->
        runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()?.let { o ->
            o.get("access")?.takeIf { it.isJsonPrimitive }?.asString?.let { Tokens(it, o.get("refresh")?.takeIf { r -> r.isJsonPrimitive }?.asString) }
        }
    }

    /**
     * A sign-in: [login] becomes the server's account, and one signed in before it there is forgotten, last (spec/gitlab.md,
     * Signing in, step 3).
     */
    fun save(server: String, login: String, tokens: Tokens) = synchronized(lockOf(server)) {
        val before = account(server)
        // the store's own spelling for the same account, whatever case the host gave: one pair per account
        val kept = before?.takeIf { it.equals(login, ignoreCase = true) } ?: login
        write(server, kept, tokens)
        vault.set("account $server", kept)
        if (before != null && before != kept) drop(server, before)
        saved[server] = kept
    }

    /**
     * A renewal's new pair, kept only while [login] is still the server's account: a Sign out, or another account's sign-in,
     * while the renewal was on its way wins. False when it was not kept.
     */
    fun renewed(server: String, login: String, tokens: Tokens): Boolean = synchronized(lockOf(server)) {
        // the store's own spelling, whatever case the caller had: one pair per account
        account(server)?.takeIf { it.equals(login, ignoreCase = true) }?.also { write(server, it, tokens) } != null
    }

    /** The account the last sign-in here saved on [server], unless forgotten here since. */
    fun lastSaved(server: String): String? = saved[server]

    /**
     * Throws, once, when the store no longer holds the last sign-in saved here: a keychain that refused to save it (locked,
     * and its prompt cancelled) tells nobody, and until then gives the new value back. Only a pick whose read missed it
     * ([lastSaved]) asks, so nothing waits or guesses how long a prompt takes; read again here, as that read may have met a
     * save half made. ponytail: in memory, so one refused as the IDE closes is not said.
     */
    fun checkSaved(server: String) = synchronized(lockOf(server)) {
        saved[server]?.takeUnless { account(server) == it && tokens(server, it) != null }?.let {
            saved.remove(server)
            throw CliException("Your keychain no longer has your sign-in as $it: it didn't save it, or another IDE changed it")
        }
    }

    /** The pair is gone (a refused renewal); the account stays, so the card names it. */
    fun drop(server: String, login: String) = synchronized(lockOf(server)) { saved.remove(server, login); vault.set("token $server $login", null) }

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
        } != null
    }

    private fun write(server: String, login: String, tokens: Tokens) =
        vault.set("token $server $login", JsonObject().apply { addProperty("access", tokens.access); addProperty("refresh", tokens.refresh) }.toString())

    companion object {
        val ide by lazy { Accounts(BoundedVault(IdeVault())) }
        /**
         * Every store change on a server, one at a time: a check and its write never straddle a sign-in or a Sign out. Per
         * server, so a read that hangs on one holds no other's.
         */
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
        private fun lockOf(server: String) = locks.computeIfAbsent(server) { Any() }
    }
}
