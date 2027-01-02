package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import org.junit.Test
import org.lightningdevkit.ldknode.Network
import to.bitkit.ext.toHex
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// The same vectors as the iOS twin's PaykitBitcoinTests, so both apps write and read the same bytes.
class PaykitBitcoinTest {
    companion object {
        private const val SCRIPT = "0014751e76e8199196d454941c45d1b3a323f1433bd6"
    }

    private fun btc(value: String) = Amount(PaykitBitcoin.ASSET, value)

    @Test
    fun `sats become an exact bitcoin amount and read back`() {
        val cases = listOf(
            0uL to "0",
            1uL to "0.00000001",
            1000uL to "0.00001",
            100_000_000uL to "1",
            150_000_000uL to "1.5",
            2_100_000_000_000_000uL to "21000000",
        )
        for ((sats, value) in cases) {
            val amount = PaykitBitcoin.amount(sats)
            assertEquals(btc(value), amount)
            assertEquals(sats, PaykitBitcoin.sats(amount))
            assertEquals(sats * 1000uL, PaykitBitcoin.msats(amount))
        }
    }

    @Test
    fun `an automatic payment may pay 1 percent or 5 sats in fees, whichever is higher`() {
        val cases = listOf(20uL to 5_000uL, 499uL to 5_000uL, 500uL to 5_000uL, 501uL to 5_010uL)
        for ((sats, cap) in cases) {
            assertEquals(cap, PaykitBitcoin.automaticFeeCapMsats(sats), "$sats sats")
        }
    }

    @Test
    fun `msats read every fraction digit lightning carries`() {
        assertEquals(1uL, PaykitBitcoin.msats(btc("0.00000000001")))
        assertEquals(100uL, PaykitBitcoin.msats(btc("0.000000001")))
        assertEquals(100_000_000_000uL, PaykitBitcoin.msats(btc("1")))
        assertEquals(1uL, PaykitBitcoin.msats(btc("0.000000000010")), "zeros past the last digit change nothing")
        assertEquals(700_000_000_000uL, PaykitBitcoin.msats(btc("007")))
    }

    @Test
    fun `a fraction of a sat is no whole sats but rounds up for a whole sat rail`() {
        assertNull(PaykitBitcoin.sats(btc("0.00000000001")))
        assertNull(PaykitBitcoin.sats(btc("0.00000001001")))
        assertEquals(1uL, PaykitBitcoin.satsRoundedUp(btc("0.00000000001")))
        assertEquals(1uL, PaykitBitcoin.satsRoundedUp(btc("0.00000001")))
        assertEquals(2uL, PaykitBitcoin.satsRoundedUp(btc("0.00000001001")))
        assertEquals(100_000_000uL, PaykitBitcoin.satsRoundedUp(btc("1")))
    }

    @Test
    fun `rounding up the largest millisat amount doesn't wrap to zero`() {
        assertEquals(18_446_744_073_709_552uL, PaykitBitcoin.satsRoundedUp(btc("184467440.73709551615")))
        assertEquals(18_446_744_073_709_551uL, PaykitBitcoin.satsRoundedUp(btc("184467440.73709551")))
    }

    @Test
    fun `malformed and foreign amounts read nothing`() {
        assertNull(PaykitBitcoin.msats(Amount("usdt", "1")))
        val values = listOf(
            "", ".", "1.", ".5", "-1", "+1", "1e3", "1,5", "0x10", " 1", "1 ", "1.2.3", "١", "0.000000000001",
        )
        for (value in values) {
            assertNull(PaykitBitcoin.msats(btc(value)), value)
            assertNull(PaykitBitcoin.satsRoundedUp(btc(value)), value)
        }
    }

    @Test
    fun `amounts beyond ULong read nothing`() {
        assertEquals(ULong.MAX_VALUE, PaykitBitcoin.units("184467440.73709551615", 11))
        assertNull(PaykitBitcoin.units("184467440.73709551616", 11))
        assertNull(PaykitBitcoin.units("184467441", 11))
        assertNull(PaykitBitcoin.units("99999999999999999999999", 0))
        assertEquals(ULong.MAX_VALUE, PaykitBitcoin.units("184467440737.09551615", 8))
        assertNull(PaykitBitcoin.units("184467440737.09551616", 8))
    }

    @Test
    fun `decimal string round trips exactly`() {
        for (digits in listOf(0, 8, 11)) {
            for (units in listOf(0uL, 1uL, 999uL, 1000uL, 123_456_789uL, ULong.MAX_VALUE)) {
                val text = PaykitBitcoin.decimalString(units, digits)
                assertEquals(units, PaykitBitcoin.units(text, digits), text)
                assertFalse(text.endsWith("."), text)
                assertFalse(text.contains(".") && text.endsWith("0"), text)
            }
        }
        assertEquals("0.00000000001", PaykitBitcoin.decimalString(1uL, 11))
    }

