package to.bitkit.repositories

import app.cash.turbine.test
import org.junit.Before
import org.junit.Test
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PendingPaymentRepoTest : BaseUnitTest() {

    private lateinit var sut: PendingPaymentRepo

    @Before
    fun setUp() {
        sut = PendingPaymentRepo()
    }

    @Test
    fun `track adds hash to pending set`() {
        sut.track("hash1")
        assertTrue(sut.isPending("hash1"))
    }

    @Test
    fun `track is idempotent for duplicate hash`() {
        sut.track("hash1")
        sut.track("hash1")
        assertEquals(1, sut.state.value.pendingPayments.size)
    }

    @Test
    fun `isPending returns true after track`() {
        sut.track("hash1")
        assertTrue(sut.isPending("hash1"))
    }

    @Test
    fun `isPending returns false for untracked hash`() {
        assertFalse(sut.isPending("unknown"))
    }

    @Test
    fun `resolve removes tracked hash from pending set`() = test {
        sut.track("hash1")
        sut.resolve(PendingPaymentResolution.Success("hash1"))
        assertFalse(sut.isPending("hash1"))
    }

    @Test
    fun `resolve on untracked hash does not change state`() = test {
        sut.resolve(PendingPaymentResolution.Success("unknown"))
        assertTrue(sut.state.value.pendingPayments.isEmpty())
    }

    @Test
    fun `resolve emits Success on resolution flow`() = test {
        sut.track("hash1")
        sut.resolution.test {
            sut.resolve(PendingPaymentResolution.Success("hash1"))
            val item = awaitItem()
            assertIs<PendingPaymentResolution.Success>(item)
            assertEquals("hash1", item.paymentHash)
        }
    }

    @Test
    fun `resolve emits Failure on resolution flow`() = test {
        sut.track("hash1")
        sut.resolution.test {
            sut.resolve(PendingPaymentResolution.Failure("hash1"))
            val item = awaitItem()
            assertIs<PendingPaymentResolution.Failure>(item)
            assertEquals("hash1", item.paymentHash)
        }
    }

    @Test
    fun `setActiveHash and isActive returns true for active hash`() {
        sut.setActiveHash("hash1")
        assertTrue(sut.isActive("hash1"))
    }

    @Test
    fun `isActive returns false for non-active hash`() {
        sut.setActiveHash("hash1")
        assertFalse(sut.isActive("hash2"))
    }

    @Test
    fun `setActiveHash null clears active hash`() {
        sut.setActiveHash("hash1")
        sut.setActiveHash(null)
        assertFalse(sut.isActive("hash1"))
    }

    @Test
    fun `late collector does not receive a buffered resolution`() = test {
        sut.track("hash1")
        sut.resolve(PendingPaymentResolution.Success("hash1"))
        sut.resolution.test {
            expectNoEvents()
        }
        assertIs<PendingPaymentResolution.Success>(sut.consumeResolution("hash1"))
    }

    @Test
    fun `consumeResolution returns last resolve for that hash`() = test {
        sut.resolve(PendingPaymentResolution.Success("hash1", amountWithFeeSats = 510L))

        val taken = sut.consumeResolution("hash1")

        assertIs<PendingPaymentResolution.Success>(taken)
        assertEquals(510L, taken.amountWithFeeSats)
        assertNull(sut.consumeResolution("hash1"))
    }

    @Test
    fun `track clears a cached resolution for that hash`() = test {
        sut.resolve(PendingPaymentResolution.Failure("hash1"))
        sut.track("hash1")

        assertNull(sut.consumeResolution("hash1"))
        assertTrue(sut.isPending("hash1"))
    }

    @Test
    fun `consumeResolution ignores other hashes`() = test {
        sut.resolve(PendingPaymentResolution.Failure("hash1"))

        assertNull(sut.consumeResolution("hash2"))
        assertIs<PendingPaymentResolution.Failure>(sut.consumeResolution("hash1"))
    }

    @Test
    fun `resolve does not affect activeHash`() = test {
        sut.track("hash1")
        sut.setActiveHash("hash1")
        sut.resolve(PendingPaymentResolution.Success("hash1"))
        assertEquals("hash1", sut.state.value.activeHash)
    }

    @Test
    fun `an end is told once, by the screen it was left to or when that closes`() = test {
        for (isPaid in listOf(true, false)) {
            val attemptId = "attempt $isPaid"
            assertTrue(sut.tellsEnd(attemptId, isPaid, isScreenOpen = true))
            sut.follow(attemptId)
            assertEquals(listOf(isPaid), sut.leaveScreen())
            assertEquals(emptyList(), sut.leaveScreen())
            assertFalse(sut.tellsEnd(attemptId, isPaid), "Its screen is gone")

            sut.follow(attemptId)
            assertTrue(sut.tellsEnd(attemptId, isPaid))
            sut.showedEnd(attemptId, isPaid)
            assertEquals(emptyList(), sut.leaveScreen())
            assertTrue(sut.tellsEnd(attemptId, isPaid), "Shown")
            assertFalse(sut.tellsEnd(attemptId, !isPaid), "The other end wasn't")
        }
    }

    @Test
    fun `an end that nothing here follows is left once to who asks`() = test {
        for (isPaid in listOf(true, false)) {
            val attemptId = "attempt $isPaid"

            assertFalse(sut.tellsEnd(attemptId, isPaid))

            assertTrue(sut.tellsEnd(attemptId, isPaid))
            assertEquals(isPaid, sut.isToldPaid(attemptId))
            assertEquals(emptyList(), sut.leaveScreen())
        }
    }

    @Test
    fun `whether an attempt was told as paid is looked up without ending it`() = test {
        assertFalse(sut.isToldPaid("attempt"), "Not followed")
        sut.track("hash", "attempt")
        assertFalse(sut.isToldPaid("attempt"), "Still open")
        assertTrue(sut.isPending("hash"))

        sut.resolve(PendingPaymentResolution.Success("hash"))
        assertTrue(sut.isToldPaid("attempt"))

        sut.showedEnd("failed", isPaid = false)
        assertFalse(sut.isToldPaid("failed"))
    }

    @Test
    fun `a payment is followed before its screen does only while that is open`() = test {
        sut.follow("open") { true }
        assertTrue(sut.tellsEnd("open", isPaid = true))
        assertEquals(listOf(true), sut.leaveScreen())

        sut.follow("closed") { false }
        assertFalse(sut.tellsEnd("closed", isPaid = true))

        // The screen closes, and leaves, while the payment is about to be followed.
        var isOpen = true
        sut.follow("closing") {
            isOpen.also {
                isOpen = false
                sut.leaveScreen()
            }
        }
        assertFalse(sut.tellsEnd("closing", isPaid = true))
    }

    @Test
    fun `an end that came before its pending screen goes to that screen`() = test {
        for ((isPaid, end) in listOf(
            true to PendingPaymentResolution.Success("hash"),
            false to PendingPaymentResolution.Failure("hash"),
        )) {
            sut.track("hash", "attempt")
            sut.resolveUnseenEnd("attempt")
            assertTrue(sut.isPending("hash"), "Still open")

            sut.tellsEnd("early $isPaid", isPaid, isScreenOpen = true)
            sut.track("hash", "early $isPaid")
            sut.resolveUnseenEnd("early $isPaid")

            assertFalse(sut.isPending("hash"))
            assertEquals(end, sut.consumeResolution("hash"))
            assertEquals(emptyList(), sut.leaveScreen())
        }
    }
}
