package io.github.vatsarishabh22.reviewlens

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.services.Busy
import io.github.vatsarishabh22.reviewlens.services.ReviewService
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
    /** Finish's 401 lands after its first write and the undo is refused too: it fails saying it can't tell, not refused. */
    @Volatile private var finishRefusedMidway = false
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
        override fun openPullRequests() = OpenReviews(emptyList())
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
                if (editFails) throw CliException("GitHub said no")
                edits += "$n:$commentId=$body"
            }
            override fun deleteComment(commentId: String) = Unit
        }
        override val finish: FinishSync? get() = if (!finishRefusedMidway) null else object : FinishSync {
            override fun reviewSlot(number: Int): ReviewSlot = throw UnsupportedOperationException()
            override fun submitReview(number: Int, commit: String, summary: String, verdict: Verdict, comments: List<Draft>, replies: List<Draft>) {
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

    /** The review stopped being lost, nothing holding it. */
    private fun recovered() = waitUntil { service.lost == null && service.busy.ending == null }

    private fun tick() = service.toggleReviewed(service.changes.single { it.path == "a.kt" })

    fun `test control - gh signs in again, then a waiting tick finds it and the review recovers`() {
        loadLost()
        working = true
        tick()
        assertTrue("recovered on the tick's own ask", recovered())
    }

    fun `test A1 - a pick that finds the account working while a step holds the review still recovers it once released`() {
        loadLost()
        val claim = hold(ReviewService.Ending.LOADING)
        working = true
        ReviewHosts.now(git) // a call made under the step (the load's own threads read): it picks, and finds me working
        service.busy.release(claim)
        tick()
        assertTrue("still lost as ${service.lost?.login} with gh signed in again", recovered())
    }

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

    fun `test A2 - signing in again after a keychain prompt loads the lost review again`() {
        loadLost()
        keychain = true
        ReviewHosts.now(git) // a call meanwhile met the keychain's prompt
        keychain = false; working = true // allowed, and signed in again as me in this window
        ReviewService.signInChanged("github.com", "me")
        assertTrue("still lost as ${service.lost?.login} after signing in again", recovered())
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

    fun `test a thread write that finds the account working again recovers the review`() {
        loadLost()
        working = true
        io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).edit(ThreadComment("me", "x", "c1"), "y") { refusedWrites += "${it.message}" }
        assertTrue("recovered on the write's own pick", recovered())
        assertEquals("the write that found it working went out", listOf("c1=y"), edits.map { it.substringAfter(':') })
    }

    fun `test a load while lost picks once`() {
        loadLost()
        picks.set(0)
        load()
        pump(500)
        assertEquals("picks in one lost load", 1, picks.get())
    }

    fun `test A1 - a tick that finds the account working while a step holds the review recovers it once released`() {
        loadLost()
        val claim = hold(ReviewService.Ending.LOADING)
        working = true
        picks.set(0)
        tick() // its ask finds me working while the step still holds the review; nothing else happens after
        waitUntil(edt = false) { picks.get() > 0 }
        pump(300) // the ask's answer heard while the step holds the review
        service.busy.release(claim)
        assertTrue("still lost as ${service.lost?.login} with gh signed in again", recovered())
    }

    fun `test A2 - a load that met the keychain's prompt keeps the loss, and signing in again loads it again`() {
        loadLost()
        keychain = true
        load()
        assertEquals("a pick nobody answered keeps the loss", "me", service.lost?.login)
        keychain = false; working = true
        ReviewService.signInChanged("github.com", "me")
        assertTrue("still lost as ${service.lost?.login} after signing in again", recovered())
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

    fun `test a write that finds gh working while a sign-in's load picks it lost recovers the review`() {
        loadWorking()
        val gate = java.util.concurrent.CountDownLatch(1)
        working = false; pickGate = gate
        ReviewService.signInChanged("github.com", "me") // its load picks, finds me signed out, and waits
        assertTrue("the load picked", pickEntered.waited())
        working = true // gh auth login in a terminal, while that load is still on its way
        editDone()
        gate.countDown()
        assertTrue("still lost as ${service.lost?.login} with gh signed in again", recovered())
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

    fun `test a review lost with nothing remembered is picked again as its account, not another signed in since`() {
        forgetAccountFile()
        loadLost()
        asOther = true; asked.clear()
        runCatching { service.callHost() } // a thread write's or Finish's call picks again
        waitUntil { service.busy.ending == null }
        pump(500)
        assertEquals("asked for", listOf("me"), asked.distinct())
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

    /** Your Sign out of me in this window, the password store done, as the account row's Sign out does it. */
    private fun signOutHere() = ReviewService.signedOut(project, "github.com", "me", { true }) { _, lost, tool -> heardBy("me", lost, tool) }

    /** What this window does once its Sign out's load ran: nothing, or the panel's own words and list. */
    @Volatile private var heardBy: (String, ReviewService.Lost?, String?) -> Unit = { _, _, _ -> }

    fun `test A3 - your Sign out during a load that picked before it stays yours`() {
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
        assertEquals("lost as me, by your Sign out", listOf("me", true), listOf(service.lost?.login, service.lost?.byYou))
    }

    fun `test A4 - your Sign out while the review exits forgets the account once it ended`() =
        assertNull("the repository forgets the account you signed out of", signOutDuringExit(ghHolds = false))

    fun `test your Sign out while the review exits keeps the account gh still holds`() =
        assertEquals("gh's sign-in of it keeps it", "me", signOutDuringExit(ghHolds = true))

    fun `test your Sign out during the review forgets the account when it exits`() =
        assertNull("the repository forgets the account you signed out of", signOutThenExit(ghHolds = false))

    fun `test your Sign out during the review keeps the account gh signed in again before it exits`() =
        assertEquals("gh's sign-in of it keeps it", "me", signOutThenExit(ghHolds = true))

    /** Signs out of me here, its load done (lost, yours), then Exit; the account the repository remembers after. */
    private fun signOutThenExit(ghHolds: Boolean): String? {
        loadWorking()
        working = false
        signOutHere()
        waitUntil { service.lost != null && service.busy.ending == null }
        assertEquals("lost as me, by your Sign out", listOf("me", true), listOf(service.lost?.login, service.lost?.byYou))
        working = ghHolds
        exit()
        pump(300)
        return AccountFile(git).login("github.com")
    }

    /** Signs out of me while Exit's checkout is under way; the account the repository remembers after. */
    private fun signOutDuringExit(ghHolds: Boolean): String? {
        loadWorking()
        val hooks = repo.resolve(".git/hooks"); Files.createDirectories(hooks)
        val armed = repo.resolve("armed"); val entered = repo.resolve("entered"); val go = repo.resolve("go")
        Files.writeString(hooks.resolve("post-checkout"), "#!/bin/sh\n[ -f \"$armed\" ] || exit 0\nrm \"$armed\"; touch \"$entered\"\n" +
            "i=0; while [ ! -f \"$go\" ] && [ \$i -lt 200 ]; do sleep 0.05; i=\$((i+1)); done\n")
        hooks.resolve("post-checkout").toFile().setExecutable(true)
        Files.writeString(armed, "")
        // the Sign out lands while Exit's checkout is held: Exit's own forget is decided by then
        val signer = com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            check(waitUntil(edt = false) { Files.exists(entered) }) { "Exit's checkout never ran" }
            working = ghHolds
            signOutHere()
            Files.writeString(go, "")
        }
        exitReview(project)
        signer.get(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        waitUntil { !service.isActive && service.busy.ending == null }
        pump(500)
        return AccountFile(git).login("github.com")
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
            } finally { service.busy.release(claim); waitUntil { service.busy.ending == null }; working = true }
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
                else service.reloadAccount(drop = true) // another window's click: not yours, its answer dropped all the same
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

    /** Signing in again on a lost review with one tick waiting: what the notice says waited and was sent, and what went. */
    private fun signedInAgainWithTick(): String {
        loadLost()
        val asks = asked.size
        tick()
        // the tick's own ask (is the account back?) picks first, on gh still signed out: none of its loads races the sign-in's
        assertTrue("the tick asked", waitUntil(edt = false) { asked.size > asks })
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

    /** other signs in on github.com in [here]'s window (null: another window), forgetting me's pair (Accounts.save). */
    private fun otherSignsIn(here: com.intellij.openapi.project.Project? = project): MutableList<String> {
        val heard = java.util.concurrent.CopyOnWriteArrayList<String>()
        gone += "me"
        ReviewService.signInChanged("github.com", "other", here, { _, out, lost, tool -> heard += "$out lost=${lost?.login} tool=$tool" })
        return heard
    }

    /** What went on the ended pick [old] after the sign-in, a tick and a write made after it, and what the review goes as. */
    private fun afterReplaced(old: Int): String {
        tick(); editDone(); pump(500)
        val p = service.account; val l = service.lost
        return "ticks on ended=${sentOn.count { it <= old }} writes on ended=${edits.count { it.substringBefore(':').toInt() <= old }} " +
            "goes as=${p?.cli ?: p?.account} lost=${l?.login} yours=${l?.byYou}"
    }

    fun `test another account's sign-in moves a review on the replaced own token to gh's same login`() {
        val old = ownLoaded()
        val heard = otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && heard.isNotEmpty() })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=gh lost=null yours=null", afterReplaced(old))
        assertEquals("heard as me going on through gh", listOf("me lost=null tool=gh"), heard)
    }

    fun `test another account's sign-in loses a review on the replaced own token as your own click`() {
        val old = ownLoaded(); ghHolds = false
        otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=me yours=true", afterReplaced(old))
    }

    fun `test another account's sign-in in another window loses the review as elsewhere's`() {
        val old = ownLoaded(); ghHolds = false
        otherSignsIn(here = null)
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=me yours=false", afterReplaced(old))
    }

    fun `test another account's sign-in while a step holds the review sends nothing on the replaced token`() {
        val old = ownLoaded(); ghHolds = false
        val claim = hold(ReviewService.Ending.SWITCHING)
        try { otherSignsIn(); tick(); editDone(); service.reload(claim); tick() } finally { service.busy.release(claim) }
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        pump(500)
        assertEquals("ticks and writes on the replaced token", "0 0", "${sentOn.count { it <= old }} ${edits.count { it.substringBefore(':').toInt() <= old }}")
    }

    fun `test your Exit after another account's sign-in lost the review forgets the replaced account here`() {
        ownLoaded(); ghHolds = false
        otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        service.forgetAtExit()
        assertEquals("the checkout's account", null, io.github.vatsarishabh22.reviewlens.core.AccountFile(git).login("github.com"))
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
        val heard = otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && heard.isNotEmpty() })
        assertEquals("the checkout's account, and who the load asked gh for", "me [me]",
            "${AccountFile(git).login("github.com")} ${asked.drop(before).take(1)}")
    }

    fun `test another account's sign-in remembers the replaced account for a review whose cached pick another window's pass forgot`() {
        ownLoaded()
        AccountFile(git).forget("github.com", "me")
        ReviewHosts.picked.remove(git.root) // another window's review went as me too: its pass forgot every pick naming me first
        val before = asked.size
        val heard = otherSignsIn()
        assertTrue(waitUntil { service.busy.ending == null && heard.isNotEmpty() })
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

    fun `test a pick made while your Sign out removes the pair asks gh for the review's account by name, never whoever gh holds`() {
        ownLoaded()
        AccountFile(git).forget("github.com", "me")
        ghNameless = true; viewerName = "other" // gh's own active account is other: a nameless pick would go as it
        var inGap: String? = "none made"
        ReviewService.signedOut(project, "github.com", "me", {
            gone += "me"; val before = asked.size; ReviewHosts.fresh(git); inGap = asked.drop(before).firstOrNull(); true // a load's pick meanwhile
        }) { _, _, _ -> }
        assertTrue(waitUntil { service.busy.ending == null && !service.owing })
        assertEquals("who the pick made meanwhile asked gh for", "me", inGap)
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
            ReviewService.signedOut(project, "github.com", "me", { gone += "me"; true }) { _, _, _ -> } })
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
        return "loads=${service.loads - loads} same pick=${service.account === before} lost=${service.lost?.login} yours=${service.lost?.byYou}".also {
            assertEquals("loss unchanged", lostBefore?.byYou, service.lost?.byYou)
        }
    }

    fun `test another account's sign-in leaves a review on gh's same login alone`() =
        assertEquals("loads=0 same pick=true lost=null yours=null", untouchedBy({ otherSignsIn() }) { loadWorking() })

    fun `test another account's sign-in leaves a review already lost as the account alone`() =
        assertEquals("loads=0 same pick=true lost=me yours=false", untouchedBy({ otherSignsIn() }) {
            ownHolds = true; accountKept = true; ghHolds = false; gone += "me"; load()
            assertEquals("lost own pick", "false me null", "${service.account?.host != null} ${service.account?.account} ${service.account?.cli}")
        })

    fun `test another account's sign-in on another server leaves the review alone`() =
        assertEquals("loads=0 same pick=true lost=null yours=null", untouchedBy({ ReviewService.signInChanged("gitlab.com", "other", project) }) { ownLoaded() })

    fun `test signing in again as the same login in another case ends nothing`() {
        ownLoaded()
        val ended = java.util.concurrent.CopyOnWriteArrayList<String>()
        ReviewService.signInChanged("github.com", "ME", project, { _, out, _, _ -> ended += out })
        assertTrue(waitUntil { service.busy.ending == null })
        tick(); assertTrue(answered.waited()); pump(500)
        assertEquals("ended, lost, and the tick sent", "ended=[] lost=null sent=1", "ended=$ended lost=${service.lost?.login} sent=${sentOn.size}")
    }

    fun `test a switch carries a re-scoped review's ticks when another account signs in just before`() {
        ownHolds = true
        // decision A: the carry reads the replaced account once, sending nothing
        assertEquals("kept=true sent on me=0", switchToOther { otherSignsIn() })
    }

    /** What a timed-out Sign out's loads said (none: the failure is what's said), read once they ran. */
    private val timedOutHeard = java.util.concurrent.CopyOnWriteArrayList<String>()

    /** Your Sign out of me here whose keychain didn't answer, the pair gone before it when [pairGone]: whether it threw. */
    private fun signOutTimesOut(pairGone: Boolean): String = runCatching {
        ReviewService.signedOut(project, "github.com", "me", { if (pairGone) gone += "me"; throw CliException("Your keychain didn't answer", timedOut = true) }) { _, lost, _ -> timedOutHeard += "lost=${lost?.login}" }
    }.exceptionOrNull().let { "threw=${it != null}" }

    fun `test your Sign out whose keychain timed out after the pair went loads the review again, nothing going on the removed token`() {
        val old = ownLoaded(); ghHolds = false
        assertEquals("threw=true", signOutTimesOut(pairGone = true))
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=me yours=true", afterReplaced(old))
        assertEquals("the Sign out's words, after its load", emptyList<String>(), timedOutHeard)
    }

    fun `test your Sign out whose keychain timed out with the pair kept goes on as me`() {
        ownLoaded(); val loads = service.loads
        assertEquals("threw=true", signOutTimesOut(pairGone = false))
        assertTrue(waitUntil { service.busy.ending == null && service.loads > loads })
        pump(300)
        val p = service.account
        assertEquals("goes on as me's own token, unheard", "true me null lost=null []", "${p?.host != null} ${p?.account} ${p?.cli} lost=${service.lost?.login} $timedOutHeard")
    }

    fun `test your Sign out the keychain refused before anything was removed leaves the review as it was`() {
        ownLoaded(); val loads = service.loads
        val threw = runCatching { ReviewService.signedOut(project, "github.com", "me", { throw CliException("Your keychain refused", unsent = true) }) { _, _, _ -> timedOutHeard += "heard" } }.isFailure
        pump(300); tick(); assertTrue(answered.waited()); pump(300)
        assertEquals("threw=true loads=0 sent=1 lost=null heard=[]", "threw=$threw loads=${service.loads - loads} sent=${sentOn.size} lost=${service.lost?.login} heard=$timedOutHeard")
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
        ReviewService.signedOut(project, "github.com", "me", { old = ownLoaded(); gone += "me"; true }) { _, _, _ -> }
        assertTrue(waitUntil { service.busy.ending == null && service.lost != null })
        assertEquals("ticks on ended=0 writes on ended=0 goes as=null lost=me yours=true", afterReplaced(old))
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
        return "said=${said.count { it == "Couldn't load the review again" }} lost=${service.lost?.login} yours=${service.lost?.byYou}"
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
        assertEquals("said=1 lost=null yours=null", after)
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
        assertEquals("said=1 lost=null yours=null", after)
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

    fun `test your Sign out whose load failed sends nothing on the removed token and loads again, yours, when the next step ends`() {
        val old = ownLoaded(); ghHolds = false
        val heard = java.util.concurrent.CopyOnWriteArrayList<String>(); val between = mutableListOf<String>()
        val after = loadFailsThen({ ReviewService.signedOut(project, "github.com", "me", { gone += "me"; true }) { _, lost, _ -> heard += "lost=${lost?.login}" } }, between = {
            nothingOn(old, between); between += "heard=$heard" })
        assertEquals("between the failure and the next step", listOf("writes on ended=0 ticks on ended=0", "heard=[]"), between)
        assertEquals("said=1 lost=me yours=true sent on ended=0 heard=[lost=me]", "$after sent on ended=${sentOn.count { it <= old }} heard=$heard")
    }

    fun `test another account's sign-in whose load failed sends nothing on the replaced token and ends it when the next step ends`() {
        val old = ownLoaded(); ghHolds = false
        val between = mutableListOf<String>(); var heard = listOf<String>()
        val after = loadFailsThen({ heard = otherSignsIn() }, between = { nothingOn(old, between) })
        assertEquals("between the failure and the next step", listOf("writes on ended=0 ticks on ended=0"), between)
        assertEquals("said=1 lost=me yours=true sent on ended=0 heard=[me lost=me tool=null]", "$after sent on ended=${sentOn.count { it <= old }} heard=$heard")
    }

    fun `test your Exit right after a Sign out whose load failed forgets the account once the owed load runs`() {
        ownLoaded(); ghHolds = false
        loadFailsThen({ ReviewService.signedOut(project, "github.com", "me", { gone += "me"; true }) { _, _, _ -> } }) {
            exit() // the next step: its end runs the owed load, the review gone by then
            assertTrue(waitUntil { io.github.vatsarishabh22.reviewlens.core.AccountFile(git).login("github.com") == null })
        }
    }

    fun `test signing in again whose load failed recovers the review when the next step ends`() {
        loadLost()
        val heard = java.util.concurrent.CopyOnWriteArrayList<String>()
        val after = loadFailsThen({ working = true; ReviewService.signInChanged("github.com", "me") { _, lost, _ -> heard += "lost=$lost" } })
        assertEquals("said=1 lost=null yours=null heard=[lost=false]", "$after heard=$heard")
    }

    fun `test a call's ask to load again that failed recovers the review when the next step ends`() {
        loadLost()
        assertEquals("said=1 lost=null yours=null", loadFailsThen({ working = true; service.reloadAccount() }))
    }

    fun `test your Sign out owed together with another load stays yours`() {
        loadWorking()
        val claim = hold(ReviewService.Ending.POSTING)
        try {
            working = false
            signOutHere()
            service.reloadAccount() // a 401's load, owed after it
        } finally { service.busy.release(claim) }
        waitUntil { service.lost != null && service.busy.ending == null }
        assertEquals("lost as me, by your Sign out", listOf("me", true), listOf(service.lost?.login, service.lost?.byYou))
    }

    fun `test a lost merge request, which reads no Viewed, recovers on a write that finds the account working`() {
        ReviewLifecycle(git).exit()
        val mr = ReviewTarget.forPr(next.incrementAndGet(), "t", "pr", "main", unit = ReviewUnit.MR)
        ReviewLifecycle(git).start(mr, head)
        ReviewMeta.change(git, mr.key) { ReviewMeta(mr, ScopeRange(git.revParse("main"), head), "All", emptyMap()) }
        loadLost()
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

    fun `test a box's text outlives its review and its file's scope in a notice, and holds no later comment back`() {
        val left = onFile { e -> openBox(e); boxField()!!.text = "mine"; said.clear(); notes.clear(); exit(); pump(300)
            "${boxField()} ${notes.filter { "added" in it.title }.map { "${it.title}: ${it.content} ${it.actions.map { a -> a.templateText }} expired=${it.isExpired} review's=${it is io.github.vatsarishabh22.reviewlens.services.ReviewNotice}" }}" }
        assertEquals("null [Your comment wasn't added: The review ended with this text still in its box. Copy it to keep it. [Copy text] expired=false review's=false]", left)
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
            "lost=${service.lost?.login} yours=${service.lost?.byYou} cli=${service.account?.cli} remembered=${AccountFile(git).login("github.com")} warned=${said.count { "isn't signed in any more" in it }}"
    }

    private fun signOutOfMe() = ReviewService.signedOut(project, "github.com", "me", { gone += "me"; true }) { _, _, _ -> }

    fun `test your Sign out while a review is restored sends nothing as the account, and says its ticks wait`() {
        ghHolds = false
        assertEquals("ticks on ended=0 writes on ended=0 lost=me yours=false cli=null remembered=me warned=1", openingWhile { signOutOfMe() })
    }

    fun `test your Sign out while a review starts, its pick not made yet, sends nothing as the account, and says its ticks wait`() {
        ghHolds = false
        assertEquals("ticks on ended=0 writes on ended=0 lost=me yours=false cli=null remembered=me warned=1",
            openingWhile(ReviewService.Ending.SWITCHING, atPick = true) { signOutOfMe() })
    }

    fun `test your Sign out while a review is restored goes on as gh's same login`() {
        assertEquals("ticks on ended=0 writes on ended=0 lost=null yours=null cli=gh remembered=me warned=0", openingWhile { signOutOfMe() })
    }

    fun `test your Sign out while a review that remembered nobody is restored never moves it to another account`() {
        ghHolds = false
        AccountFile(git).forget("github.com", "me")
        assertEquals("ticks on ended=0 writes on ended=0 lost=me yours=false cli=null remembered=me warned=1", openingWhile { signOutOfMe(); asOther = true })
    }

    fun `test your Sign out the keychain refused before anything was removed keeps an opening review's own pick`() {
        val before = java.util.concurrent.atomic.AtomicInteger()
        assertEquals("lost=null picks=0", openingWhile {
            before.set(picks.get())
            runCatching { ReviewService.signedOut(project, "github.com", "me", { throw CliException("Your keychain refused", unsent = true) }) { _, _, _ -> } }
        }.let { "lost=${service.lost?.login} picks=${picks.get() - before.get()}" })
    }

    fun `test another account's sign-in while a review is restored sends nothing on the replaced token, and says its ticks wait`() {
        ghHolds = false
        assertEquals("ticks on ended=0 writes on ended=0 lost=me yours=false cli=null remembered=me warned=1",
            openingWhile { gone += "me"; ReviewService.signInChanged("github.com", "other", project) })
    }

    fun `test a Sign out of an account the store no longer held forgets its cached pick, one that never began keeps it`() {
        fun left(remove: () -> Boolean): Boolean {
            ReviewHosts.picked[git.root] = Pick(host(1), account = "me", remembered = "me")
            runCatching { ReviewService.signedOut(project, "github.com", "me", remove) { _, _, _ -> } }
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
        assertEquals("ticks on ended=0 writes on ended=0 lost=null yours=null cli=null remembered=me warned=0",
            openingWhile { ghNameless = false; ReviewService.signInChanged("github.com", "me", project) })
    }

    fun `test your Sign out in a window busy with no review reaches none and owes no load`() {
        ReviewLifecycle(git).exit()
        val claim = hold(ReviewService.Ending.LOADING)
        val (_, reviews) = signOutOfMe()
        assertEquals("0 false", "${reviews.size} ${service.owing}")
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

    private fun io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }

    /** The Review panel on this checkout (the light project's own folder is none). */
    private fun panelHere() = io.github.vatsarishabh22.reviewlens.ui.ReviewPanel(project, com.intellij.toolWindow.ToolWindowHeadlessManagerImpl.MockToolWindow(project)).also {
        com.intellij.openapi.util.Disposer.register(testRootDisposable, it)
        it.field("git").set(it, git)
    }

    fun `test your Sign out while the review exits lists again once the account is forgotten`() {
        val panel = panelHere()
        heardBy = { login, lost, tool -> panel.signOutHeard(login, lost, tool) }
        assertNull("the repository forgets the account", signOutDuringExit(ghHolds = false))
        pump(500)
        assertEquals("the list on screen was read after that", "listed remembered=null",
            (panel.field("listing").get(panel) as io.github.vatsarishabh22.reviewlens.services.Listing?)?.let { "listed remembered=${it.remembered}" })
    }

    private companion object {
        val next = java.util.concurrent.atomic.AtomicInteger()
        /** How long any wait here holds before the test fails: room for a cold, loaded machine. */
        const val WAIT_MS = 10_000L
    }
}
