package io.github.vatsarishabh22.reviewlens

import com.intellij.util.system.OS
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView

/** Whether this folder takes writes, as a full disk refuses them; on Windows, where a folder's read-only mark stops none, by its access list. */
fun File.takesWrites(yes: Boolean, os: OS = OS.CURRENT) {
    if (os != OS.Windows) { check(setWritable(yes)); return }
    val inside = Files.list(toPath()).use { it.toList() }
    deny(toPath(), yes, AclEntryPermission.ADD_FILE, AclEntryPermission.ADD_SUBDIRECTORY, AclEntryPermission.DELETE_CHILD)
    inside.filter(Files::isRegularFile).forEach { deny(it, yes, AclEntryPermission.DELETE) } // a file's own right to go counts too there
}

/** Whether this file can be read. */
fun File.takesReads(yes: Boolean, os: OS = OS.CURRENT) = if (os == OS.Windows) deny(toPath(), yes, AclEntryPermission.READ_DATA) else check(setReadable(yes))

/** Denies this user [what] on [path], or takes every such denial off again ([lift]). */
private fun deny(path: Path, lift: Boolean, vararg what: AclEntryPermission) {
    val view = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
    val me = path.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
    val others = view.acl.filterNot { it.type() == AclEntryType.DENY && it.principal() == me }
    view.acl = if (lift) others else listOf(AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(me).setPermissions(*what).build()) + others
}
