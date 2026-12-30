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
    /** Why the host listed nothing, when the user can act on it ("… check for a keychain prompt"). */
    val why: String? = null,
    /** Said once above the card ([Pick.notice]). */
    val notice: String? = null,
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
    /** Whom you signed out as in this repository: the card says so and offers the way back (spec/gitlab.md, step 5). */
    val signedOut: String? = null,
    /** Which account reviews this repository, asked at its first open ([FirstQuestion]); the account isn't remembered while it stands. */
    val question: FirstQuestion? = null,
    /** Where the listed repository is ([ReviewHosts.place]); null for a checkout with no server. */
    val place: Place? = null,
    /** The websites this project can be reviewed on ([Pick.websites]); null with one. */
    val websites: Websites? = null,
    /** What a company's own server runs, known or to be asked ([Pick.runs]); null on a public one. */
    val runs: ServerRuns? = null,
    /** A project with no remote: how far connecting it has come, and what finds its repository ([Pick.unlinked]); null for any other. */
    val unlinked: Unlinked? = null, val finder: RepositoryFinder? = null,
    /** With no review open, what stands before the first upload to a repository that is empty; null for any other. */
    val upload: FirstUpload? = null,
    /** With no review open, whether a branch of the listed repository was fetched or pushed here. */
    val uploaded: Boolean = false,
) {
    /**
     * The row above the list: none while the card offers a sign-in (the prototype's list draws one or the other), nor with
     * no host (a server no kind is known for, a CLI that didn't answer: the list's own words say why), nor while the
     * [question] stands, as the account isn't settled; else [inUse].
     */
    val row: InUse? get() = inUse.takeIf { signIn == null && host != null && question == null }

    /**
     * Whether the panel is still the setup page (spec/gitlab.md, Setting up a project): which website, or what its server runs, is still to be said, or a sign-in is offered and no account
     * was ever this repository's. One signed out, ended or to be chosen has its own card.
     */
    val settingUp: Boolean get() = unlinked != null || websites?.answered == false || runs?.asks == true && place != null || signIn != null && place != null && inUse == null && signedOut == null && question == null

    /** Whether this list knows [login] works here: listed as it (true), or its card shows (false); null when it can't say. */
    fun worksAs(login: String): Boolean? = if (signIn != null && inUse?.login.equals(login, ignoreCase = true)) false else true.takeIf { row?.let { it.signedIn && it.login.equals(login, ignoreCase = true) } == true }

    /**
     * Why this list, read as [login] for the switch (spec/gitlab.md, Signing in, step 7), can't make [login] the
     * checkout's account, in the host's own words where it gave some, through a tool's [via] naming the tool; null when it listed the repository as [login].
     */
    fun refusal(login: String, via: String? = null): String? = when {
        // nothing to list yet: whose repositories were found says it
        unlinked?.found != null -> unlinked.found.viewer.takeUnless { it.equals(login, ignoreCase = true) }?.let { "$hostName read your repositories as $it, not $login" }
        host == null -> why ?: tool(via, login) ?: notice ?: "$login isn't signed in to ${signIn ?: hostName}"
        // read as another account (glab holds one): named, also where the card stands in for the words
        branchesOnly -> why ?: viewer?.takeUnless { it.equals(login, ignoreCase = true) }?.let { "$hostName read ${listed ?: "this repository"} as $it, not $login" }
            ?: tool(via, login) ?: "$hostName didn't list ${repository ?: listed ?: "this repository"} as $login"
        !viewer.equals(login, ignoreCase = true) -> "$hostName read $listed as ${viewer ?: "no account"}, not $login"
        else -> null
    }

    /** A tool's sign-in of [login], picked by name in the menu ([via]), that gave no token the host takes: the card would show. */
    private fun tool(via: String?, login: String): String? = via?.takeIf { signIn != null && it != HeldAccount.OWN }?.let { "$it has no working sign-in for $login" }

    /** Each listed review's head on the host now, by its key: the switch's carry reads them ([ReviewMeta.carryAll]). */
    val heads: Map<String, String> get() = targets.mapNotNull { t -> t.pr?.let { t.target.key to it.headSha } }.toMap()
}

