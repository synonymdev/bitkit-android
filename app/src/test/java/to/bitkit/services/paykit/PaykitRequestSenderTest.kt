package to.bitkit.services.paykit

import com.synonym.paykit.WalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.repositories.ConnectivityRepo
import to.bitkit.repositories.ConnectivityState
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitRequestSenderTest : BaseUnitTest() {
    private val online = MutableStateFlow(ConnectivityState.CONNECTED)
    private val connectivityRepo = mock<ConnectivityRepo> { on { isOnline } doReturn online }
    private val sut by lazy { PaykitRequestSender(connectivityRepo, testDispatcher) }
    private val order = PaykitSentRequest(id = "id", payer = "payer", sats = 1uL, note = "", createdAtMs = 0)
    private val sent = order.copy(status = PaykitSentRequest.Status.REQUESTED)
    private val refusal = PaykitRequestsError.RecipientUnavailable()
    private val mayKeep = mutableListOf<Boolean>()
    private val mayDrop = mutableListOf<Boolean>()
    private val queued = mutableListOf<PaykitSentRequest>()
    private val ends = mutableListOf<Result<PaykitSentRequest>>()

    /** Starts a send that is prepared by [prepare], and then waits for Paykit's answer in [paykit]. */
    private fun start(
        paykit: CompletableDeferred<PaykitSentRequest> = CompletableDeferred(sent),
        prepare: suspend () -> Unit = {},
    ) = sut.start(
        send = { watch ->
            withContext(NonCancellable) { prepare() }
            mayKeep += watch.mayKeep(order)
            runCatching { paykit.await() }
                .onFailure { if (it is PaykitRequestsError.RecipientUnavailable) mayDrop += watch.mayDrop() }
                .getOrThrow()
        },
        onQueued = { queued += it },
        onEnd = { ends += it },
    )

    @Test
    fun `only a phone known to have no network is offline`() = test {
        for (state in ConnectivityState.entries) {
            online.value = state

            assertEquals(state == ConnectivityState.DISCONNECTED, sut.isOffline, state.name)
        }
    }

    @Test
    fun `all of the preparation has ten seconds, and what comes later is not kept`() = test {
        start { repeat(3) { delay(4.seconds) } }

        advanceTimeBy(9.seconds)
        runCurrent()
        assertTrue(ends.isEmpty())
        advanceTimeBy(2.seconds)

        assertIs<PaykitRequestsError.PreparationTimeout>(ends.single().exceptionOrNull())
        advanceUntilIdle()
        assertEquals(listOf(false), mayKeep)
        assertEquals(1, ends.size)
        assertTrue(queued.isEmpty())
    }

    @Test
    fun `a lost connection ends the preparation at once, but one still coming up doesn't`() = test {
        val network = CompletableDeferred<Unit>()
        start { network.await() }

        online.value = ConnectivityState.CONNECTING
        runCurrent()
        assertTrue(ends.isEmpty())
        online.value = ConnectivityState.DISCONNECTED
        runCurrent()

        assertIs<PaykitRequestsError.Offline>(ends.single().exceptionOrNull())
        online.value = ConnectivityState.CONNECTED
        network.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(false), mayKeep)
        assertEquals(1, ends.size)
    }

    @Test
    fun `leaving before the order is kept ends the send without a word`() = test {
        val network = CompletableDeferred<Unit>()
        val send = start { network.await() }

        assertTrue(send.leave())
        assertFalse(send.leave())
        network.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(false), mayKeep)
        assertTrue(queued.isEmpty())
        assertTrue(ends.isEmpty())
    }

    @Test
    fun `an answer within five seconds is shown as it is`() = test {
        val paykit = CompletableDeferred<PaykitSentRequest>()
        start(paykit)

        advanceTimeBy(4.seconds)
        paykit.complete(sent)
        advanceUntilIdle()

        assertTrue(queued.isEmpty())
        assertEquals(listOf(Result.success(sent)), ends)
    }

    @Test
    fun `nothing but Paykit's answer ends a send whose order is kept, which shows as queued after five seconds`() =
        test {
            val paykit = CompletableDeferred<PaykitSentRequest>()
            val send = start(paykit)
            assertEquals(listOf(true), mayKeep)

            assertFalse(send.leave())
            online.value = ConnectivityState.DISCONNECTED
            advanceTimeBy(4.seconds)
            runCurrent()
            assertTrue(queued.isEmpty())
            advanceTimeBy(60.seconds)
            assertEquals(listOf(order), queued)
            assertTrue(ends.isEmpty())
            paykit.complete(sent)
            advanceUntilIdle()

            assertEquals(listOf(Result.success(sent)), ends)
            assertEquals(1, queued.size)
        }

    @Test
    fun `a refused request may be dropped only while the user still waits for the answer`() = test {
        val answers = List(3) { CompletableDeferred<PaykitSentRequest>() }

        start(answers[0])
        answers[0].completeExceptionally(refusal)
        start(answers[1]).leave()
        answers[1].completeExceptionally(refusal)
        start(answers[2])
        advanceTimeBy(6.seconds)
        answers[2].completeExceptionally(refusal)
        advanceUntilIdle()

        assertEquals(listOf(true, false, false), mayDrop)
        assertEquals(1, queued.size)
        assertEquals(3, ends.size)
        ends.forEach { assertIs<PaykitRequestsError.RecipientUnavailable>(it.exceptionOrNull()) }
    }

    @Test
    fun `a send canceled from within once its order is kept ends as one that may have gone out`() = test {
        val answers = List(2) { CompletableDeferred<PaykitSentRequest>() }

        start(answers[0])
        answers[0].cancel()
        runCurrent()
        assertIs<WalletException.Closed>(ends.single().exceptionOrNull())
        assertTrue(queued.isEmpty())

        start(answers[1])
        advanceTimeBy(6.seconds)
        answers[1].cancel()
        advanceUntilIdle()

        assertIs<WalletException.Closed>(ends.last().exceptionOrNull())
        assertEquals(2, ends.size)
        assertEquals(1, queued.size)
        assertTrue(mayDrop.isEmpty())
    }

    @Test
    fun `an error or a time limit of the preparation's own calls ends it too`() = test {
        start { throw PaykitRequestsError.InvalidPublicKey() }
        start { withTimeout(5.seconds) { awaitCancellation() } }

        advanceTimeBy(6.seconds)

        assertIs<PaykitRequestsError.InvalidPublicKey>(ends[0].exceptionOrNull())
        assertIs<PaykitRequestsError.PreparationTimeout>(ends[1].exceptionOrNull())
        assertEquals(2, ends.size)
        assertTrue(mayKeep.isEmpty())
    }
}
