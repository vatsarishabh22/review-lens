package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.core.ViewedState.*
import io.github.vatsarishabh22.reviewlens.host.gitlab.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.After
import org.junit.Test
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress

/** GitLab's kind and client beyond the wire (spec/gitlab.md, Picking the host; The flow). */
class GitLabHostTest {
    @Test
    fun `gitlab-com by name, github-com never asks glab, any other server asks glab once`() {
        val asked = mutableListOf<String>()
        val kept = HashMap<String, Boolean>()
        fun claims(server: String, glab: Boolean = true) = GitLabKind.claims(server, kept) { asked += it; glab }
        assertEquals(listOf(true, false), listOf(claims("gitlab.com"), claims("github.com")))
        assertEquals("neither name asks glab", emptyList<String>(), asked)
        assertEquals(true, claims("git.acme.io"))
        assertEquals("kept: asked once", true, claims("git.acme.io", glab = false))
        assertEquals(false, claims("ghe.acme.io", glab = false))
        assertEquals(listOf("git.acme.io", "ghe.acme.io"), asked)
        assertEquals("a glab that fails is no claim", false, GitLabKind.claims("x.io", kept) { throw CliException("glab didn't answer in 10 s", timedOut = true) })
        assertEquals("and no answer is kept: the next pick asks again, after the prompt is allowed", true, GitLabKind.claims("x.io", kept) { true })
    }

    private val client = GitLabClient(GitLabApi("gitlab.com", "", http = java.net.http.HttpClient.newHttpClient()), "group/sub/app", { emptyMap() })

    @Test
    fun `an MR's head is fetched from GitLab's own ref, and a review names its own project`() {
        assertEquals("refs/merge-requests/5/head", client.headRef(5))
        assertSame(client, client.on("Group/Sub/App"))
        assertEquals("acme/shop", client.on("acme/shop").repository)
        assertEquals("app isn't a GitLab project", assertThrows(CliException::class.java) { client.on("app") }.message)
        assertEquals(listOf("GitLab", "gitlab.com"), listOf(client.name, client.server))
    }

    @Test
    fun `Viewed is never there`() = assertEquals(null, client.viewed)

    private var server: HttpServer? = null
    private val asked = mutableListOf<String>()

