package io.github.vatsarishabh22.reviewlens

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.intellij.util.EnvironmentUtil
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.system.measureTimeMillis

/**
 * A project inside WSL (Linux inside Windows), seen from an IDE on Windows. For now it only writes down what each step
 * answers there (`build/wsl.txt`), so the design leans on what was seen; its CI job makes the Linux and names its home
 * folder in `REVIEW_LENS_WSL`, and without that there is nothing to ask.
 */
class WslTest : BasePlatformTestCase() {
    /** Written as it goes: a step that breaks the run leaves what came before it. */
    private fun say(line: String) { println(line); Files.writeString(Path.of("build/wsl.txt"), "$line\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND) }

    /** The platform's tests ask for a helper JetBrains doesn't ship: the shipped one, which puts its agent into the Linux, takes its place. */
    private fun shippedAgent() {
        val api = "com.intellij.platform.ijent.IjentExecFileProvider"
        val loader = PluginManagerCore.plugins.first { it.pluginId.idString == "intellij.platform.ijent.impl" }.pluginClassLoader!!
        @Suppress("UNCHECKED_CAST") val type = Class.forName(api, true, loader) as Class<Any>
        val shipped = Class.forName("com.intellij.platform.ijent.impl.ProductionIjentExecFileProvider", true, loader).getDeclaredConstructor().apply { isAccessible = true }.newInstance()
        ApplicationManager.getApplication().replaceService(type, shipped, testRootDisposable)
    }

    private fun note(what: String, ask: () -> Any?) {
        var answer: Any? = null
        val ms = measureTimeMillis { answer = runCatching(ask).getOrElse { "FAILED ${it.javaClass.simpleName}: ${it.message} | ${(it as? CliException)?.stderr.orEmpty()}" } }
        say("$what ($ms ms): ${answer.toString().replace("\n", " ⏎ ").take(400)}")
    }

    private fun lookAt(home: Path) {
        val shop = home.resolve("shop")
        note("system a command runs on") { runCli(shop, "uname", "-a") }
        note("git") { runCli(shop, "git", "--version") }
        note("gh") { runCli(shop, "gh", "--version").lines().first() }
        note("gh from the IDE's home folder") { runCli(Path.of(System.getProperty("user.home")), "gh", "--version").lines().first() }
        note("home a command sees") { runCli(shop, "printenv", "HOME") }
        note("the login shell's own variable, seen by a command") { runCli(shop, "printenv", "RL_FROM") }
        note("the same through a login shell") { runCli(shop, "bash", "-lc", "echo \$RL_FROM") }
        note("the IDE's environment: HOME, RL_FROM, AppData") { listOf("HOME", "RL_FROM", "AppData").map(EnvironmentUtil::getValue) }
        note("the ssh alias, from whose settings") { runCli(shop, "ssh", "-G", "work").lines().first { it.startsWith("hostname ") } }
        note("gh's folder as Review Lens finds it") { GitHubKind.ghConfigDir() }
        note("gh's accounts as Review Lens reads them") { GitHubKind.held("github.com") }
        note("the checkout's folder") { GitClient.forProject(shop.toString()).root }
        note("the same, the IDE's spelling of the project") { GitClient.forProject(shop.toString().replace('\\', '/')).root }
        note("git's own folder") { GitClient(shop).gitDir }
        note("git's own folder, in a worktree") { GitClient(home.resolve("tree")).gitDir.let { "$it there=${Files.exists(it)}" } }
        note("a file's path in the IDE") { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(shop.resolve("a.py"))?.path }
        note("that file within the checkout") { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(shop.resolve("a.py"))?.let { GitClient.forProject(shop.toString()).within(it.path) } }
        note("ten git calls") { repeat(10) { runCli(shop, "git", "rev-parse", "HEAD") } }
        note("a review started and exited") {
            val git = GitClient(shop); val target = ReviewTarget.forBranch("feat", "main")
            ReviewLifecycle(git).start(target, git.revParse("feat"))
            val on = "${git.currentRef()} ${Files.readString(shop.resolve("a.py")).trim()} parked=${!Files.exists(shop.resolve("mine.txt"))}"
            ReviewMeta.change(git, target.key) { ReviewMeta(target, ScopeRange(git.revParse("main"), git.revParse("feat")), "All commits (1)", seenHead = git.revParse("feat")) }
            "$on saved=${ReviewMeta.load(git, target.key)?.scopeLabel} | ${ReviewLifecycle(git).exit()} ${git.currentRef()} back=${Files.exists(shop.resolve("mine.txt"))}"
        }
        note("the same in a worktree") {
            val git = GitClient(home.resolve("tree")); ReviewLifecycle(git).start(ReviewTarget.forBranch("feat", "main"), git.revParse("feat"))
            "record at ${ReviewLifecycle(git).stateFile} | ${ReviewLifecycle(git).exit()}"
        }
    }

    fun `test what a project inside WSL answers`() {
        val home = Path.of(System.getenv("REVIEW_LENS_WSL") ?: return)
        com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess.allowRootAccess(testRootDisposable, home.toString().replace('\\', '/'))
        shippedAgent()
        say("== no project open there"); lookAt(home)
        say("== its project open"); PlatformTestUtil.loadAndOpenProject(home.resolve("shop"), testRootDisposable).let { p -> note("the project's folder as the IDE says it") { p.basePath } }; lookAt(home)
    }
}
