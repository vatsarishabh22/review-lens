package io.github.vatsarishabh22.reviewlens

import com.sun.net.httpserver.HttpServer
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.host.github.GitHubApi
import io.github.vatsarishabh22.reviewlens.host.github.GitHubRepositories
import io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabApi
import io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabRepositories
import io.github.vatsarishabh22.reviewlens.services.ReviewTargets
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path

/** Connecting a project with no remote (spec/gitlab.md, Setting up a project, No remote): what each host finds, and the one write to git's settings. */
class ConnectTest {
    private val top = Files.createTempDirectory("rl-connect").toRealPath()
    private val dir = Files.createDirectory(top.resolve("invoices")).also { sh(it, "init", "-q", "-b", "main") }
    private val git = GitClient(dir)
    private val servers = mutableListOf<HttpServer>()
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()

    @After fun clean() { servers.forEach { it.stop(0) }; ReviewHosts.headFor(git, null); ReviewHosts.picked.remove(git.root); top.toFile().deleteRecursively() }

    private fun sh(at: Path, vararg args: String): String {
        val p = ProcessBuilder("git", "-c", "user.name=t", "-c", "user.email=t@t", *args).directory(at.toFile()).redirectErrorStream(true).start()
        val out = p.inputStream.readAllBytes().decodeToString().trim(); check(p.waitFor() == 0) { "$args: $out" }; return out
    }
    private fun commit(at: Path, name: String): String { Files.writeString(at.resolve(name), name); sh(at, "add", name); sh(at, "commit", "-qm", name); return sh(at, "rev-parse", "HEAD") }
    private fun settings() = Files.readString(dir.resolve(".git/config"))

