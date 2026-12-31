package to.bitkit.usecases

import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.ext.create
import to.bitkit.models.WalletScope
import to.bitkit.repositories.OnchainOpenPayment
import to.bitkit.repositories.OnchainOpenPaymentsRepo
import to.bitkit.repositories.OnchainOpenPaymentsUnreadable
import to.bitkit.repositories.PaykitPaymentProofRepo
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.SparkRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RaiseOnchainFeeUseCaseTest : BaseUnitTest() {
    private companion object {
        const val ADDRESS = "bcrt1qrecipient"
        val REQUEST = PaykitPaymentRequestId("request", "payee")
    }

    private val payments = MutableStateFlow<List<OnchainOpenPayment>>(emptyList())
    private var isDropped = false
    private var isSparkTransfer = false
    private val openPayments = mock<OnchainOpenPaymentsRepo> {
        on { openPayments } doReturn payments
        onBlocking { readNow() } doSuspendableAnswer { payments.value }
        onBlocking { isDropped(any()) } doSuspendableAnswer { isDropped }
    }
    private val proofRepo = mock<PaykitPaymentProofRepo>()
    private val sparkRepo = mock<SparkRepo> {
        onBlocking { isTransferToSpark(any(), any()) } doSuspendableAnswer { isSparkTransfer }
    }
    private val authorizeSendAgain = mock<AuthorizeSendAgainUseCase>()
    private lateinit var sut: RaiseOnchainFeeUseCase

    private val dropped = OnchainOpenPayment("bb", listOf("aa", "bb"), OnchainOpenPayment.State.DROPPED)
    private val activity = OnchainActivity.create(
        walletId = WalletScope.default,
        id = "bb",
        txId = "bb",
        txType = PaymentType.SENT,
        value = 1_000uL,
        fee = 141uL,
        address = ADDRESS,
        timestamp = 1uL,
    )

    @Before
    fun setUp() {
        whenever { proofRepo.requestOfOnchainPayment(any()) }.thenReturn(Result.success(null))
        whenever { authorizeSendAgain(any()) }.thenReturn(Result.success(null))
        sut = RaiseOnchainFeeUseCase(openPayments, proofRepo, sparkRepo, authorizeSendAgain)
    }

    private suspend fun assertRaisable(expected: Boolean, item: OnchainActivity, payment: OnchainOpenPayment) {
        payments.value = listOf(payment)
        assertEquals(expected, sut.observe(item).first(), "$item")
        assertEquals(payment.takeIf { expected }, sut.find(item))
    }

    @Test
    fun `a closed payment that is dropped or unknown is raised by its newest transaction`() = test {
        assertRaisable(true, activity, dropped)
        assertRaisable(true, activity.copy(txId = "BB"), dropped.copy(state = OnchainOpenPayment.State.UNKNOWN))
        assertRaisable(false, activity.copy(txId = "aa"), dropped)
        assertRaisable(false, activity, dropped.copy(attempt = mock()))
        assertRaisable(false, activity, dropped.copy(isReplaced = true))
        assertRaisable(false, activity.copy(confirmed = true), dropped)
        assertRaisable(false, activity.copy(txType = PaymentType.RECEIVED), dropped)
        assertRaisable(false, activity.copy(walletId = "trezor"), dropped)
        payments.value = emptyList()
        assertFalse(sut.observe(activity).first())
    }

    @Test
    fun `of the transfers only one to spark is raised, never an order`() = test {
        val transfer = activity.copy(isTransfer = true)
        assertRaisable(false, transfer, dropped.copy(isTransfer = true))
        assertFailsWith<OnchainPaymentStateChanged> { sut.authorize(transfer, isRaise = true) }

        isSparkTransfer = true
        assertRaisable(true, transfer, dropped.copy(isTransfer = true))
        sut.authorize(transfer, isRaise = true)
        verify(proofRepo, never()).requestOfOnchainPayment(any())
        verify(authorizeSendAgain).invoke(OnchainSendAgain(ADDRESS, 1_000uL, listOf("aa", "bb")))
    }

    @Test
    fun `the checks of sending again get every transaction and the request it paid`() = test {
        payments.value = listOf(dropped)
        whenever(proofRepo.requestOfOnchainPayment(listOf("aa", "bb"))).thenReturn(Result.success(REQUEST to "payer"))

        sut.authorize(activity, isRaise = true)

        val asked = argumentCaptor<OnchainSendAgain>()
            .apply { verify(authorizeSendAgain).invoke(capture()) }.firstValue
        assertEquals(
            OnchainSendAgain(ADDRESS, 1_000uL, listOf("aa", "bb"), requestId = REQUEST, payerIdentity = "payer"),
            asked,
        )
        assertNull(asked.attempt)
    }

    @Test
    fun `a check that refuses or cannot be read refuses`() = test {
        payments.value = listOf(dropped)
        whenever(authorizeSendAgain(any())).thenReturn(Result.failure(TransferUnavailableError()))
        assertFailsWith<TransferUnavailableError> { sut.authorize(activity, isRaise = true) }

        whenever(proofRepo.requestOfOnchainPayment(any())).thenReturn(Result.failure(IllegalStateException("sdk")))
        assertFailsWith<IllegalStateException> { sut.authorize(activity, isRaise = true) }

        whenever(openPayments.readNow()).doSuspendableAnswer { throw OnchainOpenPaymentsUnreadable() }
        for (isRaise in listOf(true, false)) {
            assertFailsWith<OnchainOpenPaymentsUnreadable> { sut.authorize(activity, isRaise) }
        }
    }

    @Test
    fun `a boost stops when its payment is open now, and one that was accepted meanwhile goes on`() = test {
        payments.value = listOf(dropped)
        assertFailsWith<OnchainPaymentStateChanged> { sut.authorize(activity, isRaise = false) }

        payments.value = listOf(dropped.copy(isReplaced = true))
        for (isRaise in listOf(true, false)) {
            assertFailsWith<OnchainPaymentStateChanged> { sut.authorize(activity, isRaise) }
        }

        payments.value = emptyList()
        for (isRaise in listOf(true, false)) sut.authorize(activity, isRaise)
        assertFailsWith<OnchainPaymentStateChanged> { sut.authorize(activity.copy(isTransfer = true), isRaise = true) }
        isDropped = true
        assertFailsWith<OnchainPaymentStateChanged> { sut.authorize(activity, isRaise = false) }
        verify(authorizeSendAgain, never()).invoke(any())
        assertTrue(payments.value.isEmpty())
    }
}
