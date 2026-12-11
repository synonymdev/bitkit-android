package to.bitkit.repositories

import com.synonym.bitkitcore.PaykitEndpoint
import com.synonym.bitkitcore.PaykitEndpointFilter
import com.synonym.bitkitcore.PaykitEndpointSkip
import com.synonym.bitkitcore.SkippedPaykitEndpoint
import com.synonym.bitkitcore.paykitRouteFilterEndpoints
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.Network
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PublicPaykitContactEndpointTest {
    private lateinit var core: MockedStatic<*>
    private val filtered = mutableListOf<PaykitEndpoint>()

    @Before
    fun setUp() {
        core = mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt"))
        core.`when`<PaykitEndpointFilter> { paykitRouteFilterEndpoints(any(), any()) }.thenAnswer {
            val endpoints = it.getArgument<List<PaykitEndpoint>>(0)
            filtered += endpoints
            PaykitEndpointFilter(
                routable = emptyList(),
                skipped = endpoints.map { e -> SkippedPaykitEndpoint(e, PaykitEndpointSkip.UNKNOWN_IDENTIFIER) },
            )
        }
    }

    @After
    fun tearDown() = core.close()

    @Test
    fun `a skipped endpoint is filtered by its value, not its payload`() {
        val methodId = MethodId.P2wpkh.rawValueForNetwork(Network.REGTEST)
        val endpoint = PublicPaykitRepo.parseContactEndpoint(
            methodId = methodId,
            endpointData = """{"value":""}""",
            network = Network.REGTEST,
        )

        assertNull(endpoint)
        assertEquals(listOf(PaykitEndpoint(methodId, "")), filtered)
    }

    @Test
    fun `address-less uris are skipped and the contact's other endpoints stay`() {
        val invoice = "lnbcrt1example"
        val address = "bcrt1qr289x0fhg62672e8urudfnxnsr8tcax64xk2vk"
        val onchain = MethodId.P2wpkh.rawValueForNetwork(Network.REGTEST)
        fun parse(methodId: String, value: String) = PublicPaykitRepo.parseContactEndpoint(
            methodId = methodId,
            endpointData = """{"value":"$value"}""",
            network = Network.REGTEST,
        )

        // A wrapped invoice whose amount the invoice does not state leaves the Savings address.
        val savings = listOfNotNull(
            parse(MethodId.Bolt11.rawValue, "bitcoin:?lightning=$invoice&amount=0.5"),
            parse(MethodId.Lnurl.rawValue, "lightning:bitcoin:?lightning=lnurl1example"),
            parse(MethodId.Lnurl.rawValue, "lightning: bitcoin:$address?lightning=lnurl1example"),
            parse(onchain, address),
        )
        assertEquals(listOf(address), savings.map { it.value })

        // A wrapped segwit address leaves the Lightning invoice.
        val spending = listOfNotNull(
            parse(onchain, "BITCOIN:?bcrt=$address&lightning=$invoice"),
            parse(MethodId.Bolt11.rawValue, invoice),
        )
        assertEquals(listOf(invoice), spending.map { it.value })
        assertEquals(emptyList(), filtered)
    }
}
