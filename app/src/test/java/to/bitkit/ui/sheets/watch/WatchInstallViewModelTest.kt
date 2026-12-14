package to.bitkit.ui.sheets.watch

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.repositories.WatchLinkRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.LinkNode
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class WatchInstallViewModelTest : BaseUnitTest() {
    private companion object {
        val WATCH = LinkNode("node", "Pixel Watch", isNearby = true, hasApp = false)
    }

    private val context = mock<Context>()
    private val repo = mock<WatchLinkRepo>()
    private var opened = 0

    @Before
    fun setUp() {
        whenever(context.getString(R.string.common__error)).thenReturn("Error")
        whenever(context.getString(R.string.settings__watch__error_unreachable)).thenReturn("Not reachable")
        whenever(context.getString(R.string.settings__watch__install_opened)).thenReturn("Continue on your watch.")
        whenever { repo.watchWithoutApp() }.thenReturn(WATCH)
        whenever { repo.installOnWatch(any()) }.thenReturn(Result.success(Unit))
    }

    private fun TestScope.toasts(): MutableList<Toast> {
        val toasts = mutableListOf<Toast>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            ToastEventBus.events.collect { toasts += it }
        }
        return toasts
    }

    @Test
    fun `the prompt names the watch and install opens the listing on it, says so and closes`() = test {
        val toasts = toasts()
        val sut = WatchInstallViewModel(context, repo)
        assertEquals("Pixel Watch", sut.uiState.value.watchName)

        sut.onInstallClick { opened++ }

        verify(repo).installOnWatch("node")
        assertEquals(1, opened)
        assertEquals(listOf(Toast.ToastType.INFO to "Continue on your watch."), toasts.map { it.type to it.title })
    }

    @Test
    fun `a tap before the watch was found waits for it and closes nothing meanwhile`() = test {
        val found = CompletableDeferred<LinkNode?>()
        whenever { repo.watchWithoutApp() }.doSuspendableAnswer { found.await() }
        val sut = WatchInstallViewModel(context, repo)
        assertNull(sut.uiState.value.watchName)

        sut.onInstallClick { opened++ }
        sut.onInstallClick { opened++ }
        assertEquals(0, opened)
        verify(repo, never()).installOnWatch(any())

        found.complete(WATCH)

        verify(repo, times(1)).installOnWatch("node")
        assertEquals(1, opened)
    }

    @Test
    fun `a watch that is gone keeps the prompt and says it is not reachable`() = test {
        whenever { repo.watchWithoutApp() }.thenReturn(null)
        val toasts = toasts()
        val sut = WatchInstallViewModel(context, repo)

        sut.onInstallClick { opened++ }

        assertEquals(0, opened)
        verify(repo, times(2)).watchWithoutApp()
        verify(repo, never()).installOnWatch(any())
        assertEquals(listOf(Toast.ToastType.ERROR to "Not reachable"), toasts.map { it.type to it.description })
    }

    @Test
    fun `a watch that was gone at the first look is looked for again when install is tapped`() = test {
        whenever(repo.watchWithoutApp()).thenReturn(null, WATCH)
        val toasts = toasts()
        val sut = WatchInstallViewModel(context, repo)
        assertNull(sut.uiState.value.watchName)

        sut.onInstallClick { opened++ }

        verify(repo, times(2)).watchWithoutApp()
        verify(repo).installOnWatch("node")
        assertEquals("Pixel Watch", sut.uiState.value.watchName)
        assertEquals(1, opened)
        assertEquals(listOf(Toast.ToastType.INFO to "Continue on your watch."), toasts.map { it.type to it.title })
    }

    @Test
    fun `a listing that cannot be opened keeps the prompt, and a second tap tries again`() = test {
        whenever { repo.installOnWatch(any()) }.thenReturn(Result.failure(LinkError.Unreachable()))
        val toasts = toasts()
        val sut = WatchInstallViewModel(context, repo)

        sut.onInstallClick { opened++ }
        assertEquals(0, opened)
        assertEquals(listOf(Toast.ToastType.ERROR), toasts.map { it.type })

        whenever { repo.installOnWatch(any()) }.thenReturn(Result.success(Unit))
        sut.onInstallClick { opened++ }

        assertEquals(1, opened)
    }
}
