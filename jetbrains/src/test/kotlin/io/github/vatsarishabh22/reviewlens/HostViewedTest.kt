package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.host.noHost
import io.github.vatsarishabh22.reviewlens.services.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** The review's Viewed ticks on the host: folded in at load, sent as they are made, each batch in one call, and a failure said once. The merge rules are spec/cases/viewed-*.json. */
class HostViewedTest {
    // a checkout whose origin names a repository: a review on origin's own PR names that one (ReviewHosts.onRepositoryOf)
    private val git = GitClient(Files.createTempDirectory("review-lens-viewed").also { dir ->
        listOf(listOf("init", "-q"), listOf("remote", "add", "origin", "git@github.com:acme/shop.git"))
            .forEach { check(ProcessBuilder(listOf("git") + it).directory(dir.toFile()).start().waitFor() == 0) }
    })
    private val warned = mutableListOf<String>()
    private val sent = mutableListOf<String>()
    private var answer: ViewedStates? = ViewedStates("PR_1", mapOf("a.kt" to ViewedState.VIEWED, "b.kt" to ViewedState.UNVIEWED))
    private var takes = true

    private val viewedSync = object : ViewedSync {
        override fun viewedStates(number: Int) = answer ?: throw CliException("offline", unsent = true)
        override fun setViewed(reviewId: String, ticks: Map<String, Boolean>) { sent += "$reviewId $ticks"; if (!takes) throw CliException("offline", unsent = true) }
    }
    /** The repositories a review asked its host for (`on`), whatever the list showed. */
    private val asked = mutableListOf<String>()
    private fun host(viewed: ViewedSync?): ReviewHost = object : ReviewHost {
        override fun on(repository: String): ReviewHost = also { asked += repository }
        override val name = "TestHost"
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

    @Test
    fun `a review's Viewed is read on its own repository whatever the list shows`() {
        val viewed = synced(host(viewedSync)) // the list's host names acme/shop
        viewed.fold(git, pr.copy(target = pr.target.copy(repo = "me/shop")), listOf(a, b))
        assertEquals(listOf("me/shop"), asked)
        assertEquals(HostViewed.Status.HOST, viewed.status)
        assertEquals(emptyList<String>(), warned)
    }

    @Test
    fun `what changed since you viewed it is the host's own ticks to say, and one that keeps none can't`() {
        fun since(viewed: ViewedSync?) = host(viewed).viewedSince(1, "h2", listOf(a, b), listOf(a))
        assertEquals(answer!!.files, since(viewedSync)); assertEquals(emptyMap<String, ViewedState>(), since(null))
    }

    /** A tick goes where the load read the review, never to the account's pick, which names the listed repository. */
    @Test
    fun `a review's ticks go to its own repository whatever the list shows`() {
        val own = mutableListOf<String>()
        val onItsRepository = object : ViewedSync by viewedSync { override fun setViewed(reviewId: String, ticks: Map<String, Boolean>) { own += "$reviewId $ticks" } }
        val listed = object : ReviewHost by host(viewedSync) { override fun on(repository: String) = host(onItsRepository).also { asked += repository } }
        val viewed = synced(listed)
        viewed.fold(git, pr.copy(target = pr.target.copy(repo = "me/shop")), listOf(a, b))
        viewed.send(mapOf("a.kt" to true)) {}
        assertEquals(listOf("PR_1 {a.kt=true}") to emptyList<String>(), own to sent)
    }

    @Test
    fun `a review whose repository the host can't name loads with the sync failed, never on the listed repository`() {
        val viewed = synced(object : ReviewHost by host(viewedSync) { override fun on(repository: String): ReviewHost = throw CliException("$repository isn't a GitHub repository") })
        viewed.fold(git, pr.copy(target = pr.target.copy(repo = "group/sub/app")), listOf(a, b))
        assertEquals(HostViewed.Status.FAILED, viewed.status)
        viewed.send(mapOf("a.kt" to true)) {}
        assertEquals("no tick reached any repository", emptyList<String>(), sent)
    }

    /** A tick refused (401) after a newer load adopted its own answer drops nothing of it: compare-and-drop under the answer's lock. */
    @Test
    fun `a refused tick's drop leaves a newer load's answer whole`() {
        val viewed = synced(host(viewedSync))
        val first = HostViewed.Synced("PR_1", viewedSync, "TestHost")
        val second = HostViewed.Synced("PR_1", viewedSync, "TestHost")
        viewed.adopt(HostViewed.View(first, setOf("a.kt"), HostViewed.Status.HOST), fresh = false)
        viewed.adopt(HostViewed.View(second, setOf("a.kt"), HostViewed.Status.HOST), fresh = false) // a load since the tick went out
        assertFalse("a replaced answer drops nothing", viewed.dropIf(first))
        assertEquals(listOf(HostViewed.Status.HOST, false), listOf(viewed.status, second.dropped))
        assertTrue("the answer still adopted drops", viewed.dropIf(second))
        assertEquals(HostViewed.Status.LOCAL, viewed.status)
    }

    /** A refusal is said with its reason (trying again won't help); a host that can't be reached promises the ticks for later. */
    @Test
    fun `a refused sync says GitHub's reason, an unreachable one says the ticks go later`() {
        val said = mutableListOf<String>()
        fun failing(e: CliException) = viewedOn(review(host(object : ViewedSync by viewedSync { override fun viewedStates(number: Int) = throw e })), { it() }, { t, x -> said += "$t | $x" })
            .fold(git, pr, listOf(a, b))
        failing(CliException("Could not resolve to a repository with the name 'acme/shop'."))
        failing(CliException("Can't reach github.com", unsent = true))
        failing(CliException("GitHub didn't answer in 20 s", timedOut = true))
        failing(noHost("Update gh to 2.17 or later to reach GitHub"))
        viewedOn(review(host(object : ViewedSync by viewedSync { override fun viewedStates(number: Int) = throw IllegalArgumentException("GitHub did not return this pull request") })),
            { it() }, { t, x -> said += "$t | $x" }).fold(git, pr, listOf(a, b))
        assertEquals(listOf("your code host didn't take your viewed ticks | Could not resolve to a repository with the name 'acme/shop'. They are kept on this laptop.",
            "Can't reach your code host right now | Can't reach github.com. Your viewed ticks are kept on this laptop and sent when your code host is back.",
            "Can't reach your code host right now | Your viewed ticks are kept on this laptop and sent when your code host is back.",
            "Can't reach your code host right now | Update gh to 2.17 or later to reach GitHub. Your viewed ticks are kept on this laptop and sent when your code host is back.",
            "your code host didn't take your viewed ticks | GitHub did not return this pull request. They are kept on this laptop."), said)
    }

    /** A load that is the newest: what the host said is kept at once. */
    private fun HostViewed.fold(git: GitClient, meta: ReviewMeta, changes: List<FileChange>) = answer(git, meta, changes).let { (folded, view) -> adopt(view, fresh = false); folded }

    private fun synced(host: ReviewHost?) = viewedOn(review(host), { it() }, { title, _ -> warned += title })
    /** Calls held back until the test lets them go, as a slow host keeps them. */
    private val held = mutableListOf<() -> Unit>()
    private var now = 0L
    private fun slow(host: ReviewHost?) = viewedOn(review(host), { held += it }, { title, _ -> warned += title }, { now })
    /** The review's host, as its load picked it: [host], or none signed in. */
    private fun review(host: ReviewHost?): Pick = Pick(host)

    /** The host each [HostViewed] here answers with: what its load picked. */
    private val loadPicks = java.util.IdentityHashMap<HostViewed, Pick>()

    private fun viewedOn(pick: Pick, pool: (() -> Unit) -> Unit, warn: (String, String) -> Unit, clock: () -> Long = { System.nanoTime() / 1_000_000 }, onRefused: () -> Unit = {}) =
        HostViewed(pool, warn, clock, onRefused).also { loadPicks[it] = pick }

    /** A load's answer, read with the pick that load made. */
    private fun HostViewed.answer(git: GitClient, meta: ReviewMeta, changes: List<FileChange>) = answer(git, meta, changes, loadPicks.getValue(this))
    private val a = FileChange("a.kt", null, 'M', "a2", 1, 0)
    private val b = FileChange("b.kt", null, 'M', "b2", 1, 0)
    private val c = FileChange("c.kt", null, 'M', "c2", 1, 0)
    private val pr = ReviewMeta(ReviewTarget.forPr(1, "t", "h", "origin/main", unit = ReviewUnit.PR), ScopeRange("f", "t"), "All", mapOf("b.kt" to "b2"))

    @Test
    fun `at load the host's ticks fold in, and only the files it lists send ticks`() {
        val viewed = synced(host(viewedSync))
        val meta = viewed.fold(git, pr, listOf(a, b, c))
        assertEquals(mapOf("a.kt" to "a2"), meta.reviewed)
        assertEquals(HostViewed.Status.HOST, viewed.status)
        assertTrue(viewed.sends(meta, a))
        assertFalse("c.kt is not in the review's files on the host: no Viewed box there", viewed.sends(meta, c))
        assertEquals(listOf(null, HostViewed.LocalOnly.NOT_LISTED), listOf(viewed.localOnly(meta, a), viewed.localOnly(meta, c)))
    }

    @Test
    fun `a load sends nothing itself, and its queue goes in the tick line in click order with the ticks made since`() {
        val viewed = slow(host(viewedSync))
        val meta = viewed.fold(git, pr.copy(reviewed = mapOf("a.kt" to "a2"), unsent = mapOf("a.kt" to true)), listOf(a, b))
        assertEquals("the load only reads", emptyList<String>(), sent)
        viewed.send(meta.unsent!!) {} // what the load left queued
        viewed.send(mapOf("a.kt" to false)) {} // unticked while it is on its way
        held.removeAt(0)()
        held.removeAt(0)()
        assertEquals("the untick lands last, as made", listOf("PR_1 {a.kt=true}", "PR_1 {a.kt=false}"), sent)
    }

    @Test
    fun `a load's queue the host refuses is said once, as any tick's, and the status says it failed`() {
        takes = false
        val viewed = synced(host(viewedSync))
        val meta = viewed.fold(git, pr.copy(reviewed = mapOf("a.kt" to "a2"), unsent = mapOf("a.kt" to true)), listOf(a, b))
        assertEquals(HostViewed.Status.HOST, viewed.status)
        var heard: Map<String, Boolean>? = mapOf()
        viewed.send(meta.unsent!!) { heard = it }
        assertEquals("refused: nothing leaves the queue", null, heard)
        assertEquals(HostViewed.Status.FAILED, viewed.status)
        assertEquals(1, warned.size)
    }

    private val mr = ReviewMeta(ReviewTarget.forPr(5, "t", "h", "origin/main", unit = ReviewUnit.MR), ScopeRange("f", "t"), "All", mapOf("b.kt" to "b2"))
    private val branch = ReviewMeta(ReviewTarget.forBranch("origin/feat", "origin/main"), ScopeRange("f", "t"), "All", emptyMap())

    /**
     * The review's own kind decides whether its host keeps Viewed, never origin's host now: every key (a PR, an MR, a branch)
     * against every host origin may name (none, one that keeps Viewed, one that keeps none, one that fails), each with a tick
     * queued, read from the real class. An MR stays here with its queue dropped whatever the host; a PR's queue waits for its
     * own host even while origin names one that keeps none; a branch has no host to send to.
     */
    @Test
    fun `who keeps Viewed, by the review's key against whatever host origin names`() {
        val failing = object : ViewedSync {
            override fun viewedStates(number: Int): ViewedStates = throw CliException("offline", unsent = true)
            override fun setViewed(reviewId: String, ticks: Map<String, Boolean>) = Unit
        }
        val hosts = linkedMapOf("none" to null, "keeps" to host(viewedSync), "keeps none" to host(null), "fails" to host(failing))
        val keys = linkedMapOf("pr" to pr, "mr" to mr, "branch" to branch)
        val rows = keys.flatMap { (k, meta) ->
            hosts.map { (h, host) ->
                val viewed = synced(host)
                val folded = viewed.fold(git, meta.copy(unsent = mapOf("a.kt" to true)), listOf(a, b))
                "$k | $h | ${viewed.status} | queue ${if (folded.unsent == null) "dropped" else "kept"} | sends ${viewed.sends(folded, a)} | ${viewed.localOnly(folded, a)}"
            }
        }
        assertEquals(listOf(
            "pr | none | FAILED | queue kept | sends true | null",
            "pr | keeps | HOST | queue kept | sends true | null",
            "pr | keeps none | FAILED | queue kept | sends true | null",
            "pr | fails | FAILED | queue kept | sends true | null",
            "mr | none | LOCAL | queue dropped | sends false | HOST_KEEPS_NONE",
            "mr | keeps | LOCAL | queue dropped | sends false | HOST_KEEPS_NONE",
            "mr | keeps none | LOCAL | queue dropped | sends false | HOST_KEEPS_NONE",
            "mr | fails | LOCAL | queue dropped | sends false | HOST_KEEPS_NONE",
            "branch | none | LOCAL | queue kept | sends false | null",
            "branch | keeps | LOCAL | queue kept | sends false | null",
            "branch | keeps none | LOCAL | queue kept | sends false | null",
            "branch | fails | LOCAL | queue kept | sends false | null",
        ), rows)
        assertEquals("an MR's old queue is never sendable", emptyMap<String, Boolean>(), synced(null).sendable(mr.copy(unsent = mapOf("a.kt" to true))))
    }

    @Test
    fun `a branch review stays local`() {
        val branch = pr.copy(target = ReviewTarget.forBranch("origin/feat", "origin/main"))
        val viewed = synced(host(viewedSync))
        assertEquals(branch, viewed.fold(git, branch, listOf(a)))
        assertEquals(HostViewed.Status.LOCAL, viewed.status)
        assertFalse(viewed.sends(branch, a))
    }

    @Test
    fun `signed out or offline, the ticks queue here and the failure is said once`() {
        val viewed = synced(null)
        assertEquals(pr, viewed.fold(git, pr, listOf(a, b)))
        assertEquals(HostViewed.Status.FAILED, viewed.status)
        assertTrue("unknown host: the tick queues for when one answers", viewed.sends(pr, a))
        viewed.fold(git, pr, listOf(a, b))
        assertEquals(listOf("Can't reach your code host right now"), warned)
    }

    @Test
    fun `a tick goes to the review's id once the host answered, and a refusal is said once`() {
        val viewed = synced(host(viewedSync))
        val outcomes = mutableListOf<Map<String, Boolean>?>()
        viewed.send(mapOf("a.kt" to true)) { outcomes += it }
        assertEquals("nothing goes before the host answered at load", emptyList<String>(), sent)
        viewed.fold(git, pr, listOf(a, b))
        viewed.send(mapOf("a.kt" to true)) { outcomes += it }
        takes = false
        viewed.send(mapOf("b.kt" to true, "c.kt" to true)) { outcomes += it }
        viewed.send(mapOf("b.kt" to false)) { outcomes += it }
        assertEquals(listOf("PR_1 {a.kt=true}", "PR_1 {b.kt=true, c.kt=true}", "PR_1 {b.kt=false}"), sent)
        assertEquals(listOf(mapOf("a.kt" to true), null, null), outcomes)
        assertEquals(HostViewed.Status.FAILED, viewed.status)
        assertEquals(1, warned.size)
    }

    @Test
    fun `ticks still on their way when the review ends go out and answer nobody, so a late failure says nothing of the ended review`() {
        val queued = mutableListOf<() -> Unit>()
        val viewed = viewedOn(review(host(viewedSync)), { queued += it }, { title, _ -> warned += title })
        fun runQueued() { while (queued.isNotEmpty()) queued.removeAt(0)() }
        viewed.fold(git, pr, listOf(a, b)); runQueued()
        val outcomes = mutableListOf<Map<String, Boolean>?>()
        viewed.send(mapOf("a.kt" to true)) { outcomes += it }
        viewed.send(mapOf("b.kt" to true)) { outcomes += it }
        viewed.adopt(HostViewed.View(null, null, HostViewed.Status.LOCAL), fresh = true) // Exit's load, while both wait their turn
        queued.removeAt(0)(); takes = false; runQueued() // the first goes out, the second fails offline
        assertEquals(listOf("PR_1 {a.kt=true}", "PR_1 {b.kt=true}"), sent)
        assertEquals("no review to confirm: they stay queued in its file", emptyList<Map<String, Boolean>?>(), outcomes)
        assertEquals(listOf(emptyList<String>(), false), listOf(warned, viewed.status == HostViewed.Status.FAILED))
    }

    @Test
    fun `ticks on their way are said once a call has waited, and no longer once it is answered or refused`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        viewed.send(mapOf("a.kt" to true, "b.kt" to true)) {}
        viewed.send(mapOf("b.kt" to false)) {}
        now = 400
        assertEquals("a quick answer never shows", 0, viewed.waiting())
        now = 600
        assertEquals("two distinct files on their way", 2, viewed.waiting())
        assertTrue(viewed.sending("b.kt"))
        held.removeAt(0)()
        assertEquals(listOf("b.kt"), listOf("a.kt", "b.kt").filter(viewed::sending))
        takes = false
        held.removeAt(0)()
        assertEquals("a refused call is no longer on its way", 0, viewed.waiting())
        assertFalse(viewed.sending("b.kt"))
    }

