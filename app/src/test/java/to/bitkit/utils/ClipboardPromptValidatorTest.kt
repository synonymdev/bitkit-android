package to.bitkit.utils

import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

class ClipboardPromptValidatorTest {
    private val lnurl = "lnurl1dp68gurn8ghj7um9wfmxjcm99e3k7mf0v9cxj0m385ekvcenxc6r2c35xvukxefcv5mkvv34x5ekzd3e"

    @Test
    fun `an address-less request with an lnurl is offered without resolving it`() = runTest {
        for (input in listOf(
            "bitcoin:?lightning=$lnurl",
            "BITCOIN:?lightning=$lnurl",
            "bitkit://bitcoin:?lightning=$lnurl",
            "lightning:bitcoin:?lightning=$lnurl",
            "LIGHTNING:bitcoin:?lightning=$lnurl",
            "lnurl:bitcoin:?lightning=$lnurl",
            "lightning:lightning:bitcoin:?lightning=$lnurl",
            "lightning: bitkit://bitcoin:?lightning=$lnurl",
        )) {
            assertEquals(true, isOfferedWithoutResolving(input), input)
        }
    }

    @Test
    fun `an address-less lnurl request is offered when the decoder accepts its fields with an address`() = runTest {
        val query = "label=a&label=b&lightning=$lnurl"
        for (accepts in listOf(true, false)) {
            val decoded = mutableListOf<String>()
            val supported = ClipboardPromptValidator.isSupported("bitcoin:?$query") {
                decoded += it
                check(accepts)
            }
            assertEquals(accepts, supported)
            assertEquals(listOf("bitcoin:$PLACEHOLDER_ADDRESS?$query"), decoded)
        }
    }

    @Test
    fun `an address-less lnurl request with an amount the decoder refuses is not offered`() = runTest {
        for (amount in listOf("0", "0.000", ".", "1e3", "-1", "0,5", "0.000000000001")) {
            for (input in listOf(
                "bitcoin:?lightning=$lnurl&amount=$amount",
                "bitcoin:?AMOUNT=$amount&lightning=$lnurl",
            )) {
                assertEquals(false, isOfferedWithoutResolving(input), input)
            }
        }
        for (amount in listOf("", "0.00002", ".5", "5.", "0000000001.5", "0.000020000000000", "0.00000000001")) {
            val input = "bitcoin:?amount=$amount&lightning=$lnurl"
            assertEquals(true, isOfferedWithoutResolving(input), input)
        }
    }

    /** Validates [input] with a decoder that accepts everything, and checks it only gets a URI with an address. */
    private suspend fun isOfferedWithoutResolving(input: String): Boolean {
        val decoded = mutableListOf<String>()
        val supported = ClipboardPromptValidator.isSupported(input) { decoded += it }
        assertEquals(emptyList(), decoded.filterNot { it.startsWith("bitcoin:$PLACEHOLDER_ADDRESS?") }, input)
        return supported
    }

    @Test
    fun `a request the decoder reads only through its lnurl fallback is not offered or decoded`() = runTest {
        val address = "bcrt1qr289x0fhg62672e8urudfnxnsr8tcax64xk2vk"
        var decoded = 0
        for (input in listOf(
            "lightning: bitcoin:$address?lightning=$lnurl",
            "lightning: bitcoin:?bcrt=$address&lightning=$lnurl",
            "lightning: bitcoin:$address?lightning=$lnurl&req-pop=callback",
        )) {
            val supported = ClipboardPromptValidator.isSupported(input) { decoded++ }
            assertEquals(false, supported, input)
        }
        assertEquals(0, decoded, "A request the decoder reads through its LNURL fallback must not be decoded")
    }

    @Test
    fun `an address-less request with a segwit fallback or two invoices is not resolved early`() = runTest {
        var decoded = 0
        val fallback = ClipboardPromptValidator.isSupported(
            "bitcoin:?bcrt=bcrt1qr289x0fhg62672e8urudfnxnsr8tcax64xk2vk&lightning=$lnurl"
        ) { decoded++ }
        assertEquals(true, fallback)
        assertEquals(1, decoded)

        // bitkit-core reads the first of two Lightning values, so the request is left to it.
        assertEquals(true, isOfferedWithoutResolving("bitcoin:?lightning=$lnurl&lightning=$lnurl"))
    }

    @Test
    fun `a lightning address or lnurl behind any-case wrappers is offered without decoding`() = runTest {
        for (input in listOf(
            "LIGHTNING:alice@example.com",
            "Lightning:alice@example.com",
            "bitkit://LIGHTNING:alice@example.com",
            "LIGHTNING:bitkit://$lnurl",
        )) {
            var decoded = 0
            val supported = ClipboardPromptValidator.isSupported(input) { decoded++ }
            assertEquals(true, supported, input)
            assertEquals(0, decoded, "A remote request must not be resolved before consent: $input")
        }
    }

    private companion object {
        const val PLACEHOLDER_ADDRESS = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    }
}
