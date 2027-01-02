package to.bitkit.repositories

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.lightningdevkit.ldknode.AddressType
import org.lightningdevkit.ldknode.Node
import org.lightningdevkit.ldknode.OnchainPayment
import org.lightningdevkit.ldknode.OnchainWalletAccount
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.async.ServiceQueue
import to.bitkit.data.WatchOnlyAccountAllocationState
import to.bitkit.data.WatchOnlyAccountData
import to.bitkit.data.WatchOnlyAccountStore
import to.bitkit.data.WatchOnlyAccountXpubSerializer
import to.bitkit.data.reserveAccountIndex
import to.bitkit.data.restoreAccounts
import to.bitkit.models.WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.models.WatchOnlyAccountShop
import to.bitkit.services.LightningService
import to.bitkit.services.WatchOnlyAccountLifecycleCoordinator
import to.bitkit.services.WatchOnlyAccountXpubDeriver
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WatchOnlyAccountRepoTest : BaseUnitTest() {
    private val xpubDeriver = mock<WatchOnlyAccountXpubDeriver>()

    @Test
    fun `explicit watch-only request allocates a new account instead of reusing an active account`() = test {
        val active = account()
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(active))))
        whenever(store.load()).thenReturn(listOf(active))
        whenever(store.reserveAccountIndex(any(), any())).thenReturn(2)
        whenever(lightningService.node).thenReturn(node)
        whenever(xpubDeriver.derive(2)).thenReturn(TEST_XPUB_ALTERNATE)

        val prepared = repository(store, lightningService).prepareUnsignedClaim(
            "pubkyauth://signin?secret=new&x-bitkit-claim=watch-only-account-v1",
            "New service account",
            SHOP,
        )

        assertNotEquals(active.id, prepared.account.id)
        assertEquals(2, prepared.account.accountIndex)
        assertEquals(TEST_XPUB_ALTERNATE, prepared.account.xpub)
        assertEquals(WatchOnlyAccountSetupState.PendingDelivery, prepared.account.setupState)
        assertFalse(prepared.account.isTrackingEnabled)
        verify(store).save(listOf(active, prepared.account))
        verify(node, never()).addOnchainWalletAccount(any(), any(), any())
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
            SHOP,
            reuseAccountId = active.id,
        )

        assertEquals(active, prepared.account)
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

        assertTrue(sut.hasIncompleteSetup(RESTORED_AUTH_URL, SHOP))
        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "paykit server", SHOP, reuseAccountId = active.id)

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
                sut.prepareUnsignedClaim("pubkyauth://signin?secret=again", "paykit server", SHOP, reuseAccountId = id)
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
        verify(lightningService, never()).node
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
        verify(lightningService, never()).node
        verify(store, never()).save(any())
    }

    @Test
    fun `tracking a reused account adds it to the node and saves it`() = test {
        val untracked = account().copy(isTrackingEnabled = false)
        var storedAccounts = listOf(untracked)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        whenever(lightningService.node).thenReturn(node)
        whenever(node.listOnchainWalletAccounts()).thenReturn(emptyList())
        whenever(node.onchainPayment()).thenReturn(mock<OnchainPayment>())

        repository(store, lightningService).trackReusedAccount(untracked.id)

        assertTrue(storedAccounts.single().isTrackingEnabled)
        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, untracked.xpub)
    }

    @Test
    fun `tracking an already tracked reused account adds it back to the node`() = test {
        val tracked = account()
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = listOf(tracked))))
        whenever(store.load()).thenReturn(listOf(tracked))
        whenever(lightningService.node).thenReturn(node)
        whenever(node.listOnchainWalletAccounts()).thenReturn(emptyList())
        whenever(node.onchainPayment()).thenReturn(mock<OnchainPayment>())

        repository(store, lightningService).trackReusedAccount(tracked.id)

        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, tracked.xpub)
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

        verify(lightningService, never()).node
        verify(store, never()).update(any())
    }

    @Test
    fun `a shared account takes the shop over from the account that had it right before it is sent`() = test {
        val stored = accountsOfShops()
        val sut = repository(stored.store, mock<LightningService>())
        val before = stored.shops()
        val taken = before + mapOf("had it" to null, "chosen" to SHOP)
        sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "paykit server", SHOP, reuseAccountId = "chosen")
        assertEquals(before, stored.shops())

        sut.shareWith(SHOP, "chosen") {
            assertEquals(taken, stored.shops())
            assertEquals(emptySet(), stored.delivered)
        }

        assertEquals(taken, stored.shops())
        assertEquals(setOf("chosen"), stored.delivered)
    }

    @Test
    fun `a sharing that fails or is canceled gives the accounts their earlier shops back`() = test {
        val stored = accountsOfShops()
        val sut = repository(stored.store, mock<LightningService>())
        val before = stored.shops()

        val failure = assertFailsWith<IllegalStateException> { sut.shareWith(SHOP, "chosen") { error("relay") } }
        assertEquals("relay", failure.message)
        assertEquals(before, stored.shops())
        assertEquals(emptySet(), stored.delivered)

        val sharing = launch { sut.shareWith(SHOP, "chosen") { awaitCancellation() } }
        runCurrent()
        assertEquals(SHOP, stored.shops()["chosen"])
        sharing.cancelAndJoin()
        assertEquals(before, stored.shops())
    }

    @Test
    fun `a new account keeps the shop of a sharing that failed, and the earlier one gets it back`() = test {
        val stored = StoredAccounts(
            sharedAccount("had it", accountIndex = 1, shop = SHOP),
            sharedAccount("new", accountIndex = 2, shop = null)
                .copy(setupState = WatchOnlyAccountSetupState.Authorizing),
        )

        assertFailsWith<IllegalStateException> {
            repository(stored.store, mock<LightningService>()).shareWith(SHOP, "new") { error("relay") }
        }

        assertEquals(mapOf("had it" to SHOP, "new" to SHOP), stored.shops())
    }

    @Test
    fun `an account of another wallet is refused before any shop changes`() = test {
        val stored = accountsOfShops()
        val sut = repository(stored.store, mock<LightningService>())

        for (id in listOf("other wallet", "missing")) {
            assertFailsWith<WatchOnlyAccountError.AuthorizationAccountMissing> {
                sut.shareWith(SHOP, id) { error("shared") }
            }
        }

        verify(stored.store, never()).update(any())
    }

    @Test
    fun `an account no shop got doesn't take the shop's next link`() = test {
        val unsent = sharedAccount("unsent", accountIndex = 2, shop = SHOP)
            .copy(setupState = WatchOnlyAccountSetupState.PendingDelivery)
        val stored = StoredAccounts(sharedAccount("active", accountIndex = 1, shop = SHOP), unsent)
        val sut = repository(stored.store, mock<LightningService>())

        assertFalse(sut.hasIncompleteSetup(RESTORED_AUTH_URL, SHOP))
        val prepared =
            sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "paykit server", SHOP, reuseAccountId = "active")
        assertEquals("active", prepared.account.id)
    }

    @Test
    fun `an unfinished setup goes on when its shop comes back with another link`() = test {
        val unfinished = sharedAccount("unfinished", accountIndex = 2, shop = SHOP)
            .copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        val stored = StoredAccounts(sharedAccount("active", accountIndex = 1, shop = null), unfinished)
        val sut = repository(stored.store, mock<LightningService>())
        val shops = listOf(SHOP, SHOP.copy(appId = "other shop"), SHOP.copy(sellerPubky = "another seller"), null)

        assertEquals(listOf(true, false, false, false), shops.map { sut.hasIncompleteSetup(RESTORED_AUTH_URL, it) })
        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "paykit server", SHOP)
        assertEquals("unfinished", prepared.account.id)
        verify(stored.store, never()).reserveAccountIndex(any(), any())
    }

    @Test
    fun `two shops and two sellers of one shop each get an account of their own`() = test {
        val stored = StoredAccounts()
        whenever(xpubDeriver.derive(any())).thenReturn(TEST_XPUB)
        val sut = repository(stored.store, mock<LightningService>())
        val shops = listOf(SHOP, SHOP.copy(appId = "other shop"), SHOP.copy(sellerPubky = "another seller"))

        shops.forEachIndexed { index, shop ->
            whenever(stored.store.reserveAccountIndex(any(), any())).thenReturn(index + 1)
            sut.prepareUnsignedClaim("pubkyauth://signin_grant?secret=$index", "paykit server", shop)
        }

        assertEquals(listOf(1, 2, 3), stored.accounts.map { it.accountIndex })
    }

    @Test
    fun `a joined shop finishes only the setup of its own account`() = test {
        val authorizing = WatchOnlyAccountSetupState.Authorizing
        val stored = StoredAccounts(
            sharedAccount("joined", accountIndex = 1, shop = SHOP).copy(setupState = authorizing),
            sharedAccount("other shop", accountIndex = 2, shop = SHOP.copy(appId = "08"))
                .copy(setupState = authorizing),
            sharedAccount("other seller", accountIndex = 3, shop = SHOP.copy(sellerPubky = "another seller"))
                .copy(setupState = authorizing),
            sharedAccount("reused", accountIndex = 4, shop = SHOP),
            sharedAccount("other wallet", accountIndex = 1, shop = SHOP)
                .copy(walletIndex = 1, setupState = authorizing),
            sharedAccount("not delivered", accountIndex = 5, shop = SHOP).copy(setupState = authorizing),
        )
        stored.delivered = stored.accounts.map { it.id }.toSet() - "not delivered"

        repository(stored.store, mock<LightningService>()).finishSetup(SHOP)

        verify(stored.store).markActive("joined")
        verify(stored.store, times(1)).markActive(any())
    }

    @Test
    fun `an earlier approval that ends late finishes neither a setup that runs nor another wallet's`() = test {
        val pending = WatchOnlyAccountSetupState.PendingDelivery
        val stored = StoredAccounts(
            sharedAccount("running", accountIndex = 1, shop = SHOP).copy(setupState = pending),
            sharedAccount("other wallet", accountIndex = 1, shop = SHOP)
                .copy(walletIndex = 1, setupState = WatchOnlyAccountSetupState.Authorizing),
        )
        stored.delivered = setOf("running", "other wallet")
        val node = mock<Node> { on { onchainPayment() } doReturn mock<OnchainPayment>() }
        val lightningService = mock<LightningService> { on { this.node } doReturn node }
        val sut = repository(stored.store, lightningService)

        sut.beginAuthorization("running")
        sut.finishSetup(SHOP)
        verify(stored.store, never()).markActive(any())

        // Its own approval ended: at once or, when that was cut short, by a later resume.
        sut.endSetup()
        sut.finishSetup(SHOP)
        verify(stored.store).markActive("running")
        verify(stored.store, times(1)).markActive(any())
    }

    @Test
    fun `an earlier approval that ends late finishes the account its shop got while that is shared again`() = test {
        val authorizing = WatchOnlyAccountSetupState.Authorizing
        val stored = StoredAccounts(
            sharedAccount("shared again", accountIndex = 1, shop = SHOP).copy(setupState = authorizing),
        )
        stored.delivered = setOf("shared again")
        val node = mock<Node> { on { onchainPayment() } doReturn mock<OnchainPayment>() }
        val lightningService = mock<LightningService> { on { this.node } doReturn node }
        val sut = repository(stored.store, lightningService)

        sut.beginAuthorization("shared again")
        sut.finishSetup(SHOP)

        verify(stored.store).markActive("shared again")
    }

    @Test
    fun `an earlier approval leaves the account that was set up for a newer link alone`() = test {
        val authorizing = WatchOnlyAccountSetupState.Authorizing
        val stored = StoredAccounts()
        val sut = repository(stored.store, mock<LightningService>())
        val newerLink = sut.requestFingerprint("pubkyauth://signin_grant?x-pubky-dispatch-request=b")
        stored.accounts = listOf(
            sharedAccount("earlier", accountIndex = 1, shop = SHOP).copy(setupState = authorizing),
            sharedAccount("newer", accountIndex = 2, shop = SHOP)
                .copy(setupState = authorizing, requestFingerprint = newerLink),
        )
        stored.delivered = setOf("earlier", "newer")

        sut.finishEarlierSetup(SHOP, setOf(newerLink))
        verify(stored.store).markActive("earlier")
        verify(stored.store, times(1)).markActive(any())

        sut.finishSetup(SHOP)
        verify(stored.store).markActive("newer")
    }

    @Test
    fun `a setup that was given up is finished by a later approval`() = test {
        val stored = StoredAccounts(
            sharedAccount("kept", accountIndex = 1, shop = SHOP)
                .copy(setupState = WatchOnlyAccountSetupState.Authorizing),
        )
        stored.delivered = setOf("kept")
        val node = mock<Node> { on { onchainPayment() } doReturn mock<OnchainPayment>() }
        val lightningService = mock<LightningService> { on { this.node } doReturn node }
        val sut = repository(stored.store, lightningService)

        sut.beginAuthorization("kept")
        sut.cancelAuthorization("kept", preserveAuthorizingState = true)
        sut.finishSetup(SHOP)

        verify(stored.store).markActive("kept")
    }

    @Test
    fun `activation persistence completes after caller cancellation while waiting for lifecycle lock`() = test {
        val account = sharedAccount("account-id", accountIndex = 1, shop = SHOP)
            .copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val coordinator = WatchOnlyAccountLifecycleCoordinator()
        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()
        whenever(store.data).thenReturn(
            flowOf(WatchOnlyAccountData(accounts = listOf(account), deliveredAccountIds = setOf(account.id))),
        )
        val sut = repository(store, lightningService, coordinator)
        val lockHolder = launch {
            coordinator.withLock {
                lockAcquired.complete(Unit)
                releaseLock.await()
            }
        }
        lockAcquired.await()

        val activation = launch { sut.finishSetup(SHOP) }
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
        val node = mock<Node>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        whenever(store.reserveAccountIndex(any(), any())).thenReturn(1)
        whenever(lightningService.node).thenReturn(node)
        whenever(xpubDeriver.derive(1)).thenReturn(TEST_XPUB)
        val sut = repository(store, lightningService)

        val first = sut.prepareUnsignedClaim(
            "pubkyauth://signin?relay=https%3A%2F%2Frelay.example&secret=same&" +
                "caps=%2Fpub%2Fpaykit%2Fv0%2Fbitkit%2Fserver%2F%3Arw&x-bitkit-claim=watch-only-account-v1",
            "Creator account",
            SHOP,
        )
        val retry = sut.prepareUnsignedClaim(
            "pubkyauth://signin?x-bitkit-claim=watch-only-account-v1&" +
                "caps=%2Fpub%2Fpaykit%2Fv0%2Fbitkit%2Fserver%2F%3Arw&secret=same&" +
                "relay=https%3A%2F%2Frelay.example",
            "Renamed account",
            SHOP,
        )

        assertEquals(first.account.id, retry.account.id)
        assertEquals(first.account.accountIndex, retry.account.accountIndex)
        assertEquals(first.account.xpub, retry.account.xpub)
        assertEquals("Renamed account", retry.account.name)
        assertFalse(retry.account.isTrackingEnabled)
        verify(xpubDeriver, times(1)).derive(1)
        verify(node, never()).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, TEST_XPUB)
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
        val node = mock<Node>()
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
        whenever(lightningService.node).thenReturn(node)
        whenever(xpubDeriver.derive(6)).thenReturn(TEST_XPUB)
        val sut = repository(store, lightningService)

        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "Restored server", SHOP)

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
        val node = mock<Node>()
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
        whenever(lightningService.node).thenReturn(node)
        whenever(xpubDeriver.derive(6)).thenReturn(TEST_XPUB)
        val sut = repository(store, lightningService)

        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "Restored server", SHOP)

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
        var isTracked = false
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        val onchainPayment = mock<OnchainPayment>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        whenever(lightningService.node).thenReturn(node)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(node.listOnchainWalletAccounts()).thenAnswer {
            if (isTracked) listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)) else emptyList()
        }
        doAnswer { isTracked = true }.whenever(
            node
        ).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        doAnswer { isTracked = false }.whenever(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
        val sut = repository(store, lightningService)

        sut.beginAuthorization(account.id)
        sut.cancelAuthorization(account.id)

        assertFalse(storedAccounts.single().isTrackingEnabled)
        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            1u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
        verify(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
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
        val node = mock<Node>()
        val onchainPayment = mock<OnchainPayment>()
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
        whenever(lightningService.node).thenReturn(node)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(node.listOnchainWalletAccounts()).thenReturn(
            listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)),
        )
        val sut = repository(store, lightningService)

        val preserveAuthorizingState = sut.beginAuthorization(account.id)
        sut.cancelAuthorization(account.id, preserveAuthorizingState)

        assertTrue(preserveAuthorizingState)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, storedAccounts.single().setupState)
        assertTrue(storedAccounts.single().isTrackingEnabled)
        verify(node, never()).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
    }

    @Test
    fun `failed authorization keeps persisted state when unloading fails`() = test {
        val account = account().copy(setupState = WatchOnlyAccountSetupState.Authorizing)
        var storedAccounts = listOf(account)
        val unloadError = IllegalStateException("unload failed")
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(lightningService.node).thenReturn(node)
        whenever(node.listOnchainWalletAccounts()).thenReturn(
            listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)),
        )
        doThrow(unloadError).whenever(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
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
        var isTracked = true
        val persistenceError = IllegalStateException("persistence failed")
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        val onchainPayment = mock<OnchainPayment>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenThrow(persistenceError)
        whenever(lightningService.node).thenReturn(node)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(node.listOnchainWalletAccounts()).thenAnswer {
            if (isTracked) listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)) else emptyList()
        }
        doAnswer { isTracked = false }.whenever(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
        doAnswer { isTracked = true }.whenever(node)
            .addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        val sut = repository(store, lightningService)

        val error = runCatching { sut.cancelAuthorization(account.id) }.exceptionOrNull()

        assertEquals(persistenceError.message, error?.message)
        assertTrue(isTracked)
        assertEquals(account, storedAccounts.single())
        verify(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            1u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
        verify(node, never()).syncWallets()
    }

    @Test
    fun `already tracked account still pre-reveals addresses without syncing`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        val onchainPayment = mock<OnchainPayment>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.update(any())).thenAnswer {
            val transform = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            storedAccounts = transform(storedAccounts)
            Unit
        }
        whenever(lightningService.node).thenReturn(node)
        whenever(node.listOnchainWalletAccounts()).thenReturn(
            listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u))
        )
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        val sut = repository(store, lightningService)

        sut.beginAuthorization(account.id)

        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, storedAccounts.single().setupState)
        verify(node, never()).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            1u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
        verify(node, never()).syncWallets()
    }

    @Test
    fun `new account can begin authorization while wallet sync is unavailable`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        val onchainPayment = mock<OnchainPayment>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.update(any())).thenAnswer {
            val transform = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)
            storedAccounts = transform(storedAccounts)
            Unit
        }
        whenever(lightningService.node).thenReturn(node)
        whenever(node.listOnchainWalletAccounts()).thenReturn(emptyList())
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(node.syncWallets()).thenThrow(IllegalStateException("wallet sync timed out"))
        val sut = repository(store, lightningService)

        sut.beginAuthorization(account.id)

        assertTrue(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, storedAccounts.single().setupState)
        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            1u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
        verify(node, never()).syncWallets()
        verify(node, never()).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
    }

    @Test
    fun `prepare and begin authorization complete without a node`() = test {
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
        whenever(lightningService.node).thenReturn(null)
        whenever(xpubDeriver.derive(1)).thenReturn(TEST_XPUB)
        val sut = repository(store, lightningService)

        val prepared = sut.prepareUnsignedClaim(RESTORED_AUTH_URL, "Creator account", SHOP)
        sut.beginAuthorization(prepared.account.id)

        val stored = storedAccounts.single()
        assertEquals(TEST_XPUB, stored.xpub)
        assertTrue(stored.isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.Authorizing, stored.setupState)
    }

    @Test
    fun `begin authorization without a node does not wait for the busy LDK queue`() = test {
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
        whenever(lightningService.node).thenReturn(null)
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
    fun `cancel without a node resets the store for the next node start`() = test {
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
        whenever(lightningService.node).thenReturn(null)

        repository(store, lightningService).cancelAuthorization(account.id)

        assertFalse(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.PendingDelivery, storedAccounts.single().setupState)
    }

    @Test
    fun `new account is removed when address revelation fails and original error is preserved`() = test {
        val account = account().copy(isTrackingEnabled = false, setupState = WatchOnlyAccountSetupState.PendingDelivery)
        var storedAccounts = listOf(account)
        var isTracked = false
        val trackingError = IllegalStateException("address revelation failed")
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        val onchainPayment = mock<OnchainPayment>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(lightningService.node).thenReturn(node)
        whenever(node.listOnchainWalletAccounts()).thenAnswer {
            if (isTracked) listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)) else emptyList()
        }
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        doAnswer { isTracked = true }.whenever(node)
            .addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        doAnswer { isTracked = false }.whenever(node)
            .removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
        doThrow(trackingError).whenever(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            1u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
        val sut = repository(store, lightningService)

        val error = runCatching { sut.beginAuthorization(account.id) }.exceptionOrNull()

        assertFalse(isTracked)
        assertFalse(storedAccounts.single().isTrackingEnabled)
        assertEquals(WatchOnlyAccountSetupState.PendingDelivery, storedAccounts.single().setupState)
        assertSame(trackingError, error?.cause)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            1u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
        verify(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
    }

    @Test
    fun `disable and re-enable unloads and restores the same account`() = test {
        val account = account()
        var storedAccounts = listOf(account)
        var isTracked = true
        val store = mock<WatchOnlyAccountStore>()
        val lightningService = mock<LightningService>()
        val node = mock<Node>()
        val onchainPayment = mock<OnchainPayment>()
        whenever(store.data).thenReturn(flowOf(WatchOnlyAccountData(accounts = storedAccounts)))
        whenever(store.load()).thenAnswer { storedAccounts }
        whenever(store.save(any())).thenAnswer {
            storedAccounts = it.getArgument(0)
            Unit
        }
        whenever(lightningService.node).thenReturn(node)
        whenever(node.onchainPayment()).thenReturn(onchainPayment)
        whenever(node.listOnchainWalletAccounts()).thenAnswer {
            if (isTracked) listOf(OnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)) else emptyList()
        }
        doAnswer { isTracked = false }.whenever(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)
        doAnswer { isTracked = true }.whenever(
            node
        ).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        val sut = repository(store, lightningService)

        sut.setTrackingEnabled(account.id, enabled = false)

        assertFalse(storedAccounts.single().isTrackingEnabled)
        verify(node).removeOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u)

        sut.setTrackingEnabled(account.id, enabled = true)

        assertTrue(storedAccounts.single().isTrackingEnabled)
        verify(node).addOnchainWalletAccount(AddressType.NATIVE_SEGWIT, 1u, account.xpub)
        verify(onchainPayment).revealReceiveAddressesToAccount(
            AddressType.NATIVE_SEGWIT,
            1u,
            WATCH_ONLY_ACCOUNT_HIGHEST_PRE_REVEALED_ADDRESS_INDEX.toUInt(),
        )
        verify(node, never()).syncWallets()
    }

    private fun repository(
        store: WatchOnlyAccountStore,
        lightningService: LightningService,
        coordinator: WatchOnlyAccountLifecycleCoordinator = WatchOnlyAccountLifecycleCoordinator(),
    ): WatchOnlyAccountRepo {
        val xpubSerializer = mock<WatchOnlyAccountXpubSerializer>()
        whenever(xpubSerializer.serialize(any())).thenReturn(ByteArray(78))
        return WatchOnlyAccountRepo(testDispatcher, store, lightningService, coordinator, xpubSerializer, xpubDeriver)
    }

    private fun sharedAccount(id: String, accountIndex: Int, shop: WatchOnlyAccountShop?) = account().copy(
        id = id,
        accountIndex = accountIndex,
        appId = shop?.appId,
        sellerPubky = shop?.sellerPubky,
    )

    /** A store that keeps what is saved to it. */
    private class StoredAccounts(vararg initial: WatchOnlyAccountRecord) {
        var accounts = initial.toList()
        var delivered = emptySet<String>()
        val store = mock<WatchOnlyAccountStore> {
            on { data } doAnswer { flowOf(WatchOnlyAccountData(accounts, deliveredAccountIds = delivered)) }
            onBlocking { load() } doAnswer { accounts }
            onBlocking { save(any()) } doAnswer { accounts = it.getArgument(0) }
            onBlocking { update(any()) } doAnswer {
                accounts = it.getArgument<(List<WatchOnlyAccountRecord>) -> List<WatchOnlyAccountRecord>>(0)(accounts)
            }
            onBlocking { markDelivered(any()) } doAnswer { delivered = delivered + it.getArgument<String>(0) }
        }

        fun shops() = accounts.associate { it.id to it.shop }
    }

    private fun accountsOfShops() = StoredAccounts(
        sharedAccount("had it", accountIndex = 1, shop = SHOP),
        sharedAccount("chosen", accountIndex = 2, shop = SHOP.copy(appId = "old shop")),
        sharedAccount("same shop, other seller", accountIndex = 3, shop = SHOP.copy(sellerPubky = "another seller")),
        sharedAccount("other wallet", accountIndex = 1, shop = SHOP).copy(walletIndex = 1),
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

    private companion object {
        val SHOP = WatchOnlyAccountShop(
            appId = "07".repeat(16),
            sellerPubky = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty",
        )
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