/** What the Review panel lists: open PRs, or remote branches when this repo has no reachable GitHub. Runs CLIs: call off EDT. */
class ReviewTargets(
    private val git: GitClient,
    /** The list's pick, whole ([ReviewHosts.forList]). */
    private val pick: () -> Pick = { ReviewHosts.forList(git) },
    /** Remembers the server, the account a list was first read as, and through which sign-in ([ReviewHosts.remember]). */
    private val remember: (String, String, String) -> Unit = { server, login, via -> ReviewHosts.remember(git, server, login, via) },
    /** The accounts a server can be reviewed as ([ReviewHosts.held]). */
    private val held: (String, String?, String?) -> List<HeldAccount> = { server, viewer, cli -> ReviewHosts.held(git, server, viewer, cli) },
) {

    /**
     * Lists from one pick, so the host, fork and reason shown are one load's. A list refused on Review Lens's own account, or
     * on a tool's sign-in of one Review Lens holds too (or that tool stuck after a 401), is loaded once more from a new pick, which knows whether the pair is gone (the card names the account), was renewed
     * meanwhile (it lists), or is kept and still refused (the reason, no card); the listing is the second load's whole.
     */
    fun list(): Listing {
        fun once() = pick().let { it to load(it) }
        val (picked, load) = once().let { first -> if (first.second.again) once() else first }
        return load.listing.let { it.copy(place = ReviewHosts.place(git, picked, it.listed.takeUnless { _ -> it.branchesOnly }), websites = picked.websites, runs = picked.runs, unlinked = it.unlinked ?: picked.unlinked, finder = picked.finder) }
    }

    private class Load(val listing: Listing, val again: Boolean)

    private fun load(picked: Pick): Load {
        // picked again on every load, so signing in or out shows; no host signed in for origin, or no answer: branches stand in
        val host = picked.host
        val answer = host?.let { runCatching { it.openPullRequests() } }
        val read = answer?.getOrNull()
        val prs = read?.items
        // read as another account than the one held after all: the question isn't about it
        val asks = picked.question?.value?.takeIf { it.beforeList || read?.viewer == null || it.selected.login.equals(read.viewer, ignoreCase = true) }
        if (picked.question != null && asks == null) ReviewHosts.used(git, picked)
        if (asks?.beforeList == true) return Load(Listing(branches(), branchesOnly = true, picked.name ?: ReviewHosts.nameOf(null), unit = picked.unit, repository = git.originUrl()?.let(::remotePath), held = asks.held, question = asks), again = false)
        // the host's own reason (a refused token, an untrusted certificate) is one the user can act on
        if (prs == null) {
            val found = picked.finder?.let { f -> runCatching {
                val to = picked.unlinked?.to
                // an SSH address you pasted is how you reach it, by an alias maybe: before the host's own
                to?.path?.let(f::at)?.let { r -> r.copy(all = r.all.map { it.copy(ssh = to.ssh ?: it.ssh) }) } ?: f.recent().let { r ->
                    // one made a moment ago, or not among the last ones, isn't in the list: the host's page would then refuse its name
                    val name = picked.unlinked?.new?.name?.takeIf { n -> r.all.none { it.path.equals("${r.viewer}/$n", ignoreCase = true) } }
                    r.copy(all = r.all + listOfNotNull(name?.let { f.namesake(r.viewer, it) }))
                }
            } }
            val failure = answer?.exceptionOrNull() as? CliException ?: found?.exceptionOrNull()?.let { it as? CliException ?: CliException("${picked.name}'s answer couldn't be read") }
            // the page names the account, so another one connected meanwhile changes nothing by itself
            if (asks == null) found?.getOrNull()?.let { remember(picked.server!!, it.viewer, picked.via) }
            val card = signInOffered(picked, failure)
            // no answer says nothing of the account: the row names the one the pick took, through its tool
            val all = (host?.server ?: card ?: picked.server?.takeIf { picked.finder != null })?.let { held(it, null, null) }.orEmpty()
            // the card says why branches stand in; a reason it doesn't carry still shows: the host's own, else the pick's (an
            // old gh, a keychain that didn't answer: why no other sign-in took over from a refused token)
            val said = failure?.message.takeIf { card == null }
            return Load(Listing(branches(), branchesOnly = true, host?.name ?: picked.name?.takeIf { picked.finder != null } ?: ReviewHosts.nameOf(null), why = said?.takeUnless { failure?.refused == true } ?: picked.why ?: said, notice = picked.notice.takeIf { card != null },
                switch = picked.switch, listed = host?.repository, host = host, unit = picked.unit, signIn = card, account = picked.account, remembered = picked.remembered,
                repository = host?.repository ?: git.originUrl()?.let(::remotePath), held = all,
                // a refused token (401) is signed out, as the card says; no answer says nothing of the account
                inUse = picked.inUse(all, signedIn = failure?.refused != true), signedOut = picked.signedOut, question = asks.takeIf { card == null }, unlinked = picked.unlinked?.copy(found = found?.getOrNull())),
                // a tool stuck after a 401 says so, not refused; Review Lens's own sign-in of the account still lists
                again = all.any { it.login.equals(picked.remembered, ignoreCase = true) && HeldAccount.OWN in it.from }.let { ours ->
                    failure?.refused == true && (picked.account != null || ours) || picked.cli != null && ours && host?.refused == true })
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
                signIn = card, account = picked.account, viewer = read.viewer, cli = picked.cli, remembered = remembered, repository = host.repository, held = all, notice = picked.notice.takeIf { card != null },
                // the remembered account isn't signed in where the read named another; a read naming nobody says nothing of it
                inUse = picked.inUse(all, signedIn = read.viewer == null)), again = false)
        }
        if (asks == null) read.viewer?.let { remember(host.server, it, picked.via) }
        // what this list sees is written down, so a parent pushed to before the next list is said to have moved, not guessed
        val parents = StackStore(git).observe(prs, StackStore.at(host.server, host.repository))
        val repo = listedRepo(git.originUrl(), host.repository)
        val remote = git.ownRemoteName()
        val targets = prs.map { pr ->
            ListedTarget(ReviewTarget.forPr(pr.number, pr.title, pr.head, ReviewTarget.baseOn(pr.base, repo, remote), repo, host.server, host.repository, remote, picked.unit), pr.title, pr, parents[pr.number])
        }
        val byNumber = targets.associateBy { it.pr!!.number }
        val stacks = stacks(prs, parents).map { stack -> stack.map { byNumber.getValue(it.number) } }
        val all = held(host.server, read.viewer, picked.cli)
        // only a list with nothing in it, of the repository a push from here goes to, asks the host once more; no answer leaves the plain list
        val own = prs.isEmpty() && host.repository.equals(git.originUrl()?.let(::remotePath), ignoreCase = true)
        val before = if (own) runCatching { git.firstUpload(remote) } else null
        val upload = before?.getOrNull()?.takeIf { runCatching { host.isEmpty() }.getOrDefault(false) }
        return Load(Listing(targets, branchesOnly = false, host.name, stacks, StackStore.keys(prs, parents), switch = picked.switch, listed = host.repository, host = host, unit = picked.unit, account = picked.account,
            viewer = read.viewer, cli = picked.cli, remembered = remembered, held = all, inUse = picked.inUse(all, viewer = read.viewer), question = asks, upload = upload, uploaded = before?.isSuccess == true && before.getOrNull() == null), again = false)
    }

    /**
     * The sign-in card's server (spec/gitlab.md, Signing in): with no host, or when the host refused another tool's token;
     * never for another failure (offline, a 5xx), whose reason the note keeps, nor for Review Lens's own account while a
     * pick still finds its pair.
     */
    internal fun signInOffered(picked: Pick, failure: CliException?): String? =
        picked.signIn?.takeIf { picked.host == null && picked.finder == null || failure?.refused == true && picked.account == null }

    /**
     * Progress of a review this reviewer started (a tick, a pending draft, a posted verdict, or words still being
     * typed), counted in its own saved scope and against the PR's head now; null when it was only opened.
     */
    fun progress(listed: ListedTarget): ReviewProgress? {
        // one that can't be read (logged) leaves its own row without progress, never the list without rows
        val meta = runCatching { ReviewMeta.load(git, listed.target.key) }.getOrNull() ?: return null
        val drafts = meta.drafts.orEmpty().count { !it.posted }
        if (meta.reviewed.isEmpty() && meta.verdict == null && drafts == 0 && meta.summary == null && meta.typing == null) return null
        val changes = runCatching { git.changes(meta.range) }.getOrNull() ?: return null
        return ReviewProgress(meta.viewedNow(changes).size, changes.size, meta.verdict, meta.headMoved(listed.pr?.headSha), drafts, meta.reviewed.isNotEmpty(),
            withdrawn = meta.verdict == Verdict.APPROVE && listed.pr?.approved == false)
    }

    /** For a review whose head moved, how many of the files you viewed [host] says changed since; null when it can't say. Asks it over the network. */
    fun changedSince(listed: ListedTarget, host: ReviewHost): Int? {
        val pr = listed.pr ?: return null
        val meta = ReviewMeta.load(git, listed.target.key) ?: return null
        val changes = git.changes(meta.range)
        val viewed = meta.viewedNow(changes)
        return changedSince(viewed.map { it.path }, changes.map { it.path }, host.viewedSince(pr.number, pr.headSha, changes, viewed), meta.unsent)
    }

    private fun branches(): List<ListedTarget> {
        val remote = git.ownRemoteName()
        val base = git.defaultBase(remote)
        return git.remoteBranches().filter { it != base }.map {
            ReviewTarget.forBranch(it, base, remote).let { t -> ListedTarget(t, t.headBranch, null) }
        }
    }
}
