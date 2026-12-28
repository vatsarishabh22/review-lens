package io.github.vatsarishabh22.reviewlens

import com.intellij.util.system.OS
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind
import io.github.vatsarishabh22.reviewlens.host.gitlab.GlabToken
import io.github.vatsarishabh22.reviewlens.services.Listing
import io.github.vatsarishabh22.reviewlens.services.ReviewTargets
import io.github.vatsarishabh22.reviewlens.ui.AccountRow
import io.github.vatsarishabh22.reviewlens.ui.seesReview
import io.github.vatsarishabh22.reviewlens.ui.switchSteps
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Paths

/** Switching the account a repository reviews as (spec/gitlab.md, Signing in, step 7): the menu's rows, the check, the carry, the order. */
/** A menu or row line as read: tags, &nbsp; and doubled spaces dropped. */
internal object MenuText {
    fun plain(html: String) = html.replace(Regex("<[^>]+>"), "").replace("&nbsp;", " ").replace(Regex(" +"), " ").trim()
}

class SwitchTest {
    @Test
    fun `gh's accounts on a server are the keys under its users, never a token`() {
        val yaml = """
            github.com:
                git_protocol: ssh
                users:
                    example-login:
                        oauth_token: gho_secret
                    "Other-One":
                user: example-login
            ghe.example.com:
                users:
                    someone-else:
        """.trimIndent()
        assertEquals(listOf("example-login", "Other-One"), GitHubKind.ghUsers(yaml, "github.com"))
        assertEquals(listOf("example-login", "Other-One"), GitHubKind.ghUsers(yaml, "GitHub.com"))
        assertEquals(listOf("someone-else"), GitHubKind.ghUsers(yaml, "ghe.example.com"))
        // gh before multiple accounts: one `user:` line and no `users:` block
        assertEquals(emptyList<String>(), GitHubKind.ghUsers("github.com:\n    user: example-login\n    oauth_token: x", "github.com"))
        assertEquals(emptyList<String>(), GitHubKind.ghUsers(yaml, "gitlab.com"))
        assertEquals(emptyList<String>(), GitHubKind.ghUsers("", "github.com"))
        assertEquals(emptyList<String>(), GitHubKind.ghUsers("github.com:\n    users:\n", "github.com"))
    }

    @Test
    fun `gh's config folder is found as gh finds it`() {
        val home = System.getProperty("user.home")
        fun dir(vararg env: Pair<String, String>, os: OS = OS.macOS) = GitHubKind.ghConfigDir(Machine(os, home, mapOf(*env)::get)).toString()
        assertEquals(listOf(
            Paths.get("/cfg/gh-own").toString(), Paths.get("/xdg", "gh").toString(), Paths.get("/app", "GitHub CLI").toString(), Paths.get(home, ".config", "gh").toString(),
            Paths.get(home, ".config", "gh").toString(),
        ), listOf(
            dir("GH_CONFIG_DIR" to "/cfg/gh-own", "XDG_CONFIG_HOME" to "/xdg"),
            dir("XDG_CONFIG_HOME" to "/xdg", "AppData" to "/app", os = OS.Windows),
            dir("AppData" to "/app", os = OS.Windows),
            dir("AppData" to "/app"),
            dir("GH_CONFIG_DIR" to " "),
        ))
    }

    @Test
    fun `the menu holds each login once, own first, with every sign-in holding it`() {
        val gh = listOf(HeldAccount("Example-Login", listOf("gh")), HeldAccount("other", listOf("gh")))
        assertEquals(listOf(
            HeldAccount("example-login", listOf("Review Lens", "gh")), HeldAccount("other", listOf("gh")),
        ), ReviewHosts.heldOf(listOf("example-login"), gh, "other", "gh"))
        assertEquals(listOf(HeldAccount("glabber", listOf("glab"))), ReviewHosts.heldOf(emptyList(), emptyList(), "glabber", "glab"))
        assertEquals("a viewer read through Review Lens's own adds no row of its own", listOf(HeldAccount("me", listOf("Review Lens"))), ReviewHosts.heldOf(listOf("me"), emptyList(), "me", null))
        assertEquals("two of Review Lens's own", listOf("alex", "octo"), ReviewHosts.heldOf(listOf("alex", "octo"), emptyList(), null, null).map { it.login })
        assertEquals(emptyList<HeldAccount>(), ReviewHosts.heldOf(emptyList(), emptyList(), null, null))
    }

