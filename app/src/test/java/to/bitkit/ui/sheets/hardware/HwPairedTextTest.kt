package to.bitkit.ui.sheets.hardware

import org.junit.Test
import to.bitkit.R
import kotlin.test.assertEquals

/** The paired step says funds were found only with a balance, and that none were only once the balance is known. */
class HwPairedTextTest {
    @Test
    fun `paired copy claims funds only with a balance`() {
        assertEquals(R.string.hardware__paired_text, text(isPassphraseWallet = false, balanceSats = 1uL))
        assertEquals(R.string.hardware__paired_text_empty, text(isPassphraseWallet = false, balanceSats = 0uL))
    }

    @Test
    fun `passphrase paired copy claims funds only with a balance`() {
        assertEquals(R.string.hardware__passphrase_paired_text, text(isPassphraseWallet = true, balanceSats = 1uL))
        assertEquals(
            R.string.hardware__passphrase_paired_text_empty,
            text(isPassphraseWallet = true, balanceSats = 0uL),
        )
    }

    @Test
    fun `a balance not reported yet is being checked rather than empty`() {
        assertEquals(
            R.string.hardware__paired_text_loading,
            text(isPassphraseWallet = false, balanceSats = 0uL, isBalanceLoaded = false),
        )
        assertEquals(
            R.string.hardware__passphrase_paired_text_loading,
            text(isPassphraseWallet = true, balanceSats = 0uL, isBalanceLoaded = false),
        )
    }

    @Test
    fun `passphrase heading claims funds only with a balance`() {
        assertEquals(R.string.hardware__passphrase_paired_header, passphrasePairedHeaderRes(balanceSats = 1uL))
        assertEquals(R.string.hardware__passphrase_paired_header_empty, passphrasePairedHeaderRes(balanceSats = 0uL))
    }

    private fun text(isPassphraseWallet: Boolean, balanceSats: ULong, isBalanceLoaded: Boolean = true) =
        pairedTextRes(isPassphraseWallet, balanceSats, isBalanceLoaded)
}
