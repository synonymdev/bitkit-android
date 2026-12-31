package to.bitkit.repositories

import app.cash.turbine.test
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.GetAddressResponse
import com.synonym.bitkitcore.GetAddressesResponse
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.OnChainInvoice
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.Scanner
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.SyncType
import org.lightningdevkit.ldknode.TransactionDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.mockingDetails
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.PrivatePaykitReservationData
import to.bitkit.data.PrivatePaykitReservationStore
import to.bitkit.data.PrivatePaykitStoredAssignmentData
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletChangeStillRunning
import to.bitkit.data.WalletResetRecovery
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.di.json
import to.bitkit.ext.nowTimestamp
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.ALL_ADDRESS_TYPE_STRINGS
import to.bitkit.models.BalanceState
import to.bitkit.models.CloseToSavings
import to.bitkit.models.LdkNodeEvent
import to.bitkit.models.Network
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaymentEvent
import to.bitkit.models.WalletScope
import to.bitkit.onchain.OnchainAddress
import to.bitkit.onchain.OnchainBalance
import to.bitkit.onchain.OnchainKeychain
import to.bitkit.onchain.OnchainReservedIndexesUnreadable
import to.bitkit.onchain.OnchainSendAllQuote
import to.bitkit.onchain.OnchainToldReceipt
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletPhase
import to.bitkit.onchain.OnchainWalletScanOwed
import to.bitkit.onchain.OnchainWalletService
import to.bitkit.security.WipeCoordinator
import to.bitkit.services.CoreService
import to.bitkit.services.OnchainService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleOnchainStarter
import to.bitkit.test.idleSparkRepo
import to.bitkit.test.readyOnchainReadiness
import to.bitkit.ui.screens.wallets.receive.ReceiveTab
import to.bitkit.ui.screens.wallets.receive.getInvoiceForTab
import to.bitkit.ui.screens.wallets.receive.getSavingsCopyText
import to.bitkit.ui.screens.wallets.receive.nearbyReceiveRequest
import to.bitkit.usecases.BalanceNotSteady
import to.bitkit.usecases.DeriveBalanceStateUseCase
import to.bitkit.usecases.SaveWalletSeedUseCase
import to.bitkit.usecases.WalletAlreadyExists
import to.bitkit.usecases.WipeIncomplete
import to.bitkit.usecases.WipeWalletUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.ServiceError
import java.io.IOException
import java.util.ArrayDeque
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class WalletRepoTest : BaseUnitTest() {
    private lateinit var sut: WalletRepo

    private val keychain = mock<Keychain>()
    private val onchainWallet = mock<OnchainWalletService>()
    private val onchainStarter = idleOnchainStarter()
    private val sparkRepo = idleSparkRepo()
    private val coreService = mock<CoreService>()
    private val settingsStore = mock<SettingsStore>()
    private val lightningRepo = mock<LightningRepo>()
    private val cacheStore = mock<CacheStore>()
    private val onchainReadiness = readyOnchainReadiness()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val deriveBalanceStateUseCase = mock<DeriveBalanceStateUseCase>()
    private val wipeWalletUseCase = mock<WipeWalletUseCase>()
    private val privatePaykitAddressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val transferRepo = mock<TransferRepo>()
    private val onchainService = mock<OnchainService>()
    private val activityRepo = mock<ActivityRepo>()
    private val hwWalletRepo = mock<HwWalletRepo>()
    private val backupRepo = mock<BackupRepo>()
    private val vssClients = VssClientCoordinator()
    private val connectionRecovery = connectionRecoveryFixture(settingsStore, vssClients = vssClients)
    private val profileRemovalStore = ProfileRemovalStore.inMemoryForTesting()
    private val sparkExitState = MutableStateFlow(SparkExitState())
    private val sparkExitRepo = mock<SparkExitRepo> { on { state } doReturn sparkExitState }
    private val wipeCoordinator = mock<WipeCoordinator>()

    /** What the updates of the cache made of it. Only [keepCache] lets the repository read more than the address. */
    private var cached = AppCacheData(onchainAddress = ADDRESS)

    companion object Fixtures {
        const val ACTIVITY_TAG = "testTag"
        const val ADDRESS = "bc1qTest"
        const val ADDRESS_NEW = "newAddress"
        const val INVOICE = "testInvoice"
        const val INVOICE_REPLACEMENT = "replacementInvoice"
        const val SATS = 1000uL
        val error = RuntimeException("Test Error")
        val channels = listOf(
            mock<ChannelDetails> {
                on { inboundCapacityMsat } doReturn 500_000u
                on { isChannelReady } doReturn true
                on { isUsable } doReturn true
            },
            mock<ChannelDetails> {
                on { inboundCapacityMsat } doReturn 500_000u
                on { isChannelReady } doReturn true
                on { isUsable } doReturn true
            }
        ).toImmutableList()
        val readyButNotUsableChannels = listOf(
            mock<ChannelDetails> {
                on { inboundCapacityMsat } doReturn 1_000_000u
                on { isChannelReady } doReturn true
                on { isUsable } doReturn false
            }
        ).toImmutableList()
        private val channelReady = LdkNodeEvent(
            Event.ChannelReady(
                channelId = "testChannelId",
                userChannelId = "testUserChannelId",
                counterpartyNodeId = null,
                fundingTxo = null,
            ),
        )
    }

    @Before
    fun setUp() = runBlocking {
        whenever(coreService.decode(INVOICE)).thenReturn(Scanner.Lightning(lightningInvoice(INVOICE)))
        whenever(coreService.decode(INVOICE_REPLACEMENT))
            .thenReturn(Scanner.Lightning(lightningInvoice(INVOICE_REPLACEMENT)))
        whenever(cacheStore.data).thenReturn(flow { emit(AppCacheData(onchainAddress = cached.onchainAddress)) })
        whenever { cacheStore.update(any()) }.thenAnswer {
            cached = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cached)
        }
        whenever { cacheStore.setOnchainAddress(any(), any()) }.thenAnswer {
            if (it.getArgument<() -> Boolean>(1)()) cached = cached.copy(onchainAddress = it.getArgument(0))
        }
        whenever { coreService.isAddressUsed(any()) }.thenReturn(false)
        // No address is handed out by itself, so that only the tests of that see the refresh it brings
        onchainReadiness.update { it.copy(isScanRunning = true) }
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever(backupRepo.restoreInProgress).thenReturn(MutableStateFlow(false))
        whenever(hwWalletRepo.wallets).thenReturn(MutableStateFlow(persistentListOf()))
        whenever(lightningRepo.nodeEventUpdates).thenReturn(MutableSharedFlow())
        whenever(lightningRepo.listSpendableOutputs()).thenReturn(Result.success(emptyList()))
        whenever(lightningRepo.calculateTotalFee(any(), any(), any(), any(), anyOrNull(), any()))
            .thenReturn(Result.success(SATS))
        whenever(lightningRepo.canReceive()).thenReturn(false)
        whenever { privatePaykitAddressReservationRepo.nextReusableReceiveAddress() }
            .thenReturn(Result.success(ADDRESS_NEW))
        whenever { privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(any()) }
            .thenReturn(false)
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever { settingsStore.update(any()) }.thenReturn(Unit)
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(BalanceState()))

        whenever(coreService.onchain).thenReturn(onchainService)
        whenever(preActivityMetadataRepo.addPreActivityMetadataTags(any(), any(), any()))
            .thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.removePreActivityMetadataTags(any(), any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.getPreActivityMetadata(any(), any())).thenReturn(Result.success(null))
        whenever(preActivityMetadataRepo.upsertPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any(), any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.resetPreActivityMetadataTags(any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.deletePreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever { lightningRepo.addressInfosForType(any(), any(), any(), any()) }
            .thenReturn(
                Result.success(
                    listOf(
                        OnchainAddress("bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh", 0u, OnchainKeychain.RECEIVE),
                    ),
                ),
            )
        sut = createSut()
    }

    private fun keepCache(data: AppCacheData = AppCacheData()) {
        cached = data
        whenever(cacheStore.data).thenReturn(flow { emit(cached) })
    }

    private fun realBalances(spark: SparkRepo) = DeriveBalanceStateUseCase(
        bgDispatcher = testDispatcher,
        lightningRepo = lightningRepo,
        transferRepo = transferRepo,
        settingsStore = settingsStore,
        hwWalletRepo = hwWalletRepo,
        sparkRepo = spark,
        sparkExitRepo = sparkExitRepo,
        cacheStore = cacheStore,
        onchainReadiness = onchainReadiness,
    )

    private fun createSut(
        dispatcher: CoroutineDispatcher = testDispatcher,
        reservationRepo: PrivatePaykitAddressReservationRepo = privatePaykitAddressReservationRepo,
        spark: SparkRepo = sparkRepo,
        balances: DeriveBalanceStateUseCase = deriveBalanceStateUseCase,
    ) = WalletRepo(
        bgDispatcher = dispatcher,
        keychain = keychain,
        coreService = coreService,
        settingsStore = settingsStore,
        lightningRepo = lightningRepo,
        cacheStore = cacheStore,
        preActivityMetadataRepo = preActivityMetadataRepo,
        deriveBalanceStateUseCase = balances,
        wipeWalletUseCase = wipeWalletUseCase,
        privatePaykitAddressReservationRepo = reservationRepo,
        transferRepo = transferRepo,
        activityRepo = activityRepo,
        hwWalletRepo = hwWalletRepo,
        connectionRecovery = connectionRecovery,
        wipeCoordinator = { wipeCoordinator },
        profileRemovalStore = profileRemovalStore,
        sparkRepo = spark,
        sparkExitRepo = sparkExitRepo,
        backupRepo = backupRepo,
        vssClients = vssClients,
        invoiceParser = { bolt11 -> "parsedHashOf$bolt11" },
        saveWalletSeed = SaveWalletSeedUseCase(keychain, onchainWallet, mock(), testDispatcher, cacheStore),
        onchainReadiness = onchainReadiness,
        onchainStarter = { onchainStarter },
    )

    @Test
    fun `the saved savings are not overwritten before the wallet synced once`() = test {
        val derived = BalanceState(nodeSpendingSats = 0uL, totalOnchainSats = 5uL, totalLightningSats = 9uL)
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(derived))
        onchainReadiness.update { it.copy(syncedOnce = false) }

        sut.syncBalances()

        // A wallet that was never here has no number to keep, and the one it found is not saved as if it were whole
        assertEquals(null, cached.balance)

        keepCache(AppCacheData(balance = BalanceState(totalOnchainSats = 77_000uL)))
        sut.syncBalances()
        assertEquals(derived.copy(totalOnchainSats = 77_000uL), cached.balance)

        onchainReadiness.update { it.copy(syncedOnce = true) }
        sut.syncBalances()
        assertEquals(derived, cached.balance)
    }

    @Test
    fun `savings are published and saved while the node still answers`() = test {
        val savings = BalanceState(totalOnchainSats = 5uL, nodeSpendingSats = 0uL)
        val whole = savings.copy(totalLightningSats = 9uL, nodeSpendingSats = 9uL)
        val node = mock<BalanceDetails>()
        val answer = CompletableDeferred<Unit>()
        whenever(lightningRepo.getNodeBalances()).doSuspendableAnswer {
            answer.await()
            node
        }
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), eq(null))).thenReturn(Result.success(savings))
        whenever(deriveBalanceStateUseCase.invoke(savings, node)).thenReturn(Result.success(whole))

        val sync = launch { sut.syncBalances() }
        testScheduler.runCurrent()
        try {
            assertEquals(savings, sut.balanceState.value)
            assertEquals(savings, cached.balance)
        } finally {
            answer.complete(Unit)
            sync.join()
        }

        assertEquals(whole, sut.balanceState.value)
        assertEquals(whole, cached.balance)
    }

    @Test
    fun `a refresh without a steady reading keeps the numbers and their time, and the next one shows its own`() = test {
        val shown = BalanceState(totalOnchainSats = 5uL, nodeSpendingSats = 0uL)
        val next = shown.copy(totalOnchainSats = 7uL)
        val first = Instant.fromEpochSeconds(100)
        val second = Instant.fromEpochSeconds(200)
        onchainReadiness.update { it.copy(lastSyncAt = first) }
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(shown))
        sut.syncBalances()

        onchainReadiness.update { it.copy(lastSyncAt = second) }
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull()))
            .thenReturn(Result.failure(BalanceNotSteady()))
        sut.syncBalances()
        assertEquals(shown, sut.balanceState.value)
        assertEquals(shown, cached.balance)
        assertEquals(first, sut.savingsSyncedAt.value)

        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(next))
        sut.syncBalances()
        assertEquals(next, sut.balanceState.value)
        assertEquals(second, sut.savingsSyncedAt.value)
    }

    @Test
    fun `the time of the savings names a sync only once its balance is out`() = test {
        val first = Instant.fromEpochSeconds(100)
        val second = Instant.fromEpochSeconds(200)
        onchainReadiness.update { it.copy(lastSyncAt = first) }
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull()))
            .thenReturn(Result.failure(IOException("unreadable")))
        sut.syncBalances()
        assertEquals(null, sut.savingsSyncedAt.value)

        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).doSuspendableAnswer {
            // A sync that ends while the balance is read can be missing in it
            onchainReadiness.update { it.copy(lastSyncAt = second) }
            Result.success(BalanceState(totalOnchainSats = 5uL))
        }
        sut.syncBalances()
        assertEquals(first, sut.savingsSyncedAt.value)

        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull()))
            .thenReturn(Result.success(BalanceState(totalOnchainSats = 5uL)))
        sut.syncBalances()
        assertEquals(second, sut.savingsSyncedAt.value)

        // A reading that began before the first sync, or before a later one, can end last
        listOf(null, first).forEach { older ->
            onchainReadiness.update { it.copy(lastSyncAt = older) }
            sut.syncBalances()
            assertEquals(second, sut.savingsSyncedAt.value)
        }
    }

    @Test
    fun `a guessed split of Spending is shown and not saved`() = test {
        val saved = BalanceState(totalOnchainSats = 1uL, totalLightningSats = 120_000uL, sparkBalanceSats = 7uL)
        keepCache(AppCacheData(balance = saved))
        val guess = BalanceState(totalOnchainSats = 2uL, totalLightningSats = 120_000uL, maxSendOnchainSats = 1uL)
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(guess))

        sut.syncBalances()

        assertEquals(guess, sut.balanceState.value)
        assertEquals(saved.copy(totalOnchainSats = 2uL, maxSendOnchainSats = 1uL), cached.balance)
    }

    @Test
    fun `lightning receive goes on while no address can be handed out`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val isError = mapOf(
            OnchainWalletScanOwed() to false,
            OnchainWalletNotOpen() to true,
            OnchainReservedIndexesUnreadable(IllegalStateException()) to true,
        )

        isError.forEach { (reason, isSavingsError) ->
            whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
                .thenReturn(Result.failure(reason))

            assertTrue(sut.refreshReceiveState().isSuccess, "$reason")

            val state = sut.walletState.value
            assertEquals("", state.onchainAddress)
            assertEquals(INVOICE, state.bolt11)
            assertFalse(state.hasReceiveInvoiceError)
            assertEquals(isSavingsError, state.hasOnchainAddressError, "$reason")
        }

        sut.setOnchainAddress(ADDRESS)
        assertFalse(sut.walletState.value.hasOnchainAddressError)
    }

    @Test
    fun `the address of the old type leaves the screen when the new type has none yet`() = test {
        sut.setOnchainAddress(ADDRESS)
        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.failure(OnchainWalletScanOwed()))

        assertTrue(sut.refreshReceiveAddressAfterTypeChange().isSuccess)

        assertEquals("", sut.walletState.value.onchainAddress)
    }

    @Test
    fun `incomplete wallet wipe rejects replacement seed before any write`() = test {
        val attempt = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(attempt, ProfileRemovalScope.WALLET_WIPE) {
            profileRemovalStore.begin(attempt)
        }
        val result = sut.restoreWallet("replacement-test-mnemonic", null)
        assertTrue(result.isFailure)
        verify(keychain, never()).saveString(eq(Keychain.Key.BIP39_MNEMONIC.name), any())
        assertEquals(attempt, profileRemovalStore.pendingAttempt())
    }

    private fun lightningInvoice(
        bolt11: String,
        isExpired: Boolean = false,
        amountSats: ULong = SATS,
        description: String = "test",
        timestampSeconds: ULong = nowTimestamp().epochSecond.toULong(),
    ) = LightningInvoice(
        bolt11 = bolt11,
        paymentHash = byteArrayOf(1, 2, 3),
        amountSatoshis = amountSats,
        timestampSeconds = timestampSeconds,
        expirySeconds = 86_400uL,
        isExpired = isExpired,
        description = description,
        networkType = NetworkType.REGTEST,
        payeeNodeId = null,
    )

    @Test
    fun `the balances are read once when the wallet can send from now on`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.CatchingUp) }
        sut = createSut()
        testScheduler.runCurrent()
        clearInvocations(deriveBalanceStateUseCase)
        sut.syncBalances()
        val readsOfOne = mockingDetails(deriveBalanceStateUseCase).invocations.size
        assertTrue(readsOfOne > 0)
        clearInvocations(deriveBalanceStateUseCase)

        // Something else about the wallet asks for nothing
        onchainReadiness.update { it.copy(syncedOnce = !it.syncedOnce) }
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase, never()).invoke(anyOrNull(), anyOrNull())

        onchainReadiness.update { it.copy(phase = OnchainWalletPhase.Ready) }
        testScheduler.runCurrent()
        assertEquals(readsOfOne, mockingDetails(deriveBalanceStateUseCase).invocations.size)
    }

    @Test
    fun `a wallet that opens before the saved address is loaded reveals no other one`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut = createSut()
        sut.loadFromCache()

        onchainReadiness.update { it.copy(isScanRunning = false) }
        testScheduler.runCurrent()

        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
        assertEquals(ADDRESS, sut.walletState.value.onchainAddress)
    }

    @Test
    fun `a wallet that opens with no address saved takes one`() = test {
        cached = AppCacheData()
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut = createSut()
        sut.loadFromCache()

        onchainReadiness.update { it.copy(isScanRunning = false) }
        testScheduler.runCurrent()

        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
    }

    /** Starts processes with no screen, one after the other, in each of which Spark and the wallet get ready. */
    private suspend fun TestScope.startColdProcesses(count: Int) {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        repeat(count) {
            val sparkState = MutableStateFlow(SparkState())
            onchainReadiness.update { it.copy(isScanRunning = true) }
            sut = createSut(spark = sparkRepoWith(sparkState))
            sparkState.update { it.copy(isReady = true) }
            onchainReadiness.update { it.copy(isScanRunning = false) }
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `processes with no screen leave the saved request with its tags alone`() = test {
        val saved = AppCacheData(
            onchainAddress = ADDRESS,
            bolt11 = INVOICE,
            bolt11PaymentHash = "010203",
            bip21 = "bitcoin:$ADDRESS?lightning=$INVOICE",
        )
        keepCache(saved)
        whenever(preActivityMetadataRepo.getPreActivityMetadata("010203", false))
            .thenReturn(Result.success(taggedMetadata("010203", "rent")))

        startColdProcesses(3)
        sut.refreshBip21IfShown().getOrThrow()

        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
        verify(preActivityMetadataRepo, never()).addPreActivityMetadata(any(), any())
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
        assertEquals(saved, cached.copy(balance = null))
    }

    @Test
    fun `processes with no screen take no address, and the first screen takes a single one`() = test {
        cached = AppCacheData()

        startColdProcesses(3)
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()

        sut.loadFromCache()
        testScheduler.runCurrent()

        verify(privatePaykitAddressReservationRepo, times(1)).nextReusableReceiveAddress()
        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
    }

    @Test
    fun `nothing is taken or written while the saved request cannot be read`() = test {
        whenever(cacheStore.data).thenReturn(flow { throw IOException("unreadable") })
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        sut = createSut()

        assertTrue(sut.refreshBip21().isFailure)
        assertTrue(sut.refreshReusableReceiveAddress().isFailure)
        assertTrue(sut.replaceReusableReceiveAddress().isFailure)
        assertTrue(sut.updateBip21Invoice(SATS, "note").isFailure)

        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
        verify(preActivityMetadataRepo, never()).addPreActivityMetadata(any(), any())
        assertEquals(AppCacheData(onchainAddress = ADDRESS), cached)
    }

    @Test
    fun `a refresh before the saved request is loaded carries its tags`() = test {
        whenever(preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false))
            .thenReturn(Result.success(taggedMetadata(ADDRESS, "rent")))

        sut.refreshBip21().getOrThrow()

        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo, atLeastOnce()).addPreActivityMetadata(metadata.capture(), any())
        assertTrue(metadata.allValues.all { it.paymentId == ADDRESS && it.tags == listOf("rent") })
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `a replacement keeps a saved address that could not be checked before`() = test {
        var canCheck = false
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever { privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(ADDRESS) }
            .doSuspendableAnswer { if (canCheck) false else throw AppError("node not started") }
        sut = createSut()
        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals("", sut.walletState.value.onchainAddress)

        assertTrue(sut.replaceReusableReceiveAddress().isFailure)
        assertEquals(ADDRESS, cached.onchainAddress)

        canCheck = true
        assertTrue(sut.replaceReusableReceiveAddress().isSuccess)

        assertEquals(ADDRESS, sut.walletState.value.onchainAddress)
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `spark becoming ready during a restore reveals no receive address`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isRestoreInProgress()).thenReturn(true)
        val sparkState = MutableStateFlow(SparkState())
        sut = createSut(spark = sparkRepoWith(sparkState))
        testScheduler.runCurrent()

        sparkState.update { it.copy(isReady = true) }
        testScheduler.runCurrent()

        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `spark becoming ready outside a restore refreshes the receive address`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        val sparkState = MutableStateFlow(SparkState())
        sut = createSut(spark = sparkRepoWith(sparkState))
        sut.loadFromCache()
        testScheduler.runCurrent()

        sparkState.update { it.copy(isReady = true) }
        testScheduler.runCurrent()

        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
    }

    @Test
    fun `a restore that completes after the node and spark started refreshes the receive invoice once`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        val restoring = MutableStateFlow(true)
        whenever(backupRepo.restoreInProgress).thenReturn(restoring)
        whenever(backupRepo.isRestoreInProgress()).thenAnswer { restoring.value }
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val spark = sparkRepoWith(MutableStateFlow(SparkState(isReady = true)))
        whenever(spark.canReceive()).thenReturn(true)
        sut = createSut(spark = spark)
        testScheduler.runCurrent()
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())

        restoring.value = false
        testScheduler.runCurrent()

        verify(lightningRepo, times(1)).createInvoice(anyOrNull(), any(), any(), any())
        assertEquals(INVOICE, sut.walletState.value.bolt11)
    }

    @Test
    fun `recovered wallet refreshes spending immediately and on subsequent Spark updates`() = test {
        var readable = false
        val mnemonic = Keychain.Key.BIP39_MNEMONIC.name
        whenever(keychain.exists(mnemonic)).thenAnswer {
            if (!readable) throw KeychainError.FailedToLoad(mnemonic)
            true
        }
        val sparkState = MutableStateFlow(SparkState())
        clearInvocations(deriveBalanceStateUseCase)
        sut = createSut(spark = sparkRepoWith(sparkState))
        sparkState.update { it.copy(balanceSats = 4_000uL) }
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase, never()).invoke(anyOrNull(), anyOrNull())

        readable = true
        sut.setWalletExistsState()
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase).invoke(anyOrNull(), anyOrNull())
        clearInvocations(deriveBalanceStateUseCase)

        sparkState.update { it.copy(balanceSats = 9_000uL) }
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase).invoke(anyOrNull(), anyOrNull())

        // Reset preserves wallet presence until the wipe refreshes it from the keychain.
        sut.resetState()
        whenever(keychain.exists(mnemonic)).thenReturn(false)
        sut.setWalletExistsState()
        testScheduler.runCurrent()
        assertFalse(sut.walletState.value.walletExists)
        clearInvocations(deriveBalanceStateUseCase)
        sparkState.update { it.copy(balanceSats = 10_000uL) }
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase, never()).invoke(anyOrNull(), anyOrNull())
    }

    @Test
    fun `a read spark balance that recovers to the shown one syncs balances`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        val sparkState = MutableStateFlow(SparkState(isReady = true, balanceSats = 0uL, keptBalanceSats = 9_000uL))
        sut = createSut(spark = sparkRepoWith(sparkState))
        testScheduler.runCurrent()
        clearInvocations(deriveBalanceStateUseCase)

        sparkState.update { it.copy(balanceSats = 9_000uL, keptBalanceSats = null) }
        testScheduler.runCurrent()

        verify(deriveBalanceStateUseCase).invoke(anyOrNull(), anyOrNull())
    }

    @Test
    fun `Spark balance changes update spending while the node is stopped`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        whenever(lightningRepo.getNodeBalances()).thenReturn(nodeWith20kSats())
        whenever(lightningRepo.getSavingsReading()).thenReturn(OnchainBalance(50_000uL, 0uL))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        val sparkState = MutableStateFlow(newSpark(99_865uL, 600uL))
        val spark = sparkRepoWith(sparkState)
        sut = createSut(spark = spark, balances = realBalances(spark))
        testScheduler.runCurrent()
        assertEquals(119_865uL, sut.balanceState.value.totalLightningSats)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        whenever(lightningRepo.getNodeBalances()).thenReturn(null)
        for (remaining in listOf(98_659uL, 97_653uL, 0uL)) {
            sparkState.update { it.copy(balanceSats = remaining, pendingDepositSats = 100uL) }
            testScheduler.runCurrent()

            assertEquals(20_000uL + remaining, sut.balanceState.value.totalLightningSats)
            assertEquals(50_000uL, sut.balanceState.value.totalOnchainSats)
            assertEquals(100uL, sut.balanceState.value.balanceInTransferToSpending)
            assertEquals(SparkFees.sendableSats(remaining), sut.balanceState.value.maxSendLightningSats)
            assertEquals(sut.balanceState.value, cached.balance)
        }
        sparkState.update { it.copy(keptBalanceSats = 97_653uL) }
        testScheduler.runCurrent()
        assertEquals(117_653uL, sut.balanceState.value.totalLightningSats)
        assertEquals(0uL, sut.balanceState.value.maxSendLightningSats)
    }

    @Test
    fun `Spark balance changes after a finished exit update spending while the node starts`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sparkExitState.value = SparkExitState(record = SparkExitFixtures.record(SparkExitRecord.Phase.Done))
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        whenever(lightningRepo.getNodeBalances()).thenReturn(nodeWith20kSats())
        whenever(lightningRepo.getSavingsReading()).thenReturn(OnchainBalance(50_000uL, 0uL))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        val sparkState = MutableStateFlow(newSpark(99_865uL, 600uL))
        val spark = sparkRepoWith(sparkState)
        sut = createSut(spark = spark, balances = realBalances(spark))
        testScheduler.runCurrent()
        assertEquals(119_865uL, sut.balanceState.value.totalLightningSats)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Starting)
        whenever(lightningRepo.getNodeBalances()).thenReturn(null)
        sparkState.update { it.copy(balanceSats = 50_000uL, pendingDepositSats = 100uL) }
        testScheduler.runCurrent()

        assertEquals(70_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(50_000uL, sut.balanceState.value.totalOnchainSats)
        assertEquals(100uL, sut.balanceState.value.balanceInTransferToSpending)
        assertEquals(SparkFees.sendableSats(50_000uL), sut.balanceState.value.maxSendLightningSats)
        assertEquals(sut.balanceState.value, cached.balance)

        val recovered = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
            on { isUsable } doReturn true
            on { nextOutboundHtlcLimitMsat } doReturn 55_000_000uL
        }
        whenever(lightningRepo.getChannels()).thenAnswer { nodeState.value.channels }
        whenever(lightningRepo.getSavingsReading()).doSuspendableAnswer {
            nodeState.value = LightningState(
                nodeLifecycleState = NodeLifecycleState.Running,
                channels = listOf(recovered).toImmutableList(),
            )
            sut.refreshMaxSendLightning()
            OnchainBalance(50_000uL, 0uL)
        }
        sparkState.update { it.copy(balanceSats = 40_000uL) }
        testScheduler.runCurrent()

        assertEquals(60_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(
            maxOf(listOf(recovered).totalNextOutboundHtlcLimitSats(), sparkState.value.sendableSats),
            sut.balanceState.value.maxSendLightningSats,
        )
    }

    @Test
    fun `the balance an earlier version saved follows Spark once Spark told its share`() = test {
        val known = BalanceState(
            totalOnchainSats = 50_000uL,
            totalLightningSats = 120_000uL,
            balanceInTransferToSpending = 3_000uL,
            sparkBalanceSats = 100_000uL,
            sparkPendingDepositSats = 1_000uL,
        )
        assertEquals(known, json.decodeFromString<BalanceState>(json.encodeToString(known)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        keepCache(AppCacheData(balance = known))
        val state = MutableStateFlow(SparkState(isSupported = true))
        val spark = sparkRepoWith(state)
        sut = createSut(spark = spark, balances = realBalances(spark))
        testScheduler.runCurrent()
        assertEquals(120_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(3_000uL, sut.balanceState.value.balanceInTransferToSpending)

        state.update { newSpark(0uL) }
        testScheduler.runCurrent()
        assertEquals(20_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(2_000uL, sut.balanceState.value.balanceInTransferToSpending)
        assertEquals(50_000uL, sut.balanceState.value.totalOnchainSats)
    }

    @Test
    fun `without a node the savings follow their own wallet and every other number stays`() = test {
        val known = BalanceState(
            totalOnchainSats = 50_000uL,
            maxSendOnchainSats = 40_000uL,
            totalLightningSats = 20_000uL,
            balanceInTransferToSavings = 3_000uL,
            balanceInTransferToSpending = 2_000uL,
            nodeSpendingSats = 20_000uL,
            nodePendingSats = 2_000uL,
            sparkSpendingSats = 0uL,
            sparkPendingDepositSats = 0uL,
            closesToSavings = listOf(CloseToSavings("channel", "sweep", 3_000uL)),
        )
        keepCache(AppCacheData(balance = known))
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        whenever(lightningRepo.getSavingsReading()).thenReturn(OnchainBalance(61_000uL, 61_000uL))
        whenever(lightningRepo.quoteMaxSend(anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), any()))
            .thenReturn(Result.success(OnchainSendAllQuote(1_000uL, 60_000uL, 0u, 0uL)))
        sut = createSut(balances = realBalances(sparkRepo))

        sut.syncBalances()
        val updated = known.copy(totalOnchainSats = 61_000uL, maxSendOnchainSats = 60_000uL)
        assertEquals(updated, sut.balanceState.value)
        assertEquals(updated, cached.balance)

        // Until the wallet's own number counts, the saved one is shown and not overwritten
        onchainReadiness.update { it.copy(syncedOnce = false) }
        whenever(lightningRepo.getSavingsReading()).thenReturn(OnchainBalance(5uL, 0uL))
        sut.syncBalances()
        assertEquals(61_000uL, sut.balanceState.value.totalOnchainSats)
        assertEquals(61_000uL, cached.balance?.totalOnchainSats)
    }

    @Test
    fun `cached wallet data loads during serialized balance reads`() = test {
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        whenever(lightningRepo.lightningState).thenReturn(node)
        val stored = AppCacheData(
            balance = BalanceState(totalOnchainSats = 50_000uL),
            onchainAddress = ADDRESS,
            bolt11 = INVOICE,
            bip21 = "bitcoin:$ADDRESS?lightning=$INVOICE",
        )
        keepCache(stored)
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fresh = BalanceState(nodeSpendingSats = 0uL, totalOnchainSats = 60_000uL)
        val latest = BalanceState(nodeSpendingSats = 0uL, totalOnchainSats = 70_000uL)
        var reads = 0
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).doSuspendableAnswer {
            if (reads++ == 0) {
                reading.complete(Unit)
                release.await()
                Result.success(fresh)
            } else {
                Result.success(latest)
            }
        }

        val sync = launch { sut.syncBalances() }
        reading.await()
        sut.loadFromCache()
        testScheduler.runCurrent()
        try {
            assertEquals(stored.balance, sut.balanceState.value)
            assertEquals(stored.onchainAddress, sut.walletState.value.onchainAddress)
            assertEquals(stored.bolt11, sut.walletState.value.bolt11)
            assertEquals(stored.bip21, sut.walletState.value.bip21)
            assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
            launch { sut.syncBalances() }
            testScheduler.runCurrent()
        } finally {
            release.complete(Unit)
            sync.join()
        }
        testScheduler.runCurrent()
        assertEquals(latest, sut.balanceState.value)
        assertEquals(latest, cached.balance)
    }

    @Test
    fun `balance writes and cache hydration cannot overtake a pending update`() = test {
        keepCache()
        val first = BalanceState(nodeSpendingSats = 0uL, totalLightningSats = 120_000uL)
        val latest = BalanceState(nodeSpendingSats = 0uL, totalLightningSats = 20_000uL)
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull()))
            .thenReturn(Result.success(first), Result.success(latest))
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            if (held.complete(Unit)) release.await()
            cached = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cached)
        }
        val older = launch { sut.syncBalances() }
        held.await()
        val newer = launch { sut.syncBalances() }
        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(null, cached.balance)
        release.complete(Unit)
        older.join()
        newer.join()
        testScheduler.runCurrent()

        assertEquals(latest, cached.balance)
        assertEquals(latest, sut.balanceState.value)
    }

    @Test
    fun `failed cache write keeps the latest visible balance during hydration`() = test {
        val latest = BalanceState(nodeSpendingSats = 0uL, totalLightningSats = 20_000uL)
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(latest))
        whenever(cacheStore.update(any())).doSuspendableAnswer { throw IOException("cache unavailable") }
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(balance = BalanceState(totalLightningSats = 120_000uL))),
        )

        sut.syncBalances()
        sut.loadFromCache()
        testScheduler.runCurrent()

        assertEquals(latest, sut.balanceState.value)
    }

    @Test
    fun `wallet retirement drains balance writes and leaves Spark observation available for the next wallet`() = test {
        val state = MutableStateFlow(SparkState(isReady = true, balanceSats = 50_000uL))
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        keepCache()
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(
            Result.success(BalanceState(totalLightningSats = 50_000uL)),
        )
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            if (held.complete(Unit)) release.await()
            cached = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cached)
        }
        sut = createSut(spark = sparkRepoWith(state))
        held.await()
        vssClients.withSuspendedClients(shutdown = {}) {
            sut.resetState()
            cached = AppCacheData()
        }
        release.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(BalanceState(), sut.balanceState.value)
        assertEquals(null, cached.balance)

        val next = BalanceState(
            nodeSpendingSats = 0uL,
            totalLightningSats = 10_000uL,
            maxSendLightningSats = SparkFees.sendableSats(10_000uL),
        )
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(next))
        state.update { it.copy(balanceSats = 10_000uL) }
        testScheduler.runCurrent()
        assertEquals(next, sut.balanceState.value)
        assertEquals(next, cached.balance)
    }

    @Test
    fun `balance publication preserves native limits and later channel refreshes`() = test {
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(node)
        keepCache()
        val fresh = BalanceState(nodeSpendingSats = 0uL, totalLightningSats = 20_000uL, maxSendLightningSats = 5_000uL)
        val published = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
            on { isUsable } doReturn true
            on { nextOutboundHtlcLimitMsat } doReturn 2_000_000uL
        }
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).doSuspendableAnswer {
            node.update { it.copy(channels = listOf(published).toImmutableList()) }
            Result.success(fresh)
        }
        sut.syncBalances()
        assertEquals(5_000uL, sut.balanceState.value.maxSendLightningSats)
        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(5_000uL, sut.balanceState.value.maxSendLightningSats)

        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            if (held.complete(Unit)) release.await()
            cached = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cached)
        }
        val sync = launch { sut.syncBalances() }
        held.await()
        val recovered = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
            on { isUsable } doReturn true
            on { nextOutboundHtlcLimitMsat } doReturn 7_000_000uL
        }
        node.update { it.copy(channels = listOf(recovered).toImmutableList()) }
        sut.refreshMaxSendLightning()
        assertEquals(7_000uL, sut.balanceState.value.maxSendLightningSats)
        release.complete(Unit)
        sync.join()
        assertEquals(7_000uL, sut.balanceState.value.maxSendLightningSats)
        assertEquals(20_000uL, sut.balanceState.value.totalLightningSats)
        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(7_000uL, sut.balanceState.value.maxSendLightningSats)
    }

    @Test
    fun `Spark readiness before cache hydration starts from the stored wallet totals`() = test {
        keepCache(
            AppCacheData(
                balance = BalanceState(
                    totalOnchainSats = 50_000uL,
                    totalLightningSats = 120_000uL,
                    sparkBalanceSats = 100_000uL,
                    sparkPendingDepositSats = 0uL,
                ),
            ),
        )
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        val spark = sparkRepoWith(MutableStateFlow(newSpark(5_000uL)))
        sut = createSut(spark = spark, balances = realBalances(spark))
        testScheduler.runCurrent()

        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(25_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(50_000uL, sut.balanceState.value.totalOnchainSats)
        assertEquals(SparkFees.sendableSats(5_000uL), sut.balanceState.value.maxSendLightningSats)
    }

    @Test
    fun `balance refresh can run inside a recovery startup session`() = test {
        val owner = connectionRecovery.captureOwner()
        connectionRecovery.withOperation(owner) {
            connectionRecovery.withStartup(owner) { sut.syncBalances() }
        }
        assertEquals(BalanceState().totalOnchainSats, cached.balance?.totalOnchainSats)
    }

    @Test
    fun `funding reaching a running exit syncs balances`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut.setWalletExistsState()
        sparkExitState.value = SparkExitState(record = SparkExitFixtures.record())
        testScheduler.runCurrent()
        clearInvocations(deriveBalanceStateUseCase)

        sparkExitState.update { it.copy(fundingSeenSats = 5_000uL) }
        testScheduler.runCurrent()

        verify(deriveBalanceStateUseCase).invoke(anyOrNull(), anyOrNull())
    }

    @Test
    fun `an exit write that leaves the balances alone syncs nothing`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut.setWalletExistsState()
        sparkExitState.value = SparkExitState(record = SparkExitFixtures.record())
        testScheduler.runCurrent()
        clearInvocations(deriveBalanceStateUseCase)

        sparkExitState.update { it.copy(tipHeight = 1_000u, lastError = "error") }
        testScheduler.runCurrent()

        verify(deriveBalanceStateUseCase, never()).invoke(anyOrNull(), anyOrNull())
    }

    private fun newSpark(balanceSats: ULong, pendingDepositSats: ULong = 0uL) = SparkState(
        isSupported = true,
        isReady = true,
        hasReadState = true,
        balanceSats = balanceSats,
        pendingDepositSats = pendingDepositSats,
    )

    private fun nodeWith20kSats() = BalanceDetails(
        totalOnchainBalanceSats = 0uL,
        spendableOnchainBalanceSats = 0uL,
        totalAnchorChannelsReserveSats = 0uL,
        totalLightningBalanceSats = 20_000uL,
        lightningBalances = emptyList(),
        pendingBalancesFromChannelClosures = emptyList(),
    )

    private fun sparkRepoWith(state: MutableStateFlow<SparkState>): SparkRepo = mock {
        on { this.state } doReturn state
        on { paymentEvents } doReturn MutableSharedFlow()
        onBlocking { madeInvoice(any(), any()) } doReturn false
    }

    @Test
    fun `concurrent cache loads keep receive pending until both complete`() = test {
        val firstSnapshot = CompletableDeferred<Unit>()
        val secondSnapshot = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        var reads = 0
        whenever(cacheStore.data).thenReturn(
            flow {
                if (reads++ == 0) {
                    firstSnapshot.complete(Unit)
                    releaseFirst.await()
                } else {
                    secondSnapshot.complete(Unit)
                    releaseSecond.await()
                }
                emit(AppCacheData(onchainAddress = ADDRESS))
            }
        )
        sut.loadFromCache()
        firstSnapshot.await()
        sut.loadFromCache()
        val pendingWithBothLoads = sut.walletState.value.isReceiveInvoiceUpdating
        releaseFirst.complete(Unit)
        secondSnapshot.await()
        val pendingAfterFirstLoad = sut.walletState.value.isReceiveInvoiceUpdating
        releaseSecond.complete(Unit)
        testScheduler.runCurrent()

        assertTrue(pendingWithBothLoads)
        assertTrue(pendingAfterFirstLoad)
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `cancelled cache hydration releases its pending ownership`() = test {
        whenever(cacheStore.data).thenReturn(flow<AppCacheData> { throw CancellationException("cancel hydration") })

        sut.loadFromCache()
        testScheduler.runCurrent()

        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `cache hydration never exposes a quarantined public Receive address`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS, bip21 = "bitcoin:$ADDRESS")))
        whenever(privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(ADDRESS)).thenReturn(true)
        sut.loadFromCache()
        testScheduler.runCurrent()

        assertEquals("", sut.walletState.value.onchainAddress)
        assertEquals("", sut.walletState.value.bip21)
        val update = argumentCaptor<(AppCacheData) -> AppCacheData>()
        verify(cacheStore).update(update.capture())
        assertEquals("", update.firstValue(AppCacheData(onchainAddress = ADDRESS)).onchainAddress)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `cached balance is immediate while starting node leaves Receive unvalidated`() = test {
        val cachedBalance = BalanceState(totalOnchainSats = 50_000uL)
        val address = "bcrt1qterdweva9vextackckt6pjy0mmuc54g87g6lsq"
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(balance = cachedBalance, onchainAddress = address, bip21 = "bitcoin:$address")),
        )
        val reservations = mock<PrivatePaykitReservationStore>()
        whenever(reservations.data).thenReturn(
            flowOf(
                PrivatePaykitReservationData(reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(1))),
            ),
        )
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        val lookupStarted = CompletableDeferred<Unit>()
        val startupFailed = CompletableDeferred<Unit>()
        val failure = AppError("node startup failed")
        whenever(lightningRepo.addressInfoForType(AddressType.P2WPKH, 1)).doSuspendableAnswer {
            lookupStarted.complete(Unit)
            startupFailed.await()
            Result.failure(failure)
        }
        val reservationRepo = PrivatePaykitAddressReservationRepo(
            testDispatcher,
            reservations,
            settingsStore,
            coreService,
            lightningRepo,
            cacheStore,
            keychain,
        )
        sut = createSut(reservationRepo = reservationRepo)

        sut.loadFromCache()
        lookupStarted.await()
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(cachedBalance, sut.balanceState.value)
        assertEquals("", sut.walletState.value.onchainAddress)
        assertEquals("", sut.walletState.value.bip21)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.ErrorStarting(failure))
        startupFailed.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(cachedBalance, sut.balanceState.value)
        assertEquals("", sut.walletState.value.onchainAddress)
        assertEquals("", sut.walletState.value.bip21)
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `receive refresh recovers saved ordinary address after node startup with public reservations`() = test {
        val address = "bcrt1q60d6qvf8lufpxpw6pvdnzsplxx4edspe04nyqz"
        val publicAddress = "bcrt1qqfq4x88n5y8ce2nd9qnu2t4ktp5rdvrr2sqv06"
        val cachedBalance = BalanceState(totalOnchainSats = 50_000uL)
        val cache = MutableStateFlow(
            AppCacheData(balance = cachedBalance, onchainAddress = address, bip21 = "bitcoin:$address"),
        )
        whenever(cacheStore.data).thenReturn(cache)
        whenever(cacheStore.update(any())).doSuspendableAnswer { invocation ->
            cache.value = invocation.getArgument<(AppCacheData) -> AppCacheData>(0)(cache.value)
        }
        whenever(cacheStore.setOnchainAddress(any(), any())).doSuspendableAnswer { invocation ->
            cache.value = cache.value.copy(onchainAddress = invocation.getArgument(0))
        }
        val reservations = mock<PrivatePaykitReservationStore>()
        whenever(reservations.data).thenReturn(
            flowOf(
                PrivatePaykitReservationData(
                    reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(1)),
                    publicAssignments = mapOf(
                        "profile" to PrivatePaykitStoredAssignmentData("nativeSegwit", 1, publicAddress),
                    ),
                ),
            ),
        )
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Stopped))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        whenever(lightningRepo.addressInfoForType(AddressType.P2WPKH, 1)).doSuspendableAnswer {
            if (nodeState.value.nodeLifecycleState.isRunning()) {
                Result.success(OnchainAddress(publicAddress, 1u, OnchainKeychain.RECEIVE))
            } else {
                Result.failure(NodeNotRunningError("addressInfoForType", nodeState.value.nodeLifecycleState))
            }
        }
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.newAddressInfoForType(eq(AddressType.P2WPKH), any()))
            .thenReturn(Result.success(OnchainAddress(ADDRESS_NEW, 2u, OnchainKeychain.RECEIVE)))
        whenever(coreService.isAddressUsed(address)).thenReturn(false)
        val reservationRepo = PrivatePaykitAddressReservationRepo(
            testDispatcher,
            reservations,
            settingsStore,
            coreService,
            lightningRepo,
            cacheStore,
            keychain,
        )
        sut = createSut(reservationRepo = reservationRepo)

        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(cachedBalance, sut.balanceState.value)
        assertEquals("", sut.walletState.value.onchainAddress)
        assertEquals("", sut.walletState.value.bip21)
        assertEquals(address, cache.value.onchainAddress)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        sut.refreshBip21().getOrThrow()

        assertEquals(address, sut.walletState.value.onchainAddress)
        assertEquals("bitcoin:$address", sut.walletState.value.bip21)
        assertEquals(address, cache.value.onchainAddress)
        verify(lightningRepo, never()).newAddressInfoForType(any(), any())
    }

    @Test
    fun `cached receive recovery validates availability and usage against current storage`() = test {
        val scenarios = listOf(
            "unavailable",
            "used",
            "lookup failure",
            "usage failure",
            "cleared",
            "replacement",
            "replacement during lookup",
        )
        for (scenario in scenarios) {
            val cache = MutableStateFlow(AppCacheData(onchainAddress = ADDRESS, bip21 = "bitcoin:$ADDRESS"))
            whenever(cacheStore.data).thenReturn(cache)
            whenever(cacheStore.update(any())).doSuspendableAnswer { invocation ->
                cache.value = invocation.getArgument<(AppCacheData) -> AppCacheData>(0)(cache.value)
            }
            whenever(cacheStore.setOnchainAddress(any(), any())).doSuspendableAnswer { invocation ->
                cache.value = cache.value.copy(onchainAddress = invocation.getArgument(0))
            }
            var checks = 0
            whenever(privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(any())).doSuspendableAnswer {
                if (checks++ == 0 || scenario == "lookup failure") throw AppError("address lookup unavailable")
                if (scenario == "replacement during lookup") {
                    cache.value = cache.value.copy(onchainAddress = "replacementAddress")
                }
                scenario == "unavailable"
            }
            whenever(coreService.isAddressUsed(any())).doSuspendableAnswer {
                if (scenario == "usage failure") throw AppError("address usage unavailable")
                scenario == "used"
            }
            var allocations = 0
            whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress()).doSuspendableAnswer {
                allocations++
                Result.success(ADDRESS_NEW)
            }
            sut = createSut()
            sut.loadFromCache()
            testScheduler.runCurrent()
            assertEquals("", sut.walletState.value.onchainAddress, scenario)
            when (scenario) {
                "cleared" -> cache.value = AppCacheData()
                "replacement" -> cache.value = AppCacheData(onchainAddress = "replacementAddress")
            }

            val result = runCatching { sut.refreshReusableReceiveAddress().getOrThrow() }
            val failed = scenario.endsWith("failure")
            val replacement = scenario.startsWith("replacement")
            val expectedAddress = when {
                // It passed the check that shows a saved address, and only whether it was used is not known
                scenario == "usage failure" -> ADDRESS
                failed -> ""
                replacement -> "replacementAddress"
                else -> ADDRESS_NEW
            }
            assertEquals(failed, result.isFailure, scenario)
            assertEquals(expectedAddress, sut.walletState.value.onchainAddress, scenario)
            val expectedBip21 = if (expectedAddress.isEmpty()) "" else "bitcoin:$expectedAddress"
            assertEquals(expectedBip21, sut.walletState.value.bip21, scenario)
            assertEquals(if (failed) ADDRESS else expectedAddress, cache.value.onchainAddress, scenario)
            assertEquals(if (failed || replacement) 0 else 1, allocations, scenario)
            assertFalse(sut.walletState.value.isReceiveInvoiceUpdating, scenario)
        }
    }

    @Test
    fun `settlement during cached receive recovery rotates before exposing the saved address`() = test {
        val cache = MutableStateFlow(AppCacheData(onchainAddress = ADDRESS, bip21 = "bitcoin:$ADDRESS"))
        whenever(cacheStore.data).thenReturn(cache)
        whenever(cacheStore.update(any())).doSuspendableAnswer { invocation ->
            cache.value = invocation.getArgument<(AppCacheData) -> AppCacheData>(0)(cache.value)
        }
        whenever(cacheStore.setOnchainAddress(any(), any())).doSuspendableAnswer { invocation ->
            cache.value = cache.value.copy(onchainAddress = invocation.getArgument(0))
        }
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        val validationStarted = CompletableDeferred<Unit>()
        val finishValidation = CompletableDeferred<Unit>()
        var checks = 0
        whenever(privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(ADDRESS)).doSuspendableAnswer {
            if (checks++ == 0) throw AppError("node not started")
            validationStarted.complete(Unit)
            finishValidation.await()
            false
        }
        whenever(coreService.isAddressUsed(ADDRESS)).thenReturn(false)
        sut = createSut()
        val states = mutableListOf<WalletState>()
        sut.walletState.onEach { states.add(it) }.launchIn(backgroundScope)
        sut.loadFromCache()
        testScheduler.runCurrent()
        val recovery = launch { sut.refreshReusableReceiveAddress().getOrThrow() }
        validationStarted.await()
        cache.value = cache.value.invalidateReceiveOnchainAddress()
        val settlement = launch {
            sut.replacePaidReceiveAddress(ADDRESS).getOrThrow()
        }
        testScheduler.runCurrent()
        finishValidation.complete(Unit)
        recovery.join()
        settlement.join()
        testScheduler.runCurrent()

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertEquals(ADDRESS_NEW, cache.value.onchainAddress)
        assertTrue(states.filter { it.onchainAddress == ADDRESS }.all { it.isReceiveInvoiceUpdating })
        assertFalse(
            states.any {
                getInvoiceForTab(
                    tab = ReceiveTab.SAVINGS,
                    bip21 = it.bip21,
                    bolt11 = it.bolt11,
                    canShowBolt11 = true,
                    onchainAddress = it.onchainAddress,
                    isReceiveInvoiceUpdating = it.isReceiveInvoiceUpdating,
                ).contains(ADDRESS)
            },
            "A settled address must never be available in Savings",
        )
        assertTrue(states.none { it.onchainAddress == ADDRESS })
        verify(cacheStore, never()).setOnchainAddress(eq(ADDRESS), any())
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `event sync waits for a fresh activity snapshot before publication`() = test {
        whenever(transferRepo.syncTransferStates()).thenReturn(Result.success(Unit))
        val staleSnapshot = CompletableDeferred<Unit>()
        val freshSnapshot = CompletableDeferred<Unit>()
        whenever(activityRepo.syncActivities(any())).doSuspendableAnswer {
            if (it.getArgument<Boolean>(0)) freshSnapshot.await() else staleSnapshot.await()
            Result.success(Unit)
        }
        val existingSync = backgroundScope.launch { activityRepo.syncActivities() }
        testScheduler.runCurrent()
        var publications = 0
        sut.debounceSyncByEvent { publications++ }
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()
        assertEquals(0, publications)

        staleSnapshot.complete(Unit)
        testScheduler.runCurrent()
        assertTrue(existingSync.isCompleted)
        assertEquals(0, publications)

        freshSnapshot.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(1, publications)
        verify(activityRepo).syncActivities(requireFresh = true)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `event sync releases publication only after successful activity persistence`() = test {
        whenever(transferRepo.syncTransferStates()).thenReturn(Result.success(Unit))
        for (success in listOf(false, true)) {
            val persistenceStarted = CompletableDeferred<Unit>()
            val finishPersistence = CompletableDeferred<Unit>()
            var persisted = false
            var publications = 0
            whenever(activityRepo.syncActivities(requireFresh = true)).doSuspendableAnswer {
                persistenceStarted.complete(Unit)
                finishPersistence.await()
                if (success) {
                    persisted = true
                    Result.success(Unit)
                } else {
                    Result.failure(AppError("activity persistence failed"))
                }
            }

            sut.debounceSyncByEvent {
                assertTrue(persisted)
                publications++
            }
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
            persistenceStarted.await()
            assertEquals(0, publications)
            finishPersistence.complete(Unit)
            testScheduler.runCurrent()

            assertEquals(if (success) 1 else 0, publications)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `coalesced event sync retains only the latest completion and cancellation never publishes`() = test {
        whenever(transferRepo.syncTransferStates()).thenReturn(Result.success(Unit))
        val finishPersistence = CompletableDeferred<Unit>()
        whenever(activityRepo.syncActivities(requireFresh = true)).doSuspendableAnswer {
            finishPersistence.await()
            Result.success(Unit)
        }
        val completed = mutableListOf<String>()
        sut.debounceSyncByEvent { completed += "superseded" }
        sut.debounceSyncByEvent { completed += "current" }
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()
        assertTrue(completed.isEmpty())
        finishPersistence.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(listOf("current"), completed)
        verify(activityRepo).syncActivities(requireFresh = true)

        sut.debounceSyncByEvent { completed += "cancelled" }
        sut.cancelSyncByEvent()
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()
        assertEquals(listOf("current"), completed)
        verify(activityRepo).syncActivities(requireFresh = true)
    }

    @Test
    fun `buffered unrelated event cannot delay hiding a matched settled invoice`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>(extraBufferCapacity = 64)
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut = createSut()
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        val releaseCheck = CompletableDeferred<Unit>()
        whenever(coreService.isAddressUsed(any())).doSuspendableAnswer {
            releaseCheck.await()
            false
        }
        val maintenance = launch { sut.refreshReusableReceiveAddress() }
        events.emit(NodeEventUpdate(PaymentEvent.Successful("payment", "hash", "preimage", 10uL)))
        events.emit(
            NodeEventUpdate(
                PaymentEvent.Received("received", "hash", 1000uL),
                settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
            ),
        )
        testScheduler.runCurrent()
        val pendingWhileMaintenanceSuspended = sut.walletState.value.isReceiveInvoiceUpdating
        releaseCheck.complete(Unit)
        maintenance.join()
        testScheduler.runCurrent()

        assertTrue(pendingWhileMaintenanceSuspended)
        assertEquals("", sut.walletState.value.bolt11)
    }

    @Test
    fun `failed channel refresh rejects expired and undecodable fallback invoices`() = test {
        for (decoderMode in 0..2) {
            val events = MutableSharedFlow<NodeEventUpdate>(extraBufferCapacity = 64)
            whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
            whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
            whenever(lightningRepo.getChannels()).thenReturn(channels)
            whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.failure(error))
            when (decoderMode) {
                0 -> whenever(coreService.decode(INVOICE))
                    .thenReturn(Scanner.Lightning(lightningInvoice(INVOICE, true)))
                1 -> whenever(coreService.decode(INVOICE)).thenThrow(error)
                else -> doReturn(Scanner.OnChain(OnChainInvoice(ADDRESS, 0u, null, null, emptyMap())))
                    .whenever(coreService).decode(INVOICE)
            }
            sut = createSut()
            sut.setOnchainAddress(ADDRESS)
            sut.setBolt11(INVOICE)

            events.emit(NodeEventUpdate(channelReady))
            testScheduler.runCurrent()

            assertTrue(sut.walletState.value.hasReceiveInvoiceError)
        }
    }

    @Test
    fun `late expired validation cannot hide or flag a newer ready request`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>(extraBufferCapacity = 64)
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.failure(error), Result.success(INVOICE_REPLACEMENT))
        val decodeStarted = CompletableDeferred<Unit>()
        val releaseDecode = CompletableDeferred<Unit>()
        var oldDecodeCalls = 0
        whenever(coreService.decode(INVOICE)).doSuspendableAnswer {
            if (oldDecodeCalls++ == 0) {
                decodeStarted.complete(Unit)
                releaseDecode.await()
            }
            Scanner.Lightning(lightningInvoice(INVOICE, true))
        }
        sut = createSut()
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        events.emit(NodeEventUpdate(channelReady))
        decodeStarted.await()
        val pendingDuringOldValidation = sut.walletState.value.isReceiveInvoiceUpdating

        sut.updateBip21Invoice(SATS / 2uL, "new request").getOrThrow()
        val replacementBeforeDecode = sut.walletState.value
        releaseDecode.complete(Unit)
        testScheduler.runCurrent()

        assertTrue(pendingDuringOldValidation)
        assertEquals(INVOICE_REPLACEMENT, replacementBeforeDecode.bolt11)
        assertFalse(replacementBeforeDecode.isReceiveInvoiceUpdating)
        assertFalse(replacementBeforeDecode.hasReceiveInvoiceError)
        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
        assertEquals(SATS / 2uL, sut.walletState.value.bip21AmountSats)
        assertEquals("new request", sut.walletState.value.bip21Description)
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
        assertFalse(sut.walletState.value.hasReceiveInvoiceError)
    }

    private class DeferredReceiveDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun runOldestFirst() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }

        fun runNewestFirst() {
            while (tasks.isNotEmpty()) tasks.removeLast().run()
        }
    }

    @Test
    fun `address usage failure keeps lightning receive and retry available`() = test {
        sut.loadFromCache()
        whenever(coreService.isAddressUsed(any())).thenThrow(error)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))

        assertTrue(sut.refreshReceiveState().isSuccess)
        assertEquals(ADDRESS, sut.walletState.value.onchainAddress)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertTrue(sut.retryReceiveInvoice().isSuccess)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertFalse(sut.walletState.value.hasReceiveInvoiceError)
        verify(lightningRepo, times(2)).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `address-only refresh does not mark the receive invoice as updating`() = test {
        sut.loadFromCache()
        sut.setBolt11(INVOICE)
        val releaseCheck = CompletableDeferred<Unit>()
        whenever(coreService.isAddressUsed(any())).doSuspendableAnswer {
            releaseCheck.await()
            false
        }
        val job = launch { sut.refreshReusableReceiveAddress() }
        val updatingWhileSuspended = sut.walletState.value.isReceiveInvoiceUpdating
        val invoiceWhileSuspended = sut.walletState.value.bolt11
        releaseCheck.complete(Unit)
        job.join()

        assertFalse(updatingWhileSuspended)
        assertEquals(INVOICE, invoiceWhileSuspended)
    }

    @Test
    fun `reserved address-only refresh does not mark the receive invoice as updating`() = test {
        sut.loadFromCache()
        sut.setBolt11(INVOICE)
        whenever { privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(ADDRESS) }.thenReturn(true)
        val releaseAddress = CompletableDeferred<Unit>()
        whenever { privatePaykitAddressReservationRepo.nextReusableReceiveAddress() }.doSuspendableAnswer {
            releaseAddress.await()
            Result.success(ADDRESS_NEW)
        }
        val job = launch { sut.refreshReusableReceiveAddressIfReserved() }
        val updatingWhileSuspended = sut.walletState.value.isReceiveInvoiceUpdating
        val invoiceWhileSuspended = sut.walletState.value.bolt11
        releaseAddress.complete(Unit)
        job.join()

        assertFalse(updatingWhileSuspended)
        assertEquals(INVOICE, invoiceWhileSuspended)
        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
    }

    @Test
    fun `bip21-only publication does not mark the receive invoice as updating`() = test {
        sut.loadFromCache()
        sut.setBolt11(INVOICE)
        val releaseCache = CompletableDeferred<Unit>()
        whenever(cacheStore.setBip21(any(), any())).doSuspendableAnswer { releaseCache.await() }
        val job = launch { sut.setBip21("bitcoin:$ADDRESS?lightning=$INVOICE") }
        val updatingWhileSuspended = sut.walletState.value.isReceiveInvoiceUpdating
        releaseCache.complete(Unit)
        job.join()

        assertFalse(updatingWhileSuspended)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
    }

    @Test
    fun `failed channel refresh retains the existing payable invoice without error`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.failure(error))
        sut = createSut()
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        val previousBip21 = sut.walletState.value.bip21

        events.emit(NodeEventUpdate(channelReady))

        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertEquals(previousBip21, sut.walletState.value.bip21)
        assertFalse(sut.walletState.value.hasReceiveInvoiceError)
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `failed channel refresh without an invoice still reports error`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.failure(error))
        sut = createSut()
        sut.setOnchainAddress(ADDRESS)

        events.emit(NodeEventUpdate(channelReady))

        assertTrue(sut.walletState.value.hasReceiveInvoiceError)
        assertEquals("", sut.walletState.value.bolt11)
    }

    @Test
    fun `address-only publication preserves another pending invoice update`() = test {
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        val releaseInvoice = CompletableDeferred<Unit>()
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            releaseInvoice.await()
            Result.success(INVOICE)
        }
        val invoiceJob = launch { sut.updateBip21Invoice(SATS, "latest") }
        val addressJob = launch { sut.setBip21("bitcoin:$ADDRESS") }
        val updatingWhileQueued = sut.walletState.value.isReceiveInvoiceUpdating
        releaseInvoice.complete(Unit)
        invoiceJob.join()
        addressJob.join()

        assertTrue(updatingWhileQueued)
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `address-only refresh preserves a failed edit error`() = test {
        sut.loadFromCache()
        sut.setBolt11(INVOICE)
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.failure(error))
        assertTrue(sut.updateBip21Invoice(SATS, "failed edit").isFailure)

        sut.refreshReusableReceiveAddress().getOrThrow()
        sut.setBip21(sut.walletState.value.bip21)

        assertTrue(sut.walletState.value.hasReceiveInvoiceError)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
    }

    @Test
    fun `failed channel refresh preserves a failed edit error over an older invoice`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.failure(error))
        sut = createSut()
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        assertTrue(sut.updateBip21Invoice(SATS, "failed edit").isFailure)

        events.emit(NodeEventUpdate(channelReady))

        assertTrue(sut.walletState.value.hasReceiveInvoiceError)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
    }

    @Test
    fun `irrelevant node events queued behind address maintenance keep invoice available`() = test {
        val received = PaymentEvent.Received("payment", "hash", 1000uL)
        val onchain = LdkNodeEvent(Event.OnchainTransactionReceived("txid", mock<TransactionDetails>()))
        val updates = listOf(
            NodeEventUpdate(PaymentEvent.Successful("payment", "hash", "preimage", 10uL)),
            NodeEventUpdate(LdkNodeEvent(Event.SyncCompleted(SyncType.ONCHAIN_WALLET, 100u))),
            NodeEventUpdate(received),
            NodeEventUpdate(received, settledReceiveInvoice = SettledReceiveInvoice(INVOICE_REPLACEMENT)),
            NodeEventUpdate(onchain),
        )
        val pendingStates = mutableListOf<Boolean>()
        for (update in updates) {
            val events = MutableSharedFlow<NodeEventUpdate>()
            whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
            whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
            sut = createSut()
            sut.setOnchainAddress(ADDRESS)
            sut.setBolt11(INVOICE)
            val expectedBip21 = sut.walletState.value.bip21
            val releaseCheck = CompletableDeferred<Unit>()
            whenever(coreService.isAddressUsed(any())).doSuspendableAnswer {
                releaseCheck.await()
                false
            }
            val maintenance = launch { sut.refreshReusableReceiveAddress() }
            val event = launch { events.emit(update) }
            testScheduler.runCurrent()
            pendingStates.add(sut.walletState.value.isReceiveInvoiceUpdating)
            val invoiceWhileQueued = sut.walletState.value.bolt11
            val bip21WhileQueued = sut.walletState.value.bip21
            releaseCheck.complete(Unit)
            maintenance.join()
            event.join()

            assertEquals(INVOICE, invoiceWhileQueued)
            assertEquals(expectedBip21, bip21WhileQueued)
        }
        assertFalse(pendingStates.any { it }, updates.zip(pendingStates).joinToString())
    }

    @Test
    fun `matched lightning settlement queued behind address maintenance stays pending`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        sut = createSut()
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        val releaseCheck = CompletableDeferred<Unit>()
        whenever(coreService.isAddressUsed(any())).doSuspendableAnswer {
            releaseCheck.await()
            false
        }
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.success(INVOICE_REPLACEMENT))
        val maintenance = launch { sut.refreshReusableReceiveAddress() }
        val settlement = launch {
            events.emit(
                NodeEventUpdate(
                    PaymentEvent.Received("payment", "hash", 1000uL),
                    settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
                ),
            )
        }
        testScheduler.runCurrent()
        val updatingWhileSettled = sut.walletState.value.isReceiveInvoiceUpdating
        val replacement = launch { sut.updateBip21Invoice(SATS, "latest") }
        releaseCheck.complete(Unit)
        maintenance.join()
        replacement.join()
        settlement.join()

        assertTrue(updatingWhileSettled)
        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.bip21.contains(INVOICE_REPLACEMENT))
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `onchain settlement address rotation keeps the spending invoice available`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut = createSut()
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        val releaseAddress = CompletableDeferred<Unit>()
        whenever { privatePaykitAddressReservationRepo.nextReusableReceiveAddress() }.doSuspendableAnswer {
            releaseAddress.await()
            Result.success(ADDRESS_NEW)
        }
        val event = launch {
            sut.replacePaidReceiveAddress(ADDRESS).getOrThrow()
        }
        testScheduler.runCurrent()
        val updatingDuringRotation = sut.walletState.value.isReceiveInvoiceUpdating
        val invoiceDuringRotation = sut.walletState.value.bolt11
        releaseAddress.complete(Unit)
        event.join()

        assertFalse(updatingDuringRotation)
        assertEquals(INVOICE, invoiceDuringRotation)
        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
    }

    @Test
    fun `latest receive invocation wins despite reversed background scheduling`() = test {
        val dispatcher = DeferredReceiveDispatcher()
        sut = createSut(dispatcher)
        dispatcher.runOldestFirst()
        sut.setOnchainAddress(ADDRESS)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer { invocation ->
            val amount = invocation.getArgument<ULong?>(0)
            Result.success(if (amount == SATS) INVOICE else INVOICE_REPLACEMENT)
        }
        val older = launch { sut.updateBip21Invoice(SATS, "older") }
        val newer = launch { sut.updateBip21Invoice(SATS / 2uL, "latest") }
        assertTrue(sut.walletState.value.isReceiveInvoiceUpdating)
        dispatcher.runNewestFirst()
        older.join()
        newer.join()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
        assertEquals(
            sut.buildBip21Url(ADDRESS, SATS / 2uL, "latest", INVOICE_REPLACEMENT),
            sut.walletState.value.bip21,
        )
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `retry must repeat the failed edited amount`() = test {
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.success(INVOICE), Result.failure(error), Result.success(INVOICE_REPLACEMENT))
        sut.updateBip21Invoice(SATS, "old invoice").getOrThrow()
        val editedAmount = SATS / 2uL
        assertTrue(sut.updateBip21Invoice(editedAmount, "old invoice").isFailure)
        assertTrue(sut.walletState.value.hasReceiveInvoiceError)

        sut.retryReceiveInvoice().getOrThrow()

        assertEquals(editedAmount, sut.walletState.value.bip21AmountSats)
        assertEquals("old invoice", sut.walletState.value.bip21Description)
        verify(lightningRepo, times(2)).createInvoice(eq(editedAmount), eq("old invoice"), any(), any())
    }

    @Test
    fun `pending invoice must not erase a newer typed note`() = test {
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        val releaseInvoice = CompletableDeferred<Unit>()
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            releaseInvoice.await()
            Result.success(INVOICE)
        }
        val older = launch { sut.updateBip21Invoice(SATS, "old request") }
        sut.setBip21Description("new text typed after reopening Edit")
        assertEquals("new text typed after reopening Edit", sut.walletState.value.bip21Description)
        releaseInvoice.complete(Unit)
        older.join()

        assertEquals("new text typed after reopening Edit", sut.walletState.value.bip21Description)
    }

    @Test
    fun `retry must recover a failed initial address prerequisite`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.failure(error), Result.success(ADDRESS_NEW))
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.success(INVOICE))
        assertTrue(sut.refreshReceiveState().isFailure)
        assertTrue(sut.walletState.value.hasReceiveInvoiceError)

        sut.retryReceiveInvoice().getOrThrow()

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertTrue(sut.walletState.value.bip21.startsWith("bitcoin:$ADDRESS_NEW"))
    }

    @Test
    fun `walletExists should return true when mnemonic exists in keychain`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)

        val result = sut.walletExists()

        assertTrue(result)
    }

    @Test
    fun `walletExists should return false when mnemonic does not exist in keychain`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(false)

        val result = sut.walletExists()

        assertFalse(result)
    }

    @Test
    fun `walletState starts without a wallet behind the wipe gate when the keychain cannot be read`() = test {
        val error = KeychainError.FailedToLoad(Keychain.Key.BIP39_MNEMONIC.name)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer { throw error }

        sut = createSut()

        assertFalse(sut.walletState.value.walletExists)
        verify(wipeCoordinator).block(error)
    }

    @Test
    fun `walletExists relies on exists and does not touch load paths`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)

        val result = sut.walletExists()

        assertTrue(result)
        verify(keychain, never()).loadString(Keychain.Key.BIP39_MNEMONIC.name)
        verify(keychain, never()).load(Keychain.Key.BIP39_MNEMONIC.name)
    }

    @Test
    fun `setWalletExistsState should update walletState with current existence status`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)

        sut.setWalletExistsState()

        sut.walletState.test {
            val state = awaitItem()
            assertTrue(state.walletExists)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `createWallet notes the new wallet as free of legacy routing data once it is created`() = test {
        whenever(keychain.saveString(any(), any())).thenReturn(Unit)
        whenever(onchainService.generateMnemonic()).thenReturn("new mnemonic")

        val result = sut.createWallet(null)

        assertTrue(result.isSuccess)
        val inOrder = inOrder(keychain, lightningRepo)
        inOrder.verify(keychain).saveString(Keychain.Key.BIP39_MNEMONIC.name, "new mnemonic")
        inOrder.verify(lightningRepo).markLegacyRoutingDataCleared(0)
    }

    @Test
    fun `createWallet does not note a wallet it failed to create`() = test {
        whenever(keychain.saveString(any(), any())).thenThrow(IllegalStateException("keychain locked"))
        whenever(onchainService.generateMnemonic()).thenReturn("new mnemonic")

        val result = sut.createWallet(null)

        assertTrue(result.isFailure)
        verify(lightningRepo, never()).markLegacyRoutingDataCleared(any())
    }

    @Test
    fun `restoreWallet should save provided mnemonic and passphrase to keychain`() = test {
        val mnemonic = "restore mnemonic"
        val passphrase = "restore passphrase"
        whenever(keychain.saveString(any(), any())).thenReturn(Unit)

        val result = sut.restoreWallet(mnemonic, passphrase)

        assertTrue(result.isSuccess)
        verify(keychain).saveString(Keychain.Key.BIP39_MNEMONIC.name, mnemonic)
        verify(keychain).saveString(Keychain.Key.BIP39_PASSPHRASE.name, passphrase)
    }

    @Test
    fun `no wallet is created or restored over a stored seed, and nothing of it is touched`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(onchainService.generateMnemonic()).thenReturn("new mnemonic")

        assertIs<WalletAlreadyExists>(sut.createWallet("passphrase").exceptionOrNull())
        assertIs<WalletAlreadyExists>(sut.restoreWallet("restore mnemonic", null).exceptionOrNull())
        assertIs<WalletAlreadyExists>(sut.checkNoWalletStored().exceptionOrNull())

        verify(keychain, never()).saveString(any(), any())
        verify(keychain, never()).delete(any())
        verify(lightningRepo, never()).setRecoveryMode(any())
        verify(settingsStore, never()).update(any())
        verifyNoInteractions(onchainWallet)
    }

    @Test
    fun `a balance and an address of another wallet are gone once a wallet is created`() = test {
        whenever(onchainService.generateMnemonic()).thenReturn("new mnemonic")
        sut.setOnchainAddress(ADDRESS)

        assertTrue(sut.createWallet(null).isSuccess)

        assertEquals("", sut.walletState.value.onchainAddress)
        assertEquals(BalanceState(), sut.balanceState.value)
        verify(onchainWallet).stopForSeed()
        verify(onchainWallet, never()).wipeForSeed(any(), any())
    }

    @Test
    fun `a wallet is created although its first open does not end`() = test {
        whenever(onchainService.generateMnemonic()).thenReturn("new mnemonic")
        whenever(onchainStarter.ensureOpen()).doSuspendableAnswer { awaitCancellation() }

        assertTrue(sut.createWallet(null).isSuccess)

        verify(keychain).saveString(Keychain.Key.BIP39_MNEMONIC.name, "new mnemonic")
    }

    @Test
    fun `restoreWallet should work without passphrase`() = test {
        val mnemonic = "restore mnemonic"
        whenever(keychain.saveString(any(), any())).thenReturn(Unit)

        val result = sut.restoreWallet(mnemonic, null)

        assertTrue(result.isSuccess)
        verify(keychain).saveString(Keychain.Key.BIP39_MNEMONIC.name, mnemonic)
        verify(onchainWallet).wipeForSeed(0, isRestored = true)
    }

    @Test
    fun `an app that dies around the seed of a restore never has the seed without its address types`() = test {
        val seedKey = Keychain.Key.BIP39_MNEMONIC.name
        var settings = SettingsData()
        var seed: String? = null
        var diesBefore = "settings"
        whenever(keychain.exists(seedKey)).thenAnswer { seed != null }
        whenever { settingsStore.update(any()) }.thenAnswer {
            if (diesBefore == "settings") error("died")
            settings = it.getArgument<(SettingsData) -> SettingsData>(0)(settings)
        }
        whenever { keychain.saveString(eq(seedKey), any()) }.thenAnswer {
            if (diesBefore == "seed") error("died")
            seed = it.getArgument(1)
            Unit
        }

        listOf("settings", "seed").forEach {
            diesBefore = it
            assertTrue(sut.restoreWallet("words", null).isFailure)
            assertEquals(null, seed, it)
        }
        assertEquals(ALL_ADDRESS_TYPE_STRINGS, settings.addressTypesToMonitor)

        // The next try is not refused
        diesBefore = "nothing"
        assertTrue(sut.restoreWallet("words", null).isSuccess)
        assertEquals("words", seed)
    }

    @Test
    fun `a wallet created after a restore that got no turn has native segwit only`() = test {
        whenever(onchainService.generateMnemonic()).thenReturn("new mnemonic")
        whenever(onchainWallet.wipeForSeed(0, isRestored = true)).thenAnswer { throw WalletChangeStillRunning() }
        var settings = SettingsData()
        whenever { settingsStore.update(any()) }.thenAnswer {
            settings = it.getArgument<(SettingsData) -> SettingsData>(0)(settings)
        }

        assertIs<WalletChangeStillRunning>(sut.restoreWallet("words", null).exceptionOrNull())
        verify(keychain, never()).saveString(any(), any())
        assertTrue(sut.createWallet(null).isSuccess)

        assertEquals(listOf("nativeSegwit"), settings.addressTypesToMonitor)
        assertEquals("nativeSegwit", settings.selectedAddressType)
    }

    @Test
    fun `restoreWallet should monitor all address types for restore`() = test {
        val mnemonic = "restore mnemonic"
        whenever(keychain.saveString(any(), any())).thenReturn(Unit)
        var capturedSettings: SettingsData? = null
        whenever { settingsStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            capturedSettings = transform(SettingsData())
        }

        val result = sut.restoreWallet(mnemonic, null)

        assertTrue(result.isSuccess)
        assertEquals("nativeSegwit", capturedSettings?.selectedAddressType)
        assertEquals(
            listOf("legacy", "nestedSegwit", "nativeSegwit", "taproot"),
            capturedSettings?.addressTypesToMonitor,
        )
    }

    @Test
    fun `refreshBip21 should generate new address when current is empty`() = test {
        cached = AppCacheData()

        val result = sut.refreshBip21()

        assertTrue(result.isSuccess)
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
    }

    @Test
    fun `refreshBip21 should generate new address when current has transactions`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(coreService.isAddressUsed(any())).thenReturn(true)

        val result = sut.refreshBip21()

        assertTrue(result.isSuccess)
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
    }

    @Test
    fun `refreshBip21 on node start keeps the unexpired spark invoice already shown`() = test {
        givenSparkInvoiceShownBeforeNodeStart()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())

        sut.refreshBip21().getOrThrow()

        assertEquals(INVOICE, sut.walletState.value.bolt11)
        verify(lightningRepo, times(1)).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `refreshBip21 keeps the spark invoice while the node's inbound can't take its amount`() = test {
        val amountSats = 5_000uL
        whenever(coreService.decode(INVOICE))
            .thenReturn(Scanner.Lightning(lightningInvoice(INVOICE, amountSats = amountSats)))
        givenSparkInvoiceShownBeforeNodeStart(amountSats)

        sut.refreshBip21().getOrThrow()

        assertEquals(INVOICE, sut.walletState.value.bolt11)
    }

    @Test
    fun `refreshBip21 replaces the spark invoice once the node's channels can take it`() = test {
        givenSparkInvoiceShownBeforeNodeStart()
        val roomyChannel = mock<ChannelDetails> {
            on { inboundCapacityMsat } doReturn 10_000_000u
            on { isChannelReady } doReturn true
            on { isUsable } doReturn true
        }
        whenever(lightningRepo.getChannels()).thenReturn(listOf(roomyChannel))

        sut.refreshBip21().getOrThrow()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
    }

    @Test
    fun `refreshBip21 replaces an expired spark invoice`() = test {
        givenSparkInvoiceShownBeforeNodeStart()
        whenever(coreService.decode(INVOICE)).thenReturn(Scanner.Lightning(lightningInvoice(INVOICE, isExpired = true)))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())

        sut.refreshBip21().getOrThrow()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
    }

    @Test
    fun `refreshBip21 replaces a spark invoice close to its expiry`() = test {
        givenSparkInvoiceShownBeforeNodeStart()
        val almostExpired = nowTimestamp().epochSecond.toULong() - 86_400uL + 30u * 60u
        whenever(coreService.decode(INVOICE))
            .thenReturn(Scanner.Lightning(lightningInvoice(INVOICE, timestampSeconds = almostExpired)))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())

        sut.refreshBip21().getOrThrow()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
    }

    @Test
    fun `refreshBip21 replaces a spark invoice made for an ended request`() = test {
        givenSparkInvoiceShownBeforeNodeStart()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        sut.resetReceiveRequest()

        sut.refreshBip21().getOrThrow()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
    }

    @Test
    fun `opening receive replaces the spark invoice shown before`() = test {
        stubReceiveInvoices(INVOICE, INVOICE_REPLACEMENT)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.madeInvoice(INVOICE, "")).thenReturn(true)
        whenever(coreService.decode(INVOICE))
            .thenReturn(Scanner.Lightning(lightningInvoice(INVOICE, amountSats = 0uL, description = "")))
        sut.setOnchainAddress(ADDRESS)
        sut.updateBip21Invoice(null, "").getOrThrow()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())

        sut.refreshReceiveState().getOrThrow()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
    }

    @Test
    fun `refreshBip21 replaces a spark invoice whose receive refresh failed`() = test {
        givenSparkInvoiceShownBeforeNodeStart()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        sut.clearBip21State(clearTags = false)
        sut.setBip21AmountSats(SATS)
        sut.setBip21Description("test")

        sut.refreshBip21().getOrThrow()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
    }

    private suspend fun givenSparkInvoiceShownBeforeNodeStart(amountSats: ULong = SATS) {
        stubReceiveInvoices(INVOICE, INVOICE_REPLACEMENT)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(sparkRepo.madeInvoice(INVOICE, "")).thenReturn(true)
        sut.setOnchainAddress(ADDRESS)
        sut.updateBip21Invoice(amountSats, "test").getOrThrow()
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
    }

    @Test
    fun `refreshBip21 should keep address when current has no transactions`() = test {
        val existingAddress = "existingAddress"
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = existingAddress)))
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        sut = createSut()
        sut.loadFromCache()

        val result = sut.refreshBip21()

        assertTrue(result.isSuccess)
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `syncBalances should update balance cache and state`() = test {
        val expectedState = BalanceState(
            totalOnchainSats = 100_000u,
            totalLightningSats = 50_000u,
            maxSendLightningSats = 1000u,
            maxSendOnchainSats = 0u,
            balanceInTransferToSavings = 0u,
            balanceInTransferToSpending = 0u,
        )
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(expectedState))

        sut.syncBalances()

        assertEquals(expectedState, cached.balance)
        sut.balanceState.test {
            val state = awaitItem()
            assertEquals(expectedState, state)
            assertEquals(expectedState.totalSats, state.totalSats)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `refreshMaxSendLightning should derive the spending limit from the published channels`() = test {
        val syncedState = BalanceState(totalOnchainSats = 100_000u, maxSendLightningSats = 0u)
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(syncedState))
        sut.syncBalances()
        val recovered = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
            on { isUsable } doReturn true
            on { nextOutboundHtlcLimitMsat } doReturn 2_000_000u
        }
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(
                LightningState(
                    nodeLifecycleState = NodeLifecycleState.Running,
                    channels = listOf(recovered).toImmutableList(),
                )
            )
        )
        whenever(lightningRepo.getChannels()).thenThrow(IllegalStateException("read failed"))

        sut.refreshMaxSendLightning()

        assertEquals(2_000u, sut.balanceState.value.maxSendLightningSats)
        assertEquals(100_000u, sut.balanceState.value.totalOnchainSats)
        verify(lightningRepo, never()).getChannels()
        verify(lightningRepo, times(1)).getNodeBalances()
    }

    @Test
    fun `refreshMaxSendLightning should keep the spending limit when the node is not running`() = test {
        val syncedState = BalanceState(maxSendLightningSats = 1_000u)
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull(), anyOrNull())).thenReturn(Result.success(syncedState))
        sut.syncBalances()
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Stopped))
        )

        sut.refreshMaxSendLightning()

        assertEquals(1_000u, sut.balanceState.value.maxSendLightningSats)
    }

    @Test
    fun `refreshBip21ForEvent should not refresh for other events`() = test {
        sut.refreshBip21ForEvent(
            PaymentEvent.Successful(
                paymentId = "",
                paymentHash = "",
                paymentPreimage = "",
                feePaidMsat = 10uL,
            )
        )

        verify(onchainService, never()).deriveBitcoinAddress(any(), any(), any(), anyOrNull())
        verify(lightningRepo, never()).syncState()
    }

    @Test
    fun `older receive refresh cannot overwrite a newer invoice update`() = test {
        sut.loadFromCache()
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        val releaseOlder = CompletableDeferred<Unit>()
        var invoiceCalls = 0
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            if (invoiceCalls++ == 0) {
                releaseOlder.await()
                Result.success(INVOICE)
            } else {
                Result.success(INVOICE_REPLACEMENT)
            }
        }

        val older = launch { sut.refreshBip21() }
        val newer = launch { sut.updateBip21Invoice(description = "newer") }
        releaseOlder.complete(Unit)
        older.join()
        newer.join()

        val state = sut.walletState.value
        assertEquals(INVOICE_REPLACEMENT, state.bolt11)
        assertTrue(state.bip21.contains("lightning=$INVOICE_REPLACEMENT"))
        assertEquals("newer", state.bip21Description)
    }

    @Test
    fun `cache failure does not terminate the receive event collector`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.success(INVOICE))
        var invoiceWrites = 0
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            cached = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cached.copy(bolt11 = ""))
            // The balance is saved too, and only the write of the invoice fails
            if (cached.bolt11 == INVOICE && invoiceWrites++ == 0) throw IOException("injected cache write failure")
        }
        sut = createSut()
        events.emit(NodeEventUpdate(channelReady))
        assertTrue(sut.walletState.value.hasReceiveInvoiceError)

        events.emit(NodeEventUpdate(channelReady))

        verify(lightningRepo, times(2)).createInvoice(anyOrNull(), any(), any(), any())
        assertFalse(sut.walletState.value.hasReceiveInvoiceError)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
    }

    @Test
    fun `opening refresh delayed by its invoice cannot replace a newer invoice edit`() = test {
        sut.loadFromCache()
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        val releaseFirstInvoice = CompletableDeferred<Unit>()
        var invoiceCalls = 0
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            invoiceCalls += 1
            if (invoiceCalls == 1) {
                releaseFirstInvoice.await()
                Result.success(INVOICE)
            } else {
                Result.success(INVOICE_REPLACEMENT)
            }
        }
        val earlier = launch { sut.refreshReceiveState() }
        val newer = launch { sut.updateBip21Invoice(SATS, "latest edit") }
        releaseFirstInvoice.complete(Unit)
        earlier.join()
        newer.join()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
        assertEquals(SATS, sut.walletState.value.bip21AmountSats)
        assertEquals("latest edit", sut.walletState.value.bip21Description)
        assertTrue(sut.walletState.value.bip21.contains("lightning=$INVOICE_REPLACEMENT"))
    }

    @Test
    fun `invoice creation failure reports terminal state and retry recovers`() = test {
        sut.loadFromCache()
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.failure(error), Result.success(INVOICE))

        assertTrue(sut.refreshReceiveState().isFailure)
        assertTrue(sut.walletState.value.hasReceiveInvoiceError)

        assertTrue(sut.updateBip21Invoice().isSuccess)
        assertFalse(sut.walletState.value.hasReceiveInvoiceError)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.bip21.contains("lightning=$INVOICE"))
    }

    @Test
    fun `invoice publication uses the requested amount and description across suspension`() = test {
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        val releaseInvoice = CompletableDeferred<Unit>()
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            releaseInvoice.await()
            Result.success(INVOICE)
        }
        val refresh = launch { sut.updateBip21Invoice(SATS, "requested") }
        sut.setBip21AmountSats(SATS * 2uL)
        sut.setBip21Description("changed during creation")
        releaseInvoice.complete(Unit)
        refresh.join()

        val state = sut.walletState.value
        assertEquals(SATS * 2uL, state.bip21AmountSats)
        assertEquals("changed during creation", state.bip21Description)
        assertEquals(sut.buildBip21Url(ADDRESS, SATS, "requested", INVOICE), state.bip21)
        verify(lightningRepo).createInvoice(eq(SATS), eq("requested"), any(), any())
        assertFalse(state.isReceiveInvoiceUpdating)
    }

    @Test
    fun `failed invoice edit preserves the published pair and retains the request for retry`() = test {
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        sut.setBolt11(INVOICE)
        val previous = sut.walletState.value
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.failure(error))

        assertTrue(sut.updateBip21Invoice(SATS, "unsaved edit").isFailure)

        val state = sut.walletState.value
        assertEquals(previous.bolt11, state.bolt11)
        assertEquals(previous.bip21, state.bip21)
        assertEquals(SATS, state.bip21AmountSats)
        assertEquals("unsaved edit", state.bip21Description)
        assertTrue(state.hasReceiveInvoiceError)
    }

    @Test
    fun `address refresh preserves committed invoice metadata while inputs are edited`() = test {
        sut.loadFromCache()
        sut.setBip21AmountSats(SATS)
        sut.setBip21Description("committed")
        sut.setBolt11(INVOICE)
        sut.setBip21AmountSats(SATS * 2uL)
        sut.setBip21Description("draft")
        whenever(coreService.isAddressUsed(ADDRESS)).thenReturn(true)
        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.success(ADDRESS_NEW))

        sut.refreshReusableReceiveAddress().getOrThrow()

        assertEquals(sut.buildBip21Url(ADDRESS_NEW, SATS, "committed", INVOICE), sut.walletState.value.bip21)
        assertEquals("draft", sut.walletState.value.bip21Description)
    }

    @Test
    fun `queued invoice request cannot reset note typed after its invocation`() = test {
        sut.loadFromCache()
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        val releaseFirstInvoice = CompletableDeferred<Unit>()
        var invoiceCalls = 0
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            invoiceCalls += 1
            if (invoiceCalls == 1) {
                releaseFirstInvoice.await()
                Result.success(INVOICE)
            } else {
                Result.success(INVOICE_REPLACEMENT)
            }
        }
        val opening = launch { sut.refreshReceiveState() }
        val queued = launch { sut.updateBip21Invoice(SATS, "requested") }
        sut.setBip21Description("typed later")
        assertTrue(sut.walletState.value.isReceiveInvoiceUpdating)
        releaseFirstInvoice.complete(Unit)
        opening.join()
        queued.join()

        assertEquals("typed later", sut.walletState.value.bip21Description)
        assertEquals(sut.buildBip21Url(ADDRESS, SATS, "requested", INVOICE_REPLACEMENT), sut.walletState.value.bip21)
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `cancelling a queued request keeps the active invoice update pending`() = test {
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        val releaseInvoice = CompletableDeferred<Unit>()
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            releaseInvoice.await()
            Result.success(INVOICE)
        }
        val active = launch { sut.updateBip21Invoice(SATS, "active") }
        val queued = launch { sut.updateBip21Invoice(SATS, "queued") }
        queued.cancel()
        queued.join()
        assertTrue(sut.walletState.value.isReceiveInvoiceUpdating)
        releaseInvoice.complete(Unit)
        active.join()
        assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
    }

    @Test
    fun `cancelled receive refresh releases the next invoice update`() = test {
        sut.loadFromCache()
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        val neverReleased = CompletableDeferred<Unit>()
        var invoiceCalls = 0
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            if (invoiceCalls++ == 0) neverReleased.await()
            Result.success(INVOICE_REPLACEMENT)
        }
        val older = launch { sut.refreshBip21() }
        val newer = launch { sut.updateBip21Invoice() }

        older.cancel()
        older.join()
        newer.join()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.bip21.contains("lightning=$INVOICE_REPLACEMENT"))
    }

    @Test
    fun `invoice publication never exposes new bolt11 with onchain only bip21`() = test {
        sut.loadFromCache()
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        val states = mutableListOf<WalletState>()
        sut.walletState.onEach { states.add(it) }.launchIn(backgroundScope)

        sut.updateBip21Invoice()

        assertTrue(states.any { it.bolt11 == INVOICE })
        assertTrue(states.filter { it.bolt11 == INVOICE }.all { it.bip21.contains("lightning=$INVOICE") })
    }

    @Test
    fun `updateBip21Invoice should create bolt11 when node can receive`() = test {
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState(channels = channels)))
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))

        sut.updateBip21Invoice(amountSats = SATS, description = "test").let { result ->
            assertTrue(result.isSuccess)
            assertEquals(INVOICE, sut.walletState.value.bolt11)
        }
    }

    @Test
    fun `updateBip21Invoice should not create bolt11 when node cannot receive`() = test {
        sut.updateBip21Invoice(amountSats = SATS, description = "test").let { result ->
            assertTrue(result.isSuccess)
            assertEquals("", sut.walletState.value.bolt11)
        }
    }

    @Test
    fun `updateBip21Invoice should create bolt11 when channels are ready but not usable`() = test {
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(channels = readyButNotUsableChannels)))
        whenever(lightningRepo.getChannels()).thenReturn(readyButNotUsableChannels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))

        sut.updateBip21Invoice(amountSats = SATS, description = "test").let { result ->
            assertTrue(result.isSuccess)
            assertEquals(INVOICE, sut.walletState.value.bolt11)
        }
    }

    @Test
    fun `updateBip21Invoice should build correct BIP21 URL`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        sut = createSut()
        sut.loadFromCache()

        sut.updateBip21Invoice(amountSats = SATS, description = "test").let { result ->
            assertTrue(result.isSuccess)
            assertTrue(sut.walletState.value.bip21.contains(ADDRESS))
            assertTrue(sut.walletState.value.bip21.contains("amount=0.00001"))
            assertTrue(sut.walletState.value.bip21.contains("message=test"))
        }
    }

    @Test
    fun `setOnchainAddress should update storage and state`() = test {
        sut.setOnchainAddress(ADDRESS)

        assertEquals(ADDRESS, sut.walletState.value.onchainAddress)
        verify(cacheStore).setOnchainAddress(eq(ADDRESS), any())
    }

    @Test
    fun `refreshReusableReceiveAddress creates address when cached address is blank`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = "")))
        sut = createSut()
        sut.loadFromCache()

        val result = sut.refreshReusableReceiveAddress()

        assertTrue(result.isSuccess)
        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
        verify(cacheStore).setOnchainAddress(eq(ADDRESS_NEW), any())
    }

    @Test
    fun `refreshReusableReceiveAddressIfReserved replaces unavailable cached address`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS, bolt11 = INVOICE)))
        sut = createSut()
        sut.loadFromCache()
        whenever { privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(ADDRESS) }
            .thenReturn(true)

        val result = sut.refreshReusableReceiveAddressIfReserved()

        assertTrue(result.isSuccess)
        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
        verify(cacheStore).setOnchainAddress(eq(ADDRESS_NEW), any())
    }

    @Test
    fun `replaceReusableReceiveAddress replaces the cached address`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS, bolt11 = INVOICE)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        sut = createSut()
        sut.loadFromCache()
        whenever { privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(ADDRESS) }.thenReturn(true)

        val result = sut.replaceReusableReceiveAddress()

        assertTrue(result.isSuccess)
        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
        verify(cacheStore).setOnchainAddress(eq(ADDRESS_NEW), any())
    }

    @Test
    fun `replaceReusableReceiveAddress moves an on-chain request's tags to the new address`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        whenever(preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false))
            .thenReturn(Result.success(taggedMetadata(ADDRESS, "rent")))
        sut = createSut()
        sut.loadFromCache()
        // Another device's backup reserved the address: the merge clears it before the replacement runs.
        sut.clearReceiveAddress()

        assertTrue(sut.replaceReusableReceiveAddress().isSuccess)

        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture(), any())
        assertEquals(ADDRESS_NEW, metadata.firstValue.paymentId)
        assertEquals(listOf("rent"), metadata.firstValue.tags)
    }

    @Test
    fun `a tag added while the replacement takes its address is kept`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        var stored = taggedMetadata(ADDRESS, "rent")
        whenever { preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false) }
            .doSuspendableAnswer { Result.success(stored) }
        val allocate = CompletableDeferred<Unit>()
        whenever { privatePaykitAddressReservationRepo.nextReusableReceiveAddress() }.doSuspendableAnswer {
            allocate.await()
            Result.success(ADDRESS_NEW)
        }
        sut = createSut()
        sut.loadFromCache()
        sut.clearReceiveAddress()

        val replacing = async { sut.replaceReusableReceiveAddress() }
        testScheduler.runCurrent()
        stored = stored.copy(tags = listOf("rent", "coffee"))
        allocate.complete(Unit)

        assertTrue(replacing.await().isSuccess)
        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture(), any())
        assertEquals(listOf("rent", "coffee"), metadata.firstValue.tags)
    }

    @Test
    fun `a replacement keeps the tags of a request row replaced while it took its address`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        var stored: PreActivityMetadata? = taggedMetadata(ADDRESS, "rent")
        whenever { preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false) }
            .doSuspendableAnswer { Result.success(stored) }
        val allocate = CompletableDeferred<Unit>()
        whenever { privatePaykitAddressReservationRepo.nextReusableReceiveAddress() }.doSuspendableAnswer {
            allocate.await()
            Result.success(ADDRESS_NEW)
        }
        sut = createSut()
        sut.loadFromCache()
        sut.clearReceiveAddress()

        val replacing = async { sut.replaceReusableReceiveAddress() }
        testScheduler.runCurrent()
        // Saving a request for the same address replaces its row.
        stored = null
        allocate.complete(Unit)

        assertTrue(replacing.await().isSuccess)
        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture(), any())
        assertEquals(listOf("rent"), metadata.firstValue.tags)
    }

    @Test
    fun `a request saved twice keeps the tags of both saves`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        var stored: PreActivityMetadata? = taggedMetadata(ADDRESS, "rent")
        whenever { preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false) }
            .doSuspendableAnswer { Result.success(stored) }
        // The new request's row, saved earlier and tagged since.
        whenever { preActivityMetadataRepo.getPreActivityMetadata(ADDRESS_NEW, false) }
            .doSuspendableAnswer { Result.success(taggedMetadata(ADDRESS_NEW, "coffee")) }
        val allocate = CompletableDeferred<Unit>()
        whenever { privatePaykitAddressReservationRepo.nextReusableReceiveAddress() }.doSuspendableAnswer {
            allocate.await()
            Result.success(ADDRESS_NEW)
        }
        sut = createSut()
        sut.loadFromCache()
        sut.clearReceiveAddress()

        val replacing = async { sut.replaceReusableReceiveAddress() }
        testScheduler.runCurrent()
        stored = null
        allocate.complete(Unit)

        assertTrue(replacing.await().isSuccess)
        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture(), any())
        assertEquals(listOf("coffee", "rent"), metadata.firstValue.tags)
    }

    @Test
    fun `a replacement saves no tags a reset ended while it ran`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        whenever(preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false))
            .thenReturn(Result.success(taggedMetadata(ADDRESS, "rent")))
        val allocate = CompletableDeferred<Unit>()
        whenever { privatePaykitAddressReservationRepo.nextReusableReceiveAddress() }.doSuspendableAnswer {
            allocate.await()
            Result.success(ADDRESS_NEW)
        }
        whenever(preActivityMetadataRepo.addPreActivityMetadataTags(eq(ADDRESS), eq(listOf("rent")), any()))
            .thenReturn(Result.success(Unit))
        sut = createSut()
        sut.loadFromCache()
        sut.addTagToSelected("rent").getOrThrow()
        sut.clearReceiveAddress()

        val replacing = async { sut.replaceReusableReceiveAddress() }
        testScheduler.runCurrent()
        // Receive is closed and opened again while the replacement takes its address.
        sut.resetPreActivityMetadataTagsForCurrentInvoice()
        allocate.complete(Unit)

        assertTrue(replacing.await().isSuccess)
        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture(), any())
        assertEquals(ADDRESS_NEW, metadata.firstValue.paymentId)
        assertEquals(emptyList(), metadata.firstValue.tags)
        assertEquals(emptyList(), sut.walletState.value.selectedTags)
    }

    private fun taggedMetadata(address: String, tag: String) = PreActivityMetadata(
        walletId = WalletScope.default,
        paymentId = address,
        createdAt = 1u,
        tags = listOf(tag),
        paymentHash = null,
        txId = null,
        address = address,
        isReceive = true,
        feeRate = 0u,
        isTransfer = false,
        channelId = "",
    )

    @Test
    fun `cleared request tags move to the address a refresh takes before the replacement`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        whenever(preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false))
            .thenReturn(Result.success(taggedMetadata(ADDRESS, "rent")))
        sut = createSut()
        sut.loadFromCache()
        // The import of another device's reservations clears the saved address first
        cached = cached.copy(onchainAddress = "")
        sut.clearReceiveAddress()
        // A refresh takes the next address before the replacement runs.
        sut.refreshReusableReceiveAddress().getOrThrow()

        assertTrue(sut.replaceReusableReceiveAddress().isSuccess)

        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture(), any())
        assertEquals(ADDRESS_NEW, metadata.firstValue.paymentId)
        assertEquals(listOf("rent"), metadata.firstValue.tags)
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
    }

    @Test
    fun `a new receive sheet takes no tags from a cleared request`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        whenever(preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false))
            .thenReturn(Result.success(taggedMetadata(ADDRESS, "rent")))
        sut = createSut()
        sut.loadFromCache()
        sut.clearReceiveAddress()
        // Opening Receive starts a new request.
        sut.resetPreActivityMetadataTagsForCurrentInvoice()

        assertTrue(sut.replaceReusableReceiveAddress().isSuccess)

        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture(), any())
        assertEquals(emptyList(), metadata.firstValue.tags)
    }

    @Test
    fun `a receive refresh waits for the reservation import once`() = test {
        cached = AppCacheData()

        sut.refreshReusableReceiveAddress().getOrThrow()

        verifyBlocking(backupRepo, times(1)) { awaitReservationImport() }
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
    }

    @Test
    fun `a new receive address waits for the reservation import first`() = test {
        sut.newAddress().getOrThrow()

        inOrder(backupRepo, privatePaykitAddressReservationRepo) {
            verifyBlocking(backupRepo) { awaitReservationImport() }
            verifyBlocking(privatePaykitAddressReservationRepo) { nextReusableReceiveAddress() }
        }
    }

    @Test
    fun `replaceReusableReceiveAddress keeps the address with no wallet, while wiping or restoring`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS, bolt11 = INVOICE)))
        val wiping = MutableStateFlow(false)
        var hasWallet = false
        var restoring = false
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer { hasWallet }
        whenever(backupRepo.isWiping).thenReturn(wiping)
        whenever(backupRepo.isRestoreInProgress()).thenAnswer { restoring }
        sut = createSut()
        sut.loadFromCache()

        assertTrue(sut.replaceReusableReceiveAddress().isSuccess)
        hasWallet = true
        wiping.value = true
        assertTrue(sut.replaceReusableReceiveAddress().isSuccess)
        wiping.value = false
        restoring = true
        assertTrue(sut.replaceReusableReceiveAddress().isSuccess)

        assertEquals(ADDRESS, sut.walletState.value.onchainAddress)
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
        verify(cacheStore, never()).setOnchainAddress(any(), any())
    }

    @Test
    fun `refreshReusableReceiveAddressIfReserved clears unavailable cached address when replacement fails`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS, bolt11 = INVOICE)))
        whenever { privatePaykitAddressReservationRepo.nextReusableReceiveAddress() }
            .thenReturn(Result.failure(error))
        sut = createSut()
        sut.loadFromCache()
        whenever { privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(ADDRESS) }
            .thenReturn(true)

        val result = sut.refreshReusableReceiveAddressIfReserved()

        assertTrue(result.isFailure)
        assertEquals("", sut.walletState.value.onchainAddress)
        assertEquals(INVOICE, sut.walletState.value.bolt11)
        verify(cacheStore).update(any())
    }

    @Test
    fun `setBolt11 should update storage and state`() = test {
        sut.setBolt11(INVOICE)

        assertEquals(INVOICE, sut.walletState.value.bolt11)
        val update = argumentCaptor<(AppCacheData) -> AppCacheData>()
        verify(cacheStore).update(update.capture())
        val cached = update.firstValue(AppCacheData())
        assertEquals(INVOICE, cached.bolt11)
        assertEquals(sut.walletState.value.bip21, cached.bip21)
        assertTrue(cached.bip21.contains("lightning=$INVOICE"))
    }

    @Test
    fun `setBolt11 marks an invoice spark made`() = test {
        whenever(sparkRepo.madeInvoice(INVOICE, "")).thenReturn(true)

        sut.setBolt11(INVOICE)

        assertTrue(sut.walletState.value.isBolt11OnSpark)
    }

    @Test
    fun `cache hydration marks a cached invoice spark made`() = test {
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(onchainAddress = ADDRESS, bolt11 = INVOICE, bolt11PaymentHash = "hash"))
        )
        whenever(sparkRepo.madeInvoice(INVOICE, "hash")).thenReturn(true)
        sut = createSut()

        sut.loadFromCache()
        testScheduler.runCurrent()

        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.isBolt11OnSpark)
    }

    @Test
    fun `setBolt11 leaves a node invoice unmarked`() = test {
        sut.setBolt11(INVOICE)

        assertFalse(sut.walletState.value.isBolt11OnSpark)
    }

    @Test
    fun `setBip21 should update storage and state`() = test {
        val testBip21 = "testBip21"

        sut.setBip21(testBip21)

        assertEquals(testBip21, sut.walletState.value.bip21)
        verify(cacheStore).setBip21(eq(testBip21), any())
    }

    @Test
    fun `buildBip21Url should create correct URL`() = test {
        val testMessage = "test message"

        val result = sut.buildBip21Url(ADDRESS, SATS, testMessage, INVOICE)

        assertTrue(result.contains(ADDRESS))
        assertTrue(result.contains("amount=0.00001"))
        assertTrue(result.contains("message=test+message"))
        assertTrue(result.contains("lightning=testInvoice"))
    }

    @Test
    fun `addTagToSelected should add tag and update lastUsedTags`() = test {
        // Set address in wallet state so paymentId() returns it
        sut.setOnchainAddress(ADDRESS)

        val result = sut.addTagToSelected(ACTIVITY_TAG)

        assertTrue(result.isSuccess)
        assertEquals(listOf(ACTIVITY_TAG), sut.walletState.value.selectedTags)
        verify(settingsStore).addLastUsedTag(eq(ACTIVITY_TAG), any())
        verify(preActivityMetadataRepo).addPreActivityMetadataTags(eq(ADDRESS), eq(listOf(ACTIVITY_TAG)), any())
    }

    @Test
    fun `removeTag should remove tag`() = test {
        // Set address in wallet state so paymentId() returns it
        sut.setOnchainAddress(ADDRESS)

        val addResult = sut.addTagToSelected(ACTIVITY_TAG)
        assertTrue(addResult.isSuccess)

        val removeResult = sut.removeTag(ACTIVITY_TAG)
        assertTrue(removeResult.isSuccess)

        assertTrue(sut.walletState.value.selectedTags.isEmpty())
    }

    @Test
    fun `addTagToSelected should fail when payment ID is not available`() = test {
        // Don't set address, so paymentId() returns null
        val result = sut.addTagToSelected(ACTIVITY_TAG)

        assertTrue(result.isFailure)
        assertNotNull(result.exceptionOrNull())
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertTrue(sut.walletState.value.selectedTags.isEmpty())
    }

    @Test
    fun `removeTag should fail when payment ID is not available`() = test {
        // Don't set address, so paymentId() returns null
        val result = sut.removeTag(ACTIVITY_TAG)

        assertTrue(result.isFailure)
        assertNotNull(result.exceptionOrNull())
        assertTrue(result.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `addTagToSelected should fail when metadata repo fails`() = test {
        sut.setOnchainAddress(ADDRESS)
        whenever(preActivityMetadataRepo.addPreActivityMetadataTags(eq(ADDRESS), eq(listOf(ACTIVITY_TAG)), any()))
            .thenReturn(Result.failure(error))

        val result = sut.addTagToSelected(ACTIVITY_TAG)

        assertTrue(result.isFailure)
        assertEquals(error, result.exceptionOrNull())
        assertTrue(sut.walletState.value.selectedTags.isEmpty())
    }

    @Test
    fun `removeTag should fail when metadata repo fails`() = test {
        sut.setOnchainAddress(ADDRESS)
        whenever(preActivityMetadataRepo.removePreActivityMetadataTags(ADDRESS, listOf(ACTIVITY_TAG)))
            .thenReturn(Result.failure(error))

        val result = sut.removeTag(ACTIVITY_TAG)

        assertTrue(result.isFailure)
        assertEquals(error, result.exceptionOrNull())
    }

    @Test
    fun `clearBip21State should clear all bip21 related state`() = test {
        sut.setOnchainAddress(ADDRESS)
        val addResult = sut.addTagToSelected(ACTIVITY_TAG)
        assertTrue(addResult.isSuccess)
        sut.updateBip21Invoice(amountSats = 1000uL, description = "test")

        sut.clearBip21State()

        assertEquals("", sut.walletState.value.bip21)
        assertEquals(null, sut.walletState.value.bip21AmountSats)
        assertEquals("", sut.walletState.value.bip21Description)
        assertTrue(sut.walletState.value.selectedTags.isEmpty())
    }

    @Test
    fun `setBip21AmountSats should update state`() = test {
        sut.setBip21AmountSats(SATS)

        assertEquals(SATS, sut.walletState.value.bip21AmountSats)
    }

    @Test
    fun `updateOnchainBip21Amount should update amount and bip21 without lightning invoice`() = test {
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        sut.setBip21Description("test")
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))

        val result = sut.updateOnchainBip21Amount(2000uL)

        assertTrue(result.isSuccess)
        assertEquals(2000uL, sut.walletState.value.bip21AmountSats)
        assertEquals("", sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS))
        assertTrue(sut.walletState.value.bip21.contains("amount=0.00002"))
        assertTrue(sut.walletState.value.bip21.contains("message=test"))
        assertFalse(sut.walletState.value.bip21.contains("lightning="))
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `setBip21Description should update state`() = test {
        val testDescription = "test description"

        sut.setBip21Description(testDescription)

        assertEquals(testDescription, sut.walletState.value.bip21Description)
    }

    @Test
    fun `refreshBip21ForEvent ChannelReady should update bolt11 and preserve amount`() = test {
        val testDescription = "test"
        sut.setBip21AmountSats(SATS)
        sut.setBip21Description(testDescription)
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState(channels = channels)))
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))

        sut.refreshBip21ForEvent(channelReady)

        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertEquals(SATS, sut.walletState.value.bip21AmountSats)
        assertEquals(testDescription, sut.walletState.value.bip21Description)
        verify(lightningRepo).syncState()
    }

    @Test
    fun `refreshBip21ForEvent ChannelReady keeps the spark invoice its inbound can't take`() = test {
        val amountSats = 5_000uL
        whenever(coreService.decode(INVOICE))
            .thenReturn(Scanner.Lightning(lightningInvoice(INVOICE, amountSats = amountSats)))
        givenSparkInvoiceShownBeforeNodeStart(amountSats)

        sut.refreshBip21ForEvent(channelReady)

        assertEquals(INVOICE, sut.walletState.value.bolt11)
        verify(lightningRepo, times(1)).createInvoice(anyOrNull(), any(), any(), any())
    }

    @Test
    fun `refreshBip21ForEvent ChannelReady should not create invoice when cannot receive`() = test {
        sut.setBip21AmountSats(SATS)
        whenever(lightningRepo.canReceive()).thenReturn(false)

        sut.refreshBip21ForEvent(channelReady)

        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
        verify(lightningRepo).syncState()
    }

    @Test
    fun `refreshBip21ForEvent ChannelClosed should clear bolt11 when live channels are gone`() = test {
        sut.setBolt11(INVOICE)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState(channels = channels)))
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())

        sut.refreshBip21ForEvent(
            LdkNodeEvent(
                Event.ChannelClosed(
                    channelId = "testChannelId",
                    userChannelId = "testUserChannelId",
                    counterpartyNodeId = null,
                    reason = null,
                ),
            )
        )

        assertEquals("", sut.walletState.value.bolt11)
        verify(lightningRepo).syncState()
    }

    @Test
    fun `refreshBip21ForEvent ChannelReady should create invoice from live channels`() = test {
        sut.setBip21AmountSats(SATS)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))

        sut.refreshBip21ForEvent(channelReady)

        verify(lightningRepo).createInvoice(anyOrNull(), any(), any(), any())
        verify(lightningRepo).syncState()
        assertEquals(INVOICE, sut.walletState.value.bolt11)
    }

    @Test
    fun `refreshBip21ForEvent ChannelClosed should clear bolt11 when cannot receive`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        sut = createSut()
        sut.loadFromCache()
        sut.setBolt11(INVOICE)
        whenever(lightningRepo.canReceive()).thenReturn(false)

        sut.refreshBip21ForEvent(
            LdkNodeEvent(
                Event.ChannelClosed(
                    channelId = "testChannelId",
                    userChannelId = "testUserChannelId",
                    counterpartyNodeId = null,
                    reason = null
                ),
            )
        )

        assertEquals("", sut.walletState.value.bolt11)
    }

    @Test
    fun `refreshBip21ForEvent ChannelClosed should not clear bolt11 when can still receive`() = test {
        sut.setBolt11(INVOICE)
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState(channels = channels)))
        whenever(lightningRepo.getChannels()).thenReturn(channels)

        sut.refreshBip21ForEvent(
            LdkNodeEvent(
                Event.ChannelClosed(
                    channelId = "testChannelId",
                    userChannelId = "testUserChannelId",
                    counterpartyNodeId = null,
                    reason = null
                ),
            )
        )

        assertEquals(INVOICE, sut.walletState.value.bolt11)
    }

    @Test
    fun `refreshBip21ForEvent PaymentReceived should refresh address if used`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS, bolt11 = INVOICE)))
        whenever(coreService.isAddressUsed(any())).thenReturn(true)
        sut = createSut()
        sut.loadFromCache()

        sut.refreshBip21ForEvent(
            PaymentEvent.Received(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )

        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
    }

    @Test
    fun `refreshBip21ForEvent PaymentReceived should not refresh address if not used`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS, bolt11 = INVOICE)))
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        sut = createSut()
        sut.loadFromCache()

        sut.refreshBip21ForEvent(
            PaymentEvent.Received(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )

        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `refreshBip21ForEvent PaymentReceived should invalidate the settled invoice`() = test {
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.success(INVOICE_REPLACEMENT))
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        sut.setBip21("bitcoin:$ADDRESS?lightning=$INVOICE")

        sut.refreshBip21ForEvent(
            PaymentEvent.Received(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )

        assertEquals("", sut.walletState.value.bolt11)
        assertFalse(sut.walletState.value.bip21.contains(INVOICE))
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS))
        verify(cacheStore, never()).invalidateReceiveLightningInvoice(any())
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
        verify(preActivityMetadataRepo, never()).addPreActivityMetadata(any(), any())
    }

    @Test
    fun `refreshBip21ForEvent PaymentReceived should preserve an unrelated receive invoice`() = test {
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        sut.setBip21("bitcoin:$ADDRESS?lightning=$INVOICE")

        sut.refreshBip21ForEvent(
            PaymentEvent.Received(
                paymentId = "testPaymentId",
                paymentHash = "unrelatedPaymentHash",
                amountMsat = 1000uL,
            ),
        )

        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.bip21.contains(INVOICE))
        verify(cacheStore, never()).invalidateReceiveLightningInvoice(any())
    }

    @Test
    fun `refreshBip21ForEvent PaymentReceived should preserve a replacement invoice`() = test {
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE_REPLACEMENT)
        sut.setBip21("bitcoin:$ADDRESS?lightning=$INVOICE_REPLACEMENT")

        sut.refreshBip21ForEvent(
            event = PaymentEvent.Received(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.bip21.contains(INVOICE_REPLACEMENT))
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `a paid receive address is replaced by the next one`() = test {
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        sut.setBip21("bitcoin:$ADDRESS?lightning=$INVOICE")

        // The effect that sees the payment forgets the saved address first
        cached = cached.copy(onchainAddress = "")
        sut.replacePaidReceiveAddress(ADDRESS).getOrThrow()

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS_NEW))
        assertTrue(sut.walletState.value.bip21.contains(INVOICE))
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
        verify(coreService, never()).isAddressUsed(any())
    }

    private fun givenToldAddress() = keepCache(
        AppCacheData(
            onchainAddress = ADDRESS,
            bip21 = "bitcoin:$ADDRESS",
            toldOnchainReceipts = listOf(OnchainToldReceipt(ADDRESS, sats = 700uL)),
        )
    )

    @Test
    fun `an address the user was told a payment for is replaced once, also after a restart`() = test {
        givenToldAddress()
        sut = createSut()
        sut.loadFromCache()

        assertTrue(sut.refreshReceiveState().isSuccess)

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertEquals(ADDRESS_NEW, cached.onchainAddress)
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS_NEW))

        // The wallet lists the payment later, and Receive is opened again
        sut.replacePaidReceiveAddress(ADDRESS).getOrThrow()
        assertTrue(sut.refreshReceiveState().isSuccess)

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        verify(privatePaykitAddressReservationRepo, times(1)).nextReusableReceiveAddress()
    }

    @Test
    fun `an address the user was told a payment for stays while no other one is handed out`() = test {
        givenToldAddress()
        sut = createSut()
        sut.loadFromCache()
        // Also once the wallet lists the payment
        whenever { coreService.isAddressUsed(ADDRESS) }.thenReturn(true)

        listOf(OnchainWalletScanOwed(), IllegalStateException("disk")).forEach { reason ->
            whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
                .thenReturn(Result.failure(reason))

            assertTrue(sut.refreshReceiveState().isSuccess, "$reason")
            assertTrue(sut.refreshReusableReceiveAddress().isSuccess, "$reason")

            val state = sut.walletState.value
            assertEquals(ADDRESS, state.onchainAddress)
            assertEquals(ADDRESS, cached.onchainAddress)
            assertTrue(state.bip21.contains(ADDRESS))
            assertFalse(state.hasOnchainAddressError)
            assertFalse(state.hasReceiveInvoiceError)
        }
    }

    @Test
    fun `a told address stays when the wallet lists its payment, until another one is handed out`() = test {
        givenToldAddress()
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut = createSut()
        sut.loadFromCache()
        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.failure(OnchainWalletScanOwed()))

        sut.replacePaidReceiveAddress(ADDRESS).getOrThrow()

        assertEquals(ADDRESS, sut.walletState.value.onchainAddress)
        assertEquals(ADDRESS, cached.onchainAddress)
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS))
        assertFalse(sut.walletState.value.hasOnchainAddressError)

        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.success(ADDRESS_NEW))
        onchainReadiness.update { it.copy(isScanRunning = false) }
        testScheduler.runCurrent()

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS_NEW))
    }

    @Test
    fun `a told address is on the screen and saved until the next one is`() = test {
        givenToldAddress()
        sut = createSut()
        sut.loadFromCache()
        val shown = mutableListOf<String>()
        backgroundScope.launch { sut.walletState.collect { shown += it.onchainAddress } }
        val saved = mutableListOf<AppCacheData>()
        whenever { cacheStore.update(any()) }.thenAnswer {
            cached = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cached)
            saved += cached
        }

        sut.refreshReusableReceiveAddress().getOrThrow()

        assertEquals(listOf(ADDRESS, ADDRESS_NEW), shown.distinct())
        assertTrue(saved.isNotEmpty() && saved.all { it.onchainAddress == ADDRESS_NEW })
        assertTrue(saved.none { it.bip21.contains(ADDRESS) })
    }

    @Test
    fun `a told address stays when the next one cannot be saved`() = test {
        givenToldAddress()
        sut = createSut()
        sut.loadFromCache()
        whenever { cacheStore.update(any()) }.doSuspendableAnswer { throw IOException("disk") }

        assertTrue(sut.refreshReusableReceiveAddress().isFailure)

        assertEquals(ADDRESS, sut.walletState.value.onchainAddress)
        assertEquals(ADDRESS, cached.onchainAddress)
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS))
    }

    /** Tag rows by payment id, as core keeps them: an address has one receive row. */
    private fun givenTagRows(vararg rows: PreActivityMetadata): MutableMap<String, PreActivityMetadata> {
        val stored = rows.associateByTo(mutableMapOf()) { it.paymentId }
        whenever { preActivityMetadataRepo.getPreActivityMetadata(any(), any()) }.doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            Result.success(if (it.getArgument(1)) stored.values.find { row -> row.address == key } else stored[key])
        }
        whenever { preActivityMetadataRepo.addPreActivityMetadata(any(), any()) }.doSuspendableAnswer {
            val row = it.getArgument<PreActivityMetadata>(0)
            stored.values.removeAll { other -> other.address == row.address }
            stored[row.paymentId] = row
            Result.success(Unit)
        }
        whenever { preActivityMetadataRepo.addPreActivityMetadataTags(any(), any(), any()) }.doSuspendableAnswer {
            val id = it.getArgument<String>(0)
            stored[id] = stored.getValue(id).let { row -> row.copy(tags = row.tags + it.getArgument<List<String>>(1)) }
            Result.success(Unit)
        }
        return stored
    }

    private fun givenToldRequestWithInvoice(): MutableMap<String, PreActivityMetadata> {
        givenToldAddress()
        cached = cached.copy(
            bolt11 = INVOICE,
            bolt11PaymentHash = "010203",
            bip21 = "bitcoin:$ADDRESS?lightning=$INVOICE",
        )
        return givenTagRows(taggedMetadata(ADDRESS, "rent").copy(paymentId = "010203"))
    }

    @Test
    fun `a told payment keeps the tags of its request with an invoice, and the next address has them too`() = test {
        val rows = givenToldRequestWithInvoice()
        sut = createSut()
        sut.loadFromCache()
        sut.addTagToSelected("may").getOrThrow()

        sut.refreshReusableReceiveAddress().getOrThrow()

        assertEquals(setOf(ADDRESS, "010203"), rows.keys)
        assertEquals(ADDRESS to listOf("rent", "may"), rows.getValue(ADDRESS).let { it.address to it.tags })
        assertEquals(ADDRESS_NEW to listOf("may"), rows.getValue("010203").let { it.address to it.tags })
    }

    @Test
    fun `opening Receive again leaves a told payment its tags, and the next address starts with none`() = test {
        val rows = givenToldRequestWithInvoice()
        sut = createSut()
        sut.loadFromCache()
        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.failure(OnchainWalletScanOwed()))

        sut.resetPreActivityMetadataTagsForCurrentInvoice()
        sut.refreshReceiveState().getOrThrow()
        assertEquals(listOf("rent"), rows.values.single { it.address == ADDRESS }.tags)

        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.success(ADDRESS_NEW))
        sut.resetPreActivityMetadataTagsForCurrentInvoice()
        sut.refreshReceiveState().getOrThrow()

        assertEquals(listOf("rent"), rows.values.single { it.address == ADDRESS }.tags)
        assertEquals(emptyList(), rows.values.single { it.address == ADDRESS_NEW }.tags)
        verify(preActivityMetadataRepo, never()).resetPreActivityMetadataTags(any())
    }

    @Test
    fun `a told payment keeps its tags when the Spark invoice on the screen is kept`() = test {
        val rows = givenTagRows()
        givenSparkInvoiceShownBeforeNodeStart()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        sut.addTagToSelected("rent").getOrThrow()
        givenToldAddress()

        sut.refreshBip21().getOrThrow()

        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertEquals(setOf(ADDRESS, "010203"), rows.keys)
        assertEquals(listOf("rent"), rows.getValue(ADDRESS).tags)
        assertEquals(ADDRESS_NEW to listOf("rent"), rows.getValue("010203").let { it.address to it.tags })
    }

    @Test
    fun `the row of a kept told address is not the invoice's, and takes the tags added to it`() = test {
        val rows = givenTagRows()
        givenSparkInvoiceShownBeforeNodeStart()
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        sut.addTagToSelected("rent").getOrThrow()
        givenToldAddress()
        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.failure(OnchainWalletScanOwed()))

        sut.resetPreActivityMetadataTagsForCurrentInvoice()
        sut.refreshBip21().getOrThrow()
        assertEquals(INVOICE, sut.walletState.value.bolt11)
        assertEquals(mapOf(ADDRESS to listOf("rent")), rows.mapValues { it.value.tags })

        sut.addTagToSelected("new").getOrThrow()
        assertEquals(mapOf(ADDRESS to listOf("rent", "new")), rows.mapValues { it.value.tags })
        assertEquals(listOf("new"), sut.walletState.value.selectedTags)
    }

    @Test
    fun `an opening resets the tags of a told address again once the wallet lists the payment`() = test {
        whenever { preActivityMetadataRepo.resetPreActivityMetadataTags(any()) }.thenReturn(Result.success(Unit))
        givenToldAddress()
        sut = createSut()
        sut.loadFromCache()
        sut.resetPreActivityMetadataTagsForCurrentInvoice()
        verify(preActivityMetadataRepo, never()).resetPreActivityMetadataTags(any())

        whenever { coreService.isAddressUsed(ADDRESS) }.thenReturn(true)
        sut.resetPreActivityMetadataTagsForCurrentInvoice()

        verify(preActivityMetadataRepo).resetPreActivityMetadataTags(ADDRESS)
    }

    @Test
    fun `a told address whose tags cannot be read stays and uses up no other one`() = test {
        givenToldAddress()
        sut = createSut()
        sut.loadFromCache()
        whenever { preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, true) }
            .thenReturn(Result.failure(IOException("disk")))

        assertTrue(sut.refreshReusableReceiveAddress().isFailure)

        assertEquals(ADDRESS, sut.walletState.value.onchainAddress)
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `a wipe while the tags are saved ends the refresh, and the next address still comes by itself`() = test {
        givenToldAddress()
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull())).thenReturn(Result.failure(WipeIncomplete()))
        sut = createSut()
        sut.loadFromCache()
        var wipes = 0
        whenever { preActivityMetadataRepo.addPreActivityMetadata(any(), any()) }.doSuspendableAnswer {
            wipes++
            sut.wipeWallet()
            Result.success(Unit)
        }

        assertTrue(sut.refreshReusableReceiveAddress().isFailure)
        assertEquals(1, wipes)

        // The same when the wallet hands out addresses again, twice
        repeat(2) { round ->
            givenToldAddress()
            sut.setOnchainAddress(ADDRESS)
            onchainReadiness.update { it.copy(isScanRunning = false) }
            testScheduler.runCurrent()
            assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
            assertEquals(2 + round, wipes)
            onchainReadiness.update { it.copy(isScanRunning = true) }
            testScheduler.runCurrent()
        }
    }

    @Test
    fun `the tags on the screen count for the address that follows a listed payment`() = test {
        val rows = givenTagRows(taggedMetadata(ADDRESS, "rent").copy(tags = emptyList()))
        sut.loadFromCache()
        sut.addTagToSelected("rent").getOrThrow()
        // The wallet moved the tags to the payment it lists, and the saved address was forgotten
        rows.clear()
        cached = cached.copy(onchainAddress = "")

        sut.replacePaidReceiveAddress(ADDRESS).getOrThrow()

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertEquals(listOf("rent"), rows.getValue(ADDRESS_NEW).tags)
    }

    @Test
    fun `an address paid without being told leaves the screen while there is no other one`() = test {
        keepCache(AppCacheData(onchainAddress = ADDRESS, bip21 = "bitcoin:$ADDRESS"))
        sut = createSut()
        sut.loadFromCache()
        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress())
            .thenReturn(Result.failure(OnchainWalletScanOwed()))

        assertTrue(sut.replacePaidReceiveAddress(ADDRESS).isFailure)

        assertEquals("", sut.walletState.value.onchainAddress)
    }

    @Test
    fun `a payment told for an earlier address keeps the shown one`() = test {
        givenToldAddress()
        cached = cached.copy(onchainAddress = ADDRESS_NEW, bip21 = "bitcoin:$ADDRESS_NEW")
        sut = createSut()
        sut.loadFromCache()

        assertTrue(sut.refreshReceiveState().isSuccess)

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `a payment to an earlier receive address keeps the shown one`() = test {
        sut.setOnchainAddress(ADDRESS_NEW)
        sut.setBolt11(INVOICE)
        sut.setBip21("bitcoin:$ADDRESS_NEW?lightning=$INVOICE")

        sut.replacePaidReceiveAddress(ADDRESS).getOrThrow()

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS_NEW))
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
        verify(coreService, never()).isAddressUsed(any())
    }

    @Test
    fun `refreshBip21 should create a fresh invoice after PaymentReceived invalidates the old one`() = test {
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState(channels = channels)))
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.success(INVOICE_REPLACEMENT))
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        sut.setBip21("bitcoin:$ADDRESS?lightning=$INVOICE")

        sut.refreshBip21ForEvent(
            PaymentEvent.Received(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )
        assertEquals("", sut.walletState.value.bolt11)

        sut.refreshBip21()

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.bip21.contains(INVOICE_REPLACEMENT))
    }

    @Test
    fun `completed wallet reset publishes current credential absence with clear recovery`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut.setWalletExistsState()
        testScheduler.runCurrent()
        val attempt = "00000000-0000-0000-0000-000000000001"
        profileRemovalStore.withAccess(attempt, ProfileRemovalScope.WALLET_WIPE) {
            profileRemovalStore.begin(attempt)
            testScheduler.runCurrent()
            assertEquals(WalletResetRecovery.Pending(attempt), sut.walletState.value.walletResetRecovery)
            assertTrue(sut.walletState.value.walletExists)

            whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(false)
            profileRemovalStore.complete(attempt)
            testScheduler.runCurrent()

            assertEquals(WalletResetRecovery.Clear, sut.walletState.value.walletResetRecovery)
            assertFalse(sut.walletState.value.walletExists)
        }
    }

    @Test
    fun `unreadable wallet presence keeps completed reset unavailable until refresh`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut.setWalletExistsState()
        testScheduler.runCurrent()
        val attempt = "00000000-0000-0000-0000-000000000002"
        profileRemovalStore.withAccess(attempt, ProfileRemovalScope.WALLET_WIPE) {
            profileRemovalStore.begin(attempt)
            testScheduler.runCurrent()
            whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer { throw error }
            profileRemovalStore.complete(attempt)
            testScheduler.runCurrent()

            assertEquals(WalletResetRecovery.Unavailable, sut.walletState.value.walletResetRecovery)
            assertTrue(sut.walletState.value.walletExists)

            sut.resetState()
            assertEquals(WalletResetRecovery.Unavailable, sut.walletState.value.walletResetRecovery)
            assertTrue(sut.walletState.value.walletExists)

            doReturn(false).whenever(keychain).exists(Keychain.Key.BIP39_MNEMONIC.name)
            sut.refreshWalletResetRecovery()
            testScheduler.runCurrent()
            assertEquals(WalletResetRecovery.Clear, sut.walletState.value.walletResetRecovery)
            assertFalse(sut.walletState.value.walletExists)
        }
    }

    @Test
    fun `refreshBip21 keeps the request and creates a new invoice for its amount`() = test {
        stubReceiveInvoices(INVOICE, INVOICE_REPLACEMENT)
        sut.setOnchainAddress(ADDRESS)
        sut.addTagToSelected(ACTIVITY_TAG).getOrThrow()
        sut.updateBip21Invoice(SATS, "note").getOrThrow()
        assertEquals(INVOICE, sut.walletState.value.bolt11)

        sut.refreshBip21().getOrThrow()

        val state = sut.walletState.value
        assertEquals(SATS, state.bip21AmountSats)
        assertEquals("note", state.bip21Description)
        assertEquals(listOf(ACTIVITY_TAG), state.selectedTags)
        assertEquals(INVOICE_REPLACEMENT, state.bolt11)
        assertEquals("bitcoin:$ADDRESS?amount=0.00001&message=note&lightning=$INVOICE_REPLACEMENT", state.bip21)
        assertFalse(state.hasReceiveInvoiceError)
        verify(lightningRepo, times(2)).createInvoice(eq(SATS), eq("note"), any(), any())
        verify(lightningRepo, never()).createInvoice(eq(null), any(), any(), any())
    }

    @Test
    fun `refreshBip21 keeps a cleared amount cleared`() = test {
        stubReceiveInvoices(INVOICE, INVOICE_REPLACEMENT, INVOICE)
        sut.setOnchainAddress(ADDRESS)
        sut.updateBip21Invoice(SATS, "note").getOrThrow()
        sut.updateBip21Invoice(0uL, "").getOrThrow()

        sut.refreshBip21().getOrThrow()

        val state = sut.walletState.value
        assertEquals(null, state.bip21AmountSats)
        assertEquals("", state.bip21Description)
        assertEquals(INVOICE, state.bolt11)
        assertEquals("bitcoin:$ADDRESS?lightning=$INVOICE", state.bip21)
        verify(lightningRepo, times(1)).createInvoice(eq(SATS), any(), any(), any())
        verify(lightningRepo, times(2)).createInvoice(eq(null), eq(""), any(), any())
        verify(lightningRepo, never()).createInvoice(eq(0uL), any(), any(), any())
    }

    @Test
    fun `refreshBip21 creates an amountless invoice after the request is reset`() = test {
        stubReceiveInvoices(INVOICE, INVOICE_REPLACEMENT)
        sut.setOnchainAddress(ADDRESS)
        sut.updateBip21Invoice(SATS, "note").getOrThrow()

        sut.resetReceiveRequest()
        sut.refreshBip21().getOrThrow()

        val state = sut.walletState.value
        assertEquals(null, state.bip21AmountSats)
        assertEquals("", state.bip21Description)
        assertEquals(INVOICE_REPLACEMENT, state.bolt11)
        assertEquals("bitcoin:$ADDRESS?lightning=$INVOICE_REPLACEMENT", state.bip21)
        verify(lightningRepo).createInvoice(eq(null), eq(""), any(), any())
    }

    @Test
    fun `refreshBip21 creates an amountless invoice after the paid request is closed`() = test {
        stubReceiveInvoices(INVOICE, INVOICE_REPLACEMENT)
        sut.setOnchainAddress(ADDRESS)
        sut.updateBip21Invoice(SATS, "note").getOrThrow()

        sut.refreshBip21ForEvent(
            PaymentEvent.Received(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1_000_000uL,
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )
        assertEquals("", sut.walletState.value.bolt11)
        sut.resetReceiveRequest()
        sut.refreshBip21().getOrThrow()

        val state = sut.walletState.value
        assertEquals(null, state.bip21AmountSats)
        assertEquals(INVOICE_REPLACEMENT, state.bolt11)
        assertEquals("bitcoin:$ADDRESS?lightning=$INVOICE_REPLACEMENT", state.bip21)
        verify(lightningRepo, times(1)).createInvoice(eq(SATS), any(), any(), any())
    }

    @Test
    fun `refreshReceiveState still resets the request when receive opens`() = test {
        stubReceiveInvoices(INVOICE, INVOICE_REPLACEMENT)
        sut.setOnchainAddress(ADDRESS)
        sut.updateBip21Invoice(SATS, "note").getOrThrow()

        sut.refreshReceiveState().getOrThrow()

        val state = sut.walletState.value
        assertEquals(null, state.bip21AmountSats)
        assertEquals("", state.bip21Description)
        assertEquals("bitcoin:$ADDRESS?lightning=$INVOICE_REPLACEMENT", state.bip21)
    }

    @Test
    fun `refreshBip21 flags the error and keeps the request when the new invoice fails`() = test {
        stubReceiveInvoices(INVOICE)
        sut.setOnchainAddress(ADDRESS)
        sut.updateBip21Invoice(SATS, "note").getOrThrow()
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.failure(error))

        assertTrue(sut.refreshBip21().isFailure)

        val state = sut.walletState.value
        assertTrue(state.hasReceiveInvoiceError)
        assertEquals(SATS, state.bip21AmountSats)
        assertEquals("note", state.bip21Description)
    }

    @Test
    fun `refreshBip21 keeps the savings request when the address check and new invoice fail`() = test {
        stubReceiveInvoices(INVOICE)
        sut.setOnchainAddress(ADDRESS)
        sut.updateBip21Invoice(SATS, "note").getOrThrow()
        whenever(coreService.isAddressUsed(any())).doSuspendableAnswer { throw AppError("electrum unavailable") }
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.failure(error))
        val states = mutableListOf<WalletState>()
        sut.walletState.onEach { states.add(it) }.launchIn(backgroundScope)
        states.clear()

        assertTrue(sut.refreshBip21().isFailure)

        val savingsRequest = "bitcoin:$ADDRESS?amount=0.00001&message=note"
        val state = sut.walletState.value
        assertTrue(state.hasReceiveInvoiceError)
        assertEquals(savingsRequest, getSavingsCopyText(state.bip21, state.onchainAddress))
        assertTrue(states.isNotEmpty())
        states.forEach {
            assertEquals(savingsRequest, getSavingsCopyText(it.bip21, it.onchainAddress))
            listOf(ReceiveTab.AUTO, ReceiveTab.SPENDING).forEach { tab ->
                val invoice = getInvoiceForTab(
                    tab = tab,
                    bip21 = it.bip21,
                    bolt11 = it.bolt11,
                    canShowBolt11 = true,
                    onchainAddress = it.onchainAddress,
                    isReceiveInvoiceUpdating = it.isReceiveInvoiceUpdating,
                )
                val nearby = nearbyReceiveRequest(tab, invoice, it.hasReceiveInvoiceError, it.isReceiveInvoiceUpdating)
                assertEquals(null, nearby)
            }
        }
    }

    @Test
    fun `loadFromCache exposes the payment hash of the cached invoice and settling clears it`() = test {
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(bolt11 = INVOICE, bolt11PaymentHash = "cachedHash", onchainAddress = ADDRESS)),
        )
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        sut = createSut()
        sut.loadFromCache()
        assertEquals("cachedHash", sut.walletState.value.bolt11PaymentHash)

        sut.refreshBip21ForEvent(
            PaymentEvent.Received(
                paymentId = "testPaymentId",
                paymentHash = "cachedHash",
                amountMsat = 1_000_000uL,
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )

        assertEquals("", sut.walletState.value.bolt11)
        assertEquals("", sut.walletState.value.bolt11PaymentHash)
    }

    @Test
    fun `loadFromCache parses the payment hash of an invoice cached without one`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(bolt11 = INVOICE, onchainAddress = ADDRESS)))
        sut = createSut()

        sut.loadFromCache()

        assertEquals("parsedHashOf$INVOICE", sut.walletState.value.bolt11PaymentHash)
    }

    private suspend fun stubReceiveInvoices(vararg invoices: String) {
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState(channels = channels)))
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any()))
            .thenReturn(Result.success(invoices.first()), *invoices.drop(1).map { Result.success(it) }.toTypedArray())
    }

    @Test
    fun `wipeWallet should call use case`() = test {
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull())).thenReturn(Result.success(Unit))

        val result = sut.wipeWallet()

        assertTrue(result.isSuccess)
        verify(wipeWalletUseCase).invoke(any(), any(), any(), isNull())
    }

    @Test
    fun `wipeWallet re-reads wallet existence when the wipe is incomplete`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull())).thenReturn(Result.failure(WipeIncomplete()))

        val result = sut.wipeWallet()

        assertTrue(result.isFailure)
        assertTrue(sut.walletState.value.walletExists)
    }

    @Test
    fun `canceled wipe refreshes acknowledged credential erasure without claiming completion`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut.setWalletExistsState()
        assertTrue(sut.walletState.value.walletExists)
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull())).thenAnswer {
            whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(false)
            throw CancellationException("Canceled after credential erasure")
        }
        assertFailsWith<CancellationException> { sut.wipeWallet() }
        assertFalse(sut.walletState.value.walletExists)
    }

    @Test
    fun `wipeWallet should return failure when use case fails`() = test {
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull())).thenReturn(Result.failure(error))

        val result = sut.wipeWallet()

        assertTrue(result.isFailure)
    }

    @Test
    fun `getAddresses should call ldk address infos with P2WPKH by default`() = test {
        val result = sut.getAddresses()

        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrNull()?.size)
        assertTrue(result.getOrNull()?.firstOrNull()?.path?.startsWith("m/84'") == true)
        verify(lightningRepo).addressInfosForType(AddressType.P2WPKH, isChange = false, startIndex = 0, count = 20)
    }

    @Test
    fun `getAddresses should call ldk address infos with P2TR when addressType is Taproot`() = test {
        val result = sut.getAddresses(addressType = AddressType.P2TR)

        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrNull()?.size)
        assertTrue(result.getOrNull()?.firstOrNull()?.path?.startsWith("m/86'") == true)
        verify(lightningRepo).addressInfosForType(AddressType.P2TR, isChange = false, startIndex = 0, count = 20)
    }

    @Test
    fun `getAddresses should derive addresses from mnemonic when ldk address infos are unavailable`() = test {
        whenever { lightningRepo.addressInfosForType(any(), any(), any(), any()) }
            .thenReturn(Result.failure(ServiceError.NodeNotStarted()))
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(keychain.loadString(Keychain.Key.BIP39_PASSPHRASE.name)).thenReturn(null)
        whenever(
            onchainService.deriveBitcoinAddresses(
                mnemonicPhrase = "test mnemonic",
                derivationPathStr = "m/84'/1'/0'",
                network = Network.REGTEST,
                bip39Passphrase = null,
                isChange = false,
                startIndex = 3u,
                count = 2u,
            ),
        ).thenReturn(
            GetAddressesResponse(
                listOf(
                    GetAddressResponse(
                        address = "bc1qfallback0000000000000000000000000000000",
                        path = "m/84'/0'/0'/0/3",
                        publicKey = "public-key",
                    ),
                    GetAddressResponse(
                        address = "bc1qfallback1111111111111111111111111111111",
                        path = "m/84'/0'/0'/0/4",
                        publicKey = "public-key",
                    ),
                ),
            ),
        )

        val result = sut.getAddresses(startIndex = 3, count = 2)

        assertTrue(result.isSuccess, result.exceptionOrNull()?.stackTraceToString().orEmpty())
        val addresses = result.getOrThrow()
        assertEquals(2, addresses.size)
        assertEquals("bc1qfallback0000000000000000000000000000000", addresses[0].address)
        assertEquals(3, addresses[0].index)
        assertEquals("m/84'/1'/0'/0/3", addresses[0].path)
        assertEquals("bc1qfallback1111111111111111111111111111111", addresses[1].address)
        assertEquals(4, addresses[1].index)
        assertEquals("m/84'/1'/0'/0/4", addresses[1].path)
        verify(onchainService).deriveBitcoinAddresses(
            mnemonicPhrase = "test mnemonic",
            derivationPathStr = "m/84'/1'/0'",
            network = Network.REGTEST,
            bip39Passphrase = null,
            isChange = false,
            startIndex = 3u,
            count = 2u,
        )
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun `connection recovery admits the newly published restored wallet`() = test {
        var hasSeed = false
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer { hasSeed }
        whenever { keychain.saveString(eq(Keychain.Key.BIP39_MNEMONIC.name), any()) }.doSuspendableAnswer {
            hasSeed = true
        }
        val observed = async(UnconfinedTestDispatcher(testScheduler)) {
            sut.walletState.first { it.walletExists }
            runCatching { connectionRecovery.captureRuntimeOwner() }
        }
        sut.restoreWallet("restored-mnemonic", null).getOrThrow()
        assertTrue(observed.await().isSuccess)
    }

    @Test
    fun `an address handed out before a wipe is not kept after it`() = test {
        cached = AppCacheData()
        val handOut = CompletableDeferred<Unit>()
        whenever(privatePaykitAddressReservationRepo.nextReusableReceiveAddress()).doSuspendableAnswer {
            handOut.await()
            Result.success(ADDRESS_NEW)
        }
        val refresh = async { sut.refreshReusableReceiveAddress() }
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()

        givenWipeResetsTheWallet()
        sut.wipeWallet().getOrThrow()
        handOut.complete(Unit)

        assertTrue(refresh.await().isFailure)
        assertEquals("", cached.onchainAddress)
        assertEquals("", sut.walletState.value.onchainAddress)
        // The next wallet gets its own
        sut.newAddress().getOrThrow()
        assertEquals(ADDRESS_NEW, cached.onchainAddress)
    }

    @Test
    fun `an address asked for while a wipe runs is not kept`() = test {
        cached = AppCacheData()
        var asked: Result<String>? = null
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull())).doSuspendableAnswer {
            asked = sut.newAddress()
            Result.success(Unit)
        }

        sut.wipeWallet().getOrThrow()

        assertTrue(assertNotNull(asked).isFailure)
        assertEquals("", cached.onchainAddress)
        assertEquals("", sut.walletState.value.onchainAddress)
    }

    @Test
    fun `an invoice made before a wipe that ends early is not kept, nor its tags`() = test {
        sut.setOnchainAddress(ADDRESS)
        whenever(lightningRepo.getChannels()).thenReturn(channels)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState(channels = channels)))
        whenever(sparkRepo.canReceive()).thenReturn(true)
        val made = CompletableDeferred<Unit>()
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            made.await()
            Result.success(INVOICE)
        }
        val update = async { sut.updateBip21Invoice(SATS, "before") }
        verify(lightningRepo).createInvoice(anyOrNull(), any(), any(), any())

        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull())).thenReturn(Result.failure(WipeIncomplete()))
        assertTrue(sut.wipeWallet().isFailure)
        made.complete(Unit)

        assertTrue(update.await().isFailure)
        assertEquals("", cached.bolt11)
        assertEquals("", sut.walletState.value.bolt11)
        verify(preActivityMetadataRepo, never()).addPreActivityMetadata(any(), any())
    }

    @Test
    fun `tags read before a wipe are not saved after it`() = test {
        sut.setOnchainAddress(ADDRESS)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).thenReturn(Result.success(INVOICE))
        givenWipeResetsTheWallet()
        var hasWiped = false
        whenever(preActivityMetadataRepo.getPreActivityMetadata(any(), any())).doSuspendableAnswer {
            if (!hasWiped && sut.walletState.value.bolt11 == INVOICE) {
                hasWiped = true
                sut.wipeWallet().getOrThrow()
            }
            Result.success(null)
        }
        var isSaved = false
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any(), any())).doSuspendableAnswer {
            isSaved = it.getArgument<() -> Boolean>(1)()
            Result.success(Unit)
        }

        assertTrue(sut.updateBip21Invoice(SATS, "before").isFailure)

        assertTrue(hasWiped)
        assertFalse(isSaved)
    }

    @Test
    fun `a payment request built before a wipe is not kept after it`() = test {
        val reading = CompletableDeferred<Unit>()
        whenever(cacheStore.setBip21(any(), any())).doSuspendableAnswer {
            reading.await()
            if (it.getArgument<() -> Boolean>(1)()) cached = cached.copy(bip21 = it.getArgument(0))
        }
        val update = async { runCatching { sut.setBip21("bitcoin:$ADDRESS") } }

        givenWipeResetsTheWallet()
        sut.wipeWallet().getOrThrow()
        reading.complete(Unit)

        assertTrue(update.await().isFailure)
        assertEquals("", cached.bip21)
        assertEquals("", sut.walletState.value.bip21)
    }

    @Test
    fun `an old refresh does not clear the address of the next wallet`() = test {
        val calls = listOf<suspend () -> Result<Unit>>(
            { sut.replaceReusableReceiveAddress() },
            { sut.refreshReceiveAddressAfterTypeChange() },
        )
        for (call in calls) {
            sut = createSut()
            sut.setOnchainAddress(ADDRESS)
            whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
            whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
            whenever(privatePaykitAddressReservationRepo.isUnavailableForReusableReceive(ADDRESS)).thenReturn(true)
            sut.setWalletExistsState()
            givenWipeResetsTheWallet()
            var hasWiped = false
            // The old refresh waits here while the wallet is replaced
            whenever(cacheStore.update(any())).doSuspendableAnswer {
                if (!hasWiped) {
                    hasWiped = true
                    sut.wipeWallet().getOrThrow()
                    cached = AppCacheData(onchainAddress = "next")
                }
                cached = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cached)
            }

            assertTrue(call().isFailure)

            assertTrue(hasWiped)
            assertEquals("next", cached.onchainAddress)
        }
    }

    @Test
    fun `an update that fails after a wipe shows no error and no tag in the next wallet`() = test {
        sut.setOnchainAddress(ADDRESS)
        whenever(sparkRepo.canReceive()).thenReturn(true)
        givenWipeResetsTheWallet()
        whenever(lightningRepo.createInvoice(anyOrNull(), any(), any(), any())).doSuspendableAnswer {
            sut.wipeWallet().getOrThrow()
            Result.failure(error)
        }
        val calls = listOf<suspend () -> Result<Unit>>(
            { sut.updateBip21Invoice(SATS, "before") },
            { sut.refreshBip21() },
            { sut.refreshReceiveState() },
            { sut.retryReceiveInvoice() },
        )
        for (call in calls) {
            assertTrue(call().isFailure)
            assertFalse(sut.walletState.value.hasReceiveInvoiceError)
        }

        sut.setOnchainAddress(ADDRESS)
        whenever(preActivityMetadataRepo.addPreActivityMetadataTags(any(), any(), any())).doSuspendableAnswer {
            sut.wipeWallet().getOrThrow()
            Result.success(Unit)
        }
        sut.addTagToSelected(ACTIVITY_TAG)
        assertTrue(sut.walletState.value.selectedTags.isEmpty())
    }

    @Test
    fun `an app that died between the keychain wipe and the reset of the cache shows no old address`() = test {
        whenever(onchainService.generateMnemonic()).thenReturn("new mnemonic")
        val setups = listOf<suspend () -> Result<Unit>>(
            { sut.createWallet(null) },
            { sut.restoreWallet("other mnemonic", null) },
        )
        for (setup in setups) {
            // The next process: no seed, and the cache is still that of the wallet before
            cached = AppCacheData(onchainAddress = ADDRESS, bip21 = "bitcoin:$ADDRESS", bolt11 = INVOICE)
            sut = createSut()
            sut.loadFromCache()

            setup().getOrThrow()

            assertEquals(listOf("", "", ""), listOf(cached.onchainAddress, cached.bip21, cached.bolt11))
            assertEquals("", sut.walletState.value.onchainAddress)
            sut.refreshReusableReceiveAddress().getOrThrow()
            assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        }
    }

    private suspend fun givenWipeResetsTheWallet() {
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull())).doSuspendableAnswer {
            cached = AppCacheData()
            it.getArgument<() -> Unit>(1)()
            Result.success(Unit)
        }
    }
}
