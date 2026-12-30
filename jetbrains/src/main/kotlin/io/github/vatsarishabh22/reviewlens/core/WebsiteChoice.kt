package io.github.vatsarishabh22.reviewlens.core

/** `.git/review-lens/website.json` (spec/gitlab.md, Setting up a project): which website this checkout is reviewed on, by its remote's name. */
class WebsiteChoice(git: GitClient) {
    /** The file's shape. */
    private class Saved(val remote: String? = null)

    private val file = ProjectFile(git, "website.json", "which website you review on", Saved::class.java)

    /** The remote you picked; null before any answer, or when it can't be read: you are asked again. */
    fun remote(): String? = runCatching { file.read()?.remote }.getOrNull()

    fun choose(remote: String) { file.change { Saved(remote) } }
}
