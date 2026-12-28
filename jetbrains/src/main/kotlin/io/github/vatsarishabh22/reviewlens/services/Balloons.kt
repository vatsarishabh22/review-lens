package io.github.vatsarishabh22.reviewlens.services

import com.intellij.notification.Notification
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import java.awt.datatransfer.StringSelection

const val TITLE = "Review Lens"

/** The Finish review action (plugin.xml): how a service offers Finish without importing the popup. */
const val FINISH_REVIEW = "ReviewLens.FinishReview"

/** The Exit review action (plugin.xml), as [FINISH_REVIEW]. */
const val EXIT_REVIEW = "ReviewLens.Exit"

/**
 * Refuses a step that needs the host while the review is signed out ([ReviewService.lost]), before anything is asked:
 * [title] names the account's step refused, [text] what to do. True when refused.
 */
fun refusedSignedOut(project: Project, title: (login: String) -> String, text: String): Boolean {
    val login = ReviewService.of(project).lost?.login ?: return false
    ReviewNotice(title(login), text, NotificationType.WARNING).addAction(ActionManager.getInstance().getAction(EXIT_REVIEW)).notify(project)
    return true
}

/**
 * Refuses [step] while a start, a re-scope, Finish, Exit, the load on opening or an account switch is under way, and says so: a greyed control never gets here,
 * but a balloon's link or a shortcut can, and a click must never vanish without a word. True when refused.
 */
fun refusedBusy(project: Project, step: String): Boolean {
    val busy = ReviewService.of(project).ending ?: return false
    sayBusy(project, busy, step)
    return true
}

internal fun sayBusy(project: Project, busy: ReviewService.Ending, step: String) = busyNotice(busy, step).also { it.notify(project) }

/** The refused click's notice: about the review's busy step, so it goes when the review ends. */
internal fun busyNotice(busy: ReviewService.Ending, step: String) = ReviewNotice(busy.busy, "$step is back once that's done.", NotificationType.INFORMATION)

/** Why [step]'s button is greyed, on hover; null when nothing holds the review. Posting and exiting end it, so nothing is "back" after them. */
fun greyedBy(busy: ReviewService.Ending?, step: String): String? = busy?.let {
    if (it == ReviewService.Ending.POSTING || it == ReviewService.Ending.EXITING) it.busy else "${it.busy} $step is back once that's done."
}

/** A notice about the review under way ("Can't reach GitHub…", a refused click while busy): stale once the review ends, so Exit expires it. */
class ReviewNotice(title: String, content: String, type: NotificationType) : Notification(TITLE, title, content, type)

/** Says a [ReviewNotice]: one about the review under way, which Exit expires. */
fun notifyInReview(project: Project, title: String, content: String, type: NotificationType = NotificationType.INFORMATION): Notification =
    ReviewNotice(title, content, type).also { it.notify(project) }

/** "Copy text" in a notice that gives [text] back. */
fun copyText(project: Project, text: String): AnAction = DumbAwareAction.create("Copy text") { toClipboard(project, text) }

fun toClipboard(project: Project, text: String) {
    CopyPasteManager.getInstance().setContents(StringSelection(text))
    notify(project, "Copied", "Your text is on the clipboard.")
}

fun notify(project: Project, title: String, content: String, type: NotificationType = NotificationType.INFORMATION, vararg actions: AnAction): Notification =
    NotificationGroupManager.getInstance().getNotificationGroup(TITLE).createNotification(title, content, type)
        .apply { actions.forEach(::addAction) }.also { it.notify(project) }
