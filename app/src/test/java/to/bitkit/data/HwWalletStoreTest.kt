package to.bitkit.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.KnownDevice
import to.bitkit.models.TransportType
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class HwWalletStoreTest : BaseUnitTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val sut by lazy { HwWalletStore(context, testDispatcher) }

    private val jade = KnownDevice(
        id = "jade1",
        name = "Jade",
        path = "usb:jade1",
        transportType = TransportType.USB,
        label = null,
        model = "Jade",
        lastConnectedAt = 0,
        walletId = "jade:paired",
        vendor = HwWalletVendor.BLOCKSTREAM,
    )

    @Before
    fun setUp() = runBlocking { sut.reset() }

    @After
    fun tearDown() = runBlocking { sut.reset() }

    @Test
    fun `a restored mark for a wallet paired here is backed up but not applied`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)

        sut.restoreDroppedJadeWalletIds(listOf("jade:paired", "jade:gone", ""))

        assertEquals(setOf("jade:gone"), sut.loadDroppedJadeWalletIds())
        assertEquals(setOf("jade:paired", "jade:gone"), sut.loadBackedUpDroppedJadeWalletIds())
    }

    @Test
    fun `forgetting a jade marks its dropped wallet in the same write`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)

        sut.saveKnownDevicesMarkingDropped(emptyList(), null, HwWalletVendor.BLOCKSTREAM, "jade:paired")

        assertTrue(sut.loadKnownDevices().isEmpty())
        assertEquals(setOf("jade:paired"), sut.loadDroppedJadeWalletIds())
    }
}
