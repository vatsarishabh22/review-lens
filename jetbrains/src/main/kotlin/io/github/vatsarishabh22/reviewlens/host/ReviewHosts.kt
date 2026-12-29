package io.github.vatsarishabh22.reviewlens.host

import com.intellij.openapi.diagnostic.logger
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.github.*
import io.github.vatsarishabh22.reviewlens.host.gitlab.*
import io.github.vatsarishabh22.reviewlens.host.signin.*
import java.nio.file.Files
import java.nio.file.Path
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/**
 * Picks a checkout's host as spec/gitlab.md says: `origin`'s host, then the first registered [HostKind] that claims it
 * connects the account signed in to it (GitHub's: `gh`'s, read once per pick and kept in memory only); none means the
 * branch list. Two picks, two jobs: a review's calls need the account only, as each names its own repository
 * ([forReview]); only a list load ([forList]) decides which repository is listed. Remembered per checkout; the list picks
 * again on every load, so signing in or out shows there.
 */
object ReviewHosts {
    /** Every kind of host, asked in this order. */
    internal var kinds: List<HostKind> = listOf(GitLabKind, GitHubKind)

    internal val picked = ConcurrentHashMap<Path, Pick>()

    /** What company servers run, as they or you said. */
    internal var serverKinds: ServerKinds = ServerKinds.ide

    /** What a server answers at a path, signed out. Replaced in tests, which never reach one. */
    internal var askServer: (String, String) -> ServerAnswer? = ServerKinds::ask

    /** What ssh answers when asked who git connects as: its stderr, as a greeting exits 1 (measured), nothing past 5 s. Replaced in tests, which never run it. */
    internal var greet: (Path, List<String>) -> String = { root, ask -> (runCatching { runCli(root, *ask.toTypedArray(), timeoutMs = 5_000) }.exceptionOrNull() as? CliException)?.takeUnless { it.timedOut }?.stderr.orEmpty() }

    /** Whom git connects as, by the computer and how ssh was asked there, this session: an agent may ask to approve each use of a key. One that gave no name isn't kept: the next list asks. */
    internal val gitSays = ConcurrentHashMap<Pair<Machine, List<String>>, GitAs>()

    /** The account git connects to origin as, when it says so (spec/gitlab.md, Picking the host, steps 2 and 3), in its kind's words ([by]). May run ssh: off EDT. */
    private fun gitAs(git: GitClient, by: GitLogin): GitAs? {
        val own = git.ownRemote() ?: return null
        val url = own.url
        val tokens = kinds.mapNotNull { it.tokenStart }
        urlUser(url, by, tokens)?.let { return GitAs(it, "the user in ${own.name}'s URL") }
        val ask = sshGreeting(url, git.machine.home, gitSsh(git.machine.variable) { runCatching { runCli(git.root, "git", "config", "core.sshCommand") }.getOrNull() }) ?: return null
        val asked = git.machine to ask
        return gitSays[asked] ?: greeted(greet(git.root, ask), by, tokens)?.let { GitAs(it, "SSH key for ${remoteHost(url)?.name}") }?.also { gitSays[asked] = it }
    }

    /**
     * What [git]'s first list asks (spec/gitlab.md, Signing in, step 7), nothing remembered on [server], a server of [kind]: the accounts are
     * counted from files alone. With one held, git is asked beside the list's own read, so the list waits less.
     */
    private fun firstOpen(git: GitClient, server: String, kind: HostKind): Lazy<FirstQuestion?>? {
        val held = kind.counted(server, heldOf(own(server), kind.held(server, git.machine), null, null), git.machine.variable)
        fun ask(says: GitAs?) = firstQuestion(server, held, says)
        fun gitsOwn() = kind.gitLogin?.let { gitAs(git, it) }
        if (held.isEmpty() || held.size == 1 && kind.appOn(server) == null) return null // nothing to ask, whoever git is
        if (held.size > 1) return lazyOf(ask(gitsOwn()))
        val says = CompletableFuture.supplyAsync({ gitsOwn() }, AppExecutorUtil.getAppExecutorService())
        return lazy { ask(runCatching { says.join() }.getOrNull()) }
    }

    /**
     * The host and account for [git]'s calls; a pick that found none is tried again, as a review never reloads the list (a
     * keychain prompt allowed since, a sign-in). ponytail: two calls at once may both pick; a pick is a `gh auth token`,
     * so a lock isn't worth it. A miss is never kept, so the next call after a prompt is allowed works (measured: 1.8 s);
     * while a prompt waits, each call waits out gh's 10 s (measured: a reload 20 s, a Finish's reads 20 s). Keeping a miss
     * per action would save 10 to 20 s in that rare state, at the cost of an action passed through every service.
     */
    fun of(git: GitClient, target: ReviewTarget? = null): ReviewHost? = now(git, target).host

