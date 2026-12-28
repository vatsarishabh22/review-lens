package io.github.vatsarishabh22.reviewlens.core

import com.google.gson.GsonBuilder
import com.intellij.openapi.diagnostic.logger
import java.io.IOException

/**
 * `.git/review-lens/<name>`, what this checkout remembers of [what] (spec/README.md, One writer per store): the one way it
 * is read and written. What it holds, and what to do when it can't be read, is its owner's to say.
 */
class ProjectFile<T : Any>(private val git: GitClient, private val name: String, private val what: String, private val shape: Class<T>) {
    private val file get() = git.gitDir.resolve("review-lens/$name")

    /** What the file holds; null with none, or one damaged. Throws when it is there but can't be read: never taken as nothing remembered. */
    fun read(): T? = readIfThere(file) { "Couldn't read $what (.git/review-lens/$name)" }?.let { text -> runCatching { GSON.fromJson(text, shape) }.getOrNull() }

    /** Replaces what the file holds with what [to] makes of it, null leaving it; whether it wrote. Throws, writing nothing, when it can't be read or written. */
    fun change(to: (T?) -> T?): Boolean = synchronized(LOCK) {
        val next = to(read()) ?: return false
        try { writeWhole(file, GSON.toJson(next)) }
        catch (e: IOException) { logger<ProjectFile<*>>().info("$name not written", e); throw CliException("Couldn't save $what (.git/review-lens/$name)") }
        true
    }

    private companion object {
        val GSON = GsonBuilder().setPrettyPrinting().create()

        /** One change at a time, so none lands between another's read and its write. ponytail: one lock for every file, in this IDE only: a lock on disk if two IDEs on one checkout ever lose an answer. */
        val LOCK = Any()
    }
}
