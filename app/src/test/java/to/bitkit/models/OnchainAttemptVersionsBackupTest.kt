package to.bitkit.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.test.BaseUnitTest
import java.security.MessageDigest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val lenientJson = Json { ignoreUnknownKeys = true }

/** What each version of a payment pays and spends, in the backup both apps read. The iOS app reads the same file. */
class OnchainAttemptVersionsBackupTest : BaseUnitTest() {
    private val coinA = OnchainOutpoint("11".repeat(32), 0u)
    private val coinB = OnchainOutpoint("22".repeat(32), 1u)
    private val first = "ab".repeat(32)
    private val smaller = "cd".repeat(32)

    private val golden: String by lazy {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/active-onchain-attempt-versions-golden.json"))
            .readBytes()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals("9f004c1b5c9a7166da25b07c8da0e6add6140e9ae49188c9f58a19f2f74ca667", hash)
        bytes.decodeToString()
    }

    private fun backup(change: (JsonObject) -> JsonObject = { it }): WalletBackupV1 {
        val root = lenientJson.parseToJsonElement(golden).jsonObject
        val state = root.getValue("paykitPaymentState").jsonObject
        val attempt = change(state.getValue("activeOnchainAttempt").jsonObject)
        val changed = JsonObject(state + ("activeOnchainAttempt" to attempt))
        return lenientJson.decodeFromString(JsonObject(root + ("paykitPaymentState" to changed)).toString())
    }

    private fun WalletBackupV1.attempt() = requireNotNull(paykitPaymentState?.activeOnchainAttempt)

    private fun ActiveOnchainAttemptBackup.restore(): OnchainSendAttempt =
        restored("regtest", wallet.binding, "wallet0", 0)

    private fun restoredWith(field: String, json: String): OnchainSendAttempt =
        backup { JsonObject(it + (field to lenientJson.parseToJsonElement(json))) }.attempt().restore()

    @Test
    fun `the shared file keeps what each version pays and spends`() {
        val wire = backup().attempt()

        val attempt = wire.restore()

        assertFalse(attempt.hasFixedAmount)
        assertEquals(100_000uL, attempt.amountSats)
        assertEquals(100_000uL, attempt.amountOf(first))
        assertEquals(99_000uL, attempt.amountOf(smaller))
        assertEquals(setOf(coinA, coinB), attempt.inputsOf(first, stored = null))
        assertEquals(setOf(coinA), attempt.inputsOf(smaller, stored = null))
        assertEquals(wire, ActiveOnchainAttemptBackup.from(attempt, "regtest", wire.wallet.binding))
    }

    @Test
    fun `version 3_2_1 reads the shared file and finds a rate for every later version`() {
        val state = lenientJson.parseToJsonElement(golden).jsonObject.getValue("paykitPaymentState").jsonObject

        val old = lenientJson.decodeFromString<ReleasedAttempt>(state.getValue("activeOnchainAttempt").toString())

        assertTrue(old.candidateTxids.drop(1).all { it in old.candidateFeeRates.orEmpty() })
        assertEquals(old.feeRateSatsPerVByte, old.candidateFeeRates?.get(first))
        assertEquals("440", old.candidateMiningFees?.get(smaller))
        assertEquals("100000", old.amountSats)
        assertEquals(2, old.originalInputs?.size)
    }

    @Test
    fun `an attempt of an older app pays one amount and spends every original coin`() {
        val attempt = backup { JsonObject(it - setOf("isAmountFixed", "candidateAmounts", "candidateInputs")) }
            .attempt().restore()

        assertEquals(100_000uL, attempt.amountOf(smaller))
        assertEquals(setOf(coinA, coinB), attempt.inputsOf(smaller, stored = null))
        assertFalse(attempt.hasFixedAmount)
        val wire = ActiveOnchainAttemptBackup.from(attempt, "regtest", backup().attempt().wallet.binding)
        assertNull(wire.candidateAmounts)
        assertNull(wire.candidateInputs)
        assertNull(wire.isAmountFixed)
    }

    @Test
    fun `a wrong amount makes only that version unknown`() {
        val wrong = listOf(
            "7", "[]", "null", "{}",
            """{"$smaller": "0"}""", """{"$smaller": "100001"}""", """{"$smaller": 99000}""",
            """{"$smaller": null}""", """{"$smaller": "-1"}""", """{"$smaller": {}}""",
        )
        for (json in wrong) {
            val attempt = restoredWith("candidateAmounts", json)

            assertNull(attempt.amountOf(smaller), json)
            assertEquals(setOf(coinA), attempt.inputsOf(smaller, stored = null), json)
        }
        val other = "ef".repeat(32)
        assertNull(restoredWith("candidateAmounts", """{"$other": "5", "$smaller": "99000"}""").amountOf(other))
    }

    @Test
    fun `wrong inputs make only that version unknown`() {
        val coin = """{"txid": "${coinA.txid}", "vout": "0"}"""
        val wrong = listOf(
            "7", "[]", "null", "{}",
            """{"$smaller": []}""", """{"$smaller": [$coin, $coin]}""", """{"$smaller": $coin}""",
            """{"$smaller": [{"txid": "${coinA.txid}", "vout": 0}]}""",
            """{"$smaller": [{"txid": "${coinA.txid}"}]}""",
            """{"$smaller": [{"txid": "xy", "vout": "0"}]}""",
            """{"$smaller": [{"txid": "${coinA.txid}", "vout": "4294967296"}]}""",
        )
        for (json in wrong) {
            val attempt = restoredWith("candidateInputs", json)

            assertNull(attempt.inputsOf(smaller, stored = null), json)
            assertEquals(99_000uL, attempt.amountOf(smaller), json)
        }
    }

    @Test
    fun `versions that could not be read stay unknown in the next backup`() {
        val attempt = backup {
            JsonObject(it - "isAmountFixed" - "candidateAmounts" + ("candidateInputs" to JsonObject(emptyMap())))
        }.attempt().restore()

        val again = ActiveOnchainAttemptBackup.from(attempt, "regtest", backup().attempt().wallet.binding).restore()

        assertNull(again.inputsOf(smaller, stored = null))
        assertNull(again.amountOf(smaller))
    }

    @Test
    fun `a fixed amount that cannot be read counts as fixed`() {
        for (json in listOf("\"false\"", "0", "{}", "[]", "true")) {
            assertTrue(restoredWith("isAmountFixed", json).hasFixedAmount, json)
        }
        assertFalse(restoredWith("isAmountFixed", "false").hasFixedAmount)
        assertNotNull(backup { JsonObject(it + ("isAmountFixed" to JsonNull)) }.attempt().restore())
    }

    /** The wire model of version 3.2.1. */
    @Serializable
    private data class ReleasedAttempt(
        val version: Int = 1,
        val wallet: ActiveOnchainAttemptBackup.Wallet,
        val attemptId: String,
        val orderId: String? = null,
        val payerIdentity: String? = null,
        val address: String,
        val amountSats: String,
        val isMaxAmount: Boolean,
        val status: String,
        val txid: String? = null,
        val rejectionReason: String? = null,
        val originalInputs: List<ActiveOnchainAttemptBackup.Input>? = null,
        val candidateTxids: List<String> = emptyList(),
        val feeRateSatsPerVByte: String,
        val candidateFeeRates: Map<String, String>? = null,
        val candidateMiningFees: Map<String, String>? = null,
        val followup: ActiveOnchainAttemptBackup.Followup? = null,
        val transfer: JsonElement? = null,
        val sparkFunding: Boolean? = null,
    )
}