    @Test
    fun `the menu's rows are one line each, one per sign-in, the one in use ticked first, then Sign out`() {
        fun rows(now: InUse) = AccountRow.menuItems(now).map { "${it.text}${if (it.enabled) "" else " [off]"}" }
        val held = listOf(HeldAccount("other", listOf("gh")), HeldAccount("me", listOf("Review Lens", "gh")))
        assertEquals(listOf(
            "<html>✓&nbsp;<b>me</b>&nbsp;&nbsp;<small>from Review Lens</small></html>",
            "<html>&nbsp;&nbsp;&nbsp;<b>other</b>&nbsp;&nbsp;<small>from gh</small></html>",
            "<html>&nbsp;&nbsp;&nbsp;<b>me</b>&nbsp;&nbsp;<small>from gh</small></html>",
            "Sign me out of this repository",
        ), rows(InUse("github.com", "me", null, held)))
        assertEquals("the account in use is listed even when nothing else held it", listOf(
            "<html>✓&nbsp;<b>glabber</b>&nbsp;&nbsp;<small>from glab</small></html>",
            "Sign glabber out of this repository",
        ), rows(InUse("gitlab.com", "glabber", "glab", emptyList())))
        // a pick says the account and which sign-in of it
        assertEquals(listOf("me Review Lens", "other gh", "me gh"), AccountRow.menuItems(InUse("github.com", "me", null, held)).filter { it.use != null }.map { "${it.use} ${it.via}" })
    }

    @Test
    fun `an account in use not signed in is signed out only where the review lost it, with the way out in Sign out's place, in every combination`() {
        // the review lost it: signing in is for the list, so the menu exits; anywhere else it is only said
        val z = HeldAccount("z", listOf("gh")); fun own(login: String) = HeldAccount(login, listOf("Review Lens"))
        fun lost(vararg held: HeldAccount) = InUse("gitlab.com", "x", null, held.toList(), false).let { u -> AccountRow.menuItems(u, lost = true, signOutWaits = "exit this review first").joinToString(" / ") { MenuText.plain(it.text) + (if (it.enabled) "" else " [off]") + if (it.exit) " [exit]" else "" } + " | " + AccountRow.menuNote(u, true, true) }
        assertEquals(listOf("✓ x · signed out [off] / Exit and sign in as x [exit] | Keep reviewing. Nothing is sent until you sign in.",
            "✓ x · signed out [off] / z from gh / Exit and sign in as x [exit] | Switching keeps this review: files viewed at today's version go with the new account, and drafts post as it",
            "✓ x · signed out in this review [off] / Exit and continue as x [exit] | x is signed in again, but this review started before that. Exit to continue.",
            "✓ x · signed out [off] / Exit and sign in as x [exit] | Keep reviewing. Nothing is sent until you sign in.").joinToString("\n"),
            listOf(lost(), lost(z), lost(own("X")), lost(HeldAccount("x", listOf("gh")))).joinToString("\n"))
        assertEquals("the sign-in that couldn't be asked is one line, the account's other one still offered", listOf("✓ x couldn't check / x from Review Lens / Sign x out of this repository", "✓ x couldn't check / x from gh / Sign x out of this repository"),
            listOf("gh", null).map { cli -> AccountRow.menuItems(InUse("github.com", "x", cli, listOf(HeldAccount("x", listOf("Review Lens", "gh"))), false, unanswered = true)).joinToString(" / ") { MenuText.plain(it.text) } })
        assertEquals("no note outside a review", null, AccountRow.menuNote(InUse("gitlab.com", "x", null, emptyList()), false, false))
        val table = listOf(true, false).flatMap { signedIn -> listOf(true, false).flatMap { holds -> listOf(null, "gh", "glab").map { cli ->
            val held = (if (holds) listOf(HeldAccount("x", listOf("gh"))) else emptyList()) + HeldAccount("z", listOf("glab"))
            "signedIn=$signedIn holds=$holds cli=$cli | " + AccountRow.menuItems(InUse("gitlab.com", "x", cli, held, signedIn)).joinToString(" / ") { MenuText.plain(it.text) + if (it.enabled) "" else " [off]" }
        } } }
        assertEquals(listOf(
            "signedIn=true holds=true cli=null | ✓ x from Review Lens / x from gh / z from glab / Sign x out of this repository",
            "signedIn=true holds=true cli=gh | ✓ x from gh / z from glab / Sign x out of this repository",
            "signedIn=true holds=true cli=glab | ✓ x from glab / x from gh / z from glab / Sign x out of this repository",
            "signedIn=true holds=false cli=null | ✓ x from Review Lens / z from glab / Sign x out of this repository",
            "signedIn=true holds=false cli=gh | ✓ x from gh / z from glab / Sign x out of this repository",
            "signedIn=true holds=false cli=glab | ✓ x from glab / z from glab / Sign x out of this repository",
            "signedIn=false holds=true cli=null | ✓ x not signed in / x from gh / z from glab / Sign x out of this repository",
            "signedIn=false holds=true cli=gh | ✓ x not signed in / z from glab / Sign x out of this repository",
            "signedIn=false holds=true cli=glab | ✓ x not signed in / x from gh / z from glab / Sign x out of this repository",
            "signedIn=false holds=false cli=null | ✓ x not signed in / z from glab / Sign x out of this repository",
            "signedIn=false holds=false cli=gh | ✓ x not signed in / z from glab / Sign x out of this repository",
            "signedIn=false holds=false cli=glab | ✓ x not signed in / z from glab / Sign x out of this repository",
        ).joinToString("\n"), table.joinToString("\n"))
    }

