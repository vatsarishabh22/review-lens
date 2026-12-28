package io.github.vatsarishabh22.reviewlens

import com.intellij.testFramework.LightVirtualFile
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.vatsarishabh22.reviewlens.core.GitClient
import io.github.vatsarishabh22.reviewlens.services.ReviewService
import java.lang.reflect.Proxy
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.Path

/** Windows writes a folder with `\`, the IDE writes its files with `/` everywhere: asked on every system, as only Windows' own run saw it. */
class WindowsPathTest : BasePlatformTestCase() {
    private object Windows : FileSystem() {
        override fun getSeparator() = "\\"
        override fun isOpen() = true
        override fun isReadOnly() = false
        override fun close() = Unit
        override fun provider() = error("unused")
        override fun getRootDirectories(): Iterable<Path> = emptyList()
        override fun getFileStores(): Iterable<FileStore> = emptyList()
        override fun supportedFileAttributeViews() = emptySet<String>()
        override fun getPath(first: String, vararg more: String) = error("unused")
        override fun getPathMatcher(syntaxAndPattern: String) = error("unused")
        override fun getUserPrincipalLookupService() = error("unused")
        override fun newWatchService() = error("unused")
    }

    /** [folder] as Windows' own path says it, which no other system can make. */
    private fun windows(folder: String) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Path::class.java)) { _, m, _ ->
        when (m.name) { "toString" -> folder; "getFileSystem" -> Windows; else -> error("${m.name} isn't the way a Windows folder is compared") }
    } as Path

    private fun open(path: String) = object : LightVirtualFile("a.py") { override fun getPath() = path }

    fun `test an open file is found in a Windows checkout, one at the top of a drive too, and none outside it`() {
        val service = ReviewService.of(project); val before = service.git
        fun found(root: String, file: String) = try { service.git = GitClient(windows(root)); service.relativePath(open(file)) } finally { service.git = before }
        assertEquals(listOf("src/a.py", "src/a.py", null, null),
            listOf(found("C:\\work\\shop", "C:/work/shop/src/a.py"), found("D:\\", "D:/src/a.py"), found("C:\\work\\shop", "C:/work/shop-2/a.py"), found("D:\\", "C:/src/a.py")))
    }
}
