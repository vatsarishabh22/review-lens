package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.host.github.GitHubKind
import io.github.vatsarishabh22.reviewlens.host.gitlab.GitLabKind
import io.github.vatsarishabh22.reviewlens.host.signin.*
import io.github.vatsarishabh22.reviewlens.services.ReviewTargets
import io.github.vatsarishabh22.reviewlens.ui.SignInCard
import io.github.vatsarishabh22.reviewlens.ui.otherSignIn
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files

/** Several accounts per server in one IDE, each repository on its own (spec/gitlab.md, Signing in, steps 3, 5 and 7). */
class KeyRingTest {
    @Test
    fun `the panel is the setup page only while no account was ever this repository's and Review Lens can sign in there`() {
        val place = Place("acme/shop", "GitLab", null); val me = InUse("gitlab.com", "me", null, emptyList(), signedIn = false)
        val first = io.github.vatsarishabh22.reviewlens.services.Listing(emptyList(), branchesOnly = true, "GitLab", signIn = "gitlab.com", place = place)
        val held = HeldAccount("me", listOf("glab"))
        assertEquals("first sign-in=true, with a reason=true, no sign-in there=false, no server=false, ended=false, signed out here=false, asked which=false", mapOf(
            "first sign-in" to first, "with a reason" to first.copy(why = "Update gh"), "no sign-in there" to first.copy(signIn = null), "no server" to first.copy(place = null),
            "ended" to first.copy(inUse = me), "signed out here" to first.copy(signedOut = "me"), "asked which" to first.copy(question = FirstQuestion("gitlab.com", listOf(held), null)),
        ).entries.joinToString { (k, l) -> "$k=${l.settingUp}" })
    }

    private class MapVault(override val forgets: Boolean = false) : Vault {
        val map = java.util.concurrent.ConcurrentHashMap<String, String>(); var reads = 0
        override fun get(key: String): String? { reads++; return map[key] }
        override fun set(key: String, value: String?) { if (value == null) map.remove(key) else map[key] = value }
    }

    private fun repo(host: String = "github.com"): GitClient = GitClient(Files.createTempDirectory("rl-ring").toRealPath()).also { g ->
        for (c in listOf(listOf("git", "init", "-q"), listOf("git", "remote", "add", "origin", "git@$host:me/shop.git"))) check(ProcessBuilder(c).directory(g.root.toFile()).start().waitFor() == 0)
    }

    @Test
    fun `signing in as a second account keeps the first, on each server, the last one first`() {
        val vault = MapVault(); val a = Accounts(vault)
        a.save("github.com", "octo", Tokens("o", "ro")); a.save("github.com", "alex", Tokens("x", "rx")); a.save("gitlab.com", "octo", Tokens("g", "rg"))
        assertEquals(listOf(listOf("alex", "octo"), listOf("octo"), "o", "x", "g"), listOf(a.held("github.com"), a.held("gitlab.com"),
            a.tokens("github.com", "octo")?.access, a.tokens("github.com", "alex")?.access, a.tokens("gitlab.com", "octo")?.access))
        assertEquals("the repository's account, else the last signed in", listOf("octo", "alex", null), listOf("OCTO", null, "work").map { ownAccount("github.com", a, it)?.login })
        a.save("github.com", "Octo", Tokens("o2", "ro2"))
        assertEquals("the same account again: one row, one entry, now first", listOf(listOf("Octo", "alex"), 3), listOf(a.held("github.com"), vault.map.size))
        vault.reads = 0; a.held("github.com")
        assertEquals("a menu never reads the keychain", 0, vault.reads)
    }

