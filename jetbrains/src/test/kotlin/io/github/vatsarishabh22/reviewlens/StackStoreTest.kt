package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.util.Collections

/** The list's counts for stacked PRs: kept by two commit ids, asked of the host only when new (spec/README.md, Stacks). */
class StackStoreTest {
    private val repo = Files.createTempDirectory("review-lens-counts").also {
        check(ProcessBuilder("git", "init", "-q").directory(it.toFile()).start().waitFor() == 0)
    }
    private val counts = StackStore(GitClient(repo))
    private val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private fun host(from: String, to: String): Int { asked += "$from..$to"; return to.length }

    @Test
    fun `a new key is asked once, then kept across loads`() {
        assertEquals(mapOf("a..b" to 1, "b..cc" to 2), counts.fill("acme/shop", listOf("a..b", "b..cc"), ::host))
        assertEquals(mapOf("a..b" to 1, "b..cc" to 2), StackStore(GitClient(repo)).fill("acme/shop", listOf("a..b", "b..cc"), ::host))
        assertEquals(listOf("a..b", "b..cc"), asked.sorted())
    }

    @Test
    fun `a push asks only the keys it made, and the keys no PR uses any more drop out`() {
        counts.fill("acme/shop", listOf("a..b", "b..c"), ::host)
        asked.clear()
        counts.fill("acme/shop", listOf("a..b2", "b2..c"), ::host) // a push to the middle PR moves its head: its key and its child's change
        assertEquals(listOf("a..b2", "b2..c"), asked.sorted())
        assertEquals(setOf("a..b2", "b2..c"), counts.counts("acme/shop").keys)
    }

    @Test
    fun `a key the host can't answer is left out and asked again next time`() {
        assertEquals(mapOf("a..b" to 1), counts.fill("acme/shop", listOf("a..b", "x..y")) { from, to -> if (from == "x") error("offline") else host(from, to) })
        asked.clear()
        counts.fill("acme/shop", listOf("a..b", "x..y"), ::host)
        assertEquals(listOf("x..y"), asked)
    }

    @Test
    fun `writing the parents keeps the counts, and filling the counts keeps the parents`() {
        counts.fill("acme/shop", listOf("a..b"), ::host)
        fun pr(n: Int, commits: List<String>) = PullRequest(n, "t", "b$n", commits.last(), "main", Person("a", "a"), commits = commits)
        counts.observe(listOf(pr(1, listOf("a")), pr(2, listOf("a", "c"))), "acme/shop")
        asked.clear()
        counts.fill("acme/shop", listOf("a..b"), ::host)
        assertEquals("the count was kept, not asked again", emptyList<String>(), asked)
        assertEquals(mapOf(2 to SeenParent(1, "a")) to setOf("a..b"), counts.parentsIn("acme/shop") to counts.counts("acme/shop").keys)
    }

    @Test
    fun `a list of another repository keeps the parents each one saw apart, and the counts`() {
        fun pr(n: Int, commits: List<String>) = PullRequest(n, "t", "b$n", commits.last(), "main", Person("a", "a"), commits = commits)
        counts.observe(listOf(pr(1, listOf("a")), pr(2, listOf("a", "c"))), "me/shop")
        counts.fill("me/shop", listOf("a..b"), ::host)
        // acme/shop's #1 and #2 are other PRs sharing commit "a" (a fork's history): me/shop's note that #2 sat on #1 at
        // "a" must not read as "#2's parent moved"
        assertEquals(emptyMap<Int, StackParent>(), counts.observe(listOf(pr(1, listOf("z")), pr(2, listOf("a", "q"))), "acme/shop"))
        assertEquals(emptyMap<Int, SeenParent>(), counts.parentsIn("acme/shop"))
        assertEquals("switching back finds me/shop's notes kept", mapOf(2 to SeenParent(1, "a")), counts.parentsIn("Me/Shop"))
        counts.fill("Acme/Shop", listOf("q..r"), ::host)
        assertEquals("a fill of acme/shop keeps me/shop's counts", setOf("a..b") to setOf("q..r"), counts.counts("ME/shop").keys to counts.counts("acme/shop").keys)
        counts.observe(listOf(pr(1, listOf("a")), pr(2, listOf("a", "c"))), "Acme/Shop")
        assertEquals("the same repository in any case keeps them", mapOf(2 to SeenParent(1, "a")), counts.parentsIn("acme/shop"))
    }

