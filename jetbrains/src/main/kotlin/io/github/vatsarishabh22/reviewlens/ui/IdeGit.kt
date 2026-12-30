package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.dvcs.repo.VcsRepositoryManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.openapi.project.Project
import io.github.vatsarishabh22.reviewlens.services.TITLE
import io.github.vatsarishabh22.reviewlens.services.notify
import javax.swing.JComponent

/** Has the IDE read git's files again: a remote or a branch git changed outside it isn't in its windows at once (measured), and Push then has no place to go. Off EDT. */
internal fun ideReadsGit(project: Project) = VcsRepositoryManager.getInstance(project).getRepositories().forEach { it.update() }

/** Opens the IDE's own [window] from [here], a component on screen; one that didn't open is said, with the way there. */
internal fun openIdeWindow(project: Project, window: IdeWindow, here: JComponent) {
    val actions = ActionManager.getInstance(); val ide = ApplicationNamesInfo.getInstance().fullProductName
    fun refused() { notify(project, "$ide didn't open its ${window.words} window", "Open it from the Git menu. If there is none, turn on the Git plugin in Settings.", NotificationType.WARNING) }
    actions.tryToExecute(actions.getAction(window.action) ?: return refused(), null, here, TITLE, true).doWhenRejected(::refused)
}
