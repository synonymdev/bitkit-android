package to.bitkit

import android.app.Activity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import to.bitkit.ui.MainActivity
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CurrentActivityTest {
    private val sut = CurrentActivity()
    private val activity = mock<Activity>()

    @After
    fun tearDown() {
        App.currentActivity = null
    }

    @Test
    fun `foreground callback runs once each time the first activity becomes visible`() {
        var starts = 0
        val tracker = CurrentActivity(onForeground = { starts++ })
        val other = mock<Activity>()

        tracker.onActivityStarted(activity)
        tracker.onActivityStarted(other)
        tracker.onActivityStopped(activity)
        assertEquals(1, starts)
        tracker.onActivityStopped(other)
        tracker.onActivityStarted(activity)
        assertEquals(2, starts)
    }

    @Test
    fun `background callback runs once the last visible activity stops, unless it is only replaced`() {
        var stops = 0
        val tracker = CurrentActivity(onBackground = { stops++ })
        val replaced = mock<Activity> { on { isChangingConfigurations } doReturn true }

        tracker.onActivityStarted(replaced)
        tracker.onActivityStopped(replaced)
        assertEquals(0, stops)
        tracker.onActivityStarted(activity)
        tracker.onActivityStarted(mock())
        tracker.onActivityStopped(activity)
        assertEquals(0, stops)
        tracker.onActivityStopped(activity)
        assertEquals(1, stops)
    }

    @Test
    fun `has no started activity before any start`() {
        assertFalse(sut.hasStartedActivity)
    }

    @Test
    fun `keeps a paused activity started while it stays visible`() {
        sut.onActivityStarted(activity)
        sut.onActivityResumed(activity)

        sut.onActivityPaused(activity)

        assertTrue(sut.hasStartedActivity)
        assertNull(sut.value)
    }

    @Test
    fun `has no started activity once every started activity stops`() {
        val other = mock<Activity>()
        sut.onActivityStarted(activity)
        sut.onActivityStarted(other)

        sut.onActivityStopped(activity)
        assertTrue(sut.hasStartedActivity)

        sut.onActivityStopped(other)
        assertFalse(sut.hasStartedActivity)
    }

    @Test
    fun `follows whether any activity is started`() = runTest(UnconfinedTestDispatcher()) {
        val other = mock<Activity>()
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { sut.isOnScreen.collect { seen += it } }

        sut.onActivityStarted(activity)
        sut.onActivityStarted(other)
        sut.onActivityStopped(activity)
        assertEquals(listOf(false, true), seen)

        sut.onActivityStopped(other)
        assertEquals(listOf(false, true, false), seen)
    }

    @Test
    fun `toasts show only while the main activity is in front`() = runTest(UnconfinedTestDispatcher()) {
        App.currentActivity = sut
        val (main, replacing) = List(2) {
            mock<MainActivity> { on { onWindowFocusChanged(any()) }.thenCallRealMethod() }
        }
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { sut.showsToasts.collect { seen += it } }

        sut.onActivityStarted(activity)
        sut.onActivityResumed(activity)
        sut.onActivityStarted(main)
        assertEquals(listOf(false), seen)
        sut.onActivityPaused(activity)
        sut.onActivityResumed(main)
        sut.onActivityStopped(activity)
        assertEquals(listOf(false), seen)
        main.onWindowFocusChanged(true)
        assertEquals(listOf(false, true), seen)

        // Another window can cover it.
        sut.onActivityPaused(main)
        assertEquals(listOf(false, true, false), seen)
        sut.onActivityResumed(main)
        // So can a dialog.
        main.onWindowFocusChanged(false)
        main.onWindowFocusChanged(true)
        assertEquals(listOf(false, true, false, true, false, true), seen)

        // The one that replaces it gets the focus by itself, and keeps it when this one loses it only then.
        sut.onActivityPaused(main)
        sut.onActivityStopped(main)
        sut.onActivityStarted(replacing)
        sut.onActivityResumed(replacing)
        assertEquals(listOf(false, true, false, true, false, true, false), seen)
        replacing.onWindowFocusChanged(true)
        main.onWindowFocusChanged(false)
        sut.onActivityDestroyed(main)
        assertEquals(listOf(false, true, false, true, false, true, false, true), seen)
    }

    @Test
    fun `ignores a stop without a matching start`() {
        sut.onActivityStopped(activity)
        sut.onActivityStarted(activity)

        assertTrue(sut.hasStartedActivity)
    }
}
