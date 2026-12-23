package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.services.ReviewTargets
import io.github.vatsarishabh22.reviewlens.ui.AccountRow
import io.github.vatsarishabh22.reviewlens.ui.ReviewPanel
import org.junit.Assert.assertEquals
import org.junit.Test

/** gh standing in for Review Lens's ended sign-in is said once per server and account in the IDE, again after that account signs in again (spec/gitlab.md, step 7). */
class HandoverTest {
    @Test
    fun `said once per server and account, and again once that account signed in again`() {
        val store = mutableSetOf<String>()
        val h = ReviewPanel.Companion.Handover({ it in store }) { k, said -> if (said) store += k else store -= k }
        val said = listOf(h.once("github.com", "Me"), h.once("github.com", "me"), h.once("github.com", "other"), h.once("ghe.acme.com", "me"))
        h.clear("github.com", "ME")
        assertEquals(listOf(true, false, true, true, true), said + h.once("github.com", "me"))
    }

    private val git = java.nio.file.Files.createTempDirectory("review-lens-handover").let { dir ->
        listOf(listOf("init", "-q"), listOf("remote", "add", "origin", "git@gitlab.com:me/shop.git")).forEach { check(ProcessBuilder(listOf("git") + it).directory(dir.toFile()).start().waitFor() == 0) }
        GitClient(dir)
    }

    /** Review Lens's own x ended, x remembered, [cli] standing in for x; the list answers [read] (its viewer) or throws. */
    private fun listed(cli: String, read: () -> OpenReviews, holds: String): InUse? {
        val host = object : ReviewHost by NoHost { override fun openPullRequests() = read() }
        // glab's list token is taken unchecked (its read names the account); gh's is asked for x by name
        val pick = Pick(host, cli = cli, remembered = "x", standsIn = "x", unchecked = cli == "glab")
        return ReviewTargets(git, { pick }, remember = { _, _ -> }, held = { _, viewer, c -> ReviewHosts.heldOf(null, listOf(HeldAccount(holds, listOf(cli))), viewer, c) }).list().inUse
    }

    private fun row(u: InUse?) = "${if (u?.handover == true) "said" else "-"} | ${u?.let { AccountRow.signOutItem(it) }?.let { "${it.text}${if (it.enabled) "" else " [off]"}" } ?: "none"}"

    /** spec/gitlab.md step 7: a stand-in is said, and offered for Sign out, only once it is known to be x's. */
    @Test
    fun `a stand-in is said only when the tool is known to hold the account`() {
        val refused = { throw CliException("401", refused = true) }
        val offline = { throw CliException("offline", unsent = true) }
        val rows = listOf(
            "glab reads x" to listed("glab", { OpenReviews(emptyList(), "x") }, "x"),
            "glab reads y" to listed("glab", { OpenReviews(emptyList(), "y") }, "y"),
            "glab reads nobody" to listed("glab", { OpenReviews(emptyList()) }, "y"),
            "glab refused" to listed("glab", refused, "y"),
            "glab offline" to listed("glab", offline, "y"),
            "gh reads x" to listed("gh", { OpenReviews(emptyList(), "x") }, "x"),
            "gh refused" to listed("gh", refused, "x"),
            "gh offline" to listed("gh", offline, "x"),
        ).map { (k, u) -> "$k -> ${row(u)}" } +
            // in a review: the review's own pick, its token checked, no list read
            "glab in a review -> ${row(Pick(NoHost, cli = "glab", remembered = "x", standsIn = "x").inUse(emptyList()))}" +
            // control: nothing holds x, no host
            "lost, no host -> ${row(Pick(null, signIn = "gitlab.com", remembered = "x", server = "gitlab.com").inUse(emptyList()))}"
        val off = "x is glab's sign-in: sign out with glab auth logout [off]"
        assertEquals(listOf(
            "glab reads x -> said | Sign out of Review Lens as x · in every repository; glab's x stays",
            "glab reads y -> - | none",
            "glab reads nobody -> - | $off",
            "glab refused -> - | none",
            "glab offline -> - | $off",
            "gh reads x -> said | Sign out of Review Lens as x · in every repository; gh's x stays",
            "gh refused -> - | none",
            "gh offline -> said | Sign out of Review Lens as x · in every repository; gh's x stays",
            "glab in a review -> said | Sign out of Review Lens as x · in every repository; glab's x stays",
            "lost, no host -> - | none",
        ), rows)
    }

    @Test
    fun `a stand-in not yet known to hold the account never uses up its one notice`() {
        val store = mutableSetOf<String>()
        val h = ReviewPanel.Companion.Handover({ it in store }) { k, said -> if (said) store += k else store -= k }
        fun say(u: InUse?) = h.toSay(u) != null
        val said = listOf(listed("glab", { OpenReviews(emptyList(), "y") }, "y"), listed("glab", { OpenReviews(emptyList(), "x") }, "x"), listed("glab", { OpenReviews(emptyList(), "x") }, "x")).map(::say)
        assertEquals("glab holding y, then x, then x again", listOf(false, true, false), said)
    }

    private object NoHost : ReviewHost {
        override val name = "Host"; override val repository = "me/shop"; override val server = "gitlab.com"
        override fun on(repository: String) = this
        override fun openPullRequests() = OpenReviews(emptyList())
        override fun headRef(number: Int) = ""
        override fun changedFiles(from: String, to: String) = 0
        override val threads: ThreadSync? = null; override val finish: FinishSync? = null; override val checks: ChecksSource? = null; override val viewed: ViewedSync? = null
    }
}
