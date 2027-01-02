package to.bitkit.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import org.junit.Test
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SparkPayoutChainTest : BaseUnitTest() {
    companion object {
        private val SPENDER = "c1".repeat(32)
        private val OWN = "c2".repeat(32)
        private const val TIP = 100
    }

    @Test
    fun `only the payment's own confirmed spend of a coin or a deep one of another names its spender`() = test {
        val answers = listOf(
            (HttpStatusCode.OK to """{"spent":false}""") to null,
            (HttpStatusCode.OK to """{"spent":true,"txid":"$SPENDER","vin":0,"status":{"confirmed":false}}""") to null,
            (HttpStatusCode.OK to """{"spent":true,"txid":"","vin":0,"status":{"confirmed":true}}""") to null,
            (HttpStatusCode.OK to """{"spent":true,"txid":"ab","vin":0,"status":{"confirmed":true}}""") to null,
            (HttpStatusCode.NotFound to "Transaction not found") to null,
            (HttpStatusCode.ServiceUnavailable to "") to null,
            (HttpStatusCode.OK to spentAt(TIP - 4)) to null,
            (HttpStatusCode.OK to spentAt(TIP - 5)) to SPENDER,
        )
        for ((answer, spender) in answers) {
            val client = HttpClient(
                MockEngine { request ->
                    val url = request.url.toString()
                    if (url.endsWith("/blocks/tip/height")) return@MockEngine respond("$TIP\n")
                    assertTrue(url.endsWith("/tx/c0/outspend/3"))
                    respond(answer.second, answer.first)
                },
            )

            assertEquals(spender, SparkPayoutChain(client).confirmedSpender("c0", 3u, OWN), "$answer")
        }
    }

    @Test
    fun `without the chain's height only the payment's own spend of a coin counts`() = test {
        val client = HttpClient(
            MockEngine { request ->
                val isSpend = "outspend" in request.url.toString()
                if (isSpend) respond(spentAt(1)) else respond("", HttpStatusCode.ServiceUnavailable)
            },
        )

        assertNull(SparkPayoutChain(client).confirmedSpender("c0", 3u, OWN))
        assertEquals(SPENDER, SparkPayoutChain(client).confirmedSpender("c0", 3u, SPENDER.uppercase()))
    }

    @Test
    fun `blocks added or taken away while the spend of a coin is read don't count as its confirmations`() = test {
        for ((before, after) in listOf(TIP to TIP + 1, TIP + 1 to TIP)) {
            var tip = before
            val client = HttpClient(
                MockEngine { request ->
                    if (request.url.toString().endsWith("/blocks/tip/height")) return@MockEngine respond("$tip")
                    tip = after
                    respond(spentAt(TIP - 4))
                },
            )

            assertNull(SparkPayoutChain(client).confirmedSpender("c0", 3u, OWN), "$before, then $after")
        }
    }

    private fun spentAt(height: Int) =
        """{"spent":true,"txid":"$SPENDER","status":{"confirmed":true,"block_height":$height}}"""
}
