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

    @Test
    fun `forgetting a jade drops the names kept under its older ids in the same write`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        sut.setPendingName("jade:all", "Savings")
        sut.setPendingName("other", "Spending")

        sut.saveKnownDevicesMarkingDropped(
            emptyList(),
            null,
            HwWalletVendor.BLOCKSTREAM,
            "jade:paired",
            droppedNameIds = setOf("jade:all"),
        )

        assertEquals(mapOf("other" to "Spending"), sut.loadPendingNames())
    }

    @Test
    fun `clearing a dropped mark leaves the others`() = test {
        sut.saveKnownDevicesMarkingDropped(emptyList(), null, HwWalletVendor.BLOCKSTREAM, "jade:one")
        sut.saveKnownDevicesMarkingDropped(emptyList(), null, HwWalletVendor.BLOCKSTREAM, "jade:two")

        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        sut.restoreDroppedJadeWalletIds(listOf("jade:paired"))

        sut.clearDroppedJadeWalletId("jade:one")
        sut.clearDroppedJadeWalletId("jade:paired")

        assertEquals(setOf("jade:two"), sut.loadDroppedJadeWalletIds())
        assertEquals(setOf("jade:two"), sut.loadBackedUpDroppedJadeWalletIds())
    }

    @Test
    fun `a rename is dated and a newer rename from another device names the paired wallet`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        rename("Mine")
        val mine = sut.backupRenames().getValue("jade:paired")
        assertEquals("Mine", mine.name)

        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Theirs", mine.updatedAt + 1)))

        assertEquals("Theirs", sut.loadKnownDevices().single().customLabel)
        assertEquals(mapOf("jade:paired" to HwWalletRename("Theirs", mine.updatedAt + 1)), sut.backupRenames())
    }

    @Test
    fun `an older or replayed rename changes nothing`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        rename("Mine")
        val mine = sut.backupRenames().getValue("jade:paired")

        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Older", mine.updatedAt - 1)))
        sut.applyRenames(mapOf("jade:paired" to mine.copy(name = "Same time")))

        assertEquals("Mine", sut.loadKnownDevices().single().customLabel)
    }

    @Test
    fun `a rename of a wallet not paired here waits as its pending name`() = test {
        sut.applyRenames(mapOf("jade:other" to HwWalletRename("Savings", 5)))

        assertEquals(mapOf("jade:other" to "Savings"), sut.loadPendingNames())
        assertEquals(mapOf("jade:other" to HwWalletRename("Savings", 5)), sut.backupRenames())
    }

    @Test
    fun `a second rename is dated after the first even when the clock went back`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Theirs", Long.MAX_VALUE - 1)))

        rename("Mine")

        assertEquals(HwWalletRename("Mine", Long.MAX_VALUE), sut.backupRenames().getValue("jade:paired"))
    }

    @Test
    fun `a merged rename of a paired wallet leaves no pending name behind`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        sut.restoreNames(mapOf("jade:paired" to "Theirs"))

        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Theirs", 5)))
        rename(null)

        assertTrue(sut.loadPendingNames().isEmpty())
        assertTrue(sut.backupSnapshot().isEmpty())
        assertTrue(sut.backupRenames().isEmpty())
    }

    @Test
    fun `an edit whose name the wallet no longer carries is not backed up`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        rename("Mine")

        sut.saveKnownDevices(listOf(jade.copy(customLabel = "Adopted")), vendor = HwWalletVendor.BLOCKSTREAM)

        assertTrue(sut.backupRenames().isEmpty())
    }

    @Test
    fun `an unchanged name dates nothing, so the other device's newer rename still applies`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Theirs", 5)))

        rename("Theirs")
        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Newer", 6)))

        assertEquals("Newer", sut.loadKnownDevices().single().customLabel)
    }

    @Test
    fun `a cleared name keeps its date, so an older name from a merge stays out`() = test {
        sut.saveKnownDevices(listOf(jade.copy(customLabel = "Old")), vendor = HwWalletVendor.BLOCKSTREAM)
        rename("Mine")
        val mine = sut.backupRenames().getValue("jade:paired")

        rename(null)
        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Older", mine.updatedAt)))

        assertEquals(null, sut.loadKnownDevices().single().customLabel)
    }

    @Test
    fun `a first name here yields to the other device's dated rename`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        rename("Jade")

        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Cold", 1)))

        assertEquals("Cold", sut.loadKnownDevices().single().customLabel)
    }

    @Test
    fun `a merged name never brings back one cleared here`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)
        rename("Mine")
        rename(null)

        sut.restoreNames(mapOf("jade:paired" to "Older"))

        assertTrue(sut.backupSnapshot().isEmpty())
    }

    @Test
    fun `a name held without a date yields only to a dated rename`() = test {
        sut.saveKnownDevices(listOf(jade.copy(customLabel = "Legacy")), vendor = HwWalletVendor.BLOCKSTREAM)

        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Jade", 0)))
        assertEquals("Legacy", sut.loadKnownDevices().single().customLabel)

        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Cold", 1)))
        assertEquals("Cold", sut.loadKnownDevices().single().customLabel)
    }

    @Test
    fun `a first name the other device dated earliest still names a wallet unnamed here`() = test {
        sut.saveKnownDevices(listOf(jade), vendor = HwWalletVendor.BLOCKSTREAM)

        sut.applyRenames(mapOf("jade:paired" to HwWalletRename("Jade", 0)))
        sut.restoreNames(mapOf("jade:paired" to "Jade"))

        assertEquals("Jade", sut.loadKnownDevices().single().customLabel)
        assertTrue(sut.loadPendingNames().isEmpty())
    }

    private suspend fun rename(name: String?) = sut.saveRename("jade:paired", name) { devices ->
        devices.map { it.copy(customLabel = name) }
    }
}
