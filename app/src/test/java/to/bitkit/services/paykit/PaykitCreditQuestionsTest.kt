package to.bitkit.services.paykit

import com.synonym.paykit.ReceiptDetails
import org.junit.Test
import to.bitkit.ext.toHex
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PaykitCreditQuestionsTest {
    companion object {
        private val RECORD = byteArrayOf(1, 2)
    }

    private val sut = PaykitCreditQuestions()

    @Test
    fun `a credit that needs both yeses carries both once each is accepted`() {
        sut.ask(RECORD, PaykitCreditQuestion.Risk.MAYBE_CREDITED)
        assertEquals(RECORD.toHex(), sut.accept())
        sut.ask(RECORD, PaykitCreditQuestion.Risk.UNMARKED_CREDIT)
        sut.accept()

        val both = ReceiptDetails(unmarkedCreditConfirmed = true, maybeCreditedConfirmed = true)
        assertEquals(both, sut.details(RECORD))
    }

    @Test
    fun `questions asked together show one after another`() {
        val other = byteArrayOf(3)
        sut.ask(RECORD, PaykitCreditQuestion.Risk.MAYBE_CREDITED)
        sut.ask(other, PaykitCreditQuestion.Risk.UNMARKED_CREDIT)
        sut.ask(other, PaykitCreditQuestion.Risk.UNMARKED_CREDIT)

        sut.dismiss()
        assertEquals(other.toHex(), sut.question.value?.record)
        sut.accept()

        assertNull(sut.question.value)
    }

    @Test
    fun `a question put off is not asked again this launch`() {
        sut.ask(RECORD, PaykitCreditQuestion.Risk.MAYBE_CREDITED)
        sut.dismiss()

        sut.ask(RECORD, PaykitCreditQuestion.Risk.MAYBE_CREDITED)

        assertNull(sut.question.value)
        assertNull(sut.details(RECORD))
    }

    @Test
    fun `a refusal from a credit that ran before the yes, or before a reset, asks nothing`() {
        sut.ask(RECORD, PaykitCreditQuestion.Risk.MAYBE_CREDITED)
        sut.accept()
        sut.ask(RECORD, PaykitCreditQuestion.Risk.MAYBE_CREDITED)
        assertNull(sut.question.value)

        val askedIn = sut.generation
        sut.reset()
        sut.ask(byteArrayOf(3), PaykitCreditQuestion.Risk.UNMARKED_CREDIT, askedIn)
        assertNull(sut.question.value)
    }

    @Test
    fun `a reset forgets the questions and the answers`() {
        sut.ask(RECORD, PaykitCreditQuestion.Risk.MAYBE_CREDITED)
        sut.accept()
        sut.ask(byteArrayOf(3), PaykitCreditQuestion.Risk.UNMARKED_CREDIT)
        sut.dismiss()

        sut.reset()

        assertNull(sut.details(RECORD))
        sut.ask(byteArrayOf(3), PaykitCreditQuestion.Risk.UNMARKED_CREDIT)
        val asked = PaykitCreditQuestion(byteArrayOf(3).toHex(), PaykitCreditQuestion.Risk.UNMARKED_CREDIT)
        assertEquals(asked, sut.question.value)
    }
}
