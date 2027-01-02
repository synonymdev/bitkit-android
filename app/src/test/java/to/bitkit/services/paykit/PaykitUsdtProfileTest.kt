package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import org.junit.Test
import to.bitkit.models.PubkyPublicKeyFormat
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class PaykitUsdtProfileTest {
    companion object {
        private const val ADDRESS = "0x6813Eb9362372EEF6200f3b1dbC3f819671cBA69"
        private val HASH = "0x" + "1d".repeat(32)
        private val PROOF = PaykitUsdtProfile.Proof("42161", HASH, "2", "0x" + "1c".repeat(65))
    }

    @Test
    fun `units read only exact usdt amounts`() {
        assertEquals(1_500_000uL, PaykitUsdtProfile.units(PaykitUsdtProfile.amount(1_500_000uL)))
        assertNull(PaykitUsdtProfile.units(Amount("btc", "1")))
        assertNull(PaykitUsdtProfile.units(Amount("usdt", "0.0000001")))
    }

    @Test
    fun `an address is read bare, in one case or with its checksum, and lowercased`() {
        val digits = ADDRESS.drop(2)
        for (accepted in listOf(ADDRESS, "0x" + digits.lowercase(), "0x" + digits.uppercase())) {
            assertEquals(ADDRESS.lowercase(), PaykitUsdtProfile.address(accepted), accepted)
        }

        val refused = listOf(
            "0x6813eb9362372EEF6200f3b1dbC3f819671cBA69",
            "0x" + "0".repeat(40),
            digits,
            "0X" + digits.lowercase(),
            ADDRESS.dropLast(1),
            ADDRESS.dropLast(1) + "g",
            " $ADDRESS ",
            """{"chain_id":"42161","token":"0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9","value":"$ADDRESS"}""",
            "ethereum:0xfd086bc7cd5c481dcc9c85ebe478a1c0b69fcbb9@42161/transfer?address=$ADDRESS",
        )
        for (payload in refused) assertNull(PaykitUsdtProfile.address(payload), payload)
    }

    @Test
    fun `an identity is named by its public key without a prefix`() {
        val key = "6frao8w9ss5cn544qd64hynikrbr97ae1s5941c7ma5e1epifhgy"
        val identity = requireNotNull(PubkyPublicKeyFormat.toBytes(key))

        assertEquals(key, PaykitUsdtProfile.pubkyId(identity))
        assertNull(PaykitUsdtProfile.pubkyId(identity.copyOf(31)))
    }

    @Test
    fun `a proof survives its json and names its log as the settlement`() {
        assertEquals(PROOF, PaykitUsdtProfile.Proof.parse(PROOF.json))
        assertContentEquals("42161:$HASH:2".encodeToByteArray(), PROOF.settlementId)
    }

    @Test
    fun `a proof on another chain or spelled in another way is refused`() {
        val refused = listOf(
            PROOF.copy(chainId = "1"),
            PROOF.copy(transactionHash = HASH.uppercase().replace("0X", "0x")),
            PROOF.copy(transactionHash = HASH.drop(2)),
            PROOF.copy(receiptLogIndex = ""),
            PROOF.copy(receiptLogIndex = "-1"),
            PROOF.copy(receiptLogIndex = "02"),
            PROOF.copy(receiptLogIndex = "4294967296"),
            PROOF.copy(signature = PROOF.signature.dropLast(2)),
            PROOF.copy(signature = PROOF.signature.uppercase().replace("0X", "0x")),
        )
        for (proof in refused) assertNull(PaykitUsdtProfile.Proof.parse(proof.json), "$proof")

        val json = PROOF.json.decodeToString()
        val misspelled = listOf(
            json.replace("\"receipt_log_index\":\"2\"", "\"receipt_log_index\":2"),
            json.replace("\"chain_id\":\"42161\",", ""),
            json.replace("erc20-transfer-eip712", "erc20-transfer"),
        )
        for (other in misspelled) {
            assertNotEquals(json, other)
            assertNull(PaykitUsdtProfile.Proof.parse(other.encodeToByteArray()), other)
        }
    }
}
