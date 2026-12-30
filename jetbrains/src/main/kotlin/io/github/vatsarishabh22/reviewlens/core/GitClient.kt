package io.github.vatsarishabh22.reviewlens.core

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString

/** Git operations on the repository checked out at [root]. */
class GitClient(val root: Path) {
    /** The computer this checkout is on ([Machine.of]). Off EDT. */
    val machine: Machine by lazy { Machine.of(root) }

    /** [path], as the IDE writes one (with `/`, on Windows too), from [root], as git writes it; null outside (the top of a drive, `D:/`, already ends in one). The one place the two meet. */
    fun within(path: String): String? = "${root.invariantSeparatorsPathString.removeSuffix("/")}/".let { top -> path.takeIf { it.startsWith(top) }?.removePrefix(top) }

    /**
     * Where Review Lens keeps a review's commits apart from every branch: the fetched head, a stack's merge base, a
     * review's start. ponytail: never deleted, like the state file beside it; a few small refs per PR ever reviewed.
     */
    fun reviewRef(key: String) = "refs/review-lens/$key"

    /**
     * Fetches a review's [head] (the host's refspec source) into [reviewRef], plus its [base] branch, and a stack [parent]'s
     * head (its refspec source and state key) in the same call, from [url] with the base [into] a private ref, or else
     * from [remote] with the base in its own refs (`origin/`); returns the review's ref.
     */
    fun fetchReview(head: String, key: String, base: String, parent: Pair<String, String>? = null, url: String? = null, into: String? = null, remote: String = REMOTE): String {
        val ref = reviewRef(key)
        git("fetch", "--no-tags", url ?: remote, "+$head:$ref", "+refs/heads/$base:${into ?: "refs/remotes/$remote/$base"}",
            *listOfNotNull(parent?.let { (source, parentKey) -> "+$source:${reviewRef(parentKey)}" }).toTypedArray())
        return ref
    }

    /**
     * The project's own remote [among] all of them, or some, usually `origin`; null without remotes. The one you picked between two websites, until
     * `origin` is on that website too, in another repository: the project moved there. In the same one your pick goes on, as its reviews' drafts are kept under its name.
     */
    fun ownRemote(among: List<Remote> = parseRemotes(remoteUrls())): Remote? {
        val name = if (among.size > 1) WebsiteChoice(this).remote() else null
        val picked = among.firstOrNull { it.name == name && remotePath(it.url) != null } ?: return ownRemote(remotes = among)
        val origin = among.firstOrNull { it.name == REMOTE } ?: return picked
        return if (!remotePath(origin.url).equals(remotePath(picked.url), ignoreCase = true) && serverOf(origin) == serverOf(picked)) origin else picked
    }

    /** The server [remote] is on; null for a local path. ponytail: a name for SSH over port 443 (`ssh.github.com`) is another server here, as only its kind of host knows it. */
    private fun serverOf(remote: Remote): String? = remoteHost(remote.url)?.let { resolvedHost(it, ::sshHostname) }

    /** What ssh connects to for [alias]: an `~/.ssh/config` Host alias (`github-personal`) names its real HostName. No network. */
    fun sshHostname(alias: String): String = runCatching { parseSshHostname(runCli(root, "ssh", "-G", alias, timeoutMs = 10_000)) }.getOrNull() ?: alias

    /** [ownRemote]'s URL: "origin" in this code's words is the project's own remote, whatever its name. */
    fun originUrl(): String? = ownRemote()?.url

    /** [ownRemote]'s name; `origin` without remotes. */
    fun ownRemoteName(): String = ownRemote()?.name ?: REMOTE

    /** The URL of the remote named [name]; null when there is none. */
    fun remoteUrl(name: String): String? = runCatching { git("remote", "get-url", name) }.getOrNull()?.ifBlank { null }

    /** Every remote's fetch URL as git uses it (`url.<base>.insteadOf` applied, as gh reads it), `git remote -v` lines; empty without remotes. */
    fun remoteUrls(): String = runCatching { git("remote", "-v") }.getOrDefault("")

