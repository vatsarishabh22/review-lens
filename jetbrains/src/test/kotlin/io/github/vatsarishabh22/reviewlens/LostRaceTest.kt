package io.github.vatsarishabh22.reviewlens

import com.intellij.testFramework.replaceService
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind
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
    private val greet = ReviewHosts.greet
    @Volatile private var working = false
    /** gh's answer while the keychain holds a prompt nobody answered: said, naming no account. */
    @Volatile private var keychain = false
    private val picks = java.util.concurrent.atomic.AtomicInteger()
    /** The accounts gh's file names for the server, whom git's greeting names, and how often it was asked. */
    @Volatile private var ghAccounts: List<String> = emptyList()
    @Volatile private var greets: String? = null
    private val greeted = java.util.concurrent.atomic.AtomicInteger()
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
    /** The picks whose tool gets stuck after a 401: the call says so, unsent, and only the host is marked refused. */
    private val sticking = java.util.concurrent.CopyOnWriteArraySet<Int>()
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
    /** Why the host lists nothing, when it says so. */
    @Volatile private var listFails: String? = null
    /** The repository a pick made from now on lists. */
    @Volatile private var lists = "acme/shop"
    /** Runs as the host is asked for the list. */
    @Volatile private var whileListing: () -> Unit = {}
    /** What a list's pick offers to list instead: a fork's two. */
    @Volatile private var switch = Switch()
    /** The pull requests the host lists. */
    @Volatile private var listed: List<PullRequest> = emptyList()
    /** An edit's call held until this opens; [editEntered] once it waits. */
    @Volatile private var editGate: java.util.concurrent.CountDownLatch? = null
    private val editEntered = java.util.concurrent.CountDownLatch(1)
    /** Finish's 401 lands after its first write and the undo is refused too: it fails saying it can't tell, not refused. */
    @Volatile private var finishRefusedMidway = false
    /** Finish is taken: what it posted. */
    @Volatile private var finishTakes = false
    /** How Finish fails in place of posting; null: it posts. */
    @Volatile private var finishStops: Exception? = null
    /** What the viewer has unpublished on the host as Finish reads it; null: the read fails. */
    @Volatile private var waiting: Int? = null
    private val posted = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** What happens on this laptop right after a taken Finish posted. */
    @Volatile private var afterPost: () -> Unit = {}
    /** The words of every comment and reply a taken Finish posted. */
    private val postedComments = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** The commit each taken Finish posted on. */
    private val postedOn = java.util.concurrent.CopyOnWriteArrayList<String>()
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
        override fun openPullRequests() = whileListing().let { listFails }?.let { throw CliException(it) } ?: OpenReviews(listed, viewer = listedAs)
        override fun headRef(number: Int) = ""
        override val repository = lists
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
            override fun reviewSlot(number: Int): ReviewSlot = waiting.let { n -> object : ReviewSlot {
                override val started = n ?: throw UnsupportedOperationException(); override val open = started > 0
                override fun denied(verdict: Verdict, scopeEnd: String) = null; override fun held(outbox: Outbox, scopeEnd: String) = null
            } }
            override fun submitReview(number: Int, commit: String, summary: String, verdict: Verdict, comments: List<Draft>, replies: List<Draft>) {
                finishStops?.let { throw it }
                if (finishTakes) { posted += summary; postedOn += commit; postedComments += (comments + replies).map { it.body }; afterPost(); return }
                this@LostRaceTest.refused += n; working = false
                throw CantTell("GitHub")
            }
        }
        override val checks: ChecksSource? = null
        override val viewed = object : ViewedSync {
            override fun viewedStates(number: Int): ViewedStates {
                reads.incrementAndGet()
                readGate?.let { readEntered.countDown(); it.waited() }
                if (readTimesOut) throw CliException("timed out", timedOut = true)
                if (n in sticking) { this@LostRaceTest.refused += n; throw CliException("gh didn't answer in 10 s; check for a keychain prompt", unsent = true) }
                if (n in refusing) { this@LostRaceTest.refused += n; throw CliException("Bad credentials", refused = true) }
                return ViewedStates("PR_1", if (unlisted) emptyMap() else mapOf("a.kt" to if (n in viewedBy) ViewedState.VIEWED else ViewedState.UNVIEWED), viewerName)
            }
            override fun setViewed(reviewId: String, ticks: Map<String, Boolean>) {
                entered.countDown(); gate?.waited()
                sent += "$ticks"; sentOn += n; answered.countDown(); failure?.let { throw it }
            }
        }
    }

    /** What a page asks of the panel to connect a project, for a page that never does. */
    private fun noConnects() = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(io.github.vatsarishabh22.reviewlens.ui.Connects::class.java)) { _, _, _ -> null } as io.github.vatsarishabh22.reviewlens.ui.Connects

    /** gh's answer for the remembered account: its token works, or it is signed out (no host, Review Lens can sign in). */
    private val kind = object : HostKind by GitHubKind {
        override val unit = ReviewUnit.PR
        override val name = "GitHub"
        override fun claims(server: String, on: Machine) = true
        override fun held(server: String, on: Machine) = ghAccounts.map { HeldAccount(it, listOf("gh")) }
        override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) = picks.incrementAndGet().let {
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
            }.copy(switch = switch)
        }
    }

    // the light project's services outlive a test: each test reviews its own PR, so its first load is a new review
    private val target = ReviewTarget.forPr(next.incrementAndGet(), "t", "pr", "main", unit = ReviewUnit.PR)
    private lateinit var head: String

    /** CI on Windows runs this class in parts, side by side (`TEST_PART`, "2 of 3"): a test's name puts it in exactly one. */
    override fun run(result: junit.framework.TestResult) {
        val (part, of) = Regex("""(\d+) of (\d+)""").matchEntire(System.getenv("TEST_PART").orEmpty())?.destructured ?: return super.run(result)
        if (Math.floorMod(name.hashCode(), of.toInt()) == part.toInt() - 1) super.run(result)
    }

    override fun setUp() {
        super.setUp()
        sh("init", "-q", "-b", "main"); sh("remote", "add", "origin", "git@github.com:acme/shop.git"); sh("config", "core.sshCommand", "ssh -F /dev/null -o ProxyCommand=false") // no fetch ever leaves the machine
        Files.writeString(repo.resolve("a.kt"), "v1\n"); sh("add", "."); sh("commit", "-qm", "base")
        sh("checkout", "-qb", "pr"); Files.writeString(repo.resolve("a.kt"), "v2\n"); sh("add", "."); sh("commit", "-qm", "pr")
        head = git.revParse("HEAD"); val base = git.revParse("main")
        sh("checkout", "-q", "main")
        ReviewLifecycle(git).start(target, head)
        ReviewMeta.change(git, target.key) { ReviewMeta(target, ScopeRange(base, head), "All", emptyMap()) }
        AccountFile(git).rememberIfNone("github.com", "me", null)
        ReviewHosts.kinds = listOf(kind)
        ReviewHosts.askServer = { _, path -> serverSays(path) }; ReviewHosts.serverKinds = io.github.vatsarishabh22.reviewlens.host.signin.ServerKinds { repo.resolve(".git/ide/servers.json") }
        ReviewHosts.picked.clear()
        ReviewHosts.gitSays.clear(); ReviewHosts.greet = { _, _ -> greeted.incrementAndGet(); greets?.let { "Hi $it! You've successfully authenticated" }.orEmpty() }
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
                ReviewHosts.greet = greet; ReviewHosts.gitSays.clear(); ReviewHosts.askServer = askServer; ReviewHosts.serverKinds = serverKinds
                if (drained) { ReviewHosts.kinds = kinds; ReviewHosts.picked.clear(); service.git = null; repo.toFile().deleteRecursively() }
            } finally { super.tearDown() }
        }
    }

    private val service get() = ReviewService.of(project)

    /** The sandbox IDE's own list of accounts, as [ReviewHosts] reads it. */
    private val ideRows get() = io.github.vatsarishabh22.reviewlens.host.signin.AccountRowsFile { com.intellij.openapi.application.PathManager.getConfigDir().resolve("review-lens/accounts.json") }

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
            override val hostName = "GitHub"; override val scope = "repo read:org"; override val picksAccount = true
            override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd { release.await(); return SignInEnd.SignedIn("other") }
        }
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ gone.get() }, { _, l, _ -> heard += "panel $l" }, {}, { _, l -> heard += "panel stored $l" },
            signIn = { fake }, heard = { s, l -> heard += "heard $s $l on ${if (com.intellij.openapi.application.ApplicationManager.getApplication().isDispatchThread) "EDT" else "pool"}" }, onFailed = { _, _ -> })
        card.offer("github.com", null, ReviewUnit.PR)
        card.javaClass.getDeclaredMethod("begin").apply { isAccessible = true }.invoke(card)
        pump(500) // the code is shown, the wait under way
        gone.set(true); release.countDown(); pump(1500)
        assertEquals(listOf("heard github.com other on pool"), heard)
    }

    fun `test Copy says it copied, then offers to copy again, never moving the row`() {
        val end = java.util.concurrent.CountDownLatch(1)
        val fake = object : SignIn {
            override val hostName = "GitHub"; override val scope = "repo read:org"; override val picksAccount = true
            override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd { end.await(); return SignInEnd.Stopped }
        }
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, _, _ -> }, {}, { _, _ -> }, signIn = { fake }, onFailed = { _, _ -> })
        try {
            card.offer("github.com", null, ReviewUnit.PR)
            card.javaClass.getDeclaredMethod("begin").apply { isAccessible = true }.invoke(card); pump(500)
            val copy = com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JButton::class.java).single { it.text == "Copy" }
            val wide = copy.preferredSize; val says = mutableListOf(copy.text)
            com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection("something else"))
            copy.doClick(); says += copy.text
            pump(1_200); copy.doClick(); pump(1_200); says += copy.text // clicked again: its 2 s start again
            pump(1_200); says += copy.text
            assertEquals("[Copy, Copied, Copied, Copy again] AB12-CD34 true", "$says ${com.intellij.openapi.ide.CopyPasteManager.getInstance().getContents<String>(java.awt.datatransfer.DataFlavor.stringFlavor)} ${copy.preferredSize == wide}")
        } finally { end.countDown(); card.stop() }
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
            Row("the IDE closes") { _, _ -> io.github.vatsarishabh22.reviewlens.ui.SignInRun.closing = true },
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
                override val hostName = row.host; override val scope = if (row.host == "GitLab") "api" else "repo read:org"; override val picksAccount = row.host != "GitLab"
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
            val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ gone.get() }, { _, _, t -> heard += "said: $t" }, {}, { _, l -> heard += "stored as $l" },
                signIn = { fake }, heard = { _, l -> heard += "other windows hear $l" }, onFailed = { t, w -> heard += "said: $t: $w" })
            try {
                card.offer(if (row.host == "GitLab") "gitlab.com" else "github.com", row.asked, if (row.host == "GitLab") ReviewUnit.MR else ReviewUnit.PR)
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
            } finally { io.github.vatsarishabh22.reviewlens.ui.SignInRun.closing = false }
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
            override val hostName = "GitHub"; override val scope = "repo read:org"; override val picksAccount = true
            override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd { release.await(); return SignInEnd.SignedIn("other") }
        }
        try {
            val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ gone.get() }, { _, _, _ -> }, {}, { _, _ -> }, signIn = { fake }, onFailed = { _, _ -> })
            card.offer("github.com", null, ReviewUnit.PR)
            card.javaClass.getDeclaredMethod("begin").apply { isAccessible = true }.invoke(card)
            pump(500)
            gone.set(true); release.countDown()
            assertTrue("gh's stand-in to be said again", waitUntil { !com.intellij.ide.util.PropertiesComponent.getInstance().isValueSet(key) })
        } finally { com.intellij.ide.util.PropertiesComponent.getInstance().unsetValue(key) }
    }

    fun `test the IDE closing past its last can-exit check stops every sign-in`() {
        // the listener alone, never the platform's TOPIC: that would run the IDE's own shutdown listeners
        try { io.github.vatsarishabh22.reviewlens.ui.SignInRun.Closing().appWillBeClosed(false); assertTrue(io.github.vatsarishabh22.reviewlens.ui.SignInRun.closing) }
        finally { io.github.vatsarishabh22.reviewlens.ui.SignInRun.closing = false }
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
        ReviewHosts.switchTo(git, kind.connect(git, "github.com", emptyList(), false, "other", null)); service.switched()
        assertEquals("switched, though its load should fail", "null other true false null", "${service.lost} ${service.account?.inUse(emptyList())?.login} ${service.goesAs("github.com", "other")} ${service.goesAs("github.com", "me")} ${service.account?.host}")
        service.reload(claim); service.busy.release(claim)
        assertTrue("sent as other", answered.waited()); pump(200)
        assertEquals("other", service.account?.remembered)
        assertTrue("its balloon went", notes.single { "is signed out" in it.title }.isExpired)
    }

    fun `test 'Reviewing as' another account carries a signed-out review on, and a refused one leaves it signed out`() {
        loadLost(); tick(); pump(200); gone += "me"; working = true; notes.clear()
        fun switch(): String { var done = false; assertTrue(io.github.vatsarishabh22.reviewlens.ui.switchAccount(project, git, "other", null, "me") { done = true })
            assertTrue(waitUntil { done && service.busy.ending == null }); pump(200); return "lost=${service.lost?.login} as=${service.account?.remembered} sent=$sent" }
        val refused = "${switch()} ${notes.filter { "Not switched" in it.title }.map { it.content }}"
        listedAs = "other"
        assertEquals(listOf("lost=me as=me sent=[] [Couldn't tell which account GitHub listed this repository as.]", "lost=null as=other sent=[{a.kt=true}]"), listOf(refused, switch()))
    }

    fun `test the balloon of a signed-out review asks to exit, red, once, and Exit says the review is kept`() {
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, repo.toString(), repo.toRealPath().toString())
        loadWorking(); working = false; service.reloadAccount(); assertTrue(waitUntil { service.lost != null && service.busy.ending == null })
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
        working = false; refused += picks.get(); load(); assertEquals("signed out", "me", service.lost?.login); exit(); working = true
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

    fun `test a review goes on its own server again, neither its held sign-in nor the cached one of a mirror's used`() {
        val mirror = object : ReviewHost by host(0) { override val server = "mirror.test" }
        ReviewHosts.picked[git.root] = Pick(mirror) // made while a mirror was the project's own remote
        loadWorking()
        assertEquals("one saved before servers were goes on as it did", "mirror.test", service.account?.host?.server)
        ReviewMeta.change(git, target.key) { it!!.copy(target = target.copy(server = "github.com")) }
        ReviewHosts.picked[git.root] = service.account!! // the list's too, as the account its load remembered
        load()
        assertEquals("github.com", service.account?.host?.server)
        assertEquals("github.com", service.callHost().server)
    }

    fun `test a review on another server than the project now says so, lost as nobody and nobody remembered there`() {
        loadWorking()
        ReviewMeta.change(git, target.key) { it!!.copy(target = target.copy(server = "gitlab.example")) }
        Files.delete(git.gitDir.resolve("review-lens/account.json")); working = false // the mirror's sign-in has ended
        load()
        assertEquals("nobody lost, nobody held", "null null", "${service.lost?.login} ${service.account?.host}")
        working = true
        load(); val loads = service.loads
        assertEquals("This review is on gitlab.example, but `origin` isn't any more: point it back there, or exit the review",
            runCatching { service.callHost() }.exceptionOrNull()?.message)
        pump(500)
        assertEquals("nobody remembered there, no load for it", "null 0", "${AccountFile(git).login("github.com")} ${service.loads - loads}")
    }

    /** Nothing remembered for the checkout, its cached pick left. */
    private fun noAccount() { Files.deleteIfExists(git.gitDir.resolve("review-lens/account.json")) }

    /** No account remembered: a review started before account.json existed (0.1.x). */
    private fun forgetAccountFile() { noAccount(); ReviewHosts.picked.clear() }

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

    /** What a Sign out clicked in this window did, [last] repository of me's or not: this repository, its cached pick, the IDE's sign-in. */
    private fun signsOut(last: Boolean, before: () -> Unit = {}): String {
        var removed = 0
        ReviewHosts.picked[git.root] = Pick(host(1), account = "me", remembered = AccountFile(git).login("github.com"))
        val out = ReviewService.signedOut(project, git, "github.com", "me", last = { before(); last }) { removed++; true }
        return "waits=${out.waits} last=${out.last} removed=$removed here=${AccountFile(git).signedOut("github.com")} remembered=${AccountFile(git).login("github.com")} pick=${ReviewHosts.current(git)?.host != null}"
    }

    fun `test Sign out waits for this window's review, open or opening, nothing written, and at home ends this repository only`() {
        val opening = hold(ReviewService.Ending.LOADING).let { c -> signsOut(last = true).also { service.busy.release(c) } }
        loadWorking()
        val open = signsOut(last = true)
        ReviewLifecycle(git).exit(); load()
        val home = signsOut(last = false)
        AccountFile(git).remember("github.com", "me", null)
        assertEquals(listOf("waits=true last=false removed=0 here=null remembered=me pick=true", "waits=false last=false removed=0 here=null remembered=me pick=true",
            "waits=null last=false removed=0 here=me remembered=null pick=false", "waits=null last=true removed=1 here=me remembered=null pick=false").joinToString("\n"),
            listOf(opening, open, home, signsOut(last = true)).joinToString("\n"))
    }

    fun `test only a pick kept for a repository says whose sign-in it uses, never one a switch tried`() {
        loadWorking(); ReviewLifecycle(git).exit(); load()
        val rows = ideRows
        fun uses() = rows.read().single().folders.isNotEmpty()
        rows.write(listOf(io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("t", "github.com", "me")))
        try {
            val said = mutableListOf<String>(); fun say(what: String) { said += "$what ${uses()}" }
            AccountFile(git).remember("github.com", "me", "Review Lens"); ownHolds = true
            ReviewHosts.pickAs(git, "me"); say("tried")
            ReviewHosts.forList(git); say("listed")
            ownHolds = false; ReviewHosts.forList(git); say("gh stands in")
            AccountFile(git).remember("github.com", "me", "gh"); ReviewHosts.pickAs(git, "me", "gh"); say("gh tried")
            ReviewHosts.switchTo(git, ReviewHosts.pickAs(git, "me", "gh")); say("switched to gh")
            ownHolds = true; AccountFile(git).remember("github.com", "other", "gh"); ReviewHosts.picked.remove(git.root)
            val gate = java.util.concurrent.CountDownLatch(1); pickGate = gate; AccountFile(git).remember("github.com", "me", "Review Lens")
            val late = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().submit<Pick?> { ReviewHosts.forList(git) }
            try { assertTrue("a list on its way", pickEntered.waited()); AccountFile(git).remember("github.com", "other", "gh") } finally { gate.countDown() }
            late.get(10, java.util.concurrent.TimeUnit.SECONDS); say("a list as me landing after a switch")
            assertEquals("tried false, listed true, gh stands in true, gh tried true, switched to gh false, a list as me landing after a switch false", said.joinToString())
        } finally { rows.write(emptyList()) }
    }

    fun `test a signed-out review's menu says the account is back only while its repository isn't signed out, whichever came first`() {
        val rows = ideRows
        rows.write(listOf("me", "alex").map { io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount(it, "github.com", it) }) // this IDE holds both all along
        fun menu() = ReviewHosts.reviewer(git, service.account, service.lost)!!.let { now -> io.github.vatsarishabh22.reviewlens.ui.AccountRow.run { "${menuItems(now, lost = true).map { it.use ?: MenuText.plain(it.text) }} ${menuNote(now, true, true)!!.substringBefore(":")}" } }
        fun ends() { tick(); assertTrue(waitUntil { service.lost != null && service.busy.ending == null }); pump(200) }
        val file = AccountFile(git); val menus = mutableListOf<String>()
        try {
            loadWorking(); file.signOut("github.com", "me"); ends(); menus += menu() // another IDE's Sign out
            file.remember("github.com", "me", null); load(); menus += menu() // signed in there again
            service.switched(); loadWorking(); working = false; refused += picks.get(); ends(); menus += menu() // the host refused its token
            file.signOut("github.com", "me"); load(); menus += menu()
        } finally { rows.write(emptyList()) }
        val out = "[✓ me · signed out, alex, Exit and sign in as me] Switching keeps this review"
        val back = "[✓ me · signed out in this review, alex, Exit and continue as me] me is signed in again, but this review started before that. Exit to continue."
        assertEquals(listOf(out, back, back, out).joinToString("\n"), menus.joinToString("\n"))
    }

    fun `test a review signed out here goes as the account you left alone, and its load leaves the repository signed out`() {
        working = true; ReviewHosts.signOutHere(git, "github.com", "me"); load(); pump(200)
        assertEquals("me true false out=me", "${service.lost?.login} ${service.goesAs("github.com", "me")} ${service.goesAs("github.com", "alex")} out=${AccountFile(git).signedOut("github.com")}")
    }

    fun `test a repository's account that can't be read never says a signed-out one is back`() {
        val rows = ideRows
        rows.write(listOf(io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("me", "github.com", "me")))
        val file = git.gitDir.resolve("review-lens/account.json").toFile()
        try {
            loadWorking(); AccountFile(git).signOut("github.com", "me"); tick(); assertTrue(waitUntil { service.lost != null && service.busy.ending == null }); pump(200)
            file.takesReads(false)
            assertEquals("Keep reviewing. Nothing is sent until you sign in.", io.github.vatsarishabh22.reviewlens.ui.AccountRow.menuNote(ReviewHosts.reviewer(git, service.account, service.lost)!!, true, true))
        } finally { file.takesReads(true); rows.write(emptyList()) }
    }

    /** me's review with a.kt viewed here and unticked on the host since, exited; what a switch to [login] through [via] then queues, says and writes. */
    private fun switchedAtHome(login: String, via: String?, before: () -> Unit = {}): String {
        AccountFile(git).remember("github.com", "me", "gh"); working = true; load(); tick(); assertTrue(answered.waited()); pump(300); exit(); pump(200)
        listed = listOf(PullRequest(target.prNumber!!, "t", "pr", head, "main", Person("x", "x"))); listedAs = login; ownHolds = via == "Review Lens"
        before(); notes.clear()
        var done = false; assertTrue(io.github.vatsarishabh22.reviewlens.ui.switchAccount(project, git, login, via, "me") { done = true })
        assertTrue(waitUntil { done && service.busy.ending == null }); pump(200)
        return "queued=${ReviewMeta.load(git, target.key)?.unsent} ${AccountFile(git).login("github.com")} via ${AccountFile(git).via("github.com")} ${notes.map { "${it.title} | ${it.content}" }}"
    }

    fun `test the same account through its other sign-in queues no viewed file again, and says so`() =
        assertEquals("queued=null me via Review Lens [me now goes through Review Lens here | Remembered for this repository. Nothing else changes.]", switchedAtHome("Me".lowercase(), "Review Lens"))

    fun `test coming back as the account you signed out as queues no viewed file again`() =
        assertEquals("queued=null me via gh []", switchedAtHome("me", null) { ReviewHosts.signOutHere(git, "github.com", "me") })

    fun `test coming back while the account's other sign-in stands in keeps the one the repository had`() =
        assertEquals("queued=null me via Review Lens []", switchedAtHome("me", null) { AccountFile(git).remember("github.com", "me", "Review Lens"); ReviewHosts.signOutHere(git, "github.com", "me") })

    fun `test a Sign out that can't tell whether another repository uses the account removes nothing and says so, whichever sign-in it went through`() {
        loadWorking(); exit(); pump(200)
        val own = Pick(host(1), account = "me", remembered = "me", server = "github.com"); val gh = Pick(host(1), cli = "gh", remembered = "me", server = "github.com")
        val unread = "Review Lens couldn't read its list of accounts"; var removed = 0
        val said = listOf("Review Lens" to own, "gh" to gh, "gh" to own, "Review Lens" to gh, "gh" to null).map { (via, pick) ->
            AccountFile(git).remember("github.com", "me", via); if (pick == null) ReviewHosts.picked.remove(git.root) else ReviewHosts.picked[git.root] = pick
            ReviewService.signedOut(project, git, "github.com", "me", last = { throw CliException(unread) }) { removed++; true } }
        assertEquals("signed out all the same", "me", AccountFile(git).signedOut("github.com"))
        assertEquals(setOf(ReviewService.Companion.SignedOut(unread = unread)) to 0, said.toSet() to removed)
        assertEquals("Review Lens no longer uses me in acme/shop. Nothing else changed: Review Lens couldn't read its list of accounts.",
            io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.signedOutText("me", "acme/shop", "GitHub", said.first()))
    }

    fun `test the sign-in in use is never another account's, once the repository switched to that one`() {
        loadWorking(); exit(); pump(200)
        AccountFile(git).remember("github.com", "alex", "gh"); ReviewHosts.picked.remove(git.root)
        assertEquals("null gh", "${ReviewHosts.viaInUse(git, "github.com", "me")} ${ReviewHosts.viaInUse(git, "github.com", "alex")}")
    }

    fun `test another account still gets the files viewed at today's version`() =
        assertEquals("queued={a.kt=true} other via Review Lens []", switchedAtHome("other", "Review Lens"))

    fun `test an open review through its account's other sign-in sends nothing again, and its next tick goes on the new one`() {
        loadWorking(); tick(); assertTrue(answered.waited()); pump(300); viewedBy += picks.get()
        sent.clear(); sentOn.clear(); listedAs = "me"; ownHolds = true; val old = picks.get()
        var done = false; assertTrue(io.github.vatsarishabh22.reviewlens.ui.switchAccount(project, git, "me", "Review Lens", "me") { done = true })
        assertTrue(waitUntil { done && service.busy.ending == null }); pump(300)
        val after = "sent=$sent viewed=${service.meta?.reviewed?.containsKey("a.kt")} via=${service.account?.via}" // unticked on the host since, as every pick but the old one reads
        tick(); assertTrue(waitUntil { sent.isNotEmpty() }); pump(100)
        assertEquals("sent=[] viewed=false via=Review Lens then [{a.kt=true}] on the new one=true", "$after then $sent on the new one=${sentOn.all { it > old }}")
    }

    fun `test a list begun before you picked the account's other sign-in is made again, never kept for the one you left`() {
        loadWorking(); ReviewLifecycle(git).exit(); load()
        val rows = ideRows
        rows.write(listOf(io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("t", "github.com", "me")))
        try {
            AccountFile(git).remember("github.com", "me", "Review Lens"); ownHolds = true; ReviewHosts.picked.remove(git.root)
            val gate = java.util.concurrent.CountDownLatch(1); pickGate = gate
            val late = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService().submit<Pick?> { ReviewHosts.forList(git) }
            try { assertTrue("a list on its way", pickEntered.waited()); ownHolds = false; ReviewHosts.switchTo(git, Pick(host(99), cli = "gh", remembered = "me", server = "github.com")) } finally { gate.countDown() }
            late.get(10, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("gh, used by no folder", "gh []", "${ReviewHosts.current(git)?.via} ${rows.read().single().folders}")
        } finally { rows.write(emptyList()) }
    }


    /** The Review panel over this test's repository, its first list in. */
    private fun panel(signIn: (String) -> SignIn? = ReviewHosts::signIn) = io.github.vatsarishabh22.reviewlens.ui.ReviewPanel(project, com.intellij.toolWindow.ToolWindowHeadlessManagerImpl.MockToolWindow(project), signIn).also { p ->
        p.javaClass.getDeclaredField("git").apply { isAccessible = true }.set(p, git)
        pump(300); var listed = false; p.whenListed { listed = true }; assertTrue("listed", waitUntil { listed }); pump(100)
    }

    /** The repository line in [panel] as it reads: its words, "▾" with a menu, and whether it can be clicked; null while hidden. */
    private fun line(panel: io.github.vatsarishabh22.reviewlens.ui.ReviewPanel): String? = com.intellij.util.ui.UIUtil.findComponentOfType(panel, io.github.vatsarishabh22.reviewlens.ui.RepositoryLine::class.java)!!.takeIf { it.isVisible }
        ?.let { l -> com.intellij.util.ui.UIUtil.findComponentsOfType(l, javax.swing.JLabel::class.java).mapNotNull { it.text?.ifEmpty { null } }.joinToString(" ") + if (l.isEnabled) " click" else "" }

    fun `test the first line names the listed repository, in a fork as its switch, and in a review the review's own`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        val panel = panel()
        try {
            assertEquals("Repository: acme/shop on GitHub", line(panel))
            fun again() { var listed = false; panel.whenListed { listed = true }; assertTrue(waitUntil { listed }); pump(100) }
            var meanwhile: String? = null; whileListing = { meanwhile = line(panel) }
            switch = Switch(Fork("me/shop", "acme/shop")); again()
            assertEquals("Repository: acme/shop on GitHub ▾ click", line(panel))
            assertEquals("kept while it is listed again", "Repository: acme/shop on GitHub", meanwhile)
            switch = Switch(unconfirmed = true); again()
            assertEquals("no answer about the fork yet: the menu says so", "Repository: acme/shop on GitHub ▾ click", line(panel))
            working = false; again()
            assertEquals("signed out, the card under it", "Repository: acme/shop on GitHub", line(panel)); working = true
            switch = Switch(Fork("me/shop", "acme/shop")); again()
            assertEquals("Repository: acme/shop on GitHub ▾ click", line(panel))
            // the review below: on a company's server, while the project is on github.com, whose choices aren't its own
            ReviewLifecycle(git).start(target, head); ReviewMeta.change(git, target.key) { it!!.copy(target = target.copy(server = "git.acme.test")) }
            load(); assertTrue(waitUntil { line(panel)?.contains("git.acme.test") == true })
            assertEquals("the review's own server, never the project's", "Repository: acme/shop on git.acme.test (GitHub)", line(panel))
        } finally { com.intellij.openapi.util.Disposer.dispose(panel) }
    }

    fun `test a pull request's page never stays under another repository's name, and one picked while a list loads is listed after it`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        switch = Switch(Fork("me/shop", "acme/shop"))
        val panel = panel()
        fun card() = panel.javaClass.getDeclaredField("card").apply { isAccessible = true }.get(panel)
        fun pick(repo: String) = panel.javaClass.getDeclaredMethod("listFrom", io.github.vatsarishabh22.reviewlens.ui.SwitchRow::class.java).apply { isAccessible = true }.invoke(panel, io.github.vatsarishabh22.reviewlens.ui.SwitchRow(repo, "", repo))
        try {
            var asked = 0; whileListing = { asked++ }
            panel.javaClass.getDeclaredMethod("show", String::class.java).apply { isAccessible = true }.invoke(panel, "detail")
            pick("acme/shop"); pump(500)
            assertEquals("the one listed already: the page stays", "detail 0", "${card()} $asked")
            fun again() { var done = false; panel.whenListed { done = true }; assertTrue(waitUntil { done }); pump(100) }
            again(); assertEquals("the same repository listed again", "detail", card())
            this.lists = "me/shop"; again() // as another account, which sees another repository
            assertEquals("list Repository: me/shop on GitHub ▾ click", "${card()} ${line(panel)}")
            listFails = "HTTP 502"; again()
            assertEquals("the branches standing in are the project's own", "Repository: acme/shop on GitHub ▾ click", line(panel)); listFails = null; this.lists = "acme/shop"; again()
            // the first list read the old pick: the second pick, the repository shown all along, is listed after it
            asked = 0; whileListing = { if (++asked == 1) com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait { pick("acme/shop") } }
            pick("me/shop"); assertTrue("listed $asked times", waitUntil { asked >= 2 }); pump(500)
            assertEquals("acme/shop", ListedPick(git).repo("github.com"))
        } finally { com.intellij.openapi.util.Disposer.dispose(panel) }
    }

    fun `test in a review of the listed repository the line keeps its switch, every choice greyed`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        switch = Switch(Fork("me/shop", "acme/shop"))
        val panel = panel()
        val line = com.intellij.util.ui.UIUtil.findComponentOfType(panel, io.github.vatsarishabh22.reviewlens.ui.RepositoryLine::class.java)!!
        try {
            assertEquals(listOf("acme/shop true", "me/shop true"), line.choices().map { "${it.name} ${it.enabled}" })
            ReviewLifecycle(git).start(target, head); val n = service.loads; load(); assertTrue(waitUntil { service.loads > n && service.isActive }); pump(500)
            assertEquals("Repository: acme/shop on GitHub ▾ click", line(panel))
            assertEquals(listOf("acme/shop false", "me/shop false"), line.choices().map { "${it.name} ${it.enabled}" })
        } finally { com.intellij.openapi.util.Disposer.dispose(panel) }
    }

    /** The panel with a browser that approves [login] once [approve]d: stored in the IDE's list, as the real sign-in does. */
    private inner class Connects(val login: String) {
        val approve = java.util.concurrent.CountDownLatch(1)
        val panel = panel { object : SignIn {
            override val hostName = "GitHub"; override val scope = "repo read:org"; override val picksAccount = true
            override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd {
                while (!approve.await(20, java.util.concurrent.TimeUnit.MILLISECONDS)) if (stopped()) return SignInEnd.Stopped
                ideRows.write(listOf(io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("new", "github.com", login)) + ideRows.read()); return SignInEnd.SignedIn(login)
            }
        } }
        private fun parts(c: java.awt.Container): List<java.awt.Component> = c.components.filter { it.isVisible }.flatMap { listOf(it) + if (it is java.awt.Container) parts(it) else emptyList() }
        fun words() = parts(panel).mapNotNull { when (it) { is javax.swing.text.JTextComponent -> it.text; is javax.swing.AbstractButton -> it.text; is javax.swing.JLabel -> it.text; else -> null } }
        fun picked() = parts(panel).filterIsInstance<javax.swing.JRadioButton>().associate { it.accessibleContext.accessibleName to it.isSelected }
        fun click(text: String) = parts(panel).filterIsInstance<javax.swing.AbstractButton>().first { it.text == text }.doClick()
        fun pick(login: String) = parts(panel).filterIsInstance<javax.swing.JRadioButton>().first { it.accessibleContext.accessibleName == login }.doClick()
        fun open() { panel.javaClass.getDeclaredMethod("connectNew", String::class.java).apply { isAccessible = true }.invoke(panel, "github.com"); says("AB12-CD34") }
        fun says(text: String) = assertTrue("\"$text\" in ${words()}", waitUntil { words().any { text in it } })
        fun held() = (panel.javaClass.getDeclaredField("listing").apply { isAccessible = true }.get(panel) as io.github.vatsarishabh22.reviewlens.services.Listing).held.map { "${it.login} ${it.from}" }
        fun saved() = AccountFile(git).let { "${it.login("github.com")} via ${it.via("github.com")}" }
        fun close() { approve.countDown(); pump(200); ideRows.write(emptyList()); com.intellij.openapi.util.Disposer.dispose(panel) }
    }

    fun `test a new account connected at home switches nothing until asked, and can be removed again`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        val c = Connects("octo")
        try {
            val was = c.saved(); c.open(); assertFalse("nobody named: ${c.words()}", c.words().any { "Reviewing as" in it || it == "me" })
            var again = false; c.panel.whenListed { again = true }; assertTrue(waitUntil { again }); assertTrue("a list leaves the code up", "AB12-CD34" in c.words())
            c.approve.countDown(); c.says("octo is connected"); assertTrue("listed: ${c.held()}", waitUntil { c.held().any { it.startsWith("octo") } }); pump(200)
            assertEquals("$was | true", "${c.saved()} | ${"octo is connected" in c.words()}")
            notes.clear(); c.click("Remove it"); assertTrue(waitUntil { notes.isNotEmpty() }); pump(300)
            assertEquals("octo removed | [] | $was", "${notes.first().title} | ${ideRows.read()} | ${c.saved()}")
        } finally { c.close() }
    }

    fun `test an account another repository uses stays, though 'Remove it' was clicked`() {
        loadWorking(); exit(); pump(200)
        val other = java.nio.file.Files.createTempDirectory("other"); check(ProcessBuilder("git", "init", "-q", other.toString()).start().waitFor() == 0)
        try {
            AccountFile(GitClient(other)).remember("github.com", "octo", "Review Lens")
            fun removed(vararg folders: String): String { ideRows.write(listOf(io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("t", "github.com", "octo", folders = folders.toSet()))); return "${ReviewService.removeUnused(project, "github.com", "octo")} ${ideRows.read().size}" }
            assertEquals("false 1, true 0", "${removed(other.toString())}, ${removed()}")
        } finally { ideRows.write(emptyList()); other.toFile().deleteRecursively() }
    }

    fun `test a review that begins takes the connect screen away, never the sign-in, which is said`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        val c = Connects("octo")
        try {
            c.open(); if (ReviewLifecycle(git).active() == null) ReviewLifecycle(git).start(target, head); loadWorking(); pump(300)
            assertFalse("${c.words()}", "AB12-CD34" in c.words()); notes.clear(); c.approve.countDown()
            assertTrue(waitUntil { notes.any { it.title == "Signed in to GitHub as octo" } })
            assertEquals("This review goes on as me.", notes.first { it.title == "Signed in to GitHub as octo" }.content)
        } finally { c.close() }
    }

    fun `test a pull request opened from a balloon is shown, not opened behind the connect screen`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        val c = Connects("octo")
        try {
            c.open(); val pr = ReviewTarget("pr-8", "Next one", 8, "next", "origin/main")
            c.panel.javaClass.getDeclaredMethod("openDetail", io.github.vatsarishabh22.reviewlens.services.ListedTarget::class.java).apply { isAccessible = true }.invoke(c.panel, io.github.vatsarishabh22.reviewlens.services.ListedTarget(pr, "Next one", null))
            assertEquals("true false", "${c.words().any { "Next one" in it }} ${"AB12-CD34" in c.words()}")
        } finally { c.close() }
    }

    fun `test a refused account keeps its reason and the branches when another account joins the question`() {
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, _, _ -> }, {}, { _, _ -> }, signIn = { null }, onFailed = { _, _ -> })
        val held = listOf("a", "b", "c").map { HeldAccount(it, listOf("gh")) }
        fun shown() = "${com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JRadioButton::class.java).filter { it.isSelected }.map { it.accessibleContext.accessibleName }} ${com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JTextArea::class.java).any { it.isVisible && it.text == "No answer." }} ${card.refusing}"
        card.ask(FirstQuestion("github.com", held.take(2), null), ReviewUnit.PR, "acme/shop"); card.choose("b"); card.refuse("b", "No answer")
        card.ask(FirstQuestion("github.com", held, null), ReviewUnit.PR, "acme/shop"); val joined = shown()
        card.ask(FirstQuestion("github.com", listOf(held[0], held[2]), null), ReviewUnit.PR, "acme/shop")
        assertEquals("[b] true true | [a] false false", "$joined | ${shown()}")
    }

    fun `test connecting from the first open's question lists the new account there, the one selected unmoved`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        java.nio.file.Files.deleteIfExists(repo.resolve(".git/review-lens/account.json")); ReviewHosts.picked.remove(git.root); ghAccounts = listOf("me", "alex")
        val c = Connects("octo")
        try {
            c.pick("alex"); c.click("Connect a new account…"); c.says("AB12-CD34"); assertFalse("${c.words()}", c.words().any { "Which account" in it })
            c.approve.countDown(); c.says("octo is connected"); assertTrue(waitUntil { c.held().any { it.startsWith("octo") } }); pump(200); c.click("Done"); pump(100)
            assertEquals(mapOf("me" to false, "alex" to true, "octo" to false), c.picked().toSortedMap(compareBy { listOf("me", "alex", "octo").indexOf(it) }).toMap())
            assertEquals("nothing remembered", "null via null", c.saved())
        } finally { c.close(); ghAccounts = emptyList() }
    }

    fun `test a keychain that didn't keep a sign-in is said above the card, once, and still when the card goes on to a code`() {
        loadWorking(); exit(); pump(200)
        val said = "Your keychain didn't keep your sign-in as me"; var says: String? = said
        ReviewHosts.kinds = listOf(object : HostKind by kind { override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) = Pick(null, notice = says, signIn = server, account = "me", remembered = "me") })
        val panel = panel()
        try {
            fun parts(c: java.awt.Container): List<java.awt.Component> = c.components.flatMap { listOf(it) + if (it is java.awt.Container) parts(it) else emptyList() }
            /** The notes shown, and whether each is above the card. */
            fun shown() = parts(panel).let { all -> val card = all.indexOfFirst { it is io.github.vatsarishabh22.reviewlens.ui.SignInCard && it.isVisible } // the question's own is hidden
                all.withIndex().filter { (_, c) -> c is javax.swing.text.JTextComponent && c.isVisible && said in c.text }.map { (n, c) -> "${(c as javax.swing.text.JTextComponent).text} above=${n < card}" } }
            val first = shown()
            says = null; var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again }); pump(100); val next = shown()
            says = said; var read: String? = null; var done = false
            io.github.vatsarishabh22.reviewlens.ui.switchAccount(project, git, "me", null, null, { read = it.notice }) { done = true }; assertTrue(waitUntil { done && service.busy.ending == null })
            assertEquals("[$said. above=true] [] $said", "$first $next $read")
        } finally { com.intellij.openapi.util.Disposer.dispose(panel) }
    }

    fun `test a switch to Review Lens's sign-in counts its repository, though another sign-in changed meanwhile`() {
        loadWorking(); exit(); pump(200)
        val rows = ideRows
        rows.write(listOf(io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("t", "github.com", "octo")))
        try {
            val since = ReviewHosts.forgetCount(); ReviewHosts.forgetPicksNaming("github.com", "someone")
            ReviewHosts.switchTo(git, Pick(host(99), account = "octo", remembered = "octo", server = "github.com"), since)
            assertEquals(setOf(git.root.toString()), rows.read().single().folders)
        } finally { rows.write(emptyList()) }
    }

    fun `test a list landing under a review doesn't use up what the keychain didn't keep`() {
        val ide = io.github.vatsarishabh22.reviewlens.host.signin.Accounts.ide
        val row = io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("t", "github.com", "me")
        loadWorking(); assertTrue(ide.unkept(row, now = true))
        ReviewHosts.kinds = listOf(object : HostKind by kind { override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) = if (list) Pick(null, notice = "gone", signIn = server, account = "me", remembered = "me") else kind.connect(git, server, remotes, list, remembered, via) })
        val panel = panel()
        try {
            val under = ide.unkept(row, now = false); exit(); pump(500)
            assertEquals("still to say under the review, said at home", "true false", "$under ${ide.unkept(row, now = false)}")
        } finally { ide.said("github.com", "me"); com.intellij.openapi.util.Disposer.dispose(panel) }
    }

    fun `test a tick still waiting when you exit and sign out of the repository never goes as the account you left`() =
        assertEquals("the one already out alone", 1, waitingAtExit { assertEquals(null, ReviewService.signedOut(project, git, "github.com", "me", last = { false }).waits) })

    fun `test a tick still waiting when you exit never goes once another IDE signed the repository out, and goes when nothing changed`() =
        assertEquals("signed out there, nothing changed", listOf(1, 2), listOf(waitingAtExit { AccountFile(git).signOut("github.com", "me") }, waitingAtExit { }))

    fun `test a tick still waiting when you exit and sign out never goes on the old token, though you sign in again before its turn`() =
        assertEquals("the one already out alone", 1, waitingAtExit { ReviewService.signedOut(project, git, "github.com", "me", last = { false }); ReviewHosts.signedInHere(git, "github.com", "me") })

    /** Two ticks, the first held on its way, the second waiting its turn as you exit; then [act], and how many went. */
    private fun waitingAtExit(act: () -> Unit): Int {
        AccountFile(git).remember("github.com", "me", null); if (ReviewLifecycle(git).active() == null) ReviewLifecycle(git).start(target, head)
        loadWorking(); pump(300); sent.clear(); val g = java.util.concurrent.CountDownLatch(1); gate = g
        try {
            tick(); pump(300); tick() // the second waits its turn
            exit(); pump(200); act()
        } finally { g.countDown(); gate = null }
        pump(800)
        return sent.size
    }

    fun `test picking the sign-in the repository remembers is said when the other one stood in for it`() {
        assertEquals("queued=null me via gh [me now goes through gh here | Remembered for this repository. Nothing else changes.]",
            switchedAtHome("me", "gh") { ReviewHosts.picked[git.root] = Pick(host(1), account = "me", remembered = "me", server = "github.com") })
    }

    fun `test picking the sign-in the repository remembers is said when glab stood in for it, its token unchecked`() {
        assertEquals("queued=null me via Review Lens [me now goes through Review Lens here | Remembered for this repository. Nothing else changes.]",
            switchedAtHome("me", "Review Lens") { AccountFile(git).remember("github.com", "me", "Review Lens"); ReviewHosts.picked[git.root] = Pick(host(1), cli = "glab", remembered = "me", unchecked = true, server = "github.com") })
    }

    fun `test picking the sign-in the repository already goes through says nothing changed, though the last list was another account's`() {
        assertEquals("queued=null me via gh []", switchedAtHome("me", "gh") { ReviewHosts.picked[git.root] = Pick(host(1), account = "alex", remembered = "alex", server = "github.com") })
    }

    fun `test picking the sign-in the repository already goes through says nothing changed`() {
        assertEquals("queued=null me via gh []", switchedAtHome("me", "gh"))
    }

    fun `test 'Sign in as' from the signed-out card says what the keychain didn't keep as it goes on to a code`() {
        loadWorking(); exit(); pump(200)
        sh("remote", "set-url", "origin", "git@ghe.acme.com:acme/shop.git"); ReviewHosts.signOutHere(git, "ghe.acme.com", "me") // no server Review Lens can ask a code of
        ReviewHosts.kinds = listOf(object : HostKind by kind { override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) = Pick(null, notice = "Not kept", signIn = server, account = "me", remembered = "me") })
        val panel = panel()
        try {
            fun parts(c: java.awt.Container): List<java.awt.Component> = c.components.flatMap { listOf(it) + if (it is java.awt.Container) parts(it) else emptyList() }
            fun said() = parts(panel).any { it is javax.swing.text.JTextComponent && it.isVisible && it.text == "Not kept." }
            val before = said(); parts(panel).filterIsInstance<javax.swing.JButton>().single { it.text == "Sign in as me" }.doClick()
            assertTrue(waitUntil { service.busy.ending == null }); pump(300)
            assertEquals("false true", "$before ${said()}")
        } finally { com.intellij.openapi.util.Disposer.dispose(panel) }
    }

    fun `test the card names the account the row would, one gh stood in for too`() {
        fun host() = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, m, _ -> when (m.name) { "openPullRequests" -> throw CliException("Bad credentials", refused = true); "getServer" -> "github.com"; "getRepository" -> "me/shop"; "getName" -> "GitHub"; else -> null } } as ReviewHost
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, _, _ -> }, {}, { _, _ -> }, signIn = { null }, onFailed = { _, _ -> })
        val list = io.github.vatsarishabh22.reviewlens.ui.PrListView({}, {}, card, "shop", connects = noConnects())
        list.show(io.github.vatsarishabh22.reviewlens.services.ReviewTargets(git, { Pick(host(), cli = "gh", standsIn = "octo", signIn = "github.com") }, { _, _, _ -> }, { _, _, _ -> emptyList() }).list(), emptyMap())
        assertEquals(listOf("Sign in again as octo"), com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JButton::class.java).map { it.text })
    }

    fun `test a project on two websites asks once, lists the one picked, and changes it in the line's menu, never in a review`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        sh("remote", "add", "gitlab", "git@gitlab.com:acme/shop.git"); sh("update-ref", "refs/remotes/origin/feat/x", "HEAD")
        val reads = java.util.concurrent.CopyOnWriteArrayList<String>(); var glSignedIn = true; var meanwhile: () -> Unit = {}
        fun on(site: String, called: String, u: ReviewUnit) = object : HostKind by kind {
            override val unit = u
            override val name = called
            override val badge = HostBadge(called.filter { it.isUpperCase() }, 0)
            override val signInApp = if (site == "gitlab.com") GitLabKind.signInApp else kind.signInApp
            override fun claims(server: String, on: Machine) = server == site
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick {
                if (site == "gitlab.com" && !glSignedIn) return Pick(null, signIn = server)
                val real = host(0)
                return Pick(object : ReviewHost by real {
                    override val name = called; override val server = site
                    override fun openPullRequests(): OpenReviews { reads += site; meanwhile.also { meanwhile = {} }(); return OpenReviews(emptyList(), viewer = "me") }
                }, cli = "tool", remembered = remembered, switch = if (site == "github.com") switch else Switch())
            }
        }
        ReviewHosts.kinds = listOf(on("gitlab.com", "GitLab", ReviewUnit.MR), on("github.com", "GitHub", ReviewUnit.PR))
        val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        val list = field(panel, "list") as io.github.vatsarishabh22.reviewlens.ui.PrListView
        fun shown(c: java.awt.Container): List<java.awt.Component> = c.components.filter { it.isVisible }.flatMap { listOf(it) + if (it is java.awt.Container) shown(it) else emptyList() }
        fun words() = shown(list).mapNotNull { when (it) { is javax.swing.text.JTextComponent -> it.text; is javax.swing.JLabel -> it.text; is javax.swing.JRadioButton -> if (it.isSelected) "(x)" else "( )"; is javax.swing.AbstractButton -> "[${it.text}]"; else -> null }?.ifEmpty { null } }
        fun click(text: String) = shown(list).filterIsInstance<javax.swing.AbstractButton>().single { it.text == text }.doClick()
        fun radio(n: Int) = shown(list).filterIsInstance<javax.swing.JRadioButton>()[n].doClick()
        fun relist() { var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again }); pump(300) }
        val menu = com.intellij.util.ui.UIUtil.findComponentOfType(panel, io.github.vatsarishabh22.reviewlens.ui.RepositoryLine::class.java)!!
        fun rows() = menu.choices().map { "${it.part}: ${if (it.ticked) "*" else ""}${it.name}${if (it.enabled) "" else " greyed"}" }
        val question = listOf("Set up reviews for ${project.name}", "You do this once for this project.", "Where is the code?", "This project is on two websites. Which one do you review on?",
            "(x)", "GitHub", "github.com/acme/shop", "( )", "GitLab", "gitlab.com/acme/shop", "[Review on GitHub]", "You can change it later.", "Who are you there?", "Start reviewing", "Reviews waiting for you show here.", "No account?", "[Review a branch instead]")
        assertEquals("nothing read, no line above", "${question} [] null", "${words()} $reads ${line(panel)}")
        fun lay(c: java.awt.Container) { c.doLayout(); c.components.filterIsInstance<java.awt.Container>().forEach(::lay) }
        val card = com.intellij.util.ui.UIUtil.findComponentOfType(list, io.github.vatsarishabh22.reviewlens.ui.WebsiteCard::class.java)!!
        repeat(3) { card.setSize(210, card.preferredSize.height); com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JComponent::class.java).forEach { it.invalidate() }; lay(card) }
        assertEquals("a long address is read whole in a narrow panel", listOf(true, true), shown(card).filterIsInstance<javax.swing.text.JTextComponent>().filter { "/" in it.text }.map { t ->
            val end = t.modelToView2D(t.document.length).bounds; end.x + end.width <= t.width && end.y + end.height <= t.height && javax.swing.SwingUtilities.convertRectangle(t.parent, t.bounds, card).maxX <= 210 })
        click("Review a branch instead"); assertTrue("a branch needs no answer", "feat/x" in words()); click("Review a branch instead")
        radio(1); relist(); assertEquals("a list read again keeps the page", "[Review on GitLab]", words().single { it.startsWith("[Review on") })
        glSignedIn = false; click("Review on GitLab"); assertTrue(waitUntil { "Who are you on GitLab?" in words() }); pump(200)
        assertEquals("[acme/shop, on GitLab, [Change]] gitlab", "${words().dropWhile { it != "Where is the code?" }.drop(1).take(3)} ${WebsiteChoice(git).remote()}")
        click("Change"); assertEquals("asked again, with the one picked selected", listOf("( )", "GitHub", "(x)", "GitLab"), words().filter { it in setOf("(x)", "( )", "GitHub", "GitLab") })
        relist(); assertTrue("a list read again leaves it", "[Review on GitLab]" in words())
        click("Review on GitLab"); assertTrue("the same one again goes on", waitUntil { "Who are you on GitLab?" in words() }); pump(200)
        glSignedIn = true; relist()
        assertEquals("Repository: acme/shop on GitLab ▾ click", line(panel))
        assertEquals(listOf("Review this project on: GitHub", "Review this project on: *GitLab"), rows())
        // in a fork there, both choices, each in its part
        switch = Switch(Fork("me/shop", "acme/shop")); notes.clear(); menu.choices().first().pick(); assertTrue(waitUntil { line(panel)?.contains("GitHub") == true }); pump(300)
        assertEquals(listOf("Review this project on: *GitHub", "Review this project on: GitLab", "Pull requests from: *acme/shop", "Pull requests from: me/shop"), rows())
        assertEquals("Reviewing on GitHub | Remembered for this project.", notes.joinToString { "${it.title} | ${it.content}" })
        // picked while a list of the other website is on its way: that one never shows
        val seen = java.util.concurrent.CopyOnWriteArrayList<String?>(); reads.clear(); val shownBefore = field(panel, "listing")
        meanwhile = { com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait { menu.choices()[1].pick() }; pumpOff(); meanwhile = { javax.swing.SwingUtilities.invokeAndWait { seen += "${field(panel, "listing") === shownBefore} ${"Loading merge requests…" in words()}" } } }
        panel.whenListed {}; assertTrue("$reads", waitUntil { line(panel)?.contains("GitLab") == true && !(field(panel, "waiting") as io.github.vatsarishabh22.reviewlens.ui.Waiters).busy }); pump(300)
        assertEquals("[github.com, gitlab.com] [true true]", "$reads $seen")
        // an account switched to while the old website's list was on its way: that switch's own list, waiting its turn, never shows either
        menu.choices().first().pick(); assertTrue(waitUntil { line(panel)?.contains("GitHub") == true }); pump(300)
        // the other website's question which account reviews it goes with the pick, before the new list is in
        val asks = field(panel, "asks") as io.github.vatsarishabh22.reviewlens.ui.SignInCard; var asked: Boolean? = null
        asks.ask(FirstQuestion("github.com", listOf("me", "alex").map { HeldAccount(it, listOf("gh")) }, null), ReviewUnit.PR, "acme/shop"); assertTrue(asks.isVisible)
        meanwhile = { javax.swing.SwingUtilities.invokeAndWait { asked = asks.isVisible } }
        menu.choices()[1].pick(); assertTrue(waitUntil { line(panel)?.contains("GitLab") == true }); pump(300); assertEquals(false, asked)
        menu.choices().first().pick(); assertTrue(waitUntil { line(panel)?.contains("GitHub") == true }); pump(300)
        val hub = field(panel, "listing"); var kept: Boolean? = null
        meanwhile = {
            val use = panel.javaClass.declaredMethods.single { it.name == "use" && it.parameterCount == 5 }.apply { isAccessible = true }
            javax.swing.SwingUtilities.invokeAndWait { use.invoke(panel, "me", null, null, false, null) }; pumpOff()
            assertTrue("the switch is done", waitUntil(false) { service.busy.ending == null }); com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait { menu.choices()[1].pick() }; pumpOff()
            meanwhile = { javax.swing.SwingUtilities.invokeAndWait { kept = field(panel, "listing") === hub } }
        }
        panel.whenListed {}; assertTrue(waitUntil { WebsiteChoice(git).remote() == "gitlab" && !(field(panel, "waiting") as io.github.vatsarishabh22.reviewlens.ui.Waiters).busy }); pump(300)
        assertEquals("true gitlab.com", "$kept ${(field(panel, "listing") as io.github.vatsarishabh22.reviewlens.services.Listing).host?.server}")
        // refused while a start or an account switch is under way
        notes.clear(); val held = service.busy.claim(ReviewService.Ending.LOADING)!!; menu.choices().first().pick(); assertTrue(waitUntil { notes.isNotEmpty() }); service.busy.release(held)
        assertEquals("gitlab Changing the website is back once that's done.", "${WebsiteChoice(git).remote()} ${notes.single().content}")
        // a sign-in approved on the website left behind hides nothing of the new one's list
        glSignedIn = false; panel.javaClass.getDeclaredField("readBefore").apply { isAccessible = true }.set(panel, true); panel.javaClass.getDeclaredField("readElsewhere").apply { isAccessible = true }.set(panel, true)
        relist(); relist(); assertTrue("${words()}", "Who are you on GitLab?" in words() || words().any { "signed out" in it }); glSignedIn = true; relist()
        menu.choices().first().pick(); assertTrue(waitUntil { line(panel)?.contains("GitHub") == true }); pump(300)
        // in a review its website stays: greyed, and one picked in a menu opened before it changes nothing
        val open = menu.choices()[1]
        ReviewLifecycle(git).start(target, head); val n = service.loads; load(); assertTrue(waitUntil { service.loads > n && service.isActive }); pump(500)
        open.pick(); pump(300)
        val other = (field(panel, "listing") as io.github.vatsarishabh22.reviewlens.services.Listing).websites!!.all.single { it.remote == "gitlab" }
        assertFalse("nor one that gets past the panel, as the review began in between", service.reviewOn(git, other))
        assertEquals("origin [true, true, true, true]", "${WebsiteChoice(git).remote()} ${rows().map { it.endsWith("greyed") }}")
    }

    fun `test a token on its way when its card goes is still said, taken or refused`() {
        val ends = java.util.concurrent.CopyOnWriteArrayList<String>(); var go = java.util.concurrent.CountDownLatch(1)
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, _, title -> ends += title }, {}, { _, _ -> }, signIn = { null },
            paste = { token, _, _, _ -> go.waited(); if (token == "bad") throw CliException("refused that token") else "asha" }, onFailed = { t, w -> ends += "$t: $w" })
        for (token in listOf("good", "bad")) {
            card.offer("git.acme.test", null, ReviewUnit.MR, runs = ServerRuns("git.acme.test", emptyList(), "GitLab", PastedToken("git.acme.test", "x", "api", "n", "l")))
            com.intellij.util.ui.UIUtil.findComponentOfType(card, javax.swing.JPasswordField::class.java)!!.text = token
            com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JButton::class.java).single { it.text == "Connect" }.doClick()
            card.offer(null, null, ReviewUnit.MR); go.countDown(); assertTrue(waitUntil { ends.size == if (token == "good") 1 else 2 }); go = java.util.concurrent.CountDownLatch(1)
        }
        assertEquals(listOf("Signed in to git.acme.test as asha", "Couldn't connect to git.acme.test: refused that token."), ends)
    }

    fun `test a question on a company's server takes a new account's token too, and Cancel stops one on its way`() {
        val ends = java.util.concurrent.CopyOnWriteArrayList<String>(); val go = java.util.concurrent.CountDownLatch(1); val stops = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, _, title -> ends += title }, {}, { _, _ -> }, signIn = { null },
            paste = { _, _, _, stopped -> if (go.count > 0) { go.waited(); stops += stopped(); null } else "asha" }, onFailed = { t, w -> ends += "$t: $w" })
        fun buttons() = com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JButton::class.java)
        fun click(t: String) = buttons().single { it.text == t }.doClick()
        fun type() { com.intellij.util.ui.UIUtil.findComponentOfType(card, javax.swing.JPasswordField::class.java)!!.text = "t" }
        val q = FirstQuestion("git.acme.test", listOf("ann", "ben").map { HeldAccount(it, listOf("gh")) }, null); val runs = ServerRuns("git.acme.test", emptyList(), "GitLab", PastedToken("git.acme.test", "x", "api", "n", "l"))
        card.ask(q, ReviewUnit.MR, "acme/shop"); assertEquals("none where no token is taken", listOf("Review as ann"), buttons().map { it.text })
        card.ask(null, ReviewUnit.MR, null); card.ask(q, ReviewUnit.MR, "acme/shop", runs)
        click("Connect a new account…"); type(); click("Connect"); click("Cancel"); go.countDown()
        assertTrue(waitUntil { stops.isNotEmpty() }); pump(300)
        assertEquals("back at the question, nothing said", "[true] [] [Review as ann, Connect a new account…]", "$stops $ends ${buttons().map { it.text }}")
        click("Connect a new account…"); type(); card.ask(q.copy(git = GitAs("ben", "SSH key for git.acme.test")), ReviewUnit.MR, "acme/shop", runs)
        assertEquals("the token typed stays when git's account becomes known", "t", com.intellij.util.ui.UIUtil.findComponentOfType(card, javax.swing.JPasswordField::class.java)?.let { String(it.password) })
        click("Connect"); assertTrue(waitUntil { ends.isNotEmpty() })
        assertEquals(listOf("Signed in to git.acme.test as asha"), ends)
    }

    fun `test the client that asks a server signed out has no proxy password to give, or a 401 without a challenge is lost`() {
        java.net.Authenticator.getDefault().let { before ->
            java.net.Authenticator.setDefault(object : java.net.Authenticator() {})
            try { assertEquals(java.util.Optional.empty<java.net.Authenticator>(), io.github.vatsarishabh22.reviewlens.host.http.SignedOutCall.client.authenticator()) } finally { java.net.Authenticator.setDefault(before) }
        }
    }

    /** What a company's server answers, signed out: nothing that tells what it runs. */
    @Volatile private var serverSays: (String) -> ServerAnswer? = { null }
    private val askServer = ReviewHosts.askServer
    private val serverKinds = ReviewHosts.serverKinds

    fun `test a company's server is asked what it runs, then you, and its token is pasted on the page`() {
        loadWorking(); exit(); pump(200); listedAs = "asha"; ghAccounts = emptyList()
        noAccount()
        sh("remote", "set-url", "origin", "https://git.acme.test/acme/shop.git"); sh("update-ref", "refs/remotes/origin/feat/x", "HEAD")
        var token: String? = null; val checks = java.util.concurrent.CopyOnWriteArrayList<String>(); var gate2: java.util.concurrent.CountDownLatch? = null
        val pasted = object : PersonalTokens {
            override fun on(server: String) = PastedToken(server, "glpat-…", "api", "https://$server/new", "https://$server/list")
            override fun loginOf(server: String, token: String): String { checks += "$server $token"; gate2?.waited(); if (token == "glpat-read") throw CliException("That token can't post your review"); return "asha" }
        }
        fun on(called: String, own: String, u: ReviewUnit) = object : HostKind by kind {
            override val unit = u; override val name = called; override val serverName = own; override val tokens = pasted; override val signInApp = null
            override val badge = HostBadge(called.filter { it.isUpperCase() }, 0)
            override val sign = ServerSign("/$called") { it.body == called }
            override fun claims(server: String, on: Machine) = false
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick {
                val site = server
                if (token == null) return Pick(null, signIn = server, account = remembered, remembered = remembered)
                val real = host(0)
                return Pick(object : ReviewHost by real { override val name = called; override val server = site; override fun openPullRequests() = OpenReviews(emptyList(), viewer = "asha") }, account = "asha", remembered = remembered, signIn = server)
            }
        }
        ReviewHosts.kinds = listOf(on("GitLab", "GitLab", ReviewUnit.MR), on("GitHub", "GitHub Enterprise", ReviewUnit.PR))
        val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        val list = field(panel, "list") as io.github.vatsarishabh22.reviewlens.ui.PrListView
        fun shown(c: java.awt.Container): List<java.awt.Component> = c.components.filter { it.isVisible }.flatMap { listOf(it) + if (it is java.awt.Container) shown(it) else emptyList() }
        fun words() = shown(list).mapNotNull { when (it) { is javax.swing.JPasswordField -> "(token ${String(it.password)})"; is javax.swing.text.JTextComponent -> it.text; is javax.swing.JLabel -> it.text; is javax.swing.AbstractButton -> "[${it.text}]" + if (it.isEnabled) "" else " off"; else -> null }?.ifEmpty { null } }
        fun click(text: String) = shown(list).filterIsInstance<javax.swing.AbstractButton>().single { it.text == text }.doClick()
        fun relist() { var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again }); pump(300) }
        fun type(text: String) { shown(list).filterIsInstance<javax.swing.JPasswordField>().single().text = text }
        fun blue() = shown(list).filterIsInstance<javax.swing.JButton>().filter { com.intellij.ide.ui.laf.darcula.ui.DarculaButtonUI.isDefaultButton(it) }.map { it.text }
        val head = listOf("Set up reviews for ${project.name}", "You do this once for this project.", "Where is the code?")
        val branch = listOf("No account?", "[Review a branch instead]")
        val asks = listOf("[GitLab]", "[GitHub Enterprise]", "[Something else]", "Who are you there?", "Start reviewing", "Reviews waiting for you show here.") + branch
        assertEquals("${head + listOf("What does git.acme.test run?", "Review Lens couldn't tell. Your team's review page shows it.") + asks} null", "${words()} ${line(panel)}")
        serverSays = { throw CliException("Can't reach git.acme.test", unsent = true) }; relist()
        assertTrue("${words()}", "Can't reach git.acme.test. Your team's review page shows it." in words())

        // none of them: the branches, and a way back
        click("Something else"); assertTrue(waitUntil { "This website isn't supported yet" in words() }); pump(200)
        assertTrue("${words()}", words().containsAll(listOf("Review Lens works with GitLab and GitHub today. Requests help decide what comes next. Your branches are below.", "feat/x", "[Request your website]", "[Back]")) && "Where is the code?" !in words())
        assertEquals("Repository: acme/shop on git.acme.test", line(panel))
        click("Back"); assertEquals("asked again, the branches away", "${head + listOf("What does git.acme.test run?", "Your team's review page shows it.") + asks} null", "${words()} ${line(panel)}")
        relist(); assertEquals("a list read again leaves the question, no line above it", "true null", "${"What does git.acme.test run?" in words()} ${line(panel)}")
        click("GitHub Enterprise"); assertTrue(waitUntil { "Connect to git.acme.test to see pull requests" in words() }); pump(200)
        click("Not GitHub?"); relist(); click("GitLab"); assertTrue(waitUntil { "Connect to git.acme.test to see merge requests" in words() }); pump(200)
        fun form(typed: String) = listOf("First, create a token there. The page opens with the right settings filled in: the api scope.", "[Open git.acme.test]", "Then paste it here", "(token $typed)", "[Connect]")
        assertEquals(head + listOf("acme/shop", "on git.acme.test (GitLab)", "[Not GitLab?]", "Who are you on git.acme.test?", "Connect to git.acme.test to see merge requests") + form("") +
            listOf("Kept in your IDE's password store, never in the project.", "Start reviewing", "Merge requests waiting for you show here.") + branch, words())
        assertEquals(listOf("Open git.acme.test"), blue())

        click("Connect"); assertTrue("Paste a token first." in words()); assertEquals("nothing asked", emptyList<String>(), checks)
        type("glpat-read"); assertEquals("the button to press next", listOf("Connect"), blue()); click("Connect")
        assertTrue("${words()}", waitUntil { "That token can't post your review." in words() }); assertTrue("the token stays to be seen to", "(token glpat-read)" in words())
        relist(); assertTrue("a list read again leaves the token", "(token glpat-read)" in words())
        // the server is asked once however often it is clicked
        checks.clear(); gate2 = java.util.concurrent.CountDownLatch(1); type("glpat-good"); assertTrue("what was said of the last one is gone", words().none { "can't post" in it })
        val store = ideRows.read(); click("Connect"); assertTrue("${words()}", "[Connect] off" in words() && "Asking git.acme.test…" in words())
        shown(list).filterIsInstance<javax.swing.JPasswordField>().single().postActionEvent(); token = "in"; gate2!!.countDown()
        try {
            assertTrue("${words()}", waitUntil { line(panel) == "Repository: acme/shop on git.acme.test (GitLab)" }); pump(300)
            assertEquals("[git.acme.test glpat-good] Signed in to git.acme.test as asha", "$checks ${notes.last { "Signed in" in it.title }.title}")
            assertEquals("asha", AccountFile(git).login("git.acme.test")); assertFalse("the page is behind you", "Where is the code?" in words())
            assertEquals("held by Review Lens", listOf("asha" to listOf("Review Lens")), (field(panel, "listing") as io.github.vatsarishabh22.reviewlens.services.Listing).held.map { it.login to it.from })
            assertEquals("no token in the project or the list of accounts", listOf(false, false), listOf(git.gitDir.resolve("review-lens/account.json"), com.intellij.openapi.application.PathManager.getConfigDir().resolve("review-lens/accounts.json")).map { "glpat" in Files.readString(it) })
            // the token ran out: its account is asked for by name, with a new one
            token = null; relist(); assertTrue("${words()}", "asha is signed out" in words()); click("Sign in again as asha")
            assertTrue("${words()}", words().containsAll(listOf("Connect to git.acme.test as asha", "[Cancel]"))); click("Cancel"); assertTrue("asha is signed out" in words())
        } finally { io.github.vatsarishabh22.reviewlens.host.signin.Accounts.ide.signOut("git.acme.test", "asha"); assertEquals(store, ideRows.read()) }
    }

    fun `test a website known not to be supported is said at once over its branches, and asked for from the browser`() {
        loadWorking(); exit(); pump(200)
        sh("remote", "set-url", "origin", "https://bitbucket.org/acme/shop.git"); sh("update-ref", "refs/remotes/origin/feat/x", "HEAD")
        serverSays = { fail("bitbucket.org was asked what it runs"); null }
        val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        fun shown(c: java.awt.Container): List<java.awt.Component> = c.components.filter { it.isVisible }.flatMap { listOf(it) + if (it is java.awt.Container) shown(it) else emptyList() }
        fun words(c: java.awt.Container) = shown(c).mapNotNull { when (it) { is javax.swing.text.JTextComponent -> it.text; is javax.swing.JLabel -> it.text; is javax.swing.AbstractButton -> "[${it.text}]"; else -> null }?.ifEmpty { null } }
        val list = field(panel, "list") as io.github.vatsarishabh22.reviewlens.ui.PrListView
        assertTrue("${words(list)}", waitUntil { "Bitbucket isn't supported yet" in words(list) && "feat/x" in words(list) })
        assertEquals("nothing to go back to, no other question", listOf(true, false, false), listOf("[Request Bitbucket]", "[Back]", "Where is the code?").map { it in words(list) })
        assertEquals("Repository: acme/shop on bitbucket.org", line(panel))

        val sent = "Your browser opened the request. Nothing is sent until you submit it there."; val pages = mutableListOf<String>(); var back = 0
        for ((runs, button) in listOf(ServerRuns("bitbucket.org", emptyList(), other = true, website = "Bitbucket") to "Request Bitbucket", ServerRuns("git.acme.test", emptyList(), other = true) to "Request your website")) {
            val card = io.github.vatsarishabh22.reviewlens.ui.UnsupportedCard(runs, { pages += it }) { back++ }
            assertFalse(sent in words(card)); shown(card).filterIsInstance<javax.swing.JButton>().single { it.text == button }.doClick(); assertTrue(sent in words(card))
            shown(card).filterIsInstance<javax.swing.JButton>().filter { it.text == "Back" }.forEach { it.doClick() }
        }
        assertEquals("a company server's name is in no request", listOf("Bitbucket", null).map(io.github.vatsarishabh22.reviewlens.host.UnsupportedWebsites::requestPage) to 1, pages to back)
    }

    fun `test a project with no remote is connected on the page, its website, account and repository one after the other`() {
        loadWorking(); exit(); pump(200); listedAs = "tom-b"; ghAccounts = emptyList(); noAccount()
        sh("remote", "remove", "origin")
        val folder = repo.fileName.toString()
        var signedIn = false; var broken: CliException? = null; val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        var meanwhile: () -> Unit = {}; var viewer = "tom-b"; var stuck = false; var unlisted: String? = null
        fun repository(path: String) = RemoteRepository(path, null)
        var mine = listOf("tom-b/recipes", "acme/$folder", "tom-b/notes")
        val finder = object : RepositoryFinder {
            override fun recent(): Repositories { asked += "recent"; broken?.let { throw it }; return Repositories(viewer, mine.map(::repository)) }
            override fun at(path: String): Repositories { asked += "at $path"; if (path != "team/app" && path != unlisted) throw CliException("Your account can't see $path", status = 404); return Repositories("tom-b", listOf(repository(path))) }
            override fun takes(repository: RemoteRepository, commits: List<String>): Boolean { asked += "takes ${repository.path} ${commits.size}"; meanwhile.also { meanwhile = {} }(); return repository.path != "tom-b/notes" }
            override fun isEmpty(repository: RemoteRepository): Boolean { asked += "empty ${repository.path}"; return repository.path != "tom-b/full" }
        }
        fun on(site: String, called: String, u: ReviewUnit) = object : HostKind by kind {
            override val unit = u; override val name = called; override val badge = HostBadge(called.filter { it.isUpperCase() }, 0)
            override val signInApp = if (site == "gitlab.com") GitLabKind.signInApp else kind.signInApp
            override fun newRepository(server: String, name: String) = if (site == "gitlab.com") GitLabKind.newRepository(server, name).copy(name = name.takeIf { unlisted != null }) else kind.newRepository(server, name)
            override fun claims(server: String, on: Machine) = server == site
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick {
                if (!signedIn) return Pick(null, signIn = server)
                if (stuck) return Pick(null, "gh didn't answer in 10 s", remembered = remembered, unanswered = true)
                if (remotes.isEmpty()) return Pick(null, finder = object : RepositoryFinder by finder {}, signIn = server, remembered = remembered)
                val real = host(0)
                return Pick(object : ReviewHost by real { override val name = called; override val server = site; override val repository = "acme/$folder"; override fun openPullRequests() = OpenReviews(emptyList(), viewer = "tom-b") }, cli = "tool", remembered = remembered)
            }
        }
        ReviewHosts.kinds = listOf(on("gitlab.com", "GitLab", ReviewUnit.MR), on("github.com", "GitHub", ReviewUnit.PR))
        val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        val list = field(panel, "list") as io.github.vatsarishabh22.reviewlens.ui.PrListView
        fun shown(c: java.awt.Container): List<java.awt.Component> = c.components.filter { it.isVisible }.flatMap { listOf(it) + if (it is java.awt.Container) shown(it) else emptyList() }
        fun words() = shown(list).mapNotNull { when (it) { is com.intellij.ui.components.JBTextField -> "(${it.text})"; is javax.swing.text.JTextComponent -> it.text; is javax.swing.JLabel -> it.text; is javax.swing.JRadioButton -> if (it.isSelected) "(x)" else "( )"; is javax.swing.AbstractButton -> "[${it.text}]" + if (it.isEnabled) "" else " off"; else -> null }?.ifEmpty { null } }
        fun click(text: String) = shown(list).filterIsInstance<javax.swing.AbstractButton>().single { it.text == text }.doClick()
        fun radio(n: Int) = shown(list).filterIsInstance<javax.swing.JRadioButton>()[n].doClick()
        fun shows(text: String) { assertTrue("$text: ${words()}", waitUntil { text in words() }); pump(200) }
        fun relist() { var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again }); pump(300) }
        val head = listOf("Set up reviews for ${project.name}", "You do this once for this project.", "Where is the code?")
        val later = listOf("Who are you there?", "Which repository is it?", "Start reviewing", "Reviews waiting for you show here.")
        shows("This project isn't connected to a website yet")
        assertEquals("${head + listOf("This project isn't connected to a website yet", "Where do you keep it, or where do you want to?", "[GitHub]", "[GitLab]", "[My company's own server]", "[Another website]") + later} null", "${words()} ${line(panel)}")

        // a website no kind here is: said, with the way back, and nothing kept
        click("Another website"); click("Bitbucket")
        assertTrue("${words()}", words().containsAll(listOf("Bitbucket isn't supported yet", "Review Lens works with GitHub and GitLab today. Requests help decide what comes next.", "[Request Bitbucket]")))
        click("Back"); assertTrue("Which website?" in words()); click("Back")

        // the website, then the account there
        click("GitLab"); shows("Who are you on GitLab?")
        assertTrue("${words()}", words().containsAll(listOf("On GitLab", "[Change]", "Sign in to GitLab to see merge requests")) && "No account?" !in words())
        click("Change"); shows("This project isn't connected to a website yet"); click("GitLab"); shows("Who are you on GitLab?")
        signedIn = true; relist(); shows("Your repositories on GitLab")
        val yours = listOf("Your repositories on GitLab", "(x)", "acme/$folder", "Same name as this project", "( )", "tom-b/recipes", "( )", "tom-b/notes", "[Connect]", "This only connects the project. Nothing is uploaded.", "[Create a new one]", "[Paste an address]")
        val end = listOf("Start reviewing", "Merge requests waiting for you show here.")
        assertEquals("${head + listOf("On GitLab", "[Change]", "Who are you there?", "tom-b", "[Use another account]", "Which repository is it?") + yours + end} null", "${words()} ${line(panel)}")

        // other code: nothing is changed
        radio(2); click("Connect")
        shows("tom-b/notes holds other code")
        assertTrue("${words()}", "It shares no history with this project, so its merge requests don't belong here. Nothing was changed." in words()); assertEquals("", git.remoteUrls())
        click("Choose another"); assertTrue("Your repositories on GitLab" in words())

        // an address: one the account can't see says so beside it, one that is none too, and the right one is asked about
        fun paste(text: String) { shown(list).filterIsInstance<com.intellij.ui.components.JBTextField>().single().text = text; click("Continue") }
        click("Paste an address"); paste(""); assertTrue("Paste an address first." in words())
        paste("nothing"); shows("That isn't a repository's address: copy it from your browser.")
        paste("https://gitlab.com/acme/hidden"); shows("Your account can't see acme/hidden.")
        assertEquals("said once, the address still there", "1 true", "${words().count { it.startsWith("Your account can't see") }} ${"(https://gitlab.com/acme/hidden)" in words()}")
        paste("https://gitlab.com/team/app"); shows("Is this the one?"); assertTrue("${words()}", words().containsAll(listOf("(x)", "team/app", "[Connect]")))
        click("Choose one of my repositories"); shows("Your repositories on GitLab")

        // another list since, as when the website is changed while it connects: nothing is written after all
        meanwhile = { panel.javaClass.getDeclaredField("listing").apply { isAccessible = true }.set(panel, null) }
        click("Connect"); pump(300); assertEquals("", git.remoteUrls()); relist(); shows("Your repositories on GitLab")

        // an account held there too is a click away, and its list says whose it is
        ghAccounts = listOf("tom-a", "tom-b"); relist(); assertEquals("the one the page named goes on", "tom-b", AccountFile(git).login("gitlab.com")); assertTrue("${words()}", "[Use tom-a]" in words() && "[Use tom-b]" !in words())
        viewer = "tom-a"; click("Use tom-a"); shows("tom-a"); assertEquals("tom-a true false", "${AccountFile(git).login("gitlab.com")} ${"[Use tom-b]" in words()} ${notes.any { "null" in it.title }}")
        viewer = "tom-b"; click("Use tom-b"); shows("tom-b"); ghAccounts = emptyList(); relist()

        // two accounts and none settled: asked above, the page still there to go to another website
        git.gitDir.resolve("review-lens/account.json").toFile().delete(); ghAccounts = listOf("tom-a", "tom-b"); relist(); shows("Choose your account above.")
        fun button(text: String) = shown(panel).filterIsInstance<javax.swing.AbstractButton>().singleOrNull { it.text == text } // from the panel down: nothing above it hidden
        assertEquals("true true", "${shown(panel).any { it is javax.swing.text.JTextComponent && it.text == "Which account reviews this repository?" }} ${button("Change") != null}")
        viewer = "tom-a"; button("Review as tom-a")!!.doClick(); shows("Your repositories on GitLab")
        assertEquals("the page names the account, no message a repository there isn't", "tom-a []", "${AccountFile(git).login("gitlab.com")} ${notes.map { it.title }.filter { "null" in it }}")
        viewer = "tom-b"; AccountFile(git).remember("gitlab.com", "tom-b", "gh"); ghAccounts = emptyList(); relist(); shows("Your repositories on GitLab")

        // the sign-in couldn't be asked: why, on the account's step, never a repository to pick
        stuck = true; relist(); shows("gh didn't answer in 10 s.")
        assertEquals("true false", "${"No account could be read there. Refresh to ask again." in words()} ${"Paste the repository's address" in words()}"); stuck = false; relist(); shows("Your repositories on GitLab")

        // no answer: why, and a way on
        broken = CliException("Can't reach gitlab.com", unsent = true); relist(); shows("Can't reach gitlab.com."); broken = null; relist(); shows("Your repositories on GitLab")
        mine = (1..9).map { "tom-b/r$it" }; relist(); shows("None of your repositories on GitLab is called $folder"); click("Choose one of my repositories"); shows("tom-b/r9")
        assertTrue("none is its namesake: nothing to connect yet", "[Connect] off" in words())
        val search = com.intellij.util.ui.UIUtil.findComponentsOfType(list, com.intellij.ui.SearchTextField::class.java).single { it.textEditor.emptyText.text == "Search 9 repositories" }
        radio(0); assertTrue("[Connect]" in words()); search.text = "R7"
        assertEquals("never the one the search hides", "[tom-b/r7] true", "${words().filter { it.startsWith("tom-b/r") }} ${"[Connect] off" in words()}")
        radio(0); assertTrue("[Connect]" in words()); search.text = ""; assertEquals(9 to true, words().count { it.startsWith("tom-b/r") } to ("[Connect]" in words()))
        mine = emptyList(); relist(); shows("None of your repositories on GitLab is called $folder"); click("Choose one of my repositories"); assertTrue("There are none yet." in words())

        // made on GitLab's own page meanwhile: none yet, one with a README, then the empty one
        val pages = mutableListOf<String>()
        com.intellij.openapi.application.ApplicationManager.getApplication().replaceService(com.intellij.ide.browsers.BrowserLauncher::class.java, object : com.intellij.ide.browsers.BrowserLauncher() {
            override fun open(url: String) { pages += url }
            override fun browse(file: java.io.File) = Unit
            override fun browse(file: java.nio.file.Path) = Unit
            override fun browse(url: String, browser: com.intellij.ide.browsers.WebBrowser?, project: com.intellij.openapi.project.Project?) { pages += url }
        }, testRootDisposable)
        click("Create a new one"); click("Create on GitLab"); assertEquals("[https://gitlab.com/projects/new#blank_project]", "$pages")
        click("I created it"); shows("No new repository found"); assertTrue("${words()}", "A new repository can take a minute to show here: look again, or paste its address. You are signed in here as tom-b. Check that your browser uses the same account on GitLab." in words())
        assertFalse("no name filled in, none asked for: $asked", "at tom-b/$folder" in asked)
        broken = CliException("Can't reach gitlab.com"); click("Look again"); assertTrue(waitUntil { notes.any { it.title == "Looking for your new repository failed" } }); pump(200); broken = null
        mine = listOf("tom-b/full"); click("Look again"); shows("tom-b/full already has files in it")
        click("Create another one"); assertEquals(2, pages.size); mine = listOf("tom-b/full", "tom-b/billing"); relist(); shows("Create the repository in your browser"); click("I created it"); shows("Is this the one you created?")
        assertTrue("${words()}", words().containsAll(listOf("(x)", "tom-b/billing", "New and empty", "[Connect]")) && "tom-b/full" !in words())
        // where the page fills the name in, one the list hasn't yet is found by it, on the way back and in the list
        unlisted = "none"; mine = listOf("tom-b/full"); relist(); click("I created it"); shows("No new repository found") // the one refused above isn't the new one, after a Refresh too
        unlisted = "tom-b/$folder"; click("Look again"); shows("Is this the one you created?"); assertTrue("${words()}", "tom-b/$folder" in words())
        click("Choose one of my repositories"); relist(); shows("Your repositories on GitLab"); assertTrue("${words()}", words().containsAll(listOf("(x)", "tom-b/$folder", "Same name as this project"))); unlisted = null
        mine = listOf("acme/$folder"); relist(); shows("acme/$folder")

        asked.clear(); click("Connect"); assertTrue("${line(panel)} ${words()}", waitUntil { line(panel) == "Repository: acme/$folder on GitLab" }); pump(300)
        assertEquals("[takes acme/$folder 1] origin\thttps://gitlab.com/acme/$folder.git (fetch)", "$asked ${git.remoteUrls().lines().first()}")
        assertTrue("${notes.map { it.title }}", waitUntil { notes.any { it.title == "This project is connected to acme/$folder" } })
        assertEquals("the page is behind you", listOf(false, true), listOf("Where is the code?" in words(), "No open merge requests" in words()))

        // while it connects no second click starts it again, and one that failed can be tried again
        val calls = mutableListOf<String>()
        val card = io.github.vatsarishabh22.reviewlens.ui.RepositoryCard(Unlinked("app", emptyList(), Destination("gitlab.com"), "GitLab", null, Repositories("tom-b", listOf(repository("team/app")))), null, ReviewUnit.MR, object : io.github.vatsarishabh22.reviewlens.ui.Connects {
            override fun to(server: String?) { calls += "to $server" }
            override fun paste(address: String, refused: (String) -> Unit) { calls += "paste $address" }
            override fun connect(repository: RemoteRepository, ended: (Boolean) -> Unit) { calls += repository.path; endedNow = ended }
            override fun another(server: String) = null
            override fun use(login: String) = Unit
            override fun lookFor(making: Making, failed: () -> Unit, ended: (Created?) -> Unit) { calls += "look ${making.known.sorted()}"; notLooked = failed; lookedFor = ended }
        })
        fun go() = shown(card).filterIsInstance<javax.swing.JButton>().single { it.text == "Connect" }
        fun waits() = shown(card).any { it is javax.swing.JLabel && it.text == "Connecting…" }
        fun link() = shown(card).any { it is javax.swing.AbstractButton && it.text == "Paste an address" } // the platform hides a link that is off
        assertTrue(link()); go().doClick(); go().doClick(); assertEquals("[team/app] true false false", "$calls ${waits()} ${go().isEnabled} ${link()}")
        endedNow(false); assertEquals("false true true", "${waits()} ${go().isEnabled} ${link()}")
        val many = io.github.vatsarishabh22.reviewlens.ui.RepositoryCard(Unlinked("app", emptyList(), Destination("gitlab.com"), "GitLab", null, Repositories("tom-b", (1..100).map { repository("team/r$it") }), NewPage("", null)), null, ReviewUnit.MR, noConnects())
        assertTrue("only the last ones are known", shown(many).any { it is javax.swing.text.JTextComponent && it.text == "None of your last 100 repositories on GitLab is called app" })
    }

    fun `test an empty repository names the one step before the first upload, and follows what you do in the IDE`() {
        loadWorking(); exit(); pump(200); listedAs = "me"; val at = GitClient(repo); var empty: Boolean? = true; var open = emptyList<PullRequest>()
        at.remoteBranches().forEach { sh("update-ref", "-d", "refs/remotes/$it") }
        val main = at.currentRef(); sh("checkout", "-q", "-b", "work")
        ReviewHosts.kinds = listOf(object : HostKind by kind {
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) =
                kind.connect(git, server, remotes, list, remembered, via).let { p -> p.copy(host = object : ReviewHost by p.host!! { override fun openPullRequests() = OpenReviews(open, viewer = "me"); override fun isEmpty() = empty ?: throw CliException("offline") }) }
        })
        val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        val list = field(panel, "list") as io.github.vatsarishabh22.reviewlens.ui.PrListView
        fun shown(c: java.awt.Container): List<java.awt.Component> = c.components.filter { it.isVisible }.flatMap { listOf(it) + if (it is java.awt.Container) shown(it) else emptyList() }
        fun words() = shown(list).mapNotNull { when (it) { is javax.swing.text.JTextComponent -> it.text; is javax.swing.JLabel -> it.text; is javax.swing.AbstractButton -> "[${it.text}]"; else -> null }?.ifEmpty { null } }
        fun click(text: String) = shown(list).filterIsInstance<javax.swing.AbstractButton>().single { it.text == text }.doClick()
        fun shows(text: String) { assertTrue("$text: ${words()}", waitUntil { text in words() }); pump(100) }
        // open in another worktree git lets nobody switch to it here: that folder is named, with nothing to click
        val other = repo.resolveSibling("${repo.fileName}-main"); sh("worktree", "add", "-q", "$other", main)
        fun relist() { var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again }); pump(200) }
        relist(); shows("Upload $main first"); assertTrue("${words()}", words().any { "$other" in it || "${other.toRealPath()}" in it } && words().none { it.startsWith("[") }); sh("worktree", "remove", "$other"); relist()
        shows("Switch to $main first"); assertTrue("${words()}", "You are on work. The first branch you upload becomes the main one on GitHub." in words())
        // no window is on screen in a test, so the IDE opens none: said, never a click without a word
        click("Switch branch"); assertTrue("${notes.map { it.title }}", waitUntil { notes.any { "didn't open its Branches window" in it.title } })
        sh("checkout", "-q", main); shows("${project.name} is connected"); assertTrue("[Upload your code]" in words())
        // another branch since the card was drawn: the step is named again, nothing is uploaded from the wrong one
        sh("checkout", "-q", "work"); notes.clear(); click("Upload your code"); shows("Switch to $main first"); assertEquals("[]", "${notes.map { it.title }}")
        sh("checkout", "-q", main); relist(); shows("[Upload your code]")
        empty = null; relist(); assertEquals("no answer is never a done upload", listOf(true, false), listOf("No open pull requests" in words(), "Your code is on GitHub" in words())); empty = true; relist(); shows("[Upload your code]")
        click("Upload your code"); assertTrue(waitUntil { notes.any { "didn't open its Push window" in it.title } })
        sh("checkout", "-q", "work"); shows("Switch to $main first"); sh("checkout", "-q", main); shows("[Upload your code]") // one click, and the card follows to the end
        sh("update-ref", "refs/remotes/origin/$main", "HEAD"); shows("Your code is on GitHub"); assertTrue("There are no pull requests yet. When someone opens one, it shows here." in words())
        open = listOf(PullRequest(5, "First", "o", "h", "main", Person("tom", "Tom"))); relist(); open = emptyList(); relist()
        assertEquals("once one was open, there were some", listOf(true, false), listOf("No open pull requests" in words(), "Your code is on GitHub" in words()))
    }

    fun `test a project in no git repository says how to start, then goes on by itself`() {
        loadWorking(); exit(); pump(200); notes.clear()
        val base = java.nio.file.Path.of(project.basePath!!); val made = generateSequence(base) { it.parent }.takeWhile { !java.nio.file.Files.exists(it) }.lastOrNull()
        java.nio.file.Files.createDirectories(base); assertFalse("the test's own project folder", GitClient.isNear("$base"))
        val panel = io.github.vatsarishabh22.reviewlens.ui.ReviewPanel(project, com.intellij.toolWindow.ToolWindowHeadlessManagerImpl.MockToolWindow(project)); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        val list = field(panel, "list") as io.github.vatsarishabh22.reviewlens.ui.PrListView
        fun words() = com.intellij.util.ui.UIUtil.findComponentsOfType(list, javax.swing.text.JTextComponent::class.java).map { it.text }
        try {
            assertTrue("${words()}", "This project has no git yet" in words()); assertEquals("no error beside it", "[]", "${notes.map { it.title }}")
            var heard: Boolean? = null; panel.whenListed { heard = it }; assertEquals("nobody waits for a list there is none of", false, heard)
            com.intellij.util.ui.UIUtil.findComponentsOfType(list, javax.swing.JButton::class.java).single { it.text == "Start git here" }.doClick()
            assertTrue("${notes.map { it.title }}", waitUntil { notes.any { "didn't open its Create Git Repository window" in it.title } })
            ProcessBuilder("git", "init", "-q").directory(base.toFile()).start().waitFor()
            assertTrue("${words()}", waitUntil { "This project isn't connected to a website yet" in words() })
        } finally { base.resolve(".git").toFile().deleteRecursively(); made?.toFile()?.deleteRecursively(); ReviewHosts.picked.remove(base) }
    }

    private var endedNow: (Boolean) -> Unit = {}
    private var notLooked: () -> Unit = {}
    private var lookedFor: (Created?) -> Unit = {}

    /** Lets what a click just started reach its end, from a thread that isn't the EDT. */
    private fun pumpOff() = Thread.sleep(400)

    fun `test a first sign-in is a page of steps, the branches a click away, that goes with the approval, then the list`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        var signedIn = false; val answer = java.util.concurrent.CountDownLatch(1); val after = java.util.concurrent.CopyOnWriteArrayList<List<String>>(); var words = { emptyList<String>() }
        ReviewHosts.kinds = listOf(object : HostKind by kind {
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) =
                if (signedIn) { javax.swing.SwingUtilities.invokeAndWait { after += words() }; kind.connect(git, server, remotes, list, remembered, via) } else Pick(null, why = "Update gh", signIn = server)
        })
        val fake = object : SignIn {
            override val hostName = "GitHub"; override val scope = "repo read:org"; override val picksAccount = true
            override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd { answer.await(); return SignInEnd.Stopped }
        }
        sh("update-ref", "refs/remotes/origin/feat/x", "HEAD")
        val panel = panel { fake }; com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        val list = field(panel, "list") as io.github.vatsarishabh22.reviewlens.ui.PrListView
        fun shown(c: java.awt.Container): List<java.awt.Component> = c.components.filter { it.isVisible }.flatMap { listOf(it) + if (it is java.awt.Container) shown(it) else emptyList() }
        words = { shown(list).mapNotNull { when (it) { is com.intellij.ui.SearchTextField -> "(search)"; is com.intellij.openapi.actionSystem.impl.ActionButton -> "(refresh)"; is javax.swing.text.JTextComponent -> it.text; is javax.swing.JLabel -> it.text; is javax.swing.AbstractButton -> "[${it.text}]"; else -> null }?.ifEmpty { null } } }
        fun click(text: String) = shown(list).filterIsInstance<javax.swing.AbstractButton>().single { it.text == text }.doClick()
        fun relist() { var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again }); pump(300) }
        val top = listOf("Set up reviews for ${project.name}", "(refresh)", "You do this once for this project.", "Update gh.", "Where is the code?", "acme/shop", "on GitHub", "Who are you on GitHub?")
        val end = listOf("Start reviewing", "Pull requests waiting for you show here.", "No account?", "[Review a branch instead]")
        val offer = listOf("Sign in to GitHub to see pull requests", "Review Lens lists the PRs waiting on you and posts your review as you, and syncs Viewed.", "[Sign in with GitHub]")
        try {
            assertEquals("the page alone, no line above it", "${top + offer + end} null", "${words()} ${line(panel)}")
            click("Review a branch instead"); val open = words(); relist(); val still = words(); click("Review a branch instead")
            assertEquals("the branches under it, a list read again changing nothing", "[(search), BRANCHES, feat/x] true", "${open.drop(15)} ${open.take(15) == top + offer + end && open == still}")
            assertEquals("closed again", top + offer + end, words())
            click("Sign in with GitHub"); pump(500); relist(); val code = words()
            assertEquals("the code is the same step, a list read meanwhile leaving it", listOf(true, true, true), listOf(code.take(8) == top, "AB12-CD34" in code, code.takeLast(4) == end))
            fun lay(c: java.awt.Container) { c.doLayout(); c.components.filterIsInstance<java.awt.Container>().forEach(::lay) }
            val card = field(list, "signInCard") as io.github.vatsarishabh22.reviewlens.ui.SignInCard
            repeat(2) { card.setSize(280, 400); com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JComponent::class.java).forEach { it.invalidate() }; lay(card) }
            val cut = shown(card).filterIsInstance<javax.swing.JButton>().map { b -> "${b.text} ${javax.swing.SwingUtilities.convertRectangle(b.parent, b.bounds, card).let { it.x + minOf(b.width, b.preferredSize.width) <= 280 - 12 && b.width >= b.preferredSize.width }}" }
            assertEquals("no button is cut in a narrow page", listOf("Copy true", "Open example.test/device true", "Cancel true"), cut)
            // a load that failed says nothing of the next one
            val kinds = ReviewHosts.kinds; panel.javaClass.getDeclaredField("readBefore").apply { isAccessible = true }.set(panel, true)
            ReviewHosts.kinds = listOf(object : HostKind by kind { override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?): Pick = throw IllegalStateException("git broke") })
            var failed = false; panel.whenListed { failed = !it }; assertTrue(waitUntil { failed }); val broke = words(); ReviewHosts.kinds = kinds; relist()
            assertEquals("[Couldn't list pull requests] true", "${broke.filter { "list" in it }} ${words().containsAll(top)}")
            // approved while a list read signed out is on its way: what the card's own end does, looked at before anything is stored or read
            val loads = field(panel, "waiting") as io.github.vatsarishabh22.reviewlens.ui.Waiters; val old = field(panel, "listing") as io.github.vatsarishabh22.reviewlens.services.Listing; loads.add {}
            signedIn = true; card.offer(null, null, ReviewUnit.PR)
            @Suppress("UNCHECKED_CAST") (field(card, "onSignedIn") as (String, String, String) -> Unit)("github.com", "me", "Signed in to GitHub as me"); after += words()
            // it lands, those waiting for it (the list after the sign-in, if stored by now) hearing after
            @Suppress("UNCHECKED_CAST") val queue = field(loads, "waiting") as MutableList<(Boolean) -> Unit>; val queued = queue.toList(); queue.clear()
            panel.whenListed(old) { after += words(); queued.forEach { it(true) } }
            assertTrue(waitUntil { line(panel) != null }); pump(300)
            assertEquals("no step is left empty while the list is read, nor a sign-in offered again", List(3) { setOf("(search)", "(refresh)", "Loading pull requests…") }, after.take(3).map { it.toSet() })
            assertEquals("Repository: acme/shop on GitHub", line(panel)); assertEquals(setOf("(search)", "(refresh)", "No open pull requests"), words().toSet())
        } finally { answer.countDown() }
    }

    fun `test a sign-in approved after its window closed brings its signed-out repository back too`() {
        ReviewHosts.signOutHere(git, "github.com", "me")
        val left = io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.signInChanged("github.com", "me", git).second
        assertEquals("null me via Review Lens", "$left ${AccountFile(git).login("github.com")} via ${AccountFile(git).via("github.com")}")
    }

    fun `test a Sign out whose account can't leave the IDE's list is done for the repository, says so, and shows the list`() {
        loadWorking(); exit(); pump(200)
        val dir = com.intellij.openapi.application.PathManager.getConfigDir().resolve("review-lens")
        val rows = io.github.vatsarishabh22.reviewlens.host.signin.AccountRowsFile { dir.resolve("accounts.json") }
        val panel = panel()
        rows.write(listOf(io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("t", "github.com", "me", folders = setOf(git.root.toString()))))
        fun call(name: String, vararg args: String) = panel.javaClass.getDeclaredMethod(name, *args.map { String::class.java }.toTypedArray()).apply { isAccessible = true }.invoke(panel, *args)
        try {
            call("show", "detail"); notes.clear(); dir.toFile().takesWrites(false)
            call("signOut", "github.com", "me"); assertTrue(waitUntil { notes.isNotEmpty() }); pump(300)
            assertEquals("list out=me [Signed out of this repository | Review Lens no longer uses me in acme/shop, but its sign-in is still in this IDE: Review Lens couldn't save its list of accounts.]",
                "${panel.javaClass.getDeclaredField("card").apply { isAccessible = true }.get(panel)} out=${AccountFile(git).signedOut("github.com")} ${notes.map { "${it.title} | ${it.content}" }}")
        } finally { dir.toFile().takesWrites(true); rows.write(emptyList()); com.intellij.openapi.util.Disposer.dispose(panel) }
    }

    fun `test a repository's account that can't be saved says so, at the sign-in that is kept all the same and at the next click`() {
        loadWorking(); ReviewLifecycle(git).exit(); load(); ReviewHosts.signOutHere(git, "github.com", "me"); notes.clear(); listedAs = "me"
        val dir = git.root.resolve(".git/review-lens").toFile(); dir.takesWrites(false)
        val why = "Couldn't save this repository's account (.git/review-lens/account.json)"
        try {
            assertEquals("Kept in your IDE's password store. $why.", io.github.vatsarishabh22.reviewlens.ui.ReviewPanel.signedInLine(false, false, 0, ReviewHosts.signedInHere(git, "github.com", "me")))
            var done = false
            assertTrue(io.github.vatsarishabh22.reviewlens.ui.switchAccount(project, git, "me", null, null, {}) { done = true }); assertTrue(waitUntil { done && service.busy.ending == null }); pump(100)
            assertEquals(listOf("Switching to me failed | $why"), notes.map { "${it.title} | ${it.content}" })
        } finally { dir.takesWrites(true) }
        assertEquals("back once it can be", "null me", "${ReviewHosts.signedInHere(git, "github.com", "me")} ${AccountFile(git).login("github.com")}")
    }

    fun `test a review in a repository signed out, before it opened or by another IDE meanwhile, says so and sends nothing`() {
        working = true; ReviewHosts.signOutHere(git, "github.com", "me"); load(); pump(200); tick(); pump(200)
        fun state() = "${service.lost?.login} ${notes.map { it.title }.filter { "signed out" in it }} $sent".also { notes.clear() }
        val opened = state()
        AccountFile(git).remember("github.com", "me", null); service.switched(); loadWorking()
        assertTrue("the tick that waited went", waitUntil { sent.isNotEmpty() }); pump(200); sent.clear(); notes.clear()
        AccountFile(git).signOut("github.com", "me"); tick(); assertTrue(waitUntil { service.lost != null }); pump(200)
        assertEquals(listOf("me [me is signed out] []", "me [me is signed out] []"), listOf(opened, state()))
    }

    fun `test going back takes the sign-in the repository had when you signed out, a menu pick the one it names`() {
        loadWorking(); ReviewLifecycle(git).exit(); load()
        val real = ReviewHosts.kinds; val vias = mutableListOf<String?>()
        ReviewHosts.kinds = listOf(object : HostKind by kind { override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) = kind.connect(git, server, remotes, list, remembered, via).also { vias += via } })
        try {
            AccountFile(git).remember("github.com", "me", "gh"); ReviewHosts.signOutHere(git, "github.com", "me")
            ReviewHosts.pickAs(git, "me"); ReviewHosts.pickAs(git, "other"); ReviewHosts.pickAs(git, "me", "Review Lens")
        } finally { ReviewHosts.kinds = real }
        assertEquals(listOf("gh", null, "Review Lens"), vias)
    }

    fun `test a menu pick whose sign-in doesn't work is refused, though the account's other one lists, nothing written`() {
        loadWorking(); ReviewLifecycle(git).exit(); load(); notes.clear(); listedAs = "me"; ownHolds = true
        AccountFile(git).remember("github.com", "me", "Review Lens")
        var done = false; assertTrue(io.github.vatsarishabh22.reviewlens.ui.switchAccount(project, git, "me", "gh", "me") { done = true }); assertTrue(waitUntil { done && service.busy.ending == null }); pump(100)
        assertEquals("[gh has no working sign-in for me. Still reviewing as me.] Review Lens", "${notes.map { it.content }} ${AccountFile(git).via("github.com")}")
    }

    fun `test going back as an account no sign-in works for asks for a code instead of a refusal, any other failure is said`() {
        loadWorking(); ReviewLifecycle(git).exit(); load(); notes.clear()
        fun back(): String { var code = 0; var done = false
            assertTrue(io.github.vatsarishabh22.reviewlens.ui.switchAccount(project, git, "me", null, null, { code++ }) { done = true }); assertTrue(waitUntil { done && service.busy.ending == null }); pump(100)
            return "code=$code ${notes.map { it.title }}".also { notes.clear() } }
        working = false; gone += "me"; val none = back()
        gone -= "me"; working = true; listedAs = null
        assertEquals(listOf("code=1 []", "code=0 [Not switched to me]"), listOf(none, back()))
    }

    fun `test a repository signed out asks nobody, gh included, until you pick an account there`() {
        loadWorking(); ReviewLifecycle(git).exit(); load()
        signsOut(last = false); asked.clear()
        val out = ReviewHosts.forList(git)
        val asks = asked.toList(); val of = ReviewHosts.of(git)
        val back = ReviewHosts.pickAs(git, "me").also { ReviewHosts.switchTo(git, it) }
        assertEquals("[] null null me github.com | true null me", "$asks ${out.host} $of ${out.signedOut} ${out.signIn} | ${back.host != null} ${AccountFile(git).signedOut("github.com")} ${AccountFile(git).login("github.com")}")
    }

    fun `test the last repository's Sign out keeps the sign-in while another window reviews as the account, its review untouched`() {
        val other = com.intellij.testFramework.PlatformTestUtil.loadAndOpenProject(Files.createTempDirectory("rl-other"), testRootDisposable)
        val elsewhere = GitClient(Files.createTempDirectory("rl-out")).also { check(ProcessBuilder("git", "init", "-q").directory(it.root.toFile()).start().waitFor() == 0) }
        fun out(login: String): String { var removed = 0; val o = ReviewService.signedOut(other, elsewhere, "github.com", login, last = { true }) { removed++; true }; return "$login last=${o.last} removed=$removed" }
        loadWorking(); val loads = service.loads; val before = service.account
        val rows = listOf(out("me"), out("octo")); pump(300)
        assertEquals("[me last=false removed=0, octo last=true removed=1] loads=0 same=true", "$rows loads=${service.loads - loads} same=${service.account === before}")
    }

    fun `test a switch written while a sign-in change landed still names its account, though its load fails (V5)`() {
        loadWorking()
        val since = ReviewHosts.forgetCount()
        val pick = kind.connect(git, "github.com", emptyList(), false, "other", null).copy(server = "github.com")
        ReviewService.signInChanged("github.com", "other") // another window's, between the check and the write
        ReviewHosts.switchTo(git, pick, since); service.switched()
        assertEquals("the row, and whether its sign-in is in use", "other true false", "${ReviewHosts.inUse(git, service.account)?.login} ${service.goesAs("github.com", "other")} ${service.goesAs("github.com", "me")}")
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
            ReviewHosts.switchTo(git, kind.connect(git, "github.com", emptyList(), false, "other", null))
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
        ReviewHosts.forgetPicksNaming("github.com", "me"); ReviewHosts.remember(git, "github.com", "me", null)
        service.reloadAccount(drop = true)
    }

    /** A review loaded on Review Lens's own token as me; the pick number it holds. */
    private fun ownLoaded(): Int {
        ownHolds = true; loadWorking()
        val p = service.account
        assertEquals("own-token pick", "true me null", "${p?.host != null} ${p?.account} ${p?.cli}")
        return picks.get().also { sentOn.clear() }
    }

    /** other signs in on github.com, in any window. */
    private fun otherSignsIn() = ReviewService.signInChanged("github.com", "other")

    /** What went on the ended pick [old] after the change, a tick and a write made after it, and what the review goes as. */
    private fun afterReplaced(old: Int): String {
        tick(); editDone(); pump(500)
        val p = service.account; val l = service.lost
        return "ticks on ended=${sentOn.count { it <= old }} writes on ended=${edits.count { it.substringBefore(':').toInt() <= old }} " +
            "goes as=${p?.cli ?: p?.account} lost=${l?.login}"
    }

    /** An open review as gh's me switching to other, Review Lens's own, its Viewed read as other held while [change] ends other's pair. */
    private fun switchingWhile(change: () -> Unit): String {
        loadWorking()
        ownHolds = true; ghHolds = false
        val claim = hold(ReviewService.Ending.ACCOUNT)
        ReviewHosts.switchTo(git, kind.connect(git, "github.com", emptyList(), false, "other", null))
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

    fun `test an account signed out after a switch to it was written but never loaded sends nothing on either account`() {
        loadWorking()
        ownHolds = true; ghHolds = false
        val claim = hold(ReviewService.Ending.ACCOUNT)
        service.carry(claim, git, emptyMap())
        ReviewHosts.switchTo(git, kind.connect(git, "github.com", emptyList(), false, "other", null))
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

    fun `test your Sign out remembers the account for a review that remembered none and whose cached pick another pass forgot`() {
        ownLoaded()
        noAccount()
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

    fun `test a list's pick under way while you sign out is made again, never kept or given on the removed own token`() {
        assertEquals("gave=gh kept=gh same=true", pickUnderWay({ ReviewHosts.forList(git) }) {
            signOutOfMe() })
    }

    fun `test a review's pick under way while you sign out is made again, never kept or given on the removed own token`() {
        assertEquals("gave=gh kept=gh same=true", pickUnderWay({ ReviewHosts.fresh(git) }) { signOutOfMe() })
    }

    fun `test a list's pick under way while you sign out of its repository is made again, signed out`() {
        assertEquals("gave=null kept=null same=true", pickUnderWay({ ReviewHosts.forList(git) }) { ReviewHosts.signOutHere(git, "github.com", "me") })
        assertEquals("me", ReviewHosts.picked[git.root]?.signedOut)
    }

    fun `test a switch whose pick was made before a sign-in change writes the account and keeps no pick, so the next call picks again`() {
        loadWorking(); ownHolds = false
        val own = Pick(kind.connect(git, "github.com", emptyList(), false, "me", null).host, account = "me", remembered = "me")
        val since = ReviewHosts.forgetCount()
        ReviewService.signInChanged("github.com", "me"); assertTrue(waitUntil { service.busy.ending == null && !service.owing })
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

    fun `test another account's sign-in leaves a review on Review Lens's own token alone, both accounts signed in`() {
        assertEquals("loads=0 same pick=true lost=null", untouchedBy({ otherSignsIn() }) { ownLoaded() })
        tick(); assertTrue(answered.waited()); pump(300)
        assertEquals("its tick goes as before", listOf(picks.get()), sentOn.toList())
    }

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
        assertEquals("lost, and the tick sent", "lost=null sent=1", "lost=${service.lost?.login} sent=${sentOn.size}")
    }

    fun `test a switch carries a re-scoped review's ticks when the account it leaves is signed out just before`() {
        ownHolds = true
        // decision A: the carry reads the old account once, sending nothing
        assertEquals("kept=true sent on me=0", switchToOther { signOutOfMe() })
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

    fun `test your Sign out loads again a review that began going as me while the keychain was removing it`() {
        assertFalse("no review yet", service.isActive)
        var old = 0; ghHolds = false
        ReviewService.removed("github.com", "me") { old = ownLoaded(); gone += "me"; true }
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
            "reply, resolved: IN ITS THREAD, dan resolved this thread. Your reply still posts; the thread stays resolved. $reply",
            "reply, deleted: ${loose("Your reply to dan", "This thread was deleted on GitHub, so your reply has nowhere to go. Copy your text to keep it.", "Esc cancel / [Cancel, Copy text]")}",
            "reply, its comment deleted: IN ITS THREAD $reply",
            "edit, moved to another line: IN ITS THREAD $save",
            "edit, outdated: ${loose("Your edited comment", "$elsewhere You can still save your edit.", save)}", "edit, not on this scope: ${loose("Your edited comment", "$elsewhere You can still save your edit.", save)}",
            "edit, resolved: IN ITS THREAD $save",
            "edit, deleted: ${loose("Your edited comment", "This comment was deleted on GitHub, so there is nothing left to edit. Copy your text to keep it.", "Esc cancel / [Cancel, Copy text]")}",
            "edit, its comment deleted: ${loose("Your edited comment", "This comment was deleted on GitHub, so there is nothing left to edit. Copy your text to keep it.", "Esc cancel / [Cancel, Copy text]")}",
        ).joinToString("\n"), seen.map { s ->
            // a box in its own thread's card: the thread's words are not this test's, the note and the box's foot are
            if ("HIDDEN" in s) s else if ("“int()" in s) s.substringBefore("'mine'") + "'mine' " + s.substring(maxOf(s.indexOf("Your reply to"), s.indexOf("Your edited comment"))) else s.substringBefore(": ") + ": IN ITS THREAD" + (if ("dan resolved this" in s) ", dan resolved this thread. Your reply still posts; the thread stays resolved." else "") + " " + s.substring(s.lastIndexOf(if ("Saved on" in s) "Saved on" else "Posted when")).replace("/ Reply… / [", "/ [")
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

    fun `test a new comment's box gives its text back when another version of its file is picked, any other box stays`() {
        val at = threadAt(); threadsNow = listOf(at); val base = git.revParse("main")
        sh("checkout", "-q", "pr"); Files.writeString(repo.resolve("a.kt"), "v3\n"); sh("commit", "-qam", "push"); val pushed = git.revParse("HEAD")
        sh("checkout", "-q", "-B", "review/${target.key}", head)
        fun range(to: String) { ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(base, to)) }; load(); pump(200) }
        fun seen() = "${boxField()?.text} ${notes.map { "${it.title}: ${it.content}" }}"
        val left = onFile { e ->
            val boxes = linkedMapOf<String, () -> Unit>("new" to { openBox(e) }, "reply" to { openBox(e, thread = at) }, "posted edit" to { openBox(e, thread = at, posted = at.comments[0]) },
                "pending edit" to { openBox(e); boxField()!!.text = "old"; call("save"); pump(100); call("open", e, 1, service.meta!!.drafts.orEmpty().single(), null, null, null, null, false) })
            boxes.map { (what, open) ->
                open(); boxField()!!.text = "mine"; notes.clear(); load(); pump(200); val same = seen()
                range(pushed); val other = seen(); range(head)
                "$what: $same | $other | ${boxField()?.text}".also { call("close"); service.update { m -> m.copy(drafts = null, typing = null) } }
            }
        }
        assertEquals(listOf("new: mine [] | null [Your comment wasn't added: The commits you picked show another version of a.kt. Copy it to keep it.] | null",
            "reply: mine [] | mine [] | mine", "posted edit: mine [] | mine [] | mine", "pending edit: mine [] | mine [] | mine"), left)
    }

    fun `test the Comments tab's edit left open when its review ends is kept, counted by Exit, and back at the next Start`() {
        fun edited(words: String, end: () -> Unit) = onFile { e ->
            openBox(e); boxField()!!.text = "old"; call("save"); pump(100)
            val popup = com.intellij.openapi.util.Disposer.newDisposable(testRootDisposable, "popup"); var closed = 0
            inlays.keepAtEnd(popup, service.meta!!.drafts!!.single(), { words }) { closed++; com.intellij.openapi.util.Disposer.dispose(popup) }
            load(); pump(200); val during = closed
            notes.clear(); end(); pump(200)
            val said = notes.filter { "Back on" in it.title }.map { it.content.substringAfter("restore.") }
            val kept = typed(); if (service.isActive) exit(); startAgain()
            "$during $closed $said $kept | ${boxField()?.text} ${service.meta!!.drafts!!.map { it.body }}".also { call("close"); service.update { m -> m.copy(drafts = null, typing = null) }; load(); pump(100) }
        }
        assertEquals("0 1 [ 1 comment kept as drafts for next time. Your unfinished comment is kept too.] new | new [old]", edited("new") { exit() })
        assertEquals("left as it was", "0 1 [ 1 comment kept as drafts for next time.] null | null [old]", edited("old") { exit() })
        // the project closes with it open: saved before the popup goes, the review still on
        assertEquals("0 1 [] new | new [old]", edited("new") { com.intellij.openapi.application.ApplicationManager.getApplication().messageBus.syncPublisher(com.intellij.openapi.project.ProjectCloseListener.TOPIC).projectClosing(project) })
    }

    fun `test the Comments tab's open edit is saved before Exit counts it, though the review's end isn't announced yet`() {
        val seen = onFile { e ->
            openBox(e); boxField()!!.text = "old"; call("save"); pump(100)
            val popup = com.intellij.openapi.util.Disposer.newDisposable(testRootDisposable, "popup"); var closed = 0
            inlays.keepAtEnd(popup, service.meta!!.drafts!!.single(), { "new" }) { closed++; com.intellij.openapi.util.Disposer.dispose(popup) }
            // the review ends off EDT and nothing here runs EDT's queue, where its announcement waits: Windows' order once
            java.util.concurrent.CompletableFuture.runAsync { ReviewLifecycle(git).exit(); service.busy.claim(ReviewService.Ending.EXITING) {}!!.let { claim -> service.reload(claim); service.busy.release(claim) } }.get()
            inlays.letGo(); val counted = "$closed ${typed()}"; pump(200)
            "$counted | $closed ${typed()}".also { startAgain(); call("close"); service.update { m -> m.copy(drafts = null, typing = null) }; load(); pump(100) }
        }
        assertEquals("1 new | 1 new", seen)
    }

    fun `test the Edit of a comment written with Windows line ends opens its box`() {
        threadsNow = listOf(threadAt().let { it.copy(comments = listOf(it.comments[0].copy(body = "first\r\nsecond\rthird"))) })
        assertEquals("first\nsecond\nthird", onFile { e ->
            val at = io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).threads!!.single()
            openBox(e, thread = at, posted = at.comments[0]); boxField()?.text })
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
        noAccount()
        assertEquals("ticks on ended=0 writes on ended=0 lost=me cli=null remembered=me warned=1", openingWhile { signOutOfMe(); asOther = true })
    }

    fun `test a sign-in taken out of the IDE forgets its cached pick, one the store no longer held or that failed too`() {
        fun left(remove: () -> Boolean): Boolean {
            ReviewHosts.picked[git.root] = Pick(host(1), account = "me", remembered = "me")
            runCatching { ReviewService.removed("github.com", "me", remove) }
            return ReviewHosts.picked[git.root]?.host != null
        }
        assertEquals(listOf(false, false), listOf(left { false }, left { throw java.io.IOException("disk full") }))
    }

    fun `test signing in while a review whose read named nobody is restored opens it as that account, remembered`() {
        noAccount(); ghNameless = true; viewerName = null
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
            Files.writeString(file, good); dir.takesWrites(false)
            listOf(unread, submitTwice())
        } finally { dir.takesWrites(true); Files.writeString(file, good) }
        assertEquals("unreadable, then unwritable", listOf("'' posted=[] refused=2 open=true", "posted=[] refused=2 open=true"), left)
    }

    fun `test a comment another IDE on this folder posted meanwhile is never posted again`() {
        loadWorking(); finishTakes = true
        val change = service.changes.single { it.path == "a.kt" }
        listOf("theirs", "mine").forEach { ReviewDrafts.of(project).add(change, 1, it) }
        ReviewMeta.change(git, target.key) { m -> m!!.copy(drafts = m.drafts!!.map { if (it.body == "theirs") it.copy(posted = true) else it }) } // the other IDE's Finish
        val text = ReviewDrafts.of(project).submit("", Verdict.COMMENT)
        assertEquals("[mine] 1 comment", "$postedComments $text")
    }

    private val reviewFile get() = git.gitDir.resolve("review-lens/${target.key}.json")
    /** [body] while the review's own file can't be written, as on a full disk. */
    private fun <T> unwritable(body: () -> T): T = reviewFile.parent.toFile().let { dir -> dir.takesWrites(false); try { body() } finally { dir.takesWrites(true) } }
    private fun drafts() = service.meta!!.drafts.orEmpty().map { it.body + if (it.posted) " posted" else "" }
    private fun saidNow() = notes.map { "${it.title}: ${it.content}${it.actions.map { a -> a.templateText }}" }.also { notes.clear() }

    fun `test a comment that can't be saved keeps its box and says so, and saves as what it was once it can`() {
        val seen = onFile { e ->
            fun tried(what: String): String { notes.clear(); boxField()!!.text = what; unwritable { call("save"); pump(200) }; val now = "${boxField()?.text} ${saidNow()} ${drafts()}"; call("save"); pump(200); return "$now -> ${boxField()} ${drafts()}" }
            openBox(e); val new = tried("old")
            call("open", e, 1, service.meta!!.drafts!!.single(), null, null, null, null, false); val edit = tried("new")
            unwritable { ReviewDrafts.of(project).delete(service.meta!!.drafts!!.single()); pump(200) }
            listOf(new, edit, "${saidNow()} ${drafts()}")
        }
        val why = "Review Lens couldn't write this review's file."; val said = "[Your comment isn't saved yet: $why Your text is still in the box.[]]"
        assertEquals(listOf("old $said [] -> null [old]", "new $said [old] -> null [new]", "[Your comment wasn't deleted: $why[]] [new]"), seen)
    }

    fun `test saving on a deleted thread while the file can't be written copies the text and keeps the box`() {
        val at = threadAt(); threadsNow = listOf(at)
        val seen = onFile { e ->
            openBox(e, thread = at); boxField()!!.text = "old"; call("save"); pump(100)
            call("open", e, 1, service.meta!!.drafts!!.single(), at, null, null, null, false); boxField()!!.text = "new"; threadsBecome(emptyList())
            unwritable { call("save"); pump(200) }
            "${com.intellij.openapi.ide.CopyPasteManager.getInstance().getContents<String>(java.awt.datatransfer.DataFlavor.stringFlavor)} ${boxField()?.text} ${drafts()}"
        }
        assertEquals("new new [old]", seen)
    }

    fun `test a Finish summary that can't be saved is given back, never one left empty`() {
        loadWorking(); notes.clear()
        unwritable { inFinish { box, _ -> box.text = "looks good" } }
        val first = saidNow()
        assertEquals("the box still has it", "looks good", inFinish { box, _ -> box.text })
        assertEquals("and saves it once it can", "looks good []", "${savedReview().summary} ${saidNow()}")
        unwritable { inFinish { box, _ -> box.text = "" } }
        assertEquals(listOf("[Your summary wasn't saved: Review Lens couldn't write this review's file. Copy it to keep it.[Copy text]]", "[]"), listOf("$first", "${saidNow()}"))
    }

    fun `test a summary whose review file is gone is given back with a reason`() {
        loadWorking(); notes.clear(); val good = Files.readString(reviewFile)
        try { inFinish { box, _ -> box.text = "looks good"; Files.delete(reviewFile) } } finally { Files.writeString(reviewFile, good) }
        assertEquals("[Your summary wasn't saved: Review Lens couldn't read this review's file. Copy it to keep it.[Copy text]]", "${saidNow()}")
        ReviewDrafts.of(project).typeSummary(target.key, "")
    }

    fun `test a saved summary that can't be read is said in the box, and never replaced by what is typed there`() {
        loadWorking(); inFinish { box, _ -> box.text = "saved" }; val good = Files.readString(reviewFile); notes.clear()
        fun words(popup: com.intellij.openapi.ui.popup.JBPopup) = com.intellij.util.ui.UIUtil.uiTraverser(popup.content).mapNotNull { (it as? javax.swing.text.JTextComponent)?.takeIf { t -> t.isVisible }?.text }.filter { "saved summary" in it }
        fun unread(typed: String): String { Files.writeString(reviewFile, "{broken")
            return inFinish { box, popup -> "'${box.text}' ${words(popup)}".also { box.text = typed; Files.writeString(reviewFile, good) } } + " ${saidNow()} ${savedReview().summary}" }
        val note = "[Couldn't read your saved summary, so this box is empty. The saved one won't be changed.]"
        assertEquals("'' $note [Your summary wasn't saved: Review Lens couldn't read this review's file. Copy it to keep it.[Copy text]] saved", unread("new"))
        assertEquals("nothing typed, nothing said", "'' $note [] saved", unread(""))
        assertEquals("read again: no note", "saved []", inFinish { box, popup -> "${box.text} ${words(popup)}" })
    }

    fun `test a Finish that posted but couldn't be saved ends the review, says so, and never posts twice`() {
        loadWorking(); finishTakes = true
        val change = service.changes.single { it.path == "a.kt" }
        fun finish(): String { notes.clear(); io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "", Verdict.COMMENT) { posted += "refused: $it" }
            assertTrue(waitUntil { service.busy.ending == null }); pump(300); return "open=${service.isActive} ${saidNow().filter { "Back" in it || "Posted" in it || "Finished" in it }}" }
        fun start(body: String) { ReviewDrafts.of(project).add(change, 1, body) }
        start("one"); val good = Files.readString(reviewFile)
        afterPost = { Files.writeString(reviewFile, "{broken") }
        val first = finish(); Files.writeString(reviewFile, good); afterPost = {}
        startAgain(); start("two"); val second = finish()
        assertEquals("nothing posted twice", "[one, two]", "$postedComments"); assertEquals("[, ]", "$posted")
        assertTrue(first, first.startsWith("open=false") && "Posted on GitHub, but not saved here: Review Lens couldn't read this review's file. If these comments still show as pending later, open Finish review: it checks which of them posted." in first && "kept as drafts" !in first)
        assertFalse(second, "Posted on GitHub" in second)
        assertEquals("[one posted, two posted]", savedReview().drafts!!.map { it.body + if (it.posted) " posted" else "" }.toString())
        // the folder can't be written: Exit can't end the review either, which stays open knowing what went
        startAgain(); start("three"); val dir = reviewFile.parent.toFile(); afterPost = { dir.takesWrites(false) }
        val stuck = try { finish() } finally { dir.takesWrites(true); afterPost = {} }
        assertEquals("still on the review's branch", "review/${target.key}", runCli(git.root, "git", "branch", "--show-current"))
        assertTrue(stuck, stuck.startsWith("open=true") && "couldn't write this review's file. If these" in stuck)
        assertEquals("[one posted, two posted, three posted]", "${drafts()}")
        finish(); assertEquals("[one, two, three]", "$postedComments")
        // an approval with nothing under it has no comments to warn about
        startAgain(); afterPost = { Files.writeString(reviewFile, "{broken") }
        assertTrue(finish().let { "Posted on GitHub, but not saved here: Review Lens couldn't read this review's file.[]" in it })
    }

    fun `test a Finish nobody can tell the end of is settled from the host before another, and sent again it adds nothing twice`() {
        loadWorking(); finishTakes = true; waiting = 0
        val drafts = ReviewDrafts.of(project); val change = service.changes.single { it.path == "a.kt" }
        fun mine(vararg bodies: String) { threadsNow = bodies.map { ReviewThread("T$it", "a.kt", 1, 1, false, head, false, null, "u", true, listOf(ThreadComment("me", it, "C$it", mine = true))) } }
        fun stops(because: Exception? = CantTell("GitHub")) { finishStops = because; io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "Sum", Verdict.COMMENT) { posted += "refused: $it" }; assertTrue(waitUntil { service.busy.ending == null }); pump(300); finishStops = null }
        fun unsettled() = savedReview().uncertain?.let { u -> "${u.sent.map { it.body }}${u.summary?.let { " and $it" }.orEmpty()}${if (u.resent == true) " again" else ""}" }
        fun kept() = "${savedReview().drafts.orEmpty().map { it.body + if (it.posted) " posted" else "" }} unsettled ${unsettled()}"
        fun <T> box(then: (javax.swing.JButton) -> T): String = inFinish { typed, popup ->
            typed.text = "" // the summary of the Finish that stopped, which each box starts with
            val go = com.intellij.util.ui.UIUtil.findComponentsOfType(popup.content, javax.swing.JButton::class.java).single { it.text != "Cancel" }
            assertTrue(waitUntil { go.toolTipText != "Waiting for GitHub's latest comments" }); then(go)
            val said = com.intellij.util.ui.UIUtil.findComponentsOfType(popup.content, javax.swing.text.JTextComponent::class.java).filter { it.isVisible && !it.isEditable }.map { it.text }
            "${go.text} ${go.isEnabled}: ${said.filter { "Finish" in it }.joinToString(" / ") { it.substringBefore(" 0 of ") }}"
        }
        val waits = "Your last Finish stopped: 1 comment of yours waits on GitHub unpublished. Send again publishes it and adds no comment twice."

        drafts.add(change, 1, "one"); stops(CliException("GitHub said no"))
        assertEquals("refused: nothing of it is there", "[one] unsettled null", kept())
        stops(); assertEquals("[one] unsettled [one] and Sum", kept()); assertEquals("no other Finish takes it", 0, drafts.outbox().size)
        waiting = null // no read: these boxes settle nothing
        assertEquals("an IDE that ended saved no more of its summary", "Sum", inFinish { typed, _ -> typed.text })
        drafts.typeSummary(target.key, "typed since"); drafts.keepSummary(); assertEquals("typed since", inFinish { typed, _ -> typed.text }); drafts.typeSummary(target.key, ""); drafts.keepSummary()
        assertEquals("Submit to GitHub false: Couldn't read from GitHub what your last Finish posted. Open Finish review again to check.", box {})
        waiting = 1; assertEquals("Send again true: $waits", box {})
        assertEquals("an empty review left there", true, io.github.vatsarishabh22.reviewlens.ui.holdOf(savedReview().uncertain, io.github.vatsarishabh22.reviewlens.host.github.GitHubSlot("P", head, io.github.vatsarishabh22.reviewlens.host.github.PendingReview("R", 0), false), true, null, Outbox(emptyList(), emptyList()), "GitHub")!!.let { it.again && "no comments in it" in it.words })
        notes.clear(); assertFalse(drafts.edit(drafts.mine().single(), "one, edited")); saidNow().let { said -> assertTrue("$said", said.any { "may have posted this comment" in it }) }
        drafts.add(change, 1, "since"); assertEquals("Send again true: $waits 1 comment you wrote since will be posted too.", box {})
        ReviewMeta.change(git, target.key) { m -> m!!.copy(uncertain = m.uncertain!!.copy(by = "someone-else")) }; service.update { it }
        assertTrue(box {}.startsWith("Submit to GitHub false: Your last Finish went as someone-else, and only that account"))
        ReviewMeta.change(git, target.key) { m -> m!!.copy(uncertain = m.uncertain!!.copy(by = null)) }; service.update { it }

        // sent again, stopped again: both wait there, and sending a third time is no way out
        waiting = 1; stops(); assertEquals("[one, since] unsettled [one, since] and Sum again", kept())
        waiting = 2; assertEquals("Submit to GitHub false: GitHub still keeps some of your last Finish unpublished. Publish or delete it on GitHub, then open Finish review again.", box {})
        // published on the website
        waiting = 0; mine("one", "since")
        assertEquals("nothing left to say but what is typed", "Submit to GitHub false: Your last Finish did post 2 comments on GitHub.", box {}); assertEquals("[one posted, since posted] unsettled [] and Sum", kept())
        assertEquals("its summary, typed again", "Your last Finish may have posted this summary. Check GitHub before you send it again.", io.github.vatsarishabh22.reviewlens.ui.summaryDoubt(savedReview().uncertain, " Sum ", "GitHub"))

        // sent again, it is published with nothing added, and read back
        drafts.add(change, 1, "three"); stops(); waiting = 1; postedComments.clear(); notes.clear()
        afterPost = { waiting = 0; mine("one", "since", "three") }; stops(null); afterPost = {}
        assertEquals("[]", "$postedComments"); assertEquals("[one posted, since posted, three posted] unsettled null", kept()); saidNow().let { said -> assertTrue("$said", said.any { "Commented on GitHub with 1 comment" in it }) }

        // one left behind all the same: said, and still not taken by a next Finish
        startAgain(); drafts.add(change, 1, "four"); stops(); waiting = 1; notes.clear(); stops(null)
        assertEquals("[one posted, since posted, three posted, four] unsettled [four] again", kept()); saidNow().let { said -> assertTrue("$said", said.any { "may not show on GitHub" in it }) }
        startAgain(); notes.clear(); assertTrue(drafts.delete(drafts.mine().single { it.body == "four" })); assertEquals("[one posted, since posted, three posted] unsettled null", kept())
        saidNow().let { said -> assertTrue("$said", said.any { "Deleted here only" in it }) }

        // right after it stopped a read proves nothing gone: it waits, and pends again once the box is opened anew
        waiting = 0; drafts.add(change, 1, "five")
        finishStops = CantTell("GitHub")
        assertEquals("Submit to GitHub false: Your last Finish doesn't show on GitHub yet. Open Finish review again to check once more.", box { go -> go.doClick(); assertTrue(waitUntil { service.busy.ending == null && savedReview().uncertain != null }); pump(500) })
        finishStops = null
        assertEquals("Submit to GitHub true: Your last Finish didn't post 1 comment: pending again.", box {})
        assertEquals(1, drafts.outbox().size); assertNull(unsettled())
        // the box reads the host again after a stop: what the stopped call left there can be sent again at once
        finishStops = CantTell("GitHub")
        assertEquals("Send again true: $waits", box { go -> waiting = 1; go.doClick(); assertTrue(waitUntil { service.busy.ending == null && savedReview().uncertain != null }); pump(500) })
        // sent again, nothing is unpublished and it doesn't show yet: unsettled still, never pending by that read
        afterPost = { waiting = 0 }; stops(null); afterPost = {}; assertEquals("[five]", unsettled())
        startAgain(); assertEquals("Submit to GitHub true: Your last Finish didn't post 1 comment: pending again.", box {}); assertNull(unsettled())
        assertNotNull("sent again, its summary may be there", io.github.vatsarishabh22.reviewlens.ui.summaryDoubt(Unsettled(null, listOf(Draft("a", 1, "b", "c")), emptyList(), "Sum"), "Sum", "GitHub", again = true))
        // a box closed since, its read landing late, settles no Finish begun after it
        stops(); val old = savedReview().uncertain!!.copy(summary = "an older one"); io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).reload(); assertNull(drafts.settle(old, final = true)); assertEquals("[five] and Sum", unsettled())
        val claim = hold(ReviewService.Ending.POSTING); assertNull(drafts.settle(savedReview().uncertain, final = true)); service.busy.release(claim)
        // a new one with the same words goes out, and the old one stays behind: the comment there is the new one's
        drafts.add(change, 1, "five"); mine("one", "since", "three"); waiting = 1; ReviewMeta.change(git, target.key) { m -> m!!.copy(drafts = m.drafts!!.dropLast(1) + m.drafts!!.last().copy(line = 1, blob = change.newBlob, startLine = 1)) }; service.update { it }
        afterPost = { mine("one", "since", "three", "five") }; stops(null); afterPost = {}
        assertEquals("[five] again", unsettled()); assertEquals(listOf(false, true), savedReview().drafts!!.takeLast(2).map { it.posted })
        // its comment there edited or deleted before the box is opened: posted, as its words won't tell any more
        startAgain(); ReviewMeta.change(git, target.key) { m -> m!!.copy(uncertain = m.uncertain!!.copy(known = emptyList())) }; service.update { it }; io.github.vatsarishabh22.reviewlens.services.HostThreads.of(project).reload(); drafts.handled("Cthree"); assertEquals("[five] again", unsettled()); drafts.handled("Cfive")
        assertEquals(null, unsettled()); assertTrue(savedReview().drafts!!.all { it.posted }); waiting = 0; mine("one", "since", "three"); drafts.add(change, 1, "five")
        // the IDE ending while it posts leaves what it had saved before the first call
        val saved = java.util.concurrent.CopyOnWriteArrayList<String>(); afterPost = { saved += kept() }; stops(null); afterPost = {}
        assertTrue("$saved", saved.single().endsWith("five] unsettled [five] and Sum"))
        // while it posts, the box says what it said: the Finish on its way is no last one
        startAgain(); drafts.add(change, 1, "six"); var during = ""
        inFinish { _, popup ->
            fun words() = com.intellij.util.ui.UIUtil.findComponentsOfType(popup.content, javax.swing.text.JTextComponent::class.java).filter { it.isVisible && !it.isEditable }.map { it.text }.filter { "Finish" in it || "posted with it" in it }
            val go = com.intellij.util.ui.UIUtil.findComponentsOfType(popup.content, javax.swing.JButton::class.java).single { it.text != "Cancel" }
            assertTrue(waitUntil { go.isEnabled })
            afterPost = { com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait { service.update { it }; during = "${words().joinToString()} ${go.text}" } }
            go.doClick(); assertTrue(waitUntil { !service.isActive }); afterPost = {}
        }
        assertEquals("1 comment will be posted with it, as one review. 0 of 1 files viewed. Posting…", during)
        // a verdict alone leaves nothing to read back: said each time, until the review is marked as reviewed
        startAgain(); finishStops = CantTell("GitHub"); io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "", Verdict.APPROVE) {}; assertTrue(waitUntil { service.busy.ending == null }); finishStops = null
        assertEquals("Submit to GitHub false: Your last Finish may have reached GitHub. Check there before you send it again.", box {})
        io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "", null) {}; assertTrue(waitUntil { !service.isActive }); assertNull(savedReview().uncertain)
    }

    fun `test what posted but couldn't be saved is known everywhere in this session, whatever saves the file next`() {
        loadWorking(); finishTakes = true
        inFinish { box, _ -> box.text = "looks good" }
        val change = service.changes.single { it.path == "a.kt" }
        fun finish(verdict: Verdict) { io.github.vatsarishabh22.reviewlens.ui.finishReview(project, "looks good", verdict) { posted += "refused: $it" }; assertTrue(waitUntil { service.busy.ending == null }); pump(300) }
        fun unsavedFinish(verdict: Verdict) { val good = Files.readString(reviewFile); val file = reviewFile; afterPost = { Files.writeString(file, "{broken") }; finish(verdict); afterPost = {}; Files.writeString(file, good) }
        ReviewDrafts.of(project).add(change, 1, "one"); unsavedFinish(Verdict.APPROVE)
        // another review finishes unsaved too, nothing under it: the first one's still owed
        val other = ReviewTarget.forPr(next.incrementAndGet(), "t2", "pr", "main", unit = ReviewUnit.PR); startAgain(other)
        val theirs = git.gitDir.resolve("review-lens/${other.key}.json"); val good = Files.readString(theirs)
        afterPost = { Files.writeString(theirs, "{broken") }; finish(Verdict.APPROVE); afterPost = {}; Files.writeString(theirs, good)
        startAgain()
        assertEquals("the next Start knows, and its load saved it", "[one posted] null APPROVE | [one posted] null APPROVE", "${drafts()} ${service.meta!!.summary} ${service.meta!!.verdict} | " +
            com.google.gson.Gson().fromJson(Files.readString(reviewFile), ReviewMeta::class.java).let { "${it.drafts!!.map { d -> d.body + if (d.posted) " posted" else "" }} ${it.summary} ${it.verdict}" })
        assertEquals("nothing filled in again", "", inFinish { box, _ -> box.text })
        finish(Verdict.COMMENT); assertEquals("[one]", "$postedComments")
    }

    fun `test an edit or delete of a comment posted meanwhile by another IDE is said, its text kept`() {
        val seen = onFile { e ->
            openBox(e); boxField()!!.text = "old"; call("save"); pump(100)
            fun theirsPosts() = ReviewMeta.change(git, target.key) { m -> m!!.copy(drafts = m.drafts!!.map { it.copy(posted = true) }) }
            call("open", e, 1, service.meta!!.drafts!!.single(), null, null, null, null, false); boxField()!!.text = "new"; notes.clear(); theirsPosts(); call("save"); pump(200)
            val edit = "${boxField()?.text} ${notes.map { it.title }} ${drafts()}"
            call("save"); pump(200); val again = "${drafts()}"
            theirsPosts(); val mine = service.meta!!.drafts!!.last(); notes.clear(); val deleted = ReviewDrafts.of(project).delete(mine)
            "$edit | $again | $deleted ${notes.map { it.title }}"
        }
        assertEquals("new [That comment is no longer pending] [old posted] | [old posted, new] | false [That comment is no longer pending]", seen)
    }

    fun `test an edit whose comment is gone never comes back as a new comment on another version of its file`() {
        val base = git.revParse("main"); sh("checkout", "-q", "pr"); Files.writeString(repo.resolve("a.kt"), "v3\n"); sh("commit", "-qam", "push"); val pushed = git.revParse("HEAD"); sh("checkout", "-q", "-B", "review/${target.key}", head)
        val seen = onFile { e ->
            openBox(e); boxField()!!.text = "old"; call("save"); pump(100); val draft = service.meta!!.drafts!!.single()
            call("open", e, 1, draft, null, null, null, null, false); boxField()!!.text = "new"
            ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(base, pushed)) }; load(); pump(200)
            ReviewDrafts.of(project).delete(draft); notes.clear(); call("save"); pump(200)
            "${boxField()?.text} ${drafts()} ${notes.last().content}"
        }
        assertEquals("null [] The commits you picked show another version of a.kt. Copy it to keep it.", seen)
    }

    fun `test of two comments with the same words, an edit or a delete changes one`() {
        loadWorking(); val change = service.changes.single { it.path == "a.kt" }; val all = ReviewDrafts.of(project)
        repeat(2) { all.add(change, 1, "nit") }
        all.edit(service.meta!!.drafts!!.first(), "longer"); val edited = "${drafts()}"
        all.add(change, 1, "nit"); all.delete(service.meta!!.drafts!!.last())
        assertEquals("[longer, nit] [longer, nit]", "$edited ${drafts()}")
    }

    fun `test a re-scope or Start whose review file can't be read moves nothing`() {
        loadWorking(); val good = Files.readString(reviewFile); val base = git.revParse("main")
        val loaded = LoadedTarget(target, head, base, listOf(Commit(head, "pr")))
        fun moved() = runCatching { ReviewSession(git).begin(loaded, ScopeRange(base, base), "none") }.exceptionOrNull()?.message + " " + git.revParse("HEAD").equals(head)
        Files.writeString(reviewFile, "{broken"); val unread = moved()
        Files.writeString(reviewFile, good); val unwritten = unwritable { moved() }
        exit(); Files.writeString(reviewFile, "{broken"); val start = runCatching { ReviewSession(git).begin(loaded, ScopeRange(base, head), "All") }.exceptionOrNull()?.message + " " + runCli(git.root, "git", "branch", "--show-current") + " ${ReviewLifecycle(git).active()}"
        Files.writeString(reviewFile, good)
        assertEquals(listOf("Review Lens couldn't read this review's file true", "Review Lens couldn't write this review's file true", "Review Lens couldn't read this review's file main null"), listOf(unread, unwritten, start))
    }

    fun `test a thread and its box stay in place though another IDE re-scoped the review`() {
        val at = threadAt(); threadsNow = listOf(at); val base = git.revParse("main")
        val seen = onFile { e ->
            ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(base, base)) }; service.update { it }; threadsBecome(listOf(at))
            openBox(e, thread = at); boxField()!!.text = "x"; pump(200); boxSeen(e)
        }
        assertFalse(seen, "isn't on the version you're reading" in seen); assertTrue(seen, seen.startsWith("'x'"))
    }

    fun `test Finish posts nothing once another IDE on this folder re-scoped or ended the review`() {
        loadWorking(); finishTakes = true; val base = git.revParse("main")
        ReviewDrafts.of(project).add(service.changes.single { it.path == "a.kt" }, 1, "mine")
        fun submit() = runCatching { ReviewDrafts.of(project).submit("", Verdict.COMMENT) }.exceptionOrNull()?.message
        ReviewSession(git).begin(LoadedTarget(target, head, base, listOf(Commit(head, "pr"))), ScopeRange(base, base), "none"); val moved = submit()
        ReviewLifecycle(git).exit(); val ended = submit()
        ReviewLifecycle(git).start(target, head); ReviewMeta.change(git, target.key) { it!!.copy(range = ScopeRange(base, head)) }
        val why = "This review was changed in another IDE. Exit and start it again here"
        assertEquals("$why | $why | []", "$moved | $ended | $postedComments")
        load(); assertNull("loaded again, it posts", submit()); assertEquals("[mine]", "$postedComments")
    }

    fun `test a review opens though its file can't be written, and Exit still works`() {
        ReviewMeta.change(git, target.key) { it!!.copy(drafts = listOf(Draft("a.kt", 1, "b", "one"))) }; service.git = git
        ReviewMeta.owe(git, target.key) { m -> m.copy(drafts = m.drafts!!.map { it.copy(posted = true) }) }; viewedBy += (1..50)
        unwritable { loadWorking() }
        fun seen() = "${service.isActive} ${service.changes.map { it.path }} ${service.meta!!.reviewed.keys} ${drafts()}"
        val shown = seen(); service.update { it.copy(verdict = Verdict.COMMENT) }
        assertEquals("shown, and still there once a change saves", List(2) { "true [a.kt] [a.kt] [one posted]" }, listOf(shown, seen()))
        exit()
    }

    fun `test an unreadable record of the review is said, never taken as no review`() {
        loadWorking(); val file = git.gitDir.resolve("review-lens/active.json"); val good = Files.readString(file)
        val said = listOf("", "{broken").map { Files.writeString(file, it); notes.clear(); exitReview(project); assertTrue(waitUntil { service.busy.ending == null }); pump(200); saidNow().toString() }
        Files.writeString(file, good)
        assertEquals(List(2) { "[Exiting review failed: Review Lens couldn't read this review's file[]]" }, said)
    }

    fun `test an Exit that can't save its own file moves nothing`() {
        loadWorking()
        val branch = { runCli(git.root, "git", "branch", "--show-current") }; val on = branch(); notes.clear()
        unwritable { exitReview(project); assertTrue(waitUntil { service.busy.ending == null }); pump(200) }
        assertEquals("true $on [Exiting review failed: Review Lens couldn't write this review's file]", "${service.isActive} ${branch()} ${notes.map { "${it.title}: ${it.content}" }}")
        exit(); assertEquals("main", branch())
    }

    fun `test an untick from the file's own tab that can't be saved moves nowhere`() {
        val moved = onFile { e ->
            tick(); pump(200); val file = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getFile(e.document)!!
            val tabs = com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project); tabs.openFile(file, true); val change = service.changes.single { it.path == "a.kt" }
            unwritable { io.github.vatsarishabh22.reviewlens.ui.viewedFromFile(project, change, file); pump(200) }
            "${service.badge(change)} ${tabs.isFileOpen(file)}".also { tabs.closeFile(file); tick(); pump(200) }
        }
        assertEquals("REVIEWED true", moved)
    }

    fun `test a load whose tool got stuck after a 401 goes on with the account's other sign-in, asked once`() {
        working = true; sticking += picks.get() + 1; val before = picks.get(); viewedBy += before + 2
        load()
        assertEquals("a second pick, its answer shown, nothing said", "2 [a.kt] []", "${picks.get() - before} ${service.meta!!.reviewed.keys} ${said.filter { "Can't reach" in it || "didn't take" in it }}")
    }

    fun `test a Start or an Exit into a folder that can't be written says so and moves nothing`() {
        loadWorking(); exit(); val base = git.revParse("main"); Files.writeString(repo.resolve("mine.txt"), "work")
        val why = unwritable { runCatching { ReviewSession(git).begin(LoadedTarget(target, head, base, listOf(Commit(head, "pr"))), ScopeRange(base, head), "x") }.exceptionOrNull()?.message }
        assertEquals("Review Lens couldn't write this review's file main null true", "$why ${runCli(git.root, "git", "branch", "--show-current")} ${ReviewLifecycle(git).active()} ${Files.exists(repo.resolve("mine.txt"))}")
        Files.delete(repo.resolve("mine.txt"))
    }

    fun `test a tick that can't be saved is said, never an IDE error`() {
        loadWorking(); notes.clear()
        unwritable { tick(); pump(300) } // time for a send that should never start
        assertEquals("[Viewed isn't saved: Review Lens couldn't write this review's file.] {} []", "${notes.map { "${it.title}: ${it.content}" }} ${service.meta!!.reviewed} $sent")
    }

    fun `test one review whose file can't be read leaves the list, and only its own progress unknown`() {
        val listed = io.github.vatsarishabh22.reviewlens.services.ListedTarget(target, "t", null); val targets = io.github.vatsarishabh22.reviewlens.services.ReviewTargets(git)
        Files.writeString(reviewFile, "{broken")
        assertEquals(null, targets.progress(listed))
    }

    /** A repository never listed before: no review, nothing remembered; gh holds [accounts], git connects as [gitIs]. */
    private fun firstOpen(vararg accounts: String, gitIs: String? = null) {
        ReviewLifecycle(git).exit(); load(); Files.deleteIfExists(git.gitDir.resolve("review-lens/account.json")); ReviewHosts.picked.clear(); ReviewHosts.gitSays.clear()
        working = true; ghNameless = true; ghAccounts = accounts.toList(); greets = gitIs; listedAs = accounts.firstOrNull()
        listed = listOf(PullRequest(target.prNumber!!, "t", "pr", head, "main", Person("x", "x"), updatedAt = "2026-01-01T00:00:00Z")); notes.clear()
    }
    private fun remembered() = AccountFile(git).login("github.com")
    private fun listOnce() = io.github.vatsarishabh22.reviewlens.services.ReviewTargets(git).list()

    fun `test the list counts the files you viewed that changed since as its host answers, one with no Viewed of its own too`() {
        loadWorking(); exit(); pump(200); listedAs = "me"
        val meta = ReviewMeta.load(git, target.key)!!; val file = git.changes(meta.range).first()
        ReviewMeta.change(git, target.key) { meta.copy(reviewed = mapOf(file.path to file.newBlob), unsent = null) }
        listed = listOf(PullRequest(target.prNumber!!, "t", "pr", "f".repeat(40), "main", Person("x", "x")))
        val told = java.util.concurrent.CopyOnWriteArrayList<String>(); var answer: () -> Map<String, ViewedState> = { throw CliException("offline") }
        ReviewHosts.kinds = listOf(object : HostKind by kind {
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) =
                kind.connect(git, server, remotes, list, remembered, via).let { p -> p.copy(host = object : ReviewHost by p.host!! {
                    override val viewed: ViewedSync? = null
                    override fun viewedSince(number: Int, head: String, scope: List<FileChange>, viewed: List<FileChange>): Map<String, ViewedState> { told += "$number ${head.take(2)} ${scope.size} ${viewed.map { it.path }}"; return answer() }
                }) }
        })
        val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        fun label(): String { val n = told.size; var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again && told.size > n }); pump(500); return (field(panel, "progress") as Map<*, *>).values.joinToString { (it as ReviewProgress).label } }
        assertEquals("no answer", "🔄 New commits since your review", label())
        answer = { mapOf(file.path to ViewedState.DISMISSED) }; assertEquals("🔄 1 file changed since your review", label())
        answer = { mapOf(file.path to ViewedState.VIEWED) }; val rebased = label(); assertFalse(rebased, "🔄" in rebased)
        assertEquals("${target.prNumber} ff ${git.changes(meta.range).size} [${file.path}]", told.toSet().single())
    }

    fun `test a first open with two accounts asks before any is used or remembered, load after load`() {
        firstOpen("me", "other", gitIs = "other"); val before = picks.get()
        sh("update-ref", "refs/remotes/origin/pr", head) // a branch, listed with no account, for when none may do
        val seen = List(2) { listOnce().let { "${it.question?.held?.map { a -> a.login }} ${it.question?.selected?.login} ${it.targets.map { t -> t.target.key }} ${it.row}" } }
        assertEquals("[[me, other] other [branch-pr] null, [me, other] other [branch-pr] null] 0 null false", "$seen ${picks.get() - before} ${remembered()} ${Files.exists(git.gitDir.resolve("review-lens/account.json"))}")
    }

    fun `test a first open with one account asks over its list when git connects as another, remembering nobody meanwhile`() {
        firstOpen("me", gitIs = "other")
        val seen = List(2) { listOnce().let { "${it.question?.selected?.login} ${it.question?.git?.login} ${it.targets.size} ${it.row}" } }
        assertEquals("[me other 1 null, me other 1 null] null", "$seen ${remembered()}")
    }

    fun `test the question stays or comes back until it is answered, a branch's Start never waiting for it`() {
        firstOpen("me", gitIs = "other"); val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel); val detail = field(panel, "detail") as io.github.vatsarishabh22.reviewlens.ui.PrDetailView
        fun state() = "${(field(panel, "asks") as java.awt.Component).isVisible} ${detail.asked} ${remembered()}"
        fun relist() { var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again }); pump(300) }
        @Suppress("UNCHECKED_CAST") fun signsIn() { (field(field(panel, "asks")!!, "onSignedIn") as (String, String, String) -> Unit)("github.com", "other", "t"); pump(1500); waitUntil { service.busy.ending == null }; pump(500) }
        val fails = ReviewHosts.kinds; ReviewHosts.kinds = listOf(object : HostKind by kind { override fun held(server: String, on: Machine): List<HeldAccount> = throw CliException("git broke") }); relist(); val failed = state(); ReviewHosts.kinds = fails
        val card = field(panel, "asks") as io.github.vatsarishabh22.reviewlens.ui.SignInCard
        card.offer(null, null, ReviewUnit.PR); val busy = hold(ReviewService.Ending.SWITCHING); signsIn(); service.busy.release(busy); pump(300); val held = state() // as a sign-in's end leaves the card
        card.offer(null, null, ReviewUnit.PR); listedAs = "other"; unwritable { signsIn() }; val unsaved = state()
        listedAs = "me"; relist(); assertTrue(panel.openKeyed(target.key)); pump(800)
        val start = listOf(target, ReviewTarget.forBranch("origin/pr", "origin/main")).map { t ->
            detail.javaClass.getDeclaredField("listed").apply { isAccessible = true }.set(detail, io.github.vatsarishabh22.reviewlens.services.ListedTarget(t, "t", null))
            detail.javaClass.getDeclaredField("loaded").apply { isAccessible = true }.set(detail, LoadedTarget(t, head, git.revParse("main"), listOf(Commit(head, "pr")))); detail.busyChanged()
            com.intellij.util.ui.UIUtil.findComponentsOfType(detail, javax.swing.JButton::class.java).single { "review" in it.text.lowercase() }.isEnabled }
        assertEquals("true true null | true true null | true true null | [false, true]", "$failed | $held | $unsaved | $start")
    }

    fun `test a refusal that lands while a sign-in's code shows leaves the code, its reason said once back`() {
        val fake = object : SignIn { override val hostName = "GitHub"; override val scope = "repo read:org"; override val picksAccount = true; override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd { while (!stopped()) Thread.sleep(20); return SignInEnd.Stopped } }
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, _, _ -> }, {}, { _, _ -> }, signIn = { fake }, onFailed = { _, _ -> })
        fun texts() = com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JComponent::class.java).mapNotNull { (it as? javax.swing.text.JTextComponent)?.text ?: (it as? javax.swing.JLabel)?.text ?: (it as? javax.swing.JButton)?.text }
        fun click(t: String) = com.intellij.util.ui.UIUtil.findComponentsOfType(card, javax.swing.JButton::class.java).single { it.text == t }.doClick()
        card.ask(FirstQuestion("github.com", listOf(HeldAccount("me", listOf("gh"))), GitAs("other", "SSH key for github.com")), ReviewUnit.PR, "acme/shop")
        click("Sign in as other"); pump(500); card.refuse("me", "Can't reach GitHub"); val during = "AB12-CD34" in texts(); click("Cancel"); val back = texts()
        assertTrue("$during $back", during && "Review as me?" in back && "Can't reach GitHub." in back)
    }

    fun `test the account selected and a refusal stay when the question comes again with git's account known, and a refusal shows on any card but a code`() {
        val ends = java.util.concurrent.LinkedBlockingQueue<SignInEnd>()
        val fake = object : SignIn { override val hostName = "GitHub"; override val scope = "repo read:org"; override val picksAccount = true; override fun code() = DeviceCode("AB12-CD34", "https://example.test/device", "dev", 5, 899)
            override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd { while (!stopped()) ends.poll(20, java.util.concurrent.TimeUnit.MILLISECONDS)?.let { return it }; return SignInEnd.Stopped } }
        val card = io.github.vatsarishabh22.reviewlens.ui.SignInCard({ false }, { _, _, _ -> }, {}, { _, _ -> }, signIn = { fake }, onFailed = { _, _ -> })
        fun <T : javax.swing.JComponent> of(type: Class<T>) = com.intellij.util.ui.UIUtil.findComponentsOfType(card, type)
        fun click(t: String) = of(javax.swing.JButton::class.java).single { it.text == t }.doClick()
        fun texts() = of(javax.swing.JTextArea::class.java).filter { it.isVisible }.map { it.text } + of(javax.swing.JLabel::class.java).mapNotNull { it.text } + of(javax.swing.JButton::class.java).map { it.text }
        val two = listOf(HeldAccount("a", listOf("gh")), HeldAccount("b", listOf("gh"))); val gitB = GitAs("b", "SSH key for github.com")
        card.ask(FirstQuestion("github.com", two, null), ReviewUnit.PR, "acme/shop"); card.refuse("a", "Can't reach GitHub")
        card.ask(FirstQuestion("github.com", two, gitB), ReviewUnit.PR, "acme/shop"); val stays = "Can't reach GitHub." in texts()
        val kept = of(javax.swing.JRadioButton::class.java).single { it.isSelected }.accessibleContext.accessibleName
        of(javax.swing.JRadioButton::class.java).last().doClick(); val other = "${"Can't reach GitHub." in texts()} ${"Connect a new account…" in texts()} ${card.refusing}"
        card.refuse("a", "GitLab did not return this project"); val unseen = texts().any { it == "a can't see acme/shop: GitLab did not return this project. Pick another account." } && texts().any { "Without signing in" in it }
        card.offer(null, null, ReviewUnit.PR); card.ask(FirstQuestion("github.com", two, gitB), ReviewUnit.PR, "acme/shop"); val back = texts().any { "can't see" in it } && card.refusing // off the panel for a sign-in, then back
        card.ask(FirstQuestion("github.com", two.take(1), gitB), ReviewUnit.PR, "acme/shop"); click("Sign in as b"); pump(400); ends += SignInEnd.SignedIn("third"); pump(600)
        val mismatch = texts(); card.refuse("third", "Could not resolve to a Repository"); val said = "Could not resolve to a Repository." in texts()
        card.offer(null, null, ReviewUnit.PR); card.ask(FirstQuestion("github.com", two.take(1), gitB), ReviewUnit.PR, "acme/shop"); val saidAgain = "Could not resolve to a Repository." in texts() // that card too comes back as it was
        assertEquals("true true true a false true true true true true", "$unseen $back $stays $kept $other ${mismatch.any { "git uses b for this repository." in it }} $said $saidAgain")
        card.stop()
    }

    fun `test nobody is git's account on GitLab, whatever its URL says`() {
        firstOpen("me", "other"); sh("remote", "set-url", "origin", "https://other@gitlab.com/acme/shop.git")
        ReviewHosts.kinds = listOf(object : HostKind by kind { override val gitLogin = GitLabKind.gitLogin })
        assertEquals("me null", listOnce().question?.let { "${it.selected.login} ${it.git}" })
    }

    fun `test a repository with nothing to ask counts for its account though its first list failed`() {
        val rows = ideRows; rows.write(listOf(io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount("me", "github.com", "me")))
        try {
            firstOpen(gitIs = "me"); ghNameless = false; ownHolds = true; listFails = "Can't reach GitHub"; listOnce()
            assertEquals(setOf(git.root.toString()), rows.read().single().folders)
        } finally { rows.write(emptyList()) }
    }

    fun `test a list read as an account nobody's file names is remembered as it, never asked about`() {
        firstOpen("me", gitIs = "other"); listedAs = "bot"
        assertEquals("null bot", "${listOnce().question} ${remembered()}")
    }

    fun `test a list read as git's own account asks nothing, though gh's file names another`() {
        firstOpen("me", gitIs = "other"); listedAs = "other"
        assertEquals("null other", "${listOnce().question} ${remembered()}")
    }

    fun `test a first open where Review Lens can't sign in asks git nothing with one account, and which with two`() {
        val seen = listOf(arrayOf("me"), arrayOf("me", "other")).map { firstOpen(*it, gitIs = "other"); sh("remote", "set-url", "origin", "git@ghe.example.com:acme/shop.git"); val was = greeted.get(); "${listOnce().question?.selected?.login} ${greeted.get() - was}" }
        assertEquals(listOf("null 0", "other 1"), seen)
    }

    fun `test a first open with one account asks nothing when git agrees or is silent, nor once remembered or signed out`() {
        val seen = listOf("me", null).map { firstOpen("me", gitIs = it); "${listOnce().question} ${remembered()}" }
        val asked = greeted.get(); listOnce(); ghAccounts = listOf("me", "other"); val known = listOnce().question
        ReviewHosts.signOutHere(git, "github.com", "me"); val out = listOnce()
        assertEquals("[null me, null me] null null me 0", "$seen $known ${out.question} ${out.signedOut} ${greeted.get() - asked}")
    }

    fun `test the first answer is remembered and carries the files viewed before it, and an account that can't see the repository leaves the question with why`() {
        firstOpen("me", "other", gitIs = "me"); ReviewMeta.change(git, target.key) { it!!.copy(reviewed = mapOf("a.kt" to git.revParse("$head:a.kt"))) }
        val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        notes.clear() // the panel's own first load, before it had this checkout
        fun <T : javax.swing.JComponent> of(type: Class<T>) = com.intellij.util.ui.UIUtil.findComponentsOfType(field(panel, "asks") as javax.swing.JPanel, type)
        fun card() = of(javax.swing.JTextArea::class.java).filter { it.isVisible }.map { it.text } + of(javax.swing.JRadioButton::class.java).map { "${it.accessibleContext.accessibleName}${if (it.isSelected) " *" else ""}" } + of(javax.swing.JButton::class.java).map { it.text }
        fun click(text: String) = of(javax.swing.AbstractButton::class.java).single { text == it.text || it is javax.swing.JRadioButton && text == it.accessibleContext.accessibleName }.doClick()
        val asked = card(); val hidden = (field(panel, "cards") as java.awt.Component).isVisible
        listFails = "Could not resolve to a Repository with the name 'acme/shop'"; click("other"); val picked = card().last { "Review as" in it }; click("Review as other")
        assertTrue(waitUntil { service.busy.ending == null }); pump(300); val refused = card(); val note = com.intellij.util.ui.UIUtil.findComponentsOfType(field(panel, "cards") as javax.swing.JPanel, javax.swing.JTextArea::class.java).count { it.isVisible && "showing branches" in it.text }; val still = "${remembered()} ${(field(panel, "cards") as java.awt.Component).isVisible}"
        listFails = null; listedAs = "me"; click("me"); val cleared = card().none { "can't see" in it }; click("Review as me"); assertTrue(waitUntil { remembered() != null && service.busy.ending == null }); pump(500)
        val title = listOf("Which account reviews this repository?", "You're signed in to more than one. Review Lens remembers your answer for this repository; change it any time in \"Reviewing as\".")
        assertEquals(title + listOf("from gh · git connects here as this account", "from gh", "me *", "other", "Review as me", "Connect a new account…"), asked)
        assertEquals("Review as other", picked)
        assertEquals(title + listOf("other can't see acme/shop: Could not resolve to a Repository with the name 'acme/shop'. Pick another account.", "from gh · git connects here as this account", "from gh", "Without signing in, the panel lists this repository's branches to review.", "me", "other *", "Review as other", "Connect a new account…"), refused); assertEquals("the branches' own note stays off", 0, note)
        assertEquals("true false null true me {a.kt=true} [Reviewing acme/shop as me] false true", "$cleared $hidden $still ${remembered()} ${savedReview().unsent} ${notes.map { it.title }} ${(field(panel, "asks") as java.awt.Component).isVisible} ${(field(panel, "cards") as java.awt.Component).isVisible}")
    }

    fun `test Start waits for the answer when git connects as another account, and signing in as it is the answer`() {
        firstOpen("me", gitIs = "other"); val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        fun buttons(name: String) = com.intellij.util.ui.UIUtil.findComponentsOfType(field(panel, name) as javax.swing.JPanel, javax.swing.JButton::class.java)
        fun start() = buttons("detail").single { "review" in it.text.lowercase() }.isEnabled
        assertTrue(panel.openKeyed(target.key)); pump(800)
        // its fetch can't leave the machine: loaded by hand, as a fetched one
        val detail = field(panel, "detail") as io.github.vatsarishabh22.reviewlens.ui.PrDetailView
        detail.javaClass.getDeclaredField("loaded").apply { isAccessible = true }.set(detail, LoadedTarget(target, head, git.revParse("main"), listOf(Commit(head, "pr")))); detail.busyChanged()
        val waits = "${start()} ${buttons("asks").map { it.text }}"
        @Suppress("UNCHECKED_CAST") fun signsIn(login: String) { (field(field(panel, "asks")!!, "onSignedIn") as (String, String, String) -> Unit)("github.com", login, "Signed in to GitHub as $login"); pump(1500); waitUntil { service.busy.ending == null }; pump(300) }
        // the account signed in is held from then on, as in the IDE
        ghAccounts = listOf("me", "third"); listedAs = "third"; signsIn("third"); val third = "${remembered()} ${buttons("asks").map { it.text }}"
        fun again() { firstOpen("me", gitIs = "other"); var again = false; panel.whenListed { again = true }; assertTrue(waitUntil { again }); pump(200) }
        again(); ghAccounts = listOf("me", "other"); listedAs = "other"; signsIn("other"); val answered = "${remembered()} ${(field(panel, "asks") as java.awt.Component).isVisible} ${notes.count { it.title.startsWith("Reviewing ") }}"
        again()
        buttons("asks").single { it.text == "Review as me" }.doClick(); assertTrue(waitUntil { remembered() != null && service.busy.ending == null }); pump(500)
        assertEquals("false [Sign in as other, Review as me] | null [Review as me, Connect a new account…] | other false 0 | true me", "$waits | $third | $answered | ${start()} ${remembered()}")
    }

    private val record get() = git.gitDir.resolve("review-lens/active.json")

    /** The IDE opening on this folder ([ReviewStartup]), waited out. */
    private fun ideOpens() {
        notes.clear()
        val done = java.util.concurrent.CompletableFuture.runAsync { kotlinx.coroutines.runBlocking { io.github.vatsarishabh22.reviewlens.ui.ReviewStartup().execute(project) } }
        assertTrue("opened", waitUntil { done.isDone }); done.get(); pump(200)
    }

    private fun exitOffered(): Boolean {
        val exit = io.github.vatsarishabh22.reviewlens.ui.ExitReviewAction()
        val e = com.intellij.testFramework.TestActionEvent.createTestEvent(exit, com.intellij.openapi.actionSystem.impl.SimpleDataContext.getProjectContext(project))
        exit.update(e); return e.presentation.isEnabledAndVisible
    }

    /** Whether typing in the checkout is refused. */
    private fun guarded() = io.github.vatsarishabh22.reviewlens.ui.ReadOnlyGuard(project).requestWriting(listOf(com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(repo.resolve("a.kt"))!!)).isNotEmpty()

    private fun branch() = runCli(git.root, "git", "branch", "--show-current")

    /** The review started again by hand on work of the reviewer's own when [parked], its file then holding [text]; null: none. */
    private fun damaged(text: String?, parked: Boolean = false) {
        ReviewLifecycle(git).exit(); if (parked) Files.writeString(repo.resolve("mine.txt"), "work")
        ReviewLifecycle(git).start(target, head)
        if (text == null) Files.delete(reviewFile) else Files.writeString(reviewFile, text)
    }

    fun `test an IDE that opens on a review whose file is damaged says so and offers Exit, which brings the parked work back and leaves the file`() {
        for (parked in listOf(true, false)) {
            damaged("{broken", parked); ideOpens()
            assertEquals("[Your review of ${target.ref} couldn't be opened.: Review Lens couldn't read this review's file. Exit review takes you back to main${if (parked) " and restores your parked changes" else ""}.[Exit Review]]", "${saidNow()}")
            assertEquals("no review open, Exit offered, its files read-only", "false true true", "${service.isActive} ${exitOffered()} ${guarded()}")
            exitReview(project); assertTrue(waitUntil { service.active == null && service.busy.ending == null }); pump(200)
            assertEquals("main null $parked {broken false", "${branch()} ${ReviewLifecycle(git).active()} ${Files.exists(repo.resolve("mine.txt"))} ${Files.readString(reviewFile)} ${exitOffered()}")
            assertEquals("nothing left of it", "null false", "${service.unopened} ${guarded()}")
            assertTrue("${notes.map { it.title }}", notes.any { it.title == "Back on main" })
            Files.deleteIfExists(repo.resolve("mine.txt")); notes.clear()
        }
    }

    fun `test a review whose file is empty or gone, or whose commits git lost, offers Exit too`() {
        val good = Files.readString(reviewFile); val seen = mutableListOf<String>()
        for (text in listOf("", null, good.replace(git.revParse("main"), "1".repeat(40)), good.replace(git.revParse("main"), "1".repeat(40) + "^"))) {
            damaged(text); ideOpens()
            seen += "${notes.map { "${it.title} ${it.content}" }} ${exitOffered()} ${service.unopened?.file}"
            exit(); assertTrue(waitUntil { service.active == null }); assertEquals("main", branch())
        }
        val file = "Review Lens couldn't read this review's file."; val commits = "Git couldn't read this review's commits."
        assertEquals(listOf(file, file, commits, commits).map { "[Your review of ${target.ref} couldn't be opened. $it Exit review takes you back to main.] true null" }, seen)
    }

    fun `test a review on screen stays there though its file breaks and it loads again`() {
        loadWorking(); val good = Files.readString(reviewFile)
        val seen = listOf("{broken", "", null).map { text ->
            if (text == null) Files.delete(reviewFile) else Files.writeString(reviewFile, text)
            val claim = hold(ReviewService.Ending.SIGN_IN); val why = runCatching { service.reload(claim, fresh = true) }.exceptionOrNull()?.message; service.busy.release(claim)
            "$why ${service.isActive} ${service.changes.map { it.path }} ${service.unopened}"
        }
        Files.writeString(reviewFile, good)
        assertEquals(List(3) { "Review Lens couldn't read this review's file true [a.kt] null" }, seen)
    }

    fun `test an IDE that opens on a damaged record of the review says how to get back, with no Exit`() {
        for (text in listOf("", "{broken", "{}")) {
            Files.writeString(record, text); val good = service.active; ideOpens()
            assertEquals("[Review Lens can't tell which branch you came from.: It couldn't read .git/review-lens/active.json. Switch back to your branch in Git. If you had parked changes, they're in a stash named \"review-lens: parked from \u2026\". Then delete that file.[]]", "${saidNow()}")
            assertEquals("$text null false", "${Files.readString(record)} $good ${exitOffered()}")
        }
        Files.delete(record); sh("checkout", "-q", "main")
    }

    fun `test the panel shows why a review couldn't be opened and Exit, then the list again once exited`() {
        ReviewLifecycle(git).exit(); load(); working = true; listed = listOf(PullRequest(target.prNumber!!, "t", "pr", head, "main", Person("x", "x"))); listedAs = "me"; ownHolds = true
        val panel = panel(); com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        fun list() { var done = false; panel.whenListed { done = true }; assertTrue(waitUntil { done }); pump(100) }
        fun shown() = "${field(panel, "card")} ${field(panel, "unopened").let { p -> com.intellij.util.ui.UIUtil.findComponentsOfType(p as javax.swing.JPanel, javax.swing.text.JTextComponent::class.java).map { it.text } + com.intellij.util.ui.UIUtil.findComponentsOfType(p, javax.swing.JButton::class.java).map { it.text } }}"
        val seen = mutableListOf<String>()
        for (text in listOf("{broken", "")) {
            damaged(text); ideOpens(); seen += shown()
            list(); assertTrue("listed", panel.openKeyed(target.key)); seen += "${field(panel, "card")} ${(field(panel, "accountRow") as java.awt.Component).isVisible}" // a list on its way lands under it
            val button = com.intellij.util.ui.UIUtil.findComponentsOfType(field(panel, "unopened") as javax.swing.JPanel, javax.swing.JButton::class.java).single()
            button.doClick(); assertTrue(waitUntil { service.active == null && service.busy.ending == null }); pump(300)
            seen += "${field(panel, "card")} ${branch()}"
        }
        val title = "Your review of ${target.ref} couldn't be opened"; val why = "Review Lens couldn't read this review's file."
        assertEquals(listOf("unopened [$title, $why It's still there, unchanged. To review ${target.ref} again, exit, then move this file somewhere else: .git/review-lens/${target.key}.json, Exit review]", "unopened false", "list main",
            "unopened [$title, $why, Exit review]", "unopened false", "list main"), seen)
    }

    fun `test a Start whose review can't be opened after its checkout says so, never that it is under way`() {
        ReviewLifecycle(git).exit(); load(); notes.clear()
        // a scope git can pin but not compare: the checkout is done, only the load after it fails
        val blob = git.revParse("main:a.kt"); val loaded = LoadedTarget(target, head, git.revParse("main"), listOf(Commit(head, "pr")))
        io.github.vatsarishabh22.reviewlens.ui.beginReview(project, ReviewSession(git), loaded, ScopeRange(blob, head), "All")
        assertTrue(waitUntil { service.active != null && service.busy.ending == null }); pump(300)
        assertEquals("[Your review of ${target.ref} couldn't be opened.] review/${target.key} true", "${notes.map { it.title }} ${branch()} ${exitOffered()}")
        exitReview(project); assertTrue(waitUntil { service.active == null && service.busy.ending == null }); assertEquals("main", branch())
    }

    fun `test a review file of scrambled bytes is damaged, and a Start never writes over it`() {
        for (bytes in listOf(ByteArray(64), byteArrayOf('{'.code.toByte(), -1, -2, -61))) {
            damaged("x"); Files.write(reviewFile, bytes); ideOpens()
            assertEquals("[Your review of ${target.ref} couldn't be opened.] true", "${notes.map { it.title }} ${service.unopened?.file == reviewFile}")
            exitReview(project); assertTrue(waitUntil { service.active == null && service.busy.ending == null })
            val why = runCatching { ReviewSession(git).begin(LoadedTarget(target, head, git.revParse("main"), listOf(Commit(head, "pr"))), ScopeRange(git.revParse("main"), head), "All") }.exceptionOrNull()?.message
            assertEquals("Review Lens couldn't read this review's file main true", "$why ${branch()} ${Files.readAllBytes(reviewFile).contentEquals(bytes)}")
        }
    }

    fun `test a review file that is JSON but lacks a part is damaged too, and the list still shows`() {
        val good = com.google.gson.JsonParser.parseString(Files.readString(reviewFile)).asJsonObject; val seen = mutableListOf<String>()
        val parts = listOf("target", "range", "scopeLabel", "reviewed", "key", "label", "head", "base")
        for (part in parts) {
            damaged(good.deepCopy().apply { remove(part); getAsJsonObject("target")?.remove(part) }.toString()); ideOpens(); seen += "${notes.map { it.title }} ${service.unopened?.file == reviewFile}"
            exitReview(project); assertTrue(waitUntil { service.active == null && service.busy.ending == null })
            seen += "${io.github.vatsarishabh22.reviewlens.services.ReviewTargets(git).progress(io.github.vatsarishabh22.reviewlens.services.ListedTarget(target, "t", null))}"
        }
        assertEquals(List(parts.size) { listOf("[Your review of ${target.ref} couldn't be opened.] true", "null") }.flatten(), seen)
    }

    fun `test an Exit that is refused keeps the damaged review's way out`() {
        damaged("{broken"); ideOpens(); notes.clear()
        unwritable { exitReview(project); assertTrue(waitUntil { service.busy.ending == null }); pump(200) }
        assertEquals("[Exiting review failed: Review Lens couldn't write this review's file[]] true true", "${saidNow()} ${exitOffered()} ${service.unopened != null}")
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
            val claim = hold(ReviewService.Ending.SWITCHING); service.reload(claim); dir.takesWrites(false)
            try { service.busy.release(claim); pump(300); "${boxField()} ${typed()} ${notes.count { "wasn't added" in it.title }}" } finally { dir.takesWrites(true) }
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
