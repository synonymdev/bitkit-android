package to.bitkit.onchain

import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.models.BalanceState
import to.bitkit.models.CloseToSavings
import to.bitkit.repositories.LightningRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

class CoreOnchainEventActivitiesTest : BaseUnitTest() {
    private val lightningRepo = mock<LightningRepo> { on { knownSweepChannels() } doReturn emptyMap() }
    private val cacheStore = mock<CacheStore>()
    private val sut = CoreOnchainEventActivities({ mock() }, { mock() }, { lightningRepo }, cacheStore)

    @Test
    fun `the sweeps saved with the balance are known with a stopped node, beside those the node told`() = test {
        val saved = listOf(
            CloseToSavings(channelId = "closed", txid = "ABCD", sats = 1_000uL),
            CloseToSavings(channelId = null, txid = "ef01", sats = 1_000uL),
            CloseToSavings(channelId = "not swept", txid = null, sats = 1_000uL),
        )
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(balance = BalanceState(closesToSavings = saved))))
        assertEquals(mapOf("abcd" to "closed"), sut.sweepChannels())

        whenever(lightningRepo.knownSweepChannels()).thenReturn(mapOf("2345" to "other"))
        assertEquals(mapOf("abcd" to "closed", "2345" to "other"), sut.sweepChannels())

        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        assertEquals(mapOf("2345" to "other"), sut.sweepChannels())
    }
}
