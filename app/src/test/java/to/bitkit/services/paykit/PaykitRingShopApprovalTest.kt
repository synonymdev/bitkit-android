package to.bitkit.services.paykit

import app.cash.turbine.test
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.Test
import to.bitkit.data.keychain.Keychain
import to.bitkit.services.paykit.PaykitRingShopEnding.APPROVED
import to.bitkit.services.paykit.PaykitRingShopEnding.CANCELLED
import to.bitkit.services.paykit.PaykitRingShopEnding.FAILED
import to.bitkit.services.paykit.PaykitRingShopEnding.REFUSED
import to.bitkit.services.paykit.PaykitRingShopEnding.SIGNED_IN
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

@OptIn(ExperimentalCoroutinesApi::class)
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
    private var isBitkitApproved = false
    private var isSigningIn = false
    private var nowMs = 1_000L
    private var sut = createSut()

    @Test
    fun `ring gets the shop's own link, and its approval keeps what the seller chose`() = test {
        begin(accountId = "account", usdtAddress = USDT_ADDRESS)
        val opened = sut.ringLink(LINK)
        assertTrue(opened.startsWith(LINK))
        assertNull(sut.ready(LINK))

        sut.readyLinks.test {
            assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
            assertEquals(LINK, awaitItem())
        }

        val approved = assertNotNull(sut.ready(LINK))
        assertEquals("paykit server", approved.accountName)
        assertEquals("account", approved.accountId)
        assertEquals(USDT_ADDRESS, approved.usdtAddress)
        assertEquals(PaykitRingShopState.Step.APPROVED, approved.step)
        assertNull(sut.ready(OTHER_LINK))
    }

    @Test
    fun `an approval ring isn't sure of stays unconfirmed after a restart until ring is sure`() = test {
        val opened = open()

        assertEquals(UNCONFIRMED, onReturn(opened.errorBack(UNCONFIRMED_CODE)))
        restart()

        assertEquals(UNCONFIRMED, sut.resume()?.ending)
        assertEquals(PaykitRingShopState.Step.UNCONFIRMED, sut.ready(LINK)?.step)
        assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
        assertEquals(PaykitRingShopState.Step.APPROVED, sut.ready(LINK)?.step)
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
        val refusals = mapOf(
            "dispatch-refused/origin" to REFUSED,
            "dispatch-refused/label-taken" to PaykitRingShopEnding.LABEL_TAKEN,
        )
        for (minutes in listOf(0, 5)) {
            for ((code, ending) in refusals) {
                val opened = open()
                nowMs += minutes.minutes.inWholeMilliseconds

                assertEquals(ending, onReturn(opened.errorBack(code)))

                assertTrue(saved.isEmpty())
                assertNull(onReturn(opened.wayBack("x-success")))
            }
        }
    }

    @Test
    fun `after an error ring gets the same request again, with the choice made last`() = test {
        val opened = open()
        for (code in listOf("AUTH_FAILED", "dispatch-pending/retry", "dispatch-pending/clock")) {
            assertEquals(FAILED, onReturn(opened.errorBack(code)))
        }
        assertNull(sut.ready(LINK))

        nowMs += 4.minutes.inWholeMilliseconds
        begin(accountId = "other")
        assertEquals(opened, sut.ringLink(LINK))
        onReturn(opened.wayBack("x-success"))
        assertEquals("other", sut.ready(LINK)?.accountId)

        // The time goes on from the first request.
        nowMs += 1.minutes.inWholeMilliseconds
        assertFailsWith<PaykitRingShopTimedOutError> { sut.ready(LINK) }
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

        val approved = assertNotNull(sut.ready(LINK))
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

        assertNull(sut.ready(OTHER_LINK))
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
        val approved = assertNotNull(sut.ready(LINK))
        assertEquals("account", approved.accountId)
        assertEquals(USDT_ADDRESS, approved.usdtAddress)
    }

    @Test
    fun `a restart after bitkit's own sign-in in ring is gone says to start again`() = test {
        begin()
        restart()

        assertEquals(TIMED_OUT, sut.resume()?.ending)
        assertTrue(saved.isEmpty())
        assertNull(sut.resume())
    }

    @Test
    fun `after a restart the request waits until ring approved bitkit and is ready then`() = test {
        begin(accountId = "account", usdtAddress = USDT_ADDRESS)
        restart()
        isSigningIn = true
        val resumed = async { sut.resume() }
        runCurrent()
        assertTrue(resumed.isActive)
        assertNull(sut.ready(LINK))

        isBitkitApproved = true
        sut.readyLinks.test {
            sut.onSignIn(SELLER, PaykitRingSignInResult.Approved("session"))
            assertEquals(LINK, awaitItem())
        }

        assertEquals(SIGNED_IN, resumed.await()?.ending)
        val ready = assertNotNull(sut.ready(LINK))
        assertFalse(ready.isApproved)
        assertEquals("account", ready.accountId)
        assertEquals(USDT_ADDRESS, ready.usdtAddress)
        restart()
        assertEquals(SIGNED_IN, sut.resume()?.ending)

        val opened = sut.ringLink(LINK)
        assertNull(sut.ready(LINK))
        assertNull(sut.resume())
        assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
    }

    @Test
    fun `a request that waited is forgotten when ring didn't approve bitkit in time`() = test {
        isSigningIn = true
        val late = PaykitRingSignInResult.Approved("session")
        val endings = mapOf(
            PaykitRingSignInResult.Cancelled to CANCELLED,
            PaykitRingSignInResult.Refused to TIMED_OUT,
            PaykitRingSignInResult.TimedOut to TIMED_OUT,
            late to TIMED_OUT,
        )
        for ((result, ending) in endings) {
            begin()
            restart()
            val resumed = async { sut.resume() }
            runCurrent()
            if (result == late) nowMs += 5.minutes.inWholeMilliseconds

            sut.onSignIn(SELLER, result)

            assertEquals(ending, resumed.await()?.ending)
            assertTrue(saved.isEmpty())
            assertNull(sut.resume())
        }
    }

    @Test
    fun `ring's answer about bitkit that comes before the start asks for it is told once, but no cancel`() = test {
        isSigningIn = true
        for (result in listOf(PaykitRingSignInResult.Refused, PaykitRingSignInResult.Cancelled)) {
            begin()
            restart()
            sut.onSignIn(SELLER, result)

            assertEquals(TIMED_OUT.takeIf { result == PaykitRingSignInResult.Refused }, sut.resume()?.ending)
            assertNull(sut.resume())
        }
    }

    @Test
    fun `an answer about bitkit changes no request of another pubky and none ring has`() = test {
        begin()
        sut.onSignIn(OTHER_PUBKY, PaykitRingSignInResult.Refused)
        assertFalse(saved.isEmpty())

        val opened = open()
        sut.onSignIn(SELLER, PaykitRingSignInResult.Refused)
        assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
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
        assertNull(sut.ready(LINK))
        val opened = open()
        assertEquals(APPROVED, onReturn(opened.wayBack("x-success")))
    }

    @Test
    fun `a saved request names none of its secrets in text`() = test {
        onReturn(open().wayBack("x-success"))

        assertEquals("PaykitRingShopState", sut.ready(LINK).toString())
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
        signedInPubky = { signedIn },
        isBitkitApproved = { isBitkitApproved },
        isSigningIn = { isSigningIn },
        clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        },
    )

    // What the process held is gone; the keychain stays.
    private fun restart() {
        sut = createSut()
    }
}
