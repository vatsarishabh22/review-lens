package io.github.vatsarishabh22.reviewlens.host

import com.intellij.openapi.diagnostic.logger
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.github.*
import io.github.vatsarishabh22.reviewlens.host.gitlab.*
import io.github.vatsarishabh22.reviewlens.host.signin.*
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * Picks a checkout's host as spec/gitlab.md says: `origin`'s host, then the first registered [HostKind] that claims it
 * connects the account signed in to it (GitHub's: `gh`'s, read once per pick and kept in memory only); none means the
 * branch list. Two picks, two jobs: a review's calls need the account only, as each names its own repository
 * ([forReview]); only a list load ([forList]) decides which repository is listed. Remembered per checkout; the list picks
 * again on every load, so signing in or out shows there.
 */
object ReviewHosts {
    /**
     * Every kind of host, asked in this order. GitHub claims every server (gh says whether it knows one), so it stays last:
     * a kind after it would never be asked.
     */
    internal var kinds: List<HostKind> = listOf(GitLabKind, GitHubKind)

    internal val picked = ConcurrentHashMap<Path, Pick>()

    /**
     * The host and account for [git]'s calls; a pick that found none is tried again, as a review never reloads the list (a
     * keychain prompt allowed since, a sign-in). ponytail: two calls at once may both pick; a pick is a `gh auth token`,
     * so a lock isn't worth it. A miss is never kept, so the next call after a prompt is allowed works (measured: 1.8 s);
     * while a prompt waits, each call waits out gh's 10 s (measured: a reload 20 s, a Finish's reads 20 s). Keeping a miss
     * per action would save 10 to 20 s in that rare state, at the cost of an action passed through every service.
     */
    fun of(git: GitClient): ReviewHost? = current(git)?.host ?: fresh(git).host

    /**
     * [git]'s cached pick while it was made as the account `account.json` remembers now (spec/gitlab.md, Signing in, step
     * 7), so a pick made before a switch or a first list wrote the file, even one stored after it, is never used again.
     * Checked on read, never on store: a write between a check and a store would slip through. A list's [Pick.unchecked]
     * token never stands for the account here: the review picks again, its token checked.
     */
    internal fun current(git: GitClient): Pick? = picked[git.root]?.takeIf { usable(git, it) }

    /** Whether [p] may still be used for [git]'s calls ([current]); a review's own held pick is checked by the same rule. */
    fun usable(git: GitClient, p: Pick): Boolean {
        if (p.unchecked || p.host?.refused == true) return false
        val server = p.host?.server ?: return true
        return p.remembered.equals(AccountFile(git).login(server), ignoreCase = true)
    }

    /**
     * The picked host's [ReviewHost.name] for UI text, read without picking (picking runs `ssh`/`gh`, never on EDT). The PR
     * list and a restored review pick first, so the fallback shows only before either has run.
     */
    fun nameOf(git: GitClient?): String = git?.let { picked[it.root]?.let { p -> p.host?.name ?: p.name } } ?: "your code host"

    /**
     * What origin's kind of host calls a review, read without picking, signed in or not. ponytail: GitHub's words before
     * the first pick (the first "Loading pull requests…", and a first load that fails in git), as the panel's checkout is
     * found off EDT; knowing the kind sooner means picking on EDT.
     */
    fun unitOf(git: GitClient?): ReviewUnit = git?.let { picked[it.root]?.unit } ?: ReviewUnit.PR

    /** [of] for a call that can't go on without the host; the balloon's title already says which call. */
    fun required(git: GitClient): ReviewHost = of(git) ?: throw notSignedIn(git)

    /**
     * [required] for the review of [target], naming its own repository (spec/README.md, Forks): whatever the list shows
     * now (a switch, an upstream added, a lookup that failed), its threads, Viewed and Finish reach the PR it was started on.
     */
    fun forReview(git: GitClient, target: ReviewTarget): ReviewHost = onRepositoryOf(git, required(git), target)

    /** [forReview] on the review's own [pick] (its load's), picking nothing; no host is the call's failure. */
    fun forReview(git: GitClient, pick: Pick?, target: ReviewTarget): ReviewHost = onRepositoryOf(git, pick?.host ?: throw noHost(pick?.why), target)

    /**
     * [host] naming [target]'s repository: its own, else origin's. Origin naming none (removed, renamed or a local path
     * since the review started), or another than when the PR was listed (`gh repo fork --remote` points it at your fork),
     * is refused, never followed: that repository's #7 is another pull request.
     */
    fun onRepositoryOf(git: GitClient, host: ReviewHost, target: ReviewTarget): ReviewHost {
        target.repo?.let { return host.on(it) }
        val now = git.originUrl()?.let(::remotePath) ?: throw CliException("Can't tell which repository this review is on: `origin` no longer names one")
        target.origin?.takeUnless { it.equals(now, ignoreCase = true) }?.let { throw CliException("This review is on $it, but `origin` now names $now: point `origin` back to $it, or exit the review") }
        return host.on(now)
    }