    /** Every remote's own [setting] as `remote.<name>.<setting> <value>` lines; empty without one. */
    fun remoteSettings(setting: String): String = runCatching { git("config", "--get-regexp", "^remote\\..*\\.$setting$") }.getOrDefault("")

    /** The first commits of the project, on any branch: another repository holds one of them exactly when the two share history. None before a first commit. */
    fun roots(): List<String> = git("rev-list", "--max-parents=0", "--exclude=refs/stash", "--exclude=refs/review-lens/*", "--all").lines().filter { it.isNotBlank() }

    /** Whether git opens [url] with its own sign-in, as every fetch will. Uses the network: off EDT. */
    fun opens(url: String): Boolean = runCatching { runCli(root, "git", "ls-remote", "--", url, "HEAD", timeoutMs = 10_000) }.isSuccess

    /** Connects the project to [url] as `origin`. Only ever adds: git refuses when there is one, and changes nothing. */
    fun addOrigin(url: String) { git("remote", "add", "--", REMOTE, url) }

    fun fetchAll(remote: String) = git("fetch", "--no-tags", remote)

    fun remoteBranches(): List<String> =
        // lstrip, not short: git shortens refs/remotes/origin/HEAD to a bare "origin", which slipped past the HEAD filter
        git("branch", "-r", "--format=%(refname:lstrip=2)").lines().filter { it.isNotBlank() && !it.endsWith("/HEAD") }

    /** What stands before the first upload to [remote]; null once a branch of it was fetched or pushed here. */
    fun firstUpload(remote: String = ownRemoteName()): FirstUpload? {
        if (remoteBranches().any { it.startsWith("$remote/") }) return null
        val on = runCatching { git("symbolic-ref", "--short", "-q", "HEAD") }.getOrNull()?.ifBlank { null }
        // each branch with the folder it is open in, this one or another worktree
        val all = git("for-each-ref", "--format=%(refname:lstrip=2)%09%(worktreepath)", "refs/heads").lines().filter { it.isNotBlank() }.associate { it.substringBefore('\t') to it.substringAfter('\t', "") }
        val usual = listOfNotNull(runCatching { git("config", "init.defaultBranch") }.getOrNull(), "main", "master")
        val main = usual.firstOrNull { it in all } ?: on ?: all.keys.firstOrNull() ?: usual.first()
        return FirstUpload(main in all, on, main, all[main]?.takeIf { main != on && it.isNotEmpty() }?.let(Path::of)?.takeIf(Files::exists)?.toString()) // spelled as this system does, git writes / on Windows too
    }

    fun defaultBase(remote: String): String =
        // not --short: beside a local branch of the same name git answers `remotes/upstream/main`
        runCatching { git("symbolic-ref", "refs/remotes/$remote/HEAD").removePrefix("refs/remotes/") }.getOrNull()
            // a remote added by hand names none before git 2.48's fetch: the usual name it has
            ?: listOf("$remote/main", "$remote/master").let { usual -> usual.firstOrNull { it in remoteBranches() } ?: usual.first() }

    /** The remote [branch] (`upstream/feat`) is on; null when none has its name. A remote's name may hold a `/`. */
    fun remoteOf(branch: String): Remote? = parseRemotes(remoteUrls()).filter { branch.startsWith("${it.name}/") }.maxByOrNull { it.name.length }

    /** The ref of [remoteBranch] (`upstream/main`) by its full name: a local branch may have the short one, and git reads that first. */
    fun remoteRef(remoteBranch: String) = "refs/remotes/$remoteBranch"

    fun mergeBase(a: String, b: String): String = git("merge-base", a, b)

    fun isAncestor(a: String, b: String): Boolean = runCatching { git("merge-base", "--is-ancestor", a, b) }.isSuccess

