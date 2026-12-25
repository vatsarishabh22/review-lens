package io.github.vatsarishabh22.reviewlens.ui

import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.ListSeparator
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.text.StringUtil.escapeXmlEntities as escapeXml
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import io.github.vatsarishabh22.reviewlens.core.*
import java.awt.BorderLayout
import java.awt.Cursor
import java.awt.Dimension
import javax.swing.JButton
import javax.swing.SwingConstants

/**
 * "Reviewing as <account> ▾" above the list and above a review's files (spec/gitlab.md, Signing in, steps 5 and 7): every
 * account held for the server, one line each, picking one switches ([onUse]); Sign out only for Review Lens's own.
 */
class AccountRow(
    /** Forgets an account on a server. */
    private val onSignOut: (String, String) -> Unit,
    /** The switch to another account. */
    private val onUse: (String) -> Unit,
    /** Exits the review, from one signed out: signing in is for the list. */
    private val onExit: () -> Unit,
    /** Whether this project reviews now: the menu says what a switch keeps. */
    private val inReview: () -> Boolean,
    /** Why signing out of an account on a server waits (a review), or null. */
    private val signOutWaits: (String, String) -> String?,
    /** Whether the review's sign-in is lost ([ReviewService.lost]): the row asks, never only because nothing is signed in. */
    private val lost: () -> Boolean,
) : JButton() {
    private val lead = mutedLabel("Reviewing as")
    private val accountName = JBLabel().apply { font = JBFont.small().asBold() }
    private val tail = mutedLabel("is signed out")
    private val arrow = mutedLabel("▾")
    private var shown: InUse? = null
    /** The account a switch is checking: the menu stays shut meanwhile, so a second pick can't reset the row mid-switch. */
    private var checking: String? = null

    // a button sizes itself by its own text; this one by the line it holds, as wide as the panel
    override fun getPreferredSize(): Dimension = layout.preferredLayoutSize(this)
    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    init {
        // a borderless button, as the repository line, so the keyboard reaches the menu too
        layout = BorderLayout(); add(row(lead, accountName, tail, arrow, gap = 4))
        isContentAreaFilled = false; isBorderPainted = false; isVisible = false
        border = JBUI.Borders.empty(6, 12, 0, 12); cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addActionListener { popup() }
    }

    /** Names [inUse]'s account; null hides the row. */
    fun show(inUse: InUse?) {
        shown = inUse
        // an answer landing while a switch checks (a list or a read made as the old account) waits: only the switch ends "Switching to…"
        if (checking != null) return
        isVisible = inUse != null
        say(inUse)
    }

    /** "Reviewing as <login>", or in a signed-out review "<login> is signed out" (prototype: acctRow). */
    private fun say(inUse: InUse?) = say(if (inUse != null && !inUse.signedIn && lost()) "" else "Reviewing as", inUse?.login.orEmpty())

    /** The account the row names; null while hidden. */
    val login: String? get() = shown?.login

    /** The switch ended: [read], its own read as the new account, is the row now; null (refused, failed) keeps the one it had. */
    fun switched(read: InUse?) {
        read?.let { shown = it }
        switching(null)
    }

    /** "Switching to <login>…" while the switch checks it, or back to the account in use (null). */
    fun switching(login: String?) {
        checking = login
        // a switch from the card's "Use <other> here" starts with the row hidden: it shows while it checks
        if (login == null) { isVisible = shown != null; say(shown) } else { isVisible = true; say("Switching to", "$login…") }
    }

    /** [what] before [login]; none ("") is the lost line, the words after it. */
    private fun say(what: String, login: String) {
        lead.text = what
        lead.isVisible = what.isNotEmpty()
        tail.isVisible = what.isEmpty()
        accountName.text = login
        arrow.isVisible = what != "Switching to"
        // the getter, never Swing's field of the same name: it stays null until the getter builds it (seen in the sandbox)
        getAccessibleContext().accessibleName = if (what.isEmpty()) "$login ${tail.text}" else "$what $login"
    }

    /** One menu row: an account to switch to, the exit from a signed-out review, or the sign-out line (greyed when it can't be picked). */
    internal class Item(val text: String, val use: String? = null, val current: Boolean = false, val signOut: Boolean = false, val enabled: Boolean = true, val exit: Boolean = false)

    private fun popup() {
        if (checking != null) return
        val now = shown ?: return
        val items = menuItems(now, lost(), signOutWaits(now.server, now.login))
        JBPopupFactory.getInstance().createListPopup(object : BaseListPopupStep<Item>(if (now.signedIn) "Signed in to ${now.server}" else now.server, items) {
            override fun getTextFor(value: Item) = value.text
            override fun isSelectable(value: Item) = value.enabled
            override fun getSeparatorAbove(value: Item) = if (value.use == null && value !== items.first()) ListSeparator() else null
            override fun onChosen(selectedValue: Item, finalChoice: Boolean): PopupStep<*>? {
                when {
                    selectedValue.exit -> onExit()
                    selectedValue.signOut -> onSignOut(now.server, now.login)
                    selectedValue.use != null && !selectedValue.current -> onUse(selectedValue.use)
                }
                return FINAL_CHOICE
            }
        }).apply { menuNote(now, inReview(), lost())?.let { setAdText(it, SwingConstants.LEFT) } }
            .showUnderneathOf(this)
    }

    companion object {
        /**
         * The account menu's sign-out line for [now] (prototype: acctPop), or none: Review Lens's own sign-in of it, or its
         * ended one another tool is known to stand in for ([InUse.handover]), is signed out in every repository, the tool's own staying;
         * another tool's sign-in says how to sign out of it there, never here; an account nothing signs in has none. Greyed
         * with its reason while a review holds it ([waits]).
         */
        internal fun signOutItem(now: InUse, waits: String? = null): Item? {
            // the sign-in in use holds it too, whatever the held list read: Review Lens's own when no tool is named
            val from = now.held.firstOrNull { it.login.equals(now.login, ignoreCase = true) }?.from.orEmpty() + listOfNotNull(HeldAccount.OWN.takeIf { now.signedIn && now.cli == null })
            val tool = now.cli ?: from.firstOrNull { it != HeldAccount.OWN }
            return when {
                HeldAccount.OWN in from || now.handover -> Item("Sign out of Review Lens as ${now.login} · ${waits ?: "in every repository${tool?.let { "; $it's ${now.login} stays" }.orEmpty()}"}", signOut = true, enabled = waits == null)
                now.signedIn && tool != null -> Item("${now.login} is $tool's sign-in: sign out with $tool auth logout", enabled = false)
                else -> null
            }
        }

        /**
         * The menu's lines for [now]: the account in use first, ticked; signed out only when the review [lost] it, never
         * because a CLI didn't answer, which it says ("couldn't check"); each other held account to switch to; from a
         * signed-out review the way out, to sign in; then the sign-out line.
         */
        internal fun menuItems(now: InUse, lost: Boolean = false, signOutWaits: String? = null): List<Item> {
            val mine = { a: HeldAccount -> a.login.equals(now.login, ignoreCase = true) }
            val first = when {
                now.signedIn -> Item(heldLine(now.held.firstOrNull(mine) ?: HeldAccount(now.login, listOf(now.cli ?: HeldAccount.OWN)), true), use = now.login, current = true)
                lost -> Item(lostLine(now.login, back(now)), enabled = false)
                else -> Item(heldLine(HeldAccount(now.login, emptyList()), true, "couldn't check".takeIf { now.unanswered }), current = true)
            }
            return listOf(first) + now.held.filterNot(mine).map { Item(heldLine(it, false), use = it.login) } +
                listOfNotNull(Item(if (back(now)) "Exit and continue as ${now.login}" else "Exit and sign in as ${now.login}", exit = true).takeIf { lost }, signOutItem(now, signOutWaits))
        }

        /** Whether Review Lens holds [now]'s account again though this review is signed out of it: only its own store says so without a call. */
        private fun back(now: InUse) = now.held.any { it.login.equals(now.login, ignoreCase = true) && HeldAccount.OWN in it.from }

        /** The line under the menu: what a switch keeps, or what a signed-out review waits for. */
        internal fun menuNote(now: InUse, inReview: Boolean, lost: Boolean): String? = when {
            lost && back(now) -> "${now.login} is signed in again, but this review started before that. Exit to continue."
            lost && now.held.none { !it.login.equals(now.login, ignoreCase = true) } -> "Keep reviewing. Nothing is sent until you sign in."
            inReview -> "Switching keeps this review: files viewed at today's version go with the new account, and drafts post as it"
            else -> null
        }

        /** The account the review is signed out of, though maybe signed in [again] elsewhere: "✓ me · signed out". */
        fun lostLine(login: String, again: Boolean = false) = "<html>✓&nbsp;<b>${escapeXml(login)}</b> · signed out${if (again) " in this review" else ""}</html>"

        /** One line, as the repository popup's (the platform's list popup sizes each row for one): "✓ me  from gh and Review Lens", "not signed in", or the [note] given. */
        fun heldLine(account: HeldAccount, current: Boolean, note: String? = null): String {
            val from = note ?: if (account.from.isEmpty()) "not signed in" else "from ${escapeXml(account.from.joinToString(" and "))}"
            return "<html>${if (current) "✓" else "&nbsp;&nbsp;"}&nbsp;<b>${escapeXml(account.login)}</b>&nbsp;&nbsp;<small>$from</small></html>"
        }
    }
}
