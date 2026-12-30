package io.github.vatsarishabh22.reviewlens.core

/** A repository an account can open on a server: its full [path] there, and the address SSH reaches it by, when there is one. */
data class RemoteRepository(val path: String, val ssh: String?) {
    val name get() = path.substringAfterLast('/')

    /** Whether [name] is its own, in any case. */
    fun isNamed(name: String) = this.name.equals(name, ignoreCase = true)
}

/** The repositories read as [viewer], the last one worked on first. */
data class Repositories(val viewer: String, val all: List<RemoteRepository>)

/** What an account can find on a server for a project not connected to it yet (spec/gitlab.md, Setting up a project, No remote). Every call goes over the network: off EDT. */
interface RepositoryFinder {
    /** The account's own and its teams', up to [MOST]. */
    fun recent(): Repositories

    /** The one at [path], as a browser's address has it too, a page's path behind it; throws when the account can't see it, a 404. */
    fun at(path: String): Repositories

    /** Whether [repository] holds one of [commits], or nothing at all yet: a project whose first commits it hasn't is other code. */
    fun takes(repository: RemoteRepository, commits: List<String>): Boolean

    /** Whether nothing was ever uploaded to [repository]: a README made there is a first upload too. */
    fun isEmpty(repository: RemoteRepository): Boolean

    companion object { const val MOST = 100 }
}

/** The page of a host that makes a new repository: its [url], and the [name] that fills in, beside Private; null when it takes none. */
data class NewPage(val url: String, val name: String?)

/** A repository being made on its host's page: the paths [known] before, and the ones [refused] since, made with files in them, so another was made instead. */
data class Making(val known: Set<String>, val refused: Set<String> = emptySet())

/** A [repository] just made on its host's page, and whether nothing is in it yet. */
data class Created(val repository: RemoteRepository, val empty: Boolean)

/**
 * [viewer]'s repository called [name], asked for by that name, as a host's list may show a new one only a minute later (GitHub, measured).
 * Null when there is none to see; throws on no answer, as the name may be taken. One renamed since answers to its old name too (measured), and is none.
 */
fun RepositoryFinder.namesake(viewer: String, name: String): RemoteRepository? =
    try { at("$viewer/$name").all.single().takeIf { it.isNamed(name) } } catch (e: CliException) { if (e.status == 404) null else throw e }

/**
 * The new repository [making] is about; null when there is none, one refused counting only once it is empty. [viewer]'s namesake comes first, null where the host's page
 * didn't fill that name in. An empty one before one with files, which may be an earlier try or a team's old one pushed to meanwhile, then one
 * called [name] before another.
 */
fun RepositoryFinder.created(making: Making, name: String, viewer: String?): Created? {
    // one that can't be asked never hides another; with no empty one, it is asked again and says why
    fun empty(r: RemoteRepository) = runCatching { isEmpty(r) }.getOrDefault(false)
    val named = viewer?.let { namesake(it, name) }?.takeIf { it.path !in making.known }
    if (named != null && empty(named)) return Created(named, true)
    val new = listOfNotNull(named) + recent().all.filter { it.path !in making.known }.sortedByDescending { it.isNamed(name) }
    return new.firstOrNull(::empty)?.let { Created(it, true) } ?: new.firstOrNull { it.path !in making.refused }?.let { Created(it, isEmpty(it)) }
}

/** Where a project without a remote is to be connected: a [server], and the repository when its address was pasted, by [ssh] if that is how. */
data class Destination(val server: String, val path: String? = null, val ssh: String? = null)

/** A public website a kind of host here signs in to. */
data class OfferedWebsite(val name: String, val server: String, val badge: HostBadge)

/**
 * A project with no remote (spec/gitlab.md, Setting up a project, No remote), its [folder]'s name, and how far connecting it has come:
 * the websites [offered], the one it goes [to] once picked, in words ([host]) with its [badge], what the account [found] there, and the page there for a [new] one.
 */
data class Unlinked(val folder: String, val offered: List<OfferedWebsite>, val to: Destination? = null, val host: String? = null, val badge: HostBadge? = null, val found: Repositories? = null, val new: NewPage? = null) {
    /** What its repository is called: as the host's page has it, which takes no space, else as the folder. */
    val name get() = new?.name ?: folder
}

/**
 * What stands before the first upload to an empty repository (spec/gitlab.md, Setting up a project, Connected and empty): whether
 * the [main] branch has anything [committed], the branch you are [on] (null on none), and that main one, which has to be uploaded first, with
 * the other folder it is open in ([mainAt], a git worktree), as git then lets no second one switch to it.
 */
data class FirstUpload(val committed: Boolean, val on: String?, val main: String, val mainAt: String? = null)
