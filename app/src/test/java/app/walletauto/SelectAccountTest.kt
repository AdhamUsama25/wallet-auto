package app.walletauto

import app.walletauto.data.AccountMapping
import app.walletauto.data.MappingKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectAccountTest {
    private fun link(sender: String, account: String) =
        AccountMapping(sender = sender, kind = MappingKind.DEBIT_CARD, digits = "1111", accountId = account)

    private fun select(vararg links: AccountMapping, default: String? = "default") =
        selectAccount(links.toList(), "CIB") { default }

    @Test
    fun `the sender with the digits comes first`() =
        assertEquals("own", select(link("", "any"), link("NBE", "other"), link("CIB", "own")))

    @Test
    fun `then the digits alone, whatever sender the link names`() {
        assertEquals("any", select(link("", "any")))
        assertEquals("other", select(link("NBE", "other")))
        assertEquals("same", select(link("", "same"), link("NBE", "same")))
    }

    @Test
    fun `digits of two accounts select none, not even the default`() =
        assertNull(select(link("", "any"), link("NBE", "other")))

    @Test
    fun `the default account comes last`() {
        assertEquals("default", select())
        assertNull(select(default = null))
    }
}
