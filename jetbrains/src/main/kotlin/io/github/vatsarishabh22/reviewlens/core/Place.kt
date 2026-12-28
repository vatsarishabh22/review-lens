package io.github.vatsarishabh22.reviewlens.core

/**
 * Where the code reviewed is, as the panel's first line says it (spec/gitlab.md, Setting up a project): [repository]'s full
 * path, on [host] in words ("GitLab", "git.acme.com (GitLab)", or a server alone), and its kind's [badge]; null when no kind is sure.
 */
data class Place(val repository: String, val host: String, val badge: HostBadge?)

/** A kind of host in two letters, [text], on its own [color] (RGB). */
data class HostBadge(val text: String, val color: Int)

/**
 * A website the project is on (spec/gitlab.md, Setting up a project): where it is there, the [remote] that reaches it, and what its
 * kind of host calls itself ([name], null while no kind is known) and a review ([unit]).
 */
data class Website(val remote: String, val server: String, val place: Place, val name: String?, val unit: ReviewUnit) {
    /** Its address in words: `github.com/acme/shop`. */
    val address get() = "$server/${place.repository}"
}

/** Every website the project is on, two or more: the one [used], and whether you said so ([answered]) or are still to be asked. */
data class Websites(val all: List<Website>, val used: Website, val answered: Boolean)
