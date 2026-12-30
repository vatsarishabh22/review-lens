package io.github.vatsarishabh22.reviewlens

import com.intellij.util.system.OS
import io.github.vatsarishabh22.reviewlens.core.*
import org.junit.Assert.assertEquals
import org.junit.Test

/** Real git 2.x output; `git diff --raw/--numstat` and `blame --porcelain` are spec/cases/git-*.json. */
class GitParsersTest {
    @Test
    fun `changed lines read -U0 hunks per file, both sides, a deleted and a renamed file included`() {
        val diff = """
            diff --git app.py app.py
            index 1111111..2222222 100644
            --- app.py
            +++ app.py
            @@ -4 +4 @@ def apply(order):
            -    return 1
            +    return 2
            @@ -9,2 +8,0 @@ def run():
            -    a = 1
            -    b = 2
            @@ -20,0 +20,3 @@
            +x = 1
            +y = 2
            +z = 3
            diff --git old.py old.py
            deleted file mode 100644
            --- old.py
            +++ /dev/null
            @@ -1,2 +0,0 @@
            -def legacy():
            -    pass
            diff --git a.py b.py
            similarity index 90%
            rename from a.py
            rename to b.py
            --- a.py
            +++ b.py
            @@ -3 +3 @@
            -    v = 1
            +    v = 2
        """.trimIndent()
        val changes = parseChangedLines(diff)
        assertEquals(LineChanges("app.py", setOf(4, 20, 21, 22), setOf(4, 9, 10)), changes["app.py"])
        assertEquals(LineChanges("old.py", emptySet(), setOf(1, 2)), changes["old.py"])
        assertEquals(LineChanges("a.py", setOf(3), setOf(3)), changes["b.py"])
    }

    @Test
    fun `whatever git writes around a file's name, its lines are found by it, by git's defaults and not the user's`() {
        val dir = java.nio.file.Files.createTempDirectory("lines"); fun git(vararg a: String) = runCli(dir, "git", "-c", "user.name=t", "-c", "user.email=t@t", *a)
        fun write(name: String, vararg lines: String) = java.nio.file.Files.writeString(dir.resolve(name), lines.joinToString("\n", postfix = "\n"))
        val kept = (1..4).map { "kept line number $it" }.toTypedArray(); val gone = (1..6).map { "gone line number $it" }.toTypedArray(); val new = (1..6).map { "fresh words at $it" }.toTypedArray()
        val quoted = "a\"b\\.py".takeIf { OS.CURRENT != OS.Windows } // a name Windows allows no file
        git("init", "-q"); write("my file.py", "a", "b", "c", "d"); quoted?.let { write(it, "a") }; write("moved.py", *kept, *gone); write("moved too.py", *kept.map { "$it, too" }.toTypedArray(), *gone); write("same.py", "one", "two", "three"); git("add", "."); git("commit", "-qm", "a")
        write("my file.py", "a", "x", "b", "c", "y", "d"); quoted?.let { write(it, "a", "z") }; git("mv", "moved.py", "to.py"); write("to.py", *new, *kept); git("mv", "moved too.py", "to too.py"); write("to too.py", *new, *kept.map { "$it, too" }.toTypedArray()); git("mv", "same.py", "kept as is.py"); git("add", "."); git("commit", "-qm", "b")
        git("config", "diff.interHunkContext", "9"); git("config", "diff.renameLimit", "1")
        val range = ScopeRange(git("rev-parse", "HEAD~1"), git("rev-parse", "HEAD")); fun lines(alike: Int) = GitClient(dir).changedLines(range, alike)
        assertEquals(LineChanges("my file.py", setOf(2, 5), emptySet()), lines(50)["my file.py"])
        quoted?.let { assertEquals("a name git quotes", LineChanges(it, setOf(2), emptySet()), lines(50)[it]) }
        assertEquals("only renamed", LineChanges("same.py", emptySet(), emptySet()), lines(50)["kept as is.py"])
        assertEquals("little alike: another file to git, a renamed one to GitLab", listOf(null, "moved.py"), listOf(50, 30).map { lines(it)["to.py"]?.oldPath })
        dir.toFile().deleteRecursively()
    }
}
