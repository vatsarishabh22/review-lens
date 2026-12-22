package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.services.HostViewed
import io.github.vatsarishabh22.reviewlens.services.ReviewService
import io.github.vatsarishabh22.reviewlens.ui.AccountRow
import io.github.vatsarishabh22.reviewlens.ui.ChangedFilesView.Companion.waitLine
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

/** A lost sign-in mid-review (spec/gitlab.md, step 7): the ticks wait, nothing goes out on the refused token, and signing in again sends them. */
class LostSignInTest {
    private val git = GitClient(Files.createTempDirectory("review-lens-lost").also { dir ->
        listOf(listOf("init", "-q"), listOf("remote", "add", "origin", "git@github.com:acme/shop.git"))
            .forEach { check(ProcessBuilder(listOf("git") + it).directory(dir.toFile()).start().waitFor() == 0) }
    })
    private val me = InUse("github.com", "me", null, emptyList(), signedIn = false)
    private val pr = ReviewMeta(ReviewTarget.forPr(1, "t", "h", "origin/main", unit = ReviewUnit.PR), ScopeRange("f", "t"), "All", emptyMap())
    private val a = FileChange("a.kt", null, 'M', "a2", 1, 0)

    private fun host(viewed: ViewedSync): ReviewHost = object : ReviewHost {
        override fun on(repository: String): ReviewHost = this
        override val name = "GitHub"
        override fun openPullRequests() = OpenReviews(emptyList())
        override fun headRef(number: Int) = ""
        override val repository = "acme/shop"
        override val server = "github.com"
        override fun changedFiles(from: String, to: String) = 0
        override val threads: ThreadSync? = null
        override val finish: FinishSync? = null
        override val checks: ChecksSource? = null
        override val viewed = viewed
    }

    private val sameHost = host(object : ViewedSync {
        override fun viewedStates(number: Int) = ViewedStates("", emptyMap())
        override fun setViewed(reviewId: String, ticks: Map<String, Boolean>) = Unit })

    @Test
    fun `a send refused (401) drops its own answer and loads the review again, with no balloon, and another failure is said`() {
        for (refused in listOf(true, false)) {
            val warned = mutableListOf<String>()
            var reloads = 0
            val sent = mutableListOf<String>()
            var fail = false
            val sync = object : ViewedSync {
                override fun viewedStates(number: Int) = ViewedStates("PR_1", mapOf("a.kt" to ViewedState.UNVIEWED))
                override fun setViewed(reviewId: String, ticks: Map<String, Boolean>) { sent += "$ticks"; if (fail) throw CliException("Bad credentials", refused = refused) }
            }
            val viewed = HostViewed({ it() }, { t, _ -> warned += t }, onRefused = { reloads++ })
            viewed.adopt(viewed.answer(git, pr, listOf(a), Pick(host(sync))).second, fresh = false)
            fail = true
            var took: Map<String, Boolean>? = mapOf()
            viewed.send(mapOf("a.kt" to true)) { took = it }
            viewed.send(mapOf("a.kt" to false)) {}
            // refused: the next tick goes nowhere on the dead token, it waits for the load the review owes
            assertEquals("refused=$refused", if (refused) listOf(1, emptyList<String>(), listOf("{a.kt=true}"), null) else listOf(0, listOf("GitHub didn't take your viewed ticks"), listOf("{a.kt=true}", "{a.kt=false}"), null),
                listOf(reloads, warned, sent, took))
        }
    }

    @Test
    fun `a load's Viewed read refused (401) is the only answer that picks again`() {
        val refusedView = HostViewed.View(null, null, HostViewed.Status.FAILED, HostViewed.Failure("GitHub", CliException("Bad credentials", refused = true)))
        val offline = HostViewed.View(null, null, HostViewed.Status.FAILED, HostViewed.Failure("GitHub", CliException("Can't reach github.com", unsent = true)))
        val answered = HostViewed.View(null, emptySet(), HostViewed.Status.HOST)
        val rows = listOf("refused" to refusedView, "offline" to offline, "answered" to answered, "no review" to null).map { (v, view) -> "$v -> ${ReviewService.refused(view)}" }
        assertEquals(listOf("refused -> true", "offline -> false", "answered -> false", "no review -> false"), rows)
    }

