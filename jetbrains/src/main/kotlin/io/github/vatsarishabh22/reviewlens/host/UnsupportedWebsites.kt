package io.github.vatsarishabh22.reviewlens.host

import java.net.URLEncoder

/**
 * The public websites known by name that no kind here works with yet (spec/gitlab.md, Picking the host, step 4), and how one is asked
 * for. A new [io.github.vatsarishabh22.reviewlens.core.HostKind] with an app on one is asked first, so its line here only has to go.
 */
object UnsupportedWebsites {
    /** What they call themselves, to choose from. */
    val names = listOf("Bitbucket", "Azure DevOps", "Codeberg", "Gitea")

    /** What the website at [server] calls itself; null when it isn't one of them. */
    fun nameOf(server: String): String? = when {
        server == "bitbucket.org" || server == "altssh.bitbucket.org" -> "Bitbucket"
        server == "dev.azure.com" || server == "ssh.dev.azure.com" || server.endsWith(".visualstudio.com") -> "Azure DevOps"
        server == "codeberg.org" -> "Codeberg"
        server == "gitea.com" -> "Gitea"
        else -> null
    }

    /** A new issue on Review Lens's own page asking for [name], or for a website it doesn't name: never give it a server, which may be a company's. */
    fun requestPage(name: String?): String {
        fun said(text: String) = URLEncoder.encode(text, Charsets.UTF_8).replace("+", "%20")
        val body = if (name != null) "I review on $name and would like Review Lens to work with it." else "Which website is it? This page is public, so leave out your company's address."
        return "https://github.com/vatsarishabh22/review-lens/issues/new?title=${said("Support ${name ?: "another website"}")}&body=${said(body)}"
    }
}
