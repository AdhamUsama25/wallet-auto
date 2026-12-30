package app.walletauto

import org.junit.Assert.assertEquals
import org.junit.Test

class AccessTest {
    @Test
    fun `a permission is blocked only when a request ends with no grant and no chance to ask again`() {
        assertEquals(Access.NOT_ASKED, access(granted = false, asked = false, showRationale = false))
        assertEquals(Access.REFUSED, access(granted = false, asked = true, showRationale = true))
        assertEquals(Access.REFUSED, access(granted = false, asked = false, showRationale = true)) // after a restart
        assertEquals(Access.BLOCKED, access(granted = false, asked = true, showRationale = false))
        assertEquals(Access.GRANTED, access(granted = true, asked = true, showRationale = false))
    }
}
