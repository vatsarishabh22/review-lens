package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*
import io.github.vatsarishabh22.reviewlens.services.*
import io.github.vatsarishabh22.reviewlens.host.github.GitHubApi
import io.github.vatsarishabh22.reviewlens.host.github.GitHubClient
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import io.github.vatsarishabh22.reviewlens.host.github.GitHubRepo
import io.github.vatsarishabh22.reviewlens.ui.repoLineText
import io.github.vatsarishabh22.reviewlens.ui.switchRows
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * A fork's checkout listing its parent's PRs (spec/README.md, Forks): the parent is 3 commits ahead on main and PR 7
 * adds 2. Both are local repositories behind a real SSH URL (`git@fakehost:me/shop`), served by a stand-in for ssh.
 */
class ForkFetchTest {
    private val root: Path = Files.createTempDirectory("review-lens-fork")

    private fun git(dir: Path, vararg args: String): String =
        ProcessBuilder("git", "-c", "user.name=t", "-c", "user.email=t@t", *args).directory(dir.toFile()).redirectErrorStream(true).start().let { p ->
            p.inputStream.bufferedReader().readText().trim().also { check(p.waitFor() == 0) { "${args.joinToString(" ")}: $it" } }
        }

    private val work: GitClient = run {
        val parent = Files.createDirectories(root.resolve("acme/shop"))
        git(parent, "init", "-q", "-b", "main"); git(parent, "commit", "-q", "--allow-empty", "-m", "base")
        Files.createDirectories(root.resolve("me"))
        git(root, "clone", "-q", "--bare", parent.toString(), root.resolve("me/shop").toString()) // the fork, made before the parent moved on
        repeat(3) { git(parent, "commit", "-q", "--allow-empty", "-m", "parent main ${it + 1}") }
        git(parent, "checkout", "-q", "-b", "feat"); git(parent, "commit", "-q", "--allow-empty", "-m", "pr A"); git(parent, "commit", "-q", "--allow-empty", "-m", "pr B")
        git(parent, "update-ref", "refs/pull/7/head", "HEAD")
        git(parent, "checkout", "-q", "-b", "feat2"); git(parent, "commit", "-q", "--allow-empty", "-m", "pr C") // PR 8, stacked on PR 7
        git(parent, "update-ref", "refs/pull/8/head", "HEAD"); git(parent, "checkout", "-q", "main")
        // ssh's last argument is the command, `git-upload-pack 'me/shop'`: run it on the local copy of that path
        val ssh = root.resolve("ssh.sh"); val at = root.toString().replace('\\', '/') // read by a shell, on Windows too
        Files.writeString(ssh, "#!/bin/sh\nfor last; do :; done\nprintf '%s\\n' \"\$last\" >> $at/ssh.log\nexec sh -c \"$(printf '%s' \"\$last\" | sed \"s#'#'$at/#\")\"\n")
        ssh.toFile().setExecutable(true)
        val dir = Files.createDirectories(root.resolve("work"))
        git(dir, "init", "-q"); git(dir, "config", "core.sshCommand", "$at/ssh.sh")
        git(dir, "remote", "add", "origin", "git@fakehost:me/shop"); git(dir, "fetch", "-q", "origin")
        GitClient(dir)
    }

    @After
    fun cleanUp() = root.toFile().deleteRecursively().let { }

    private val host = listing("acme/shop")

    /** A host whose list is [repository]'s PRs. */
    private fun listing(repository: String): ReviewHost = object : ReviewHost {
        override val name = "TestHost"
        override val repository = repository
        override val server = "github.com"
        override fun on(repository: String) = listing(repository)
        override fun openPullRequests() = OpenReviews(emptyList())
        override fun headRef(number: Int) = "pull/$number/head"
        override fun changedFiles(from: String, to: String) = 0
        override val threads: ThreadSync? = null
        override val finish: FinishSync? = null
        override val checks: ChecksSource? = null
        override val viewed: ViewedSync? = null
    }

    private val session = ReviewSession(work) { host }
    private val repo = listedRepo(work.originUrl(), host.repository)
    private val target = ReviewTarget.forPr(7, "t", "feat", ReviewTarget.baseOn("main", repo), repo, host.server, unit = ReviewUnit.PR)
    private val own = listOf("pr B", "pr A")

    @Test
    fun `a parent's PR is fetched from the parent, its base too, so only its own commits show`() {
        assertEquals("acme/shop", repo)
        val forkMain = work.revParse("refs/remotes/origin/main")
        assertEquals(own, session.load(target).commits.map { it.subject }) // its base from the fork's main: 5, the parent's 3 in them
        assertEquals("origin's refs belong to the fork", forkMain, work.revParse("refs/remotes/origin/main"))
    }