    /**
     * A commit of [a] merged with [b] (both full ids, both its parents), on no branch: kept from git's cleanup under [pin]
     * and reused while its parents are the same; null when they conflict (merge-tree exits 1) or git is older than 2.38.
     */
    fun mergeCommit(a: String, b: String, pin: String): String? = runCatching {
        if (runCatching { git("rev-parse", "$pin^1", "$pin^2").lines() }.getOrNull() == listOf(a, b)) return@runCatching git("rev-parse", pin)
        val tree = git("merge-tree", "--write-tree", a, b)
        git("-c", "user.name=Review Lens", "-c", "user.email=review-lens@localhost", "commit-tree", tree, "-p", a, "-p", b, "-m", "Review Lens: $a merged with $b")
            .also { pin(pin, it) }
    }.getOrNull()

    /** Keeps [rev] from git's cleanup under [ref] (a commit on no branch would go after about two weeks). */
    fun pin(ref: String, rev: String) = git("update-ref", ref, rev)

    /** Commits in `from..to`, newest first, with author and commit time (epoch seconds). */
    fun commits(from: String, to: String): List<Commit> =
        git("log", "--format=%H%x09%an%x09%ct%x09%s", "$from..$to").lines().filter { it.isNotBlank() }.map {
            val parts = it.split('\t', limit = 4)
            Commit(parts[0], parts.getOrElse(3) { "" }, parts[1], parts[2].toLong())
        }

    fun changes(range: ScopeRange): List<FileChange> = parseChanges(
        git("diff", "--raw", "-z", "--no-abbrev", "-M", range.from, range.to),
        git("diff", "--numstat", "-z", "-M", range.from, range.to),
    )

    fun commitShas(range: ScopeRange): Set<String> = git("rev-list", "${range.from}..${range.to}").lines().toSet()

    fun blame(rev: String, path: String): Blame = parseBlame(git("blame", "--porcelain", rev, "--", path))

    /**
     * Every file's changed lines in [range]; paths unquoted, so a non-ASCII name reads as itself. A file at least [alike] percent
     * the same is renamed (git's own 50). By git's defaults whatever the user's config says, as a host's own diff is.
     */
    fun changedLines(range: ScopeRange, alike: Int = 50): Map<String, LineChanges> = parseChangedLines(
        runCli(root, "git", "-c", "core.quotePath=false", "diff", "-U0", "--no-color", "--no-ext-diff", "--no-textconv", "--no-prefix", "--diff-algorithm=myers", "--indent-heuristic",
            "--inter-hunk-context=0", "-M$alike%", "-l1000", range.from, range.to, trim = false))

    /** File content at [rev], or "" when the file does not exist there (added files have no base). */
    fun show(rev: String, path: String): String = runCatching { runCli(root, "git", "show", "$rev:$path", trim = false) }.getOrDefault("")

    /**
     * The repository's private dir (`.git`, or the worktree's own git dir), asked once: saving a tick runs on the UI
     * thread, where running git is forbidden (it showed as "IDE error occurred").
     */
    val gitDir: Path by lazy { root.resolve(git("rev-parse", "--git-dir")) }

    /** The branch HEAD is on, or the commit SHA when HEAD is detached. */
    fun currentRef(): String = runCatching { git("symbolic-ref", "--short", "-q", "HEAD") }.getOrNull()?.ifBlank { null } ?: git("rev-parse", "HEAD")

    /** Tracked changes and untracked files as `git status --short` lines (`M  app.py`), ignoring the IDE's own `.idea/`. */
    /** The reviewer's work: tracked changes (`.idea/` included) and untracked files, except the IDE's untracked scratch in `.idea/`. */
    fun dirtyFiles(): List<String> =
        runCli(root, "git", "status", "--porcelain", trim = false).lines().filter { it.isNotBlank() && !it.startsWith("?? $IDE_DIR/") && it != "?? $IDE_DIR" }

    fun isDirty(): Boolean = dirtyFiles().isNotEmpty()