    @Test
    fun `once said, it stays while any call is out, even a young one behind an answered call, and ends with the last`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        viewed.send(mapOf("a.kt" to true)) {}
        now = 600
        assertEquals(1, viewed.waiting())
        now = 2_900
        viewed.send(mapOf("b.kt" to true)) {}
        now = 3_000
        held.removeAt(0)()
        assertEquals("b.kt is 0.1 s old but the line was already up: no blink", 1, viewed.waiting())
        held.removeAt(0)()
        assertEquals(0, viewed.waiting())
        viewed.send(mapOf("a.kt" to false)) {}
        now = 3_100
        assertEquals("a fresh quick call after the last one ended doesn't show", 0, viewed.waiting())
    }

    @Test
    fun `a call for a review since left answers no one here, and counts nowhere`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        val outcomes = mutableListOf<Map<String, Boolean>?>()
        viewed.send(mapOf("a.kt" to true)) { outcomes += it }
        answer = ViewedStates("PR_2", mapOf("a.kt" to ViewedState.UNVIEWED))
        viewed.fold(git, pr.copy(target = ReviewTarget.forPr(2, "t", "h", "origin/main", unit = ReviewUnit.PR)), listOf(a))
        now = 600
        assertEquals(0, viewed.waiting())
        assertFalse(viewed.sending("a.kt"))
        held.removeAt(0)()
        assertEquals("the new review's queue is never confirmed by the old call", emptyList<Map<String, Boolean>?>(), outcomes)
    }

    @Test
    fun `a call out as the account switched from confirms nothing for the new one, though the pull request is the same`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        val outcomes = mutableListOf<Map<String, Boolean>?>()
        viewed.send(mapOf("a.kt" to true)) { outcomes += it } // out as the old account
        viewed.drop() // the switch: nothing more goes as the old account
        viewed.send(mapOf("b.kt" to true)) { outcomes += it }
        assertEquals("a tick made after the drop waits for the new account's load", 1, held.size)
        viewed.fold(git, pr.copy(unsent = mapOf("a.kt" to true)), listOf(a, b)) // the new account's load, same PR_1
        now = 600
        assertEquals("the old call isn't the new load's to show", 0, viewed.waiting())
        held.removeAt(0)()
        assertEquals("the carried a.kt stays queued for the new account", emptyList<Map<String, Boolean>?>(), outcomes)
    }

    @Test
    fun `a call already on its way when the account switches confirms nothing for the new one`() {
        lateinit var viewed: HostViewed
        val outcomes = mutableListOf<Map<String, Boolean>?>()
        // the switch lands while the old account's call is out: its drop and the new account's load, before the answer
        val switching = object : ViewedSync by viewedSync {
            override fun setViewed(reviewId: String, ticks: Map<String, Boolean>) { viewed.drop(); viewed.fold(git, pr, listOf(a, b)); sent += "$reviewId $ticks" }
        }
        viewed = slow(host(switching))
        viewed.fold(git, pr, listOf(a, b))
        viewed.send(mapOf("a.kt" to true)) { outcomes += it }
        held.removeAt(0)()
        assertEquals("sent as the old account, but its answer confirms nothing queued for the new one", listOf(listOf("PR_1 {a.kt=true}"), emptyList<Map<String, Boolean>?>()), listOf(sent, outcomes))
    }

    @Test
    fun `a call still waiting its turn when the account switched never goes out as the old account`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        val outcomes = mutableListOf<Map<String, Boolean>?>()
        viewed.send(mapOf("a.kt" to true)) { outcomes += it }
        viewed.drop()
        held.removeAt(0)()
        assertEquals("nothing sent, nothing confirmed: the tick stays queued for the new account", listOf(emptyList<String>(), emptyList<Map<String, Boolean>?>()), listOf(sent, outcomes))
        now = 600
        assertEquals(0, viewed.waiting())
    }

    @Test
    fun `a call still waiting its turn after two switches never goes out as the first account`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        viewed.send(mapOf("a.kt" to true)) { } // waits behind a slow host, as account A
        viewed.drop() // A -> B
        viewed.fold(git, pr, listOf(a, b)) // B's load
        viewed.drop() // B -> C, before A's call had its turn
        held.removeAt(0)()
        assertEquals("nothing goes out as A", emptyList<String>(), sent)
    }

    @Test
    fun `a call waiting from before a reload never goes out as the old account once it switches, and goes when it doesn't`() {
        fun run(switch: Boolean): Pair<List<String>, List<Map<String, Boolean>?>> {
            sent.clear()
            val viewed = slow(host(viewedSync))
            viewed.fold(git, pr, listOf(a, b))
            val outcomes = mutableListOf<Map<String, Boolean>?>()
            viewed.send(mapOf("a.kt" to true)) { outcomes += it } // waits behind a slow host, under the first load
            viewed.fold(git, pr, listOf(a, b)) // a reload (a re-scope) as the same account
            if (switch) viewed.drop()
            held.removeAt(0)()
            return sent.toList() to outcomes
        }
        assertEquals("switched: nothing goes out, nothing confirmed; the tick stays queued for the new account", emptyList<String>() to emptyList<Map<String, Boolean>?>(), run(switch = true))
        assertEquals("the same account: it still goes", true, run(switch = false).first.isNotEmpty())
    }

    @Test
    fun `the switch reads the old account's Viewed through the answer it dropped`() {
        val viewed = synced(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        val dropped = viewed.drop()
        assertEquals("read as the old account after the drop, so a call it confirmed is in the answer", setOf("a.kt"), dropped?.let { viewed.viewedOnHost(it.sync, pr) })
        assertEquals("nothing dropped when nothing was loaded", null, viewed.drop())
    }

    @Test
    fun `an older call the host took never confirms a tick flipped again since, so a later refusal keeps it queued`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        val outcomes = mutableListOf<Map<String, Boolean>?>()
        // tick, untick, tick a.kt, and tick b.kt once, all before the host answers
        listOf(mapOf("a.kt" to true), mapOf("a.kt" to false), mapOf("a.kt" to true, "b.kt" to true)).forEach { viewed.send(it) { outcomes += it } }
        held.removeAt(0)()
        held.removeAt(0)()
        takes = false
        held.removeAt(0)()
        assertEquals("only the last call speaks for a.kt, and it was refused", listOf(emptyMap<String, Boolean>(), emptyMap(), null), outcomes)
        assertEquals(mapOf("a.kt" to true, "b.kt" to true), confirmed(mapOf("a.kt" to true, "b.kt" to true), outcomes.filterNotNull().fold(emptyMap()) { m, o -> m + o }))
    }

    @Test
    fun `a call the host took confirms the ticks no later call carries`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        val outcomes = mutableListOf<Map<String, Boolean>?>()
        viewed.send(mapOf("a.kt" to true, "b.kt" to true)) { outcomes += it }
        viewed.send(mapOf("b.kt" to false)) { outcomes += it }
        held.removeAt(0)()
        held.removeAt(0)()
        assertEquals(listOf(mapOf("a.kt" to true), mapOf("b.kt" to false)), outcomes)
    }

    @Test
    fun `a call for a review since left that fails never marks the review under way failed`() {
        val viewed = slow(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b))
        viewed.send(mapOf("a.kt" to true)) {}
        answer = ViewedStates("PR_2", mapOf("a.kt" to ViewedState.UNVIEWED))
        viewed.fold(git, pr.copy(target = ReviewTarget.forPr(2, "t", "h", "origin/main", unit = ReviewUnit.PR)), listOf(a))
        takes = false
        held.removeAt(0)()
        assertEquals(HostViewed.Status.HOST, viewed.status)
        assertEquals(emptyList<String>(), warned)
    }

    @Test
    fun `a load's answer changes nothing until it is adopted, so a late one never redirects the ticks`() {
        val viewed = synced(host(viewedSync))
        answer = ViewedStates("PR_2", mapOf("a.kt" to ViewedState.UNVIEWED))
        viewed.fold(git, pr.copy(target = ReviewTarget.forPr(2, "t", "h", "origin/main", unit = ReviewUnit.PR)), listOf(a))
        answer = null // the late load, of the review left, fails: kept, it would mark this one failed
        viewed.answer(git, pr, listOf(a, b))
        answer = ViewedStates("PR_1", mapOf("b.kt" to ViewedState.UNVIEWED)) // kept, it would send to PR_1 and drop a.kt
        viewed.answer(git, pr, listOf(a, b))
        assertEquals(HostViewed.Status.HOST, viewed.status)
        val pr2 = pr.copy(target = ReviewTarget.forPr(2, "t", "h", "origin/main", unit = ReviewUnit.PR))
        assertEquals(true, viewed.sends(pr2, a))
        viewed.send(mapOf("a.kt" to true)) {}
        assertEquals(listOf("PR_2 {a.kt=true}"), sent)
        assertEquals(emptyList<String>(), warned) // the late failure didn't use up the once-a-session warning
        answer = null
        viewed.fold(git, pr2, listOf(a))
        assertEquals(1, warned.size) // the kept one says it
    }

    @Test
    fun `only queued ticks for files the host lists go out, so one it has no box for never fails the call`() {
        val viewed = synced(host(viewedSync))
        viewed.fold(git, pr, listOf(a, b, c))
        assertEquals(mapOf("a.kt" to true), viewed.sendable(pr.copy(unsent = mapOf("a.kt" to true, "c.kt" to true))))
    }
}
