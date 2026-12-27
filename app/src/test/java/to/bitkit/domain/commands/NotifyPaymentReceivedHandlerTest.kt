package to.bitkit.domain.commands

import android.content.Context
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flowOf
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.TransactionDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.models.ConvertedAmount
import to.bitkit.models.LdkNodeEvent
import to.bitkit.models.NewTransactionSheetDirection
import to.bitkit.models.NewTransactionSheetType
import to.bitkit.models.PaymentEvent
import to.bitkit.models.WalletScope
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.test.BaseUnitTest
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NotifyPaymentReceivedHandlerTest : BaseUnitTest() {
    private val context: Context = mock()
    private val activityRepo: ActivityRepo = mock()
    private val currencyRepo: CurrencyRepo = mock()
    private val settingsStore: SettingsStore = mock()

    private lateinit var sut: NotifyPaymentReceivedHandler

    @Before
    fun setUp() {
        whenever(context.getString(R.string.notification__received__title)).thenReturn("Payment Received")
        whenever(context.getString(any(), any())).thenReturn("Received amount")
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever(currencyRepo.convertSatsToFiat(any(), anyOrNull())).thenReturn(
            Result.success(
                ConvertedAmount(
                    value = BigDecimal("0.10"),
                    formatted = "0.10",
                    symbol = "$",
                    currency = "USD",
                    flag = "\uD83C\uDDFA\uD83C\uDDF8",
                    sats = 100L
                )
            )
        )

        sut = NotifyPaymentReceivedHandler(
            ioDispatcher = testDispatcher,
            activityRepo = activityRepo,
            receivedNotificationContent = ReceivedNotificationContent(
                context = context,
                currencyRepo = currencyRepo,
                settingsStore = settingsStore,
            ),
        )
    }

    @Test
    fun `a payment the wallet announces is shown with its contact and nothing is asked or marked again`() = test {
        whenever { activityRepo.attachPaykitContact("tx1") }.thenReturn(Result.success(Unit))
        val command = NotifyPaymentReceived.Command.OnchainReceived("tx1", sats = 700uL)

        val result = sut(command).getOrThrow()

        val sheet = assertIs<NotifyPaymentReceived.Result.ShowSheet>(result).sheet
        assertEquals(NewTransactionSheetType.ONCHAIN, sheet.type)
        assertEquals("tx1", sheet.paymentHashOrTxId)
        assertEquals(700L, sheet.sats)
        verify(activityRepo).attachPaykitContact("tx1")
        assertTrue(sut.present(command) {})
        verify(activityRepo, never()).markActivityAsSeen(any(), any())

        assertIs<NotifyPaymentReceived.Result.Skip>(sut(command).getOrThrow())
    }

    @Test
    fun `the sheet waits 2 seconds at most for the contact`() = test {
        whenever { activityRepo.attachPaykitContact(any()) }.doSuspendableAnswer { awaitCancellation() }

        val result = sut(NotifyPaymentReceived.Command.OnchainReceived("tx1", 700uL, includeNotification = true))

        assertIs<NotifyPaymentReceived.Result.ShowNotification>(result.getOrThrow())
        assertEquals(2_000L, testScheduler.currentTime)
    }

    @Test
    fun `lightning payment returns ShowSheet`() = test {
        val event = mock<PaymentEvent.Received> {
            on { amountMsat } doReturn 1000000uL
            on { paymentHash } doReturn "hash123"
            on { paymentId } doReturn "paymentId123"
        }
        whenever(activityRepo.isActivitySeen(any(), eq(WalletScope.default))).thenReturn(false)
        val command = NotifyPaymentReceived.Command.Lightning(event = event)

        val result = sut(command)

        assertTrue(result.isSuccess)
        val paymentResult = result.getOrThrow()
        assertTrue(paymentResult is NotifyPaymentReceived.Result.ShowSheet)
        assertEquals(NewTransactionSheetType.LIGHTNING, paymentResult.sheet.type)
        assertEquals(NewTransactionSheetDirection.RECEIVED, paymentResult.sheet.direction)
        assertEquals("hash123", paymentResult.sheet.paymentHashOrTxId)
        assertEquals(1000L, paymentResult.sheet.sats)
        verify(activityRepo, never()).markActivityAsSeen(any(), eq(WalletScope.default))

        val claimed = sut.claimPresentation(command)

        assertTrue(claimed)
        sut.recordPresentation(command)
        verify(activityRepo).markActivityAsSeen("paymentId123", WalletScope.default)
    }

    @Test
    fun `lightning payment returns ShowNotification when includeNotification is true`() = test {
        val event = mock<PaymentEvent.Received> {
            on { amountMsat } doReturn 1000000uL
            on { paymentHash } doReturn "hash123"
            on { paymentId } doReturn "paymentId123"
        }
        whenever(activityRepo.isActivitySeen(any(), eq(WalletScope.default))).thenReturn(false)
        val command = NotifyPaymentReceived.Command.Lightning(
            event = event,
            includeNotification = true,
        )

        val result = sut(command)

        assertTrue(result.isSuccess)
        val paymentResult = result.getOrThrow()
        assertTrue(paymentResult is NotifyPaymentReceived.Result.ShowNotification)
        assertEquals(NewTransactionSheetType.LIGHTNING, paymentResult.sheet.type)
        assertEquals("hash123", paymentResult.sheet.paymentHashOrTxId)
        assertNotNull(paymentResult.notification)
        assertEquals("Payment Received", paymentResult.notification.title)
        verify(activityRepo, never()).markActivityAsSeen(any(), eq(WalletScope.default))

        val claimed = sut.claimPresentation(command)

        assertTrue(claimed)
        sut.recordPresentation(command)
        verify(activityRepo).markActivityAsSeen("paymentId123", WalletScope.default)
    }

    @Test
    fun `lightning payment does not call onchain-specific methods`() = test {
        val event = mock<PaymentEvent.Received> {
            on { amountMsat } doReturn 1000000uL
            on { paymentHash } doReturn "hash123"
            on { paymentId } doReturn "paymentId123"
        }
        whenever(activityRepo.isActivitySeen(any(), eq(WalletScope.default))).thenReturn(false)
        val command = NotifyPaymentReceived.Command.Lightning(event = event)

        sut(command)

        verify(activityRepo, never()).attachPaykitContact(any())
    }

    @Test
    fun `lightning payment returns Skip when already seen`() = test {
        val event = mock<PaymentEvent.Received> {
            on { amountMsat } doReturn 1000000uL
            on { paymentHash } doReturn "hash123"
            on { paymentId } doReturn "paymentId123"
        }
        whenever(activityRepo.isActivitySeen("paymentId123", WalletScope.default)).thenReturn(true)
        val command = NotifyPaymentReceived.Command.Lightning(event = event)

        val result = sut(command)

        assertTrue(result.isSuccess)
        val paymentResult = result.getOrThrow()
        assertTrue(paymentResult is NotifyPaymentReceived.Result.Skip)
        verify(activityRepo, never()).markActivityAsSeen(any(), any())
    }

    @Test
    fun `lightning payment returns Skip when paymentId is null`() = test {
        val event = mock<PaymentEvent.Received> {
            on { amountMsat } doReturn 1000000uL
            on { paymentHash } doReturn "hash123"
            on { paymentId } doReturn null
        }
        val command = NotifyPaymentReceived.Command.Lightning(event = event)

        val result = sut(command)

        assertTrue(result.isSuccess)
        val paymentResult = result.getOrThrow()
        assertTrue(paymentResult is NotifyPaymentReceived.Result.Skip)
    }

    @Test
    fun `recordPresentation keeps the claim when marking as seen fails`() = test {
        val event = mock<PaymentEvent.Received> {
            on { amountMsat } doReturn 1000000uL
            on { paymentHash } doReturn "hash123"
            on { paymentId } doReturn "paymentId123"
        }
        whenever(activityRepo.markActivityAsSeen("paymentId123", WalletScope.default))
            .thenThrow(IllegalStateException("activity store unavailable"))
        val command = NotifyPaymentReceived.Command.Lightning(event = event)

        assertTrue(sut.claimPresentation(command))
        sut.recordPresentation(command)
        assertFalse(sut.claimPresentation(command))
    }

    @Test
    fun `present retains the claim after marking as seen succeeds`() = test {
        val event = mock<PaymentEvent.Received> {
            on { paymentId } doReturn "paymentId123"
        }
        val command = NotifyPaymentReceived.Command.Lightning(event = event)
        var presentationCount = 0

        val presented = sut.present(command) { presentationCount += 1 }

        assertTrue(presented)
        assertEquals(1, presentationCount)
        verify(activityRepo).markActivityAsSeen("paymentId123", WalletScope.default)
        assertFalse(sut.claimPresentation(command))
    }

    @Test
    fun `invoke returns Skip after the payment presentation is claimed`() = test {
        val event = mock<PaymentEvent.Received> {
            on { amountMsat } doReturn 1000000uL
            on { paymentHash } doReturn "hash123"
            on { paymentId } doReturn "paymentId123"
        }
        val command = NotifyPaymentReceived.Command.Lightning(event = event)
        assertTrue(sut.claimPresentation(command))

        val result = sut(command)

        assertTrue(result.getOrThrow() is NotifyPaymentReceived.Result.Skip)
        verify(activityRepo, never()).isActivitySeen(any(), eq(WalletScope.default))
    }

    @Test
    fun `claimPresentation leaves the payment available when presentation is not allowed`() = test {
        val event = mock<PaymentEvent.Received> {
            on { paymentId } doReturn "paymentId123"
        }
        val command = NotifyPaymentReceived.Command.Lightning(event = event)

        assertFalse(sut.claimPresentation(command) { false })
        assertTrue(sut.claimPresentation(command))
    }

    @Test
    fun `an onchain event of the node tells nobody`() {
        val details = TransactionDetails(amountSats = 5000L, inputs = emptyList(), outputs = emptyList())
        val event = LdkNodeEvent(
            Event.OnchainTransactionConfirmed(
                txid = "txidMapped",
                blockHash = "blockHash",
                blockHeight = 100u,
                confirmationTime = 1_700_000_000uL,
                details = details,
            ),
        )

        // The on-chain wallet announces payments itself, so the node's event tells nobody
        assertNull(NotifyPaymentReceived.Command.from(event, includeNotification = true))
    }
}
