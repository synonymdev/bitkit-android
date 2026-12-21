package to.bitkit.utils

import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.fail

class ClipboardPromptValidatorTest {
    private val lnurl = "lnurl1dp68gurn8ghj7um9wfmxjcm99e3k7mf0v9cxj0m385ekvcenxc6r2c35xvukxefcv5mkvv34x5ekzd3e"

    @Test
    fun `an address-less request with an lnurl is offered without decoding`() = runTest {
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
            val supported = ClipboardPromptValidator.isSupported(input) {
                fail("An address-less LNURL request must not be resolved before consent: $input")
            }
            assertEquals(true, supported, input)
        }
    }

    @Test
    fun `an address-less lnurl request with a field the decoder refuses is not offered or decoded`() = runTest {
        for (fields in listOf(
            "req-pop=callback",
            "REQ-other",
            "label=a&label=b",
            "message=a&MESSAGE=b",
            "pop=a&pop=b",
            "label&label=b",
            "amount=&amount=1",
            "amount=0.00002&amount=0.00002",
            "amount=0",
            "amount=0.000",
            "amount=.",
            "amount=1e3",
            "amount=-1",
            "amount=0,5",
            "amount=0.000000000001",
        )) {
            for (input in listOf("bitcoin:?lightning=$lnurl&$fields", "bitcoin:?$fields&lightning=$lnurl")) {
                val supported = ClipboardPromptValidator.isSupported(input) {
                    fail("A refused LNURL request must not be decoded: $input")
                }
                assertEquals(false, supported, input)
            }
        }
    }

    @Test
    fun `an address-less lnurl request with fields the decoder accepts is offered without decoding`() = runTest {
        for (fields in listOf(
            "amount=0.00002",
            "amount=.5",
            "amount=5.",
            "amount=0000000001.5",
            "amount",
            "amount=0.000020000000000",
            "amount=0.00000000001",
            "amount=",
            "label=a&message=b&pop=c",
            "other=a&other=b",
        )) {
            val input = "bitcoin:?$fields&lightning=$lnurl"
            val supported = ClipboardPromptValidator.isSupported(input) {
                fail("An address-less LNURL request must not be resolved before consent: $input")
            }
            assertEquals(true, supported, input)
        }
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
        val twoLnurls = ClipboardPromptValidator.isSupported("bitcoin:?lightning=$lnurl&lightning=$lnurl") {
            decoded++
        }
        assertEquals(true, twoLnurls)
        assertEquals(1, decoded, "An address-less LNURL request must not be resolved before consent")
    }

    @Test
    fun `a lightning address or lnurl behind any-case wrappers is offered without decoding`() = runTest {
        for (input in listOf(
            "LIGHTNING:alice@example.com",
            "Lightning:alice@example.com",
            "bitkit://LIGHTNING:alice@example.com",
            "LIGHTNING:bitkit://$lnurl",
        )) {
            val supported = ClipboardPromptValidator.isSupported(input) {
                fail("A remote request must not be resolved before consent: $input")
            }
            assertEquals(true, supported, input)
        }
    }
}
