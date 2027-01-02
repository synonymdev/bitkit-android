package to.bitkit.flags

import org.junit.Test
import to.bitkit.BuildConfig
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
        // Every network but mainnet has a Dispatch.
        val hasPayments = !BuildConfig.FEATURE_PAYKIT_UI_DISABLED && BuildConfig.NETWORK != "BITCOIN"
        assertEquals(hasPayments, PaykitFeatureFlags.arePaymentsAvailable)
        assertEquals(hasPayments, PaykitFeatureFlags.arePaymentsOn(isSwitchOn = true))
        assertFalse(PaykitFeatureFlags.arePaymentsOn(isSwitchOn = false))
    }

    @Test
    fun `a contact can be paid without a request only while payments are on`() {
        assertEquals(PaykitFeatureFlags.arePaymentsAvailable, PaykitFeatureFlags.canPayContacts(isSwitchOn = true))
        assertFalse(PaykitFeatureFlags.canPayContacts(isSwitchOn = false))
        // As on mainnet.
        val withoutDispatch = PaykitFeatureFlags.arePaymentsAvailable(isUiAvailable = true, dispatchOrigin = null)
        assertFalse(PaykitFeatureFlags.canPayContacts(isSwitchOn = true, arePaymentsAvailable = withoutDispatch))
    }
}
