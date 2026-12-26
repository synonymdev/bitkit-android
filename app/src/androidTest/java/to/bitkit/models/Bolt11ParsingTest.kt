package to.bitkit.models

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.decode
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.test.BaseAndroidTest
import to.bitkit.test.annotations.CoreServiceIntegration
import to.bitkit.test.annotations.DeviceIntegration
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fixed invoices read by [Bolt11] and by bitkit-core, to show where a switch to core would change a value. */
@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@CoreServiceIntegration
class Bolt11ParsingTest : BaseAndroidTest() {
    @Test
    fun readsEveryField() {
        assertEquals(invoice(2_500_000uL, Network.BITCOIN), Bolt11.parse(MAINNET_2500_SATS))
        assertEquals(invoice(12_345uL, Network.REGTEST), Bolt11.parse(REGTEST_12345_MSAT))
        assertEquals(invoice(1uL, Network.REGTEST), Bolt11.parse(REGTEST_1_MSAT))
        assertEquals(invoice(null, Network.REGTEST), Bolt11.parse(AMOUNTLESS))
        assertEquals(
            invoice(1_000uL, Network.REGTEST, listOf(111uL, 222uL, 333uL)),
            Bolt11.parse(ROUTE_HINTS),
        )
        assertEquals(invoice(1_000uL, Network.TESTNET), Bolt11.parse(TESTNET))
        assertEquals(invoice(1_000uL, Network.SIGNET), Bolt11.parse(SIGNET))
        assertEquals(invoice(1_000uL, null), Bolt11.parse(SIMNET))
    }

    @Test
    fun readsUpperCaseAndRejectsAnythingButABareInvoice() {
        assertEquals(Bolt11.parse(REGTEST_12345_MSAT), Bolt11.parse(REGTEST_12345_MSAT.uppercase()))
        for (text in listOf(MIXED_CASE, " $REGTEST_12345_MSAT ", "lightning:$REGTEST_12345_MSAT", BAD_CHECKSUM, "")) {
            assertTrue(runCatching { Bolt11.parse(text) }.isFailure, text)
        }
    }

    @Test
    fun coreAgreesOnTheHashNetworkExpiryAndDescription() = test {
        val mainnet = coreInvoice(MAINNET_2500_SATS)
        assertEquals(PAYMENT_HASH, mainnet.paymentHash.toHex())
        assertEquals(NetworkType.BITCOIN, mainnet.networkType)
        assertEquals(600uL, mainnet.expirySeconds)
        assertEquals("coffee", mainnet.description)
        assertEquals(2_500uL, mainnet.amountSatoshis)
        assertEquals(3_600uL, coreInvoice(AMOUNTLESS).expirySeconds)
        assertEquals(NetworkType.TESTNET, coreInvoice(TESTNET).networkType)
        assertEquals(NetworkType.SIGNET, coreInvoice(SIGNET).networkType)
        assertEquals(NetworkType.REGTEST, coreInvoice(REGTEST_1_MSAT).networkType)
    }

    @Test
    fun coreRoundsAmountsUpAndReportsNoAmountAsZero() = test {
        assertEquals(13uL, coreInvoice(REGTEST_12345_MSAT).amountSatoshis)
        assertEquals(1uL, coreInvoice(REGTEST_1_MSAT).amountSatoshis)
        assertEquals(0uL, coreInvoice(AMOUNTLESS).amountSatoshis)
        assertNull(Bolt11.parse(AMOUNTLESS).amountMsat)
    }

    @Test
    fun coreAcceptsTextThisParserRejectsAndRefusesSimnet() = test {
        for (text in listOf(MIXED_CASE, " $REGTEST_12345_MSAT ", "lightning:$REGTEST_12345_MSAT")) {
            assertEquals(PAYMENT_HASH, coreInvoice(text).paymentHash.toHex(), text)
        }
        assertTrue(runSuspendCatching { coreInvoice(SIMNET) }.isFailure)
        assertTrue(runSuspendCatching { coreInvoice(BAD_CHECKSUM) }.isFailure)
    }

    private suspend fun coreInvoice(text: String): LightningInvoice = assertIs<Scanner.Lightning>(decode(text)).invoice

    private fun invoice(amountMsat: ULong?, network: Network?, routeHintChannelIds: List<ULong> = emptyList()) =
        Bolt11(PAYMENT_HASH, amountMsat, network, routeHintChannelIds)

