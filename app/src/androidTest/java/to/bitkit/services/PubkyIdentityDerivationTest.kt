package to.bitkit.services

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.test.BaseAndroidTest
import to.bitkit.test.annotations.CoreServiceIntegration
import to.bitkit.test.annotations.DeviceIntegration
import kotlin.test.assertEquals

@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@CoreServiceIntegration
class PubkyIdentityDerivationTest : BaseAndroidTest() {
    @Test
    fun coreDerivesTheSamePubkySecretAsPaykitV01() {
        assertEquals(PAYKIT_V01_SECRET_KEY_HEX, PubkyService.deriveSecretKey(TEST_MNEMONIC))
    }

    private companion object {
        const val TEST_MNEMONIC =
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

        /** Paykit v0.1.1-rc9's own vector for this mnemonic, so a wallet keeps its pubky after the move to core. */
        const val PAYKIT_V01_SECRET_KEY_HEX = "5eb00bbddcf069084889a8ab9155568165f5c453ccb85e70811aaed6f6da5fc1"
    }
}
