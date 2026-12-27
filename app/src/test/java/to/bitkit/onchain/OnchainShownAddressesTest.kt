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
import kotlin.test.assertNull

class OnchainShownAddressesTest : BaseUnitTest() {
    private val cache = CacheStore(InMemoryDataStore(AppCacheData()))
    private val sut = CachedOnchainShownAddresses(cache)

    @Test
    fun `the saved, the last shown and the told address count as shown`() = test {
        assertEquals(emptySet(), sut.shown().addresses)

        cache.setOnchainAddress("saved")
        sut.setLastShown("shown")
        sut.setTold("told", 5uL)

        assertEquals(setOf("saved", "shown", "told"), sut.shown().addresses)

        // The last shown address stays when the app moves on
        cache.invalidateReceiveOnchainAddress("saved")
        assertEquals(setOf("shown", "told"), sut.shown().addresses)
    }

    @Test
    fun `each payment takes its part of what was told, once`() = test {
        assertEquals(0uL, sut.takeTold("address", "aa", 600uL))
        sut.setTold("address", 1_000uL)

        assertEquals(600uL, sut.takeTold("address", "aa", 600uL))
        assertEquals(400uL, sut.takeTold("address", "bb", 600uL))
        assertEquals(0uL, sut.takeTold("address", "cc", 600uL))
        // Read again after a death
        assertEquals(600uL, sut.takeTold("address", "aa", 600uL))
        assertEquals(400uL, sut.takeTold("address", "bb", 600uL))
        assertEquals(0uL, sut.takeTold("other", "dd", 600uL))

        assertEquals(mapOf("aa" to 600uL, "bb" to 400uL), sut.shown().told?.taken)
    }

    @Test
    fun `more told about an address keeps what was taken, and another address starts over`() = test {
        sut.setTold("address", 1_000uL)
        sut.takeTold("address", "aa", 1_000uL)

        sut.setTold("address", 1_500uL)
        assertEquals(500uL, sut.takeTold("address", "bb", 800uL))
        // A lower reading takes nothing back
        sut.setTold("address", 100uL)
        assertEquals(1_500uL, sut.shown().told?.sats)

        sut.setTold("other", 300uL)
        assertEquals(OnchainToldReceipt("other", 300uL), sut.shown().told)
    }

    @Test
    fun `what was shown survives a restart and leaves the phone in no backup or log`() = test {
        sut.setLastShown("shown")
        sut.setTold("told", 5uL)
        sut.takeTold("told", "aa", 5uL)
        val stored = cache.data.first()

        assertEquals(stored, json.decodeFromString<AppCacheData>(json.encodeToString(stored)))
        listOf(stored.withoutDeviceOnlyFields(), stored.withoutPaymentDetails()).forEach {
            assertEquals("", it.lastShownOnchainAddress)
            assertNull(it.toldOnchainReceipt)
        }
    }
}
