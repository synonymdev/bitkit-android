package to.bitkit.repositories

import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.OnchainWalletException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountData
import to.bitkit.data.WatchOnlyAccountReconciliationState
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WatchOnlyAccountXpubSerializer
import to.bitkit.data.reserveAccountIndex
import to.bitkit.data.restoreAccounts
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.onchain.OnchainAccount
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.services.LightningService
import to.bitkit.services.WatchOnlyAccountLifecycleCoordinator
import to.bitkit.services.WatchOnlyAccountXpubDeriver
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.LoadedAccounts
import to.bitkit.test.idleOnchainStarter
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WatchOnlyAccountRepoTest : BaseUnitTest() {
    private val xpubDeriver = mock<WatchOnlyAccountXpubDeriver>()
    private val accounts = LoadedAccounts()
    private val onchainStarter = idleOnchainStarter()

    @Test
    fun `explicit watch-only request allocates a new account instead of reusing an active account`() = test {
        val active = account()
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(active))))
        whenever(store.load()).thenReturn(listOf(active))
        whenever(store.reserveAccountIndex(any(), any())).thenReturn(2)
        whenever(xpubDeriver.derive(2)).thenReturn(TEST_XPUB_ALTERNATE)

        val prepared = repository(store, lightningService).prepareUnsignedClaim(
            "pubkyauth://signin?secret=new&x-bitkit-claim=watch-only-account-v1",
            "New service account",
        )

        assertNotEquals(active.id, prepared.account.id)
        assertEquals(2, prepared.account.accountIndex)
        assertEquals(TEST_XPUB_ALTERNATE, prepared.account.xpub)
        assertEquals(WatchOnlyAccountSetupState.PendingDelivery, prepared.account.setupState)
        assertFalse(prepared.account.isTrackingEnabled)
        verify(store).save(listOf(active, prepared.account))
        assertEquals(emptyList(), accounts.calls)
    }

    @Test
    fun `chosen active account is shared again without reserving an index`() = test {
        val active = account()
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(active))))
        whenever(store.load()).thenReturn(listOf(active))

        val prepared = repository(store, lightningService).prepareUnsignedClaim(
            "pubkyauth://signin?secret=again&x-bitkit-claim=watch-only-account-v1",
            "paykit server",
            reuseAccountId = active.id,
        )

        assertSame(active, prepared.account)
        assertEquals(WatchOnlyAccountClaimCodec.PAYLOAD_LENGTH, prepared.payload.size)
        verify(store, never()).reserveAccountIndex(any(), any())
        verify(store, never()).save(any())
    }

    @Test
    fun `unfinished setup for the request is resumed instead of a chosen account`() = test {
        val active = account()
        val pending = account().copy(
            id = "pending",
            accountIndex = 2,
            requestFingerprint = RESTORED_REQUEST_FINGERPRINT,
            setupState = WatchOnlyAccountSetupState.Authorizing,
        )
        val store = mock<WatchOnlyAccountStore>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(active, pending))))
        whenever(store.load()).thenReturn(listOf(active, pending))
        val sut = repository(store, mock<LightningService>())

        assertTrue(sut.hasIncompleteSetup(RESTORED_AUTH_URL))
        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "paykit server", reuseAccountId = active.id)

        assertEquals(pending.id, prepared.account.id)
        verify(store, never()).reserveAccountIndex(any(), any())
    }

    @Test
    fun `chosen account must be active on the current wallet`() = test {
        val pending = account().copy(setupState = WatchOnlyAccountSetupState.PendingDelivery)
        val otherWallet = account().copy(id = "other-wallet", walletIndex = 1)
        val store = mock<WatchOnlyAccountStore>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(pending, otherWallet))))
        whenever(store.load()).thenReturn(listOf(pending, otherWallet))
        val sut = repository(store, mock<LightningService>())

        listOf(pending.id, otherWallet.id, "missing").forEach { id ->
            assertFailsWith<WatchOnlyAccountError.AuthorizationAccountMissing> {
                sut.prepareUnsignedClaim("pubkyauth://signin?secret=again", "paykit server", reuseAccountId = id)
            }
        }
        verify(store, never()).reserveAccountIndex(any(), any())
    }

    @Test
    fun `authorization rejects an active account before tracking`() = test {
        val active = account()
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(active))))
        whenever(store.load()).thenReturn(listOf(active))

        assertFailsWith<WatchOnlyAccountError.AuthorizationAccountMissing> {
            repository(store, lightningService).beginAuthorization(active.id)
        }
        assertEquals(emptyList(), accounts.calls)
        verify(store, never()).update(any())
    }

    @Test
    fun `tracking a reused account fails when it is no longer active on this wallet`() = test {
        val authorizing = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.Authorizing)
        val otherWallet = account().copy(id = "other-wallet", walletIndex = 1)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(authorizing, otherWallet))))
        whenever(store.load()).thenReturn(listOf(authorizing, otherWallet))
        val sut = repository(store, lightningService)

        listOf(authorizing.id, otherWallet.id, "missing").forEach { id ->
            assertFailsWith<WatchOnlyAccountError.AuthorizationAccountMissing> { sut.trackReusedAccount(id) }
        }
        assertEquals(emptyList(), accounts.calls)
        verify(store, never()).save(any())
    }

    @Test
    fun `tracking a reused account loads it and saves it`() = test {
        val untracked = account().copy(isTrackingEnabled = false)
        var storedAccounts = listOf(untracked)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }

        repository(store, lightningService).trackReusedAccount(untracked.id)

        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(untracked.xpub, accounts.xpubs[ACCOUNT])
        verifyBlocking(accounts.wallet) {
            addAccount(ACCOUNT, untracked.xpub, WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt())
        }
        // Its addresses were not looked at yet
        verify(onchainStarter).scanSoon()
    }

    @Test
    fun `tracking an already tracked reused account loads it again`() = test {
        val tracked = account()
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(tracked))))
        whenever(store.load()).thenReturn(listOf(tracked))

        repository(store, lightningService).trackReusedAccount(tracked.id)

        assertEquals(tracked.xpub, accounts.xpubs[ACCOUNT])
        verify(store, never()).save(any())
    }

    @Test
    fun `current wallet accounts exclude records from other wallets`() = test {
        val currentWalletAccount = account().copy(walletIndex = 1)
        val otherWalletAccount = account().copy(id = "other-account", walletIndex = 0)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(
            flowOf(WatchOnlyAccountData(accounts = listOf(otherWalletAccount, currentWalletAccount))),
        )
        whenever(lightningService.currentWalletIndex).thenReturn(1)
        val sut = repository(store, lightningService)

        assertEquals(listOf(currentWalletAccount), sut.currentWalletAccounts.first())
        assertEquals(1, sut.currentWalletAccountCount.first())
    }

    @Test
    fun `authorization fails before tracking when the prepared account is missing`() = test {
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val sut = repository(store, lightningService)
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData()))
        whenever(store.load()).thenReturn(emptyList())

        assertFailsWith<WatchOnlyAccountError.AuthorizationAccountMissing> {
            sut.beginAuthorization("missing")
        }

        assertEquals(emptyList(), accounts.calls)
        verify(store, never()).update(any())
    }

    @Test
    fun `activation fails before persistence when the account is missing`() = test {
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData()))
        whenever(store.load()).thenReturn(emptyList())
        val sut = repository(store, lightningService)

        assertFailsWith<WatchOnlyAccountError.AuthorizationAccountMissing> {
            sut.markActive("missing")
        }

        verify(store, never()).markActive(any())
    }

    @Test
    fun `activation persistence completes after caller cancellation while waiting for lifecycle lock`() = test {
        val account = account().copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val coordinator = WatchOnlyAccountLifecycleCoordinator()
        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(account))))
        whenever(store.load()).thenReturn(listOf(account))
        val sut = repository(store, lightningService, coordinator)
        val lockHolder = launch {
            coordinator.withLock {
                lockAcquired.complete(Unit)
                releaseLock.await()
            }
        }
        lockAcquired.await()

        val activation = launch { sut.markActive(account.id) }
        runCurrent()
        activation.cancel()
        runCurrent()

        verify(store, never()).markActive(any())
        releaseLock.complete(Unit)
        lockHolder.join()
        activation.join()

        verify(store).markActive(account.id)
    }

    @Test
    fun `retry with reordered query reuses the pending account and xpub without tracking it`() = test {
        var storedAccounts = emptyList<WatchOnlyAccountRecord>()
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        whenever(store.reserveAccountIndex(any(), any())).thenReturn(1)
        whenever(xpubDeriver.derive(1)).thenReturn(TEST_XPUB)
        val sut = repository(store, lightningService)

        val first = sut.prepareUnsignedClaim(
            "pubkyauth://signin?relay=https%3A%2F%2Frelay.example&secret=same&" +
                "caps=%2Fpub%2Fpaykit%2Fv0%2Fbitkit%2Fserver%2F%3Arw&x-bitkit-claim=watch-only-account-v1",
            "Creator account",
        )
        val retry = sut.prepareUnsignedClaim(
            "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1&" +
                "caps=%2Fpub%2Fpaykit%2Fv0%2Fbitkit%2Fserver%2F%3Arw&secret=same&" +
                "relay=https%3A%2F%2Frelay.example",
            "Renamed account",
        )

        assertEquals(first.account.id, retry.account.id)
        assertEquals(first.account.accountIndex, retry.account.accountIndex)
        assertEquals(first.account.xpub, retry.account.xpub)
        assertEquals("Renamed account", retry.account.name)
        assertFalse(retry.account.isTrackingEnabled)
        verify(xpubDeriver, times(1)).derive(1)
        assertEquals(emptyList(), accounts.calls)
    }

    @Test
    fun `restored colliding request gets a fresh account index and xpub`() = test {
        val authorizingAccount = account().copy(
            accountIndex = 5,
            xpub = TEST_XPUB_ALTERNATE,
            requestFingerprint = "current-authorizing-request",
            setupState = WatchOnlyAccountSetupState.Authorizing,
        )
        val restoredRequestKey = "0:$RESTORED_REQUEST_FINGERPRINT"
        var storedData = WatchOnlyAccountData(
            accounts = listOf(authorizingAccount),
            highestAccountIndexByWallet = mapOf("0" to 5),
            pendingAccountIndexByRequest = mapOf(
                "0:${authorizingAccount.requestFingerprint}" to 5,
            ),
        ).restoreAccounts(
            accounts = emptyList(),
            allocationState = WatchOnlyAccountAllocationState(
                highestAccountIndexByWallet = mapOf("0" to 5),
                pendingAccountIndexByRequest = mapOf(restoredRequestKey to 5),
            ),
            serializeXpub = { ByteArray(78) },
        )
        assertFalse(restoredRequestKey in storedData.pendingAccountIndexByRequest)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(storedData))
        whenever(store.load()).thenAnswer { storedData.accounts }
        whenever(store.reserveAccountIndex(any(), any())).thenAnswer {
            val reservation = storedData.reserveAccountIndex(
                walletIndex = it.getArgument(0),
                requestFingerprint = it.getArgument(1),
            )
            storedData = reservation.data
            reservation.accountIndex
        }
        whenever(store.save(any())).thenAnswer {
            storedData = storedData.copy(accounts = it.getArgument(0))
            Unit
        }
        whenever(lightningService.currentWalletIndex).thenReturn(0)
        whenever(xpubDeriver.derive(6)).thenReturn(TEST_XPUB)
        val sut = repository(store, lightningService)

        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "Restored server")

        assertEquals(6, prepared.account.accountIndex)
        assertEquals(TEST_XPUB, prepared.account.xpub)
        assertNotEquals(authorizingAccount.xpub, prepared.account.xpub)
        assertEquals(6, storedData.pendingAccountIndexByRequest[restoredRequestKey])
        assertEquals(listOf(5, 6), storedData.accounts.map(WatchOnlyAccountRecord::accountIndex))
        verify(xpubDeriver).derive(6)
        verify(xpubDeriver, never()).derive(5)
    }

    @Test
    fun `older pending reservation cannot reuse a later active account index`() = test {
        val activeAccount = account().copy(
            accountIndex = 5,
            xpub = TEST_XPUB_ALTERNATE,
            requestFingerprint = RESTORED_REQUEST_FINGERPRINT,
            setupState = WatchOnlyAccountSetupState.Active,
        )
        val restoredRequestKey = "0:$RESTORED_REQUEST_FINGERPRINT"
        var storedData = WatchOnlyAccountData(
            accounts = listOf(activeAccount),
            highestAccountIndexByWallet = mapOf("0" to 5),
            pendingAccountIndexByRequest = mapOf(restoredRequestKey to 5),
        ).restoreAccounts(
            accounts = emptyList(),
            allocationState = WatchOnlyAccountAllocationState(
                highestAccountIndexByWallet = mapOf("0" to 5),
                pendingAccountIndexByRequest = mapOf(restoredRequestKey to 5),
            ),
            serializeXpub = { ByteArray(78) },
        )
        assertEquals(listOf(activeAccount), storedData.accountsPendingRemoval)
        assertFalse(restoredRequestKey in storedData.pendingAccountIndexByRequest)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(storedData))
        whenever(store.load()).thenAnswer { storedData.accounts }
        whenever(store.reserveAccountIndex(any(), any())).thenAnswer {
            val reservation = storedData.reserveAccountIndex(
                walletIndex = it.getArgument(0),
                requestFingerprint = it.getArgument(1),
            )
            storedData = reservation.data
            reservation.accountIndex
        }
        whenever(store.save(any())).thenAnswer {
            storedData = storedData.copy(accounts = it.getArgument(0))
            Unit
        }
        whenever(lightningService.currentWalletIndex).thenReturn(0)
        whenever(xpubDeriver.derive(6)).thenReturn(TEST_XPUB)
        val sut = repository(store, lightningService)

        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "Restored server")

        assertEquals(6, prepared.account.accountIndex)
        assertEquals(TEST_XPUB, prepared.account.xpub)
        assertNotEquals(activeAccount.xpub, prepared.account.xpub)
        assertEquals(6, storedData.pendingAccountIndexByRequest[restoredRequestKey])
        assertEquals(listOf(6), storedData.accounts.map(WatchOnlyAccountRecord::accountIndex))
        assertEquals(listOf(5), storedData.accountsPendingRemoval.map(WatchOnlyAccountRecord::accountIndex))
        verify(xpubDeriver).derive(6)
        verify(xpubDeriver, never()).derive(5)
    }

    @Test
    fun `failed authorization unloads the pending account`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        val sut = repository(store, lightningService)

        sut.beginAuthorization(account.id)
        sut.cancelAuthorization(account.id)

        assertFalse(storedAccounts.single().isTrackingEnabled)
        assertEquals(listOf("add 1", "remove 1"), accounts.calls)
    }

    @Test
    fun `retry failure keeps a delivered account authorizing and tracked`() = test {
        val account = account().copy(
            isTrackingEnabled = true,
            setupState = WatchOnlyAccountSetupState.Authorizing,
        )
        var storedAccounts = listOf(account)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.update(any())).thenAnswer {
            val transform = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            storedAccounts = transform(storedAccounts)
            Unit
        }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        accounts.loaded += ACCOUNT
        val sut = repository(store, lightningService)

        val preserveAuthorizingState = sut.beginAuthorization(account.id)
        sut.cancelAuthorization(account.id, preserveAuthorizingState)

        assertTrue(preserveAuthorizingState)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, storedAccounts.single().setupState)
        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(emptyList(), accounts.calls)
    }

    @Test
    fun `failed authorization keeps persisted state when unloading fails`() = test {
        val account = account().copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        var storedAccounts = listOf(account)
        val unloadError = IllegalStateException("unload failed")
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        accounts.loaded += ACCOUNT
        accounts.errors["remove 1"] = unloadError
        val sut = repository(store, lightningService)

        val error = runCatching { sut.cancelAuthorization(account.id) }.exceptionOrNull()

        assertSame(unloadError, error?.cause)
        assertEquals(account, storedAccounts.single())
        verify(store, never()).save(any())
    }

    @Test
    fun `failed authorization reloads the account when persistence fails`() = test {
        val account = account().copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        var storedAccounts = listOf(account)
        accounts.loaded += ACCOUNT
        val persistenceError = IllegalStateException("persistence failed")
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenThrow(persistenceError)
        val sut = repository(store, lightningService)

        val error = runCatching { sut.cancelAuthorization(account.id) }.exceptionOrNull()

        assertEquals(persistenceError.message, error?.message)
        assertTrue(ACCOUNT in accounts.loaded)
        assertEquals(account, storedAccounts.single())
        assertEquals(listOf("remove 1", "add 1"), accounts.calls)
    }

    @Test
    fun `an account that is loaded already is tracked without another load`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.update(any())).thenAnswer {
            val transform = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            storedAccounts = transform(storedAccounts)
            Unit
        }
        accounts.loaded += ACCOUNT
        val sut = repository(store, lightningService)

        sut.beginAuthorization(account.id)

        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, storedAccounts.single().setupState)
        assertEquals(emptyList(), accounts.calls)
    }

    @Test
    fun `beginning an authorization loads the account and waits for no scan`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.update(any())).thenAnswer {
            val transform = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            storedAccounts = transform(storedAccounts)
            Unit
        }
        val sut = repository(store, lightningService)

        sut.beginAuthorization(account.id)

        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, storedAccounts.single().setupState)
        assertEquals(listOf("add 1"), accounts.calls)
    }

    @Test
    fun `prepare and begin authorization complete while the on-chain wallet is closed`() = test {
        var storedAccounts = emptyList<WatchOnlyAccountRecord>()
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        whenever(store.update(any())).thenAnswer {
            val transform = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            storedAccounts = transform(storedAccounts)
            Unit
        }
        whenever(store.reserveAccountIndex(any(), any())).thenReturn(1)
        accounts.openIndex = null
        whenever(xpubDeriver.derive(1)).thenReturn(TEST_XPUB)
        val sut = repository(store, lightningService)

        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "Creator account")
        sut.beginAuthorization(prepared.account.id)

        val stored = storedAccounts.single()
        assertEquals(TEST_XPUB, stored.xpub)
        assertTrue(stored.isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, stored.setupState)
    }

    @Test
    fun `beginning an authorization does not wait for the busy LDK queue`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.update(any())).thenAnswer {
            val transform = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            storedAccounts = transform(storedAccounts)
            Unit
        }
        accounts.openIndex = null
        val sut = repository(store, lightningService)
        val buildRunning = CompletableDeferred<Unit>()
        val releaseBuild = CompletableDeferred<Unit>()
        val build = launch(Dispatchers.Default) {
            ServiceQueue.LDK.background {
                buildRunning.complete(Unit)
                runBlocking { releaseBuild.await() }
            }
        }

        val finishedWhileQueueBusy = withContext(Dispatchers.Default) {
            buildRunning.await()
            val authorization = async { sut.beginAuthorization(account.id) }
            val finished = withTimeoutOrNull(LDK_QUEUE_WAIT_BOUND_MS) { authorization.await() } != null
            releaseBuild.complete(Unit)
            authorization.await()
            finished
        }
        build.join()

        assertTrue(finishedWhileQueueBusy)
        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, storedAccounts.single().setupState)
    }

    @Test
    fun `a cancel while the wallet is closed resets the store for the next open`() = test {
        val account = account().copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        var storedAccounts = listOf(account)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        accounts.openIndex = null

        repository(store, lightningService).cancelAuthorization(account.id)

        assertFalse(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.PendingDelivery, storedAccounts.single().setupState)
    }

    @Test
    fun `new account is removed when address revelation fails and original error is preserved`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        val trackingError = IllegalStateException("address revelation failed")
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        accounts.errors["add 1"] = trackingError
        val sut = repository(store, lightningService)

        val error = runCatching { sut.beginAuthorization(account.id) }.exceptionOrNull()

        assertFalse(ACCOUNT in accounts.loaded)
        assertFalse(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.PendingDelivery, storedAccounts.single().setupState)
        assertSame(trackingError, error?.cause)
        assertEquals(listOf("add 1", "remove 1"), accounts.calls)
    }

    @Test
    fun `disable and re-enable unloads and restores the same account`() = test {
        val account = account()
        var storedAccounts = listOf(account)
        accounts.loaded += ACCOUNT
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        val sut = repository(store, lightningService)

        sut.setTrackingEnabled(account.id, enabled = false)

        assertFalse(storedAccounts.single().isTrackingEnabled)
        assertEquals(listOf("remove 1"), accounts.calls)

        sut.setTrackingEnabled(account.id, enabled = true)

        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(listOf("remove 1", "add 1"), accounts.calls)
    }

    private fun storeOf(
        vararg records: WatchOnlyAccountRecord,
        pendingRemoval: List<WatchOnlyAccountRecord> = emptyList(),
    ): WatchOnlyAccountStore = mock {
        on { data } doReturn flowOf(WatchOnlyAccountData(accounts = records.toList()))
        onBlocking { loadReconciliationState() } doReturn
            WatchOnlyAccountReconciliationState(records.toList(), pendingRemoval)
    }

    @Test
    fun `the reconciliation loads what is missing and unloads what a restore replaced, and nothing else`() = test {
        val missing = account().copy(id = "missing", accountIndex = 2)
        val untracked = account().copy(id = "untracked", accountIndex = 3, isTrackingEnabled = false)
        val otherWallet = account().copy(id = "other", accountIndex = 4, walletIndex = 1)
        val replaced = account().copy(id = "replaced", accountIndex = 5)
        val unknown = OnchainAccount(AddressType.P2WPKH, 9u)
        val main = OnchainAccount(AddressType.P2WPKH)
        accounts.loaded += listOf(main, ACCOUNT, OnchainAccount(AddressType.P2WPKH, 3u), unknown)
        accounts.loaded += OnchainAccount(AddressType.P2WPKH, 5u)
        val store = storeOf(account(), missing, untracked, otherWallet, pendingRemoval = listOf(replaced))
        val sut = repository(store, mock())

        assertTrue(sut.needsReconciliation())
        sut.reconcileWithWallet()

        assertEquals(listOf("remove 3", "remove 5", "add 2"), accounts.calls)
        assertEquals(setOf(main, ACCOUNT, unknown, OnchainAccount(AddressType.P2WPKH, 2u)), accounts.loaded)
        verifyBlocking(store) { completeReconciliation(0) }
    }

    @Test
    fun `nothing is owed when every tracked account is loaded, and nothing is known while the wallet is closed`() =
        test {
            accounts.loaded += ACCOUNT
            val sut = repository(storeOf(account()), mock())

            assertFalse(sut.needsReconciliation())

            accounts.loaded.clear()
            assertTrue(sut.needsReconciliation())

            accounts.openIndex = null
            assertFalse(sut.needsReconciliation())
            assertFailsWith<OnchainWalletNotOpen> { sut.reconcileWithWallet() }
            assertEquals(emptyList(), accounts.calls)
        }

    @Test
    fun `an account that fails does not keep the next from loading, and a wrong key is not tried again`() = test {
        val second = account().copy(id = "second", accountIndex = 2)
        val sut = repository(storeOf(account(), second), mock())

        accounts.errors["add 1"] = OnchainWalletException.AccountXpubMismatch()
        sut.reconcileWithWallet()
        assertEquals(setOf(OnchainAccount(AddressType.P2WPKH, 2u)), accounts.loaded)

        accounts.loaded.clear()
        val error = IllegalStateException("store busy")
        accounts.errors["add 1"] = error
        val thrown = assertFailsWith<IllegalStateException> { sut.reconcileWithWallet() }
        assertEquals(error.message, thrown.message)
        assertEquals(setOf(OnchainAccount(AddressType.P2WPKH, 2u)), accounts.loaded)
    }

    @Test
    fun `a replaced account is unloaded and forgotten also when another account does not load`() = test {
        val replaced = account().copy(id = "replaced", accountIndex = 5)
        accounts.loaded += OnchainAccount(AddressType.P2WPKH, 5u)
        accounts.errors["add 1"] = IllegalStateException("store busy")
        val store = storeOf(account(), pendingRemoval = listOf(replaced))
        val sut = repository(store, mock())

        assertFailsWith<IllegalStateException> { sut.reconcileWithWallet() }

        assertEquals(emptySet(), accounts.loaded.toSet())
        verifyBlocking(store) { completeReconciliation(0) }
    }

    @Test
    fun `the reconciliation waits for a change of the accounts and reads them after it`() = test {
        val coordinator = WatchOnlyAccountLifecycleCoordinator()
        var records = listOf(account())
        val store = mock<WatchOnlyAccountStore>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = records)))
        whenever(store.loadReconciliationState())
            .thenAnswer { WatchOnlyAccountReconciliationState(records, emptyList()) }
        val sut = repository(store, mock(), coordinator)
        val release = CompletableDeferred<Unit>()
        val change = launch {
            coordinator.withLock {
                release.await()
                records = listOf(account().copy(isTrackingEnabled = false))
            }
        }
        runCurrent()

        val reconciliation = launch { sut.reconcileWithWallet() }
        runCurrent()
        assertFalse(reconciliation.isCompleted)
        release.complete(Unit)
        change.join()
        reconciliation.join()

        assertEquals(emptyList(), accounts.calls)
    }

    private fun repository(
        store: WatchOnlyAccountStore,
        lightningService: LightningService,
        coordinator: WatchOnlyAccountLifecycleCoordinator = WatchOnlyAccountLifecycleCoordinator(),
    ): WatchOnlyAccountRepo {
        val xpubSerializer = mock<WatchOnlyAccountXpubSerializer>()
        whenever(xpubSerializer.serialize(any())).thenReturn(ByteArray(78))
        return WatchOnlyAccountRepo(
            testDispatcher,
            store,
            lightningService,
            coordinator,
            xpubSerializer,
            xpubDeriver,
            accounts.wallet,
            { onchainStarter },
        )
    }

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

    private companion object {
        val ACCOUNT = OnchainAccount(AddressType.P2WPKH, 1u)
        const val LDK_QUEUE_WAIT_BOUND_MS = 2_000L
        const val RESTORED_AUTH_URL =
            "pubkyauth://signin?relay=https%3A%2F%2Frelay.example&secret=backup&" +
                "caps=%2Fpub%2Fpaykit%2Fv0%2Fbitkit%2Fserver%2F%3Arw&x-bitkit-claim=watch-only-account-v1"
        const val RESTORED_REQUEST_FINGERPRINT = "vuq8iJuzlfl/Jp58+w7KMgk1BNhEA5PJumkZfUrZjoY="
        const val TEST_XPUB =
            "tpubDCgMbrEACV32r3jqiWn685NmYnqDkAcas1GBGh7XUVhxKFagQdpd2aY5kBMFqAFRa9NWPzCHma" +
                "BEsU7YJcyjX8M8sswT3e6wq4LKCep3YaP"
        const val TEST_XPUB_ALTERNATE =
            "tpubDCgMbrEACV32r3jqiWn685Ni6Z8vkPtVn73Pv5ZvyXkwh4iFbrpcrXXPvtJhiCvHvRvZY6dXU" +
                "gKt8aZEPpo4tRpHkNC7jR9B7JVZo8kFxCz"
    }
}
