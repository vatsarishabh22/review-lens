package io.github.vatsarishabh22.reviewlens.core

/** A repository an account can open on a server: its full [path] there, and the address SSH reaches it by, when there is one. */
data class RemoteRepository(val path: String, val ssh: String?) {
    val name get() = path.substringAfterLast('/')

    /** Whether it has the name of the project's [folder]. */
    fun isNamed(folder: String) = name.equals(folder, ignoreCase = true)
}

/** The repositories read as [viewer], the last one worked on first. */
data class Repositories(val viewer: String, val all: List<RemoteRepository>)

/** What an account can find on a server for a project not connected to it yet (spec/gitlab.md, Setting up a project, No remote). Every call goes over the network: off EDT. */
interface RepositoryFinder {
    /** The account's own and its teams', up to [MOST]. */
    fun recent(): Repositories

    /** The one at [path], as a browser's address has it too, a page's path behind it; throws when the account can't see it. */
    fun at(path: String): Repositories

    /** Whether [repository] holds one of [commits], or nothing at all yet: a project whose first commits it hasn't is other code. */
    fun takes(repository: RemoteRepository, commits: List<String>): Boolean

    /** Whether nothing was ever uploaded to [repository]: a README made there is a first upload too. */
    fun isEmpty(repository: RemoteRepository): Boolean

    companion object { const val MOST = 100 }
}

/** The page of a host that makes a new repository: its [url], and whether that fills in the name and Private. */
data class NewPage(val url: String, val filled: Boolean)

/** A [repository] just made on its host's page, and whether nothing is in it yet. */
data class Created(val repository: RemoteRepository, val empty: Boolean)

/**
 * The repository made since the ones at [known] were listed; null when there is none. An empty one before one with files, which may be an
 * earlier try or a team's old one pushed to meanwhile, then one called [folder] before another.
 */
fun RepositoryFinder.createdSince(known: Set<String>, folder: String): Created? {
    val new = recent().all.filter { it.path !in known }.sortedByDescending { it.isNamed(folder) }
    // one that can't be asked never hides another; with no empty one, it is asked again and says why
    return new.firstOrNull { runCatching { isEmpty(it) }.getOrDefault(false) }?.let { Created(it, true) } ?: new.firstOrNull()?.let { Created(it, isEmpty(it)) }
}

/** Where a project without a remote is to be connected: a [server], and the repository when its address was pasted, by [ssh] if that is how. */
data class Destination(val server: String, val path: String? = null, val ssh: String? = null)

/** A public website a kind of host here signs in to. */
data class OfferedWebsite(val name: String, val server: String, val badge: HostBadge)

/**
 * A project with no remote (spec/gitlab.md, Setting up a project, No remote), its [folder]'s name, and how far connecting it has come:
 * the websites [offered], the one it goes [to] once picked, in words ([host]) with its [badge], what the account [found] there, and the page there for a [new] one.
 */
data class Unlinked(val folder: String, val offered: List<OfferedWebsite>, val to: Destination? = null, val host: String? = null, val badge: HostBadge? = null, val found: Repositories? = null, val new: NewPage? = null)

/**
 * What stands before the first upload to an empty repository (spec/gitlab.md, Setting up a project, Connected and empty): whether
 * the [main] branch has anything [committed], the branch you are [on] (null on none), and that main one, which has to be uploaded first, with
 * the other folder it is open in ([mainAt], a git worktree), as git then lets no second one switch to it.
 */
data class FirstUpload(val committed: Boolean, val on: String?, val main: String, val mainAt: String? = null)
