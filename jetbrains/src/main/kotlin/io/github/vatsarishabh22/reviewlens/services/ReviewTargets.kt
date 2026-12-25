package io.github.vatsarishabh22.reviewlens.services

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.*

/** A row of the panel's list: a PR from the host, or a remote branch when the host can't list PRs ([pr] is null); [parent] in a stack. */
data class ListedTarget(val target: ReviewTarget, val title: String, val pr: PullRequest?, val parent: StackParent? = null) {
    val requested get() = pr?.requested == true
}

/**
 * The panel's rows; [branchesOnly] when the host could not list PRs, so the panel says why it shows branches (even none);
 * [stacks]: the rows built on one another, each bottom first; [stackKeys]: a stacked PR's key in [StackStore].
 */
data class Listing(
    val targets: List<ListedTarget>, val branchesOnly: Boolean, val hostName: String,
    val stacks: List<List<ListedTarget>> = emptyList(), val stackKeys: Map<Int, String> = emptyMap(),
    /** Why the host listed nothing, when the user can act on it ("Update gh …"). */
    val why: String? = null,
    /** What the header's switch offers, and [listed], the repository shown (spec/README.md, Forks). */
    val switch: Switch = Switch(), val listed: String? = null,
    /** The host that listed these PRs: what follows from the list (counts, changed since) asks it, never a newer pick. */
    val host: ReviewHost? = null,
    /** What origin's kind of host calls a review, signed in or not. */
    val unit: ReviewUnit = ReviewUnit.PR,
    /** When the list failed: the server Review Lens can sign in to itself; [account], the one signed in (or to sign in as again). */
    val signIn: String? = null, val account: String? = null,
    /** Who the host answered the list as (any sign-in), and [cli], the tool that sign-in is from (null for Review Lens's own). */
    val viewer: String? = null, val cli: String? = null,
    /** The checkout's remembered account, for the card naming it and [repository] when it has no sign-in. */
    val remembered: String? = null, val repository: String? = null,
    /** Every account the server can be reviewed as, for "Reviewing as" and the card's "Use <other> here" ([ReviewHosts.held]). */
    val held: List<HeldAccount> = emptyList(),
    /** Who "Reviewing as" names, decided where the read's outcome is known ([Pick.inUse]); null hides the row. */
    val inUse: InUse? = null,
) {
    /**
     * The row above the list: none while the card offers a sign-in (the prototype's list draws one or the other), nor with
     * no host (a server Review Lens can't sign in to, a CLI that didn't answer: the list's own words say why), else [inUse].
     */
    val row: InUse? get() = inUse.takeIf { signIn == null && host != null }

    /** Whether the card offers signing in as [login]: the repository's account isn't signed in (after a Sign out, it is forgotten here). */
    fun cardFor(login: String): Boolean = signIn != null && (account ?: remembered).equals(login, ignoreCase = true)

    /** Whether this list knows [login] works here: listed as it (true), or its card shows (false); null when it can't say. */
    fun worksAs(login: String): Boolean? = if (cardFor(login)) false else true.takeIf { row?.let { it.signedIn && it.login.equals(login, ignoreCase = true) } == true }

    /** The tool whose own sign-in of [login] this list was read through, so it goes on after Review Lens's Sign out; null otherwise. */
    fun goesOnAs(login: String): String? = row?.takeIf { it.signedIn && it.cli != null && it.login.equals(login, ignoreCase = true) }?.cli

    /**
     * Why this list, read as [login] for the switch (spec/gitlab.md, Signing in, step 7), can't make [login] the
     * checkout's account, in the host's own words where it gave some; null when it listed the repository as [login].
     */
    fun refusal(login: String): String? = when {
        host == null -> why ?: "$login isn't signed in to ${signIn ?: hostName}"
        // read as another account (glab holds one): named, also where the card stands in for the words
        branchesOnly -> why ?: viewer?.takeUnless { it.equals(login, ignoreCase = true) }?.let { "$hostName read ${listed ?: "this repository"} as $it, not $login" }
            ?: "$hostName didn't list ${repository ?: listed ?: "this repository"} as $login"
        !viewer.equals(login, ignoreCase = true) -> "$hostName read $listed as ${viewer ?: "no account"}, not $login"
        else -> null
    }

    /** Each listed review's head on the host now, by its key: the switch's carry reads them ([ReviewMeta.carryAll]). */
    val heads: Map<String, String> get() = targets.mapNotNull { t -> t.pr?.let { t.target.key to it.headSha } }.toMap()
}

