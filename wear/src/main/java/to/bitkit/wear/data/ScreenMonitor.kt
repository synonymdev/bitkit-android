package to.bitkit.wear.data

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The app's activity on screen as it pauses and resumes, without the delay of [ForegroundMonitor], whose process
 * lifecycle stops about 700 ms after the activity does and never for a shorter leave.
 */
interface ScreenMonitor {
    /** Whether the app's activity is resumed now. */
    val isResumed: StateFlow<Boolean>

    /** How many times the app's activity paused in this process; a pause the wearer came back from still counts. */
    val pauses: StateFlow<Long>
}

/** Follows the activities through the application's callbacks, which run as each activity pauses and resumes. */
@Singleton
class ActivityScreenMonitor @Inject constructor(
    @ApplicationContext context: Context,
) : ScreenMonitor {
    private val _isResumed = MutableStateFlow(false)
    override val isResumed: StateFlow<Boolean> = _isResumed.asStateFlow()

    private val _pauses = MutableStateFlow(0L)
    override val pauses: StateFlow<Long> = _pauses.asStateFlow()

    init {
        (context as Application).registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityResumed(activity: Activity) = _isResumed.update { true }

                override fun onActivityPaused(activity: Activity) {
                    _pauses.update { it + 1 }
                    _isResumed.update { false }
                }

                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

                override fun onActivityStarted(activity: Activity) = Unit

                override fun onActivityStopped(activity: Activity) = Unit

                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

                override fun onActivityDestroyed(activity: Activity) = Unit
            },
        )
    }
}
