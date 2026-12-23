package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PaykitUsdtProfileTest {
    companion object {
        private const val ADDRESS = "0x00000000000000000000000000000000000000Aa"
        private val HASH = "0x" + "DD".repeat(32)
    }

    @Test
    fun `units read only exact usdt amounts`() {
        assertEquals(1_500_000uL, PaykitUsdtProfile.units(PaykitUsdtProfile.amount(1_500_000uL)))
        assertNull(PaykitUsdtProfile.units(Amount("btc", "1")))
        assertNull(PaykitUsdtProfile.units(Amount("usdt", "0.0000001")))
    }

    @Test
    fun `an address is read bare or from v0_1's object and lowercased`() {
        assertEquals(ADDRESS.lowercase(), PaykitUsdtProfile.address(" $ADDRESS "))
        assertNull(PaykitUsdtProfile.address("0x123"))
        assertNull(PaykitUsdtProfile.address("0x" + "zz".repeat(20)))
    }

    @Test
    fun `a proof survives its json and names its log as the settlement`() {
        val proof = PaykitUsdtProfile.Proof("42161", HASH, "3", "0xsig")

        val parsed = PaykitUsdtProfile.Proof.parse(proof.json)

        assertEquals(proof.copy(transactionHash = HASH.lowercase()), parsed)
        assertContentEquals("42161:${HASH.lowercase()}:3".encodeToByteArray(), proof.settlementId)
    }

    @Test
    fun `a proof on another chain or with a malformed hash or index is refused`() {
        val proof = PaykitUsdtProfile.Proof("42161", HASH, "3", "0xsig")

        assertNull(PaykitUsdtProfile.Proof.parse(proof.copy(chainId = "1").json))
        assertNull(PaykitUsdtProfile.Proof.parse(proof.copy(transactionHash = "0x12").json))
        assertNull(PaykitUsdtProfile.Proof.parse(proof.copy(receiptLogIndex = "-1").json))
        assertNull(PaykitUsdtProfile.Proof.parse(proof.copy(signature = "").json))
    }
}
