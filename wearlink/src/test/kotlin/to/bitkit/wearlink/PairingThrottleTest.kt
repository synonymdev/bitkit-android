package to.bitkit.wearlink

import kotlinx.coroutines.test.runTest
import to.bitkit.wearlink.testing.InMemoryThrottleStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PairingThrottleTest {
    private var now = 1_000_000L
    private val store = InMemoryThrottleStore()
    private val throttle = PairingThrottle(store) { now }

    @Test
    fun `the fourth unfinished try within the lock is refused`() = runTest {
        repeat(PairingThrottle.MAX_ATTEMPTS) { throttle.begin() }

        val error = assertFailsWith<LinkError.Throttled> { throttle.begin() }

        assertEquals(now + PairingThrottle.LOCK.inWholeMilliseconds, error.untilMs)
    }

    @Test
    fun `tries start again once the lock is over`() = runTest {
        repeat(PairingThrottle.MAX_ATTEMPTS) { throttle.begin() }
        now += PairingThrottle.LOCK.inWholeMilliseconds

        throttle.begin()

        assertEquals(ThrottleState(attempts = 1), store.state)
    }

    @Test
    fun `a finished transfer clears the count`() = runTest {
        repeat(PairingThrottle.MAX_ATTEMPTS - 1) { throttle.begin() }
        throttle.reset()

        repeat(PairingThrottle.MAX_ATTEMPTS - 1) { throttle.begin() }

        assertEquals(0, store.state.lockedUntilMs)
    }

    @Test
    fun `the count survives a restart`() = runTest {
        repeat(PairingThrottle.MAX_ATTEMPTS) { throttle.begin() }

        assertFailsWith<LinkError.Throttled> { PairingThrottle(InMemoryThrottleStore(store.state)) { now }.begin() }
    }
}
