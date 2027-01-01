package to.bitkit.models

import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.Scanner
import org.junit.Test
import to.bitkit.ext.runSuspendCatching
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The reader's own rules, with a stand-in for bitkit-core. `InvoiceReadersCompareTest` runs it over the real one. */
class Bolt11Test : BaseUnitTest() {
    private val asked = mutableListOf<String>()

    @Test
    fun `the prefix gives the exact amount in every unit`() {
        val amounts = mapOf(
            "lnbc11data" to 100_000_000_000uL,
            "lnbc20m1data" to 2_000_000_000uL,
            "lntb2500u1data" to 250_000_000uL,
            "lntbs15n1data" to 1_500uL,
            "lnbcrt10p1data" to 1uL,
            "lnbcrt9990p1data" to 999uL,
            "lnbc9678785340p1data" to 967_878_534uL,
            "lnbc0025u1data" to 2_500_000uL,
            "lnbc0u1data" to 0uL,
        )

        for ((invoice, msat) in amounts) assertEquals(msat, bolt11AmountMsat(invoice), invoice)
        for (network in listOf("lnbc", "lntb", "lntbs", "lnbcrt")) assertNull(bolt11AmountMsat("${network}1data"))
    }

    @Test
    fun `an amount that cannot be read exactly is refused`() {
        val invoices = listOf(
            "lnbc11p1data",
            "lnbc1p1data",
            "lnbcm1data",
            "lnbc25k1data",
            "lnbc25uu1data",
            "lnbc2u5u1data",
            "lnbc-25u1data",
            "lnbc٢٥u1data",
            "lnbc1844674407370955161610p1data",
            "lnbc1844674407370955162n1data",
            "lnbc184467440738m1data",
            "lnbc1844674411data",
            "lnsb25u1data",
        )

        for (invoice in invoices) assertTrue(runCatching { bolt11AmountMsat(invoice) }.isFailure, invoice)
    }

    @Test
    fun `an invoice is read with its exact amount beside core's rounded one`() = test {
        val values = Bolt11.parse(REGTEST_12345_MSAT) { scanned(it, sats = 13uL) }

        assertEquals(Bolt11("010203", 12_345uL, Network.REGTEST), values)
    }

    @Test
    fun `an invoice without an amount has none`() = test {
        assertNull(Bolt11.parse(AMOUNTLESS) { scanned(it, sats = 0uL) }.amountMsat)
    }

    @Test
    fun `an amount that differs from core's is refused`() = test {
        for (sats in listOf(0uL, 12uL, 14uL)) {
            assertTrue(runSuspendCatching { Bolt11.parse(REGTEST_12345_MSAT) { scanned(it, sats) } }.isFailure, "$sats")
        }
        assertTrue(runSuspendCatching { Bolt11.parse(AMOUNTLESS) { scanned(it, 1uL) } }.isFailure)
    }

    @Test
    fun `a signed amount of zero is refused, as core gives the same for no amount`() = test {
        assertTrue(runSuspendCatching { Bolt11.parse(ZERO_AMOUNT) { scanned(it, sats = 0uL) } }.isFailure)
        assertEquals(listOf(ZERO_AMOUNT), asked)
    }

    @Test
    fun `core gets an upper case invoice in lower case`() = test {
        assertEquals(12_345uL, Bolt11.parse(REGTEST_12345_MSAT.uppercase()) { scanned(it, sats = 13uL) }.amountMsat)
        assertEquals(listOf(REGTEST_12345_MSAT), asked)
    }

    @Test
    fun `core is not asked about anything but a bare invoice`() = test {
        val texts = listOf(
            REGTEST_12345_MSAT.take(20) + REGTEST_12345_MSAT.drop(20).uppercase(),
            REGTEST_12345_MSAT.uppercase().replaceFirst('K', '\u212A'),
            " $REGTEST_12345_MSAT",
            "$REGTEST_12345_MSAT\n",
            "lightning:$REGTEST_12345_MSAT",
            "bitcoin:?lightning=$REGTEST_12345_MSAT",
            REGTEST_12345_MSAT.dropLast(1) + "q",
            "lnbc@example.com",
            "",
        )

        for (text in texts) {
            assertTrue(runSuspendCatching { Bolt11.parse(text) { scanned(it, sats = 13uL) } }.isFailure, text)
        }
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `an answer of core that is no invoice is refused`() = test {
        val node = Scanner.NodeId("node", NetworkType.REGTEST)

        assertTrue(runSuspendCatching { Bolt11.parse(REGTEST_12345_MSAT) { node } }.isFailure)
    }

    private fun scanned(text: String, sats: ULong): Scanner {
        asked += text
        return Scanner.Lightning(
            LightningInvoice(
                bolt11 = text,
                paymentHash = byteArrayOf(1, 2, 3),
                amountSatoshis = sats,
                timestampSeconds = 1_700_000_000uL,
                expirySeconds = 3_600uL,
                isExpired = false,
                description = "",
                networkType = NetworkType.REGTEST,
                payeeNodeId = null,
            ),
        )
    }

    /** Signed with throwaway test keys. */
    private companion object {
        const val REGTEST_12345_MSAT =
            "lnbcrt123450p1pj48ugqdq8d4ekzaqpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyy" +
                "sjzgfpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzyse78x6fgvncy45c6rv9rnlys4958ym9c5wwsqrcagzhzgg0m" +
                "q3rsngztl34dxqwzuqw0m7cffdcfrkxkfkqredcdcrfr8s4ngk3kqfzsqt8pd85"
        const val AMOUNTLESS =
            "lnbcrt1pj48ugqdq9v9h8jpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyysjzgfpyys" +
                "jzgfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzys0q7uu402htk83ukam0cy24d3r2a3xt8rhl6hejx8ccmj0yfgymgqd36t" +
                "0kytfyk5zqcewl963m50zm3gwnhtav8vrddt2zjv2dxlnlcpk2alkg"
        const val ZERO_AMOUNT =
            "lnbc01pj48ugqpp5fd9vgzf3g6g0c4czp4c0numzjf8ah6a7xq5ltma2vq4xavz70ewqsp5qfl8yd8h59asn6pkxz52dg3gcervg" +
                "4vlrd3j36c7wuy90uf8f2fsdq8w3jhxaqcqzys9qrsgqurnqy9vnan5dasfea95268wdjkr6yy376jg9pdrnes8u943t9w48zu8t" +
                "d5mpy50dkepnjc2nkzjl8hsu0qq5ygws4ca3q8p33p03rvqpzm8acf"
    }
}
