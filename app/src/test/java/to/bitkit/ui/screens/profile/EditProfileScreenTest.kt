package to.bitkit.ui.screens.profile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.models.PubkyProfile
import to.bitkit.repositories.ProfileDeletion
import to.bitkit.repositories.ProfileEditBase
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignIn
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.utils.AppError
import java.time.Duration
import kotlin.test.assertEquals

@Config(application = Application::class, sdk = [34], qualifiers = "w411dp-h2000dp")
@RunWith(RobolectricTestRunner::class)
class EditProfileScreenTest {
    companion object {
        private const val PUBLIC_KEY = "pubkyalice"
        private val SIGN_IN = PubkySignIn(publicKey = PUBLIC_KEY, generation = 0)
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var check = CompletableDeferred<Boolean>()
    private val deletion = CompletableDeferred<Result<ProfileDeletion>>()
    private val pubkyRepo = mock<PubkyRepo> {
        on { publicKey } doReturn MutableStateFlow(PUBLIC_KEY)
        on { signIn } doReturn MutableStateFlow(SIGN_IN)
        on { currentSignIn() } doReturn SIGN_IN
        on { profileEditBase() } doReturn ProfileEditBase(
            profile = PubkyProfile.placeholder(PUBLIC_KEY),
            revision = "revision",
            signIn = SIGN_IN,
        )
        onBlocking { isRingAdoptedIdentity() } doReturn false
        onBlocking { deleteProfileWithSessionRetry(anyOrNull(), any()) } doSuspendableAnswer { deletion.await() }
    }
    private val paykitWalletService = mock<PaykitWalletService> {
        on { isPaused } doReturn MutableStateFlow(false)
        onBlocking { hasSubscriptionsToEnd() } doSuspendableAnswer { check.await() }
    }

    private var isOpen: Boolean? = null
    private var isShown by mutableStateOf(true)

    @Test
    fun `a deletion is open from the tap itself until its last question is answered or the screen is left`() {
        val viewModel = EditProfileViewModel(composeRule.activity, pubkyRepo, paykitWalletService)
        composeRule.setContent {
            AppThemeSurface {
                if (isShown) {
                    EditProfileScreen(
                        viewModel = viewModel,
                        onBackClick = {},
                        onExitProfile = {},
                        onManageSubscriptions = {},
                        onDeletionOpenChange = { isOpen = it },
                    )
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(false, isOpen)

        assertEquals(true, afterTap("ProfileEditDelete"), "While the wallet is checked")
        check.complete(false)
        composeRule.waitForIdle()
        assertEquals(true, isOpen, "While the user is asked")

        assertEquals(false, afterTap("DialogCancel"))

        assertEquals(true, afterTap("ProfileEditDelete"))
        composeRule.waitForIdle()
        assertEquals(true, afterTap("DialogConfirm"), "While it runs")
        deletion.complete(Result.failure(AppError("offline")))
        composeRule.waitForIdle()
        assertEquals(true, isOpen, "While the user can retry")

        isShown = false
        composeRule.waitForIdle()
        assertEquals(false, isOpen)
    }

    // What the screen told by the time the tap on [tag] returns, before another frame or coroutine can run.
    private fun afterTap(tag: String): Boolean? {
        // No double tap.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        composeRule.waitForIdle()
        val tap = composeRule.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)
        return composeRule.runOnUiThread {
            tap?.action?.invoke()
            isOpen
        }
    }
}