    @Test
    fun `origin's PR and the parent's PR of the same number keep apart`() {
        val mine = ReviewTarget.forPr(7, "t", "feat", ReviewTarget.baseOn("main", null), unit = ReviewUnit.PR)
        assertEquals("pr-7", mine.key) // as every review saved before forks: those fetched origin's pull/7/head
        assertEquals("pr-7-fe4abaed", target.key) // SHA-1 of github.com/acme/shop
        assertNotEquals(mine.key, target.key)
    }

    @Test
    fun `a parent named by a remote of its own is fetched through it, else at origin's URL with the path swapped`() {
        session.load(target)
        assertEquals("swapped, the way origin is reached", "git-upload-pack 'acme/shop'", log().last())
        git(work.root, "remote", "add", "upstream", "ssh://git@fakehost/acme/shop") // its own URL, and its credentials
        session.load(target)
        assertEquals("git-upload-pack '/acme/shop'", log().last())
        git(work.root, "remote", "set-url", "upstream", "ssh://git@elsewhere.example/acme/shop") // another host: a mirror, not the one listed
        assertEquals("git@fakehost:acme/shop", ReviewHosts.fetchSource(work, "acme/shop"))
    }

    private fun log() = Files.readAllLines(root.resolve("ssh.log"))

    @Test
    fun `a stacked parent's head is kept under its own repository's key, never origin's PR of that number`() {
        val mine = work.revParse("refs/remotes/origin/main")
        work.pin(work.reviewRef("pr-7"), mine) // origin's own PR 7, reviewed before
        val child = ReviewTarget.forPr(8, "t", "feat2", ReviewTarget.baseOn("feat", repo), repo, host.server, unit = ReviewUnit.PR)
        assertEquals(listOf("pr C"), session.load(child, StackParent(7)).commits.map { it.subject })
        assertEquals("origin's PR 7 untouched", mine, work.revParse(work.reviewRef("pr-7")))
    }

    @Test
    fun `the scope menu and a restored review read the same base, with no network`() {
        val head = session.load(target).head
        assertEquals("the scope menu", own, session.local(target, head).commits.map { it.subject })
        val restored = rebased(target, listOf(PullRequest(7, "t", "feat", head, "main", Person("a", "A"))))
        assertEquals("rebased stays on the parent", target, restored)
        assertEquals("a restored review", own, session.local(restored, head).commits.map { it.subject })
    }

    @Test
    fun `a PR of origin's own repository reads origin's base, whatever was fetched for a fork before`() {
        val head = session.load(target).head // leaves refs/review-lens/pr-7-into behind
        val mine = ReviewTarget.forPr(7, "t", "feat", ReviewTarget.baseOn("main", null), unit = ReviewUnit.PR)
        assertEquals("main", mine.baseBranch)
        // origin's main is the fork's, 3 behind: read by name as before, never the parent's copy left in pr-7-into
        assertEquals(listOf("pr B", "pr A", "parent main 3", "parent main 2", "parent main 1"), session.local(mine, head).commits.map { it.subject })
    }

    @Test
    fun `the listed repository is kept only when it isn't origin's`() {
        assertEquals(null, listedRepo("git@github.com:Acme/Shop.git", "acme/shop"))
        assertEquals(null, listedRepo("https://github.com/acme/shop", "acme/shop"))
        assertEquals(null, listedRepo("/srv/git/shop.git", "acme/shop"))
        assertEquals(null, listedRepo(null, "acme/shop"))
        assertEquals("acme/shop", listedRepo("git@github-personal:me/shop.git", "acme/shop"))
    }

    @Test
    fun `a parent is reached the way origin is, only the path swapped`() {
        assertEquals("https://token@github.example.com:8443/acme/shop", withPath("https://token@github.example.com:8443/me/shop", "acme/shop"))
        assertEquals("ssh://git@github.com:22/acme/shop.git/", withPath("ssh://git@github.com:22/me/shop.git/", "acme/shop"))
        assertEquals("git@github.com:acme/shop.git", withPath("git@github.com:me/shop.git", "acme/shop"))
        assertEquals("git@github-personal:acme/shop.git", withPath("git@github-personal:me/shop.git", "acme/shop"))
        assertEquals("https://github.com/acme/shop", withPath("https://github.com/shop/shop", "acme/shop"))
        assertEquals(null, withPath("/srv/git/shop.git", "acme/shop"))
    }

