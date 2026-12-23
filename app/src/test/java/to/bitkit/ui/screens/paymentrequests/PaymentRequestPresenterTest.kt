package to.bitkit.ui.screens.paymentrequests

import app.cash.turbine.test
import com.synonym.paykit.Amount
import com.synonym.paykit.OneTimeRequestStatus
import com.synonym.paykit.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PaymentRequestPresenterTest : BaseUnitTest() {
    companion object {
        private const val ALICE = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val BOB = "pubky8pinxras7ttb4i1bix6bgnpy9n3fqn9i9o4pg7stpmu5m7qyh4co"
    }

    private val paying = MutableStateFlow(emptySet<String>())
    private val requests = mock<PaykitWalletRequests> { on { paying } doReturn paying }
    private var stored: String? = null
    private val keychain = mock<Keychain> {
        on { loadString(any()) } doAnswer { stored }
        onBlocking { upsertString(any(), any()) } doAnswer { stored = it.getArgument(1) }
    }
    private var identity: String? = ALICE

    private fun presenter() =
        PaymentRequestPresenter(requests, PaykitShownRequests(keychain, testDispatcher)) { identity }

    @Test
    fun `a wipe waits out a mark under way, so nothing is saved after it`() = test {
        val saving = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Unit>()
        whenever(keychain.upsertString(any(), any())).doSuspendableAnswer {
            saving.complete(Unit)
            finishSave.await()
        }
        val sut = presenter()
        launch { sut.markShown(payable()) }
        saving.await()
        var isWipeDone = false
        val wipe = launch {
            sut.resetForWipe()
            isWipeDone = true
        }
        assertFalse(isWipeDone)

        finishSave.complete(Unit)
        wipe.join()

        assertTrue(isWipeDone)
    }

    @Test
    fun `a request whose sheet was visible never opens by itself again, after a relaunch or an identity switch`() =
        test {
            whenever(requests.isSynced).thenReturn(true)
            whenever(requests.changes).thenReturn(MutableSharedFlow())
            var incoming = listOf(payable(), payable(2))
            whenever(requests.incomingRequests()).thenAnswer { incoming }
            val shown = mutableListOf<PaykitIncomingRequest>()
            val before = presenter()
            before.markShown(payable(2))
            before.presentNext({ true }) { shown += it }
            // Not visible yet, so the next read presents it again.
            before.presentNext({ true }) { shown += it }
            before.markShown(payable())
            assertEquals(listOf(payable().key, payable().key), shown.map { it.key })

            val relaunched = presenter()
            relaunched.presentNext({ true }) { shown += it }
            identity = BOB
            relaunched.reset()
            relaunched.presentNext({ true }) { shown += it }
            relaunched.markShown(payable())
            identity = ALICE
            relaunched.reset()
            relaunched.presentNext({ true }) { shown += it }
            assertEquals(listOf(payable().key, payable().key, payable().key), shown.map { it.key })

            // Trimmed to what the wallet lists: one gone from the list and back opens again.
            incoming = listOf(payable(2))
            presenter().presentNext({ true }) { shown += it }
            incoming = listOf(payable(), payable(2))
            presenter().presentNext({ true }) { shown += it }
            assertEquals(4, shown.size)
        }

    @Test
    fun `a shown set that can't be read presents nothing and is never saved over`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable()))
        stored = "unreadable"
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { shown += it }
        sut.markShown(payable())

        assertTrue(shown.isEmpty())
        assertEquals("unreadable", stored)
    }

    @Test
    fun `a reset while a check reads the requests presents nothing of the old wallet`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val read = CompletableDeferred<List<PaykitIncomingRequest>>()
        whenever(requests.incomingRequests()).doSuspendableAnswer { read.await() }
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        val check = launch { sut.presentNext({ true }) { shown += it } }
        testScheduler.runCurrent()

        sut.reset()
        read.complete(listOf(payable()))
        check.join()

        assertTrue(shown.isEmpty())
        assertEquals(0, sut.payableCount.first())
    }

    @Test
    fun `a check asked while one reads waits for it, then reads again and presents what arrived`() = test {
        whenever(requests.isSynced).thenReturn(true)
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val firstRead = CompletableDeferred<List<PaykitIncomingRequest>>()
        var reads = 0
        whenever(requests.incomingRequests()).doSuspendableAnswer {
            if (++reads == 1) firstRead.await() else listOf(payable())
        }
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        val first = launch { sut.presentNext({ true }) { shown += it } }
        testScheduler.runCurrent()

        val second = launch { sut.presentNext({ true }) { shown += it } }
        testScheduler.runCurrent()
        firstRead.complete(emptyList())
        first.join()
        second.join()

        assertEquals(2, reads)
        assertEquals(listOf(payable().key), shown.map { it.key })
    }

    @Test
    fun `every read after the wallet reads its feed presents a new request, never one already shown`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        var incoming: List<PaykitIncomingRequest>? = null
        var isSynced = false
        whenever(requests.incomingRequests()).thenAnswer { incoming ?: throw PaykitWalletClosedError() }
        whenever(requests.isSynced).thenAnswer { isSynced }
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()
        val present = { request: PaykitIncomingRequest -> shown += request }

        sut.presentNext({ true }, present)
        incoming = listOf(payable())
        sut.presentNext({ true }, present)
        assertTrue(shown.isEmpty())
        assertEquals(1, sut.payableCount.first())

        isSynced = true
        sut.presentNext({ true }, present)
        sut.markShown(payable())
        assertEquals(listOf(payable().key), shown.map { it.key })

        incoming = listOf(payable(), payable(2))
        sut.presentNext({ false }, present)
        assertEquals(1, shown.size)
        sut.presentNext({ true }, present)
        sut.markShown(payable(2))
        sut.presentNext({ true }, present)
        assertEquals(listOf(payable().key, payable(2).key), shown.map { it.key })
    }

    @Test
    fun `a request a restore held counts on the bell but is never presented`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests())
            .thenReturn(listOf(payable(status = PaykitIncomingRequest.Status.HELD)))
        whenever(requests.isSynced).thenReturn(true)
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { shown += it }

        assertTrue(shown.isEmpty())
        assertEquals(1, sut.payableCount.first())
    }

    @Test
    fun `a request being paid waits on the bell no more`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests()).thenReturn(listOf(payable(), payable(2)))
        val sut = presenter()
        sut.presentNext({ false }) {}
        assertEquals(2, sut.payableCount.first())

        paying.value = setOf(payable().key)

        assertEquals(1, sut.payableCount.first())
    }

    @Test
    fun `the user hears once of a request that expired unopened, and not of one being paid or never seen`() = test {
        val expired = PaykitIncomingRequest.Status.EXPIRED
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        whenever(requests.incomingRequests())
            .thenReturn(listOf(payable(), payable(2), payable(3, expired)))
            .thenReturn(listOf(payable(1, expired), payable(2, expired), payable(3, expired)))
        val sut = presenter()

        sut.expired.test {
            sut.presentNext({ false }) {}
            expectNoEvents()

            paying.value = setOf(payable(2).key)
            sut.presentNext({ false }) {}
            assertEquals(listOf(payable().key), awaitItem().map { it.key })

            sut.presentNext({ false }) {}
            expectNoEvents()
        }
    }

    @Test
    fun `an unrecorded request is shown without pay, neither counted nor presented`() = test {
        whenever(requests.changes).thenReturn(MutableSharedFlow())
        val status = PaykitIncomingRequest.status(OneTimeRequestStatus.UNRECORDED, isReceipted = false)
        val unrecorded = payable(status = status)
        whenever(requests.incomingRequests()).thenReturn(listOf(unrecorded))
        whenever(requests.isSynced).thenReturn(true)
        val sut = presenter()
        val shown = mutableListOf<PaykitIncomingRequest>()

        sut.presentNext({ true }) { shown += it }

        assertEquals(PaykitIncomingRequest.Status.UNAVAILABLE, status)
        assertFalse(unrecorded.isPayable)
        assertTrue(shown.isEmpty())
        assertEquals(0, sut.payableCount.first())
    }

    private fun payable(
        seed: Int = 1,
        status: PaykitIncomingRequest.Status = PaykitIncomingRequest.Status.PAYABLE,
    ) = PaykitIncomingRequest(
        id = RequestId(ByteArray(32), ByteArray(32) { seed.toByte() }),
        payee = "pubky",
        amount = Amount("btc", "0.0001"),
        note = "",
        expiresAtMs = null,
        status = status,
        manualOnly = false,
    )
}
