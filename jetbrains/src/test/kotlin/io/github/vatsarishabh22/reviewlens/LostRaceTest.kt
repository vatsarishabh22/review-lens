package io.github.vatsarishabh22.reviewlens

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.services.Busy
import io.github.vatsarishabh22.reviewlens.services.LoadedTarget
import io.github.vatsarishabh22.reviewlens.services.ReviewDrafts
import io.github.vatsarishabh22.reviewlens.services.ReviewService
import io.github.vatsarishabh22.reviewlens.services.ReviewSession
import io.github.vatsarishabh22.reviewlens.ui.exitReview
import io.github.vatsarishabh22.reviewlens.ui.showUnder
import java.nio.file.Files

/**
 * A lost sign-in against the real [ReviewService], a throwaway repository and a fake kind under [ReviewHosts]' pick
 * cache (spec/gitlab.md, step 7): only what the account answers is faked, so the cache, the claims and the loads are real.
 */
class LostRaceTest : BasePlatformTestCase() {
    private val repo = Files.createTempDirectory("review-lens-race")
    private val git = GitClient(repo)
    private val kinds = ReviewHosts.kinds
    @Volatile private var working = false
    /** gh's answer while the keychain holds a prompt nobody answered: said, naming no account. */
    @Volatile private var keychain = false
    private val picks = java.util.concurrent.atomic.AtomicInteger()
    private val edits = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** A tick's call held on its way until [gate] opens, then failing with [failure]: a send still out when the review ends. */
    @Volatile private var gate: java.util.concurrent.CountDownLatch? = null
    @Volatile private var failure: Throwable? = null
    private val entered = java.util.concurrent.CountDownLatch(1)
    private val answered = java.util.concurrent.CountDownLatch(1)
    private val said = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val notes = java.util.concurrent.CopyOnWriteArrayList<com.intellij.notification.Notification>()
    /** Writes HostThreads refused before they went out (one still on its way for the same comment). */
    private val refusedWrites = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun sh(vararg args: String) = check(ProcessBuilder("git", "-c", "user.name=t", "-c", "user.email=t@t", *args).directory(repo.toFile()).start().waitFor() == 0) { args.joinToString(" ") }

    /** The hosts marked refused (a 401 no renewal replaced), by the pick that made them. */
    private val refused = java.util.concurrent.CopyOnWriteArraySet<Int>()
    /** The picks whose Viewed read the host refuses (401), and whether a write marks its host refused and fails. */
    private val refusing = java.util.concurrent.CopyOnWriteArraySet<Int>()
    @Volatile private var writeRefusedThenFails = false
    /** A write the host refuses (401): its token is done, and gh holds no other sign-in of it. */
    @Volatile private var writeRefused = false
    /** A threads read the host refuses (401): its token is done, and gh holds no other sign-in of it (Finish's check). */
    @Volatile private var threadsRefused = false
    /** The review's threads on the host, and whether it says no to an edit. */
    @Volatile private var threadsNow: List<ReviewThread> = emptyList()
    @Volatile private var editFails = false
    /** Whom the host answers a list as. */
    @Volatile private var listedAs: String? = null
    /** An edit's call held until this opens; [editEntered] once it waits. */
    @Volatile private var editGate: java.util.concurrent.CountDownLatch? = null
    private val editEntered = java.util.concurrent.CountDownLatch(1)
    /** Finish's 401 lands after its first write and the undo is refused too: it fails saying it can't tell, not refused. */
    @Volatile private var finishRefusedMidway = false
    /** Finish is taken: what it posted. */
    @Volatile private var finishTakes = false
    private val posted = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Review Lens is signed in as another account ("other"): a pick with nothing remembered goes as it. */
    @Volatile private var asOther = false
    /** Review Lens holds the remembered login's own pair (until [gone]), as a real review loaded on it does; gh holds it too while [ghHolds]. */
    @Volatile private var ownHolds = false
    /** Off EDT, the host's refused check throws a cancellation, as blocking code can (a ProcessCanceledException). */
    @Volatile private var cancels = false
    @Volatile private var ghHolds = true
    /** A lost own pick keeps its account (the pair gone, the account kept: a refused renewal), else names none (signed out, replaced). */
    @Volatile private var accountKept = false
    /** gh stands in for Review Lens's ended sign-in of me and is stuck on a keychain prompt: the pick the kinds make (couldn't check). */
    @Volatile private var standInStuck = false
    /** gh holds a token and nothing is remembered: the pick asks gh for nobody, and the Viewed read names [viewerName]. */
    @Volatile private var ghNameless = false
    @Volatile private var viewerName: String? = "me"
    /** The account each pick was asked for (the remembered one; null with none). */
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val reads = java.util.concurrent.atomic.AtomicInteger()
    /** The host's Viewed read can't be reached (a load's call times out). */
    @Volatile private var readTimesOut = false
    /** The host lists no file of the review: a tick there has no Viewed box (a scope file outside the net change). */
    @Volatile private var unlisted = false
    /** The pick each tick went on, so a tick on an ended account's token is seen. */
    private val sentOn = java.util.concurrent.CopyOnWriteArrayList<Int>()
    /** The picks whose Viewed read says a.kt VIEWED: the account that ticked it. */
    private val viewedBy = java.util.concurrent.CopyOnWriteArraySet<Int>()
    /** Accounts whose token is gone from the store: a pick made for one finds it signed out, the others still work. */
    private val gone = java.util.concurrent.CopyOnWriteArraySet<String>()
    /** A load's Viewed read held until [readGate] opens; [readEntered] once it waits. */
    @Volatile private var readGate: java.util.concurrent.CountDownLatch? = null
    private val readEntered = java.util.concurrent.CountDownLatch(1)
    /** The next pick held, with gh's answer and the own pair read already, until it opens; [pickEntered] once it waits. One pick only. */
    @Volatile private var pickGate: java.util.concurrent.CountDownLatch? = null
    private val pickEntered = java.util.concurrent.CountDownLatch(1)

    /** The host pick [n] made: each pick its own token, so a call says which it went on. */
    private fun host(n: Int): ReviewHost = object : ReviewHost {
        override fun on(repository: String): ReviewHost = this
        override val refused: Boolean get() {
            if (cancels && !com.intellij.openapi.application.ApplicationManager.getApplication().isDispatchThread) throw java.util.concurrent.CancellationException()
            return n in this@LostRaceTest.refused
        }
        override val name = "GitHub"
        override fun openPullRequests() = OpenReviews(emptyList(), viewer = listedAs)
        override fun headRef(number: Int) = ""
        override val repository = "acme/shop"
        override val server = "github.com"
        override fun changedFiles(from: String, to: String) = 0
        override val threads: ThreadSync = object : ThreadSync {
            override fun reviewThreads(number: Int): List<ReviewThread> {
                if (threadsRefused) { this@LostRaceTest.refused += n; working = false; throw CliException("Bad credentials", refused = true) }
                return threadsNow
            }
            override fun resolveThread(threadId: String, resolved: Boolean) = Unit
            override fun editComment(commentId: String, body: String) {
                if (writeRefused) { this@LostRaceTest.refused += n; working = false; throw CliException("Bad credentials", refused = true) }
                if (writeRefusedThenFails) { this@LostRaceTest.refused += n; throw IllegalStateException("GitHub's answer can't be read") }
                editGate?.let { editEntered.countDown(); it.waited() }
                if (editFails) throw CliException("GitHub said no")
                edits += "$n:$commentId=$body"
            }
            override fun deleteComment(commentId: String) = Unit
        }
        override val finish: FinishSync? get() = if (!finishRefusedMidway && !finishTakes) null else object : FinishSync {
            override fun reviewSlot(number: Int): ReviewSlot = throw UnsupportedOperationException()
            override fun submitReview(number: Int, commit: String, summary: String, verdict: Verdict, comments: List<Draft>, replies: List<Draft>) {
                if (finishTakes) { posted += summary; return }
                this@LostRaceTest.refused += n; working = false
                throw CliException("Review Lens can't tell what reached GitHub")
            }
        }
        override val checks: ChecksSource? = null
        override val viewed = object : ViewedSync {
            override fun viewedStates(number: Int): ViewedStates {
                reads.incrementAndGet()
                readGate?.let { readEntered.countDown(); it.waited() }
                if (readTimesOut) throw CliException("timed out", timedOut = true)
                if (n in refusing) { this@LostRaceTest.refused += n; throw CliException("Bad credentials", refused = true) }
                return ViewedStates("PR_1", if (unlisted) emptyMap() else mapOf("a.kt" to if (n in viewedBy) ViewedState.VIEWED else ViewedState.UNVIEWED), viewerName)
            }
            override fun setViewed(reviewId: String, ticks: Map<String, Boolean>) {
                entered.countDown(); gate?.waited()
                sent += "$ticks"; sentOn += n; answered.countDown(); failure?.let { throw it }
            }
        }
    }