    /** A local GitLab answering each call with the next of [answers] (status to body); its API as `tok`. */
    private fun serve(vararg answers: Pair<Int, String>, delayMs: Long = 0): GitLabApi {
        val queue = ArrayDeque(answers.toList())
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                asked += "${x.requestMethod} ${x.requestURI.rawPath}${x.requestURI.rawQuery?.let { "?$it" }.orEmpty()} ${x.requestHeaders.getFirst("Authorization")}"
                val (status, body) = synchronized(queue) { queue.removeFirst() }; Thread.sleep(delayMs)
                x.sendResponseHeaders(status, body.length.toLong()); x.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }
        return GitLabApi("gitlab.com", "tok", root = "http://127.0.0.1:${server!!.address.port}", http = java.net.http.HttpClient.newHttpClient())
    }

    /** The real [GlabToken] behind a refused call: alice's token expired, and glab signed in as bob since (spec/gitlab.md, Signing in, step 7). */
    @Test
    fun `a call refused after glab was signed in as another account says so, and stays a refusal`() {
        serve(401 to """{"message":"401 Unauthorized"}""")
        val glab = io.github.vatsarishabh22.reviewlens.host.gitlab.GlabToken(Machine.LOCAL, "gitlab${System.nanoTime()}.example.com", "alice", who = { _, _ -> "bob" }, read = { "glpat-bob" }, renew = {})
        val api = GitLabApi("gitlab.com", "glpat-alice", root = "http://127.0.0.1:${server!!.address.port}", http = java.net.http.HttpClient.newHttpClient(), tokens = glab)
        val e = runCatching { api.get("user", 5_000) }.exceptionOrNull() as CliException
        assertEquals("glab is signed in as bob, not alice: sign in as alice with glab auth login" to true, e.message to e.refused)
    }

    @After
    fun stop() { server?.stop(0) }

    @Test
    fun `a stacked MR's own count is GitLab's compare, named by the project's encoded path, and a compare cut short is unknown`() {
        val c = GitLabClient(serve(200 to """{"diffs":[{"new_path":"a"},{"new_path":"b"}],"compare_timeout":false}""", 200 to """{"diffs":[],"compare_timeout":true}"""), "group/sub/app", { emptyMap() })
        assertEquals(2, c.changedFiles("a1", "b2"))
        assertEquals("GET /api/v4/projects/group%2Fsub%2Fapp/repository/compare?from=a1&to=b2 Bearer tok", asked.single())
        assertEquals("GitLab's compare was cut short", assertThrows(CliException::class.java) { c.changedFiles("a1", "b2") }.message)
    }

    @Test
    fun `an MR's checks are its own pipeline's, and one the account can't see is a failed read`() {
        val c = GitLabClient(serve(200 to """{"data":{"project":{"mergeRequest":{"headPipeline":{"status":"SUCCESS","jobs":{"nodes":[]}}}}}}""", 200 to """{"data":{"project":{"mergeRequest":null}}}"""), "acme/shop", { emptyMap() })
        assertEquals("Checks passed", c.checks!!.checks(5).text)
        assertEquals("GitLab did not return this merge request", assertThrows(CliException::class.java) { c.checks!!.checks(6) }.message)
    }

    @Test
    fun `the files you viewed are held against their ids at the MR's head, and every other file of it is named`() {
        fun file(path: String, id: String, old: String? = null) = FileChange(path, old, 'M', id, 1, 1)
        val gone = "0".repeat(40)
        val scope = listOf(file("a.py", "a1"), file("b.py", "b1"), file("cut.py", gone), file("back.py", gone), file("lost.py", "l1"), file("new.py", "n1", old = "old.py"), file("unread.py", "u1"))
        fun files(vararg paths: String, head: String = "h2", count: Int = paths.size) =
            200 to """{"data":{"project":{"mergeRequest":{"diffHeadSha":"$head","diffStatsSummary":{"fileCount":$count},"diffStats":[${paths.joinToString { """{"path":"$it"}""" }}]}}}}"""
        fun ids(vararg at: Pair<String, String>) = 200 to """{"data":{"project":{"repository":{"blobs":{"nodes":[${at.joinToString { (p, id) -> """{"path":"$p","oid":"$id"}""" }}]}}}}}"""
        fun since(vararg answers: Pair<Int, String>, viewed: List<FileChange> = scope.dropLast(1)) = GitLabClient(serve(*answers), "acme/shop", { emptyMap() }).viewedSince(5, "h2", scope, viewed)
        val mr = files("a.py", "b.py", "cut.py", "back.py", "new.py", "old.py", "unread.py")
        assertEquals("the same, another content, still deleted, there again, gone since, renamed; the old name is no file",
            mapOf("a.py" to VIEWED, "b.py" to DISMISSED, "cut.py" to VIEWED, "back.py" to DISMISSED, "new.py" to VIEWED, "unread.py" to UNVIEWED, "lost.py" to DISMISSED),
            since(mr, ids("a.py" to "a1", "b.py" to "b2", "back.py" to "k2", "new.py" to "n1")))
        assertEquals("a file under the old name again is one your review hasn't", UNVIEWED, since(mr, ids("a.py" to "a1", "old.py" to "o2"), viewed = scope.take(1))["old.py"])
        assertEquals("more than one query takes", 1, since(files("a.py"), ids(), ids("f100" to "x"), viewed = (0..100).map { file("f$it", "x") }).count { it.value == VIEWED })
        fun why(vararg answers: Pair<Int, String>) = assertThrows(CliException::class.java) { since(*answers) }.message
        assertEquals("pushed again since the list", "GitLab doesn't list every file of this push", why(files("a.py", head = "h3")))
        assertEquals("GitLab's own count falls short", VIEWED, since(files("a.py", count = 0), ids("a.py" to "a1"), viewed = scope.take(1))["a.py"])
        assertEquals("cut short", "GitLab doesn't list every file of this push", why(files("a.py", count = 2)))
        assertEquals("GitLab did not return this merge request", why(200 to """{"data":{"project":{"mergeRequest":null}}}"""))
        assertEquals("GitLab did not return this repository's files", why(mr, 200 to """{"data":{"project":{"repository":null}}}"""))
    }

    @Test
    fun `reads that are one together share one time limit`() {
        val ok = 200 to """{"data":{}}"""
        val read = serve(ok, ok, delayMs = 400).oneRead(700)
        read("q", emptyMap())
        assertEquals(true, assertThrows(CliException::class.java) { read("q", emptyMap()) }.timedOut)
    }

    @Test
    fun `a read GitLab refuses says GitLab's words, a 200 with errors too`() {
        val api = serve(200 to """{"errors":[{"message":"Field 'nope' doesn't exist on type 'Project'"}]}""", 429 to "Retry later\n")
        assertEquals("Field 'nope' doesn't exist on type 'Project'", assertThrows(CliException::class.java) { api.query("q", emptyMap(), 5_000) }.message)
        assertEquals("GitLab is limiting requests: try again in a minute", assertThrows(CliException::class.java) { api.query("q", emptyMap(), 5_000) }.message)
        assertEquals("POST /api/graphql Bearer tok", asked.first())
        val quoted = serve(200 to """{"data":{"note":{"body":"on a 429, retry after 30 s"}},"errors":[{"message":"Timeout on a field"}]}""")
        assertEquals("a comment's words are never GitLab's", "Timeout on a field", assertThrows(CliException::class.java) { quoted.query("q", emptyMap(), 5_000) }.message)
    }

    @Test
    fun `the MR list names who it was read as from its own read, so a failed reviewers read keeps it`() {
        fun o(json: String) = com.google.gson.JsonParser.parseString(json).asJsonObject
        val mrs = """"project":{"mergeRequests":{"nodes":[]}}"""
        val rows = listOf("""{"currentUser":{"username":"me"},$mrs}""", """{"currentUser":null,$mrs}""", "{$mrs}").map { list -> "${gitlabList(o(list), null, null, null).viewer}" }
        assertEquals(listOf("me", "null", "null"), rows)
        assertEquals("the MR read asks for it, the reviewers' read no longer", listOf(true, false), listOf(MERGE_REQUESTS_QUERY, REVIEWERS_QUERY).map { it.contains("currentUser") })
    }

    @Test
    fun `GitLab is asked before GitHub, which claims every server`() =
        assertEquals(listOf("GitLabKind", "GitHubKind"), io.github.vatsarishabh22.reviewlens.host.ReviewHosts.kinds.map { it::class.simpleName })
}
