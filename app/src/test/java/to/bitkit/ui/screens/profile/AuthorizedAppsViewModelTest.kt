package to.bitkit.ui.screens.profile

import android.content.Context
import app.cash.turbine.test
import com.synonym.paykit.WalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.R
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.models.PaykitAuthorizedApp
import to.bitkit.repositories.PaykitAppsRepo
import to.bitkit.test.BaseUnitTest
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.AppError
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
    private val listChanges = MutableSharedFlow<Unit>()
    private val paykitAppsRepo = mock<PaykitAppsRepo> {
        on { listChanges } doReturn listChanges
        onBlocking { isManagedByRing() } doReturn false
        onBlocking { canManageHere() } doReturn false
    }
    private val sharedPubkyClient = mock<SharedPubkyClient>()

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

        val state = createSut().uiState.value
        assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, state.loadState)
        assertFalse(state.canOpenRing)
    }

    @Test
    fun `where ring on this phone manages the pubky it can be opened, and the list loads again after`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { paykitAppsRepo.isManagedByRing() }.thenReturn(true)
        val sut = createSut()
        assertTrue(sut.uiState.value.canOpenRing)

        whenever { sharedPubkyClient.openRingApp() }.thenReturn(Result.success(Unit))
        sut.onClickOpenRing()
        verifyBlocking(sharedPubkyClient) { openRingApp() }

        // Ring left the phone meanwhile.
        whenever { paykitAppsRepo.isManagedByRing() }.thenReturn(false)
        sut.onResume()
        assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, sut.uiState.value.loadState)
        assertFalse(sut.uiState.value.canOpenRing)

        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.success(listOf(OWN, SHOP)))
        sut.onResume()
        assertEquals(listOf(OWN, SHOP), sut.uiState.value.apps)

        // Only a page without a list asks again.
        sut.onResume()
        verifyBlocking(paykitAppsRepo, times(3)) { loadApps() }
    }

    @Test
    fun `ring that can't be opened is told`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { paykitAppsRepo.isManagedByRing() }.thenReturn(true)
        whenever { sharedPubkyClient.openRingApp() }.thenReturn(Result.failure(AppError("not installed")))
        whenever(context.getString(R.string.common__error)).thenReturn("error")
        whenever(context.getString(R.string.other__try_again)).thenReturn("again")
        val sut = createSut()

        ToastEventBus.events.test {
            sut.onClickOpenRing()
            assertEquals("again", awaitItem().description)
        }
        assertTrue(sut.uiState.value.canOpenRing)
    }

    @Test
    fun `no other failure offers ring, or to manage the pubky in bitkit`() = test {
        whenever { paykitAppsRepo.isManagedByRing() }.thenReturn(true)
        whenever { paykitAppsRepo.canManageHere() }.thenReturn(true)
        for (error in listOf(WalletException.RuntimeUnavailable(), WalletException.UpdateRequired())) {
            whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(error))

            val sut = createSut()
            assertFalse(sut.uiState.value.canOpenRing, "$error")
            assertFalse(sut.uiState.value.canManageHere, "$error")
            sut.onClickManageHere()
            assertFalse(sut.uiState.value.isAuthShown, "$error")
        }
    }

    @Test
    fun `bitkit manages the pubky again only after a tap and the app's own check, and then lists its apps`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { paykitAppsRepo.canManageHere() }.thenReturn(true)
        val isManaged = CompletableDeferred<Unit>()
        whenever { paykitAppsRepo.manageHere() }.doSuspendableAnswer {
            isManaged.await()
            doReturn(Result.success(listOf(OWN, SHOP))).whenever(paykitAppsRepo).loadApps()
            Result.success(Unit)
        }
        val sut = createSut()
        assertTrue(sut.uiState.value.canManageHere)
        assertFalse(sut.uiState.value.isAuthShown)

        sut.onResume()
        sut.onAuthSuccess()
        sut.onClickManageHere()
        assertTrue(sut.uiState.value.isAuthShown)
        sut.onAuthCancel()
        sut.onAuthSuccess()
        assertFalse(sut.uiState.value.isAuthShown)
        verifyBlocking(paykitAppsRepo, never()) { manageHere() }

        sut.onClickManageHere()
        repeat(2) { sut.onAuthSuccess() }
        sut.onClickManageHere()
        assertTrue(sut.uiState.value.isManaging)
        assertFalse(sut.uiState.value.isAuthShown)
        isManaged.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(OWN, SHOP), sut.uiState.value.apps)
        assertEquals(AuthorizedAppsLoadState.LOADED, sut.uiState.value.loadState)
        assertFalse(sut.uiState.value.isManaging)
        verifyBlocking(paykitAppsRepo, times(1)) { manageHere() }
    }

    @Test
    fun `a user who comes back while bitkit takes the pubky over still sees that, and no failure`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { paykitAppsRepo.canManageHere() }.thenReturn(true)
        val isManaged = CompletableDeferred<Unit>()
        whenever { paykitAppsRepo.manageHere() }.doSuspendableAnswer {
            isManaged.await()
            Result.success(Unit)
        }
        val sut = createSut()
        sut.onClickManageHere()
        sut.onAuthSuccess()
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.RuntimeUnavailable()))

        sut.onResume()

        assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, sut.uiState.value.loadState)
        assertTrue(sut.uiState.value.isManaging)
        verifyBlocking(paykitAppsRepo, times(1)) { loadApps() }

        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.success(listOf(OWN, SHOP)))
        isManaged.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(OWN, SHOP), sut.uiState.value.apps)
        assertFalse(sut.uiState.value.isManaging)
    }

    @Test
    fun `a list that is out of date while bitkit takes the pubky over loads after it`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { paykitAppsRepo.canManageHere() }.thenReturn(true)
        val isManaged = CompletableDeferred<Unit>()
        whenever { paykitAppsRepo.manageHere() }.doSuspendableAnswer {
            isManaged.await()
            Result.success(Unit)
        }
        val sut = createSut()
        sut.onClickManageHere()
        sut.onAuthSuccess()
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.RuntimeUnavailable()))

        launch { listChanges.emit(Unit) }
        runCurrent()

        assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, sut.uiState.value.loadState)
        verifyBlocking(paykitAppsRepo, times(1)) { loadApps() }

        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.success(listOf(OWN, SHOP)))
        isManaged.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(OWN, SHOP), sut.uiState.value.apps)
        // For the takeover, and for what changed meanwhile.
        verifyBlocking(paykitAppsRepo, times(3)) { loadApps() }
    }

    @Test
    fun `a pubky that couldn't be managed in bitkit is told, and only the next tap tries again`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { paykitAppsRepo.canManageHere() }.thenReturn(true)
        whenever(context.getString(R.string.common__error)).thenReturn("error")
        val texts = mapOf(
            WalletException.RuntimeUnavailable() to R.string.other__try_again,
            WalletException.UpdateRequired() to R.string.profile__update_required,
        )
        texts.values.forEach { whenever(context.getString(it)).thenReturn("$it") }
        val sut = createSut()

        for ((error, text) in texts) {
            whenever { paykitAppsRepo.manageHere() }.thenReturn(Result.failure(error))
            ToastEventBus.events.test {
                sut.onClickManageHere()
                sut.onAuthSuccess()
                assertEquals("$text", awaitItem().description)
                advanceUntilIdle()
                expectNoEvents()
            }
            sut.onResume()
            assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, sut.uiState.value.loadState)
            assertTrue(sut.uiState.value.canManageHere)
            assertFalse(sut.uiState.value.isManaging)
        }
        verifyBlocking(paykitAppsRepo, times(texts.size)) { manageHere() }
    }

    @Test
    fun `a pubky a newer version signed for asks for an update`() = test {
        val error = WalletException.UpdateRequired()
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(error))
        assertEquals(AuthorizedAppsLoadState.UPDATE_REQUIRED, createSut().uiState.value.loadState)

        whenever { paykitAppsRepo.disconnect(SHOP.appId) }.thenReturn(Result.failure(error))
        whenever(context.getString(R.string.authorized_apps__disconnect_error_title)).thenReturn("failed")
        whenever(context.getString(R.string.profile__update_required)).thenReturn("update")
        val sut = createSut(listOf(OWN, SHOP))
        sut.showDetails(SHOP)
        ToastEventBus.events.test {
            sut.disconnect()
            assertEquals("update", awaitItem().description)
        }
        assertEquals(AuthorizedAppsLoadState.UPDATE_REQUIRED, sut.uiState.value.loadState)
        assertNull(sut.uiState.value.selectedApp)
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
        assertTrue(sut.uiState.value.disconnectingAppIds.isEmpty())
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
    fun `an app is disconnected once, and another one meanwhile`() = test {
        val gate = CompletableDeferred<Unit>()
        whenever { paykitAppsRepo.disconnect(any()) }.doSuspendableAnswer {
            gate.await()
            Result.success(true)
        }
        val other = SHOP.copy(appId = "08")
        val sut = createSut(listOf(OWN, SHOP, other))
        sut.showDetails(SHOP)

        repeat(2) { sut.disconnect() }
        assertEquals(setOf(SHOP.appId), sut.uiState.value.disconnectingAppIds)
        assertTrue(sut.uiState.value.canDisconnect(other))
        sut.showDetails(other)
        sut.disconnect()
        assertEquals(setOf(SHOP.appId, other.appId), sut.uiState.value.disconnectingAppIds)
        gate.complete(Unit)
        advanceUntilIdle()

        verifyBlocking(paykitAppsRepo, times(1)) { disconnect(SHOP.appId) }
        verifyBlocking(paykitAppsRepo, times(1)) { disconnect(other.appId) }
        assertEquals(listOf(OWN), sut.uiState.value.apps)
        assertTrue(sut.uiState.value.disconnectingAppIds.isEmpty())
    }

    @Test
    fun `a disconnect another device has to make closes the details and leaves no list`() = test {
        whenever { paykitAppsRepo.disconnect(SHOP.appId) }.thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { paykitAppsRepo.isManagedByRing() }.thenReturn(true)
        whenever(context.getString(R.string.authorized_apps__disconnect_error_title)).thenReturn("failed")
        whenever(context.getString(R.string.authorized_apps__other_signer)).thenReturn("other device")
        val sut = createSut(listOf(OWN, SHOP))
        sut.showDetails(SHOP)

        ToastEventBus.events.test {
            sut.disconnect()
            assertEquals("other device", awaitItem().description)
        }

        assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, sut.uiState.value.loadState)
        assertTrue(sut.uiState.value.canOpenRing)
        assertNull(sut.uiState.value.selectedApp)
    }

    @Test
    fun `an open list shows what changed meanwhile, and stays when it can't be loaded again`() = test {
        val sut = createSut(listOf(OWN))
        val gate = CompletableDeferred<Unit>()
        whenever { paykitAppsRepo.loadApps() }.doSuspendableAnswer {
            gate.await()
            Result.success(listOf(OWN, SHOP))
        }

        listChanges.emit(Unit)
        runCurrent()
        assertEquals(AuthorizedAppsLoadState.LOADED, sut.uiState.value.loadState)
        assertEquals(listOf(OWN), sut.uiState.value.apps)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(OWN, SHOP), sut.uiState.value.apps)

        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.RuntimeUnavailable()))
        listChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(AuthorizedAppsLoadState.LOADED, sut.uiState.value.loadState)
        assertEquals(listOf(OWN, SHOP), sut.uiState.value.apps)
    }

    @Test
    fun `an open list gives way to who manages the pubky once ring took it over, with no return to the app`() = test {
        val sut = createSut(listOf(OWN, SHOP))
        sut.showDetails(SHOP)
        sut.askToDisconnect()
        whenever { paykitAppsRepo.isManagedByRing() }.thenReturn(true)
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))

        listChanges.emit(Unit)
        advanceUntilIdle()

        val state = sut.uiState.value
        assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, state.loadState)
        assertTrue(state.canOpenRing)
        assertNull(state.selectedApp)
        assertFalse(state.isConfirmingDisconnect)
    }

    @Test
    fun `who manages the pubky stays shown when it can't be loaded again, until bitkit took it over`() = test {
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.NotSigner()))
        whenever { paykitAppsRepo.isManagedByRing() }.thenReturn(true)
        whenever { paykitAppsRepo.canManageHere() }.thenReturn(true)
        val sut = createSut()
        val shown = sut.uiState.value
        assertEquals(AuthorizedAppsLoadState.OTHER_SIGNER, shown.loadState)

        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.failure(WalletException.RuntimeUnavailable()))
        listChanges.emit(Unit)
        advanceUntilIdle()
        assertEquals(shown, sut.uiState.value)

        whenever { paykitAppsRepo.manageHere() }.thenReturn(Result.success(Unit))
        sut.onClickManageHere()
        sut.onAuthSuccess()
        advanceUntilIdle()
        assertEquals(AuthorizedAppsLoadState.FAILED, sut.uiState.value.loadState)
    }

    @Test
    fun `an app that leaves the list closes its details and asks nothing about the next one`() = test {
        val sut = createSut(listOf(OWN, SHOP))
        sut.showDetails(SHOP)
        sut.askToDisconnect()
        whenever { paykitAppsRepo.loadApps() }.thenReturn(Result.success(listOf(OWN)))

        listChanges.emit(Unit)
        advanceUntilIdle()

        assertNull(sut.uiState.value.selectedAppId)
        assertFalse(sut.uiState.value.isConfirmingDisconnect)
    }

    @Test
    fun `a list read before a disconnect ended doesn't bring its app back`() = test {
        whenever { paykitAppsRepo.disconnect(SHOP.appId) }.thenReturn(Result.success(true))
        val sut = createSut(listOf(OWN, SHOP))
        val gate = CompletableDeferred<Unit>()
        whenever { paykitAppsRepo.loadApps() }.doSuspendableAnswer {
            gate.await()
            Result.success(listOf(OWN, SHOP))
        }
        listChanges.emit(Unit)
        runCurrent()
        doReturn(Result.success(listOf(OWN))).whenever(paykitAppsRepo).loadApps()
        sut.showDetails(SHOP)

        sut.disconnect()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(OWN), sut.uiState.value.apps)
    }

    private suspend fun createSut(apps: List<PaykitAuthorizedApp>? = null): AuthorizedAppsViewModel {
        apps?.let { whenever(paykitAppsRepo.loadApps()).thenReturn(Result.success(it)) }
        return AuthorizedAppsViewModel(context, paykitAppsRepo, sharedPubkyClient)
    }
}
