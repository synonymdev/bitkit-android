package to.bitkit.models

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.decode
import kotlinx.serialization.Serializable
import org.junit.Test
import org.junit.runner.RunWith
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.Currency
import to.bitkit.di.json
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.test.BaseAndroidTest
import to.bitkit.test.annotations.CoreServiceIntegration
import to.bitkit.test.annotations.DeviceIntegration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Compares ldk-node's reader of BOLT11 invoices with [Bolt11.parse], over the real bitkit-core. The invoices are signed
 * with throwaway keys, and the iOS app tests the same file.
 */
@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@CoreServiceIntegration
class InvoiceReadersCompareTest : BaseAndroidTest() {
    private val invoices = json.decodeFromString<Invoices>(
        InstrumentationRegistry.getInstrumentation().context.assets.open("bolt11-invoices.json").use {
            it.readBytes().decodeToString()
        },
    )

    @Test
    fun bothReadersReadEveryInvoiceAsItWasMade() = test {
        assertTrue(invoices.valid.size > 150)
        val differences = Differences()
        for (made in invoices.valid) {
            for (text in listOf(made.invoice, made.invoice.uppercase())) {
                val expected = Reading(
                    made.paymentHash,
                    made.amountMsat,
                    made.network,
                    made.timestamp,
                    made.expiry,
                    made.payee,
                )
                val core = readWithCore(text)
                val ldkNode = readWithLdkNodeOrNull(text)

                differences.add(made.name, ldkNode, core.reading)
                differences.addOthers("${made.name}, core against the invoice", expected, core.reading)
                if (ldkNode == null) continue
                val isExpired = Bolt11Invoice.fromStr(text).isExpired()
                if (isExpired != core.isExpired) differences.others += "${made.name}, expired: $isExpired"
                val hints = hintsWithLdkNode(text)
                if (made.routeHintChannelIds != hints) differences.others += "${made.name}, hints: $hints"
            }
        }

        assertEquals(
            Differences(
                otherPayee = mutableSetOf(
                    "zero expiry",
                    "expiry with a zero digit in front",
                    "final CLTV delta with a zero digit in front",
                ),
                coreOnly = mutableSetOf(
                    "zero expiry, payee named",
                    "expiry with a zero digit in front, payee named",
                    "final CLTV delta with a zero digit in front, payee named",
                ),
            ),
            differences,
        )
    }

    /** Text that is no invoice, or an unusual one. Both readers refuse the same, but for the named ones. */
    @Test
    fun bothReadersRefuseTheSameUnusualTexts() = test {
        val differences = Differences()
        for (other in invoices.other) {
            val core = runSuspendCatching { readWithCore(other.text).reading }.getOrNull()
            differences.add(other.name, readWithLdkNodeOrNull(other.text), core)
            // All are signed with the key the valid ones are signed with
            if (core != null && core.payee != invoices.valid.first().payee) differences.others += "${other.name}, payee"
        }

        assertEquals(
            Differences(
                otherPayee = mutableSetOf("leading zeros"),
                coreOnly = mutableSetOf("leading zeros, payee named"),
                ldkNodeOnly = mutableSetOf(
                    // Bitkit has no simnet
                    "simnet",
                    // A signed amount of zero. Core gives 0 for it as for none, so the reader refuses it
                    "zero amount",
                    "zero with multiplier",
                    // Core verifies the recovered key, which refuses a high S. ldk-node only recovers it
                    "high S",
                ),
            ),
            differences,
        )
    }

    /**
     * Where the two readers differ. ldk-node checks the signature over what it would write itself, and core over the
     * text that was signed. A text in another form than ldk-node writes, with a zero in front of a number, gives it a
     * key that signed nothing ([otherPayee]), and it refuses the text when the payee is named ([coreOnly]).
     */
    private data class Differences(
        val otherPayee: MutableSet<String> = mutableSetOf(),
        val coreOnly: MutableSet<String> = mutableSetOf(),
        val ldkNodeOnly: MutableSet<String> = mutableSetOf(),
        val others: MutableSet<String> = mutableSetOf(),
    ) {
        fun add(name: String, ldkNode: Reading?, core: Reading?) {
            when {
                ldkNode == null && core != null -> coreOnly += name
                ldkNode != null && core == null -> ldkNodeOnly += name
                ldkNode != null && core != null -> {
                    if (ldkNode.payee != core.payee) otherPayee += name
                    addOthers("$name, ldk-node against core", ldkNode.copy(payee = core.payee), core)
                }
            }
        }

        fun addOthers(name: String, expected: Reading, actual: Reading) {
            if (expected != actual) others += "$name: $expected, $actual"
        }
    }

