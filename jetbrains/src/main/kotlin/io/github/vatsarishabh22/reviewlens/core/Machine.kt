package io.github.vatsarishabh22.reviewlens.core

import com.intellij.execution.wsl.WslPath
import com.intellij.util.EnvironmentUtil
import com.intellij.util.system.OS
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The computer a project lives on, for what its tools (git, gh, glab, ssh) keep there: its [os], its [home] folder and its
 * environment, each as a command run in the project sees them. The IDE's own, but for a folder inside WSL opened from Windows:
 * that is a Linux of its own, where the IDE runs such a command (measured on Windows Server 2025, PyCharm 2026.1.5).
 */
class Machine(
    val os: OS = OS.CURRENT,
    /** As its own commands write it: `/home/me` in WSL, where [path] says it as the IDE does. */
    val home: String = System.getProperty("user.home"),
    private val environment: (String) -> String? = EnvironmentUtil::getValue,
    private val here: (String) -> Path = Path::of,
) {
    /** The environment variable [name], or null. */
    fun variable(name: String): String? = environment(name)

    /** A [folder] or file as this computer names it, for the IDE to read. */
    fun path(folder: String): Path = here(folder)

    companion object {
        /** The IDE's own computer. */
        val LOCAL = Machine()

        // ponytail: kept until the IDE closes; a variable changed in that Linux shows after a restart, as the IDE's own do
        private val linux = ConcurrentHashMap<Path, Machine>()

        /** The computer [folder] is on. For a folder in WSL the first call runs a command there, and throws when it fails: never Windows' answers instead. Off EDT. */
        fun of(folder: Path): Machine = if (WslPath.isWslUncPath(folder.toString())) linux.computeIfAbsent(folder.root) { inside(folder) } else LOCAL

        /** The Linux [folder] is in, asked with one command, as git is: what fails one fails the other. `-0`: a value may have lines of its own. ponytail: a command's variables, so not those `~/.profile` sets (measured); gh there doesn't see them either. */
        internal fun inside(folder: Path, printed: () -> String = { runCli(folder, "env", "-0") }): Machine {
            val all = printed().split('\u0000').filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            return Machine(OS.Linux, all["HOME"] ?: throw CliException("The project's Linux named no home folder"), all::get) { folder.root.resolve(it.trimStart('/')) }
        }
    }
}
