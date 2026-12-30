package io.github.vatsarishabh22.reviewlens.host.http

import com.intellij.util.concurrency.AppExecutorUtil
import io.github.vatsarishabh22.reviewlens.core.CliException
import io.github.vatsarishabh22.reviewlens.core.RemoteRepository
import io.github.vatsarishabh22.reviewlens.core.Repositories
import java.util.concurrent.CompletableFuture

/** What [read] finds on [server], and beside it whose account that is ([whose], null when the server names none). Throws as either does. */
internal fun readAs(server: String, whose: () -> String?, read: () -> List<RemoteRepository>): Repositories {
    val viewer = CompletableFuture.supplyAsync({ runCatching(whose) }, AppExecutorUtil.getAppExecutorService())
    val all = read()
    return Repositories(viewer.join().getOrThrow() ?: throw CliException("$server didn't say whose account this is"), all)
}

/** [readAs] for the one repository at [path], [read] null when the host answers it has none: it never says whether [whose] account can't see it. */
internal fun readOne(server: String, path: String, whose: () -> String?, read: () -> RemoteRepository?): Repositories =
    readAs(server, whose) { listOfNotNull(read()) }.also { if (it.all.isEmpty()) throw CliException("${it.viewer} can't see $path on $server, or there is no such repository", status = 404) }

/** What [read] answers, null for the host's 404. */
internal fun <T : Any> found(read: () -> T): T? = try { read() } catch (e: CliException) { if (e.status == 404) null else throw e }

/** A repository listed before that the host has no more, for this account. */
internal fun gone(path: String, server: String) = CliException("$path isn't on $server any more, or your account can't see it now")
