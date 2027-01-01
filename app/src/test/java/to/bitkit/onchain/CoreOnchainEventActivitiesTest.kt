package to.bitkit.onchain

import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.models.BalanceState
import to.bitkit.models.CloseToSavings
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

class CoreOnchainEventActivitiesTest : BaseUnitTest() {
    private val cacheStore = mock<CacheStore>()
    private val sut = CoreOnchainEventActivities({ mock() }, { mock() }, cacheStore)

    @Test
    fun `the sweeps saved with the balance are known`() = test {
        val saved = listOf(
            CloseToSavings(channelId = "closed", txid = "ABCD"),
            CloseToSavings(channelId = null, txid = "ef01"),
            CloseToSavings(channelId = "not swept", txid = null),
        )
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(balance = BalanceState(closesToSavings = saved))))
        assertEquals(mapOf("abcd" to "closed"), sut.sweepChannels())

        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        assertEquals(emptyMap(), sut.sweepChannels())
    }
}