    @Test
    fun `a load whose failure was the sign-in lost keeps no balloon, and any other failure keeps it`() {
        val failed = HostViewed.View(null, null, HostViewed.Status.FAILED, HostViewed.Failure("GitHub", CliException("Bad credentials")))
        val answered = HostViewed.View(null, emptySet(), HostViewed.Status.HOST)
        val rows = listOf("failed" to failed, "answered" to answered).flatMap { (v, view) -> listOf(null, me).map { lost ->
            val kept = ReviewService.heard(view, lost)
            "$v, ${if (lost == null) "signed in" else "lost"} -> ${kept.status} ${if (kept.failure == null) "no balloon" else "balloon"}"
        } }
        assertEquals(listOf("failed, signed in -> FAILED balloon", "failed, lost -> LOCAL no balloon", "answered, signed in -> HOST no balloon", "answered, lost -> HOST no balloon"), rows)
    }

    @Test
    fun `after a Sign out outside a review the list goes on as a tool's same login only when it read the list as that login`() {
        fun l(card: String?, signedIn: Boolean, cli: String?, login: String, hosted: Boolean = true, remembered: String? = login.takeIf { card != null }) = io.github.vatsarishabh22.reviewlens.services.Listing(emptyList(), false, "GitHub",
            signIn = card, remembered = remembered, host = sameHost.takeIf { hosted }, inUse = InUse("github.com", login, cli, emptyList(), signedIn))
        // three outcomes: another tool's same login goes on (its words), the card names it (forgotten here), neither (forgets nothing)
        val lists = listOf("gh read it as Me" to l(null, true, "gh", "Me"), "own" to l(null, true, null, "me"), "read named another" to l(null, false, "gh", "me"),
            "card for me" to l("github.com", false, "gh", "me", hosted = false), "card for other" to l("github.com", false, "gh", "other", hosted = false),
            "gh read it as other" to l(null, true, "gh", "other"), "gh didn't answer, me remembered" to l(null, false, "gh", "me", hosted = false, remembered = "me"))
        assertEquals(listOf("gh read it as Me -> goes on as gh", "own -> neither", "read named another -> neither", "card for me -> forgotten here", "card for other -> neither",
            "gh read it as other -> neither", "gh didn't answer, me remembered -> neither"),
            lists.map { (k, l) -> "$k -> ${l.goesOnAs("me")?.let { "goes on as $it" } ?: if (l.cardFor("me")) "forgotten here" else "neither"}" })
    }

