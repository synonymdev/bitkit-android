package to.bitkit.services

import to.bitkit.App
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Process-wide flag tracking whether [to.bitkit.androidServices.LightningNodeService] is running as a
 * foreground service. When it is alive it handles LDK events in-process.
 */
@Singleton
class NodeServiceFgState @Inject constructor() {
    @Volatile
    var isForegroundServiceRunning = false
        private set

    /**
     * Whether the app has nothing on screen and no foreground service. Android can block its network then, so a failed
     * background refresh is expected and not a fault to warn about.
     */
    val isNetworkRestricted: Boolean
        get() = !isForegroundServiceRunning && App.currentActivity?.hasStartedActivity == false

    fun setForegroundServiceRunning(running: Boolean) {
        isForegroundServiceRunning = running
    }
}
