package io.github.vatsarishabh22.reviewlens.core

/** The account git connects to origin as, and [by] what git says so ("SSH key for github-personal", "the user in origin's URL"). */
data class GitAs(val login: String, val by: String)

/**
 * What a repository's first open asks (spec/gitlab.md, Signing in, step 7, "The right account on first open"): of two or
 * more accounts [held] on [server], which reviews it, before any is used; of one, whether it does, as git connects as
 * another ([git]), over the list it reads.
 */
data class FirstQuestion(val server: String, val held: List<HeldAccount>, val git: GitAs?) {
    /** Asked before any account is used: nothing is listed until it is answered. */
    val beforeList get() = held.size > 1

    /** The account selected as the card opens: git's own when it is held, else the first. */
    val selected get() = held.firstOrNull { it.login.equals(git?.login, ignoreCase = true) } ?: held.first()
}

/**
 * The question for a repository with nothing remembered and not signed out; null when at most one account is involved.
 */
fun firstQuestion(server: String, held: List<HeldAccount>, git: GitAs?): FirstQuestion? =
    FirstQuestion(server, held, git).takeIf { held.size > 1 || held.size == 1 && git != null && !git.login.equals(held[0].login, ignoreCase = true) }
