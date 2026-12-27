package to.bitkit.services

import com.synonym.bitkitcore.onchainBroadcastRawTx
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Test
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.Bolt11Payment
import org.lightningdevkit.ldknode.Node
import org.mockito.Mockito.mockSingleton
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.ServiceError
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PaymentDeadlineSubmissionTest : BaseUnitTest() {
    private val deadline = Instant.parse("2026-10-06T12:00:00.123456789Z")

    @Test
    fun `a Lightning payment over the node is refused when its deadline passes in the queue`() = test {
        var now = deadline
        val payment = mock<Bolt11Payment>()
        val node = mock<Node> { on { bolt11Payment() } doReturn payment }
        val service = LightningService(
            bgDispatcher = testDispatcher,
            ioDispatcher = testDispatcher,
            keychain = mock(),
            vssStoreIdProvider = mock(),
            settingsStore = mock(),
            loggerLdk = mock(),
            ldkQueue = StandardTestDispatcher(testScheduler),
            clock = object : Clock {
                override fun now() = now
            },
        ).also { it.node = node }
        val invoice = mock<Bolt11Invoice>()
        mockSingleton(Bolt11Invoice.Companion).use {
            whenever(Bolt11Invoice.fromStr("bolt11")).thenReturn(invoice)
            whenever(payment.send(invoice, null)).thenReturn("payment")

            assertEquals("payment", service.send("bolt11", paymentDeadlineAt = deadline))

            val late = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { service.send("bolt11", paymentDeadlineAt = deadline) }
            }
            now = deadline + 1.nanoseconds
            runCurrent()

            assertIs<ServiceError.PaymentDeadlineExpired>(late.await().exceptionOrNull()?.cause)
            verify(payment).send(invoice, null)
        }
    }

    @Test
    fun `hardware broadcast checks inclusive deadline inside the CORE queue`() = test {
        var now = deadline
        val service = TrezorService(
            mock(),
            mock(),
            object : Clock {
                override fun now() = now
            },
        )
        withContext(ServiceQueue.CORE.queueContext) {
            mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { native ->
                native.`when`<String> {
                    runBlocking { onchainBroadcastRawTx("signed-tx", "electrum") }
                }.thenReturn("txid")
                assertEquals("txid", service.broadcastRawTx("signed-tx", "electrum", deadline))
                now = deadline + 1.nanoseconds

                val error = runCatching { service.broadcastRawTx("signed-tx", "electrum", deadline) }.exceptionOrNull()

                assertIs<ServiceError.PaymentDeadlineExpired>(error?.cause)
                native.verify { runBlocking { onchainBroadcastRawTx("signed-tx", "electrum") } }
                native.verifyNoMoreInteractions()
            }
        }
    }
}