    @Test
    fun `a sign-in that came back as another account is still told as that account's, while the card asks about the one wanted`() {
        val heard = mutableListOf<String>()
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, l, _ -> heard += "signed in $l" }, {}, { s, l -> heard += "stored $s $l" }, onFailed = { _, _ -> })
        card.offer("github.com", "alice", ReviewUnit.PR, repository = "you/shop")
        card.javaClass.getDeclaredMethod("signedIn", String::class.java).apply { isAccessible = true }.invoke(card, "bob")
        // bob's pair was stored: the other windows' reviews going as bob hear it; this card stays on "You signed in as bob, not alice"
        assertEquals(listOf("stored github.com bob"), heard)
    }

    @Test
    fun `the lost-account card names the repository listed now, without starting over`() {
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, _, _ -> }, {}, { _, _ -> }, onFailed = { _, _ -> })
        fun words(c: java.awt.Component): List<String> = when (c) {
            is javax.swing.text.JTextComponent -> listOf(c.text)
            is javax.swing.JLabel -> listOf(c.text)
            is java.awt.Container -> c.components.flatMap(::words)
            else -> emptyList()
        }
        card.offer("github.com", "alice", ReviewUnit.PR, repository = "you/shop")
        assertEquals(true, words(card).any { "you/shop" in it })
        card.offer("github.com", "alice", ReviewUnit.PR, repository = "acme/shop")
        assertEquals(listOf(true, false), listOf(words(card).any { "acme/shop" in it }, words(card).any { "you/shop" in it }))
    }

    @Test
    fun `a card's two buttons share a line where they fit, and wrap whole where they don't`() {
        fun button() = javax.swing.JButton("b").apply { preferredSize = java.awt.Dimension(150, 28) }
        val row = io.github.vatsarishabh22.reviewlens.ui.SignInCard.buttons(button(), button())
        val card = javax.swing.JPanel(java.awt.BorderLayout()).apply { add(row, java.awt.BorderLayout.NORTH) }
        fun layAll(c: java.awt.Container) { c.doLayout(); c.components.filterIsInstance<java.awt.Container>().forEach(::layAll) }
        // the panel dragged narrower, then wide again: the second line is given its height, so no button is cut
        val seen = listOf(400, 250, 400).map { width ->
            repeat(2) { card.setSize(width, 200); row.invalidate(); layAll(card) }
            val (first, second) = row.components.toList()
            listOf(first.x, first.y == second.y, second.x + second.width <= width && second.y + second.height <= row.height)
        }
        assertEquals(listOf(listOf(0, true, true), listOf(0, false, true), listOf(0, true, true)), seen)
    }

    @Test
    fun `the row names the account in use, says when it switches, and hides with none`() {
        val row = AccountRow({ _, _ -> }, { _, _ -> }, {}, { false }, { null }) { false }
        row.show(InUse("github.com", "me", null, emptyList()))
        assertEquals(listOf(true, "Reviewing as me"), listOf(row.isVisible, row.accessibleContext.accessibleName))
        assertEquals("me", row.login)
        row.switching("other")
        assertEquals("Switching to other…", row.accessibleContext.accessibleName)
        row.switching(null)
        assertEquals("Reviewing as me", row.accessibleContext.accessibleName)
        // an answer landing while a switch checks (a list read as the old account) never ends "Switching to…"
        row.switching("other")
        row.show(InUse("github.com", "me", null, emptyList()))
        assertEquals("Switching to other…", row.accessibleContext.accessibleName)
        row.switched(InUse("github.com", "other", null, emptyList())) // the switch's own read: never the old account in between
        assertEquals("Reviewing as other", row.accessibleContext.accessibleName)
        row.switching("me")
        row.switched(null) // refused: the account it had
        assertEquals("Reviewing as other", row.accessibleContext.accessibleName)
        row.show(null)
        assertEquals(false, row.isVisible)
    }

    /** A host on [repository] answering the list as [viewer] with [open] PRs (number to head), or failing with [fails]. */
    private fun host(viewer: String?, fails: String? = null, open: Map<Int, String> = emptyMap(), repository: String = "acme/shop"): ReviewHost = object : ReviewHost {
        override fun on(repository: String) = this
        override val name = "GitHub"
        override fun openPullRequests(): OpenReviews {
            fails?.let { throw CliException(it) }
            return OpenReviews(open.map { (n, sha) -> PullRequest(n, "t", "h", sha, "main", Person("a", "A")) }, viewer)
        }
        override fun headRef(number: Int) = ""
        override val repository = repository
        override val server = "github.com"
        override fun changedFiles(from: String, to: String) = 0
        override val threads: ThreadSync? = null
        override val finish: FinishSync? = null
        override val checks: ChecksSource? = null
        override val viewed: ViewedSync? = null
    }

    /** A checkout whose origin is acme/shop on github.com, with one commit, so a list that falls back finds branches. */
    private fun checkout(): GitClient {
        val dir = Files.createTempDirectory("review-lens-switch-list")
        listOf(listOf("init", "-q"), listOf("remote", "add", "origin", "git@github.com:acme/shop.git"), listOf("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "base"))
            .forEach { check(ProcessBuilder(listOf("git") + it).directory(dir.toFile()).start().waitFor() == 0) }
        return GitClient(dir)
    }

    /** The switch's list read as [login], from [pick] (made as [login]): writes and remembers nothing. */
    private fun listedAs(pick: Pick, git: GitClient = checkout()) = ReviewTargets(git, { pick }, remember = { _, _, _ -> }, held = { _, _, _ -> emptyList() }).list()

    @Test
    fun `an account takes over only when the list read as it lists the repository as it, else the host's words say why`() {
        val git = checkout()
        fun refusal(pick: Pick) = listedAs(pick.copy(remembered = "example-login"), git).refusal("example-login")
        assertEquals(listOf(
            null,
            null,
            "GitHub read acme/shop as other, not example-login", // the card stands in for the words: the account read is named
            "Couldn't tell which account GitHub listed this repository as",
            "Could not resolve to a Repository with the name 'acme/shop'.",
            "example-login isn't signed in to your code host",
            "Update gh to 2.17 or later to reach GitHub",
        ), listOf(
            refusal(Pick(host("example-login"))),
            refusal(Pick(host("Example-Login"))),
            refusal(Pick(host("other"), signIn = "github.com")),
            refusal(Pick(host(null))),
            refusal(Pick(host(null, fails = "Could not resolve to a Repository with the name 'acme/shop'."))),
            refusal(Pick(null)),
            refusal(Pick(null, why = "Update gh to 2.17 or later to reach GitHub")),
        ))
        assertEquals("gh is signed in as other, not example-login: sign in as example-login with gh auth login", refusal(Pick(host("other"), cli = "gh")))
        assertEquals("a list that names another account is refused, whatever else it says", "GitHub read acme/shop as other, not example-login",
            Listing(emptyList(), branchesOnly = false, hostName = "GitHub", listed = "acme/shop", host = host("other"), viewer = "other").refusal("example-login"))
    }

    @Test
    fun `the row names who the list's outcome says, and offers Sign out whatever the sign-in, in every combination`() {
        val git = checkout()
        // the real merge of who holds what: gh holds alice on this server (hosts.yml); glab's account is the one its read named
        fun listed(pick: Pick, read: ReviewHost) = ReviewTargets(git, { pick.copy(host = read) }, remember = { _, _, _ -> },
            held = { _, viewer, cli -> ReviewHosts.heldOf(listOfNotNull(pick.account), if (pick.cli == "gh") listOf(HeldAccount("alice", listOf("gh"))) else emptyList(), viewer, cli) }).list()
        val picks = listOf(
            "own me" to Pick(null, account = "me", remembered = "me"),
            "gh, none remembered" to Pick(null, cli = "gh"),
            "gh as alice" to Pick(null, cli = "gh", remembered = "alice"),
            "glab as alice, unchecked" to Pick(null, cli = "glab", remembered = "alice", unchecked = true),
        )
        val reads = listOf("read as itself" to null, "read as bob" to "bob", "read names nobody" to "", "offline" to "!")
        val table = picks.flatMap { (p, pick) -> reads.map { (r, how) ->
            val viewer = when (how) { null -> pick.account ?: pick.remembered ?: "alice"; "" -> null; else -> how }
            val listing = listed(pick, host(viewer, fails = "offline".takeIf { how == "!" }))
            val row = listing.inUse?.let { u -> "${u.login}${if (u.signedIn) "" else " (not signed in)"} | " + AccountRow.menuItems(u).joinToString(" / ") { MenuText.plain(it.text) + if (it.enabled) "" else " [off]" } } ?: "no row"
            "$p, $r -> $row"
        } }
        assertEquals(listOf(
            "own me, read as itself -> me | ✓ me from Review Lens / Sign me out of this repository",
            "own me, read as bob -> me (not signed in) | ✓ me not signed in / Sign me out of this repository",
            "own me, read names nobody -> me | ✓ me from Review Lens / Sign me out of this repository",
            "own me, offline -> me | ✓ me from Review Lens / Sign me out of this repository",
            "gh, none remembered, read as itself -> alice | ✓ alice from gh / Sign alice out of this repository",
            "gh, none remembered, read as bob -> bob | ✓ bob from gh / alice from gh / Sign bob out of this repository",
            "gh, none remembered, read names nobody -> no row",
            "gh, none remembered, offline -> no row",
            "gh as alice, read as itself -> alice | ✓ alice from gh / Sign alice out of this repository",
            "gh as alice, read as bob -> alice (not signed in) | ✓ alice not signed in / bob from gh / Sign alice out of this repository",
            "gh as alice, read names nobody -> alice | ✓ alice from gh / Sign alice out of this repository",
            "gh as alice, offline -> alice | ✓ alice from gh / Sign alice out of this repository",
            "glab as alice, unchecked, read as itself -> alice | ✓ alice from glab / Sign alice out of this repository",
            "glab as alice, unchecked, read as bob -> alice (not signed in) | ✓ alice not signed in / bob from glab / Sign alice out of this repository",
            "glab as alice, unchecked, read names nobody -> alice | ✓ alice from glab / Sign alice out of this repository",
            "glab as alice, unchecked, offline -> alice | ✓ alice from glab / Sign alice out of this repository",
        ).joinToString("\n"), table.joinToString("\n"))
    }

    @Test
    fun `a list whose account can't be written down still lists, and the next list tries again`() {
        val git = checkout()
        // a folder where the file goes: the write fails, as on a full disk or a locked file
        Files.createDirectories(git.gitDir.resolve("review-lens/account.json/x"))
        val listing = ReviewTargets(git, { Pick(host("me", open = mapOf(1 to "h1"))) }, held = { _, _, _ -> emptyList() }).list()
        assertEquals(listOf(false, listOf("pr-1")), listOf(listing.branchesOnly, listing.targets.map { it.target.key }))
    }

    @Test
    fun `the heads come from the switch's own list read, keyed as the list keys its reviews`() {
        fun heads(repository: String, unit: ReviewUnit = ReviewUnit.PR) = listedAs(Pick(host("me", open = mapOf(7 to "abc"), repository = repository), unit = unit, remembered = "me")).heads
        assertEquals(mapOf("pr-7" to "abc"), heads("acme/shop"))
        assertEquals(mapOf("pr-7" to "abc"), heads("Acme/Shop"))
        assertEquals(mapOf("mr-7" to "abc"), heads("acme/shop", ReviewUnit.MR))
        assertEquals("a fork's parent: its own key, never origin's #7", mapOf(ReviewTarget.keyOf(7, "up/shop", "github.com", ReviewUnit.PR) to "abc"), heads("up/shop"))
        assertEquals("read as another account: none", emptyMap<String, String>(), listedAs(Pick(host("other", open = mapOf(7 to "abc")), remembered = "me")).heads)
    }

    @Test
    fun `the carry reaches every saved review whose scope ends at its head now, and leaves the rest`() {
        val dir = Files.createTempDirectory("review-lens-carry")
        fun git(vararg args: String) = ProcessBuilder(listOf("git", "-c", "user.name=t", "-c", "user.email=t@t", *args)).directory(dir.toFile()).start()
            .let { p -> p.inputStream.bufferedReader().readText().trim().also { check(p.waitFor() == 0) { args.toList() } } }
        git("init", "-q"); git("remote", "add", "origin", "git@github.com:acme/shop.git")
        Files.writeString(dir.resolve("a.kt"), "1"); git("add", "."); git("commit", "-qm", "base")
        val base = git("rev-parse", "HEAD")
        Files.writeString(dir.resolve("a.kt"), "2"); git("add", "."); git("commit", "-qm", "change")
        val mid = git("rev-parse", "HEAD")
        val midBlob = git("rev-parse", "HEAD:a.kt")
        Files.writeString(dir.resolve("a.kt"), "3"); git("add", "."); git("commit", "-qm", "pushed since")
        val head = git("rev-parse", "HEAD")
        val blob = git("rev-parse", "HEAD:a.kt")
        val client = GitClient(dir)
        fun save(key: String, to: String = head, from: String = base, origin: String? = "acme/shop", viewed: String = blob, remote: String? = null) = ReviewMeta.change(client, key) {
            ReviewMeta(ReviewTarget(key, key, 1, "h", "origin/main", origin = origin, remote = remote), ScopeRange(from, to), "All", mapOf("a.kt" to viewed))
        }
        save("pr-1")                                  // at the head: carried
        save("pr-2", to = mid, viewed = midBlob)      // a.kt viewed at mid, changed since (a pick, or a push): not
        save("pr-3")                                  // not in the new account's list (merged, closed): not, though its head is unknown
        save("mr-4")                                  // GitLab keeps no Viewed: nothing to queue
        save("pr-5", origin = "someone/else")         // saved on another origin: not
        Files.writeString(client.gitDir.resolve("review-lens/pr-6.json"), "{ broken")  // unreadable: skipped, the rest go on
        save("pr-7", from = "0000000000000000000000000000000000000000")             // a range git no longer has: skipped
        save("pr-8", origin = null)                   // saved before reviews named their origin: origin's, carried
        save("pr-9-0a1b2c3d", origin = "acme/lib", remote = "upstream") // on a remote of another name: its key says the repository, carried whatever origin is now
        val heads = mapOf("pr-9-0a1b2c3d" to head, "pr-1" to head, "pr-2" to head, "mr-4" to head, "pr-5" to head, "pr-6" to head, "pr-7" to head, "pr-8" to head)
        assertEquals(listOf("pr-1", "pr-8", "pr-9-0a1b2c3d"), ReviewMeta.carryAll(client, heads, "acme/shop"))
        assertEquals(mapOf("a.kt" to true), ReviewMeta.load(client, "pr-1")!!.unsent)
        assertEquals(null, ReviewMeta.load(client, "pr-2")!!.unsent)
        assertEquals("run again, nothing new is queued", emptyList<String>(), ReviewMeta.carryAll(client, heads, "acme/shop"))
    }

    @Test
    fun `the carry queues the files viewed at today's version, for a pull request only`() {
        val changes = listOf("now", "old", "dismissed", "never").map { FileChange("$it.kt", null, 'M', "${it}2", 1, 0) }
        val reviewed = mapOf("now.kt" to "now2", "old.kt" to "old1", "dismissed.kt" to DISMISSED_BLOB)
        fun meta(target: ReviewTarget, unsent: Map<String, Boolean>?) = ReviewMeta(target, ScopeRange("f", "t"), "All", reviewed, unsent = unsent)
        val pr = ReviewTarget.forPr(1, "t", "h", "origin/main", unit = ReviewUnit.PR)
        val mr = ReviewTarget.forPr(1, "t", "h", "origin/main", unit = ReviewUnit.MR)
        val branch = ReviewTarget.forBranch("origin/feature", "origin/main")
        val rows = listOf("PR" to pr, "MR" to mr, "branch" to branch).flatMap { (name, target) ->
            listOf(null, mapOf("never.kt" to false), mapOf("now.kt" to false)).map { queued -> "$name $queued -> ${meta(target, queued).carried(changes).unsent}" }
        }
        assertEquals(listOf(
            "PR null -> {now.kt=true}",
            "PR {never.kt=false} -> {never.kt=false, now.kt=true}",
            "PR {now.kt=false} -> {now.kt=true}",
            "MR null -> null",
            "MR {never.kt=false} -> {never.kt=false}",
            "MR {now.kt=false} -> {now.kt=false}",
            "branch null -> null",
            "branch {never.kt=false} -> {never.kt=false}",
            "branch {now.kt=false} -> {now.kt=false}",
        ), rows)
        val both = listOf(FileChange("a.kt", null, 'M', "a2", 1, 0), FileChange("b.kt", null, 'M', "b2", 1, 0))
        val open = ReviewMeta(pr, ScopeRange("f", "t"), "All", mapOf("a.kt" to "a2", "b.kt" to "b2"))
        assertEquals("the open review, file by file: only what the old account still has viewed on the host (b.kt changed since)",
            mapOf("a.kt" to true), open.carried(both, only = setOf("a.kt")).unsent)
        assertEquals("nothing viewed now: the file is left as it was", meta(pr, null).copy(reviewed = emptyMap()), meta(pr, null).copy(reviewed = emptyMap()).carried(changes))
    }

    @Test
    fun `a review no carry reached loses at its next load the ticks the new account never made`() {
        val change = FileChange("a.kt", null, 'M', "a2", 1, 0)
        val paused = ReviewMeta(ReviewTarget.forPr(1, "t", "h", "origin/main", unit = ReviewUnit.PR), ScopeRange("f", "t"), "All", mapOf("a.kt" to "a2"))
        assertEquals("viewed at today's version, the new account's host says unviewed", emptyMap<String, String>(),
            syncViewed(paused, mapOf("a.kt" to ViewedState.UNVIEWED), listOf(change)).reviewed)
        assertEquals("carried, it stays", mapOf("a.kt" to "a2"), syncViewed(paused.carried(listOf(change)), mapOf("a.kt" to ViewedState.UNVIEWED), listOf(change)).reviewed)
    }

    @Test
    fun `glab's token serves a review only as the remembered account, and an unanswered check is said`() {
        var n = 0 // each its own host: the last answer per host is kept, as one token is one account
        fun token(login: String?, who: (String, Int) -> String?) = runCatching { GlabToken(Machine.LOCAL, "gitlab${++n}.example.com", login, who = who, read = { "glpat-x" }, renew = {}).token(5_000) }
            .fold({ it ?: "none" }, { "said: ${it.message}" })
        assertEquals(listOf(
            "glpat-x", "glpat-x", "said: glab is signed in as bob, not alice: sign in as alice with glab auth login", "none",
            "said: Couldn't tell which account glab's token is: GitLab's answer named no account",
            "said: Couldn't tell which account glab's token is: offline",
        ), listOf(
            token(null) { _, _ -> error("a list compares the account itself: never asked") },
            token("Alice") { _, _ -> "alice" },
            token("alice") { _, _ -> "bob" },
            token("alice") { _, _ -> throw CliException("401", refused = true) },
            token("alice") { _, _ -> null },
            token("alice") { _, _ -> throw CliException("offline") },
        ))
    }

    @Test
    fun `a list's glab token is checked by its read, and a renewed one always, as a review goes on with the list's pick`() {
        var n = 100
        fun glab(checkFirst: Boolean, holds: String) = GlabToken(Machine.LOCAL, "gitlab${++n}.example.com", "alice", checkFirst, who = { _, _ -> holds }, read = { "glpat-$holds" }, renew = {})
        val bob = "glab is signed in as bob, not alice: sign in as alice with glab auth login"
        assertEquals(listOf("glpat-bob", bob, bob, "glpat-alice"), listOf(
            glab(checkFirst = false, holds = "bob").token(5_000),                 // a list's first token: its read names bob, with its words
            runCatching { glab(checkFirst = false, holds = "bob").renewed("glpat-old", 5_000) }.exceptionOrNull()?.message, // after a 401, glab now holds bob: named, never bob's in silence
            runCatching { glab(checkFirst = true, holds = "bob").token(5_000) }.exceptionOrNull()?.message, // a review's own pick: named
            glab(checkFirst = false, holds = "alice").renewed("glpat-old", 5_000),
        ))
        // the wiring: a list's pick leaves the first token to its read, a review's checks it, and a list's glab pick never serves a review
        assertEquals(listOf(false, true), listOf(true, false).map { GitLabKind.glab(Machine.LOCAL, "gitlab.example.com", "alice", list = it).checkFirst })
        assertEquals(listOf(true, false, false, false), listOf(
            Pick(host("alice"), cli = "glab", remembered = "alice") to true,
            Pick(host("alice"), cli = "glab", remembered = "alice") to false,
            Pick(host("alice"), remembered = "alice") to true, // Review Lens's own: its own store, no glab
            Pick(host("alice"), cli = "glab") to true,         // nothing remembered: any account is the one
        ).map { (p, list) -> GitLabKind.listPick(p, list).unchecked })
    }

    @Test
    fun `a review's first glab check that GitLab refuses renews once, then takes the renewed token only as the account`() {
        var n = 200
        fun tried(after: String?): Pair<String?, Int> {
            var renews = 0
            var token = "glpat-old"
            val glab = GlabToken(Machine.LOCAL, "gitlab${++n}.example.com", "alice", checkFirst = true, renew = { renews++; token = "glpat-new" }, read = { token },
                who = { t, _ -> if (t == "glpat-old" || after == null) throw CliException("401", refused = true) else after })
            return glab.token(5_000) to renews
        }
        fun run(after: String?): Pair<String?, Int> = runCatching { tried(after) }.getOrElse { it.message to 1 }
        assertEquals(listOf("glpat-new" to 1, "glab is signed in as bob, not alice: sign in as alice with glab auth login" to 1, null to 1), listOf(run("alice"), run("bob"), run(null)))
    }

    @Test
    fun `the switch queues before it writes, and a refusal moves nothing`() {
        val steps = mutableListOf<String>()
        fun run(refusal: String?) = switchSteps({ steps += "check"; refusal }, { steps += "queue" }, { steps += "write" }, { steps += "reload" })
        assertEquals(null, run(null))
        assertEquals(listOf("check", "queue", "write", "reload"), steps)
        steps.clear()
        assertEquals("GitHub answered 404", run("GitHub answered 404"))
        assertEquals(listOf("check"), steps)
        steps.clear()
        runCatching { switchSteps({ null }, { steps += "queue" }, { throw IllegalStateException("disk full") }, { steps += "reload" }) }
        assertEquals("a failed write still loads again: the carry dropped the old answer", listOf("queue", "reload"), steps)
        steps.clear()
        runCatching { switchSteps({ null }, { throw IllegalStateException("broken") }, { steps += "write" }, { steps += "reload" }) }
        assertEquals("a failed carry writes nothing and still loads again", listOf("reload"), steps)
    }

    @Test
    fun `the switch writes the account whatever was remembered, a list only while nothing is`() {
        val dir = Files.createTempDirectory("review-lens-switch")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        val file = AccountFile(GitClient(dir))
        file.rememberIfNone("github.com", "first", null)
        file.rememberIfNone("github.com", "second", null)
        assertEquals("first", file.login("github.com"))
        file.remember("github.com", "picked", "gh")
        assertEquals("picked", file.login("github.com"))
    }

    @Test
    fun `a switch keeps the pick it checked, and a pick made as another account than the file names is never used`() {
        val git = checkout()
        try {
            val checked = Pick(host("new"), unit = ReviewUnit.MR, remembered = "new")
            ReviewHosts.switchTo(git, checked)
            assertEquals("new", AccountFile(git).login("github.com"))
            assertEquals("the checked pick is kept: nothing resolved again", checked, ReviewHosts.current(git))
            ReviewHosts.switchTo(git, checked.copy(unchecked = true))
            assertEquals("the switch's list read named the account: its pick is kept as checked", false, ReviewHosts.current(git)?.unchecked)
            ReviewHosts.picked[git.root] = checked.copy(unchecked = true)
            assertEquals("a list's unchecked glab pick never serves a review", null, ReviewHosts.current(git))
            // a list already on its way stores the old account's pick after the write: it is never used
            ReviewHosts.picked[git.root] = Pick(host("old"), remembered = "old")
            assertEquals(null, ReviewHosts.current(git))
            ReviewHosts.picked[git.root] = Pick(host("NEW"), remembered = "NEW")
            assertEquals("any case", "NEW", ReviewHosts.current(git)?.remembered)
            assertEquals("a pick with no host is no account's", Pick(null, why = "x"), Pick(null, why = "x").also { ReviewHosts.picked[git.root] = it }.let { ReviewHosts.current(git) })
            val failed = runCatching { ReviewHosts.switchTo(git, Pick(null)) }
            assertEquals("no host: the switch fails, never reports done without a write", true, failed.isFailure)
        } finally { ReviewHosts.picked.remove(git.root) }
    }

    @Test
    fun `gh and glab give one outcome for every way their token can't be had`() {
        val dir = Files.createTempDirectory("review-lens-notoken")
        for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "https://example.invalid/me/shop.git"))) check(ProcessBuilder(c).directory(dir.toFile()).start().waitFor() == 0)
        val git = GitClient(dir)
        val answers: Map<String, () -> String?> = linkedMapOf(
            "no account" to { null },
            "not installed" to { throw CliException("Cannot run program \"x\": error=2") },
            "too old" to { throw CliException("unknown flag: --hostname") },
            "stuck" to { throw CliException("x didn't answer in 10 s", timedOut = true) },
            "couldn't tell" to { throw UncheckedAccount("Couldn't tell which account x's token is: offline") },
            "another account" to { throw OtherAccount("x", "carol", "octo") })
        fun source(answer: () -> String?) = object : TokenSource { override fun token(timeoutMs: Int) = answer(); override fun renewed(refused: String, timeoutMs: Int): String? = null }
        fun shown(p: Pick) = listOfNotNull("card".takeIf { p.signIn != null }, "said".takeIf { p.why != null }, p.remembered ?: "-").joinToString(" ")
        // the rule (spec/gitlab.md, Signing in, step 7): stuck is said, never the card naming a remembered account; another
        // account is said with the card where Review Lens signs in (nothing holds the account); couldn't tell is said; no
        // token at all (none, not installed, too old) is the card where Review Lens signs in, else said
        fun rule(answer: String, signsIn: Boolean, remembered: String?) = when {
            answer == "stuck" -> listOfNotNull("card".takeIf { signsIn && remembered == null }, "said", remembered ?: "-").joinToString(" ")
            answer == "couldn't tell" -> "said ${remembered ?: "-"}"
            answer == "another account" -> listOfNotNull("card".takeIf { signsIn }, "said", remembered ?: "-").joinToString(" ")
            signsIn -> "card ${remembered ?: "-"}"
            else -> "said ${remembered ?: "-"}"
        }
        val got = mutableListOf<String>(); val want = mutableListOf<String>()
        for ((answer, read) in answers) for (signsIn in listOf(true, false)) for (remembered in listOf(null, "octo")) {
            val gh = GitHubKind.connect(git, if (signsIn) "github.com" else "example.invalid", emptyList(), true, remembered, { null }, { source(read) })
            val gl = GitLabKind.connect(git, if (signsIn) "gitlab.com" else "gitlab.example.invalid", remembered, { null }, { source(read) })
            val cell = "$answer, ${if (signsIn) "signs in" else "can't"}, ${remembered ?: "none"}"
            got += "$cell: gh ${shown(gh)} | glab ${shown(gl)}"
            want += "$cell: gh ${rule(answer, signsIn, remembered)} | glab ${rule(answer, signsIn, remembered)}"
        }
        assertEquals(want.joinToString("\n"), got.joinToString("\n"))
    }

    @Test
    fun `a switch in a review reads the review's own repository as the new account when the list read another`() {
        val dir = Files.createTempDirectory("review-lens-sees")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        val git = GitClient(dir)
        val parent = ReviewTarget("acme/shop#9", "#9", 9, "h", "main", repo = "acme/shop")
        fun on(read: ReviewHost) = object : ReviewHost by host("bob", repository = "me/shop") { override fun on(repository: String) = read }
        assertEquals(listOf(
            null,                                                      // the list read the review's repository: no second read
            null,                                                      // the parent read as bob
            "GitHub didn't show acme/shop to bob: GitHub answered 404", // bob can't see the parent: nothing moves
            "GitHub read acme/shop as carol, not bob",
        ), listOf(
            seesReview(git, on(host("bob")), parent, "acme/shop", "bob"),
            seesReview(git, on(host("bob")), parent, "me/shop", "bob"),
            seesReview(git, on(host("bob", fails = "GitHub answered 404")), parent, "me/shop", "bob"),
            seesReview(git, on(host("carol")), parent, "me/shop", "bob"),
        ))
    }

    @Test
    fun `a refusal names the account a list was read as, and a refused token's row is signed out`() {
        val dir = Files.createTempDirectory("review-lens-named")
        check(ProcessBuilder("git", "init", "-q").directory(dir.toFile()).start().waitFor() == 0)
        val git = GitClient(dir)
        // glab holds carol, on gitlab.com: the card shows, and the refusal still names carol
        val asCarol = ReviewTargets(git, { Pick(host("carol"), signIn = "gitlab.com", cli = "glab", remembered = "bob") }, held = { _, _, _ -> emptyList() }).list()
        assertEquals("GitHub read acme/shop as carol, not bob", asCarol.refusal("bob"))
        fun failed(refused: Boolean) = ReviewTargets(git, { Pick(object : ReviewHost by host(null) { override fun openPullRequests(): OpenReviews = throw CliException("no", refused = refused) }, cli = "gh", remembered = "alice") },
            held = { _, _, _ -> emptyList() }).list().inUse?.signedIn
        assertEquals("a 401 says signed out; no answer says nothing", listOf(false, true), listOf(failed(true), failed(false)))
    }
}
