package to.bitkit.wear

import android.app.Application
import android.os.StrictMode
import android.text.format.DateFormat
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import to.bitkit.wear.data.ForegroundMonitor
import to.bitkit.wear.data.ScreenMonitor
import to.bitkit.wear.di.IoDispatcher
import to.bitkit.wear.env.Env
import to.bitkit.wear.repositories.PhoneLinkRepo
import to.bitkit.wear.tile.TileUpdates
import to.bitkit.wear.utils.Logger
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

@HiltAndroidApp
class WearApp : Application() {
    /** Injected here so it follows the process lifecycle from the first activity on. */
    @Inject
    lateinit var foregroundMonitor: ForegroundMonitor

    /** Injected here so it sees the first activity resume and every pause after. */
    @Inject
    lateinit var screenMonitor: ScreenMonitor

    @Inject
    lateinit var tileUpdates: Lazy<TileUpdates>

    /**
     * Created here so the link to the phone is attached to its carrier for the whole process: the Data Layer's
     * listener service would create it on demand, a carrier that listens by itself would not.
     */
    @Inject
    lateinit var phoneLinkRepo: Lazy<PhoneLinkRepo>

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    override fun onCreate() {
        if (Env.isDebug) logMainThreadBlocking()
        super.onCreate()
        if (Env.isDebug) Logger.init { filesDir }
        restoreSwipesDuringPageChange()
        // Off the main thread, which a cold start needs for the first frame: building the wallet's singletons for
        // these two took about 100 ms there, and so did the clock's first time zone and pattern lookups.
        CoroutineScope(ioDispatcher).launch {
            warmUpClock()
            phoneLinkRepo.get()
            tileUpdates.get().start()
        }
    }

    /** In Compose Foundation 1.13 a pager that is still settling takes the next swipe, so the page does not scroll. */
    @OptIn(ExperimentalFoundationApi::class)
    private fun restoreSwipesDuringPageChange() {
        ComposeFoundationFlags.isDraggableInitialPassConsumptionFixEnabled = false
        ComposeFoundationFlags.isDraggableZeroDeltaConsumptionEnabled = false
    }

    private fun warmUpClock() {
        TimeZone.getDefault()
        val locale = Locale.getDefault()
        DateFormat.getBestDateTimePattern(locale, "hm")
        DateFormat.getBestDateTimePattern(locale, "Hm")
    }

    /**
     * Debug builds log every disk or network access on the main thread to logcat under `StrictMode`, so a start
     * that blocks the main thread shows up while the journeys run.
     */
    private fun logMainThreadBlocking() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .penaltyLog()
                .build(),
        )
    }
}
