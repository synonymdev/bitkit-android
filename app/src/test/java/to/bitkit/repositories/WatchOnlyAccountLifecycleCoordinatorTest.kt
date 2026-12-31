package to.bitkit.repositories

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountData
import to.bitkit.data.WatchOnlyAccountReconciliationState
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WatchOnlyAccountXpubSerializer
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.services.LightningService
import to.bitkit.services.WatchOnlyAccountLifecycleCoordinator
import to.bitkit.services.WatchOnlyAccountXpubDeriver
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.LoadedAccounts
import to.bitkit.test.idleOnchainStarter
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WatchOnlyAccountLifecycleCoordinatorTest : BaseUnitTest() {
    private val accounts = LoadedAccounts()

    @Test
    fun `reconciliation cannot remove an account while authorization is being persisted`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        val loadStarted = CompletableDeferred<Unit>()
        val allowLoad = CompletableDeferred<Unit>()
        val store = mock<WatchOnlyAccountStore>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.loadReconciliationState()).thenAnswer {
            WatchOnlyAccountReconciliationState(storedAccounts, emptyList())
        }
        whenever(store.update(any())).thenAnswer {
            val transform = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            storedAccounts = transform(storedAccounts)
            Unit
        }
        accounts.beforeCall = {
            loadStarted.complete(Unit)
            allowLoad.await()
        }
        val sut = repository(store)

        val authorization = launch { sut.beginAuthorization(account.id) }
        loadStarted.await()
        val reconciliation = launch { sut.reconcileWithWallet() }
        runCurrent()

        verify(store, never()).loadReconciliationState()
        assertTrue(reconciliation.isActive)

        allowLoad.complete(Unit)
        authorization.join()
        reconciliation.join()

        assertEquals(listOf("add 1"), accounts.calls)
        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, storedAccounts.single().setupState)
    }

    @Test
    fun `restore waits for in-flight reconciliation before replacing persisted accounts`() = test {
        val account = account()
        val restoredAccount = account.copy(name = "Restored account")
        val allocationState = WatchOnlyAccountAllocationState(
            highestAccountIndexByWallet = mapOf("0" to account.accountIndex),
        )
        val loadStarted = CompletableDeferred<Unit>()
        val allowLoad = CompletableDeferred<Unit>()
        val store = mock<WatchOnlyAccountStore>()
        whenever(store.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(listOf(account), emptyList()),
        )
        accounts.beforeCall = {
            loadStarted.complete(Unit)
            allowLoad.await()
        }
        val sut = repository(store)

        val reconciliation = launch { sut.reconcileWithWallet() }
        loadStarted.await()

        val restore = launch { sut.restore(listOf(restoredAccount), allocationState) }
        runCurrent()
        verify(store, never()).restore(listOf(restoredAccount), allocationState)

        allowLoad.complete(Unit)
        reconciliation.join()
        restore.join()

        verify(store).restore(listOf(restoredAccount), allocationState)
    }

    private fun repository(store: WatchOnlyAccountStore) = WatchOnlyAccountRepo(
        testDispatcher,
        store,
        mock<LightningService>(),
        WatchOnlyAccountLifecycleCoordinator(),
        mock<WatchOnlyAccountXpubSerializer>(),
        mock<WatchOnlyAccountXpubDeriver>(),
        accounts.wallet,
        { idleOnchainStarter() },
    )

    private fun account() = WatchOnlyAccountRecord(
        id = "account-id",
        walletIndex = 0,
        accountIndex = 1,
        addressType = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE,
        xpub = "xpub",
        requestFingerprint = "request",
        createdAt = 1,
        name = "Creator account",
        isTrackingEnabled = true,
        setupState = WatchOnlyAccountSetupState.Active,
    )
}
