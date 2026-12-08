package to.bitkit.ui.screens.wallets.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FollowedHardwareMaxTest {
    @Test
    fun `an amount picked with available moves to the exact maximum`() {
        val followed = followedHardwareMax(amountSats = 46_400L, previousAvailable = 46_400L, available = 48_000L)
        assertEquals(48_000L, followed)
    }

    @Test
    fun `a typed amount stays when the maximum changes`() {
        assertNull(followedHardwareMax(amountSats = 10_000L, previousAvailable = 46_400L, available = 48_000L))
    }

    @Test
    fun `an empty amount stays empty`() {
        assertNull(followedHardwareMax(amountSats = 0L, previousAvailable = 0L, available = 48_000L))
    }
}
