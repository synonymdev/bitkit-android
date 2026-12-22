package to.bitkit.ui.screens.profile

import android.content.Context
import app.cash.turbine.test
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.models.PaykitAuthorizedApp
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AuthorizedAppsViewModelTest : BaseUnitTest() {
    companion object {
        private val OWN = app("01", PaykitAuthorizedApp.Status.THIS_DEVICE)
        private val SHOP = app("07", PaykitAuthorizedApp.Status.CONNECTED)

        private fun app(appId: String, status: PaykitAuthorizedApp.Status) = PaykitAuthorizedApp(
            appId = appId,
            clientId = "shop.example",
            kind = PaykitAuthorizedApp.Kind.SERVICE,
            expiresAtMs = null,
            status = status,
        )
    }

    private val context = mock<Context>()
    private val paykitAppsRepo = mock<PaykitAppsRepo>()

    @Test
    fun `a failed load says so, is never an empty list, and can be retried`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.RuntimeUnavailable()))
        val sut = createSut()
        assertEquals(AuthorizedAppsLoadState.FAILED, sut.uiState.value.loadState)

        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.success(listOf(OWN, SHOP)))
        sut.load()
        advanceUntilIdle()

        assertEquals(AuthorizedAppsLoadState.LOADED, sut.uiState.value.loadState)
        assertEquals(listOf(OWN, SHOP), sut.uiState.value.apps)
    }

    @Test
    fun `a pubky another device signs for is told apart from a failure`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))

        assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, createSut().uiState.value.loadState)
    }

    @Test
    fun `this phone's own app and a disconnected one can't be disconnected`() = test {
        val sut = createSut(listOf(OWN, SHOP.copy(status = PaykitAuthorizedApp.Status.DISCONNECTED)))

        for (app in sut.uiState.value.apps) {
            assertFalse(sut.uiState.value.canDisconnect(app))
            sut.showDetails(app)
            sut.disconnect()
        }
        advanceUntilIdle()

        verifyBlocking(paykitAppsRepo, never()) { disconnect(any()) }
    }

    @Test
    fun `a finished disconnect removes the row and closes its details`() = test {
        whenever { paykitAppsRepo.disconnect(SHOP.appId) }.thenReturn(Result.success(true))
        val sut = createSut(listOf(OWN, SHOP))
        sut.showDetails(SHOP)
        sut.askToDisconnect()
        verifyBlocking(paykitAppsRepo, never()) { disconnect(any()) }

        sut.disconnect()
        advanceUntilIdle()

        assertEquals(listOf(OWN), sut.uiState.value.apps)
        assertNull(sut.uiState.value.selectedApp)
        assertFalse(sut.uiState.value.isConfirmingDisconnect)
    }

    @Test
    fun `an unfinished disconnect stays listed as disconnected`() = test {
        whenever { paykitAppsRepo.disconnect(SHOP.appId) }.thenReturn(Result.success(false))
        val sut = createSut(listOf(OWN, SHOP))
        sut.showDetails(SHOP)

        sut.disconnect()
        advanceUntilIdle()

        val app = SHOP.copy(status = PaykitAuthorizedApp.Status.DISCONNECTED)
        assertEquals(listOf(OWN, app), sut.uiState.value.apps)
        assertEquals(app, sut.uiState.value.selectedApp)
        assertNull(sut.uiState.value.disconnectingAppId)
    }

    @Test
    fun `a failed disconnect is told and leaves the app connected`() = test {
        whenever { paykitAppsRepo.disconnect(SHOP.appId) }
            .thenReturn(Result.failure(WalletException.RuntimeUnavailable()))
        whenever(context.getString(R.string.authorized_apps__disconnect_error_title)).thenReturn("failed")
        whenever(context.getString(R.string.authorized_apps__try_again)).thenReturn("again")
        val sut = createSut(listOf(OWN, SHOP))
        sut.showDetails(SHOP)

        ToastEventBus.events.test {
            sut.disconnect()
            advanceUntilIdle()
            assertEquals("failed", awaitItem().title)
        }

        assertEquals(listOf(OWN, SHOP), sut.uiState.value.apps)
        assertTrue(sut.uiState.value.canDisconnect(SHOP))
    }

    @Test
    fun `one disconnect runs at a time`() = test {
        val gate = CompletableDeferred<Unit>()
        whenever { paykitAppsRepo.disconnect(SHOP.appId) }.doSuspendableAnswer {
            gate.await()
            Result.success(true)
        }
        val sut = createSut(listOf(OWN, SHOP))
        sut.showDetails(SHOP)

        repeat(2) { sut.disconnect() }
        assertEquals(SHOP.appId, sut.uiState.value.disconnectingAppId)
        gate.complete(Unit)
        advanceUntilIdle()

        verifyBlocking(paykitAppsRepo, times(1)) { disconnect(SHOP.appId) }
    }

    private suspend fun createSut(apps: List<PaykitAuthorizedApp>? = null): AuthorizedAppsViewModel {
        apps?.let { whenever(paykitAppsRepo.loadApps()).thenReturn(Result.success(it)) }
        return AuthorizedAppsViewModel(context, paykitAppsRepo)
    }
}
