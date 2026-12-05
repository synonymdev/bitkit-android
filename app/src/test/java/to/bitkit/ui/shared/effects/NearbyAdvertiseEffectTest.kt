package to.bitkit.ui.shared.effects

import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothManager
import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class NearbyAdvertiseEffectTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val server = mock<BluetoothGattServer>()
    private val manager = mock<BluetoothManager>()
    private val context = mock<Context>()
    private val uri = mutableStateOf<String?>(URI)

    @Before
    fun setUp() {
        whenever(context.applicationContext).thenReturn(context)
        whenever(context.getSystemService(Context.BLUETOOTH_SERVICE)).thenReturn(manager)
        whenever(manager.openGattServer(any(), any())).thenReturn(server)
        whenever(server.addService(any())).thenReturn(true)
        composeRule.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                NearbyAdvertiseEffect(uri.value)
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `keeps the server open when the request changes`() {
        uri.value = OTHER_URI
        composeRule.waitForIdle()

        verify(manager, times(1)).openGattServer(any(), any())
        verify(server, never()).close()
    }

    @Test
    fun `closes the server when there is nothing to offer`() {
        uri.value = null
        composeRule.waitForIdle()

        verify(server).close()
    }

    private companion object {
        const val URI = "bitcoin:bcrt1qs04g2ka4pr9s3mv73nu32tvfy7r3cxd27wkyu8"
        const val OTHER_URI = "bitcoin:bcrt1qs04g2ka4pr9s3mv73nu32tvfy7r3cxd27wkyu8?amount=0.0001"
    }
}