    /** A host answering each path as [answers] says, any other 404. */
    private fun serve(vararg answers: Pair<String, Pair<Int, String>>): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { servers += it }
        s.createContext("/") { x ->
            val path = x.requestURI.toString(); asked += path
            val (status, body) = answers.toMap()[path] ?: (404 to """{"message":"Not Found"}""")
            body.toByteArray().let { x.sendResponseHeaders(status, it.size.toLong()); x.responseBody.write(it) }; x.close()
        }
        s.start(); return "http://127.0.0.1:${s.address.port}"
    }
    private fun github(vararg a: Pair<String, Pair<Int, String>>) = GitHubRepositories(GitHubApi("github.com", "t", rest = serve(*a), http = HttpClient.newHttpClient()))
    private fun gitlab(vararg a: Pair<String, Pair<Int, String>>) = GitLabRepositories(GitLabApi("gitlab.com", "t", root = serve(*a.map { (p, x) -> "/api/v4/$p" to x }.toTypedArray()), http = HttpClient.newHttpClient()))
    private fun why(run: () -> Unit) = assertThrows(CliException::class.java, run).message

    private val hub = """{"full_name":"acme/invoices","ssh_url":"git@github.com:acme/invoices.git"}"""
    private val lab = """{"path_with_namespace":"acme/team/invoices","ssh_url_to_repo":"git@gitlab.com:acme/team/invoices.git","empty_repo":false}"""
    private val onHub = RemoteRepository("acme/invoices", "git@github.com:acme/invoices.git")
    private val onLab = RemoteRepository("acme/team/invoices", "git@gitlab.com:acme/team/invoices.git")

    @Test
    fun `each host lists what the account can open, and whose account it is`() {
        val me = "/user" to (200 to """{"login":"tom-b"}"""); val list = "/user/repos?sort=pushed&per_page=100"
        assertEquals(Repositories("tom-b", listOf(onHub)), github(me, list to (200 to "[$hub]")).recent())
        assertEquals(Repositories("tom-b", listOf(onLab)), gitlab("user" to (200 to """{"username":"tom-b"}"""), "projects?membership=true&order_by=last_activity_at&per_page=100&simple=true" to (200 to "[$lab]")).recent())
        assertEquals("one with no SSH", listOf(RemoteRepository("a/b", null)), github(me, list to (200 to """[{"full_name":"a/b","ssh_url":null}]""")).recent().all)
        assertEquals("github.com didn't say whose account this is", why { github("/user" to (200 to "{}"), list to (200 to "[]")).recent() })
    }

    @Test
    fun `a pasted page's address finds its repository, and one the account can't see is said`() {
        val h = github("/user" to (200 to """{"login":"tom-b"}"""), "/repos/acme/invoices" to (200 to hub))
        assertEquals(listOf(onHub, onHub), listOf("acme/invoices", "acme/invoices/pull/7").map { h.at(it).all.single() })
        assertEquals("tom-b can't see acme/other on github.com, or there is no such repository", why { h.at("acme/other") }); assertEquals("so there is none of that name", null, h.namesake("acme", "other"))
        val l = gitlab("user" to (200 to """{"username":"tom-b"}"""), "projects/acme%2Fteam%2Finvoices" to (200 to lab))
        assertEquals(listOf(onLab, onLab), listOf("acme/team/invoices", "acme/team/invoices/-/merge_requests/7").map { l.at(it).all.single() })
        assertEquals("tom-b can't see acme/other on gitlab.com, or there is no such repository", why { l.at("acme/other") })
    }

    @Test
    fun `other code is told by the project's first commits, never by a call that failed`() {
        val commit = "/repos/acme/invoices/git/commits"; val here = "/repos/acme/invoices" to (200 to hub)
        assertEquals("one of two first commits is enough", true, github(here, "$commit/b" to (200 to "{}")).takes(onHub, listOf("a", "b")))
        assertEquals(false, github(here).takes(onHub, listOf("a", "b")))
        assertEquals("nothing in it yet", true, github("$commit/a" to (409 to """{"message":"Git Repository is empty."}""")).takes(onHub, listOf("a")))
        assertEquals("gone since", "acme/invoices isn't on github.com any more, or your account can't see it now", why { github().takes(onHub, listOf("a")) })
        assertEquals("broke", why { github("$commit/a" to (403 to """{"message":"broke"}""")).takes(onHub, listOf("a")) })
        val c = "projects/acme%2Fteam%2Finvoices"
        assertEquals(true, gitlab("$c/repository/commits/b" to (200 to "{}")).takes(onLab, listOf("a", "b")))
        assertEquals(false, gitlab(c to (200 to lab)).takes(onLab, listOf("a")))
        assertEquals("gone since", "acme/team/invoices isn't on gitlab.com any more, or your account can't see it now", why { gitlab().takes(onLab, listOf("a")) })
        assertEquals("nothing in it yet", true, gitlab(c to (200 to lab.replace("false", "true"))).takes(onLab, listOf("a")))
        assertEquals("broke", why { gitlab("$c/repository/commits/a" to (403 to """{"message":"broke"}""")).takes(onLab, listOf("a")) })
    }

    @Test
    fun `the project's first commits are every branch's, not a stash's nor a review's`() {
        assertEquals("before a first commit", emptyList<String>(), git.roots())
        val main = commit(dir, "a"); sh(dir, "checkout", "-q", "--orphan", "pages"); val pages = commit(dir, "p")
        Files.writeString(dir.resolve("new"), "x"); sh(dir, "stash", "-q", "-u")
        sh(dir, "update-ref", "refs/review-lens/7", sh(dir, "commit-tree", "-m", "foreign", sh(dir, "write-tree")))
        assertEquals(setOf(main, pages), git.roots().toSet())
        sh(dir, "checkout", "-q", "--detach"); assertEquals(setOf(main, pages), git.roots().toSet())
    }

    @Test
    fun `a pasted SSH address is how the repository is reached, before the host's own`() {
        val found = object : RepositoryFinder by finder(null) { override fun at(path: String) = Repositories("tom-b", listOf(onLab)) }
        fun ssh(to: Destination) = ReviewTargets(git, { Pick(null, finder = found, unlinked = Unlinked("invoices", emptyList(), to), server = to.server) }, { _, _, _ -> }, { _, _, _ -> emptyList() }).list().unlinked!!.found!!.all.single().ssh
        assertEquals("git@gitlab-work:acme/team/invoices.git", ssh(Destination("gitlab.com", "acme/team/invoices", "git@gitlab-work:acme/team/invoices.git")))
        assertEquals(onLab.ssh, ssh(Destination("gitlab.com", "acme/team/invoices")))
    }

    @Test
    fun `each host's page for a new repository is its own, with what it takes filled in`() {
        fun page(k: HostKind, server: String, name: String) = k.newRepository(server, name)
        assertEquals(NewPage("https://github.com/new?name=my-app-co&visibility=private", "my-app-co"), page(io.github.vatsarishabh22.reviewlens.host.github.GitHubKind, "github.com", "my app&co"))
        assertEquals(NewPage("https://gitlab.com/projects/new#blank_project", null), page(io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind, "gitlab.com", "invoices"))
        assertEquals("called as its page has it, else as the folder", listOf("my-app", "my app"), listOf(NewPage("", "my-app"), null).map { Unlinked("my app", emptyList(), new = it).name })
        ReviewHosts.headFor(git, Destination("bitbucket.org", "acme/invoices"))
        assertEquals("none known, none offered", null, ReviewHosts.forList(git).unlinked!!.new)
    }

    @Test
    fun `empty is each host's own answer, never a call that failed`() {
        val at = "/repos/acme/invoices/commits?per_page=1"
        assertEquals(listOf(true, false), listOf(409 to """{"message":"Git Repository is empty."}""", 200 to "[{}]").map { github(at to it).isEmpty(onHub) })
        assertEquals("broke", why { github(at to (403 to """{"message":"broke"}""")).isEmpty(onHub) })
        val c = "projects/acme%2Fteam%2Finvoices"
        assertEquals(listOf(true, false), listOf(lab.replace("false", "true"), lab).map { gitlab(c to (200 to it)).isEmpty(onLab) })
        assertEquals("broke", why { gitlab(c to (403 to """{"message":"broke"}""")).isEmpty(onLab) })
    }

    @Test
    fun `the new repository is one that wasn't there, the project's namesake before another`() {
        fun new(vararg now: String) = object : RepositoryFinder by finder(null) {
            override fun recent() = Repositories("zoe", now.map { RemoteRepository(it, null) }); override fun isEmpty(repository: RemoteRepository) = if ("shut" in repository.path) throw CliException("no answer") else "full" !in repository.path
        }.created(Making(setOf("zoe/notes")), "invoices", viewer = null)?.let { "${it.repository.path} ${it.empty}" }
        assertEquals(null, new("zoe/notes")); assertEquals(null, new())
        assertEquals("another name", "zoe/billing true", new("zoe/billing", "zoe/notes"))
        assertEquals("zoe/Invoices true", new("zoe/billing", "zoe/Invoices", "zoe/notes"))
        assertEquals("a README in it", "zoe/full false", new("zoe/full", "zoe/notes"))
        assertEquals("an empty one before the namesake with a README", "zoe/billing true", new("zoe/full", "acme/full/invoices", "zoe/billing", "zoe/notes"))
        assertEquals("one that can't be asked hides none", "zoe/billing true", new("acme/shut", "zoe/billing")); assertEquals("no answer", why { new("acme/shut") })
        assertEquals("the namesake of two with files", "acme/full/invoices false", new("zoe/full", "acme/full/invoices"))
    }

    @Test
    fun `where the page fills the name in, the new repository is asked for by it before the list, which shows it late`() {
        fun new(named: String?, vararg listed: String, known: String = "zoe/notes", refused: String = "", missing: Int? = 404): String {
            val calls = mutableListOf<String>()
            val f = object : RepositoryFinder by finder(null) {
                override fun recent() = Repositories("zoe", listed.map { RemoteRepository(it, null) }).also { calls += "list" }
                override fun at(path: String) = Repositories("zoe", listOf(RemoteRepository(named ?: throw CliException("can't see it", status = missing), null))).also { calls += path }
                override fun isEmpty(repository: RemoteRepository) = repository.path !in setOf("zoe/Invoices", "zoe/full")
            }
            return f.created(Making(setOf(known), setOf(refused)), "invoices", "zoe")?.let { "${it.repository.path} ${it.empty} $calls" } ?: "none $calls"
        }
        assertEquals("the list isn't asked", "zoe/invoices true [zoe/invoices]", new("zoe/invoices"))
        assertEquals("another name", "zoe/billing true [list]", new(null, "zoe/billing", "zoe/notes")); assertEquals("none [list]", new(null, "zoe/notes"))
        assertEquals("no answer isn't none", "can't see it", why { new(null, "zoe/notes", missing = 500) })
        assertEquals("renamed since: it answers to its old name", "none [zoe/invoices, list]", new("zoe/old", "zoe/notes"))
        assertEquals("there before", "none [zoe/invoices, list]", new("zoe/invoices", "zoe/invoices", known = "zoe/invoices"))
        assertEquals("a README in it, not listed yet", "zoe/Invoices false [zoe/invoices, list]", new("zoe/Invoices", "zoe/notes"))
        assertEquals("refused, and nothing else", "none [zoe/invoices, list]", new("zoe/Invoices", "zoe/notes", refused = "zoe/Invoices"))
        assertEquals("refused, and another with files", "zoe/full false [zoe/invoices, list]", new("zoe/Invoices", "zoe/full", refused = "zoe/Invoices"))
        assertEquals("refused, made again empty", "zoe/invoices true [zoe/invoices]", new("zoe/invoices", refused = "zoe/invoices"))
        assertEquals("a README in it, and an empty one", "zoe/billing true [zoe/invoices, list]", new("zoe/Invoices", "zoe/Invoices", "zoe/billing"))
    }

    @Test
    fun `a namesake the list hasn't yet is among your repositories, asked for only where the page fills its name in`() {
        val calls = mutableListOf<String>()
        fun list(filled: Boolean, vararg listed: String): String {
            calls.clear()
            val f = object : RepositoryFinder by finder(null) {
                override fun recent() = Repositories("zoe", listed.map { RemoteRepository(it, null) }); override fun at(path: String) = Repositories("zoe", listOf(RemoteRepository(path, null))).also { calls += path }
            }
            val u = Unlinked("my invoices", emptyList(), Destination("github.com"), new = NewPage("", "my-invoices".takeIf { filled }))
            return "${ReviewTargets(git, { Pick(null, finder = f, unlinked = u, server = "github.com") }, { _, _, _ -> }, { _, _, _ -> emptyList() }).list().unlinked!!.found!!.all.map { it.path }} $calls"
        }
        assertEquals("[zoe/notes, zoe/my-invoices] [zoe/my-invoices]", list(true, "zoe/notes")); assertEquals("[zoe/notes] []", list(false, "zoe/notes"))
        assertEquals("yours is listed", "[zoe/My-invoices] []", list(true, "zoe/My-invoices"))
        assertEquals("a team's isn't yours", "[acme/my-invoices, zoe/my-invoices] [zoe/my-invoices]", list(true, "acme/my-invoices"))
    }

    @Test
    fun `before a first upload there is a commit to make, or the main branch to go to`() {
        sh(dir, "config", "init.defaultBranch", "") // the computer's own setting stays out of it: Git for Windows comes with master
        assertEquals("nothing committed", FirstUpload(false, "main", "main"), git.firstUpload())
        val tree = sh(dir, "hash-object", "-t", "tree", "-w", "/dev/null"); sh(dir, "update-ref", "refs/remotes/backup/main", sh(dir, "commit-tree", "-m", "x", tree))
        assertEquals("what another remote has is no commit of yours", FirstUpload(false, "main", "main"), git.firstUpload("origin"))
        sh(dir, "symbolic-ref", "HEAD", "refs/heads/work"); assertEquals("nor on a branch of any name", FirstUpload(false, "work", "work"), git.firstUpload())
        commit(dir, "a"); assertEquals("the only branch is the main one", FirstUpload(true, "work", "work"), git.firstUpload())
        sh(dir, "branch", "master"); assertEquals(FirstUpload(true, "work", "master"), git.firstUpload())
        sh(dir, "branch", "main"); assertEquals(FirstUpload(true, "work", "main"), git.firstUpload())
        sh(dir, "branch", "trunk"); sh(dir, "config", "init.defaultBranch", "trunk"); assertEquals("git's own setting first", FirstUpload(true, "work", "trunk"), git.firstUpload())
        sh(dir, "checkout", "-q", "--detach"); assertEquals("on none", FirstUpload(true, null, "trunk"), git.firstUpload())
        val other = top.resolve("other"); sh(dir, "worktree", "add", "-q", "$other", "trunk"); assertEquals("open in another folder", FirstUpload(true, null, "trunk", "$other"), git.firstUpload())
        assertEquals("nothing of it from that folder", FirstUpload(true, "trunk", "trunk"), GitClient(other).firstUpload()); other.toFile().deleteRecursively(); assertEquals("a folder that is gone is nowhere to go", null, git.firstUpload()!!.mainAt); sh(dir, "worktree", "prune")
        val odd = Files.createDirectory(top.resolve("odd")).also { sh(it, "init", "-q", "-b", "work"); commit(it, "a"); sh(it, "checkout", "-q", "--detach") }
        assertEquals("one that is there, never a usual name that isn't", "work", GitClient(odd).firstUpload()!!.main)
        sh(dir, "remote", "add", "origin", "https://gitlab.com/acme/invoices.git"); sh(dir, "update-ref", "refs/remotes/backup/main", "HEAD")
        assertEquals("another remote's", FirstUpload(true, null, "trunk"), git.firstUpload("origin"))
        sh(dir, "update-ref", "refs/remotes/origin/main", "HEAD"); assertEquals("uploaded", null, git.firstUpload("origin"))
    }

    @Test
    fun `a folder is in a repository from any depth, and one that isn't says so`() {
        val holds = Files.createDirectories(top.resolve("holds/api")).also { sh(it, "init", "-q") }.parent; assertEquals("one that holds repositories", true, GitClient.isNear("$holds"))
        val deep = Files.createDirectories(dir.resolve("src/app")); val bare = Files.createDirectory(top.resolve("plain"))
        assertEquals(listOf(true, true, false), listOf(dir, deep, bare).map { GitClient.isNear(it.toString()) })
    }

    @Test
    fun `only an empty list of this project's own repository asks whether it is empty`() {
        sh(dir, "remote", "add", "origin", "https://github.com/acme/invoices.git"); commit(dir, "a"); var asks = 0; var done = false
        fun upload(at: String = "acme/invoices", open: List<PullRequest> = emptyList(), empty: () -> Boolean = { true }): FirstUpload? {
            asks = 0; val none = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, _, _ -> null } as ReviewHost
            val host = object : ReviewHost by none { override val name = "GitHub"; override val server = "github.com"; override val repository = at; override val refused = false
                override fun openPullRequests() = OpenReviews(open, viewer = "zoe"); override fun isEmpty(): Boolean { asks++; return empty() } }
            return ReviewTargets(git, { Pick(host) }, { _, _, _ -> }, { _, _, _ -> emptyList() }).list().also { done = it.uploaded }.upload
        }
        assertEquals(FirstUpload(true, "main", "main") to 1, upload() to asks)
        assertEquals("case aside", 1, upload("Acme/Invoices").let { asks })
        assertEquals("not empty", null to 1, upload { false } to asks)
        assertEquals("no answer is no card", null to 1, upload { throw CliException("offline") } to asks); assertEquals("nor said to be done", false, done)
        assertEquals("a fork's parent is not where a push goes", null to 0, upload("up/invoices") to asks)
        assertEquals("a review is open", null to 0, upload(open = listOf(PullRequest(5, "t", "o", "h", "main", Person("tom", "Tom")))) to asks)
        sh(dir, "update-ref", "refs/remotes/origin/main", "HEAD"); assertEquals("uploaded from here", null to 0, upload() to asks); assertEquals(true, done); upload("up/invoices"); assertEquals("another repository", false, done)
    }

    @Test
    fun `a git that can't be read leaves the empty list, never a failed one nor a done upload`() {
        sh(dir, "remote", "add", "origin", "https://github.com/acme/invoices.git"); commit(dir, "a"); sh(dir, "config", "branch.sort", "nosuch") // git lists no branch then
        val none = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, _, _ -> null } as ReviewHost
        val host = object : ReviewHost by none { override val name = "GitHub"; override val server = "github.com"; override val repository = "acme/invoices"; override val refused = false
            override fun openPullRequests() = OpenReviews(emptyList(), viewer = "zoe"); override fun isEmpty() = true }
        val l = ReviewTargets(git, { Pick(host) }, { _, _, _ -> }, { _, _, _ -> emptyList() }).list()
        assertEquals("false null false", "${l.branchesOnly} ${l.upload} ${l.uploaded}")
    }

    /** A finder whose repository holds [has], or is empty for null. */
    private fun finder(has: String?) = object : RepositoryFinder {
        override fun recent() = error("not asked"); override fun at(path: String) = error("not asked")
        override fun takes(repository: RemoteRepository, commits: List<String>) = has == null || has in commits
        override fun isEmpty(repository: RemoteRepository) = has == null
    }

    @Test
    fun `the address is the one git opens, and a repository with other code gets none`() {
        val web = "https://gitlab.com/acme/team/invoices.git"
        fun at(f: RepositoryFinder, r: RemoteRepository = onLab) = ReviewHosts.addressOf(git, "gitlab.com", r, f)
        sh(dir, "config", "core.sshCommand", "false") // no key: nothing leaves the machine
        assertEquals("no commit yet, nothing to compare", web, at(finder("none")))
        val first = commit(dir, "a")
        assertEquals("other code", null, at(finder("another")))
        assertEquals("SSH doesn't open", web, at(finder(first)))
        val copy = top.resolve("copy.git"); sh(top, "clone", "-q", "--bare", "$dir", "$copy")
        sh(dir, "config", "url.$copy.insteadOf", onLab.ssh!!) // as if a key opened it
        val before = settings()
        assertEquals("SSH opens", onLab.ssh, at(finder(first)))
        assertEquals("no SSH there", web, at(finder(first), onLab.copy(ssh = null)))
        sh(dir, "config", "url.$copy.insteadOf", "git@ssh.elsewhere.test:acme/x.git"); val other = settings()
        assertEquals("an SSH address on another server is never used", web, at(finder(first), onLab.copy(ssh = "git@ssh.elsewhere.test:acme/x.git")))
        assertEquals("nothing is written before Connect", other, settings()); assertEquals(false, "remote" in before)
    }

    @Test
    fun `Connect adds one link and changes nothing else`() {
        val before = settings(); ReviewHosts.headFor(git, Destination("gitlab.com"))
        assertEquals("You chose another place meanwhile, so nothing was changed", why { ReviewHosts.connect(git, "https://github.com/acme/invoices.git", Destination("github.com")) }); assertEquals(before, settings())
        ReviewHosts.connect(git, "https://gitlab.com/acme/invoices.git", Destination("gitlab.com"))
        assertEquals(before + "[remote \"origin\"]\n\turl = https://gitlab.com/acme/invoices.git\n\tfetch = +refs/heads/*:refs/remotes/origin/*\n", settings())
        val connected = settings()
        ReviewHosts.headFor(git, Destination("gitlab.com"))
        assertEquals("remote origin already exists.", why { ReviewHosts.connect(git, "https://gitlab.com/acme/other.git", Destination("gitlab.com")) })
        assertEquals("one that is there stays", connected, settings())
    }

    @Test
    fun `a pasted address says its server and repository, or that it is none`() {
        fun at(text: String) = ReviewHosts.destination(git, text)
        assertEquals(Destination("gitlab.com", "acme/invoices"), at(" https://gitlab.com/acme/invoices.git "))
        assertEquals("no scheme, a page's tab", Destination("github.com", "acme/invoices/pulls"), at("github.com/acme/invoices/pulls?q=is%3Aopen#top"))
        assertEquals("a name or password in it goes no further", Destination("gitlab.com", "acme/invoices"), at("https://tom:secret@gitlab.com/acme/invoices"))
        assertEquals("its own port", Destination("git.acme.test:8443", "acme/invoices"), at("https://git.acme.test:8443/acme/invoices"))
        assertEquals("its own port, no scheme", Destination("git.acme.test:8443", "acme/invoices"), at("git.acme.test:8443/acme/invoices"))
        assertEquals("a password in an SSH address too", Destination("git.acme.test", "acme/invoices", "ssh://git@git.acme.test/acme/invoices.git"), at("ssh://git:secret@git.acme.test/acme/invoices.git"))
        assertEquals("SSH stays the way there", Destination("gitlab.com", "acme/invoices", "git@gitlab.com:acme/invoices.git"), at("git@gitlab.com:acme/invoices.git"))
        for (none in listOf("", "invoices", "acme/invoices", "https://gitlab.com", "https://gitlab.com/acme", "/Users/tom/invoices", "C:\\code\\invoices", "file:///srv/git/invoices", "please look at acme.com/a b", "https://github.com/{owner}/{repo}", "https://github.com/acme/shop>")) assertEquals(none, null, at(none))
    }

    @Test
    fun `with two accounts there, whose repositories is asked first, and the answer is the project's account once connected`() {
        val kinds = ReviewHosts.kinds; var reads = "tom-b"
        val finder = object : RepositoryFinder by finder(null) { override fun recent() = Repositories(reads, listOf(onLab)) }
        ReviewHosts.kinds = listOf(object : HostKind by io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind {
            override fun held(server: String, on: Machine) = listOf("tom-a", "tom-b").map { HeldAccount(it, listOf("glab")) }
            override fun connect(git: GitClient, server: String, remotes: List<Remote>, list: Boolean, remembered: String?, via: String?) = Pick(null, finder = finder.takeIf { remotes.isEmpty() }, cli = "glab", remembered = remembered, signIn = server)
        })
        try {
            ReviewHosts.headFor(git, Destination("gitlab.com"))
            val first = ReviewHosts.forList(git)
            assertEquals("no account used before the answer", "[tom-a, tom-b] null gitlab.com", "${first.question!!.value!!.held.map { it.login }} ${first.finder} ${first.unlinked!!.to!!.server}")
            var pick: Pick? = null
            fun switched(login: String) = ReviewTargets(git, { ReviewHosts.pickAs(git, login).also { pick = it } }, { _, _, _ -> }, { _, _, _ -> emptyList() }).list().refusal(login)
            assertEquals("GitLab read your repositories as tom-b, not tom-a", switched("tom-a"))
            assertEquals(null, switched("tom-b"))
            ReviewHosts.switchTo(git, pick!!)
            assertEquals("tom-b", AccountFile(git).login("gitlab.com"))
            assertEquals("not asked again", null, ReviewHosts.forList(git).question)
        } finally { ReviewHosts.kinds = kinds }
    }

    @Test
    fun `a project with no remote is asked where it goes, one with any is not`() {
        val start = ReviewHosts.forList(git)
        assertEquals("invoices [GitHub github.com, GitLab gitlab.com] null null", start.unlinked!!.let { "${it.folder} ${it.offered.map { w -> "${w.name} ${w.server}" }} ${it.to} ${it.host}" })
        assertEquals("a review never asks", null, ReviewHosts.now(git).unlinked)
        ReviewHosts.headFor(git, Destination("bitbucket.org", "acme/invoices"))
        assertEquals("Bitbucket bitbucket.org", ReviewHosts.forList(git).let { "${it.runs?.website} ${it.unlinked?.host}" })
        ReviewHosts.headFor(git, null); assertEquals(null, ReviewHosts.forList(git).unlinked!!.to)
        sh(dir, "remote", "add", "backup", "/Volumes/disk/invoices.git")
        assertEquals("a backup on a disk", null, ReviewHosts.forList(git).unlinked)
    }
}
