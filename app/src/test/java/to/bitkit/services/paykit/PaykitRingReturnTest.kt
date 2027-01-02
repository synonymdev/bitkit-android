package to.bitkit.services.paykit

import org.junit.Test
import to.bitkit.services.paykit.PaykitRingReturn.CANCELLED
import to.bitkit.services.paykit.PaykitRingReturn.OPEN
import to.bitkit.services.paykit.PaykitRingReturn.REFUSED
import to.bitkit.services.paykit.PaykitRingReturn.SENT
import to.bitkit.services.paykit.PaykitRingReturn.UNCONFIRMED
import java.net.URI
import java.net.URLDecoder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitRingReturnTest {
    companion object {
        private const val IDENTITY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val OTHER_IDENTITY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val NONCE = "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed"
        private const val APPROVAL_LINK = "pubkyauth://signin_grant?caps=%2Fpub%2Fapp%3Arw&secret=abc"
    }

    @Test
    fun `the link asks the chosen identity alone and names every way back`() {
        val parameters = parameters(paykitRingLink(APPROVAL_LINK, IDENTITY, NONCE))

        assertEquals("/pub/app:rw", parameters["caps"])
        assertEquals("abc", parameters["secret"])
        assertEquals(IDENTITY.removePrefix("pubky"), parameters["spk"])
        assertEquals("Bitkit", parameters["x-source"])
        assertEquals(SENT, PaykitRingReturn.parse(parameters.getValue("x-success"), NONCE))
        assertEquals(CANCELLED, PaykitRingReturn.parse(parameters.getValue("x-cancel"), NONCE))
        assertEquals(REFUSED, returned(parameters.getValue("x-error"), "dispatch-refused/other-pubky"))
    }

    @Test
    fun `a link that names its signer keeps that one name`() {
        val named = "$APPROVAL_LINK&spk=${IDENTITY.removePrefix("pubky")}"

        val link = paykitRingLink(named, IDENTITY, NONCE)

        assertTrue(link.startsWith("$named&x-source="))
        assertEquals(1, link.split("spk=").size - 1)
    }

    @Test
    fun `a link that names another signer never opens Ring`() {
        val named = "$APPROVAL_LINK&spk=${OTHER_IDENTITY.removePrefix("pubky")}"

        assertFailsWith<IllegalArgumentException> { paykitRingLink(named, IDENTITY, NONCE) }
    }

    @Test
    fun `a link that says itself where Ring returns to never opens Ring`() {
        for (name in listOf("x-source", "x-success", "x-cancel", "x-error", "X-Success", "X-ERROR", "%78-cancel")) {
            val link = "$APPROVAL_LINK&$name=https%3A%2F%2Fshop.test"

            assertFailsWith<PaykitRingLinkError>(name) { paykitRingLink(link, IDENTITY, NONCE) }
        }
        paykitRingLink("$APPROVAL_LINK&x-bitkit-claim=x-success&callback=https%3A%2F%2Fshop.test", IDENTITY, NONCE)
    }

    @Test
    fun `a link that would hide what Bitkit adds behind a fragment never opens Ring`() {
        for (fragment in listOf("#", "#shop")) {
            assertFailsWith<PaykitRingLinkError>(fragment) {
                paykitRingLink("$APPROVAL_LINK$fragment", IDENTITY, NONCE)
            }
        }
    }

    @Test
    fun `a link for something that is no pubky is never made`() {
        assertFailsWith<IllegalArgumentException> { paykitRingLink(APPROVAL_LINK, "pubky", NONCE) }
    }

    @Test
    fun `each error code has one meaning and an unknown one goes by its group`() {
        val meanings = mapOf(
            "dispatch-refused/other-pubky" to REFUSED,
            "dispatch-refused/managed-by-app" to REFUSED,
            "dispatch-refused/first-account-present" to REFUSED,
            "dispatch-refused/request" to REFUSED,
            "dispatch-refused/link" to REFUSED,
            "dispatch-refused/signature" to REFUSED,
            "dispatch-refused/origin" to REFUSED,
            "dispatch-refused/no-dispatch" to REFUSED,
            "dispatch-refused/outside-paths" to REFUSED,
            "dispatch-refused/encryption" to REFUSED,
            "dispatch-refused/other-signer" to REFUSED,
            "dispatch-refused/of-a-later-ring" to REFUSED,
            "dispatch-refused/label-taken" to PaykitRingReturn.LABEL_TAKEN,
            "dispatch-refused/first-enrollment-held" to OPEN,
            "dispatch-pending/retry" to OPEN,
            "dispatch-pending/clock" to OPEN,
            "dispatch-pending/of-a-later-ring" to OPEN,
            "dispatch-pending/unconfirmed" to UNCONFIRMED,
            "AUTH_FAILED" to OPEN,
            "AUTH_ERROR" to OPEN,
            "" to OPEN,
        )

        for ((code, meaning) in meanings) {
            assertEquals(meaning, returned("bitkit://paykit-ring/error?nonce=$NONCE", code), code)
        }
        assertEquals(OPEN, PaykitRingReturn.parse("bitkit://paykit-ring/error?nonce=$NONCE", NONCE))
    }

    @Test
    fun `a link from a stranger or of another sign-in means nothing`() {
        val strangers = listOf(
            "bitkit://paykit-ring/cancel",
            "bitkit://paykit-ring/cancel?nonce=",
            "bitkit://paykit-ring/cancel?nonce=other",
            "bitkit://paykit-ring/cancel?nonce=other&nonce=$NONCE",
            "bitkit://paykit-ring/cancel?nonce=$NONCE&nonce=$NONCE",
            "bitkit://paykit-ring/other?nonce=$NONCE",
            "bitkit://paykit-ring.example/cancel?nonce=$NONCE",
            "bitkit://other/cancel?nonce=$NONCE",
            "https://paykit-ring/cancel?nonce=$NONCE",
            "bitkit://paykit-ring/cancel?nonce=$NONCE&errorMessage=%zz",
        )

        for (link in strangers) assertNull(PaykitRingReturn.parse(link, NONCE), link)
    }

    @Test
    fun `every link back from ring is known as one, whichever sign-in it names`() {
        assertTrue(PaykitRingReturn.isReturnLink("bitkit://paykit-ring/success?nonce=other"))
        assertFalse(PaykitRingReturn.isReturnLink("bitkit://paykit-ringer/success?nonce=$NONCE"))
        assertFalse(PaykitRingReturn.isReturnLink("bitkit:bc1qexample"))
    }

    // Ring appends its answer form-encoded, the message in its own language.
    private fun returned(link: String, code: String): PaykitRingReturn? =
        PaykitRingReturn.parse("$link&errorCode=${code.replace("/", "%2F")}&errorMessage=Pas+possible%21+%26", NONCE)

    private fun parameters(link: String): Map<String, String> = URI(link).rawQuery.split('&').associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }
}
