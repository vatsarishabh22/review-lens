package io.github.vatsarishabh22.reviewlens

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.ActionLink
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.ui.AccountRow
import io.github.vatsarishabh22.reviewlens.ui.ConnectScreen
import java.awt.Component
import java.awt.Container
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.text.JTextComponent

/** "Connect a new account" (spec/gitlab.md, Signing in, step 7): what it says at each end, and that nothing switches by itself. */
class ConnectScreenTest : BasePlatformTestCase() {
    private val heard = CopyOnWriteArrayList<String>()
    private val gone = AtomicBoolean()
    private var release = CountDownLatch(1)
    private var here: InUse? = InUse("github.com", "me", "gh", listOf(HeldAccount("me", listOf("gh")), HeldAccount("alex", listOf("Review Lens"))))

    private val events = object : ConnectScreen.Events {
        override fun stored(server: String, login: String, title: String, shown: Boolean) { heard += "stored $login shown=$shown [$title]" }
        override fun heard(server: String, login: String) { heard += "heard $login on ${if (ApplicationManager.getApplication().isDispatchThread) "EDT" else "pool"}" }
        override fun failed(title: String, text: String) { heard += "failed [$title | $text]" }
        override fun use(login: String) { heard += "use $login" }
        override fun remove(server: String, login: String) { heard += "remove $login" }
        override fun close() { heard += "close" }
    }

    /** A host that ends with [end] once [release]d; Back is seen only when [polite], as an approval may land at that moment. */
    private inner class Fake(val end: () -> SignInEnd, override val hostName: String = "GitHub", val polite: Boolean = true, val code: () -> DeviceCode = { DeviceCode("AB12-CD34", "https://github.com/login/device", "dev", 5, 899) }) : SignIn {
        override val scope = if (hostName == "GitLab") "api" else "repo read:org"
        override val picksAccount = hostName != "GitLab"
        override fun code() = code.invoke()
        override fun await(code: DeviceCode, stopped: () -> Boolean): SignInEnd {
            while (!release.await(20, java.util.concurrent.TimeUnit.MILLISECONDS)) if (polite && stopped()) return SignInEnd.Stopped
            return end()
        }
    }

    private fun screen(fake: Fake, unit: ReviewUnit = ReviewUnit.PR) = ConnectScreen({ gone.get() }, { here }, events, { fake }, { listOf("alex") }, { heard += "browse $it" }).also { it.open("github.com", unit) }