    /** The repository [target] is in (`acme/shop`): its own, else origin's when listed, else origin's now; null for a local-path origin. */
    fun repositoryOf(git: GitClient, target: ReviewTarget): String? = target.repo ?: target.origin ?: git.originUrl()?.let(::remotePath)

    /** Review Lens's own sign-in to [server] (github.com, gitlab.com); null where it can't sign in itself. */
    fun signIn(server: String): SignIn? = SignInApp.of(server)?.let { DeviceFlow(it) }

    /** Forgets [login] on [server] and its token, only while it is still the server's account (the password store: off EDT). */
    fun signOut(server: String, login: String): Boolean = Accounts.ide.signOut(server, login)

    /** No host for [git]: the reason the last pick found (an old `gh`), else sign in. */
    fun notSignedIn(git: GitClient) = noHost(picked[git.root]?.why)

    /**
     * Remembers [login], the one [git]'s first list was read as on [server], while none is (spec/gitlab.md, Signing in, step 7).
     * The cached pick was made before the file existed, so the next call picks again ([current]), as [login], by name.
     * A file that can't be written is logged, never the list's failure: the list was read, and the next one tries again.
     */
    fun remember(git: GitClient, server: String, login: String) {
        runCatching { AccountFile(git).rememberIfNone(server, login) }.onFailure { logger<ReviewHosts>().info("account.json not written", it) }
    }

    /**
     * Every account [server] can be reviewed as, known without the network (the switch's menu, spec/gitlab.md, Signing in,
     * step 7): Review Lens's own, its kind's CLI's ([HostKind.held]), and [viewer], whom the list was read as through
     * [cli]; one row per login, in any case. Reads the password store: off EDT.
     */
    fun held(server: String, viewer: String?, cli: String?): List<HeldAccount> =
        // the store only where Review Lens signs in: elsewhere it holds no account, and a stuck keychain would only wait;
        // an account whose pair is gone holds no token, so it is no account to switch to ("Use <other> here", step 7)
        heldOf(SignInApp.of(server)?.let { runCatching { ownHeld(Accounts.ide, server) }.getOrNull() }, kinds.firstOrNull { it.claims(server) }?.held(server).orEmpty(), viewer, cli)

    /** Review Lens's own account on [server] while it holds a pair; null when none, or its pair is gone. */
    internal fun ownHeld(accounts: Accounts, server: String): String? = accounts.account(server)?.takeIf { accounts.tokens(server, it) != null }

    /** [held] from what it read: [own], Review Lens's; [tool], the kind's CLI's; [viewer] through [cli]. Own first, one row per login. */
    internal fun heldOf(own: String?, tool: List<HeldAccount>, viewer: String?, cli: String?): List<HeldAccount> {
        val read = viewer?.let { v -> cli?.let { HeldAccount(v, listOf(it)) } }
        val all = listOfNotNull(own?.let { HeldAccount(it, listOf(HeldAccount.OWN)) }) + tool + listOfNotNull(read)
        return all.groupBy { it.login.lowercase() }.values.map { same -> HeldAccount(same.first().login, same.flatMap { it.from }.distinct()) }
    }

    /**
     * A list's pick made as [login], whatever is remembered: the switch's (step 7), whose list read is its check. Writes
     * nothing and keeps nothing; [switchTo] keeps it. Resolves origin and asks the CLI: off EDT.
     */
    fun pickAs(git: GitClient, login: String): Pick = pick(git, list = true, remembered = login)

    /**
     * Who a review's [pick] goes as, for "Reviewing as" in a review (no list read): Review Lens's own when in use, else the
     * remembered account through the CLI; null when neither is known. Reads the password store: off EDT.
     */
    fun inUse(pick: Pick?): InUse? {
        val server = (pick ?: return null).host?.server ?: pick.server ?: return null
        return pick.inUse(held(server, null, null))
    }

    /** The pick [git]'s calls go with now, picked again when the cached one has no host or was refused. Picks: off EDT. */
    fun now(git: GitClient): Pick = current(git)?.takeIf { it.host != null } ?: fresh(git)

    /** [git]'s review pick made again, whatever is cached, and kept for the list, Start and the checks. Picks: off EDT. */
    fun fresh(git: GitClient): Pick = keep(git) { pick(git, list = false) }

    /**
     * Which picks each forget took ([forget]), one per sign-in change; read and added to under [picked]'s lock. ponytail:
     * kept until the IDE closes, two names each; drop the oldest if changes ever come by the thousand.
     */
    private val forgets = mutableListOf<(Pick) -> Boolean>()

