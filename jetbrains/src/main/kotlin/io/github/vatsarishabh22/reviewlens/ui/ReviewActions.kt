package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.notification.Notification
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.host.ReviewHosts
import io.github.vatsarishabh22.reviewlens.services.*

/** Base for actions that only apply while a review is in progress. */
abstract class ReviewAction : DumbAwareAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let { ReviewService.of(it).isActive } == true
    }

    protected fun currentChange(e: AnActionEvent): FileChange? {
        val project = e.project ?: return null
        return currentFile(e)?.let { ReviewService.of(project).changeFor(it) }
    }

    /** The open tab's file: inside the Diff view the data context names the diff's content, not the file. */
    protected fun currentFile(e: AnActionEvent): VirtualFile? {
        val project = e.project ?: return null
        return FileEditorManager.getInstance(project).selectedEditor?.file ?: e.getData(CommonDataKeys.VIRTUAL_FILE)
    }
}

class MarkReviewedAction : ReviewAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val change = currentChange(e) ?: return
        // marking moves on and closes the tab, so a review is a run of ⌥R presses
        viewedFromFile(project, change, currentFile(e))
    }
}

class NextFileAction : ReviewAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        ReviewService.of(project).nextUnreviewed(currentChange(e)?.path)?.let { openChange(project, it) }
    }
}

/** ⌥D: flips the open changed file between File and Diff, in place. */
class ShowDiffAction : ReviewAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = currentFile(e)?.takeIf { currentChange(e) != null } ?: return
        showView(project, file, !isDiffShown(project, file))
    }
}

/** ⌥I: unfolds the next place outside the PR left to check (spec/impact.md, "Ticks"). */
class NextPlaceAction : ReviewAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        e.getData(CommonDataKeys.EDITOR)?.let(ImpactInlays.of(project)::nextPlace)
    }
}

/**
 * Opens Finish review, only for a PR under review (a branch has nowhere to post, as on the Finish button). A balloon
 * link runs this without [update], so the "All files viewed" balloon is closed first and the check is repeated here.
 */
class FinishReviewAction : ReviewAction() {
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let(::finishable) == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(Notification.KEY)?.expire()
        val project = e.project ?: return
        if (finishable(project)) showFinishReview(project, null)
        else ReviewHosts.unitOf(ReviewService.of(project).git).let { u -> notify(project, "Nothing to finish", "Finish review posts to a ${u.noun}, and no ${u.short} review is in progress.") }
    }

    private fun finishable(project: Project) = ReviewService.of(project).let { it.isActive && it.meta?.target?.reviewable == true }
}

class ExitReviewAction : ReviewAction() {
    /** Also on a review that couldn't be opened ([ReviewService.unopened]): its record is all Exit needs. */
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project?.let { ReviewService.of(it).active } != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.project?.let(::exitReview)
    }
}