    @Test
    fun `an entry the keychain didn't keep is said with its card until a list showed it, never for a store that forgets`() {
        fun said(vault: MapVault): String {
            val a = Accounts(vault); a.save("github.com", "octo", Tokens("o", "ro")); a.save("github.com", "alex", Tokens("x", "rx"))
            vault.map.keys.filter { "octo" in vault.map.getValue(it) }.forEach(vault.map::remove)
            val none = { _: String? -> object : TokenSource { override fun token(timeoutMs: Int): String? = null; override fun renewed(refused: String, timeoutMs: Int): String? = null } }
            return (1..3).joinToString(" then ") { if (it == 3) a.said("github.com", "Octo"); GitHubKind.connect(repo(), "github.com", emptyList(), true, "octo", { ownAccount("github.com", a, "octo") }, none).let { "${it.notice} card=${it.signIn} ${it.account}" } } + ", alex ${a.tokens("github.com", "alex")?.access}, held ${a.held("github.com")}"
        }
        assertEquals("Your keychain didn't keep your sign-in as octo card=github.com octo then Your keychain didn't keep your sign-in as octo card=github.com octo then null card=github.com octo, alex x, held [alex]", said(MapVault()))
        assertEquals("null card=github.com octo then null card=github.com octo then null card=github.com octo, alex x, held [alex]", said(MapVault(forgets = true)))
    }

    @Test
    fun `a renewal refused while a pick reads the entry shows the card alone, never a keychain that didn't keep it`() {
        val map = MapVault(); var reading = {}
        val a = Accounts(object : Vault by map { override fun get(key: String): String? { reading(); return map.get(key) } })
        a.save("github.com", "octo", Tokens("o", "ro")); reading = { reading = {}; a.drop("github.com", "octo") }
        assertEquals(OwnAccount("octo", null), ownAccount("github.com", a, "octo"))
    }

    @Test
    fun `the list is a file of its own, never a token in it, a damaged one is empty`() {
        val file = Files.createTempDirectory("rl-ring").resolve("review-lens/accounts.json"); val rows = AccountRowsFile { file }
        assertEquals("nothing yet", emptyList<KeptAccount>(), rows.read())
        val a = Accounts(MapVault(), rows); a.save("github.com", "octo", Tokens("secret-access", "secret-refresh")); a.usedBy("github.com", "octo", "/r1")
        val kept = rows.read().single()
        assertEquals("github.com octo false [/r1]", "${kept.server} ${kept.login} ${kept.ended} ${kept.folders}")
        assertEquals("no token", false, "secret" in Files.readString(file))
        for (text in listOf("", "{", "[]", """{"accounts":[null,{"id":"1"},{"server":"github.com","login":"x"}]}""")) { Files.writeString(file, text); assertEquals(text, emptyList<KeptAccount>(), rows.read()) }
        a.save("github.com", "octo", Tokens("b", "rb"))
        assertEquals("signed in again", listOf("octo"), a.held("github.com"))
    }

    @Test
    fun `the repository's own sign-in of the account is used, the other stands in, never another account's`() {
        // via x what Review Lens holds x what the tool holds, on both hosts
        val rows = listOf("github.com" to "gh", "gitlab.com" to "glab").flatMap { (server, tool) -> listOf(null, "Review Lens", tool).flatMap { via -> listOf("octo", "alex").flatMap { own -> listOf("octo", "none", "stuck").map { holds ->
            val a = Accounts(MapVault()).also { it.save(server, own, Tokens("own", "r")) }; var asks = 0
            val cli = { login: String? -> object : TokenSource {
                override fun token(timeoutMs: Int): String? { asks++; return when (holds) { "stuck" -> throw CliException("$tool didn't answer in 10 s", timedOut = true); "none" -> null; else -> "tool".takeIf { login == "octo" } } }
                override fun renewed(refused: String, timeoutMs: Int): String? = null } }
            val git = repo(server); val read = { ownAccount(server, a, "octo") }
            val p = if (tool == "gh") GitHubKind.connect(git, server, listOf(Remote("origin", "git@github.com:me/shop.git")), false, "octo", read, cli, via) else GitLabKind.connect(git, server, "octo", read, cli, cli, via)
            "$tool via=$via own=$own $tool=$holds -> ${if (p.host != null) p.via else if (p.signIn != null) "card" else "said"} asks=$asks"
        } } } }
        fun table(t: String) = listOf(
            "via=null own=octo $t=octo -> Review Lens asks=0", "via=null own=octo $t=none -> Review Lens asks=0", "via=null own=octo $t=stuck -> Review Lens asks=0",
            "via=null own=alex $t=octo -> $t asks=1", "via=null own=alex $t=none -> card asks=1", "via=null own=alex $t=stuck -> said asks=1",
            "via=Review Lens own=octo $t=octo -> Review Lens asks=0", "via=Review Lens own=octo $t=none -> Review Lens asks=0", "via=Review Lens own=octo $t=stuck -> Review Lens asks=0",
            "via=Review Lens own=alex $t=octo -> $t asks=1", "via=Review Lens own=alex $t=none -> card asks=1", "via=Review Lens own=alex $t=stuck -> said asks=1",
            "via=$t own=octo $t=octo -> $t asks=1", "via=$t own=octo $t=none -> Review Lens asks=1", "via=$t own=octo $t=stuck -> Review Lens asks=1",
            "via=$t own=alex $t=octo -> $t asks=1", "via=$t own=alex $t=none -> card asks=1", "via=$t own=alex $t=stuck -> said asks=1").map { "$t $it" }
        assertEquals((table("gh") + table("glab")).joinToString("\n"), rows.joinToString("\n"))
    }