    /** gh's answer for the remembered account: its token works, or it is signed out (no host, Review Lens can sign in). */
    private val kind = object : HostKind {
        override val unit = ReviewUnit.PR
        override val name = "GitHub"
        override fun claims(server: String) = true
        override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?) = picks.incrementAndGet().let {
            // gone: the account's token, or with ownHolds its own pair only (gh's then answers by ghHolds)
            val (keychain, working) = keychain to (working && (ownHolds || (remembered ?: "me") !in gone))
            // with nothing remembered, Review Lens's own account is the one in use: me, or other once signed in as it
            val own = if (remembered == null) "me" else remembered.takeIf { ownHolds && it !in gone }
            pickGate?.let { g -> pickGate = null; pickEntered.countDown(); g.waited() }
            asked += "$remembered"
            when {
                keychain -> Pick(null, "The keychain didn't answer")
                standInStuck -> Pick(null, "gh didn't answer in 10 s; check for a keychain prompt", remembered = remembered, standsIn = "me", unanswered = true)
                asOther && remembered == null -> Pick(host(it), account = "other")
                ghNameless && working && remembered == null -> Pick(host(it), cli = "gh")
                working && (own != null || ghHolds) -> Pick(host(it), account = own, cli = "gh".takeIf { own == null }, remembered = remembered)
                ownHolds && own == null -> Pick(null, signIn = server, account = remembered.takeIf { accountKept }, remembered = remembered)
                else -> Pick(null, signIn = server, account = own, remembered = remembered)
            }
        }
    }

    // the light project's services outlive a test: each test reviews its own PR, so its first load is a new review
    private val target = ReviewTarget.forPr(next.incrementAndGet(), "t", "pr", "main", unit = ReviewUnit.PR)
    private lateinit var head: String

    override fun setUp() {
        super.setUp()
        sh("init", "-q", "-b", "main"); sh("remote", "add", "origin", "git@github.com:acme/shop.git")
        Files.writeString(repo.resolve("a.kt"), "v1\n"); sh("add", "."); sh("commit", "-qm", "base")
        sh("checkout", "-qb", "pr"); Files.writeString(repo.resolve("a.kt"), "v2\n"); sh("add", "."); sh("commit", "-qm", "pr")
        head = git.revParse("HEAD"); val base = git.revParse("main")
        sh("checkout", "-q", "main")
        ReviewLifecycle(git).start(target, head)
        ReviewMeta.change(git, target.key) { ReviewMeta(target, ScopeRange(base, head), "All", emptyMap()) }
        AccountFile(git).rememberIfNone("github.com", "me")
        ReviewHosts.kinds = listOf(kind)
        ReviewHosts.picked.clear()
        ReviewService.of(project).git = git
        project.messageBus.connect(testRootDisposable).subscribe(com.intellij.notification.Notifications.TOPIC,
            object : com.intellij.notification.Notifications { override fun notify(n: com.intellij.notification.Notification) { said += n.title; notes += n } })
    }

    override fun tearDown() {
        val threads = io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project)
        var drained = false
        try {
            holds.forEach(service.busy::release) // one left held would fail every test after it; one already freed is left alone
            // the light project's services outlive the test: owed loads and writes run out, then the review ends, so the next starts clean
            drained = waitUntil { service.busy.ending == null && !service.owing && threads.pending.isEmpty() }
            runCatching { ReviewLifecycle(git).exit() }
            service.busy.claim(ReviewService.Ending.LOADING)?.let { service.reload(it); service.busy.release(it) }
            dispatchUntil(System.currentTimeMillis() + WAIT_MS)
            assertTrue("a write still on its way: ${threads.pending}", drained)
            assertEquals("writes refused for one still on its way", emptyList<String>(), refusedWrites.filter { "wait for that to finish" in it })
        } finally {
            // a write still out keeps the fake kind, the service's checkout and the repository: restored, it would run the real gh
            try {
                if (drained) { ReviewHosts.kinds = kinds; ReviewHosts.picked.clear(); service.git = null; repo.toFile().deleteRecursively() }
            } finally { super.tearDown() }
        }
    }

    private val service get() = ReviewService.of(project)

    /** The busy state claimed by the test: [tearDown] frees what a test that failed midway still holds. */
    private fun hold(ending: ReviewService.Ending) = service.busy.claim(ending)!!.also { holds += it }
    private val holds = java.util.concurrent.CopyOnWriteArrayList<Busy.Claim>()

    /** A load as [ending] claims it, run whole. */
    private fun load(ending: ReviewService.Ending = ReviewService.Ending.LOADING) = hold(ending).let { service.reload(it); service.busy.release(it) }

    /** The review loaded with the account signed out: lost as me. */
    private fun loadLost() {
        load()
        assertEquals("loaded lost as me", "me", service.lost?.login)
    }

    /** Waits up to [WAIT_MS] for [done], pumping the EDT (unless [edt] is false) so owed loads and redraws run; whether it held. */
    private fun waitUntil(edt: Boolean = true, done: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + WAIT_MS
        while (!done() && System.currentTimeMillis() < end) { if (edt) dispatchUntil(end); Thread.sleep(20) }
        return done()
    }

    private fun java.util.concurrent.CountDownLatch.waited() = await(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)

    /** The review goes on a working pick again, nothing holding it. */
    private fun recovered() = waitUntil { service.lost == null && service.account?.host != null && service.busy.ending == null }

    /** The review loaded while the keychain asked: no host, and not signed out. */
    private fun loadUnasked() { keychain = true; load(); assertEquals("no host, not lost", "false null", "${service.account?.host != null} ${service.lost?.login}"); keychain = false }

    private fun tick() = service.toggleReviewed(service.changes.single { it.path == "a.kt" })

    /** The review loaded with the account signed in: its Viewed answer kept, so ticks go to the host. */
    private fun loadWorking() {
        working = true
        load()
        assertNull("loaded signed in", service.lost)
    }

    /** Exit as the review bar's button does it ([exitReview]), waited out. */
    private fun exit() {
        exitReview(project)
        waitUntil { !service.isActive && service.busy.ending == null }
        assertFalse("exited", service.isActive)
    }

    /** A tick sent, held on its way while the review exits, then answered with [e]; pumps a while for what that answer starts. */
    private fun tickOutAcrossExit(e: Throwable): Int {
        loadWorking()
        gate = java.util.concurrent.CountDownLatch(1); failure = e
        tick()
        assertTrue("the tick's call is out", entered.waited())
        exit()
        val loads = service.loads
        gate!!.countDown()
        assertTrue("the tick still went out", answered.waited())
        pump()
        assertEquals("the tick went out as clicked", listOf("{a.kt=true}"), sent)
        return service.loads - loads
    }

    fun `test A7 - a tick refused (401) after its review exited starts no load`() =
        assertEquals("loads started by the late refusal", 0, tickOutAcrossExit(CliException("Bad credentials", refused = true)))

    fun `test a tick failing after its review exited says nothing`() {
        tickOutAcrossExit(CliException("timed out", timedOut = true))
        assertEquals("no sync notice for a review gone", emptyList<String>(), said.filter { "Can't reach" in it || "didn't take" in it })
    }

    fun `test a failed sync is said once per review, a load of the same review never says it again`() {
        loadWorking()
        failure = CliException("timed out", timedOut = true)
        tick()
        assertTrue(answered.waited())
        load(ReviewService.Ending.SWITCHING) // a re-scope's load: the same review
        tick(); tick()
        pump()
        assertEquals("said once", 1, said.count { "Can't reach" in it })
    }

    fun `test a new review's failed sync is said, though the last one's was`() {
        loadWorking()
        failure = CliException("timed out", timedOut = true)
        tick()
        assertTrue(answered.waited())
        exit()
        ReviewLifecycle(git).start(target, head) // the same PR started again: a new review
        loadWorking()
        tick()
        pump()
        assertEquals("said for each review", 2, said.count { "Can't reach" in it })
    }

    private fun pump(ms: Long = 1500) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { dispatchUntil(end); Thread.sleep(20) }
    }

    /** The EDT's queued events, one at a time until [end]: a load that keeps posting can never hold the test past its deadline. */
    private fun dispatchUntil(end: Long) { while (System.currentTimeMillis() < end && PlatformTestUtil.dispatchNextEventIfAny() != null) Unit }

    fun `test a sign-in stored after its window closed is still heard by the other windows, off the UI thread`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        val heard = java.util.concurrent.CopyOnWriteArrayList<String>()
        // never Review Lens's real store: the sign-in is a fake that ends signed in once released
        val fake = object : SignIn {
            override val hostName = "GitHub"
            override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd { release.await(); return SignInEnd.SignedIn("other") }
        }
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ gone.get() }, { _, l, _ -> heard += "panel $l" }, { _, _ -> }, {}, { _, l -> heard += "panel stored $l" },
            signIn = { fake }, heard = { s, l -> heard += "heard $s $l on ${if (com.intellij.openapi.application.ApplicationManager.getApplication().isDispatchThread) "EDT" else "pool"}" }, onFailed = { _, _ -> })
        card.offer("github.com", null, ReviewUnit.PR)
        card.javaClass.getDeclaredMethod("begin").apply { isAccessible = true }.invoke(card)
        pump(500) // the code is shown, the wait under way
        gone.set(true); release.countDown(); pump(1500)
        assertEquals(listOf("heard github.com other on pool"), heard)
    }

    fun `test an approved sign-in outlives what the card shows meanwhile, only Cancel or a new one ends it, said with its own host`() {
        // the host answers after the event: Review Lens's next ask for the token comes then (spec step 2)
        class Row(val event: String, val asked: String? = null, val ends: String = "approved", val host: String = "GitHub", val act: (io.github.vatsarishabh22.reviewlens.ui.SignInCard, java.util.concurrent.atomic.AtomicBoolean) -> Unit)
        fun click(c: java.awt.Container, text: String): Unit = c.components.forEach { if (it is javax.swing.JButton && it.text == text) it.doClick() else if (it is java.awt.Container) click(it, text) }
        val begin = io.github.vatsarishabh22.reviewlens.ui.SignInCard::class.java.getDeclaredMethod("begin").apply { isAccessible = true }
        val rows = listOf(
            Row("nothing") { _, _ -> },
            Row("a review starts") { c, _ -> c.offer(null, null, ReviewUnit.PR) },
            Row("the offer changes") { c, _ -> c.offer("github.com", "me", ReviewUnit.PR) },
            Row("Cancel pressed") { c, _ -> click(c, "Cancel") },
            Row("window closed") { _, g -> g.set(true) },
            Row("a second sign-in on the card") { c, _ -> begin.invoke(c) },
            // the ask for the code itself fails: the card's own while it shows, else a balloon, once and with its own host
            Row("the offer changes, the code comes after", ends = "late code") { c, _ -> c.offer("github.com", "me", ReviewUnit.PR) },
            Row("no code: nothing", ends = "no code") { _, _ -> },
            Row("no code: a review starts", ends = "no code") { c, _ -> c.offer(null, null, ReviewUnit.PR) },
            Row("no code: the offer changes", ends = "no code") { c, _ -> c.offer("github.com", "me", ReviewUnit.PR) },
            Row("no code: window closed", ends = "no code") { c, g -> c.offer(null, null, ReviewUnit.PR); g.set(true) },
            Row("a second sign-in on the card, no code", ends = "no code") { c, _ -> begin.invoke(c) },
            Row("GitLab: a review starts, no code", ends = "no code", host = "GitLab") { c, _ -> c.offer(null, null, ReviewUnit.MR) },
            Row("a review starts, approved as another", asked = "alice") { c, _ -> c.offer(null, null, ReviewUnit.PR) },
            Row("a review starts, fails after approval", ends = "fails") { c, _ -> c.offer(null, null, ReviewUnit.PR) },
            Row("a review starts, the code runs out", ends = "runs out") { c, _ -> c.offer(null, null, ReviewUnit.PR) },
            Row("the IDE closes") { _, _ -> io.github.vatsarishabh22.reviewlens.ui.SignInCard.closing = true },
            // the same card on gitlab.com: its words name the host its own sign-in reports
            Row("GitLab: a review starts", host = "GitLab") { c, _ -> c.offer(null, null, ReviewUnit.MR) },
            Row("GitLab: a review starts, fails after approval", ends = "fails", host = "GitLab") { c, _ -> c.offer(null, null, ReviewUnit.MR) },
            Row("GitLab: a review starts, the code runs out", ends = "runs out", host = "GitLab") { c, _ -> c.offer(null, null, ReviewUnit.MR) },
        ).map { row ->
            val answer = java.util.concurrent.CountDownLatch(1)
            val gone = java.util.concurrent.atomic.AtomicBoolean()
            val heard = java.util.concurrent.CopyOnWriteArrayList<String>()
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val returned = java.util.concurrent.atomic.AtomicInteger()
            // never Review Lens's real store: a fake that ends as the real flow does once the host answers
            val fake = object : SignIn {
                override val hostName = row.host
                override fun code(): DeviceCode {
                    val code = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
                    if (row.ends != "no code" && row.ends != "late code") return code
                    calls.incrementAndGet(); answer.await(); returned.incrementAndGet()
                    if (row.ends == "late code") return code
                    throw CliException("Can't reach ${row.host}")
                }
                override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd {
                    val n = calls.incrementAndGet(); answer.await()
                    try {
                        if (stopped()) return SignInEnd.Stopped
                        return when (row.ends) { "fails" -> throw CliException("${row.host} didn't say who signed in (502)"); "runs out" -> SignInEnd.Expired; else -> SignInEnd.SignedIn(if (n == 1) "other" else "second") }
                    } finally { returned.incrementAndGet() }
                }
            }
            val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ gone.get() }, { _, _, t -> heard += "said: $t" }, { _, _ -> }, {}, { _, l -> heard += "stored as $l" },
                signIn = { fake }, heard = { _, l -> heard += "other windows hear $l" }, onFailed = { t, w -> heard += "said: $t: $w" })
            try {
                card.offer(if (row.host == "GitLab") "gitlab.com" else "github.com", null, if (row.host == "GitLab") ReviewUnit.MR else ReviewUnit.PR, remembered = row.asked)
                begin.invoke(card)
                assertTrue("${row.event}: the wait began", waitUntil { calls.get() == 1 })
                val waits = if (row.event.startsWith("a second sign-in on the card")) 2 else 1
                row.act(card, gone)
                assertTrue("${row.event}: every wait began", waitUntil { calls.get() == waits })
                answer.countDown()
                // every wait ended, then its landing (queued on the EDT, or a pool thread for a closed window) ran
                assertTrue("${row.event}: every wait ended", waitUntil { returned.get() == waits })
                pump(300)
                assertEquals("${row.event}: a wait began for a code nobody saw", waits, calls.get())
            } finally { io.github.vatsarishabh22.reviewlens.ui.SignInCard.closing = false }
            "${row.event}: ${heard.ifEmpty { listOf("nothing said") }.joinToString()}"
        }
        assertEquals(listOf(
            "nothing: said: Signed in to GitHub as other",
            "a review starts: said: Signed in to GitHub as other",
            "the offer changes: said: Signed in to GitHub as other",
            "Cancel pressed: nothing said",
            "window closed: other windows hear other",
            "a second sign-in on the card: said: Signed in to GitHub as second",
            "the offer changes, the code comes after: nothing said",
            "no code: nothing: nothing said",
            "no code: a review starts: said: Couldn't sign in to GitHub: Can't reach GitHub, so nothing was kept.",
            "no code: the offer changes: said: Couldn't sign in to GitHub: Can't reach GitHub, so nothing was kept.",
            "no code: window closed: nothing said",
            "a second sign-in on the card, no code: nothing said",
            "GitLab: a review starts, no code: said: Couldn't sign in to GitLab: Can't reach GitLab, so nothing was kept.",
            "a review starts, approved as another: said: Signed in to GitHub as other, not alice",
            "a review starts, fails after approval: said: Couldn't sign in to GitHub: GitHub didn't say who signed in (502), so nothing was kept.",
            "a review starts, the code runs out: nothing said",
            "the IDE closes: nothing said",
            "GitLab: a review starts: said: Signed in to GitLab as other",
            "GitLab: a review starts, fails after approval: said: Couldn't sign in to GitLab: GitLab didn't say who signed in (502), so nothing was kept.",
            "GitLab: a review starts, the code runs out: nothing said",
        ).joinToString("\n"), rows.joinToString("\n"))
    }

    fun `test a sign-in stored after its window closed says gh's stand-in again after its next end`() {
        val key = "review-lens.handover.github.com.other"
        com.intellij.ide.util.PropertiesComponent.getInstance().setValue(key, "said")
        val release = java.util.concurrent.CountDownLatch(1)
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        val fake = object : SignIn {
            override val hostName = "GitHub"
            override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd { release.await(); return SignInEnd.SignedIn("other") }
        }
        try {
            val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ gone.get() }, { _, _, _ -> }, { _, _ -> }, {}, { _, _ -> }, signIn = { fake }, onFailed = { _, _ -> })
            card.offer("github.com", null, ReviewUnit.PR)
            card.javaClass.getDeclaredMethod("begin").apply { isAccessible = true }.invoke(card)
            pump(500)
            gone.set(true); release.countDown()
            assertTrue("gh's stand-in to be said again", waitUntil { !com.intellij.ide.util.PropertiesComponent.getInstance().isValueSet(key) })
        } finally { com.intellij.ide.util.PropertiesComponent.getInstance().unsetValue(key) }
    }

    fun `test the IDE closing past its last can-exit check stops every sign-in`() {
        // the listener alone, never the platform's TOPIC: that would run the IDE's own shutdown listeners
        try { io.github.vatsarishabh22.reviewlens.ui.SignInCard.Closing().appWillBeClosed(false); assertTrue(io.github.vatsarishabh22.reviewlens.ui.SignInCard.closing) }
        finally { io.github.vatsarishabh22.reviewlens.ui.SignInCard.closing = false }
    }

    fun `test a sign-in no card shows that failed is said as a warning`() {
        io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.signInFailed(project, "Couldn't sign in to GitHub", "GitHub didn't say who signed in (502), so nothing was kept.")
        assertTrue(waitUntil { notes.isNotEmpty() })
        assertEquals("Couldn't sign in to GitHub ${com.intellij.notification.NotificationType.WARNING}", notes.last().let { "${it.title} ${it.type}" })
    }

    fun `test a signed-out review asks nobody and sends nothing until it exits, whatever happens and though the account is back`() {
        val at = threadAt(); val threads = io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project)
        /** What [act] did to a review signed out of me, me working again since. */
        fun after(what: String, act: () -> Unit): String {
            working = true; threadsNow = listOf(at); load(); working = false; service.reloadAccount(); assertTrue(waitUntil { service.lost != null && service.busy.ending == null })
            pump(200); working = true; picks.set(0); sent.clear(); edits.clear(); posted.clear(); refusedWrites.clear(); said.clear(); val loads = service.loads
            act(); assertTrue(what, waitUntil { service.busy.ending == null && !service.owing && threads.pending.isEmpty() }); pump(300)
            return "$what: lost=${service.lost?.login} picks=${picks.get()} sent=$sent edits=$edits posted=$posted loads=${service.loads - loads} threads=${threads.threads?.size} said again=${said.count { "is signed out" in it }}".also { exit(); ReviewLifecycle(git).start(target, head) }
        }
        fun went(loads: Int) = "lost=me picks=0 sent=[] edits=[] posted=[] loads=$loads threads=1 said again=0"
        finishTakes = true
        val rows = listOf(
            after("a tick") { tick() },
            after("a write") { threads.edit(at.comments[0], "y") { refusedWrites += "${it.message}" } },
            after("Finish's read") { assertFalse(threads.reload()) },
            after("Finish's post") { io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "looks good", Verdict.COMMENT) { refusedWrites += it } },
            after("a re-scope's load") { load(ReviewService.Ending.SWITCHING) },
            after("signed in again elsewhere") { ReviewService.signInChanged("github.com", "me") },
            after("signed in again elsewhere during a step") { val c = hold(ReviewService.Ending.SWITCHING); ReviewService.signInChanged("github.com", "me"); service.reload(c); service.busy.release(c) },
            after("another account signed in") { ReviewService.signInChanged("github.com", "other") },
            after("the keychain asks") { keychain = true; load(); keychain = false })
        assertEquals(listOf("a tick" to 0, "a write" to 0, "Finish's read" to 0, "Finish's post" to 0, "a re-scope's load" to 1, "signed in again elsewhere" to 1, "signed in again elsewhere during a step" to 2,
            "another account signed in" to 0, "the keychain asks" to 1).joinToString("\n") { (k, n) -> "$k: ${went(n)}" }, rows.joinToString("\n"))
        assertEquals("what a refused call says", listOf("me is signed out", "me is signed out. Your comments are kept as drafts."), signedOutRefusals())
    }

    /** What a write and a Submit say in a signed-out review. */
    private fun signedOutRefusals(): List<String> {
        working = false; load(); refusedWrites.clear()
        io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).edit(ThreadComment("me", "x", "c1"), "y") { refusedWrites += "${it.message}" }
        waitUntil { refusedWrites.isNotEmpty() }
        io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "looks good", Verdict.COMMENT) { refusedWrites += it }
        waitUntil { refusedWrites.size == 2 && service.busy.ending == null }
        return refusedWrites.toList()
    }

    fun `test a signed-out review goes on after a switch, and after Exit and Start, its ticks sent`() {
        loadLost(); tick(); pump(200)
        gone += "me"; working = true
        val claim = hold(ReviewService.Ending.ACCOUNT)
        ReviewHosts.switchTo(git, kind.connect(git, "github.com", emptyList(), false, "other")); service.switched()
        assertEquals("switched, though its load should fail", "null other true false null", "${service.lost} ${service.account?.inUse(emptyList())?.login} ${service.goesAs("github.com", "other")} ${service.goesAs("github.com", "me")} ${service.account?.host}")
        service.reload(claim); service.busy.release(claim)
        assertTrue("sent as other", answered.waited()); pump(200)
        assertEquals("other", service.account?.remembered)
        assertTrue("its balloon went", notes.single { "is signed out" in it.title }.isExpired)
    }

    fun `test "Reviewing as" another account carries a signed-out review on, and a refused one leaves it signed out`() {
        loadLost(); tick(); pump(200); gone += "me"; working = true; notes.clear()
        fun switch(): String { var done = false; assertTrue(io.github.vatsarishabh22.reviewlens.ui.switchAccount(project, git, "other", "me") { done = true })
            assertTrue(waitUntil { done && service.busy.ending == null }); pump(200); return "lost=${service.lost?.login} as=${service.account?.remembered} sent=$sent" }
        val refused = "${switch()} ${notes.filter { "Not switched" in it.title }.map { it.content }}"
        listedAs = "other"
        assertEquals(listOf("lost=me as=me sent=[] [Couldn't tell which account GitHub listed this repository as.]", "lost=null as=other sent=[{a.kt=true}]"), listOf(refused, switch()))
    }

    fun `test the balloon of a signed-out review asks to exit, red, once, and Exit says the review is kept`() {
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, repo.toString(), repo.toRealPath().toString())
        loadWorking(); working = false; service.reloadAccount(); assertTrue(waitUntil { service.lost != null })
        load(); pump(200)
        val balloon = notes.single { "is signed out" in it.title }
        assertEquals("me is signed out | Keep reviewing: your work is kept on this laptop, but nothing is sent to GitHub. Exit and sign in to continue. | ERROR | [io.github.vatsarishabh22.reviewlens.ui.ExitReviewAction]",
            "${balloon.title} | ${balloon.content} | ${balloon.type} | ${balloon.actions.map { it.javaClass.name }}")
        notes.clear(); exit(); pump(200)
        assertEquals("Nothing was parked, so nothing to restore. Your review of ${target.ref} is kept.", notes.single { "Back on" in it.title }.content)
        assertTrue("gone with its review", balloon.isExpired)
        // back on the scope it had
        val loaded = LoadedTarget(target, head, git.revParse("main"), listOf(Commit(head, "pr")))
        fun begin(range: ScopeRange): String { notes.clear(); io.github.vatsarishabh22.reviewlens.ui.beginReview(project, ReviewSession(git), loaded, range, "All commits (1)")
            assertTrue(waitUntil { service.busy.ending == null && notes.any { "Exit review takes you back" in it.content } }); return notes.first { "Exit review takes you back" in it.content }.let { "${it.title} | ${it.content}" } }
        working = true
        assertEquals("Picked up where you left off | Your viewed files, comments, summary and picked commits are back. Read-only. Exit review takes you back to main.", begin(ScopeRange(loaded.start, head)))
        exit()
        assertEquals("said for that Start only", "Reviewing ${target.label} | Read-only. Exit review takes you back to main.", begin(ScopeRange(loaded.start, head)))
        working = false; load(); exit(); working = true
        assertEquals("another scope", "Reviewing ${target.label} | Read-only. Exit review takes you back to main.", begin(ScopeRange(head, head)))
    }

    fun `test a signed-out review refuses what needs the host with the reason, and an edit's box stays`() {
        val at = threadAt().let { it.copy(canResolve = true, comments = listOf(it.comments[0].copy(canDelete = true))) }; threadsNow = listOf(at)
        val seen = onFile { e ->
            working = false; service.reloadAccount(); assertTrue(waitUntil { service.lost != null && service.busy.ending == null }); pump(100); picks.set(0)
            fun said(act: () -> Unit): String { notes.clear(); act(); pump(200); return notes.joinToString { "${it.title} | ${it.content} | ${it.actions.map { a -> a.javaClass.simpleName }}" } }
            val save = said { openBox(e, thread = at, posted = at.comments[0]); boxField()!!.text = "mine"; call("save") } + " box=${boxField()?.text} ${typed()}"
            call("close"); val resolve = said { (call("resolveLink", at) as com.intellij.ui.components.ActionLink).doClick() }
            fun links(t: String) = com.intellij.util.ui.UIUtil.findComponentsOfType(e.contentComponent, com.intellij.ui.components.ActionLink::class.java).filter { it.text == t }
            links("Delete").first().doClick(); pump(200); val asked = links("Cancel").size
            val delete = said { links("Delete").last().doClick() } + " asked=$asked then=${links("Cancel").size}"
            val banner = io.github.vatsarishabh22.reviewlens.ui.ReviewBanner(); val menu = banner.javaClass.declaredMethods.single { it.name == "scopeMenu" }.apply { isAccessible = true }
            val commits = said { menu.invoke(banner, project, service.meta, javax.swing.JPanel(), true) }
            forgetThreads(); val view = io.github.vatsarishabh22.reviewlens.ui.ChangedFilesView(project, testRootDisposable); view.refresh()
            listOf(save, resolve, delete, commits, (field(view, "remarkNote") as javax.swing.JLabel).text, "picks=${picks.get()} edits=$edits")
        }
        val notSent = "Not sent: me is signed out | Nothing changed on GitHub. Exit and sign in, then try again. | [ExitReviewAction]"
        assertEquals(listOf("$notSent box=mine null", notSent, "$notSent asked=1 then=0", "Can't check for new commits: me is signed out | Exit and sign in, then try again. | [ExitReviewAction]", "me is signed out · showing only yours", "picks=0 edits=[]"), seen)
    }

    fun `test the Finish box of a signed-out review says so, exits on its button with the summary kept, and still marks as reviewed`() {
        loadLost(); tick(); pump(200); picks.set(0)
        val words = inFinish { box, _ -> box.text = "looks good"
            val all = com.intellij.util.ui.UIUtil.uiTraverser(finishPopup()!!.content).toList()
            fun button(t: String) = all.filterIsInstance<javax.swing.AbstractButton>().single { it.text == t }
            val said = all.filterIsInstance<javax.swing.text.JTextComponent>().filter { it.isVisible && it !== box }.map { it.text }.filter { it.isNotBlank() }
            val checking = all.filterIsInstance<javax.swing.JLabel>().filter { it.isVisible && "check" in it.text.orEmpty().lowercase() }.map { it.text }
            button("Mark as reviewed").doClick(); val mark = all.filterIsInstance<javax.swing.AbstractButton>().any { it.text == "Finish review" }
            button("Comment").doClick(); val asked = picks.get(); button("Exit to sign in").doClick(); "$said $checking mark=$mark picks=$asked" }
        waitUntil { !service.isActive && service.busy.ending == null }
        assertEquals("[me is signed out, so this can't be submitted yet. Your comments and summary are kept. 1 of 1 files viewed.] [] mark=true picks=0", words)
        assertEquals("exited, kept", "false looks good", "${service.isActive} ${savedReview().summary}")
        // marked as reviewed instead: finished, so nothing is kept to continue
        ReviewLifecycle(git).start(target, head); loadLost(); notes.clear()
        io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "", null) {}; assertTrue(waitUntil { notes.any { "Finished" in it.title } })
        assertEquals("Marked as reviewed. Nothing was posted to GitHub. Nothing was parked, so nothing to restore.", notes.single { "Finished" in it.title }.content)
    }

    fun `test A5 - a failed thread write while still lost starts no load`() {
        loadLost()
        val loads = service.loads
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait {
            io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).edit(ThreadComment("me", "x", "c1"), "y") { refusedWrites += "${it.message}" }
        }
        pump()
        assertEquals("loads started by a failed write while lost", 0, service.loads - loads)
        assertEquals("me", service.lost?.login)
    }

    private fun edit() {
        io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).edit(ThreadComment("me", "x", "c1"), "y") { refusedWrites += "${it.message}" }
        waitUntil(edt = false) { edits.isNotEmpty() }
    }

    /** The pick number the write went on, or null when it never went out. */
    private fun editedOn(): Int? = edits.firstOrNull()?.substringBefore(':')?.toInt()

    fun `test a write after a sign-in changed while a step holds the review goes on the new sign-in`() {
        loadWorking()
        val loaded = picks.get()
        val claim = hold(ReviewService.Ending.LOADING)
        ReviewService.signInChanged("github.com", "me") // signed in again: its load is owed behind the step
        edit()
        service.busy.release(claim)
        assertTrue("went on a pick made after the sign-in, not $loaded", (editedOn() ?: 0) > loaded)
    }

    /** A thread write run whole: the write and the threads read after it, its in-flight label gone. */
    private fun editDone() {
        val threads = io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project)
        threads.edit(ThreadComment("me", "x", "c1"), "y") { refusedWrites += "${it.message}" }
        assertTrue("the write finished", waitUntil { "c1" !in threads.pending })
    }

    fun `test a write while a sign-in's load is owed asks for no second load`() {
        loadWorking()
        val loads = service.loads
        val claim = hold(ReviewService.Ending.LOADING)
        ReviewService.signInChanged("github.com", "me") // its load owed behind the step
        editDone() // picks again for itself: the owed load is the one that loads
        service.busy.release(claim)
        pump()
        assertEquals("loads after the step let go", 1, service.loads - loads)
    }

    fun `test a sign-in change owed after a call's ask while a load runs still loads once that load ends`() {
        loadWorking()
        val loads = service.loads
        readGate = java.util.concurrent.CountDownLatch(1)
        ReviewService.signInChanged("github.com", "me") // its load runs, held at its Viewed read
        assertTrue("the load is reading", readEntered.waited())
        editDone() // a call's ask, owed while nothing else is
        ReviewService.signInChanged("github.com", "me") // a second sign-in change, owed after it
        readGate!!.countDown()
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        pump()
        assertEquals("the running load, then the sign-in change owed beside the call's ask", 2, service.loads - loads)
    }

    fun `test a write while a sign-in's load runs asks for no second load`() {
        loadWorking()
        val loads = service.loads
        readGate = java.util.concurrent.CountDownLatch(1)
        ReviewService.signInChanged("github.com", "me") // its load runs, held at its Viewed read
        assertTrue("the load is reading", readEntered.waited())
        editDone() // picks again for itself: the running load already loads as the new sign-in
        readGate!!.countDown()
        pump()
        assertEquals("loads for one sign-in", 1, service.loads - loads)
    }

    fun `test a write that finds gh working while a sign-in's load picks it lost goes out, and the review stays signed out`() {
        loadWorking()
        val gate = java.util.concurrent.CountDownLatch(1)
        working = false; pickGate = gate
        ReviewService.signInChanged("github.com", "me") // its load picks, finds me signed out, and waits
        assertTrue("the load picked", pickEntered.waited())
        working = true // gh auth login in a terminal, while that load is still on its way
        editDone()
        gate.countDown()
        assertTrue(waitUntil { service.lost != null && service.busy.ending == null && !service.owing }); pump(300)
        assertEquals("signed out by the load, though the account is back", "me", service.lost?.login)
        assertEquals("the write went out", listOf("c1=y"), edits.map { it.substringAfter(':') })
    }

    fun `test a write after the held host was refused goes on a pick made again`() {
        loadWorking()
        val loaded = picks.get()
        refused += loaded
        edit()
        assertTrue("went on a pick made again, not the refused $loaded", (editedOn() ?: 0) > loaded)
    }

    fun `test a review whose load met the keychain picks again on a write, and it lands`() {
        keychain = true
        load()
        assertNull("no loss known", service.lost)
        keychain = false; working = true
        edit()
        assertNotNull("the write went out", editedOn())
    }

    fun `test a load refused (401) picks again and asks the new pick once more`() {
        working = true
        refusing += picks.get() + 1 // the load's own pick: its token is done
        reads.set(0)
        load()
        assertEquals("asked once more as the new pick", 2, reads.get())
        assertEquals(listOf(null, io.github.vatsarishabh22.reviewlens.services.HostViewed.Status.HOST),
            listOf(service.lost, io.github.vatsarishabh22.reviewlens.services.HostViewed.of(project).status))
    }

    fun `test a failed write that left the held host refused loads the review again`() {
        loadWorking()
        val loads = service.loads
        writeRefusedThenFails = true
        io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).edit(ThreadComment("me", "x", "c1"), "y") { refusedWrites += "${it.message}" }
        waitUntil { service.loads != loads }
        assertEquals("loaded again", 1, service.loads - loads)
    }

    fun `test a keychain nobody answers costs one pick per load, per sign-in's load, per write and per Finish check`() {
        keychain = true
        val signInLoad = { ReviewService.signInChanged("github.com", "me"); assertTrue("the sign-in's load ran", waitUntil { service.busy.ending == null }) }
        val finishCheck = { io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).reload(); Unit }
        assertEquals("picks for a load, a sign-in's load, a write, Finish's check", listOf(1, 1, 1, 1),
            listOf({ load() }, signInLoad, { editDone() }, finishCheck).map { picks.set(0); it(); pump(300); picks.get() })
    }

    fun `test Finish's check refused (401) finds the review lost before Submit, with one load`() {
        loadWorking()
        val loads = service.loads
        threadsRefused = true
        io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).reload()
        assertTrue("lost as me after the refused check", waitUntil { service.lost?.login == "me" && service.busy.ending == null })
        pump(300)
        assertEquals("loads after the refused check", 1, service.loads - loads)
    }

    fun `test a review whose load met the keychain loads again when you sign in`() {
        keychain = true
        load()
        val loads = service.loads
        keychain = false; working = true
        ReviewService.signInChanged("github.com", "me")
        waitUntil { service.loads != loads }
        assertEquals("loaded again", 1, service.loads - loads)
    }

    fun `test a load never reuses the review's pick once its host was refused`() {
        loadWorking()
        val loaded = picks.get()
        refused += loaded
        load(ReviewService.Ending.SWITCHING) // a re-scope's load
        assertTrue("picked again after the refused $loaded", picks.get() > loaded)
        assertFalse("goes on a host not refused", service.account?.host?.refused ?: true)
    }

    fun `test a write refused (401) loads the review again, which finds it lost`() {
        loadWorking()
        val loads = service.loads
        writeRefused = true
        editDone()
        waitUntil { service.lost != null && service.busy.ending == null }
        pump(500)
        assertEquals("lost as me", "me", service.lost?.login)
        assertEquals("loads for one refused write", 1, service.loads - loads)
    }

    fun `test a failed write while the keychain still doesn't answer starts no load`() {
        keychain = true
        load()
        val loads = service.loads
        editDone()
        pump()
        assertNull("nothing lost while the keychain doesn't answer", service.lost)
        assertEquals("loads started by the failed write", 0, service.loads - loads)
    }

    fun `test a Finish refused midway, its undo refused too, finds the review lost`() {
        loadWorking()
        finishRefusedMidway = true
        // as Finish's Submit runs it (ReviewFlow): the failure goes to recheck
        val failed = runCatching { io.github.vatsarishabh22.reviewlens.services.ReviewDrafts.of(project).submit("", Verdict.COMMENT) }.onFailure(service::recheck)
        assertTrue("failed as the post did: ${failed.exceptionOrNull()?.message}", "can't tell" in failed.exceptionOrNull()?.message.orEmpty())
        waitUntil { service.lost != null }
        assertEquals("lost as me", "me", service.lost?.login)
    }

    fun `test a call that picks again and finds the account signed out finds the review lost`() {
        loadWorking()
        refused += picks.get(); working = false // a 401 left the held host refused, and gh holds no sign-in of me
        runCatching { service.callHost() }
        waitUntil { service.lost != null }
        assertEquals("lost as me", "me", service.lost?.login)
    }

    /** No account remembered: a review started before account.json existed (0.1.x). */
    private fun forgetAccountFile() { Files.deleteIfExists(git.gitDir.resolve("review-lens/account.json")); ReviewHosts.picked.clear() }

    fun `test a review lost with nothing remembered goes as nobody else, though another signed in since`() {
        forgetAccountFile()
        loadLost()
        asOther = true; asked.clear()
        runCatching { service.callHost() } // a thread write's or Finish's call picks again
        waitUntil { service.busy.ending == null }
        pump(500)
        assertEquals("asked for", emptyList<String>(), asked.distinct())
        assertEquals("still lost as me", "me", service.lost?.login)
    }

    fun `test a write refused (401) with nothing remembered, another account signed in, finds the review lost`() {
        forgetAccountFile()
        loadWorking()
        asOther = true; writeRefused = true; asked.clear()
        editDone()
        waitUntil { service.lost != null && service.busy.ending == null }
        assertEquals("lost as me", "me", service.lost?.login)
        assertEquals("picks after the first load asked with nothing remembered", emptyList<String>(), asked.filter { it == "null" })
    }

    /** A review on gh's token with nothing remembered, its first load's Viewed read naming [name]; the last pick's number. */
    private fun ghNamelessLoaded(name: String?): Int {
        forgetAccountFile(); ghNameless = true; viewerName = name; asked.clear()
        loadWorking()
        return picks.get()
    }

    fun `test a review on gh's token with nothing remembered remembers the viewer and goes on a pick asking gh for it by name`() {
        val last = ghNamelessLoaded("me")
        tick(); assertTrue(answered.waited()); editDone()
        assertEquals("remembered, asked for, tick and write on", "me [null, me] $last $last",
            "${AccountFile(git).login("github.com")} $asked ${sentOn.lastOrNull()} ${editedOn()}")
    }

    fun `test a review on gh's token with nothing remembered whose read by name is refused picks again, its ticks synced on the pick after`() {
        refusing += picks.get() + 2 // the pick asking gh for me by name: its token is done, the next one works
        val last = ghNamelessLoaded("me")
        assertEquals("synced on the pick after the refused one", "HOST lost=null [null, me, me] ${picks.get()}",
            "${io.github.vatsarishabh22.reviewlens.services.HostViewed.of(project).status} lost=${service.lost?.login} $asked $last")
    }

    fun `test a Viewed read refused twice whose next pick works reads it, its ticks sent on it`() {
        loadWorking()
        val n = picks.get(); refusing += n; refusing += n + 1 // the held pick and the one after it refused, the third works
        val r = reads.get(); said.clear()
        load()
        sentOn.clear(); tick(); assertTrue(answered.waited())
        assertEquals("read on the third pick, the tick sent on it, nothing said", "HOST reads=3 sent on=${n + 2} said=false",
            "${io.github.vatsarishabh22.reviewlens.services.HostViewed.of(project).status} reads=${reads.get() - r} sent on=${sentOn.lastOrNull()} said=${"GitHub didn't take your viewed ticks" in said}")
    }

    fun `test a Viewed read refused three times holds the last refused pick, says so, and a waiting tick recovers the review`() {
        loadWorking()
        val n = picks.get(); refusing += (n..n + 2) // three tokens refused; the pick after them works
        val r = reads.get(); said.clear()
        load()
        val after = "reads=${reads.get() - r} picks=${picks.get() - n} said=${"GitHub didn't take your viewed ticks" in said} lost=${service.lost?.login} usable=${service.account?.let { ReviewHosts.usable(git, it) }}"
        assertEquals("three reads, a fourth pick only to ask lost, the refused pick held and said", "reads=3 picks=3 said=true lost=null usable=false", after)
        sentOn.clear(); tick() // a reviewer who only ticks: the waiting tick asks, so the review recovers and sends it
        assertTrue("the tick sent on the pick after", answered.waited())
        assertEquals("synced, the tick sent on a pick after the refused ones", "HOST true",
            "${io.github.vatsarishabh22.reviewlens.services.HostViewed.of(project).status} ${(sentOn.lastOrNull() ?: 0) > n + 2}")
    }

    fun `test a nameless gh pick answering after two refusals still reads by name, never going on the nameless token`() {
        forgetAccountFile(); ghNameless = true; viewerName = "me"; working = true; asked.clear()
        val n = picks.get(); refusing += n + 1; refusing += n + 2 // the first two nameless picks refused, the third answers
        val r = reads.get()
        load()
        assertTrue(waitUntil { service.busy.ending == null })
        assertEquals("remembered, held by name, reads", "me me reads=4", "${AccountFile(git).login("github.com")} ${service.account?.remembered} reads=${reads.get() - r}")
    }

    fun `test a review on gh's token whose Viewed read named nobody remembers nothing and keeps its pick`() {
        val last = ghNamelessLoaded(null)
        editDone()
        assertEquals("remembered, asked for, write on", "null [null] $last", "${AccountFile(git).login("github.com")} $asked ${editedOn()}")
    }

    fun `test a review loaded with nothing remembered writes on the load's own pick, with no load again`() {
        forgetAccountFile()
        loadWorking()
        val loads = service.loads; val loaded = picks.get()
        editDone()
        pump(500)
        assertEquals("the write went on the load's pick", loaded, editedOn())
        assertEquals("loads started by the write", 0, service.loads - loads)
    }

    fun `test a review whose gh stand-in couldn't be asked loses nothing, and goes on once gh answers`() {
        standInStuck = true
        load()
        pump(500)
        assertNull("nothing lost while gh couldn't be asked", service.lost)
        assertEquals("notices while gh couldn't be asked", emptyList<String>(), said.filter { "signed in" in it })
        assertEquals("account.json still names me", "me", AccountFile(git).login("github.com"))
        standInStuck = false; working = true
        edit()
        assertNotNull("the write went out once gh answered", editedOn())
        assertNull(service.lost)
    }

    fun `test a write refused (401) after its review exited starts no load`() {
        loadWorking()
        exit()
        val loads = service.loads
        service.recheck(CliException("Bad credentials", refused = true)) // a write still out when Exit ran
        pump(500)
        assertEquals("loads after the review ended", 0, service.loads - loads)
        assertNull("nothing holds the busy state", service.busy.ending)
    }

    fun `test A6 - a sign-out elsewhere while a step holds the review leaves its host's name`() {
        loadWorking()
        val claim = hold(ReviewService.Ending.POSTING)
        try {
            ReviewHosts.picked.remove(git.root) // the cache holds no pick (another window signed out, nothing listed since): it names no host
            assertEquals("GitHub", service.hostName)
        } finally { service.busy.release(claim) }
    }

    fun `test A6 - a failed tick after the cache's pick went names the review's host`() {
        loadWorking()
        ReviewHosts.picked.remove(git.root) // the cache holds no pick: it names no host
        failure = CliException("timed out", timedOut = true)
        tick()
        assertTrue(answered.waited())
        pump(500)
        assertEquals(listOf("Can't reach GitHub right now"), said.filter { "Can't reach" in it })
    }

    fun `test A6 - a load that keeps the review's pick names its host when its read fails`() {
        loadWorking()
        ReviewHosts.picked.remove(git.root) // the cache holds no pick: it names no host
        readTimesOut = true
        load(ReviewService.Ending.SWITCHING) // a re-scope's load, on the review's own pick
        pump(300)
        assertEquals(listOf("Can't reach GitHub right now"), said.filter { "Can't reach" in it })
    }

    /** Your Sign out of me past its check, its pair removed, as when a review opened since ([ReviewService.signedOut] refuses any it sees). */
    private fun signOutHere() = ReviewService.removed("github.com", "me") { true }

    fun `test Sign out is refused while this window reviews or opens a review, nothing removed, forgotten or written`() {
        var removed = 0
        fun row(state: String): String {
            ReviewHosts.picked[git.root] = Pick(host(1), account = "me", remembered = "me")
            val out = ReviewService.signedOut(project, "github.com", "me") { removed++; true }
            return "$state: held=${out.held} waits=${out.waits?.let { "${it.window == project} opening=${it.opening}" }} removed=$removed pick kept=${ReviewHosts.picked[git.root]?.host != null} remembered=${AccountFile(git).login("github.com")}"
        }
        val opening = hold(ReviewService.Ending.LOADING).let { c -> row("opening").also { service.busy.release(c) } }
        loadWorking()
        val open = row("open")
        ReviewLifecycle(git).exit(); load()
        assertEquals(listOf("opening: held=false waits=true opening=true removed=0 pick kept=true remembered=me",
            "open: held=false waits=true opening=false removed=0 pick kept=true remembered=me",
            "home: held=true waits=null removed=1 pick kept=false remembered=me"), listOf(opening, open, row("home")))
    }

    fun `test a review in another window holds the Sign out of its own account only, named by its project`() {
        val other = com.intellij.testFramework.PlatformTestUtil.loadAndOpenProject(Files.createTempDirectory("rl-other"), testRootDisposable)
        fun waits(login: String, server: String = "github.com") = ReviewService.signOutWaits(other, server, login)?.let { "${it.window.name} opening=${it.opening}" }
        loadWorking()
        val open = listOf(waits("me"), waits("ME"), waits("octo"), waits("me", "gitlab.com"))
        ReviewLifecycle(git).exit(); load()
        assertEquals("open: me, ME, another account, another server; then ended", listOf("${project.name} opening=false", "${project.name} opening=false", null, null, null), open + waits("me"))
    }

    fun `test A3 - a Sign out during a load that picked before it leaves the review lost`() {
        loadWorking()
        readGate = java.util.concurrent.CountDownLatch(1)
        val claim = hold(ReviewService.Ending.SWITCHING)
        val load = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread { service.reload(claim) } // a re-scope's load
        assertTrue("the load's read is out", readEntered.waited())
        working = false // signed out: the token is gone, and gh holds no other sign-in of me
        signOutHere()
        readGate!!.countDown()
        load.get(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        service.busy.release(claim)
        waitUntil { service.lost != null && service.busy.ending == null }
        assertEquals("lost as me", "me", service.lost?.login)
    }

    fun `test a review that lost its sign-in keeps its account when it exits, so its card shows`() {
        loadWorking()
        working = false
        signOutHere()
        waitUntil { service.lost != null && service.busy.ending == null }
        exit(); pump(300)
        assertEquals("me", AccountFile(git).login("github.com"))
    }

    fun `test your Sign out while a re-scope holds the review sends no tick as the signed-out account until its load`() {
        // removed, not revoked: the old pick's token still works on the host, a new pick finds none
        val rows = listOf("a tick during the step", "the step's own load").map { row ->
            loadWorking()
            sent.clear()
            val claim = hold(ReviewService.Ending.SWITCHING)
            try {
                working = false
                signOutHere()
                tick()
                if (row == "the step's own load") service.reload(claim)
                pump(500)
                "$row: ${sent.size}"
            } finally { service.busy.release(claim); waitUntil { service.busy.ending == null }; working = true; exit(); ReviewLifecycle(git).start(target, head) } // signed out until it exits
        }
        assertEquals("ticks sent as the signed-out account while the step held the review",
            listOf("a tick during the step: 0", "the step's own load: 0"), rows)
    }

    fun `test your Sign out while a step holds the review redraws the sync line at once, never still saying synced`() {
        loadWorking()
        val viewed = io.github.vatsarishabh22.reviewlens.services.HostViewed.of(project)
        val redrawn = java.util.concurrent.atomic.AtomicInteger()
        service.onChanged(testRootDisposable) { redrawn.incrementAndGet() }
        val claim = hold(ReviewService.Ending.SWITCHING)
        try {
            val before = "${viewed.status.text("GitHub")}"
            pump(300); val drawn = redrawn.get()
            signOutHere(); pump(300)
            assertEquals("the line before, and redrawn while the step holds the review", "Synced with GitHub -> true Viewed kept on this laptop",
                "$before -> ${redrawn.get() > drawn} ${viewed.status.text("GitHub")}")
        } finally { service.busy.release(claim) }
    }

    fun `test your Sign out while a step holds the review keeps the tick for gh's same login, sent once by its load`() {
        loadWorking()
        sent.clear()
        val claim = hold(ReviewService.Ending.SWITCHING)
        try {
            signOutHere() // gh still holds me: the owed load goes on as it
            tick()
            service.reload(claim)
            pump(500)
            assertEquals("ticks sent while the step held the review", 0, sent.size)
        } finally { service.busy.release(claim) }
        assertTrue("the owed load sent the tick", waitUntil { sent.isNotEmpty() && service.busy.ending == null })
        pump(500)
        assertEquals("the tick, once, as gh's same login", 1, sent.size)
    }

    fun `test a step's load answers as its pick unless a Sign out's load is owed`() {
        val rows = listOf("a write that picked again", "a sign-in change", "a Sign out in another window").map { row ->
            loadWorking()
            val claim = hold(ReviewService.Ending.SWITCHING)
            try {
                if (row == "a write that picked again") { refused += picks.get(); editDone() } // asks only to recover
                else if (row == "a sign-in change") ReviewService.signInChanged("github.com", "me")
                else service.reloadAccount(drop = true)
                service.reload(claim)
                "$row: ${io.github.vatsarishabh22.reviewlens.services.HostViewed.of(project).status}"
            } finally { service.busy.release(claim); waitUntil { service.busy.ending == null }; edits.clear(); refused.clear() }
        }
        assertEquals("the step's load's Viewed answer", listOf("a write that picked again: HOST", "a sign-in change: HOST", "a Sign out in another window: LOCAL"), rows)
    }

    fun `test your Sign out while a sign-in's load reads sends no tick as the signed-out account until its own load`() {
        loadWorking()
        sent.clear()
        readGate = java.util.concurrent.CountDownLatch(1)
        var waited = -1
        ReviewService.signInChanged("github.com", "me") { _, _, w -> waited = w } // its load runs, held at its Viewed read on a pick made before the click
        assertTrue("the load is reading", readEntered.waited())
        working = false // removed, not revoked: that pick's token still works on the host
        signOutHere()
        tick()
        readGate!!.countDown()
        waitUntil { service.lost != null && service.busy.ending == null }
        pump(500)
        assertEquals("ticks sent as the signed-out account, and named sent by the sign-in", "sent=0 waited=0", "sent=${sent.size} waited=$waited")
    }

    /** Signing in on a review that couldn't be checked, one tick waiting: what the notice says waited and was sent, and what went. */
    private fun signedInAgainWithTick(): String {
        keychain = true; load()
        val asks = asked.size
        tick()
        // the tick's own ask (is the account back?) picks first, the keychain still asking: none of its loads races the sign-in's
        assertTrue("the tick asked", waitUntil(edt = false) { asked.size > asks }); pump(100); keychain = false
        working = true
        var waited = -1
        ReviewService.signInChanged("github.com", "me") { _, _, w -> waited = w }
        waitUntil { waited >= 0 && service.busy.ending == null }
        pump(500)
        return "waited=$waited sent=${sent.size}"
    }

    fun `test signing in again names the waiting tick sent when the host has a box for it`() =
        assertEquals("the notice and the host", "waited=1 sent=1", signedInAgainWithTick())

    fun `test signing in again names no tick sent for a file the host has no box for`() {
        unlisted = true
        assertEquals("the notice and the host", "waited=0 sent=0", signedInAgainWithTick())
    }

    /**
     * me ticks a.kt and the host confirms it, then the account switches to other as ReviewFlow runs it (claim, carry,
     * switchTo, load) on a review with commits since its scope, so only the old account's read can carry it; [during] runs
     * before the carry. Whether a.kt is still ticked, and how many ticks went on me's pick after [during].
     */
    private fun switchToOther(readFailedAtLoad: Boolean = false, tickOffline: Boolean = false, afterCarry: () -> Unit = {}, during: () -> Unit): String {
        loadWorking()
        if (!tickOffline) { tick(); assertTrue(answered.waited()); pump(300) }
        // offline at the review's last load: its pick holds a host, but no answer was kept to drop
        if (readFailedAtLoad) { readTimesOut = true; load(ReviewService.Ending.SWITCHING); readTimesOut = false }
        if (tickOffline) tick() // queued: no answer to send it under
        val old = picks.get(); viewedBy += old; sentOn.clear()
        val claim = hold(ReviewService.Ending.ACCOUNT)
        try {
            during()
            service.carry(claim, git, mapOf(target.key to "f".repeat(40))) // the pull request moved past the scope
            readTimesOut = false
            afterCarry()
            ReviewHosts.switchTo(git, kind.connect(git, "github.com", emptyList(), false, "other"))
            service.reload(claim)
        } finally { service.busy.release(claim) }
        waitUntil { service.busy.ending == null }
        pump(500)
        return "kept=${service.meta?.reviewed?.containsKey("a.kt")} sent on me=${sentOn.count { it <= old }}" +
            if (tickOffline) " sent on other=${sentOn.count { it > old }}" else ""
    }

    fun `test a switch alone carries a re-scoped review's ticks as the old account read them`() =
        assertEquals("kept=true sent on me=0", switchToOther {})

    fun `test a switch carries a re-scoped review's ticks when the old account is signed out elsewhere just before`() =
        // another window's Sign out of me: its drop lands before the carry, which still reads as me, never ticks as me
        assertEquals("kept=true sent on me=0", switchToOther { signedOutElsewhere() })

    fun `test a switch after a Sign out elsewhere sends no untick as the signed-out account`() =
        // the untick waits for the new account; the review keeps it (kept=false is the untick itself)
        assertEquals("kept=false sent on me=0", switchToOther { signedOutElsewhere(); tick() })

    fun `test a switch after the load's Viewed read failed still carries as the old account`() =
        assertEquals("kept=true sent on me=0", switchToOther(readFailedAtLoad = true) {})

    fun `test a tick queued with no answer goes as the new account after a switch`() =
        assertEquals("kept=true sent on me=0 sent on other=1", switchToOther(readFailedAtLoad = true, tickOffline = true) {})

    fun `test a switch whose repository can't be named still switches, by the saved reviews' rule`() {
        // origin a local path at the carry: the old account's read can't name the review's repository, and isn't asked
        val url = "git@github.com:acme/shop.git"
        assertEquals("kept=false sent on me=0", switchToOther(readFailedAtLoad = true, afterCarry = { sh("remote", "set-url", "origin", url) }) {
            sh("remote", "set-url", "origin", repo.toString())
        })
    }

    fun `test a switch reads nothing on a pick the host refused, by the saved reviews' rule`() =
        // a 401 left the pick refused (its token is done) and no answer: never read on it
        assertEquals("kept=false sent on me=0", switchToOther(readFailedAtLoad = true) { refused += picks.get() })

    fun `test a switch whose old account doesn't answer carries nothing for a review with commits since`() =
        // spec step 7: no answer from the old account takes the saved reviews' rule, which skips a scope short of the head
        assertEquals("kept=false sent on me=0", switchToOther { readTimesOut = true })

    /** Another window's Sign out of me, as [ReviewService.signedOut] runs it there: the cache forgets me, the review drops its answer. */
    private fun signedOutElsewhere() {
        gone += "me"
        ReviewHosts.forgetPicksNaming("github.com", "me"); ReviewHosts.remember(git, "github.com", "me")
        service.reloadAccount(drop = true)
    }

    /** A review loaded on Review Lens's own token as me; the pick number it holds. */
    private fun ownLoaded(): Int {
        ownHolds = true; loadWorking()
        val p = service.account
        assertEquals("own-token pick", "true me null", "${p?.host != null} ${p?.account} ${p?.cli}")
        return picks.get().also { sentOn.clear() }
    }

    /** other signs in on github.com, forgetting me's pair (Accounts.save). */
    private fun otherSignsIn(): List<String> {
        val heard = java.util.concurrent.CopyOnWriteArrayList<String>()
        gone += "me"
        ReviewService.signInChanged("github.com", "other", { p, out, tool -> heard += "${p == project} $out $tool" })
        return heard
    }

    /** What went on the ended pick [old] after the sign-in, a tick and a write made after it, and what the review goes as. */
    private fun afterReplaced(old: Int): String {
        tick(); editDone(); pump(500)
        val p = service.account; val l = service.lost
        return "ticks on ended=${sentOn.count { it <= old }} writes on ended=${edits.count { it.substringBefore(':').toInt() <= old }} " +
            "goes as=${p?.cli ?: p?.account} lost=${l?.login}"
    }

    fun `test another account's sign-in moves a review on the replaced own token to gh's same login`() {
        val old = ownLoaded()
        val heard = otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && heard.isNotEmpty() })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=gh lost=null", afterReplaced(old))
        assertEquals("heard as me going on through gh", listOf("true me gh"), heard)
    }

    fun `test another account's sign-in loses a review on the replaced own token, warned, its repository keeping the account`() {
        val old = ownLoaded(); ghHolds = false
        val heard = otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=me", afterReplaced(old))
        assertEquals("no tool goes on for it", emptyList<String>(), heard)
        exit()
        assertEquals("warned once, me remembered", "1 me", "${said.count { "is signed out" in it }} ${AccountFile(git).login("github.com")}")
    }

    fun `test another account's sign-in during a switch away says no handover for the account the review left`() {
        ownLoaded()
        val claim = hold(ReviewService.Ending.ACCOUNT)
        val heard = try { otherSignsIn().also { gone += "octo"; AccountFile(git).remember("github.com", "octo") } } finally { service.busy.release(claim) } // octo by gh
        assertTrue(waitUntil { service.busy.ending == null && !service.owing }); pump(300)
        assertEquals("goes on as octo by gh, me's handover unsaid", "octo gh []", "${service.account?.remembered} ${service.account?.cli} $heard")
    }

    /** An open review as gh's me switching to other, Review Lens's own, its Viewed read as other held while [change] ends other's pair. */
    private fun switchingWhile(change: () -> Unit): String {
        loadWorking()
        ownHolds = true; ghHolds = false
        val claim = hold(ReviewService.Ending.ACCOUNT)
        ReviewHosts.switchTo(git, kind.connect(git, "github.com", emptyList(), false, "other"))
        val gate = java.util.concurrent.CountDownLatch(1); readGate = gate
        val load = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread { service.reload(claim) }
        assertTrue("the switch's load is under way", readEntered.waited())
        val old = picks.get()
        gone += "other"; change()
        gate.countDown(); load.get(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        service.busy.release(claim)
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        return "${afterReplaced(old)} remembered=${AccountFile(git).login("github.com")}"
    }

    fun `test an account ended in another window while a review switches to it sends nothing on its token`() {
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=other remembered=other", switchingWhile { ReviewService.removed("github.com", "other") { true } })
    }

    fun `test an account replaced by another sign-in while a review switches to it sends nothing on its token`() {
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=other remembered=other", switchingWhile { ReviewService.signInChanged("github.com", "third") })
    }

    fun `test an account signed out after a switch to it was written but never loaded sends nothing on either account`() {
        loadWorking()
        ownHolds = true; ghHolds = false
        val claim = hold(ReviewService.Ending.ACCOUNT)
        service.carry(claim, git, emptyMap())
        ReviewHosts.switchTo(git, kind.connect(git, "github.com", emptyList(), false, "other"))
        service.busy.release(claim) // its load failed: the review still holds me's pick
        val old = picks.get()
        gone += "other"; ReviewService.removed("github.com", "other") { true }
        tick(); editDone() // the first call finds the account gone, and says so
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=other", afterReplaced(old))
    }

    fun `test a sign-in elsewhere during an open review's re-scope keeps its working pick, never asking a tool again`() {
        loadWorking()
        val before = service.account; val asks = picks.get()
        val claim = hold(ReviewService.Ending.SWITCHING)
        val gate = java.util.concurrent.CountDownLatch(1); readGate = gate
        val load = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread { service.reload(claim) }
        assertTrue("the re-scope's load is under way", readEntered.waited())
        standInStuck = true // gh asked again now would wait on its keychain prompt
        ReviewService.signInChanged("gitlab.com", "me"); ReviewService.removed("github.com", "octo") { true }
        gate.countDown(); load.get(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        service.busy.release(claim)
        assertEquals("picks made, same pick, lost", "0 true null", "${picks.get() - asks} ${service.account === before} ${service.lost?.login}")
    }

    fun `test another account's sign-in while a step holds the review sends nothing on the replaced token`() {
        val old = ownLoaded(); ghHolds = false
        val claim = hold(ReviewService.Ending.SWITCHING)
        try { otherSignsIn(); tick(); editDone(); service.reload(claim); tick() } finally { service.busy.release(claim) }
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        pump(500)
        assertEquals("ticks and writes on the replaced token", "0 0", "${sentOn.count { it <= old }} ${edits.count { it.substringBefore(':').toInt() <= old }}")
    }

    fun `test another account's sign-in forgets the cached picks naming the replaced account`() {
        ownLoaded()
        val elsewhere = repo.resolveSibling("elsewhere-${target.key}")
        ReviewHosts.picked[elsewhere] = service.account!!
        try {
            otherSignsIn()
            assertEquals("a cached pick naming me in another checkout", null, ReviewHosts.picked[elsewhere]?.host)
        } finally { ReviewHosts.picked.remove(elsewhere) }
    }

    fun `test another account's sign-in makes a checkout with no review pick again, never on the replaced own token`() {
        ownLoaded()
        val own = service.account!!
        runCatching { ReviewLifecycle(git).exit() }
        service.busy.claim(ReviewService.Ending.LOADING)?.let { service.reload(it); service.busy.release(it) }
        ReviewHosts.picked[git.root] = own
        assertSame("the list's cached pick, before", own, ReviewHosts.current(git))
        otherSignsIn(); pump(300)
        val start = ReviewHosts.of(git)
        assertEquals("Start's host after other signed in: picked again, not me's own token", "false gh", "${start === own.host} ${ReviewHosts.picked[git.root]?.cli}")
    }

    fun `test another account's sign-in remembers the replaced account for a review that remembered none, so its load asks for it by name`() {
        ownLoaded()
        AccountFile(git).forget("github.com", "me")
        val before = asked.size
        otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        assertEquals("the checkout's account, and who the load asked gh for", "me [me]",
            "${AccountFile(git).login("github.com")} ${asked.drop(before).take(1)}")
    }

    fun `test another account's sign-in remembers the replaced account for a review whose cached pick another window's pass forgot`() {
        ownLoaded()
        AccountFile(git).forget("github.com", "me")
        ReviewHosts.picked.remove(git.root) // another window's review went as me too: its pass forgot every pick naming me first
        val before = asked.size
        otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        assertEquals("the checkout's account, and who the load asked gh for", "me [me]", "${AccountFile(git).login("github.com")} ${asked.drop(before).take(1)}")
    }

    fun `test another account's sign-in leaves picks on gh's token and on another server alone`() {
        loadWorking(); ownHolds = false
        val gh = kind.connect(git, "github.com", emptyList(), false, "me")
        val own = Pick(gh.host, account = "me", remembered = "me")
        val gitlab = Pick(object : ReviewHost by gh.host!! { override val server = "gitlab.com" }, account = "me")
        val roots = listOf("own", "gh", "gitlab").associateWith { repo.resolveSibling("$it-${target.key}") }
        try {
            ReviewHosts.picked[roots.getValue("own")] = own; ReviewHosts.picked[roots.getValue("gh")] = gh; ReviewHosts.picked[roots.getValue("gitlab")] = gitlab
            otherSignsIn(); pump(300)
            assertEquals("own forgotten, gh and another server kept", "own=false gh=true gitlab=true",
                roots.entries.joinToString(" ") { (k, r) -> "$k=${ReviewHosts.picked[r]?.host != null}" })
        } finally { roots.values.forEach { ReviewHosts.picked.remove(it) } }
    }

    fun `test your Sign out remembers the account for a review that remembered none and whose cached pick another pass forgot`() {
        ownLoaded()
        AccountFile(git).forget("github.com", "me")
        ReviewHosts.picked.remove(git.root) // another window's sign-in as me forgot every pick naming me first
        ghNameless = true; viewerName = "other" // gh's own active account is other: a nameless pick would go as it
        val before = asked.size
        signOutHere()
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        assertEquals("the checkout's account, and who the load asked gh for", "me [me]", "${AccountFile(git).login("github.com")} ${asked.drop(before).take(1)}")
    }

    fun `test your Sign out loads again a review whose pick named nobody, writing no account to its checkout`() {
        forgetAccountFile(); keychain = true; working = true // the keychain didn't answer: a pick naming nobody
        load()
        assertTrue("a review the Sign out loads again", service.goesAs("github.com", "me"))
        val loads = service.loads
        signOutHere()
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        assertEquals("loaded again, no account written for it", "true null", "${service.loads > loads} ${AccountFile(git).login("github.com")}")
    }

    /** A checkout with no review whose next pick, made on [pick]'s thread, is held under way while [change] runs: what it kept and gave. */
    private fun pickUnderWay(pick: () -> Pick?, change: () -> Unit): String {
        ownLoaded()
        runCatching { ReviewLifecycle(git).exit() }
        load()
        ReviewHosts.picked.remove(git.root)
        val gate = java.util.concurrent.CountDownLatch(1); pickGate = gate
        val made = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().submit<Pick?> { pick() }
        try { assertTrue("the pick is under way", pickEntered.waited()); change() } finally { gate.countDown() }
        val p = made.get(10, java.util.concurrent.TimeUnit.SECONDS)
        val kept = ReviewHosts.picked[git.root]
        return "gave=${p?.account ?: p?.cli} kept=${kept?.account ?: kept?.cli} same=${p === kept}"
    }

    fun `test a pick under way while another account signs in is made again, never kept or given on the replaced own token`() {
        assertEquals("gave=gh kept=gh same=true", pickUnderWay({ ReviewHosts.now(git) }) { otherSignsIn() })
    }

    fun `test a list's pick under way while you sign out is made again, never kept or given on the removed own token`() {
        assertEquals("gave=gh kept=gh same=true", pickUnderWay({ ReviewHosts.forList(git) }) {
            signOutOfMe() })
    }

    fun `test a switch whose pick was made before a sign-in change writes the account and keeps no pick, so the next call picks again`() {
        loadWorking(); ownHolds = false
        val own = Pick(kind.connect(git, "github.com", emptyList(), false, "me").host, account = "me", remembered = "me")
        val since = ReviewHosts.forgetCount()
        otherSignsIn(); pump(300)
        ReviewHosts.switchTo(git, own, since)
        assertEquals("the account written, the pick kept", "me null", "${AccountFile(git).login("github.com")} ${ReviewHosts.picked[git.root]?.host}")
    }

    fun `test a cancellation thrown by blocking code in an owed load frees the review, which loads again when the next step ends`() {
        loadWorking()
        refused += picks.get() // the held pick refused: a call picks again and owes the load that recovers the review
        cancels = true
        try {
            service.callHost()
            assertTrue("its load failed and said so", waitUntil { "Couldn't load the review again" in said })
        } finally { cancels = false }
        assertEquals("said as cancelled, never by its class", "Your account changed, and reading the review was cancelled. It loads again when your next step ends.",
            notes.last { it.title == "Couldn't load the review again" }.content)
        val freed = "ending=${service.busy.ending}"
        load(ReviewService.Ending.SWITCHING) // a re-scope's: its end runs the owed load again
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        assertEquals("freed, then loaded", "ending=null owing=false", "$freed owing=${service.owing}")
    }

    fun `test a failed sign-in load's warning is about the review, so the review's end expires it`() {
        loadFailsThen({ service.reloadAccount() })
        assertTrue(io.github.vatsarishabh22.reviewlens.ui.endsWithReview(notes.last { it.title == "Couldn't load the review again" }))
    }

    fun `test a background step's failure about the review goes with Exit, one about anything else stays`() {
        loadWorking()
        fun failed(title: String) = notes.lastOrNull { it.title == "$title failed" }
        // the review's own step, failing for real: a re-scope onto another review
        val other = ReviewTarget.forPr(next.incrementAndGet(), "o", "pr", "main", unit = ReviewUnit.PR)
        io.github.vatsarishabh22.reviewlens.ui.beginReview(project, io.github.vatsarishabh22.reviewlens.services.ReviewSession(git),
            io.github.vatsarishabh22.reviewlens.services.LoadedTarget(other, head, head, emptyList()), ScopeRange(head, head), "All")
        // a step about something else (a Sign out, a list), whatever runs meanwhile
        io.github.vatsarishabh22.reviewlens.ui.background(project, "Signing out of github.com", { throw CliException("no keychain") }, current = { true })
        assertTrue("both said: ${notes.map { it.title }}", waitUntil { failed("Starting review of ${other.label}") != null && failed("Signing out of github.com") != null })
        val said = listOf("Starting review of ${other.label}", "Signing out of github.com").map { t -> failed(t)!! }
        exit()
        assertEquals(listOf("Starting review of ${other.label} failed ERROR expires", "Signing out of github.com failed ERROR stays"),
            said.map { "${it.title} ${it.type} ${if (it.isExpired) "expires" else "stays"}" })
    }

    fun `test the re-scope menu opens while nothing or a sign-in's load holds the review, never under Finish, Exit or another step`() {
        loadWorking()
        val rows = listOf(null, ReviewService.Ending.SIGN_IN, ReviewService.Ending.POSTING, ReviewService.Ending.EXITING, ReviewService.Ending.SWITCHING, ReviewService.Ending.ACCOUNT).map { e ->
            val c = e?.let { hold(it) }
            try { "$e=${service.rescopes(target.key)}" } finally { c?.let(service.busy::release) }
        }
        assertEquals("null=true SIGN_IN=true POSTING=false EXITING=false SWITCHING=false ACCOUNT=false another=false",
            rows.joinToString(" ") + " another=${service.rescopes("not-this-review")}")
    }

    /** A review left as [setUp] made it, then other signs in: whether it loaded again, what it went as, its loss. */
    private fun untouchedBy(signIn: () -> Unit, setUp: () -> Unit): String {
        setUp()
        val loads = service.loads; val before = service.account; val lostBefore = service.lost
        signIn(); pump(800)
        return "loads=${service.loads - loads} same pick=${service.account === before} lost=${service.lost?.login}".also {
            assertEquals("loss unchanged", lostBefore, service.lost)
        }
    }

    fun `test another account's sign-in leaves a review on gh's same login alone`() =
        assertEquals("loads=0 same pick=true lost=null", untouchedBy({ otherSignsIn() }) { loadWorking() })

    fun `test another account's sign-in leaves a review already lost as the account alone`() =
        assertEquals("loads=0 same pick=true lost=me", untouchedBy({ otherSignsIn() }) {
            ownHolds = true; accountKept = true; ghHolds = false; gone += "me"; load()
            assertEquals("lost own pick", "false me null", "${service.account?.host != null} ${service.account?.account} ${service.account?.cli}")
        })

    fun `test another account's sign-in on another server leaves the review alone`() =
        assertEquals("loads=0 same pick=true lost=null", untouchedBy({ ReviewService.signInChanged("gitlab.com", "other") }) { ownLoaded() })

    fun `test signing in again as the same login in another case ends nothing`() {
        ownLoaded()
        ReviewService.signInChanged("github.com", "ME")
        assertTrue(waitUntil { service.busy.ending == null })
        tick(); assertTrue(answered.waited()); pump(500)
        assertEquals("whom a sign-in replaces: as ME, as other, on another server", listOf(null, "me", null),
            listOf("github.com" to "ME", "github.com" to "other", "gitlab.com" to "other").map { (server, login) -> ReviewHosts.replacedBy(service.account!!, server, login) })
        assertEquals("lost, and the tick sent", "lost=null sent=1", "lost=${service.lost?.login} sent=${sentOn.size}")
    }

    fun `test a switch carries a re-scoped review's ticks when another account signs in just before`() {
        ownHolds = true
        // decision A: the carry reads the replaced account once, sending nothing
        assertEquals("kept=true sent on me=0", switchToOther { otherSignsIn() })
    }

    /** Your Sign out of me here whose keychain didn't answer, the pair gone before it when [pairGone]: whether it threw. */
    private fun signOutTimesOut(pairGone: Boolean): String = runCatching {
        ReviewService.removed("github.com", "me") { if (pairGone) gone += "me"; throw CliException("Your keychain didn't answer", timedOut = true) }
    }.exceptionOrNull().let { "threw=${it != null}" }

    fun `test your Sign out whose keychain timed out after the pair went loads the review again, nothing going on the removed token`() {
        val old = ownLoaded(); ghHolds = false
        assertEquals("threw=true", signOutTimesOut(pairGone = true))
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=me", afterReplaced(old))
    }

    fun `test your Sign out whose keychain timed out with the pair kept goes on as me`() {
        ownLoaded(); val loads = service.loads
        assertEquals("threw=true", signOutTimesOut(pairGone = false))
        assertTrue(waitUntil { service.busy.ending == null && service.loads > loads })
        pump(300)
        val p = service.account
        assertEquals("goes on as me's own token", "true me null lost=null", "${p?.host != null} ${p?.account} ${p?.cli} lost=${service.lost?.login}")
    }

    fun `test your Sign out the keychain refused before anything was removed leaves the review as it was`() {
        ownLoaded(); val loads = service.loads
        val threw = runCatching { ReviewService.removed("github.com", "me") { throw CliException("Your keychain refused", unsent = true) } }.isFailure
        pump(300); tick(); assertTrue(answered.waited()); pump(300)
        assertEquals("threw=true loads=0 sent=1 lost=null", "threw=$threw loads=${service.loads - loads} sent=${sentOn.size} lost=${service.lost?.login}")
    }

    fun `test a review loaded while the keychain couldn't be read asks again on a tick and sends what waited`() {
        ownHolds = true; keychain = true; load()
        assertEquals("no host, not lost", "false null", "${service.account?.host != null} ${service.lost?.login}")
        tick(); pump(300)
        assertEquals("still unread, nothing sent", "false 0", "${service.account?.host != null} ${sentOn.size}")
        keychain = false; working = true
        tick(); tick()
        assertTrue("what waited is sent", answered.waited()); assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        assertEquals("goes on", "true null", "${service.account?.host != null} ${service.lost?.login}")
    }

    fun `test your Sign out whose keychain timed out while a step holds the review sends nothing on the removed token`() {
        val old = ownLoaded(); ghHolds = false
        val claim = hold(ReviewService.Ending.SWITCHING)
        try { signOutTimesOut(pairGone = true); tick(); editDone(); service.reload(claim); tick() } finally { service.busy.release(claim) }
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        pump(500)
        assertEquals("ticks and writes on the removed token", "0 0", "${sentOn.count { it <= old }} ${edits.count { it.substringBefore(':').toInt() <= old }}")
    }

    fun `test your Sign out reloads a review that began going as me while the keychain was removing it`() {
        assertFalse("no review yet", service.isActive)
        var old = 0; ghHolds = false
        ReviewService.signedOut(project, "github.com", "me") { old = ownLoaded(); gone += "me"; true }
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=me", afterReplaced(old))
    }

    /** The review's state file unreadable while [change] owes its load, so that load throws; the file back, and [next] step's end. */
    private fun loadFailsThen(change: () -> Unit, between: () -> Unit = {}, next: (loads: Int) -> Unit = { loads ->
        load(ReviewService.Ending.SWITCHING) // a re-scope's: its end runs the owed load again
        assertTrue(waitUntil { service.busy.ending == null && service.loads > loads + 1 })
    }): String {
        val state = git.root.resolve(".git/review-lens/active.json"); val good = java.nio.file.Files.readString(state)
        java.nio.file.Files.writeString(state, "{not json")
        val loads = service.loads
        try {
            change()
            assertTrue("its load failed and said so", waitUntil { "Couldn't load the review again" in said })
            between()
        } finally { java.nio.file.Files.writeString(state, good) } // a failure here never leaves the shared service's loads failing
        next(loads)
        pump(500)
        return "said=${said.count { it == "Couldn't load the review again" }} lost=${service.lost?.login}"
    }

    /** Between the failed load and the next step: a write and a tick, counted on the token pick [old] went on. */
    private fun nothingOn(old: Int, out: MutableList<String>) {
        val e0 = edits.size; editDone(); tick(); pump(500)
        out += "writes on ended=${edits.drop(e0).count { it.substringBefore(':').toInt() <= old }} ticks on ended=${sentOn.count { it <= old }}"
    }

    fun `test a load owed while a failed one ran runs at that one's end, never waiting for the next step`() {
        val index = git.root.resolve(".git/index"); val good = java.nio.file.Files.readAllBytes(index)
        val first = java.util.concurrent.CountDownLatch(1); val second = java.util.concurrent.CountDownLatch(1)
        working = true; pickGate = first
        try {
            service.reloadAccount() // its load picks and waits
            assertTrue("the load picked", pickEntered.waited())
            java.nio.file.Files.write(index, "not an index".toByteArray()) // its list of files fails after the pick
            service.reloadAccount() // owed while that load runs
            pickGate = second
            first.countDown()
            assertTrue("the first failed and said so", waitUntil { "Couldn't load the review again" in said })
            java.nio.file.Files.write(index, good)
            second.countDown()
            assertTrue("the load owed meanwhile ran at once", waitUntil { !service.owing && service.busy.ending == null })
            assertEquals("said once", 1, said.count { it == "Couldn't load the review again" })
        } finally { pickGate = null; first.countDown(); second.countDown(); java.nio.file.Files.write(index, good) }
    }

    fun `test a failed sign-in load waits for the next step's end, never running again at once`() {
        var meanwhile = ""
        val after = loadFailsThen({ working = true; service.reloadAccount() }, between = {
            val loads = service.loads; pump(1_000)
            meanwhile = "loads=${service.loads - loads} said=${said.count { it == "Couldn't load the review again" }} owed=${service.owing}"
        })
        assertEquals("loads=0 said=1 owed=true", meanwhile)
        assertEquals("said=1 lost=null", after)
    }

    fun `test calls while a failed sign-in load waits only pick again, and it runs once when the next step ends`() {
        loadWorking()
        var meanwhile = ""
        val after = loadFailsThen({ service.reloadAccount() }, between = {
            val loads = service.loads; val warned = said.count { it == "Couldn't load the review again" }
            repeat(2) { runCatching { service.callHost() }; pump(1_000) }
            meanwhile = "loads=${service.loads - loads} said again=${said.count { it == "Couldn't load the review again" } - warned} owed=${service.owing}"
        })
        assertEquals("two calls meanwhile", "loads=0 said again=0 owed=true", meanwhile)
        assertEquals("said=1 lost=null", after)
    }

    fun `test a call while a sign-in load fails leaves it waiting for the next step, never running again at once`() {
        loadWorking()
        val index = git.root.resolve(".git/index"); val good = java.nio.file.Files.readAllBytes(index)
        val gate = java.util.concurrent.CountDownLatch(1)
        var meanwhile = ""
        working = true; pickGate = gate
        try {
            val loads = service.loads
            service.reloadAccount() // its load picks and waits
            assertTrue("the load picked", pickEntered.waited())
            java.nio.file.Files.write(index, "not an index".toByteArray()) // its list of files fails after the pick
            runCatching { service.callHost() } // a call's ask while that load runs
            gate.countDown()
            assertTrue("the load failed and said so", waitUntil { "Couldn't load the review again" in said })
            pump(1_500)
            meanwhile = "loads=${service.loads - loads} said=${said.count { it == "Couldn't load the review again" }} owed=${service.owing}"
        } finally { pickGate = null; gate.countDown(); java.nio.file.Files.write(index, good) }
        assertEquals("loads=0 said=1 owed=true", meanwhile)
        load(ReviewService.Ending.SWITCHING) // the next step's end runs it
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
    }

    fun `test after a failed sign-in load ran again, a call on a pick that stopped working still loads the review`() {
        loadWorking()
        loadFailsThen({ service.reloadAccount() })
        val loads = service.loads
        refused += picks.get() // the held pick the step's load made is refused now
        runCatching { service.callHost() }
        assertTrue("the call's ask loaded the review", waitUntil { service.busy.ending == null && service.loads > loads })
    }

    fun `test your Sign out whose load failed sends nothing on the removed token and loads again when the next step ends`() {
        val old = ownLoaded(); ghHolds = false
        val between = mutableListOf<String>()
        val after = loadFailsThen({ signOutOfMe() }, between = { nothingOn(old, between) })
        assertEquals("between the failure and the next step", listOf("writes on ended=0 ticks on ended=0"), between)
        assertEquals("said=1 lost=me sent on ended=0", "$after sent on ended=${sentOn.count { it <= old }}")
    }

    fun `test another account's sign-in whose load failed sends nothing on the replaced token and ends it when the next step ends`() {
        val old = ownLoaded(); ghHolds = false
        val between = mutableListOf<String>()
        val after = loadFailsThen({ otherSignsIn() }, between = { nothingOn(old, between) })
        assertEquals("between the failure and the next step", listOf("writes on ended=0 ticks on ended=0"), between)
        assertEquals("said=1 lost=me sent on ended=0", "$after sent on ended=${sentOn.count { it <= old }}")
    }

    fun `test signing in again whose load failed recovers the review when the next step ends`() {
        loadUnasked()
        val heard = java.util.concurrent.CopyOnWriteArrayList<String>()
        val after = loadFailsThen({ working = true; ReviewService.signInChanged("github.com", "me") { _, lost, _ -> heard += "lost=$lost" } })
        assertEquals("said=1 lost=null heard=[lost=false]", "$after heard=$heard")
    }

    fun `test a call's ask to load again that failed recovers the review when the next step ends`() {
        loadUnasked()
        assertEquals("said=1 lost=null", loadFailsThen({ working = true; service.reloadAccount() }))
    }

    fun `test a merge request that couldn't be checked, which reads no Viewed, recovers on a write that finds the account working`() {
        ReviewLifecycle(git).exit()
        val mr = ReviewTarget.forPr(next.incrementAndGet(), "t", "pr", "main", unit = ReviewUnit.MR)
        ReviewLifecycle(git).start(mr, head)
        ReviewMeta.change(git, mr.key) { ReviewMeta(mr, ScopeRange(git.revParse("main"), head), "All", emptyMap()) }
        loadUnasked()
        assertEquals("no Viewed read on a merge request", 0, reads.get())
        working = true
        edit()
        assertTrue("still lost as ${service.lost?.login} with the account working", recovered())
        assertNotNull("the write went out", editedOn())
    }

    private val inlays get() = io.github.vatsarishabh22.reviewlens.ui.CommentInlays.of(project)
    private fun field(o: Any, name: String): Any? = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o)
    private fun call(name: String, vararg args: Any?): Any? = inlays.javaClass.declaredMethods.single { it.name == name && it.parameterCount == args.size }.apply { isAccessible = true }.invoke(inlays, *args)
    private fun boxField() = field(inlays, "box")?.let { field(it, "text") as com.intellij.ui.EditorTextField }
    private fun openBox(e: com.intellij.openapi.editor.Editor, line: Int = 1, thread: ReviewThread? = null, posted: ThreadComment? = null) = call("open", e, line, null, thread, posted, null, null, false)
    private fun threadAt(line: Int? = 1, commit: String? = head, by: String? = null, id: String = "T", comment: String = "C") = ReviewThread(id, "a.kt", line, 1, false, commit, by != null, by, "u", false,
        listOf(ThreadComment("dan", "int() raises here", comment, canEdit = true)))

    /** The open box as [e] draws it: hidden, or every word of the card it stands in, its buttons last. */
    private fun boxSeen(e: com.intellij.openapi.editor.Editor): String {
        val box = boxField() ?: return "no box"
        if (!javax.swing.SwingUtilities.isDescendingFrom(box, e.contentComponent)) return "HIDDEN '${box.text}'"
        val card = generateSequence(box as java.awt.Container) { it.parent }.takeWhile { it !== e.contentComponent }.last()
        val words = com.intellij.util.ui.UIUtil.uiTraverser(card).mapNotNull { (it as? javax.swing.text.JTextComponent)?.text ?: (it as? javax.swing.JLabel)?.text }.filter { it.isNotBlank() }
        val buttons = com.intellij.util.ui.UIUtil.findComponentsOfType(card as javax.swing.JComponent, javax.swing.JButton::class.java).filter { it !is com.intellij.ui.components.ActionLink || it.text == "Fold" }.map { it.text }
        return "'${box.text}' ${(words + "").joinToString(" / ")}$buttons"
    }

    /** [body] with a.kt's editor over a review with [threadsNow] read, its box let go at the end. */
    private fun <T> onFile(body: (com.intellij.openapi.editor.Editor) -> T): T {
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, repo.toString(), repo.toRealPath().toString())
        loadWorking(); pump(200)
        val file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(service.git!!.root.resolve("a.kt"))!!
        val doc = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(file)!!
        val factory = com.intellij.openapi.editor.EditorFactory.getInstance()
        val e = factory.createEditor(doc, project, com.intellij.openapi.editor.EditorKind.MAIN_EDITOR)
        return try { inlays; pump(200); body(e) } finally { call("close"); factory.releaseEditor(e) }
    }

    /** The host's threads become [now], read again as after any write. */
    private fun threadsBecome(now: List<ReviewThread>) { threadsNow = now; io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).reload(); pump(300) }

    fun `test a box with text stays in sight whatever happens to its thread, saying why`() {
        val at = threadAt(); threadsNow = listOf(at)
        val now = linkedMapOf("moved to another line" to listOf(threadAt(line = 2)), "outdated" to listOf(threadAt(line = null, commit = null)), "not on this scope" to listOf(threadAt(commit = "f".repeat(40))),
            "resolved" to listOf(threadAt(by = "dan")), "deleted" to emptyList(), "its comment deleted" to listOf(threadAt(comment = "D")))
        val seen = onFile { e -> com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { e.document.setReadOnly(false); e.document.setText("v2\nmore\n") }
            listOf(null, at.comments[0]).flatMap { posted -> now.map { (what, threads) ->
                threadsBecome(listOf(at)); openBox(e, thread = at, posted = posted); boxField()!!.text = "mine"; pump(100)
                threadsBecome(threads)
                "${if (posted == null) "reply" else "edit"}, $what: ${boxSeen(e)}".also { call("close") }
            } } }
        val keys = com.intellij.openapi.keymap.KeymapUtil.getShortcutsText(com.intellij.openapi.actionSystem.CommonShortcuts.getCtrlEnter().shortcuts)
        val reply = "Posted when you finish the review · $keys reply · Esc cancel / [Cancel, Reply]"; val save = "Saved on GitHub at once · $keys save · Esc cancel / [Cancel, Save]"
        val elsewhere = "This thread isn't on the version you're reading."
        fun loose(title: String, why: String, end: String) = "'mine' $title / “int() raises here” / $why / $end"
        assertEquals(listOf(
            "reply, moved to another line: IN ITS THREAD $reply",
            "reply, outdated: ${loose("Your reply to dan", "$elsewhere You can still reply.", reply)}", "reply, not on this scope: ${loose("Your reply to dan", "$elsewhere You can still reply.", reply)}",
            "reply, resolved: IN ITS THREAD, dan resolved this thread. Your reply still posts, and it stays resolved. $reply",
            "reply, deleted: ${loose("Your reply to dan", "This thread was deleted on GitHub, so your reply has nowhere to go. Copy your text to keep it.", "Esc cancel / [Cancel, Copy text]")}",
            "reply, its comment deleted: IN ITS THREAD $reply",
            "edit, moved to another line: IN ITS THREAD $save",
            "edit, outdated: ${loose("Your edited comment", "$elsewhere You can still save your edit.", save)}", "edit, not on this scope: ${loose("Your edited comment", "$elsewhere You can still save your edit.", save)}",
            "edit, resolved: IN ITS THREAD $save",
            "edit, deleted: ${loose("Your edited comment", "This comment was deleted on GitHub, so there is nothing left to edit. Copy your text to keep it.", "Esc cancel / [Cancel, Copy text]")}",
            "edit, its comment deleted: ${loose("Your edited comment", "This comment was deleted on GitHub, so there is nothing left to edit. Copy your text to keep it.", "Esc cancel / [Cancel, Copy text]")}",
        ).joinToString("\n"), seen.map { s ->
            // a box in its own thread's card: the thread's words are not this test's, the note and the box's foot are
            if ("HIDDEN" in s) s else if ("“int()" in s) s.substringBefore("'mine'") + "'mine' " + s.substring(maxOf(s.indexOf("Your reply to"), s.indexOf("Your edited comment"))) else s.substringBefore(": ") + ": IN ITS THREAD" + (if ("dan resolved this" in s) ", dan resolved this thread. Your reply still posts, and it stays resolved." else "") + " " + s.substring(s.lastIndexOf(if ("Saved on" in s) "Saved on" else "Posted when")).replace("/ Reply… / [", "/ [")
        }.joinToString("\n"))
    }

    fun `test an edit the host refuses comes back in sight though its thread moved, and another box opens once it's cancelled`() {
        val at = threadAt(); threadsNow = listOf(at)
        onFile { e ->
            openBox(e, thread = at, posted = at.comments[0]); boxField()!!.text = "mine"
            editFails = true; threadsNow = listOf(threadAt(line = null, commit = null)); call("save")
            assertTrue("refused", waitUntil { boxField() != null }); pump(200)
            assertTrue(boxSeen(e), "Your edit isn't confirmed on GitHub. Save sends it again. This thread isn't on the version you're reading." in boxSeen(e))
            call("close"); openBox(e); assertEquals("a new box", "", boxField()?.text)
        }
    }

    fun `test saving on a deleted thread copies the text, never a reply that can't post`() {
        val at = threadAt(); threadsNow = listOf(at)
        onFile { e ->
            openBox(e, thread = at); boxField()!!.text = "mine"; threadsBecome(emptyList()); call("save")
            assertEquals("no box, no draft, copied", "null 0 mine [Your text is on the clipboard.]", "${boxField()} ${service.meta?.drafts.orEmpty().size} ${com.intellij.openapi.ide.CopyPasteManager.getInstance().getContents<String>(java.awt.datatransfer.DataFlavor.stringFlavor)} ${notes.filter { it.title == "Copied" }.map { it.content }}")
        }
    }

    fun `test a pending reply being edited keeps its new text when its thread is deleted meanwhile`() {
        val at = threadAt(); threadsNow = listOf(at)
        onFile { e ->
            openBox(e, thread = at); boxField()!!.text = "old"; call("save"); pump(100)
            val draft = service.meta!!.drafts.orEmpty().single()
            call("open", e, 1, draft, at, null, null, null, false); boxField()!!.text = "new"; threadsBecome(emptyList()); call("save")
            assertEquals("no box, the draft and the clipboard hold it", "null [new] new", "${boxField()} ${service.meta!!.drafts.orEmpty().map { it.body }} ${com.intellij.openapi.ide.CopyPasteManager.getInstance().getContents<String>(java.awt.datatransfer.DataFlavor.stringFlavor)}")
        }
    }

    fun `test a box on a file left empty stays in sight`() {
        val seen = onFile { e ->
            openBox(e); boxField()!!.text = "mine"
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { e.document.setReadOnly(false); e.document.setText("") }
            service.update { it.copy() }; pump(200); boxSeen(e)
        }
        assertTrue(seen, seen.startsWith("'mine'"))
    }

    fun `test an edit standing alone says its comment was deleted once a read lacks it`() {
        val at = threadAt(); threadsNow = listOf(at)
        val seen = onFile { e -> openBox(e, thread = at, posted = at.comments[0]); boxField()!!.text = "mine"
            // the thread stays listed, only the comment goes: nothing else the card shows changes
            listOf("C", "D").map { threadsBecome(listOf(threadAt(line = null, commit = null, comment = it))); "deleted" in boxSeen(e) } }
        assertEquals(listOf(false, true), seen)
    }

    fun `test a box is not called deleted while its threads weren't read`() {
        val at = threadAt(); threadsRefused = true // the load's read fails: no threads known
        val seen = onFile { e -> openBox(e, thread = at); boxField()!!.text = "mine"; pump(200); boxSeen(e) }
        assertTrue(seen, "deleted" !in seen && "HIDDEN" !in seen)
    }

    fun `test a comment on a line the file no longer has stands under its last line`() {
        assertEquals("'mine'", onFile { e -> openBox(e, line = 40); boxField()!!.text = "mine"; pump(100); boxSeen(e).substringBefore("' ") + "'" })
    }

    fun `test an edit of a posted comment being typed at Exit is back on its comment at the next Start, or says why not`() {
        val at = threadAt(); fun now(c: ThreadComment?) = listOf(at.copy(comments = listOf(ThreadComment("dan", "first", "F")) + listOfNotNull(c)))
        val mine = at.comments[0]
        val meanwhile = linkedMapOf("nothing" to now(mine), "changed on the host" to now(mine.copy(body = "theirs")), "already says it" to now(mine.copy(body = "mine\r\nnew\n")),
            "deleted" to now(null), "its thread deleted" to emptyList(), "not yours to edit" to now(mine.copy(canEdit = false)))
        val seen = meanwhile.map { (what, threads) ->
            threadsNow = listOf(at); edits.clear()
            onFile { e ->
                openBox(e, thread = at, posted = mine); boxField()!!.text = "mine\nnew"; notes.clear(); exit()
                val atExit = notes.count { "Your " in it.title }
                threadsNow = threads; startAgain()
                val back = "${boxField()?.text} saved=${typed()} ${notes.filter { "Your " in it.title }.drop(atExit).map { "${it.title}: ${it.content} ${it.actions.map { a -> a.templateText }}" }}"
                if (boxField() != null) { call("save"); waitUntil { edits.isNotEmpty() && !savedReview().typing.orEmpty().any() } }
                "$what: notices at Exit=$atExit back=$back sent=${edits.map { it.substringAfter(':') }} left=${typed()}".also { exit(); ReviewMeta.change(git, target.key) { it!!.copy(typing = null) }; ReviewLifecycle(git).start(target, head) }
            }
        }
        val back = "back=mine\nnew saved=mine\nnew [] sent=[C=mine\nnew] left=null"
        fun gone(why: String) = "back=null saved=null [Your edit wasn't saved: $why Copy it to keep it. [Copy text]] sent=[] left=null"
        assertEquals(listOf("nothing: notices at Exit=0 $back", "changed on the host: notices at Exit=0 $back", "already says it: notices at Exit=0 back=null saved=null [] sent=[] left=null",
            "deleted: notices at Exit=0 ${gone("This comment was deleted on GitHub.")}", "its thread deleted: notices at Exit=0 ${gone("This comment was deleted on GitHub.")}",
            "not yours to edit: notices at Exit=0 ${gone("GitHub doesn't let you edit this comment now.")}").joinToString("\n"), seen.joinToString("\n"))
    }

    fun `test an edit of a posted comment waits for a read of its thread, never standing as a comment of its own`() {
        val at = threadAt(); threadsNow = listOf(at)
        val seen = onFile { e ->
            openBox(e, thread = at, posted = at.comments[0]); boxField()!!.text = "mine"; exit(); notes.clear()
            forgetThreads(); threadsRefused = true; startAgain()
            "${boxField()} ${typed()} ${notes.count { "Your " in it.title }}"
        }
        assertEquals("null mine 0", seen)
    }

    /** As after an IDE restart: no threads known from before. */
    private fun forgetThreads() = io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).let { h -> h.javaClass.getDeclaredField("threadsRead").apply { isAccessible = true }.set(h, null) }

    fun `test an edit on its way to the host stays saved until it lands, whatever closes meanwhile`() {
        val at = threadAt(); threadsNow = listOf(at); val pending = { io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).pending.isNotEmpty() }
        fun sending(refused: Boolean, meanwhile: (com.intellij.openapi.editor.Editor) -> Unit): String = onFile { e ->
            openBox(e, thread = at, posted = at.comments[0]); boxField()!!.text = "mine"
            val gate = java.util.concurrent.CountDownLatch(1); editGate = gate; editFails = refused; call("save"); pump(200)
            val out = "${typed()} box=${boxField()?.text}"
            meanwhile(e); gate.countDown(); assertTrue(waitUntil { !pending() }); pump(300)
            "$out | ${typed()} box=${boxField()?.text} ${notes.filter { "Your " in it.title }.map { it.content }}".also {
                editGate = null; editFails = false; call("close"); if (service.meta?.target?.key != target.key) { if (service.isActive) exit(); ReviewLifecycle(git).start(target, head) }
                ReviewMeta.change(git, target.key) { m -> m!!.copy(typing = null) }; load(); pump(100); notes.clear() }
        }
        assertEquals("landed", "mine box=null | null box=null []", sending(false) {})
        assertEquals("refused", "mine box=null | mine box=mine []", sending(true) {})
        assertEquals("refused, another box typed in meanwhile", "mine box=null | mine box=other []", sending(true) { e -> openBox(e); boxField()!!.text = "other" })
        assertEquals("refused after its review ended", "mine box=null | mine box=null []", sending(true) { exit() })
        val other = ReviewTarget.forPr(next.incrementAndGet(), "t2", "pr", "main", unit = ReviewUnit.PR)
        assertEquals("refused after another review began", "mine box=null | mine box=null []", sending(true) { exit(); startAgain(other) })
        assertNull("the other review holds none of it", savedReview(other.key).typing)
    }

    fun `test a kept comment whose file is closed is said once the box before it is done, with a way to it`() {
        val at = threadAt(); threadsNow = listOf(at)
        fun said() = notes.filter { "unfinished comment is in" in it.title }.map { "${it.title}: ${it.content} ${it.actions.map { a -> a.templateText }}" }
        val seen = linkedMapOf<String, String>()
        sh("checkout", "-q", "pr"); Files.writeString(repo.resolve("b.kt"), "b\n"); sh("add", "."); sh("commit", "-qm", "b"); val both = git.revParse("HEAD")
        sh("checkout", "-q", "-B", "review/${target.key}", both)
        ReviewLifecycle(git).exit(); ReviewLifecycle(git).start(target, both); ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(it.range.from, both)) }
        onFile { e ->
            val blob = service.changes.single { it.path == "b.kt" }.newBlob
            fun waiting() = service.update { it.copy(typing = listOf(Typing(Draft("b.kt", 1, blob, "in b")))) }
            // a reply nobody read the thread of yet: its file would open on no box, so nothing points there
            forgetThreads(); service.update { it.copy(typing = listOf(Typing(Draft("b.kt", 1, blob, "reply", replyTo = "T")))) }; openBox(e); call("close"); pump(100); seen["its thread unread"] = "${said()}"
            waiting(); pump(100); seen["while another box may open"] = "${said()}"
            openBox(e); boxField()!!.text = "x"; call("close"); pump(100); seen["cancelled"] = "${said()}"
            openBox(e); boxField()!!.text = "x"; call("save"); pump(100); seen["said once"] = "${said().size}"
            notes.single { "unfinished comment is in" in it.title }.let { com.intellij.notification.Notification.fire(it, it.actions.single(), null) }; pump(1000)
            seen["opened"] = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFiles.map { it.name }.toString()
            com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).let { m -> m.openFiles.forEach(m::closeFile) }
            service.update { it.copy(typing = null, drafts = null) }; call("close"); notes.clear()
        }
        // an edit refused after its own file was closed
        val e2 = onFile { e -> openBox(e, thread = at.copy(commit = both), posted = at.comments[0]); boxField()!!.text = "mine"
            val gate = java.util.concurrent.CountDownLatch(1); editGate = gate; editFails = true; call("save"); assertTrue(editEntered.waited()); gate }
        notes.clear(); e2.countDown(); assertTrue(waitUntil { said().isNotEmpty() }); seen["refused, its file closed"] = "${said()} ${typed()}"
        val b = "[Your unfinished comment is in %s: Open it to go on typing. [Open %s]]"
        assertEquals(linkedMapOf("its thread unread" to "[]", "while another box may open" to "[]", "cancelled" to b.format("b.kt", "b.kt"), "said once" to "1", "opened" to "[b.kt]", "refused, its file closed" to "${b.format("a.kt", "a.kt")} mine").entries.joinToString("\n"), seen.entries.joinToString("\n"))
    }

    /** The project closed: what its boxes held is written, and they are gone without a Cancel. */
    private fun projectCloses() { inlays.dispose(); inlays.javaClass.getDeclaredField("box").apply { isAccessible = true }.set(inlays, null) }

    fun `test several unfinished comments are all kept, and come back one box at a time`() {
        val at = threadAt(); threadsNow = listOf(at)
        val seen = onFile { e ->
            openBox(e, thread = at); boxField()!!.text = "reply"; exit(); notes.clear()
            forgetThreads(); threadsRefused = true; startAgain() // the reply waits: no read brought its thread
            openBox(e); boxField()!!.text = "second"; notes.clear(); exit()
            val said = notes.single { "Back on" in it.title }.content.substringAfter("restore.")
            val kept = typed()
            startAgain(); val next = "${boxField()?.text}" // the reply still waits, and holds nothing back
            openBox(e); boxField()!!.text = "second, longer"; projectCloses(); val closed = typed()
            threadsRefused = false; working = true; refused.clear(); ReviewHosts.picked.clear(); exit(); startAgain() // the refused read signed that review out
            "$said | $kept | $next | $closed | ${boxField()?.text} ${typed()}"
        }
        assertEquals(" Your 2 unfinished comments are kept too. | reply + second | second | reply + second, longer | reply reply + second, longer", seen)
    }

    fun `test a box whose file leaves the scope gives its text back`() {
        val base = git.revParse("main")
        val left = onFile { e -> openBox(e); boxField()!!.text = "mine"; notes.clear()
            ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(base, base)) }; load(); pump(300)
            "${boxField()} ${notes.filter { "added" in it.title }.map { it.content }}" }
        assertEquals("null [a.kt isn't in the commits you picked. Copy it to keep it.]", left)
    }

    fun `test an edit left open when its file leaves the scope says so only when it changed, never that the comment wasn't added`() {
        val at = threadAt(); threadsNow = listOf(at); val base = git.revParse("main")
        fun range(r: ScopeRange) { ReviewMeta.change(git, target.key) { it!!.copy(range = r) }; load(); pump(200) }
        val left = onFile { e -> val whole = service.meta!!.range
            listOf(false to "old", false to "new", true to "int() raises here", true to "new").map { (posted, words) ->
                if (posted) openBox(e, thread = at, posted = at.comments[0]) else { openBox(e); boxField()!!.text = "old"; call("save"); pump(100)
                    call("open", e, 1, service.meta!!.drafts.orEmpty().single(), null, null, null, null, false) }
                boxField()!!.text = words; notes.clear(); range(ScopeRange(base, base))
                "${boxField()} ${notes.map { "${it.title}: ${it.content}" }}".also { service.update { m -> m.copy(drafts = emptyList()) }; range(whole) }
            } }
        val said = "null [Your edit wasn't saved: a.kt isn't in the commits you picked. Copy it to keep it.]"
        assertEquals(listOf("null []", said, "null []", said), left)
    }

    fun `test a box is found again on the line it stands on now`() {
        val at = threadAt(); threadsNow = listOf(at)
        val seen = onFile { e ->
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { e.document.setReadOnly(false); e.document.setText("line\n".repeat(400)) }
            com.intellij.testFramework.EditorTestUtil.setEditorVisibleSize(e, 80, 20); e.scrollingModel.disableAnimation()
            openBox(e, thread = at); boxField()!!.text = "mine"; threadsBecome(listOf(threadAt(line = 300)))
            e.scrollingModel.scrollVertically(0); call("backToBox")
            val y = e.logicalPositionToXY(com.intellij.openapi.editor.LogicalPosition(299, 0)).y
            y in e.scrollingModel.visibleAreaOnScrollingFinished.let { it.y..it.y + it.height }
        }
        assertTrue("line 300, where the box is, in sight", seen)
    }

    fun `test a box whose file the picked commits delete gives its text back`() {
        val left = onFile { e -> openBox(e); boxField()!!.text = "mine"; notes.clear()
            ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(head, runCli(git.root, "git", "-c", "user.name=t", "-c", "user.email=t@t", "commit-tree", "-m", "gone", "4b825dc642cb6eb9a060e54bf8d69288fbee4904").trim())) }; load(); pump(300)
            "${service.changes.map { "${it.path} ${it.status}" }} ${boxField()} ${notes.filter { "added" in it.title }.map { it.content }}" }
        assertEquals("[a.kt D] null [The commits you picked delete a.kt. Copy it to keep it.]", left)
    }

    fun `test an empty box says nothing when its review ends`() {
        val left = onFile { e -> openBox(e); notes.clear(); exit(); pump(300); "${boxField()} ${notes.count { "added" in it.title }}" }
        assertEquals("null 0", left)
    }

    fun `test the loose card names the review's own host, and your own thread as yours`() {
        val c = io.github.vatsarishabh22.reviewlens.ui.CommentInlays
        assertEquals(listOf("Your reply in your own thread", "Your reply to dan", "Your edited comment"), listOf(c.looseTitle(null, false), c.looseTitle("dan", false), c.looseTitle(null, true)))
        for (host in listOf("GitHub", "GitLab")) for ((gone, edit, unconfirmed) in listOf(Triple(true, false, false), Triple(true, true, false), Triple(false, true, true)))
            c.looseWhy(gone, edit, unconfirmed, host).let { assertTrue(it, "on $host" in it && (host == "GitHub" || "GitHub" !in it)) }
    }

    fun `test a menu opens under its button, or centred once the button is gone`() {
        fun shown(anchor: javax.swing.JComponent?): String {
            var how = ""
            val popup = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(com.intellij.openapi.ui.popup.JBPopup::class.java)) { _, m, _ -> how = m.name; null } as com.intellij.openapi.ui.popup.JBPopup
            popup.showUnder(anchor, project)
            return how
        }
        assertEquals(listOf("showUnderneathOf", "showCenteredInCurrentWindow", "showCenteredInCurrentWindow"),
            listOf(shown(object : javax.swing.JButton() { override fun isShowing() = true }), shown(javax.swing.JButton()), shown(null)))
    }

    /**
     * A review still opening under [ending] (restored, or a Start) as me on Review Lens's own token, its pick or its Viewed
     * read held while [change] lands, then a tick and an edit: what went out on the ended token, and how the review opened.
     */
    private fun openingWhile(ending: ReviewService.Ending = ReviewService.Ending.LOADING, atPick: Boolean = false, change: () -> Unit): String {
        assertFalse("not open yet", service.isActive)
        working = true; ownHolds = true
        val gate = java.util.concurrent.CountDownLatch(1)
        if (atPick) pickGate = gate else readGate = gate
        val claim = hold(ending)
        val load = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread { service.reload(claim) }
        assertTrue("the load is under way", (if (atPick) pickEntered else readEntered).waited())
        val old = picks.get()
        change()
        gate.countDown(); load.get(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        service.busy.release(claim)
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        tick(); editDone(); pump(500)
        return "ticks on ended=${sentOn.count { it <= old }} writes on ended=${edits.count { it.substringBefore(':').toInt() <= old }} " +
            "lost=${service.lost?.login} cli=${service.account?.cli} remembered=${AccountFile(git).login("github.com")} warned=${said.count { "is signed out" in it }}"
    }

    /** As [signOutHere], the token gone with it. */
    private fun signOutOfMe() = ReviewService.removed("github.com", "me") { gone += "me"; true }

    fun `test your Sign out while a review is restored sends nothing as the account, and says its ticks wait`() {
        ghHolds = false
        assertEquals("ticks on ended=0 writes on ended=0 lost=me cli=null remembered=me warned=1", openingWhile { signOutOfMe() })
    }

    fun `test your Sign out while a review starts, its pick not made yet, sends nothing as the account, and says its ticks wait`() {
        ghHolds = false
        assertEquals("ticks on ended=0 writes on ended=0 lost=me cli=null remembered=me warned=1",
            openingWhile(ReviewService.Ending.SWITCHING, atPick = true) { signOutOfMe() })
    }

    fun `test your Sign out while a review is restored goes on as gh's same login`() {
        assertEquals("ticks on ended=0 writes on ended=0 lost=null cli=gh remembered=me warned=0", openingWhile { signOutOfMe() })
    }

    fun `test your Sign out while a review that remembered nobody is restored never moves it to another account`() {
        ghHolds = false
        AccountFile(git).forget("github.com", "me")
        assertEquals("ticks on ended=0 writes on ended=0 lost=me cli=null remembered=me warned=1", openingWhile { signOutOfMe(); asOther = true })
    }

    fun `test your Sign out the keychain refused before anything was removed keeps an opening review's own pick`() {
        val before = java.util.concurrent.atomic.AtomicInteger()
        assertEquals("lost=null picks=0", openingWhile {
            before.set(picks.get())
            runCatching { ReviewService.removed("github.com", "me") { throw CliException("Your keychain refused", unsent = true) } }
        }.let { "lost=${service.lost?.login} picks=${picks.get() - before.get()}" })
    }

    fun `test another account's sign-in while a review is restored sends nothing on the replaced token, and says its ticks wait`() {
        ghHolds = false
        assertEquals("ticks on ended=0 writes on ended=0 lost=me cli=null remembered=me warned=1",
            openingWhile { gone += "me"; ReviewService.signInChanged("github.com", "other") })
    }

    fun `test a Sign out of an account the store no longer held forgets its cached pick, one that never began keeps it`() {
        fun left(remove: () -> Boolean): Boolean {
            ReviewHosts.picked[git.root] = Pick(host(1), account = "me", remembered = "me")
            runCatching { ReviewService.removed("github.com", "me", remove) }
            return ReviewHosts.picked[git.root]?.host != null
        }
        assertEquals(listOf(false, true), listOf(left { false }, left { throw CliException("Your keychain refused", unsent = true) }))
    }

    fun `test your Sign out outside a review forgets the account only while no review is open or opening, so none moves to gh's other account`() {
        ghHolds = false
        val forgot = mutableListOf<Boolean>()
        openingWhile { signOutOfMe(); asOther = true; forgot += service.forgetOutsideReview(git, "github.com", "me") }
        forgot += service.forgetOutsideReview(git, "github.com", "me")
        tick(); editDone(); pump(500)
        assertEquals("lost=me ticks=0 remembered=me", "lost=${service.lost?.login} ticks=${sent.size} remembered=${AccountFile(git).login("github.com")}")
        ReviewLifecycle(git).exit(); load()
        forgot += service.forgetOutsideReview(git, "github.com", "me")
        assertEquals("opening, open, ended", listOf(false, false, true), forgot)
        assertNull(AccountFile(git).login("github.com"))
    }

    fun `test signing in while a review whose read named nobody is restored opens it as that account, remembered`() {
        AccountFile(git).forget("github.com", "me"); ghNameless = true; viewerName = null
        assertEquals("ticks on ended=0 writes on ended=0 lost=null cli=null remembered=me warned=0",
            openingWhile { ghNameless = false; ReviewService.signInChanged("github.com", "me") })
    }

    fun `test your Sign out in a window busy with no review reaches none and owes no load`() {
        ReviewLifecycle(git).exit()
        val claim = hold(ReviewService.Ending.LOADING)
        signOutOfMe()
        assertFalse("owes a load", service.owing)
        service.reload(claim); service.busy.release(claim)
        assertFalse(service.isActive)
    }

    fun `test a Finish summary being typed keeps its box while a sign-in's load runs, and waits under any other step`() {
        loadWorking()
        io.github.vatsarishabh22.reviewlens.ui.showFinishReview(project, null); pump(300)
        val popup = com.intellij.openapi.util.Key.findKeyByName("review-lens.finishPopup")!!.let { project.getUserData(it) } as com.intellij.openapi.ui.popup.JBPopup
        try {
            val summary = com.intellij.util.ui.UIUtil.findComponentsOfType(popup.content, com.intellij.ui.components.JBTextArea::class.java).single { it.isEditable }
            val submit = com.intellij.util.ui.UIUtil.findComponentsOfType(popup.content, javax.swing.JButton::class.java).single { it.text.startsWith("Submit") }
            fun under(ending: ReviewService.Ending): String { val c = hold(ending); pump(200); return "${summary.isEnabled} ${submit.isEnabled}".also { service.busy.release(c); pump(200) } }
            assertEquals("the box, Submit", listOf("true false", "false false"), listOf(under(ReviewService.Ending.SIGN_IN), under(ReviewService.Ending.SWITCHING)))
            assertTrue(summary.isEnabled)
        } finally { popup.cancel() }
    }

    /** [target]'s review, or [other]'s, started again after an Exit on [range] (the saved one when null) and loaded. */
    private fun startAgain(other: ReviewTarget = target, range: ScopeRange? = null) {
        ReviewLifecycle(git).start(other, range?.to ?: head)
        if (range != null) ReviewMeta.change(git, other.key) { it!!.copy(range = range) }
        if (other != target) ReviewMeta.change(git, other.key) { it ?: ReviewMeta(other, ScopeRange(git.revParse("main"), head), "All", emptyMap()) }
        load(ReviewService.Ending.SWITCHING); pump(300)
    }

    private fun finishPopup() = com.intellij.openapi.util.Key.findKeyByName("review-lens.finishPopup")?.let { project.getUserData(it) } as com.intellij.openapi.ui.popup.JBPopup?

    /** Finish review opened, its summary box and the popup handed to [body], the popup closed after. */
    private fun <T> inFinish(body: (com.intellij.ui.components.JBTextArea, com.intellij.openapi.ui.popup.JBPopup) -> T): T {
        io.github.vatsarishabh22.reviewlens.ui.showFinishReview(project, null); pump(300)
        val popup = finishPopup()!!
        return try { body(com.intellij.util.ui.UIUtil.findComponentsOfType(popup.content, com.intellij.ui.components.JBTextArea::class.java).single { it.isEditable }, popup) } finally { popup.cancel() }
    }

    private fun savedReview(key: String = target.key) = ReviewMeta.load(git, key)!!

    /** The words of every comment still being typed the file keeps, in order; null with none. */
    private fun typed(key: String = target.key) = savedReview(key).typing?.joinToString(" + ") { it.draft.body }

    fun `test a Finish summary stays with its own review, saved, and never shows in the next one`() {
        loadWorking()
        inFinish { box, _ -> box.text = "looks good" }
        exit()
        val other = ReviewTarget.forPr(next.incrementAndGet(), "t2", "pr", "main", unit = ReviewUnit.PR)
        startAgain(other)
        assertEquals("the next review's box", "", inFinish { box, _ -> box.text })
        exit()
        startAgain()
        assertEquals("its own box", "looks good", inFinish { box, _ -> box.text })
    }

    fun `test the summary is saved whichever way its box closes, empty saves none, and a load or a tick keeps it`() {
        loadWorking()
        inFinish { box, _ -> box.text = "first" }
        assertEquals("closed", "first", savedReview().summary)
        load(); tick(); pump(200)
        assertEquals("a load and a tick after", "first", savedReview().summary)
        inFinish { box, _ -> box.text = "" }
        assertEquals("emptied: none saved, none back", "null ''", "${savedReview().summary} '${inFinish { box, _ -> box.text }}'")
        inFinish { box, popup -> box.text = "at exit"; exit(); assertTrue("the box closes with its review", popup.isDisposed) }
        assertEquals("Exit", "at exit", savedReview().summary)
        startAgain()
        inFinish { box, _ -> box.text = "at quit"; ReviewDrafts.of(project).dispose(); assertEquals("the project closing", "at quit", savedReview().summary) }
        ReviewDrafts.of(project).run { typeSummary("pr-0", "unsaved"); keepSummary(); assertEquals("no file to save to: kept for its own review only", "unsaved, at quit", "${summary("pr-0")}, ${summary(target.key)}"); typeSummary(target.key, "") }
    }

    fun `test posting clears the summary, a refused post and Mark as reviewed keep it`() {
        fun finish(verdict: Verdict?) = inFinish { box, popup ->
            box.text = "looks good" + if (finishTakes) ", now" else "" // typed anew: not saved yet as it posts
            io.github.vatsarishabh22.reviewlens.ui.finishReview(project, box.text, verdict) {}; pump(500)
            "ended=${!service.isActive} closed=${popup.isDisposed} posted=$posted"
        }.let { "$it saved=${savedReview().summary}" }
        loadWorking()
        assertEquals("refused", "ended=false closed=false posted=[] saved=looks good", finish(Verdict.COMMENT))
        assertEquals("marked", "ended=true closed=true posted=[] saved=looks good", finish(null))
        startAgain(); finishTakes = true
        assertEquals("posted", "ended=true closed=true posted=[looks good, now] saved=null", finish(Verdict.COMMENT))
        startAgain()
        assertEquals("the next Start's box", "", inFinish { box, _ -> box.text })
    }

    fun `test a review whose file can't be read or written posts nothing, however often Submit is clicked, and its Finish box still opens`() {
        loadWorking(); finishTakes = true
        val file = git.gitDir.resolve("review-lens/${target.key}.json"); val good = Files.readString(file); val dir = file.parent.toFile()
        fun submitTwice(): String {
            val refused = java.util.concurrent.atomic.AtomicInteger()
            repeat(2) { io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "looks good", Verdict.COMMENT) { refused.incrementAndGet() }; assertTrue(waitUntil { service.busy.ending == null }) }
            return "posted=$posted refused=$refused open=${service.isActive}"
        }
        val left = try {
            Files.writeString(file, "{broken")
            val unread = inFinish { box, _ -> "'${box.text}' ${submitTwice()}" }
            Files.writeString(file, good); dir.setWritable(false)
            listOf(unread, submitTwice())
        } finally { dir.setWritable(true); Files.writeString(file, good) }
        assertEquals("unreadable, then unwritable", listOf("'' posted=[] refused=2 open=true", "posted=[] refused=2 open=true"), left)
    }

    /** What stands at the next Start for [typed] in the box [open] made: the box as drawn, or the notices; and what is still saved. */
    private fun backAfterExit(range: ScopeRange? = null, typed: String = "half a tho", meanwhile: () -> Unit = {}, open: (com.intellij.openapi.editor.Editor) -> Unit): String = onFile { e ->
        open(e); boxField()!!.text = typed; said.clear(); notes.clear(); exit()
        val atExit = notes.filter { "Your " in it.title }.map { it.title }
        assertNull("no box outlives its review", boxField())
        meanwhile(); startAgain(range = range)
        val now = notes.filter { "Your " in it.title }.map { "${it.title}: ${it.content}" }.drop(atExit.size)
        "$atExit ${if (boxField() == null) "no box" else boxSeen(e)} $now".also { assertEquals("saved while its box is open, gone with a notice", boxField() != null, savedReview().typing != null) }
    }

    fun `test a comment being typed at Exit is back in its box at the next Start`() {
        val at = threadAt(); threadsNow = listOf(at)
        val comment = backAfterExit { openBox(it) }
        assertTrue(comment, comment.startsWith("[] 'half a tho'") && comment.endsWith("[Cancel, Add comment, Suggest a change] []"))
        val reply = backAfterExit(meanwhile = { threadsNow = listOf(threadAt(by = "dan")) }) { openBox(it, thread = at) }
        assertTrue("resolved meanwhile, it still posts: $reply", "dan resolved this thread. Your reply still posts" in reply)
        val moved = backAfterExit(meanwhile = { threadsNow = listOf(threadAt(line = null, commit = null)) }) { openBox(it, thread = at) }
        assertTrue("off this version: $moved", "Your reply to dan" in moved)
    }

    fun `test a comment on several lines comes back on those lines`() = onFile { e ->
        call("open", e, 1, null, null, null, null, 1, false); boxField()!!.text = "both"; exit(); startAgain()
        call("save"); pump(100)
        assertEquals("both 1-1", service.meta!!.drafts!!.single().let { "${it.body} ${it.startLine}-${it.line}" })
    }

    fun `test an edit of a pending comment comes back as that edit, or as a new comment once that one is gone`() {
        fun edited(meanwhile: () -> Unit) = onFile { e ->
            openBox(e); boxField()!!.text = "old"; call("save"); pump(100)
            call("open", e, 1, service.meta!!.drafts!!.single(), null, null, null, null, false); boxField()!!.text = "new"; exit()
            val kept = savedReview().drafts!!.map { it.body }
            meanwhile(); startAgain(); call("save"); pump(100)
            "$kept ${service.meta!!.drafts!!.map { "${it.body} posted=${it.posted}" }}".also { service.update { it.copy(drafts = null) }; exit(); ReviewLifecycle(git).start(target, head) }
        }
        assertEquals("the old words until Save", "[old] [new posted=false]", edited {})
        assertEquals("[old] [old posted=true, new posted=false]", edited { ReviewMeta.change(git, target.key) { m -> m!!.copy(drafts = m.drafts!!.map { it.copy(posted = true) }) } })
    }

    fun `test what has no place at the next Start goes into a notice, never on a guessed line`() {
        val at = threadAt(); threadsNow = listOf(at); val base = git.revParse("main")
        fun commit(tree: String, parent: String) = runCli(git.root, "git", "-c", "user.name=t", "-c", "user.email=t@t", "commit-tree", "-p", parent, "-m", "x", tree).trim()
        val gone = commit("4b825dc642cb6eb9a060e54bf8d69288fbee4904", head)
        sh("checkout", "-q", "pr"); Files.writeString(repo.resolve("a.kt"), "v3\n"); sh("commit", "-qam", "push"); val pushed = git.revParse("HEAD")
        sh("checkout", "-q", "-B", "review/${target.key}", head)
        fun again() { exit(); ReviewLifecycle(git).start(target, head); ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(base, head)) } }
        val notice = "[] no box [Your comment wasn't added:"
        assertEquals("another version", "$notice The commits you picked show another version of a.kt. Copy it to keep it.]", backAfterExit(ScopeRange(base, pushed)) { openBox(it) }); again()
        assertEquals("outside the scope", "$notice a.kt isn't in the commits you picked. Copy it to keep it.]", backAfterExit(ScopeRange(base, base)) { openBox(it) }); again()
        assertEquals("deleted by it", "$notice The commits you picked delete a.kt. Copy it to keep it.]", backAfterExit(ScopeRange(head, gone)) { openBox(it) }); again()
        assertEquals("its thread deleted", "$notice The thread you were replying to was deleted on GitHub. Copy it to keep it.]", backAfterExit(meanwhile = { threadsNow = emptyList() }) { openBox(it, thread = at) })
        threadsNow = listOf(at); again()
        val reply = backAfterExit(ScopeRange(base, pushed)) { openBox(it, thread = at) }
        assertTrue("a reply goes by its thread, not the version: $reply", "Your reply to dan" in reply)
    }

    fun `test a reply waits for a read that brings its thread, and is never called deleted before`() {
        val at = threadAt(); threadsNow = listOf(at)
        val seen = onFile { e ->
            openBox(e, thread = at); boxField()!!.text = "mine"; exit(); notes.clear()
            forgetThreads(); threadsRefused = true; startAgain()
            val waiting = "${boxField()} ${typed()} ${notes.count { "wasn't added" in it.title }}"
            openBox(e); boxField()!!.text = "second"; exit(); val both = "${typed()} ${notes.filter { "wasn't added" in it.title }.map { it.content }}"
            threadsRefused = false; working = true; refused.clear(); ReviewHosts.picked.clear(); startAgain()
            "$waiting | $both | ${boxField()?.text} ${typed()}"
        }
        assertEquals("null mine 0 | mine + second [] | mine mine + second", seen)
    }

    fun `test a brought back comment stays saved until its box is done, so a crash never loses it`() {
        val base = git.revParse("main"); val left = linkedMapOf<String, String>()
        fun saved() = "${typed()}"
        /** A comment brought back as "mine", then [act]: what is saved after, and in the next load's box. */
        fun after(what: String, act: (com.intellij.openapi.editor.Editor) -> Unit) = onFile { e ->
            openBox(e); boxField()!!.text = "mine"; exit(); startAgain()
            assertEquals("back and still saved", "mine mine", "${boxField()?.text} ${saved()}")
            act(e); pump(200); left[what] = "${saved()} box=${boxField()?.text}"
            service.update { it.copy(typing = null, drafts = null, range = ScopeRange(base, head)) }; call("close"); load(); pump(100)
        }
        after("crash") { inlays.javaClass.getDeclaredField("box").apply { isAccessible = true }.set(inlays, null); load() }
        after("add") { call("save"); load() }
        after("cancel") { call("close"); load() }
        after("emptied, exit") { boxField()!!.text = ""; exit(); startAgain() }
        after("emptied, another box") { e -> boxField()!!.text = ""; openBox(e); call("close"); load() }
        after("out of scope") { ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(base, base)) }; load() }
        after("refused while posting") { val c = hold(ReviewService.Ending.POSTING); call("save"); service.busy.release(c) }
        after("refused, then cancelled") { val c = hold(ReviewService.Ending.POSTING); call("save"); service.busy.release(c); call("close"); load() }
        after("more typed, exit") { boxField()!!.text = "mine, longer"; exit(); startAgain() }
        after("more typed, closed") { boxField()!!.text = "mine, longer"; inlays.dispose() }
        assertEquals(linkedMapOf("crash" to "mine box=mine", "add" to "null box=null", "cancel" to "null box=null", "emptied, exit" to "null box=null", "emptied, another box" to "null box=null",
            "out of scope" to "null box=null", "refused while posting" to "mine box=mine", "refused, then cancelled" to "null box=null", "more typed, exit" to "mine, longer box=mine, longer", "more typed, closed" to "mine, longer box=mine, longer").entries.joinToString("\n"), left.entries.joinToString("\n"))
    }

    fun `test a kept comment that waited behind another box comes back in sight once that one is cancelled`() {
        val seen = onFile { e ->
            openBox(e); boxField()!!.text = "kept"; exit()
            ReviewLifecycle(git).start(target, head); val typing = savedReview().typing
            ReviewMeta.change(git, target.key) { it!!.copy(typing = null) }; load(); pump(200)
            openBox(e); boxField()!!.text = "other"
            ReviewMeta.change(git, target.key) { it!!.copy(typing = typing) }; load(); pump(200)
            call("close"); pump(100); boxSeen(e)
        }
        assertTrue(seen, seen.startsWith("'kept'"))
    }

    fun `test a comment added just as its review ended is kept for the next Start, as one left in its box`() {
        val left = onFile { e ->
            openBox(e); boxField()!!.text = "mine"; notes.clear(); ReviewLifecycle(git).exit(); load() // ended, not redrawn yet
            call("save"); pump(200); "${typed()} ${notes.count { "wasn't added" in it.title }}"
        }
        assertEquals("mine 0", left)
    }

    fun `test nothing comes back twice, nor what was never typed`() {
        val left = onFile { e ->
            openBox(e); exit(); val empty = savedReview().typing
            startAgain(); openBox(e); boxField()!!.text = "mine"; exit(); startAgain(); call("close"); exit(); startAgain()
            "$empty ${boxField()}"
        }
        assertEquals("null null", left)
    }

    fun `test words typed while Exit runs are kept, a failed Exit leaves the box and a review that can't be saved gives a notice`() {
        val left = onFile { e ->
            openBox(e); boxField()!!.text = "mine"
            sh("branch", "-m", "main", "away"); exitReview(project); pump(500)
            val failed = "${service.isActive} ${boxField()?.text} ${savedReview().typing}"
            sh("branch", "-m", "away", "main"); ReviewLifecycle(git).exit(); load(); boxField()!!.text = "mine, longer"; pump(300)
            val late = typed()
            startAgain(); notes.clear(); ReviewLifecycle(git).exit(); load(); Files.delete(git.gitDir.resolve("review-lens/${target.key}.json")); pump(300)
            "$failed | $late | ${notes.filter { "wasn't added" in it.title }.map { it.content }}"
        }
        assertEquals("true mine null | mine, longer | [The review ended with this text still in its box. Copy it to keep it.]", left)
    }

    fun `test a redraw while the load that ends the review publishes still keeps the comment being typed`() {
        val kept = onFile { e ->
            openBox(e); boxField()!!.text = "mine"; notes.clear()
            ReviewLifecycle(git).exit()
            val claim = hold(ReviewService.Ending.EXITING)
            val viewed = io.github.vatsarishabh22.reviewlens.services.HostViewed.of(project)
            // the load stops between its writes: it needs this lock, held here while the redraw runs
            val load = synchronized(viewed.javaClass.getDeclaredField("answerLock").apply { isAccessible = true }.get(viewed)) {
                val on = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread { service.reload(claim) }
                val end = System.currentTimeMillis() + WAIT_MS
                while (service.changes.isNotEmpty() && System.currentTimeMillis() < end) Thread.sleep(10)
                inlays.letGo(); on
            }
            load.get(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS); service.busy.release(claim); pump(200)
            "${typed()} ${notes.filter { "wasn't added" in it.title }.map { it.content }}"
        }
        assertEquals("mine []", kept)
    }

    fun `test the project closing with a box open saves its text, and the next load brings it back`() {
        val left = onFile { e ->
            openBox(e); boxField()!!.text = "mine"; projectCloses()
            val saved = typed()
            load(); pump(200)
            "$saved ${boxField()?.text}"
        }
        assertEquals("mine mine", left)
    }

    fun `test a kept comment stays saved until its file is open, never in a box out of sight`() {
        onFile { e -> openBox(e); boxField()!!.text = "mine"; exit() }
        startAgain()
        assertEquals("null mine", "${boxField()} ${typed()}")
        assertEquals("mine mine", onFile { _ -> "${boxField()?.text} ${typed()}" })
    }

    fun `test a kept comment with no place, that can't be taken out of the file, stays saved, unsaid, and breaks no redraw`() {
        val dir = git.gitDir.resolve("review-lens").toFile(); var after = 0
        val seen = onFile { e ->
            openBox(e); boxField()!!.text = "mine"; exit(); ReviewLifecycle(git).start(target, head); notes.clear()
            ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(git.revParse("main"), git.revParse("main"))) } // its file isn't in the scope
            service.onChanged(testRootDisposable) { after++ }
            // the load writes too, so the folder closes once it has: the redraw then finds the comment saved
            val claim = hold(ReviewService.Ending.SWITCHING); service.reload(claim); dir.setWritable(false)
            try { service.busy.release(claim); pump(300); "${boxField()} ${typed()} ${notes.count { "wasn't added" in it.title }}" } finally { dir.setWritable(true) }
        }
        assertEquals("null mine 0", seen); assertTrue("the listeners after it heard", after > 0)
    }

    fun `test Exit says it is back though the review's file can't be read`() {
        val said = onFile { _ -> notes.clear(); Files.writeString(git.gitDir.resolve("review-lens/${target.key}.json"), "{broken"); exit(); notes.map { it.title } }
        assertTrue("$said", "Back on main" in said)
    }

    fun `test Exit whose parked work is missing says the unfinished comment is kept too`() {
        val said = onFile { e ->
            val active = git.gitDir.resolve("review-lens/active.json")
            Files.writeString(active, com.google.gson.Gson().toJson(ReviewLifecycle(git).active()!!.copy(stashMessage = "gone"))); load()
            openBox(e); boxField()!!.text = "mine"; notes.clear(); exit(); notes.single { "Back on" in it.title }.content
        }
        assertTrue(said, "stash was not found" in said && said.endsWith("Your unfinished comment is kept too."))
    }

    fun `test Exit says the unfinished comment is kept, and Start opens its file at its line`() {
        val (words, plain, opened) = onFile { e ->
            unlisted = true // the host has no Viewed box for it, so the tick below stays
            openBox(e); boxField()!!.text = "mine"; notes.clear(); exit()
            val words = notes.single { "Back on" in it.title }.content
            ReviewMeta.change(git, target.key) { m -> m!!.copy(reviewed = mapOf("a.kt" to m.typing!!.single().draft.blob)) } // viewed: a Start opens no file for it
            val loaded = LoadedTarget(target, head, git.revParse("main"), listOf(Commit(head, "pr")))
            io.github.vatsarishabh22.reviewlens.ui.beginReview(project, ReviewSession(git), loaded, ScopeRange(loaded.start, head), "All commits (1)"); pump(1000)
            val opened = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFiles.map { it.name }
            call("close"); notes.clear(); exit()
            Triple(words, notes.single { "Back on" in it.title }.content, "$opened")
        }
        assertTrue(words, words.endsWith("Your unfinished comment is kept too."))
        assertFalse(plain, "unfinished" in plain)
        assertEquals("[a.kt]", opened)
    }

    private companion object {
        val next = java.util.concurrent.atomic.AtomicInteger()
        /** How long any wait here holds before the test fails: room for a cold, loaded machine. */
        const val WAIT_MS = 10_000L
    }
}