    @Test
    fun `after a load the review is lost as the pick says, yours only when you just signed it out, and a branch never`() {
        val other = me.copy(login = "other")
        val befores = listOf("none" to null, "me elsewhere" to ReviewService.Lost(me, false), "me yours" to ReviewService.Lost(me, true), "other elsewhere" to ReviewService.Lost(other, false))
        // the review (null: none; false: a branch; true: a pull or merge request) and what the pick made after the load found
        val loads = listOf("no review" to Triple(null, null, false), "branch, pick lost me" to Triple(false, me, false),
            "review, pick lost me" to Triple(true, me, false), "review, pick has a host" to Triple(true, null, true), "review, couldn't tell" to Triple(true, null, false))
        fun show(l: ReviewService.Lost?) = l?.let { "${it.login}${if (it.byYou) " yours" else ""}" } ?: "-"
        val rows = befores.flatMap { (b, before) -> loads.flatMap { (v, load) -> listOf(null, "me").map { out ->
            val (kept, said) = ReviewService.lostAfterLoad(before, load.first, load.second, load.third, out)
            "$b, $v${out?.let { ", you signed out $it" }.orEmpty()} -> ${show(kept)}, say ${show(said)}"
        } } }
        assertEquals(listOf(
            "none, no review -> -, say -",
            "none, no review, you signed out me -> -, say -",
            "none, branch, pick lost me -> -, say -",
            "none, branch, pick lost me, you signed out me -> -, say -",
            "none, review, pick lost me -> me, say me",
            "none, review, pick lost me, you signed out me -> me yours, say me yours",
            "none, review, pick has a host -> -, say -",
            "none, review, pick has a host, you signed out me -> -, say -",
            "none, review, couldn't tell -> -, say -",
            "none, review, couldn't tell, you signed out me -> -, say -",
            "me elsewhere, no review -> -, say -",
            "me elsewhere, no review, you signed out me -> -, say -",
            "me elsewhere, branch, pick lost me -> -, say -",
            "me elsewhere, branch, pick lost me, you signed out me -> -, say -",
            "me elsewhere, review, pick lost me -> me, say -",
            "me elsewhere, review, pick lost me, you signed out me -> me yours, say -",
            "me elsewhere, review, pick has a host -> -, say -",
            "me elsewhere, review, pick has a host, you signed out me -> -, say -",
            "me elsewhere, review, couldn't tell -> me, say -",
            "me elsewhere, review, couldn't tell, you signed out me -> me, say -",
            "me yours, no review -> -, say -",
            "me yours, no review, you signed out me -> -, say -",
            "me yours, branch, pick lost me -> -, say -",
            "me yours, branch, pick lost me, you signed out me -> -, say -",
            "me yours, review, pick lost me -> me yours, say -",
            "me yours, review, pick lost me, you signed out me -> me yours, say -",
            "me yours, review, pick has a host -> -, say -",
            "me yours, review, pick has a host, you signed out me -> -, say -",
            "me yours, review, couldn't tell -> me yours, say -",
            "me yours, review, couldn't tell, you signed out me -> me yours, say -",
            "other elsewhere, no review -> -, say -",
            "other elsewhere, no review, you signed out me -> -, say -",
            "other elsewhere, branch, pick lost me -> -, say -",
            "other elsewhere, branch, pick lost me, you signed out me -> -, say -",
            "other elsewhere, review, pick lost me -> me, say me",
            "other elsewhere, review, pick lost me, you signed out me -> me yours, say me yours",
            "other elsewhere, review, pick has a host -> -, say -",
            "other elsewhere, review, pick has a host, you signed out me -> -, say -",
            "other elsewhere, review, couldn't tell -> other, say -",
            "other elsewhere, review, couldn't tell, you signed out me -> other, say -",
        ).joinToString("\n"), rows.joinToString("\n"))
    }

    @Test
    fun `a sign-in the browser approved as another account asks, case aside, and one nobody was asked for goes on`() {
        val rows = listOf(null, "me", "ME", "other").map { wanted -> "asked ${wanted ?: "none"}, got me -> ${io.github.vatsarishabh22.reviewlens.ui.SignInCard.mismatched(wanted, "me") ?: "goes on"}" }
        assertEquals(listOf("asked none, got me -> goes on", "asked me, got me -> goes on", "asked ME, got me -> goes on", "asked other, got me -> other"), rows)
    }

    @Test
    fun `the list draws the row or the sign-in card, never both`() {
        // and no row with no host: a server Review Lens can't sign in to, a CLI that didn't answer (the list's words say why)
        fun row(card: String?, hosted: Boolean) = io.github.vatsarishabh22.reviewlens.services.Listing(emptyList(), true, "GitHub", signIn = card, inUse = me, host = sameHost.takeIf { hosted }).row?.login
        assertEquals(listOf(null, "me", null, null), listOf(row("github.com", true), row(null, true), row(null, false), row("github.com", false)))
    }

