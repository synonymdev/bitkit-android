package to.bitkit.onchain

import kotlinx.coroutines.flow.first
import org.junit.Test
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.di.json
import to.bitkit.repositories.withoutPaymentDetails
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import kotlin.test.assertEquals

class OnchainShownAddressesTest : BaseUnitTest() {
    private companion object {
        const val ADDRESS = "address"
    }

    private val cache = CacheStore(InMemoryDataStore(AppCacheData()))
    private val sut = CachedOnchainShownAddresses(cache)

    @Test
    fun `the saved, the last shown and the told address count as shown`() = test {
        assertEquals(emptySet(), sut.shown().addresses)

        cache.setOnchainAddress("saved")
        sut.setLastShown("shown")
        sut.tell("told", 5uL, emptyList())

        assertEquals(setOf("saved", "shown", "told"), sut.shown().addresses)

        // The last shown address stays when the app moves on
        cache.invalidateReceiveOnchainAddress("saved")
        assertEquals(setOf("shown", "told"), sut.shown().addresses)
    }

    @Test
    fun `each payment takes its part of what was told, once`() = test {
        assertEquals(0uL, take("aa", 600uL))
        assertEquals(1_000uL, sut.tell(ADDRESS, 1_000uL, emptyList()))

        assertEquals(600uL, take("aa", 600uL))
        assertEquals(400uL, take("bb", 600uL))
        assertEquals(0uL, take("cc", 600uL))
        // Read again after a death
        assertEquals(600uL, take("aa", 600uL))
        assertEquals(400uL, take("bb", 600uL))
        assertEquals(0uL, take("dd", 600uL, address = "other"))

        assertEquals(mapOf("aa" to 600uL, "bb" to 400uL, "cc" to 0uL), sut.shown().told.single().taken)
    }

    @Test
    fun `only what no activity paid and the screen did not tell is new`() = test {
        val announced = OnchainPaidActivity("aa", 600uL, isSeen = true)

        assertEquals(0uL, sut.tell(ADDRESS, 600uL, listOf(announced)))
        assertEquals(emptyList(), sut.shown().told)

        assertEquals(400uL, sut.tell(ADDRESS, 1_000uL, listOf(announced)))
        assertEquals(0uL, sut.tell(ADDRESS, 1_000uL, listOf(announced)))
        assertEquals(50uL, sut.tell(ADDRESS, 1_050uL, listOf(announced)))
        // A lower reading takes nothing back
        assertEquals(0uL, sut.tell(ADDRESS, 100uL, listOf(announced)))

        // Its next event leaves what was told about the other payment alone
        assertEquals(0uL, take("aa", 600uL, isSeen = true))
        assertEquals(450uL, take("bb", 450uL))
        assertEquals(0uL, take("cc", 70uL))
    }

    @Test
    fun `a payment that was listed before the screen told is not the one it told about`() = test {
        // A transfer is listed and never marked as seen
        val transfer = OnchainPaidActivity("aa", 600uL, isSeen = false)

        assertEquals(400uL, sut.tell(ADDRESS, 1_000uL, listOf(transfer)))

        assertEquals(0uL, take("aa", 600uL))
        assertEquals(400uL, take("bb", 400uL))
    }

    @Test
    fun `what was told at one address stays when another address is told about`() = test {
        sut.tell(ADDRESS, 1_000uL, emptyList())
        sut.tell("other", 300uL, emptyList())

        assertEquals(1_000uL, take("aa", 1_000uL))
        assertEquals(300uL, take("bb", 300uL, address = "other"))
    }

    @Test
    fun `the newest 20 receipts are kept`() = test {
        repeat(25) { sut.tell("address-$it", 5uL, emptyList()) }

        assertEquals((5..24).map { "address-$it" }, sut.shown().told.map { it.address })
    }

    private suspend fun take(txid: String, sats: ULong, isSeen: Boolean = false, address: String = ADDRESS) =
        sut.takeTold(mapOf(address to OnchainPaidActivity(txid, sats, isSeen)))

    @Test
    fun `what was shown survives a restart and leaves the phone in no backup or log`() = test {
        sut.setLastShown("shown")
        sut.tell("told", 5uL, emptyList())
        sut.takeTold(mapOf("told" to OnchainPaidActivity("aa", 5uL, isSeen = false)))
        val stored = cache.data.first()

        assertEquals(stored, json.decodeFromString<AppCacheData>(json.encodeToString(stored)))
        listOf(stored.withoutDeviceOnlyFields(), stored.withoutPaymentDetails()).forEach {
            assertEquals("", it.lastShownOnchainAddress)
            assertEquals(emptyList(), it.toldOnchainReceipts)
        }
    }
}
