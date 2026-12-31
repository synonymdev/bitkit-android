package to.bitkit.ui.components

import kotlinx.collections.immutable.persistentListOf
import org.junit.Test
import to.bitkit.R
import to.bitkit.usecases.EarlierPaymentQuestion
import kotlin.test.assertEquals

class EarlierPaymentDialogTest {
    private val question = EarlierPaymentQuestion(
        txid = "aa",
        txids = persistentListOf("aa"),
        isDropped = true,
        amountSats = 1_000uL,
        recipient = "Satoshi",
        wayOut = EarlierPaymentQuestion.WayOut.SendAgain,
        canPayAnyway = true,
    )

    @Test
    fun `only a payment with the same coins is offered as the replacement`() {
        val replacing = question.copy(isReplaced = true)
        assertEquals(R.string.wallet__send_replace_prompt_text, replacing.promptText())
        assertEquals(R.string.wallet__send_replace_prompt_continue, replacing.payAnywayText())
        assertEquals(
            R.string.wallet__send_replace_prompt_text_no_amount,
            replacing.copy(amountSats = null).promptText(),
        )

        assertEquals(R.string.wallet__send_dropped_prompt_text, question.promptText())
        assertEquals(R.string.wallet__send_dropped_prompt_continue, question.payAnywayText())
        assertEquals(R.string.wallet__send_unknown_prompt_text, question.copy(isDropped = false).promptText())
    }
}