    @Test
    fun `the sync line counts the ticks that wait`() {
        assertEquals(listOf("Ticks wait for me", "1 tick waits for me", "3 ticks wait for me"), listOf(0, 1, 3).map { waitLine(it, "me") })
    }

    @Test
    fun `the row says the account isn't signed in only when the review lost it, and names it otherwise`() {
        for (reviewing in listOf(true, false)) {
            // lost only in a review whose sign-in is lost; a branch review with nothing signed in is no loss
            val row = AccountRow({ _, _ -> }, {}, {}, { true }) { reviewing }
            row.show(me)
            assertEquals(if (reviewing) "me isn't signed in · choose" else "Reviewing as me", row.accessibleContext.accessibleName)
            row.show(me.copy(signedIn = true))
            assertEquals("Reviewing as me", row.accessibleContext.accessibleName)
        }
    }

    @Test
    fun `your Sign out forgets the repository's account only when it names that one`() {
        val file = AccountFile(git)
        file.remember("github.com", "Me")
        assertEquals(listOf(false, false, "Me"), listOf(file.forget("github.com", "other"), file.forget("gitlab.com", "me"), file.login("github.com")))
        assertEquals(listOf(true, null, false), listOf(file.forget("github.com", "me"), file.login("github.com"), file.forget("github.com", "me")))
    }

    @Test
    fun `a sign-in change forgets every pick naming that account on that server, and no other`() {
        val names = listOf("own me", "own me other server", "gh as me", "gh stands in for me", "lost as me", "own other").associateWith { Files.createTempDirectory("rl-pick") }
        fun h(server: String) = object : ReviewHost by sameHost { override val server = server }
        val picks = mapOf("own me" to Pick(h("github.com"), account = "me"), "own me other server" to Pick(h("ghe.acme.com"), account = "me"),
            "gh as me" to Pick(h("github.com"), cli = "gh", remembered = "Me"), "gh stands in for me" to Pick(h("github.com"), cli = "gh", standsIn = "me"),
            "lost as me" to Pick(null, signIn = "github.com", remembered = "me", server = "github.com"), "own other" to Pick(h("github.com"), account = "other"))
        picks.forEach { (k, p) -> ReviewHosts.picked[names.getValue(k)] = p }
        try {
            assertEquals(setOf("own me", "gh as me", "gh stands in for me", "lost as me"), ReviewHosts.forgetPicksNaming("github.com", "ME").map { r -> names.entries.first { it.value == r }.key }.toSet())
            assertEquals(listOf("own me other server", "own other"), picks.keys.filter { ReviewHosts.picked[names.getValue(it)] == picks.getValue(it) })
        } finally { names.values.forEach { ReviewHosts.picked.remove(it) } }
    }

    @Test
    fun `the notices after a sign-in change say what the load found, a review a Finish ended included`() {
        val out = listOf("gh" to true, "gh" to false, null to true, null to false).map { (tool, reviewing) ->
            "${tool ?: "no tool"}, ${if (reviewing) "review" else "no review"} -> ${io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.signedOutLines("me", tool, reviewing).second}" }
        assertEquals(listOf("gh, review -> gh is signed in as me too, so nothing else changes.", "gh, no review -> gh is signed in as me too, so nothing else changes.",
            "no tool, review -> The review keeps going: ticks wait until you sign in again or pick another account in the account row.",
            "no tool, no review -> In every repository. This one picks its account again."), out)
        // a merge request's ticks never go to GitLab: nothing waits, so nothing says it does
        assertEquals("The review keeps going; ticks stay on this laptop.", io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.signedOutLines("me", null, true, viewedOnHost = false).second)
        assertEquals(listOf("Keep reading and ticking: ticks wait. The account row asks when you want to send.", "Keep reading and ticking: ticks stay on this laptop. The account row signs you in again."),
            listOf(true, false).map(ReviewService::lostLine))
        val inLines = listOf(true, false).flatMap { reviewing -> listOf(false, true).flatMap { lost -> listOf(0, 1, 2).map { w ->
            "${if (reviewing) "review" else "no review"}, ${if (lost) "lost" else "going"}, $w -> ${io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.signedInLine(reviewing, lost, w)}" } } }
        assertEquals(listOf("review, going, 0 -> The review goes on.", "review, going, 1 -> The review goes on: 1 tick that waited is being sent.",
            "review, going, 2 -> The review goes on: 2 ticks that waited are being sent.") + listOf("review, lost", "no review, going", "no review, lost").flatMap { k -> (0..2).map { "$k, $it -> Kept in your IDE's password store." } }, inLines)
    }