    /** The count of forgets so far, taken before a pick that is kept later ([switchTo]). */
    internal fun forgetCount(): Int = synchronized(picked) { forgets.size }

    /** Whether a sign-in change [since] that count ended [pick]'s own account; another account's leaves it working. */
    internal fun endedSince(since: Int, pick: Pick): Boolean = synchronized(picked) { forgets.drop(since) }.any { it(pick) }

    /**
     * [make]'s pick, kept for [git]; made again when picks were forgotten while it was made (a sign-in change, a Sign out),
     * as it may have read the pair that change ended, so no pick of it is stored, or used, after it. Checked and kept under
     * the lock [forget] takes. ponytail: picks again while forgets keep coming; each is a sign-in change, so it ends.
     */
    private fun keep(git: GitClient, make: () -> Pick): Pick {
        while (true) {
            val since = forgetCount()
            val p = make()
            synchronized(picked) { if (forgets.size == since) { picked[git.root] = p; return p } }
        }
    }

    /**
     * [pick]'s account when its review lost its sign-in (spec/gitlab.md, step 7): picked again (a refused token is never
     * reused), no host, and one Review Lens can sign in to bring it back; null while a host answers, or when no host is
     * for another reason (a CLI that didn't answer is said, never read as signed out). Pure: the caller picks ([now]).
     */
    fun lostOf(pick: Pick): InUse? = pick.takeIf { it.host == null && it.signIn != null && !it.unanswered }?.inUse(emptyList())

    /**
     * Forgets every pick naming [login] on [server] (its own token, a stand-in for it, or lost as it): a sign-in of it
     * changed, so the next call picks again. Only the kind's words stay ([unitOf], [nameOf]), so the panel never says pull
     * requests on GitLab meanwhile. The checkouts that had one. No network.
     */
    fun forgetPicksNaming(server: String, login: String): Set<Path> = forget { names(it, server, login) }

    /**
     * Forgets every pick on Review Lens's own token on [server] of another account than [login]: signing in as [login]
     * forgot that account's pair (spec/gitlab.md, step 5), so a checkout with no review on it picks again too.
     */
    fun forgetReplacedBy(server: String, login: String) = forget { replacedBy(it, server, login) != null }

    /** Forgets the picks [which] takes, keeping only the kind's words; the checkouts that had one. */
    private fun forget(which: (Pick) -> Boolean): Set<Path> = synchronized(picked) {
        forgets += which
        picked.filterValues(which).onEach { (root, p) -> picked[root] = Pick(null, unit = p.unit, name = p.name) }.keys
    }

    /** The account [pick] goes as on Review Lens's own token on [server] (only that names one), when another than [login]. */
    internal fun replacedBy(pick: Pick, server: String, login: String): String? =
        pick.account?.takeIf { pick.host?.server == server && !it.equals(login, ignoreCase = true) }

    /** Whether [pick] goes as [login] on [server], as the row names it ([Pick.inUse]). */
    internal fun names(pick: Pick, server: String, login: String): Boolean =
        (pick.host?.server ?: pick.server) == server && pick.inUse(emptyList())?.login.equals(login, ignoreCase = true)

    /**
     * Makes [pick]'s account (made by [pickAs], its list read checked) [git]'s whatever was, on the server that pick
     * resolved, and keeps the pick: nothing is resolved again, unless picks were forgotten [since] it was made (a sign-in
     * change meanwhile): then the next call picks again, as the account written. Throws when the pick has no host, so a
     * switch never reports done without a write.
     */
    fun switchTo(git: GitClient, pick: Pick, since: Int = forgetCount()) {
        val server = pick.host?.server ?: throw CliException("No host to switch on")
        AccountFile(git).remember(server, pick.remembered ?: throw CliException("No account to switch to"))
        // its list read named the account: checked
        synchronized(picked) { picked[git.root] = if (forgets.size == since) pick.copy(unchecked = false) else Pick(null, unit = pick.unit, name = pick.name) }
    }

    /** A list load's pick, whole: the host naming the repository to list, origin's fork and why there is no host. */
    fun forList(git: GitClient): Pick = keep(git) { pick(git, list = true) }

    /**
     * Where [repo] is fetched from (spec/README.md, Forks): the remote on origin's host that names it, with its own URL and
     * credentials, by name so git rewrites its URL once; else origin's URL with the path swapped; null for a local origin.
     */
    fun fetchSource(git: GitClient, repo: String): String? =
        originsHost(git)?.second?.firstOrNull { remotePath(it.url).equals(repo, ignoreCase = true) }?.name ?: git.originUrl()?.let { withPath(it, repo) }

