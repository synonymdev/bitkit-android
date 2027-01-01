package to.bitkit.services

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import breez_sdk_spark.Bolt11InvoiceDetails
import breez_sdk_spark.BreezSdk
import breez_sdk_spark.ConnectRequest
import breez_sdk_spark.InputType
import breez_sdk_spark.Seed
import breez_sdk_spark.connect
import breez_sdk_spark.defaultConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.di.json
import to.bitkit.test.annotations.DeviceIntegration
import java.io.File
import java.security.SecureRandom
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import breez_sdk_spark.Network as SparkNetwork

/**
 * Looks for a Spark address in the route hints of real invoices, read by the SDK's own parser. A restored wallet may
 * pay an invoice again only without one, so a parser that prints a hint another way must fail here. The parser belongs
 * to a connected wallet: a new one with nothing in it, on Spark's hosted regtest, so this needs the network.
 */
@RunWith(AndroidJUnit4::class)
@DeviceIntegration
class SparkInvoiceHintsTest {
    private val invoices = json.decodeFromString<Invoices>(
        InstrumentationRegistry.getInstrumentation().context.assets.open("bolt11-invoices.json").use {
            it.readBytes().decodeToString()
        },
    )

    @Test
    fun theSparkAddressOfAnInvoiceIsFoundInItsHints() = withSdk { sdk ->
        val withAddress = invoices.valid.filter { SPARK_ADDRESS_HINT in it.routeHintChannelIds }
        assertTrue(withAddress.size > 10)
        assertTrue(invoices.valid.any { it.routeHintChannelIds.isNotEmpty() && it !in withAddress })

        for (made in invoices.valid) {
            val details = sdk.read(made.invoice)
            val channels = details.routingHints.flatMap { it.hops }
                .map { SparkService.shortChannelIdOf(it.shortChannelId) }

            assertEquals(made.routeHintChannelIds, channels, made.name)
            assertEquals(made in withAddress, SparkService.hasSparkAddressHint(details), made.name)
        }
    }

    /** Its one hint is the channel of Spark's provider. */
    @Test
    fun anInvoiceOfSparkHasAHintAndNoSparkAddress() = withSdk { sdk ->
        val details = sdk.read(SPARK_INVOICE)

        assertEquals(1, details.routingHints.flatMap { it.hops }.size)
        assertFalse(SparkService.hasSparkAddressHint(details))
    }

    private suspend fun BreezSdk.read(bolt11: String): Bolt11InvoiceDetails =
        (parse(bolt11) as InputType.Bolt11Invoice).v1

    private fun withSdk(block: suspend (BreezSdk) -> Unit): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val storage = File(context.cacheDir, "spark-invoice-hints-${System.nanoTime()}").apply { mkdirs() }
        val config = SparkService.configure(defaultConfig(SparkNetwork.REGTEST), apiKey = null, isExiting = false)
        val entropy = ByteArray(ENTROPY_BYTES).also { SecureRandom().nextBytes(it) }
        try {
            val sdk = connect(ConnectRequest(config, Seed.Entropy(entropy), storage.path))
            try {
                block(sdk)
            } finally {
                sdk.disconnect()
            }
        } finally {
            storage.deleteRecursively()
        }
    }

    @Serializable
    private class Invoices(val valid: List<Made>)

    @Serializable
    private class Made(val name: String, val invoice: String, val routeHintChannelIds: List<ULong>)

    private companion object {
        const val ENTROPY_BYTES = 16

        /** The channel id under which spark-sdk puts a Spark address into an invoice. */
        const val SPARK_ADDRESS_HINT = 17_592_187_092_992_000_001uL

        /** Made by the Spark SDK on a local regtest. */
        const val SPARK_INVOICE =
            "lnbcrt10110n1p4nvvfmdqqnp4qfkv45nk9h6gv46n77kuge9vmwu6u3gf6repp9ufhyv5rnlqueexzpp578qak5y6xfr0gn28ek" +
                "t78hvv7kr25akqr09wwh3hx86ca6k5yftssp5lryqfglxlsrsh0tsrhtczjvw6qcevdff2atzvs3pnlmejahcz9es9qyysgqcqzp" +
                "2xqyz5vqrzjqvf7u49nud0w6dmjfryruacqf9e28qr67ey2yt4paz5aythchxs3cqqqqyqqtssqquqqqqlgqqqqqqqqfqeuy4d8w" +
                "mga3vc7xk702f7wggaq5m8yq4t3xk83nze77melpm9cq5wj0uka7kqjg0aykm602wjz2phxkcvj5xguevs9w32cjz5ce90nsqn30" +
                "3r0"
    }
}
