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
    /** The open project reviewing now, if any: Sign out waits until its review ends. */
    private val reviewing: () -> String?,
    /** Whether this project reviews now: the menu says what a switch keeps. */
    private val inReview: () -> Boolean,
) : JButton() {
    private val lead = mutedLabel("Reviewing as")
    private val accountName = JBLabel().apply { font = JBFont.small().asBold() }
    private val arrow = mutedLabel("▾")
    private var shown: InUse? = null
    /** The account a switch is checking: the menu stays shut meanwhile, so a second pick can't reset the row mid-switch. */
    private var checking: String? = null

    // a button sizes itself by its own text; this one by the line it holds, as wide as the panel
    override fun getPreferredSize(): Dimension = layout.preferredLayoutSize(this)
    override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)

    init {
        // a borderless button, as the repository line, so the keyboard reaches the menu too
        layout = BorderLayout(); add(row(lead, accountName, arrow, gap = 4))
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
        say("Reviewing as", inUse?.login.orEmpty())
    }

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
        if (login == null) { isVisible = shown != null; say("Reviewing as", shown?.login.orEmpty()) } else { isVisible = true; say("Switching to", "$login…") }
    }

    private fun say(what: String, login: String) {
        lead.text = what
        accountName.text = login
        arrow.isVisible = what == "Reviewing as"
        // the getter, never Swing's field of the same name: it stays null until the getter builds it (seen in the sandbox)
        getAccessibleContext().accessibleName = "$what $login"
    }

    /** One menu row: an account to switch to, or the sign-out line (greyed when it can't be picked). */
    internal class Item(val text: String, val use: String? = null, val current: Boolean = false, val signOut: Boolean = false, val enabled: Boolean = true)

    private fun popup() {
        if (checking != null) return
        val now = shown ?: return
        val items = menuItems(now, reviewing())
        JBPopupFactory.getInstance().createListPopup(object : BaseListPopupStep<Item>("Signed in to ${now.server}", items) {
            override fun getTextFor(value: Item) = value.text
            override fun isSelectable(value: Item) = value.enabled
            override fun getSeparatorAbove(value: Item) = if (value.use == null && value !== items.first()) ListSeparator() else null
            override fun onChosen(selectedValue: Item, finalChoice: Boolean): PopupStep<*>? {
                when {
                    selectedValue.signOut -> onSignOut(now.server, now.login)
                    selectedValue.use != null && !selectedValue.current -> onUse(selectedValue.use)
                }
                return FINAL_CHOICE
            }
        }).apply { if (inReview()) setAdText("Switching keeps this review: files viewed at today's version go with the new account, and drafts post as it", SwingConstants.LEFT) }
            .showUnderneathOf(this)
    }

    companion object {
        /**
         * The account menu's sign-out line and whether it can be picked: another tool's sign-in says how to sign out of it
         * there, never here; Review Lens's own is Sign out, greyed, saying where, while [reviewing] names an open project in review.
         */
        fun accountItem(login: String, cli: String?, reviewing: String?): Pair<String, Boolean> = when {
            cli != null -> "$login is $cli's sign-in: sign out with $cli auth logout" to false
            reviewing != null -> "Sign out of $login (exit the review in $reviewing first)" to false
            else -> "Sign out of $login" to true
        }

        /**
         * The menu's lines for [now]: each held account (the one in use ticked, first), then the sign-out line; a remembered
         * account nothing here holds is said not signed in, with no sign-out line: switching is all there is to do.
         */
        internal fun menuItems(now: InUse, reviewing: String?): List<Item> {
            val holds = now.held.any { it.login.equals(now.login, ignoreCase = true) }
            val held = now.held.takeIf { holds } ?: (listOf(HeldAccount(now.login, if (now.signedIn) listOf(now.cli ?: HeldAccount.OWN) else emptyList())) + now.held)
            val accounts = held.sortedByDescending { it.login.equals(now.login, ignoreCase = true) }.map {
                val current = it.login.equals(now.login, ignoreCase = true)
                Item(heldLine(it, current), use = it.login, current = current)
            }
            if (!holds && !now.signedIn) return accounts
            val (out, enabled) = accountItem(now.login, now.cli, reviewing)
            return accounts + Item(out, signOut = true, enabled = enabled)
        }

        /** One line, as the repository popup's (the platform's list popup sizes each row for one): "✓ me  from gh and Review Lens", or "not signed in". */
        fun heldLine(account: HeldAccount, current: Boolean): String {
            val from = if (account.from.isEmpty()) "not signed in" else "from ${escapeXml(account.from.joinToString(" and "))}"
            return "<html>${if (current) "✓" else "&nbsp;&nbsp;"}&nbsp;<b>${escapeXml(account.login)}</b>&nbsp;&nbsp;<small>$from</small></html>"
        }
    }
}
