package to.bitkit.repositories

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountData
import to.bitkit.data.WatchOnlyAccountReconciliationState
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WatchOnlyAccountXpubSerializer
import to.bitkit.data.restoreAccounts
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.onchain.OnchainAccount
import to.bitkit.services.LightningService
import to.bitkit.services.WatchOnlyAccountLifecycleCoordinator
import to.bitkit.services.WatchOnlyAccountXpubDeriver
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.LoadedAccounts
import to.bitkit.test.idleOnchainStarter
import kotlin.test.assertEquals

class WatchOnlyAccountRestoreTest : BaseUnitTest() {
    private val xpubDeriver = mock<WatchOnlyAccountXpubDeriver>()

    @Test
    fun `retry and reconciliation use the restored incomplete account`() = test {
        val restoredAccount = account(id = "restored-account", accountIndex = 5, createdAt = 1)
        val requestKey = "0:$REQUEST_FINGERPRINT"
        val storedData = WatchOnlyAccountData().restoreAccounts(
            accounts = listOf(restoredAccount),
            allocationState = WatchOnlyAccountAllocationState(
                highestAccountIndexByWallet = mapOf("0" to 5),
                pendingAccountIndexByRequest = mapOf(requestKey to restoredAccount.accountIndex),
            ),
            serializeXpub = { ByteArray(78) },
        )
        val store = mock<WatchOnlyAccountStore>()
        val accounts = LoadedAccounts()
        val coordinator = WatchOnlyAccountLifecycleCoordinator()
        whenever(store.data).thenReturn(flowOf(storedData))
        whenever(store.load()).thenReturn(storedData.accounts)
        whenever(store.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(storedData.accounts, storedData.accountsPendingRemoval),
        )
        val xpubSerializer = mock<WatchOnlyAccountXpubSerializer>()
        whenever(xpubSerializer.serialize(TEST_XPUB)).thenReturn(ByteArray(78))
        val sut = WatchOnlyAccountRepo(
            testDispatcher,
            store,
            mock<LightningService>(),
            coordinator,
            xpubSerializer,
            xpubDeriver,
            accounts.wallet,
            { idleOnchainStarter() },
        )

        val prepared = sut.prepareUnsignedClaim(AUTH_URL, restoredAccount.name)
        sut.reconcileWithWallet()

        assertEquals(listOf(restoredAccount), storedData.accounts)
        assertEquals(restoredAccount.id, prepared.account.id)
        assertEquals(restoredAccount.accountIndex, prepared.account.accountIndex)
        verify(store, never()).reserveAccountIndex(any(), any())
        verify(xpubDeriver, never()).derive(any())
        verifyBlocking(accounts.wallet) {
            addAccount(
                OnchainAccount(AddressType.P2WPKH, 5u),
                TEST_XPUB,
                WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
            )
        }
    }

    private fun account(id: String, accountIndex: Int, createdAt: Long) = WatchOnlyAccountRecord(
        id = id,
        walletIndex = 0,
        accountIndex = accountIndex,
        addressType = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE,
        xpub = TEST_XPUB,
        requestFingerprint = REQUEST_FINGERPRINT,
        createdAt = createdAt,
        name = "Restored server",
        isTrackingEnabled = true,
        setupState = WatchOnlyAccountSetupState.Authorizing,
    )

    private companion object {
        const val AUTH_URL =
            "pubkyauth://signin?relay=https%3A%2F%2Frelay.example&secret=backup&" +
                "caps=%2Fpub%2Fpaykit%2Fv0%2Fbitkit%2Fserver%2F%3Arw&x-bitkit-claim=watch-only-account-v1"
        const val REQUEST_FINGERPRINT = "vuq8iJuzlfl/Jp58+w7KMgk1BNhEA5PJumkZfUrZjoY="
        const val TEST_XPUB =
            "tpubDCgMbrEACV32r3jqiWn685NmYnqDkAcas1GBGh7XUVhxKFagQdpd2aY5kBMFqAFRa9NWPzCHma" +
                "BEsU7YJcyjX8M8sswT3e6wq4LKCep3YaP"
    }
}
