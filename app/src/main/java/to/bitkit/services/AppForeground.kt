package to.bitkit.services

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether an activity of the app is on screen, as it changes. `App` sets it from its activity callbacks, because
 * `ProcessLifecycleOwner` never starts here. A rotation leaves the screen for a moment, so whoever acts on "gone" waits
 * a little first.
 */
@Singleton
class AppForeground @Inject constructor() {
    private val _isInFront = MutableStateFlow(false)
    val isInFront: StateFlow<Boolean> = _isInFront.asStateFlow()

    fun set(isInFront: Boolean) = _isInFront.update { isInFront }
}