    @Test
    fun `a review's host calls name the repository it was started on, whatever the list shows`() {
        assertEquals("acme/shop", ReviewHosts.onRepositoryOf(work, listing("me/shop"), target).repository)
        val mine = ReviewTarget.forPr(7, "t", "feat", "origin/main", unit = ReviewUnit.PR) // origin's own: me/shop
        assertEquals("me/shop", ReviewHosts.onRepositoryOf(work, listing("acme/shop"), mine).repository)
        val github = GitHubClient(GitHubApi("github.com", "t", http = java.net.http.HttpClient.newHttpClient()), GitHubRepo("me", "shop"))
        assertEquals("acme/shop", github.on("acme/shop").repository)
        assertSame("the same repository, the same client", github, github.on("me/shop"))
        val e = assertThrows(CliException::class.java) { github.on("group/sub/app") }
        assertEquals("a path GitHub can't name is refused, never the listed repository in its place", "group/sub/app isn't a GitHub repository", e.message)
        assertFalse("nothing was sent", e.timedOut)
    }

    @Test
    fun `a review on origin's own PR whose origin is gone is refused, never sent to the listed repository`() {
        val mine = ReviewTarget.forPr(7, "t", "feat", "origin/main", unit = ReviewUnit.PR) // origin's own: no repo of its own
        work.run { check(ProcessBuilder("git", "remote", "rename", "origin", "fork").directory(root.toFile()).start().waitFor() == 0) }
        val e = assertThrows(CliException::class.java) { ReviewHosts.onRepositoryOf(work, listing("acme/shop"), mine) }
        assertEquals("Can't tell which repository this review is on: `origin` no longer names one", e.message)
        assertEquals("a review naming its own repository still reaches it", "acme/shop", ReviewHosts.onRepositoryOf(work, listing("me/shop"), target).repository)
    }

    /** The project as cloned with its one remote called [name], on acme/shop itself. */
    private fun ownRemoteCalled(name: String) {
        git(work.root, "remote", "set-url", "origin", "git@fakehost:acme/shop"); git(work.root, "remote", "rename", "origin", name); git(work.root, "fetch", "-q", name)
    }

    /** What the list of acme/shop with its PR 7 gives. */
    private fun listed(): ReviewTarget {
        val one = object : ReviewHost by host { override fun openPullRequests() = OpenReviews(listOf(PullRequest(7, "t", "feat", "abc", "main", Person("a", "A")))) }
        return ReviewTargets(work, { Pick(one) }, held = { _, _, _ -> emptyList() }).list().targets.single().target
    }

    @Test
    fun `a project whose only remote isn't called origin is listed, fetched and refused by that remote`() {
        ownRemoteCalled("team/up") // git allows a slash
        val mine = listed()
        assertEquals(listOf("pr-7-fe4abaed", null, "acme/shop", "team/up", "team/up/main", "main", "github.com"), mine.run { listOf(key, repo, origin, remote, base, baseBranch, server) })
        assertEquals(own, session.load(mine).commits.map { it.subject })
        assertEquals("a base the host moved keeps the remote", "team/up/release", mine.onBase("release").base)
        git(work.root, "remote", "set-url", "team/up", "git@fakehost:me/shop")
        assertEquals("This review is on acme/shop, but `team/up` now names me/shop: point `team/up` back to acme/shop, or exit the review",
            assertThrows(CliException::class.java) { ReviewHosts.onRepositoryOf(work, host, mine) }.message)
    }

    @Test
    fun `a review stays on its own remote when origin appears later, and one saved without a name is on origin`() {
        ownRemoteCalled("upstream")
        val mine = listed().copy(server = "fakehost")
        git(work.root, "remote", "add", "origin", "git@fakehost:me/shop")
        assertEquals("the project's own is origin again", "git@fakehost:me/shop", work.originUrl())
        fun on(server: String) = object : ReviewHost by listing("me/shop") { override val server = server }
        assertEquals("acme/shop", ReviewHosts.onRepositoryOf(work, on("fakehost"), mine).repository)
        assertEquals(own, ReviewSession(work) { ReviewHosts.onRepositoryOf(work, on("fakehost"), it) }.load(mine).commits.map { it.subject })
        git(work.root, "remote", "set-url", "origin", "https://github.com/acme/shop") // a mirror on another server, the same path
        val e = assertThrows(CliException::class.java) { ReviewHosts.onRepositoryOf(work, on("github.com"), mine) }
        assertEquals("This review is on fakehost, but `origin` is on github.com: remove `origin` or point it back to fakehost, or exit the review", e.message)
        val parents = ReviewTarget.forPr(7, "t", "feat", "main", "acme/shop", "fakehost", unit = ReviewUnit.PR)
        assertEquals("a parent's review too", e.message, assertThrows(CliException::class.java) { ReviewHosts.onRepositoryOf(work, on("github.com"), parents) }.message)
        assertEquals("one saved before servers were goes on as it did", "acme/shop", ReviewHosts.onRepositoryOf(work, on("github.com"), mine.copy(server = null)).repository)
        git(work.root, "remote", "set-url", "origin", "git@fakehost:me/shop")
        assertEquals("acme/shop", ReviewHosts.repositoryOf(work, mine.copy(origin = null)))
        assertEquals("me/shop", ReviewHosts.repositoryOf(work, ReviewTarget.forPr(7, "t", "feat", "origin/main", unit = ReviewUnit.PR)))
        assertEquals("origin is never written, so a review saved before reads the same", null, ReviewTarget.forPr(7, "t", "feat", "origin/main", remote = "origin", unit = ReviewUnit.PR).remote)
        assertEquals("a parent's PR is on no remote of the project", null, ReviewTarget.forPr(7, "t", "feat", "main", "acme/shop", "github.com", remote = "upstream", unit = ReviewUnit.PR).remote)
    }

