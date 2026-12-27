package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitContactPaymentTest : BaseUnitTest() {
    companion object {
        private const val CONTACT = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }

    private class Refusal(val code: String?) : AppError("refused")

    private var usesUsdt = false
    private var isSaved = false
    private var hasSentList = false
    private var isFeedReadable = true
    private val receivedLists = MutableStateFlow<Map<String, Int>>(emptyMap())
    private val requests = mock<PaykitWalletRequests> {
        on { isUsdtEnabled } doReturn { usesUsdt }
        on { receivedLists } doReturn receivedLists
        on { isContact(CONTACT) } doAnswer { isSaved }
        on { hasSentList(CONTACT) } doAnswer { hasSentList }
        on { isFeedReadable() } doAnswer { isFeedReadable }
        on { refusalCode(any()) } doAnswer { (it.arguments.first() as? Refusal)?.code }
    }

    @Test
    fun `a contact's own details for this wallet are used and its public ones never read`() = test {
        val kept = destination(isPublic = false)
        stub(private = { listOf(kept) })

        assertEquals(PaykitContactPayment.Open(listOf(kept)), resolve())

        verifyPublicNeverRead()
    }

    @Test
    fun `a saved contact without a list that can be used is never paid at its public details`() = test {
        isSaved = true
        val messages = mapOf(
            "waiting_for_list" to R.string.contacts__pay_private_link_pending,
            "no_destination" to R.string.slashtags__error_pay_empty_msg,
        )
        for ((code, message) in messages) {
            stub(private = { throw Refusal(code) }, public = { listOf(destination(isPublic = true)) })

            assertEquals(PaykitContactPayment.Failure(message), resolve(), code)
        }
        verifyPublicNeverRead()
        assertEquals(0L, currentTime, "Who never sent a list isn't waited for")
    }

    @Test
    fun `a saved contact whose list is used up or expired is waited for as on 3_2`() = test {
        isSaved = true
        hasSentList = true
        stub(private = { throw Refusal("waiting_for_list") }, public = { listOf(destination(isPublic = true)) })

        assertEquals(PaykitContactPayment.Failure(R.string.slashtags__error_pay_waiting_msg), resolve())

        assertEquals(12.seconds.inWholeMilliseconds, currentTime)
        verifyPublicNeverRead()
    }

    @Test
    fun `a saved contact opens as soon as its next list arrives`() = test {
        isSaved = true
        hasSentList = true
        val kept = destination(isPublic = false)
        var asks = 0
        var hasUsableList = false
        stub(private = {
            asks++
            if (hasUsableList) listOf(kept) else throw Refusal("waiting_for_list")
        })
        val opening = async { resolve() }
        runCurrent()

        // Another contact's says nothing about this one, and one this wallet can't use yet isn't enough.
        receivedLists.update { it + ("other" to 1) }
        runCurrent()
        assertEquals(1, asks)
        receivedLists.update { it + (CONTACT to 1) }
        runCurrent()
        assertEquals(2, asks)
        hasUsableList = true
        receivedLists.update { it + (CONTACT to 2) }
        runCurrent()

        assertEquals(PaykitContactPayment.Open(listOf(kept)), opening.await())
        assertEquals(3, asks)
        assertEquals(0L, currentTime)
        verifyPublicNeverRead()
    }

    @Test
    fun `a contact isn't said to have no list while the wallet can't read its feed`() = test {
        isSaved = true
        isFeedReadable = false
        whenever { requests.refusalCode(any<PaykitRequestsError.NoAnswer>()) }.thenReturn("transport_no_answer")
        stub(private = { throw Refusal("waiting_for_list") }, public = { listOf(destination(isPublic = true)) })
        val unconfirmed = R.string.wallet__payment_request_identity_unconfirmed
        for (hadList in listOf(false, true)) {
            hasSentList = hadList

            assertEquals(PaykitContactPayment.Failure(unconfirmed), resolve(), "$hadList")
            assertEquals(unconfirmed, requests.failureMessage(CONTACT, Refusal("waiting_for_list")), "$hadList")
        }
        verifyPublicNeverRead()
        assertEquals(0L, currentTime, "None can arrive, so none is waited for")
    }

    @Test
    fun `a first list that the wallet's read brings opens the contact`() = test {
        isSaved = true
        val kept = destination(isPublic = false)
        stub(private = { if (hasSentList) listOf(kept) else throw Refusal("waiting_for_list") })
        whenever { requests.isFeedReadable() }.thenAnswer {
            hasSentList = true
            receivedLists.update { it + (CONTACT to 1) }
            true
        }

        assertEquals(PaykitContactPayment.Open(listOf(kept)), resolve())
    }

    @Test
    fun `details that get no answer aren't asked for in the next currency, nor publicly`() = test {
        usesUsdt = true
        whenever { requests.refusalCode(any<PaykitRequestsError.NoAnswer>()) }.thenReturn("transport_no_answer")
        whenever { requests.contactDestinations(any(), any(), any(), any()) }.doSuspendableAnswer {
            delay(9.seconds)
            throw PaykitRequestsError.NoAnswer()
        }

        val unconfirmed = PaykitContactPayment.Failure(R.string.wallet__payment_request_identity_unconfirmed)
        assertEquals<PaykitContactPayment>(unconfirmed, resolve())

        assertEquals(9_000L, currentTime)
        verifyPublicNeverRead()
    }

    @Test
    fun `what the wallet does before is stopped for as long as the details are asked for`() = test {
        isSaved = true
        hasSentList = true
        val ended = mutableListOf<Long>()
        whenever { requests.stopWaitsBeforePreview(any()) }.doSuspendableAnswer {
            try {
                awaitCancellation()
            } finally {
                ended += currentTime
            }
        }
        whenever { requests.contactDestinations(any(), any(), any(), any()) }.doSuspendableAnswer {
            delay(7.seconds)
            throw Refusal("waiting_for_list")
        }

        resolve()
        assertEquals(listOf(7_000L), ended, "Not during the wait for a list")

        PaykitContactPayment.hasPublicDestinations(requests, CONTACT)
        assertEquals(2, ended.size)

        val left = async { resolve() }
        advanceTimeBy(3.seconds)
        assertEquals(2, ended.size)
        left.cancel()
        runCurrent()
        assertEquals(3, ended.size)
    }

    @Test
    fun `a contact's next list is noticed however its key is written`() = test {
        // Unused bits set in its last symbol.
        val written = CONTACT.dropLast(1) + "b"
        whenever { requests.isContact(written) }.thenReturn(true)
        whenever { requests.hasSentList(written) }.thenReturn(true)
        val kept = destination(isPublic = false)
        var hasUsableList = false
        stub(private = { if (hasUsableList) listOf(kept) else throw Refusal("waiting_for_list") })
        val opening = async { PaykitContactPayment.resolve(requests, written) }
        runCurrent()

        hasUsableList = true
        receivedLists.update { it + (CONTACT to 1) }

        assertEquals(PaykitContactPayment.Open(listOf(kept)), opening.await())
        assertEquals(0L, currentTime)
    }

    @Test
    fun `a list that arrives just before the wait ends still opens the contact`() = test {
        isSaved = true
        hasSentList = true
        val kept = destination(isPublic = false)
        var hasUsableList = false
        whenever { requests.contactDestinations(any(), any(), eq(false), any()) }.doSuspendableAnswer {
            if (!hasUsableList) throw Refusal("waiting_for_list")
            // Paykit reads the list it just got.
            delay(1.seconds)
            listOf(kept)
        }
        val opening = async { resolve() }
        advanceTimeBy(11.5.seconds)
        assertTrue(opening.isActive)

        hasUsableList = true
        receivedLists.update { it + (CONTACT to 1) }

        assertEquals(PaykitContactPayment.Open(listOf(kept)), opening.await())
    }

    @Test
    fun `leaving ends the wait for a saved contact's list`() = test {
        isSaved = true
        hasSentList = true
        var asks = 0
        stub(private = {
            asks++
            throw Refusal("waiting_for_list")
        })
        val opening = async { resolve() }
        runCurrent()

        opening.cancel()
        receivedLists.update { it + (CONTACT to 1) }
        advanceUntilIdle()

        assertTrue(opening.isCancelled)
        assertEquals(1, asks)
    }

    @Test
    fun `a saved contact whose apps send no private lists is paid at its public details`() = test {
        isSaved = true
        val public = destination(isPublic = true)
        stub(private = { throw Refusal("no_private_lists") }, public = { listOf(public) })

        assertEquals(PaykitContactPayment.Open(listOf(public)), resolve())
    }

    @Test
    fun `a pubky that isn't saved and keeps no details for this wallet is paid at its public ones`() = test {
        val public = destination(isPublic = true)
        for (code in listOf("waiting_for_list", "no_destination")) {
            stub(private = { throw Refusal(code) }, public = { listOf(public) })

            assertEquals(PaykitContactPayment.Open(listOf(public)), resolve())
            assertTrue(PaykitContactPayment.hasPublicDestinations(requests, CONTACT))
        }
    }

    @Test
    fun `a blocked contact is never paid, at its public details either`() = test {
        for (code in listOf("blocked", "counterparty_blocked")) {
            stub(private = { throw Refusal(code) }, public = { listOf(destination(isPublic = true)) })

            assertEquals(PaykitContactPayment.Failure(R.string.wallet__contact_pay_refused), resolve(), code)
        }
        verifyPublicNeverRead()
    }

    @Test
    fun `a contact whose details this wallet can't pay has no compatible endpoint`() = test {
        stub(private = { throw Refusal("unsupported_endpoint") }, public = { listOf(destination(true)) })

        assertEquals(PaykitContactPayment.Failure(R.string.slashtags__error_pay_not_opened_msg), resolve())

        verifyPublicNeverRead()
    }

    @Test
    fun `the amount asked with before the user entered one says nothing about a way`() = test {
        stub(private = { listOf(destination(isPublic = false)) })

        resolve()

        verifyBlocking(requests) { contactDestinations(any(), any(), any(), eq(false)) }
    }

    @Test
    fun `a phone clock behind never leads to the public details`() = test {
        stub(private = { throw Refusal("waiting_for_list_clock_behind") }, public = { listOf(destination(true)) })

        assertEquals(
            PaykitContactPayment.Failure(R.string.wallet__contact_pay_clock_behind),
            resolve(),
        )

        verifyPublicNeverRead()
    }

    @Test
    fun `a contact can't be paid while another phone goes on with the wallet, which the user is told`() = test {
        stub(private = { throw Refusal("paused") }, public = { listOf(destination(true)) })

        assertEquals(PaykitContactPayment.Failure(R.string.subscriptions__phone_paused_description), resolve())

        verifyPublicNeverRead()
    }

    @Test
    fun `details that can't be read now never lead to the public ones`() = test {
        val failures =
            listOf(null, "identity_unconfirmed", "identity_unavailable", "dispatch_unavailable", "transport_no_answer")
        for (code in failures) {
            stub(private = { throw Refusal(code) }, public = { listOf(destination(true)) })

            assertEquals(
                PaykitContactPayment.Failure(R.string.wallet__payment_request_identity_unconfirmed),
                resolve(),
                "$code",
            )
        }
        verifyPublicNeverRead()
    }

    @Test
    fun `one currency that can't be read says nothing about the contact, whatever the other says`() = test {
        usesUsdt = true
        whenever { requests.contactDestinations(any(), any(), eq(false), any()) }.thenAnswer {
            val isBitcoin = PaykitBitcoin.satsRoundedUp(it.getArgument<Amount>(1)) != null
            throw Refusal(if (isBitcoin) "waiting_for_list" else null)
        }

        assertEquals(
            PaykitContactPayment.Failure(R.string.wallet__payment_request_identity_unconfirmed),
            resolve(),
        )

        verifyPublicNeverRead()
    }

    @Test
    fun `a pubky without any details says so`() = test {
        stub(private = { throw Refusal("waiting_for_list") }, public = { throw Refusal("no_destination") })

        assertEquals(
            PaykitContactPayment.Failure(R.string.slashtags__error_pay_empty_msg),
            resolve(),
        )
    }

    private suspend fun resolve() = PaykitContactPayment.resolve(requests, CONTACT)

    private fun stub(
        private: () -> List<PaykitDestination>,
        public: () -> List<PaykitDestination> = { error("not read") },
    ) = whenever { requests.contactDestinations(any(), any(), any(), any()) }.thenAnswer {
        if (it.getArgument<Boolean>(2)) public() else private()
    }

    private fun verifyPublicNeverRead() =
        verifyBlocking(requests, never()) { contactDestinations(any(), any(), eq(true), any()) }

    private fun destination(isPublic: Boolean) = PaykitDestination(
        appId = "aa",
        endpoint = PaykitBitcoin.LIGHTNING_BOLT11,
        payload = "lnbcrt1",
        payloadHash = "bb",
        amount = PaykitBitcoin.amount(1uL),
        isPublic = isPublic,
    )
}
