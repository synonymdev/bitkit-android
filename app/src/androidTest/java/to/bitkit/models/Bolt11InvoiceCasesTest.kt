package to.bitkit.models

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.decode
import kotlinx.serialization.Serializable
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.di.json
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.test.BaseAndroidTest
import to.bitkit.test.annotations.CoreServiceIntegration
import to.bitkit.test.annotations.DeviceIntegration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Reads BOLT11 invoices with [Bolt11.parse], over the real bitkit-core. What is expected is what the invoice was made
 * with. ldk-node, which read invoices before, gave the same for the same text, except for the payee of a text with a
 * zero in front of a number, where it was wrong. The invoices are signed with throwaway keys, and the iOS app tests the
 * same file.
 */
@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@CoreServiceIntegration
class Bolt11InvoiceCasesTest : BaseAndroidTest() {
    private val invoices = json.decodeFromString<Invoices>(
        InstrumentationRegistry.getInstrumentation().context.assets.open("bolt11-invoices.json").use {
            it.readBytes().decodeToString()
        },
    )

    @Test
    fun everyInvoiceIsReadAsItWasMade() = test {
        assertTrue(invoices.valid.size > 150)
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

                assertEquals(expected, readWithCore(text), made.name)
            }
        }
    }

    /**
     * Text that is no invoice, or an unusual one. ldk-node read two that are refused: "simnet", a network Bitkit does
     * not have, and "zero amount", for which bitkit-core gives the same as for no amount.
     */
    @Test
    fun ofTheUnusualTextsOnlyAnAmountWithLeadingZerosIsRead() = test {
        val payees = invoices.other.mapNotNull { other ->
            runSuspendCatching { readWithCore(other.text) }.getOrNull()?.let { other.name to it.payee }
        }

        val signer = invoices.valid.first().payee
        assertEquals(mapOf("leading zeros" to signer, "leading zeros, payee named" to signer), payees.toMap())
    }

    /** Made by the Spark SDK on a local regtest, for 1,011 sats. */
    @Test
    fun anInvoiceOfSparkIsRead() = test {
        val reading = readWithCore(SPARK_INVOICE)

        assertEquals(1_011_000uL, reading.amountMsat)
        assertEquals("regtest", reading.network)
    }

    private suspend fun readWithCore(text: String): Reading {
        val values = Bolt11.parse(text)
        val invoice = (decode(text.lowercase()) as Scanner.Lightning).invoice
        return Reading(
            paymentHash = values.paymentHash,
            amountMsat = values.amountMsat,
            network = values.network.name.lowercase(),
            timestamp = invoice.timestampSeconds,
            expiry = invoice.expirySeconds,
            payee = checkNotNull(invoice.payeeNodeId).toHex(),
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
    }
}
