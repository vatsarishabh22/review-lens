package io.github.vatsarishabh22.reviewlens

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import io.github.vatsarishabh22.reviewlens.host.gitlab.GlabToken
import io.github.vatsarishabh22.reviewlens.host.sshGreeting
import java.nio.file.Files
import java.nio.file.Path

/**
 * A project inside WSL (Linux inside Windows), from an IDE on Windows: git, gh, glab and ssh are that Linux's, and so are the
 * accounts and settings Review Lens reads for them. Its CI job makes the Linux, with other logins than Windows has,
 * and names its home folder in `REVIEW_LENS_WSL`; without that there is nothing to ask.
 */
class WslTest : BasePlatformTestCase() {
    /** The platform's tests ask for a helper JetBrains doesn't ship: the shipped one, which puts its agent into the Linux, takes its place. */
    private fun shippedAgent() {
        val loader = PluginManagerCore.plugins.first { it.pluginId.idString == "intellij.platform.ijent.impl" }.pluginClassLoader!!
        @Suppress("UNCHECKED_CAST") val type = Class.forName("com.intellij.platform.ijent.IjentExecFileProvider", true, loader) as Class<Any>
        val shipped = Class.forName("com.intellij.platform.ijent.impl.ProductionIjentExecFileProvider", true, loader).getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        ApplicationManager.getApplication().replaceService(type, shipped, testRootDisposable)
    }

    private var steps = 0
    private val began = System.nanoTime()

    /** Its CI log shows this as it runs: how far it is, and what it waits for if it hangs. 27 steps: 13 answers twice, and the project opened between. */
    private fun say(now: String) {
        val esc = "\u001b["; val spent = (System.nanoTime() - began) / 1_000_000_000; val full = steps * 30 / 27
        println("${esc}42m${" ".repeat(full)}${esc}100m${" ".repeat(30 - full)}${esc}0m ${esc}1m${"%3d".format(steps * 100 / 27)}%${esc}0m | step $steps of 27 | ${spent / 60}m ${"%02d".format(spent % 60)}s | ${esc}36m$now${esc}0m")
    }

    override fun setUp() { if (System.getenv("REVIEW_LENS_WSL") != null) endIfHung(); super.setUp() }

    /** Once hung for its job's whole 45 minutes with nothing said: after 8 (it takes about half of one), where every thread stands, and the end. */
    private fun endIfHung() = kotlin.concurrent.thread(isDaemon = true) {
        Thread.sleep(8 * 60_000L); say("hung: every thread")
        Thread.getAllStackTraces().forEach { (t, at) -> println("\n${t.name} ${t.state}\n" + at.joinToString("\n") { "    $it" }) }
        System.out.flush(); Runtime.getRuntime().halt(1)
    }

    private fun answers(home: Path): String {
        val shop = home.resolve("shop"); val on = GitClient(shop).machine
        val said = linkedMapOf<String, () -> Any?>(
            "commands run on" to { runCli(shop, "uname") },
            "one Linux, asked once" to { GitClient(home.resolve("tree")).machine === on },
            "its system and home" to { "${on.os} ${on.home}" },
            "a command's variable" to { on.variable("HOME") },
            "gh's folder" to { GitHubKind.ghConfigDir(on) == home.resolve(".config/gh") },
            "gh's accounts" to { GitHubKind.held("github.com", on).map { it.login } },
            "the accounts to pick from" to { ReviewHosts.held(GitClient(shop), "github.com", null, null).map { "${it.login} ${it.from}" } },
            "glab's token" to { GlabToken(on, "gitlab.example.com").token(10_000) },
            "the ssh alias" to { runCli(shop, "ssh", "-G", "work").lines().first { it.startsWith("hostname ") } },
            "git's ssh key" to { sshGreeting("git@github.com:acme/shop.git", on.home, "ssh -i ~/.ssh/id_work")!![2] },
            "a file in the checkout" to { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(shop.resolve("a.py"))!!.let { GitClient.forProject(shop.toString().replace('\\', '/')).within(it.path) } },
            "a review, work parked and back" to { review(GitClient(shop)) + " mine=${Files.exists(shop.resolve("mine.txt"))}" },
            "a review in a worktree" to { review(GitClient(home.resolve("tree"))) },
        )
        return said.map { (what, ask) -> say("asking: $what"); "$what: ${runCatching(ask).getOrElse { "FAILED $it" }}".also { steps++ } }.joinToString("\n")
    }

    private fun review(git: GitClient): String {
        val target = ReviewTarget.forBranch("feat", "main"); val before = git.currentRef()
        ReviewLifecycle(git).start(target, git.revParse("feat"))
        val meta = ReviewMeta(target, ScopeRange(git.revParse("main"), git.revParse("feat")), "All commits (1)", seenHead = git.revParse("feat"))
        val during = "${git.currentRef()} ${Files.readString(git.root.resolve("a.py")).trim()} saved=${ReviewMeta.change(git, target.key) { meta } == ReviewMeta.load(git, target.key)}"
        return "$during ${ReviewLifecycle(git).exit().restored} ${git.currentRef() == before}"
    }

    fun `test a project inside WSL is read from its Linux, before the IDE opens it and after`() {
        val home = Path.of(System.getenv("REVIEW_LENS_WSL") ?: return)
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, home.toString().replace('\\', '/'))
        shippedAgent()
        val wanted = """
            commands run on: Linux
            one Linux, asked once: true
            its system and home: Linux /home/dev
            a command's variable: /home/dev
            gh's folder: true
            gh's accounts: [linux-user]
            the accounts to pick from: [linux-user [gh]]
            glab's token: glpat-made-up-linux
            the ssh alias: hostname linux.example
            git's ssh key: /home/dev/.ssh/id_work
            a file in the checkout: a.py
            a review, work parked and back: review/branch-feat two saved=true RESTORED true mine=true
            a review in a worktree: review/branch-feat two saved=true NOTHING_TO_RESTORE true
        """.trimIndent()
        assertEquals(wanted, answers(home))
        say("opening the project"); PlatformTestUtil.loadAndOpenProject(home.resolve("shop"), testRootDisposable); steps++
        assertEquals("its project open", wanted, answers(home)); say("finished")
    }
}
