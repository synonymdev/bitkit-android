package to.bitkit.repositories

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.models.MethodId
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

class PaykitReceivingMethodsRepoTest : BaseUnitTest() {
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
            val sut = PaykitReceivingMethodsRepo(
                lightningRepo = mock {
                    on { lightningState } doReturn MutableStateFlow(LightningState())
                    on { canReceive() } doReturn canReceive
                },
                usdtPreferencesRepo = mock { on { enabled } doReturn flowOf(isUsdtEnabled) },
            )

            assertEquals(expected.map { it.rawValue }, sut.paykitReceivingMethods.first(), "$state")
        }
    }
}
