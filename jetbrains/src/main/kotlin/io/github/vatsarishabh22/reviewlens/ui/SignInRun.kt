package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import io.github.vatsarishabh22.reviewlens.core.*
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.Timer

/**
 * One sign-in, from asking for its code to its end (spec/gitlab.md, Signing in, steps 1 and 2), the same for every screen
 * that shows one ([on]). It waits on its own thread and claims no review's busy state: only [cancel] and the IDE closing
 * stop it. A screen that moves on ([hide]) doesn't, and is still told how it ended.
 */
class SignInRun(private val flow: SignIn, private val gone: () -> Boolean, private val on: Screen) {
    /** What a sign-in asks of the screen showing it; all on EDT but [heard]. */
    interface Screen {
        /** Shows [code]; never called once the screen moved on, as nobody could approve it. */
        fun code(code: DeviceCode)
        /** Signed in as [login] and stored, though it was cancelled as the browser approved it: [shown] while the screen still shows it. */
        fun signedIn(login: String, shown: Boolean)
        /** Ended with nothing kept, still shown: what happened, [why], and the button that asks for a new code. */
        fun ended(title: String, why: String, again: String)
        /** Failed with the screen moved on: a balloon's words. */
        fun failed(title: String, text: String)
        /** Signed in as [login], its window closed meanwhile: the other windows' reviews hear it. Off EDT. */
        fun heard(login: String)
    }

    private val host = flow.hostName
    @Volatile private var cancelled = false

    /** Whether the screen still shows it: until its end, [hide] or [cancel]. EDT. */
    var shown = true; private set

    fun hide() { shown = false }

    /** Its thread notices within a quarter second. */
    fun cancel() { cancelled = true; shown = false }

    fun begin() = pooled {
        val code = runCatching { flow.code() }
        ApplicationManager.getApplication().invokeLater({ code.fold(::wait) { failed(it.message ?: "$host gave no sign-in code") } }, ModalityState.any()) { gone() }
    }

    private fun wait(code: DeviceCode) {
        if (!shown) return
        on.code(code)
        pooled {
            val app = ApplicationManager.getApplication()
            // ponytail: a closed window's screen and project stay held until this ends (a code lives 15 min at most); a weak
            // reference if that ever matters
            val end = runCatching { flow.await(code) { cancelled || closing || app.isDisposed } }
            // never dropped: an account stored is heard even with its window closed (spec step 3)
            app.invokeLater({ land(end, code) }, ModalityState.any())
        }
    }

    private fun land(end: Result<SignInEnd>, code: DeviceCode) {
        val got = (end.getOrNull() as? SignInEnd.SignedIn)?.login
        if (gone()) { if (got != null) pooled { on.heard(got) }; return }
        if (got != null) return on.signedIn(got, taken())
        end.onFailure { return failed(it.message ?: "$host refused the sign-in") }
        val site = code.verificationUri.removePrefix("https://").substringBefore('/')
        when (end.getOrNull()) {
            SignInEnd.Expired -> if (taken()) on.ended("The code ran out", "Nobody approved it on $site in ${code.minutes} minutes. A new code starts the sign-in again.", "Get a new code")
            SignInEnd.Denied -> if (taken()) on.ended("Sign-in was cancelled on $host", "Cancel was pressed on $site, so Review Lens got no token.", "Sign in again")
            else -> Unit
        }
    }

    private fun failed(reason: String) {
        if (cancelled) return
        val title = "Couldn't sign in to $host"
        if (taken()) on.ended(title, "$reason, so nothing was kept. Approving again takes a new code.", "Try again")
        else on.failed(title, "$reason, so nothing was kept.")
    }

    /** Whether it was [shown], its end taking it off. */
    private fun taken() = shown.also { shown = false }

    private fun pooled(work: () -> Unit) { ApplicationManager.getApplication().executeOnPooledThread(work) }

    /** The IDE is closing, its last "can exit?" passed (an exit cancelled at its confirmation is not): every sign-in stops. */
    class Closing : AppLifecycleListener { override fun appWillBeClosed(isRestart: Boolean) { closing = true } }

    companion object {
        @Volatile internal var closing = false

        /** How long Copy says "Copied". */
        private const val COPIED_MS = 2_000

        /** A code's life in whole minutes, rounded up: GitHub's 899 s is "15 minutes". */
        val DeviceCode.minutes get() = (expiresInS + 59) / 60

        /** What the approval gives Review Lens, and where the token stays. */
        fun asks(flow: SignIn, unit: ReviewUnit): String {
            val scopes = flow.scope.split(' ')
            return "Review Lens asks for the ${scopes.joinToString(" and ")} scope${if (scopes.size > 1) "s" else ""}: to list ${unit.short}s and post your review" +
                "${if (unit.viewedOnHost) " and sync Viewed" else ""}. The token is kept in your IDE's password store."
        }

        fun DeviceCode.toClipboard() = CopyPasteManager.getInstance().setContents(StringSelection(userCode))

        /** "Copy", then "Copied", then "Copy again": as wide as its longest word, so the row never jumps. */
        fun copyButton(code: DeviceCode) = JButton("Copy again").apply {
            isOpaque = false; preferredSize = preferredSize; text = "Copy"
            val again = Timer(COPIED_MS) { text = "Copy again" }.apply { isRepeats = false }
            addActionListener { code.toClipboard(); text = "Copied"; again.restart() }
        }
    }
}
