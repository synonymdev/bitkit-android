package to.bitkit.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.R
import to.bitkit.env.Env
import to.bitkit.ui.components.AuthCheckView
import to.bitkit.ui.screens.recovery.RecoveryModeScreen
import to.bitkit.ui.screens.recovery.RecoveryUiState
import to.bitkit.ui.screens.recovery.RecoveryViewModel
import to.bitkit.ui.screens.wallets.send.SendPinCheckScreen
import to.bitkit.ui.sheets.ChangePinSheet
import to.bitkit.ui.sheets.DisablePinSheet
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.viewmodels.AppViewModel
import to.bitkit.viewmodels.SettingsViewModel
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PinAndResetTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val app: AppViewModel = mock()
    private val settings: SettingsViewModel = mock()

    @Test
    fun `unlock submits a fast PIN once`() = assertSingleSubmission {
        AuthCheckView(appViewModel = app, settingsViewModel = settings, isBiometrySupported = false)
    }

    @Test
    fun `send submits a fast PIN once`() = assertSingleSubmission {
        CompositionLocalProvider(LocalAppViewModel provides app) {
            SendPinCheckScreen(onBack = {}, onSuccess = {})
        }
    }

    @Test
    fun `change PIN submits a fast PIN once`() = assertSingleSubmission { ChangePinSheet(app) }

    @Test
    fun `disable PIN submits a fast PIN once`() = assertSingleSubmission { DisablePinSheet(app) }

    private fun assertSingleSubmission(content: @Composable () -> Unit) {
        val submitted = mutableListOf<String>()
        val validation = CompletableDeferred<Boolean>()
        whenever { app.validatePin("0000") }.doSuspendableAnswer {
            submitted += it.getArgument<String>(0)
            validation.await()
        }
        whenever(app.pinAttemptsRemaining).thenReturn(MutableStateFlow(2))
        whenever(app.canUseBiometrics).thenReturn(MutableStateFlow(false))
        whenever(settings.isBiometricEnabled).thenReturn(MutableStateFlow(false))
        val lastTap = mutableStateOf<(() -> Boolean)?>(null)
        compose.setContent {
            AppThemeSurface {
                content()
                // Deliver the fourth tap before the effect scheduled for digit three can run.
                lastTap.value?.let { tap ->
                    SideEffect {
                        lastTap.value = null
                        tap()
                    }
                }
            }
        }

        val zero = compose.onNodeWithTag("N0")
        repeat(2) { zero.performClick() }
        val tap = checkNotNull(zero.fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            tap()
            lastTap.value = tap
        }
        compose.waitForIdle()
        validation.complete(false)
        compose.waitForIdle()
        assertEquals(listOf("0000"), submitted)
    }

    @Test
    fun `pin attempts stay hidden while loading and after a failed read`() {
        val attempts = MutableStateFlow(0)
        whenever(app.pinAttemptsRemaining).thenReturn(attempts)
        whenever(app.canUseBiometrics).thenReturn(MutableStateFlow(false))
        whenever(settings.isBiometricEnabled).thenReturn(MutableStateFlow(false))
        compose.setContent {
            AppThemeSurface {
                AuthCheckView(appViewModel = app, settingsViewModel = settings, isBiometrySupported = false)
            }
        }

        compose.onNodeWithTag("PinPad").assertExists()
        val remaining = compose.onNodeWithTag("AttemptsRemaining")
        val last = compose.onNodeWithTag("LastAttempt")
        remaining.assertDoesNotExist()
        last.assertDoesNotExist()
        attempts.update { Env.PIN_ATTEMPTS }
        remaining.assertDoesNotExist()
        attempts.update { 2 }
        remaining.assertExists()
        attempts.update { 0 }
        remaining.assertDoesNotExist()
        last.assertDoesNotExist()
        attempts.update { 1 }
        last.assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.security__pin_last_attempt)).assertExists()
        remaining.assertDoesNotExist()
    }

    @Test
    fun `wallet reset recovery warns about lockout and uses recovery validation`() {
        whenever(app.pinAttemptsRemaining).thenReturn(MutableStateFlow(1))
        whenever(app.canUseBiometrics).thenReturn(MutableStateFlow(false))
        whenever(settings.isBiometricEnabled).thenReturn(MutableStateFlow(false))
        compose.setContent {
            AppThemeSurface {
                AuthCheckView(
                    appViewModel = app,
                    settingsViewModel = settings,
                    isBiometrySupported = false,
                    isResetRecovery = true,
                )
            }
        }

        compose.onNodeWithText(compose.activity.getString(R.string.security__recovery_pin_last_attempt)).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.security__pin_last_attempt)).assertDoesNotExist()
        repeat(Env.PIN_LENGTH) { compose.onNodeWithTag("N0").performClick() }
        compose.waitForIdle()
        verify(app).validateRecoveryPin("0000")
    }

    @Test
    fun `send pin does not show zero or a full allowance during the exit animation`() {
        val attempts = MutableStateFlow(2)
        whenever(app.pinAttemptsRemaining).thenReturn(attempts)
        compose.setContent {
            AppThemeSurface {
                CompositionLocalProvider(LocalAppViewModel provides app) {
                    SendPinCheckScreen(onBack = {}, onSuccess = {})
                }
            }
        }

        for (hidden in listOf(0, Env.PIN_ATTEMPTS)) {
            attempts.update { 2 }
            compose.onNodeWithTag("AttemptsRemaining").assertExists()
            compose.mainClock.autoAdvance = false
            attempts.update { hidden }
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithTag("AttemptsRemaining").assertDoesNotExist()
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
        }
    }

    @Test
    fun `recovery checks for pending channels when the dialog opens and cancel does not wipe`() {
        val recovery: RecoveryViewModel = mock()
        val state = MutableStateFlow(RecoveryUiState())
        whenever(recovery.uiState).thenReturn(state)
        whenever { app.isChannelMigrationPending() }.thenReturn(false, true)
        compose.setContent {
            AppThemeSurface {
                RecoveryModeScreen(appViewModel = app, settingsViewModel = settings, recoveryViewModel = recovery)
            }
        }

        val description = compose.activity.getString(R.string.security__reset_dialog_desc)
        val warning = compose.activity.getString(R.string.security__reset_dialog_channel_migration)
        state.update { it.copy(showWipeConfirmation = true) }
        compose.onNodeWithText(description).assertExists()
        state.update { it.copy(showWipeConfirmation = false) }
        compose.onNodeWithTag("DialogCancel").assertDoesNotExist()

        state.update { it.copy(showWipeConfirmation = true) }
        compose.onNodeWithText("$description\n\n$warning").assertExists()
        ShadowSystemClock.advanceBy(1.seconds.toJavaDuration())
        compose.onNodeWithTag("DialogCancel").performClick()
        verify(recovery).hideWipeConfirmation()
        verify(recovery, never()).wipeWallet()
    }
}
