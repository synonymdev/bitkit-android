package to.bitkit.wear.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.wear.nfc.NdefCodec
import to.bitkit.wear.nfc.NfcTagEmitter
import to.bitkit.wear.nfc.TagRoute
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The tag is offered only while its screen is resumed with a request, and stopped on every way out. */
@Config(sdk = [34], qualifiers = "w227dp-h227dp-round")
@RunWith(RobolectricTestRunner::class)
class NfcTagEffectTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val route = FakeRoute()
    private var uri by mutableStateOf<String?>(URI)
    private var isShown by mutableStateOf(true)
    private var isOffered = false
    private var isCurrent = true

    @After
    fun tearDown() {
        assertEquals(route.opens, route.closes + if (NfcTagEmitter.currentMessage() == null) 0 else 1)
    }

    @Test
    fun `a resumed screen with a request offers it, registering once`() {
        setContent()

        assertOffered(URI)
        assertEquals(1, route.opens)
        assertEquals(0, route.closes)
    }

    @Test
    fun `a screen without a request offers nothing`() {
        uri = null
        setContent()

        assertStopped()
        assertEquals(0, route.opens)
    }

    @Test
    fun `the offer stops when the request is taken away, and starts again with a new one`() {
        setContent()

        uri = null
        composeRule.waitForIdle()
        assertStopped()

        uri = OTHER_URI
        composeRule.waitForIdle()
        assertOffered(OTHER_URI)
    }

    @Test
    fun `a new request replaces the old one`() {
        setContent()

        uri = OTHER_URI
        composeRule.waitForIdle()

        assertOffered(OTHER_URI)
        assertEquals(1, route.closes)
    }

    @Test
    fun `the offer stops when the screen leaves`() {
        setContent()

        isShown = false
        composeRule.waitForIdle()

        assertStopped()
    }

    @Test
    fun `the offer stops when the app is paused or stopped, and starts again when it returns`() {
        setContent()

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        composeRule.waitForIdle()
        assertStopped()

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertStopped()

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        assertOffered(URI)
    }

    @Test
    fun `a request that is no longer current is not offered`() {
        isCurrent = false
        setContent()

        assertStopped()
        assertEquals(0, route.opens)
    }

    @Test
    fun `a request that stopped being current while the app was away is not offered on return`() {
        setContent()
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        composeRule.waitForIdle()

        isCurrent = false
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()

        assertStopped()
        assertEquals(1, route.opens)
    }

    @Test
    fun `the offer stops when the activity is destroyed`() {
        setContent()

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.DESTROYED)

        assertNull(NfcTagEmitter.currentMessage())
        assertEquals(route.opens, route.closes)
    }

    @Test
    fun `a tag that cannot be registered is not offered`() {
        route.canOpen = false
        setContent()

        assertFalse(isOffered)
        assertNull(NfcTagEmitter.currentMessage())
        route.canOpen = true
        route.opens = 0
    }

    private fun setContent() {
        composeRule.setContent {
            if (isShown) {
                NfcTagEffect(uri = uri, route = route, onOfferChange = { isOffered = it }, isCurrent = { isCurrent })
            }
        }
        composeRule.waitForIdle()
    }

    private fun assertOffered(uri: String) {
        assertTrue(isOffered)
        assertContentEquals(NdefCodec.encodeUriMessage(uri), NfcTagEmitter.currentMessage())
    }

    private fun assertStopped() {
        assertFalse(isOffered)
        assertNull(NfcTagEmitter.currentMessage())
        assertEquals(route.opens, route.closes)
    }

    private class FakeRoute : TagRoute {
        var canOpen = true
        var opens = 0
        var closes = 0

        override fun open(): Boolean {
            opens++
            return canOpen
        }

        override fun close() {
            closes++
        }
    }

    private companion object {
        const val URI = "lightning:lnbcrt1invoice"
        const val OTHER_URI = "lightning:lnbcrt1other"
    }
}
