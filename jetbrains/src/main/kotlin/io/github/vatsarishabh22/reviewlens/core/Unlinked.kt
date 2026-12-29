package io.github.vatsarishabh22.reviewlens.core

/** A repository an account can open on a server: its full [path] there, and the address SSH reaches it by, when there is one. */
data class RemoteRepository(val path: String, val ssh: String?) {
    val name get() = path.substringAfterLast('/')
}

/** The repositories read as [viewer], the last one worked on first. */
data class Repositories(val viewer: String, val all: List<RemoteRepository>)

/** What an account can find on a server for a project not connected to it yet (spec/gitlab.md, Setting up a project, No remote). Every call goes over the network: off EDT. */
interface RepositoryFinder {
    /** The account's own and its teams', up to 100. */
    fun recent(): Repositories

    /** The one at [path], as a browser's address has it too, a page's path behind it; throws when the account can't see it. */
    fun at(path: String): Repositories

    /** Whether [repository] holds one of [commits], or nothing at all yet: a project whose first commits it hasn't is other code. */
    fun takes(repository: RemoteRepository, commits: List<String>): Boolean
}

/** Where a project without a remote is to be connected: a [server], and the repository when its address was pasted, by [ssh] if that is how. */
data class Destination(val server: String, val path: String? = null, val ssh: String? = null)

/** A public website a kind of host here signs in to. */
data class OfferedWebsite(val name: String, val server: String, val badge: HostBadge)

/**
 * A project with no remote (spec/gitlab.md, Setting up a project, No remote), its [folder]'s name, and how far connecting it has come:
 * the websites [offered], the one it goes [to] once picked, in words ([host]) with its [badge], and what the account [found] there.
 */
data class Unlinked(val folder: String, val offered: List<OfferedWebsite>, val to: Destination? = null, val host: String? = null, val badge: HostBadge? = null, val found: Repositories? = null)
