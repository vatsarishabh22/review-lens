package io.github.vatsarishabh22.reviewlens

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.gitlab.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetSocketAddress

/** A merge request's threads (spec/gitlab.md, The flow): GitLab's answers as gitlab.com and 18.5 gave them, and the writes to them. */
class GitLabThreadsTest {
    private fun note(body: String, position: String = "null", by: String? = "ann", system: Boolean = false, change: Boolean = false, resolve: Boolean = true) =
        """{"id":"gid://gitlab/DiffNote/$body","system":$system,"url":"https://gitlab.com/n/$body","body":"$body","author":${by?.let { """{"username":"$it"}""" }},"userPermissions":{"adminNote":$change,"resolveNote":$resolve},"position":$position}"""
    private fun at(new: Int?, old: Int? = null, head: String = "h2", path: String = "a.py", was: String = path) =
        """{"oldPath":"$was","newPath":"$path","oldLine":$old,"newLine":$new,"diffRefs":{"headSha":"$head"}}"""
    private fun discussion(id: String, vararg notes: String, resolvable: Boolean = true, resolvedBy: String? = null) =
        """{"id":"$id","resolvable":$resolvable,"resolved":${resolvedBy != null},"resolvedBy":${resolvedBy?.let { """{"username":"$it"}""" }},"notes":{"nodes":[${notes.joinToString(",")}]}}"""
    private fun page(vararg discussions: String, next: String? = null, latest: String? = "h2") =
        """{"currentUser":{"username":"me"},"project":{"mergeRequest":{"diffHeadSha":${latest?.let { "\"$it\"" }},"discussions":{"pageInfo":{"hasNextPage":${next != null},"endCursor":${next?.let { "\"$it\"" }}},"nodes":[${discussions.joinToString(",")}]}}}}"""
    private fun threads(vararg pages: String) = parseDiscussions(pages.map { JsonParser.parseString(it).asJsonObject })

    @Test
    fun `each kind of thread says where it is and is placed only on its own version's line`() {
        val rows = threads(page(
            discussion("added", note("n", at(2))), discussion("unchanged", note("n", at(7, old = 5))), discussion("removed", note("n", at(null, old = 3))),
            discussion("older push", note("n", at(4, head = "h1"))), discussion("file changed since", note("n", at(null, head = "h1"))), discussion("whole file", note("n", at(null))), discussion("renamed", note("n", at(1, path = "b.py", was = "a.py"))),
            discussion("not on the diff", note("n")), discussion("only GitLab's own", note("n", at(2), system = true)),
        )).map { "${it.id}: ${it.path} ${it.where}, ${it.state}, on h2 ${it.lineAt("h2")}, on h1 ${it.lineAt("h1")}" }
        assertEquals(listOf("added: a.py line 2, OPEN, on h2 2, on h1 null", "unchanged: a.py line 7, OPEN, on h2 7, on h1 null", "removed: a.py line 3, OPEN, on h2 null, on h1 null",
            "older push: a.py line 4 on an older push, OUTDATED, on h2 null, on h1 4", "file changed since: a.py whole file on an older push, OUTDATED, on h2 null, on h1 null", "whole file: a.py whole file, OPEN, on h2 null, on h1 null",
            "renamed: b.py line 1, OPEN, on h2 1, on h1 null").joinToString("\n"), rows.joinToString("\n"))
        assertEquals("nothing is outdated while GitLab works the latest push out", "line 4", threads(page(discussion("d", note("n", at(4, head = "h1"))), latest = null)).single().where)
    }

    @Test
    fun `who wrote, who may change and who resolved are GitLab's answers, and its own notes are no comments`() {
        val t = threads(page(
            discussion("mine", note("first", at(2), by = "me", change = true), note("changed this line in version 3", system = true), note("reply", by = "ann"), note("gone", by = null)),
            discussion("theirs", note("n", at(3), resolve = false)), discussion("old server", note("n", at(3)), resolvable = false),
            discussion("I resolved", note("n", at(3)), resolvedBy = "me"), discussion("ann resolved", note("n", at(3)), resolvedBy = "ann"),
        ))
        assertEquals(listOf("mine me/true/true/true ann/false/false/false ghost/false/false/false", "theirs ann/false/false/false", "old server ann/false/false/false", "I resolved ann/false/false/false", "ann resolved ann/false/false/false").joinToString("\n"),
            t.joinToString("\n") { "${it.id} " + it.comments.joinToString(" ") { c -> "${c.author}/${c.mine}/${c.canEdit}/${c.canDelete}" } })
        assertEquals(listOf("true true false false", "false false false false", "false false false false", "true true true false", "true true true true"), t.map { "${it.canResolve} ${it.canUnresolve} ${it.resolved} ${it.resolvedByOther}" })
        assertEquals(listOf(true, "https://gitlab.com/n/first", "gid://gitlab/DiffNote/first"), listOf(t[0].mine, t[0].url, t[0].comments[0].id))
    }

