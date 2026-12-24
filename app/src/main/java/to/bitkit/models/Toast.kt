package to.bitkit.models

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
    /** Whether it waits for the unlock while the app is locked, as behind the lock it would come and go unseen. */
    val waitsForUnlock: Boolean = false,
) {
    enum class ToastType { SUCCESS, INFO, LIGHTNING, WARNING, ERROR }

    companion object {
        const val VISIBILITY_TIME_SHORT = 1500L
        const val VISIBILITY_TIME_DEFAULT = 3000L

        /** Visibility for a toast with an action the user must read before it hides. */
        const val VISIBILITY_TIME_LONG = 6000L
    }
}
