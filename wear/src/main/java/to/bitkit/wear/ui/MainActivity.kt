package to.bitkit.wear.ui

import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.content.IntentCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.rememberAmbientModeManager
import androidx.wear.compose.material3.AppScaffold
import dagger.hilt.android.AndroidEntryPoint
import to.bitkit.wear.data.AmbientMonitor
import to.bitkit.wear.nfc.NfcRepeatGuard
import to.bitkit.wear.nfc.NfcTapFilter
import to.bitkit.wear.ui.components.BezelLoading
import to.bitkit.wear.ui.components.isAmbient
import to.bitkit.wear.ui.screens.start.StartErrorScreen
import to.bitkit.wear.ui.theme.BitkitWearTheme
import to.bitkit.wear.utils.Logger
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "MainActivity"

        /** How long the splash screen may stay while the first screen is picked; the loading ring takes over. */
        private val SPLASH_LIMIT = 1.seconds
    }

    @Inject
    lateinit var ambientMonitor: AmbientMonitor

    private val startViewModel: StartViewModel by viewModels()

    /** What the intent that opened the app asks for, until the navigation shows it. */
    private var launchRequest by mutableStateOf<LaunchRequest?>(null)

    /** Drops the repeats Android sends while the watch stays on a tag. */
    private val tapFilter = NfcTapFilter(SystemClock::elapsedRealtime)

    /** Whether a tag opened or reached the app, so the next resume holds the reader against its repeats. */
    private var guardNfcOnResume = false
    private var nfcTagToGuard: Tag? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        // A recreated activity has shown its intent's request already, and so has one opened again from Recents.
        if (savedInstanceState == null && !isReplayedLaunch(intent.flags)) handleLaunch(intent)
        val splashStart = TimeSource.Monotonic.markNow()
        splashScreen.setKeepOnScreenCondition {
            startViewModel.uiState.value.isStarting && splashStart.elapsedNow() < SPLASH_LIMIT
        }
        setContent {
            BitkitWearTheme {
                CompositionLocalProvider(LocalAmbientModeManager provides rememberAmbientModeManager()) {
                    val isAmbient = isAmbient()
                    SideEffect { ambientMonitor.set(isAmbient) }
                    AppScaffold(
                        modifier = Modifier.semantics {
                            testTagsAsResourceId = true // see https://github.com/appium/appium/issues/15138
                        }
                    ) {
                        val uiState by startViewModel.uiState.collectAsStateWithLifecycle()
                        uiState.startRoute?.let {
                            WearNavHost(
                                startRoute = it,
                                launchRequest = launchRequest,
                                onLaunchRequestHandle = { launchRequest = null },
                            )
                        }
                        if (uiState.isStarting) BezelLoading()
                        if (uiState.isRecoveryFailed) {
                            StartErrorScreen(
                                isLoading = uiState.isLoading,
                                onRetryClick = startViewModel::onRetryClick,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleLaunch(intent)
    }

    override fun onResume() {
        super.onResume()
        if (!guardNfcOnResume) return
        guardNfcOnResume = false
        NfcRepeatGuard.engage(this, nfcTagToGuard)
        nfcTagToGuard = null
    }

    /**
     * Takes what [intent] asks for. A tapped tag's intent also arms the repeat guard for the next resume, as on the
     * phone, and a repeat of the tap just taken asks for nothing.
     */
    private fun handleLaunch(intent: Intent) {
        val request = LaunchRequest.from(intent)
        if (intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED) {
            guardNfcOnResume = true
            nfcTagToGuard = IntentCompat.getParcelableExtra(intent, NfcAdapter.EXTRA_TAG, Tag::class.java)
            if (request !is LaunchRequest.Send) {
                Logger.info("Dropped an NFC tag without a payment request the watch takes", context = TAG)
                return
            }
            if (!tapFilter.isNew(request.input)) {
                Logger.debug("Dropped a repeat of an NFC tap", context = TAG)
                return
            }
        }
        request?.let { launchRequest = it }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The keyguard covers the window without stopping the activity, so regaining focus is how an unlock shows.
        if (hasFocus) startViewModel.onFocusGain()
    }
}