    @Test
    fun `the last repository using a sign-in is told from each folder's own file`() {
        val a = Accounts(MapVault()); a.save("github.com", "octo", Tokens("o", "ro")); val here = repo(); val other = repo()
        val gone = repo(); listOf(here, other, gone).forEach { a.usedBy("github.com", "octo", it.root.toString()) }
        gone.root.toFile().deleteRecursively()
        val file = AccountFile(other)
        val rows = listOf<Pair<String, () -> Unit>>("names nobody" to {}, "octo" to { file.remember("github.com", "Octo", "Review Lens") }, "octo, no via yet" to { file.remember("github.com", "octo", null) },
            "gh's octo, Review Lens's standing in" to { file.remember("github.com", "octo", "gh") }, "alex" to { file.remember("github.com", "alex", "Review Lens") }, "signed out there" to { file.signOut("github.com", "octo") },
            "octo again" to { file.remember("github.com", "octo", "Review Lens") },
            "its file can't be read" to { other.gitDir.resolve("review-lens/account.json").toFile().takesReads(false); Unit }, "deleted" to { other.root.toFile().deleteRecursively(); Unit },
            "its drive not there" to { a.usedBy("github.com", "octo", "/Volumes/rl-not-plugged-in/shop") }, "that one on gh again" to { a.usedBy("github.com", null, "/Volumes/rl-not-plugged-in/shop") }).map { (what, act) -> act(); "$what ${ReviewHosts.lastUse(here, "github.com", "octo", a)}" }
        assertEquals("names nobody true, octo false, octo, no via yet false, gh's octo, Review Lens's standing in false, alex true, signed out there true, octo again false, its file can't be read false, deleted true, its drive not there false, that one on gh again true", rows.joinToString(", "))
        assertEquals("not signed in through Review Lens: nothing to take out", false, ReviewHosts.lastUse(here, "github.com", "work", a))
        assertEquals("a repository on gh takes nothing out", false, ReviewHosts.lastUse(repo(), "github.com", "octo", a))
        a.drop("github.com", "octo")
        assertEquals("one whose sign-in ended goes too", true, ReviewHosts.lastUse(here, "github.com", "octo", a))
        a.save("github.com", "octo", Tokens("n", "rn"))
        assertEquals("signing in again keeps who uses it", setOf(here, other, gone).map { it.root.toString() }.toSet(), a.row("github.com", "octo")!!.folders)
    }

    @Test
    fun `a pick made with nobody remembered isn't used once the folder is signed out, by another IDE too`() {
        val git = repo(); val host = GitHubKind.connect(git, "github.com", listOf(Remote("origin", "git@github.com:me/shop.git")), false, null, { null }, { _ -> object : TokenSource { override fun token(timeoutMs: Int) = "tok"; override fun renewed(refused: String, timeoutMs: Int): String? = null } })
        assertEquals(true, ReviewHosts.usable(git, host))
        AccountFile(git).signOut("github.com", "octo")
        assertEquals(false, ReviewHosts.usable(git, host))
    }

