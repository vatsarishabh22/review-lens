package io.github.vatsarishabh22.reviewlens

import com.google.gson.Gson
import com.google.gson.JsonParser
import io.github.vatsarishabh22.reviewlens.core.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** spec/fixtures is the state every editor shares: the real readers must load each file and lose no field. */
class SpecFixturesTest {

    private val fixtures: Path = Path.of("../spec/fixtures")
    private val repo: Path = Files.createTempDirectory("review-lens-spec").also {
        check(ProcessBuilder("git", "init", "-q").directory(it.toFile()).start().waitFor() == 0)
    }
    private val git = GitClient(repo)

    private fun install(name: String): String {
        val text = Files.readString(fixtures.resolve(name))
        Files.createDirectories(git.gitDir.resolve("review-lens"))
        Files.writeString(git.gitDir.resolve("review-lens/$name"), text)
        return text
    }

    private fun assertSameJson(expected: String, actual: Any) =
        assertEquals(JsonParser.parseString(expected), JsonParser.parseString(Gson().toJson(actual)))

    @Test
    fun `active review loads whole`() {
        val text = install("active.json")
        assertSameJson(text, ReviewLifecycle(git).active()!!)
    }

    @Test
    fun `the stacked PRs' counts load whole`() {
        val text = install("stacks.json")
        val store = StackStore(git)
        assertSameJson(text, mapOf("seen" to listOf("github.com/acme/shop", "github.com/me/shop").associateWith(store::parentsIn), "counts" to mapOf("github.com/acme/shop" to store.counts("github.com/acme/shop"))))
    }

    @Test
    fun `a fork's pick of the listed repository loads whole`() {
        val text = install("listed.json")
        assertSameJson(text, mapOf("repos" to mapOf("github.com" to ListedPick(git).repo("github.com"))))
    }

    @Test
    fun `the repository's remembered account loads through its reader`() {
        install("account.json")
        assertEquals(listOf("octo-reviewer", "Review Lens", null, null, "octo-reviewer", "glab"), AccountFile(git).let { listOf(it.login("github.com"), it.via("github.com"), it.signedOut("github.com"), it.login("gitlab.com"), it.signedOut("gitlab.com"), it.leftVia("gitlab.com", "octo-reviewer")) })
    }

    @Test
    fun `the website reviewed on loads whole`() {
        val text = install("website.json")
        assertSameJson(text, mapOf("remote" to WebsiteChoice(git).remote()))
    }

    @Test
    fun `every PR and branch state file loads whole`() {
        val files = Files.list(fixtures).use { s -> s.map { it.fileName.toString() }.filter { it != "active.json" && it != "stacks.json" && it != "listed.json" && it != "account.json" && it != "website.json" }.toList() }
        assertTrue("no fixtures found in $fixtures", files.isNotEmpty())
        for (name in files) assertSameJson(install(name), ReviewMeta.load(git, name.removeSuffix(".json"))!!)
    }
}