    @Test
    fun `a review's end expires only the notices offering its Exit or Finish, or about the review under way`() {
        fun note(group: String, vararg actions: com.intellij.openapi.actionSystem.AnAction) =
            com.intellij.notification.Notification(group, "t", "c", com.intellij.notification.NotificationType.INFORMATION).apply { actions.forEach(::addAction) }
        val other = object : com.intellij.openapi.actionSystem.AnAction() { override fun actionPerformed(e: com.intellij.openapi.actionSystem.AnActionEvent) = Unit }
        val rows = listOf(
            "Reviewing… (Exit)" to note(io.github.vatsarishabh22.reviewlens.services.TITLE, io.github.vatsarishabh22.reviewlens.ui.ExitReviewAction()),
            "All files viewed (Finish)" to note(io.github.vatsarishabh22.reviewlens.services.TITLE, io.github.vatsarishabh22.reviewlens.ui.FinishReviewAction()),
            "Signed out / handover / signed in" to note(io.github.vatsarishabh22.reviewlens.services.TITLE),
            "Review next (other action)" to note(io.github.vatsarishabh22.reviewlens.services.TITLE, other),
            "another plugin's Exit" to note("Other", io.github.vatsarishabh22.reviewlens.ui.ExitReviewAction()),
            "Checking your sign-in… (a refused click)" to io.github.vatsarishabh22.reviewlens.services.busyNotice(ReviewService.Ending.SIGN_IN, "Finish review"),
            "Can't reach GitHub" to io.github.vatsarishabh22.reviewlens.services.ReviewNotice("Can't reach GitHub right now", "sent when GitHub is back", com.intellij.notification.NotificationType.WARNING),
        ).map { (name, n) -> "$name -> ${if (io.github.vatsarishabh22.reviewlens.ui.endsWithReview(n)) "expires" else "stays"}" }
        assertEquals(listOf("Reviewing… (Exit) -> expires", "All files viewed (Finish) -> expires", "Signed out / handover / signed in -> stays",
            "Review next (other action) -> stays", "another plugin's Exit -> stays", "Checking your sign-in… (a refused click) -> expires", "Can't reach GitHub -> expires"), rows)
    }