    @Test
    fun `a sign-in kept for a mirror's server is never used for the review, whatever remotes are left`() {
        val mirror = Pick(host) // on github.com
        val mine = target.copy(server = "gitlab.com")
        assertEquals("the list may", true, ReviewHosts.usable(work, mirror))
        assertEquals(false, ReviewHosts.usable(work, mirror, mine))
        assertEquals(true, ReviewHosts.usable(work, mirror, target))
        assertEquals("one saved before servers were", true, ReviewHosts.usable(work, mirror, mine.copy(server = null)))
        ReviewHosts.picked[work.root] = mirror
        val kinds = ReviewHosts.kinds; ReviewHosts.kinds = emptyList() // no real gh is asked
        try {
            assertSame(host, ReviewHosts.of(work, target))
            // a call picks again, and nobody is signed in to fakehost: the mirror's isn't taken
            assertEquals("Sign in to this repository's host", assertThrows(CliException::class.java) { ReviewHosts.forReview(work, mine) }.message)
        } finally { ReviewHosts.kinds = kinds; ReviewHosts.picked.remove(work.root) }
    }

    @Test
    fun `drafts on a remote not called origin stay with their PR when your fork becomes origin`() {
        ownRemoteCalled("upstream")
        val before = listed()
        assertEquals("its stack parent is in the same repository", "pr-77-fe4abaed", before.keyOf(77))
        git(work.root, "remote", "add", "origin", "git@fakehost:me/shop")
        assertEquals("the same PR, now of the fork's parent", before.key to "acme/shop", listed().run { key to repo })
        assertEquals("the fork's own #7 is another", "pr-7", ReviewTarget.forPr(7, "t", "feat", "origin/main", null, "github.com", "me/shop", unit = ReviewUnit.PR).key)
    }

    @Test
    fun `a local branch called as a remote's branch is never read for it`() {
        ownRemoteCalled("upstream")
        git(work.root, "remote", "set-head", "upstream", "main")
        val first = git(work.root, "rev-list", "--max-parents=0", "upstream/main")
        git(work.root, "branch", "upstream/main", first); git(work.root, "branch", "upstream/feat", first)
        assertEquals("the base", own, session.load(listed()).commits.map { it.subject })
        val feat = ReviewTargets(work, { Pick(null) }, held = { _, _, _ -> emptyList() }).list().targets.also { all -> assertFalse(all.any { it.title == "main" }) }.single { it.title == "feat" }
        assertEquals("a branch's head", own, session.load(feat.target).commits.map { it.subject })
    }

    @Test
    fun `without a host, the branches of a remote not called origin are listed by their own names and reviewed`() {
        ownRemoteCalled("upstream")
        val branches = ReviewTargets(work, { Pick(null) }, held = { _, _, _ -> emptyList() }).list().targets
        val feat = branches.single { it.title == "feat" }.target
        assertEquals(listOf("branch-upstream_feat", "upstream/feat", "upstream/main", "upstream"), feat.run { listOf(key, head, base, remote) })
        assertEquals("the same review once origin is the project's own", feat.key, ReviewTarget.forBranch("upstream/feat", "origin/main").key)
        assertEquals("origin's own branch is another", "branch-feat", ReviewTarget.forBranch("origin/feat", "origin/main").key)
        assertEquals("the base itself isn't offered", emptyList<String>(), branches.map { it.title }.filter { it == "main" })
        assertEquals(own, session.load(feat).commits.map { it.subject })
    }

