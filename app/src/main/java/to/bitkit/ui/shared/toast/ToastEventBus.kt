package to.bitkit.ui.shared.toast

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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
        waitsForUnlock: Boolean = false,
        earlierPayment: Toast.EarlierPayment? = null,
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
                waitsForUnlock = waitsForUnlock,
                earlierPayment = earlierPayment,
            )
        )
    }

    suspend fun send(toast: Toast) = _events.emit(toast)

    suspend fun send(error: Throwable) {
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
