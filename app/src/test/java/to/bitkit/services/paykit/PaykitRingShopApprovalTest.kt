package to.bitkit.services.paykit

import app.cash.turbine.test
import kotlinx.serialization.json.Json
import org.junit.Test
import to.bitkit.data.keychain.Keychain
import to.bitkit.services.paykit.PaykitRingShopEnding.APPROVED
import to.bitkit.services.paykit.PaykitRingShopEnding.CANCELLED
import to.bitkit.services.paykit.PaykitRingShopEnding.FAILED
import to.bitkit.services.paykit.PaykitRingShopEnding.REFUSED
import to.bitkit.services.paykit.PaykitRingShopEnding.TIMED_OUT
import to.bitkit.services.paykit.PaykitRingShopEnding.UNCONFIRMED
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.errorBack
import to.bitkit.test.memoryKeychain
import to.bitkit.test.wayBack
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class PaykitRingShopApprovalTest : BaseUnitTest() {
    companion object {
        private const val LINK = "pubkyauth://signin_grant?secret=abc&x-bitkit-claim=watch-only-account-v1"
        private const val OTHER_LINK = "pubkyauth://signin_grant?secret=def"
        private const val SELLER = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val OTHER_PUBKY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val USDT_ADDRESS = "0x00112233445566778899aabbccddeeff00112233"
        private const val UNCONFIRMED_CODE = "dispatch-pending/unconfirmed"
    }

    private val saved = mutableMapOf<String, String>()
    private var signedIn: String? = SELLER
    private var nowMs = 1_000L
    private var sut = createSut()

    @Test
    fun `ring gets the shop's own link, and its approval keeps what the seller chose`() = test {
        begin(accountId = "account", usdtAddress = USDT_ADDRESS)
        val opened = sut.ringLink(LINK)
        assertTrue(opened.startsWith(LINK))
        assertNull(sut.approved(LINK))

        sut.approvedLinks.test {
            assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
            assertEquals(LINK, awaitItem())
        }

        val approved = assertNotNull(sut.approved(LINK))
        assertEquals("paykit server", approved.accountName)
        assertEquals("account", approved.accountId)
        assertEquals(USDT_ADDRESS, approved.usdtAddress)
        assertEquals(PaykitRingShopState.Step.APPROVED, approved.step)
        assertNull(sut.approved(OTHER_LINK))
    }

    @Test
    fun `an approval ring isn't sure of stays unconfirmed after a restart until ring is sure`() = test {
        val opened = open()

        assertEquals(UNCONFIRMED, onReturn(opened.errorBack(UNCONFIRMED_CODE)))
        restart()

        assertEquals(UNCONFIRMED, sut.resume()?.ending)
        assertEquals(PaykitRingShopState.Step.UNCONFIRMED, sut.approved(LINK)?.step)
        assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
        assertEquals(PaykitRingShopState.Step.APPROVED, sut.approved(LINK)?.step)
    }

    @Test
    fun `a cancel forgets the request`() = test {
        val opened = open()

        assertEquals(CANCELLED, onReturn(opened.wayBack("x-cancel")))

        assertTrue(saved.isEmpty())
        assertNull(onReturn(opened.wayBack("x-success")))
    }

    @Test
    fun `a refusal forgets the request, also one that comes too late`() = test {
        for (minutes in listOf(0, 5)) {
            val opened = open()
            nowMs += minutes.minutes.inWholeMilliseconds

            assertEquals(REFUSED, onReturn(opened.errorBack("dispatch-refused/label-taken")))

            assertTrue(saved.isEmpty())
            assertNull(onReturn(opened.wayBack("x-success")))
        }
    }

    @Test
    fun `after an error ring gets the same request again, with the choice made last`() = test {
        val opened = open()
        for (code in listOf("AUTH_FAILED", "dispatch-pending/retry", "dispatch-pending/clock")) {
            assertEquals(FAILED, onReturn(opened.errorBack(code)))
        }
        assertNull(sut.approved(LINK))

        nowMs += 4.minutes.inWholeMilliseconds
        begin(accountId = "other")
        assertEquals(opened, sut.ringLink(LINK))
        onReturn(opened.wayBack("x-success"))
        assertEquals("other", sut.approved(LINK)?.accountId)

        // The time goes on from the first request.
        nowMs += 1.minutes.inWholeMilliseconds
        assertFailsWith<PaykitRingShopTimedOutError> { sut.approved(LINK) }
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `what ring approved stays approved, with the choice it was approved with`() = test {
        val opened = open()
        onReturn(opened.wayBack("x-success"))

        val errors = listOf("AUTH_FAILED", UNCONFIRMED_CODE).map { opened.errorBack(it) }
        val later = errors + opened.wayBack("x-cancel")
        for (link in later) assertNull(onReturn(link))
        begin(accountId = "other")

        val approved = assertNotNull(sut.approved(LINK))
        assertEquals(PaykitRingShopState.Step.APPROVED, approved.step)
        assertNull(approved.accountId)
    }

    @Test
    fun `an approval that comes too late or for another pubky shares nothing`() = test {
        val late = open()
        nowMs += 5.minutes.inWholeMilliseconds
        assertEquals(TIMED_OUT, onReturn(late.wayBack("x-success")))
        assertTrue(saved.isEmpty())

        for (pubky in listOf(OTHER_PUBKY, null)) {
            val opened = open()
            signedIn = pubky
            assertEquals(TIMED_OUT, onReturn(opened.wayBack("x-success")))
            assertTrue(saved.isEmpty())
            signedIn = SELLER
        }
    }

    @Test
    fun `a cancel that comes too late is only a cancel`() = test {
        val late = open()
        nowMs += 5.minutes.inWholeMilliseconds

        assertEquals(CANCELLED, onReturn(late.wayBack("x-cancel")))
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a request whose time is over is never handed to ring`() = test {
        begin()
        nowMs += 5.minutes.inWholeMilliseconds
        assertFailsWith<PaykitRingShopTimedOutError> { begin() }

        begin()
        nowMs += 5.minutes.inWholeMilliseconds
        assertFailsWith<PaykitRingShopTimedOutError> { sut.ringLink(LINK) }
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a return of another request or from a stranger changes nothing`() = test {
        val first = open()
        begin(OTHER_LINK)
        val second = sut.ringLink(OTHER_LINK)
        assertNotEquals(first.wayBack("x-success"), second.wayBack("x-success"))

        assertNull(onReturn(first.wayBack("x-success")))
        assertNull(onReturn("bitkit://paykit-ring/success"))

        assertNull(sut.approved(OTHER_LINK))
        assertEquals(APPROVED, onReturn(second.wayBack("x-success")))
    }

    @Test
    fun `after a restart a return still finds the request and the choice`() = test {
        val opened = open(accountId = "account", usdtAddress = USDT_ADDRESS)
        restart()

        assertNull(sut.resume())
        assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
        restart()

        assertEquals(APPROVED, sut.resume()?.ending)
        val approved = assertNotNull(sut.approved(LINK))
        assertEquals("account", approved.accountId)
        assertEquals(USDT_ADDRESS, approved.usdtAddress)
    }

    @Test
    fun `a restart while ring still had to approve bitkit says to start again`() = test {
        begin()
        restart()

        assertEquals(TIMED_OUT, sut.resume()?.ending)
        assertTrue(saved.isEmpty())
        assertNull(sut.resume())
    }

    @Test
    fun `a restart long after or with another pubky forgets the request without a word`() = test {
        open()
        nowMs += 5.minutes.inWholeMilliseconds
        assertNull(sut.resume())
        assertTrue(saved.isEmpty())

        open()
        signedIn = OTHER_PUBKY
        assertNull(sut.resume())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `leaving forgets only a request ring doesn't have yet`() = test {
        begin()
        sut.leave(OTHER_LINK)
        assertFalse(saved.isEmpty())
        sut.leave(LINK)
        assertTrue(saved.isEmpty())

        val opened = open()
        sut.leave(LINK)
        assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
        sut.finish(OTHER_LINK)
        assertFalse(saved.isEmpty())
        sut.finish(LINK)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a sign-out forgets the request`() = test {
        open()

        sut.cancel()

        assertTrue(saved.isEmpty())
    }

    @Test
    fun `an unreadable request counts as none`() = test {
        saved[Keychain.Key.PAYKIT_RING_SHOP.name] = "{"

        assertNull(sut.resume())
        assertNull(sut.approved(LINK))
        val opened = open()
        assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
    }

    @Test
    fun `a saved request names none of its secrets in text`() = test {
        onReturn(open().wayBack("x-success"))

        assertEquals("PaykitRingShopState", sut.approved(LINK).toString())
    }

    private suspend fun begin(link: String = LINK, accountId: String? = null, usdtAddress: String? = null) =
        sut.begin(link, SELLER, "paykit server", accountId, usdtAddress)

    private suspend fun open(accountId: String? = null, usdtAddress: String? = null): String {
        begin(accountId = accountId, usdtAddress = usdtAddress)
        return sut.ringLink(LINK)
    }

    private suspend fun onReturn(link: String) = sut.onReturn(link)?.ending

    private fun createSut() = PaykitRingShopApproval(
        keychain = memoryKeychain(saved),
        json = Json,
        ringPubky = { signedIn },
        clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        },
    )

    // What the process held is gone; the keychain stays.
    private fun restart() {
        sut = createSut()
    }
}
