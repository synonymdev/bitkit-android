package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PaykitContactPaymentTest : BaseUnitTest() {
    companion object {
        private const val CONTACT = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }

    private class Refusal(val code: String?) : AppError("refused")

    private var usesUsdt = false
    private val requests = mock<PaykitWalletRequests> {
        on { isUsdtEnabled } doReturn { usesUsdt }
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
    fun `only a contact that keeps no details for this wallet is paid at its public ones, while that is on`() = test {
        val public = destination(isPublic = true)
        for (code in listOf("waiting_for_list", "no_destination")) {
            stub(private = { throw Refusal(code) }, public = { listOf(public) })

            assertEquals(PaykitContactPayment.Open(listOf(public)), resolve())
        }
    }

    @Test
    fun `a contact without details for this wallet has no payments enabled while its public ones are off`() = test {
        for (code in listOf("waiting_for_list", "no_destination")) {
            stub(private = { throw Refusal(code) }, public = { listOf(destination(isPublic = true)) })

            assertEquals(
                PaykitContactPayment.Failure(R.string.slashtags__error_pay_empty_msg),
                PaykitContactPayment.resolve(requests, CONTACT),
            )
            assertFalse(PaykitContactPayment.hasPublicDestinations(requests, CONTACT))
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
    fun `details that can't be read now never lead to the public ones`() = test {
        val failures = listOf(null, "identity_unconfirmed", "identity_unavailable", "dispatch_unavailable")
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
    fun `a contact without any details says so`() = test {
        stub(private = { throw Refusal("waiting_for_list") }, public = { throw Refusal("no_destination") })

        assertEquals(
            PaykitContactPayment.Failure(R.string.slashtags__error_pay_empty_msg),
            resolve(),
        )
    }

    private suspend fun resolve() =
        PaykitContactPayment.resolve(requests, CONTACT, canPayPublicEndpoints = true)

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