    @Test
    fun `a thread and a merge request say where their attached files open`() {
        val thread = page(discussion("d", note("n", at(2)))).replace("\"project\":{", "\"project\":{\"id\":\"gid://gitlab/Project/7\",").replace("https://gitlab.com/n", "http://git.acme.io:8080/acme/shop/-/merge_requests/5")
        val mr = """{"project":{"mergeRequests":{"nodes":[{"iid":"5","diffHeadSha":"h2","webUrl":"http://git.acme.io:8080/acme/shop/-/merge_requests/5","sourceProjectId":9,"targetProjectId":7}]}}}"""
        assertEquals(listOf("http://git.acme.io:8080/-/project/7", "http://git.acme.io:8080/-/project/7"),
            listOf(threads(thread).single().files, parseMergeRequests(JsonParser.parseString(mr).asJsonObject, null, null, null).single().files))
        assertEquals("asked for", listOf(true, true), listOf("webUrl" in MERGE_REQUESTS_QUERY, "{id mergeRequest(" in DISCUSSIONS_QUERY))
    }

    @Test
    fun `a merge request the account can't see is a failed read, never no threads`() =
        listOf("""{"project":null}""", """{"project":{"mergeRequest":null}}""").forEach { assertEquals("GitLab did not return this merge request", assertThrows(CliException::class.java) { threads(it) }.message) }

    private var server: HttpServer? = null
    private val sent = mutableListOf<JsonObject>()
    @After fun stop() { server?.stop(0) }

    /** GitLab's client for `acme/shop`, each call answered with the next of [answers]. */
    private fun client(vararg answers: String): GitLabClient {
        val queue = ArrayDeque(answers.toList())
        server?.stop(0); sent.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                sent += JsonParser.parseString(x.requestBody.reader().readText()).asJsonObject
                val body = queue.removeFirst().toByteArray(); x.sendResponseHeaders(200, body.size.toLong()); x.responseBody.use { it.write(body) }
            }
            start()
        }
        return GitLabClient(GitLabApi("gitlab.com", "tok", root = "http://127.0.0.1:${server!!.address.port}", http = java.net.http.HttpClient.newHttpClient()), "acme/shop") { emptyMap() }
    }
    private fun variables() = sent.map { it.getAsJsonObject("variables").toString() }

    @Test
    fun `threads are read page after page`() {
        val c = client("""{"data":${page(discussion("a", note("n", at(1))), next = "c1")}}""", """{"data":${page(discussion("b", note("n", at(2))))}}""")
        assertEquals(listOf("a", "b"), c.reviewThreads(5).map { it.id })
        assertEquals(listOf("""{"p":"acme/shop","n":"5"}""", """{"p":"acme/shop","n":"5","endCursor":"c1"}"""), variables())
    }

    @Test
    fun `resolve, edit and delete each send one id, and GitLab's no is said whichever way it says it`() {
        val calls = listOf<Pair<String, (GitLabClient) -> Unit>>("discussionToggleResolve" to { it.resolveThread("d1", false) }, "updateNote" to { it.editComment("n1", "new \"text\"") }, "destroyNote" to { it.deleteComment("n1") })
        val went = calls.map { (field, call) -> client("""{"data":{"$field":{"errors":[]}}}""").let(call); "${sent.single().get("query").asString.substringAfter("){").substringBefore("(")} ${variables().single()}" }
        assertEquals(listOf("""discussionToggleResolve {"id":"d1","resolve":false}""", """updateNote {"id":"n1","body":"new \"text\""}""", """destroyNote {"id":"n1"}"""), went)
        fun said(answer: String) = (assertThrows(CliException::class.java) { client(answer).deleteComment("n1") } as CliException).let { "${it.message}${if (it.timedOut) " (may have landed)" else ""}" }
        assertEquals(listOf("Body can't be blank", "The resource does not exist", "Timeout on a field (may have landed)", "Beside it (may have landed)", "Timeout below it (may have landed)", "No such argument", "Timeout (may have landed)", "GitLab's answer couldn't be read (may have landed)", "GitLab's answer couldn't be read (may have landed)"), listOf(
            """{"data":{"destroyNote":{"errors":["Body can't be blank"]}}}""", """{"data":{"destroyNote":null},"errors":[{"message":"The resource does not exist","path":["destroyNote"],"locations":[{"line":1}]}]}""",
            """{"data":{"destroyNote":{"errors":[]}},"errors":[{"message":"Timeout on a field","path":["destroyNote","note"]}]}""", """{"data":{"destroyNote":{"errors":[]}},"errors":[{"message":"Beside it","locations":[{"line":1}]}]}""", """{"data":{"destroyNote":null},"errors":[{"message":"Timeout below it","path":["destroyNote","errors"],"locations":[{"line":1}]}]}""",
            """{"errors":[{"message":"No such argument","path":["mutation","destroyNote","nope"],"locations":[{"line":1}]}]}""", """{"data":{"destroyNote":null},"errors":[{"message":"Timeout"}]}""",
            """{"data":{"destroyNote":null}}""", """{"data":{}}""").map(::said))
    }

    @Test
    fun `a suggestion replaces the lines its header says, else the comment's own`() {
        fun lines(body: String, start: Int?, line: Int) = (bodyParts(body).single() as BodyPart.Suggestion).replaces(start, line)
        assertEquals(listOf(7..9, 9..11, 1..2, 9..9, 7..9), listOf(lines("```suggestion:-2+0\nx\n```", null, 9), lines("```suggestion:-0+2\nx\n```", 7, 9), lines("```suggestion:-5+0\nx\n```", null, 2),
            lines("```suggestion\nx\n```", null, 9), lines("```suggestion\nx\n```", 7, 9)))
    }
}