    /** Made by the Spark SDK on a local regtest, for 1,011 sats. Its hint is the channel of Spark's provider. */
    @Test
    fun bothReadersReadAnInvoiceOfSpark() = test {
        val core = readWithCore(SPARK_INVOICE).reading

        assertEquals(readWithLdkNode(SPARK_INVOICE), core)
        assertEquals(1_011_000uL, core.amountMsat)
        assertEquals("regtest", core.network)
        assertEquals(listOf(PROVIDER_CHANNEL), hintsWithLdkNode(SPARK_INVOICE))
    }

    private fun hintsWithLdkNode(text: String): List<ULong> =
        Bolt11Invoice.fromStr(text).routeHints().flatten().map { it.shortChannelId }

    private fun readWithLdkNodeOrNull(text: String): Reading? = runCatching { readWithLdkNode(text) }.getOrNull()

    private fun readWithLdkNode(text: String): Reading {
        val invoice = Bolt11Invoice.fromStr(text)
        return Reading(
            paymentHash = invoice.paymentHash(),
            amountMsat = invoice.amountMilliSatoshis(),
            network = when (invoice.currency()) {
                Currency.BITCOIN -> "bitcoin"
                Currency.BITCOIN_TESTNET -> "testnet"
                Currency.SIGNET -> "signet"
                Currency.REGTEST -> "regtest"
                Currency.SIMNET -> "simnet"
            },
            timestamp = invoice.secondsSinceEpoch(),
            expiry = invoice.expiryTimeSeconds(),
            payee = invoice.recoverPayeePubKey(),
        )
    }

    private suspend fun readWithCore(text: String): CoreReading {
        val values = Bolt11.parse(text)
        val invoice = (decode(text.lowercase()) as Scanner.Lightning).invoice
        return CoreReading(
            reading = Reading(
                paymentHash = values.paymentHash,
                amountMsat = values.amountMsat,
                network = values.network.name.lowercase(),
                timestamp = invoice.timestampSeconds,
                expiry = invoice.expirySeconds,
                payee = checkNotNull(invoice.payeeNodeId).toHex(),
            ),
            isExpired = invoice.isExpired,
        )
    }

    private data class Reading(
        val paymentHash: String,
        val amountMsat: ULong?,
        val network: String,
        val timestamp: ULong,
        val expiry: ULong,
        val payee: String,
    )

    private class CoreReading(val reading: Reading, val isExpired: Boolean)

    @Serializable
    private class Invoices(val valid: List<Made>, val other: List<Other>)

    @Serializable
    private class Made(
        val name: String,
        val invoice: String,
        val paymentHash: String,
        val amountMsat: ULong?,
        val network: String,
        val timestamp: ULong,
        val expiry: ULong,
        val payee: String,
        val routeHintChannelIds: List<ULong>,
    )

    @Serializable
    private class Other(val name: String, val text: String)

    private companion object {
        const val SPARK_INVOICE =
            "lnbcrt10110n1p4nvvfmdqqnp4qfkv45nk9h6gv46n77kuge9vmwu6u3gf6repp9ufhyv5rnlqueexzpp578qak5y6xfr0gn28ek" +
                "t78hvv7kr25akqr09wwh3hx86ca6k5yftssp5lryqfglxlsrsh0tsrhtczjvw6qcevdff2atzvs3pnlmejahcz9es9qyysgqcqzp" +
                "2xqyz5vqrzjqvf7u49nud0w6dmjfryruacqf9e28qr67ey2yt4paz5aythchxs3cqqqqyqqtssqquqqqqlgqqqqqqqqfqeuy4d8w" +
                "mga3vc7xk702f7wggaq5m8yq4t3xk83nze77melpm9cq5wj0uka7kqjg0aykm602wjz2phxkcvj5xguevs9w32cjz5ce90nsqn30" +
                "3r0"

        /** 1x1474x7 */
        const val PROVIDER_CHANNEL = 1_099_608_227_847uL
    }
}
