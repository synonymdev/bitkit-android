package to.bitkit.ui.screens.profile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.SavedStateHandle
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import to.bitkit.repositories.PubkyRepo
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.utils.AppError
import java.time.Duration

@Config(application = Application::class, sdk = [34], qualifiers = "w411dp-h2000dp")
@RunWith(RobolectricTestRunner::class)
class CreateProfileScreenTest {
    companion object {
        private const val PUBLIC_KEY = "pubkyalice"
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val pubkyRepo = mock<PubkyRepo> {
        on { publicKey } doReturn MutableStateFlow(null)
        onBlocking { deriveKeys() } doReturn Result.success(PUBLIC_KEY to "secret")
        onBlocking { hasStoredSecretKey() } doReturn false
    }

    @Test
    fun `continue reads a found profile again without a name`() {
        pubkyRepo.stub {
            onBlocking { prepareSignUp(any()) } doReturn Result.success(false)
            onBlocking { fetchRemoteProfile(any()) } doReturn Result.failure(AppError("timeout"))
        }
        showPage()

        // The button takes no click right after the clock starts.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        composeRule.onNodeWithTag("CreateProfileSave").performScrollTo().assertIsEnabled().performClick()
        composeRule.waitForIdle()

        verifyBlocking(pubkyRepo, times(2)) { fetchRemoteProfile(PUBLIC_KEY) }
    }

    @Test
    fun `continue asks for a name before a new profile is saved`() {
        pubkyRepo.stub {
            onBlocking { prepareSignUp(any()) } doReturn Result.success(true)
        }
        showPage()

        composeRule.onNodeWithTag("CreateProfileSave").performScrollTo().assertIsNotEnabled()
    }

    private fun showPage() {
        val viewModel = CreateProfileViewModel(composeRule.activity, pubkyRepo, mock(), mock(), SavedStateHandle())
        composeRule.setContent {
            AppThemeSurface {
                CreateProfileScreen(
                    viewModel = viewModel,
                    onNavigateToPayContacts = {},
                    onBackClick = {},
                )
            }
        }
        composeRule.waitForIdle()
    }
}
