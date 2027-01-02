package to.bitkit.services.paykit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import to.bitkit.services.paykit.PaykitActionsUnderWay.Action
import to.bitkit.services.paykit.PaykitActionsUnderWay.Done
import to.bitkit.services.paykit.PaykitActionsUnderWay.Subject
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitActionsUnderWayTest {
    private var nowMs = 0L
    private val sut = PaykitActionsUnderWay(nowMs = { nowMs })
    private val subjects = listOf<Subject>(Subject.Subscription("1"), Subject.Allowance("1"), Subject.Contact("1"))

    /** Starts [action] with a call that does [before] and ends as [answer] says, as while the server doesn't answer. */
    private fun TestScope.start(
        action: Action,
        on: Subject,
        answer: Deferred<Unit>,
        isListed: Boolean = true,
        before: suspend () -> Unit = {},
    ) = async(start = CoroutineStart.UNDISPATCHED) {
        sut.run(action, on, { isListed }) {
            before()
            answer.await()
        }
    }

    private fun TestScope.told() = mutableListOf<Done>().also { told ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sut.wentThrough.collect { told += it } }
    }

    @Test
    fun `a second tap on the same makes no call while the first hangs, also with another answer`() = runTest {
        for (subject in subjects) {
            val answer = CompletableDeferred<Unit>()
            val first = start(Action.ACCEPT, subject, answer)
            assertEquals(mapOf(subject to Action.ACCEPT), sut.actions.value)

            var calls = 0
            for (action in Action.entries) assertNull(sut.run(action, subject) { calls++ }, "$action on $subject")
            assertEquals(0, calls)
            for (other in subjects - subject) assertTrue(sut.run(Action.ACCEPT, other) { calls++ }?.isSuccess == true)
            assertEquals(2, calls, "Another one can go on")

            answer.complete(Unit)
            assertTrue(first.await()?.isSuccess == true)
            assertTrue(sut.actions.value.isEmpty())
        }
    }

    @Test
    fun `the user is told once for each action that it isn't confirmed yet, and not after it went through`() = runTest {
        for (subject in subjects) {
            assertFalse(sut.tellsUnconfirmed(subject), "Nothing is under way")
            repeat(2) {
                val answer = CompletableDeferred<Unit>()
                val call = start(Action.ACCEPT, subject, answer)
                val isTold = List(2) { sut.tellsUnconfirmed(subject) }
                answer.completeExceptionally(AppError("Refused"))
                call.await()
                assertEquals(listOf(true, false), isTold)
            }
            val reads = CompletableDeferred<Unit>()
            val answered = start(Action.ACCEPT, subject, reads, isListed = false) { sut.onAnswered(subject) }
            val isUnconfirmed = sut.tellsUnconfirmed(subject)
            val isUnderWay = subject in sut.actions.value
            reads.complete(Unit)
            answered.await()
            assertFalse(isUnconfirmed, "Paykit answered, and what is read after that takes long")
            assertTrue(isUnderWay, "No second one meanwhile")
            assertTrue(subject in sut.actions.value)
            assertFalse(sut.tellsUnconfirmed(subject), "It went through")
        }
    }

    @Test
    fun `an acceptance has the time of its last step as its own call tells, also once it is over`() = runTest {
        for (subject in subjects) {
            nowMs = 1
            val step = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Unit>()
            val list = CompletableDeferred<Unit>()
            val accepting = async(start = CoroutineStart.UNDISPATCHED) {
                sut.run(Action.ACCEPT, subject, { list.await().let { true } }) {
                    step.await()
                    sut.onStep(subject)
                    answer.await()
                    sut.onAnswered(subject)
                }
            }
            nowMs = 2
            sut.onStep(subject)
            sut.onAnswered(subject)
            assertEquals(1L, sut.steppedAtMs(subject), "Another one tells nothing of it")

            step.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(2L, sut.steppedAtMs(subject))
            assertFalse(sut.isAccepted(subject))

            nowMs = 3
            answer.complete(Unit)
            testScheduler.runCurrent()
            sut.feedWasRead(sut.feedReadBegins())
            assertTrue(sut.actions.value.isEmpty())
            assertEquals(3L, sut.steppedAtMs(subject))
            assertTrue(sut.isAccepted(subject))

            nowMs = 4
            list.complete(Unit)
            accepting.await()
            assertEquals(3L, sut.steppedAtMs(subject), "Its first payment opens in time by it")
            assertFalse(sut.isAccepted(subject))
        }
    }

    @Test
    fun `an answer to anything but an acceptance counts no step and accepts nothing`() = runTest {
        val subject = subjects.first()
        for (action in Action.entries - Action.ACCEPT) {
            val answer = CompletableDeferred<Unit>()
            val call = start(action, subject, answer) { sut.onAnswered(subject) }

            assertNull(sut.steppedAtMs(subject), "$action")
            assertFalse(sut.isAccepted(subject), "$action")
            assertFalse(sut.tellsUnconfirmed(subject), "$action")
            answer.complete(Unit)
            call.await()
        }
    }

    @Test
    fun `an acceptance from before a sign-out counts nothing for a later one`() = runTest {
        val subject = subjects.first()
        val earlierAnswer = CompletableDeferred<Unit>()
        val earlier = async(start = CoroutineStart.UNDISPATCHED) {
            sut.run(Action.ACCEPT, subject) {
                earlierAnswer.await()
                sut.onStep(subject)
                sut.onAnswered(subject)
            }
        }
        sut.reset()
        assertNull(sut.steppedAtMs(subject))
        val laterAnswer = CompletableDeferred<Unit>()
        val later = start(Action.ACCEPT, subject, laterAnswer)

        nowMs = 1
        earlierAnswer.complete(Unit)
        earlier.await()

        val seen = Triple(sut.steppedAtMs(subject), sut.isAccepted(subject), sut.tellsUnconfirmed(subject))
        // Before the check, as a call goes on after a test that failed, which would wait for it.
        laterAnswer.complete(Unit)
        later.await()
        assertEquals(Triple(0L, false, true), seen)
    }

    @Test
    fun `a refused call says why and can be made again`() = runTest {
        val told = told()
        for (subject in subjects) {
            val answer = CompletableDeferred<Unit>()
            val first = start(Action.ACCEPT, subject, answer)

            answer.completeExceptionally(AppError("Refused"))

            assertEquals("Refused", first.await()?.exceptionOrNull()?.message)
            assertTrue(sut.actions.value.isEmpty())
            assertTrue(told.isEmpty(), "Its sheet stays")
            assertTrue(sut.run(Action.DECLINE, subject) {}?.isSuccess == true)
            told.clear()
        }
    }

    @Test
    fun `what the list doesn't show yet is under way until a read of the whole feed that began after it`() = runTest {
        val told = told()
        for (subject in subjects) {
            told.clear()
            val before = sut.feedReadBegins()
            val answer = CompletableDeferred<Unit>()
            val proposal = start(Action.PROPOSE, subject, answer, isListed = false)
            sut.feedWasRead(sut.feedReadBegins())
            assertEquals(mapOf(subject to Action.PROPOSE), sut.actions.value, "The call still hangs")

            val meanwhile = sut.feedReadBegins()
            answer.complete(Unit)
            assertTrue(proposal.await()?.isSuccess == true)
            assertEquals(listOf(Done(Action.PROPOSE, subject)), told, "Its sheet closes at once")

            sut.feedWasRead(before)
            sut.feedWasRead(meanwhile)
            assertEquals(mapOf(subject to Action.PROPOSE), sut.actions.value)

            sut.feedWasRead(sut.feedReadBegins())
            assertTrue(sut.actions.value.isEmpty())
            assertEquals(List(2) { Done(Action.PROPOSE, subject) }, told, "A sheet opened again meanwhile closes too")
        }
    }

    // The call can have the feed read itself, or that begins as Paykit keeps what the call was to do.
    @Test
    fun `what the list doesn't show has the feed read once more, after a read that began during its call`() = runTest {
        var reads = 0
        lateinit var underWay: PaykitActionsUnderWay
        underWay = PaykitActionsUnderWay(
            onAwaitsRead = {
                reads++
                underWay.feedWasRead(underWay.feedReadBegins())
            },
        )
        val subject: Subject = Subject.Contact("1")

        underWay.run(Action.PROPOSE, subject, { false }) { underWay.feedWasRead(underWay.feedReadBegins()) }

        assertEquals(1, reads)
        assertTrue(underWay.actions.value.isEmpty())

        underWay.run(Action.PROPOSE, subject) {}
        underWay.run<Unit>(Action.PROPOSE, subject, { false }) { throw AppError("Refused") }
        val readMeanwhile: suspend (Unit) -> Boolean = {
            underWay.feedWasRead(underWay.feedReadBegins())
            false
        }
        underWay.run(Action.PROPOSE, subject, readMeanwhile) {}
        assertEquals(1, reads, "Nothing waits for one after these")
    }

    @Test
    fun `what Paykit may have refused closes no sheet as it ends, except the one that could propose again`() = runTest {
        val told = told()
        val subject: Subject = Subject.Allowance("1")
        for (action in Action.entries) {
            sut.run(action, subject, { false }) {}
            sut.onRefused()
            assertEquals(mapOf(subject to action), sut.actions.value, "A read to the end can still be to come")
            told.clear()

            sut.feedWasRead(sut.feedReadBegins())
            assertTrue(sut.actions.value.isEmpty())
            assertEquals(listOf(Done(action, subject)).filter { action == Action.PROPOSE }, told)

            sut.run(action, subject, { false }) {}
            told.clear()
            sut.feedWasRead(sut.feedReadBegins())
            assertEquals(listOf(Done(action, subject)), told, "Nothing was refused since it began")
        }
    }

    @Test
    fun `an action ends also when the one who made it is gone`() = runTest {
        val told = told()
        val subject: Subject = Subject.Allowance("1")
        val answer = CompletableDeferred<Unit>()
        val accepting = start(Action.ACCEPT, subject, answer)

        val leaving = launch(start = CoroutineStart.UNDISPATCHED) { accepting.cancelAndJoin() }
        assertEquals(mapOf(subject to Action.ACCEPT), sut.actions.value)
        assertTrue(told.isEmpty())

        answer.complete(Unit)
        leaving.join()
        assertTrue(sut.actions.value.isEmpty())
        assertFalse(told.isEmpty())
    }

    @Test
    fun `why a call failed is told before its action ends, and to nobody once the sign-in ended`() = runTest {
        val subject: Subject = Subject.Allowance("1")
        for (hasSignedOut in listOf(false, true)) {
            val toldWhileUnderWay = mutableListOf<Boolean>()
            val answer = CompletableDeferred<Unit>()
            val accepting = async(start = CoroutineStart.UNDISPATCHED) {
                sut.run(
                    action = Action.ACCEPT,
                    on = subject,
                    onFailed = { toldWhileUnderWay += subject in sut.actions.value },
                ) { answer.await() }
            }

            if (hasSignedOut) sut.reset()
            answer.completeExceptionally(AppError("Refused"))

            assertTrue(accepting.await()?.isFailure == true)
            assertEquals(listOf(true).filter { !hasSignedOut }, toldWhileUnderWay)
            assertTrue(sut.actions.value.isEmpty())
        }
    }

    @Test
    fun `an action from before a sign-out touches none after it`() = runTest {
        val told = told()
        val subject: Subject = Subject.Allowance("1")
        val earlierAnswer = CompletableDeferred<Unit>()
        val earlier = start(Action.ACCEPT, subject, earlierAnswer)

        sut.reset()
        assertTrue(sut.actions.value.isEmpty())
        val laterAnswer = CompletableDeferred<Unit>()
        val later = start(Action.DECLINE, subject, laterAnswer)
        earlierAnswer.complete(Unit)
        earlier.await()

        assertEquals(mapOf(subject to Action.DECLINE), sut.actions.value)
        assertTrue(told.isEmpty())

        laterAnswer.complete(Unit)
        later.await()
        assertTrue(sut.actions.value.isEmpty())
        assertFalse(told.isEmpty())
    }
}
