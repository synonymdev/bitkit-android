package to.bitkit.services.paykit

import com.synonym.paykit.PaymentOutcome
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PaykitPaymentOutcomesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val applied = mutableListOf<PaymentOutcome>()
    private val acknowledged = mutableListOf<PaymentOutcome>()
    private var applyError: Throwable? = null

    private val ledger by lazy {
        PaykitJsonFile(
            File(folder.root, "outcomes.json"),
            MapSerializer(String.serializer(), PaykitOutcomeRank.serializer()),
        ) { emptyMap() }
    }

    private val sut by lazy {
        PaykitPaymentOutcomes(
            ledger = ledger,
            apply = { outcome ->
                applyError?.let { throw it }
                applied += outcome
            },
            acknowledge = { acknowledged += it },
        )
    }

    @Test
    fun `an outcome is acted on then acknowledged`() = runTest {
        val paid = PaymentOutcome.Paid("a", "message")

        sut.handle(listOf(paid))

        assertEquals(listOf<PaymentOutcome>(paid), applied)
        assertEquals(listOf<PaymentOutcome>(paid), acknowledged)
        assertEquals(mapOf("a" to PaykitOutcomeRank.PAID), ledger.load())
    }

    @Test
    fun `a weaker or equal repeat is only acknowledged`() = runTest {
        sut.handle(listOf(PaymentOutcome.Paid("a", "message")))
        applied.clear()

        sut.handle(
            listOf(PaymentOutcome.Paid("a", "message"), PaymentOutcome.Failed("a", "late"), PaymentOutcome.Pending("a"))
        )

        assertTrue(applied.isEmpty())
        assertEquals(4, acknowledged.size)
    }

    @Test
    fun `paid after failed is acted on and acknowledged again, as after an upgrade`() = runTest {
        val failed = PaymentOutcome.Failed("a", "no route")
        val paid = PaymentOutcome.Paid("a", "message")

        sut.handle(listOf(failed))
        sut.handle(listOf(paid))

        assertEquals(listOf(failed, paid), applied)
        assertEquals(listOf(failed, paid), acknowledged)
        assertEquals(PaykitOutcomeRank.PAID, ledger.load()["a"])
    }

    @Test
    fun `restored duplicates are acted on once`() = runTest {
        val paid = PaymentOutcome.Paid("a", "message")

        sut.handle(listOf(paid, paid, PaymentOutcome.Pending("b"), PaymentOutcome.Pending("b")))

        assertEquals(listOf(paid, PaymentOutcome.Pending("b")), applied)
        assertEquals(4, acknowledged.size)
    }

    @Test
    fun `an outcome whose effect fails is neither acknowledged nor remembered`() = runTest {
        applyError = IllegalStateException("activity")

        assertFailsWith<IllegalStateException> { sut.handle(listOf(PaymentOutcome.Paid("a", "message"))) }

        assertTrue(acknowledged.isEmpty())
        assertTrue(ledger.load().isEmpty())
    }

    @Test
    fun `ranks order open, failed, paid`() {
        assertEquals(PaykitOutcomeRank.OPEN, PaykitOutcomeRank.of(PaymentOutcome.Pending("a")))
        assertEquals(PaykitOutcomeRank.OPEN, PaykitOutcomeRank.of(PaymentOutcome.Uncertain("a")))
        assertEquals(PaykitOutcomeRank.FAILED, PaykitOutcomeRank.of(PaymentOutcome.Failed("a", "r")))
        assertEquals(PaykitOutcomeRank.PAID, PaykitOutcomeRank.of(PaymentOutcome.PaidUnreported("a")))
        assertTrue(
            PaykitOutcomeRank.OPEN < PaykitOutcomeRank.FAILED && PaykitOutcomeRank.FAILED < PaykitOutcomeRank.PAID
        )
        assertEquals("a", PaykitOutcomeRank.attemptId(PaymentOutcome.Resolved("a")))
    }
}