    @Test
    fun `the project's own remote is origin, else upstream, else the first by name on a server`() {
        fun own(vararg r: Pair<String, String>) = ownRemote(parseRemotes(r.joinToString("\n") { (n, u) -> "$n\t$u (fetch)\n$n\t$u (push)" }))?.name
        assertEquals("origin", own("gitlab" to "git@gitlab.com:a/b.git", "origin" to "git@github.com:a/b.git"))
        assertEquals("a local origin stays the project's own", "origin", own("gitlab" to "git@gitlab.com:a/b.git", "origin" to "/srv/b.git"))
        assertEquals("a deploy remote sorts first", "upstream", own("heroku" to "https://git.heroku.com/app.git", "upstream" to "git@github.com:a/b.git"))
        assertEquals("gitlab", own("work" to "git@github.com:a/b.git", "gitlab" to "https://gitlab.com/a/b.git"))
        assertEquals("an upstream on a disk names no repository", "gitlab", own("upstream" to "/srv/b.git", "gitlab" to "https://gitlab.com/a/b.git"))
        assertEquals("a backup on a disk is passed over", "gitlab", own("backup" to "/Volumes/usb/b.git", "gitlab" to "https://gitlab.com/a/b.git"))
        assertEquals("backup", own("backup" to "/Volumes/usb/b.git"))
        assertEquals(null, own())
    }

    @Test
    fun `a host's list names its reviews its own way, keys and words`() {
        val gitlab = object : ReviewHost by listing("me/shop") {
            override fun openPullRequests() = OpenReviews(listOf(PullRequest(5, "t", "feat", "abc", "main", Person("a", "A"))))
        }
        val listing = ReviewTargets(work, { Pick(gitlab, unit = ReviewUnit.MR) }, held = { _, _, _ -> emptyList() }).list()
        assertEquals(listOf("mr-5", "!5 t", "merge request"), listing.targets.single().target.let { listOf(it.key, it.label, listing.unit.noun) })
        // signed out, the branches stand in, still in the words of origin's kind of host
        assertEquals("merge request", ReviewTargets(work, { Pick(null, unit = ReviewUnit.MR) }, held = { _, _, _ -> emptyList() }).list().unit.noun)
    }

    @Test
    fun `a review on origin's own PR is refused once origin names another repository, never sent there`() {
        val one = object : ReviewHost by listing("me/shop") { override fun openPullRequests() = OpenReviews(listOf(PullRequest(7, "t", "feat", "abc", "main", Person("a", "A")))) }
        val listed = ReviewTargets(work, { Pick(one) }, held = { _, _, _ -> emptyList() }).list().targets.single().target
        assertEquals("origin's own PR keeps origin's path when listed", null to "me/shop", listed.repo to listed.origin)
        assertEquals("me/shop", ReviewHosts.onRepositoryOf(work, listing("acme/shop"), listed).repository)
        git(work.root, "remote", "set-url", "origin", "git@fakehost:acme/shop") // `gh repo fork --remote`, the other way round
        val e = assertThrows(CliException::class.java) { ReviewHosts.onRepositoryOf(work, listing("acme/shop"), listed) }
        assertEquals("This review is on me/shop, but `origin` now names acme/shop: point `origin` back to me/shop, or exit the review", e.message)
        assertFalse("nothing was sent", e.timedOut)
        val fetch = assertThrows(CliException::class.java) { ReviewSession(work) { ReviewHosts.onRepositoryOf(work, listing("acme/shop"), it) }.load(listed) }
        assertEquals("nor is its head fetched from the repository origin names now", e.message, fetch.message)
        assertEquals("its stack notes stay on the repository it was listed on", "me/shop", ReviewHosts.repositoryOf(work, listed))
        val saved = ReviewTarget.forPr(7, "t", "feat", "origin/main", unit = ReviewUnit.PR) // saved before origin was kept: follows origin, as it did
        assertEquals("acme/shop", ReviewHosts.onRepositoryOf(work, listing("me/shop"), saved).repository)
        assertEquals("another repository's PR keeps no origin", null, ReviewTarget.forPr(7, "t", "feat", "main", "acme/shop", "github.com", "me/shop", unit = ReviewUnit.PR).origin)
    }

    @Test
    fun `offline, a review reads the stack the last list saw only when that list was of its repository`() {
        fun pr(n: Int, commits: List<String>) = PullRequest(n, "t", "b$n", commits.last(), "main", Person("a", "A"), commits = commits)
        StackStore(work).observe(listOf(pr(6, listOf("a")), pr(7, listOf("a", "b"))), "acme/shop") // the parent's #7 sits on its #6
        val offline = ReviewSession(work) { throw CliException("Can't reach github.com") }
        assertEquals(StackParent(6), offline.current(target).second)
        val mine = ReviewTarget.forPr(7, "t", "feat", "origin/main", unit = ReviewUnit.PR) // origin's #7 is another PR
        assertEquals(null, offline.current(mine).second)
    }

