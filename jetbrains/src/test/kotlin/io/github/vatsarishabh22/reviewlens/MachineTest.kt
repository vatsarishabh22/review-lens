package io.github.vatsarishabh22.reviewlens

import com.intellij.util.system.OS
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** The computer a project lives on: the IDE's own, or a WSL folder's Linux, whose real answers `WslTest` reads on CI. */
class MachineTest {
    private val folder = Files.createTempDirectory("machine").toRealPath()

    @Test
    fun `a Linux says its home, its folders and its variables, a value of several lines whole`() {
        val linux = Machine.inside(folder.resolve("shop")) { "HOME=/home/dev\u0000GH_CONFIG_DIR=/cfg/gh\u0000KEYS=a=1\nb=2\u0000" }
        assertEquals(listOf(OS.Linux, "/home/dev", folder.root.resolve("home/dev"), "a=1\nb=2", null, folder.root.resolve("cfg/gh")),
            listOf(linux.os, linux.home, linux.path(linux.home), linux.variable("KEYS"), linux.variable("AppData"), GitHubKind.ghConfigDir(linux)))
    }

    @Test
    fun `a Linux that can't be asked is said, never answered for by the IDE's own computer`() =
        assertEquals(listOf("wsl stopped", "The project's Linux named no home folder"),
            listOf({ throw CliException("wsl stopped") }, { "PATH=/bin\u0000" }).map { ask: () -> String -> runCatching { Machine.inside(folder, ask) }.exceptionOrNull()?.message })

    @Test
    fun `a folder of this computer is on the IDE's own`() = assertSame(Machine.LOCAL, Machine.of(folder))

    @Test
    fun `gh's accounts are the ones on the project's computer`() {
        fun on(login: String): Machine { val home = Files.createDirectories(folder.resolve(login)); Files.createDirectories(home.resolve(".config/gh"))
            Files.writeString(home.resolve(".config/gh/hosts.yml"), "github.com:\n    users:\n        $login:\n"); return Machine(OS.Linux, home.toString(), { null }) }
        assertEquals(listOf("linux-user", "other-user"), listOf(on("linux-user"), on("other-user")).map { GitHubKind.held("github.com", it).single() }.map { a: HeldAccount -> a.login })
    }
}
