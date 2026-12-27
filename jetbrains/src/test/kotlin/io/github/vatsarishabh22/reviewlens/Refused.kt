package io.github.vatsarishabh22.reviewlens

import com.intellij.util.system.OS
import java.io.File

/** Whether this folder takes writes, as a full disk refuses them; on Windows, where a folder's read-only mark stops none, by its access list. */
fun File.takesWrites(yes: Boolean, os: OS = OS.CURRENT) {
    if (os != OS.Windows) { check(setWritable(yes)); return }
    val inside = listFiles().orEmpty().filter { it.isFile }
    deny(this, yes, "WD,AD,DC") // add a file, add a folder, delete what's inside
    inside.forEach { deny(it, yes, "DE") } // a file's own right to go counts too there
    if (yes) File.createTempFile("unlocked", null, this).run { writeText("x"); check(delete()) } // a folder left locked fails here, not in a later test
}

/** Whether this file can be read. */
fun File.takesReads(yes: Boolean, os: OS = OS.CURRENT) = if (os == OS.Windows) deny(this, yes, "RD") else check(setReadable(yes))

/**
 * Denies this user [rights] on [path], or takes every such denial off again ([lift]), by Windows' own tool: Java's access list
 * is written back whole, its inherited entries as the folder's own, and files made there later couldn't be written (seen on CI).
 */
private fun deny(path: File, lift: Boolean, rights: String) {
    val me = System.getProperty("user.name")
    val run = ProcessBuilder(listOf("icacls", path.path) + if (lift) listOf("/remove:d", me) else listOf("/deny", "$me:($rights)")).redirectErrorStream(true).start()
    val said = run.inputStream.bufferedReader().readText()
    check(run.waitFor() == 0) { "icacls on $path: $said" }
}
