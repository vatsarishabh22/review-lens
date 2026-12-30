package io.github.vatsarishabh22.reviewlens.host.signin

import com.google.gson.Gson
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.logger
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.ServerAnswer
import io.github.vatsarishabh22.reviewlens.core.readIfThere
import io.github.vatsarishabh22.reviewlens.core.writeWhole
import io.github.vatsarishabh22.reviewlens.host.http.SignedOutCall
import java.io.IOException
import java.nio.file.Path

/**
 * What each company server runs, as it or you said (spec/gitlab.md, Picking the host, step 4): a [file] of the IDE's config
 * folder, as it is a fact of the server, whatever project is on it. A kind is kept by its name, [OTHER] for none there is.
 */
class ServerKinds(private val file: () -> Path) {
    /** The file's shape. */
    private class Saved(val servers: Map<String, String?>? = null)

    private fun read(): Map<String, String> = readIfThere(file()) { "Review Lens couldn't read what your servers run" }
        ?.let { text -> runCatching { Gson().fromJson(text, Saved::class.java) }.getOrNull() }?.servers.orEmpty().mapNotNull { (k, v) -> v?.let { k to it } }.toMap()

    /** What was said for [server]; null for nothing, or when it can't be read: asked again. */
    fun of(server: String): String? = runCatching { read()[server] }.getOrNull()

    /** Keeps [kind] for [server], the last word said. Throws, writing nothing, when the file can't be read or written. */
    fun say(server: String, kind: String): Unit = synchronized(LOCK) {
        val now = read()
        if (now[server] == kind) return
        try { writeWhole(file(), Gson().toJson(Saved(now + (server to kind)))) }
        catch (e: IOException) { logger<ServerKinds>().info("servers.json not written", e); throw CliException("Review Lens couldn't save what $server runs") }
    }

    /** [say], only while nothing was said for [server]; what is kept for it then. */
    fun sayIfNone(server: String, kind: String): String = synchronized(LOCK) { read()[server] ?: kind.also { say(server, it) } }

    companion object {
        const val OTHER = "other"

        /** What [server] answers at [path] signed out, given 5 s; null when another host answered for it. Throws when it can't be reached. Off EDT. */
        fun ask(server: String, path: String): ServerAnswer? = SignedOutCall.ask(server, path, 5_000)

        val ide by lazy { ServerKinds { PathManager.getConfigDir().resolve("review-lens/servers.json") } }
        /** One change at a time, whatever window. */
        private val LOCK = Any()
    }
}
