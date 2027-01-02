package to.bitkit.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import org.junit.Test
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SparkPayoutChainTest : BaseUnitTest() {
    companion object {
        private val SPENDER = "c1".repeat(32)
    }

    @Test
    fun `only a confirmed spend of a coin names its spender`() = test {
        val answers = listOf(
            (HttpStatusCode.OK to """{"spent":false}""") to null,
            (HttpStatusCode.OK to """{"spent":true,"txid":"$SPENDER","vin":0,"status":{"confirmed":false}}""") to null,
            (HttpStatusCode.OK to """{"spent":true,"txid":"","vin":0,"status":{"confirmed":true}}""") to null,
            (HttpStatusCode.OK to """{"spent":true,"txid":"ab","vin":0,"status":{"confirmed":true}}""") to null,
            (HttpStatusCode.NotFound to "Transaction not found") to null,
            (HttpStatusCode.ServiceUnavailable to "") to null,
            (HttpStatusCode.OK to """{"spent":true,"txid":"$SPENDER","status":{"confirmed":true}}""") to SPENDER,
        )
        for ((answer, spender) in answers) {
            val client = HttpClient(
                MockEngine { request ->
                    assertTrue(request.url.toString().endsWith("/tx/c0/outspend/3"))
                    respond(answer.second, answer.first)
                },
            )

            assertEquals(spender, SparkPayoutChain(client).confirmedSpender("c0", 3u), "$answer")
        }
    }
}