    @Test fun `a greyed button says what holds the review`() = assertEquals(listOf(null, "Loading… Exit is back once that's done.", "Switching… Exit is back once that's done.",
        "Posting…", "Exiting…", "Switching account… Exit is back once that's done.", "Checking your sign-in… Exit is back once that's done."),
        (listOf(null) + ReviewService.Ending.entries).map { io.github.vatsarishabh22.reviewlens.services.greyedBy(it, "Exit") })
    @Test
    fun `a forgotten GitLab pick keeps its words, so the panel never says pull requests while it picks again`() {
        val git = GitClient(Files.createTempDirectory("rl-words"))
        ReviewHosts.picked[git.root] = Pick(null, signIn = "gitlab.com", account = "alice", server = "gitlab.com", unit = ReviewUnit.MR, name = "GitLab")
        try {
            ReviewHosts.forgetPicksNaming("gitlab.com", "alice")
            val left = ReviewHosts.picked[git.root]
            assertEquals(listOf(ReviewUnit.MR, "GitLab", false, false), listOf(ReviewHosts.unitOf(git), ReviewHosts.nameOf(git),
                left?.let { ReviewHosts.lostOf(it) != null }, left?.let { ReviewHosts.names(it, "gitlab.com", "alice") }))
        } finally { ReviewHosts.picked.remove(git.root) }
    }
    @Test
    fun `a remembered account is kept, one written where nothing was, and gh is then asked for it by name`() {
        // which reviews a Sign out remembers for is ReviewService.signedOut's (LostRaceTest); here what remembering writes
        fun repo(remembered: String? = null) = Files.createTempDirectory("rl-remember").also { d ->
            check(ProcessBuilder("git", "init", "-q").directory(d.toFile()).start().waitFor() == 0)
            remembered?.let { AccountFile(GitClient(d)).remember("github.com", it) } }
        val rows = mapOf("nothing remembered" to repo(), "bob remembered" to repo("bob"))
        rows.values.forEach { ReviewHosts.remember(GitClient(it), "github.com", "alice") }
        assertEquals(listOf("nothing remembered -> alice", "bob remembered -> bob"), rows.map { (k, d) -> "$k -> ${AccountFile(GitClient(d)).login("github.com")}" })
        // the pick made next asks gh for alice by name, never for whoever gh holds
        val asked = mutableListOf<String?>()
        val cli = { login: String? -> asked += login; object : TokenSource { override fun token(timeoutMs: Int) = "tok"; override fun renewed(refused: String, timeoutMs: Int) = null } }
        val git = GitClient(rows.getValue("nothing remembered"))
        io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(git, "github.com", listOf(Remote("origin", "git@github.com:me/shop.git")), false,
            AccountFile(git).login("github.com"), { null }, cli)
        assertEquals(listOf<String?>("alice"), asked)
    }
    @Test
    fun `a review on GitLab whose glab holds another account loses the sign-in, naming who glab holds`() {
        val dir = Files.createTempDirectory("rl-gl")
        for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "git@gitlab.com:me/shop.git"))) check(ProcessBuilder(c).directory(dir.toFile()).start().waitFor() == 0)
        val p = io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(GitClient(dir), "gitlab.com", "alice", { null }, cli = { login ->
            io.github.vatsarishabh22.reviewlens.host.gitlab.GlabToken("gitlab.com", login, who = { _, _ -> "bob" }, read = { "glpat-bob" }, renew = {}) }).copy(server = "gitlab.com")
        assertEquals(listOf("alice", "glab is signed in as bob, not alice: sign in as alice with glab auth login"), listOf(ReviewHosts.lostOf(p)?.login, p.why))
    }
    @Test
    fun `a gh that didn't answer whose token it holds is said as couldn't check, never not signed in or lost, while one holding none is not signed in`() {
        val dir = Files.createTempDirectory("rl-unanswered")
        for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "git@github.com:me/shop.git"))) check(ProcessBuilder(c).directory(dir.toFile()).start().waitFor() == 0)
        fun gh(fail: Exception?) = { _: String? -> object : TokenSource {
            override fun token(timeoutMs: Int): String? = fail?.let { throw it }
            override fun renewed(refused: String, timeoutMs: Int): String? = null } }
        val rows = mapOf("timed out" to CliException("gh didn't answer in 10 s", timedOut = true), "couldn't tell" to UncheckedAccount("couldn't tell whose"), "no token" to null).map { (k, e) ->
            // a company server: no card, so holding no token reads "not signed in"
            val p = io.github.vatsarishabh22.reviewlens.host.github.GitHubKind.connect(GitClient(dir), "ghe.example.com", listOf(Remote("origin", "git@ghe.example.com:me/shop.git")), false,
                "me", { null }, gh(e)).copy(server = "ghe.example.com")
            val now = p.inUse(emptyList())!!
            "$k -> lost=${ReviewHosts.lostOf(p) != null} | ${MenuText.plain(AccountRow.menuItems(now).first().text)}"
        }
        assertEquals(listOf("timed out -> lost=false | ✓ me couldn't check", "couldn't tell -> lost=false | ✓ me couldn't check", "no token -> lost=false | ✓ me not signed in"), rows)
        // glab the same: a token GitLab couldn't say whose is no loss either
        val gl = io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind.connect(GitClient(dir), "gitlab.example.com", "me", { null }, gh(UncheckedAccount("couldn't tell whose")))
            .copy(server = "gitlab.example.com")
        assertEquals("lost=false | ✓ me couldn't check", "lost=${ReviewHosts.lostOf(gl) != null} | ${MenuText.plain(AccountRow.menuItems(gl.inUse(emptyList())!!).first().text)}")
    }
    @Test
    fun `a run of the owed loads loads the review unless nothing is owed, or only calls asked while the held pick still works`() {
        // nothing owed: a second claim after another run took both loads; an empty list counts as only calls' asks
        val rows = mapOf("nothing owed, the pick lost" to Triple(0, true, false), "nothing owed, the pick working" to Triple(0, true, true),
            "a sign-in change" to Triple(1, false, true), "a call's ask, the pick working" to Triple(1, true, true), "a call's ask, the pick no longer working" to Triple(1, true, false))
        assertEquals(listOf("nothing owed, the pick lost -> false", "nothing owed, the pick working -> false", "a sign-in change -> true",
            "a call's ask, the pick working -> false", "a call's ask, the pick no longer working -> true"),
            rows.map { (k, v) -> "$k -> ${ReviewService.runsLoad(v.first, v.second, v.third)}" })
    }
    @Test
    fun `a tick that waits for a lost account asks once whether it works again, never while an ask is out`() {
        val lostMe = ReviewService.Lost(InUse("github.com", "me", "gh", emptyList(), signedIn = false), byYou = false)
        val tick = mapOf("a.kt" to true)
        val rows = mapOf("lost, a tick" to Triple(lostMe, tick, false), "lost, an ask out" to Triple(lostMe, tick, true),
            "lost, nothing sendable (a merge request)" to Triple(lostMe, emptyMap(), false), "signed in" to Triple(null, tick, false))
        assertEquals(listOf("lost, a tick -> true", "lost, an ask out -> false", "lost, nothing sendable (a merge request) -> false", "signed in -> false"),
            rows.map { (k, v) -> "$k -> ${ReviewService.asksIfBack(v.first, v.second, v.third)}" })
        // a held pick the host refused (a load that ended on a 401) asks the same way, signed in or not
        assertEquals("refused, a tick -> true, refused, an ask out -> false",
            "refused, a tick -> ${ReviewService.asksIfBack(null, tick, false, refused = true)}, refused, an ask out -> ${ReviewService.asksIfBack(null, tick, true, refused = true)}")
    }
    @Test
    fun `Exit forgets your signed-out account only while a pick made now finds it lost`() {
        val rows = mapOf("still lost" to Pick(null, signIn = "github.com", remembered = "me", server = "github.com"),
            "gh signed in as it since" to Pick(sameHost, cli = "gh", remembered = "me", server = "github.com"),
            "gh couldn't be asked" to Pick(null, signIn = "github.com", remembered = "me", server = "github.com", unanswered = true),
            "lost as another" to Pick(null, signIn = "github.com", remembered = "other", server = "github.com"), "no pick" to null)
        assertEquals(listOf("still lost -> me", "gh signed in as it since -> null", "gh couldn't be asked -> null", "lost as another -> null", "no pick -> null"),
            rows.map { (k, p) -> "$k -> ${ReviewService.forgets("ME", p)?.login}" })
    }
    @Test
    fun `signing in again says the waited ticks sent only when the load took the host's answer`() {
        assertEquals(listOf(3, 0, 0), HostViewed.Status.entries.map { ReviewService.sentAfter(3, it) })
        assertEquals("The review goes on.", io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.signedInLine(true, false, ReviewService.sentAfter(3, HostViewed.Status.FAILED)))
    }
}