    @Test
    fun `a re-scope whose stack notes can't be written keeps the host's base and the parent it worked out`() {
        fun pr(n: Int, commits: List<String>, base: String) = PullRequest(n, "t", "b$n", commits.last(), base, Person("a", "A"), commits = commits)
        Files.writeString(work.gitDir.resolve("review-lens"), "") // a file where the notes' folder goes: every write fails
        // the parent merged: the host moved #7 onto release
        val answered = ReviewSession(work) { object : ReviewHost by host { override fun openPullRequests() = OpenReviews(listOf(pr(6, listOf("a"), "main"), pr(7, listOf("a", "b"), "release"))) } }
        val (now, parent) = answered.current(target)
        assertEquals("release" to StackParent(6), now.baseBranch to parent)
    }

    /**
     * Every combination of the order's inputs (spec/README.md, Forks), from the real functions: what gh would list, the
     * fork lookup (a fork, one whose parent can't be read, not a fork, no answer) and your pick, to the listed repository,
     * its header and what its switch offers (greyed rows in brackets, gh's default starred).
     */
    @Test
    fun `the listed repository, its header and its switch for every pick, gh choice and fork lookup`() {
        val ghs = listOf("origin" to (GitHubRepo("me", "shop") to false), "marker on origin" to (GitHubRepo("me", "shop") to true),
            "upstream parent" to (GitHubRepo("acme", "shop") to true), "third" to (GitHubRepo("up", "shop") to true))
        val lookups = listOf("fork" to Result.success(Fork("me/shop", "acme/shop")), "unread" to Result.success(Fork("me/shop", null)),
            "none" to Result.success(null), "failed" to Result.failure(CliException("GitHub didn't answer in 5 s", timedOut = true)))
        val table = buildList {
            for ((g, gc) in ghs) for ((l, looked) in lookups) for (pick in listOf(null, "me/shop", "Acme/Shop", "else/where")) {
                val (repo, switch) = GitHubKind.listedOf(gc.first, gc.second, looked, pick, "me/shop")
                val rows = switchRows(switch, repo.path)
                val header = repoLineText(switch.fork, repo.path).takeIf { rows.isNotEmpty() }
                add("gh=$g lookup=$l pick=$pick -> ${repo.path} | $header | ${rows.joinToString { r -> (if (r.enabled) r.name else "[${r.name}]") + if (r.forgets) "*" else "" }}")
            }
        }
        // every row checked by hand against spec/README.md, Forks
        assertEquals(listOf(
            // gh lists origin: the parent, or your pick of the two; no lookup answer: what is listed (your pick as it is) greyed, until it answers
            "gh=origin lookup=fork pick=null -> acme/shop | Pull requests on the parent of this fork | acme/shop, me/shop",
            "gh=origin lookup=fork pick=me/shop -> me/shop | Pull requests on this fork | acme/shop, me/shop",
            "gh=origin lookup=fork pick=Acme/Shop -> acme/shop | Pull requests on the parent of this fork | acme/shop, me/shop",
            "gh=origin lookup=fork pick=else/where -> acme/shop | Pull requests on the parent of this fork | acme/shop, me/shop",
            "gh=origin lookup=unread pick=null -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop",
            "gh=origin lookup=unread pick=me/shop -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop",
            "gh=origin lookup=unread pick=Acme/Shop -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop",
            "gh=origin lookup=unread pick=else/where -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop",
            "gh=origin lookup=none pick=null -> me/shop | null | ",
            "gh=origin lookup=none pick=me/shop -> me/shop | null | ",
            "gh=origin lookup=none pick=Acme/Shop -> me/shop | null | ",
            "gh=origin lookup=none pick=else/where -> me/shop | null | ",
            "gh=origin lookup=failed pick=null -> me/shop | Pull requests from | [me/shop]",
            "gh=origin lookup=failed pick=me/shop -> me/shop | Pull requests from | [me/shop]",
            "gh=origin lookup=failed pick=Acme/Shop -> Acme/Shop | Pull requests from | [Acme/Shop]",
            "gh=origin lookup=failed pick=else/where -> else/where | Pull requests from | [else/where]",
            // a set-default naming origin keeps origin listed, under the header, so the switch reaches the parent (#8)
            "gh=marker on origin lookup=fork pick=null -> me/shop | Pull requests on this fork | acme/shop, me/shop",
            "gh=marker on origin lookup=fork pick=me/shop -> me/shop | Pull requests on this fork | acme/shop, me/shop",
            "gh=marker on origin lookup=fork pick=Acme/Shop -> acme/shop | Pull requests on the parent of this fork | acme/shop, me/shop",
            "gh=marker on origin lookup=fork pick=else/where -> me/shop | Pull requests on this fork | acme/shop, me/shop",
            "gh=marker on origin lookup=unread pick=null -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop",
            "gh=marker on origin lookup=unread pick=me/shop -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop",
            "gh=marker on origin lookup=unread pick=Acme/Shop -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop",
            "gh=marker on origin lookup=unread pick=else/where -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop",
            "gh=marker on origin lookup=none pick=null -> me/shop | null | ",
            "gh=marker on origin lookup=none pick=me/shop -> me/shop | null | ",
            "gh=marker on origin lookup=none pick=Acme/Shop -> me/shop | null | ",
            "gh=marker on origin lookup=none pick=else/where -> me/shop | null | ",
            "gh=marker on origin lookup=failed pick=null -> me/shop | Pull requests from | [me/shop]",
            "gh=marker on origin lookup=failed pick=me/shop -> me/shop | Pull requests from | [me/shop]",
            "gh=marker on origin lookup=failed pick=Acme/Shop -> Acme/Shop | Pull requests from | [Acme/Shop]",
            "gh=marker on origin lookup=failed pick=else/where -> else/where | Pull requests from | [else/where]",
            // an upstream naming the parent: gh's choice, offered as gh's default only where the parent isn't confirmed
            "gh=upstream parent lookup=fork pick=null -> acme/shop | Pull requests on the parent of this fork | acme/shop, me/shop",
            "gh=upstream parent lookup=fork pick=me/shop -> me/shop | Pull requests on this fork | acme/shop, me/shop",
            "gh=upstream parent lookup=fork pick=Acme/Shop -> acme/shop | Pull requests on the parent of this fork | acme/shop, me/shop",
            "gh=upstream parent lookup=fork pick=else/where -> acme/shop | Pull requests on the parent of this fork | acme/shop, me/shop",
            "gh=upstream parent lookup=unread pick=null -> acme/shop | Pull requests from | [Its parent], me/shop, acme/shop*",
            "gh=upstream parent lookup=unread pick=me/shop -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop, acme/shop*",
            "gh=upstream parent lookup=unread pick=Acme/Shop -> acme/shop | Pull requests from | [Its parent], me/shop, acme/shop*",
            "gh=upstream parent lookup=unread pick=else/where -> acme/shop | Pull requests from | [Its parent], me/shop, acme/shop*",
            "gh=upstream parent lookup=none pick=null -> acme/shop | null | ",
            "gh=upstream parent lookup=none pick=me/shop -> me/shop | null | ",
            "gh=upstream parent lookup=none pick=Acme/Shop -> acme/shop | null | ",
            "gh=upstream parent lookup=none pick=else/where -> acme/shop | null | ",
            "gh=upstream parent lookup=failed pick=null -> acme/shop | Pull requests from | [acme/shop]",
            "gh=upstream parent lookup=failed pick=me/shop -> me/shop | Pull requests from | [me/shop], acme/shop*",
            "gh=upstream parent lookup=failed pick=Acme/Shop -> Acme/Shop | Pull requests from | [Acme/Shop]",
            "gh=upstream parent lookup=failed pick=else/where -> else/where | Pull requests from | [else/where], acme/shop*",
            // gh's choice of a third repository: offered beside the two, ticked when listed, and forgetting your pick
            "gh=third lookup=fork pick=null -> up/shop | Pull requests from | acme/shop, me/shop, up/shop*",
            "gh=third lookup=fork pick=me/shop -> me/shop | Pull requests on this fork | acme/shop, me/shop, up/shop*",
            "gh=third lookup=fork pick=Acme/Shop -> acme/shop | Pull requests on the parent of this fork | acme/shop, me/shop, up/shop*",
            "gh=third lookup=fork pick=else/where -> up/shop | Pull requests from | acme/shop, me/shop, up/shop*",
            "gh=third lookup=unread pick=null -> up/shop | Pull requests from | [Its parent], me/shop, up/shop*",
            "gh=third lookup=unread pick=me/shop -> me/shop | Pull requests on this fork · its parent can't be read | [Its parent], me/shop, up/shop*",
            "gh=third lookup=unread pick=Acme/Shop -> up/shop | Pull requests from | [Its parent], me/shop, up/shop*",
            "gh=third lookup=unread pick=else/where -> up/shop | Pull requests from | [Its parent], me/shop, up/shop*",
            "gh=third lookup=none pick=null -> up/shop | null | ",
            "gh=third lookup=none pick=me/shop -> me/shop | null | ",
            "gh=third lookup=none pick=Acme/Shop -> up/shop | null | ",
            "gh=third lookup=none pick=else/where -> up/shop | null | ",
            "gh=third lookup=failed pick=null -> up/shop | Pull requests from | [up/shop]",
            "gh=third lookup=failed pick=me/shop -> me/shop | Pull requests from | [me/shop], up/shop*",
            "gh=third lookup=failed pick=Acme/Shop -> Acme/Shop | Pull requests from | [Acme/Shop], up/shop*",
            "gh=third lookup=failed pick=else/where -> else/where | Pull requests from | [else/where], up/shop*",
        ), table)
    }