    /**
     * Tracked files changed here (staged or not) that also differ between HEAD and [target]: exactly what makes
     * `git checkout <target>` refuse. Other changes, a file the IDE just staged for one, are carried across untouched.
     */
    fun blockingCheckout(target: String): List<String> {
        val changed = git("diff", "--name-only", "HEAD").lines().filter { it.isNotBlank() }
        if (changed.isEmpty()) return changed
        val moving = git("diff", "--name-only", "HEAD", target).lines().toSet()
        return changed.filter { it in moving }
    }

    /** Every tracked path at HEAD, for the panel's whole-project view. */
    fun trackedFiles(): List<String> = git("ls-files").lines().filter { it.isNotBlank() }

    /**
     * Stashes the reviewer's work, untracked files included, under [message] so it can be found again by name. Tracked
     * files in `.idea/` go too: teams commit them and a PR can change them. The IDE's untracked scratch there stays put:
     * the open IDE keeps rewriting it, which would stop the stash from re-applying.
     */
    fun stash(message: String) = git("stash", "push", "--include-untracked", "-m", message, "--", ".",
        *git("ls-files", "--others", "--exclude-standard", "-z", "--", IDE_DIR).split('\u0000').filter { it.isNotEmpty() }.map { ":(exclude,literal)$it" }.toTypedArray())

    /** Stashes the changes to [paths] only, under [message]; for what was written during a review, which isn't the reviewer's work. */
    fun stashPaths(message: String, paths: List<String>) = git("stash", "push", "-m", message, "--", *paths.map { ":(literal)$it" }.toTypedArray())

    /**
     * Pops the stash saved under [message]. Returns false and keeps the stash when it does not apply cleanly,
     * so nothing is ever lost; returns null when no such stash exists.
     */
    fun restoreStash(message: String): Boolean? {
        val ref = git("stash", "list", "--format=%gd%x09%gs").lines()
            .firstOrNull { it.substringAfter('\t').endsWith(": $message") }?.substringBefore('\t') ?: return null
        // --index brings staged changes back as staged; it refuses up front (changing nothing) when that cannot apply.
        // A plain pop that conflicts leaves the stash in place, so a failure never loses work.
        return runCatching { git("stash", "pop", "--index", ref) }.recoverCatching { git("stash", "pop", ref) }.isSuccess
    }

    /** Creates or resets local [branch] to [sha] and checks it out; fails without touching anything if the tree is dirty. */
    fun checkoutBranchAt(branch: String, sha: String) = git("checkout", "-B", branch, sha)

    fun checkout(ref: String) = git("checkout", ref)

    fun revParse(ref: String): String = git("rev-parse", ref)

    private fun git(vararg args: String) = runCli(root, "git", *args)

    companion object {
        /** The usual name of the project's own remote, and the one a review saved without a name is on. */
        const val REMOTE = "origin"
        // The IDE's settings folder. Only its untracked files are left out of a park; an ignored `.idea` (the plugin
        // template's shape) lists none, so no exclude ever names an ignored path, which git add would refuse.
        private const val IDE_DIR = ".idea"

        /**
         * The repo root in the IDE's own spelling of the path. `--show-toplevel` resolves symlinks (macOS /tmp is
         * /private/tmp), and a file opened through that spelling is outside the project: no guard, no bar, a dialog.
         */
        fun forProject(basePath: String): GitClient =
            GitClient(Path.of(basePath).resolve(runCli(Path.of(basePath), "git", "rev-parse", "--show-cdup")).normalize())

        /**
         * Whether [basePath] is in a git repository or holds one, by its files alone: git answers the same exit code for one it only distrusts.
         * ponytail: only the folders directly in it are looked at; the IDE's own roots if projects keep theirs deeper.
         */
        fun isNear(basePath: String): Boolean = Path.of(basePath).let { base ->
            fun has(folder: Path) = Files.exists(folder.resolve(".git"))
            generateSequence(base) { it.parent }.any(::has) || runCatching { Files.list(base).use { all -> all.anyMatch(::has) } }.getOrDefault(false)
        }
    }
}
