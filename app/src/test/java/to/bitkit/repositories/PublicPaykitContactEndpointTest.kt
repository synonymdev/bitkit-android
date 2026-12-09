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
}