    private fun parts(c: Container): List<Component> = c.components.flatMap { listOf(it) + if (it is Container) parts(it) else emptyList() }
    private fun ConnectScreen.words() = parts(this).mapNotNull { when (it) { is JTextComponent -> it.text; is AbstractButton -> "[${it.text}]"; is JLabel -> it.text; else -> null } }.filter { it.isNotEmpty() }
    private fun ConnectScreen.click(text: String) = parts(this).first { it is AbstractButton && it.text == text }.let { (it as AbstractButton).doClick() }
    private fun until(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ok() && System.currentTimeMillis() < end) { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue(); Thread.sleep(5) }
        assertTrue(what, ok())
    }
    private fun ConnectScreen.until(text: String) = until("\"$text\" in ${words()}") { words().any { text in it } }
    private fun signedIn(login: String) = { SignInEnd.SignedIn(login) }

    override fun tearDown() { release.countDown(); super.tearDown() }

    fun `test the code screen names no account you have, copies the code and moves on as you open the page`() {
        val s = screen(Fake(signedIn("office"))); s.until("AB12-CD34")
        val before = s.words(); s.click("Open github.com/login/device"); val after = s.words()
        assertFalse("$before", (before + after).any { "me" == it || "alex" in it })
        assertEquals("AB12-CD34", com.intellij.openapi.ide.CopyPasteManager.getInstance().getContents<String>(java.awt.datatransfer.DataFlavor.stringFlavor))
        assertTrue("$before", "Review Lens asks for the repo and read:org scopes: to list PRs and post your review and sync Viewed. The token is kept in your IDE's password store." in before)
        assertTrue("$before", "Your new account appears here" in before && "Your code is copied" in before)
        assertTrue("$after", "Waiting for your approval…" in after && "[Open github.com again]" in after)
        assertEquals(listOf("browse https://github.com/login/device"), heard.toList()); s.stop()
    }

    fun `test each way it ends says so, and none asks for a switch by itself`() {
        fun end(fake: Fake, says: String): String { release = CountDownLatch(1); heard.clear(); val s = screen(fake); if (says != "Can't reach") s.until("AB12-CD34"); release.countDown(); s.until(says); return (s.words() + heard).joinToString(" / ") }
        assertEquals("""
            office is connected / This repository is still reviewed as / me / [Review as office here] / [Done] / Not the account you meant? / [Remove it] / stored office shown=true [Signed in to GitHub as office]
            me is connected / This repository still uses gh's sign-in of it / [Use the new sign-in here] / [Done] / Not the account you meant? / [Remove it] / stored me shown=true [Signed in to GitHub as me]
            [Back] / Alex was already connected / Nothing changed. For a different one, choose Use a different account on github.com. / [Get a new code] / stored Alex shown=true [Signed in to GitHub as Alex]
            [Back] / The code ran out / Nobody approved it on github.com in 15 minutes. A new code starts the sign-in again. / [Get a new code]
            [Back] / Sign-in was cancelled on GitHub / Cancel was pressed on github.com, so Review Lens got no token. / [Sign in again]
            [Back] / Couldn't sign in to GitHub / GitHub didn't say who signed in (502), so nothing was kept. Approving again takes a new code. / [Try again]
            [Back] / Couldn't sign in to GitHub / Can't reach github.com, so nothing was kept. Approving again takes a new code. / [Try again]
        """.trimIndent(), listOf(
            end(Fake(signedIn("office")), "is connected"), end(Fake(signedIn("me")), "is connected"), end(Fake(signedIn("Alex")), "already connected"),
            end(Fake({ SignInEnd.Expired }), "ran out"), end(Fake({ SignInEnd.Denied }), "cancelled"), end(Fake({ throw CliException("GitHub didn't say who signed in (502)") }), "502"),
            end(Fake(signedIn("x"), code = { throw CliException("Can't reach github.com") }), "Can't reach")).joinToString("\n"))
    }

    fun `test while the first open still asks, the new account is offered for it and nobody is named`() {
        here = null; val s = screen(Fake(signedIn("office"))); s.until("AB12"); release.countDown(); s.until("is connected")
        assertEquals("office is connected / You can now choose it for this repository. / [Review as office here] / [Done] / Not the account you meant? / [Remove it]", s.words().joinToString(" / "))
        heard.clear(); s.click("Review as office here"); s.click("Done"); s.click("Remove it"); assertEquals(listOf("use office", "close", "remove office"), heard.toList())
    }

    fun `test the account Review Lens reviews here as is already connected, though its list couldn't be read`() {
        here = InUse("github.com", "me", null, emptyList()); val s = screen(Fake(signedIn("Me"))); s.until("AB12"); release.countDown(); s.until("Me was already connected")
        assertFalse("${s.words()}", s.words().any { "null" in it })
    }

    fun `test where gh only stood in for the sign-in that ended, the repository is said to be back on Review Lens's`() {
        here = here!!.copy(handover = true); val s = screen(Fake(signedIn("me"))); s.until("AB12"); release.countDown(); s.until("is connected")
        assertEquals("me is connected / This repository uses Review Lens's sign-in again. / [Done]", s.words().joinToString(" / "))
    }

    fun `test 'Remove it' stays in sight in a narrow panel`() {
        val s = screen(Fake(signedIn("office"))); s.until("AB12"); release.countDown(); s.until("is connected"); s.setSize(230, 700); repeat(4) { layOut(s); PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
        val link = parts(s).first { it is ActionLink && it.text == "Remove it" }
        assertTrue("${link.bounds} in ${link.parent.size}", link.y + link.height <= link.parent.height && link.x + link.width <= link.parent.width)
    }

    fun `test Back ends the code, but an approval that landed with it is still said`() {
        val s = screen(Fake(signedIn("office"))); s.until("AB12"); s.click("Back"); Thread.sleep(100); release.countDown()
        until("closed") { "close" in heard }; repeat(20) { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue(); Thread.sleep(5) }
        assertEquals(listOf("close"), heard.toList())
        heard.clear(); release = CountDownLatch(1); val late = screen(Fake(signedIn("office"), polite = false)); late.until("AB12"); late.click("Back"); release.countDown()
        until("said") { heard.size == 2 }; assertEquals(listOf("close", "stored office shown=false [Signed in to GitHub as office]"), heard.toList())
    }

    fun `test a review taking the screen away never ends the sign-in, a failure then said, a code that ran out not`() {
        fun left(fake: Fake): List<String> { heard.clear(); release = CountDownLatch(1); val s = screen(fake); s.until("AB12"); s.leave(); release.countDown(); val end = System.currentTimeMillis() + 400
            while (System.currentTimeMillis() < end) { PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue(); Thread.sleep(5) }; return heard.toList() }
        assertEquals(listOf(listOf("stored office shown=false [Signed in to GitHub as office]"), listOf("failed [Couldn't sign in to GitHub | No answer, so nothing was kept.]"), emptyList()),
            listOf(left(Fake(signedIn("office"))), left(Fake({ throw CliException("No answer") })), left(Fake({ SignInEnd.Expired }))))
    }

    fun `test with the window closed the other windows hear it, off the UI thread`() {
        val s = screen(Fake(signedIn("office"))); s.until("AB12"); gone.set(true); release.countDown(); until("heard") { heard.isNotEmpty() }
        assertEquals(listOf("heard office on pool"), heard.toList())
    }

    fun `test GitLab's page takes the browser's own account, and asks for api`() {
        val s = screen(Fake(signedIn("x"), "GitLab", code = { DeviceCode("AB12", "https://gitlab.com/oauth/device", "dev", 5, 300) }), ReviewUnit.MR); s.until("AB12")
        assertTrue("${s.words()}", s.words().containsAll(listOf("New GitLab account", "It works for 5 minutes.", "gitlab.com connects the account you're signed in to there, so switch to the new one first.",
            "Review Lens asks for the api scope: to list MRs and post your review. The token is kept in your IDE's password store.")) && s.words().none { "GitHub" in it }); s.stop()
    }

    fun `test the code box never cuts the code in a narrow panel`() {
        val s = screen(Fake(signedIn("x"))); s.until("AB12-CD34")
        for (w in listOf(210, 420)) { s.setSize(w, 700); repeat(4) { layOut(s); PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue() }
            val code = parts(s).filterIsInstance<JLabel>().single { it.text == "AB12-CD34" }; assertTrue("$w: ${code.width} of ${code.preferredSize.width}", code.width >= code.preferredSize.width) }
        s.stop()
    }
    /** Measured afresh, as a window on screen does after a revalidate: one never shown keeps its box layouts' first sizes. */
    private fun layOut(c: Container) { (c.layout as? java.awt.LayoutManager2)?.invalidateLayout(c); c.doLayout(); c.components.forEach { if (it is Container) layOut(it) } }

    fun `test the menu offers a new account at home, above Sign out, never in a signed-out review nor where none can be connected`() {
        val now = here!!
        fun items(lost: Boolean, host: String?) = AccountRow.menuItems(now, lost, connects = host).map { it.text }.filter { "Connect" in it || "out of" in it || "Exit" in it }
        assertEquals(listOf(listOf("+ Connect a new GitHub account…", "Sign me out of this repository"), listOf("Sign me out of this repository"), listOf("Exit and sign in as me")), listOf(items(false, "GitHub"), items(false, null), items(true, "GitHub")))
    }
}
