@file:OptIn(ExperimentalTime::class)

package to.bitkit.models

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.time.ExperimentalTime

class PaykitPaymentStateBackupTest {
    @Test
    fun `shared active operation survives payment backup reader writer roundtrip`() {
        val wire = """
            {"subscriptions":{},"pendingProofs":[],"activeOnchainAttempt":{"version":1,"wallet":{"kind":"software","network":"regtest","binding":"${"ab".repeat(
            32
        )}","sourceIndex":"0"},"attemptId":"00000000-0000-4000-8000-000000000001","requestId":null,"orderId":null,"payerIdentity":null,"address":"bcrt1qrecipient","amountSats":"20000","isMaxAmount":false,"status":"unknown","txid":"${"cd".repeat(
            32
        )}","rejectionReason":null,"originalInputs":[{"txid":"${"ef".repeat(
            32
        )}","vout":"0"}],"candidateTxids":["${"cd".repeat(
            32
        )}"],"feeRateSatsPerVByte":"1","followup":null,"transfer":null}}
        """.trimIndent()
        val codec = Json { ignoreUnknownKeys = true }
        val decoded = codec.decodeFromString<PaykitPaymentStateBackup>(wire)
        assertContains(codec.encodeToString(decoded), "\"activeOnchainAttempt\"")
    }

    @Test
    fun `wallet envelope preserves core recovery data`() {
        val fixture = """
            {"version":1,"createdAt":1,"transfers":[],
             "usdtWallet":"{\"identity\":\"42161:wallet\",\"transfers\":[]}"}
        """.trimIndent()
        val decoded = Json.decodeFromString<WalletBackupV1>(fixture)
        assertEquals("""{"identity":"42161:wallet","transfers":[]}""", decoded.usdtWallet)
        assertEquals(decoded, Json.decodeFromString<WalletBackupV1>(Json.encodeToString(decoded)))
        val withoutUsdt = """{"version":1,"createdAt":1,"transfers":[]}"""
        assertEquals(null, Json.decodeFromString<WalletBackupV1>(withoutUsdt).usdtWallet)
    }
}