    /** Every answer the lookup can give: only a final one (a parent, not a fork) is kept, the rest asked at the next list. */
    @Test
    fun `a fork lookup keeps only a final answer, per account`() {
        val fork = Fork("me/shop", "acme/shop")
        val answers = listOf<Pair<String, () -> Fork?>>(
            "parent" to { fork }, "not a fork" to { null }, "parent unreadable" to { Fork("me/shop", null) },
            "NOT_FOUND" to { throw CliException("Could not resolve to a Repository") }, "401" to { throw CliException("Bad credentials") },
            "offline" to { throw CliException("Can't reach github.com") }, "5xx" to { throw CliException("GitHub didn't finish answering (502)", timedOut = true) },
            "hung" to { throw CliException("GitHub didn't answer in 5 s", timedOut = true) },
        )
        val table = answers.map { (name, answer) ->
            var asked = 0
            val first = GitHubKind.forkOf("t/$name") { asked++; answer() }.getOrNull()
            GitHubKind.forkOf("t/$name") { asked++; fork }
            "$name -> ${first?.parent ?: first?.let { "unread" }} | ${if (asked == 1) "kept" else "asked again"}"
        }
        assertEquals(listOf(
            "parent -> acme/shop | kept", "not a fork -> null | kept", "parent unreadable -> unread | asked again",
            "NOT_FOUND -> null | asked again", "401 -> null | asked again", "offline -> null | asked again",
            "5xx -> null | asked again", "hung -> null | asked again",
        ), table)
    }

