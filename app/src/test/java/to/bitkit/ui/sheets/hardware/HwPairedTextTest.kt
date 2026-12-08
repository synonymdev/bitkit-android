package to.bitkit.ui.sheets.hardware

import org.junit.Test
import to.bitkit.R
import kotlin.test.assertEquals

/** The paired step says funds were found only when the wallet has a balance. */
class HwPairedTextTest {
    @Test
    fun `paired copy claims funds only with a balance`() {
        assertEquals(R.string.hardware__paired_text, pairedTextRes(isPassphraseWallet = false, balanceSats = 1uL))
        assertEquals(R.string.hardware__paired_text_empty, pairedTextRes(isPassphraseWallet = false, balanceSats = 0uL))
    }

    @Test
    fun `passphrase paired copy claims funds only with a balance`() {
        assertEquals(
            R.string.hardware__passphrase_paired_text,
            pairedTextRes(isPassphraseWallet = true, balanceSats = 1uL),
        )
        assertEquals(
            R.string.hardware__passphrase_paired_text_empty,
            pairedTextRes(isPassphraseWallet = true, balanceSats = 0uL),
        )
    }

    @Test
    fun `passphrase heading claims funds only with a balance`() {
        assertEquals(R.string.hardware__passphrase_paired_header, passphrasePairedHeaderRes(balanceSats = 1uL))
        assertEquals(R.string.hardware__passphrase_paired_header_empty, passphrasePairedHeaderRes(balanceSats = 0uL))
    }
}
