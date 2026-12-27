package to.bitkit.services.paykit

import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentStage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PaykitPaymentResumesTest {
    private val news = MutableStateFlow(PaykitPaymentNews())
    private val sut = PaykitPaymentResumes(news)
    private val wholeReads = MutableStateFlow(1L)

    // The whole reads the wallet answered that are still handled.
    private var readsAhead = 0
    private var payments: List<PaymentEntry>? = emptyList()
    private var reads = 0
    private val resumedAt = mutableListOf<Long>()

    @Test
    fun `with no payment open it asks once, and a return asks nothing more`() = runTest {
        follow()
        news.update { it.copy(returns = 1) }
        advanceTimeBy(1.hours)

        assertEquals(listOf(0L), resumed())
        assertEquals(1, reads)
    }

    @Test
    fun `a return asks again once a payment was made or the method learned of one since`() = runTest {
        follow()
        news.update { it.begun().ended(isDecided = true) }
        runCurrent()
        assertEquals(listOf(0L), resumed())

        news.update { it.copy(returns = 1) }
        runCurrent()
        assertEquals(listOf(0L), resumed())

        payments = listOf(payment("first", PaymentStage.FINISHED, isPaid = true))
        news.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
        runCurrent()
        assertEquals(emptyList(), resumed())
        news.update { it.copy(returns = 2) }
        runCurrent()
        assertEquals(listOf(0L), resumed())
    }

    @Test
    fun `a payment left undecided asks at once, then after growing pauses until none is open`() = runTest {
        follow()
        advanceTimeBy(1.minutes)
        assertEquals(listOf(0L), resumed())

        payments = listOf(payment("first", PaymentStage.PAYING))
        news.update { it.begun() }
        advanceTimeBy(1.minutes)
        assertEquals(emptyList(), resumed(), "None while Paykit pays")
        news.update { it.ended(isDecided = false) }
        advanceTimeBy(18.minutes)
        assertEquals(minutes(2, 3, 5, 9, 14, 19), resumed())

        payments = listOf(payment("first", PaymentStage.FINISHED))
        advanceTimeBy(1.hours)
        assertEquals(minutes(24), resumed())
    }

    @Test
    fun `how a payment ended is asked for at once also while paykit makes another one`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING), payment("second", PaymentStage.PAYING))
        follow()
        advanceTimeBy(10.seconds)
        resumed()
        news.update { it.begun().began("third") }
        runCurrent()
        assertEquals(emptyList(), resumed(), "Nothing says that one ended")

        news.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
        runCurrent()
        assertEquals(listOf(10L), resumed())
        // One that also began since ended before the other one.
        news.update { it.begun().ended(isDecided = false) }
        runCurrent()
        assertEquals(listOf(10L), resumed())

        payments = listOf(payment("first", PaymentStage.FINISHED, isPaid = true), payment("second"), payment("third"))
        news.update { it.copy(results = it.results + ("third" to PaykitMethodAttempt.State.PAID)) }
        advanceTimeBy(30.seconds)
        assertEquals(emptyList(), resumed(), "Its own call tells of it")
        news.update { it.ended(isDecided = true, "third") }
        runCurrent()
        assertEquals(1, resumed().size)
    }

    @Test
    fun `the late end of an earlier payment is asked for at once also while paykit makes another one`() = runTest {
        payments = listOf(payment("first"), payment("second"))
        follow()
        advanceTimeBy(10.seconds)
        resumed()
        news.update { it.begun().began("third") }
        runCurrent()
        assertEquals(emptyList(), resumed(), "Nothing says that one ended")

        // Paid after all, which Paykit shows as failed.
        news.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
        runCurrent()
        assertEquals(listOf(10L), resumed())

        payments = listOf(
            payment("first", isPaid = true),
            payment("second", isPaid = true),
            payment("third", PaymentStage.PAYING),
        )
        val results = listOf("second", "third").associateWith { PaykitMethodAttempt.State.PAID }
        news.update { it.copy(results = it.results + results) }
        runCurrent()
        assertEquals(emptyList(), resumed(), "Paykit knows of the second one, and a call still tells of the third")

        payments = listOf(payment("first", isPaid = true), payment("second", isPaid = true), payment("third"))
        news.update { it.ended(isDecided = true, "third") }
        runCurrent()
        assertEquals(listOf(10L), resumed(), "Its call ended without Paykit knowing that it was paid")
    }

    @Test
    fun `the late end of an earlier payment is asked for also when the payments don't load as another is made`() =
        runTest {
            payments = listOf(payment("first"))
            follow()
            advanceTimeBy(10.seconds)
            resumed()
            news.update { it.begun().began("second") }

            // Paid after all, which Paykit shows as failed.
            payments = null
            news.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
            runCurrent()
            assertEquals(listOf(10L), resumed())
            payments = listOf(payment("first", isPaid = true), payment("second"))
            news.update { it.ended(isDecided = true, "second") }
            advanceTimeBy(1.hours)
            assertEquals(listOf(70L), resumed(), "Once more, as nothing told what was open")
        }

    @Test
    fun `every stage but the last two counts as open`() = runTest {
        val open = PaymentStage.entries - PaymentStage.FINISHED - PaymentStage.ABANDONED
        for (stage in PaymentStage.entries) {
            payments = listOf(payment("first", stage))
            resumedAt.clear()
            val following = launch { sut.run(stage, { payments }, wholeReads) { named(resume()) } }
            advanceTimeBy(90.seconds)
            following.cancel()

            assertEquals(if (stage in open) 2 else 1, resumedAt.size, "$stage")
        }
    }

    @Test
    fun `what the method learned asks at once, only when paykit doesn't have it`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING))
        follow()
        advanceTimeBy(10.seconds)
        resumed()

        news.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.FAILED)) }
        runCurrent()
        assertEquals(listOf(10L), resumed())

        payments = listOf(payment("first", PaymentStage.FINISHED))
        advanceTimeBy(1.hours)
        resumed()
        // Paid after all, which Paykit shows as failed.
        news.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
        runCurrent()
        assertEquals(1, resumed().size)

        payments = listOf(payment("first", PaymentStage.FINISHED, isPaid = true), payment("second", isPaid = true))
        val results = mapOf("first" to PaykitMethodAttempt.State.PAID, "second" to PaykitMethodAttempt.State.PAID)
        news.update { it.begun().copy(results = results).ended(isDecided = true) }
        advanceTimeBy(1.hours)
        assertEquals(emptyList(), resumed())
    }

    @Test
    fun `a payment paykit began and gave up on asks at once`() = runTest {
        follow()
        advanceTimeBy(10.seconds)
        resumed()

        payments = listOf(payment("first", PaymentStage.ATTEMPTED))
        news.update { it.begun().ended(isDecided = true) }
        runCurrent()

        assertEquals(listOf(10L), resumed())
    }

    @Test
    fun `a payment called uncertain asks once more after the next whole read, else after the pauses`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING))
        follow { setOf("first") }
        assertEquals(listOf(0L), resumed())

        advanceTimeBy(10.seconds)
        repeat(2) {
            wholeReads.update { it + 1 }
            runCurrent()
        }
        assertEquals(listOf(10L), resumed())

        advanceTimeBy(61.seconds)
        wholeReads.update { it + 1 }
        advanceTimeBy(1.minutes)
        assertEquals(listOf(70L), resumed())

        news.update { it.copy(returns = 1) }
        runCurrent()
        wholeReads.update { it + 1 }
        runCurrent()
        assertEquals(listOf(131L, 131), resumed(), "Asked for anew")
    }

    @Test
    fun `a payment called uncertain is asked for after the next whole read however long that takes`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING))
        var asked = 0
        follow { setOf("first").takeIf { ++asked != 2 } }
        advanceTimeBy(200.seconds)
        assertEquals(listOf(0L, 60, 180), resumed(), "One of them failed")

        repeat(2) {
            wholeReads.update { it + 1 }
            runCurrent()
        }

        assertEquals(listOf(200L), resumed())
    }

    @Test
    fun `a payment called uncertain is asked for no more once none is open`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING))
        follow { setOf("first") }
        payments = listOf(payment("first", PaymentStage.FINISHED))
        advanceTimeBy(61.seconds)
        assertEquals(listOf(0L, 60), resumed())

        wholeReads.update { it + 1 }
        advanceTimeBy(1.hours)

        assertEquals(emptyList(), resumed())
    }

    @Test
    fun `a payment that turns uncertain only after a pause is asked for after the next whole read too`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING), payment("second", PaymentStage.PAYING))
        var uncertain = setOf("second")
        follow { uncertain }
        wholeReads.update { it + 1 }
        runCurrent()
        assertEquals(listOf(0L, 0), resumed())

        uncertain = setOf("first", "second")
        advanceTimeBy(61.seconds)
        assertEquals(listOf(60L), resumed())
        repeat(2) {
            wholeReads.update { it + 1 }
            runCurrent()
        }

        assertEquals(listOf(61L), resumed(), "Not only after the next pause, and once")
    }

    @Test
    fun `a question that fails after a whole read is made up for after the next one`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING))
        var asked = 0
        follow { setOf("first").takeIf { ++asked != 2 } }

        repeat(3) {
            advanceTimeBy(10.seconds)
            wholeReads.update { it + 1 }
            runCurrent()
        }

        assertEquals(listOf(0L, 10, 20), resumed())
    }

    @Test
    fun `a question that fails while a whole read is still handled is made up for after the one after it`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING))
        readsAhead = 1
        var asked = 0
        follow { setOf("first").takeIf { ++asked != 2 } }
        news.update { it.copy(returns = 1) }
        runCurrent()
        assertEquals(listOf(0L, 0), resumed(), "The second one failed")

        readsAhead = 0
        repeat(2) {
            advanceTimeBy(10.seconds)
            wholeReads.update { it + 1 }
            runCurrent()
        }

        assertEquals(listOf(20L), resumed())
    }

    @Test
    fun `a payment called uncertain is asked for after the next whole read also when the payments didn't load`() =
        runTest {
            payments = null
            follow { setOf("first") }
            assertEquals(listOf(0L), resumed())

            payments = listOf(payment("first", PaymentStage.PAYING))
            advanceTimeBy(10.seconds)
            repeat(2) {
                wholeReads.update { it + 1 }
                runCurrent()
            }

            assertEquals(listOf(10L), resumed(), "Not only after a pause, and once")
        }

    @Test
    fun `a whole read asks nothing by itself, and puts no pause off`() = runTest {
        payments = listOf(payment("first", PaymentStage.PAYING))
        follow()

        repeat(5) {
            advanceTimeBy(20.seconds)
            wholeReads.update { it + 1 }
        }

        assertEquals(listOf(0L, 60), resumed())
    }

    @Test
    fun `a resume that failed is tried again after the pauses, and one asked for meanwhile follows it`() = runTest {
        var isAnswered = false
        follow {
            delay(10.seconds)
            emptySet<String>().takeIf { isAnswered }
        }
        advanceTimeBy(5.seconds)
        assertEquals(listOf(0L), resumed())

        news.update { it.begun().ended(isDecided = false) }
        advanceTimeBy(16.seconds)
        assertEquals(listOf(10L), resumed())

        isAnswered = true
        advanceTimeBy(1.hours)
        assertEquals(listOf(80L), resumed())
    }

    @Test
    fun `a payment paid after all just after paykit was asked is asked for when the wallet opens again`() = runTest {
        payments = listOf(payment("first"))
        val following = launch {
            val run = coroutineContext.job
            sut.run("wallet", { payments.also { run.cancel() } }, wholeReads) {
                news.update { it.copy(results = mapOf("first" to PaykitMethodAttempt.State.PAID)) }
                named(resume())
            }
        }
        runCurrent()
        assertTrue(following.isCancelled)
        assertEquals(1, resumed().size)

        follow()

        assertEquals(1, resumed().size)
    }

    @Test
    fun `a resume that failed is tried again although another payment ended meanwhile`() = runTest {
        follow { null }
        advanceTimeBy(10.seconds)
        assertEquals(listOf(0L), resumed())

        news.update { it.begun().ended(isDecided = true) }
        advanceTimeBy(61.seconds)

        assertEquals(listOf(70L), resumed())
    }

    @Test
    fun `the same wallet opened again asks only when something was open, or after it was forgotten`() = runTest {
        suspend fun open(wallet: String): Int {
            resumedAt.clear()
            val following = launch { sut.run(wallet, { payments }, wholeReads) { named(resume()) } }
            advanceTimeBy(1.seconds)
            following.cancel()
            return resumedAt.size
        }
        assertEquals(1, open("first"))
        assertEquals(0, open("first"))
        assertEquals(1, open("second"))
        assertEquals(1, open("first"))

        sut.forget()
        payments = listOf(payment("first", PaymentStage.OTHER))
        assertEquals(1, open("first"))
        assertEquals(1, open("first"))
    }

    private fun TestScope.follow(resume: suspend () -> Set<String>? = { emptySet() }) {
        backgroundScope.launch {
            sut.run(
                wallet = "wallet",
                payments = {
                    reads++
                    payments
                },
                wholeReads = wholeReads,
            ) {
                resumedAt += currentTime / 1_000
                resume()?.let { named(it) }
            }
        }
        runCurrent()
    }

    private fun resume(): Set<String> {
        resumedAt += 0
        return emptySet()
    }

    private fun named(attemptIds: Set<String>) = PaykitUncertainPayments(attemptIds, wholeReads.value + readsAhead)

    private fun resumed() = resumedAt.toList().also { resumedAt.clear() }

    private fun minutes(vararg minutes: Long) = minutes.map { it * 60 }

    private fun payment(id: String, stage: PaymentStage = PaymentStage.FINISHED, isPaid: Boolean = false) =
        mock<PaymentEntry> {
            on { attemptId } doReturn id
            on { this.stage } doReturn stage
            on { paidByMethod } doReturn isPaid
        }
}
