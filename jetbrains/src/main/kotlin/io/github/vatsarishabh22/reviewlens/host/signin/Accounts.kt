package io.github.vatsarishabh22.reviewlens.host.signin

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.CredentialStore
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.system.OS
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.readIfThere
import io.github.vatsarishabh22.reviewlens.core.writeWhole
import java.nio.file.Path
import java.util.UUID

/** Where secrets are kept: the IDE's password store, or a map in a test. Reads may ask the OS keychain: off EDT. */
interface Vault {
    fun get(key: String): String?
    fun set(key: String, value: String?)

    /** Whether it forgets everything when the IDE closes (your setting): an entry gone after a restart is then no failure. */
    val forgets: Boolean get() = false
}

/**
 * [vault] with every read stopped after [timeoutMs]: a keychain prompt nobody answers (macOS asks again after an
 * IDE update) would hold a list load for good. A timeout is a failure of its own, never "nothing stored": read as empty it
 * would fall back to gh's account or drop a good pair. A keychain call can't be stopped, so one per key runs at a time and
 * the next caller waits on it, never strands another thread. A write goes straight through: the IDE keeps it in memory,
 * saves in the background, in order, and gives it back to the next read (measured; its password file the same).
 */
class BoundedVault(
    private val vault: Vault, private val timeoutMs: Long = 10_000, private val os: OS = OS.CURRENT,
    private val run: (Runnable) -> Unit = { com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().execute(it) },
) : Vault {
    private val calls = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String?>>()
    override val forgets get() = vault.forgets

    override fun set(key: String, value: String?) {
        vault.set(key, value)
        calls.remove(key) // a read begun before this found the old value: the next one asks again
    }

    override fun get(key: String): String? {
        val mine = java.util.concurrent.CompletableFuture<String?>()
        val running = calls.putIfAbsent(key, mine)
        if (running == null) try {
            run(Runnable {
                val read = runCatching { vault.get(key) }
                calls.remove(key, mine) // before it answers: a read begun after the answer asks again
                read.fold(mine::complete, mine::completeExceptionally)
            })
        } catch (e: Throwable) {
            calls.remove(key, mine); throw e
        }
        return try {
            (running ?: mine).get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            throw CliException("Your keychain hasn't answered. If a password window is open, enter your ${if (os == OS.macOS) "Mac password there and choose Always Allow if it's offered" else "password there"}, then refresh", timedOut = true)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause ?: e
        }
    }
}

/**
 * The IDE's password store (the OS keychain, or the IDE's own encrypted file, as the user set it); [store] is a fake in a test.
 * On a Mac ([os]) an entry with no password, which is never stored here, is the keychain refusing (Deny, or left locked). Only
 * there: on Linux the IDE answers a lookup that found nothing, slowly, the same way; Windows has no keychain to refuse.
 * A refusal is kept here just over a minute from the first one and not read again meanwhile: the IDE keeps its own a minute
 * from the last read (measured), so a list refreshed or files ticked more often would never be asked again.
 */
class IdeVault(
    private val store: () -> CredentialStore = { PasswordSafe.instance }, private val os: OS = OS.CURRENT,
    private val now: () -> Long = System::nanoTime,
) : Vault {
    private val refusedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private fun at(key: String) = CredentialAttributes(generateServiceName("Review Lens", key))
    override fun get(key: String): String? {
        if (refusedAt[key]?.let { now() - it < 61_000_000_000 } != true) {
            val entry = store().get(at(key)) ?: return null
            entry.getPasswordAsString()?.let { return it }
            if (os != OS.macOS) return null
            refusedAt[key] = now()
        }
        throw CliException("Your Mac's keychain is locked, or access was denied, so Review Lens can't read your sign-in. Wait a minute, then refresh, and enter your Mac password if it asks")
    }
    override fun set(key: String, value: String?) = store().set(at(key), value?.let { Credentials(null, it) })
    override val forgets get() = (store() as? PasswordSafe)?.isMemoryOnly == true
}

/** An account's token pair; a refresh spends [refresh] once (spec/gitlab.md, Signing in, step 4). */
data class Tokens(val access: String, val refresh: String?)

/**
 * An account this IDE signed in to, as its list keeps it: never a token. [id] names its password store entry and is new at
 * each sign-in, so nothing begun under an older one is kept; [ended] once its sign-in is over, or its entry wasn't there
 * when last read, its card asking for it; [folders]: the checkouts whose calls go through it.
 */
data class KeptAccount(val id: String, val server: String, val login: String, val ended: Boolean = false, val folders: Set<String> = emptySet()) {
    fun isOn(server: String, login: String) = this.server == server && this.login.equals(login, ignoreCase = true)
}

/** Where the list of accounts is kept, the last signed in first: a password store can't be listed. */
interface AccountRows {
    fun read(): List<KeptAccount>
    fun write(rows: List<KeptAccount>)
}

/**
 * The list in a [file] of the IDE's config folder (spec/gitlab.md, Signing in, step 3): on disk at once, where an IDE setting
 * was lost to a crash 2 s later (measured), and copied by an IDE upgrade. A damaged one is an empty list: you sign in again; one that can't be read throws, so nothing is written over it.
 */
class AccountRowsFile(private val file: () -> Path) : AccountRows {
    /** The file's shape; each field may be missing from one written by hand. */
    private class Row(val id: String? = null, val server: String? = null, val login: String? = null, val ended: Boolean = false, val folders: Set<String>? = null)
    private class Saved(val accounts: List<Row?>? = null)

    override fun read(): List<KeptAccount> = readIfThere(file()) { "Review Lens couldn't read its list of accounts" }
        ?.let { text -> runCatching { Gson().fromJson(text, Saved::class.java) }.getOrNull() }?.accounts.orEmpty()
        .mapNotNull { r -> KeptAccount(r?.id ?: return@mapNotNull null, r.server ?: return@mapNotNull null, r.login ?: return@mapNotNull null, r.ended, r.folders.orEmpty()) }

    override fun write(rows: List<KeptAccount>) = try { writeWhole(file(), Gson().toJson(Saved(rows.map { Row(it.id, it.server, it.login, it.ended, it.folders) }))) }
        catch (e: java.io.IOException) { logger<Accounts>().info("accounts.json not written", e); throw CliException("Review Lens couldn't save its list of accounts") }
}

/**
 * This IDE's key ring (spec/gitlab.md, Signing in, step 3): every account Review Lens signed in as, several per server, its
 * list in [rows] and each pair whole under its own entry in [vault]. A sign-in or a Sign out of one never touches another.
 */
class Accounts(private val vault: Vault, private val rows: AccountRows) {
    /** The accounts signed in on [server], the last one first, from the list alone: a menu never waits on the keychain. */
    fun held(server: String): List<String> = rows.read().filter { it.server == server && !it.ended }.map { it.login }

    /** [login]'s row on [server], or with none given the last one signed in there; one whose sign-in ended only when no other is. */
    fun row(server: String, login: String? = null): KeptAccount? =
        rows.read().filter { if (login == null) it.server == server else it.isOn(server, login) }.let { on -> on.firstOrNull { !it.ended } ?: on.firstOrNull() }

    /** [row]'s pair; none for one the host refused ([end]), though its entry is still there. */
    fun tokens(row: KeptAccount): Tokens? = vault.get(entry(row.id))?.let { raw ->
        runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()?.let { o ->
            o.get("access")?.takeIf { it.isJsonPrimitive }?.asString?.let { Tokens(it, o.get("refresh")?.takeIf { r -> r.isJsonPrimitive }?.asString) }
        }
    }?.takeIf { it != refused[row.id] }

    /** The pair the host refused, by row: a store or a list that couldn't be written brings no sign-in back, nor is a keychain blamed for it. In memory, as the pair itself is. */
    private val refused = java.util.concurrent.ConcurrentHashMap<String, Tokens>()

    fun tokens(server: String, login: String): Tokens? = row(server, login)?.let(::tokens)

    /** A sign-in, under a new id: the entry first, so a listed account always had one (removed when the list can't be written), then the list, then the entry it replaces goes. */
    fun save(server: String, login: String, tokens: Tokens) {
        val id = UUID.randomUUID().toString()
        write(id, login, tokens)
        try {
            change { all -> listOf(KeptAccount(id, server, login, folders = all.filter { it.isOn(server, login) }.flatMap { it.folders }.toSet())) + all.filterNot { it.isOn(server, login) } }
        } catch (e: Throwable) { remove(id); throw e }
        said(server, login) // about the sign-in it replaces
    }

    /** A renewal's new pair, kept only while [id] is still listed: a Sign out, or a newer sign-in as the account, on the way wins. Reads no keychain. */
    fun renewed(id: String, tokens: Tokens): Boolean = synchronized(LOCK) {
        rows.read().firstOrNull { it.id == id }?.also { write(id, it.login, tokens) } != null
    }

    /** [id]'s sign-in is over, its renewal refused: its entry goes, its row stays, so the card names it; a list that can't be written keeps no refused pair either. False when it was no longer listed. */
    fun end(id: String, pair: Tokens): Boolean = synchronized(LOCK) { refused[id] = pair; remove(id); runCatching { mark(id, ended = true) != null }.getOrDefault(true) }

    /**
     * Lists [id] as [ended], or signed in again, its entry untouched: a read that found none may be an unlock you cancelled
     * (Linux answers both the same, measured), and the next one may find it. The row as it was, null when no longer listed.
     */
    fun mark(id: String, ended: Boolean): KeptAccount? = change { all -> all.map { if (it.id == id) it.copy(ended = ended) else it } }.firstOrNull { it.id == id }

    /** [end], only while the pair is still [expected]: one another version of the IDE renewed meanwhile, sharing the entry, is kept. True when ended. */
    fun endIf(row: KeptAccount, expected: Tokens): Boolean = tokens(row) == expected && end(row.id, expected)

    /** Takes [login] on [server] off the list, then its entry, so one the keychain wouldn't remove is never used again. Whether it was signed in. */
    fun signOut(server: String, login: String): Boolean = change { all -> all.filterNot { it.isOn(server, login) } }.any { it.isOn(server, login) }

    /** [folder]'s calls on [server] go through this sign-in of [login], or through none here (null, a tool's): counted when a Sign out asks whether another folder still does. */
    fun usedBy(server: String, login: String?, folder: String) {
        change { all -> all.map { if (it.server != server) it else it.copy(folders = if (login != null && it.isOn(server, login)) it.folders + folder else it.folders - folder) } }
    }

    /**
     * The accounts whose entry the keychain didn't keep, not said yet ([said]): kept beside the picks that find it, as most
     * are never shown (a review's, a switch refused). ponytail: in memory, so an IDE closed before its list showed it shows
     * the card alone; a field of the list's file if that ever matters.
     */
    private val unsaid = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun name(server: String, login: String) = "$server ${login.lowercase()}"

    /** Whether [row]'s entry, not there, is the keychain's failure still to say; [now]: this read found it gone. Never one your own setting forgets at each close. */
    fun unkept(row: KeptAccount, now: Boolean): Boolean = name(row.server, row.login).let { if (now && !vault.forgets && !refused.containsKey(row.id)) unsaid += it; it in unsaid }

    /** Said, or no longer so: [login]'s entry on [server] was found, or a new sign-in replaced it. */
    fun said(server: String, login: String) { unsaid -= name(server, login) }

    /** The list changed in one step, the entries of rows gone from it removed after; the list as it was. Throws only when nothing changed. */
    private fun change(to: (List<KeptAccount>) -> List<KeptAccount>): List<KeptAccount> = synchronized(LOCK) {
        val before = rows.read()
        val after = to(before)
        if (after != before) rows.write(after)
        (before.map { it.id } - after.map { it.id }.toSet()).forEach(::remove)
        before
    }

    /** One the store won't remove fails nothing: no row names it any more, or its row is ended. */
    private fun remove(id: String) { runCatching { vault.set(entry(id), null) }.onFailure { logger<Accounts>().warn("An entry wasn't removed from the password store", it) } }

    private fun entry(id: String) = "account $id"

    private fun write(id: String, login: String, tokens: Tokens) =
        vault.set(entry(id), JsonObject().apply { addProperty("login", login); addProperty("access", tokens.access); addProperty("refresh", tokens.refresh) }.toString())

    companion object {
        val ide by lazy { Accounts(BoundedVault(IdeVault()), AccountRowsFile { PathManager.getConfigDir().resolve("review-lens/accounts.json") }) }
        /** One writer of the list at a time, whatever window; never held over a keychain read, which may wait on a prompt. */
        private val LOCK = Any()
    }
}
