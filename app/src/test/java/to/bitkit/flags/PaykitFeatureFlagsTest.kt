package to.bitkit.flags

import org.junit.Test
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
    fun `this test build has payments, which the Paykit switch turns off`() {
        assertTrue(PaykitFeatureFlags.arePaymentsAvailable)
        assertTrue(PaykitFeatureFlags.arePaymentsOn(isSwitchOn = true))
        assertFalse(PaykitFeatureFlags.arePaymentsOn(isSwitchOn = false))
    }
}
