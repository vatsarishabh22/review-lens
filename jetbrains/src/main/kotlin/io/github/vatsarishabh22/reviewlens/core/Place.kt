package io.github.vatsarishabh22.reviewlens.core

/**
 * Where the code reviewed is, as the panel's first line says it (spec/gitlab.md, Setting up a project): [repository]'s full
 * path, on [host] in words ("GitLab", "git.acme.com (GitLab)", or a server alone), and its kind's [badge]; null when no kind is sure.
 */
data class Place(val repository: String, val host: String, val badge: HostBadge?)

/** A kind of host in two letters, [text], on its own [color] (RGB). */
data class HostBadge(val text: String, val color: Int)
