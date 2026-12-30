package to.bitkit

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.os.Bundle
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.SingletonImageLoader
import dagger.Lazy
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import org.lightningdevkit.ldknode.Network
import to.bitkit.appwidget.AppWidgetRefreshReason
import to.bitkit.appwidget.AppWidgetRefreshScheduler
import to.bitkit.async.appScope
import to.bitkit.data.WatchLinkGate
import to.bitkit.env.Env
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.SparkExitWork
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.security.WipeCoordinator
import to.bitkit.services.BluetoothInit
import to.bitkit.services.PubkyAuthHandlerRegistrar
import to.bitkit.services.RustlsInit
import to.bitkit.services.paykit.PaykitWalletStarter
import to.bitkit.ui.MainActivity
import to.bitkit.utils.Crypto
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltAndroidApp
internal open class App : Application(), Configuration.Provider {
    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var imageLoader: ImageLoader

    @Inject
    lateinit var appWidgetRefreshScheduler: AppWidgetRefreshScheduler

    @Inject
    lateinit var pubkyAuthHandlerRegistrar: PubkyAuthHandlerRegistrar

    @Inject
    lateinit var paykitWalletStarter: PaykitWalletStarter

    @Inject
    lateinit var wipeCoordinator: WipeCoordinator

    @Inject
    lateinit var sparkExitWork: SparkExitWork

    /** Resolved only once the process changes foreground state, so startup does not build the wallet graph. */
    @Inject
    lateinit var hwWalletRepo: Lazy<HwWalletRepo>

    /** Resolved at startup when pairing is on, so a settings change reaches the paired watch whoever made it. */
    @Inject
    lateinit var watchLinkRepo: Lazy<WatchLinkRepo>

    /** Resolved only on mainnet, to wait until the watch link is on there. */
    @Inject
    lateinit var watchLinkGate: Lazy<WatchLinkGate>

    override val workManagerConfiguration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        // Runs before super.onCreate(), where Hilt starts building services that open TLS connections
        Crypto.installSecurityProvider()
        // First, so a log written while loading native code reaches the log file.
        Env.initAppStoragePath(filesDir.absolutePath)
        RustlsInit.ensureInitialized(this)
        super.onCreate()
        installUncaughtExceptionLogger()
        // Before anything can start the node or show the wallet, in every process including background ones
        wipeCoordinator.resumeAtLaunch()
        SingletonImageLoader.setSafe { imageLoader }
        currentActivity = CurrentActivity(
            onForeground = wipeCoordinator::retry,
            onBackground = { paykitWalletStarter.onBackground() },
        ).also { registerActivityLifecycleCallbacks(it) }
        appWidgetRefreshScheduler.runInBackground { ensureScheduled(AppWidgetRefreshReason.APP_START) }
        sparkExitWork.ensureScheduled()
        // Initialize btleplug for Bluetooth support (required before any BLE usage)
        BluetoothInit.ensureInitialized()
        pubkyAuthHandlerRegistrar.start()
        paykitWalletStarter.start()
        observeAppForeground()
        startWatchLink()
    }

    /** On mainnet the link waits for a paired watch or the Dev Settings switch, which can turn on at any time. */
    private fun startWatchLink() {
        if (Env.network != Network.BITCOIN) {
            watchLinkRepo.get()
            return
        }
        appScope(Dispatchers.Main, TAG).launch {
            watchLinkGate.get().isActive.first { it }
            watchLinkRepo.get()
        }
    }

    private fun observeAppForeground() {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> hwWalletRepo.get().onAppForegrounded()
                    Lifecycle.Event.ON_STOP -> hwWalletRepo.get().onAppBackgrounded()
                    else -> Unit
                }
            },
        )
    }

    private fun installUncaughtExceptionLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Logger.error("Uncaught exception on thread '${thread.name}'", throwable, context = TAG)
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val TAG = "App"

        @SuppressLint("StaticFieldLeak") // Should be safe given its manual memory management
        internal var currentActivity: CurrentActivity? = null
    }
}

class CurrentActivity(
    private val onForeground: () -> Unit = {},
    private val onBackground: () -> Unit = {},
) : ActivityLifecycleCallbacks {
    var value: Activity? = null
        private set

    private val startedCount = MutableStateFlow(0)

    /**
     * Whether any activity is started (visible), including one paused behind a system dialog. Use this, not
     * `ProcessLifecycleOwner`, which never initializes here: the manifest removes androidx.startup's
     * `InitializationProvider`.
     */
    val hasStartedActivity: Boolean get() = startedCount.value > 0

    /** Follows [hasStartedActivity]. */
    val isOnScreen: Flow<Boolean> = startedCount.map { it > 0 }.distinctUntilChanged()

    private val resumedMain = MutableStateFlow<Activity?>(null)
    private val focusedMain = MutableStateFlow<Activity?>(null)

    /**
     * Follows whether [MainActivity] is in front. No other activity shows the toasts, as the configuration of a widget,
     * and another window can cover a paused one. So can a dialog, which has a window of its own and takes the focus. A
     * new one has none before its first frame.
     */
    val showsToasts: Flow<Boolean> = combine(resumedMain, focusedMain) { resumed, focused ->
        resumed != null && resumed === focused
    }.distinctUntilChanged()

    /** The window of [main] got or lost the focus, which another one can have by now. */
    fun onFocusChanged(main: MainActivity, hasFocus: Boolean) =
        focusedMain.update { last -> if (hasFocus) main else last.takeUnless { it === main } }

    override fun onActivityCreated(activity: Activity, bundle: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = run {
        this.value = activity
        if (startedCount.updateAndGet { it + 1 } == 1) onForeground()
    }
    override fun onActivityResumed(activity: Activity) = run {
        this.value = activity
        if (activity is MainActivity) resumedMain.update { activity }
    }
    override fun onActivityPaused(activity: Activity) = run {
        resumedMain.update { last -> last.takeUnless { it === activity } }
        clearIfCurrent(activity)
    }
    override fun onActivityStopped(activity: Activity) = run {
        val started = startedCount.updateAndGet { maxOf(0, it - 1) }
        clearIfCurrent(activity)
        // An activity stopped for a configuration change is replaced at once.
        if (started == 0 && !activity.isChangingConfigurations) onBackground()
    }
    override fun onActivitySaveInstanceState(activity: Activity, bundle: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = run {
        focusedMain.update { last -> last.takeUnless { it === activity } }
        clearIfCurrent(activity)
    }

    private fun clearIfCurrent(activity: Activity) = run { if (this.value == activity) this.value = null }
}