    /**
     * [git]'s cached pick while it was made as the account `account.json` remembers now (spec/gitlab.md, Signing in, step
     * 7), so a pick made before a switch or a first list wrote the file, even one stored after it, is never used again.
     * Checked on read, never on store: a write between a check and a store would slip through. A list's [Pick.unchecked]
     * token never stands for the account here: the review picks again, its token checked.
     */
    internal fun current(git: GitClient, target: ReviewTarget? = null): Pick? = picked[git.root]?.takeIf { usable(git, it, target) }

    /**
     * Whether [p] may still be used for [git]'s calls ([current]), for the review of [target] only on its own server (a
     * remote added or removed since moves the project's); a review's own held pick is checked by the same rule.
     */
    fun usable(git: GitClient, p: Pick, target: ReviewTarget? = null): Boolean {
        if (p.unchecked || p.host?.refused == true) return false
        val server = p.host?.server ?: return true
        if (target?.server != null && target.server != server) return false
        val file = AccountFile(git)
        // one that can't be read now: picked again, which says so
        return runCatching { file.signedOut(server) == null && p.remembered.equals(file.login(server), ignoreCase = true) }.getOrDefault(false)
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
    fun required(git: GitClient, target: ReviewTarget? = null): ReviewHost = now(git, target).let { it.host ?: throw noHost(it.said) }

    /**
     * [required] for the review of [target], naming its own repository (spec/README.md, Forks): whatever the list shows
     * now (a switch, an upstream added, a lookup that failed), its threads, Viewed and Finish reach the PR it was started on.
     */
    fun forReview(git: GitClient, target: ReviewTarget): ReviewHost = onRepositoryOf(git, required(git, target), target)

    /** [forReview] on the review's own [pick] (its load's), picking nothing; no host is the call's failure. */
    fun forReview(git: GitClient, pick: Pick?, target: ReviewTarget): ReviewHost = onRepositoryOf(git, pick?.host ?: throw noHost(pick?.said), target)

    /**
     * [host] naming [target]'s repository: its own, else origin's. Origin naming none (removed, renamed or a local path
     * since the review started), or another than when the PR was listed (`gh repo fork --remote` points it at your fork),
     * is refused, never followed: that repository's #7 is another pull request. So is a [host] on another server than
     * the review's, once the project's own remote is there: a mirror has the same path.
     */
    fun onRepositoryOf(git: GitClient, host: ReviewHost, target: ReviewTarget): ReviewHost {
        elsewhere(host.server, target)?.let { throw CliException(it) }
        target.repo?.let { return host.on(it) }
        val remote = target.ownRemote
        val now = git.remoteUrl(remote)?.let(::remotePath) ?: throw CliException("Can't tell which repository this review is on: `$remote` no longer names one")
        target.origin?.takeUnless { it.equals(now, ignoreCase = true) }?.let { throw CliException("This review is on $it, but `$remote` now names $now: point `$remote` back to $it, or exit the review") }
        return host.on(now)
    }

    /** Why nothing on [server] may answer for the review of [target], which is on another; null when it may. */
    private fun elsewhere(server: String?, target: ReviewTarget?): String? {
        val on = target?.server?.takeIf { server != null && it != server } ?: return null
        return "This review is on $on, but " + (if (target.repo == null) "`${target.ownRemote}` isn't any more: point it back there" else "no remote is any more: add one there") + ", or exit the review"
    }

    /** [repositoryOf] with its server, as the stack notes name it ([StackStore.at]); one saved before 0.2.0 names no server, so origin's. */
    fun addressOf(git: GitClient, target: ReviewTarget): String? =
        repositoryOf(git, target)?.let { StackStore.at(target.server ?: originsHost(git)?.first ?: return null, it) }

    /** The repository [target] is in (`acme/shop`): its own, else origin's when listed, else origin's now; null for a local-path origin. */
    fun repositoryOf(git: GitClient, target: ReviewTarget): String? = target.repo ?: target.origin ?: git.remoteUrl(target.ownRemote)?.let(::remotePath)

    /**
     * Where a list made on [pick] is, in the words of the kind that made it: [listed] when the host listed its reviews, else
     * (null) the project's own repository, whose branches stand in; null when no server or repository is named. Off EDT.
     */
    fun place(git: GitClient, pick: Pick, listed: String?): Place? =
        place(pick.host?.server ?: pick.server, listed ?: git.originUrl()?.let(::remotePath), (pick.name ?: pick.host?.name).let(::named))

    /**
     * Where the review of [target] is, never the project's own remote now: a PR's server when it was listed, else its
     * remote's; a branch's own remote, as the branches of every remote are listed. May ask a CLI, for a branch only: off EDT.
     */
    fun place(git: GitClient, target: ReviewTarget): Place? {
        val on = if (target.reviewable) parseRemotes(git.remoteUrls()).firstOrNull { it.name == target.ownRemote } else git.remoteOf(target.head)
        val server = target.server ?: on?.let { remoteHost(it.url) }?.let { h -> resolvedHost(h) { sshHost(git.sshHostname(it)) } } ?: return null
        // a saved review's words say its kind, whatever a CLI knows now
        val kind = kinds.filter { !target.reviewable || it.unit == target.unit }.let { it.singleOrNull() ?: kindOf(server, git.machine, it) }
        return place(server, if (target.reviewable) repositoryOf(git, target) else on?.let { remotePath(it.url) }, kind)
    }

    private fun place(server: String?, repository: String?, kind: HostKind?): Place? {
        if (server == null || repository == null) return null
        return Place(repository, wordsFor(server, kind), kind?.badge)
    }

    /** [server] in words, one of [kind]. */
    private fun wordsFor(server: String, kind: HostKind?) = if (kind == null) server else if (kind.appOn(server) != null) kind.name else "$server (${kind.name})"

    private fun named(kind: String?): HostKind? = kinds.firstOrNull { it.name == kind }

    /** The app signing in to [server], whichever kind has it: read without asking a CLI. */
    private fun appOf(server: String): SignInApp? = kinds.firstNotNullOfOrNull { it.appOn(server) }

    /** Review Lens's own sign-in to [server] (github.com, gitlab.com) by a code; null where it has no app: a token is pasted ([signInWith]). */
    fun signIn(server: String): SignIn? = appOf(server)?.let { DeviceFlow(it) }

    /** Signs in to a company's own [server], which runs [kind], with a [pasted] token: whose it is, stored; null, nothing stored, once [stopped]. Throws with the reason. Off EDT. */
    fun signInWith(pasted: String, server: String, kind: String, stopped: () -> Boolean): String? {
        val tokens = named(kind)?.tokens ?: throw CliException("Review Lens takes no token for $server")
        serverKinds.say(server, kind) // before the token: its page is the kind's
        return tokens.signIn(server, pasted, stopped = stopped)
    }

    /** The host's page where access given to Review Lens is revoked; null where there is none known. */
    fun accessPage(server: String): String? = appOf(server)?.accessPage ?: named(serverKinds.of(server))?.tokens?.on(server)?.listPage

    /** Takes [login] on [server] out of this IDE, its token too: once the last repository using it signed out ([lastUse]). */
    fun signOut(server: String, login: String): Boolean = Accounts.ide.signOut(server, login)

    /**
     * Your Sign out of [git]'s repository (spec/gitlab.md, Signing in, step 5): written down, its cached pick dropped, and
     * one under way made again ([keep]), as it may have read the account before; no other repository's account ended.
     */
    fun signOutHere(git: GitClient, server: String, login: String) {
        AccountFile(git).signOut(server, login)
        drop(git) { it?.let(::kindOnly) }
    }

    /** Leaves [git] only the [words] of its pick, one under way made again ([keep]): what it read has changed. */
    private fun drop(git: GitClient, words: (Pick?) -> Pick?) = synchronized(picked) { forgets += { false }; words(picked[git.root])?.let { picked[git.root] = it } }

    /** Your answer, or your pick in the menu (spec/gitlab.md, Setting up a project): [git] is reviewed on [website] from now on. */
    fun reviewOn(git: GitClient, website: Website) {
        WebsiteChoice(git).choose(website.remote)
        drop(git) { Pick(null, unit = website.unit, name = website.name, server = website.server) }
    }

    /** Where each checkout with no remote is to be connected, until it is ([connect]): kept while the IDE runs, as nothing is decided before. */
    private val headed = ConcurrentHashMap<Path, Destination>()

    /** Your pick of where [git], which has no remote, is to be connected; null to choose again. */
    fun headFor(git: GitClient, to: Destination?) {
        if (to == null) headed.remove(git.root) else headed[git.root] = to
        drop(git) { Pick(null, server = to?.server) }
    }

    /** What a pasted [address] names, as copied from a browser or a clone button; null when it is no repository's address. May run `ssh -G`: off EDT. */
    fun destination(git: GitClient, address: String): Destination? {
        val text = address.trim().substringBefore('#').substringBefore('?')
        // copied without its scheme: `git.acme.com:8443/acme/shop` is a port then, not SSH's `host:path`
        val url = if (remoteHost(text) == null || Regex("^[^@/:]+:\\d+/").containsMatchIn(text)) "https://$text" else text
        val at = remoteHost(url)?.takeIf { it.ssh || '.' in it.name } ?: return null
        return Destination(serverOf(git, at), remotePath(url)?.takeIf { Regex("[\\w.~+-]+(/[\\w.~+-]+)+").matches(it) } ?: return null,
            // never a password in it; the user stays, as SSH needs one
            url.takeIf { at.ssh }?.replace(Regex("^(ssh://[^:@/]*):[^@/]*@"), "$1@"))
    }

    /**
     * The address [git] reaches [repository] on [server] by, whichever git itself opens, as its sign-in and not the account's makes every fetch: SSH's
     * when it does, else the web's; null when the repository holds other code, seen by [finder]. Nothing is changed. Off EDT.
     */
    fun addressOf(git: GitClient, server: String, repository: RemoteRepository, finder: RepositoryFinder): String? {
        if (git.roots().let { it.isNotEmpty() && !finder.takes(repository, it) }) return null
        // asked of SSH alone: the web's is the answer whether or not it opens. One naming another server would take the project there
        return repository.ssh?.takeIf { url -> remoteHost(url)?.let { serverOf(git, it) } == server && git.opens(url) } ?: "https://$server/${repository.path}.git"
    }

    /** Connects [git] to [url], found for going [to]: its first remote, the one write to its settings. Throws, nothing changed, when it has one by now, or you chose another place meanwhile. */
    fun connect(git: GitClient, url: String, to: Destination) {
        if (headed[git.root] != to) throw CliException("You chose another place meanwhile, so nothing was changed")
        git.addOrigin(url)
        headed.remove(git.root)
        drop(git) { it?.let(::kindOnly) }
    }

    private fun serverOf(git: GitClient, at: RemoteHost) = resolvedHost(at) { sshHost(git.sshHostname(it)) }

    /** Your answer to what a company's [server] runs, a kind's name or null for none of them (spec/gitlab.md, Picking the host, step 4): kept for every project on it. */
    fun serverRuns(git: GitClient, server: String, kind: String?) {
        serverKinds.say(server, kind ?: ServerKinds.OTHER)
        drop(git) { Pick(null, unit = named(kind)?.unit ?: ReviewUnit.PR, name = kind, server = server) }
    }

    /**
     * [login] signed in from [git]'s own card: a repository signed out of that account is back on it, through Review Lens. Why
     * it isn't, when its file can't be read or written: said, never thrown, as the sign-in itself is stored.
     */
    fun signedInHere(git: GitClient, server: String, login: String): String? =
        runCatching { AccountFile(git).let { if (it.signedOut(server).equals(login, ignoreCase = true)) it.remember(server, login, HeldAccount.OWN) } }.exceptionOrNull()?.message

    /**
     * Whether [git]'s repository, just signed out, was the last to use Review Lens's own sign-in of [login] on [server]: its
     * calls went through it ([Accounts.usedBy]), and those of no other folder whose own file still names the account do. Runs
     * git in each: off EDT. Throws when the list of accounts can't be read: not told, so its sign-in stays, and it is said.
     */
    fun lastUse(git: GitClient, server: String, login: String, accounts: Accounts = Accounts.ide): Boolean {
        val folders = accounts.row(server, login)?.folders ?: return false
        return git.root.toString() in folders && folders.none { names(Path.of(it), server, login) }
    }

    /** Whether any repository still uses Review Lens's own sign-in of [login] on [server], as far as can be told ([names]). Runs git in each: off EDT. */
    fun inUseAnywhere(server: String, login: String, accounts: Accounts = Accounts.ide): Boolean =
        accounts.row(server, login)?.folders.orEmpty().any { names(Path.of(it), server, login) }

    /** The accounts Review Lens itself holds on [server], from its list alone. */
    fun own(server: String): List<String> = runCatching { Accounts.ide.held(server) }.getOrDefault(emptyList())

    /**
     * Whether [folder]'s own file names [login], true when that can't be told: its drive isn't there, or a read failed.
     * ponytail: gone is a folder missing where its parent is there, so one moved with its parent keeps the sign-in, and a
     * repository at the top of a drive loses it with the drive; the volume's own list would tell them apart.
     */
    private fun names(folder: Path, server: String, login: String): Boolean =
        if (Files.notExists(folder.resolve(".git"))) Files.notExists(folder) && folder.parent?.let(Files::notExists) == true
        else runCatching { AccountFile(GitClient(folder)).login(server).equals(login, ignoreCase = true) }.getOrDefault(true)

    /**
     * Remembers [login] through [via], the one [git]'s first list was read as on [server], while none is (spec/gitlab.md, Signing in, step 7).
     * The cached pick was made before the file existed, so the next call picks again ([current]), as [login], by name.
     * A file that can't be written is logged, never the list's failure: the list was read, and the next one tries again.
     */
    fun remember(git: GitClient, server: String, login: String, via: String?) {
        runCatching { AccountFile(git).rememberIfNone(server, login, via) }.onFailure { logger<ReviewHosts>().info("account.json not written", it) }
    }

    /**
     * Every account [server] can be reviewed as, known without the network (the switch's menu, spec/gitlab.md, Signing in,
     * step 7): Review Lens's own, its kind's CLI's ([HostKind.held]), and [viewer], whom the list was read as through
     * [cli]; one row per login, in any case, naming each sign-in holding it. Throws when the project's computer can't be asked: fewer accounts could settle a question nobody answered. Reads files: off EDT.
     */
    fun held(git: GitClient, server: String, viewer: String?, cli: String?): List<HeldAccount> =
        // Review Lens's own from its list, never the keychain, which may wait on a prompt; one whose sign-in ended is no
        // account to switch to ("Use <other> here", step 7)
        heldOf(own(server), kindOf(server, git.machine)?.held(server, git.machine).orEmpty(), viewer, cli)

    /** [held] from what it read: [own], Review Lens's; [tool], the kind's CLI's; [viewer] through [cli]. Own first, one row per login. */
    internal fun heldOf(own: List<String>, tool: List<HeldAccount>, viewer: String?, cli: String?): List<HeldAccount> {
        val read = viewer?.let { v -> cli?.let { HeldAccount(v, listOf(it)) } }
        val all = own.map { HeldAccount(it, listOf(HeldAccount.OWN)) } + tool + listOfNotNull(read)
        return all.groupBy { it.login.lowercase() }.values.map { same -> HeldAccount(same.first().login, same.flatMap { it.from }.distinct()) }
    }

    /**
     * A list's pick made as [login] through [via] (null: the one it had when you signed out here, else any), whatever is remembered or signed out: the switch's (step 7), whose list read is its check. Writes
     * nothing and keeps nothing; [switchTo] keeps it. Resolves origin and asks the CLI: off EDT.
     */
    fun pickAs(git: GitClient, login: String, via: String? = null): Pick = pick(git, list = true, login = login, via = via)

    /**
     * Who a review's [pick] goes as, for "Reviewing as" in a review (no list read): Review Lens's own when in use, else the
     * remembered account through the CLI; null when neither is known. Reads the password store: off EDT.
     */
    fun inUse(git: GitClient, pick: Pick?): InUse? {
        val server = (pick ?: return null).host?.server ?: pick.server ?: return null
        return pick.inUse(held(git, server, null, null))
    }

    /**
     * [inUse] of [git]'s review's [pick], else whom it [lost], with the accounts to switch to. While the repository is signed
     * out, by another IDE too, the IDE may still hold the account you left: that sign-in is no way back, so it isn't listed as
     * one, nor while the file can't be read. Read from the file now, as a lost review keeps its pick. Reads files: off EDT.
     */
    fun reviewer(git: GitClient?, pick: Pick?, lost: InUse?): InUse? {
        val now = inUse(git ?: return null, pick) ?: lost?.let { it.copy(held = held(git, it.server, null, null)) } ?: return null
        val left = git.takeUnless { now.signedIn }?.let { runCatching { AccountFile(it).signedOut(now.server) }.getOrDefault(now.login) } ?: return now
        return now.copy(held = now.held.map { a -> if (a.login.equals(left, ignoreCase = true)) a.copy(from = a.from - HeldAccount.OWN) else a }.filter { it.from.isNotEmpty() })
    }

    /** The pick [git]'s calls go with now, picked again when the cached one has no host or was refused. Picks: off EDT. */
    fun now(git: GitClient, target: ReviewTarget? = null): Pick = current(git, target)?.takeIf { it.host != null } ?: fresh(git, target)

    /**
     * [git]'s review pick made again, whatever is cached, and kept for the list, Start and the checks. For the review of
     * [target], one made on another server is no host and names no account, so the review never goes, is lost or is
     * remembered as an account there: only why is said. Picks: off EDT.
     */
    fun fresh(git: GitClient, target: ReviewTarget? = null): Pick = keep(git) { pick(git, list = false, target = target) }.let { p ->
        elsewhere(p.host?.server ?: p.server, target)?.let { Pick(null, it, unit = p.unit, name = p.name) } ?: p
    }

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
            if (synchronized(picked) { (forgets.size == since).also { if (it) picked[git.root] = p } }) return p.also { if (picked[git.root] === it && it.question == null) used(git, it) } // else once its list knows nothing is asked
        }
    }

    /**
     * Which of this IDE's accounts [git]'s calls go through now, from a pick kept for it, never one a switch only tried: a Sign
     * out elsewhere asks before the token goes ([lastUse]). A tool standing in for Review Lens's own changes nothing, as
     * the repository goes back to it, nor does a pick of an account switched from meanwhile. ponytail: a switch to the
     * account's other sign-in written between this read and this write may leave the folder counted, or not, until its next
     * list; one lock over both files if that ever matters.
     */
    internal fun used(git: GitClient, p: Pick) {
        val server = p.host?.server ?: return
        val (login, via) = runCatching { AccountFile(git).let { it.login(server) to it.via(server) } }.getOrElse { return }
        if (if (p.account != null) login != null && !login.equals(p.account, ignoreCase = true) else p.standsIn != null || via == HeldAccount.OWN) return
        runCatching { Accounts.ide.usedBy(server, p.account, git.root.toString()) }.onFailure { logger<ReviewHosts>().info("accounts.json not written", it) }
    }

    /**
     * [pick]'s account when its review lost its sign-in (spec/gitlab.md, step 7): picked again (a refused token is never
     * reused), no host, and one Review Lens can sign in to bring it back; null while a host answers, or when no host is
     * for another reason (a CLI that didn't answer is said, never read as signed out). In a repository signed out, by another
     * IDE too, whom you left. Pure: the caller picks ([now]).
     */
    fun lostOf(pick: Pick): InUse? = pick.takeIf { it.host == null && it.signIn != null && !it.unanswered }?.inUse(emptyList())

    /**
     * Forgets every pick naming [login] on [server] (its own token, a stand-in for it, or lost as it): a sign-in of it
     * changed, so the next call picks again. Only the kind's words stay ([unitOf], [nameOf]), so the panel never says pull
     * requests on GitLab meanwhile. The checkouts that had one. No network.
     */
    fun forgetPicksNaming(server: String, login: String): Set<Path> = forget { names(it, server, login) }

    /** Forgets the picks [which] takes, keeping only the kind's words; the checkouts that had one. */
    private fun forget(which: (Pick) -> Boolean): Set<Path> = synchronized(picked) {
        forgets += which
        picked.filterValues(which).onEach { (root, p) -> picked[root] = kindOnly(p) }.keys
    }

    /** What stays of a forgotten pick: the kind's words and the server, so a review switched meanwhile still says whose it is. */
    private fun kindOnly(p: Pick) = Pick(null, unit = p.unit, name = p.name, server = p.host?.server ?: p.server)

    /** Whether [pick] goes as [login] on [server], as the row names it ([Pick.inUse]). */
    internal fun names(pick: Pick, server: String, login: String): Boolean =
        (pick.host?.server ?: pick.server) == server && pick.inUse(emptyList())?.login.equals(login, ignoreCase = true)

    /**
     * Makes [pick]'s account (made by [pickAs], its list read checked) [git]'s whatever was, on the server that pick
     * resolved, and keeps the pick: nothing is resolved again, unless picks were forgotten [since] it was made (a sign-in
     * change meanwhile): then the next call picks again, as the account written. A list begun before it is made again
     * ([keep]). Remembered through [via], the sign-in you picked; with none, the one it had when you signed out here, though
     * another stands in for it now, as the first is used again once it works. Throws when the pick has no host, so a switch never reports done without a write.
     */
    fun switchTo(git: GitClient, pick: Pick, since: Int = forgetCount(), via: String? = null) {
        val server = pick.host?.server ?: pick.server?.takeIf { pick.finder != null } ?: throw CliException("No host to switch on")
        val login = pick.remembered ?: throw CliException("No account to switch to")
        AccountFile(git).let { it.remember(server, login, via ?: it.leftVia(server, login) ?: pick.via) }
        // its list read named the account: checked
        val kept = pick.copy(unchecked = false)
        synchronized(picked) { picked[git.root] = if (forgets.size == since) kept else kindOnly(pick); forgets += { false } }
        used(git, kept)
    }

    /** Whether [git]'s repository goes as [login] on [server] already, or did until you signed out here: picking it changes only its sign-in. */
    fun goesAs(git: GitClient, server: String, login: String): Boolean = AccountFile(git).let { it.login(server) ?: it.signedOut(server) }.equals(login, ignoreCase = true)

    /**
     * Which sign-in of [login] on [server] [git]'s calls go through now: the review's [pick]'s, else its last list's (glab's
     * unchecked one too), one standing in included; with none made as [login], the one remembered, or left at a Sign out.
     */
    fun viaInUse(git: GitClient, server: String, login: String, pick: Pick? = null): String? =
        (pick ?: picked[git.root])?.takeIf { it.host != null && names(it, server, login) }?.via
            ?: AccountFile(git).let { f -> f.via(server)?.takeIf { f.login(server).equals(login, ignoreCase = true) } ?: f.leftVia(server, login) }

    /** The list showed that the keychain didn't keep [login]'s sign-in on [server] ([Pick.notice]): not said again. */
    fun said(server: String, login: String) = Accounts.ide.said(server, login)

    /** A list load's pick, whole: the host naming the repository to list, origin's fork and why there is no host. */
    fun forList(git: GitClient): Pick = keep(git) { pick(git, list = true) }

    /**
     * Where [repo] is fetched from (spec/README.md, Forks): the remote on origin's host that names it, with its own URL and
     * credentials, by name so git rewrites its URL once; else origin's URL with the path swapped; null for a local origin.
     */
    fun fetchSource(git: GitClient, repo: String, target: ReviewTarget? = null): String? {
        val on = servers(git)
        return originsHost(git, on, target)?.second?.firstOrNull { remotePath(it.url).equals(repo, ignoreCase = true) }?.name ?: ownRemote(git, on, target)?.let { withPath(it.url, repo) }
    }

    /** Every remote of [git] and its server, an SSH alias resolved to its real name; null for a local path. */
    private fun servers(git: GitClient): Map<Remote, String?> {
        val aliases = HashMap<String, String>()
        return parseRemotes(git.remoteUrls()).associateWith { r -> remoteHost(r.url)?.let { at -> resolvedHost(at) { alias -> aliases.getOrPut(alias) { sshHost(git.sshHostname(alias)) } } } }
    }

    /**
     * The remote [git]'s calls go by: for the review of [target] the one it was listed on, while that is still on its server (a
     * repository beside the project's own names no remote: any there), whichever website the project is on now; else the project's own.
     */
    private fun ownRemote(git: GitClient, on: Map<Remote, String?>, target: ReviewTarget?): Remote? {
        val there = on.keys.filter { target?.server == null || on[it] == target.server }
        return target?.let { t -> there.firstOrNull { it.name == t.ownRemote } ?: t.repo?.let { git.ownRemote(there) } } ?: git.ownRemote(on.keys.toList())
    }

    /** origin's host and the remotes on it, as gh reads them ([target]: [ownRemote]'s); null for a local origin. */
    private fun originsHost(git: GitClient, on: Map<Remote, String?> = servers(git), target: ReviewTarget? = null): Pair<String, List<Remote>>? {
        val host = on[ownRemote(git, on, target) ?: return null] ?: return null
        return host to on.filterValues { it == host }.keys.toList()
    }

    /**
     * The websites there are to review [git] on (spec/gitlab.md, Setting up a project), one for each server whose kind is known,
     * through its own remote there, and the project's own whatever it is, so there is always a way there and back; null with fewer than two. May ask a CLI: off EDT.
     */
    private fun websites(git: GitClient, on: Map<Remote, String?>): Websites? {
        val named = on.filterKeys { remotePath(it.url) != null }.entries.groupBy({ it.value }, { it.key })
        if (named.size < 2) return null // one website: no CLI is asked what another server is
        val own = git.ownRemote(on.keys.toList())?.let(on::get)
        val byRule = ownRemote(on.keys.toList())?.let(on::get) // still there to go back to, once you picked another
        val all = named.mapNotNull { (server, remotes) ->
            val kind = kindOf(server ?: return@mapNotNull null, git.machine)
            if (kind == null && server != own && server != byRule) return@mapNotNull null
            val remote = git.ownRemote(remotes)!!
            Website(remote.name, server, place(server, remotePath(remote.url), kind)!!, kind?.name, kind?.unit ?: ReviewUnit.PR)
        }.sortedBy { it.server }
        if (all.size < 2) return null
        return Websites(all, all.firstOrNull { it.server == own } ?: all.first(), answered = WebsiteChoice(git).remote().let { it != null && on.any { (r, server) -> r.name == it && server != null } })
    }

    /** [connected]'s pick; for a [list], with the websites to choose from, and none made while you are still to say which. */
    private fun pick(git: GitClient, list: Boolean, login: String? = null, via: String? = null, target: ReviewTarget? = null): Pick {
        val on = servers(git)
        if (on.isEmpty() && list) return unlinked(git, login, via)
        // a review is on its own remote: never asked, never told
        val websites = if (list) websites(git, on) else null
        if (websites?.answered == false && login == null) return Pick(null, websites = websites)
        return connected(git, originsHost(git, on, target) ?: return Pick(null, websites = websites), list, login, via, target).copy(websites = websites)
    }

    /** A list's pick for [git] with no remote: where it can go, and once that is picked, the account there. */
    private fun unlinked(git: GitClient, login: String?, via: String?): Pick {
        val to = headed[git.root]
        val start = Unlinked(git.root.fileName?.toString().orEmpty(), kinds.mapNotNull { k -> k.signInApp?.let { OfferedWebsite(k.name, it.server, k.badge) } }.sortedBy { it.name }, to)
        if (to == null) return Pick(null, unlinked = start)
        val p = connected(git, to.server to emptyList(), list = true, login, via, target = null)
        val kind = named(p.name)
        return p.copy(unlinked = start.copy(host = wordsFor(to.server, kind), badge = kind?.badge, new = kind?.newRepository(to.server, start.folder)))
    }

    /** The host and account for [git], from the kind origin's host is; for a [list], on the repository it lists. */
    private fun connected(git: GitClient, at: Pair<String, List<Remote>>, list: Boolean, login: String?, via: String?, target: ReviewTarget?): Pick {
        val (server, remotes) = at
        // a review's own words say its kind, whatever was said of the server since; only a list asks the server
        val known = target?.takeIf { it.reviewable }?.let { t -> kinds.singleOrNull { it.unit == t.unit } } ?: kindOf(server, git.machine)
        var why: String? = null
        val kind = known ?: (if (list) try { asked(server) } catch (e: CliException) { why = e.message; null } else null)
            ?: return Pick(null, server = server, runs = runs(server, null, why))
        return pick(kind, git, server, remotes, list, login, via).copy(unit = kind.unit, server = server, name = kind.name, runs = runs(server, kind))
    }

    private fun pick(kind: HostKind, git: GitClient, server: String, remotes: List<Remote>, list: Boolean, login: String?, via: String?): Pick {
        val file = AccountFile(git)
        // signed out here: nobody is asked, gh and glab included; the card offers the way back
        val left = try { file.signedOut(server) } catch (e: CliException) { return Pick(null, e.message, unanswered = true) }
        if (login == null && left != null) return Pick(null, signIn = server, signedOut = left)
        val first = if (login == null && list && file.login(server) == null) firstOpen(git, server, kind) else null
        // two accounts or more: asked before any is used
        first?.takeIf { it.isInitialized() }?.let { return Pick(null, question = it) }
        return kind.connect(git, server, remotes, list, login ?: file.login(server), if (login != null) via ?: file.leftVia(server, login) else file.via(server)).let { p -> if (p.host != null) p.copy(question = first) else p }
    }

    /**
     * Which of [kinds] [server] is (spec/gitlab.md, Picking the host, step 4): by its name, else as it or you said, else the first a
     * CLI knows it as; null when nobody knows, or its name says none. May ask a CLI, never the server ([asked]): off EDT.
     */
    private fun kindOf(server: String, on: Machine, kinds: List<HostKind> = this.kinds): HostKind? {
        kinds.firstOrNull { it.appOn(server) != null }?.let { return it }
        if (UnsupportedWebsites.nameOf(server) != null) return null
        val said = serverKinds.of(server) ?: return kinds.firstOrNull { it.claims(server, on) }
        return kinds.firstOrNull { it.name == said }
    }

    /**
     * What [server] itself says it runs, signed out, and kept; null when its answers show no one kind, or you or its name said it is none.
     * Throws when it can't be reached, which keeps nothing. Uses the network: off EDT.
     */
    private fun asked(server: String): HostKind? {
        if (UnsupportedWebsites.nameOf(server) != null || serverKinds.of(server) != null) return null
        for (path in kinds.mapNotNull { it.sign?.path }) {
            val answer = askServer(server, path) ?: continue
            val kind = kinds.filter { it.sign?.shows?.invoke(answer) == true }.singleOrNull() ?: continue
            // what you said while it was asked stays
            return named(runCatching { serverKinds.sayIfNone(server, kind.name) }.onFailure { logger<ReviewHosts>().info("servers.json not written", it) }.getOrDefault(kind.name))
        }
        return null
    }

    /** What a company's own [server] runs, [kind] or [why] it isn't known, and what else you may say; null for a public one that a kind here signs in to. */
    private fun runs(server: String, kind: HostKind?, why: String? = null): ServerRuns? {
        if (appOf(server) != null) return null
        val website = UnsupportedWebsites.nameOf(server)
        return ServerRuns(server, kinds.filter { it.tokens != null }.map { KindName(it.name, it.serverName) }, kind?.name, kind?.tokens?.on(server), other = kind == null && (website != null || serverKinds.of(server) == ServerKinds.OTHER), website, why)
    }
}

/** The failure of a call that needs a host none was picked for: [why] when the pick said one (an old `gh`), else sign in. */
fun noHost(why: String?) = CliException(why ?: "Sign in to this repository's host", unsent = true)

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

/** The host an SSH HostName serves: a kind's own name for SSH over port 443 is its server ([HostKind.sshNames]). */
fun sshHost(hostname: String): String = ReviewHosts.kinds.firstNotNullOfOrNull { it.sshNames[hostname] } ?: hostname
