package to.bitkit.repositories

import app.cash.turbine.test
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import org.junit.Test
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.ext.createChannelDetails
import to.bitkit.models.MethodId
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitReceivingMethodsRepoTest : BaseUnitTest() {
    private val sparkState = MutableStateFlow(SparkState())
    private val lightningState = MutableStateFlow(LightningState())
    private val onchain = listOf(MethodId.P2tr, MethodId.P2wpkh, MethodId.P2sh, MethodId.P2pkh)

    @Test
    fun `lists usdt while it is on, lightning while it can receive, and savings always`() = test {
        val cases = mapOf(
            (true to true) to listOf(MethodId.UsdtArbitrum, MethodId.Bolt11) + onchain,
            (true to false) to listOf(MethodId.UsdtArbitrum) + onchain,
            (false to true) to listOf(MethodId.Bolt11) + onchain,
            (false to false) to onchain,
        )

        cases.forEach { (state, expected) ->
            val (isUsdtEnabled, canReceive) = state
            val sut = createSut(isUsdtEnabled = isUsdtEnabled, canReceiveLightning = { canReceive })

            assertEquals(expected.map { it.rawValue }, sut.paykitReceivingMethods.first(), "$state")
        }
    }

    @Test
    fun `lists lightning as soon as spark connects, and no longer once an exit starts`() = test {
        val sut = createSut(isUsdtEnabled = false, canReceiveLightning = { sparkState.value.isUsable })

        sut.paykitReceivingMethods.test {
            assertFalse(MethodId.Bolt11.rawValue in awaitItem())

            sparkState.update { it.copy(isReady = true) }
            assertTrue(MethodId.Bolt11.rawValue in awaitItem())

            sparkState.update { it.copy(isExiting = true) }
            assertFalse(MethodId.Bolt11.rawValue in awaitItem())
        }
    }

    @Test
    fun `lightning takes in what the open channels can, and any amount while spark receives`() = test {
        val channel = createChannelDetails().copy(isChannelReady = true, inboundCapacityMsat = 5_000_999uL)
        lightningState.value = LightningState(
            channels = persistentListOf(channel, channel, channel.copy(isChannelReady = false)),
        )
        val sut = createSut(isUsdtEnabled = false, canReceiveLightning = { true })

        sut.lightningInboundSats.test {
            assertEquals(10_000uL, awaitItem())

            sparkState.update { it.copy(isReady = true) }
            assertNull(awaitItem())
        }
    }

    private fun createSut(isUsdtEnabled: Boolean, canReceiveLightning: () -> Boolean) = PaykitReceivingMethodsRepo(
        lightningRepo = mock {
            on { lightningState } doReturn lightningState
            on { canReceive() } doAnswer { canReceiveLightning() }
            on { canReceiveWithSpark() } doAnswer { sparkState.value.isUsable }
        },
        usdtPreferencesRepo = mock { on { enabled } doReturn flowOf(isUsdtEnabled) },
        sparkRepo = mock { on { state } doReturn sparkState },
    )
}
