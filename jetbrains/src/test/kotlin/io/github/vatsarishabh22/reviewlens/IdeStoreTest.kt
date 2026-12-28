package io.github.vatsarishabh22.reviewlens

import com.intellij.credentialStore.CredentialStore
import com.intellij.credentialStore.EncryptionSpec
import com.intellij.credentialStore.getDefaultEncryptionType
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import io.github.vatsarishabh22.reviewlens.host.signin.AccountRowsFile
import io.github.vatsarishabh22.reviewlens.host.signin.Accounts
import io.github.vatsarishabh22.reviewlens.host.signin.BoundedVault
import io.github.vatsarishabh22.reviewlens.host.signin.IdeVault
import io.github.vatsarishabh22.reviewlens.host.signin.Tokens
import java.nio.file.Files
import java.nio.file.Path

/**
 * The accounts in the IDE's own encrypted password file, the store it uses on Windows and where a Linux has no keyring
 * (spec/gitlab.md, Signing in, step 3): the real file, its key encrypted as this system does it (Windows' own encryption there).
 */
class IdeStoreTest : BasePlatformTestCase() {
    /** Internal to the platform: reached by name, in this test only. */
    private val fileStore = Class.forName("com.intellij.credentialStore.keePass.KeePassCredentialStore")

    fun `test accounts in the IDE's password file outlive a restart, and a Sign out of one leaves the other`() {
        val dir = Files.createTempDirectory("rl-store")
        /** One run of the IDE: the store opened, [work] done, the store saved and closed. */
        fun <T> ide(work: (Accounts) -> T): T = (fileStore.getConstructor(Path::class.java, Path::class.java).newInstance(dir.resolve("c.kdbx"), dir.resolve("c.pwd")) as CredentialStore).let { store ->
            try { work(Accounts(BoundedVault(IdeVault({ store })), AccountRowsFile { dir.resolve("accounts.json") })).also { fileStore.getMethod("save", EncryptionSpec::class.java).invoke(store, EncryptionSpec(getDefaultEncryptionType(), null)) } } finally { (store as AutoCloseable).close() }
        }
        fun tokens(a: Accounts) = listOf("octo", "alex").map { a.tokens("github.com", it) }
        try {
            val octo = Tokens("tok-octo", "ref-octo"); val alex = Tokens("tok-alex", "ref-alex")
            ide { it.save("github.com", "octo", octo); it.save("github.com", "alex", alex) }
            assertEquals("after a restart", listOf(octo, alex), ide(::tokens))
            val onDisk = Files.list(dir).use { files -> files.toList().joinToString { String(Files.readAllBytes(it), Charsets.ISO_8859_1) } }
            assertFalse("a token readable on disk", "tok-" in onDisk || "ref-" in onDisk)
            ide { it.signOut("github.com", "octo") }
            assertEquals("after the Sign out and a restart", listOf(null, alex), ide(::tokens))
        } finally { dir.toFile().deleteRecursively() }
    }
}
