# GitLab merge requests

Status: **in progress for 0.2.0**. JetBrains lists, opens and reads merge requests on its own sign-in ([Signing in](#signing-in)) or `glab`'s token, reads,
resolves, edits and deletes their threads and shows their pipeline; Finish comes next, and GitLab ships with all of them. When GitLab ships, the schema, a fixture and the [README](README.md)'s flow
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

1. Read the URL of the project's own remote (`origin` below; [Setting up a project](#setting-up-a-project) says which one when none has that name) and take its host, an SSH alias resolved to its `HostName` (as for GitHub). No remote, or remotes
   on two hosts: [Setting up a project](#setting-up-a-project) asks. Not a Git repository: the panel says so and
   offers to start one there too.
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
   `credential.*.username` is set, so an HTTPS remote names no account).
4. The kind, when git didn't say: `github.com` is GitHub and `gitlab.com` is GitLab, by name. These are known by name too, as websites
   Review Lens doesn't work with yet: Bitbucket (`bitbucket.org`), Azure DevOps (`dev.azure.com`, `*.visualstudio.com`), Codeberg (`codeberg.org`) and
   Gitea (`gitea.com`), with the names they answer SSH under. They are never asked what they run, nor are you, and nothing is kept for them. Any other host is, in this
   order: what was kept for it; GitLab when `glab` holds a token for it, GitHub when `gh` holds an account there; else what it answers, signed out. Only
   the project's own server is asked, when its list is read: never one of its other remotes, and never for a review, whose own words say its kind.
   - `GET https://<host>/api/v4/version` answering **401 or 200** with JSON that has a `message` or a `version` at its top is GitLab
     (gitlab.com, three public GitLab servers and an 18.5: 401 `{"message":"401 Unauthorized"}` in 0.4 to 1.2 s, measured). The status
     counts: api.github.com answers this path 404 with a `message` too, and bitbucket.org has one below `error` (measured).
   - Any answer with an `X-GitHub-Request-Id` header is GitHub's (github.com's 404s carry it, measured; an Enterprise
     server is asked `GET /api/v3/meta`, its answer from GitHub's docs).
   - An answer that came from another host (a redirect to a company's sign-in page) says nothing.
   - No answer within 5 s, or any other answer: the setup page asks which the server runs, and says when it couldn't be reached. "Not GitLab?" there changes it.
   An `https://` address with a port of its own (`https://git.acme.com:8443`) names its server with it, everywhere: what is asked, the token's page, every call, and what `glab` and
   `gh` are asked for. `glab` signs in by such a name; `gh auth login` refuses one (2.103, measured), so there a token is pasted. What answers on the usual port may be another service.
   What the server or you said is kept in this IDE for every project, in `<IDE config>/review-lens/servers.json`
   (`{"servers":{"git.acme.com":"GitLab"}}`, `other` for neither). A server that couldn't be reached keeps nothing, so the next list asks again.
   `glab` is asked with `glab config get token --host <server>` (0.58 to 1.7 s, measured, a signed-in company server's included, tried on a throwaway
   config; an unknown server answers empty, also with `GITLAB_TOKEN`, `GITLAB_ACCESS_TOKEN` or `OAUTH_TOKEN` set), its answer kept for the session; a `glab` that failed, as on a prompt nobody answered, is asked again at the next pick. `github.com` never asks `glab`.
5. **The account Review Lens acts as** needs a token, as an SSH key can't call the API. Only accounts whose token can
   **see** the listed repository count (in a fork, the parent: README's [Forks](README.md#forks)). Seeing means a read of the repository answers: an account without access gets **404**, measured with one account's token on another account's private repository; an organisation's single sign-on not authorised for the token answers 403 with an `X-GitHub-SSO` header, from GitHub's docs, not measured. In order: the account you
   picked for this repository; else, with two accounts involved, the one you answer once (step 7 of
   [Signing in](#signing-in), "The right account on first open"); else the only one signed in.
   - No token at all: the sign-in card names git's account ("Sign in to GitHub as vatsarishabh22"), with the branch list below it; one other account held is asked about (step 7 of [Signing in](#signing-in)).
   - git's account has a token that can't see the repository (an organisation's single sign-on not authorised for the
     token, an organisation that hasn't approved Review Lens, a missing scope): the card says so, with "Sign in again" or another account that can.
   - Tokens, none of which can see it: "None of your accounts can see <repo>".
   - A picked account that lost access is said once ("<account> can't see <repo> any more"), then the order goes on.
   - A sign-in or a pasted token that comes back as another account says so; its token is kept only if you choose to
     review as that account. Switching is yours. Adding an account from the menu (it keeps the one you review as) is a
     later piece; the prototype's menu has no such item yet.
   - A company server's kind is kept before its token is, so a signed-in server is never asked.

A fork lists its parent's merge requests as in the README's [Forks](README.md#forks); GitLab names the parent
`forked_from_project` (GitLab's docs; no fork was measured on gitlab.com). Not built yet: a GitLab fork lists its own
merge requests until the fork switch comes to GitLab.

Self-managed GitLab works the same way: the host is whatever `origin` points at.

## Setting up a project

The rule for remotes on one host, the question for two, the line afterwards, the page for a first sign-in, a company's server and connecting a project with no remote are built, a new repository isn't yet; the prototype's seven people show every screen. Once per project, the Review panel is one page, "Set up
reviews for <project>", that asks in this order and skips what is already known: **Where is the code? Who are you there?
Which repository is it?** (only when the project has no remote) and then the list. No text says "remote" or "origin".
Afterwards the list has one line on top, "Repository: <repository> on <host>", plain text; it is a menu only when there is
something to choose, greyed during a review: one part for each choice, "Review this project on" with two hosts, and in a fork README's
[Forks](README.md#forks) switch under it. `<host>` is the provider's name on its public server ("GitLab"), else the server with the
provider ("git.acme.com (GitLab)"), else, when nobody holds an account there and none answered, the server alone, its
badge a "?". While branches stand in for the list it is the project's own repository, as they are. In a review it is the review's own repository and server, whatever the project uses now. No line without a
remote that names a repository on a server. The page also takes the place of the sign-in card above the branches ([Signing in](#signing-in)) while
this project was never reviewed with an account: the card is its second step, from the offer to how the sign-in ended,
and "Review a branch instead" shows or hides the branches under it. A reason for having no account that you can act on
("gh didn't answer …") is said under the title. An account signed out, ended or to be chosen keeps its own card above the branches.

- **One remote**, whatever its name: it is the project's. **Several on one host**: `origin`, else of
  those whose URL names a repository on a server (a backup on a disk is passed over) `upstream`, else the first by name.
- **Remotes on GitHub and on GitLab**: asked once, "Which one do you review on?", remembered for this checkout
  (`website.json`), changeable in the line's menu, and by "Change" in the page's first step. Every read, fetch and account then follows that remote, not the name `origin`.
  - The picked remote goes on whatever remotes are added, until `origin` is on its website too, in another repository: the project moved there,
    so `origin` is the project's own again. While both name one repository the picked one goes on, as its reviews' drafts are kept under its name.
    A picked remote that is on a disk now is no answer.
  - One row for each website, however many remotes it has: the rule above picks one of them. Websites are told apart
    once an SSH alias is resolved, so two aliases of github.com are one. The one that rule would use with no question comes selected.
  - Only websites whose kind is known count, and the one the rule above picks, whatever it is, so there is always a way
    there and back: a deploy server or a backup beside a GitHub `origin` asks nothing.
  - It is asked before any account is used: no list is read, no key greeted, no account's token used (glab may be asked whether it knows a company's server). A review never waits on it:
    it stays on its own remote, and with no answer the rule above goes on.
  - It can't be changed while a review opens or an account switch is under way. Changing it drops the connection made for the other website. A list on its way then isn't shown: the new website's is.
  - Each website keeps its own account, Sign out, fork's pick and stack notes, so going there and back changes none of them.
- **A company's server**: its kind as in step 4 of [Picking the host](#picking-the-host), then a pasted token. A button opens the server's own
  token page. The token is kept in the IDE's password store, never in the project.
  - The page opens with the token's name and scope filled in: GitLab's `/-/user_settings/personal_access_tokens?name=…&scopes=api`
    (seen on 18.5; the older `/-/profile/…` is a 404 there), GitHub's `/settings/tokens/new?description=…&scopes=repo` (its parameters
    survive the sign-in, measured; not in GitHub's docs). The card names the scope in words too, for a server that fills in nothing.
  - "Connect" asks the server whose the token is and what it may do, before anything is kept. GitLab's `personal_access_tokens/self` names
    its scopes (a `read_api` token lists merge requests but can't post, and `/user` alone answers it, measured); one without `api` is refused. GitHub's
    `X-OAuth-Scopes` header names a classic token's; a fine-grained one has none and is taken.
  - A pasted token is an account like any other (step 7 of [Signing in](#signing-in)): one for every project on that server, its Sign out the same.
    It can't be renewed. After a 401 the server is asked whose it is: only a token it refuses there too is taken away (GitLab's last 365 days at most
    by default) and the card asks for a new one; else it refused the call alone, and the token, which no page shows again, stays.
  - "Something else": says it isn't supported yet and lists the branches; "Back" asks again.
  - Not yet: a server under a path or without HTTPS, or one on another HTTPS port through an SSH remote, which doesn't name that port: beside an `https://` one it counts as another website. "Connect a new account…" isn't in the menu there.
- **A host that is neither**: says it isn't supported yet, lists the branches, and offers "Request <website>": a new issue
  on Review Lens's own GitHub page, opened in the browser with the website's name filled in and nothing of the project;
  you submit it there. Signed out, GitHub asks you to sign in first and keeps what is filled in (measured).
  - Only a website known by name (step 4 of [Picking the host](#picking-the-host)) is named, "Bitbucket isn't supported yet", with no "Back": there is nothing to ask again.
  - After "Something else" the button is "Request your website" and the issue says "another website": a company server's name is never put in it.
- **No remote**: you pick the website, sign in, then pick one of your repositories there; one with the project's folder
  name comes selected. "Connect" adds it as `origin` and uploads nothing. "Paste an address" takes any other.
  A repository that holds other code (it isn't empty and shares no commit with the project) is not connected, and the page says why.
  - Only with no remote at all: one on a disk is a project's own choice, and its branches show. What you picked is kept while the IDE runs, not written: nothing is decided before "Connect".
  - The repositories are the account's and its teams', the last 100 worked on: GitHub's `user/repos?sort=pushed` (2.3 s for 25, measured), GitLab's
    `projects?membership=true&order_by=last_activity_at` (0.6 s, measured), with the scopes a review needs. More than six get a search. "Who are you there?" names the account the list was read as;
    "Use <login>" goes on as another account held there, "Use another account" connects one more. That account goes on for this project once it is named. A sign-in that couldn't be asked stays on that step, with the reason.
  - "Paste an address" takes a page's address or a clone one, on any server, a company's too: its kind, then its sign-in, come first, as for a remote. Nothing in it but the server and the repository is kept, and for an SSH one how it is reached (never a password).
  - Other code is told with no download: two histories meet exactly when one holds a first commit of the other, so the host is asked for the project's first commits, of every branch (0.5 s each, measured). GitHub
    answers a commit that only a fork has too (measured), and that fork shares the history. Empty is GitHub's 409 (measured) or GitLab's `empty_repo`. A project copied without its history shares none, so it counts as other code; one with no commit yet has nothing to compare.
    A call that failed is said, never taken as other code.
  - `origin` gets the address git itself opens, as every fetch goes by git's sign-in, not the account's: the SSH one, a pasted one before the host's own (it may be an alias of yours), when `git ls-remote` opens it (10 s at most), else `https://<server>/<path>.git`, whether or not git opens that. An SSH address on a server of another name is never used.
    `git remote add` only ever adds: it refuses when there is an `origin` by then (measured), and nothing is changed; nor when you chose another place while it connected.
  - A website no kind works with yet: "Request <website>", with "Back"; the project is not connected to it.
- **Not on any website yet**: "Create on <host>" opens the host's own page for a new repository, as only that page asks
  everything the host supports. GitHub's takes `name` and `visibility` from the address (GitHub's docs); GitLab's form
  reads no name there (its source), so its address only opens the blank form (`/projects/new#blank_project`). The card says to leave the README box off, which GitLab ticks by
  default (seen): a repository with a README refuses the first push, and a pull then ends in "refusing to merge
  unrelated histories" (measured on local repositories). Back in the panel, "I created it" looks for the new one and offers it; none found says that it can take a minute to show and names the
  account signed in here; one that has files already offers another. A name that exists is refused by the host's page.
  - Where the page fills the project's name in (GitHub, with `-` for what a name there can't have, a space say), the account's repository of that name is asked for directly: GitHub answers for a new one 3 to 4 s after it is made, and lists it after 23 to 60 s (measured on four). The list is
    asked next, for one you gave another name or owner. That name is asked for before "Create on <host>" too, when the list has none of yours called that: one just made, or not among the last 100, is offered, not refused by the host's page. A 404 doesn't say that the name is free; no answer at all is said, never taken as none. One with files that you make another instead of isn't offered again until it is empty.
  - It comes first when none of your repositories has the project's folder name, a click away otherwise. The new one is one the list hadn't before: an empty one before one with files, then the project's namesake before another.
    An account with more than 100 repositories is told that none of the last 100 has the name.
  - "Refresh" meanwhile changes nothing: the list as it was then is what "I created it" compares with, on the same website and account.
  - Only on a website you picked by name: a company's server is reached by a repository's address, so its page is yours to open; the address's card says so.
- **Connected and empty**: "Upload your code" opens the IDE's own Push. git uses its own sign-in there: Review Lens's token never goes to git.
    So the IDE may ask for a sign-in there (its own "Add GitLab Account" window, seen), and the card says so.
  - It stands in the list's place when there is no open review, no branch of `origin` was ever fetched or pushed here, and the host says the repository is empty (as above). So only such a list asks the host once more.
  - The IDE is told to read git again first: it doesn't see at once a remote or a branch git changed outside it, and its window then has no place to push to (measured).
  - An empty GitLab project takes its first branch as the default, and the IDE's Push takes the branch you are on (measured). So on any other than the main one the card asks to switch first ("Switch branch", the IDE's own list).
    The main one is git's `init.defaultBranch`, then `main`, then `master`, whichever the project has; with none of them, the one you are on. One open in another folder (a git worktree) is uploaded from there, as git refuses to switch to it here: the card names that folder.
  - With no commit yet there is nothing to push (the IDE's button stays off, measured): "Open Commit" opens the IDE's own.
  - The card follows what you do in the IDE's windows: git is read again on this computer for a few minutes, never the network. "Refresh" does the same.
- **No git yet**: a project in no git repository, and with none directly in it, gets "Start git here", the IDE's own action, then the page above.

## Signing in

Review Lens signs in itself, so neither `gh` nor `glab` is needed. This covers `github.com` and `gitlab.com`; a company
server takes a pasted token ([A company's server](#setting-up-a-project)). A repository goes as one account, through one sign-in of it: Review Lens's own,
`gh`'s or `glab`'s (step 7). When none gives a token for it, or the host refuses it (a 401 with nothing to renew), the list
offers the sign-in card above the branches; any other failure (offline, a 5xx) keeps its own reason and no card, whatever
else went wrong before it (a keychain that didn't answer, a tool standing in). Never another account in silence.

1. **A code.** "Sign in with GitHub" asks for a device code: GitHub `POST https://github.com/login/device/code` with
   client id `Ov23liJhGEuX2IddUX2Y` and scope `repo read:org`; GitLab `POST https://gitlab.com/oauth/authorize_device`
   with application id `b6b70d7c0d4360015f8e14d73c2c3acb3f7507411a36f4848f55ecf697042922` and scope `api`. Both are
   public clients: no secret ships in the plugin. The card shows the code, copies it, and opens the page to enter it;
   it names the scopes it asks for, all of them;
   its Copy button says "Copied" for 2 s after a click, then "Copy again".
2. **Waiting.** Review Lens asks for the token at the interval the server gave (5 s on both, measured); a `slow_down`
   answer waits longer and shows nothing (GitHub names the new interval, 10 then 15 s; GitLab names none, so 5 s more; measured). A code nobody approves runs out (GitHub 899 s, GitLab 300 s, measured; GitLab then
   answers `invalid_grant`, not `expired_token`, measured): "The code ran out", with "Get a new code". Cancel pressed on GitHub's page (`access_denied`): "Sign-in was cancelled on
   GitHub", with "Sign in again" (GitLab's page offers only Authorize, seen, so a GitLab code just runs out). The wait runs in the background and claims no review's busy state;
   only Cancel, a new sign-in on that card or the IDE closing stops it. A review starting, the list changing or the
   window closing leaves it going: once approved, the sign-in is kept, and said in a balloon when its window shows no card
   for it (signed in, or "Couldn't sign in" whenever asking for the code or the token failed; a code that ran out, a sign-in you cancelled, or one cancelled on
   the host says nothing, nor does one that comes only after its card moved on: it was never shown, so nobody can approve it). A closed window's says nothing; its sign-in is heard by the other windows. The IDE closing is
   its final "can exit?" passed: an exit cancelled at its confirmation leaves the sign-in going.
3. **The token.** Both hosts answer (GitHub every answer, refusals too, with a 200 and an `error`; GitLab with a 400; measured) with an access token and a refresh token: GitHub's lasts 8 h (`expires_in` 28800)
   and its refresh token about 6 months; GitLab's lasts 2 h (all measured with our own apps). `GET /user` then names the
   account. **Each IDE has its own key ring, holding as many accounts per server as you sign in to**; each repository
   says which it uses (step 7). A key ring is two things, never in the project:
   - **The list**, `review-lens/accounts.json` in the IDE's config folder: per account a random id, new at each sign-in,
     the server, the login and whether its sign-in ended, the last signed in first. Never a token. A file, not an IDE
     setting: it is on disk at once, where a setting was lost when the IDE crashed 2 s later (measured), and an IDE
     upgrade copies it (its import rule, run).
   - **One password store entry per id**: the login and its pair, whole.

   The id keeps IDEs apart, as JetBrains' own GitHub plugin does: a Mac asks for your password when one app reads what
   another saved (measured: PyCharm reading IntelliJ IDEA's entry), and "Allow" covers that one read. Two IDEs signed in
   as one account don't disturb each other: renewing one leaves the other working (measured, both hosts). Two versions of
   one IDE share the ids an upgrade copied, so a Sign out in one ends it in both.
   A sign-in writes the entry, then the list, then removes the entry the same account had; no other account is touched.
   A list that can't be written fails the sign-in, its entry removed ("Review Lens couldn't save its list of accounts, so
   nothing was kept"). One that is there but can't be read is never taken as empty: nothing is written over it, and the
   sign-in or the list says "Review Lens couldn't read its list of accounts"; damaged text is, and you sign in again.
   The IDE keeps each save in memory, returns at once and saves in the
   background, in order (measured on its keychain wrapper and its password file), so a sign-in never waits on the keychain,
   and one step at a time on a server (a sign-in, a Sign out, a renewal) leaves each account whole or absent. A keychain that
   refuses a save (one left locked, its prompt cancelled; an unlocked Mac keychain asks nothing for one, measured) tells
   nobody, and reads give the new value back until then. So a pick that finds an account listed with no entry lists it as
   ended, and the list says so once, above the card: "Your keychain didn't keep your sign-in as <account>.", also when
   "Sign in as <account>" goes on to a code. A pick no list shows (a review's, a switch refused) never uses it up; an IDE
   closed before its list showed it shows the card alone, as does a list of accounts that can't be written. Nothing is removed for it, as a Linux keyring answers an unlock you cancelled like an entry that isn't there
   (measured): the next pick reads it again, and an entry found then is signed in again. An IDE set to forget passwords when it closes shows the card alone. A login spelled another way (`Octo` for
   `octo`) is the same account.
4. **Renewal.** A 401 is renewed with the refresh token and the client id alone (200 on
   both, measured). A renewal spends the refresh token: the new pair replaces the old at once, the old access token stops
   working (GitHub: 401 right after, measured), and the old refresh token is refused (GitHub: `incorrect_client_credentials`
   in a 200 answer; GitLab: 400 `invalid_grant`; both measured). So one renewal runs at a time per server and account,
   across every project window; before renewing, the store is read again, as another version of the IDE sharing the entry
   may have renewed already. The renewal finishes and is stored even when the call that asked for it gives up first (a
   refresh cut off after it was sent would spend the token and lose the new pair). Only a refusal (`incorrect_client_credentials`,
   `invalid_grant`: a spent refresh token, or the app revoked on the host, both measured on both hosts; GitHub's
   `bad_refresh_token` for an expired one, from its docs), or a 401 on a pair with no refresh token, removes the entry and lists the account as ended; no
   answer keeps it. Revoking the app ends its access tokens within about 2 minutes (measured: 110 s GitLab, 120 s GitHub).
   Reusing a spent refresh token is refused and leaves the new pair working (measured, both hosts). The card then says
   "<account> is signed out" (step 7's one card), with "Sign in again as <account>" and "Use <other> here"
   for another account held. A list refused on Review Lens's own account loads once more from a new pick: the pair gone
   shows that card alone, renewed meanwhile it lists, still kept and refused shows the reason and no card. A renewal's
   pair is
   kept only while its id is still listed: a Sign out, or a newer sign-in as that account, while it was on its
   way wins; another account's changes nothing. Nothing is read before that save, so a keychain that stops answering
   meanwhile loses no renewed pair.
5. **Sign out**, from the account menu ("Reviewing as <account> ▾"): one line, "Sign <account> out of this
   repository", naming the one in use as the menu may list several, whichever sign-in the repository uses, Review Lens's
   own, gh's or glab's. It ends the account here only:
   - **This repository** remembers it is signed out, and as whom (`out` in `account.json`), so neither a restart nor gh or
     glab brings the account back: nothing is asked of the host, and the panel comes back to the list, the branches under the card "You're
     signed out here", with "Sign in as <account>" (at once through the sign-in it had, kept as `via`, or the account's other
     one, which only stands in: `via` stays; a code when none works) and "Use <other> here" for each other account held. A review opened there anyway is signed
     out (step 7). Kept in the repository, it outlives a moved folder and a reset IDE; the same
     folder open in two IDEs is signed out in both, as one folder has one account.
     The file is read first: when it can't be read or written the Sign out stops, nothing changed ("Signing out failed").
   - **Every other repository** keeps the account, an open review as it included. gh and glab stay signed in themselves.
   - **The last one** using Review Lens's sign-in of the account takes that sign-in out of the IDE too: off the list, then
     its entry, so one the keychain wouldn't remove is never used again. A repository on gh's or glab's sign-in never takes Review Lens's out. The list keeps the folders whose calls go through
     each account's own sign-in, whatever `via` says (it standing in for a gh signed out counts); one going through its tool
     again leaves. A folder counts while its own `account.json` names that account, also while you review on its other website (going back finds you signed in); a deleted one doesn't, one that can't be
     checked (its drive not there) does. It stays while any window reviews as the account, opens a review or switches account, whatever is remembered.
     The host still trusts what it gave: the balloon says so, with "Open GitHub settings"
     (`github.com/settings/applications`, `gitlab.com/-/user_settings/applications`).

   The balloon: "Signed out of this repository", "Review Lens no longer uses <account> in <repository>. Your other
   repositories aren't affected.", or for the last one "No other repository uses Review Lens's sign-in for <account>, so it is
   removed from this IDE too. To end Review Lens's access on GitHub, revoke it there." Once the repository is signed out nothing undoes
   it: when the sign-in couldn't be taken out of the IDE, the same balloon says "Review Lens no longer uses <account> in
   <repository>, but its sign-in is still in this IDE: <why>." When the list of accounts can't be read, nobody can tell whether
   it was the last one: nothing is removed, whichever sign-in the repository used, and the balloon says "Review Lens no
   longer uses <account> in <repository>. Nothing else changed: Review Lens couldn't read its list of accounts." An entry the keychain won't remove fails nothing: no row names it.
   It is for the list only: in this repository's review its line is greyed ("exit this review first"), and asked again at
   the click, as a review may have begun or be opening since: "Sign out waits", nothing changed. A sign-in removed while a review
   still goes as it (another version of the IDE sharing the entry, a review opening at that moment) loads that review again as for any other loss, after
   the step under way ends: going on as gh's or glab's same login when its token works, else as a lost sign-in (step 7);
   its ticks wait for that load. A load after a sign-in change that fails itself (a git read that didn't answer, a
   cancellation) says so ("Couldn't load the review again", with the reason and "It loads again when your next step
   ends.") and runs again when your next step ends or the sign-in changes again; until then the review's
   calls pick again and its ticks wait. A sign-in as another account on the same server touches no review and no
   repository of the first. A pick under way when a Sign out (of its repository, or one taking the sign-in out), or a new sign-in as the same account, replaces what it read
   (another window listing, a Start) is made again once it returns, so none is kept or used on that pair after it; a
   review still opening then (a Start, one restored when the editor opens), or loading as the account just switched to,
   picks its account again before it shows, so nothing of it goes out on that pair either; lost then, it says its ticks wait; a
   switch whose pick was made before writes its account and picks again at the next call. An account switch under way
   still reads the old account once for its carry, sending nothing (step 7). Not covered yet, as on `main` with gh
   alone: a review restored after a restart, or a project closed
   meanwhile, picks again and may find another account; an idle window keeps its pick until it lists
   again. The account rule closes both: a repository remembers its account, and a review follows it.
   The row names Review Lens's own account whenever it is the one in use (the repository's account, step 7, or any
   while none is remembered), even when the list fails (so Sign out stays reachable offline); otherwise
   whoever the list was read as, from the list's own read (GitHub's `viewer{login}`,
   GitLab's `currentUser{username}`; no extra call); when the read named nobody or got no answer
   (offline, a 5xx), the remembered account through the tool the pick took. With none of these, no row. One rule decides it for the list and a
   review alike, except a branch's review: it asks the host nothing and posts nothing, so it goes as no account and shows no
   row, even where the list above it had one; Exit first to switch or sign out.
6. **The password store** may ask the OS keychain, which can wait on a prompt nobody answers: every read
   stops after 10 s and says "Your keychain hasn't answered. If a password window is open, enter your Mac password there and
   choose Always Allow if it's offered, then refresh" (off a Mac, "your password"), with no card,
   and is never taken as "not signed in" (that
   would fall back to gh's or glab's account). The repository's remembered account is still asked of gh or glab, by its
   name (glab's token checked to be its), so another account's sign-in that can't be read never stops it; said when they
   don't hold it. On a Mac, a keychain that refuses (Deny on its prompt, or left locked) gives an
   entry with no password, which Review Lens never stores: said the same way, "Your Mac's keychain is locked, or access was denied, so Review Lens can't read your sign-in. Wait a minute, then refresh, and enter your Mac password if it asks"
   (the IDE keeps a refusal for a minute from the last read, measured; Review Lens reads nothing more for that minute, so
   refreshing or ticking doesn't put off the next prompt). On Linux the IDE
   gives the same empty entry when a slow lookup found nothing, so there it counts as nothing stored; Windows keeps
   passwords in the IDE's own encrypted file, with no prompt to refuse. A pair that can't be read before a token is
   renewed is said as that call's failure, not as the account signed out. A review loaded meanwhile sends nothing: a tick
   that waits asks again, as for a lost sign-in (step 7). The host still lists Review Lens under your
   authorised apps; revoke it there to end the token at once.
7. **When the account changes** (the account rule; prototype: "When the account changes"). A click is yours and
   switches; nothing else changes the account in silence. The row names the account (step 5), and a repository remembers
   its account, which every list and review then uses.
   - **A repository remembers its account and a review follows it** (built). The account a repository is first
     listed as is kept in `account.json`, for that server (login as the host spells it, and `via`: which sign-in of it, Review
     Lens, gh or glab) with no click; a file without `via` gets the one in use at its next list. A list read never
     replaces the account, and a file with no entry for origin's server (origin moved) counts as nothing remembered, as does a
     blank one. The remembered login and `via` say whose token is used, so signing in to Review Lens as an account a
     repository uses through gh leaves it on gh. With no token there, the same account's other sign-in stands in (gh or
     glab for Review Lens's own is said, once, in an IDE whose own sign-in of the account ended; one that never held it says nothing, as nothing ended there: the menu's ticked line says it, as it does the other way), and `via` stays, so the first
     is used again once it works; never another account's. With nothing remembered, the
     last signed in here whose sign-in hasn't ended is used, once the first-open question below has nothing to ask. A new sign-in changes no repository's account. When gh can't give the account's token by
     name (gh before 2.40, a `GH_TOKEN`, which `--user` ignores, measured), its plain token is used only once GitHub
     says it is that account's (one `user` read per token); another account's, or one GitHub answers 401, is no token,
     and a check that gets no answer (or one naming no account) is said, with no card, never read as signed out. A gh
     or glab stuck on a keychain prompt couldn't be asked: said the same way, and with an account remembered, or standing in
     for Review Lens's ended sign-in of it, never the card naming it signed out. A renewal after a 401 takes the same rule, unless the host still
     says whose the refused token is (it refused the call: its own words stand) or under 2 s was left to ask (no keychain is blamed). One not installed or too old has no token, like one signed out: the card, on
     every server; both kinds take this one rule.
     With no token for it, the card says "<account> is signed out" (prototype: lostCard), offering a sign-in; a sign-in as another account leaves it
     there, and only the switch moves the repository on. The first list's own pick was made before the file existed:
     writing the file drops it, so the next call picks as the remembered account. An `account.json` that is there but can't be
     read is said ("Couldn't read this repository's account (.git/review-lens/account.json)"), nobody asked and nothing written over it.
     One that can't be written is said by the click that needed it, "Couldn't save this repository's account (.git/review-lens/account.json)": a switch, a Sign
     out, or a sign-in from the signed-out card, which is kept in the IDE all the same. glab holds one account: when its list read names another, the "<account> is
     signed out" card shows, in the account row's place, with "Use <other> here", and nothing is listed as the other; a
     list read naming no account is said, with no card; the account menu names the remembered account "not signed in". A review never lists, so its calls take glab's token only once GitLab's `user` read says it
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
     no Viewed. The switch holds the busy state, from the list too. Once written, the review is the
     new account's even when a sign-in changes meanwhile and its load fails: the row names it, and a Sign out in any window leaves
     its sign-in in the IDE. Picking the same account through its other sign-in, or coming back as the one you signed out as, changes only `via`: no viewed file is queued again, as
     the host knows what that account viewed and one you unticked there would be ticked again; an open review loads again through it. From the menu it is said, "<account> now goes through
     gh here", "Remembered for this repository. Nothing else changes." A list begun before a switch is made again. A sign-in that couldn't be asked (a keychain or a prompt nobody answered) is said in its own words; one that doesn't work is said ("gh has no working
     sign-in for <account>"), never replaced by the other in silence. A list refused (401) on a tool's token loads once more
     when Review Lens holds the account too, and goes on through it. A tick on its way as the old
     account confirms nothing for the new one: an answer counts only for the load that sent it, and a tick still waiting
     its turn never goes out as an account switched from, however many switches follow. The menu lists, one line
     per account and sign-in, the one in use first, Review Lens's own accounts (from its list, never the keychain; an ended one is
     left out) and the accounts gh holds for the server, read from gh's `hosts.yml` (`users:` under
     the server, gh 2.103, measured; `GH_CONFIG_DIR`, else `XDG_CONFIG_HOME/gh`, else `%AppData%/GitHub CLI` on Windows,
     else `~/.config/gh`, as `gh help environment` states; a project inside WSL is asked of its Linux: its home folder and
     variables, never Windows', as its git, gh, glab and ssh run there, measured; not a variable only its `~/.profile` sets, which
     no command the IDE runs there sees, measured), as `gh auth status` checks every account's token online (measured); a missing or unreadable
     file lists none of gh's. glab's account shows once a list read names it. No row is checked up front: that would
     spend every account's token. The "<account> is signed out" card offers "Use <other> here" for each account held
     beside it, the same switch. gh is asked for that account's token by name (`gh auth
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
     Lens's own store holds the account again (gh's file can name a login whose token is dead, so it proves nothing; nor does
     that store in a repository signed out, by another IDE too, or whose `account.json` can't be read, as it never lost the account), and
     offers the exit: "Exit and sign in as <account>", or "Exit and continue as <account>". Only a switch to another account goes on without
     it (a refused one leaves it signed out). In memory only: an IDE restart opens the review afresh. After Exit the list
     comes forward, and the balloon says the review is kept and, from that list's own read, to sign in, or that it can be
     opened; neither when the list couldn't say. Its next Start on the scope it had says "Picked up where you left off". A
     tool that couldn't be asked (a prompt nobody answered) loses nothing: the menu names the account "couldn't check",
     never signed out, and still offers the account's other sign-in, and the review goes on once it answers. One card says "<account> is signed out" at home.
     A review going as it with no account remembered remembers it first, so its next pick asks gh or glab for
     that login by name, never whoever they hold: on gh's token the load learns it from its own Viewed read (GitHub's
     `viewer{login}`, asked in the same call) and picks again by name at once, reading Viewed once more on that pick (once
     per review), so no tick or write goes on the nameless token. Not covered yet: a merge request has no Viewed read, so
     one on glab's token with none remembered (its list named nobody, or the file wasn't written) goes on as whoever glab
     holds. After your own Sign out the repository stays signed out (step 5); a review
     that lost its account shows the card once it exits.
     Signing in as an account loads every open review going as it again, in any window, one signed out of it staying so. A
     review whose account only couldn't be checked, or whose last pick was refused, recovers on a call that finds it
     working, its waiting ticks sent: a thread write, Finish's read, or a tick that waits, which asks once, one ask at a time. A sign-in the browser
     approved as another account says "You signed in as <other>, not <account>", with "Sign in again as <account>" and
     "Use <other> here" (the switch); that other account's sign-in is stored,
     so reviews going as it in other windows load again as for any sign-in.
   - **Connecting a new account** (prototype: "Connect a new account"). From the menu's "Connect a new GitHub account…", at home
     only, never in a review, and from the first open's question; not on a company server, which takes a pasted token. It is a
     screen of its own in the panel, in place of the account row and the list, and names no account you already have until the
     browser approves one. The account signs in beside the others and **nothing switches**: the repository stays on its
     account and sign-in, the same account through gh included, until "Review as <account> here" (the switch above; from the
     question, its answer).
     - "Back" ends a code that waits. A list read meanwhile leaves the screen as it is. A review that begins takes the screen
       away, never the sign-in: its end is said in a balloon ("This review goes on as <account>.").
     - An account Review Lens already holds "was already connected": its sign-in is the new one, nothing else changes. Where
       gh or glab only stood in for its ended sign-in, the repository is back on Review Lens's by itself, and it says so.
     - A code that ran out, was cancelled or failed is said there, with a new one offered.
     - "Remove it", offered only as the account is connected, takes it out of the IDE again, for a browser that approved the
       wrong one: an account no repository uses has no Sign out. One another repository or window uses, or may, stays, and it says so.
     - A pull request opened meanwhile from a balloon ("Review #8 next") takes the screen away, as a review does.
     - From the question, the new account joins its list and the account selected stays selected, with why it was refused.
   - **The right account on first open** (being built). Asked once per repository, only when two accounts are involved,
     nothing is remembered for origin's server and you haven't signed out here. The accounts are counted by login, from
     files alone (`accounts.json`, gh's `hosts.yml`), so no token is used and no keychain or tool is asked to count them;
     one that can't be read counts what the others hold.
     - **Two or more held:** "Which account reviews this repository?" stands in the list's place. While it is unanswered
       nothing is listed, no token is asked for and nothing is written. The account git connects as is selected
       ("git connects here as this account"), else the first; the selection never moves once the card shows. An account
       that can't see the repository leaves the question up with the host's own words ("<account> can't see <repo>:
       <reason>. Pick another account."; any other failure is said as it is).
     - **One held, and git connects as another:** the list loads as the one held, and "Review as <held>?" stands above it,
       with "Sign in as <git's>" and "Review as <held>". Start waits for the answer (a branch's doesn't, as it posts nothing), so nothing is posted under a name you
       didn't choose, and the account isn't remembered until then. A sign-in made on that card is the answer.
     - **One held, git naming it or nobody:** used and remembered, no question, as is one login held both ways (Review
       Lens's own is used).
     - The answer is the switch above: the account's own list read checks it, then it is remembered with its sign-in. Two
       windows or IDEs asking at once: each click is a switch, so the last one stands, and a list made since asks nothing.
       Files you marked viewed before anything was remembered are carried to the answer, as in any switch. The question always
       offers "Connect a new account…"; once an answer was refused the branch list shows below it, as none of the accounts may do. A load
       that fails, or a sign-in whose switch doesn't happen, leaves it standing. With `GH_TOKEN` or `GITHUB_TOKEN` set (a company server's
       `GH_ENTERPRISE_TOKEN`, `GITHUB_ENTERPRISE_TOKEN`) gh gives only that token, so the accounts its file names aren't counted; nor is one
       of a gh before 2.40, whose file has no `users:`: used without a question, as before. Left unanswered, it is asked at the next list. Only a list asks: a review
       restored with nothing remembered goes on as the account it is picked as, which is then remembered.
     - Git's account is the greeting's (step 2 of [Picking the host](#picking-the-host); 2.4 to 3.0 s, measured; exit code 1 and the greeting on
       stderr though it worked, measured), or the user written in an HTTPS URL with no password beside it (a token's user may be any word); one set by
       `credential.<url>.username` isn't read yet. ssh is asked with git's own `GIT_SSH_COMMAND` or `core.sshCommand` when it is plain ssh with
       options; any other command names nobody, as a guess could name another account. A greeting that names a repository (a deploy
       key's), or none in time, names nobody. GitLab's greeting is not read (no GitLab SSH here to measure), so there git
       names nobody.

## Calling GitLab

Calls go over HTTPS as on GitHub (`https://<host>/api/v4/…`, GraphQL at `https://<host>/api/graphql`), signed with
`Authorization: Bearer <token>`. The token is the sign-in's in use (step 7). `glab`'s is `glab config get token --host <host>`
(an OAuth token works as a Bearer one, measured); a call answered 401 on it runs one `glab` call (`glab api --hostname <host>
user`, which renews an expired OAuth token) and reads the token again. No `glab`, or no token: the branch list, with
the sign-in card. The facts below were measured through `glab api`; the ones about `glab` itself apply only to it.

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
- **A GraphQL mutation can answer with an `errors` list and still exit 0**: a non-empty list of its own is a refusal, said with
  its words, as is a top-level error with the mutation null whose `path` is the mutation alone, or starts with `mutation` (refused before it ran,
  measured), or which has only `locations`; any other, one whose `path` goes on below the mutation too, may have landed (README, rule 7).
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
| One review | Pending review, then submit | Draft notes, then one note that publishes them all |
| Approve | Review event `APPROVE` | Separate approve call |
| Request changes | Review event `REQUEST_CHANGES` | `/submit_review requested_changes`, the note's first line |
| Undo a failed post | Delete the pending review | Delete the drafts, unapprove |
| A comment on several lines | `startLine` + `line` | `line_range`, anchored at its last line |
| Suggest a change | ` ```suggestion ` replaces the comment's lines | ` ```suggestion:-<n>+0 `: a plain block replaces only the last line (measured) |

## The flow

Every step not listed here is exactly as in the [README](README.md).

| Step | What happens | git / glab |
|---|---|---|
| List | Open MRs, the ones waiting on you first, [stacks](README.md#stacks) grouped. Four reads run alongside: the MRs with who is asking (`currentUser`), their commits, their counts, and each MR's reviewers (one query with the first three took 4.8 to 6.4 s for 100 MRs; split, 2.9 to 3.6 s each; 0.5 to 0.7 s each for 3 MRs). Only the MRs' own read can fail the list: when the commits read fails the list shows no stacks, when the counts read fails it shows no counts, when the reviewers read fails (a field an older server lacks) nothing waits on you. An MR whose `diffHeadSha` is still null takes its newest commit as its head; with no commit, or when the commits read failed, it isn't listed on that load (nothing to review or stack on yet). Waiting on you: you are among the MR's `reviewers` and your `reviewState` is `UNREVIEWED` (added, or asked again) or `REVIEW_STARTED` (a draft of yours exists); once you publish it is `REVIEWED`, `REQUESTED_CHANGES`, `APPROVED` or `UNAPPROVED`, as GitHub drops a request once you review. From a fork: `sourceProjectId != targetProjectId` (48 of 100 open MRs on `gitlab-org/cli`); its head ref sits in this project (3 of 3) and its threads are placed the same way | GraphQL `project(fullPath){mergeRequests(state:opened, first:100)}` with `iid title description webUrl updatedAt sourceBranch targetBranch diffHeadSha sourceProjectId targetProjectId author{username name}` · `currentUser{username}` with `reviewers{nodes{username mergeRequestInteraction{reviewState}}}` · `commits(first:100){nodes{sha}}` (**newest first**: reversed to GitHub's oldest first) · `diffStatsSummary{additions deletions fileCount}` |
| Detail | Description, stats and the head on GitLab, as the list read them; the pipeline (Checks) | None but the checks' |
| Checks | The pipeline of the MR's latest push, on the README's rule. GitLab may run it on a trial merge of that push (`MERGED_RESULT`), so its commit is then another one (8 of 8 opened were merges of the latest push). `FAILED`, `CANCELED` → *n* failing, *n* its failed or cancelled jobs that must pass, retried ones left out; one that may fail (`allowFailure`) never counts (7 of 20 measured MRs had one), as GitLab passes over it. With no such job listed (a child pipeline's failure, a broken configuration: 4 of 8 failed ones) it is 1 failing · `SUCCESS`, `SKIPPED` → passed, whatever its jobs · any other status (`CREATED`, `WAITING_FOR_RESOURCE`, `PREPARING`, `WAITING_FOR_CALLBACK`, `PENDING`, `RUNNING`, `SCHEDULED`, `CANCELING`, `MANUAL`, one GitLab adds later) → its jobs that must pass and failed, else running · no pipeline → nothing shown. A `mergeRequest` that is null is a failed read | GraphQL `mergeRequest(iid){headPipeline{status jobs(statuses:[FAILED, CANCELED], retried:false){nodes{allowFailure}}}}` (0.4 to 0.7 s; `PipelineStatusEnum`, 13 values) |
| Fetch | The MR's head into a private ref, plus its target branch. GitLab deletes the head ref 14 days after an MR closes (GitLab's docs), so a fetch failing on a closed MR says so | `git fetch --no-tags origin +refs/merge-requests/<iid>/head:refs/review-lens/mr-<iid> +refs/heads/<target>:refs/remotes/origin/<target>`, then as in the README |
| Viewed | A tick is saved locally as in the README, with `unsent` always empty. Folder ticks are the same ticks. Nothing is sent, so "Sending…" never shows | None |
| Threads | Every diff discussion on the MR. GitLab moves a thread's line along with each push, as GitHub does (a thread on line 14 sat on line 17 after 3 lines were added above it); when its line itself changes, the thread stays on the older push. One on the whole file moves the same way, until its file changes. So one whose `position.diffRefs.headSha` isn't the MR's `diffHeadSha` is outdated (none is while GitLab still works that head out, `diffHeadSha` null), and one is placed under its line only when that head is `range.to` and `newLine` is set, outdated or not; the rest are listed, not placed: a thread on a removed line has only `oldLine`, one on the whole file or an image neither ("whole file"). GraphQL's `DiffPosition` has no line range, so a thread on several lines shows at its last line (`startLine` unknown); a suggestion in it says its own lines (`suggestion:-2+0`: two above to that one; `-2` or `+1` alone is taken too, measured). `resolved` folds it. GitLab puts **system notes inside a thread** ("changed this line in version 3 of the diff"): they are left out. A file attached to a comment or a description is written `/uploads/<hash>/<name>`; its link opens `<server>/-/project/<project id>/uploads/<hash>/<name>` (`/<group>/<project>/uploads/…` answers 404, measured), and only what is shown changes, never the text an edit sends | GraphQL `currentUser{username}`, `id mergeRequest(iid){diffHeadSha discussions{nodes{id resolvable resolved resolvedBy{username} notes{nodes{id system url body author{username} userPermissions{adminNote resolveNote} position{oldPath newPath oldLine newLine diffRefs{headSha}}}}}}}`, 100 a page (0.8 to 2.7 s a page), keeping discussions whose first note has a `position`. A `mergeRequest` that is null is a failed read, never "no threads" |
| Resolve | Shown when the discussion is `resolvable` and the first note's `userPermissions.resolveNote` is true. Sent at once | `discussionToggleResolve(input:{id, resolve})`, `id` = the discussion's global id (1.6 to 2.4 s) |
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

- Whether it has any is read from `mergeRequest.diffStats{path}`, every file of the latest push: complete up to 5,494 files (0.6 to 3.1 s, measured). When it is another push's than the
  listed head (`diffHeadSha`), or shorter than `diffStatsSummary.fileCount`, the pill keeps "New commits": a file missing there would hide a push.
  That count itself fell short on 6 of 300 merged MRs and on none of 613 open ones (measured), so a longer list is whole.
- A deleted file has no blob there, and git's id of it is zeros: one you viewed as deleted is unchanged while it stays deleted, and changed once it is back.
- `diffStats` has a renamed file by both its names (measured). The old one is no file outside your review, unless there is a file of that name again.

GraphQL `project.repository.blobs(ref: <diffHeadSha>, paths: [<ticked paths>]){nodes{path oid}}` gives git's own blob
ids (equal to `git ls-tree`, 1.3 s for 3 paths; a path that isn't there is left out). One query takes at most 100 paths
(GitLab's complexity limit is 250, about 2 a path: 120 paths are refused; 100 of 100 came back); more ticks are asked
in further queries. A submodule has no blob either, so one you viewed always counts as changed. It is asked for every moved MR with ticks at once, 30 s at most for all of an MR's queries, and a failed ask is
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

1. Re-read the discussions, as in the README, so a resolved or deleted thread is reported first, and once more as it
   posts when there are replies: a reply opens a resolved thread again unless its draft says otherwise (step 2 below).
2. Read your existing drafts: `projects/<p>/merge_requests/<iid>/draft_notes`. Publishing posts **every** draft you
   have on the MR, including ones written in GitLab's web page. If there are any, the Finish popup says
   so before Submit, in the words GitHub's pending review gets (the slot's `started`).
3. Read the diff versions: `projects/<p>/merge_requests/<iid>/versions`. A new comment can be placed only on a version
   whose `head_commit_sha` is `range.to`: the last commit of a push. When none matches (a scope ending inside a push), the
   comments wait for their scope: Submit says why (the slot's `held`), replies alone still post.
4. Read the newest note id on the MR (`…/notes?sort=desc&order_by=created_at&per_page=1`), kept for a Finish that
   can't tell what posted (below).

**Where a comment goes.** From the matching version: `base_sha`, `start_sha`, `head_sha`. A line the diff adds has
`new_line` only. A line the diff doesn't change needs `old_line` too, its number in the version's `base_sha` file,
worked out from `git diff -M30% <base_sha> <range.to>`, whole, so a renamed file is one file: `old_path` is its name
at `base_sha`. 30% alike is GitLab's own rule (its source, 18.5 and 19; git's is 50%), and the rest of the diff is by
git's defaults whatever the user's config says, as GitLab's is. A wrong old name is worse than a refusal: the draft
gets a `line_code`, publishing answers **500**, posts that comment all the same and leaves its draft, each time again
(measured). Without `old_line`, GitLab takes the draft and then publishing **skips it without a word**: it stays a
draft, and the review posts by halves (measured). A draft on several lines sits on its last line, with
`line_range.start` and `.end`, each with `old_line`/`new_line` as above, `type` `new` for an added line or null, and
`line_code` `<sha1 of the path>_<old>_<new>` (`<old>` 0 in a new file); one across two blocks of the diff is placed
too (measured). A plain ` ```suggestion ` block in such a comment is written `suggestion:-<line - startLine>+0`.
GitLab cuts one over 100 lines above to 100 (`-149` replaced lines 50 to 150, measured), which would leave the first
ones in twice, so such a review is refused before anything is sent (`held`).

**A draft GitLab won't place is refused before anything posts.** Each new comment's create answer carries `line_code`
(a reply or a draft without a position answers null and posts fine, so only new comments are checked). It was null for
exactly the comments publishing then skipped: 8 position shapes measured, 3 skipped (an unchanged line without
`old_line`, twice, and a `head_sha` that is no version's head) and 5 placed (an added line, an unchanged line with
`old_line`, an older version, a line outside the diff, a removed line). Once it was null and the comment posted all
the same (an unchanged line of a renamed file sent with its new name as `old_path`), so null means "not surely".
GitLab itself miscounts below a removed line that reads `-- a…` or `-- b…` (it takes `--- a…` in the diff for a file's
header): an unchanged line there is null with its right `old_line` (measured on SQL). A null `line_code` on a new
comment stops the Finish: the drafts this attempt made are deleted, nothing is published, and the reason says which
comment GitLab couldn't place, to be written on another line or deleted.

**Posting, in order**

| # | Call | Payload |
|---|---|---|
| 1 | One draft per new comment | `POST projects/<p>/merge_requests/<iid>/draft_notes` `{note, position: {position_type: "text", base_sha, start_sha, head_sha, old_path, new_path, new_line, old_line?, line_range?}}` |
| 2 | One draft per thread you reply to, your replies to it joined: GitLab keeps one draft of yours a thread and answers a second 400 (measured), so one you began on GitLab's page there holds the Finish (`held`) | Same endpoint, `{note, in_reply_to_discussion_id}` (the discussion id without its `gid://` prefix), with `resolve_discussion: true` when the thread is resolved now: without it the reply opens the thread again, with it the thread stays resolved (measured). Only from someone who may resolve it (`resolveNote`): GitLab refuses it from anyone else (its source), whose reply opens the thread again |
| 3 | Approve, only for the Approve verdict, and only when `…/approvals` doesn't already say `user_has_approved` (approving twice answers a bare **401**, measured) | `POST …/approve` `{sha: <range.to>}`. GitLab approves only the MR's latest push: any other `sha` answers **409** ("SHA does not match HEAD of source branch"), an older commit every time (measured). So Approve is greyed, with that reason, for a scope ending before the latest push (the slot's `denied`), and a push since loading answers 409 with nothing posted. A refused approval is a 401 as a refused token is, so one read (`GET user`) tells them apart: when it answers, you are still signed in |
| 4 | Publish everything, with the summary | One note, `POST …/notes` `{body}`: `/submit_review reviewed` or `/submit_review requested_changes` on its first line, an empty line, then the summary. GitLab runs the first line and posts the rest as a plain comment, with every draft. On gitlab.com and 18.5.7 alike (`bulk_publish` takes a summary and a state from 19.2 only) |

| Verdict | Approve call | The note's word |
|---|---|---|
| Comment | No | `reviewed` (GitLab adds "left review comments") |
| Approve | Yes | `reviewed` (your state stays `APPROVED`, measured). Not `approve`: it approves whatever was pushed last, with no `sha` to stop it |
| Request changes | No | `requested_changes` (GitLab adds "requested changes") |

An Approve with no summary, no comments and no drafts of yours on GitLab is step 3 alone. A summary with no comments is
step 4 with no drafts: it posts and sets the state (measured). A Comment or Request changes with nothing in it is refused
before Submit, as on GitHub. GitLab's docs: a reviewer who can't request changes gets `reviewed` instead; someone who
isn't a reviewer of the MR gets GitLab's "requested changes" note and no state (measured).

**What the note's answer says.** A summary line that starts with `/` is a GitLab command too and runs (`/title T1` renamed
the MR), as it does in a comment and on GitLab's own page. A command GitLab doesn't know is **posted as text**, and the
drafts are not published (measured): the answer's `body` still starts with `/submit_review`. That note is deleted and
the attempt failed. A command that can't run in the summary
(`/assign` of nobody) stops nothing (4 of 4). After an answer without the command, your drafts are read once: one of this
attempt's still there wasn't posted, though the rest was, so that, and a read that fails, is "can't tell" (below), never
an undo.

**If a step fails**, nothing is left behind:

- Steps 1–2: delete the drafts this attempt created (`DELETE …/draft_notes/<id>`).
- Step 3: same, then say GitLab refused the approval, with its status (the only refusal seen, a repeat approve, was a
  bare 401 with no reason text).
- Step 4: delete the drafts, then unapprove if step 3 ran (`POST …/unapprove`). An approval you gave before stays.

An undo that fails too leaves drafts on GitLab that the next Finish would post again: that is "can't tell".

One thing the undo can't bring back: a reviewer's state turns `REVIEW_STARTED` with their first draft and `UNREVIEWED` once
their last is deleted, so a "requested changes" from before is gone until the next Finish (measured).

A refused call never lands, so its undo is safe. As in the README, nothing is marked sent and the review stays open.
After step 4, drafts get `posted: true` and `verdict` is stored in the same three words as on GitHub (`COMMENT`,
`APPROVE`, `REQUEST_CHANGES`), so the list's "✓ Reviewed · approved" works unchanged.

**A step stopped unanswered** (rule 7). A delete is no undo here: 30 drafts deleted while a publish ran all answered
204 and all 30 posted anyway (measured). So after a stopped call Review Lens never deletes; it proves what posted from
what GitLab holds.

| Stopped at | Then |
|---|---|
| The publish (4), with drafts sent | One read of your drafts: none of this attempt's left = it landed, whole (11 calls cut at 0 to 0.6 s: 6 landed whole, 5 never arrived, none in part). Any left, or no answer: can't tell |
| A create (1–2), or a publish with only a summary | Can't tell: a stopped create still lands, with no id (7 of 7, each seen on the next read), and nothing is sent after it; a stopped publish landed whole every time (30 of 30 at each of 3 stops), and once its drafts were gone their notes were visible (0 of 10 gone without one) |
| Approve (3) | Its drafts were never published, so they are deleted; then unapprove (404 when it didn't land, measured, and as good); the attempt failed. An approve landing after the unapprove leaves the MR approved, the verdict you chose, and the next Finish skips step 3 |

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
| Fixtures | `mr-5.json`, a GitLab review (its key, `!` label and ticks); with a reply and a verdict |
| Cases | `cases/gitlab/`: the list answer (`list-answer.json`), a refusal's words (`refusal.json`), checks, a new comment's draft (`comment-draft.json`: its position, its suggestions' reach). Run only by a GitLab client, as `cases/github/` is |

## Open questions

- **A second account.** Approving an MR you didn't open.
- **A comment on a commit inside a push.** It waits today (`held`). A draft with `commit_id` and that commit as `head_sha`
  was placed and posted on gitlab.com (1 of 1); GitLab then keeps it on the latest push. Not tried on an older server.
- **Older self-managed GitLab.** Drafts open resolvable threads only since 18.6 (!210553).
- **Merge request approval rules** (required approvers, code owners) aren't shown. An approval GitLab accepts but that
  doesn't satisfy a rule still says "approved" in the list.

## Sources

- [Draft Notes API](https://docs.gitlab.com/api/draft_notes): draft positions, `in_reply_to_discussion_id`,
  `resolve_discussion`, `commit_id`
- [Quick actions](https://docs.gitlab.com/user/project/quick_actions/): `/submit_review`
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
