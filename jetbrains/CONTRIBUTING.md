# Developing Review Lens for JetBrains IDEs

The plugin is Kotlin on the IntelliJ Platform. It's built with the IntelliJ Platform Gradle Plugin and runs in every
JetBrains IDE 2026.1 or newer.

## Setup

Requires JDK 21 or newer. A JetBrains IDE's bundled runtime works too.

```bash
cd jetbrains
./gradlew test buildPlugin     # unit tests and real-git tests, then the plugin zip in build/distributions/
./gradlew runIde               # a sandbox IDE with the plugin installed
./gradlew verifyPlugin         # JetBrains' Plugin Verifier against the IDEs listed in verifyIdes
```

- **Which IDE it builds against:** IntelliJ IDEA Ultimate `platformVersion` (Java and Kotlin bundled) plus the
  `PythonCore` plugin `pythonCoreVersion`, both downloaded once and cached, so the impact map compiles for all three
  languages. Each language is an optional dependency (`impact-python.xml`, `impact-java.xml`, `impact-kotlin.xml`):
  an IDE without one simply skips it. `supportsKotlinPluginMode` stays in the main `plugin.xml`, the only place the
  platform reads it.
- **The verifier's IDEs:** `verifyIdes` in `gradle.properties` (`code:version`, comma-separated). CI runs one job per
  entry. `-PverifyIdes=IU:2026.2.3` checks a single IDE.
- **Screenshots and UI driving:** `./gradlew runIdeForUiTests --args=<repo>` starts the sandbox with JetBrains' Robot
  Server on port 8082. It runs the IDE at `platformPath` when installed, else downloads `pycharmVersion`.
- **Open it in an IDE:** open the `jetbrains/` folder in IntelliJ IDEA as a Gradle project.

Try reviews on a throwaway clone, never on a working copy you care about.

## Code

`src/main/kotlin/io/github/vatsarishabh22/reviewlens/`, one package per layer. A layer uses only the ones below it:

```
ui ─▶ services ─▶ host ─▶ core        host/github, host/gitlab ─▶ host/signin ─▶ host/http ─▶ core   (only ReviewHosts imports host/<name>/)
          └─────▶ impact ─▶ core       core uses no IntelliJ but its process runner, logger and the platform's Gson
```

