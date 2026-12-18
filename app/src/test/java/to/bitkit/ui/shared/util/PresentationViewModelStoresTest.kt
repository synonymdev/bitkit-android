package to.bitkit.ui.shared.util

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.contactPaymentStoreKey
import to.bitkit.ui.keepsPresentationStore
import to.bitkit.ui.receiveStoreKey
import to.bitkit.ui.sheets.WIDGETS_STORE_KEY_PREFIX
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PresentationViewModelStoresTest {
    private companion object {
        const val KEY = "payreq:1"
    }

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    class Probe : ViewModel() {
        var isCleared = false

        override fun onCleared() {
            isCleared = true
        }
    }

    private fun showProbe(key: String): Probe {
        var probe: Probe? = null
        composeRule.runOnUiThread {
            composeRule.activity.setContent {
                probe = viewModel(viewModelStoreOwner = rememberViewModelStoreOwner(key))
            }
        }
        composeRule.waitForIdle()
        return requireNotNull(probe)
    }

    @Test
    fun `an Activity recreation keeps a presentation's ViewModels`() {
        val before = showProbe(KEY)

        composeRule.activityRule.scenario.recreate()
        val after = showProbe(KEY)

        assertSame(before, after)
        assertFalse(before.isCleared)
    }

    @Test
    fun `a presentation that ends clears its ViewModels, and another keeps its own`() {
        val ended = showProbe(KEY)
        val kept = showProbe("other")
        val stores = ViewModelProvider(composeRule.activity)[PresentationViewModelStores::class.java]

        composeRule.runOnUiThread { stores.retain { it == "other" } }

        assertTrue(ended.isCleared)
        assertFalse(kept.isCleared)
        assertSame(kept, showProbe("other"))
    }

    @Test
    fun `only the sheet showing a presentation keeps its store`() {
        val receive = Sheet.Receive()
        val payment = Sheet.ContactPayment(publicKey = "pubkyalice")

        assertTrue(keepsPresentationStore(receive, receiveStoreKey(receive)))
        assertFalse(keepsPresentationStore(Sheet.Receive(), receiveStoreKey(receive)))
        assertTrue(keepsPresentationStore(payment, contactPaymentStoreKey(payment)))
        assertFalse(keepsPresentationStore(receive, contactPaymentStoreKey(payment)))
        assertFalse(keepsPresentationStore(null, receiveStoreKey(receive)))
        assertTrue(keepsPresentationStore(Sheet.Widgets(), "${WIDGETS_STORE_KEY_PREFIX}sheet"))
        assertFalse(keepsPresentationStore(Sheet.Widgets(), receiveStoreKey(receive)))
    }
}
