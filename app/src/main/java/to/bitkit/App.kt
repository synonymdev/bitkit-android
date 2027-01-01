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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import to.bitkit.appwidget.AppWidgetRefreshReason
import to.bitkit.appwidget.AppWidgetRefreshScheduler
import to.bitkit.async.appScope
import to.bitkit.data.WatchLinkGate
import to.bitkit.env.Env
import to.bitkit.models.Network
import to.bitkit.onchain.OnchainEffectsRouter
import to.bitkit.onchain.OnchainWalletStarter
import to.bitkit.repositories.HwWalletRepo
import to.bitkit.repositories.OnchainOpenPaymentsRepo
import to.bitkit.repositories.SparkExitWork
import to.bitkit.repositories.WalletStart
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.security.WipeCoordinator
import to.bitkit.services.AppForeground
import to.bitkit.services.BluetoothInit
import to.bitkit.services.PubkyAuthHandlerRegistrar
import to.bitkit.services.RustlsInit
import to.bitkit.utils.Crypto
import to.bitkit.utils.Logger
import to.bitkit.utils.SubscriptionClockOffsetSync
import java.util.concurrent.atomic.AtomicInteger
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
    lateinit var subscriptionClockOffsetSync: SubscriptionClockOffsetSync

    @Inject
    lateinit var wipeCoordinator: WipeCoordinator

    /** Resolved at startup: it tells the rest of the app what the on-chain wallet finds. */
    @Inject
    lateinit var onchainEffects: OnchainEffectsRouter

    @Inject
    lateinit var onchainStarter: OnchainWalletStarter

    @Inject
    lateinit var walletStart: WalletStart

    @Inject
    lateinit var openPayments: OnchainOpenPaymentsRepo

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

    @Inject
    lateinit var appForeground: AppForeground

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
        // Before anything can start or show the wallet, in every process including background ones
        wipeCoordinator.resumeAtLaunch()
        // After the wipe raised its gate, and before anything can ask for the wallet to open
        openPayments.start()
        onchainStarter.start(onchainEffects.effects)
        walletStart.begin()
        SingletonImageLoader.setSafe { imageLoader }
        currentActivity = CurrentActivity(
            onForeground = {
                appForeground.set(true)
                wipeCoordinator.retry()
            },
            onBackground = { appForeground.set(false) },
        ).also { registerActivityLifecycleCallbacks(it) }
        appWidgetRefreshScheduler.runInBackground { ensureScheduled(AppWidgetRefreshReason.APP_START) }
        sparkExitWork.ensureScheduled()
        // Initialize btleplug for Bluetooth support (required before any BLE usage)
        BluetoothInit.ensureInitialized()
        pubkyAuthHandlerRegistrar.start()
        subscriptionClockOffsetSync.start()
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
    private val onBackground: () -> Unit = {},
    private val onForeground: () -> Unit = {},
) : ActivityLifecycleCallbacks {
    var value: Activity? = null
        private set

    private val startedCount = AtomicInteger(0)

    /**
     * Whether any activity is started (visible), including one paused behind a system dialog. Use this, not
     * `ProcessLifecycleOwner`, which never initializes here: the manifest removes androidx.startup's
     * `InitializationProvider`.
     */
    val hasStartedActivity: Boolean get() = startedCount.get() > 0

    override fun onActivityCreated(activity: Activity, bundle: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = run {
        this.value = activity
        if (startedCount.incrementAndGet() == 1) onForeground()
    }
    override fun onActivityResumed(activity: Activity) = run { this.value = activity }
    override fun onActivityPaused(activity: Activity) = clearIfCurrent(activity)
    override fun onActivityStopped(activity: Activity) = run {
        val before = startedCount.getAndUpdate { maxOf(0, it - 1) }
        if (before == 1) onBackground()
        clearIfCurrent(activity)
    }
    override fun onActivitySaveInstanceState(activity: Activity, bundle: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = clearIfCurrent(activity)

    private fun clearIfCurrent(activity: Activity) = run { if (this.value == activity) this.value = null }
}
