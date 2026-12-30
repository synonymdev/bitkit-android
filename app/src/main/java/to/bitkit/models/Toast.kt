package to.bitkit.models

import java.util.Locale

data class Toast(
    val type: ToastType,
    val title: String,
    val description: String? = null,
    val autoHide: Boolean,
    val visibilityTime: Long = VISIBILITY_TIME_DEFAULT,
    val testTag: String? = null,
    val isLoading: Boolean = false,
    /** False for a one-time warning that later toasts wait behind instead of replacing. */
    val interruptible: Boolean = true,
    /** A queued toast is replaced by a newer one with the same key, so only the latest status shows. */
    val replaceKey: String? = null,
    /**
     * Whether it waits for the unlock while the app is locked, as behind the lock it would come and go unseen. One that
     * shows as the app locks isn't drawn any more, and comes again after the unlock.
     */
    val waitsForUnlock: Boolean = false,
    val earlierPayment: EarlierPayment? = null,
) {
    /** Only the original payment supplies these. The UI decides what can be shown at display time. */
    data class EarlierPayment(val publicKey: String?, val sats: ULong?) {
        fun label(
            unit: BitcoinDisplayUnit?,
            locale: Locale = Locale.getDefault(),
            contactName: (String) -> String?,
        ): String? {
            if (unit == null) return null
            val amount = sats?.takeIf { it > 0uL }?.let { "$BITCOIN_SYMBOL ${it.formatMoney(unit, locale)}" }
            val name = publicKey?.let { key ->
                contactName(key)?.lineSequence()?.firstOrNull()?.trim()?.takeUnless {
                    it.isEmpty() || it == PubkyPublicKeyFormat.display(key) || PubkyPublicKeyFormat.matches(it, key)
                }
            }
            return listOfNotNull(amount, name).joinToString(" · ").ifEmpty { null }
        }

        override fun toString() = "EarlierPayment"
    }

    enum class ToastType { SUCCESS, INFO, LIGHTNING, WARNING, ERROR }

    companion object {
        const val VISIBILITY_TIME_SHORT = 1500L
        const val VISIBILITY_TIME_DEFAULT = 3000L

        /** Visibility for a toast with an action the user must read before it hides. */
        const val VISIBILITY_TIME_LONG = 6000L
    }
}
