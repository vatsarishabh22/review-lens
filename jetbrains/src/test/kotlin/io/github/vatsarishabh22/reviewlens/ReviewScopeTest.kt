package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.core.*
import io.github.vatsarishabh22.reviewlens.ui.repoLineText
import io.github.vatsarishabh22.reviewlens.ui.viewedTip
import io.github.vatsarishabh22.reviewlens.services.HostViewed
import org.junit.Assert.assertEquals
import org.junit.Test

class ToggleScopeTest {
    @Test
    fun `checking fills the gap to the other picks`() = assertEquals(setOf(1, 2, 3), toggleScope(setOf(1), 3))

    @Test
    fun `unchecking a middle commit keeps the newer part`() = assertEquals(setOf(1), toggleScope(setOf(1, 2, 3), 2))

    @Test
    fun `unchecking the newest keeps the rest`() = assertEquals(setOf(2, 3), toggleScope(setOf(1, 2, 3), 1))

    @Test
    fun `unchecking the only pick empties the scope`() = assertEquals(emptySet<Int>(), toggleScope(setOf(4), 4))
}

class PreviousIndexTest {
    @Test fun `steps back one`() = assertEquals(1, previousIndex(3, 2))
    @Test fun `wraps from the first to the last`() = assertEquals(2, previousIndex(3, 0))
    @Test fun `a file outside the list starts from the last`() = assertEquals(2, previousIndex(3, -1))
    @Test fun `an empty list has no previous`() = assertEquals(-1, previousIndex(0, -1))

    // Every "#7" the UI shows comes from ref; the stored label keeps its old text so existing state files still read.
    @Test fun `a PR is named by its number and a branch by nothing`() {
        val pr = ReviewTarget.forPr(7, "Add CSV export", "h", "origin/main", unit = ReviewUnit.PR)
        assertEquals("#7", pr.ref)
        assertEquals("#7 Add CSV export", pr.label)
        assertEquals(null, ReviewTarget.forBranch("origin/feat", "origin/main").ref)
    }

    // the screens say these: a branch was once "the PR" on its own page and in its review
    @Test fun `a review is called what it is`() {
        fun words(t: ReviewTarget) = t.called to t.heading
        assertEquals("PR" to "Pull request", words(ReviewTarget.forPr(7, "t", "h", "origin/main", unit = ReviewUnit.PR)))
        assertEquals("MR" to "Merge request", words(ReviewTarget.forPr(5, "t", "h", "origin/main", unit = ReviewUnit.MR)))
        assertEquals("branch" to "Branch", words(ReviewTarget.forBranch("origin/pr-7", "origin/main")))
    }
}

class ReviewUnitTest {
    @Test fun `GitHub keeps every word it had`() {
        val u = ReviewUnit.PR
        assertEquals(listOf("pr", "#7", "PR", "pull request", "Pull request"), listOf(u.prefix, u.ref(7), u.short, u.noun, u.heading))
        assertEquals("Pull requests on the parent of this fork", repoLineText(Fork("me/shop", "acme/shop"), "acme/shop"))
    }

    @Test fun `a merge request is named by its key, with no host to ask`() {
        val mr = ReviewTarget.forPr(5, "Retry webhooks", "h", "origin/main", unit = ReviewUnit.MR)
        assertEquals(listOf("mr-5", "!5 Retry webhooks", "!5"), listOf(mr.key, mr.label, mr.ref))
        // read back from a saved file, as the banner does after glab signs out
        val saved = ReviewTarget("mr-5-1194ea87", "!5 t", 5, "h", "main", "my_team/app")
        assertEquals(listOf(ReviewUnit.MR, "!5"), listOf(saved.unit, saved.ref))
        assertEquals("a branch named like an MR is no MR", null, ReviewTarget.forBranch("origin/mr-5", "origin/main").ref)
        assertEquals("Merge requests on this fork", repoLineText(Fork("me/shop", "acme/shop"), "me/shop", unit = ReviewUnit.MR))
    }
    @Test fun `the Viewed tooltip adds why only when the host can't take the tick`() {
        assertEquals("Mark viewed (⌥R)", viewedTip(false, null, ReviewUnit.PR, "GitHub", " (⌥R)"))
        assertEquals("Viewed — click to unmark (⌥R). Not in the PR's files on GitHub (its net change is empty), so it's ticked here only.",
            viewedTip(true, HostViewed.LocalOnly.NOT_LISTED, ReviewUnit.PR, "GitHub", " (⌥R)"))
        assertEquals("Mark viewed (⌥R). Merge requests keep Viewed in the browser only, so it's ticked here only.",
            viewedTip(false, HostViewed.LocalOnly.HOST_KEEPS_NONE, ReviewUnit.MR, "GitLab", " (⌥R)"))
    }
}