    @Test
    fun `a list signed out of its repository shows the card's way back, and signing in from it comes back there`() {
        val git = repo(); AccountFile(git).signOut("github.com", "octo")
        val l = ReviewTargets(git, { Pick(null, signIn = "github.com", signedOut = "octo", server = "github.com") }, held = { _, _, _ -> listOf(HeldAccount("octo", listOf("Review Lens"))) }).list()
        assertEquals("github.com octo null row=null works=false", "${l.signIn} ${l.signedOut} ${l.why} row=${l.row?.login} works=${l.worksAs("octo")}")
        val rows = listOf("alex", "octo").map { ReviewHosts.signedInHere(git, "github.com", it); "$it: ${AccountFile(git).login("github.com")} ${AccountFile(git).via("github.com")}" }
        assertEquals(listOf("alex: null null", "octo: octo Review Lens"), rows)
    }

    private fun parts(c: java.awt.Container): List<java.awt.Component> = c.components.flatMap { listOf(it) + if (it is java.awt.Container) parts(it) else emptyList() }
    private fun buttons(c: java.awt.Container) = parts(c).filterIsInstance<javax.swing.JButton>()

    @Test
    fun `the signed-out card goes back through a sign-in that works, a code only given when none does, and offers each other one`() {
        val asked = mutableListOf<String>()
        fun card() = SignInCard({ false }, { _, _, _ -> }, { asked += "use $it" }, { _, _ -> }, signIn = { null }, onBack = { l, _ -> asked += "back $l" }, onFailed = { _, _ -> })
        val out = card().apply { offer("github.com", null, ReviewUnit.PR, "acme/shop", listOf("alex", "work"), "octo") }
        assertEquals(listOf("Sign in as octo", "Use alex here", "Use work here"), buttons(out).map { it.text })
        assertEquals(true, parts(out).filterIsInstance<javax.swing.text.JTextComponent>().any { it.text == "Review Lens uses no account in acme/shop. Sign in to see its pull requests." })
        buttons(out)[0].doClick(); buttons(out)[2].doClick()
        assertEquals(listOf("back octo", "use work"), asked)
        assertEquals("the lost card: sign in again, or each other account", listOf("Sign in again as octo", "Use alex here"),
            buttons(card().apply { offer("github.com", "octo", ReviewUnit.PR, "acme/shop", listOf("alex")) }).map { it.text })
    }

    private fun source(token: () -> String?) = object : TokenSource { override fun token(timeoutMs: Int) = token(); override fun renewed(refused: String, timeoutMs: Int): String? = null }

    @Test
    fun `a list takes glab's token though it is another account's or not told, so its read names whose, unless Review Lens holds the account`() {
        val rows = listOf(null, "me").flatMap { own -> listOf(OtherAccount("glab", "work", "me"), UncheckedAccount("offline"), CliException("stuck", timedOut = true)).flatMap { e -> listOf(true, false).map { list ->
            val a = Accounts(MapVault()); own?.let { a.save("gitlab.com", it, Tokens("own", "r")) }; val checked = { _: String? -> source { throw e } }
            val p = GitLabKind.connect(repo("gitlab.com"), "gitlab.com", "me", { ownAccount("gitlab.com", a, "me") }, if (list) { _ -> source { "tok" } } else checked, checked, "glab")
            "own=$own ${e.javaClass.simpleName} list=$list -> ${if (p.host != null) p.via else "none"}"
        } } }
        assertEquals(listOf("own=null OtherAccount list=true -> glab", "own=null OtherAccount list=false -> none", "own=null UncheckedAccount list=true -> glab", "own=null UncheckedAccount list=false -> none",
            "own=null CliException list=true -> none", "own=null CliException list=false -> none").joinToString("\n") + "\n" +
            listOf("OtherAccount", "UncheckedAccount", "CliException").joinToString("\n") { "own=me $it list=true -> Review Lens\nown=me $it list=false -> Review Lens" }, rows.joinToString("\n"))
    }

