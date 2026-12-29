package io.github.vatsarishabh22.reviewlens

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.gitlab.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.InetSocketAddress

/**
 * Finish on GitLab against a local one that keeps drafts and an approval as gitlab.com and 18.5 did (spec/gitlab.md, Finish
 * review on GitLab): what each verdict sends, and what every step's refusal or silence leaves behind.
 */
class GitLabFinishTest {
    private val sent = mutableListOf<String>()
    private val bodies = mutableListOf<String>()
    private val drafts = mutableListOf<Int>()
    private var approved = false
    private var server: HttpServer? = null
    @After fun stop() { server?.stop(0) }

    /** A GitLab whose MR 5 was pushed as h1, then h2; a call [answers] names first ("POST approve") is answered by it: a status and a body, status 0 cuts the answer off, and [after] the call did its work when it says so. */
    private fun client(vararg answers: Pair<String, Answer>, begun: Int = 0, approvedBefore: Boolean = false, resolved: Boolean = false, mayResolve: Boolean = true): GitLabClient {
        server?.stop(0); sent.clear(); bodies.clear(); drafts.clear(); approved = approvedBefore
        repeat(begun) { drafts += it + 1 }
        var ids = 100
        val left = answers.toMutableList()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                val path = x.requestURI.path.substringAfter("/merge_requests/5/").substringAfterLast("/v4/").substringAfterLast("/api/")
                val call = "${x.requestMethod} $path"
                val body = x.requestBody.reader().readText()
                if (x.requestMethod != "GET" && path != "graphql") { sent += call; bodies += body }
                val planned = left.firstOrNull { it.first == call }?.also { left -= it }?.second
                val usual = if (planned != null && !planned.after) null else when {
                    call == "GET versions" -> 200 to """[{"head_commit_sha":"h2","base_commit_sha":"b1","start_commit_sha":"b1"},{"head_commit_sha":"h1","base_commit_sha":"b1","start_commit_sha":"b1"},{"head_commit_sha":null}]"""
                    call == "GET draft_notes" -> 200 to drafts.joinToString(",", "[", "]") { """{"id":$it,"discussion_id":${if (it == 2) "\"d2\"" else "null"}}""" }
                    call == "GET approvals" -> 200 to """{"user_has_approved":$approved}"""
                    call == "GET user" -> 200 to """{"username":"me"}"""
                    path == "graphql" -> 200 to """{"data":{"currentUser":{"username":"me"},"project":{"mergeRequest":{"diffHeadSha":"h2","discussions":{"pageInfo":{"hasNextPage":false},"nodes":[{"id":"gid://gitlab/Discussion/d1","resolvable":true,"resolved":$resolved,"notes":{"nodes":[{"id":"n","body":"b","userPermissions":{"resolveNote":$mayResolve},"position":{"newPath":"a.py","newLine":3}}]}}]}}}}}"""
                    call == "POST draft_notes" -> { drafts += ++ids; 201 to """{"id":$ids,"line_code":${if ("position" in body) "\"c\"" else "null"}}""" }
                    x.requestMethod == "DELETE" -> { drafts -= path.substringAfterLast('/').toInt(); 204 to "" }
                    call == "POST approve" -> { approved = true; 201 to "{}" }
                    call == "POST unapprove" -> if (approved) { approved = false; 201 to "{}" } else 404 to """{"message":"404 Not found"}"""
                    call == "POST notes" -> { drafts.clear(); 202 to """{"commands_changes":{},"summary":["Submitted the current review."]}""" }
                    else -> 500 to call
                }
                val (status, text) = planned?.let { it.status to it.body } ?: usual!!
                if (status == 0) { x.close(); return@createContext }
                x.sendResponseHeaders(status, if (status == 204) -1 else text.length.toLong()); x.responseBody.use { it.write(text.toByteArray()) }
            }
            start()
        }
        return GitLabClient(GitLabApi("gitlab.com", "tok", root = "http://127.0.0.1:${server!!.address.port}", http = java.net.http.HttpClient.newHttpClient()), "acme/shop") { emptyMap() }
    }

    private class Answer(val status: Int, val body: String = "", val after: Boolean = false)

    private val comment = Draft("a.py", 3, "a1", "why?")
    private val reply = Draft("a.py", 3, "a1", "agreed", replyTo = "gid://gitlab/Discussion/d1")

    /** What a Finish says (null: posted), what it wrote on GitLab, and what is left there. */
    private fun GitLabClient.finish(verdict: Verdict = Verdict.COMMENT, summary: String = "Sum", comments: List<Draft> = listOf(comment), replies: List<Draft> = listOf(reply), at: String = "h2"): String {
        val said = runCatching { finish.submitReview(5, at, summary, verdict, comments, replies) }.exceptionOrNull()
        assertEquals("only a can't-tell is one", said?.message == cantTell, said is CantTell)
        return "${said?.message} | ${sent.joinToString()} | drafts $drafts, approved $approved, signed out ${(said as? CliException)?.refused == true || refused}"
    }
    private fun note() = JsonParser.parseString(bodies[sent.lastIndexOf("POST notes")]).asJsonObject["body"].asString

    @Test
    fun `each verdict drafts the comments, approves only the commit read, and posts all by one note`() {
        assertEquals("null | POST draft_notes, POST draft_notes, POST notes | drafts [], approved false, signed out false", client().finish())
        assertEquals("/submit_review reviewed\n\nSum", note())
        assertEquals("""{"note":"agreed","in_reply_to_discussion_id":"d1"}""", bodies[1])
        assertEquals("null | POST draft_notes, POST draft_notes, POST notes | drafts [], approved false, signed out false", client().finish(Verdict.REQUEST_CHANGES, summary = ""))
        assertEquals("/submit_review requested_changes", note())
        assertEquals("null | POST draft_notes, POST draft_notes, POST approve, POST notes | drafts [], approved true, signed out false", client().finish(Verdict.APPROVE))
        assertEquals(listOf("""{"sha":"h2"}""", "/submit_review reviewed\n\nSum"), listOf(bodies[2], note()))
        assertEquals("approved before: never twice", "null | POST draft_notes, POST notes | drafts [], approved true, signed out false", client(approvedBefore = true).finish(Verdict.APPROVE, replies = emptyList()))
    }

    @Test
    fun `an approval with nothing to say is no note, unless comments begun on GitLab go with it`() {
        fun GitLabClient.alone() = finish(Verdict.APPROVE, summary = "", comments = emptyList(), replies = emptyList())
        assertEquals("null | POST approve | drafts [], approved true, signed out false", client().alone())
        assertEquals("null | POST approve, POST notes | drafts [], approved true, signed out false", client(begun = 2).alone())
    }

    @Test
    fun `a reply to a resolved thread leaves it resolved`() {
        client(resolved = true).finish(comments = emptyList())
        assertEquals("""{"note":"agreed","in_reply_to_discussion_id":"d1","resolve_discussion":true}""", bodies[0])
        client(resolved = true, mayResolve = false).finish(comments = emptyList())
        assertEquals("GitLab refuses the word from who may not resolve", """{"note":"agreed","in_reply_to_discussion_id":"d1"}""", bodies[0])
    }

    @Test
    fun `replies to one thread go as one, as GitLab keeps one draft a thread`() {
        val more = reply.copy(body = "And this")
        assertEquals("null | POST draft_notes, POST draft_notes, POST notes | drafts [], approved false, signed out false", client().finish(comments = emptyList(), replies = listOf(reply, reply.copy(replyTo = "gid://gitlab/Discussion/d2"), more)))
        assertEquals("""{"note":"agreed\n\nAnd this","in_reply_to_discussion_id":"d1"}""", bodies[0])
    }

    private val no = """{"message":"no"}"""

    @Test
    fun `a refusal at any step leaves nothing of this Finish, and what was there before stays`() {
        fun after(vararg a: Pair<String, Answer>, before: Boolean = false, verdict: Verdict = Verdict.APPROVE) = client(*a, begun = 1, approvedBefore = before).finish(verdict)
        assertEquals("no | POST draft_notes | drafts [1], approved false, signed out false", after("POST draft_notes" to Answer(400, no)))
        assertEquals("GitLab can't place your comment on a.py line 3: write it on another line, or delete it | POST draft_notes, DELETE draft_notes/101 | drafts [1], approved false, signed out false",
            after("POST draft_notes" to Answer(201, """{"id":101,"line_code":null}""", after = true)))
        assertEquals("GitLab approves only the latest push. Review up to it to approve. | POST draft_notes, POST draft_notes, POST approve, DELETE draft_notes/101, DELETE draft_notes/102 | drafts [1], approved false, signed out false",
            after("POST approve" to Answer(409, no)))
        assertEquals("GitLab refused the approval (401) | POST draft_notes, POST draft_notes, POST approve, DELETE draft_notes/101, DELETE draft_notes/102 | drafts [1], approved false, signed out false",
            after("POST approve" to Answer(401, no)))
        assertEquals("no | POST draft_notes, POST draft_notes, POST approve, POST notes, DELETE draft_notes/101, DELETE draft_notes/102, POST unapprove | drafts [1], approved false, signed out false",
            after("POST notes" to Answer(403, no)))
        assertEquals("your approval from before is kept", "no | POST draft_notes, POST draft_notes, POST notes, DELETE draft_notes/101, DELETE draft_notes/102 | drafts [1], approved true, signed out false",
            after("POST notes" to Answer(403, no), before = true))
    }

    @Test
    fun `a refused approval with nothing else sent is no lost sign-in, and a token GitLab won't take is`() {
        fun alone(vararg a: Pair<String, Answer>) = client(*a).finish(Verdict.APPROVE, summary = "", comments = emptyList(), replies = emptyList())
        assertEquals("GitLab refused the approval (401) | POST approve | drafts [], approved false, signed out false", alone("POST approve" to Answer(401, no)))
        assertEquals("no | POST approve | drafts [], approved false, signed out true", alone("POST approve" to Answer(401, no), "GET user" to Answer(401, no)))
    }

    private val cantTell = "Review Lens can't tell what reached GitLab"

    @Test
    fun `a call stopped unanswered is never undone by a delete unless it was the approval`() {
        assertEquals("a draft may still land", "$cantTell | POST draft_notes, POST draft_notes | drafts [101, 102], approved false, signed out false",
            client("POST draft_notes" to Answer(201, """{"id":101,"line_code":"c"}""", after = true), "POST draft_notes" to Answer(502, after = true)).finish())
        assertEquals("a draft with no id", "$cantTell | POST draft_notes | drafts [101], approved false, signed out false", client("POST draft_notes" to Answer(201, "{}", after = true)).finish())
        assertEquals("the approval landed: taken back", "GitLab didn't finish answering (502). Nothing was posted | POST draft_notes, POST approve, DELETE draft_notes/101, POST unapprove | drafts [], approved false, signed out false",
            client("POST approve" to Answer(502, after = true)).finish(Verdict.APPROVE, replies = emptyList()))
        assertEquals("it didn't: as good", "GitLab didn't finish answering (502). Nothing was posted | POST draft_notes, POST approve, DELETE draft_notes/101, POST unapprove | drafts [], approved false, signed out false",
            client("POST approve" to Answer(502)).finish(Verdict.APPROVE, replies = emptyList()))
        assertEquals("a read stopped before anything is out", "GitLab didn't finish answering (502). Nothing was posted | POST draft_notes, DELETE draft_notes/101 | drafts [], approved false, signed out false",
            client("GET approvals" to Answer(502)).finish(Verdict.APPROVE, replies = emptyList()))
    }

    @Test
    fun `a stopped publish is proved by the drafts it took, and said as unknown without them`() {
        assertEquals("landed", "null | POST draft_notes, POST draft_notes, POST notes | drafts [], approved false, signed out false", client("POST notes" to Answer(502, after = true)).finish())
        assertEquals("not seen landing", "$cantTell | POST draft_notes, POST draft_notes, POST notes | drafts [101, 102], approved false, signed out false", client("POST notes" to Answer(502)).finish())
        assertEquals("a summary alone leaves no trace", "$cantTell | POST notes | drafts [], approved false, signed out false", client("POST notes" to Answer(502, after = true)).finish(comments = emptyList(), replies = emptyList()))
        assertEquals("answered, one of ours left behind", "$cantTell | POST draft_notes, POST draft_notes, POST notes | drafts [101, 102], approved false, signed out false", client("POST notes" to Answer(201, """{"id":9,"body":"Sum"}""")).finish())
        val before = "GET draft_notes" to Answer(200, "[]")
        assertEquals("answered, and what it left can't be read", "$cantTell | POST draft_notes, POST draft_notes, POST notes | drafts [], approved false, signed out false", client(before, "GET draft_notes" to Answer(502)).finish())
        val full = (1..100).joinToString(",", "[", "]") { """{"id":$it}""" }
        assertEquals("a full page may hide ours", "$cantTell | POST draft_notes, POST draft_notes, POST notes | drafts [101, 102], approved false, signed out false", client(before, "GET draft_notes" to Answer(200, full), "POST notes" to Answer(502)).finish())
        assertEquals("a summary alone has nothing to leave", "null | POST notes | drafts [], approved false, signed out false", client(before, "GET draft_notes" to Answer(502)).finish(comments = emptyList(), replies = emptyList()))
    }

    @Test
    fun `a command GitLab posts as text is taken back with its drafts`() {
        val text = """{"id":9,"body":"/submit_review reviewed\n\nSum"}"""
        assertEquals("GitLab didn't run its /submit_review command | POST draft_notes, POST notes, DELETE notes/9, DELETE draft_notes/101 | drafts [], approved false, signed out false",
            client("POST notes" to Answer(201, text), "DELETE notes/9" to Answer(204)).finish(replies = emptyList()))
        assertEquals("$cantTell | POST draft_notes, POST notes, DELETE notes/9 | drafts [101], approved false, signed out false",
            client("POST notes" to Answer(201, text), "DELETE notes/9" to Answer(403, no)).finish(replies = emptyList()))
    }

    @Test
    fun `an undo GitLab refuses is never said as nothing posted, and the rest is still tried`() =
        assertEquals("$cantTell | POST draft_notes, POST draft_notes, POST approve, POST notes, DELETE draft_notes/101, DELETE draft_notes/102, POST unapprove | drafts [101], approved false, signed out false",
            client("POST notes" to Answer(403, no), "DELETE draft_notes/101" to Answer(403, no)).finish(Verdict.APPROVE))

    @Test
    fun `the slot says what GitLab will take before anything is sent`() {
        val slot = client(begun = 2).finish.reviewSlot(5)
        val box = Outbox(listOf(comment), emptyList())
        val latest = "GitLab approves only the latest push. Review up to it to approve."
        val inside = "GitLab takes new comments only on the last commit of a push, and this scope ends inside one. Review up to the latest push to post yours."
        assertEquals(2, slot.started)
        assertEquals(listOf(null, latest, latest, null, null), listOf(slot.denied(Verdict.APPROVE, "h2"), slot.denied(Verdict.APPROVE, "h1"), slot.denied(Verdict.APPROVE, "x"), slot.denied(Verdict.COMMENT, "h1"), slot.denied(Verdict.REQUEST_CHANGES, "x")))
        assertEquals("an older push takes comments, a commit inside one doesn't, replies go anywhere", listOf(null, null, inside, null), listOf(slot.held(box, "h2"), slot.held(box, "h1"), slot.held(box, "x"), slot.held(Outbox(emptyList(), listOf(reply)), "x")))
        val theirs = reply.copy(replyTo = "gid://gitlab/Discussion/d2")
        fun long(from: Int, body: String) = Outbox(listOf(comment.copy(line = 150, startLine = from, body = body)), emptyList())
        val more = "GitLab takes a suggestion for up to 100 lines above its own, and yours on a.py is for more. Suggest fewer lines, or delete it."
        val block = "```suggestion\nx\n```"
        assertEquals("one reply of yours waits there already", listOf(null, "You have an unpublished reply on GitLab to a thread you reply to here, and GitLab keeps one a thread. Publish or delete that one first."),
            listOf(reply, theirs).map { slot.held(Outbox(emptyList(), listOf(it)), "h2") })
        assertEquals("a suggestion as long as GitLab takes, one longer, one with its own reach, one whose own is longer, no suggestion",
            listOf(null, more, null, more, null),
            listOf(long(50, block), long(49, block), long(49, "```suggestion:-0+0\nx\n```"), Outbox(listOf(comment.copy(line = 150, body = "```suggestion:-149+0\nx\n```")), emptyList()), long(1, "why?")).map { slot.held(it, "h2")?.replace(Regex("a.py lines? [0-9–]+"), "a.py") })
        assertEquals("$inside |  | drafts [], approved false, signed out false", client().finish(at = "x"))
        assertEquals("a review of nothing", "Add a summary or an inline comment to post a comment review. |  | drafts [], approved false, signed out false", client().finish(summary = " ", comments = emptyList(), replies = emptyList()))
    }
}
