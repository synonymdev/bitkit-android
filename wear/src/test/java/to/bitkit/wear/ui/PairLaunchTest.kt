package to.bitkit.wear.ui

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PairLaunchTest {
    @Test
    fun `the phone's pair request opens the pair screen above home`() {
        assertTrue(canShowPair(route = Routes.HOME, hasHome = true))
        assertTrue(canShowPair(route = Routes.ABOUT, hasHome = true))
    }

    @Test
    fun `the phone's pair request opens the pair screen on onboarding, for a watch without a wallet`() {
        assertTrue(canShowPair(route = Routes.ONBOARDING, hasHome = false))
    }

    @Test
    fun `the phone's pair request is dropped during the restore and on wallet removed`() {
        assertFalse(canShowPair(route = Routes.RESTORE_WORD, hasHome = false))
        assertFalse(canShowPair(route = Routes.WALLET_REMOVED, hasHome = false))
        assertFalse(canShowPair(route = null, hasHome = false))
    }
}
