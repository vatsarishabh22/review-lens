package io.github.vatsarishabh22.reviewlens

import io.github.vatsarishabh22.reviewlens.host.signin.AccountRows
import io.github.vatsarishabh22.reviewlens.host.signin.Accounts
import io.github.vatsarishabh22.reviewlens.host.signin.KeptAccount
import io.github.vatsarishabh22.reviewlens.host.signin.Tokens
import io.github.vatsarishabh22.reviewlens.host.signin.Vault

/** The key ring's list in memory. */
internal class MapRows : AccountRows {
    private var rows = emptyList<KeptAccount>()
    @Synchronized override fun read() = rows
    @Synchronized override fun write(rows: List<KeptAccount>) { this.rows = rows }
}

private val lists = java.util.WeakHashMap<Vault, MapRows>()

/** The key ring over [vault], its list kept beside it: two made over one vault are one ring, as two windows' are. */
internal fun Accounts(vault: Vault) = Accounts(vault, synchronized(lists) { lists.getOrPut(vault) { MapRows() } })

/** [login]'s sign-in on [server] over, as a refused renewal leaves it. */
internal fun Accounts.drop(server: String, login: String) = row(server, login)!!.let { end(it.id, tokens(it) ?: Tokens("", null)) }