    @Test
    fun `on-chain identifiers name each network in the wallet's order`() {
        val networks = listOf(
            Network.BITCOIN to "bitcoin",
            Network.TESTNET to "testnet",
            Network.SIGNET to "signet",
            Network.REGTEST to "regtest",
        )
        for ((network, segment) in networks) {
            val identifiers = PaykitBitcoin.onchainIdentifiers(network)
            assertEquals(listOf("p2wpkh", "p2tr", "p2sh", "p2pkh").map { "btc-$segment-$it" }, identifiers)
            identifiers.forEach {
                assertTrue(PaykitBitcoin.isOnchain(it, network))
                assertFalse(PaykitBitcoin.isLightning(it))
            }
        }
        assertFalse(PaykitBitcoin.isOnchain("btc-bitcoin-p2wpkh", Network.REGTEST))
    }

    @Test
    fun `lightning identifiers are the same on every network`() {
        assertTrue(PaykitBitcoin.isLightning("btc-lightning-bolt11"))
        assertTrue(PaykitBitcoin.isLightning("btc-lightning-lnurl"))
        assertFalse(PaykitBitcoin.isLightning("btc-lightning-bolt12"))
        assertFalse(PaykitBitcoin.isOnchain("btc-lightning-bolt11", Network.BITCOIN))
    }

    @Test
    fun `endpoint support carries each rail's fraction digits`() {
        val support = PaykitBitcoin.endpointSupport(Network.REGTEST)
        assertEquals(
            listOf(
                "btc-lightning-bolt11",
                "btc-lightning-lnurl",
                "btc-regtest-p2wpkh",
                "btc-regtest-p2tr",
                "btc-regtest-p2sh",
                "btc-regtest-p2pkh",
            ),
            support.map { it.identifier },
        )
        assertEquals(listOf(11u, 11u, 8u, 8u, 8u, 8u), support.map { it.fractionDigits })
    }

    @Test
    fun `on-chain address prefix names its identifier`() {
        val cases = listOf(
            Triple("bcrt1qxyz", Network.REGTEST, "btc-regtest-p2wpkh"),
            Triple("bcrt1pxyz", Network.REGTEST, "btc-regtest-p2tr"),
            Triple("2N1xyz", Network.REGTEST, "btc-regtest-p2sh"),
            Triple("mxyz", Network.REGTEST, "btc-regtest-p2pkh"),
            Triple("nxyz", Network.REGTEST, "btc-regtest-p2pkh"),
            Triple("bc1qxyz", Network.BITCOIN, "btc-bitcoin-p2wpkh"),
            Triple("BC1QXYZ", Network.BITCOIN, "btc-bitcoin-p2wpkh"),
            Triple("bc1pxyz", Network.BITCOIN, "btc-bitcoin-p2tr"),
            Triple("3xyz", Network.BITCOIN, "btc-bitcoin-p2sh"),
            Triple("1xyz", Network.BITCOIN, "btc-bitcoin-p2pkh"),
            Triple("tb1qxyz", Network.TESTNET, "btc-testnet-p2wpkh"),
            Triple("lnbc1xyz", Network.BITCOIN, null),
            Triple("bc1qxyz", Network.REGTEST, null),
            Triple("3xyz", Network.REGTEST, null),
            Triple("mxyz", Network.BITCOIN, null),
        )
        for ((address, network, expected) in cases) {
            assertEquals(expected, PaykitBitcoin.onchainIdentifier(address, network), address)
        }
    }

    @Test
    fun `hex checks take ASCII digits only and txids in either case`() {
        val arabicIndicDigits = "\u0660".repeat(64)
        val json = "{\"data\":\"$arabicIndicDigits\",\"type\":\"bitcoin-bolt11-preimage\"}"
        assertNull(PaykitBitcoin.Proof.parse(json.toByteArray()))
        assertTrue(PaykitSpendingOnchain.isTxid("0F".repeat(32)))
        assertFalse(PaykitSpendingOnchain.isTxid(arabicIndicDigits))
    }

    @Test
    fun `a lightning proof round trips with lowercase hex`() {
        val preimage = "ab".repeat(32)
        val proof = PaykitBitcoin.Proof.Lightning(preimage)

        assertEquals("{\"data\":\"$preimage\",\"type\":\"bitcoin-bolt11-preimage\"}", proof.json.decodeToString())
        assertEquals(proof, PaykitBitcoin.Proof.parse(proof.json))
        assertContentEquals(proof.json, PaykitBitcoin.Proof.Lightning(preimage.uppercase()).json)
    }

    @Test
    fun `an on-chain proof names the script of the address paid`() {
        val script = PaykitBitcoin.script("bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4", Network.BITCOIN)
        assertEquals("0014751e76e8199196d454941c45d1b3a323f1433bd6", script)

        val proof = PaykitBitcoin.Proof.Onchain(checkNotNull(script))
        assertEquals("{\"script\":\"$script\",\"type\":\"bitcoin-onchain-script\"}", proof.json.decodeToString())
        assertEquals(proof, PaykitBitcoin.Proof.parse(proof.json))
        assertEquals("010014751e76e8199196d454941c45d1b3a323f1433bd6", proof.settlementId.toHex())
    }