    @Test
    fun `gh chose the list when a marker names any repository or a remote ranks above origin`() {
        val origin = Remote("origin", "git@github.com:me/shop.git")
        val upstream = Remote("upstream", "git@github.com:acme/shop.git")
        assertEquals(false, GitHubKind.ghChose(listOf(origin), GitHubRepo("Me", "Shop"), "me/shop")) // origin only: gh lists origin itself
        assertEquals(true, GitHubKind.ghChose(listOf(origin, upstream), GitHubRepo("acme", "shop"), "me/shop")) // an upstream, as gh lists
        assertEquals("a marker naming origin keeps origin", true, GitHubKind.ghChose(listOf(origin.copy(resolved = "base")), GitHubRepo("me", "shop"), "me/shop"))
    }

    @Test
    fun `gh's choice of a third repository is offered in gh's words`() {
        val (repo, switch) = GitHubKind.listedOf(GitHubRepo("up", "shop"), true, Result.success(Fork("me/shop", "acme/shop")), null, "me/shop")
        assertEquals("up/shop | gh's default (gh repo set-default) | gh's default", switchRows(switch, repo.path).single { it.forgets }.let { "${it.repo} | ${it.note} | ${it.default?.name}" })
    }

    @Test
    fun `the header names the listed repository, and the pick is kept for the checkout`() {
        assertEquals("Pull requests on the parent of this fork", repoLineText(Fork("me/shop", "acme/shop"), "Acme/Shop"))
        assertEquals("Pull requests on this fork", repoLineText(Fork("me/shop", "acme/shop"), "me/shop"))
        assertEquals("Pull requests on this fork · its parent can't be read", repoLineText(Fork("me/shop", null), "me/shop"))
        assertEquals("gh's choice of a third repository: named, not claimed, the switch there", "Pull requests from", repoLineText(Fork("me/shop", null), "up/shop"))
        assertEquals("branches stand in: no claim on them, the switch stays", "Pull requests from", repoLineText(Fork("me/shop", "acme/shop"), "acme/shop", branchesOnly = true))
        assertEquals(null, ListedPick(work).repo())
        ListedPick(work).pick("me/shop")
        assertEquals("me/shop", ListedPick(work).repo())
        val listing = ReviewTargets(work, { Pick(host, switch = Switch(Fork("me/shop", "acme/shop"))) }, held = { _, _, _ -> emptyList() }).list()
        assertEquals(Fork("me/shop", "acme/shop") to "acme/shop", listing.switch.fork to listing.listed)
        ListedPick(work).pick(null)
        assertEquals("gh's default forgets the pick", null, ListedPick(work).repo())
    }

    @Test
    fun `a restored review whose repository is no longer listed keeps what it saved`() {
        val elsewhere = ReviewSession(work) { t -> ReviewHosts.onRepositoryOf(work, listing("me/shop"), t) }
        assertEquals(target, elsewhere.current(target).first)
    }
}