    /** origin's host (an SSH alias resolved to its real name) and the remotes on it, as gh reads them; null for a local origin. */
    private fun originsHost(git: GitClient): Pair<String, List<Remote>>? {
        val aliases = HashMap<String, String>()
        fun hostOf(remote: RemoteHost) = resolvedHost(remote) { alias -> aliases.getOrPut(alias) { sshHostname(git.root, alias) } }
        val host = hostOf(remoteHost(git.originUrl() ?: return null) ?: return null)
        return host to parseRemotes(git.remoteUrls(), git.remoteMarkers()).filter { r -> remoteHost(r.url)?.let(::hostOf) == host }
    }

    /** The host and account for [git], from the kind that claims origin's host; for a [list], on the repository it lists. */
    private fun pick(git: GitClient, list: Boolean, remembered: String? = null): Pick {
        val (server, remotes) = originsHost(git) ?: return Pick(null)
        val login = remembered ?: AccountFile(git).login(server)
        return connect(kinds, server) { it.connect(git, server, remotes, list, login) }
    }

    /** The first of [kinds] claiming [server] connects; the pick carries that kind's [HostKind.unit] and name, whatever the kind put in it. */
    internal fun connect(kinds: List<HostKind>, server: String, connect: (HostKind) -> Pick): Pick {
        val kind = kinds.firstOrNull { it.claims(server) } ?: return Pick(null)
        return connect(kind).copy(unit = kind.unit, server = server, name = kind.name)
    }

    /** What ssh connects to for [alias]: an `~/.ssh/config` Host alias (`github-personal`) names its real HostName. */
    private fun sshHostname(root: Path, alias: String): String =
        runCatching { parseSshHostname(runCli(root, "ssh", "-G", alias, timeoutMs = 10_000)) }.getOrNull()?.let(::sshHost) ?: alias
}

/** The failure of a call that needs a host none was picked for: [why] when the pick said one (an old `gh`), else sign in. */
fun noHost(why: String?) = CliException(why ?: "Sign in to this repository's host", unsent = true)

/** A remote's host [name], and whether it is reached over SSH (so it may be an `~/.ssh/config` alias). */
data class RemoteHost(val name: String, val ssh: Boolean)

/**
 * The host in a remote URL as written: `https://`, `ssh://` and scp-like `git@host:owner/repo`; null for a local path
 * or `file://`. Its case is kept, as ssh matches an alias's `Host` line case-sensitively (measured: `GitHub-Work`
 * resolved, `github-work` didn't); [resolvedHost] lowercases.
 */
fun remoteHost(url: String): RemoteHost? {
    // file:///path has no host to match; a scp-like URL is `host:path` with no slash after the colon (C:/ is a path)
    Regex("^([a-z+]+)://(?:[^@/]*@)?([^/:]+)").find(url)?.let { return RemoteHost(it.groupValues[2], it.groupValues[1].contains("ssh")) }
    return Regex("^(?:[^@/]+@)?([^/:]+):(?!/)").find(url)?.let { RemoteHost(it.groupValues[1], true) }
}

/** The host [remote] reaches, an SSH alias resolved by [ssh] as written, then in lower case, as gh reads one (`GitHub.com` is github.com). */
fun resolvedHost(remote: RemoteHost, ssh: (String) -> String): String = (if (remote.ssh) ssh(remote.name) else remote.name).lowercase()

/**
 * The repository a list of [repository]'s PRs keeps in its targets: null when it is [originUrl]'s own (any case, a
 * `.git` suffix or not), or when origin is a local path, which names no repository on a host.
 */
fun listedRepo(originUrl: String?, repository: String): String? {
    val origin = originUrl?.let(::remotePath) ?: return null
    return repository.takeUnless { it.equals(origin, ignoreCase = true) }
}

/**
 * [url] with its repository path swapped for [path], keeping the scheme, user, host or SSH alias, port and `.git`, so a
 * fork's parent is reached the way origin is (spec/README.md, Forks); null for a local path.
 */
fun withPath(url: String, path: String): String? {
    val old = remotePath(url) ?: return null
    val at = url.lastIndexOf(old)
    return url.substring(0, at) + path + url.substring(at + old.length)
}


/** The host an SSH HostName serves: SSH over port 443 (`ssh.github.com`, `altssh.gitlab.com`, each host's documented setup) is its host. */
fun sshHost(hostname: String): String = when (hostname) {
    "ssh.github.com" -> "github.com"
    "altssh.gitlab.com" -> "gitlab.com"
    else -> hostname
}

/** The `hostname` line of `ssh -G` output. */
fun parseSshHostname(output: String): String? =
    output.lineSequence().firstOrNull { it.startsWith("hostname ") }?.removePrefix("hostname ")?.trim()?.ifEmpty { null }