    @Test
    fun `a list refused on a tool's token goes on through Review Lens at once when it holds the account, else shows the card`() {
        fun host(answer: () -> OpenReviews) = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, m, _ -> when (m.name) { "openPullRequests" -> answer(); "getServer" -> "github.com"; "getRepository" -> "me/shop"; "getName" -> "GitHub"; else -> null } } as ReviewHost
        val rows = listOf("Review Lens", "gh").map { from ->
            var picks = 0
            val l = ReviewTargets(repo(), { if (picks++ == 0) Pick(host { throw CliException("Bad credentials", refused = true) }, cli = "gh", remembered = "octo", signIn = "github.com") else Pick(host { OpenReviews(emptyList(), "octo") }, account = "octo", remembered = "octo") },
                { _, _, _ -> }, { _, _, _ -> listOf(HeldAccount("Octo", listOf(from))) }).list()
            "$from holds it: card=${l.signIn} picks=$picks"
        }
        assertEquals(listOf("Review Lens holds it: card=null picks=2", "gh holds it: card=github.com picks=1"), rows)
    }

    @Test
    fun `a list whose tool got stuck after a 401 goes on through Review Lens when it holds the account, else says why`() {
        fun host(answer: () -> OpenReviews, dead: Boolean) = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, m, _ -> when (m.name) { "openPullRequests" -> answer(); "getServer" -> "gitlab.com"; "getRepository" -> "me/shop"; "getName" -> "GitLab"; "getRefused" -> dead; else -> null } } as ReviewHost
        val rows = listOf("Review Lens" to true, "glab" to true, "Review Lens" to false).map { (from, dead) ->
            var picks = 0
            val l = ReviewTargets(repo(), { if (picks++ == 0) Pick(host({ throw CliException("glab didn't answer in 10 s; check for a keychain prompt") }, dead), cli = "glab", remembered = "octo", signIn = "gitlab.com") else Pick(host({ OpenReviews(emptyList(), "octo") }, false), account = "octo", remembered = "octo") },
                { _, _, _ -> }, { _, _, _ -> listOf(HeldAccount("Octo", listOf(from))) }).list()
            "$from picks=$picks branches=${l.branchesOnly} ${l.why}"
        }
        assertEquals(listOf("Review Lens picks=2 branches=false null", "glab picks=1 branches=true glab didn't answer in 10 s; check for a keychain prompt", "Review Lens picks=1 branches=true glab didn't answer in 10 s; check for a keychain prompt"), rows)
    }

    @Test
    fun `a list of accounts that can't be read or written loses nobody, keeps no token, and still gives the card`() {
        val file = Files.createTempDirectory("rl-ring").resolve("accounts.json"); val vault = MapVault(); val a = Accounts(vault, AccountRowsFile { file })
        fun said(act: () -> Any?) = runCatching(act).fold({ "$it" }, { "${it.javaClass.simpleName}: ${it.message}" })
        a.save("github.com", "octo", Tokens("o", "r")); file.toFile().takesReads(false)
        val unread = "CliException: Review Lens couldn't read its list of accounts"
        assertEquals(listOf(unread, unread, unread), listOf(said { a.save("github.com", "work", Tokens("w", "r")) }, said { ownAccount("github.com", a) }, said { ReviewHosts.lastUse(repo(), "github.com", "octo", a) }))
        file.toFile().takesReads(true)
        assertEquals("[octo] 1 entry", "${a.held("github.com")} ${vault.map.size} entry")
        file.parent.toFile().takesWrites(false)
        try {
            assertEquals("CliException: Review Lens couldn't save its list of accounts", said { a.save("github.com", "work", Tokens("w", "r")) })
            assertEquals("no token kept", 1, vault.map.size)
            vault.map.clear()
            assertEquals("octo null", ownAccount("github.com", a, "octo").let { "${it?.login} ${it?.tokens}" })
        } finally { file.parent.toFile().takesWrites(true) }
    }

    @Test
    fun `an old entry the store won't remove fails no sign-in, and a refused renewal ends one though the list can't be written`() {
        val map = MapVault(); var stuck = false; var full = false; val inner = MapRows()
        val rows = object : AccountRows { override fun read() = inner.read(); override fun write(rows: List<KeptAccount>) { if (full) throw CliException("full"); inner.write(rows) } }
        val a = Accounts(object : Vault by map { override fun set(key: String, value: String?) { if (stuck && value == null) error("not removed"); map.set(key, value) } }, rows)
        a.save("github.com", "octo", Tokens("o", "r")); stuck = true; a.save("github.com", "octo", Tokens("n", "rn")); stuck = false
        assertEquals("n", a.tokens("github.com", "octo")?.access)
        full = true
        assertEquals("true null", "${a.endIf(a.row("github.com", "octo")!!, Tokens("n", "rn"))} ${a.tokens("github.com", "octo")}")
    }

    @Test
    fun `a review takes glab's token only checked, and asks it once, a list unchecked`() {
        val (cli, checked) = GitLabKind.clis(Machine.LOCAL, "gitlab.com", "me", list = false); val (listCli, listChecked) = GitLabKind.clis(Machine.LOCAL, "gitlab.com", "me", list = true)
        assertEquals(listOf(true, true, false, true), listOf(cli === checked, cli("me").checkFirst, listCli("me").checkFirst, listChecked("me").checkFirst))
    }

    @Test
    fun `a repository's account that can't be read is said, never asked of gh nor written over`() {
        val git = repo(); AccountFile(git).signOut("github.com", "octo"); val file = git.gitDir.resolve("review-lens/account.json").toFile(); file.takesReads(false)
        ReviewHosts.remember(git, "github.com", "alex", "gh"); ReviewHosts.signedInHere(git, "github.com", "octo")
        val p = ReviewHosts.pickAs(git, "alex")
        assertEquals("null Couldn't read this repository's account (.git/review-lens/account.json) true null", "${p.host} ${p.why} ${p.unanswered} ${p.signIn}")
        file.takesReads(true)
        assertEquals("octo", AccountFile(git).signedOut("github.com"))
    }

    @Test
    fun `Sign out keeps which sign-in it left, for that account alone, and a pick in the menu never settles for the other one`() {
        val f = AccountFile(repo()); f.remember("github.com", "octo", "gh"); f.signOut("github.com", "Octo"); f.signOut("github.com", "octo")
        assertEquals("gh null null null", "${f.leftVia("github.com", "OCTO")} ${f.leftVia("github.com", "alex")} ${f.via("github.com")} ${f.login("github.com")}")
        f.signOut("github.com", "alex"); assertEquals("another's isn't kept", null, f.leftVia("github.com", "alex"))
        val host = GitHubKind.connect(repo(), "github.com", listOf(Remote("origin", "git@github.com:me/shop.git")), false, null, { null }, { _ -> source { "tok" } }).host
        val own = Pick(host, account = "octo"); val gh = Pick(host, cli = "gh")
        assertEquals(listOf("gh has no working sign-in for octo", null, "Review Lens has no working sign-in for octo", null, null),
            listOf(otherSignIn(own, "octo", "gh"), otherSignIn(gh, "octo", "gh"), otherSignIn(gh, "octo", "Review Lens"), otherSignIn(own, "octo", null), otherSignIn(Pick(null), "octo", "gh")))
    }

    @Test
    fun `a Sign out never writes over a file it can't read`() {
        val git = repo(); val f = AccountFile(git); f.remember("github.com", "octo", "gh"); val file = git.gitDir.resolve("review-lens/account.json").toFile(); file.takesReads(false)
        val said = runCatching { f.signOut("github.com", "octo") }.exceptionOrNull()?.message; file.takesReads(true)
        assertEquals("Couldn't read this repository's account (.git/review-lens/account.json) octo gh", "$said ${f.login("github.com")} ${f.via("github.com")}")
    }

    @Test
    fun `an account whose token can't be read again right after is still named, couldn't check, never lost`() {
        val map = MapVault(); var left = 1; val a = Accounts(object : Vault by map { override fun get(key: String): String? = if (left-- > 0) map.get(key) else throw CliException("Your keychain hasn't answered", timedOut = true) })
        a.save("github.com", "octo", Tokens("o", "r"))
        val rows = listOf("octo", null).map { remembered -> left = 1
            val p = GitHubKind.connect(repo(), "github.com", emptyList(), false, remembered, { ownAccount("github.com", a, remembered) }, { _ -> source { null } }).copy(server = "github.com")
            "${p.why} ${p.inUse(emptyList())?.let { "${it.login} signedIn=${it.signedIn} unanswered=${it.unanswered}" }} lost=${ReviewHosts.lostOf(p)?.login}" }
        assertEquals(List(2) { "Your keychain hasn't answered octo signedIn=false unanswered=true lost=null" }, rows)
    }

    @Test
    fun `a sign-in over stays over, blaming no keychain, though its entry can't be removed or the list can't be written`() {
        val map = MapVault(); var stuck = false; var full = false; val inner = MapRows()
        val rows = object : AccountRows { override fun read() = inner.read(); override fun write(rows: List<KeptAccount>) { if (full) throw CliException("full"); inner.write(rows) } }
        val a = Accounts(object : Vault by map { override fun set(key: String, value: String?) { if (stuck && value == null) error("not removed"); map.set(key, value) } }, rows)
        a.save("github.com", "octo", Tokens("o", "r")); full = true; a.drop("github.com", "octo")
        assertEquals("the list full", OwnAccount("octo", null), ownAccount("github.com", a, "octo"))
        full = false; assertEquals("room again", OwnAccount("octo", null), ownAccount("github.com", a, "octo"))
        a.save("github.com", "octo", Tokens("o", "r")); stuck = true
        assertEquals("the store stuck: over at the next read too", "true true null true", "${a.endIf(a.row("github.com", "octo")!!, Tokens("o", "r"))} ${a.row("github.com", "octo")!!.ended} ${ownAccount("github.com", a, "octo")?.tokens} ${a.row("github.com", "octo")!!.ended}")
        assertEquals("a Sign out: off the list, no failure", "true []", "${a.signOut("github.com", "octo")} ${a.held("github.com")}")
    }

    @Test
    fun `a missing entry blames no keychain while the list can't be written, nor again once another pick's list said it`() {
        val map = MapVault(); var full = false; val inner = MapRows()
        val rows = object : AccountRows { override fun read() = inner.read(); override fun write(rows: List<KeptAccount>) { if (full) throw CliException("full"); inner.write(rows) } }
        val a = Accounts(map, rows); a.save("github.com", "octo", Tokens("o", "r")); map.map.clear(); full = true
        assertEquals("the list full: else said at every list", OwnAccount("octo", null), ownAccount("github.com", a, "octo"))

        val gone = MapVault(); var reading = {}
        val b = Accounts(object : Vault by gone { override fun get(key: String): String? { reading(); return gone.get(key) } })
        b.save("github.com", "octo", Tokens("o", "r")); gone.map.clear()
        var first: String? = null
        reading = { reading = {}; first = ownAccount("github.com", b, "octo")?.unkept; b.said("github.com", "octo") }
        assertEquals("said by a pick meanwhile", OwnAccount("octo", null), ownAccount("github.com", b, "octo"))
        assertEquals("Your keychain didn't keep your sign-in as octo", first)
    }

    @Test
    fun `a list the host didn't answer says why itself, the keychain's words only when the tool's token was refused too`() {
        fun host(e: CliException) = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, m, _ -> when (m.name) { "openPullRequests" -> throw e; "getServer" -> "github.com"; "getRepository" -> "me/shop"; "getName" -> "GitHub"; else -> null } } as ReviewHost
        val whys = listOf(CliException("GitHub couldn't be reached"), CliException("Bad credentials", refused = true)).map { e ->
            ReviewTargets(repo(), { Pick(host(e), "Your keychain hasn't answered", cli = "gh", remembered = "octo") }, { _, _, _ -> }, { _, _, _ -> emptyList() }).list().why }
        assertEquals(listOf("GitHub couldn't be reached", "Your keychain hasn't answered"), whys)
    }

    @Test
    fun `a keychain that didn't keep a sign-in is still to be said after a review's pick and a switch that failed`() {
        val vault = MapVault(); val a = Accounts(vault); a.save("github.com", "octo", Tokens("o", "r")); vault.map.clear()
        assertEquals(List(3) { "Your keychain didn't keep your sign-in as octo" }, List(3) { ownAccount("github.com", a, "octo")?.unkept })
    }

    @Test
    fun `glab naming another account still says the keychain didn't keep the repository's, and a pick through gh names gh`() {
        fun host() = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, m, _ -> when (m.name) { "openPullRequests" -> OpenReviews(emptyList(), "alex"); "getServer" -> "gitlab.com"; "getRepository" -> "me/shop"; "getName" -> "GitLab"; else -> null } } as ReviewHost
        fun list(p: Pick) = ReviewTargets(repo("gitlab.com"), { p }, { _, _, _ -> }, { _, _, _ -> emptyList() }).list()
        val l = list(Pick(host(), notice = "gone", cli = "glab", remembered = "octo", signIn = "gitlab.com", standsIn = "octo"))
        val none = list(Pick(null, notice = "gone", signIn = "github.com", account = "octo", remembered = "octo", server = "github.com"))
        assertEquals("gitlab.com gone | gone | gh has no working sign-in for octo", "${l.signIn} ${l.notice} | ${none.refusal("octo")} | ${none.refusal("octo", "gh")}")
        val dead = list(Pick(java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(ReviewHost::class.java)) { _, m, _ -> when (m.name) { "openPullRequests" -> throw CliException("Bad credentials", refused = true); "getServer" -> "github.com"; "getRepository" -> "me/shop"; "getName" -> "GitHub"; else -> null } } as ReviewHost, cli = "gh", remembered = "octo", signIn = "github.com"))
        assertEquals("gh's token refused; no origin to ask about", "gh has no working sign-in for octo | octo isn't signed in to your code host", "${dead.refusal("octo", "gh")} | ${list(Pick(null)).refusal("octo", "gh")}")
        assertEquals("a call with no host says it too", "gone", runCatching { ReviewHosts.forReview(repo(), Pick(null, notice = "gone"), ReviewTarget.forPr(1, "t", "h", "main", unit = ReviewUnit.PR)) }.exceptionOrNull()?.message)
    }

    @Test
    fun `a sign-in picked in the menu that only couldn't be asked is said so, never that it doesn't work`() {
        val a = Accounts(MapVault()).also { it.save("github.com", "octo", Tokens("own", "r")) }; val origin = listOf(Remote("origin", "git@github.com:me/shop.git"))
        fun pick(own: () -> OwnAccount?, via: String, gh: () -> String?) = GitHubKind.connect(repo(), "github.com", origin, false, "octo", own, { _ -> source(gh) }, via)
        val held = { ownAccount("github.com", a, "octo") }; val locked = { throw CliException("Your keychain hasn't answered", timedOut = true) }
        assertEquals(listOf("gh didn't answer in 10 s; check for a keychain prompt", "Couldn't tell which account gh's token is", "gh has no working sign-in for octo", "Your keychain hasn't answered"), listOf(
            otherSignIn(pick(held, "gh") { throw CliException("gh didn't answer in 10 s", timedOut = true) }, "octo", "gh"), otherSignIn(pick(held, "gh") { throw UncheckedAccount("Couldn't tell which account gh's token is") }, "octo", "gh"),
            otherSignIn(pick(held, "gh") { null }, "octo", "gh"), otherSignIn(pick(locked, "Review Lens") { "tok" }, "octo", "Review Lens")))
    }

    @Test
    fun `a list going on through glab's own token says nothing of a check that got no answer`() {
        val p = GitLabKind.connect(repo("gitlab.com"), "gitlab.com", "me", { null }, { _ -> source { "tok" } }, { _ -> source { throw UncheckedAccount("Couldn't tell") } }, "glab")
        assertEquals("glab null", "${p.via} ${p.why}")
    }

    @Test
    fun `a pick that couldn't ask a sign-in says which, so the menu offers the account's other one`() {
        val stuck = { _: String? -> source { throw CliException("gh didn't answer in 10 s", timedOut = true) } }; val unsure = { _: String? -> source { throw UncheckedAccount("Couldn't tell") } }
        val map = MapVault(); var left = 1; val a = Accounts(object : Vault by map { override fun get(key: String): String? = if (left-- > 0) map.get(key) else throw CliException("Your keychain hasn't answered", timedOut = true) })
        a.save("github.com", "octo", Tokens("o", "r"))
        fun who(own: () -> OwnAccount?, cli: (String?) -> TokenSource, remembered: String? = "octo") = GitHubKind.connect(repo(), "github.com", emptyList(), false, remembered, own, cli).copy(server = "github.com").inUse(emptyList()).let { "${it?.login} ${it?.unanswered} ${it?.cli}" }
        assertEquals(listOf("octo true gh", "octo true gh", "octo true gh", "octo true null"), listOf(who({ null }, stuck), who({ null }, unsure), who({ OwnAccount("octo", null) }, stuck, null), who({ ownAccount("github.com", a, "octo") }, stuck)))
    }
}
