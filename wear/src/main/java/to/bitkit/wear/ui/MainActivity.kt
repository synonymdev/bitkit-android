package to.bitkit.wear.ui

import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.core.content.IntentCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.rememberAmbientModeManager
import androidx.wear.compose.material3.AppScaffold
import dagger.hilt.android.AndroidEntryPoint
import to.bitkit.wear.data.AmbientMonitor
import to.bitkit.wear.data.ScreenMonitor
import to.bitkit.wear.nfc.NfcRepeatGuard
import to.bitkit.wear.ui.components.BezelLoading
import to.bitkit.wear.ui.components.SendOutcomeOverlay
import to.bitkit.wear.ui.components.isAmbient
import to.bitkit.wear.ui.screens.start.StartErrorScreen
import to.bitkit.wear.ui.theme.BitkitWearTheme
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    companion object {
        /** How long the splash screen may stay while the first screen is picked; the loading ring takes over. */
        private val SPLASH_LIMIT = 1.seconds
    }

    @Inject
    lateinit var ambientMonitor: AmbientMonitor

    /** Decides what a link or a tap may open; one for the process, so it never depends on this instance. */
    @Inject
    lateinit var launchGate: LaunchGate

    @Inject
    lateinit var screenMonitor: ScreenMonitor

    private val startViewModel: StartViewModel by viewModels()

    /** What the intent that opened the app asks for, until the navigation shows it. */
    private var launchRequest by mutableStateOf<LaunchRequest?>(null)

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
                        // The overlay comes with the start screen, whichever it is: without a wallet it has
                        // nothing to show, as the repository empties its queue for a wallet that is gone.
                        uiState.startRoute?.let {
                            val outcomeViewModel = hiltViewModel<SendOutcomeViewModel>()
                            val outcomeState by outcomeViewModel.uiState.collectAsStateWithLifecycle()
                            val isOutcomeShown = outcomeState.outcome != null && !isAmbient
                            WearNavHost(
                                startRoute = it,
                                launchRequest = launchRequest,
                                onLaunchRequestHandle = { launchRequest = null },
                                isSendUnderWay = { launchGate.isSending },
                                onTagRead = ::handleTagRead,
                                // A screen reader gets only the outcome while it covers the screen beneath, whose
                                // actions it could otherwise still run unseen.
                                modifier = if (isOutcomeShown) Modifier.clearAndSetSemantics {} else Modifier
                            )
                            SendOutcomeOverlay(viewModel = outcomeViewModel)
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

    /** Where a link or a tap reaches the running app: `singleTask` keeps one activity in one task. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isReplayedLaunch(intent.flags)) return
        handleLaunch(intent)
    }

    override fun onDestroy() {
        NfcRepeatGuard.disengage(this)
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (!guardNfcOnResume) return
        guardNfcOnResume = false
        NfcRepeatGuard.engage(this, nfcTagToGuard)
        nfcTagToGuard = null
    }

    /**
     * Takes what [intent] asks for, as far as [LaunchGate] lets it through. A tapped tag's intent also arms the
     * repeat guard for the next resume, as on the phone. A payment is stamped with the screen's pauses so far: see
     * [ScreenMonitor].
     */
    private fun handleLaunch(intent: Intent) {
        val isTap = intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED
        if (isTap) {
            guardNfcOnResume = true
            nfcTagToGuard = IntentCompat.getParcelableExtra(intent, NfcAdapter.EXTRA_TAG, Tag::class.java)
        }
        launchGate.admit(LaunchRequest.from(intent), isTap = isTap, tapData = intent.dataString)
            ?.let { launchRequest = arrived(it) }
    }

    private fun handleTagRead(tagTexts: List<String>) {
        launchGate.admit(LaunchRequest.fromTag(tagTexts), isTap = true, tapData = tagTexts.firstOrNull())
            ?.let { launchRequest = arrived(it) }
    }

    private fun arrived(request: LaunchRequest): LaunchRequest = when (request) {
        is LaunchRequest.Send -> request.copy(pausesAtArrival = screenMonitor.pauses.value)
        else -> request
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The keyguard covers the window without stopping the activity, so regaining focus is how an unlock shows.
        if (hasFocus) startViewModel.onFocusGain()
    }
}