/** What the Review panel lists: open PRs, or remote branches when this repo has no reachable GitHub. Runs CLIs: call off EDT. */
class ReviewTargets(
    private val git: GitClient,
    /** The list's pick, whole ([ReviewHosts.forList]). */
    private val pick: () -> Pick = { ReviewHosts.forList(git) },
    /** Remembers the server and account a list was first read as ([ReviewHosts.remember]). */
    private val remember: (String, String) -> Unit = { server, login -> ReviewHosts.remember(git, server, login) },
    /** The accounts a server can be reviewed as ([ReviewHosts.held]). */
    private val held: (String, String?, String?) -> List<HeldAccount> = ReviewHosts::held,
) {

    /**
     * Lists from one pick, so the host, fork and reason shown are one load's. A list refused on Review Lens's own account is
     * loaded once more from a new pick, which knows whether the pair is gone (the card names the account), was renewed
     * meanwhile (it lists), or is kept and still refused (the reason, no card); the listing is the second load's whole.
     */
    fun list(): Listing {
        val first = load(pick())
        return if (first.refusedOwn) load(pick()).listing else first.listing
    }

    private class Load(val listing: Listing, val refusedOwn: Boolean)

    private fun load(picked: Pick): Load {
        // picked again on every load, so signing in or out shows; no host signed in for origin, or no answer: branches stand in
        val host = picked.host
        val answer = host?.let { runCatching { it.openPullRequests() } }
        val read = answer?.getOrNull()
        val prs = read?.items
        // the host's own reason (a refused token, an untrusted certificate) is one the user can act on
        if (prs == null) {
            val failure = answer?.exceptionOrNull() as? CliException
            val card = signInOffered(picked, failure)
            // no answer says nothing of the account: the row names the one the pick took, through its tool
            val all = (host?.server ?: card)?.let { held(it, null, null) }.orEmpty()
            // the card says why branches stand in; a reason it doesn't carry (a pick's own, an old gh) still shows
            return Load(Listing(branches(), branchesOnly = true, host?.name ?: ReviewHosts.nameOf(null), why = picked.why ?: failure?.message.takeIf { card == null },
                switch = picked.switch, listed = host?.repository, host = host, unit = picked.unit, signIn = card, account = picked.account, remembered = picked.remembered,
                repository = host?.repository ?: git.originUrl()?.let(::remotePath), held = all,
                // a refused token (401) is signed out, as the card says; no answer says nothing of the account
                inUse = picked.inUse(all, signedIn = failure?.refused != true)),
                refusedOwn = failure?.refused == true && picked.account != null)
        }
        // a list read as another account than the remembered one (glab holds one) lists nothing as it; one naming nobody is said
        val remembered = picked.remembered
        if (remembered != null && !remembered.equals(read.viewer, ignoreCase = true)) {
            val all = held(host.server, read.viewer, picked.cli)
            val card = picked.signIn.takeIf { read.viewer != null }
            val why = when {
                read.viewer == null -> "Couldn't tell which account ${host.name} listed this repository as"
                card == null -> notTheAccount(picked.cli ?: host.name, read.viewer, remembered, picked.cli)
                else -> null
            }
            return Load(Listing(branches(), branchesOnly = true, host.name, why = why, switch = picked.switch, listed = host.repository, host = host, unit = picked.unit,
                signIn = card, account = picked.account, viewer = read.viewer, cli = picked.cli, remembered = remembered, repository = host.repository, held = all,
                // the remembered account isn't signed in where the read named another; a read naming nobody says nothing of it
                inUse = picked.inUse(all, signedIn = read.viewer == null)), refusedOwn = false)
        }
        if (remembered == null) read.viewer?.let { remember(host.server, it) }
        // what this list sees is written down, so a parent pushed to before the next list is said to have moved, not guessed
        val parents = StackStore(git).observe(prs, host.repository)
        val repo = listedRepo(git.originUrl(), host.repository)
        val targets = prs.map { pr ->
            ListedTarget(ReviewTarget.forPr(pr.number, pr.title, pr.head, ReviewTarget.baseOn(pr.base, repo), repo, host.server, host.repository, picked.unit), pr.title, pr, parents[pr.number])
        }
        val byNumber = targets.associateBy { it.pr!!.number }
        val stacks = stacks(prs, parents).map { stack -> stack.map { byNumber.getValue(it.number) } }
        val all = held(host.server, read.viewer, picked.cli)
        return Load(Listing(targets, branchesOnly = false, host.name, stacks, StackStore.keys(prs, parents), switch = picked.switch, listed = host.repository, host = host, unit = picked.unit, account = picked.account,
            viewer = read.viewer, cli = picked.cli, remembered = remembered, held = all, inUse = picked.inUse(all, viewer = read.viewer)), refusedOwn = false)
    }

    /**
     * The sign-in card's server (spec/gitlab.md, Signing in): with no host, or when the host refused another tool's token;
     * never for another failure (offline, a 5xx), whose reason the note keeps, nor for Review Lens's own account while a
     * pick still finds its pair.
     */
    internal fun signInOffered(picked: Pick, failure: CliException?): String? =
        picked.signIn?.takeIf { picked.host == null || failure?.refused == true && picked.account == null }

    /**
     * Progress of a review this reviewer started (a tick, a pending draft, a posted verdict, or words still being
     * typed), counted in its own saved scope and against the PR's head now; null when it was only opened.
     */
    fun progress(listed: ListedTarget): ReviewProgress? {
        val meta = ReviewMeta.load(git, listed.target.key) ?: return null
        val drafts = meta.drafts.orEmpty().count { !it.posted }
        if (meta.reviewed.isEmpty() && meta.verdict == null && drafts == 0 && meta.summary == null && meta.typing == null) return null
        val changes = runCatching { git.changes(meta.range) }.getOrNull() ?: return null
        return ReviewProgress(meta.viewedNow(changes).size, changes.size, meta.verdict, meta.headMoved(listed.pr?.headSha), drafts, meta.reviewed.isNotEmpty())
    }

    /** For a review whose head moved, how many of the files you viewed the host marks changed since; null when it can't say. Runs the host's CLI. */
    fun changedSince(listed: ListedTarget, viewed: ViewedSync): Int? {
        val number = listed.pr?.number ?: return null
        val meta = ReviewMeta.load(git, listed.target.key) ?: return null
        val changes = git.changes(meta.range)
        return changedSince(meta.viewedNow(changes).map { it.path }, changes.map { it.path }, viewed.viewedStates(number).files, meta.unsent)
    }

    private fun branches(): List<ListedTarget> {
        val base = git.defaultBase()
        return git.remoteBranches().filter { it != base }.map {
            ListedTarget(ReviewTarget.forBranch(it, base), it.removePrefix("${GitClient.REMOTE}/"), null)
        }
    }
}