| Layer (package) | Files | Owns |
|---|---|---|
| **Core** `core/` (mirrors `spec/`) | `ReviewHost` | The code host contract every host implements (the server and repository every call names, the same account on another repository, list, head ref, a stacked review's own file count, the files you viewed that changed since) and the groups a host has or leaves null: `threads` (`ThreadSync`), `finish` (`FinishSync`: slot, one-call Finish), `checks` (`ChecksSource`), `viewed` (`ViewedSync`); its neutral types (`PullRequest`, `ViewedState`, `Checks`) |
| | `HostKind`, `TokenSource` | One kind of host (GitHub, GitLab): which servers it claims, how it connects a checkout (`Pick`), and what only it has, each with a default (its sign-in app, how a company's server shows it is this kind (`ServerSign`) and takes a pasted token (`PersonalTokens`), its names for SSH, how git names an account there, how its tokens start); where an account's token comes from and what replaces one the server refused (gh's, glab's or Review Lens's own sign-in) |
| | `ProjectFile` | The one way `website.json`, `account.json`, `listed.json` and `stacks.json` are read and written: one change at a time, each from what the file holds then. Each has one owner below, which says what it means and what to do when it can't be read |
| | `WebsiteChoice` | Which website a project on two is reviewed on. `website.json` |
| | `Unlinked`, `RepositoryFinder`, `NewPage`, `FirstUpload` | A project with no remote: how far connecting it has come, what an account can find on a server for it, that server's page for a new repository (`HostKind.newRepository`), and what stands before the first upload to it; each kind of host has its own finder, which its `connect` gives when there are no remotes |
| | `ServerRuns` | What a company's own server runs, as the setup page shows or asks it, and the token it takes |
| | `AccountFile` | The account this checkout uses on each server, through which sign-in, or that you signed out here. `account.json` |
| | `FirstOpen` | The question a repository's first open asks: which account reviews it (`firstQuestion`) |
| | `ReviewLifecycle` | Park → check out `review/<key>` → exit and restore. `active.json` |
| | `ReviewMeta` | One PR's state, `<key>.json`: range, scope label, viewed blobs, unsent ticks, drafts, the comment and summary being typed, impact ticks; the viewed merge |
| | `Unsettled` | A Finish not known to have reached the host, and how a read of it settles each comment ([spec](../spec/README.md#an-unsettled-finish)) |
| | `ReviewScope` | Commit pick → `ScopeRange(from, to)` and its label; state keys |
| | `ReviewComments`, `Remarks` | Drafts, the outbox Finish posts, suggestion blocks; the Comments tab's rows and filters |
| | `GitClient`, `Cli`, `GitParsers`, `GitRemotes` | Thin `git` wrapper and its output parsers; remotes and the repository path in a URL |
| | `ReviewThreads`, `Stacks`, `StackStore`, `ListedPick` | Threads as the host gives them; a PR's stack and where it is kept; a fork's pick of the listed repository on each server |
| **Host** `host/` | `ReviewHosts` | Picks `origin`'s host ([spec/gitlab.md](../spec/gitlab.md)) from the registered `HostKind`s: the only file that imports a host's package |
| | `GitAccount` | Whom git connects to origin as: the SSH greeting, or the user in an HTTPS URL |
| | `http/HostHttp` | The HTTPS transport every host shares: one bounded `send` (the JDK client, which never re-sends a write), every failure never sent, refused or may have landed, one re-send on a 401 with the `TokenSource`'s replacement, the IDE's proxy (else the shell's) and certificates. A host's own headers and refusal words are its `HostDialect` |
| | `http/SignedOutCall` | A server asked what it is, naming no account, on a client without the IDE's proxy password (the JDK drops a 401 with no challenge when it has one) |
| | `github/GitHubKind`, `github/GitHubClient`, `github/GitHubApi`, `github/GitHubWire` | GitHub's host: how it connects (gh's token, gh's repository, a fork's switch), its calls, its GraphQL rules on `HostHttp`, its Finish rules (`GitHubSlot`), and its GraphQL and parsers |
| | `gitlab/GitLabKind`, `gitlab/GitLabClient`, `gitlab/GitLabApi`, `gitlab/GitLabWire`, `gitlab/GitLabFinish` | GitLab's host, the same four parts ([spec/gitlab.md](../spec/gitlab.md)): how it connects (glab's token), its calls, what in an answer is a refusal and what may have landed, its queries, bodies and parsers; and its Finish, several calls that are undone together |
| | `signin/DeviceFlow`, `signin/Accounts`, `signin/SignedInToken`, `signin/AccountChoice` | Review Lens's own sign-in ([spec/gitlab.md](../spec/gitlab.md), Signing in): the device code flow; this IDE's accounts, several per server, their list in a file and each token pair in the password store; one renewal at a time; the one choice of account for every kind of host |
| | `UnsupportedWebsites` | The public websites known by name that no kind works with yet (Bitbucket, Azure DevOps, Codeberg, Gitea), and the page that asks for one; a new host's kind is asked first, then its line here goes |
| | `signin/ServerKinds`, `signin/PastedSignIn` | What each company server runs, as it or you said, for every project (`servers.json` in the IDE's config folder, never a token); a pasted token's sign-in, checked by its server before it is kept |
| **Services** `services/` | `ReviewSession` | Fetch a target (a PR via the host's head ref, or a branch), start or re-scope a review |
| | `ReviewService` | Project service: the review in progress, its changed files, ticks and badges |
| | `HostViewed` | The host's Viewed checkboxes: folded in at load, each tick sent, failures queued |
| | `HostThreads` | The host's threads and slot, and the writes that can't wait for Finish: edit, delete, resolve |
| | `ReviewDrafts` | Draft comments and the summary, posted as one review |
| | `ReviewBlame` | Which in-scope commit last changed the caret's line, cached per scope range |
| | `ReviewTargets` | What the panel lists: open PRs from the host, or remote branches without one |
| | `ImpactService` | Project service: the impact map for the review in progress, and its ticks |
| | `Balloons` | `notify` and `refusedBusy`: the plugin's balloons |
| **Impact map** `impact/` ([spec/impact.md](../spec/impact.md)) | `ImpactLanguage`, `PythonImpact`, `JavaImpact`, `KotlinImpact` | One extension per language: what a function is, its header, its name |
| | `FunctionScanner`, `ChangedFunctions`, `ImpactSearch`, `CodeFiles` | Changed functions in the scope, the places that use them, which files are code |
| **UI** `ui/` | `ReviewFlow` | Glue: background tasks, begin and exit, open file, diff (balloons are `Balloons`, in Services) |
| | `ReviewPanel`, `RepositoryLine` (the first line and its menu, a part for each choice), `SetupPage` with `Steps`, `WebsiteCard`, `ServerCard`, `TokenCard`, `WhereCard` and `RepositoryCard` (a project's first minute), `UploadCards` (before a first upload) with `IdeGit` (the IDE's own windows for each step), `AccountRow`, `ConnectScreen`, `SignInRun` (one sign-in, for either screen), `PrListView`, `PrDetailView`, `ChangedFilesView` | The Review tool window |
| | `ReviewBanner`, `FinishReviewPopup`, `CommentInlays`, `ImpactChip`, `ImpactInlays`, `ReviewGutter`, `PrDescription`, `StackCard`, `ReviewDiffEditor` | The review bar, Finish popup, inline comments, impact chips and peeks, gutter marks, PR description |
| | `TreeBadges`, `InlineBlame`, `ReviewStatusWidget`, `ReadOnlyGuard`, `ReviewActions`, `ReviewPrAction`, `ReviewStartup`, `UnopenedReview` | Other platform surfaces |
| | `ReviewUi` | `ReviewColors`, the **single colour source** (lazy `JBColor`s, so theme switches need no code), and shared widgets |

Principles the code follows:
- **One owner per concern.** A rule lives in one place, and everything else asks that owner.
- **One way to ask the operating system.** IntelliJ's `OS`, only as a parameter's default (`os: OS = OS.CURRENT`), so a
  test on any system can ask for another's answer. What the platform already does per system stays its own: running a
  command (`runCli`), the login shell's environment (`EnvironmentUtil`), passwords (`PasswordSafe`), key names
  (`keyHint`). A path of the IDE's meets git's in `GitClient.within` alone. `LayersTest` and `WindowsPathTest` check it; CI runs the tests on
  Linux and Windows.
- **A project's computer is asked, never assumed.** A project inside WSL is opened from Windows but lives on a Linux, whose
  git, gh, glab and ssh the IDE runs for it. Their home folder and variables come from that computer: `Machine`
  (`git.machine`), never `user.home` or `EnvironmentUtil` (`LayersTest`). What the IDE does itself stays its own: Review
  Lens's sign-ins, the proxy. `WslTest` runs in a real WSL on CI.
- **An interface only where a second implementation is planned:** `ReviewHost`, `HostKind`, `HostDialect` (GitLab,
  0.2.0), `TokenSource` (gh's, glab's, Review Lens's own) and `ImpactLanguage` (one per language). Each layer
  imports only the layers below it, and only `ReviewHosts` imports a host's package; `LayersTest` fails otherwise.
- **Shared code names no host.** What only GitHub or GitLab has (a word, an address, a setting) stays in its own package,
  behind an optional member of `HostKind` when shared code needs it, so a new host is a package of its own and a line in
  `ReviewHosts.kinds`; `LayersTest` lets no line in.
- **A host does all it promises.** A group it doesn't have (`threads`, `finish`, `checks`, `viewed`) is null, never a
  method that throws "not built yet": the services read it as not read (so your posted drafts keep showing), never as a failed read.
  A service never opens UI: it calls an action by its id (`ReviewLens.FinishReview`).
- **Views only draw.** What a list shows and what a popup says are plain functions with tests (`remarks`, `finishWords`).
- **Stable platform APIs only.** The JetBrains review toolkit (`collaboration-tools`) is experimental, so it isn't
  used.

## Tests

Plain JUnit 4, plus the IntelliJ Platform test framework (`BasePlatformTestCase`, and the Java fixture via
`testFramework(Plugin.Java)`) where a test needs real Python, Java or Kotlin code, or a real project's services and EDT
(`LostRaceTest`'s races between loads, ticks and writes). Git behaviour is tested against real
temporary repositories, not mocks; hosts against fakes of `ReviewHost`. `SpecFixturesTest` loads every file in
`../spec/fixtures` through the real readers, and `SpecCasesTest` runs every case in `../spec/cases` through the real
functions.

## Releasing

Tag `jetbrains-v<version>`. See [Releasing](../CONTRIBUTING.md#releasing). The first JetBrains Marketplace upload is
done by hand. After that, a tag publishes on its own once the secrets are set.
