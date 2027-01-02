package to.bitkit.repositories

import app.cash.turbine.test
import com.synonym.bitkitcore.AddressType
import com.synonym.bitkitcore.FeeRates
import com.synonym.bitkitcore.GetAddressResponse
import com.synonym.bitkitcore.GetAddressesResponse
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.OnChainInvoice
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.Scanner
import kotlinx.collections.immutable.ImmutableList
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
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.ChannelDetails
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.Network
import org.lightningdevkit.ldknode.PaymentFailureReason
import org.lightningdevkit.ldknode.SyncType
import org.lightningdevkit.ldknode.TransactionDetails
import org.lightningdevkit.ldknode.WordCount
import org.lightningdevkit.ldknode.generateEntropyMnemonic
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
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
import to.bitkit.data.WalletResetRecovery
import to.bitkit.data.backup.VssClientCoordinator
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.di.json
import to.bitkit.ext.nowTimestamp
import to.bitkit.ext.totalNextOutboundHtlcLimitSats
import to.bitkit.models.BalanceState
import to.bitkit.models.HwWallet
import to.bitkit.models.HwWalletBalance
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.TransportType
import to.bitkit.models.WalletScope
import to.bitkit.repositories.LightningRepo.SyncRun
import to.bitkit.repositories.LightningRepo.SyncRuns
import to.bitkit.security.WipeCoordinator
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.CoreService
import to.bitkit.services.FetchedFeeRates
import to.bitkit.services.OnchainService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.test.idleSparkRepo
import to.bitkit.ui.screens.wallets.receive.ReceiveTab
import to.bitkit.ui.screens.wallets.receive.getInvoiceForTab
import to.bitkit.ui.screens.wallets.receive.getSavingsCopyText
import to.bitkit.ui.screens.wallets.receive.nearbyReceiveRequest
import to.bitkit.usecases.DeriveBalanceStateUseCase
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WalletRepoTest : BaseUnitTest() {
    private lateinit var sut: WalletRepo

    private val keychain = mock<Keychain>()
    private val sparkRepo = idleSparkRepo()
    private val coreService = mock<CoreService>()
    private val settingsStore = mock<SettingsStore>()
    private val lightningRepo = mock<LightningRepo>()
    private val syncRuns = MutableStateFlow(SyncRuns())
    private val cacheStore = mock<CacheStore>()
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

    companion object Fixtures {
        const val ACTIVITY_TAG = "testTag"
        const val ADDRESS = "bc1qTest"
        const val ADDRESS_NEW = "newAddress"
        const val INVOICE = "testInvoice"
        const val INVOICE_REPLACEMENT = "replacementInvoice"
        const val SATS = 1000uL
        const val PAYER = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        const val OTHER_PAYER = "pubky4rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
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
        private val channelReady = Event.ChannelReady(
            channelId = "testChannelId",
            userChannelId = "testUserChannelId",
            counterpartyNodeId = null,
            fundingTxo = null,
        )
    }

    @Before
    fun setUp() = runBlocking {
        whenever(coreService.decode(INVOICE)).thenReturn(Scanner.Lightning(lightningInvoice(INVOICE)))
        whenever(coreService.decode(INVOICE_REPLACEMENT))
            .thenReturn(Scanner.Lightning(lightningInvoice(INVOICE_REPLACEMENT)))
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(bolt11 = "", onchainAddress = ADDRESS)))
        whenever { cacheStore.update(any()) }.thenReturn(Unit)
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever(lightningRepo.syncRuns).thenReturn(syncRuns)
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
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull())).thenReturn(Result.success(BalanceState()))

        whenever(coreService.onchain).thenReturn(onchainService)
        whenever(preActivityMetadataRepo.addPreActivityMetadataTags(any(), any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.removePreActivityMetadataTags(any(), any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.getPreActivityMetadata(any(), any())).thenReturn(Result.success(null))
        whenever(preActivityMetadataRepo.upsertPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.addPreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.resetPreActivityMetadataTags(any())).thenReturn(Result.success(Unit))
        whenever(preActivityMetadataRepo.deletePreActivityMetadata(any())).thenReturn(Result.success(Unit))
        whenever { lightningRepo.addressInfosForType(any(), any(), any(), any()) }
            .thenReturn(
                Result.success(
                    listOf(
                        AddressDerivationInfo(
                            address = "bc1qxy2kgdygjrsqtzq2n0yrf2493p83kkfjhx0wlh",
                            index = 0,
                        ),
                    ),
                ),
            )
        sut = createSut()
    }

    private fun createSut(
        dispatcher: CoroutineDispatcher = testDispatcher,
        reservationRepo: PrivatePaykitAddressReservationRepo = privatePaykitAddressReservationRepo,
        spark: SparkRepo = sparkRepo,
        balances: DeriveBalanceStateUseCase = deriveBalanceStateUseCase,
        cache: CacheStore = cacheStore,
    ) = WalletRepo(
        bgDispatcher = dispatcher,
        keychain = keychain,
        coreService = coreService,
        settingsStore = settingsStore,
        lightningRepo = lightningRepo,
        cacheStore = cache,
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
    )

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

    private fun stubNodeWithSavings(fee: () -> CompletableDeferred<ULong>) {
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        whenever { lightningRepo.getChannelFundableBalance() }.thenReturn(90_000uL)
        val rates = FetchedFeeRates(FeeRates(fast = 3u, mid = 2u, slow = 1u), isFresh = true)
        whenever { lightningRepo.fetchFeeRates() }.thenReturn(Result.success(rates))
        whenever { lightningRepo.estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull()) }
            .doSuspendableAnswer { Result.success(fee().await()) }
    }

    private fun stubNodeBalances(lightningSats: ULong, savingsSats: ULong = 80_000uL) {
        val balances = BalanceDetails(
            totalOnchainBalanceSats = 100_000uL,
            spendableOnchainBalanceSats = savingsSats,
            totalAnchorChannelsReserveSats = 0uL,
            totalLightningBalanceSats = lightningSats,
            lightningBalances = emptyList(),
            pendingBalancesFromChannelClosures = emptyList(),
        )
        whenever { lightningRepo.getBalancesAsync() }.thenReturn(Result.success(balances))
    }

    private fun balancesFromNode() = DeriveBalanceStateUseCase(
        bgDispatcher = testDispatcher,
        lightningRepo = lightningRepo,
        transferRepo = transferRepo,
        settingsStore = settingsStore,
        hwWalletRepo = hwWalletRepo,
        sparkRepo = sparkRepo,
        sparkExitRepo = sparkExitRepo,
    )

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
        verify(deriveBalanceStateUseCase, never()).invoke()

        readable = true
        sut.setWalletExistsState()
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase).invoke()
        clearInvocations(deriveBalanceStateUseCase)

        sparkState.update { it.copy(balanceSats = 9_000uL) }
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase).invoke()

        // Reset preserves wallet presence until the wipe refreshes it from the keychain.
        sut.resetState()
        whenever(keychain.exists(mnemonic)).thenReturn(false)
        sut.setWalletExistsState()
        testScheduler.runCurrent()
        assertFalse(sut.walletState.value.walletExists)
        clearInvocations(deriveBalanceStateUseCase)
        sparkState.update { it.copy(balanceSats = 10_000uL) }
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase, never()).invoke()
    }

    @Test
    fun `payments that succeed during a balance read share one more read`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        val release = CompletableDeferred<Unit>()
        var reads = 0
        sut = createSut()
        sut.syncBalances()
        whenever(deriveBalanceStateUseCase.invoke(anyOrNull())).doSuspendableAnswer {
            if (reads++ == 0) release.await()
            Result.success(BalanceState())
        }
        val succeeded = NodeEventUpdate(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL))

        events.emit(succeeded)
        testScheduler.runCurrent()
        assertEquals(1, reads)

        repeat(90) { events.emit(succeeded) }
        testScheduler.runCurrent()
        assertEquals(1, reads)

        release.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(2, reads)
    }

    @Test
    fun `a payment that was sent or received shows the new balance and one that failed doesn't`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        stubNodeWithSavings { CompletableDeferred(SATS) }
        stubNodeBalances(lightningSats = 50_000uL)
        sut = createSut(balances = balancesFromNode())
        sut.syncBalances()

        stubNodeBalances(lightningSats = 40_000uL)
        events.emit(NodeEventUpdate(Event.PaymentFailed("payment", "hash", PaymentFailureReason.UNEXPECTED_ERROR)))
        testScheduler.runCurrent()
        assertEquals(50_000uL, sut.balanceState.value.totalLightningSats)

        events.emit(NodeEventUpdate(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL)))
        testScheduler.runCurrent()
        assertEquals(40_000uL, sut.balanceState.value.totalLightningSats)

        stubNodeBalances(lightningSats = 41_000uL)
        events.emit(NodeEventUpdate(Event.PaymentReceived("received", "other", 1_000_000uL, emptyList())))
        testScheduler.runCurrent()
        assertEquals(41_000uL, sut.balanceState.value.totalLightningSats)
    }

    @Test
    fun `a balance read refused while the wallet is replaced does not end the later ones`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        sut = createSut()
        sut.syncBalances()
        clearInvocations(deriveBalanceStateUseCase)
        val succeeded = NodeEventUpdate(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL))

        vssClients.withSuspendedClients(shutdown = {}) {
            events.emit(succeeded)
            testScheduler.runCurrent()
            verify(deriveBalanceStateUseCase, never()).invoke(anyOrNull())
        }

        events.emit(succeeded)
        testScheduler.runCurrent()
        verify(deriveBalanceStateUseCase).invoke(anyOrNull())
    }

    @Test
    fun `the read after a payment keeps what only savings change until the next ordinary read`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        var fee = CompletableDeferred(SATS)
        stubNodeWithSavings { fee }
        stubNodeBalances(lightningSats = 50_000uL)
        sut = createSut(balances = balancesFromNode())
        sut.syncBalances()
        val before = sut.balanceState.value
        assertEquals(89_000uL, before.channelFundableBalance)
        assertEquals(79_000uL, before.maxSendOnchainSats)

        // From here on no fee request answers.
        fee = CompletableDeferred()
        clearInvocations(lightningRepo)
        for (lightningSats in listOf(40_000uL, 30_000uL)) {
            stubNodeBalances(lightningSats)
            events.emit(NodeEventUpdate(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL)))
            testScheduler.runCurrent()
            assertEquals(before.copy(totalLightningSats = lightningSats), sut.balanceState.value)
        }
        verify(lightningRepo, never()).fetchFeeRates()
        verify(lightningRepo, never()).estimateSendAllFee(anyOrNull(), anyOrNull(), anyOrNull())
        verify(lightningRepo, never()).getChannelFundableBalance()

        fee = CompletableDeferred(2_000uL)
        whenever(lightningRepo.getChannelFundableBalance()).thenReturn(70_000uL)
        stubNodeBalances(lightningSats = 30_000uL, savingsSats = 60_000uL)
        sut.syncBalances()
        assertEquals(68_000uL, sut.balanceState.value.channelFundableBalance)
        assertEquals(58_000uL, sut.balanceState.value.maxSendOnchainSats)
    }

    @Test
    fun `a payment before there is a live balance reads nothing, the start's read brings it`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        val fee = CompletableDeferred<ULong>()
        stubNodeWithSavings { fee }
        stubNodeBalances(lightningSats = 50_000uL)
        sut = createSut(balances = balancesFromNode())
        val succeeded = NodeEventUpdate(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL))

        events.emit(succeeded)
        testScheduler.runCurrent()
        verify(lightningRepo, never()).getBalancesAsync()
        assertEquals(BalanceState(), sut.balanceState.value)

        // One that succeeds while the start's read waits for its fee request is read after it.
        val startRead = launch { sut.syncBalances() }
        testScheduler.runCurrent()
        stubNodeBalances(lightningSats = 40_000uL)
        events.emit(succeeded)
        testScheduler.runCurrent()
        fee.complete(SATS)
        startRead.join()
        testScheduler.runCurrent()

        assertEquals(40_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(89_000uL, sut.balanceState.value.channelFundableBalance)
        verify(lightningRepo).getChannelFundableBalance()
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

        verify(deriveBalanceStateUseCase).invoke()
    }

    @Test
    fun `Spark balance changes update spending while the node is stopped`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(
            Result.success(
                BalanceDetails(
                    totalOnchainBalanceSats = 50_000uL,
                    spendableOnchainBalanceSats = 0uL,
                    totalAnchorChannelsReserveSats = 0uL,
                    totalLightningBalanceSats = 20_000uL,
                    lightningBalances = emptyList(),
                    pendingBalancesFromChannelClosures = emptyList(),
                ),
            ),
        )
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(lightningRepo.getChannelFundableBalance()).thenReturn(0uL)
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        val sparkState =
            MutableStateFlow(SparkState(isReady = true, balanceSats = 99_865uL, pendingDepositSats = 600uL))
        val spark = sparkRepoWith(sparkState)
        val balances = DeriveBalanceStateUseCase(
            bgDispatcher = testDispatcher,
            lightningRepo = lightningRepo,
            transferRepo = transferRepo,
            settingsStore = settingsStore,
            hwWalletRepo = hwWalletRepo,
            sparkRepo = spark,
            sparkExitRepo = sparkExitRepo,
        )
        sut = createSut(spark = spark, balances = balances)
        testScheduler.runCurrent()
        assertEquals(119_865uL, sut.balanceState.value.totalLightningSats)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Stopped)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(
            Result.failure(NodeNotRunningError("getBalancesAsync", NodeLifecycleState.Stopped)),
        )
        for (remaining in listOf(98_659uL, 97_653uL, 0uL)) {
            sparkState.update { it.copy(balanceSats = remaining, pendingDepositSats = 100uL) }
            testScheduler.runCurrent()

            assertEquals(20_000uL + remaining, sut.balanceState.value.totalLightningSats)
            assertEquals(50_000uL, sut.balanceState.value.totalOnchainSats)
            assertEquals(100uL, sut.balanceState.value.balanceInTransferToSpending)
            assertEquals(SparkFees.sendableSats(remaining), sut.balanceState.value.maxSendLightningSats)
            verify(cacheStore).cacheBalance(sut.balanceState.value)
        }
        sparkState.update { it.copy(keptBalanceSats = 97_653uL) }
        testScheduler.runCurrent()
        assertEquals(117_653uL, sut.balanceState.value.totalLightningSats)
        assertEquals(0uL, sut.balanceState.value.maxSendLightningSats)
    }

    @Test
    fun `Spark balance changes after a finished exit update spending while the node start times out`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sparkExitState.value = SparkExitState(record = SparkExitFixtures.record(SparkExitRecord.Phase.Done))
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(
            Result.success(
                BalanceDetails(
                    totalOnchainBalanceSats = 50_000uL,
                    spendableOnchainBalanceSats = 0uL,
                    totalAnchorChannelsReserveSats = 0uL,
                    totalLightningBalanceSats = 20_000uL,
                    lightningBalances = emptyList(),
                    pendingBalancesFromChannelClosures = emptyList(),
                ),
            ),
        )
        whenever(lightningRepo.getChannels()).thenReturn(emptyList())
        whenever(lightningRepo.getChannelFundableBalance()).thenReturn(0uL)
        whenever(transferRepo.activeTransfers).thenReturn(flowOf(emptyList()))
        val sparkState =
            MutableStateFlow(SparkState(isReady = true, balanceSats = 99_865uL, pendingDepositSats = 600uL))
        val spark = sparkRepoWith(sparkState)
        val balances = DeriveBalanceStateUseCase(
            bgDispatcher = testDispatcher,
            lightningRepo = lightningRepo,
            transferRepo = transferRepo,
            settingsStore = settingsStore,
            hwWalletRepo = hwWalletRepo,
            sparkRepo = spark,
            sparkExitRepo = sparkExitRepo,
        )
        sut = createSut(spark = spark, balances = balances)
        testScheduler.runCurrent()
        assertEquals(119_865uL, sut.balanceState.value.totalLightningSats)

        nodeState.value = LightningState(nodeLifecycleState = NodeLifecycleState.Starting)
        whenever(lightningRepo.getBalancesAsync()).thenReturn(
            Result.failure(NodeRunTimeoutError("getBalancesAsync")),
        )
        sparkState.update { it.copy(balanceSats = 50_000uL, pendingDepositSats = 100uL) }
        testScheduler.runCurrent()

        assertEquals(70_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(50_000uL, sut.balanceState.value.totalOnchainSats)
        assertEquals(100uL, sut.balanceState.value.balanceInTransferToSpending)
        assertEquals(SparkFees.sendableSats(50_000uL), sut.balanceState.value.maxSendLightningSats)
        verify(cacheStore).cacheBalance(sut.balanceState.value)

        val recovered = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
            on { isUsable } doReturn true
            on { nextOutboundHtlcLimitMsat } doReturn 55_000_000uL
        }
        whenever(lightningRepo.getBalancesAsync()).doSuspendableAnswer {
            nodeState.value = LightningState(
                nodeLifecycleState = NodeLifecycleState.Running,
                channels = listOf(recovered).toImmutableList(),
            )
            sut.refreshMaxSendLightning()
            Result.failure(NodeRunTimeoutError("getBalancesAsync"))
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
    fun `Spark balance changes show at once while the balances wait for the node`() = test {
        val node = MutableStateFlow(LightningState())
        whenever(lightningRepo.lightningState).thenReturn(node)
        val sparkState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
        val fullRead = CompletableDeferred<BalanceState>()
        startWithBalancesWaitingForNode(sparkState, balanceWithSpark, fullRead)
        assertEquals(balanceWithSpark, sut.balanceState.value)

        for (remaining in listOf(90_000uL, 80_000uL)) {
            sparkState.update { it.copy(isReady = true, balanceSats = remaining, pendingDepositSats = 400uL) }
            testScheduler.runCurrent()

            val expected = balanceWithSpark.copy(
                totalLightningSats = 20_000uL + remaining,
                maxSendLightningSats = SparkFees.sendableSats(remaining),
                balanceInTransferToSpending = 2_400uL,
                sparkBalanceSats = remaining,
                sparkPendingDepositSats = 400uL,
            )
            assertEquals(expected, sut.balanceState.value)
            verify(cacheStore).cacheBalance(expected)
        }

        node.value = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        val read = balanceWithSpark.copy(totalOnchainSats = 60_000uL, maxSendLightningSats = 70_000uL)
        fullRead.complete(read)
        testScheduler.runCurrent()
        assertEquals(read, sut.balanceState.value)
    }

    @Test
    fun `Spark balance changes keep the shown hardware balances while the balances wait for the node`() = test {
        val wallets = MutableStateFlow<ImmutableList<HwWallet>>(persistentListOf())
        whenever(hwWalletRepo.wallets).thenReturn(wallets)
        val shown = listOf(HwWalletBalance("hardware", 7_000uL))
        val sparkState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
        startWithBalancesWaitingForNode(sparkState, balanceWithSpark.copy(hardwareWallets = shown))

        sparkState.update { it.copy(isReady = true, balanceSats = 90_000uL) }
        testScheduler.runCurrent()
        assertEquals(90_000uL, sut.balanceState.value.sparkBalanceSats)
        assertEquals(shown, sut.balanceState.value.hardwareWallets)

        // One that is read while Spark's change is saved stays too.
        val isSaved = CompletableDeferred<Unit>()
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer { isSaved.await() }
        sparkState.update { it.copy(balanceSats = 80_000uL) }
        testScheduler.runCurrent()
        wallets.value = persistentListOf(hardwareWallet(balanceSats = 9_000uL))
        testScheduler.runCurrent()
        assertEquals(90_000uL, sut.balanceState.value.sparkBalanceSats)
        isSaved.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(80_000uL, sut.balanceState.value.sparkBalanceSats)
        assertEquals(listOf(HwWalletBalance("hardware", 9_000uL)), sut.balanceState.value.hardwareWallets)
    }

    @Test
    fun `Spark's part waits for the node when it isn't known, isn't synced or leaves Spark`() = test {
        val unknown = balanceWithSpark.copy(sparkBalanceSats = null, sparkPendingDepositSats = null)
        val sparkState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
        startWithBalancesWaitingForNode(sparkState, unknown)
        sparkState.update { it.copy(isReady = true, balanceSats = 90_000uL) }
        testScheduler.runCurrent()
        assertEquals(unknown, sut.balanceState.value)

        val unsyncedState = MutableStateFlow(SparkState())
        startWithBalancesWaitingForNode(unsyncedState, balanceWithSpark)
        unsyncedState.update { it.copy(isReady = true) }
        testScheduler.runCurrent()
        assertEquals(balanceWithSpark, sut.balanceState.value)

        val exitingState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
        startWithBalancesWaitingForNode(exitingState, balanceWithSpark)
        exitingState.update { it.copy(isReady = true, isExiting = true, balanceSats = 90_000uL) }
        testScheduler.runCurrent()
        assertEquals(balanceWithSpark.withoutSparkSplit(), sut.balanceState.value)

        val exitRecordState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
        startWithBalancesWaitingForNode(exitRecordState, balanceWithSpark)
        sparkExitState.value = SparkExitState(record = SparkExitFixtures.record())
        exitRecordState.update { it.copy(isReady = true, balanceSats = 90_000uL) }
        testScheduler.runCurrent()
        assertEquals(balanceWithSpark.withoutSparkSplit(), sut.balanceState.value)
        verify(cacheStore, never()).cacheBalance(any())
    }

    @Test
    fun `Spark's part shows before the node runs once it is read after a sync, also when it stays the same`() = test {
        val sparkState = MutableStateFlow(SparkState())
        startWithBalancesWaitingForNode(sparkState, balanceWithSpark)
        sparkState.update { it.copy(isReady = true, balanceSats = 90_000uL) }
        testScheduler.runCurrent()
        assertEquals(balanceWithSpark, sut.balanceState.value)

        sparkState.update { it.copy(hasSynced = true) }
        testScheduler.runCurrent()
        assertEquals(balanceWithSpark, sut.balanceState.value)

        sparkState.update { it.copy(hasReadSinceSync = true) }
        testScheduler.runCurrent()
        assertEquals(90_000uL, sut.balanceState.value.sparkBalanceSats)
    }

    @Test
    fun `what Spark read before its first sync never shows, also when the read after that fails`() = test {
        val sparkState = MutableStateFlow(SparkState())
        startWithBalancesWaitingForNode(sparkState, balanceWithSpark)
        sparkState.update { it.copy(isReady = true, balanceSats = 0uL) }
        testScheduler.runCurrent()

        sparkState.update { it.copy(hasSynced = true) }
        testScheduler.runCurrent()
        assertEquals(balanceWithSpark, sut.balanceState.value)
        verify(cacheStore, never()).cacheBalance(any())

        sparkState.update { it.copy(balanceSats = 90_000uL, hasReadSinceSync = true) }
        testScheduler.runCurrent()
        assertEquals(90_000uL, sut.balanceState.value.sparkBalanceSats)
    }

    @Test
    fun `Spark's part waits for the balances while the node is running`() = test {
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        val sparkState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
        startWithBalancesWaitingForNode(sparkState, balanceWithSpark)

        sparkState.update { it.copy(isReady = true, balanceSats = 90_000uL) }
        testScheduler.runCurrent()

        assertEquals(balanceWithSpark, sut.balanceState.value)
    }

    @Test
    fun `Spark's part shown before the node runs does not come back after the wallet is replaced`() = test {
        val sparkState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
        startWithBalancesWaitingForNode(sparkState, balanceWithSpark)
        val isWriting = CompletableDeferred<Unit>()
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer {
            isWriting.complete(Unit)
            awaitCancellation()
        }
        sparkState.update { it.copy(isReady = true, balanceSats = 90_000uL) }
        isWriting.await()

        vssClients.withSuspendedClients(shutdown = {}) { sut.resetState() }
        testScheduler.runCurrent()
        assertEquals(BalanceState(), sut.balanceState.value)

        sparkState.update { it.copy(balanceSats = 80_000uL) }
        testScheduler.runCurrent()
        assertEquals(BalanceState(), sut.balanceState.value)
    }

    @Test
    fun `the last total stays, also after a relaunch, once money moves between Savings and Spark`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(deriveBalanceStateUseCase.invoke())
            .thenReturn(Result.failure(NodeNotRunningError("getBalancesAsync", NodeLifecycleState.Stopped)))
        val transfer: suspend (MutableStateFlow<SparkState>) -> Unit = { sut.moveSparkMoney() }
        // It can end before the app opens again.
        val exit: suspend (MutableStateFlow<SparkState>) -> Unit = { spark ->
            spark.update { it.copy(isReady = true, isExiting = true) }
        }
        val moves = listOf(
            Triple(0uL, 0uL, transfer),
            Triple(100_000uL, 40_000uL, transfer),
            Triple(0uL, 0uL, exit),
        )
        for ((sparkSats, pendingSats, begin) in moves) {
            val store = CacheStore(InMemoryDataStore(AppCacheData(balance = balanceWithSpark)))
            val sparkState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
            sut = createSut(spark = sparkRepoWith(sparkState), cache = store)
            sut.loadFromCache()
            testScheduler.runCurrent()

            begin(sparkState)
            testScheduler.runCurrent()
            sparkState.update {
                it.copy(
                    isReady = true,
                    isExiting = false,
                    balanceSats = sparkSats,
                    pendingDepositSats = pendingSats,
                )
            }
            testScheduler.runCurrent()
            assertEquals(balanceWithSpark.totalSats, sut.balanceState.value.totalSats)

            sut = createSut(spark = sparkRepoWith(sparkState), cache = store)
            sut.loadFromCache()
            testScheduler.runCurrent()
            assertEquals(balanceWithSpark.totalSats, sut.balanceState.value.totalSats)
        }
    }

    @Test
    fun `balances read before money moves between Savings and Spark aren't shown after it`() = test {
        for (isExit in listOf(false, true)) {
            val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
            whenever(lightningRepo.lightningState).thenReturn(node)
            val sparkState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
            val fullRead = CompletableDeferred<BalanceState>()
            startWithBalancesWaitingForNode(sparkState, balanceWithSpark, fullRead)
            val nextRead = CompletableDeferred<BalanceState>()
            doSuspendableAnswer { Result.success(nextRead.await()) }.whenever(deriveBalanceStateUseCase).invoke()
            clearInvocations(cacheStore)

            if (isExit) {
                node.update { it.copy(nodeLifecycleState = NodeLifecycleState.Stopped) }
                sparkState.update { it.copy(isReady = true, isExiting = true) }
                testScheduler.runCurrent()
            } else {
                sut.moveSparkMoney()
            }
            val read = balanceWithSpark.copy(totalOnchainSats = 150_000uL)
            fullRead.complete(read)
            testScheduler.runCurrent()
            assertEquals(balanceWithSpark.withoutSparkSplit(), sut.balanceState.value, "exit: $isExit")
            verify(cacheStore, never()).cacheBalance(any())

            nextRead.complete(read)
            if (!isExit) syncNode()
            sut.syncBalances()
            assertEquals(read, sut.balanceState.value, "exit: $isExit")
        }
    }

    @Test
    fun `balances read while money moves between Savings and Spark aren't shown or kept`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(node)
        var read = Result.success(balanceWithSpark)
        whenever(deriveBalanceStateUseCase.invoke()).doSuspendableAnswer { read }
        val store = CacheStore(InMemoryDataStore(AppCacheData()))
        val sparkState = MutableStateFlow(SparkState(hasSynced = true, hasReadSinceSync = true))
        sut = createSut(spark = sparkRepoWith(sparkState), cache = store)
        sut.syncBalances()

        // Spark has sent the money off and the node hasn't heard of it. What can be sent is known all the same, for
        // Spending as it was read, as the channel's peer can be gone since it was published.
        val channel = mock<ChannelDetails> {
            on { isUsable } doReturn true
            on { nextOutboundHtlcLimitMsat } doReturn 15_000_000uL
        }
        val left = balanceWithSpark.copy(
            totalLightningSats = 20_000uL,
            sparkBalanceSats = 0uL,
            maxSendOnchainSats = 48_000uL,
            channelFundableBalance = 47_000uL,
            maxSendLightningSats = 12_000uL,
        )
        val kept = balanceWithSpark.withoutSparkSplit().copy(
            maxSendOnchainSats = 48_000uL,
            channelFundableBalance = 47_000uL,
            maxSendLightningSats = 12_000uL,
        )
        sut.beginSparkMove()
        read = Result.success(left)
        node.update { it.copy(channels = persistentListOf(channel)) }
        sut.syncBalances()
        assertEquals(kept, sut.balanceState.value)
        val keptMeanwhile = store.data.first()

        sut.endSparkMove()
        syncNode()
        sut.syncBalances()
        assertEquals(left, sut.balanceState.value)

        // The app was closed during the move instead, and the node doesn't start the next time.
        node.update { it.copy(nodeLifecycleState = NodeLifecycleState.Stopped) }
        read = Result.failure(NodeNotRunningError("getBalancesAsync", NodeLifecycleState.Stopped))
        sparkState.update { it.copy(isReady = true) }
        sut = createSut(spark = sparkRepoWith(sparkState), cache = CacheStore(InMemoryDataStore(keptMeanwhile)))
        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(balanceWithSpark.totalSats, sut.balanceState.value.totalSats)
    }

    @Test
    fun `the last total stays until the node synced after money moved between Savings and Spark`() = test {
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(node)
        var read = balanceWithSpark
        var held = CompletableDeferred(Unit)
        doSuspendableAnswer {
            held.await()
            Result.success(read)
        }.whenever(deriveBalanceStateUseCase).invoke()
        sut.syncBalances()
        // Returns what is shown while the node syncs.
        suspend fun sync(
            result: Result<SyncRun>,
            readAfter: BalanceState = read,
            during: suspend () -> Unit = {},
        ): BalanceState {
            val end = CompletableDeferred<Unit>()
            doSuspendableAnswer {
                val run = syncRuns.updateAndGet { it.copy(began = it.began + 1) }.began
                end.await()
                if (result.getOrNull() == SyncRun.Synced) syncRuns.update { it.copy(lastSucceeded = run) }
                // The node's sync passes a cancellation on.
                result.onFailure { if (it is CancellationException) throw it }
            }.whenever(lightningRepo).sync()
            val job = launch { sut.syncNodeAndWallet() }
            testScheduler.runCurrent()
            val shown = sut.balanceState.value
            during()
            read = readAfter
            end.complete(Unit)
            job.join()
            return shown
        }
        val kept = balanceWithSpark.withoutSparkSplit()
        val left = balanceWithSpark.copy(totalLightningSats = 20_000uL, sparkBalanceSats = 0uL)
        val arrived = left.copy(totalOnchainSats = 149_000uL)
        val timeout = runCatching { withTimeout(0) {} }.exceptionOrNull()
        val synced = Result.success(SyncRun.Synced)

        // A sync that began before it tells nothing of it, nor does one that failed or was left to one in progress.
        sync(synced, readAfter = left) { sut.moveSparkMoney() }
        assertEquals(kept, sut.balanceState.value)
        val failed = listOf(AppError("offline"), requireNotNull(timeout)).map { Result.failure<SyncRun>(it) }
        for (result in failed + Result.success(SyncRun.Deferred)) {
            assertEquals(kept, sync(result), "$result")
            // Nor does any other read.
            sut.syncBalances()
            assertEquals(kept, sut.balanceState.value, "$result")
        }
        assertEquals(kept, sync(synced, readAfter = arrived))
        assertEquals(arrived, sut.balanceState.value)

        // From then on a sync shows first what is known without it.
        read = left
        assertEquals(left, sync(synced))

        // But not when that waited for another read while the money moved.
        held = CompletableDeferred()
        launch { sut.syncBalances() }
        testScheduler.runCurrent()
        sync(Result.failure(AppError("offline")), readAfter = arrived) {
            sut.moveSparkMoney()
            held.complete(Unit)
        }
        assertEquals(left.withoutSparkSplit(), sut.balanceState.value)
    }

    @Test
    fun `a sync that began before a transfer ended keeps its total, also after another sync ended the wait`() = test {
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        var read = balanceWithSpark
        var held = CompletableDeferred(Unit)
        doSuspendableAnswer {
            held.await()
            Result.success(read)
        }.whenever(deriveBalanceStateUseCase).invoke()
        val ends = List(2) { CompletableDeferred<Unit>() }
        var syncs = 0
        doSuspendableAnswer {
            val run = syncRuns.updateAndGet { it.copy(began = it.began + 1) }.began
            ends[syncs++].await()
            syncRuns.update { it.copy(lastSucceeded = run) }
            Result.success(SyncRun.Synced)
        }.whenever(lightningRepo).sync()
        sut.syncBalances()

        sut.beginSparkMove()
        launch { sut.syncNodeAndWallet() }
        testScheduler.runCurrent()
        // The second one waits for this read before its sync begins, and the first one ends meanwhile.
        held = CompletableDeferred()
        launch { sut.syncBalances() }
        testScheduler.runCurrent()
        val second = launch { sut.syncNodeAndWallet() }
        testScheduler.runCurrent()
        ends[0].complete(Unit)
        testScheduler.runCurrent()
        assertEquals(1, syncs)
        held.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(2, syncs)

        read = balanceWithSpark.copy(totalLightningSats = 20_000uL, sparkBalanceSats = 0uL)
        sut.endSparkMove()
        ends[1].complete(Unit)
        second.join()
        assertEquals(balanceWithSpark.withoutSparkSplit(), sut.balanceState.value)
    }

    @Test
    fun `transfers ask for one sync once none is in progress, and any that began after them shows the total`() = test {
        val node = MutableStateFlow(
            LightningState(nodeLifecycleState = NodeLifecycleState.Running, isSyncingWallet = true)
        )
        whenever(lightningRepo.lightningState).thenReturn(node)
        var read = balanceWithSpark
        whenever(deriveBalanceStateUseCase.invoke()).doSuspendableAnswer { Result.success(read) }
        sut.syncBalances()
        syncRuns.value = SyncRuns(began = 1)

        repeat(2) { sut.moveSparkMoney() }
        read = balanceWithSpark.copy(totalLightningSats = 20_000uL, sparkBalanceSats = 0uL)
        testScheduler.runCurrent()
        verify(lightningRepo, never()).syncAsync()
        syncRuns.value = SyncRuns(began = 1, lastSucceeded = 1)
        node.update { it.copy(isSyncingWallet = false) }
        testScheduler.runCurrent()
        verify(lightningRepo).syncAsync()
        assertEquals(balanceWithSpark.withoutSparkSplit(), sut.balanceState.value)
        syncNode()
        testScheduler.runCurrent()
        assertEquals(read, sut.balanceState.value)

        // One that something else asked for meanwhile does as well.
        node.update { it.copy(isSyncingWallet = true) }
        sut.moveSparkMoney()
        read = read.copy(totalOnchainSats = 149_000uL)
        syncNode()
        node.update { it.copy(isSyncingWallet = false) }
        testScheduler.runCurrent()
        assertEquals(read, sut.balanceState.value)
        verify(lightningRepo).syncAsync()
    }

    /** One sync of the node, from its begin to its end. */
    private fun syncNode() = syncRuns.update { SyncRuns(began = it.began + 1, lastSucceeded = it.began + 1) }

    private suspend fun WalletRepo.moveSparkMoney() {
        beginSparkMove()
        endSparkMove()
    }

    private val balanceWithSpark = BalanceState(
        totalOnchainSats = 50_000uL,
        totalLightningSats = 120_000uL,
        balanceInTransferToSpending = 3_000uL,
        sparkBalanceSats = 100_000uL,
        sparkPendingDepositSats = 1_000uL,
    )

    private fun hardwareWallet(balanceSats: ULong) = HwWallet(
        id = "hardware",
        name = "Trezor",
        model = null,
        transportType = TransportType.USB,
        isConnected = true,
        balanceSats = balanceSats,
        activities = persistentListOf(),
    )

    private suspend fun TestScope.startWithBalancesWaitingForNode(
        sparkState: MutableStateFlow<SparkState>,
        cached: BalanceState,
        fullRead: CompletableDeferred<BalanceState> = CompletableDeferred(),
    ) {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(balance = cached)))
        doSuspendableAnswer { Result.success(fullRead.await()) }.whenever(deriveBalanceStateUseCase).invoke()
        sut = createSut(spark = sparkRepoWith(sparkState))
        sut.loadFromCache()
        testScheduler.runCurrent()
    }

    @Test
    fun `cached Spark contribution updates only after Spark is ready and never guesses a legacy split`() = test {
        val known = BalanceState(
            totalOnchainSats = 50_000uL,
            totalLightningSats = 120_000uL,
            balanceInTransferToSpending = 3_000uL,
            sparkBalanceSats = 100_000uL,
            sparkPendingDepositSats = 1_000uL,
        )
        val legacy = json.decodeFromString<BalanceState>("""{"totalLightningSats":120000}""")
        assertEquals(null, legacy.sparkBalanceSats)
        val restored = json.decodeFromString<BalanceState>(json.encodeToString(known))
        assertEquals(known, restored)
        val state = MutableStateFlow(SparkState())
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(
            Result.failure(NodeNotRunningError("getBalancesAsync", NodeLifecycleState.Stopped)),
        )
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(balance = restored)))
        sut = createSut(spark = sparkRepoWith(state))
        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(known, sut.balanceState.value)

        state.update { it.copy(isReady = true) }
        testScheduler.runCurrent()
        assertEquals(20_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(2_000uL, sut.balanceState.value.balanceInTransferToSpending)
        assertEquals(50_000uL, sut.balanceState.value.totalOnchainSats)

        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(balance = legacy)))
        val legacyState = MutableStateFlow(SparkState(isReady = true))
        sut = createSut(spark = sparkRepoWith(legacyState))
        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(legacy, sut.balanceState.value)
        legacyState.update { it.copy(balanceSats = 5_000uL) }
        testScheduler.runCurrent()
        assertEquals(legacy.copy(maxSendLightningSats = SparkFees.sendableSats(5_000uL)), sut.balanceState.value)
    }

    @Test
    fun `exit fallback retains whole balances through cancellation and cache restoration`() = test {
        val known = BalanceState(
            totalLightningSats = 150_000uL,
            sparkBalanceSats = 100_000uL,
            sparkPendingDepositSats = 0uL,
        )
        var cached = AppCacheData(balance = known)
        whenever(cacheStore.data).thenReturn(flow { emit(cached) })
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer {
            cached = cached.copy(balance = it.getArgument(0))
        }
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(
            Result.failure(NodeRunTimeoutError("getBalancesAsync")),
        )
        val sparkState = MutableStateFlow(SparkState(isReady = true, balanceSats = 100_000uL))
        val spark = sparkRepoWith(sparkState)
        sut = createSut(spark = spark)
        sut.loadFromCache()
        testScheduler.runCurrent()

        sparkExitState.value = SparkExitState(record = SparkExitFixtures.record())
        sparkState.update { it.copy(isExiting = true, balanceSats = 130_000uL) }
        testScheduler.runCurrent()
        assertEquals(150_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(0uL, sut.balanceState.value.maxSendLightningSats)
        assertEquals(null, sut.balanceState.value.sparkBalanceSats)

        val exiting = BalanceState(totalLightningSats = 80_000uL, balanceInTransferToSavings = 105_000uL)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(Result.success(exiting))
        sut.syncBalances()
        assertEquals(exiting, cached.balance)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(
            Result.failure(NodeRunTimeoutError("getBalancesAsync")),
        )
        sparkExitState.value = SparkExitState()
        sparkState.update { it.copy(isExiting = false) }
        testScheduler.runCurrent()
        val retained = exiting.copy(maxSendLightningSats = SparkFees.sendableSats(130_000uL))
        assertEquals(retained, sut.balanceState.value)
        assertEquals(exiting, cached.balance)

        cached = cached.copy(balance = json.decodeFromString<BalanceState>(json.encodeToString(exiting)))
        sut = createSut(spark = spark)
        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(retained, sut.balanceState.value)

        val recovered = BalanceState(
            totalLightningSats = 180_000uL,
            sparkBalanceSats = 130_000uL,
            sparkPendingDepositSats = 0uL,
        )
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(Result.success(recovered))
        sut.syncBalances()
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(
            Result.failure(NodeRunTimeoutError("getBalancesAsync")),
        )
        sparkState.update { it.copy(balanceSats = 120_000uL) }
        testScheduler.runCurrent()
        assertEquals(170_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(0uL, sut.balanceState.value.balanceInTransferToSavings)
        assertEquals(sut.balanceState.value, cached.balance)
    }

    @Test
    fun `cached wallet data loads during serialized balance reads`() = test {
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting))
        whenever(lightningRepo.lightningState).thenReturn(node)
        val cached = AppCacheData(
            balance = BalanceState(totalOnchainSats = 50_000uL),
            onchainAddress = ADDRESS,
            bolt11 = INVOICE,
            bip21 = "bitcoin:$ADDRESS?lightning=$INVOICE",
        )
        whenever(cacheStore.data).thenReturn(flowOf(cached))
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fresh = BalanceState(totalOnchainSats = 60_000uL)
        val latest = BalanceState(totalOnchainSats = 70_000uL)
        var reads = 0
        whenever(deriveBalanceStateUseCase.invoke()).doSuspendableAnswer {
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
            assertEquals(cached.balance, sut.balanceState.value)
            assertEquals(cached.onchainAddress, sut.walletState.value.onchainAddress)
            assertEquals(cached.bolt11, sut.walletState.value.bolt11)
            assertEquals(cached.bip21, sut.walletState.value.bip21)
            assertFalse(sut.walletState.value.isReceiveInvoiceUpdating)
            launch { sut.syncBalances() }
            testScheduler.runCurrent()
        } finally {
            release.complete(Unit)
            sync.join()
        }
        testScheduler.runCurrent()
        assertEquals(latest, sut.balanceState.value)
        verify(cacheStore).cacheBalance(latest)
    }

    @Test
    fun `balance writes and cache hydration cannot overtake a pending update`() = test {
        var cached = AppCacheData()
        whenever(cacheStore.data).thenReturn(flow { emit(cached) })
        val first = BalanceState(totalLightningSats = 120_000uL)
        val latest = BalanceState(totalLightningSats = 20_000uL)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(Result.success(first), Result.success(latest))
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer {
            val balance = it.getArgument<BalanceState>(0)
            if (balance == first) {
                held.complete(Unit)
                release.await()
            }
            cached = cached.copy(balance = balance)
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
        val latest = BalanceState(totalLightningSats = 20_000uL)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(Result.success(latest))
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer { throw IOException("cache unavailable") }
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
        var cached: BalanceState? = null
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(
            Result.success(BalanceState(totalLightningSats = 50_000uL)),
        )
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer {
            held.complete(Unit)
            release.await()
            cached = it.getArgument(0)
        }
        sut = createSut(spark = sparkRepoWith(state))
        held.await()
        vssClients.withSuspendedClients(shutdown = {}) {
            sut.resetState()
            cached = null
        }
        release.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(BalanceState(), sut.balanceState.value)
        assertEquals(null, cached)

        val next = BalanceState(
            totalLightningSats = 10_000uL,
            maxSendLightningSats = SparkFees.sendableSats(10_000uL),
        )
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(Result.success(next))
        state.update { it.copy(balanceSats = 10_000uL) }
        testScheduler.runCurrent()
        assertEquals(next, sut.balanceState.value)
        assertEquals(next, cached)
    }

    @Test
    fun `balance publication preserves native limits and later channel refreshes`() = test {
        val node = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running))
        whenever(lightningRepo.lightningState).thenReturn(node)
        var cached = AppCacheData()
        whenever(cacheStore.data).thenReturn(flow { emit(cached) })
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer {
            cached = cached.copy(balance = it.getArgument(0))
        }
        val fresh = BalanceState(totalLightningSats = 20_000uL, maxSendLightningSats = 5_000uL)
        val published = mock<ChannelDetails> {
            on { isChannelReady } doReturn true
            on { isUsable } doReturn true
            on { nextOutboundHtlcLimitMsat } doReturn 2_000_000uL
        }
        whenever(deriveBalanceStateUseCase.invoke()).doSuspendableAnswer {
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
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer {
            held.complete(Unit)
            release.await()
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
    fun `Spark readiness before cache hydration preserves stored wallet totals`() = test {
        var cached = AppCacheData(
            balance = BalanceState(
                totalOnchainSats = 50_000uL,
                totalLightningSats = 120_000uL,
                sparkBalanceSats = 100_000uL,
                sparkPendingDepositSats = 0uL,
            ),
        )
        val original = cached
        whenever(cacheStore.data).thenReturn(flow { emit(cached) })
        whenever(cacheStore.cacheBalance(any())).doSuspendableAnswer {
            cached = cached.copy(balance = it.getArgument(0))
        }
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(
            Result.failure(NodeNotRunningError("getBalancesAsync", NodeLifecycleState.Stopped)),
        )
        val state = MutableStateFlow(SparkState(isReady = true, balanceSats = 5_000uL))
        sut = createSut(spark = sparkRepoWith(state))
        testScheduler.runCurrent()
        assertEquals(original, cached)
        assertEquals(SparkFees.sendableSats(5_000uL), sut.balanceState.value.maxSendLightningSats)

        sut.loadFromCache()
        testScheduler.runCurrent()
        assertEquals(25_000uL, sut.balanceState.value.totalLightningSats)
        assertEquals(50_000uL, sut.balanceState.value.totalOnchainSats)
        assertEquals(sut.balanceState.value, cached.balance)
    }

    @Test
    fun `balance refresh can run inside a recovery startup session`() = test {
        val owner = connectionRecovery.captureOwner()
        connectionRecovery.withOperation(owner) {
            connectionRecovery.withStartup(owner) { sut.syncBalances() }
        }
        verify(cacheStore).cacheBalance(BalanceState())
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

        verify(deriveBalanceStateUseCase).invoke()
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

        verify(deriveBalanceStateUseCase, never()).invoke()
    }

    private fun sparkRepoWith(state: MutableStateFlow<SparkState>): SparkRepo = mock {
        on { this.state } doReturn state
        on { nodeEvents } doReturn MutableSharedFlow()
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
            backupRepo = { backupRepo },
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
        whenever(cacheStore.setOnchainAddress(any())).doSuspendableAnswer { invocation ->
            cache.value = cache.value.copy(onchainAddress = invocation.getArgument(0))
        }
        val reservations = mock<PrivatePaykitReservationStore>()
        whenever(reservations.data).thenReturn(
            flowOf(
                PrivatePaykitReservationData(
                    reservedReceiveIndexesByAddressType = mapOf("nativeSegwit" to setOf(1)),
                    publicAssignments = mapOf(
                        // Kept without its text, so only the running node can tell it from the saved address.
                        "profile" to PrivatePaykitStoredAssignmentData("nativeSegwit", 1),
                    ),
                ),
            ),
        )
        val nodeState = MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Stopped))
        whenever(lightningRepo.lightningState).thenReturn(nodeState)
        whenever(lightningRepo.addressInfoForType(AddressType.P2WPKH, 1)).doSuspendableAnswer {
            if (nodeState.value.nodeLifecycleState.isRunning()) {
                Result.success(AddressDerivationInfo(publicAddress, 1))
            } else {
                Result.failure(NodeNotRunningError("addressInfoForType", nodeState.value.nodeLifecycleState))
            }
        }
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH))
            .thenReturn(Result.success(AddressDerivationInfo(ADDRESS_NEW, 2)))
        whenever(coreService.isAddressUsed(address)).thenReturn(false)
        val reservationRepo = PrivatePaykitAddressReservationRepo(
            testDispatcher,
            reservations,
            settingsStore,
            coreService,
            lightningRepo,
            cacheStore,
            keychain,
            backupRepo = { backupRepo },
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
        verify(lightningRepo, never()).newAddressInfoForType(any())
    }

    @Test
    fun `cached receive recovery validates availability and usage against current storage`() = test {
        val scenarios = listOf(
            "unavailable", "used", "lookup failure", "usage failure", "cleared", "replacement",
            "replacement during lookup", "promotion failure", "promotion cancellation",
        )
        for (scenario in scenarios) {
            val cache = MutableStateFlow(AppCacheData(onchainAddress = ADDRESS, bip21 = "bitcoin:$ADDRESS"))
            whenever(cacheStore.data).thenReturn(cache)
            whenever(cacheStore.update(any())).doSuspendableAnswer { invocation ->
                if (scenario == "promotion failure") throw AppError("cache unavailable")
                if (scenario == "promotion cancellation") throw CancellationException("cache update cancelled")
                cache.value = invocation.getArgument<(AppCacheData) -> AppCacheData>(0)(cache.value)
            }
            whenever(cacheStore.setOnchainAddress(any())).doSuspendableAnswer { invocation ->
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
            val failed = scenario.endsWith("failure") || scenario.endsWith("cancellation")
            val replacement = scenario.startsWith("replacement")
            val expectedAddress = when {
                failed -> ""
                replacement -> "replacementAddress"
                else -> ADDRESS_NEW
            }
            assertEquals(failed, result.isFailure, scenario)
            assertEquals(scenario.endsWith("cancellation"), result.exceptionOrNull() is CancellationException, scenario)
            assertEquals(expectedAddress, sut.walletState.value.onchainAddress, scenario)
            assertEquals(if (failed) "" else "bitcoin:$expectedAddress", sut.walletState.value.bip21, scenario)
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
        whenever(cacheStore.setOnchainAddress(any())).doSuspendableAnswer { invocation ->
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
            events.emit(
                NodeEventUpdate(
                    Event.OnchainTransactionReceived("txid", mock<TransactionDetails>()),
                    settledReceiveAddress = SettledReceiveAddress(ADDRESS),
                ),
            )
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
        verify(cacheStore, never()).setOnchainAddress(ADDRESS)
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
        events.emit(NodeEventUpdate(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL)))
        events.emit(
            NodeEventUpdate(
                Event.PaymentReceived("received", "hash", 1000uL, emptyList()),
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
        whenever(cacheStore.setBip21(any())).doSuspendableAnswer { releaseCache.await() }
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
    fun `only an on-chain sync of savings is noted for a spark exit's payments`() = test {
        val events = MutableSharedFlow<NodeEventUpdate>()
        whenever(lightningRepo.nodeEventUpdates).thenReturn(events)
        sut = createSut()

        events.emit(NodeEventUpdate(Event.SyncCompleted(SyncType.LIGHTNING_WALLET, 99u)))
        events.emit(NodeEventUpdate(Event.SyncCompleted(SyncType.ONCHAIN_WALLET, 100u)))

        verify(sparkExitRepo).noteSavingsSync(100u)
        verify(sparkExitRepo, never()).noteSavingsSync(99u)
    }

    @Test
    fun `irrelevant node events queued behind address maintenance keep invoice available`() = test {
        val received = Event.PaymentReceived("payment", "hash", 1000uL, emptyList())
        val onchain = Event.OnchainTransactionReceived("txid", mock<TransactionDetails>())
        val updates = listOf(
            NodeEventUpdate(Event.PaymentSuccessful("payment", "hash", "preimage", 10uL)),
            NodeEventUpdate(Event.SyncCompleted(SyncType.ONCHAIN_WALLET, 100u)),
            NodeEventUpdate(received),
            NodeEventUpdate(received, settledReceiveInvoice = SettledReceiveInvoice(INVOICE_REPLACEMENT)),
            NodeEventUpdate(onchain),
            NodeEventUpdate(onchain, settledReceiveAddress = SettledReceiveAddress(ADDRESS_NEW)),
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
                    Event.PaymentReceived("payment", "hash", 1000uL, emptyList()),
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
            events.emit(
                NodeEventUpdate(
                    Event.OnchainTransactionReceived("txid", mock<TransactionDetails>()),
                    settledReceiveAddress = SettledReceiveAddress(ADDRESS),
                ),
            )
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

        val result = mockStatic(Class.forName("org.lightningdevkit.ldknode.Ldk_node_androidKt")).use {
            it.`when`<String> { generateEntropyMnemonic(WordCount.WORDS12) }.thenReturn("new mnemonic")
            sut.createWallet(null)
        }

        assertTrue(result.isSuccess)
        val inOrder = inOrder(keychain, lightningRepo)
        inOrder.verify(keychain).saveString(Keychain.Key.BIP39_MNEMONIC.name, "new mnemonic")
        inOrder.verify(lightningRepo).markLegacyRoutingDataCleared(0)
    }

    @Test
    fun `createWallet does not note a wallet it failed to create`() = test {
        whenever(keychain.saveString(any(), any())).thenThrow(IllegalStateException("keychain locked"))

        val result = mockStatic(Class.forName("org.lightningdevkit.ldknode.Ldk_node_androidKt")).use {
            it.`when`<String> { generateEntropyMnemonic(WordCount.WORDS12) }.thenReturn("new mnemonic")
            sut.createWallet(null)
        }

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
    fun `restoreWallet should work without passphrase`() = test {
        val mnemonic = "restore mnemonic"
        whenever(keychain.saveString(any(), any())).thenReturn(Unit)

        val result = sut.restoreWallet(mnemonic, null)

        assertTrue(result.isSuccess)
        verify(keychain).saveString(Keychain.Key.BIP39_MNEMONIC.name, mnemonic)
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
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(Result.success(expectedState))

        sut.syncBalances()

        verify(cacheStore).cacheBalance(expectedState)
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
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(Result.success(syncedState))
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

        val refreshed = sut.refreshMaxSendLightning()

        assertEquals(sut.balanceState.value, refreshed)
        assertEquals(2_000u, sut.balanceState.value.maxSendLightningSats)
        assertEquals(100_000u, sut.balanceState.value.totalOnchainSats)
        verify(lightningRepo, never()).getChannels()
        verify(lightningRepo, never()).getBalances()
    }

    @Test
    fun `refreshMaxSendLightning should keep the spending limit when the node is not running`() = test {
        val syncedState = BalanceState(maxSendLightningSats = 1_000u)
        whenever(deriveBalanceStateUseCase.invoke()).thenReturn(Result.success(syncedState))
        sut.syncBalances()
        whenever(lightningRepo.lightningState).thenReturn(
            MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Stopped))
        )

        sut.refreshMaxSendLightning()

        assertEquals(1_000u, sut.balanceState.value.maxSendLightningSats)
    }

    @Test
    fun `funds that came to spark since the last run count for the spending limit before the node runs`() = test {
        val sparkState = MutableStateFlow(SparkState())
        sut = createSut(spark = sparkRepoWith(sparkState))
        whenever(deriveBalanceStateUseCase.invoke())
            .thenReturn(Result.success(BalanceState(maxSendLightningSats = 1_000u)))
        sut.syncBalances()
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting)))
        // The balances wait for the node.
        whenever(deriveBalanceStateUseCase.invoke()).doSuspendableAnswer { awaitCancellation() }

        sparkState.update { it.copy(balanceSats = 100_000uL) }
        sut.refreshMaxSendLightning()
        assertEquals(1_000uL, sut.balanceState.value.maxSendLightningSats, "Spark isn't ready")

        sparkState.update { it.copy(isReady = true) }
        sut.refreshMaxSendLightning()
        assertEquals(SparkFees.sendableSats(100_000uL), sut.balanceState.value.maxSendLightningSats)
    }

    @Test
    fun `refreshBip21ForEvent should not refresh for other events`() = test {
        sut.refreshBip21ForEvent(
            Event.PaymentSuccessful(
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
        var cacheCalls = 0
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            if (cacheCalls++ == 0) throw IOException("injected cache write failure")
            Unit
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
        verify(cacheStore).setOnchainAddress(ADDRESS)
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
        verify(cacheStore).setOnchainAddress(ADDRESS_NEW)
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
        verify(cacheStore).setOnchainAddress(ADDRESS_NEW)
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
        verify(cacheStore).setOnchainAddress(ADDRESS_NEW)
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
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture())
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
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture())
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
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture())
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
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture())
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
        whenever(preActivityMetadataRepo.addPreActivityMetadataTags(ADDRESS, listOf("rent")))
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
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture())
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
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(onchainAddress = ADDRESS)))
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever(backupRepo.isRestoreInProgress()).thenReturn(false)
        whenever(preActivityMetadataRepo.getPreActivityMetadata(ADDRESS, false))
            .thenReturn(Result.success(taggedMetadata(ADDRESS, "rent")))
        sut = createSut()
        sut.loadFromCache()
        sut.clearReceiveAddress()
        // A refresh takes the next address before the replacement runs.
        sut.refreshReusableReceiveAddress().getOrThrow()

        assertTrue(sut.replaceReusableReceiveAddress().isSuccess)

        val metadata = argumentCaptor<PreActivityMetadata>()
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture())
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
        verify(preActivityMetadataRepo).addPreActivityMetadata(metadata.capture())
        assertEquals(emptyList(), metadata.firstValue.tags)
    }

    @Test
    fun `a receive refresh waits for the reservation import once`() = test {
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
    fun `address types someone holds an address of are kept after a restore`() = test {
        whenever(lightningRepo.pruneEmptyAddressTypesAfterRestore(any())).doSuspendableAnswer {
            it.getArgument<suspend (Set<String>) -> Unit>(0).invoke(setOf("taproot"))
            Result.success(Unit)
        }

        sut.pruneEmptyAddressTypesAfterRestore().getOrThrow()

        verifyBlocking(privatePaykitAddressReservationRepo) { stopWatching(setOf("taproot")) }
    }

    @Test
    fun `a request address waits for the reservation import and is backed up before it goes out`() = test {
        whenever(privatePaykitAddressReservationRepo.prepareRequestAddress("payer"))
            .thenReturn(Result.success(ADDRESS), Result.failure(AppError("none left")))
        whenever(privatePaykitAddressReservationRepo.takeRequestAddress(ADDRESS)).thenReturn(true)
        val upload = CompletableDeferred(true)
        whenever(backupRepo.startWalletBackup()).thenReturn(upload)

        assertEquals(ADDRESS, sut.newRequestAddress("payer").getOrThrow())
        // An import of the other device's reservations is waited for first, so both never give out the same address.
        inOrder(backupRepo, privatePaykitAddressReservationRepo) {
            verifyBlocking(backupRepo) { awaitReservationImport() }
            verifyBlocking(privatePaykitAddressReservationRepo) { prepareRequestAddress("payer") }
            verify(backupRepo).startWalletBackup()
            verifyBlocking(backupRepo) { backUpWalletBeforeSending(upload) }
            verifyBlocking(privatePaykitAddressReservationRepo) { takeRequestAddress(ADDRESS) }
        }

        assertTrue(sut.newRequestAddress("payer").isFailure)
        verifyBlocking(backupRepo, times(1)) { backUpWalletBeforeSending(anyOrNull()) }
    }

    @Test
    fun `a request goes out with the address and the backup its screen started`() = test {
        val request = requestAddresses()
        sut.prepareRequestAddress(PAYER).getOrThrow()
        val upload = request.uploads.single()
        upload.complete(true)

        assertEquals("bcrt1q0", sut.newRequestAddress(PAYER).getOrThrow())
        assertEquals(1, request.uploads.size)
        assertEquals(upload, request.awaited.single())

        // It went out, or could have, so the next request has its own.
        request.backsUpAtOnce = true
        assertEquals("bcrt1q1", sut.newRequestAddress(PAYER).getOrThrow())
        assertEquals(2, request.uploads.size)
    }

    @Test
    fun `starting requests and leaving uses up one address and one backup`() = test {
        val request = requestAddresses()

        repeat(3) { sut.prepareRequestAddress(PAYER).getOrThrow() }
        request.uploads.single().complete(true)
        sut.prepareRequestAddress(PAYER).getOrThrow()
        assertEquals(1, request.uploads.size)

        // Closed and opened again, the app doesn't know whether the address was backed up.
        sut = createSut(reservationRepo = request.reservationRepo())
        sut.prepareRequestAddress(PAYER).getOrThrow()
        assertEquals(2, request.uploads.size)
        // A failed backup is made again.
        request.uploads.last().complete(false)
        request.backsUpAtOnce = true
        sut.prepareRequestAddress(PAYER).getOrThrow()
        assertEquals(3, request.uploads.size)

        assertEquals("bcrt1q1", sut.newRequestAddress(OTHER_PAYER).getOrThrow())
        assertEquals("bcrt1q0", sut.newRequestAddress(PAYER).getOrThrow())
        assertEquals(4, request.uploads.size)
    }

    @Test
    fun `a request sent while its address is prepared takes that one`() = test {
        val request = requestAddresses()
        val import = CompletableDeferred<Unit>()
        whenever(backupRepo.awaitReservationImport()).doSuspendableAnswer { import.await() }
        launch { sut.prepareRequestAddress(PAYER) }
        val sent = async { sut.newRequestAddress(PAYER).getOrThrow() }

        import.complete(Unit)
        assertFalse(sent.isCompleted)
        request.uploads.single().complete(true)

        assertEquals("bcrt1q0", sent.await())
        assertEquals(1, request.nextIndex)
    }

    @Test
    fun `an address another phone reserved, as the backup shows, doesn't go out with a request`() = test {
        for (isPrepared in listOf(true, false)) {
            val request = requestAddresses()
            if (isPrepared) sut.prepareRequestAddress(PAYER).getOrThrow()
            val sent = async { sut.newRequestAddress(PAYER).getOrThrow() }

            request.reservations.mergeBackup(mapOf("nativeSegwit" to 0), emptySet(), emptyMap()).getOrThrow()
            request.backsUpAtOnce = true
            request.uploads.single().complete(true)

            assertEquals("bcrt1q1", sent.await(), "$isPrepared")
            assertEquals(2, request.uploads.size, "$isPrepared")
        }
    }

    @Test
    fun `two requests sent at once never share the prepared address`() = test {
        val request = requestAddresses()
        sut.prepareRequestAddress(PAYER).getOrThrow()
        val sent = List(2) { async { sut.newRequestAddress(PAYER).getOrThrow() } }

        request.backsUpAtOnce = true
        request.uploads.single().complete(true)

        assertEquals(setOf("bcrt1q0", "bcrt1q1"), sent.map { it.await() }.toSet())
    }

    @Test
    fun `an address prepared after a wipe is backed up for the new wallet`() = test {
        val request = requestAddresses()
        request.backsUpAtOnce = true
        sut.prepareRequestAddress(PAYER).getOrThrow()

        request.reservations.clear()
        request.nextIndex = 0
        sut.resetState()

        assertEquals("bcrt1q0", sut.prepareRequestAddress(PAYER).getOrThrow())
        assertEquals(2, request.uploads.size)
    }

    /** Real reservations of addresses "bcrt1q0", "bcrt1q1" and so on, with wallet backups that end when told to. */
    private inner class RequestAddresses(private val store: PrivatePaykitReservationStore) {
        val uploads = mutableListOf<CompletableDeferred<Boolean>>()
        val awaited = mutableListOf<Any?>()
        var backsUpAtOnce = false
        var nextIndex = 0
        val reservations = reservationRepo()

        fun reservationRepo() = PrivatePaykitAddressReservationRepo(
            testDispatcher,
            store,
            settingsStore,
            coreService,
            lightningRepo,
            cacheStore,
            keychain,
            backupRepo = { backupRepo },
        )
    }

    private suspend fun requestAddresses(): RequestAddresses {
        val data = MutableStateFlow(PrivatePaykitReservationData())
        val store = mock<PrivatePaykitReservationStore> { on { this.data } doReturn data }
        whenever(store.update(any())).doSuspendableAnswer {
            data.update(it.getArgument<(PrivatePaykitReservationData) -> PrivatePaykitReservationData>(0))
        }
        whenever(store.reset()).doSuspendableAnswer { data.value = PrivatePaykitReservationData() }
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(settingsStore.data).thenReturn(flowOf(SettingsData()))
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        val request = RequestAddresses(store)
        whenever(lightningRepo.newAddressInfoForType(AddressType.P2WPKH)).doSuspendableAnswer {
            val index = request.nextIndex++
            Result.success(AddressDerivationInfo("bcrt1q$index", index))
        }
        whenever(lightningRepo.revealReceiveAddresses(any(), any())).thenReturn(Result.success(Unit))
        whenever(lightningRepo.getAddressBalance(any())).thenReturn(Result.success(0u))
        whenever(backupRepo.startWalletBackup()).thenAnswer {
            CompletableDeferred<Boolean>().also {
                request.uploads += it
                if (request.backsUpAtOnce) it.complete(true)
            }
        }
        whenever(backupRepo.backUpWalletBeforeSending(anyOrNull())).doSuspendableAnswer {
            val started = it.getArgument<CompletableDeferred<Boolean>?>(0)
            request.awaited += started
            started?.await() ?: true
        }
        sut = createSut(reservationRepo = request.reservations)
        return request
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
        verify(cacheStore, never()).setOnchainAddress(any())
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
        verify(cacheStore).setBip21(testBip21)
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
        verify(settingsStore).addLastUsedTag(ACTIVITY_TAG)
        verify(preActivityMetadataRepo).addPreActivityMetadataTags(ADDRESS, listOf(ACTIVITY_TAG))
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
        whenever(preActivityMetadataRepo.addPreActivityMetadataTags(ADDRESS, listOf(ACTIVITY_TAG)))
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
            Event.ChannelClosed(
                channelId = "testChannelId",
                userChannelId = "testUserChannelId",
                counterpartyNodeId = null,
                reason = null,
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
            Event.ChannelClosed(
                channelId = "testChannelId",
                userChannelId = "testUserChannelId",
                counterpartyNodeId = null,
                reason = null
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
            Event.ChannelClosed(
                channelId = "testChannelId",
                userChannelId = "testUserChannelId",
                counterpartyNodeId = null,
                reason = null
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
            Event.PaymentReceived(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
                customRecords = emptyList(),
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
            Event.PaymentReceived(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
                customRecords = emptyList(),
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
            Event.PaymentReceived(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
                customRecords = emptyList(),
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )

        assertEquals("", sut.walletState.value.bolt11)
        assertFalse(sut.walletState.value.bip21.contains(INVOICE))
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS))
        verify(cacheStore, never()).invalidateReceiveLightningInvoice(any())
        verify(lightningRepo, never()).createInvoice(anyOrNull(), any(), any(), any())
        verify(preActivityMetadataRepo, never()).addPreActivityMetadata(any())
    }

    @Test
    fun `refreshBip21ForEvent PaymentReceived should preserve an unrelated receive invoice`() = test {
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        sut.setBip21("bitcoin:$ADDRESS?lightning=$INVOICE")

        sut.refreshBip21ForEvent(
            Event.PaymentReceived(
                paymentId = "testPaymentId",
                paymentHash = "unrelatedPaymentHash",
                amountMsat = 1000uL,
                customRecords = emptyList(),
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
            event = Event.PaymentReceived(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
                customRecords = emptyList(),
            ),
            settledReceiveInvoice = SettledReceiveInvoice(INVOICE),
        )

        assertEquals(INVOICE_REPLACEMENT, sut.walletState.value.bolt11)
        assertTrue(sut.walletState.value.bip21.contains(INVOICE_REPLACEMENT))
        verify(privatePaykitAddressReservationRepo, never()).nextReusableReceiveAddress()
    }

    @Test
    fun `refreshBip21ForEvent OnchainTransactionReceived rotates the settled address`() = test {
        sut.setOnchainAddress(ADDRESS)
        sut.setBolt11(INVOICE)
        sut.setBip21("bitcoin:$ADDRESS?lightning=$INVOICE")

        sut.refreshBip21ForEvent(
            event = Event.OnchainTransactionReceived(
                txid = "txid",
                details = mock<TransactionDetails>(),
            ),
            settledReceiveAddress = SettledReceiveAddress(ADDRESS),
        )

        assertEquals(ADDRESS_NEW, sut.walletState.value.onchainAddress)
        assertTrue(sut.walletState.value.bip21.contains(ADDRESS_NEW))
        assertTrue(sut.walletState.value.bip21.contains(INVOICE))
        verify(privatePaykitAddressReservationRepo).nextReusableReceiveAddress()
        verify(coreService, never()).isAddressUsed(any())
    }

    @Test
    fun `refreshBip21ForEvent OnchainTransactionReceived preserves a replacement address`() = test {
        sut.setOnchainAddress(ADDRESS_NEW)
        sut.setBolt11(INVOICE)
        sut.setBip21("bitcoin:$ADDRESS_NEW?lightning=$INVOICE")

        sut.refreshBip21ForEvent(
            event = Event.OnchainTransactionReceived(
                txid = "txid",
                details = mock<TransactionDetails>(),
            ),
            settledReceiveAddress = SettledReceiveAddress(ADDRESS),
        )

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
            Event.PaymentReceived(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1000uL,
                customRecords = emptyList(),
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
            Event.PaymentReceived(
                paymentId = "testPaymentId",
                paymentHash = "testPaymentHash",
                amountMsat = 1_000_000uL,
                customRecords = emptyList(),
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
            Event.PaymentReceived(
                paymentId = "testPaymentId",
                paymentHash = "cachedHash",
                amountMsat = 1_000_000uL,
                customRecords = emptyList(),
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
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull(), any())).thenReturn(Result.success(Unit))

        val result = sut.wipeWallet()

        assertTrue(result.isSuccess)
        verify(wipeWalletUseCase).invoke(any(), any(), any(), isNull(), eq(true))
    }

    @Test
    fun `a wipe that began before isn't at its first try`() = test {
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), anyOrNull(), any())).thenReturn(Result.success(Unit))

        sut.resumeWipe()
        verify(wipeWalletUseCase).invoke(any(), any(), any(), isNull(), eq(false))

        sut.wipeWallet(expectedPendingAttemptId = "pending")
        verify(wipeWalletUseCase).invoke(any(), any(), any(), eq("pending"), eq(false))
    }

    @Test
    fun `wipeWallet re-reads wallet existence when the wipe is incomplete`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull(), any()))
            .thenReturn(Result.failure(WipeIncomplete()))

        val result = sut.wipeWallet()

        assertTrue(result.isFailure)
        assertTrue(sut.walletState.value.walletExists)
    }

    @Test
    fun `canceled wipe refreshes acknowledged credential erasure without claiming completion`() = test {
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        sut.setWalletExistsState()
        assertTrue(sut.walletState.value.walletExists)
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull(), any())).thenAnswer {
            whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(false)
            throw CancellationException("Canceled after credential erasure")
        }
        assertFailsWith<CancellationException> { sut.wipeWallet() }
        assertFalse(sut.walletState.value.walletExists)
    }

    @Test
    fun `wipeWallet should return failure when use case fails`() = test {
        whenever(wipeWalletUseCase.invoke(any(), any(), any(), isNull(), any())).thenReturn(Result.failure(error))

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
        whenever(keychain.exists(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(true)
        val observed = async(UnconfinedTestDispatcher(testScheduler)) {
            sut.walletState.first { it.walletExists }
            runCatching { connectionRecovery.captureRuntimeOwner() }
        }
        sut.restoreWallet("restored-mnemonic", null).getOrThrow()
        assertTrue(observed.await().isSuccess)
    }
}
