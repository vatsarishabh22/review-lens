package io.github.vatsarishabh22.reviewlens.core

import com.google.gson.Gson
import java.nio.file.Files

/** `.git/review-lens/listed.json` (spec/README.md, Forks): the repository picked in a fork's list header, kept per checkout. */
class ListedPick(private val git: GitClient) {
    /** The file's shape. */
    private class Saved(val repo: String? = null)

    private val file get() = git.gitDir.resolve("review-lens/listed.json")

    /** The picked repository's full path (`acme/shop`); null before any pick. */
    fun repo(): String? = runCatching { Gson().fromJson(Files.readString(file), Saved::class.java)?.repo }.getOrNull()

    /** Remembers [repo]; null forgets the pick, so gh's choice is listed again. */
    fun pick(repo: String?) { if (repo == null) Files.deleteIfExists(file) else writeWhole(file, Gson().toJson(Saved(repo))) }
}
