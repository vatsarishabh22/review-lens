package io.github.vatsarishabh22.reviewlens.host.github

import com.sun.net.httpserver.HttpServer
import io.github.vatsarishabh22.reviewlens.core.*
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.InetSocketAddress
import java.util.Collections

/**
 * Finish against a local GitHub: whatever kind of failure a step hits, a write that may have landed is read back before
 * anything is undone (a half-made review left behind is adopted by the next Finish, which posts it twice).
 */
class FinishFailureTest {
    private val sent = Collections.synchronizedList(mutableListOf<String>())
    private lateinit var server: HttpServer

    /** GitHub answering each mutation or query by the first of [answers] whose key the request's body names. */
    private fun github(vararg answers: Pair<String, String>): GitHubClient {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { x ->
                val body = x.requestBody.readAllBytes().decodeToString().also { sent += it }
                val answer = answers.first { (key, _) -> key in body }.second
                x.sendResponseHeaders(200, answer.toByteArray().size.toLong()); x.responseBody.use { it.write(answer.toByteArray()) }
            }
            start()
        }
        val root = "http://127.0.0.1:${server.address.port}"
        // its own client: the IDE's needs a running IDE, which this plain test doesn't start
        return GitHubClient(GitHubApi("github.com", "t", rest = root, graphqlUrl = "$root/graphql", http = java.net.http.HttpClient.newHttpClient()), GitHubRepo("acme", "shop"))
    }

    @After
    fun stop() {
        if (::server.isInitialized) server.stop(0)
    }

    private fun slot(pending: String) = "reviews(states:PENDING" to
        """{"data":{"repository":{"pullRequest":{"id":"PR_1","headRefOid":"h1","viewerDidAuthor":false,"reviews":{"nodes":[$pending]}}}}}"""
    private val reply = Draft("a.py", 3, "a1", "agreed", replyTo = "PRRT_1")

    @Test
    fun `a fresh review whose reply came back unreadable is read back, found pending, and undone`() {
        val client = github(slot(""),
            "addPullRequestReview(" to """{"data":{"addPullRequestReview":{"pullRequestReview":{"id":"PRR_new"}}}}""",
            "addPullRequestReviewThreadReply" to """{"data":{"addPullRequestReviewThreadReply":null}}""",
            "node(id:" to """{"data":{"node":{"state":"PENDING","comments":{"totalCount":1}}}}""",
            "deletePullRequestReview(" to """{"data":{"deletePullRequestReview":{"pullRequestReview":{"id":"PRR_new"}}}}""")
        val e = try { client.submitReview(1, "h1", "ok", Verdict.COMMENT, emptyList(), listOf(reply)); null } catch (e: CliException) { e }
        assertEquals("GitHub's answer couldn't be read. Nothing was posted", e?.message)
        assertTrue("read back, then undone", sent.any { "node(id:" in it } && sent.any { "deletePullRequestReview(" in it })
    }

    @Test
    fun `GitHub's own timeout reason ends the balloon once, its period not doubled`() {
        val client = github(slot(""),
            "addPullRequestReview(" to """{"data":{"addPullRequestReview":{"pullRequestReview":{"id":"PRR_new"}}}}""",
            "addPullRequestReviewThreadReply" to """{"data":null,"errors":[{"message":"Something went wrong. This may be the result of a timeout."}]}""",
            "node(id:" to """{"data":{"node":{"state":"PENDING","comments":{"totalCount":1}}}}""",
            "deletePullRequestReview(" to """{"data":{"deletePullRequestReview":{"pullRequestReview":{"id":"PRR_new"}}}}""")
        val e = try { client.submitReview(1, "h1", "ok", Verdict.COMMENT, emptyList(), listOf(reply)); null } catch (e: CliException) { e }
        assertEquals("Something went wrong. This may be the result of a timeout. Nothing was posted", e?.message)
    }

    /** Measured on rl-thread-test#1 (2026-12-01): a comment on a line outside the diff answers `thread: null` and no error. */
    @Test
    fun `a comment GitHub didn't take on an adopted review says why, and undoes only what this Finish added`() {
        val client = github(slot("""{"id":"PRR_9","comments":{"totalCount":1}}"""),
            "\"line\":3" to """{"data":{"addPullRequestReviewThread":{"thread":{"comments":{"nodes":[{"id":"PRRC_new"}]}}}}}""",
            "\"line\":99" to """{"data":{"addPullRequestReviewThread":{"thread":null}}}""",
            "deletePullRequestReviewComment" to """{"data":{"deletePullRequestReviewComment":{"pullRequestReview":{"id":"PRR_9"}}}}""")
        val e = try { client.submitReview(1, "h1", "", Verdict.COMMENT, listOf(Draft("a.py", 3, "a1", "why?"), Draft("a.py", 99, "a1", "and?")), emptyList()); null } catch (e: CliException) { e }
        assertEquals("GitHub didn't take your comment on a.py line 99: that line may not be in the pull request's changes", e?.message)
        assertFalse("a refusal, never a can't-tell", e!!.timedOut)
        assertEquals("the comment this Finish added is deleted, the one from github.com kept", 1, sent.count { "deletePullRequestReviewComment" in it && "PRRC_new" in it })
        assertFalse("nothing to read back after a refusal", sent.any { "node(id:" in it })
    }

    @Test
    fun `an adopted review whose answer breaks the parser is read back and never undone`() {
        val client = github(slot("""{"id":"PRR_9","comments":{"totalCount":1}}"""),
            "addPullRequestReviewThread(" to """{"data":{"addPullRequestReviewThread":{"thread":{"comments":{"nodes":null}}}}}""",
            "node(id:" to """{"data":{"node":{"state":"PENDING","comments":{"totalCount":2}}}}""")
        val e = try { client.submitReview(1, "h1", "", Verdict.COMMENT, listOf(Draft("a.py", 3, "a1", "why?")), emptyList()); null } catch (e: CliException) { e }
        assertEquals("Review Lens can't tell what reached GitHub. Open the pull request on GitHub before you finish again", e?.message)
        assertTrue(sent.any { "node(id:" in it })
        assertFalse("an adopted review is never undone after a call that may land", sent.any { "delete" in it })
    }
}
