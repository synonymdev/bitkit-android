package to.bitkit.wear.ui

import android.content.Intent
import android.nfc.NfcAdapter
import org.junit.Test
import to.bitkit.wear.nfc.NdefCodec
import to.bitkit.wear.nfc.nfcPaymentUri
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LaunchRequestTest {
    @Test
    fun `a payment link asks for a send of the whole link`() {
        val links = listOf(
            "bitcoin:bcrt1q?lightning=lnbcrt1abc",
            "BITCOIN:BCRT1Q?LIGHTNING=LNBCRT1ABC",
            "lightning:lnbcrt1abc",
            "LIGHTNING:LNBCRT1ABC",
            "lnurl:lnurl1abc",
            "lnurlp://pay.example/lnurlp/satoshi",
            "spark:sprt1abc",
        )
        for (link in links) {
            assertEquals(LaunchRequest.Send(link), LaunchRequest.from(Intent.ACTION_VIEW, link, open = null))
        }
    }

    @Test
    fun `the tile's extra asks for the receive QR`() {
        assertEquals(
            LaunchRequest.Receive,
            LaunchRequest.from(Intent.ACTION_MAIN, data = null, open = LaunchRequest.OPEN_RECEIVE),
        )
    }

    @Test
    fun `a plain launch or another link asks for nothing`() {
        assertNull(LaunchRequest.from(Intent.ACTION_MAIN, data = null, open = null))
        assertNull(LaunchRequest.from(Intent.ACTION_VIEW, data = "https://bitkit.to", open = null))
        assertNull(LaunchRequest.from(Intent.ACTION_VIEW, data = "lnbcrt1abc", open = null))
        assertNull(LaunchRequest.from(Intent.ACTION_SEND, data = "lightning:lnbcrt1abc", open = null))
        assertNull(LaunchRequest.from(Intent.ACTION_MAIN, data = null, open = "send"))
    }

    @Test
    fun `a withdraw or channel lnurl link asks for nothing, since the watch only pays`() {
        val links = listOf("lnurlw://pay.example/withdraw", "LNURLW://PAY.EXAMPLE/W", "lnurlc://pay.example/channel")
        for (link in links) {
            assertNull(LaunchRequest.from(Intent.ACTION_VIEW, link, open = null), link)
        }
    }

    // region nfc tag

    @Test
    fun `a tapped tag asks for a send of its payment request`() {
        val links = listOf(
            "lightning:lnbcrt1abc",
            "bitcoin:bcrt1q?lightning=lnbcrt1abc",
            "lnurl:lnurl1abc",
            "lnurlp://pay.example/lnurlp/satoshi",
            "spark:sprt1abc",
        )
        for (link in links) {
            assertEquals(LaunchRequest.Send(link), fromTag(data = link), link)
            assertEquals(LaunchRequest.Send(link), fromTag(data = link, texts = listOf(link)), link)
        }
    }

    @Test
    fun `a tag is read from its records when the intent carries them, not from the intent's data`() {
        val message = NdefCodec.encodeUriMessage("lightning:lnbcrt1abc")

        val request = fromTag(data = "lightning:lnbcrt1other", texts = NdefCodec.decodeTexts(message))

        assertEquals(LaunchRequest.Send("lightning:lnbcrt1abc"), request)
    }

    @Test
    fun `the tag another bitkit offers for its receive invoice asks for a send of that invoice`() {
        val uri = nfcPaymentUri("lnbcrt1abc")!!
        val tag = NdefCodec.decodeTexts(NdefCodec.encodeUriMessage(uri))

        assertEquals(LaunchRequest.Send("lightning:lnbcrt1abc"), fromTag(data = uri, texts = tag))
    }

    @Test
    fun `a bip321 tag without an address asks for a send of its lightning invoice`() {
        val uri = "bitcoin:?lightning=lnbcrt1abc"

        assertEquals(LaunchRequest.Send("lightning:lnbcrt1abc"), fromTag(data = uri, texts = listOf(uri)))
    }

    @Test
    fun `a tag whose records repeat one request asks for it once`() {
        val texts = listOf("lightning:lnbcrt1abc", " lightning:lnbcrt1abc ")

        assertEquals(LaunchRequest.Send("lightning:lnbcrt1abc"), fromTag(data = texts.first(), texts = texts))
    }

    @Test
    fun `a tag with several different requests asks for nothing`() {
        val texts = listOf("lightning:lnbcrt1abc", "lightning:lnbcrt1other")

        assertNull(fromTag(data = texts.first(), texts = texts))
    }

    @Test
    fun `a tag whose request has a required parameter asks for nothing`() {
        val uri = "bitcoin:bcrt1q?lightning=lnbcrt1abc&req-pop=callback"

        assertNull(fromTag(data = uri))
        assertNull(fromTag(data = uri, texts = listOf(uri)))
    }

    @Test
    fun `a tag with no readable record, or with another kind of link, asks for nothing`() {
        assertNull(fromTag(data = "lightning:lnbcrt1abc", texts = emptyList()))
        assertNull(fromTag(data = null))
        assertNull(fromTag(data = "https://bitkit.to", texts = listOf("https://bitkit.to")))
        assertNull(fromTag(data = "lnurlw://pay.example/withdraw"))
        assertNull(fromTag(data = "lightning:lnbcrt1abc", texts = listOf("Coffee")))
    }

    @Test
    fun `the tile's extra wins over a tag`() {
        val request = LaunchRequest.from(
            NfcAdapter.ACTION_NDEF_DISCOVERED,
            data = "lightning:lnbcrt1abc",
            open = LaunchRequest.OPEN_RECEIVE,
        )

        assertEquals(LaunchRequest.Receive, request)
    }

    // endregion

    private fun fromTag(data: String?, texts: List<String>? = null) =
        LaunchRequest.from(NfcAdapter.ACTION_NDEF_DISCOVERED, data, open = null, tagTexts = texts)

    @Test
    fun `the phone's pair link asks for the pair screen, in any case`() {
        assertEquals(LaunchRequest.Pair, LaunchRequest.from(Intent.ACTION_VIEW, "bitkitwear://pair", open = null))
        assertEquals(LaunchRequest.Pair, LaunchRequest.from(Intent.ACTION_VIEW, "BITKITWEAR://PAIR", open = null))
        assertNull(LaunchRequest.from(Intent.ACTION_VIEW, "bitkitwear://other", open = null))
        assertNull(LaunchRequest.from(Intent.ACTION_MAIN, "bitkitwear://pair", open = null))
    }

    @Test
    fun `the phone's handoff link names its request by id alone`() {
        val id = "ab".repeat(16)

        assertEquals(LaunchRequest.Handoff(id), view("bitkitwear://pay?id=$id"))
        assertEquals(LaunchRequest.Handoff(id), view("bitkitwear://pay?x=1&id=$id"))
        assertNull(view("bitkitwear://pay?id=nope"))
        assertNull(view("bitkitwear://pay?id=${id.uppercase()}"))
        assertNull(view("bitkitwear://pay"))
        assertNull(LaunchRequest.from(Intent.ACTION_MAIN, "bitkitwear://pay?id=$id", open = null))
    }

    @Test
    fun `a handed-off bolt11 invoice with an amount is a send that never goes out under quickpay`() {
        val id = "ab".repeat(16)
        val expected = LaunchRequest.Send("lightning:lnbcrt10u1px", handoffId = id)

        assertEquals(expected, LaunchRequest.handedOff(id, "lnbcrt10u1px"))
        assertEquals(expected, LaunchRequest.handedOff(id, "lightning:lnbcrt10u1px"))
        assertEquals(true, expected.isHandoff)
        assertEquals(false, LaunchRequest.Send("lightning:lnbcrt10u1px").isHandoff)
        listOf("lnbc2500u1px", "lntb1m1px", "lntbs15n1px", "LNBCRT20P1PX", "LIGHTNING:LNBC11PX").forEach {
            assertEquals(true, LaunchRequest.handedOff(id, it)?.isHandoff, it)
        }
    }

    @Test
    fun `a handed-off input that is no bolt11 invoice with an amount is refused`() {
        val id = "ab".repeat(16)

        listOf(
            "lnbcrt1pamountless",
            "lightning:lnbc1pamountless",
            "lnbcrt0u1px",
            "lnbcrt10u1",
            "lnbcrt10x1px",
            "lnsb10u1px",
            "lnurl1dp68gurn8ghj7example",
            "lightning:lnurl1dp68gurn8ghj7example",
            "lightning:user@example.com",
            "user@example.com",
            "lno1qgsqvgnwgcg35z6ee2h3yczraddm72xrfua9uve2rlrm9deu7xyfzr",
            "lightning://lnbcrt10u1px",
            "lightning:",
            "bitcoin:bcrt1qexample?lightning=lnbcrt10u1px",
            "lnurlp://example.com/pay",
            "spark:sprt1example",
            "bitkitwear://pay?id=$id",
            " ",
        ).forEach { assertNull(LaunchRequest.handedOff(id, it), it) }
    }

    private fun view(data: String) = LaunchRequest.from(Intent.ACTION_VIEW, data, open = null)
}
