<p align="center">
  <img src="../docs/images/logo.png" width="260" alt="Review Lens logo">
</p>

# Review Lens for JetBrains IDEs

Review GitHub pull requests and GitLab merge requests in **IntelliJ IDEA, PyCharm, WebStorm, GoLand** or any other
JetBrains IDE, version **2026.1 or newer**. New to Review Lens? Start with the [main README](../README.md).

<p align="center"><img src="../docs/images/demo.gif" alt="Review Lens in 46 seconds: a stack of PRs shows as one card, your unfinished work is parked, see who else uses the changed function, reply to a thread and resolve it, suggest a fix on two lines, mark files viewed, approve and finish, then the same steps on a GitLab merge request"></p>

<p align="center">▶ <a href="https://youtu.be/7Cfu-zS8M4k"><b>Watch the 2-minute narrated tour</b></a>: every feature, start to finish.</p>

## Install

**Marketplace (recommended):** go to **Settings → Plugins → Marketplace**, search **Review Lens**, and click **Install**.
Or open [Review Lens on JetBrains Marketplace](https://plugins.jetbrains.com/plugin/35225-review-lens) and click **Install to IDE**.

<a href="https://plugins.jetbrains.com/plugin/35225-review-lens"><img src="https://img.shields.io/jetbrains/plugin/v/35225?label=JetBrains%20Marketplace" alt="JetBrains Marketplace version"></a>

<details>
<summary><b>Or from the command line</b> (quit the IDE first)</summary>

| System | Command |
|---|---|
| macOS | `"/Applications/IntelliJ IDEA.app/Contents/MacOS/idea" installPlugins io.github.vatsarishabh22.reviewlens` |
| Windows | `& (Resolve-Path "C:\Program Files\JetBrains\IntelliJ IDEA*\bin\idea64.exe")[-1] installPlugins io.github.vatsarishabh22.reviewlens` |
| Linux | `./bin/idea.sh installPlugins io.github.vatsarishabh22.reviewlens`, from the folder you unpacked the IDE into |
| Toolbox | `idea installPlugins io.github.vatsarishabh22.reviewlens`, after **Toolbox → Settings → Tools → Generate shell scripts** |

For another IDE, swap the launcher: `pycharm`, `webstorm` or `goland` (`pycharm64.exe` on Windows, `pycharm.sh` on
Linux). On macOS, the Toolbox script returns at once and finishes the install a second or two later.

</details>

<details>
<summary><b>Or from a download</b></summary>

Get the zip from the newest [JetBrains release](https://github.com/vatsarishabh22/review-lens/releases?q=JetBrains&expanded=true).
Then go to **Settings → Plugins → ⚙ → Install Plugin from Disk…**, pick the zip, and restart.

</details>

**You'll need** git. Nothing else: you sign in from the Review panel.

## Sign in

Open the **Review** tool window. Its first line says which repository you review. **Sign in with GitHub** or **Sign in
with GitLab** opens your browser and gives you a short code to enter there. If you are already signed in to the
[GitHub CLI](https://cli.github.com/) (`gh` 2.17+) or the [GitLab CLI](https://docs.gitlab.com/cli/) (`glab` 1.12+), the list is
there at once.

![Signing in to GitHub: the short code and the button that opens your browser](../docs/images/sign-in.png)

- **Several accounts:** click **Reviewing as … ▾** to switch, connect another account, or sign out. Each repository
  remembers the account it uses.
- **A company's server:** Review Lens finds out whether it runs GitHub or GitLab, or asks you, then takes an access token
  (scope `repo` on GitHub, `api` on GitLab).
- **A project on both GitHub and GitLab:** you say once where you review. The first line's menu changes it.
- **No remote yet:** pick the website and one of your repositories, or create a new one there and upload your code.
- **Bitbucket, Azure DevOps, Codeberg and Gitea** aren't supported yet: your branches are listed, and a button requests
  your website.

## Use it

**1. Pick a PR.** Open the **Review** tool window, or click **Review PR…** in the toolbar. PRs waiting on you come
first. Each PR says where your review stands: **✓ Reviewed · approved**, **Commented · 3 of 8 viewed**, **Resume · 2
drafts**. Once someone pushes, it says **🔄 2 files changed since your review**, counting only files you viewed that
really changed, so a rebase that changed none of them isn't news.

**Stacked PRs** (each built on the one before) show as one card in build order, headed **Stack of 4 PRs** and **2 of 4
reviewed**. Each PR is reviewed on top of the one under it (**on top of #12**), so you read only its own changes. Review
Lens finds the stack from git history, even when every PR targets main. If the PR under it changed since, it says **#12
changed under it**.

![The PR list](../docs/images/pr-list.png)

**2. Choose what to review.** Review all commits, tick the ones you want, or pick *Since your last review*. Then
click **Start review**. After new commits, *Since your last review* is already picked and the button reads **Review new
commits**.

![PR detail with the commit picker](../docs/images/pr-detail.png)

**3. Your work is parked.** Any uncommitted changes are listed and stashed, then the PR opens read-only.

![The park card](../docs/images/park.png)

**4. Read, tick, comment.** The review bar sits above every file. Everyone's comments sit under the lines
they're on: open conversations in full, resolved ones folded to one line. To comment, hover a changed line, click **+**,
and write; `⌘↩` / `Ctrl+Enter` adds it, `Esc` cancels. To answer an open conversation, click **Reply…**. Comments and
replies stay drafts until you finish.

![GitHub threads under their lines, with a reply pending](../docs/images/review.png)

**See who else uses what changed.** Every function this scope changed gets a chip on its line, such as
**3 places use this · logic changed**. Click it to read each place's code right there, split into **Code** and
**Tests**, and tick each one off once you've checked it. **↗** opens a place in the editor, and `⌥I` / `Alt+I` jumps to
the next place left to check. A removed function that something still calls shows in a strip above line 1. No chip
means nothing outside the PR uses it. Works for Python, Java and Kotlin.

![The impact map: a chip on a changed function, unfolded to the places that use it](../docs/images/impact.png)

**Comment on several lines, or suggest the fix.** Select the lines, then click **+**. **Suggest a change** fills the
box with those lines for you to edit; the author applies your suggestion in one click. Anyone's suggestions
show as removed and added lines.

![A suggested change on two lines](../docs/images/suggestion.png)

**Resolve, edit, delete.** **Resolve** and **Unresolve** on a conversation, and **Edit** and **Delete** on your own
posted comments, go to GitHub or GitLab at once: they don't wait for Finish.

The **Comments** tab, next to Changed files, lists every conversation and draft by file: **All**, **Open**, **Mine**,
**Pending**. Click one to jump to its line. Comments on lines that changed since are listed there too.

![The Comments tab](../docs/images/comments.png)

| Control | Shortcut (macOS / Windows, Linux) | Does |
|---|---|---|
| Scope ▾ | | Switch commits, or check for new ones |
| Next unviewed | `⌥N` / `Alt+N` | Go to the next file you haven't viewed |
| File / Diff | `⌥D` / `Alt+D` | The full file with changes marked, or the diff, side by side or unified (its viewer menu remembers your pick) |
| Viewed | `⌥R` / `Alt+R` | Tick the file, open the next one and close this tab (unless you opened it before the review, or its comment box holds text) |
| Next place to check | `⌥I` / `Alt+I` | Go to the next place the impact map hasn't ticked |

In **Changed files**, a folder's box ticks every file directly in it. On GitHub, ticks are sent as you make them; if GitHub is
slow, the panel says **Sending 2 to GitHub…** until they land.

**5. Finish review.** Click **Finish review** in the Review panel, or wait for Review Lens to offer it once every file
is viewed. Add a summary, pick **Comment**, **Approve** or **Request changes**, and click **Submit to GitHub** (or
**GitLab**): your comments and replies are posted together. If someone resolved or deleted a conversation you replied to meanwhile,
the popup says so first. Comments you started on github.com and didn't submit go out with yours. Nothing to say? Pick
**Mark as reviewed**: nothing is posted, and any drafts are kept. Either way you're back on your branch with your work
restored, on the pull request list, where the PR shows its verdict in green. Click it to **Review again**. In a stack,
the message offers **Review #13 next →**, the next PR you haven't answered.

![Finish review](../docs/images/finish.png)

**6. Or exit partway.** **Exit**, in the Review panel, puts you back on your branch with your work restored, without
finishing. Come back any time: **Resume review** brings back your ticks and drafts, the commits you picked, the summary
you were writing, and the comment you hadn't added yet, in its box.

## On GitLab

Everything above works the same on a merge request:

![A GitLab merge request in review, with a thread under its line](../docs/images/gitlab.png)

Except:

| On GitLab | Why |
|---|---|
| Viewed ticks stay on your computer | GitLab has no way to sync them |
| New comments wait when your scope ends inside a push | GitLab takes comments only on a push's last commit. Review up to the latest push to post them |
| Approve needs the latest push in your scope | GitLab approves only the latest push |
| A fork lists its own merge requests | The parent project's aren't listed from a fork yet. Open a clone of the parent to review them |
| A line starting with a command, such as `/close`, runs it | GitLab reads commands in comments and summaries |

## Troubleshooting

| You see | Do this |
|---|---|
| "Couldn't get pull requests from GitHub · showing branches" | You are signed out or offline. Sign in from the panel, or run `gh auth status`. When GitHub gives a reason (for example "Bad credentials"), the list shows it instead. GitLab reads the same way, with `glab auth status`. |
| "gh didn't answer in 10 s; check for a keychain prompt" | Your keychain may be asking whether `gh` can read its token. Allow it, then try again. |
| "… is signed out" during a review | The account's sign-in ended or was signed out elsewhere. Keep reading: your work is kept on this laptop. Exit, sign in from the list, and start the review again to continue. |
| "Your Mac's keychain is locked, or access was denied…" | Deny was clicked on your Mac's keychain prompt, or the keychain is locked. You are still signed in: wait a minute, refresh, and enter your Mac password if it asks. |
| "Your keychain didn't keep your sign-in as …" | The keychain was locked when you signed in and didn't save it, or on Linux its unlock was cancelled just now. Unlock the keychain and refresh; if the card is still there, sign in again. |
| "Review Lens couldn't read its list of accounts" (or "couldn't save") | `review-lens/accounts.json` in the IDE's config folder can't be read or written: a full disk, or its permissions. Your other accounts stay signed in. Fix that, then refresh, or sign in again. |
| "Couldn't read this repository's account…" (or "Couldn't save") | `.git/review-lens/account.json` can't be read or written: a full disk, or its permissions. Fix that, then refresh or try again. |
| "This review is on *a/b*, but `origin` now names *c/b*" | `origin` was pointed elsewhere mid-review (`gh repo fork --remote` does this). Point it back, or exit the review. |
| "Repository: … ▾" names another repository than yours | Your project is a fork, so the list shows its parent's PRs, or gh's default (`gh repo set-default`). Click the line to list another; the pick is remembered for this project, and "gh's default" forgets it. |
| "Fork not looked up yet" in that menu | GitHub hasn't said yet which repository the fork came from. Refresh the list. |
| "Your proxy asks for a password" or "Your proxy refused the connection" | Set the proxy and its password in the IDE's proxy settings (HTTP Proxy). A shell `HTTPS_PROXY` is used only when it is an `http://` proxy and the IDE names none. |
| "Back on *your-branch*" or "Finished #*N*": "your changes need a hand" | Your parked work conflicted with the branch. It's safe in the stash `review-lens: parked from …`. Resolve it, or run `git stash pop`. |
| "…Your comments are kept as drafts" | GitHub refused the review, and the message gives its reason (for example, a comment on a line that no longer exists). Fix that comment and finish again. Nothing was lost. |
| "Your last Finish stopped: …" in Finish review | It was cut off halfway, by the network or a closed IDE. Click **Send again**: what already posted isn't posted twice. |
| "GitLab refused the approval (401). Your comments are kept as drafts." | GitLab doesn't let you approve this merge request: its approval rules, or it is already merged. Pick **Comment** to post without approving. |
| "*Website* isn't supported yet" | Review Lens works with GitHub and GitLab today. Your branches are still listed. |
| "You have a review in progress on GitHub…" in Finish review | Your unsubmitted review on github.com takes new comments only at the PR's latest push. Pick **All commits** in Scope ▾, or submit that review on GitHub first. |
| "GitHub takes a comment on several lines only inside one block of the diff" | Select lines within one changed block (the changed lines and the 3 around them), or comment on one line. |
| "Impact not available for *language* in this IDE" | The impact map reads Python, Java and Kotlin, where the IDE has that language (Python in PyCharm, or IntelliJ IDEA with the Python plugin). |
| The chip says **Many places** | The search took too long to list them. **Open Find Usages** shows them all. |
| Typing in a file does nothing | PR files are read-only during a review. Exit review to edit your own branch. |

Shortcuts can be changed in **Settings → Keymap** (search "Review Lens"). Developing the plugin? See
[CONTRIBUTING.md](CONTRIBUTING.md).
