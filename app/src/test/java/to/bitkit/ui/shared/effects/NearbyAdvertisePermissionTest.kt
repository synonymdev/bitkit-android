package to.bitkit.ui.shared.effects

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class NearbyAdvertisePermissionTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()

    @Before
    fun setUp() {
        shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE, true)
        val adapter = shadowOf(app.getSystemService(BluetoothManager::class.java).adapter)
        adapter.setEnabled(true)
        adapter.setIsMultipleAdvertisementSupported(true)
    }

    @Test
    fun `scan and connect without advertise lets the scanner work but leaves receive needing permission`() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)

        assertEquals(BluetoothState.ON, app.bluetoothState(NearbyRole.SCAN))
        assertEquals(BluetoothState.NEEDS_PERMISSION, app.bluetoothState(NearbyRole.ADVERTISE))
        val state = app.bluetoothState(NearbyRole.ADVERTISE)
        assertTrue(shouldRequestAdvertisePermission(isNearbyEnabled = true, uri = "lightning:lnbcrt1p", state))
    }

    @Test
    fun `scanner asks for the advertise permission when scanning is allowed but advertising is not`() {
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
        val scan = app.bluetoothState(NearbyRole.SCAN)
        val advertise = app.bluetoothState(NearbyRole.ADVERTISE)

        assertTrue(shouldScannerRequestAdvertisePermission(isNearbyEnabled = true, scan, advertise))
        assertFalse(shouldScannerRequestAdvertisePermission(isNearbyEnabled = false, scan, advertise))
    }

    @Test
    fun `scanner does not ask while scanning itself still needs permission`() {
        shadowOf(app).denyPermissions(*nearbyPermissions)
        val scan = app.bluetoothState(NearbyRole.SCAN)
        val advertise = app.bluetoothState(NearbyRole.ADVERTISE)

        assertFalse(shouldScannerRequestAdvertisePermission(isNearbyEnabled = true, scan, advertise))
    }

    @Test
    fun `receive advertises once the advertise permission is granted`() {
        shadowOf(app).grantPermissions(*nearbyPermissions)

        assertEquals(BluetoothState.ON, app.bluetoothState(NearbyRole.ADVERTISE))
    }

    @Test
    fun `the scanner's bluetooth button asks for the whole nearby devices group`() {
        assertEquals(
            setOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE,
            ),
            nearbyPermissions.toSet(),
        )
    }
}
