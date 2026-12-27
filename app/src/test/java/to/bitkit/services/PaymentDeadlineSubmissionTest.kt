package to.bitkit.services

import com.synonym.bitkitcore.onchainBroadcastRawTx
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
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
