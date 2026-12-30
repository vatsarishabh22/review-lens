package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.openapi.application.ApplicationNamesInfo
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.FirstUpload
import io.github.vatsarishabh22.reviewlens.core.ReviewUnit
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel

/** A window of the IDE's own that a card opens: its action's id, and what that window is called. */
enum class IdeWindow(val action: String, val words: String) {
    INIT("Git.Init", "Create Git Repository"), COMMIT("CheckinProject", "Commit"), BRANCHES("Git.Branches", "Branches"), PUSH("Vcs.Push", "Push")
}

/** The cards standing in the empty list's place before the first upload (spec/gitlab.md, Setting up a project, Connected and empty). */
internal object UploadCards {
    /** The one next step towards [upload]ing [project] to its empty repository on [host], and the IDE's window for it, [open]ed by a click. */
    fun next(project: String, host: String, upload: FirstUpload, open: (IdeWindow) -> Unit): JComponent = when {
        !upload.committed -> card("Make your first commit", "$project is connected, but git has no commit of it yet, so there is nothing to upload to $host.", "Open Commit", IdeWindow.COMMIT, open)
        upload.mainAt != null -> card("Upload ${upload.main} first", "It is open in another folder, ${upload.mainAt}: open that one and upload from there. The first branch you upload becomes the main one on $host.")
        upload.on != upload.main -> card("Switch to ${upload.main} first", "You are on ${upload.on ?: "no branch"}. The first branch you upload becomes the main one on $host.", "Switch branch", IdeWindow.BRANCHES, open)
        else -> card("$project is connected", "The repository on $host is empty, so there is nothing to review yet. Next, upload your code.", "Upload your code", IdeWindow.PUSH, open, "Git may ask you to sign in once more: it has a sign-in of its own.")
    }

    fun done(host: String, unit: ReviewUnit): JComponent = card("Your code is on $host", "There are no ${unit.noun}s yet. When someone opens one, it shows here.")

    /** A project in no git repository: nothing to compare, and the IDE's own way to start. */
    fun noGit(open: (IdeWindow) -> Unit): JComponent = card("This project has no git yet", "A review compares versions of your code, and git keeps those versions. ${ApplicationNamesInfo.getInstance().fullProductName} can start git here.",
        "Start git here", IdeWindow.INIT, open, "Is the code on a website already? Then clone it from there instead.")

    private fun card(title: String, why: String, button: String? = null, window: IdeWindow? = null, open: (IdeWindow) -> Unit = {}, note: String? = null): JComponent = JPanel(BorderLayout()).apply {
        isOpaque = false; border = JBUI.Borders.empty(8, 10, 4, 10)
        add(SignInCard.framed(wrappingText(title, JBFont.label().asBold()), fine(why), *(if (window == null) emptyArray() else arrayOf(vgap(5), SignInCard.buttons(SignInCard.primary(button!!) { open(window) }))),
            *listOfNotNull(note?.let(::fine)).toTypedArray(), plain = true))
    }
}
