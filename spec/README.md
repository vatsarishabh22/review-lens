# The Review Lens contract

Every editor (`jetbrains/`, `vscode/`, …) implements this page. The UI is each editor's own; **what happens to the
repository is shared**. That's why a review started in one editor can be resumed or exited in another, on the same
checkout. The approved UX is `prototype/review-lens.html`.

```mermaid
flowchart LR
    L[List] --> F[Fetch] --> S["Start<br/>active.json, park, checkout"] --> R["Read · Viewed · Comment"]
    R --> FI["Finish<br/>one review on the host, or mark reviewed"] --> E
    R --> E["Exit<br/>checkout, restore, delete active.json"]
```

## The flow

The same steps on every host; [gitlab.md](gitlab.md#the-flow) has GitLab's calls.

| Step | What happens | git / GitHub's API |
|---|---|---|
| List | Open PRs, the ones waiting on you first (your login is in their `reviewRequests`), [stacks](#stacks) grouped. Without an account for the host, remote branches instead (and say so); one opened or under review is called a branch, never a PR or MR. | the account: `gh auth token --hostname <host>` (gh's sign-in, kept in memory) · GraphQL `viewer{login} repository{pullRequests(states:OPEN,first:100,orderBy:CREATED_AT DESC){number title headRefName headRefOid baseRefName author{login name} body additions deletions changedFiles updatedAt reviewRequests{requestedReviewer{login}} isCrossRepository}}` (`gh pr list`'s own query) and, alongside, each PR's `commits(last:100){commit{oid}}` · without an account: `git branch -r --format=%(refname:lstrip=2)` and `git symbolic-ref --short refs/remotes/origin/HEAD` (default `origin/main`) |
| Fetch | A PR's head into a private ref, plus its base, plus its stack parent's head when it has one. A branch: fetch the remote. Then the commits since the merge base, or since the parent's head. | `git fetch --no-tags origin +pull/<n>/head:refs/review-lens/pr-<n> +refs/heads/<base>:refs/remotes/origin/<base>` · a PR in a repository other than `origin`'s (a fork's parent, or the `upstream` gh picks): `git fetch --no-tags <its URL> +<head ref>:refs/review-lens/<key> +refs/heads/<base>:refs/review-lens/<key>-into`, plus its stack parent's head the same way into `refs/review-lens/<parent key>`; `<head ref>` is the host's (`pull/<n>/head` on GitHub, `refs/merge-requests/<iid>/head` on GitLab); the base is read from `refs/review-lens/<key>-into` · branch: `git fetch --no-tags origin` · `git merge-base <base> <head>` · `git log --format=%H%x09%an%x09%ct%x09%s <mergeBase>..<head>` |
| Scope | No pick, or every commit: `from = mergeBase`, or for a PR in a stack the parent's head (see [Stacks](#stacks)). A contiguous pick: `from = <oldest picked>^`, `to = <newest picked>`. "Since your last review": `from = seenHead`, `to = head`, offered only when `seenHead` is still in the PR's history and newer commits exist. Starting or re-scoping sets `seenHead = head`. Starting again selects the saved scope's commits (`scope-saved` below): the ones picked, or those "Since your last review" covered; all of them when it was the whole review or a commit is gone (a force-push), or when they are every commit now. Untouched, it is the saved range again, never one rebuilt from its commits (a merged side branch would widen it); when one merged since sits between the picks, all commits. New commits to review (the list's 🔄, told by the head just fetched) select "Since your last review" instead, or all commits when that isn't offered. | |
| Checks | One line on a PR's page for its latest push, the same rule on every host: any failed check wins (`2 checks failing`, while others still run too), then any still running (`Checks running`), then `Checks passed`; none, no line. A host only says which of its own words mean failed, running or passed. A read that fails is said once, in a balloon | GraphQL `commits(last:1){nodes{commit{statusCheckRollup{contexts(first:100)}}}}` |
| Start | 1. Write `active.json` **first**, so a crash can always get back. 2. Park the work if the tree is dirty: tracked files (the editor's settings folder included, since teams commit files there and a PR can change them) and untracked files, except untracked files in the editor's settings folder (its scratch, rewritten constantly). 3. Check out the review branch **at the scope's end** (`range.to`), so the files on disk are exactly what the scope shows. On any failure: go back, restore, delete `active.json`. | `git status --porcelain` minus `?? .idea/…` lines · `git stash push --include-untracked -m "review-lens: parked from <ref> for <label>" -- . ":(exclude,literal)<each path of git ls-files --others --exclude-standard -- .idea>"` · `git checkout -B review/<key> <range.to>` |
| Read | Full files at `range.to`, changed lines marked against `range.from`. PR files are read-only. Blame on the caret line only when a commit in the scope last changed it. | `git diff --raw -z --no-abbrev -M <from> <to>` · `git diff --numstat -z -M <from> <to>` · `git show <rev>:<path>` · `git blame --porcelain <to> -- <path>` · `git rev-list <from>..<to>` |
| Viewed | Tick a file: `reviewed[path] = <its blob at range.to>`. A later change to the file un-ticks it (🔄). A folder's tick is a tick of each file directly in it (or an untick of each, when all are ticked), sent as one batch. See [Viewed sync](#viewed-sync). | GraphQL `markFileAsViewed` / `unmarkFileAsViewed`, one aliased mutation per file in one call (3 files: 0.9 s vs 2.4 s one by one; 300 in one call: 2.5 s), read with `pullRequest.files.viewerViewedState` and `viewer{login}`, who the review goes as |
| Comment | Drafts are kept in `drafts`, each pinned to the file version (`blob`) it was written on. A comment covers `line`, or `startLine`..`line` when lines were selected; a range must sit in one block of the diff (changed lines and the 3 around them), as GitHub requires. **Suggest a change** puts the covered lines into a ` ```suggestion ` block in the body, for the author to edit and commit on github.com; a suggestion in any comment shows as the covered lines removed and the block's lines added. A **reply** to an open thread is a draft with `replyTo` = the thread's id (its `path`, `line`, `blob` are the thread's; never a `startLine`); resolved threads take no new replies. **One still being typed when the review ends**, or the editor closes on it, is kept in `typing`, apart from `drafts`, so no Finish posts it: the next Start (or load) brings it back, Start opening its file at the box: a comment only on the file version it was written on, a reply wherever its thread is now (it waits until the threads are read and its file is open, so its box is never out of sight), an edit of a pending comment as that edit (a new comment once that one is gone), an edit of a posted one in its thread, on the comment `comment` names. `typing` is a list, oldest first, each entry one box's: several wait there, one box opens at a time, and the next comes back once that one is done, or is said with a button that opens its file when that is closed. When it can't come back (another version, its file out of scope, its thread or posted comment deleted, a posted comment this account may not edit) its text goes into a notice with **Copy text**, never on a guessed line. It leaves `typing` when that notice shows, or once its box is done with (added, cancelled, copied or emptied), so a crash meanwhile brings it back again; an edit of a posted comment only once the host has its words. **A list's own Edit box** (the Comments tab) is kept the same way when the review ends or the editor closes on it. When `<key>.json` can't be read or written, a comment added or edited changes nothing and says so ("Your comment isn't saved yet"), the box staying with its text, as a delete does ("Your comment wasn't deleted"); so does a tick ("Viewed isn't saved"). One that can't be read leaves only its own row of the list without progress. | Finish: `startLine` + `startSide: RIGHT` on a range thread |
| Threads | Everyone's review threads on the PR, read when the review loads (not saved). A thread shows under its line only when GitHub anchors it to the version shown (`comments[0].commit == range.to`, `line` set, `diffSide` RIGHT): GitHub has already moved `line` to that commit. The rest (outdated, on the old side, or anchored to a newer push) are listed, not placed. Resolved threads fold to one line. Once threads are loaded, your posted drafts show as GitHub's threads instead. **An open box is never hidden with its text**, on any host: it follows its thread to a new line; its thread stays unfolded when someone resolves it meanwhile, saying so; when this version can't place the thread, or it (or the comment being edited) was deleted, the box stands in a card of its own at its line (the file's last line when it is shorter now), with the thread's first words and why, and offers **Copy text** when nothing is left to post to ("deleted" only after a read that lacks it, never after a failed one). A pending reply being edited then keeps the new text too. Comment text holds `\n` only, whatever the host sent (GitHub keeps the `\r\n` of a comment typed on Windows). When its file leaves the scope, the picked commits delete it, or a new comment's file is shown at another version (added there, no Finish of that scope would post it), the text goes into a notice with **Copy text** (none for an edit that changed nothing: its comment still says it); any other text open when the review ends comes back at the next Start (Comment, above). | GraphQL `pullRequest.reviewThreads{id path line startLine originalLine diffSide isResolved resolvedBy viewerCanResolve viewerCanUnresolve comments{id author body url commit viewerCanUpdate viewerCanDelete}}`, paginated |
| Resolve | Resolve on an open thread, Unresolve on a resolved one, shown only when GitHub allows this viewer (`viewerCanResolve` / `viewerCanUnresolve`). Sent at once, as on github.com: GitHub can't hold it in a pending review. The threads are then read again, so the card shows what GitHub answered; a refusal is said with GitHub's reason | GraphQL `resolveReviewThread` / `unresolveReviewThread` (`threadId`) |
| Edit / delete posted | Your comments already on GitHub get Edit and Delete in their card, shown only when GitHub allows this viewer (`viewerCanUpdate` / `viewerCanDelete`). Both go to GitHub at once: a posted comment is public. Edit opens the same box in place; a refused edit reopens it with the text. An edit on its way stays in `typing` until the host took it: refused with its file closed, another box open or its review ended, it waits there, and a load that finds the comment already saying it drops it. Delete asks in the card first. Deleting a thread's first comment leaves its replies; deleting its last comment removes the thread (measured). The threads are then read again | GraphQL `updatePullRequestReviewComment` (`pullRequestReviewCommentId`, `body`) / `deletePullRequestReviewComment` (`id`) |
| Finish | Opening it reloads the threads, so a thread resolved or deleted meanwhile is said before anything posts (a reply to a resolved thread still posts; one to a deleted thread waits as a draft). Then one review: summary, verdict, the pending comments **written on the file versions this scope shows** (`!posted && !replyTo && blob == the file's blob at range.to`; the others wait for their scope), and every pending reply whose thread still exists (when the threads could not be read, every reply is tried, and GitHub refusing one posts nothing). Sent drafts get `posted: true` and `verdict` = the event. GitHub keeps one pending review per person per PR, so a review you started on github.com is **adopted**: yours go into it and its comments post too (Finish says how many). What is added to a pending review lands on the PR's latest push, so when one exists and the scope ends earlier, comments can't join it: Submit is greyed with the reason (replies alone still can). If any step fails, only what Finish added is undone (a review it started is deleted; an adopted one loses just the comments Finish added): nothing is posted, nothing is marked sent, the review stays open. `<key>.json` is saved once before anything posts, so a file that can't be read or written stops Finish there: posted but not marked sent, it would post twice. What goes is worked out from that save, so a comment another editor on this folder posted meanwhile never goes again. A file that fails only once all of it posted ends the review as any Finish does (unless Exit can't be saved either: then it stays open, knowing what posted), saying "Posted on <host>, but not saved here": the editor counts them sent (the verdict and summary too) in every later read, and writes it with the next change it can save; after a restart they read as [unsettled](#an-unsettled-finish). Comments post on the commit this window shows; when another editor on this folder has moved the checkout or ended the review since, Finish posts nothing and says so. Or **Mark as reviewed**, offered once every file of the scope is viewed (before that it would record nothing): nothing is posted, drafts stay pending, `verdict` unchanged. Every finish then does Exit, and the editor shows the PR list. The summary belongs to its review: closing the box, Exit, Mark as reviewed or closing the editor saves it in `summary`, and posting clears it. One that can't be saved goes into a notice with **Copy text**; a saved one that can't be read is said in the box, which opens empty, and what is typed there never replaces it. | GraphQL, in order: `pullRequest{id headRefOid reviews(states:PENDING,first:1){nodes{id comments{totalCount}}}}` → no pending review: `addPullRequestReview{pullRequestId commitOID threads:[{path line side:RIGHT body}]}`; adopted: `addPullRequestReviewThread{pullRequestReviewId path line side:RIGHT body}` per comment → `addPullRequestReviewThreadReply{pullRequestReviewId pullRequestReviewThreadId body}` per reply → `submitPullRequestReview{event body}`; on failure `deletePullRequestReview` (started) or `deletePullRequestReviewComment` per added comment (adopted) |
| Exit | Tracked files written during the review (the editor rewriting its settings) that differ between the review commit and `originalRef` would block the checkout: only those are parked first as `review-lens: changed during review of <label>`, never applied, and the editor names them (a re-scope does the same before moving). Then back to `originalRef`, pop the stash by its message (`--index` first, plain pop as fallback; a conflict keeps the stash), delete `active.json`. Before anything moves, Exit and a re-scope check that `.git/review-lens` can be written, and Start and a re-scope that `<key>.json` can be read; else the review, and the checkout, stay as they were. A load that can't write `<key>.json` shows the review all the same, its answer saved with the next change; an `active.json` that can't be read stops Exit and Start, said, never taken as no review. When the editor opens on a review it can't open (`<key>.json` unreadable: not text, not JSON, or lacking a part the schema requires; or empty or gone; or git without its commits), or a Start's own load can't, Exit is still offered, as `active.json` is all it needs: "Your review of #7 couldn't be opened." with the reason ("Review Lens couldn't read this review's file.", "Git couldn't read this review's commits."), in the Review panel too until you exit, and the checkout stays read-only until then. An unreadable `<key>.json` stays as it is; the panel names it, as Start is refused until it is moved away. A review already on screen stays there. When `active.json` itself can't be read, the editor says how to go back by hand, with no Exit. `<key>.json` stays for next time, with the comments still being typed (`typing`) and the Finish summary (`summary`). | `git diff --name-only HEAD` ∩ `git diff --name-only HEAD <originalRef>` · `git stash push -m "review-lens: changed during review of <label>" -- <those paths>` · `git checkout <originalRef>` · `git stash list --format=%gd%x09%gs` · `git stash pop --index stash@{n}` |

Start, a re-scope, Finish, Exit and the load an editor does when it opens on a review never run under one another (see
[Running at the same time](#running-at-the-same-time)).

Badges: ⭐ not viewed · ✅ viewed at the current version · 🔄 changed since viewed.

In the list, a PR you started (`<key>.json` holds a tick, a pending draft, a `verdict`, a `summary` or a `typing`) says where you are, counted
in its saved scope (x of N files viewed at their current version); a PR you only opened says nothing. In order:

| State | Says | Button |
|---|---|---|
| Its head on GitHub (`headRefOid`) moved past the head you last reviewed (`seenHead`, else `range.to`), and the host marks files you viewed as changed since | 🔄 *k* files changed since your review; 🔄 New commits since your review until the host answers, without one, or for a verdict with nothing ticked | Review new commits (pre-selects "Since your last review"); Review again when a force-push dropped `seenHead` |
| `verdict` APPROVE / REQUEST_CHANGES (final on GitHub, whatever was read) | ✓ Approved · x of N viewed / ✓ Changes requested · x of N viewed; ✓ Reviewed · approved once x = N | Review again |
| Every file viewed | ✓ Reviewed · commented, or · N of N without a verdict | Review again |
| `verdict` COMMENT | Commented · x of N viewed | Resume review |
| A tick | Resume · x of N viewed | Resume review |
| Only pending drafts | Resume · *d* drafts | Resume review |
| Only a summary or a comment being typed | Resume · 0 of N viewed | Resume review |

An approval of yours the host no longer counts isn't said: the row is as if you had posted no verdict, but a push since
stays news, and `verdict` stays saved: the list never writes it. GitLab says so ([gitlab.md](gitlab.md#the-flow)); GitHub
isn't asked.

"Review requested" shows beside any of these while your login is in `reviewRequests`. A moved head whose files the host
doesn't mark changed (a rebase that changed none of them) is not news: GitHub keeps a file's Viewed through a rebase or an
amend that leaves its content alone, and un-marks it (DISMISSED) once its content changes, even if a later push puts the
viewed content back (measured). The list shows at once; *k* is asked of the host afterwards, for every moved PR with files
viewed at the version you last reviewed, all at once (GitHub: `pullRequest.files.viewerViewedState`; GitLab keeps no
Viewed, so [its files' ids](gitlab.md#files-changed-since-your-review)), counting those files it marks DISMISSED, and the pill changes when it answers. The host can't say while it lacks your ticks (some
still in `unsent`, or none of them on it: another login), nor that nothing changed when the PR now has files outside
your review (a new file, a narrowed scope, a stacked PR's parent): the pill stays "New commits". The host is asked
with a 20 s limit, and a failed ask is quiet.

### Stacks

A stack is PRs built branch on branch. The host doesn't always know: teams often point every PR at `main`. Review Lens
works the stack out from one exact fact, and writes down what it saw so it never has to guess later.

**Stacked the host's way.** When this PR's `baseRefName` is another open PR's head branch, that PR is its parent, before
anything else: the host says so itself. Only a PR from this repository counts (`isCrossRepository` false): a PR's base
branch lives here, so a fork's same-named branch (a contributor's `main`) is never anyone's parent. Git already compares from where the PR left that branch, so the PR compares with
its base as any PR does: it is grouped, says "on top of #*p*", is never said to have a moved parent, and the note keeps
that (`onBranch`), so a later look that can't ask the host still knows.

**The exact fact.** A PR is built on another open PR when that PR's head is in this PR's commits (`commits[].oid`). A
PR at this PR's own head is never its parent (a PR opened before its first push, or one branch sent to two bases): each
would hold the other's head, and the PR would show nothing to review.
When several are (a whole stack below it), the parent is the closest: the one whose head sits latest in this PR's
commits. Positions in this PR's own list, never the other PRs' list lengths: the host sends each PR's last 100 commits,
so in a deep stack every list is 100 long.

**The note.** Each list writes what it saw to `stacks.json` (`seen`, under the listed repository): "#13 sits on #12, seen at #12's head `abc`".
On the next list, the note speaks only for a parent that moved; every other time the exact fact decides, so a PR
rebuilt on a closer parent is seen at once. A PR the exact fact finds above the noted one (its head sits later in this
PR's commits than the head the note saw) is closer, and wins:

| The note says #13 sits on #12 at `abc`, and now | #13's parent |
|---|---|
| #12's head is still `abc` | #12, built on it as it is |
| #12's head moved, and #13 holds its new head (#13 was rebuilt on it) | #12, built on it; the note takes the new head |
| #12's head moved, and #13 still holds `abc` (pushed to, #13 not rebuilt) | #12, **moved**: "#12 changed under it" |
| #12 is no longer open (merged or closed) | The note is dropped; the exact fact decides again (a merged parent's changes are in the base) |
| #13 no longer holds `abc` (it was rebuilt somewhere else) | The note is dropped; the exact fact decides again |

With no note, the exact fact decides and is written down; with neither, the PR has no parent. Notes of PRs no longer
open are dropped at each list. When the host doesn't say a PR's commits (its lookup failed), neither rule can be
checked: the PR finds no parent from its commits this time (one based on another PR's branch still shows it), and its
note is kept as it is for the next list, never read as "no parent".

A wider grouping, said rather than guessed: a long-lived branch with its own PR (a release PR `develop` → `main`) is the
parent of every PR into that branch, so they all show as one card on top of it, the release PR first. Every diff is
right (each PR compares with `develop`); only the grouping is wider than a stack. Telling a release branch from a
stack's would take a guess, and Review Lens doesn't guess.

The one gap: a stack Review Lens never saw whole. When #12 was pushed to before any list saw #13 on it, there is no
note, and the exact fact finds the next PR down, #11. #13 then sits on #11 and also shows the changes of the #12 it was
built on: true, never hidden, only wider than its own.

**Comparing.** A PR built on its parent compares from the parent's head: it shows only what it adds, and its commit
list, file count and changes are its own. That is exact when the PR took no newer base than its parent; when it merged a
newer base, `from` is the merge of the parent's head with that base (`git merge-tree --write-tree`), and when that merge
conflicts or isn't available, the PR compares with its base as before and says so. That merge is a commit on no branch,
kept from git's cleanup under `refs/review-lens/<key>-base` and made again only when the parent's head or the base moves.
Starting or re-scoping a review keeps its own `range.from` under `refs/review-lens/<key>-from` too, so the saved range
still resolves weeks later, whatever was made since. A PR whose parent moved compares with its base and says
"#*parent* changed under it". The parent's head at the last load is saved (`parentHead` in `<key>.json`, replaced on
every load), so the review bar's scope menu works out the same starting point without asking the host. "Check for new
commits" asks the host for the stack again, and for the PR's base branch as it is now (a merged parent's branch is
gone, and the host has moved the PR onto the parent's base); when it can't, it uses the parent the last list wrote down, and a PR that
can only compare with its base says why in a balloon.

In the list, a stacked PR counts its own files, not the host's count against the base: what it adds on top of its
parent's head. The list shows at once with the counts kept in `stacks.json`, asks the host for the missing ones
(GitHub: REST `repos/<owner>/<repo>/compare/<parent head>...<head>`, all at once), and shows them as they come. The
bottom PR, a PR whose parent moved and a PR stacked the host's way compare with their base, so the host's own count is
theirs. A PR that merged a newer base than its parent counts that base's changes too in the list (the host has no merge
of the two to count from); its detail and its review count exactly what it adds. While its detail loads, it shows
the list's own count without lines (none while the list has none), never the host's count against the base.

The list shows a stack as one card, named by its bottom PR's title (always there, whatever the team calls its branches),
in **Waiting on you** when any PR in it asks for your review (else Other open): one PR asking brings the rest along, so
the order stays whole. Its header stays put: the name on its own line, "Stack of n PRs", "r of n reviewed" and one bar segment per PR (green
reviewed, blue next). Below it every PR sits on a rail in build order, bottom first: ✓ reviewed, the **next** one (the
lowest not reviewed) highlighted with "Next · k of n", the rest hollow, and "#*p* changed under it" on a PR whose parent
moved. Two PRs built on the same parent follow one another on the rail, a PR's children after it by number; a row whose
parent isn't the row above it says "on #*p*". The rows scroll inside the card past a fixed height (about seven rows),
opened scrolled to the next one, so a long stack never pushes the other PRs out of the list; what scrolled out is
counted over the card's top and bottom edges ("↑ 10 reviewed above", "↓ 2 more below"), a row more than half hidden
counting as out.

Finish on a stacked PR offers the next one in its balloon ("Review #*n* next →"): the card's next PR, leaving out the one
just finished and every PR the reviewer already answered with a verdict (a Commented one isn't done, yet offering it again
would send two Commented PRs round in circles), unless it has commits since; so it can sit below the one finished. The
balloon waits for the list that ending the review loads (about a second), so the link comes from today's list, even
after a restart that never showed it; a list that fails, or takes over 5 s, gives the balloon without the link, never no
balloon. The link opens that PR's detail, never its review: Start review there says what it parks before it does; a
click once another review began does nothing, and on a PR the list no longer shows (switched to another repository)
says so. Nothing left, no link; Exit offers none, nor
does a Finish whose parked work needs a hand (that warning shows at once).

### Forks

When `origin` is a fork, the PRs to review are on its parent: the list shows the parent's (measured on a fork of
github-education-resources/GitHubGraduation-2022: 0 open PRs on the fork, the parent's open). Which repository is
listed, first match wins:

1. Your pick from the list header's switch (`listed.json`), when it still names origin's repository (known without
   asking the host) or its parent; while the lookup in (3) gets no answer, your pick as it is (the switch only ever
   offered the fork and its parent), until the host answers. Whatever is listed then is unconfirmed (below).
2. The repository gh would list, when it isn't origin's, as gh reads it (gh 2.103.3, measured), among the remotes on
   `origin`'s host: one you chose with `gh repo set-default` (`remote.<name>.gh-resolved` = `base` names that remote's
   repository; any other value is an `owner/repo`, or `host/owner/repo`, and names that repository; the first marker in
   the order below wins, and one naming origin's repository keeps origin listed), else the first remote ranked by name
   `upstream`, `github`, `origin` in any case, then the rest by name; each remote's URL as git uses it (`insteadOf`
   applied). An `upstream` remote is listed as gh lists it, before the host's answer to (3) is used.
3. The fork's `parent` from the host (the direct parent, so a fork of a fork lists the one it was made from; GitHub:
   GraphQL `repository(origin){isFork parent{nameWithOwner}}`, one call, 1.0 to 1.2 s through gh, measured: a fork of
   github-education-resources/GitHubGraduation-2022 answered its parent, a repository that isn't a fork `parent: null`;
   GitLab: `forked_from_project`, from GitLab's docs, not measured), read with gh's account for the host (each account
   you sign in with, once Review Lens signs in itself, as a private parent may be visible to one account only). The
   lookup is stopped after 5 s, as every list waits on it. An answer that is final (a parent, or not a fork) is kept for
   the session per account; a failure, or a parent the account can't read, is asked again at the next list.
4. `origin` itself: not a fork, or no token can read the parent (deleted, private to you); the switch then says so.

The host is asked (3) at every list, whatever gh chose, and never for a review's calls, which name their own repository
(below). The line above the list ([gitlab.md](gitlab.md#setting-up-a-project)) names the listed repository; in a fork it is
the switch, offering the parent ("The repository this fork was made from") and the fork ("This fork"), the listed one
ticked (a parent that can't be read greyed, and not picked); a pick is remembered in `listed.json`, even of the repository
already listed, so a later `upstream` or `set-default` doesn't move it. With an `upstream` and no pick, the list is gh's.
When gh's choice is a third repository, the switch also offers it ("gh's default"), which forgets your pick. When the lookup
gets no answer (with a pick or without one), the switch shows the listed repository greyed, "Fork not looked up yet",
and gh's default when it is another, until the host answers. The switch stays when branches stand in (the note under
it says why). A switch made while a list loads lists again as soon as that load is in. A review in progress keeps
its repository: the line names it, every choice greyed.

A fork that takes PRs of its own opens on the parent's list: the switch covers it (a known limit; counting open PRs on
both would cost a call per load).

The listed repository is the one the list names, with its stack counts (compare) and changed-since; a review's fetch,
threads, Viewed, Finish and checks name the review's own repository (below). A repository is fetched through the remote on `origin`'s host that names it (an `upstream`, with its own URL and credentials), else at
origin's URL with the path swapped (same scheme, SSH alias and user): `git ls-remote git@github-personal:<parent>.git`
answered (5.2 s, measured), so no `upstream` remote is needed. The account rule (`spec/gitlab.md`, "Picking the
host") reads "can see" on the listed repository, the parent in a fork.

A PR from a repository other than `origin`'s keeps that repository in its target (`target.repo`, its full path, and
`base` the base branch's bare name), so the review reads the same base however the remotes change later, and its
threads, Viewed and Finish name that repository whatever the list shows now (a switch, an `upstream` added, a lookup
that failed; a target without `repo` is origin's and keeps origin's full path when listed (`target.origin`), and when
`origin` names none, or another since (`gh repo fork --remote` points it at your fork), its calls and fetches are
refused, never sent to the repository `origin` names now, whose same number is another PR; a target saved without
`origin` follows origin as before); its base and
stack parent are fetched into private refs, never `refs/remotes/origin/*`, which belong to the fork (measured on a fork
3 commits behind its parent: a base from `origin` showed those 3 commits as the PR's, 5 for its 2). One outside
origin's repository (see [The state](#the-state)) also has a code in its key, so adding an `upstream` or a switch never
sends a saved review to a same-numbered PR elsewhere. `stacks.json` keeps each listed repository's notes apart (`seen`,
by its full path, `counts` too), so no PR number from one repository is read against another, and switching between a
fork and its parent keeps both. A file from 0.1.5 (one unnamed repository's `parents`) is read as empty: its notes
can't be told apart from another repository's, and a PR whose note is lost is compared with its base until the next
list sees its parent again.

### Running at the same time

An editor does several things at once: the reviewer clicks while the host is asked, a list loads, a tick is on its way.
Every editor keeps these rules, so no two of them can undo each other:

| # | Rule | So that |
|---|---|---|
| 1 | **One writer per store.** `<key>.json` is changed only through one change function, one change at a time, each made to what the file holds then; `stacks.json`, `website.json`, `listed.json` and `account.json` likewise, through one reader and writer that all four share: each write starts from what the file holds then, so one website's entry never costs another's, and a file that is there but can't be read is never taken as empty and written over. It covers one IDE: two IDEs open on one checkout may each write at the same moment, and the later write stays. A list writes `account.json` only while nothing is remembered for origin's server, or to add `via` to the same account, so a pick made while a list loads stays; Viewed ticks go to the host only through the one tick line ([Viewed sync](#viewed-sync) step 4); a thread or a posted comment has one write on its way at a time. | A tick or a draft made while anything else runs is kept, and the host gets every tick in click order. |
| 2 | **Start, a re-scope, Finish, Exit, the load on opening, an account switch and the load after a sign-in change (spec/gitlab.md, Signing in, step 7) hold the busy state**; only the step that took it frees it or hands it on (Finish's post becomes its exit). Meanwhile the others are greyed (a Finish summary being typed is not, while a sign-in's load runs: that load starts by itself), saying on hover what is under way, and reached anyway (a link in a notice, a shortcut) are refused with a notice saying what is under way, gone with the sync's "Can't reach" when the review ends. The review's state in memory is published only by the load that holds it. | An older step ending late never frees a newer one, and a load never shows a review another step has since ended or started. |
| 3 | **A background answer lands only on what it was asked for**, if that is still on screen (the page as opened, the review, its scope, the list); of two reads of one thing, the one started last wins. | A late answer never lands on the next PR, review or list. |
| 4 | **A saved file is replaced whole** (written beside it, then moved over it). | A reader never sees half a file. |
| 5 | **What Finish posts is frozen while it posts**: changing a draft meanwhile is refused with a notice, the text kept. | A draft is posted as it is marked, never posted again. |
| 6 | **Every failure is said**: in place for a click, and once per review for the Viewed sync: "sent when it is back" when the host couldn't be reached or didn't answer, with the step to take when the call never left (an old `gh`, a keychain prompt), the host's own reason when it said no or answered what can't be read, as trying again won't help. | Nothing fails in silence. |
| 7 | **Every call to the host has a time limit**: a read 30 s, a write 60 s (a Viewed tick 20 s, the list's fork lookup 5 s), a token read again after a 401 within the same limit. A write stopped unanswered may still land after any read of it, so a read proves only what landed. Unanswered means no whole answer came back: the limit passed, the answer was cut off or can't be read, or GitHub failed (a 5xx); a call never sent (no connection, a certificate the IDE doesn't trust) and a refusal (a 4xx, or a 200 whose every error has a `type` like `NOT_FOUND`, or the `locations` an error raised before running carries, and no value came back beside it, an object of nulls counting as none, so every write asks for an id; or a write whose answer holds a null with no error at all, measured on a comment on a line outside the diff: `{"addPullRequestReviewThread":{"thread":null}}`; the write's own field null with no error, never seen, can't be read) are not, and change nothing on the host. An error in a 200 with none of them is GitHub's own "may be the result of a timeout", so it is unanswered. Finish's post is read back by the review's id: it is marked posted only when the call that hung was the submit and the review is submitted holding exactly what was sent, and undone only when it is a review Finish started, still pending: deleted by its id, so a call still on its way to it fails. Anything else can't be told: the start hung (a review it may still make has no id to undo by), or the review was adopted (a call landing after the undo would post it). When it can't be told, or an undo itself fails (what it leaves would be adopted and post twice), the drafts stay and the Finish is [unsettled](#an-unsettled-finish). | No step waits on the host forever, and a slow answer never posts a review twice. |

A load's answer from the host, worked out from what was read before asking, is written only if nothing changed the file
meanwhile (the next load folds the host in again).

### An unsettled Finish

A Finish can stop with nobody knowing what reached the host: a call left unanswered, an undo that fails, an editor
that closes meanwhile. So what goes is saved **before** the first call, in `uncertain`: the comments and replies
`sent`, the account it went `by`, the `summary`, and the ids of your own comments already there that say the same as
one of them (`known`), so an older "Same here" never passes for this one. A Finish that posted clears it; so does a
refusal, which left nothing there (whatever failed before the first write too). Else it stays, across Exit and a
restart.

While it stays, no Finish sends those comments again: `uncertain.sent` never goes out. They can't be edited (they may be
posted already), only deleted, which says that the host may have them. Each time the Finish box opens, and right after a
Finish that stopped, the host is read: your unpublished review (GitHub's pending one, GitLab's drafts) and the threads.

| The read says | Then |
|---|---|
| It went as another account | Submit waits: "Switch back to *x*". Only that account sees its unpublished comments |
| It fails | Submit waits, saying so |
| Something of yours is unpublished there | Submit reads **Send again**: an ordinary Finish, with what was written since. It publishes what waits there, and adds none of `sent`. What it published is then read back; what doesn't show stays unsettled for the next box to check, and when the host still keeps something, the next Finish waits until you publish or delete it there (`resent`), as sending again won't help |
| Nothing is unpublished | Each of `sent` found among the threads is posted: your own comment, not in `known`, with the same words, on the same file, or in the same thread for a reply. One comment there stands for one draft, its id kept in `known` from then on. The rest is pending again, but only when the box was opened anew: a read right after a stopped call proves what landed, never what won't (rule 7) |

A read settles only the Finish it was made for, never one begun since, nor one posting now. Editing or deleting your
own comment on the host first settles the draft it came from, as its words won't tell any more.

The same words: without line ends and blanks at either end, without the reach GitLab wants in a suggestion's header,
and without lines that are GitLab commands, which it runs and removes (measured on 10 kinds of text; a text of nothing
else is compared as written); a reply may be one paragraph of yours, as replies to one thread can go as one. The line
is never compared: hosts move it with each push.

A summary and a verdict can't be read back, so neither is recorded. Once its comments are settled or can be sent
again, or when it had none, the box warns while it holds the same text: "Your last Finish may have posted this
summary. Check *host* before you send it again." One that carried a verdict alone says so too, until a Finish posts or
the review is marked as reviewed. With no summary saved since, the box starts with the one that Finish carried: an editor
that ended never saved what its box held.

### Viewed sync

For a PR, GitHub's "Viewed" checkboxes and `reviewed` are one checklist:

1. On load, fold in GitHub's state, except for paths in `unsent`, where this machine's answer wins:
   `VIEWED` → `reviewed[path] = blob` · `UNVIEWED` → remove the path · `DISMISSED` (changed since viewed) →
   `"dismissed"`, only when the path has no local entry or its entry equals the current blob. A path in `unsent` that
   GitHub doesn't list among the PR's files (a scope file whose change the PR undoes, or one that came in with a merge
   from the base) has no Viewed box there: it leaves `unsent`, keeps its local tick, and its later ticks stay local too.
   This is written only if the saved review is unchanged since it was read for it ([Running at the same time](#running-at-the-same-time)).
2. Then what is left in `unsent` for the files GitHub lists, as the saved review holds it then, goes to GitHub in one call
   through the same tick line as the ticks being made (step 4), never a call of its own, queued before any tick made from
   then on, so the ticks land in click order (a tick may go twice, by its click and with a load; sending it twice changes
   nothing). Its answer counts as any other call's (step 3); a failure is said as any other (once per review).
3. A tick is saved locally at once and queued in `unsent`. GitHub's confirmation removes it, unless the reviewer has
   flipped it again since: a path a later call still out also carries stays queued until that later call answers.
4. Calls go one at a time, in click order, so a tick and an untick sent close together land as made. A call GitHub hasn't
   answered in 20 s is stopped and counts as failed (its ticks stay in `unsent`, and the panel says the sync failed until
   the next load sends them). A stopped call may still land later, after a tick made since: click order holds only for
   calls GitHub answered, and the next load shows what GitHub ended with (rule 7). Once a call has waited 0.5 s unanswered, the review panel says "Sending *n* to GitHub…",
   *n* the distinct files in calls not answered yet, until none is left; a quick answer never shows it. A call made for
   a review since left answers only that review's next load.

Own PR: the viewer's login equals the PR author's login. GitHub then only accepts a `COMMENT` review, and an empty
`COMMENT` or `REQUEST_CHANGES` (no summary and no comments) is refused, so the editor greys Submit out with the reason.

## The state

`origin` in this contract is the project's own remote, whatever its name ([gitlab.md](gitlab.md#setting-up-a-project)). When
it isn't called `origin`, a target keeps the name in `target.remote`; its `base` (`upstream/main`), a branch's `head` and
every fetch then use it, and the review stays on that remote when another becomes the project's own. No `target.remote`
is `origin`. A PR keeps its server too (`target.server`): its calls and fetches go through its
own remote there, whichever website the project is on now, and are refused once that remote is gone or on another server, as a
mirror there has the same path. Opening a branch fetches its own remote beside its base's. Read a remote's branch by its full name (`refs/remotes/upstream/main`): a
local branch may have the short one, and git reads that first.

Everything lives in `.git/review-lens/`, outside the working tree, as JSON. The shapes are in
[`state.schema.json`](state.schema.json), and real examples are in [`fixtures/`](fixtures).

| File | Lifetime | Holds |
|---|---|---|
| `active.json` | From Start to Exit | The review in progress: target, head, `review/<key>` branch, the ref to go back to, the stash message (or `null`) |
| `<key>.json` | Kept across reviews | One PR's scope (`range`, `scopeLabel`), ticks (`reviewed`, `unsent`), `seenHead` for "since your last review", `parentHead`: its stack parent's head at its last load (see [Stacks](#stacks)), `drafts`, `typing`: the comments being typed when the review ended, `summary`: the Finish summary not posted yet, `uncertain`: a Finish not known to have reached the host ([An unsettled Finish](#an-unsettled-finish)), `checked`: the impact map's ticks per changed function, kept with a hash of its text ([impact.md](impact.md)), and `verdict`: the last event GitHub accepted (`COMMENT`, `APPROVE`, `REQUEST_CHANGES`), absent until one is posted |
| `website.json` | Written when you answer which website you review on, or pick another | `remote`: the name of the git remote you review on, for a project on two websites ([gitlab.md](gitlab.md#setting-up-a-project)). It goes on until `origin` is on its website too, in another repository. One that no remote has any more, or that is on a disk now, counts as no answer, as does a file that can't be read: you are asked again |
| `listed.json` | Kept until you switch; an entry goes when you pick gh's default | `repos`: each server → the repository you picked there in a fork's menu, its full path (see [Forks](#forks)) |
| `account.json` | Written when nothing is remembered for origin's server, by a list adding `via` to the same account, at your pick, at your Sign out, and when you sign in again from its card ([gitlab.md](gitlab.md), Signing in, step 5) | `accounts`: each server → `login` and `via`: the account this repository is listed and reviewed as there, and which sign-in of it (`Review Lens`, `gh`, `glab`); `out` once you signed out here, `login` and `via` then the ones to come back as ([gitlab.md](gitlab.md), Signing in, step 7) |
| `stacks.json` | Rewritten at each list | `seen`: each listed repository's server and full path in lower case (`github.com/acme/shop`, as a copy on another website has the same path) → what the last list of it saw, PR number → its parent's `number`, that parent's `head` then, and `onBranch` when it is stacked the host's way (see [Stacks](#stacks)); `counts`: each listed repository the same way → each stacked PR's own file count, keyed by `<parent head>..<head>`; a file from 0.1.5 reads as empty. A notes file that can't be written is skipped: the list and a re-scope go on with what the host said. Two commit ids fix the answer, so an entry never goes stale; a push makes a new key, and keys no PR in the list uses any more are dropped. See [Stacks](#stacks) |

`<key>` is `pr-<number>` for a PR in the repository of the remote really called `origin`, `pr-<number>-<code>` for a PR in any other (a fork's
parent or the `upstream` gh lists, see [Forks](#forks), or the project's own remote of another name, so your fork added as `origin` later never gets its drafts), `mr-<iid>` and `mr-<iid>-<code>` the same way for a GitLab merge
request ([gitlab.md](gitlab.md)), or `branch-<name>` for a branch, its remote's name before it unless that is `origin` (`branch-upstream_feat`), with anything outside `[A-Za-z0-9._-]` replaced by `_`.
`<code>` is the first 8 hex digits of the SHA-1 of `<host>/<repository path>`, lowercased (github.com's
`acme-platform-engineering/invoice-ledger-service` → `c1d2479c`); a code never collides the way joined names do
(GitLab's `my_team/app` and `my/team_app` → `1194ea87` and `0989e0ae`). A key never follows gh's default repository,
which moves when an `upstream` is added; before forks every PR was fetched from `origin` (`pull/<number>/head`), so a
`pr-<number>` written then names origin's PR. ponytail: repointing `origin` itself (`git remote set-url`) still shares a
`pr-<number>` between the two repositories, and a remote renamed to `origin` leaves its reviews' files under the old key.
The prefixes keep a branch named `active`, `listed`, `account`, `stacks` or `pr-7` from overwriting another file. The prefix also
says what the review is called: `pr-` a pull request shown as `#7`, `mr-` a merge request shown as `!5`, so a saved review
is named right with no host signed in.

### The Finish review payload

```json
{ "commit_id": "<range.to>", "event": "COMMENT | APPROVE | REQUEST_CHANGES", "body": "<summary, omitted when blank>",
  "comments": [{ "path": "app.py", "line": 22, "side": "RIGHT", "body": "…" }] }
```

## Conformance

Each editor's test suite loads every file in `fixtures/` through its **real** state reader, and must get every field
back. The VS Code suite also validates every fixture against `state.schema.json`. Change the shape here first, then
in every editor, in the same PR.

[`cases/`](cases) holds the rules every editor implements as shared cases: one file per rule,
`{"rule", "about", "cases": [{"name", "given", "expect"}]}`, the inputs real `git` output or GitHub's answers where they read one.
Each editor runs every file through its **real** function (one small adapter per rule) and must give `expect`
exactly; `{"error": true}` means the input is refused, `null` that there is no answer. A file with no adapter, or an
adapter with no file, fails the run, so a new rule can't be skipped. `cases/github/` is GitHub's wire, run only by a
GitHub client. Change a rule here first, then in every editor, in the same PR.

| File | Rule |
|---|---|
| `scope` | Picked commits → `from`, `to`, the scope label |
| `scope-saved` | A saved scope and the commits now → the commits selected at the next Start |
| `list-status` | A started PR's line and button in the list |
| `stack-parent` | Open PRs and their commits → each PR's parent, or none |
| `since-last-review` | "Since your last review" range, or none |
| `viewed-merge`, `viewed-sync` | One checklist from this laptop's ticks and the host's Viewed answer; re-sending queued ticks |
| `finish-selection` | Which comments and replies Finish posts |
| `finish-settled` | What a read of the host says of an unsettled Finish: posted, pending again, or unsettled still |
| `state-key` | `pr-<n>` / `pr-<n>-<code>` (a PR outside origin's repository, see [Forks](#forks)) / `mr-<iid>` / `mr-<iid>-<code>` / `branch-<name>` |
| `badge` | ⭐ / ✅ / 🔄 |
| `git-changes`, `git-blame` | `git diff --raw/--numstat -z`, `git blame --porcelain` |
| `suggestion` | A comment body's text and suggestion blocks |
| `github/viewed-answer`, `github/refusal`, `github/checks` | GitHub's Viewed answer, error body, checks rollup |
| `gitlab/list-answer`, `gitlab/refusal`, `gitlab/checks`, `gitlab/comment-draft` | GitLab's list answers, error body, pipeline, a new comment as its draft |

[`code-files.json`](code-files.json) is the one list of which files are code (GitHub Linguist's names and extensions),
for the impact map's "not available" line; every editor reads it as is, and the JetBrains suite checks each extension
sits in one row.