    /** Signed with throwaway test keys, timestamp 1700000000. */
    private companion object {
        const val PAYMENT_HASH = "4bb06f8e4e3a7715d201d573d0aa423762e55dabd61a2c02278fa56cc6d294e0"
        const val MAINNET_2500_SATS =
            "lnbc25u1pj48ugqdq2vdhkven9v5pp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyysjz" +
                "gfpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzysxqzjclgs87rxp5vvp4t2rz97zd5ux95xx3m3kkn26hacv2fedz" +
                "ld9lqz3n8c5egzxhfggptlgzprdx7wl2aswhgn7dlt9uamly2pazd2uzncqa5s0wk"
        const val REGTEST_12345_MSAT =
            "lnbcrt123450p1pj48ugqdq8d4ekzaqpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyy" +
                "sjzgfpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzyse78x6fgvncy45c6rv9rnlys4958ym9c5wwsqrcagzhzgg0m" +
                "q3rsngztl34dxqwzuqw0m7cffdcfrkxkfkqredcdcrfr8s4ngk3kqfzsqt8pd85"
        const val REGTEST_1_MSAT =
            "lnbcrt10p1pj48ugqdq8w35ku7gpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyysjzg" +
                "fpyysjzgfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzys2njvcvckmz0etv9xay46shxjvypswkt3y7p5uenzs8z87ft0scg" +
                "xqfphy4rt9wjq6kxv9g4zh60ccuc9cc2l6ynn5eglz4drjytjtnsplws46s"
        const val AMOUNTLESS =
            "lnbcrt1pj48ugqdq9v9h8jpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyysjzgfpyys" +
                "jzgfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzys0q7uu402htk83ukam0cy24d3r2a3xt8rhl6hejx8ccmj0yfgymgqd36t" +
                "0kytfyk5zqcewl963m50zm3gwnhtav8vrddt2zjv2dxlnlcpk2alkg"
        const val ROUTE_HINTS =
            "lnbcrt10n1pj48ugqdqqpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyysjzgfpyysjz" +
                "gfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzysr9yqfx5kmx3xcgr9j5m62htnkgq4fx5tk02mq9vjs3nwnz9rfe9f5rkvqq" +
                "qqqqqqqqqduqqqqqpqqqqqqsqqvp9x8lxq6qng5payu33xv38epn6eraxeq79xl56gnput0daev07xdcqqqqqqqqqqr0qqqqqqyq" +
                "qqqqzqqpsrzjqdrzw7ddf2knj52xz3635uggtuh3pcw85kf7fcpsa76msusuu4dskqqqqqqqqqqpf5qqqqqpqqqqqqsqqvpv2vwr" +
                "2cjz2sdah3sh45jjrduz089kmdawrkusjxx53376ux9qsz20j8r96htlp5avy3lyprunfswq5sqgzepu57pxtt57fkpjpucfqqx2" +
                "jf5a"
        const val TESTNET =
            "lntb10n1pj48ugqdqzdcpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyysjzgfpyysjz" +
                "gfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzyscxv5g7ne7pjj0j80m50l938sehxet2y42wyw5086zl29k340k85k94rsqs" +
                "jcvdsc4hgdtzkh527yk2re578vzd0ju2pflta596e5c2gqxpuzh5"
        const val SIGNET =
            "lntbs10n1pj48ugqdqzdcpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyysjzgfpyysj" +
                "zgfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzysurjj5qdyz062kt2r33zk9ymnemgerrcqs692whdzw2yxqlp98hv32xqaf" +
                "7al5smadxsssthwdrufnuzcs6jrydwqftzs6ek0ms9uujqqxkc6fj"
        const val SIMNET =
            "lnsb10n1pj48ugqdqzdcpp5fwcxlrjw8fm3t5sp64eap2jzxa3w2hdt6cdzcq3837jke3kjjnsqsp5pyysjzgfpyysjzgfpyysjz" +
                "gfpyysjzgfpyysjzgfpyysjzgfpyys9qyysgqcqzys053g7ujkscmnngh0r6al3jat0vpyny42ykmdhqtrdnj9d3scgg09yqgx6s" +
                "ty0f07sygh73m9x7wmdcsyvkc4yhgg9kdjzzf7relx2gqqwt27qx"

        val MIXED_CASE = REGTEST_12345_MSAT.take(20) + REGTEST_12345_MSAT.drop(20).uppercase()
        val BAD_CHECKSUM = REGTEST_12345_MSAT.dropLast(1) + "q"
    }
}
