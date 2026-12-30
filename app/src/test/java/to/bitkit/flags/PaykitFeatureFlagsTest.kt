package to.bitkit.flags

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PaykitFeatureFlagsTest {
    @Test
    fun `payments come with the Paykit UI and a Dispatch`() {
        assertTrue(PaykitFeatureFlags.arePaymentsAvailable(isUiAvailable = true, dispatchOrigin = "https://dispatch"))
        assertFalse(PaykitFeatureFlags.arePaymentsAvailable(isUiAvailable = false, dispatchOrigin = "https://dispatch"))
        // As on mainnet.
        assertFalse(PaykitFeatureFlags.arePaymentsAvailable(isUiAvailable = true, dispatchOrigin = null))
    }

    @Test
    fun `the Paykit switch turns off the payments a build has`() {
        assertEquals(PaykitFeatureFlags.arePaymentsAvailable, PaykitFeatureFlags.arePaymentsOn(isSwitchOn = true))
        assertFalse(PaykitFeatureFlags.arePaymentsOn(isSwitchOn = false))
    }
}
