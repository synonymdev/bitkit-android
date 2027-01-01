package to.bitkit.models

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import to.bitkit.di.json
import kotlin.test.assertEquals

/** A phone with version 3.2.1 can restore, or merge with, the wallet backup this version writes. */
class ReleasedWalletBackupTest {
    private val full = requireNotNull(javaClass.getResourceAsStream("/wallet-full.json")).reader().readText()

    @Test
    fun `version 3_2_1 reads every field of the wallet backup this version writes`() {
        val written = json.encodeToString(json.decodeFromString<WalletBackupV1>(full))

        val read = json.encodeToJsonElement(json.decodeFromString<ReleasedWalletBackup>(written))

        val state = "paykitPaymentState"
        val attempt = "activeOnchainAttempt"
        val expected = json.parseToJsonElement(full).jsonObject.without("onchainReceiveIndexes").change(state) {
            it.change(attempt) { fields -> fields.without("isAmountFixed", "candidateAmounts", "candidateInputs") }
        }
        assertEquals<JsonElement>(expected, read)
    }

    @Test
    fun `the example has a transfer of every type`() {
        val types = json.decodeFromString<WalletBackupV1>(full).transfers.map { it.type }

        assertEquals(TransferType.entries.toList(), types)
    }

    private fun JsonObject.without(vararg keys: String) = JsonObject(filterKeys { it !in keys })

    private fun JsonObject.change(key: String, change: (JsonObject) -> JsonObject) =
        JsonObject(this + (key to change(getValue(key).jsonObject)))
}
