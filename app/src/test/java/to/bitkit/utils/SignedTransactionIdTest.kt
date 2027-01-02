package to.bitkit.utils

import org.junit.Test
import to.bitkit.repositories.OnchainSendInput
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SignedTransactionIdTest {
    private fun fixture() = requireNotNull(javaClass.getResourceAsStream("/hardware-signed-transaction.hex"))
        .bufferedReader().readText().trim()

    @Test
    fun `matches independently observed backend transaction and ignores witness bytes`() {
        val original = fixture()
        val expected = "605fe246a6d51450ecff51ac3d0415f8824964e06a60ed6e186fa163cf1e9d4e"
        assertEquals(expected, SignedTransactionId.fromHex(original))
        val withoutWitness = requireNotNull(javaClass.getResourceAsStream("/hardware-signed-transaction-legacy.hex"))
            .bufferedReader().readText().trim()
        assertEquals(expected, SignedTransactionId.fromHex(withoutWitness))
        val witnessChanged = original.hexToByteArray().also {
            it[it.size - 5] = (it[it.size - 5].toInt() xor 1).toByte()
        }
        assertEquals(expected, SignedTransactionId.fromHex(witnessChanged.toHexString()))
    }

    @Test
    fun `reads every input's coin and every output's script and amount`() {
        assertEquals(
            listOf(OnchainSendInput("167c8b8b6169007fd94edc121d606c829cbb5d6b51075bb0c664911848a0c5f7", 1u)),
            SignedTransactionId.decode(fixture()).inputs,
        )
        assertEquals(
            listOf(
                SignedTransaction.Output("0014f066a63663b0d464b31a7a88619beae011c3fb7b", 96_577uL),
                SignedTransaction.Output("001483ea855bb508cb08ed9e8cf9152d8927871c19aa", 1_000uL),
            ),
            SignedTransactionId.decode(fixture()).outputs,
        )
    }

    @Test
    fun `rejects truncated or trailing transaction data before persistence`() {
        assertFailsWith<IllegalArgumentException> { SignedTransactionId.fromHex(fixture().dropLast(2)) }
        assertFailsWith<IllegalArgumentException> { SignedTransactionId.fromHex(fixture() + "00") }
        assertFailsWith<IllegalArgumentException> { SignedTransactionId.fromHex("not-a-transaction") }
    }
}
