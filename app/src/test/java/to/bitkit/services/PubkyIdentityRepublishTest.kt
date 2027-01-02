package to.bitkit.services

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PubkyIdentityRepublishTest {
    private val publicKey = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

    private interface Publisher {
        suspend fun publish(publicKey: String): Boolean
    }

    private fun TestScope.republisher(publisher: Publisher) =
        PubkyIdentityRepublisher(backgroundScope, publisher::publish)

    @Test
    fun `clock rollback retries publication and then resumes throttling`() = runTest {
        for (published in listOf(true, false)) {
            val publisher = mock<Publisher>()
            whenever(publisher.publish(any())).thenReturn(published)
            val sut = republisher(publisher)

            sut.republishIfNeeded(publicKey, now = 2_592_000_000)
            sut.republishIfNeeded(publicKey, now = 0)
            sut.republishIfNeeded(publicKey, now = 1_000)

            verify(publisher, times(2)).publish("pubky$publicKey")
        }
    }

    @Test
    fun `slow publication survives caller deadline and establishes success throttle`() = runTest {
        val publisher = mock<Publisher>()
        var published = false
        var cancelled = false
        whenever(publisher.publish(any())).doSuspendableAnswer {
            try {
                delay(10_100)
                published = true
                true
            } finally {
                cancelled = !currentCoroutineContext().isActive
            }
        }
        val sut = republisher(publisher)

        sut.republishIfNeeded(publicKey, now = 0)

        assertEquals(5_000L, currentTime)
        assertFalse(cancelled)
        assertFalse(published)
        sut.republishIfNeeded(publicKey, now = 60_000)
        verify(publisher).publish("pubky$publicKey")

        advanceTimeBy(5_100)
        runCurrent()
        assertTrue(published)
        assertFalse(cancelled)
        sut.republishIfNeeded(publicKey, now = 60_000)
        verify(publisher).publish("pubky$publicKey")
    }

    @Test
    fun `successful publication is throttled`() = runTest {
        val publisher = mock<Publisher>()
        whenever(publisher.publish(any())).thenReturn(true)
        val sut = republisher(publisher)

        sut.republishIfNeeded(publicKey, now = 0)
        sut.republishIfNeeded("pubky$publicKey", now = 1_799_000)
        sut.republishIfNeeded(publicKey, now = 1_800_000)

        verify(publisher, times(2)).publish("pubky$publicKey")
    }

    @Test
    fun `missing records and failures retry before success interval`() = runTest {
        for (fails in listOf(false, true)) {
            val publisher = mock<Publisher>()
            if (fails) {
                whenever(publisher.publish(any())).thenThrow(IllegalStateException("offline"))
            } else {
                whenever(publisher.publish(any())).thenReturn(false)
            }
            val sut = republisher(publisher)

            sut.republishIfNeeded(publicKey, now = 0)
            sut.republishIfNeeded(publicKey, now = 59_000)
            sut.republishIfNeeded(publicKey, now = 60_000)

            verify(publisher, times(2)).publish("pubky$publicKey")
        }
    }

    @Test
    fun `new identity has separate throttle`() = runTest {
        val publisher = mock<Publisher>()
        whenever(publisher.publish(any())).thenReturn(true)
        val sut = republisher(publisher)
        val otherKey = publicKey.dropLast(1) + "y"

        sut.republishIfNeeded(publicKey, now = 0)
        sut.republishIfNeeded(otherKey, now = 0)

        verify(publisher).publish("pubky$publicKey")
        verify(publisher).publish("pubky$otherKey")
    }

    @Test
    fun `concurrent triggers do not overlap publication`() = runTest {
        val gate = CompletableDeferred<Boolean>()
        val publisher = mock<Publisher>()
        whenever(publisher.publish(any())).doSuspendableAnswer { gate.await() }
        val sut = republisher(publisher)
        val first = async { sut.republishIfNeeded(publicKey, now = 0) }
        runCurrent()

        sut.republishIfNeeded(publicKey, now = 3_600_000)
        verify(publisher).publish("pubky$publicKey")

        gate.complete(true)
        first.await()
    }

    @Test
    fun `approval republish waits for a gated publication`() = runTest {
        val gate = CompletableDeferred<Boolean>()
        val publisher = mock<Publisher>()
        whenever(publisher.publish(any())).doSuspendableAnswer { gate.await() }
        val sut = republisher(publisher)

        val approval = async { sut.republishIfNeeded(publicKey, now = 0) }
        runCurrent()

        verify(publisher).publish("pubky$publicKey")
        assertFalse(approval.isCompleted)
        gate.complete(true)
        runCurrent()
        assertTrue(approval.isCompleted)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `publication timeout releases single flight for a throttled retry`() = runTest {
        val publisher = mock<Publisher>()
        var cancelled = false
        whenever(publisher.publish(any())).doSuspendableAnswer {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val sut = republisher(publisher)

        sut.republishIfNeeded(publicKey, now = 0)
        assertEquals(5_000L, currentTime)
        assertFalse(cancelled)
        sut.republishIfNeeded(publicKey, now = 60_000)
        assertEquals(10_000L, currentTime)
        verify(publisher).publish("pubky$publicKey")

        advanceTimeBy(19_999)
        runCurrent()
        assertFalse(cancelled)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(cancelled)

        whenever(publisher.publish(any())).thenReturn(true)
        sut.republishIfNeeded(publicKey, now = 59_000)
        verify(publisher).publish("pubky$publicKey")
        sut.republishIfNeeded(publicKey, now = 60_000)
        verify(publisher, times(2)).publish("pubky$publicKey")
    }

    @Test
    fun `caller cancellation stops its continuation but preserves ongoing publication`() = runTest {
        val gate = CompletableDeferred<Boolean>()
        val publisher = mock<Publisher>()
        whenever(publisher.publish(any())).doSuspendableAnswer { gate.await() }
        val sut = republisher(publisher)
        var continued = false
        val cancelledCaller = async {
            cancel()
            sut.republishIfNeeded(publicKey, now = 0)
            continued = true
        }
        cancelledCaller.join()
        assertFalse(continued)
        verify(publisher, never()).publish(any())

        val caller = async {
            sut.republishIfNeeded(publicKey, now = 0)
            continued = true
        }
        runCurrent()

        caller.cancelAndJoin()

        assertTrue(caller.isCancelled)
        assertFalse(continued)
        sut.republishIfNeeded(publicKey, now = 60_000)
        verify(publisher).publish("pubky$publicKey")
        gate.complete(true)
        runCurrent()
        sut.republishIfNeeded(publicKey, now = 60_000)
        verify(publisher).publish("pubky$publicKey")
    }
}
