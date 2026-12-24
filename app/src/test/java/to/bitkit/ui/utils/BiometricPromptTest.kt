package to.bitkit.ui.utils

import android.app.Application
import android.content.Context
import android.hardware.biometrics.BiometricManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager
import kotlin.test.assertEquals

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class BiometricPromptTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val answers = mutableListOf<String>()
    private var isShown by mutableStateOf(true)

    private fun showPrompt() {
        composeRule.setContent {
            if (isShown) {
                BiometricPrompt(
                    onSuccess = { answers += "success" },
                    onFailed = { answers += "failed" },
                    onUnsupported = { answers += "unsupported" },
                )
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `an answer that comes after the prompt was left counts for nothing`() {
        var callbacks = emptyList<() -> Unit>()
        mockStatic(Class.forName("to.bitkit.ui.utils.BiometricPromptKt")) {
            if (it.method.name != "verifyBiometric") return@mockStatic it.callRealMethod()
            @Suppress("UNCHECKED_CAST")
            callbacks = listOf(3, 4, 6).map { index -> it.arguments[index] as () -> Unit }
            null
        }.use {
            showPrompt()
            callbacks.forEach { it() }
            assertEquals(listOf("success", "failed", "unsupported"), answers)
            answers.clear()

            isShown = false
            composeRule.waitForIdle()
            callbacks.forEach { it() }
        }

        assertEquals(emptyList(), answers)
    }

    @Test
    fun `a phone without biometrics is told at once`() {
        val biometrics = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(BiometricManager::class.java)
        Shadow.extract<ShadowBiometricManager>(biometrics).setCanAuthenticate(false)

        showPrompt()

        assertEquals(listOf("unsupported"), answers)
    }
}
