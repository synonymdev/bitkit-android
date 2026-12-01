package to.bitkit.ui.shared.effects

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NearbyAdvertisePermissionTest {
    private val uri = "lightning:lnbcrt1p"

    private fun shouldRequest(
        isNearbyEnabled: Boolean = true,
        uri: String? = this.uri,
        state: BluetoothState = BluetoothState.NEEDS_PERMISSION,
    ) = shouldRequestAdvertisePermission(isNearbyEnabled, uri, state)

    @Test
    fun `receive asks for the advertise permission it lacks`() {
        assertTrue(shouldRequest())
    }

    @Test
    fun `receive does not ask while the nearby setting is off`() {
        assertFalse(shouldRequest(isNearbyEnabled = false))
    }

    @Test
    fun `receive does not ask while it offers nothing`() {
        assertFalse(shouldRequest(uri = null))
    }

    @Test
    fun `receive does not ask when nothing is missing or bluetooth is off`() {
        assertFalse(shouldRequest(state = BluetoothState.ON))
        assertFalse(shouldRequest(state = BluetoothState.OFF))
        assertFalse(shouldRequest(state = BluetoothState.UNAVAILABLE))
    }
}
