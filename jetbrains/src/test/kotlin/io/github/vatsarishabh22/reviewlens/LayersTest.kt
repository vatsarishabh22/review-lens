package io.github.vatsarishabh22.reviewlens

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** Each layer imports only the layers below it (CONTRIBUTING.md, Code): ui → services → host → core, impact → core. */
class LayersTest {
    private val root = Path.of("src/main/kotlin/io/github/vatsarishabh22/reviewlens")

    /** What each package may import of ours; only `host` reaches into a host's own package, and only a host's own package uses `host.http`. */
    private val allowed = mapOf(
        "core" to setOf("core"),
        "impact" to setOf("core", "impact"),
        "host" to setOf("core", "host", "host.github", "host.gitlab", "host.signin"),
        "host.http" to setOf("core", "host.http"),
        "host.signin" to setOf("core", "host.http", "host.signin"),
        "host.github" to setOf("core", "host.http", "host.signin", "host.github"),
        "host.gitlab" to setOf("core", "host.http", "host.signin", "host.gitlab"),
        "services" to setOf("core", "host", "impact", "services"),
        "ui" to setOf("core", "host", "impact", "services", "ui"),
    )

    private fun packageOf(file: Path) = root.relativize(file.parent).joinToString(".")

    /** [file]'s code lines: comments and its own `package` line don't count. */
    private fun code(file: Path) = Files.readAllLines(file).map { it.trim() }
        .filterNot { it.startsWith("package ") || it.startsWith("//") || it.startsWith("*") || it.startsWith("/*") }

    /** The packages of ours [file]'s code uses, by import or fully qualified name. */
    private fun uses(file: Path): List<String> = code(file)
        .flatMap { line -> Regex("""io\.github\.vatsarishabh22\.reviewlens\.([\w.]+)\.""").findAll(line).mapNotNull { m -> allowed.keys.sortedByDescending { it.length }.firstOrNull { (m.groupValues[1] + ".").startsWith("$it.") } }.toList() }

    /** Every use in [file] its layer may not make, as "File.kt → pkg". */
    private fun breaks(file: Path) = uses(file).filter { it !in allowed.getValue(packageOf(file)) }.map { "${file.fileName} → $it" }

    private fun sources() = Files.walk(root).use { s -> s.filter { it.toString().endsWith(".kt") }.toList() }

    @Test
    fun `every package is a known layer`() = assertEquals(emptyList<String>(), sources().map(::packageOf).distinct().filter { it !in allowed })

    @Test
    fun `no layer imports one above it`() = assertEquals(emptyList<String>(), sources().flatMap(::breaks))

    /** A host's own package (`host.github`, `host.gitlab`) is reached only through the picker; `host.http` and `host.signin` are every host's. */
    @Test
    fun `only ReviewHosts imports a host's package`() = assertEquals(listOf("ReviewHosts.kt"),
        sources().filter { file -> uses(file).any { it.startsWith("host.") && it != "host.http" && it != "host.signin" && it != packageOf(file) } }.map { it.fileName.toString() })

    /**
     * What only one host has stays in its own package, so a new host is a package of its own and a line in [ReviewHosts.kinds].
     * Here are the files still naming one and on how many lines, that list's aside: none may join or grow, and one cleaned leaves.
     */
    @Test
    fun `shared code names no host`() = assertEquals(sortedMapOf("CommentInlays.kt" to 1, "DeviceFlow.kt" to 4, "GitAccount.kt" to 1, "GitClient.kt" to 1, "GitRemotes.kt" to 1, "PrListView.kt" to 3, "ReviewHost.kt" to 1, "ReviewHosts.kt" to 5, "ReviewMeta.kt" to 5, "ReviewPanel.kt" to 1),
        sources().filter { packageOf(it) !in setOf("host.github", "host.gitlab") }.flatMap { file ->
            code(file).filterNot { it.startsWith("import ") || "kinds: List<HostKind> = listOf(" in it }.map { it.substringBefore(" // ").replace("io.github.vatsarishabh22", "") }
                .filter { Regex("""(?i:git ?hub|git ?lab|\bglab\b|\bghe\.|\bgh\b)|\bgh[A-Z]|Gh[A-Z]""").containsMatchIn(it) }.map { file.fileName.toString() }
        }.groupingBy { it }.eachCount().toSortedMap())

    /** Code names an action by its id (CONTRIBUTING.md): a typo makes `getAction` null and a balloon throw, or drops a hint's key in silence. */
    @Test
    fun `every action id in the code is declared in plugin_xml`() {
        val declared = Files.readString(Path.of("src/main/resources/META-INF/plugin.xml"))
        val named = sources().flatMap { file -> code(file).flatMap { line -> Regex(""""(ReviewLens\.\w+)"""").findAll(line).map { it.groupValues[1] } } }
        assertEquals(emptyList<String>(), named.filter { "id=\"$it\"" !in declared })
        assertEquals(true, named.size > 5) // the pattern still finds them
    }

    /** IntelliJ's process runner and logger (Cli runs git through them), and what this computer is (Machine asks); nothing else of the IDE, no UI. */
    private val coreMayUse = listOf("com.intellij.execution.", "com.intellij.openapi.diagnostic.", "com.intellij.util.system.OS", "com.intellij.util.EnvironmentUtil")

    /** By import or fully qualified name, as [uses] reads ours. */
    @Test
    fun `core uses no IntelliJ beyond its process runner and logger`() = assertEquals(emptyList<String>(),
        sources().filter { packageOf(it) == "core" }.flatMap { file ->
            code(file).flatMap { line -> Regex("""\b(?:com\.intellij|javax\.swing|java\.awt)\.[\w.]+""").findAll(line).map { it.value } }
                .filter { name -> coreMayUse.none(name::startsWith) }.map { "${file.fileName}: $it" }
        })

    /** Which system this is comes from IntelliJ's `OS` alone, and only as the default of an `os` parameter, so a test can ask for any (CONTRIBUTING.md). */
    @Test
    fun `the operating system is asked in one way, and passed in`() = assertEquals(emptyList<String>(),
        (sources() + Files.walk(Path.of("src/test/kotlin")).use { s -> s.filter { it.toString().endsWith(".kt") && it.fileName.toString() != "LayersTest.kt" }.toList() }).flatMap { file ->
            code(file).filter { line -> Regex("""os\.name|\bSystemInfo(Rt)?\b|File\.(separator|pathSeparator)""").containsMatchIn(line) || file.startsWith(root) && "OS.CURRENT" in line.replace("os: OS = OS.CURRENT", "") }
                .map { "${file.fileName}: ${it.take(120)}" }
        })

    /** A project in WSL isn't on the IDE's computer: only [Machine] says a home folder or a variable, and nothing picks the IDE's own for it. The proxy is the IDE's: it makes the calls. */
    @Test
    fun `what a project's computer holds is asked of its Machine alone`() = assertEquals(emptyList<String>(),
        sources().filter { it.fileName.toString() !in setOf("Machine.kt", "HostHttp.kt") }.flatMap { file -> code(file).filter { Regex("""user\.home|EnvironmentUtil|getenv|Machine\.LOCAL""").containsMatchIn(it) }.map { "${file.fileName}: ${it.take(120)}" } })

    /** Keys are written as the user's own keymap and system have them (`keyHint`), never typed into a text. */
    @Test
    fun `no text names a Mac key`() = assertEquals(emptyList<String>(),
        sources().flatMap { file -> code(file).map { it.substringBefore(" // ") }.filter { Regex("\"[^\"]*[⌥⌘⇧][^\"]*\"").containsMatchIn(it) }.map { "${file.fileName}: ${it.take(120)}" } })
}