    @Test
    fun `an on-chain proof's txid is a hint that names no other settlement`() {
        val txid = "0f".repeat(32)
        val hinted = PaykitBitcoin.Proof.Onchain(SCRIPT, txid.uppercase())

        assertEquals(
            "{\"script\":\"$SCRIPT\",\"txid\":\"$txid\",\"type\":\"bitcoin-onchain-script\"}",
            hinted.json.decodeToString(),
        )
        assertContentEquals(PaykitBitcoin.Proof.Onchain(SCRIPT).settlementId, hinted.settlementId)
    }

    @Test
    fun `an address counts only for the endpoint its script is of`() {
        val p2wpkh = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"
        val p2wsh = "bcrt1qqqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0scjhmyt"
        val p2tr = "bcrt1pqqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0sj9hjuh"
        val otherV1 = listOf(
            "bcrt1pqqqsyqcyq5rqwzqfpg9scrgwpugpzysnrp2g38",
            "bcrt1pqqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqgfzyvjz2f382z2f0u",
        )
        fun kinds(address: String) = PaykitBitcoin.onchainIdentifiers(Network.REGTEST)
            .filter { PaykitBitcoin.isAddress(it, address, Network.REGTEST) }

        assertEquals(listOf("btc-regtest-p2wpkh"), kinds(p2wpkh))
        assertEquals(listOf("btc-regtest-p2tr"), kinds(p2tr))
        (otherV1 + p2wsh + p2tr.dropLast(1)).forEach { assertEquals(emptyList(), kinds(it), it) }
    }

    @Test
    fun `the transaction an on-chain proof names isn't read`() {
        val hex = "ab".repeat(32)
        for (txid in listOf("\"$hex\"", "\"${hex.uppercase()}\"", "\"${hex.dropLast(1)}\"", "1", "null", "{}")) {
            val json = "{\"type\":\"bitcoin-onchain-script\",\"script\":\"$SCRIPT\",\"txid\":$txid}"
            assertEquals(PaykitBitcoin.Proof.Onchain(SCRIPT), PaykitBitcoin.Proof.parse(json.encodeToByteArray()), txid)
        }
    }

    @Test
    fun `a script is read only from an address of the network`() {
        val regtest = "bcrt1qw508d6qejxtdg4y5r3zarvary0c5xw7kygt080"

        assertEquals(SCRIPT, PaykitBitcoin.script(regtest, Network.REGTEST))
        assertEquals(SCRIPT, PaykitBitcoin.script(regtest.uppercase(), Network.REGTEST))
        assertNull(PaykitBitcoin.script(regtest, Network.BITCOIN))
        assertNull(PaykitBitcoin.script(regtest.dropLast(1) + "q", Network.REGTEST), "wrong checksum")
        assertNull(PaykitBitcoin.script("lnbcrt1invoice", Network.REGTEST))
    }

    @Test
    fun `malformed proof json reads nothing`() {
        val hex = "ab".repeat(32)
        val bodies = listOf(
            "{\"type\":\"bitcoin-bolt12-preimage\",\"data\":\"$hex\"}",
            "{\"type\":\"bitcoin-bolt11-preimage\",\"data\":\"${hex.dropLast(1)}\"}",
            "{\"type\":\"bitcoin-bolt11-preimage\",\"data\":\"${"zz".repeat(32)}\"}",
            "{\"type\":\"bitcoin-bolt11-preimage\",\"data\":\"${hex.uppercase()}\"}",
            "{\"type\":\"bitcoin-bolt11-preimage\"}",
            "{\"type\":\"bitcoin-onchain-txid\",\"data\":\"$hex\"}",
            "{\"type\":\"bitcoin-onchain-script\",\"data\":\"$SCRIPT\"}",
            "{\"type\":\"bitcoin-onchain-script\",\"script\":\"\"}",
            "{\"type\":\"bitcoin-onchain-script\",\"script\":\"${SCRIPT.dropLast(1)}\"}",
            "{\"type\":\"bitcoin-onchain-script\",\"script\":\"${SCRIPT.uppercase()}\"}",
            "{\"type\":\"bitcoin-onchain-script\",\"script\":14}",
            "not json",
        )
        bodies.forEach { assertNull(PaykitBitcoin.Proof.parse(it.encodeToByteArray()), it) }
    }

    @Test
    fun `lightning settlement ID is the SHA-256 of the preimage`() {
        val zero = PaykitBitcoin.Proof.Lightning("00".repeat(32))
        assertEquals("66687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902a591d0d5f2925", zero.settlementId.toHex())
        val preimage = ByteArray(32) { it.toByte() }
        val proof = PaykitBitcoin.Proof.Lightning(preimage.toHex())
        assertContentEquals(MessageDigest.getInstance("SHA-256").digest(preimage), proof.settlementId)
    }
}
