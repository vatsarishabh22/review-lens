package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.project.Project
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.services.*
import java.nio.file.Path
import javax.swing.JComponent
import kotlin.io.path.invariantSeparatorsPathString

/** A review the checkout is on that couldn't be opened (spec/README.md, Exit): its balloon, and what the panel shows until you exit it. */
fun sayUnopened(project: Project, u: Unopened) {
    notify(project, "${title(u)}.", "${why(u)} ${exitLine(u.review)}", NotificationType.WARNING, ActionManager.getInstance().getAction(EXIT_REVIEW))
}

/** What Exit does for [review], in the balloons an opening IDE says. */
internal fun exitLine(review: ActiveReview) = "Exit review takes you back to ${review.originalRef}" + if (review.stashMessage != null) " and restores your parked changes." else "."

/** The record itself can't be read, so nothing here knows the way back: how to go by hand. */
fun sayRecordUnread(project: Project, git: GitClient) {
    notify(project, "Review Lens can't tell which branch you came from.", "It couldn't read ${shown(git, ReviewLifecycle(git).stateFile)}. Switch back to your branch in Git. " +
        "If you had parked changes, they're in a stash named \"review-lens: parked from …\". Then delete that file.", NotificationType.WARNING)
}

fun unopenedCard(project: Project, git: GitClient, u: Unopened): JComponent = stack(
    wrappingText(title(u), JBFont.label().asBold()), vgap(4), wrappingText(unopenedText(git, u)), vgap(8), row(exitButton(project, text = "Exit review")),
).apply { border = JBUI.Borders.empty(10, 12) }

private fun unopenedText(git: GitClient, u: Unopened): String = why(u) +
    u.file?.let { " It's still there, unchanged. To review ${name(u)} again, exit, then move this file somewhere else: ${shown(git, it)}" }.orEmpty()

private fun title(u: Unopened) = "Your review of ${name(u)} couldn't be opened"
private fun why(u: Unopened) = "${u.why}."
private fun name(u: Unopened) = u.review.target.run { ref ?: label }

/** [file] from the checkout's folder, whole when it is elsewhere (a worktree's). */
private fun shown(git: GitClient, file: Path) = git.within(file.invariantSeparatorsPathString) ?: file.toString()
