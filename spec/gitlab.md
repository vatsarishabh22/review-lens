# GitLab merge requests

Status: **in progress for 0.2.0**. JetBrains lists, opens and reads merge requests on its own sign-in ([Signing in](#signing-in)) or `glab`'s token; threads,
Finish and checks come next, and GitLab ships with all of them. When GitLab ships, the schema, a fixture and the [README](README.md)'s flow
table change in the same PR, as [CONTRIBUTING](../CONTRIBUTING.md) asks.

Same product, same flow, same `.git/review-lens/` files. Only the host calls change: `glab` instead of `gh`, merge
requests (MRs) instead of pull requests. Park, checkout, read-only, scope, "since your last review", Exit and the
[impact map](impact.md) are plain git and don't change at all.

Every wire fact below was measured on gitlab.com (GitLab 19.7, `glab` 1.131) on a private scratch
project and on public gitlab.org projects (read only), unless the line says it comes from GitLab's docs. One step is
not measured yet: approving an MR you didn't open (it needs a second account).

```mermaid
flowchart LR
    R["origin's host"] --> H{"Which CLI is<br/>signed in to it?"}
    H -->|gh| G["GitHub flow<br/>README.md"]
    H -->|glab| L["GitLab flow<br/>this page"]
    H -->|neither| B["Branches only<br/>no comments"]
```

## Picking the host

What git already knows comes first; the host is asked only when git can't say.

1. Read `origin`'s URL and take its host, an SSH alias resolved to its `HostName` (as for GitHub). No remote: the
   panel says the project isn't on GitHub or GitLab yet, with one button, **Link a repository…**, that opens the IDE's
   own Manage Remotes (`Git.Configure.Remotes`); the panel picks up the new remote by itself. Not a Git repository: it
   says so, with no button (a repository made now has nothing to review).
2. **Over SSH, the greeting names both the host's kind and the account git connects as** (whose key it is, not what it may do): `ssh -T git@<host or alias>`, the same key
   git connects with. GitHub answers `Hi <login>! You've successfully authenticated, but GitHub does not provide shell
   access.` (measured: an SSH alias and plain `github.com` greeted two different accounts, one per key); GitLab answers
   `Welcome to GitLab, @<username>!` (GitLab's docs; not measured, as no key here is on gitlab.com). It runs with
   `BatchMode=yes`, stdin closed and a 5 s limit on the whole process (a `ConnectTimeout` alone doesn't stop a session
   that connects and then hangs), so a key behind a passphrase or a host that doesn't answer stays quiet. A deploy key
   greets as a repository (`Hi <owner>/<repo>!`, from GitHub's docs, not measured): a name with a `/` is no account.
   The answer is kept per host or alias, as the list picks again on every load and an SSH agent may ask to approve
   each use of a key.
3. **Over HTTPS, the account is a user written in the URL** (`https://<user>@github.com/…`) or `credential.<url>.username`.
   Git's saved sign-in is never read: `git credential fill` returns its password with the username (on this machine no
   `credential.*.username` is set, so an HTTPS remote names no account and push rights decide, step 5).
4. The kind, when git didn't say: `github.com` is GitHub and `gitlab.com` is GitLab, by name. Any other host is asked
   once, signed out, and the answer is kept for that host: `GET https://<host>/api/v4/version` answering JSON with a
   `message` or a `version` is GitLab (gitlab.com: **401** `{"message":"401 Unauthorized"}` in 0.56 s, measured;
   github.com: 404 plain text); `GET https://<host>/api/v3/meta` answering with an `X-GitHub-Request-Id` header is
   GitHub Enterprise (api.github.com/meta carries it, measured; an Enterprise server's answer is from GitHub's docs).
   No answer within 5 s, or any other answer: the token card asks which the server runs. You can change the kind there.
   Until the sign-in ships, `glab` stands in: a server other than these two is GitLab when `glab config get token --host
   <server>` gives a token (0.58 to 1.7 s, measured, a signed-in company server's included, tried on a throwaway
   config; an unknown server answers empty, also with `GITLAB_TOKEN`, `GITLAB_ACCESS_TOKEN` or `OAUTH_TOKEN` set), its answer kept for the session (a `glab` sign-in to
   a new server shows after the IDE restarts); a `glab` that failed, as on a prompt nobody answered, is asked again at the next pick. `github.com` never asks `glab`.
5. **The account Review Lens acts as** needs a token, as an SSH key can't call the API. Only accounts whose token can
   **see** the listed repository count (in a fork, the parent: README's [Forks](README.md#forks)), and "can push" is read
   on `origin`. Seeing means a read of the repository answers: an account without access gets **404**, measured with one account's token on another account's private repository; an organisation's single sign-on not authorised for the token answers 403 with an `X-GitHub-SSO` header, from GitHub's docs, not measured. In order: the account you
   picked for this repository; else the account git connects as; else, git saying nothing, the only account that can see
   it, or the only one that can push (the repository's `permissions.push`; on review-lens the owner's account `push=true`,
   a second account `push=false`, measured); else you pick once among those that can see it, remembered for this repository.
   - No token for git's account: the sign-in card names it ("Sign in to GitHub as vatsarishabh22", with the branch list below it, as with no token at all), offering
     "Review as <other> instead" only for an account that can see the repository.
   - git's account has a token that can't see the repository (an organisation's single sign-on not authorised for the
     token, an organisation that hasn't approved Review Lens, a missing scope): the card says so, with "Sign in again" or another account that can.
   - Tokens, none of which can see it: "None of your accounts can see <repo>".
   - A picked account that lost access is said once ("<account> can't see <repo> any more"), then the order goes on.
   - A sign-in or a pasted token that comes back as another account says so; its token is kept only if you choose to
     review as that account. Switching is yours. Adding an account from the menu (it keeps the one you review as) is a
     later piece; the prototype's menu has no such item yet.
   - A company server's kind is saved with its token (the token card's choice), so a signed-in server is never asked.

A fork lists its parent's merge requests as in the README's [Forks](README.md#forks); GitLab names the parent
`forked_from_project` (GitLab's docs; no fork was measured on gitlab.com). Not built yet: a GitLab fork lists its own
merge requests until the fork switch comes to GitLab.

Self-managed GitLab works the same way: the host is whatever `origin` points at.

## Signing in

Review Lens signs in itself, so neither `gh` nor `glab` is needed. This covers `github.com` and `gitlab.com`; a company
server takes a pasted token (next piece). `gh`'s or `glab`'s token stands in only for a server Review Lens was never
signed in to, and when they hold none, or the host refuses theirs (a 401 with nothing to renew), the list offers the sign-in
card above the branches; any other failure (offline, a 5xx) keeps its own reason and no card.
Once you sign in, a refused renewal brings back the card naming your account, never another tool's account.

1. **A code.** "Sign in with GitHub" asks for a device code: GitHub `POST https://github.com/login/device/code` with
   client id `Ov23liJhGEuX2IddUX2Y` and scope `repo read:org`; GitLab `POST https://gitlab.com/oauth/authorize_device`
   with application id `b6b70d7c0d4360015f8e14d73c2c3acb3f7507411a36f4848f55ecf697042922` and scope `api`. Both are
   public clients: no secret ships in the plugin. The card shows the code, copies it, and opens the page to enter it.
2. **Waiting.** Review Lens asks for the token at the interval the server gave (5 s on both, measured); a `slow_down`
   answer waits longer and shows nothing (GitHub names the new interval, 10 then 15 s; GitLab names none, so 5 s more; measured). A code nobody approves runs out (GitHub 899 s, GitLab 300 s, measured; GitLab then
   answers `invalid_grant`, not `expired_token`, measured): "The code ran out", with "Get a new code". Cancel pressed on GitHub's page (`access_denied`): "Sign-in was cancelled on
   GitHub", with "Sign in again" (GitLab's page offers only Authorize, seen, so a GitLab code just runs out). The wait runs in the background and claims no review's busy state;
   only Cancel, a new sign-in on that card or the IDE closing stops it. A review starting, the list changing or the
   window closing leaves it going: once approved, the sign-in is kept, and said in a balloon when its window shows no card
   for it (signed in, or "Couldn't sign in" whenever asking for the code or the token failed; a code that ran out or was cancelled on
   the host says nothing, nor does one that comes only after its card moved on: it was never shown, so nobody can approve it). A closed window's says nothing; its sign-in is heard by the other windows. The IDE closing is
   its final "can exit?" passed: an exit cancelled at its confirmation leaves the sign-in going.
3. **The token.** Both hosts answer (GitHub every answer, refusals too, with a 200 and an `error`; GitLab with a 400; measured) with an access token and a refresh token: GitHub's lasts 8 h (`expires_in` 28800)
   and its refresh token about 6 months; GitLab's lasts 2 h (all measured with our own apps). `GET /user` then names the
   account. The pair is kept in the IDE's password store under the server and the account, never in the project.
   It is stored new pair first, then the server's account (the one write that makes the sign-in), and only then is an
   account signed in before it on the server forgotten. The IDE keeps each save in memory, returns at once and saves in the
   background, in order (measured on its keychain wrapper and its password file), so a sign-in never waits on the keychain,
   and one step at a time on a server (a sign-in, a Sign out, a renewal) leaves one whole account or none. A keychain that
   refuses a save (one left locked, its prompt cancelled; an unlocked Mac keychain asks nothing for one, measured) tells
   nobody, and reads give the new value back until then. So Review Lens remembers the account it saved, and the first pick
   that asks for it and doesn't find it whole says so, once: "Your keychain no longer has your sign-in as <account>: it
   didn't save it, or another IDE changed it", with no card, then goes by what the store holds. The account before may
   have lost its pair by then: one entry for both is next. A first
   account spelled another way (`Octo` for `octo`) keeps the store's spelling.
4. **Renewal.** A 401 is renewed with the refresh token and the client id alone (200 on
   both, measured). A renewal spends the refresh token: the new pair replaces the old at once, the old access token stops
   working (GitHub: 401 right after, measured), and the old refresh token is refused (GitHub: `incorrect_client_credentials`
   in a 200 answer; GitLab: 400 `invalid_grant`; both measured). So one renewal runs at a time per server and account,
   across every project window; before renewing, the store is read again, as another IDE sharing the keychain may
   have renewed already. The renewal finishes and is stored even when the call that asked for it gives up first (a
   refresh cut off after it was sent would spend the token and lose the new pair). Only a refusal (`incorrect_client_credentials`,
   `invalid_grant`: a spent refresh token, or the app revoked on the host, both measured on both hosts; GitHub's
   `bad_refresh_token` for an expired one, from its docs), or a 401 on a pair with no refresh token, drops the pair; no
   answer keeps it. Revoking the app ends its access tokens within about 2 minutes (measured: 110 s GitLab, 120 s GitHub).
   Reusing a spent refresh token is refused and leaves the new pair working (measured, both hosts). The card then says
   "<account> is signed out" (step 7's one card), with "Sign in again as <account>" and "Sign out of <account>"
   (gh's or glab's account is used again). A list refused on Review Lens's own account loads once more from a new pick: the pair gone
   shows that card alone, renewed meanwhile it lists, still kept and refused shows the reason and no card. A renewal's
   pair is
   kept only while that account is still the server's: a Sign out, or another account's sign-in, while it was on its
   way wins.
5. **Sign out**, from the account menu ("Reviewing as <account> ▾"), removes the pair and the account from the store.
   It forgets only the account it names (a stale menu never signs out another), in every repository, so it waits for the
   reviews: it is offered on the list only. In a review its line is greyed ("exit this review first"), and on the list
   while another window of the IDE reviews as that account, through any tool or lost as it, or goes as an account
   nobody could name yet ("exit the review in <project> first"); a window still opening a review, or switching its
   account, holds it too, as whom it goes as isn't known yet ("a review is opening in <project>"). Asked again at the
   click, as a review may have begun since the menu opened: "Sign out of <account> waits", with the same reason, nothing
   removed. The ended card's "Sign out of <account>" (step 4) isn't greyed and is asked the same way, a review lost as
   the account in another window holding it too: that window exits, or the card signs in again. That can't be complete (a
   review opening as the pair is removed, another IDE), so a review it still reaches loads again as for any other loss,
   after the step under way ends: going on as gh's or glab's same login when its token works, else as a lost sign-in
   (step 7); its ticks wait for that load, none going out on the removed token once the Sign out is done. A removal that
   never began, as the keychain couldn't be read, says so and leaves everything as it was; one
   that fails partway says so and still loads them again, as the pair may be gone. A load after a sign-in change that fails itself (a git read that didn't answer, a
   cancellation) says so ("Couldn't load the review again", with the reason and "It loads again when your next step
   ends.") and runs again when your next step ends or the sign-in changes again; until then the review's
   calls pick again and its ticks wait. A new sign-in as another account on the same server forgets the first
   account's pair, without waiting: a review going as it on Review Lens's own token loads again the same way, warned
   like any other loss in every window, and its repository keeps the account, or goes on as gh's or glab's same login, said once (step 7); one already lost, or
   going on gh's or glab's token, is untouched. A pick under way when a Sign out or such a sign-in ends its account
   (another window listing, a Start) is made again once it returns, so none is kept or used on that pair after it; a
   review still opening then (a Start, one restored when the editor opens), or loading as the account just switched to,
   picks its account again before it shows, so nothing of it goes out on that pair either; lost then, it says its ticks wait; a
   switch whose pick was made before writes its account and picks again at the next call. An account switch under way
   still reads the old account once for its carry, sending nothing (step 7). Not covered yet, as on `main` with gh
   alone: a review restored after a restart, or a project closed
   meanwhile, picks again and may find another account; an idle window keeps its pick until it lists
   again. The account rule closes both: a repository remembers its account, and a review follows it.
   The row names Review Lens's own account whenever it is the one in use (the repository's account, step 7, or any
   while none is remembered), with Sign out, even when the list fails (so Sign out stays reachable offline); otherwise
   whoever the list was read as, from the list's own read (GitHub's `viewer{login}`,
   GitLab's `currentUser{username}`; no extra call), whose menu says to sign out with `gh auth logout` or `glab auth
   logout` (Review Lens never signs out another tool's account); when the read named nobody or got no answer
   (offline, a 5xx), the remembered account through the tool the pick took, still with that tool's line and never Sign
   out, as no answer says nothing of the account. With none of these, no row. One rule decides it for the list and a
   review alike, except a branch's review: it asks the host nothing and posts nothing, so it goes as no account and shows no
   row, even where the list above it had one; Exit first to switch or sign out.
6. **The password store** may ask the OS keychain, which can wait on a prompt nobody answers: every read
   stops after 10 s and says "check for a keychain prompt", with no card,
   and is never taken as "not signed in" (that
   would fall back to gh's or glab's account). The repository's remembered account is still asked of gh or glab, by its
   name (glab's token checked to be its), so another account's sign-in that can't be read never stops it; said when they
   don't hold it. On a Mac, a keychain that refuses (Deny on its prompt, or left locked) gives an
   entry with no password, which Review Lens never stores: said the same way, "Your keychain didn't let Review Lens read its sign-in; wait a minute, then refresh to be asked again"
   (the IDE keeps a refusal for a minute from the last read, measured; Review Lens reads nothing more for that minute, so
   refreshing or ticking doesn't put off the next prompt). On Linux the IDE
   gives the same empty entry when a slow lookup found nothing, so there it counts as nothing stored; Windows keeps
   passwords in the IDE's own encrypted file, with no prompt to refuse. A pair that can't be read before a token is
   renewed is said as that call's failure, not as the account signed out. A review loaded meanwhile sends nothing: a tick
   that waits asks again, as for a lost sign-in (step 7). The host still lists Review Lens under your
   authorised apps; revoke it there to end the token at once.
7. **When the account changes** (the account rule; prototype: "When the account changes"). A click is yours and
   switches; nothing else changes the account in silence. Built so far: the row names the account (step 5), and a
   repository remembers its account, which every list and review then uses, and switching; the stand-in and ticks waiting
   are next.
   - **A repository remembers its account and a review follows it** (built). The account a repository is first
     listed as is kept in `account.json` (server and login, as the host spells it) with no click; a list read never
     replaces it, and a file naming another server than origin's (origin moved) counts as nothing remembered, as does a
     blank one. The remembered login says whose token is used, Review Lens's own sign-in only when it is that account. A
     new sign-in replaces Review Lens's account on that server (it holds one), and changes no repository's account: one
     remembering the old account gets the card (the same-login stand-in is next). When gh can't give the account's token by
     name (gh before 2.40, a `GH_TOKEN`, which `--user` ignores, measured), its plain token is used only once GitHub
     says it is that account's (one `user` read per token); another account's, or one GitHub answers 401, is no token,
     and a check that gets no answer (or one naming no account) is said, with no card, never read as signed out. A gh
     or glab stuck on a keychain prompt couldn't be asked: said the same way, and with an account remembered, or standing in
     for Review Lens's ended sign-in of it, never the card naming it signed out. One not installed or too old has no token, like one signed out: the card where Review
     Lens can sign in itself, else what to do ("Install gh and sign in (gh auth login)"); both kinds take this one rule.
     With no token for it, the card says "<account> is signed out" (prototype: lostCard), offering a sign-in only where
     Review Lens can sign in itself, else the note names the tool's own sign-in; a sign-in as another account leaves it
     there, and only the switch moves the repository on. The first list's own pick was made before the file existed:
     writing the file drops it, so the next call picks as the remembered account. glab holds one account: when its list read names another, the "<account> is
     signed out" card shows (the account row stays, so the switch is reachable), and nothing is listed as the other; a
     list read naming no account is said, with no card; the account menu names the remembered account "not signed in",
     with no sign-out line. A review never lists, so its calls take glab's token only once GitLab's `user` read says it
     is the remembered account's (one read per token), as gh's plain token, never the list's unchecked one: a read
     refused (glab's OAuth token expires after 2 h) runs glab's renewal once and checks the token again, and a token
     that is another account's is said by name ("glab is signed in as <other>, not <account>"), and with nothing else holding the account the review's sign-in is lost (step 7: the card). A review uses its
     repository's account, so one file says who reviews. Picking another account in "Reviewing
     as" (the row above the list and above a review's files) switches the list, and an open review goes on as it once
     that account reads the repository: the read is the list's own, as that account (plus one read of an open review's own
     repository when it is another, a fork's parent), and nothing is written unless each answers naming that account; any other answer (the host's 404, no token, a timeout) is said in its own words and
     nothing moves. Files viewed at today's version are then sent as it, drafts post as it, and 🔄 starts over, as that
     account never viewed them. The open review carries file by file what the old account still has viewed on the host
     (GitHub keeps Viewed only for a file unchanged since, so a push since leaves the changed files out), read as the
     old account once nothing more is sent as it, so a tick the host confirmed is in the read and one still unconfirmed
     stays queued for the new account; when that read gets no answer it takes the rule of the reviews saved in the checkout. A saved
     review carries when its scope ends at the pull request's head in that read (matched by the review's key): a review with commits since, a pick ending
     earlier, or one the read doesn't list (merged, closed, another repository) carries nothing, as a tick sent now
     would mark a version nobody read; a file that can't be read is skipped. The ticks are queued in each review's file
     before the account is written, so a stop between the two loses none; a merge request queues none, as GitLab keeps
     no Viewed. The switch holds the busy state, from the list too. A tick on its way as the old
     account confirms nothing for the new one: an answer counts only for the load that sent it, and a tick still waiting
     its turn never goes out as an account switched from, however many switches follow. The menu lists, one line
     each, Review Lens's own account and the accounts gh holds for the server, read from gh's `hosts.yml` (`users:` under
     the server, gh 2.103, measured; `GH_CONFIG_DIR`, else `XDG_CONFIG_HOME/gh`, else `%AppData%/GitHub CLI` on Windows,
     else `~/.config/gh`, as `gh help environment` states), as `gh auth status` checks every account's token online (measured); a missing or unreadable
     file lists none of gh's. glab's account shows once a list read names it. No row is checked up front: that would
     spend every account's token. The "<account> is signed out" card offers "Use <other> here" for one account held
     beside it that holds a token, the same switch. gh is asked for that account's token by name (`gh auth
     token --user <login>`; exact case, measured), so `gh auth switch` changes nothing.
   - **A lost sign-in never stops reading.** The account in use loses its sign-in when the host refuses its token (401)
     and no renewal replaces it, mid-review too: the next call picks the account again rather than reusing the refused
     one. When gh or glab still hands back the refused token, the host is asked once more whose it is (its `user` read):
     refused there too, the token is dead and never picked again while the IDE runs; one the host still names, or couldn't be
     asked about, may be picked again, as a 401 can be the host's mistake, or refuse the call and not the token.
     When another tool holds the same login (gh asked by that login, never its active account; glab's when its
     `user` read names it), that one goes on, said once per server and account in the IDE, and again only after that
     account signs in again. When nothing holds it, the review is **signed out**: reading, ticking, drafting and re-scoping to its fetched
     commits go on, and nothing asks the host, or gh or glab, for it any more. A red balloon says it once, "<account> is signed out", with
     "Exit review" (and the switch, when another account holds a token on that server); ticks wait, on a merge request
     staying on the laptop as always. What needs the host is refused before anything is asked, with why and "Exit review":
     resolving a thread, changing a posted comment (an edit's box stays open) and checking for new commits. Finish says it
     can't be submitted, "Exit to sign in" in Submit's place, reading nothing; Mark as reviewed goes on, as it posts nothing. **It stays signed
     out until it ends**, though the account signs in again meanwhile, here or in a terminal: signing in is for the list,
     as signing out is, so nothing goes out under a review half done. The menu then says "signed out in this review" once Review
     Lens's own store holds the account again (gh's file can name a login whose token is dead, so it proves nothing), and
     offers the exit: "Exit and sign in as <account>", or "Exit and continue as <account>". Only a switch to another account goes on without
     it (a refused one leaves it signed out). In memory only: an IDE restart opens the review afresh. After Exit the list
     comes forward, and the balloon says the review is kept and, from that list's own read, to sign in, or that it can be
     opened; neither when the list couldn't say. Its next Start on the scope it had says "Picked up where you left off". A
     tool that couldn't be asked (a prompt nobody answered) loses nothing: the menu names the account "couldn't check",
     never signed out, and the review goes on once it answers. One card says "<account> is signed out" at home;
     Review Lens signs out only its own sign-in, in every repository. A review going as it with no account remembered remembers it first, so its next pick asks gh or glab for
     that login by name, never whoever they hold: on gh's token the load learns it from its own Viewed read (GitHub's
     `viewer{login}`, asked in the same call) and picks again by name at once, reading Viewed once more on that pick (once
     per review), so no tick or write goes on the nameless token. Not covered yet: a merge request has no Viewed read, so
     one on glab's token with none remembered (its list named nobody, or the file wasn't written) goes on as whoever glab
     holds. Your own Sign out forgets the repository's account, the window you clicked in only and only when no
     other tool's sign-in of that login works (the list read after it says), and never under a review that opened
     meanwhile: its next call would go as whoever gh holds, so the card stays. A list that failed, or a CLI that didn't
     answer, forgets nothing. Other windows keep theirs and show the card, as does a review that lost its account, once it exits.
     Signing in as an account loads every open review going as it again, in any window, one signed out of it staying so. A
     review whose account only couldn't be checked, or whose last pick was refused, recovers on a call that finds it
     working, its waiting ticks sent: a thread write, Finish's read, or a tick that waits, which asks once, one ask at a time. A sign-in the browser
     approved as another account says "You signed in as <other>, not <account>", with "Sign in again as <account>" and
     "Use <other> here" (the switch); that other account's sign-in is stored,
     so reviews going as it in other windows load again as for any sign-in.
   - **The right account on first open** (the piece after): git's own account from the SSH greeting (`ssh -T`:
     "Hi <login>!", 2.8 to 3.0 s, measured), asked only when nothing is remembered and more than one account can be
     used; a greeting that names a repository rather than an account (a deploy key's, not measured) is not taken. GitLab's
     greeting is not read (no GitLab SSH here to measure).

## Calling GitLab

Calls go over HTTPS as on GitHub (`https://<host>/api/v4/…`, GraphQL at `https://<host>/api/graphql`), signed with
`Authorization: Bearer <token>`. Until the sign-in ships the token is `glab`'s (`glab config get token --host <host>`,
an OAuth token works as a Bearer one, measured); a call answered 401 runs one `glab` call (`glab api --hostname <host>
user`, which renews an expired OAuth token) and reads the token again. No `glab`, or no token: the branch list, saying
"Install glab and sign in (glab auth login)" or "Sign in to GitLab with glab auth login" (the same words for any call
that needs the account, as they say what to run, not what failed). The facts below were measured through `glab api`; the ones about `glab` itself apply only to it.

- GraphQL numbers an MR's `iid` as a string (`"iid": "3"`, measured); a project the token can't see answers
  `project: null`, not an error (measured).
- **Every call names the host and the project itself**: `glab api --hostname <host> projects/<group%2Fproject>/…`,
  and GraphQL `project(fullPath: "<group/project>")`, the path being the listed project's: `origin`'s URL, or in a
  fork its parent's (`forked_from_project`, or your pick; README's [Forks](README.md#forks)). `glab`'s own `:id` and
  `:fullpath` placeholders are never used: with an SSH alias in `origin` (`git@gitlab-personal:group/project.git`)
  they fail ("none of the git remotes configured for this repository point to a known GitLab host").
- **A write sends its payload as a JSON body** (`--input <file>`, `Content-Type: application/json`). `glab` 1.131
  refuses field names with brackets (`-f position[new_line]=…`).
- **A paginated GraphQL read** (`--paginate`, the query taking `$endCursor` and asking `pageInfo{hasNextPage endCursor}`)
  prints one JSON document per page, back to back (16 threads at one per page: 16 documents, as many as REST lists).
- **A GraphQL mutation can answer with an `errors` list and still exit 0**: a non-empty list is a refusal, said with
  its words.
- `--hostname`, `--input` and `--paginate` are in `glab api` since 1.12.0 (glab's own history).
- **A 429** ("rate limited by burst_traffic_per_user_free_plan, retry after *n*s", measured after about 30 calls at once)
  means GitLab didn't take the call: it waits `Retry-After` and is sent again, and the panel says it is waiting (Finish;
  a list or a read says "GitLab is limiting requests: try again in a minute" and isn't sent again, as a load is 3 reads). Free
  allows 100 API calls a minute per user and 5,000 an hour (GitLab's docs), so Finish's calls go one at a time (about 6
  calls plus one per comment or reply). Reads may run side by side: 16 compares at once answered 200 all 32 times in two
  rounds (1.1 to 1.4 s), as the burst limit sits near 30.
- Time limits as in the README's rule 7: a read 30 s, a write 60 s. Measured: reads 1.3 to 3.6 s, writes 1.4 to 2.4 s.

## What's the same, what differs

| | GitHub | GitLab |
|---|---|---|
| Unit | Pull request `#<number>` | Merge request `!<iid>` |
| State key | `pr-<number>`, `pr-<number>-<code>` in another repository | `mr-<iid>`, `mr-<iid>-<code>` in another project |
| Head ref | `pull/<n>/head` | `refs/merge-requests/<iid>/head` |
| "Viewed" ticks | Synced with GitHub | **Local only.** GitLab keeps its "Viewed" checkboxes in the browser and has no API for them; the review's `mr-` key says so, whichever host origin names now |
| "*k* files changed since your review" | GitHub's DISMISSED Viewed state | Your ticked files' blobs against the MR head's, read from GitLab (below) |
| One review | Pending review, then submit | Draft notes, then publish all |
| Approve | Review event `APPROVE` | Separate approve call |
| Request changes | Review event `REQUEST_CHANGES` | `reviewer_state` on publish |
| Undo a failed post | Delete the pending review | Delete the drafts, unapprove |
| A comment on several lines | `startLine` + `line` | `line_range`, anchored at its last line |
| Suggest a change | ` ```suggestion ` replaces the comment's lines | ` ```suggestion:-<n>+0 `: a plain block replaces only the last line (measured) |

## The flow

Every step not listed here is exactly as in the [README](README.md).

| Step | What happens | git / glab |
|---|---|---|
| List | Open MRs, the ones waiting on you first, [stacks](README.md#stacks) grouped. Four reads run alongside: the MRs with who is asking (`currentUser`), their commits, their counts, and each MR's reviewers (one query with the first three took 4.8 to 6.4 s for 100 MRs; split, 2.9 to 3.6 s each; 0.5 to 0.7 s each for 3 MRs). Only the MRs' own read can fail the list: when the commits read fails the list shows no stacks, when the counts read fails it shows no counts, when the reviewers read fails (a field an older server lacks) nothing waits on you. An MR whose `diffHeadSha` is still null takes its newest commit as its head; with no commit, or when the commits read failed, it isn't listed on that load (nothing to review or stack on yet). Waiting on you: you are among the MR's `reviewers` and your `reviewState` is `UNREVIEWED` (added, or asked again) or `REVIEW_STARTED` (a draft of yours exists); once you publish it is `REVIEWED`, `REQUESTED_CHANGES`, `APPROVED` or `UNAPPROVED`, as GitHub drops a request once you review. From a fork: `sourceProjectId != targetProjectId` (48 of 100 open MRs on `gitlab-org/cli`); its head ref sits in this project (3 of 3) and its threads are placed the same way | GraphQL `project(fullPath){mergeRequests(state:opened, first:100)}` with `iid title description updatedAt sourceBranch targetBranch diffHeadSha sourceProjectId targetProjectId author{username name}` · `currentUser{username}` with `reviewers{nodes{username mergeRequestInteraction{reviewState}}}` · `commits(first:100){nodes{sha}}` (**newest first**: reversed to GitHub's oldest first) · `diffStatsSummary{additions deletions fileCount}` |
| Detail | Description, stats, the head on GitLab, the pipeline | `mergeRequest(iid){diffHeadSha headPipeline{status jobs(statuses:[FAILED, CANCELED], retried:false){count}}}` |
| Checks | The head pipeline's status, read with GitHub's rule (a cancelled check fails, one waiting on a person runs, a skipped one passes): `FAILED`, `CANCELED` → *n* failing, *n* the failed or cancelled jobs not retried, at least 1 (1 or 2 failed on 9 failed public MRs) · `CREATED`, `WAITING_FOR_RESOURCE`, `PREPARING`, `WAITING_FOR_CALLBACK`, `PENDING`, `RUNNING`, `SCHEDULED`, `CANCELING`, `MANUAL` → running · `SUCCESS`, `SKIPPED` → passed · no pipeline → nothing shown | Same query, `jobs(statuses:[FAILED, CANCELED], retried:false)` (`PipelineStatusEnum`, 13 values) |
| Fetch | The MR's head into a private ref, plus its target branch. GitLab deletes the head ref 14 days after an MR closes (GitLab's docs), so a fetch failing on a closed MR says so | `git fetch --no-tags origin +refs/merge-requests/<iid>/head:refs/review-lens/mr-<iid> +refs/heads/<target>:refs/remotes/origin/<target>`, then as in the README |
| Viewed | A tick is saved locally as in the README, with `unsent` always empty. Folder ticks are the same ticks. Nothing is sent, so "Sending…" never shows | None |
| Threads | Every diff discussion on the MR. GitLab moves a thread's line along with each push, as GitHub does (a thread on line 14 sat on line 17 after 3 lines were added above it); when its line itself changes, the thread stays on the older push. So one is placed under its line only when `position.diffRefs.headSha == range.to` and `newLine` is set (a thread on a removed line has none); the rest are listed, not placed. GraphQL's `DiffPosition` has no line range, so a thread on several lines shows at its last line (`startLine` unknown). `resolved` folds it. GitLab puts **system notes inside a thread** ("changed this line in version 3 of the diff"): they are left out | GraphQL `mergeRequest(iid){discussions{nodes{id resolvable resolved resolvedBy{username} notes{nodes{id system url body author{username} userPermissions{adminNote resolveNote} position{newPath newLine oldLine diffRefs{headSha}}}}}}}`, paginated, keeping discussions whose first note has a `position` |
| Resolve | Shown when the first note's `userPermissions.resolveNote`. Sent at once | `discussionToggleResolve(input:{id, resolve})`, `id` = the discussion's global id (1.6 to 2.4 s) |
| Edit / delete posted | Shown when the note's `userPermissions.adminNote` (false on 115 of 115 notes by others). Sent at once | `updateNote(input:{id, body})` / `destroyNote(input:{id})`, `id` = the note's global id |
| Finish | See below | |

`ReviewThread.id` is the discussion's global id (`gid://gitlab/Discussion/<sha>`) and `ThreadComment.id` the note's
(`gid://gitlab/DiffNote/<n>`), so `resolveThread`, `editComment` and `deleteComment` take one id each, as on GitHub.

### Files changed since your review

GitLab keeps no Viewed state, so the list's "🔄 *k* files changed since your review" comes from the blobs Review Lens
already saves. *k* = the files ticked at the version you last reviewed whose blob at the MR's head on GitLab is no
longer the ticked one (a file that is gone counts as changed). This is the same rule as the 🔄 badge, so a rebase or an
amend that leaves a file alone never counts it. Unlike GitHub, a file whose content was put back to the viewed one
counts as unchanged. The rest of the README's rule stands: "New commits" when nothing ticked changed but the MR now has
files outside your review.

GraphQL `project.repository.blobs(ref: <diffHeadSha>, paths: [<ticked paths>]){nodes{path oid}}` gives git's own blob
ids (equal to `git ls-tree`, 1.3 s for 3 paths; a path that isn't there is left out). One query takes at most 100 paths
(GitLab's complexity limit is 250, about 2 a path: 120 paths are refused; 100 of 100 came back); more ticks are asked
in further queries. It is asked for every moved MR with ticks at once, with the same 20 s limit, and a failed ask is
quiet.

### Stacks

As in the README: the exact fact reads the MR's `commits`, a stacked MR's own count comes from a compare, and a stack
the host's way is an MR whose `targetBranch` is another open MR's `sourceBranch` (from this project). An MR's own count
on its parent: `repository/compare?from=<parent head>&to=<head>`, the length of `diffs` (1.5 to 1.8 s). No cap up to
2,092 files (GitHub's: 300); the count is a little below git's because GitLab pairs more renames (82 more in 2,092).
`compare_timeout: true` means `diffs` may be cut short, so the count is left unknown.

### Finish review on GitLab

GitLab has no single call that posts comments and a verdict together, and its GraphQL has no mutation for drafts or
approvals, so Review Lens builds the review from REST steps it can undo.

**Before posting**

1. Re-read the discussions, as in the README, so a resolved or deleted thread is reported first.
2. Read your existing drafts: `projects/<p>/merge_requests/<iid>/draft_notes`. Publishing posts **every** draft you
   have on the MR, including ones written in GitLab's web page. If there are any, the Finish popup says
   `You have 2 unpublished comments from GitLab. They'll be posted too.` before Submit (the slot's `started`).
3. Read the diff versions: `projects/<p>/merge_requests/<iid>/versions`. A new comment can be placed only on a version
   whose `head_commit_sha` is `range.to`. When none matches (a scope on older commits), the comments wait for their
   scope: Submit says why (the slot's `held`), replies alone still post.
4. Read the newest note id on the MR (`…/notes?sort=desc&order_by=created_at&per_page=1`), kept for a Finish that
   can't tell what posted (below).

**Where a comment goes.** From the matching version: `base_sha`, `start_sha`, `head_sha`. A line the diff adds has
`new_line` only. A line the diff doesn't change needs `old_line` too, its number in the version's `base_sha` file,
worked out from `git diff <base_sha> <range.to> -- <path>`. Without `old_line`, GitLab takes the draft and then
publishing **skips it without a word**: it stays a draft, and the review posts by halves (measured). A draft on several
lines sits on its last line, with `line_range.start` and `.end`, each with `old_line`/`new_line` as above, `type` `new`
for an added line or null, and `line_code` `<sha1 of the path>_<old>_<new>`. A ` ```suggestion ` block in such a comment
is written `suggestion:-<line - startLine>+0`.

**A draft GitLab won't place is refused before anything posts.** Each new comment's create answer carries `line_code`
(a reply or a draft without a position answers null and posts fine, so only new comments are checked). It was null
for exactly the comments publishing then skipped: 8 position shapes measured, 3 skipped (an unchanged line
without `old_line`, twice, and a `head_sha` that is no version's head) and 5 placed (an added line, an unchanged line
with `old_line`, an older version, a line outside the diff, a removed line). A null `line_code` on a new comment stops the
Finish: the drafts this attempt made are deleted, nothing is published, and the reason says which comment GitLab
couldn't place.

**Posting, in order**

| # | Call | Payload |
|---|---|---|
| 1 | One draft per new comment | `POST projects/<p>/merge_requests/<iid>/draft_notes` `{note, position: {position_type: "text", base_sha, start_sha, head_sha, old_path, new_path, new_line, old_line?, line_range?}}` |
| 2 | One draft per reply | Same endpoint, `{note, in_reply_to_discussion_id}` (the discussion id without its `gid://` prefix) |
| 3 | Approve, only for the Approve verdict, and only when `…/approvals` doesn't already say `user_has_approved` (approving twice answers a bare **401**, measured) | `POST …/approve` `{sha: <range.to>}`. GitLab approves only the MR's latest push: any other `sha` answers **409** ("SHA does not match HEAD of source branch"), an older commit every time (measured). So Approve is greyed, with that reason, for a scope ending before the latest push (the slot's `denied`), and a push since loading answers 409 with nothing posted |
| 4 | Publish everything, with the summary | `POST …/draft_notes/bulk_publish` `{note: <summary>, reviewer_state}`. The summary lands as a plain comment (4 of 4 not resolvable), as GitLab's own "Submit review" sends it; a draft without a position would land as a resolvable thread, which can block merging on a project that requires every thread resolved |

| Verdict | Approve call | `reviewer_state` |
|---|---|---|
| Comment | No | `reviewed` (GitLab adds "left review comments") |
| Approve | Yes | `reviewed` (your state stays `APPROVED`, measured) |
| Request changes | No | `requested_changes` (GitLab adds "requested changes") |

An Approve with no summary and no comments is step 3 alone. A summary with no comments is step 4 with no drafts: it
posts and sets the state (measured). Publishing with no drafts and no summary posts nothing (measured), so a Comment
with neither is refused before Submit, as on GitHub. GitLab's docs: a reviewer who can't request changes gets
`reviewed` instead.

**If a step fails**, nothing is left behind:

- Steps 1–2: delete the drafts this attempt created (`DELETE …/draft_notes/<id>`).
- Step 3: same, then say GitLab refused the approval, with its status (the only refusal seen, a repeat approve, was a
  bare 401 with no reason text).
- Step 4: unapprove if step 3 ran (`POST …/unapprove`), then delete the drafts.

A refused call never lands, so its undo is safe. As in the README, nothing is marked sent and the review stays open. After step 4, drafts get `posted: true` and
`verdict` is stored in the same three words as on GitHub (`COMMENT`, `APPROVE`, `REQUEST_CHANGES`), so the list's
"✓ Reviewed · approved" works unchanged.

**A step stopped unanswered** (rule 7). A delete is no undo here: 30 drafts deleted while a publish ran all answered
204 and all 30 posted anyway (measured). So after a stopped call Review Lens never deletes; it proves what posted from
what GitLab holds.

| Stopped at | Then |
|---|---|
| A create or the publish (1–2, 4) | Can't tell: a stopped create still lands, with no id (7 of 7, each seen on the next read), and nothing is sent after it; a stopped publish landed whole every time (30 of 30 at each of 3 stops), and once its drafts were gone their notes were visible (0 of 10 gone without one) |
| Approve (3) | Its drafts were never published, so they are deleted; then unapprove (404 when it didn't land, measured); the attempt failed. An approve landing after the unapprove leaves the MR approved, the verdict you chose, and the next Finish skips step 3 |

**Can't tell** keeps every draft on GitLab and sets `uncertain`: the newest note id this Finish read before posting,
and the drafts it sent. GitLab keeps no link from a note back to its draft (none of a published note's fields names
it, measured), but note ids only grow (19 of 19), so "newer than that id" means "posted by this or a later call". The
next Finish is greyed, saying to open the merge request on GitLab, while you have any draft on the MR; this also waits
for a create that landed without an id. A held Finish's drafts can't be edited until it settles (rule 5), since an
edited one would no longer match. Once no draft is left, each sent draft settles once:

- **Posted** when GitLab holds a note of yours newer than the saved id with the same text on the same file (the same
  thread, for a reply), one note for each such draft: `posted: true`. Never by line: GitLab moves a note's line with
  each push (14 became 17, measured). Published late, or published by you on GitLab, it never posts twice.
- **Not posted** otherwise (you deleted it on GitLab): it stays a local draft, and the next Finish sends it.
- `verdict` is stored only when your `reviewState` or `user_has_approved` shows it.

A Finish with only a summary sends no draft, so nothing waits on GitLab: it is posted once a note of yours with the
summary's text, newer than the saved id, is seen; until then the held popup says to check the merge request and offers
**Not posted, send again**.

### Your own MR

On gitlab.com with no approval rules (Free, 0 approvals required, `merge_requests_author_approval` false), `…/approvals`
said `user_can_approve: false` and the author's approve still **succeeded** (measured). So no verdict is greyed in
advance for permissions on GitLab (Approve is still greyed for a scope ending before the latest push, step 3). An Approve GitLab refuses fails at step 3: the drafts are deleted and Review Lens says GitLab refused it, with its status.
Request changes on your own MR, as the author with no reviewers, only adds GitLab's "requested changes" note: the MR's
state doesn't change (`detailedMergeStatus` stayed `MERGEABLE`, the author's `reviewState` null). It isn't greyed:
GitLab takes it. As a reviewer of the MR, it sets your state to `REQUESTED_CHANGES` (measured). On Premium and Ultimate,
GitLab's docs say the author can't approve by default; that refusal comes at step 3, as above.

## State changes

| Where | Change |
|---|---|
| `target.key` | Pattern becomes `^((pr\|mr)-[0-9]+(-[0-9a-f]{8})?\|branch-[A-Za-z0-9._-]+)$`; the prefix says how the review is named (`!5`) |
| `target.prNumber` | Holds the MR's `iid` when the key starts with `mr-` (renaming it `number` would break every saved file) |
| `<key>.json` `unsent` | Always empty for `mr-` keys |
| `drafts[].replyTo` | A GitLab discussion's global id for `mr-` keys |
| `<key>.json` `uncertain` | New, for both hosts (issue #19): a Finish that couldn't tell what reached the host. GitHub: the pending review's id. GitLab: the newest note id read before posting and the drafts sent. While set, the next Finish greys Submit with the reason (settle it on the host first). It clears once the host's read shows it settled, and settles the drafts as it does: GitHub, the review submitted holding what was sent → `posted: true`, the review gone → they stay drafts (one read of the review by its id, as Finish already does); GitLab, no draft of yours left on the MR, then each sent draft as above |
| Fixtures | `mr-5.json`, a GitLab review (its key, `!` label and ticks); the Finish piece adds a reply and a verdict |
| Cases | `cases/gitlab/`: the list answer (`list-answer.json`), a refusal's words (`refusal.json`), checks, a draft's create answer (`line_code` null refused), the suggestion header. Run only by a GitLab client, as `cases/github/` is |

## Open questions

- **A second account.** Approving an MR you didn't open.
- **Older self-managed GitLab.** Publishing with `note` and `reviewer_state` came in GitLab 19.2 (!237813). Below it,
  the summary posts as its own note and Request changes is hidden. Drafts open resolvable threads only since 18.6
  (!210553): what Finish does below 18.6 is still to be decided.
- **Merge request approval rules** (required approvers, code owners) aren't shown. An approval GitLab accepts but that
  doesn't satisfy a rule still says "approved" in the list.

## Sources

- [Draft Notes API](https://docs.gitlab.com/api/draft_notes): draft positions, `in_reply_to_discussion_id`,
  `bulk_publish` with `note` and `reviewer_state`
- [Merge request approvals API](https://docs.gitlab.com/api/merge_request_approvals): `approve` with `sha` (409 on
  mismatch), `unapprove`, `merge_requests_author_approval`
- [Merge requests API](https://docs.gitlab.com/api/merge_requests/): list filters, `reviewer_username`, `iid`, `sha`
- [Merge request troubleshooting](https://docs.gitlab.com/user/project/merge_requests/merge_request_troubleshooting/):
  `refs/merge-requests/:iid/head`, deleted 14 days after the MR is closed or merged
- [Merge request diff versions](https://docs.gitlab.com/user/project/merge_requests/versions): each push is a version
  with its own head, base and start commits
- [`glab api`](https://docs.gitlab.com/cli/api): `--hostname`, `--input`, `--paginate`, GraphQL
- [GitLab issue 451995](https://gitlab.com/gitlab-org/gitlab/-/issues/451995): request for a "Request changes" API, raised
  for an IntelliJ plugin
- [GitLab Workflow for VS Code, MR 3234](https://gitlab.com/gitlab-org/gitlab-vscode-extension/-/merge_requests/3234):
  no public API for GitLab's "Viewed" state, so it's kept locally