    /** Its notes can't be told apart from another repository's (a fork's, read against its parent's PR numbers). */
    @Test
    fun `a file from 0_1_5 reads as empty, its counts or none, and is written in the new shape`() {
        Files.createDirectories(repo.resolve(".git/review-lens"))
        val file = repo.resolve(".git/review-lens/stacks.json")
        val notes = """"parents":{"4":{"number":3,"head":"b6b52f2e82049c4ed9984a0296eda9bdc2188f88","onBranch":false}}"""
        listOf("""{$notes,"counts":{"b6b52f2e82049c4ed9984a0296eda9bdc2188f88..d2abd608faa7b1a3392b6b71e7b72a19a04fe867":1}}""", // 0.1.5's own fixture
            """{$notes,"counts":{}}""", """{"repo":"me/shop",$notes,"counts":{}}""").forEach { old ->
            Files.writeString(file, old)
            assertEquals(old, emptyMap<Int, SeenParent>() to emptyMap<String, Int>(), counts.parentsIn("acme/shop") to counts.counts("acme/shop"))
            assertEquals(old, emptyMap<Int, SeenParent>(), counts.parentsIn("me/shop"))
            fun pr(n: Int, commits: List<String>) = PullRequest(n, "t", "b$n", commits.last(), "main", Person("a", "a"), commits = commits)
            // read as acme/shop's, the note would say #4 was built on #3, since pushed: a made-up stack
            val h = "b6b52f2e82049c4ed9984a0296eda9bdc2188f88"
            assertEquals("no made-up stack", emptyMap<Int, StackParent>(), counts.observe(listOf(pr(3, listOf(h, "z")), pr(4, listOf(h, "c"))), "acme/shop"))
            assertEquals("written in the new shape only", false, "\"parents\"" in Files.readString(file))
        }
    }

    /** The notes are a cache: a list and a re-scope go on with what the host said (spec/README.md, the state). */
    @Test
    fun `a notes file that can't be written still answers the parents and the counts`() {
        Files.writeString(repo.resolve(".git/review-lens"), "") // a file where the notes' folder goes: every write fails
        fun pr(n: Int, commits: List<String>) = PullRequest(n, "t", "b$n", commits.last(), "main", Person("a", "a"), commits = commits)
        assertEquals(mapOf(2 to StackParent(1)), counts.observe(listOf(pr(1, listOf("a")), pr(2, listOf("a", "c"))), "acme/shop"))
        assertEquals(mapOf("a..b" to 1), counts.fill("acme/shop", listOf("a..b"), ::host))
    }

    @Test
    fun `a list and a count fill writing at once both land`() {
        fun pr(n: Int, commits: List<String>) = PullRequest(n, "t", "b$n", commits.last(), "main", Person("a", "a"), commits = commits)
        val prs = listOf(pr(1, listOf("a")), pr(2, listOf("a", "c")))
        val keys = (1..40).map { "k$it..h$it" }
        val fill = Thread { counts.fill("acme/shop", keys) { _, _ -> Thread.sleep(1); 1 } }
        val lists = Thread { repeat(200) { counts.observe(prs, "acme/shop") } }
        fill.start(); lists.start(); fill.join(); lists.join()
        assertEquals(mapOf(2 to SeenParent(1, "a")) to keys.toSet(), counts.parentsIn("acme/shop") to counts.counts("acme/shop").keys)
    }

    @Test
    fun `only PRs still built on their parent get a key`() {
        fun pr(n: Int) = PullRequest(n, "t", "b$n", "h$n", "main", Person("a", "a"))
        assertEquals(mapOf(2 to "h1..h2"), StackStore.keys(listOf(pr(1), pr(2), pr(3), pr(4)), mapOf(2 to StackParent(1), 3 to StackParent(2, moved = true), 4 to StackParent(1, onBranch = true)))) // a moved PR and one stacked the host's way take the host's count
    }
}
