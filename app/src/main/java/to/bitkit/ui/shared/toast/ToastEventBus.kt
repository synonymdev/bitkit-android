package to.bitkit.ui.shared.toast

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import to.bitkit.data.WalletSessionEnded
import to.bitkit.models.Toast

object ToastEventBus {
    private val _events = MutableSharedFlow<Toast>(extraBufferCapacity = 1)
    val events = _events.asSharedFlow()

    suspend fun send(
        type: Toast.ToastType,
        title: String,
        description: String? = null,
        autoHide: Boolean = true,
        visibilityTime: Long = Toast.VISIBILITY_TIME_DEFAULT,
        testTag: String? = null,
        replaceKey: String? = null,
        interruptible: Boolean = true,
    ) {
        _events.emit(
            Toast(
                type = type,
                title = title,
                description = description,
                autoHide = autoHide,
                visibilityTime = visibilityTime,
                testTag = testTag,
                interruptible = interruptible,
                replaceKey = replaceKey,
            )
        )
    }

    /** Shows [error], unless it only says that its wallet was wiped, which the next wallet must not hear about. */
    suspend fun send(error: Throwable) {
        if (error is WalletSessionEnded) return
        _events.emit(
            Toast(
                type = Toast.ToastType.ERROR,
                title = "Error",
                description = error.message?.takeIf { it.isNotBlank() } ?: "Unknown error",
                autoHide = true,
                visibilityTime = Toast.VISIBILITY_TIME_DEFAULT,
            )
        )
    }
}
