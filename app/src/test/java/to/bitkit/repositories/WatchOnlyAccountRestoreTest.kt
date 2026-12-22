package to.bitkit.repositories

import kotlinx.coroutines.flow.flowOf
import org.junit.Test
import org.lightningdevkit.ldknode.AddressType
import org.lightningdevkit.ldknode.Node
import org.lightningdevkit.ldknode.OnchainPayment
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsStore
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountData
import to.bitkit.data.WatchOnlyAccountReconciliationState
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WatchOnlyAccountXpubSerializer
import to.bitkit.data.backup.VssStoreIdProvider
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.restoreAccounts
import to.bitkit.di.json
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.services.LightningService
import to.bitkit.services.WatchOnlyAccountLifecycleCoordinator
import to.bitkit.services.WatchOnlyAccountXpubDeriver
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.LoggerLdk
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
        val node = mock<Node>()
        val onchainPayment = mock<OnchainPayment>()
        val coordinator = WatchOnlyAccountLifecycleCoordinator()
        whenever(store.data).thenReturn(flowOf(storedData))
        whenever(store.load()).thenReturn(storedData.accounts)
        whenever(store.loadReconciliationState()).thenReturn(
            WatchOnlyAccountReconciliationState(storedData.accounts, storedData.accountsPendingRemoval),
        )
        whenever(node.listOnchainWalletAccounts()).thenReturn(emptyList())
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        val lightningService = lightningService(store, node, coordinator)
        val xpubSerializer = mock<WatchOnlyAccountXpubSerializer>()
        whenever(xpubSerializer.serialize(TEST_XPUB)).thenReturn(ByteArray(78))
        val sut = WatchOnlyAccountRepo(
            testDispatcher,
            store,
            lightningService,
            coordinator,
            xpubSerializer,
            xpubDeriver,
        )

        val prepared = sut.prepareUnsignedClaim(AUTH_URL, restoredAccount.name, SHOP)
        lightningService.reconcileWatchOnlyAccounts(syncAfterReconcile = false)

        assertEquals(listOf(restoredAccount), storedData.accounts)
        assertEquals(restoredAccount.id, prepared.account.id)
        assertEquals(restoredAccount.accountIndex, prepared.account.accountIndex)
        verify(store, never()).reserveAccountIndex(any(), any())
        verify(xpubDeriver, never()).derive(any())
        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 5u, TEST_XPUB)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            5u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
    }

    @Test
    fun `a backup from before Paykit v0_2 loads without a shop`() {
        val account = json.decodeFromString<WatchOnlyAccountRecord>(accountJson())

        assertEquals(account(id = "restored-account", accountIndex = 5, createdAt = 1), account)
        assertNull(account.shop)
    }

    @Test
    fun `the account iOS backed up for a shop is that shop's after a restore`() {
        val backup = json.decodeFromString<WatchOnlyAccountRecord>(
            accountJson(""","appId":"${SHOP.appId}","sellerPubky":"${SHOP.sellerPubky}""""),
        )
        val restored = WatchOnlyAccountData()
            .restoreAccounts(listOf(backup), WatchOnlyAccountAllocationState(), serializeXpub = { ByteArray(78) })

        assertEquals(SHOP, restored.accounts.single().shop)
        assertEquals(SHOP, WatchOnlyAccountShop.of(SHOP.appId, "pubky${SHOP.sellerPubky}"))
        assertEquals(backup, json.decodeFromString(json.encodeToString(backup)))
    }

    /** An account as iOS writes it, which leaves out what an account has no value for. */
    private fun accountJson(shopFields: String = "") =
        """{"id":"restored-account","walletIndex":0,"accountIndex":5,""" +
            """"addressType":"nativeSegwit","xpub":"$TEST_XPUB","requestFingerprint":"$REQUEST_FINGERPRINT",""" +
            """"createdAt":1,"name":"Restored server","isTrackingEnabled":true,"setupState":"authorizing"$shopFields}"""

    private fun lightningService(
        store: WatchOnlyAccountStore,
        node: Node,
        coordinator: WatchOnlyAccountLifecycleCoordinator,
    ) = LightningService(
        bgDispatcher = testDispatcher,
        ioDispatcher = testDispatcher,
        keychain = mock<Keychain>(),
        vssStoreIdProvider = mock<VssStoreIdProvider>(),
        settingsStore = mock<SettingsStore>(),
        watchOnlyAccountStore = store,
        loggerLdk = mock<LoggerLdk>(),
        watchOnlyAccountLifecycleCoordinator = coordinator,
        nodeStopWork = mock<NodeStopWork>(),
    ).apply { this.node = node }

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
        val SHOP = WatchOnlyAccountShop(
            appId = "07".repeat(16),
            sellerPubky = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty",
        )
        const val AUTH_URL =
            "pubkyauth://signin?relay=https%3A%2F%2Frelay.example&secret=backup&" +
                "caps=%2Fpub%2Fpaykit%2Fv0%2Fbitkit%2Fserver%2F%3Arw&x-bitkit-claim=watch-only-account-v1"
        const val REQUEST_FINGERPRINT = "vuq8iJuzlfl/Jp58+w7KMgk1BNhEA5PJumkZfUrZjoY="
        const val TEST_XPUB =
            "tpubDCgMbrEACV32r3jqiWn685NmYnqDkAcas1GBGh7XUVhxKFagQdpd2aY5kBMFqAFRa9NWPzCHma" +
                "BEsU7YJcyjX8M8sswT3e6wq4LKCep3YaP"
    }
}
