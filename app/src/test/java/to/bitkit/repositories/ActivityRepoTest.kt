package to.bitkit.repositories

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.ActivityFilter
import com.synonym.bitkitcore.ActivityTags
import com.synonym.bitkitcore.ClosedChannelDetails
import com.synonym.bitkitcore.CrossChainTransfer
import com.synonym.bitkitcore.LightningActivity
import com.synonym.bitkitcore.OnchainActivity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.PreActivityMetadata
import com.synonym.bitkitcore.SortDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.lightningdevkit.ldknode.PaymentDetails
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argThat
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.HwWalletStore
import to.bitkit.data.dto.PendingBoostActivity
import to.bitkit.ext.create
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.ActivityBackupV1
import to.bitkit.models.KnownDevice
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.WalletScope
import to.bitkit.services.CoreService
import to.bitkit.services.HwSnapshotResult
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import to.bitkit.test.UsdtSpendingFixtures
import to.bitkit.test.connectionRecoveryFixture
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class ActivityRepoTest : BaseUnitTest() {

    private val coreService = mock<CoreService>()
    private val lightningRepo = mock<LightningRepo>()
    private val blocktankRepo = mock<BlocktankRepo>()
    private val transferRepo = mock<TransferRepo>()
    private val cacheStore = mock<CacheStore>()
    private val clock = mock<Clock>()

    private val hwWalletStore = mock<HwWalletStore>()
    private val connectionRecovery = connectionRecoveryFixture(mock())
    private lateinit var sut: ActivityRepo

    private val testPaymentDetails = mock<PaymentDetails> {
        on { id } doReturn "payment1"
    }

    private val testActivityV1 = mock<LightningActivity> {
        on { id } doReturn "activity1"
        on { walletId } doReturn "wallet0"
    }

    private val testActivity = mock<Activity.Lightning> {
        on { v1 } doReturn testActivityV1
    }

    private val backupTags by lazy { ActivityTags(WalletScope.default, "activity1", listOf("daily")) }

    private val backupClosedChannel = mock<ClosedChannelDetails>()

    private val baseOnchainActivity = OnchainActivity.create(
        walletId = "wallet0",
        id = "base_activity_id",
        txType = PaymentType.SENT,
        txId = "base_tx_id",
        value = 1000uL,
        fee = 100uL,
        address = "bc1test",
        timestamp = 1234567890uL,
        feeRate = 10uL,
    )

    private fun createOnchainActivity(
        walletId: String = baseOnchainActivity.walletId,
        id: String = baseOnchainActivity.id,
        txId: String = baseOnchainActivity.txId,
        value: ULong = baseOnchainActivity.value,
        fee: ULong = baseOnchainActivity.fee,
        feeRate: ULong = baseOnchainActivity.feeRate,
        address: String = baseOnchainActivity.address,
        confirmed: Boolean = baseOnchainActivity.confirmed,
        timestamp: ULong = baseOnchainActivity.timestamp,
        isBoosted: Boolean = baseOnchainActivity.isBoosted,
        boostTxIds: List<String> = baseOnchainActivity.boostTxIds,
        isTransfer: Boolean = baseOnchainActivity.isTransfer,
        doesExist: Boolean = baseOnchainActivity.doesExist,
        confirmTimestamp: ULong? = baseOnchainActivity.confirmTimestamp,
        channelId: String? = baseOnchainActivity.channelId,
        transferTxId: String? = baseOnchainActivity.transferTxId,
        contact: String? = baseOnchainActivity.contact,
        createdAt: ULong? = baseOnchainActivity.createdAt,
        updatedAt: ULong? = baseOnchainActivity.updatedAt,
    ): Activity.Onchain {
        return Activity.Onchain(
            v1 = baseOnchainActivity.copy(
                walletId = walletId,
                id = id,
                txId = txId,
                value = value,
                fee = fee,
                feeRate = feeRate,
                address = address,
                confirmed = confirmed,
                timestamp = timestamp,
                isBoosted = isBoosted,
                boostTxIds = boostTxIds,
                isTransfer = isTransfer,
                doesExist = doesExist,
                confirmTimestamp = confirmTimestamp,
                channelId = channelId,
                transferTxId = transferTxId,
                contact = contact,
                createdAt = createdAt,
                updatedAt = updatedAt
            )
        )
    }

    @Before
    fun setUp() {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        whenever(coreService.activity).thenReturn(mock())
        whenever { coreService.activity.getWalletIds() }.thenReturn(setOf(WalletScope.default))
        whenever { hwWalletStore.loadKnownDevices() }.thenReturn(emptyList())
        mockPaymentImport()
        whenever(clock.now()).thenReturn(Clock.System.now())
        whenever(lightningRepo.lightningState).thenReturn(MutableStateFlow(LightningState()))
        whenever(blocktankRepo.blocktankState).thenReturn(MutableStateFlow(BlocktankState()))
        whenever { transferRepo.getChannelIdsByFundingTxId() }.thenReturn(Result.success(emptyMap()))

        sut = createSut()
    }

    private fun createSut(cacheStore: CacheStore = this.cacheStore) = ActivityRepo(
        bgDispatcher = testDispatcher,
        ioDispatcher = testDispatcher,
        coreService = coreService,
        lightningRepo = lightningRepo,
        blocktankRepo = blocktankRepo,
        cacheStore = cacheStore,
        hwWalletStore = hwWalletStore,
        transferRepo = transferRepo,
        connectionRecovery = connectionRecovery,
        clock = clock,
    )

    @Test
    fun `RBF publishes only a complete replacement and resolves stale rows across repeated boosts`() = test {
        val original = createOnchainActivity(id = "a", txId = "tx-a", walletId = WalletScope.default)
        val replacement = createOnchainActivity(id = "b", txId = "tx-b", walletId = WalletScope.default)
        val latest = createOnchainActivity(id = "c", txId = "tx-c", walletId = WalletScope.default)
        val published = CompletableDeferred<Unit>()
        whenever(coreService.activity.publishRbfBoost("tx-a", "tx-b")).doSuspendableAnswer {
            published.await()
            replacement
        }
        val tagsBefore = sut.activityTagsChanged.value
        val pending = async { sut.publishRbfBoost("tx-a", "tx-b") }
        assertEquals(original, sut.resolvePublishedRbfActivity(original))
        assertFalse(sut.isLocalRbfBoost("tx-a"))
        assertEquals(tagsBefore, sut.activityTagsChanged.value)
        published.complete(Unit)
        assertTrue(pending.await().isSuccess)
        assertEquals(replacement, sut.resolvePublishedRbfActivity(original))
        assertTrue(sut.isLocalRbfBoost("tx-a"))
        assertTrue(sut.activityTagsChanged.value > tagsBefore)
        whenever(coreService.activity.publishRbfBoost("tx-b", "tx-c")).thenReturn(latest)
        sut.publishRbfBoost("tx-b", "tx-c").getOrThrow()
        sut.publishRbfBoost("tx-a", "tx-b").getOrThrow()
        assertEquals(latest, sut.resolvePublishedRbfActivity(original))
        assertEquals(latest, sut.resolvePublishedRbfActivity(replacement))
        val foreign = original.copy(v1 = original.v1.copy(walletId = "hardware"))
        assertEquals(foreign, sut.resolvePublishedRbfActivity(foreign))
        sut.resetState()
        assertEquals(original, sut.resolvePublishedRbfActivity(original))
        assertFalse(sut.isLocalRbfBoost("tx-a"))
    }

    @Test
    fun `confirmed original is not redirected to its evicted replacement`() = test {
        val replacement = createOnchainActivity(id = "b", txId = "tx-b", walletId = WalletScope.default)
        whenever(coreService.activity.publishRbfBoost("tx-a", "tx-b")).thenReturn(replacement)
        sut.publishRbfBoost("tx-a", "tx-b").getOrThrow()
        val confirmedOriginal = createOnchainActivity(
            id = "a",
            txId = "tx-a",
            walletId = WalletScope.default,
            confirmed = true,
        )
        assertEquals(confirmedOriginal, sut.resolvePublishedRbfActivity(confirmedOriginal))
    }

    @Test
    fun `wallet reset rejects completion from the old RBF publication`() = test {
        val published = CompletableDeferred<Unit>()
        val replacement = createOnchainActivity(txId = "tx-b", walletId = WalletScope.default)
        whenever(coreService.activity.publishRbfBoost("tx-a", "tx-b")).doSuspendableAnswer {
            published.await()
            replacement
        }
        val pending = async { sut.publishRbfBoost("tx-a", "tx-b") }
        sut.resetState()
        published.complete(Unit)
        assertTrue(pending.await().isFailure)
        assertFalse(sut.isLocalRbfBoost("tx-a"))
    }

    @Test
    fun `failed or cancelled RBF publication never publishes a replacement route`() = test {
        val original = createOnchainActivity(txId = "tx-a", walletId = WalletScope.default)
        whenever(coreService.activity.publishRbfBoost("tx-a", "tx-b"))
            .thenThrow(IllegalStateException("storage failed"), CancellationException("cancelled"))
        val before = sut.activitiesChanged.value
        assertTrue(sut.publishRbfBoost("tx-a", "tx-b").isFailure)
        assertEquals(before, sut.activitiesChanged.value)
        assertEquals(original, sut.resolvePublishedRbfActivity(original))
        assertFalse(sut.isLocalRbfBoost("tx-a"))
        assertFailsWith<CancellationException> { sut.publishRbfBoost("tx-a", "tx-b") }
        assertEquals(before, sut.activitiesChanged.value)
    }

    @Test
    fun `observed hardware payment completes only after original Sent activity is durable`() = test {
        val txid = "ab".repeat(32)
        val wallet = "original-hardware-wallet"
        val original = baseOnchainActivity.copy(walletId = wallet, txId = txid)
        whenever(coreService.activity.restoreSentOnchainTags(txid, wallet)).thenReturn(false)
        whenever(coreService.activity.getOnchainActivityByTxId(txid, wallet))
            .thenReturn(null)
            .thenReturn(original.copy(walletId = "different-wallet"))
            .thenReturn(original)
        val before = sut.activitiesChanged.value

        assertTrue(
            sut.completeObservedHardwarePayment(
                wallet,
                txid,
                original.address,
                original.value,
                original.fee,
                original.feeRate
            ).isFailure
        )
        assertEquals(before, sut.activitiesChanged.value)
        assertTrue(
            sut.completeObservedHardwarePayment(
                wallet,
                txid,
                original.address,
                original.value,
                original.fee,
                original.feeRate
            ).isFailure
        )
        assertEquals(before, sut.activitiesChanged.value)
        sut.completeObservedHardwarePayment(
            wallet,
            txid,
            original.address,
            original.value,
            original.fee,
            original.feeRate
        ).getOrThrow()
        assertTrue(sut.activitiesChanged.value > before)
        verify(coreService.activity).restoreSentOnchainTags(txid, wallet)
        verify(coreService.activity, times(3)).createSentOnchainActivityFromSendResult(
            txid,
            original.address,
            original.value,
            original.fee,
            original.feeRate,
            false,
            null,
            wallet,
        )
    }

    private val importedPaymentLists = mutableListOf<List<PaymentDetails>>()

    private fun mockPaymentImport() {
        whenever {
            coreService.activity.syncLdkNodePaymentsToActivities(any(), eq(false), any())
        }.doSuspendableAnswer { invocation ->
            val fetch = invocation.getArgument<suspend () -> List<PaymentDetails>>(0)
            val payments = fetch()
            val channels = invocation.getArgument<suspend (List<PaymentDetails>) -> Map<String, String>>(2)
            channels(payments)
            importedPaymentLists.add(payments)
            Unit
        }
    }

    private fun setupSyncActivitiesMocks(
        cacheData: AppCacheData,
    ) {
        whenever(cacheStore.data).thenReturn(flowOf(cacheData))
        whenever { lightningRepo.getPayments() }.thenReturn(Result.success(emptyList()))
        mockPaymentImport()
        whenever { transferRepo.syncTransferStates() }.thenReturn(Result.success(Unit))
        whenever { coreService.activity.allPossibleTags() }.thenReturn(emptyList())
    }

    @Test
    fun `Paykit backfill notifies activity observers only after a changed row`() = test {
        whenever(coreService.activity.backfillPaykitContacts()).thenReturn(false, true)

        sut.backfillPaykitContacts().getOrThrow()
        assertEquals(0L, sut.activitiesChanged.value)
        sut.backfillPaykitContacts().getOrThrow()
        assertTrue(sut.activitiesChanged.value > 0L)
        assertEquals(0L, sut.activityTagsChanged.value)
    }

    @Test
    fun `Paykit backfill preserves cancellation`() = test {
        whenever(coreService.activity.backfillPaykitContacts()).thenThrow(CancellationException("canceled"))
        assertFailsWith<CancellationException> { sut.backfillPaykitContacts() }
    }

    @Test
    fun `simultaneous activity syncs share one operation and its failure`() = test {
        val response = CompletableDeferred<Result<List<PaymentDetails>>>()
        val failure = IllegalStateException("Node unavailable")
        whenever(lightningRepo.getPayments()).doSuspendableAnswer { response.await() }
        val calls = List(256) { async { sut.syncActivities() } }
        runCurrent()
        assertTrue(sut.isSyncingLdkNodePayments.value)
        verify(lightningRepo, times(1)).getPayments()
        response.complete(Result.failure(failure))
        assertTrue(calls.awaitAll().all { it.exceptionOrNull() === failure })
        assertFalse(sut.isSyncingLdkNodePayments.value)
        sut.syncActivities()
        verify(lightningRepo, times(2)).getPayments()
    }

    @Test
    fun `cancelled and timed out waiters cannot reset the active sync`() = test {
        val response = CompletableDeferred<Result<List<PaymentDetails>>>()
        whenever(lightningRepo.getPayments()).doSuspendableAnswer { response.await() }
        val owner = async { sut.syncActivities() }
        runCurrent()
        val cancelled = async { sut.syncActivities() }
        val waiting = async { sut.syncActivities() }
        runCurrent()
        cancelled.cancel()
        advanceTimeBy(40_001)
        runCurrent()
        assertTrue(waiting.await().isFailure)
        assertTrue(sut.isSyncingLdkNodePayments.value)
        val later = async { sut.syncActivities() }
        runCurrent()
        verify(lightningRepo, times(1)).getPayments()
        owner.cancel()
        runCurrent()
        assertTrue(owner.isCancelled)
        assertFalse(later.isCancelled)
        val interrupted = later.await().exceptionOrNull()
        assertTrue(interrupted is AppError)
        assertTrue(interrupted.cause is CancellationException)
        assertFalse(sut.isSyncingLdkNodePayments.value)
        response.complete(Result.failure(IllegalStateException("Unavailable")))
        sut.syncActivities()
        verify(lightningRepo, times(2)).getPayments()
    }

    @Test
    fun `successful overlap stays reserved through transfer updates`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        val transfers = CompletableDeferred<Result<Unit>>()
        whenever(transferRepo.syncTransferStates()).doSuspendableAnswer { transfers.await() }
        val owner = async { sut.syncActivities() }
        runCurrent()
        val waiting = List(16) { async { sut.syncActivities() } }
        runCurrent()
        assertFalse(owner.isCompleted)
        assertTrue(waiting.none { it.isCompleted })
        assertTrue(sut.isSyncingLdkNodePayments.value)
        verify(lightningRepo, times(1)).getPayments()
        transfers.complete(Result.success(Unit))
        assertTrue(owner.await().isSuccess)
        assertTrue(waiting.awaitAll().all { it.isSuccess })
        assertFalse(sut.isSyncingLdkNodePayments.value)
        assertTrue(sut.syncActivities().isSuccess)
        verify(lightningRepo, times(2)).getPayments()
    }

    @Test
    fun `fresh callers import payments added after the active snapshot`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        val transfers = CompletableDeferred<Result<Unit>>()
        whenever(transferRepo.syncTransferStates()).doSuspendableAnswer { transfers.await() }
        val owner = async { sut.syncActivities() }
        runCurrent()
        val newPayments = listOf(testPaymentDetails)
        val paymentResponse = CompletableDeferred<Result<List<PaymentDetails>>>()
        whenever(lightningRepo.getPayments()).doSuspendableAnswer { paymentResponse.await() }
        val fresh = List(16) { async { sut.syncActivities(requireFresh = true) } }
        runCurrent()
        assertTrue(fresh.none { it.isCompleted })
        verify(lightningRepo, times(1)).getPayments()
        transfers.complete(Result.success(Unit))
        assertTrue(owner.await().isSuccess)
        runCurrent()
        assertTrue(fresh.none { it.isCompleted })
        paymentResponse.complete(Result.success(newPayments))
        assertTrue(fresh.awaitAll().all { it.isSuccess })
        assertEquals(newPayments, importedPaymentLists.last())
        verify(lightningRepo, times(2)).getPayments()
        assertFalse(sut.isSyncingLdkNodePayments.value)
    }

    @Test
    fun `fresh callers retry after cancelled or failed refreshes`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        val responses = ArrayDeque<CompletableDeferred<Result<List<PaymentDetails>>>>()
        whenever(lightningRepo.getPayments()).doSuspendableAnswer { responses.removeFirst().await() }
        listOf(true, false).forEachIndexed { index, cancelOwner ->
            val response = CompletableDeferred<Result<List<PaymentDetails>>>()
            val nextResponse = CompletableDeferred<Result<List<PaymentDetails>>>()
            responses.addLast(response)
            responses.addLast(nextResponse)
            val owner = async { sut.syncActivities() }
            runCurrent()
            val fresh = async { sut.syncActivities(requireFresh = true) }
            runCurrent()
            assertFalse(fresh.isCompleted)

            if (cancelOwner) owner.cancel() else response.complete(Result.failure(AppError("Unavailable")))
            runCurrent()
            assertFalse(fresh.isCompleted)
            val payments = listOf(testPaymentDetails)
            nextResponse.complete(Result.success(payments))
            assertTrue(fresh.await().isSuccess)
            if (cancelOwner) assertTrue(owner.isCancelled) else assertTrue(owner.await().isFailure)
            verify(lightningRepo, times(2 * (index + 1))).getPayments()
            assertEquals(index + 1, importedPaymentLists.count { it == payments })
            assertFalse(sut.isSyncingLdkNodePayments.value)
        }
    }

    @Test
    fun `recordRbfBoost passes scoped identifiers and rate to core without rewriting the original`() = test {
        val original = createOnchainActivity(walletId = "trezor:test").v1
        whenever(clock.now()).thenReturn(Instant.fromEpochSeconds(200))

        val result = sut.recordRbfBoost(original, "replacement-tx", 25uL)

        assertTrue(result.isSuccess)
        verify(coreService.activity).recordRbfBoost(original.id, "replacement-tx", 25uL, original.walletId)
        verify(coreService.activity, never()).update(any(), any())
        assertEquals(200_000L, sut.activitiesChanged.value)
        assertEquals(200_000L, sut.activityTagsChanged.value)
    }

    @Test
    fun `recordRbfBoost propagates storage failure without notifying observers`() = test {
        val original = createOnchainActivity().v1
        val failure = AppError(message = "storage unavailable")
        whenever(coreService.activity.recordRbfBoost(original.id, "replacement-tx", 25uL, original.walletId))
            .thenAnswer { throw failure }

        val result = sut.recordRbfBoost(original, "replacement-tx", 25uL)

        assertEquals(failure, result.exceptionOrNull())
        assertEquals(0L, sut.activitiesChanged.value)
        assertEquals(0L, sut.activityTagsChanged.value)
    }

    @Test
    fun `recordRbfBoost preserves coroutine cancellation`() = test {
        val original = createOnchainActivity().v1
        whenever(coreService.activity.recordRbfBoost(original.id, "replacement-tx", 25uL, original.walletId))
            .thenThrow(CancellationException("cancelled"))

        assertFailsWith<CancellationException> { sut.recordRbfBoost(original, "replacement-tx", 25uL) }
        assertEquals(0L, sut.activitiesChanged.value)
    }

    @Test
    fun `syncActivities success flow`() = test {
        val payments = listOf(testPaymentDetails)
        whenever { lightningRepo.getPayments() }.thenReturn(Result.success(payments))
        whenever {
            coreService.activity.getActivity(any<String>(), eq(WalletScope.default))
        }.thenReturn(null)
        mockPaymentImport()
        whenever { transferRepo.syncTransferStates() }.thenReturn(Result.success(Unit))
        whenever { coreService.activity.allPossibleTags() }.thenReturn(emptyList())

        val result = sut.syncActivities()

        assertTrue(result.isSuccess)
        verify(lightningRepo).getPayments()
        verify(coreService.activity).syncLdkNodePaymentsToActivities(any(), any(), any())
        assertFalse(sut.isSyncingLdkNodePayments.value)
    }

    @Test
    fun `syncActivities handles lightningRepo failure`() = test {
        val exception = Exception("Lightning repo failed")
        whenever { lightningRepo.getPayments() }.thenReturn(Result.failure(exception))

        val result = sut.syncActivities()

        assertTrue(result.isFailure)
        assertEquals(exception, result.exceptionOrNull())
        assertFalse(sut.isSyncingLdkNodePayments.value)
    }

    @Test
    fun `findActivityByPaymentId returns failure when activity not found after sync`() = test {
        val paymentId = "payment123"

        whenever {
            coreService.activity.get(
                walletId = eq(WalletScope.default),
                filter = any(),
                txType = any(),
                tags = any(),
                search = any(),
                minDate = any(),
                maxDate = any(),
                limit = any(),
                sortDirection = any()
            )
        }.thenReturn(emptyList())

        whenever { lightningRepo.sync() }.thenReturn(Result.success(LightningRepo.SyncRun.Synced))
        whenever { lightningRepo.getPayments() }.thenReturn(Result.success(emptyList()))

        val result = sut.findActivityByPaymentId(
            paymentHashOrTxId = paymentId,
            type = ActivityFilter.LIGHTNING,
            txType = PaymentType.RECEIVED
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `getActivities returns activities successfully`() = test {
        val activities = listOf(testActivity)
        whenever {
            coreService.activity.get(
                walletId = WalletScope.default,
                filter = ActivityFilter.ALL,
                txType = PaymentType.RECEIVED,
                tags = listOf("tag1"),
                search = "search",
                minDate = 1000u,
                maxDate = 2000u,
                limit = 50u,
                sortDirection = SortDirection.DESC
            )
        }.thenReturn(activities)

        val result = sut.getActivities(
            filter = ActivityFilter.ALL,
            txType = PaymentType.RECEIVED,
            tags = listOf("tag1"),
            search = "search",
            minDate = 1000u,
            maxDate = 2000u,
            limit = 50u,
            sortDirection = SortDirection.DESC
        )

        assertTrue(result.isSuccess)
        assertEquals(activities, result.getOrThrow())
    }

    @Test
    fun `getActivity returns activity when found`() = test {
        val activityId = "activity123"
        whenever {
            coreService.activity.getActivity(activityId, WalletScope.default)
        }.thenReturn(testActivity)

        val result = sut.getActivity(activityId)

        assertTrue(result.isSuccess)
        assertEquals(testActivity, result.getOrThrow())
    }

    @Test
    fun `getActivity rethrows cancellation`() = test {
        val cancellation = CancellationException("cancelled")
        whenever(coreService.activity.getActivity("activity123", WalletScope.default)).thenThrow(cancellation)

        val thrown = assertFailsWith<CancellationException> {
            sut.getActivity("activity123")
        }

        assertEquals(cancellation.message, thrown.message)
    }

    @Test
    fun `persistHwSnapshot replaces the wallet snapshot and notifies observers`() = test {
        val walletId = "hardware-wallet"
        val activity = createOnchainActivity().copy(
            v1 = baseOnchainActivity.copy(walletId = walletId)
        )
        whenever(
            coreService.activity.replaceHwSnapshot(
                walletId = walletId,
                activities = listOf(activity),
                transactionDetails = emptyList(),
                transferChannelIdsByFundingTxId = emptyMap(),
            )
        ).thenReturn(HwSnapshotResult(listOf(activity), removedActivities = false))

        val result = sut.persistHwSnapshot(walletId, listOf(activity), emptyList())

        assertEquals(listOf(activity), result.getOrThrow())
        verify(coreService.activity).replaceHwSnapshot(walletId, listOf(activity), emptyList(), emptyMap())
    }

    @Test
    fun `persistHwSnapshot signals tag changes only when activities were removed`() = test {
        val walletId = "hardware-wallet"
        val activity = createOnchainActivity().copy(v1 = baseOnchainActivity.copy(walletId = walletId))
        whenever(
            coreService.activity.replaceHwSnapshot(
                walletId = walletId,
                activities = listOf(activity),
                transactionDetails = emptyList(),
                transferChannelIdsByFundingTxId = emptyMap(),
            )
        ).thenReturn(HwSnapshotResult(listOf(activity), removedActivities = false))

        val tagsBefore = sut.activityTagsChanged.value
        sut.persistHwSnapshot(walletId, listOf(activity), emptyList())

        // A plain upsert cannot drop tags, so backups carrying tags must not be rewritten for it.
        assertEquals(tagsBefore, sut.activityTagsChanged.value)
        assertTrue(sut.activitiesChanged.value > 0L)

        whenever(
            coreService.activity.replaceHwSnapshot(
                walletId = walletId,
                activities = listOf(activity),
                transactionDetails = emptyList(),
                transferChannelIdsByFundingTxId = emptyMap(),
            )
        ).thenReturn(HwSnapshotResult(listOf(activity), removedActivities = true))

        sut.persistHwSnapshot(walletId, listOf(activity), emptyList())

        // A deletion cascades to that activity's tags, so the tag signal must fire.
        assertTrue(sut.activityTagsChanged.value > tagsBefore)
    }

    @Test
    fun `persistHwSnapshot forwards known transfer channel ids to the merge`() = test {
        val walletId = "hardware-wallet"
        val activity = createOnchainActivity().copy(
            v1 = baseOnchainActivity.copy(walletId = walletId)
        )
        val channelIds = mapOf("base_tx_id" to "channel-1")
        whenever(transferRepo.getChannelIdsByFundingTxId()).thenReturn(Result.success(channelIds))
        whenever(
            coreService.activity.replaceHwSnapshot(
                walletId = walletId,
                activities = listOf(activity),
                transactionDetails = emptyList(),
                transferChannelIdsByFundingTxId = channelIds,
            )
        ).thenReturn(HwSnapshotResult(listOf(activity), removedActivities = false))

        val result = sut.persistHwSnapshot(walletId, listOf(activity), emptyList())

        assertEquals(listOf(activity), result.getOrThrow())
        verify(coreService.activity).replaceHwSnapshot(walletId, listOf(activity), emptyList(), channelIds)
    }

    @Test
    fun `persistHwSnapshot still persists when transfer lookup fails`() = test {
        val walletId = "hardware-wallet"
        val activity = createOnchainActivity().copy(
            v1 = baseOnchainActivity.copy(walletId = walletId)
        )
        whenever(transferRepo.getChannelIdsByFundingTxId()).thenReturn(Result.failure(AppError("db down")))
        whenever(
            coreService.activity.replaceHwSnapshot(
                walletId = walletId,
                activities = listOf(activity),
                transactionDetails = emptyList(),
                transferChannelIdsByFundingTxId = emptyMap(),
            )
        ).thenReturn(HwSnapshotResult(listOf(activity), removedActivities = false))

        val result = sut.persistHwSnapshot(walletId, listOf(activity), emptyList())

        assertEquals(listOf(activity), result.getOrThrow())
        verify(coreService.activity).replaceHwSnapshot(walletId, listOf(activity), emptyList(), emptyMap())
    }

    @Test
    fun `deleteForWallet removes scoped Core activity`() = test {
        whenever(coreService.activity.deleteByWalletId("hardware-wallet")).thenReturn(2u)

        val result = sut.deleteForWallet("hardware-wallet")

        assertTrue(result.isSuccess)
        verify(coreService.activity).deleteByWalletId("hardware-wallet")
    }

    @Test
    fun `getActivity returns null when not found`() = test {
        val activityId = "activity123"
        whenever {
            coreService.activity.getActivity(activityId, WalletScope.default)
        }.thenReturn(null)

        val result = sut.getActivity(activityId)

        assertTrue(result.isSuccess)
        assertNull(result.getOrThrow())
    }

    private suspend fun stubContactActivities(activities: List<Activity>) {
        whenever(
            coreService.activity.get(
                walletId = null,
                filter = ActivityFilter.ALL,
                txType = null,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = SortDirection.DESC,
            )
        ).thenReturn(activities)
    }

    @Test
    fun `contactActivities filters replaced sent transaction`() = test {
        val contactPublicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val replacedTxId = "replaced_tx_id"
        val replacedActivity = createOnchainActivity(
            walletId = WalletScope.default,
            id = "replaced_activity_id",
            txId = replacedTxId,
            doesExist = false,
            contact = contactPublicKey,
        )
        val replacementActivity = createOnchainActivity(
            walletId = WalletScope.default,
            id = "replacement_activity_id",
            txId = "replacement_tx_id",
            boostTxIds = listOf(replacedTxId),
            contact = contactPublicKey,
        )
        whenever(coreService.activity.getTxIdsInBoostTxIds(WalletScope.default)).thenReturn(setOf(replacedTxId))
        stubContactActivities(listOf(replacedActivity, replacementActivity))

        val result = sut.contactActivities(contactPublicKey)

        assertEquals(listOf(replacementActivity), result.getOrThrow())
    }

    @Test
    fun `contactActivities keeps hardware sent row whose txId is boosted only in default wallet`() = test {
        val contactPublicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val hardwareWalletId = "hardware-wallet"
        val sharedTxId = "shared_tx_id"
        val defaultReplacementActivity = createOnchainActivity(
            walletId = WalletScope.default,
            id = "default_replacement_id",
            txId = "default_replacement_tx_id",
            boostTxIds = listOf(sharedTxId),
            contact = contactPublicKey,
        )
        val hardwareActivity = createOnchainActivity(
            walletId = hardwareWalletId,
            id = "hardware_activity_id",
            txId = sharedTxId,
            doesExist = false,
            contact = contactPublicKey,
        )
        whenever(coreService.activity.getTxIdsInBoostTxIds(WalletScope.default)).thenReturn(setOf(sharedTxId))
        whenever(coreService.activity.getTxIdsInBoostTxIds(hardwareWalletId)).thenReturn(emptySet())
        stubContactActivities(listOf(defaultReplacementActivity, hardwareActivity))

        val result = sut.contactActivities(contactPublicKey)

        assertEquals(listOf(defaultReplacementActivity, hardwareActivity), result.getOrThrow())
    }

    @Test
    fun `contactActivities returns rows from every wallet with matching contact`() = test {
        val contactPublicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val hardwareWalletId = "hardware-wallet"
        val defaultActivity = createOnchainActivity(
            walletId = WalletScope.default,
            id = "default_activity_id",
            txId = "default_tx_id",
            contact = contactPublicKey,
        )
        val hardwareActivity = createOnchainActivity(
            walletId = hardwareWalletId,
            id = "hardware_activity_id",
            txId = "hardware_tx_id",
            contact = contactPublicKey,
        )
        val otherContactActivity = createOnchainActivity(
            walletId = hardwareWalletId,
            id = "other_contact_activity_id",
            txId = "other_contact_tx_id",
            contact = "pubky8pinxras7i1dn6qgyqp1xa4ksxnm9yupmbzpf8ec6aqmqhw6t8o",
        )
        whenever(coreService.activity.getTxIdsInBoostTxIds(WalletScope.default)).thenReturn(emptySet())
        whenever(coreService.activity.getTxIdsInBoostTxIds(hardwareWalletId)).thenReturn(emptySet())
        stubContactActivities(listOf(defaultActivity, hardwareActivity, otherContactActivity))

        val result = sut.contactActivities(contactPublicKey)

        assertEquals(listOf(defaultActivity, hardwareActivity), result.getOrThrow())
    }

    @Test
    fun `contactActivities filters replaced sent row using its own wallet boosts`() = test {
        val contactPublicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val hardwareWalletId = "hardware-wallet"
        val replacedTxId = "hardware_replaced_tx_id"
        val replacedActivity = createOnchainActivity(
            walletId = hardwareWalletId,
            id = "hardware_replaced_id",
            txId = replacedTxId,
            doesExist = false,
            contact = contactPublicKey,
        )
        val replacementActivity = createOnchainActivity(
            walletId = hardwareWalletId,
            id = "hardware_replacement_id",
            txId = "hardware_replacement_tx_id",
            boostTxIds = listOf(replacedTxId),
            contact = contactPublicKey,
        )
        whenever(coreService.activity.getTxIdsInBoostTxIds(hardwareWalletId)).thenReturn(setOf(replacedTxId))
        stubContactActivities(listOf(replacedActivity, replacementActivity))

        val result = sut.contactActivities(contactPublicKey)

        assertEquals(listOf(replacementActivity), result.getOrThrow())
    }

    @Test
    fun `contactActivities rethrows cancellation`() = test {
        val contactPublicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val cancellation = CancellationException("cancelled")
        whenever(
            coreService.activity.get(
                walletId = null,
                filter = ActivityFilter.ALL,
                txType = null,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = SortDirection.DESC,
            )
        ).thenThrow(cancellation)

        val thrown = assertFailsWith<CancellationException> {
            sut.contactActivities(contactPublicKey)
        }

        assertEquals(cancellation.message, thrown.message)
    }

    @Test
    fun `failed contact assignment preserves manual detachment`() = test {
        val activity = createOnchainActivity(id = "detached", txId = "detached-tx")
        whenever(coreService.activity.getActivity("detached-tx", WalletScope.default)).thenReturn(activity)
        whenever(coreService.activity.update(eq(activity.v1.id), any()))
            .thenThrow(RuntimeException("Core write failed"))
        val result = sut.setContact("new-contact", "detached-tx", syncLdkPayments = false)
        assertTrue(result.isFailure)
        verify(cacheStore, never()).setActivityContact(any(), any(), anyOrNull(), any())
    }

    @Test
    fun `contact retry completes detachment cleanup and replacement after partial write`() = test {
        val contact = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        var original = createOnchainActivity(id = "original", txId = "original-tx", doesExist = false)
        val replacement = createOnchainActivity(
            id = "replacement",
            txId = "replacement-tx",
            boostTxIds = listOf("original-tx")
        )
        whenever(coreService.activity.getActivity("original-tx", WalletScope.default)).thenAnswer { original }
        whenever(coreService.activity.update(eq("original"), any())).doSuspendableAnswer {
            original = it.getArgument(1)
            Unit
        }
        whenever(
            coreService.activity.get(
                any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            )
        )
            .thenAnswer { listOf(original, replacement) }
        var failCleanup = true
        whenever(cacheStore.setActivityContact("original", WalletScope.default, contact)).doSuspendableAnswer {
            if (failCleanup) {
                failCleanup = false
                error("detachment marker write failed")
            }
            Unit
        }
        assertTrue(sut.setContact(contact, "original-tx", syncLdkPayments = false).isFailure)
        assertEquals(contact, original.v1.contact)
        assertTrue(sut.setContact(contact, "original-tx", syncLdkPayments = false).isSuccess)
        verify(cacheStore, times(2)).setActivityContact("original", WalletScope.default, contact)
        verify(
            coreService.activity
        ).update(eq("replacement"), argThat { this is Activity.Onchain && v1.contact == contact })
    }

    @Test
    fun `a paykit payment recorded already is linked to its contact, which is kept as well`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        val activity = createOnchainActivity(id = "ldk-payment-id", txId = "txid")
        whenever(coreService.activity.getActivity("txid", WalletScope.default)).thenReturn(null)
        whenever(coreService.activity.getOnchainActivityByTxId("txid", WalletScope.default)).thenReturn(activity.v1)
        val contact = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        whenever(coreService.activity.setStoredContactIfNone("ldk-payment-id", WalletScope.default, contact))
            .thenReturn(true)

        sut.setPaymentContact(contact.removePrefix("pubky"), "txid").getOrThrow()

        verify(cacheStore).addPaykitPaymentContact("txid", contact)
        verify(cacheStore, never()).removePaykitPaymentContacts(any())
        verify(coreService.activity).setStoredContactIfNone("ldk-payment-id", WalletScope.default, contact)
        verify(cacheStore)
            .setActivityContact("ldk-payment-id", WalletScope.default, contact, keepsRemoval = true)
        assertTrue(sut.activitiesChanged.value > 0L)
    }

    @Test
    fun `a paykit payment spark settles as its contact is set keeps what spark wrote`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting)))
        val pending = LightningActivity.create(
            id = "hash",
            txType = PaymentType.SENT,
            status = PaymentState.PENDING,
            value = 1_000uL,
            invoice = "invoice",
            timestamp = 1uL,
        )
        val paid = pending.copy(status = PaymentState.SUCCEEDED, fee = 3uL, preimage = "preimage")
        var row = pending
        whenever(coreService.activity.getActivity("hash", WalletScope.default)).thenAnswer { Activity.Lightning(row) }
        // Spark settles the row after it was read for the contact and before the contact is written.
        whenever(coreService.activity.setStoredContactIfNone("hash", WalletScope.default, PAYEE)).thenAnswer {
            row = paid.copy(contact = PAYEE)
            true
        }
        whenever(coreService.activity.update(eq("hash"), any())).thenAnswer {
            row = it.getArgument<Activity.Lightning>(1).v1
        }

        sut.setPaymentContact(PAYEE, "hash").getOrThrow()

        assertEquals(paid.copy(contact = PAYEE), row)
    }

    @Test
    fun `a contact the user removes just as a paykit payment gets it stays removed`() = test {
        val cache = CacheStore(InMemoryDataStore(AppCacheData()))
        sut = createSut(cacheStore = cache)
        var row = LightningActivity.create(
            id = "hash",
            txType = PaymentType.SENT,
            status = PaymentState.SUCCEEDED,
            value = 1_000uL,
            invoice = "invoice",
            timestamp = 1uL,
        )
        whenever(coreService.activity.getActivity("hash", WalletScope.default)).thenAnswer { Activity.Lightning(row) }
        whenever(coreService.activity.update(eq("hash"), any())).thenAnswer {
            row = it.getArgument<Activity.Lightning>(1).v1
        }
        whenever(coreService.activity.setStoredContactIfNone("hash", WalletScope.default, PAYEE)).doSuspendableAnswer {
            row = row.copy(contact = PAYEE)
            sut.clearContact("hash", syncLdkPayments = false).getOrThrow()
            true
        }

        sut.setPaymentContact(PAYEE, "hash").getOrThrow()

        assertNull(row.contact)
        assertTrue(cache.data.first().isContactDetached("hash", WalletScope.default))
    }

    @Test
    fun `a paykit outcome handled again leaves the contact the user set or removed`() = test {
        val activity = createOnchainActivity(id = "ldk-payment-id", txId = "txid")
        whenever(coreService.activity.getActivity("txid", WalletScope.default)).thenReturn(null)

        setupSyncActivitiesMocks(AppCacheData())
        whenever(coreService.activity.getOnchainActivityByTxId("txid", WalletScope.default))
            .thenReturn(activity.v1.copy(contact = "other-contact"))
        sut.setPaymentContact("contact", "txid").getOrThrow()

        setupSyncActivitiesMocks(
            AppCacheData(detachedActivityContacts = setOf(scopedActivityId(WalletScope.default, "ldk-payment-id")))
        )
        whenever(coreService.activity.getOnchainActivityByTxId("txid", WalletScope.default)).thenReturn(activity.v1)
        sut.setPaymentContact("contact", "txid").getOrThrow()

        verify(coreService.activity, never()).update(any(), any())
        verify(coreService.activity, never()).setStoredContactIfNone(any(), any(), any())
    }

    @Test
    fun `a paykit payment recorded later keeps its contact for then`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        whenever(coreService.activity.getActivity("hash", WalletScope.default)).thenReturn(null)

        sut.setPaymentContact("contact", "hash").getOrThrow()

        verify(cacheStore).addPaykitPaymentContact("hash", "contact")
    }

    @Test
    fun `the contacts kept for paykit payments go once their activities have one or had it removed`() = test {
        val linked = LightningActivity.create(
            id = "linked",
            txType = PaymentType.SENT,
            status = PaymentState.SUCCEEDED,
            value = 1_000uL,
            invoice = "invoice",
            timestamp = 100uL,
            contact = PAYEE,
        )
        val others = listOf(linked.copy(id = "removed", contact = null), linked.copy(id = "unlinked", contact = null))
        whenever(coreService.activity.getActivity(any(), any())).thenReturn(null)
        for (row in others + linked) {
            whenever(coreService.activity.getActivity(row.id, WalletScope.default)).thenReturn(Activity.Lightning(row))
        }
        val sent = createOnchainActivity(id = "ldk-payment-id", txId = "txid").v1.copy(contact = "other")
        whenever(coreService.activity.getOnchainActivityByTxId("txid", WalletScope.default)).thenReturn(sent)
        // A hardware wallet's activities can go and come back.
        val signed = sent.copy(id = "row", txId = "signed", walletId = HARDWARE_WALLET_ID)
        whenever(coreService.activity.getOnchainActivityByTxId("signed", HARDWARE_WALLET_ID)).thenReturn(signed)
        val ids = listOf("linked", "removed", "unlinked", "txid", "signed", "unrecorded")
        val cache = AppCacheData(
            paykitPaymentContacts = ids.associateWith { PAYEE },
            detachedActivityContacts = setOf(scopedActivityId(WalletScope.default, "removed")),
        )
        whenever(cacheStore.data).thenReturn(flowOf(cache))

        sut.dropSettledPaymentContacts()

        verify(cacheStore).removePaykitPaymentContacts(setOf("linked", "removed", "txid"))
    }

    @Test
    fun `a paykit payment's contact leaves the one the user set or removed on its replacement`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        val original = createOnchainActivity(id = "original", txId = "txid", doesExist = false)
        val replacements = listOf("removed" to null, "changed" to "other", "new" to null).map { (id, contact) ->
            createOnchainActivity(id = id, txId = "$id-tx", boostTxIds = listOf("txid"), contact = contact)
        }
        whenever(coreService.activity.getActivity("txid", WalletScope.default)).thenReturn(original)
        whenever(
            coreService.activity.get(
                any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
                anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            )
        ).thenReturn(replacements + original)
        whenever(coreService.activity.setStoredContactIfNone(any(), any(), any())).thenReturn(false)
        for (id in listOf("original", "new")) {
            whenever(coreService.activity.setStoredContactIfNone(id, WalletScope.default, PAYEE)).thenReturn(true)
        }

        sut.setPaymentContact(PAYEE, "txid").getOrThrow()

        verify(coreService.activity, never()).update(any(), any())
        verify(coreService.activity).setStoredContactIfNone("new", WalletScope.default, PAYEE)
    }

    @Test
    fun `the contact of a paykit payment made before the node runs is set or kept without waiting for that`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Starting)))
        whenever(lightningRepo.getPayments()).doSuspendableAnswer { awaitCancellation() }
        val sparkRow = LightningActivity.create(
            id = "recorded",
            txType = PaymentType.SENT,
            status = PaymentState.SUCCEEDED,
            value = 1_000uL,
            invoice = "invoice",
            timestamp = 1uL,
        )
        whenever(coreService.activity.getActivity(any(), any())).thenReturn(null)
        whenever(coreService.activity.getActivity("recorded", WalletScope.default))
            .thenReturn(Activity.Lightning(sparkRow))
        whenever(coreService.activity.setStoredContactIfNone("recorded", WalletScope.default, PAYEE)).thenReturn(true)

        for (paymentHash in listOf("recorded", "unrecorded")) {
            val recording = async { sut.setPaymentContact(PAYEE, paymentHash) }
            runCurrent()
            val hasEnded = recording.isCompleted
            recording.cancel()

            assertTrue(hasEnded, "It waited for the node, '$paymentHash'")
            assertTrue(recording.await().isSuccess)
        }

        verify(coreService.activity).setStoredContactIfNone("recorded", WalletScope.default, PAYEE)
        verify(cacheStore).addPaykitPaymentContact("recorded", PAYEE)
        verify(cacheStore).addPaykitPaymentContact("unrecorded", PAYEE)
    }

    @Test
    fun `a paykit payment is linked by the node's payments while that runs`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever(coreService.activity.getActivity("hash", WalletScope.default)).thenReturn(null)

        sut.setPaymentContact(PAYEE, "hash").getOrThrow()

        verify(lightningRepo, atLeastOnce()).getPayments()
        verify(cacheStore).addPaykitPaymentContact("hash", PAYEE)
    }

    @Test
    fun `a paykit payment from a hardware wallet is linked to its contact`() = test {
        setupSyncActivitiesMocks(AppCacheData())
        whenever(coreService.activity.getWalletIds()).thenReturn(setOf(WalletScope.default, HARDWARE_WALLET_ID))
        whenever(coreService.activity.getActivity(any(), any())).thenReturn(null)
        val activity = baseOnchainActivity.copy(id = "row", txId = "txid", walletId = HARDWARE_WALLET_ID)
        whenever(coreService.activity.getOnchainActivityByTxId("txid", HARDWARE_WALLET_ID)).thenReturn(activity)
        whenever(coreService.activity.setStoredContactIfNone("row", HARDWARE_WALLET_ID, PAYEE)).thenReturn(true)

        sut.setPaymentContact(PAYEE, "txid").getOrThrow()

        verify(coreService.activity).setStoredContactIfNone("row", HARDWARE_WALLET_ID, PAYEE)
        verify(cacheStore).setActivityContact("row", HARDWARE_WALLET_ID, PAYEE, keepsRemoval = true)
        assertTrue(sut.activityTagsChanged.value > 0L, "The metadata backup carries it")
    }

    @Test
    fun `a paykit payment a hardware wallet shows later gets its contact then`() = test {
        val sent = baseOnchainActivity.copy(
            id = "row",
            txId = "txid",
            txType = PaymentType.SENT,
            walletId = HARDWARE_WALLET_ID,
            contact = null,
        )
        val rows = listOf(sent, sent.copy(id = "own", txId = "other"), sent.copy(id = "set", contact = "other-contact"))
        val activities = rows.map { Activity.Onchain(it) }
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(paykitPaymentContacts = mapOf("txid" to PAYEE))))
        whenever(coreService.activity.replaceHwSnapshot(any(), any(), any(), any()))
            .thenReturn(HwSnapshotResult(activities, removedActivities = false))
        whenever(coreService.activity.getActivity("row", HARDWARE_WALLET_ID)).thenReturn(Activity.Onchain(sent))

        sut.persistHwSnapshot(HARDWARE_WALLET_ID, activities, emptyList()).getOrThrow()

        val updated = argumentCaptor<Activity>()
        verify(coreService.activity).update(eq("row"), updated.capture())
        assertEquals(PAYEE, (updated.firstValue as Activity.Onchain).v1.contact)
    }

    @Test
    fun `a contact a backup brought is set once the hardware wallet shows its payment`() = test {
        val sent = baseOnchainActivity.copy(id = "sent", txId = "sent", walletId = HARDWARE_WALLET_ID)
        val received = sent.copy(id = "received", txId = "received", txType = PaymentType.RECEIVED)
        val removedHere = sent.copy(id = "removed", txId = "removed")
        val assignedHere = sent.copy(id = "assigned", txId = "assigned", contact = "other-contact")
        val rows = listOf(sent, received, removedHere, assignedHere)
        val activities = rows.map { Activity.Onchain(it) }
        whenever(cacheStore.data).thenReturn(
            flowOf(
                AppCacheData(
                    hwActivityContacts = rows.associate { scopedActivityId(HARDWARE_WALLET_ID, it.id) to PAYEE } +
                        (scopedActivityId("trezor:other", "elsewhere") to PAYEE),
                    detachedActivityContacts = setOf(scopedActivityId(HARDWARE_WALLET_ID, "removed")),
                ),
            ),
        )
        whenever(coreService.activity.replaceHwSnapshot(any(), any(), any(), any()))
            .thenReturn(HwSnapshotResult(activities, removedActivities = false))
        rows.forEach {
            whenever(coreService.activity.getActivity(it.id, HARDWARE_WALLET_ID)).thenReturn(Activity.Onchain(it))
        }

        val linked = listOf(sent.copy(contact = PAYEE), received.copy(contact = PAYEE), removedHere, assignedHere)
            .map { Activity.Onchain(it) }
        whenever(
            coreService.activity.get(
                eq(HARDWARE_WALLET_ID), eq(ActivityFilter.ONCHAIN), anyOrNull(), anyOrNull(), anyOrNull(),
                anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            )
        ).thenReturn(linked)

        val result = sut.persistHwSnapshot(HARDWARE_WALLET_ID, activities, emptyList()).getOrThrow()

        assertEquals<List<Activity>>(linked, result, "The wallet's list shows the contacts at once")

        val ids = argumentCaptor<String>()
        val updated = argumentCaptor<Activity>()
        verify(coreService.activity, times(2)).update(ids.capture(), updated.capture())
        assertEquals(listOf("sent", "received"), ids.allValues)
        assertEquals(setOf<String?>(PAYEE), updated.allValues.map { (it as Activity.Onchain).v1.contact }.toSet())
    }

    @Test
    fun `a kept contact Core couldn't store fails the merge, to be tried again, but not the snapshot`() = test {
        val row = baseOnchainActivity.copy(id = "row", txId = "row", walletId = HARDWARE_WALLET_ID)
        val activities = listOf(Activity.Onchain(row))
        val contacts = mapOf(scopedActivityId(HARDWARE_WALLET_ID, "row") to PAYEE)
        stubActivities(activities)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(hwActivityContacts = contacts)))
        whenever(coreService.activity.replaceHwSnapshot(any(), any(), any(), any()))
            .thenReturn(HwSnapshotResult(activities, removedActivities = false))
        whenever(coreService.activity.getActivity("row", HARDWARE_WALLET_ID)).thenReturn(activities.single())
        whenever(coreService.activity.update(eq("row"), any())).thenThrow(RuntimeException("Core write failed"))

        assertTrue(sut.keepHardwareContacts(contacts, removed = emptySet()).isFailure)
        assertEquals<List<Activity>>(
            activities,
            sut.persistHwSnapshot(HARDWARE_WALLET_ID, activities, emptyList()).getOrThrow(),
        )
    }

    @Test
    fun `a payment with a contact of its own keeps that one over another device's`() = test {
        val own = scopedActivityId(HARDWARE_WALLET_ID, "own")
        val waiting = scopedActivityId(HARDWARE_WALLET_ID, "waiting")
        val row = baseOnchainActivity.copy(id = "own", walletId = HARDWARE_WALLET_ID, contact = PAYEE)
        stubActivities(listOf(Activity.Onchain(row)))

        sut.keepHardwareContacts(mapOf(own to "theirs", waiting to "theirs"), removed = emptySet()).getOrThrow()

        verify(cacheStore).keepHwActivityContacts(mapOf(own to PAYEE, waiting to "theirs"), removed = emptySet())
    }

    @Test
    fun `a contact removed on another device is kept no longer, but one a payment shows here stays`() = test {
        val ids = listOf("own", "waiting", "other").map { scopedActivityId(HARDWARE_WALLET_ID, it) }
        val (own, waiting) = ids
        val row = baseOnchainActivity.copy(id = "own", walletId = HARDWARE_WALLET_ID, contact = PAYEE)
        stubActivities(listOf(Activity.Onchain(row)))
        whenever(cacheStore.data)
            .thenReturn(flowOf(AppCacheData(hwActivityContacts = ids.associateWith { PAYEE })))
        val unknown = scopedActivityId(HARDWARE_WALLET_ID, "unknown")

        sut.keepHardwareContacts(emptyMap(), removed = setOf(own, waiting, unknown)).getOrThrow()
        verify(cacheStore).keepHwActivityContacts(mapOf(own to PAYEE), removed = setOf(waiting))

        sut.keepHardwareContacts(emptyMap(), removed = setOf(unknown)).getOrThrow()
        verify(cacheStore, times(1)).keepHwActivityContacts(any(), any())
    }

    @Test
    fun `contacts moved to a jade's new id are set on its payments and backed up`() = test {
        val row = baseOnchainActivity.copy(id = "row", txId = "row", walletId = HARDWARE_WALLET_ID)
        val own = row.copy(id = "own", txId = "own", contact = "own")
        val shown = mapOf(scopedActivityId(HARDWARE_WALLET_ID, "own") to "own")
        val other = row.copy(walletId = "jade:other", contact = "other")
        stubActivities(listOf(row, own, other).map { Activity.Onchain(it) })
        whenever(cacheStore.moveHwActivityContacts("jade:older", HARDWARE_WALLET_ID, shown)).thenReturn(true)
        val moved = mapOf(scopedActivityId(HARDWARE_WALLET_ID, "row") to PAYEE)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(hwActivityContacts = moved)))
        whenever(coreService.activity.getActivity("row", HARDWARE_WALLET_ID)).thenReturn(Activity.Onchain(row))
        val before = sut.activityTagsChanged.value

        sut.moveHardwareContacts("jade:older", HARDWARE_WALLET_ID).getOrThrow()

        verify(coreService.activity).update(eq("row"), argThat { this is Activity.Onchain && v1.contact == PAYEE })
        assertTrue(sut.activityTagsChanged.value != before)
    }

    @Test
    fun `without a hardware wallet a metadata backup reads no payments for their contacts`() = test {
        val kept = mapOf(scopedActivityId(HARDWARE_WALLET_ID, "waiting") to PAYEE)
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(hwActivityContacts = kept)))
        stubActivities(emptyList())

        assertEquals(kept, sut.getHardwareContacts().getOrThrow())

        verify(coreService.activity, never()).get(
            anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
            anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull(),
        )
    }

    @Test
    fun `the hardware contacts to back up are the payments' own and those still waiting for theirs`() = test {
        whenever(hwWalletStore.loadKnownDevices()).thenReturn(listOf(mock<KnownDevice>()))
        val row = baseOnchainActivity.copy(id = "row", walletId = HARDWARE_WALLET_ID, contact = PAYEE)
        val own = baseOnchainActivity.copy(id = "own", walletId = WalletScope.default, contact = PAYEE)
        stubActivities(listOf(row, row.copy(id = "plain", contact = null), own).map { Activity.Onchain(it) })
        val waiting = scopedActivityId(HARDWARE_WALLET_ID, "waiting")
        val shown = scopedActivityId(HARDWARE_WALLET_ID, "row")
        whenever(cacheStore.data).thenReturn(
            flowOf(AppCacheData(hwActivityContacts = mapOf(waiting to "kept", shown to "replaced since"))),
        )

        assertEquals(mapOf(waiting to "kept", shown to PAYEE), sut.getHardwareContacts().getOrThrow())
    }

    @Test
    fun `only a hardware payment's contact change calls for a metadata backup`() = test {
        listOf(WalletScope.default to false, HARDWARE_WALLET_ID to true).forEach { (wallet, expected) ->
            val row = Activity.Onchain(baseOnchainActivity.copy(id = "row", walletId = wallet, contact = null))
            whenever(coreService.activity.getActivity("row", wallet)).thenReturn(row)
            val before = sut.activityTagsChanged.value
            sut.setContact(PAYEE, "row", syncLdkPayments = false, walletId = wallet).getOrThrow()
            assertEquals(expected, sut.activityTagsChanged.value != before, "set in '$wallet'")
        }
    }

    @Test
    fun `a paid request's note is kept and shown on the payment recorded already`() = test {
        whenever(coreService.activity.setStoredNoteIfEmpty("hash", WalletScope.default, "Dinner")).thenReturn(true)

        sut.setRequestNote("hash", "Dinner").getOrThrow()

        verify(cacheStore).addPaykitRequestNote("hash", "Dinner")
        assertTrue(sut.activitiesChanged.value > 0L)
    }

    @Test
    fun `setContact propagates contact to replacement transaction`() = test {
        val contactPublicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val replacedTxId = "replaced_tx_id"
        val replacedActivity = createOnchainActivity(
            id = "replaced_activity_id",
            txId = replacedTxId,
            doesExist = false,
        )
        val replacementActivity = createOnchainActivity(
            id = "replacement_activity_id",
            txId = "replacement_tx_id",
            boostTxIds = listOf(replacedTxId),
        )
        whenever(coreService.activity.getActivity(replacedTxId, WalletScope.default)).thenReturn(null)
        whenever(
            coreService.activity.getOnchainActivityByTxId(replacedTxId, WalletScope.default)
        ).thenReturn(replacedActivity.v1)
        whenever(
            coreService.activity.get(
                walletId = WalletScope.default,
                filter = ActivityFilter.ONCHAIN,
                txType = null,
                tags = null,
                search = null,
                minDate = null,
                maxDate = null,
                limit = null,
                sortDirection = null,
            )
        ).thenReturn(listOf(replacedActivity, replacementActivity))

        val result = sut.setContact(
            contactPublicKey = contactPublicKey,
            forPaymentId = replacedTxId,
            syncLdkPayments = false,
        )

        assertTrue(result.isSuccess)
        verify(coreService.activity).update(
            eq(replacedActivity.v1.id),
            argThat {
                this is Activity.Onchain && v1.contact == contactPublicKey
            },
        )
        verify(coreService.activity).update(
            eq(replacementActivity.v1.id),
            argThat {
                this is Activity.Onchain && v1.contact == contactPublicKey
            },
        )
    }

    @Test
    fun `updateActivity updates successfully when not deleted`() = test {
        val activityId = "activity123"
        val cacheData = AppCacheData(deletedActivities = emptyList())
        whenever(cacheStore.data).thenReturn(flowOf(cacheData))
        whenever { coreService.activity.update(activityId, testActivity) }.thenReturn(Unit)

        val result = sut.updateActivity(activityId, testActivity)

        assertTrue(result.isSuccess)
        verify(coreService.activity).update(activityId, testActivity)
    }

    @Test
    fun `updateActivity fails when activity is deleted and forceUpdate is false`() = test {
        val activityId = "activity123"
        val cacheData = AppCacheData(deletedActivities = listOf(activityId))
        whenever(cacheStore.data).thenReturn(flowOf(cacheData))

        val result = sut.updateActivity(activityId, testActivity, forceUpdate = false)

        assertTrue(result.isFailure)
        verify(coreService.activity, never()).update(any(), any())
    }

    @Test
    fun `updateActivity succeeds when activity is deleted but forceUpdate is true`() = test {
        val activityId = "activity123"
        val cacheData = AppCacheData(deletedActivities = listOf(activityId))
        whenever(cacheStore.data).thenReturn(flowOf(cacheData))
        whenever { coreService.activity.update(activityId, testActivity) }.thenReturn(Unit)

        val result = sut.updateActivity(activityId, testActivity, forceUpdate = true)

        assertTrue(result.isSuccess)
        verify(coreService.activity).update(activityId, testActivity)
    }

    @Test
    fun `insertMissing adds an activity of the open wallet, unless the user deleted it`() = test {
        whenever { coreService.activity.insertMissing(any(), any()) }.thenReturn(true)
        val deletions = listOf(emptyList(), listOf("activity1"))
        for (deleted in deletions) {
            whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(deletedActivities = deleted)))

            assertTrue(sut.insertMissing(testActivity).isSuccess)
        }

        val isCurrent = argumentCaptor<() -> Boolean>()
        verify(coreService.activity).insertMissing(eq(listOf(testActivity)), isCurrent.capture())
        assertTrue(isCurrent.firstValue())
        connectionRecovery.withIdentityChange {}
        assertFalse(isCurrent.firstValue(), "The wallet was wiped before the activity was written")
        verify(coreService.activity, never()).upsert(any(), any())
    }

    @Test
    fun `insertMissing adds nothing during a wipe, and tells only of an activity it added`() = test {
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData()))
        val before = sut.activitiesChanged.value

        connectionRecovery.withIdentityChange { assertTrue(sut.insertMissing(testActivity).isSuccess) }
        verify(coreService.activity, never()).insertMissing(any(), any())

        for (isInserted in listOf(false, true)) {
            whenever { coreService.activity.insertMissing(any(), any()) }.thenReturn(isInserted)
            assertTrue(sut.insertMissing(testActivity).isSuccess)
            assertEquals(isInserted, sut.activitiesChanged.value != before)
        }
    }

    @Test
    fun `replaceActivity updates activity and copies tags`() = test {
        val activityId = "activity123"
        val activityToDeleteId = "activity456"
        val tagsMock = listOf("tag1", "tag2")
        val cacheData = AppCacheData(deletedActivities = emptyList())
        whenever(cacheStore.data).thenReturn(flowOf(cacheData))

        // Mock update for the new activity
        whenever { coreService.activity.update(activityId, testActivity) }.thenReturn(Unit)
        // Mock getActivity to return the new activity (for addTagsToActivity check)
        whenever {
            coreService.activity.getActivity(activityId, WalletScope.default)
        }.thenReturn(testActivity)
        // Mock tags retrieval from the old activity
        whenever {
            coreService.activity.tags(activityToDeleteId, WalletScope.default)
        }.thenReturn(tagsMock)
        // Mock tags retrieval from the new activity (should be empty so all tags are considered new)
        whenever { coreService.activity.tags(activityId, WalletScope.default) }.thenReturn(emptyList())
        // Mock appendTags to add tags to the new activity
        whenever {
            coreService.activity.appendTags(activityId, tagsMock, WalletScope.default)
        }.thenReturn(Result.success(Unit))

        val result = sut.replaceActivity(activityId, activityToDeleteId, testActivity)

        assertTrue(result.isSuccess)
        // Verify the new activity is updated
        verify(coreService.activity).update(activityId, testActivity)
        // Verify tags are retrieved from the old activity
        verify(coreService.activity).tags(activityToDeleteId, WalletScope.default)
        // Verify tags are added to the new activity
        verify(coreService.activity).appendTags(activityId, tagsMock, WalletScope.default)
        // Verify delete is NOT called
        verify(coreService.activity, never()).delete(any(), any())
        // Verify addActivityToDeletedList is NOT called
        verify(cacheStore, never()).addActivityToDeletedList(any(), any())
    }

    @Test
    fun `deleteActivity deletes successfully`() = test {
        val activityId = "activity123"
        whenever { coreService.activity.delete(activityId, WalletScope.default) }.thenReturn(true)
        whenever { cacheStore.addActivityToDeletedList(activityId, WalletScope.default) }.thenReturn(Unit)

        val result = sut.deleteActivity(activityId)

        assertTrue(result.isSuccess)
        verify(coreService.activity).delete(activityId, WalletScope.default)
        verify(cacheStore).addActivityToDeletedList(activityId, WalletScope.default)
    }

    @Test
    fun `deleteActivity fails when service returns false`() = test {
        val activityId = "activity123"
        whenever { coreService.activity.delete(activityId, WalletScope.default) }.thenReturn(false)

        val result = sut.deleteActivity(activityId)

        assertTrue(result.isFailure)
        verify(cacheStore, never()).addActivityToDeletedList(any(), any())
    }

    @Test
    fun `insertActivity inserts successfully when not deleted`() = test {
        val cacheData = AppCacheData(deletedActivities = emptyList())
        whenever(cacheStore.data).thenReturn(flowOf(cacheData))
        whenever { coreService.activity.insert(testActivity) }.thenReturn(Unit)

        val result = sut.insertActivity(testActivity)

        assertTrue(result.isSuccess)
        verify(coreService.activity).insert(testActivity)
    }

    @Test
    fun `insertActivity fails when activity is deleted`() = test {
        val cacheData = AppCacheData(deletedActivities = listOf("activity1"))
        whenever(cacheStore.data).thenReturn(flowOf(cacheData))

        val result = sut.insertActivity(testActivity)

        assertTrue(result.isFailure)
        verify(coreService.activity, never()).insert(any())
    }

    @Test
    fun `insertActivity allows hardware activity matching a deleted default id`() = test {
        val hardwareActivity = createOnchainActivity(id = "activity1").let {
            Activity.Onchain(it.v1.copy(walletId = "hardware-wallet"))
        }
        whenever(cacheStore.data).thenReturn(flowOf(AppCacheData(deletedActivities = listOf("activity1"))))
        whenever { coreService.activity.insert(hardwareActivity) }.thenReturn(Unit)

        val result = sut.insertActivity(hardwareActivity)

        assertTrue(result.isSuccess)
        verify(coreService.activity).insert(hardwareActivity)
    }

    @Test
    fun `addTagsToActivity adds new tags successfully`() = test {
        val activityId = "activity123"
        val existingTags = listOf("tag1", "tag2")
        val newTags = listOf("tag2", "tag3", "tag4", "") // tag2 exists, empty string should be filtered
        val expectedNewTags = listOf("tag3", "tag4")

        whenever {
            coreService.activity.getActivity(activityId, WalletScope.default)
        }.thenReturn(testActivity)
        whenever { coreService.activity.tags(activityId, WalletScope.default) }.thenReturn(existingTags)
        whenever {
            coreService.activity.appendTags(
                activityId,
                expectedNewTags,
                WalletScope.default,
            )
        }.thenReturn(Result.success(Unit))

        val result = sut.addTagsToActivity(activityId, newTags)

        assertTrue(result.isSuccess)
        verify(coreService.activity).appendTags(activityId, expectedNewTags, WalletScope.default)
    }

    @Test
    fun `addTagsToActivity fails when activity not found`() = test {
        val activityId = "activity123"
        whenever { coreService.activity.getActivity(activityId, WalletScope.default) }.thenReturn(null)

        val result = sut.addTagsToActivity(activityId, listOf("tag1"))

        assertTrue(result.isFailure)
    }

    @Test
    fun `addTagsToActivity does nothing when no new tags`() = test {
        val activityId = "activity123"
        val existingTags = listOf("tag1", "tag2")
        val duplicateTags = listOf("tag1", "tag2", "")

        whenever {
            coreService.activity.getActivity(activityId, WalletScope.default)
        }.thenReturn(testActivity)
        whenever { coreService.activity.tags(activityId, WalletScope.default) }.thenReturn(existingTags)

        val result = sut.addTagsToActivity(activityId, duplicateTags)

        assertTrue(result.isSuccess)
        verify(coreService.activity, never()).appendTags(any(), any(), any())
    }

    @Test
    fun `attachTagsToActivity should fail with empty tags`() = test {
        val result = sut.addTagsToTransaction(
            paymentHashOrTxId = "txId",
            type = ActivityFilter.ALL,
            txType = PaymentType.SENT,
            tags = emptyList()
        )

        assertTrue(result.isFailure)
    }

    @Test
    fun `attachTagsToActivity should fail with empty paymentHashOrTxId`() = test {
        val result = sut.addTagsToTransaction(
            paymentHashOrTxId = "",
            type = ActivityFilter.ALL,
            txType = PaymentType.SENT,
            tags = listOf("tag1")
        )

        assertTrue(result.isFailure)
    }

    @Test
    fun `removeTagsFromActivity removes tags successfully`() = test {
        val activityId = "activity123"
        val tagsToRemove = listOf("tag1", "tag2")

        whenever {
            coreService.activity.getActivity(activityId, WalletScope.default)
        }.thenReturn(testActivity)
        whenever {
            coreService.activity.dropTags(activityId, tagsToRemove, WalletScope.default)
        }.thenReturn(Unit)

        val result = sut.removeTagsFromActivity(activityId, tagsToRemove)

        assertTrue(result.isSuccess)
        verify(coreService.activity).dropTags(activityId, tagsToRemove, WalletScope.default)
    }

    @Test
    fun `removeTagsFromActivity fails when activity not found`() = test {
        val activityId = "activity123"
        whenever { coreService.activity.getActivity(activityId, WalletScope.default) }.thenReturn(null)

        val result = sut.removeTagsFromActivity(activityId, listOf("tag1"))

        assertTrue(result.isFailure)
    }

    @Test
    fun `getActivityTags returns tags successfully`() = test {
        val activityId = "activity123"
        val tags = listOf("tag1", "tag2", "tag3")
        whenever { coreService.activity.tags(activityId, WalletScope.default) }.thenReturn(tags)

        val result = sut.getActivityTags(activityId)

        assertTrue(result.isSuccess)
        assertEquals(tags, result.getOrThrow())
    }

    @Test
    fun `getAllAvailableTags returns all tags successfully`() = test {
        val allTags = listOf("tag1", "tag2", "tag3", "tag4")
        whenever { coreService.activity.allPossibleTags() }.thenReturn(allTags)

        val result = sut.getAllAvailableTags()

        assertTrue(result.isSuccess)
        assertEquals(allTags, result.getOrThrow())
    }

    @Test
    fun `getAllActivitiesTags returns only default wallet tags`() = test {
        val defaultTags = ActivityTags(WalletScope.default, "default-activity", listOf("daily"))
        val hardwareTags = ActivityTags(HARDWARE_WALLET_ID, "hardware-activity", listOf("cold"))
        whenever { coreService.activity.getAllActivitiesTags() }
            .thenReturn(listOf(defaultTags, hardwareTags))

        val result = sut.getAllActivitiesTags()

        // Hardware tags would have no parent activity on restore, they travel as pre-activity metadata.
        assertEquals(listOf(defaultTags), result.getOrThrow())
    }

    @Test
    fun `getHardwareTagsAsPreActivityMetadata keys a received activity by address`() = test {
        stubHardwareTagLookup(hardwareOnchainActivity(txType = PaymentType.RECEIVED))

        val result = sut.getHardwareTagsAsPreActivityMetadata().getOrThrow()

        val metadata = result.single()
        assertEquals(HARDWARE_WALLET_ID, metadata.walletId)
        assertEquals("hw-activity", metadata.paymentId)
        assertEquals("bcrt1qhw", metadata.address)
        assertTrue(metadata.isReceive)
        assertEquals(listOf("cold"), metadata.tags)
        // Core copies these onto the activity it attaches to, so a tag-only record must leave them unset.
        assertEquals(0uL, metadata.feeRate)
        assertFalse(metadata.isTransfer)
        assertNull(metadata.channelId)
    }

    @Test
    fun `getHardwareTagsAsPreActivityMetadata keys a sent activity by payment id`() = test {
        stubHardwareTagLookup(hardwareOnchainActivity(txType = PaymentType.SENT))

        val result = sut.getHardwareTagsAsPreActivityMetadata().getOrThrow()

        val metadata = result.single()
        assertEquals("hw-txid", metadata.paymentId)
        assertNull(metadata.address)
        assertFalse(metadata.isReceive)
    }

    @Test
    fun `getHardwareTagsAsPreActivityMetadata ignores default wallet tags`() = test {
        whenever { coreService.activity.getAllActivitiesTags() }
            .thenReturn(listOf(ActivityTags(WalletScope.default, "default-activity", listOf("daily"))))

        val result = sut.getHardwareTagsAsPreActivityMetadata().getOrThrow()

        assertEquals(emptyList(), result)
    }

    @Test
    fun `getTagMetadataForWallet unions the stored and the rendered tag metadata`() = test {
        stubHardwareTagLookup(hardwareOnchainActivity(txType = PaymentType.SENT))
        val stored = PreActivityMetadata(
            walletId = HARDWARE_WALLET_ID,
            paymentId = "not-yet-seen",
            tags = listOf("gift"),
            paymentHash = null,
            txId = "not-yet-seen",
            address = null,
            isReceive = false,
            feeRate = 0uL,
            isTransfer = false,
            channelId = null,
            createdAt = 1uL,
        )
        whenever { coreService.activity.getAllPreActivityMetadata() }.thenReturn(listOf(stored))

        val result = sut.getTagMetadataForWallet(HARDWARE_WALLET_ID).getOrThrow()

        // Core drops both on delete, and only the rendered half comes back from the activity tags.
        assertEquals(listOf("not-yet-seen", "hw-txid"), result.map { it.paymentId })
    }

    @Test
    fun `getTagMetadataForWallet ignores the metadata of other wallets`() = test {
        stubHardwareTagLookup(hardwareOnchainActivity(txType = PaymentType.SENT))
        val otherWallet = PreActivityMetadata(
            walletId = WalletScope.default,
            paymentId = "default-payment",
            tags = listOf("daily"),
            paymentHash = null,
            txId = null,
            address = null,
            isReceive = true,
            feeRate = 0uL,
            isTransfer = false,
            channelId = null,
            createdAt = 1uL,
        )
        whenever { coreService.activity.getAllPreActivityMetadata() }.thenReturn(listOf(otherWallet))

        val result = sut.getTagMetadataForWallet(HARDWARE_WALLET_ID).getOrThrow()

        assertEquals(listOf("hw-txid"), result.map { it.paymentId })
    }

    @Test
    fun `mergeStoredBackup adds the other device's activities and tags without replacing local ones`() = test {
        val own = createOnchainActivity(id = "own", txId = "own-tx")
        val missing = createOnchainActivity(id = "missing", txId = "missing-tx")
        stubActivities(listOf(own))
        whenever(coreService.activity.getAllActivitiesTags())
            .thenReturn(listOf(ActivityTags(own.v1.walletId, "own", listOf("food"))))
        whenever(coreService.activity.closedChannels(any())).thenReturn(emptyList())
        val storedTags = ActivityTags(own.v1.walletId, "own", listOf("food", "rent"))
        val stored = ActivityBackupV1(
            createdAt = 1L,
            activities = listOf(own, missing),
            activityTags = listOf(storedTags),
            closedChannels = emptyList(),
        )

        val result = sut.mergeStoredBackup(stored)

        assertTrue(result.getOrThrow())
        verify(coreService.activity).insertMissing(listOf(missing))
        verify(coreService.activity).upsertTags(listOf(storedTags))
    }

    @Test
    fun `mergeStoredBackup changes nothing when the stored backup holds nothing new`() = test {
        val own = createOnchainActivity(id = "own", txId = "own-tx")
        stubActivities(listOf(own))
        whenever(coreService.activity.getAllActivitiesTags())
            .thenReturn(listOf(ActivityTags(own.v1.walletId, "own", listOf("food"))))
        whenever(coreService.activity.closedChannels(any())).thenReturn(emptyList())
        val stored = ActivityBackupV1(
            createdAt = 1L,
            activities = listOf(own),
            activityTags = listOf(ActivityTags(own.v1.walletId, "own", listOf("food"))),
            closedChannels = emptyList(),
        )

        assertEquals(false, sut.mergeStoredBackup(stored).getOrThrow())
        verify(coreService.activity, never()).upsertList(any())
    }

    @Test
    fun `mergeStoredBackup skips tags of activities this device does not hold`() = test {
        val own = createOnchainActivity(id = "own", txId = "own-tx")
        stubActivities(listOf(own))
        whenever(coreService.activity.getAllActivitiesTags()).thenReturn(emptyList())
        whenever(coreService.activity.closedChannels(any())).thenReturn(emptyList())
        val stored = ActivityBackupV1(
            createdAt = 1L,
            activities = listOf(own),
            activityTags = listOf(ActivityTags(own.v1.walletId, "deleted-here", listOf("rent"))),
            closedChannels = emptyList(),
        )

        assertEquals(false, sut.mergeStoredBackup(stored).getOrThrow())
        verify(coreService.activity, never()).upsertTags(any())
    }

    @Test
    fun `mergeStoredBackup moves tags of a transaction held here under another id onto it`() = test {
        val own = createOnchainActivity(id = "payment-id", txId = "shared-tx")
        stubActivities(listOf(own))
        whenever(coreService.activity.getAllActivitiesTags()).thenReturn(emptyList())
        whenever(coreService.activity.closedChannels(any())).thenReturn(emptyList())
        val stored = ActivityBackupV1(
            createdAt = 1L,
            activities = listOf(createOnchainActivity(id = "shared-tx", txId = "shared-tx")),
            activityTags = listOf(ActivityTags(own.v1.walletId, "shared-tx", listOf("rent"))),
            closedChannels = emptyList(),
        )

        assertTrue(sut.mergeStoredBackup(stored).getOrThrow())
        verify(coreService.activity).insertMissing(emptyList())
        verify(coreService.activity).upsertTags(listOf(ActivityTags(own.v1.walletId, "payment-id", listOf("rent"))))
    }

    @Test
    fun `mergeStoredBackup hands the other device's note to the core queue`() = test {
        val storedV1 = mock<LightningActivity> {
            on { id } doReturn "activity1"
            on { walletId } doReturn "wallet0"
            on { message } doReturn "lunch"
        }
        stubActivities(listOf(testActivity))
        whenever(coreService.activity.getAllActivitiesTags()).thenReturn(emptyList())
        whenever(coreService.activity.closedChannels(any())).thenReturn(emptyList())
        whenever(coreService.activity.setStoredNoteIfEmpty("activity1", "wallet0", "lunch")).thenReturn(true)
        val stored = ActivityBackupV1(
            createdAt = 1L,
            activities = listOf(mock<Activity.Lightning> { on { v1 } doReturn storedV1 }),
            activityTags = emptyList(),
            closedChannels = emptyList(),
        )

        assertTrue(sut.mergeStoredBackup(stored).getOrThrow())
        verify(coreService.activity).setStoredNoteIfEmpty("activity1", "wallet0", "lunch")
    }

    @Test
    fun `mergeStoredBackup gives a payment without a contact here the other device's`() = test {
        val own = createOnchainActivity(id = "payment-id", txId = "shared-tx")
        stubActivities(listOf(own))
        stubNothingElseToMerge()
        whenever(coreService.activity.setStoredContactIfNone("payment-id", own.v1.walletId, PAYEE)).thenReturn(true)
        // bitkit-ios keys it by its txid.
        val remote = createOnchainActivity(id = "shared-tx", txId = "shared-tx", contact = PAYEE)

        assertTrue(sut.mergeStoredBackup(storedBackup(remote)).getOrThrow())

        verify(coreService.activity).setStoredContactIfNone("payment-id", own.v1.walletId, PAYEE)
    }

    @Test
    fun `mergeStoredBackup offers the contact of a payment missing here, which a sync can store first`() = test {
        stubActivities(emptyList())
        stubNothingElseToMerge()
        val remote = createOnchainActivity(id = "missing", txId = "missing-tx", contact = PAYEE)

        sut.mergeStoredBackup(storedBackup(remote)).getOrThrow()

        inOrder(coreService.activity) {
            verify(coreService.activity).insertMissing(listOf(remote))
            verify(coreService.activity).setStoredContactIfNone("missing", remote.v1.walletId, PAYEE)
        }
    }

    @Test
    fun `mergeStoredBackup keeps the contact a payment has here and leaves out one or a payment removed here`() = test {
        val linked = createOnchainActivity(id = "linked", txId = "linked-tx", contact = "pubkyother")
        val unlinked = createOnchainActivity(id = "unlinked", txId = "unlinked-tx")
        val open = createOnchainActivity(id = "open", txId = "open-tx")
        stubActivities(listOf(linked, unlinked, open))
        stubNothingElseToMerge()
        val deleted = createOnchainActivity(id = "deleted", txId = "deleted-tx")
        val cache = AppCacheData(
            detachedActivityContacts = setOf(scopedActivityId(unlinked.v1.walletId, "unlinked")),
            deletedActivities = listOf(scopedActivityId(deleted.v1.walletId, "deleted")),
        )
        whenever(cacheStore.data).thenReturn(flowOf(cache))
        val remote = listOf(linked, unlinked, open, deleted).map { Activity.Onchain(it.v1.copy(contact = PAYEE)) }

        sut.mergeStoredBackup(storedBackup(*remote.toTypedArray())).getOrThrow()

        verify(coreService.activity, times(1)).setStoredContactIfNone(any(), any(), any())
        verify(coreService.activity).setStoredContactIfNone("open", open.v1.walletId, PAYEE)
    }

    private fun storedBackup(vararg activities: Activity) = ActivityBackupV1(
        createdAt = 1L,
        activities = activities.toList(),
        activityTags = emptyList(),
        closedChannels = emptyList(),
    )

    private suspend fun stubNothingElseToMerge() {
        whenever(coreService.activity.getAllActivitiesTags()).thenReturn(emptyList())
        whenever(coreService.activity.closedChannels(any())).thenReturn(emptyList())
        whenever(coreService.activity.setStoredContactIfNone(any(), any(), any())).thenReturn(false)
    }

    @Test
    fun `mergeStoredBackup offers a missing usdt send's settled delivery to the core queue`() = test {
        val storedV1 = mock<LightningActivity> {
            on { id } doReturn "usdt-send"
            on { walletId } doReturn "wallet0"
            on { message } doReturn ""
            on { crossChain } doReturn mock<CrossChainTransfer>()
        }
        val remote = mock<Activity.Lightning> { on { v1 } doReturn storedV1 }
        stubActivities(emptyList())
        whenever(coreService.activity.getAllActivitiesTags()).thenReturn(emptyList())
        whenever(coreService.activity.closedChannels(any())).thenReturn(emptyList())
        whenever(coreService.activity.setStoredSettledUsdtDelivery(storedV1)).thenReturn(true)
        val stored = ActivityBackupV1(
            createdAt = 1L,
            activities = listOf(remote),
            activityTags = emptyList(),
            closedChannels = emptyList(),
        )

        assertTrue(sut.mergeStoredBackup(stored).getOrThrow())
        verify(coreService.activity).setStoredSettledUsdtDelivery(storedV1)
    }

    @Test
    fun `mergeStoredBackup gives a pending usdt send here the settled delivery stored`() = test {
        val transfer = UsdtSpendingFixtures.orchestra().toCrossChainTransfer(null)
        val pending = usdtSendActivity(
            PaymentState.PENDING,
            transfer.copy(status = CrossChainTransferRecordStatus.PENDING),
        )
        val settled = usdtSendActivity(
            PaymentState.SUCCEEDED,
            transfer.copy(status = CrossChainTransferRecordStatus.COMPLETED, deliveredAmount = "9800000"),
        )
        stubActivities(listOf(Activity.Lightning(pending)))
        whenever(coreService.activity.getAllActivitiesTags()).thenReturn(emptyList())
        whenever(coreService.activity.closedChannels(any())).thenReturn(emptyList())
        whenever(coreService.activity.setStoredSettledUsdtDelivery(settled)).thenReturn(true)
        val stored = ActivityBackupV1(
            createdAt = 1L,
            activities = listOf(Activity.Lightning(settled)),
            activityTags = emptyList(),
            closedChannels = emptyList(),
        )

        assertTrue(sut.mergeStoredBackup(stored).getOrThrow())
        verify(coreService.activity).setStoredSettledUsdtDelivery(settled)
    }

    @Test
    fun `restoreFromBackup applies every slice and signals tag changes`() = test {
        val tagsBefore = sut.activityTagsChanged.value

        val result = sut.restoreFromBackup(backupPayload())

        assertTrue(result.isSuccess)
        verify(coreService.activity).upsertList(listOf(testActivity))
        verify(coreService.activity).upsertTags(listOf(backupTags))
        verify(coreService.activity).upsertClosedChannelList(listOf(backupClosedChannel))
        assertTrue(sut.activityTagsChanged.value > tagsBefore)
    }

    @Test
    fun `restoreFromBackup replaces the synced row of a restored on-chain transaction`() = test {
        val synced = createOnchainActivity(id = "ldk-payment-id", txId = "txid", feeRate = 1u).v1
        val restored = createOnchainActivity(id = "txid", txId = "txid", feeRate = 3u)
        whenever(coreService.activity.getOnchainActivityByTxId("txid", restored.v1.walletId)).thenReturn(synced)
        whenever(coreService.activity.tags(synced.id, synced.walletId)).thenReturn(listOf("synced-tag"))
        whenever(coreService.activity.delete(synced.id, synced.walletId)).thenReturn(true)
        whenever(coreService.activity.appendTags(any(), any(), any())).thenReturn(Result.success(Unit))

        val result = sut.restoreFromBackup(backupPayload().copy(activities = listOf(restored)))

        assertTrue(result.isSuccess)
        inOrder(coreService.activity) {
            verify(coreService.activity).upsertList(listOf(restored))
            verify(coreService.activity).appendTags("txid", listOf("synced-tag"), synced.walletId)
            verify(coreService.activity).delete(synced.id, synced.walletId)
        }
    }

    @Test
    fun `restoreFromBackup does not wait for a sync blocked on node start`() = test {
        val response = CompletableDeferred<Result<List<PaymentDetails>>>()
        whenever(lightningRepo.getPayments()).doSuspendableAnswer { response.await() }
        val sync = async { sut.syncActivities() }
        runCurrent()

        val result = sut.restoreFromBackup(backupPayload().copy(activities = listOf(createOnchainActivity())))

        assertTrue(result.isSuccess)
        assertEquals(0L, currentTime)
        assertTrue(sync.isActive)
        sync.cancel()
    }

    @Test
    fun `restoreFromBackup waits for a sync while the node runs`() = test {
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        val response = CompletableDeferred<Result<List<PaymentDetails>>>()
        whenever(lightningRepo.getPayments()).doSuspendableAnswer { response.await() }
        val sync = async { sut.syncActivities() }
        runCurrent()

        val payload = backupPayload().copy(activities = listOf(createOnchainActivity()))
        val restore = async { sut.restoreFromBackup(payload) }
        runCurrent()

        assertFalse(restore.isCompleted)
        verify(coreService.activity, never()).upsertList(any())
        response.complete(Result.success(emptyList()))
        sync.await()
        assertTrue(restore.await().isSuccess)
    }

    @Test
    fun `restoreFromBackup keeps the synced row when saving the restored rows fails`() = test {
        val synced = createOnchainActivity(id = "ldk-payment-id", txId = "txid").v1
        val restored = createOnchainActivity(id = "txid", txId = "txid")
        whenever(coreService.activity.getOnchainActivityByTxId("txid", restored.v1.walletId)).thenReturn(synced)
        whenever(coreService.activity.upsertList(any())).thenThrow(RuntimeException("upsert failed"))

        val result = sut.restoreFromBackup(backupPayload().copy(activities = listOf(restored)))

        assertTrue(result.isFailure)
        verify(coreService.activity, never()).delete(any(), any())
    }

    @Test
    fun `restoreFromBackup keeps a synced row that already has the restored id`() = test {
        val restored = createOnchainActivity(id = "ldk-payment-id", txId = "txid")
        whenever(coreService.activity.getOnchainActivityByTxId("txid", restored.v1.walletId)).thenReturn(restored.v1)

        val result = sut.restoreFromBackup(backupPayload().copy(activities = listOf(restored)))

        assertTrue(result.isSuccess)
        verify(coreService.activity, never()).delete(any(), any())
        verify(coreService.activity).upsertList(listOf(restored))
    }

    @Test
    fun `restoreFromBackup applies remaining slices when the tags slice fails`() = test {
        whenever(coreService.activity.upsertTags(any()))
            .thenThrow(RuntimeException("Failed to insert tag: FOREIGN KEY constraint failed"))
        val activitiesBefore = sut.activitiesChanged.value
        val tagsBefore = sut.activityTagsChanged.value

        val result = sut.restoreFromBackup(backupPayload())

        // One unusable tag must not cost the activities or the closed channels.
        verify(coreService.activity).upsertList(listOf(testActivity))
        verify(coreService.activity).upsertClosedChannelList(listOf(backupClosedChannel))
        // Still a failure, so BackupRepo never rewrites a good backup with partial state.
        assertTrue(result.isFailure)
        assertTrue(sut.activitiesChanged.value > activitiesBefore)
        // No tag was stored, so the metadata backup must not be marked as changed.
        assertEquals(tagsBefore, sut.activityTagsChanged.value)
    }

    @Test
    fun `restoreFromBackup applies remaining slices when the activities slice fails`() = test {
        whenever(coreService.activity.upsertList(any())).thenThrow(RuntimeException("upsert failed"))

        val result = sut.restoreFromBackup(backupPayload())

        verify(coreService.activity).upsertTags(listOf(backupTags))
        verify(coreService.activity).upsertClosedChannelList(listOf(backupClosedChannel))
        assertTrue(result.isFailure)
    }

    @Test
    fun `restoreFromBackup applies remaining slices when the closed channels slice fails`() = test {
        val failure = RuntimeException("closed channels upsert failed")
        whenever(coreService.activity.upsertClosedChannelList(any())).thenThrow(failure)
        val activitiesBefore = sut.activitiesChanged.value

        val result = sut.restoreFromBackup(backupPayload())

        verify(coreService.activity).upsertList(listOf(testActivity))
        verify(coreService.activity).upsertTags(listOf(backupTags))
        assertEquals(failure, result.exceptionOrNull())
        assertTrue(sut.activitiesChanged.value > activitiesBefore)
    }

    @Test
    fun `restoreFromBackup returns the first failure when several slices fail`() = test {
        val activitiesFailure = RuntimeException("activities upsert failed")
        whenever(coreService.activity.upsertList(any())).thenThrow(activitiesFailure)
        whenever(coreService.activity.upsertTags(any())).thenThrow(RuntimeException("tags upsert failed"))

        val result = sut.restoreFromBackup(backupPayload())

        verify(coreService.activity).upsertClosedChannelList(listOf(backupClosedChannel))
        assertEquals(activitiesFailure, result.exceptionOrNull())
    }

    @Test
    fun `restoreFromBackup does not notify observers when every slice fails`() = test {
        whenever(coreService.activity.upsertList(any())).thenThrow(RuntimeException("activities upsert failed"))
        whenever(coreService.activity.upsertTags(any())).thenThrow(RuntimeException("tags upsert failed"))
        whenever(coreService.activity.upsertClosedChannelList(any()))
            .thenThrow(RuntimeException("closed channels upsert failed"))
        val activitiesBefore = sut.activitiesChanged.value
        val tagsBefore = sut.activityTagsChanged.value

        val result = sut.restoreFromBackup(backupPayload())

        assertTrue(result.isFailure)
        assertEquals(activitiesBefore, sut.activitiesChanged.value)
        assertEquals(tagsBefore, sut.activityTagsChanged.value)
    }

    @Test
    fun `restoreFromBackup rethrows cancellation`() = test {
        val cancellation = CancellationException("cancelled")
        whenever(coreService.activity.upsertTags(any())).thenThrow(cancellation)

        val thrown = assertFailsWith<CancellationException> {
            sut.restoreFromBackup(backupPayload())
        }

        assertEquals(cancellation.message, thrown.message)
    }

    private fun backupPayload() = ActivityBackupV1(
        createdAt = 1234567890L,
        activities = listOf(testActivity),
        activityTags = listOf(backupTags),
        closedChannels = listOf(backupClosedChannel),
    )

    private fun usdtSendActivity(status: PaymentState, transfer: CrossChainTransferRecord) = LightningActivity.create(
        walletId = "wallet0",
        id = "usdt-send",
        txType = PaymentType.SENT,
        status = status,
        value = 10_000uL,
        invoice = "ethereum:0x1111111111111111111111111111111111111111",
        timestamp = 100uL,
        crossChain = transfer.toCore(),
    )

    private suspend fun stubActivities(activities: List<Activity>) {
        whenever {
            coreService.activity.get(
                walletId = anyOrNull(),
                filter = anyOrNull(),
                txType = anyOrNull(),
                tags = anyOrNull(),
                search = anyOrNull(),
                minDate = anyOrNull(),
                maxDate = anyOrNull(),
                limit = anyOrNull(),
                sortDirection = anyOrNull(),
            )
        }.thenReturn(activities)
    }

    private suspend fun stubHardwareTagLookup(activity: Activity.Onchain) {
        whenever { coreService.activity.getAllActivitiesTags() }
            .thenReturn(listOf(ActivityTags(HARDWARE_WALLET_ID, "hw-activity", listOf("cold"))))
        whenever {
            coreService.activity.get(
                walletId = anyOrNull(),
                filter = anyOrNull(),
                txType = anyOrNull(),
                tags = anyOrNull(),
                search = anyOrNull(),
                minDate = anyOrNull(),
                maxDate = anyOrNull(),
                limit = anyOrNull(),
                sortDirection = anyOrNull(),
            )
        }.thenReturn(listOf(activity))
    }

    private fun hardwareOnchainActivity(txType: PaymentType) = Activity.Onchain(
        OnchainActivity(
            walletId = HARDWARE_WALLET_ID,
            id = "hw-activity",
            txType = txType,
            txId = "hw-txid",
            value = 1000uL,
            fee = 1uL,
            feeRate = 1uL,
            address = "bcrt1qhw",
            confirmed = true,
            timestamp = 123uL,
            isBoosted = false,
            boostTxIds = emptyList(),
            isTransfer = false,
            doesExist = true,
            confirmTimestamp = null,
            channelId = null,
            transferTxId = null,
            contact = null,
            createdAt = null,
            updatedAt = null,
            seenAt = null,
        )
    )

    @Test
    fun `removeAllActivities removes all activities successfully`() = test {
        whenever { coreService.activity.removeAll() }.thenReturn(Unit)

        val result = sut.removeAllActivities()

        assertTrue(result.isSuccess)
        verify(coreService.activity).removeAll()
    }

    @Test
    fun `generateTestData generates with validated count`() = test {
        whenever { coreService.activity.generateRandomTestData(any()) }.thenReturn(Unit)

        val result = sut.generateTestData(50)

        assertTrue(result.isSuccess)
        verify(coreService.activity).generateRandomTestData(50)
    }

    @Test
    fun `generateTestData coerces count to valid range`() = test {
        whenever { coreService.activity.generateRandomTestData(any()) }.thenReturn(Unit)

        val result = sut.generateTestData(1500) // Over limit

        assertTrue(result.isSuccess)
        verify(coreService.activity).generateRandomTestData(1000) // Should be coerced to max
    }

    @Test
    fun `addActivityToPendingBoost adds to cache`() = test {
        val pendingBoost = PendingBoostActivity(
            txId = "tx123",
            updatedAt = 2000u,
            activityToDelete = null
        )
        whenever { cacheStore.addActivityToPendingBoost(pendingBoost) }.thenReturn(Unit)

        sut.addActivityToPendingBoost(pendingBoost)

        verify(cacheStore).addActivityToPendingBoost(pendingBoost)
    }

    @Test
    fun `boostPendingActivities adds parentTxId to boostTxIds when parentTxId is provided`() = test {
        val txId = "tx123"
        val parentTxId = "parentTx456"
        val activityId = "activity123"
        val updatedAt = 2000uL

        val existingActivity = createOnchainActivity(
            id = activityId,
            txId = txId,
            updatedAt = 1000uL
        )

        val pendingBoost = PendingBoostActivity(
            txId = txId,
            updatedAt = updatedAt,
            activityToDelete = null,
            parentTxId = parentTxId
        )

        val cacheData = AppCacheData(pendingBoostActivities = listOf(pendingBoost))
        setupSyncActivitiesMocks(cacheData)
        whenever {
            coreService.activity.get(
                walletId = eq(WalletScope.default),
                filter = eq(ActivityFilter.ONCHAIN),
                txType = eq(PaymentType.SENT),
                tags = anyOrNull(),
                search = anyOrNull(),
                minDate = anyOrNull(),
                maxDate = anyOrNull(),
                limit = eq(10u),
                sortDirection = anyOrNull()
            )
        }.thenReturn(listOf(existingActivity))
        whenever { coreService.activity.update(eq(activityId), any()) }.thenReturn(Unit)
        whenever { cacheStore.removeActivityFromPendingBoost(pendingBoost) }.thenReturn(Unit)

        val result = sut.syncActivities()

        assertTrue(result.isSuccess)
        // Verify update was called with parentTxId added to empty boostTxIds
        verify(coreService.activity).update(
            eq(activityId),
            argThat { activity ->
                activity is Activity.Onchain && activity.v1.boostTxIds == listOf(parentTxId)
            }
        )
        verify(cacheStore).removeActivityFromPendingBoost(pendingBoost)
    }

    @Test
    fun `boostPendingActivities preserves existing boostTxIds when adding parentTxId`() = test {
        val txId = "tx123"
        val parentTxId = "parentTx456"
        val existingBoostTxId = "existingBoost123"
        val activityId = "activity123"
        val updatedAt = 2000uL

        val existingActivity = createOnchainActivity(
            id = activityId,
            txId = txId,
            boostTxIds = listOf(existingBoostTxId),
            updatedAt = 1000uL
        )

        val pendingBoost = PendingBoostActivity(
            txId = txId,
            updatedAt = updatedAt,
            activityToDelete = null,
            parentTxId = parentTxId
        )

        val cacheData = AppCacheData(pendingBoostActivities = listOf(pendingBoost))
        setupSyncActivitiesMocks(cacheData)
        whenever {
            coreService.activity.get(
                walletId = eq(WalletScope.default),
                filter = eq(ActivityFilter.ONCHAIN),
                txType = eq(PaymentType.SENT),
                tags = anyOrNull(),
                search = anyOrNull(),
                minDate = anyOrNull(),
                maxDate = anyOrNull(),
                limit = eq(10u),
                sortDirection = anyOrNull()
            )
        }.thenReturn(listOf(existingActivity))
        whenever { coreService.activity.update(eq(activityId), any()) }.thenReturn(Unit)
        whenever { cacheStore.removeActivityFromPendingBoost(pendingBoost) }.thenReturn(Unit)

        val result = sut.syncActivities()

        assertTrue(result.isSuccess)
        // Verify update was called with both existing and new parentTxId in boostTxIds
        verify(coreService.activity).update(
            eq(activityId),
            argThat { activity ->
                activity is Activity.Onchain &&
                    activity.v1.boostTxIds.contains(existingBoostTxId) &&
                    activity.v1.boostTxIds.contains(parentTxId)
            }
        )
    }

    @Test
    fun `boostPendingActivities does not add parentTxId when parentTxId is null`() = test {
        val txId = "tx123"
        val existingBoostTxId = "existingBoost123"
        val activityId = "activity123"
        val updatedAt = 2000uL

        val existingActivity = createOnchainActivity(
            id = activityId,
            txId = txId,
            boostTxIds = listOf(existingBoostTxId),
            updatedAt = 1000uL
        )

        val pendingBoost = PendingBoostActivity(
            txId = txId,
            updatedAt = updatedAt,
            activityToDelete = null,
            parentTxId = null
        )

        val cacheData = AppCacheData(pendingBoostActivities = listOf(pendingBoost))
        setupSyncActivitiesMocks(cacheData)
        whenever {
            coreService.activity.get(
                walletId = eq(WalletScope.default),
                filter = eq(ActivityFilter.ONCHAIN),
                txType = eq(PaymentType.SENT),
                tags = anyOrNull(),
                search = anyOrNull(),
                minDate = anyOrNull(),
                maxDate = anyOrNull(),
                limit = eq(10u),
                sortDirection = anyOrNull()
            )
        }.thenReturn(listOf(existingActivity))
        whenever { coreService.activity.update(eq(activityId), any()) }.thenReturn(Unit)
        whenever { cacheStore.removeActivityFromPendingBoost(pendingBoost) }.thenReturn(Unit)

        val result = sut.syncActivities()

        assertTrue(result.isSuccess)
        // Verify update was called with only existing boostTxIds (no new parentTxId added)
        verify(coreService.activity).update(
            eq(activityId),
            argThat { activity ->
                activity is Activity.Onchain &&
                    activity.v1.boostTxIds == listOf(existingBoostTxId)
            }
        )
    }

    @Test
    fun `boostPendingActivities calls replaceActivity when activityToDelete is provided`() = test {
        val txId = "tx123"
        val parentTxId = "parentTx456"
        val activityId = "activity123"
        val activityToDeleteId = "activity456"
        val updatedAt = 2000uL

        val existingActivity = createOnchainActivity(
            id = activityId,
            txId = txId,
            updatedAt = 1000uL
        )

        val pendingBoost = PendingBoostActivity(
            txId = txId,
            updatedAt = updatedAt,
            activityToDelete = activityToDeleteId,
            parentTxId = parentTxId
        )

        val cacheData = AppCacheData(pendingBoostActivities = listOf(pendingBoost))
        setupSyncActivitiesMocks(cacheData)
        whenever {
            coreService.activity.get(
                walletId = eq(WalletScope.default),
                filter = eq(ActivityFilter.ONCHAIN),
                txType = eq(PaymentType.SENT),
                tags = anyOrNull(),
                search = anyOrNull(),
                minDate = anyOrNull(),
                maxDate = anyOrNull(),
                limit = eq(10u),
                sortDirection = anyOrNull()
            )
        }.thenReturn(listOf(existingActivity))
        val tagsToCopy = listOf("tag1", "tag2")
        whenever { coreService.activity.update(eq(activityId), any()) }.thenReturn(Unit)
        whenever {
            coreService.activity.getActivity(activityId, WalletScope.default)
        }.thenReturn(existingActivity)
        whenever {
            coreService.activity.tags(activityToDeleteId, WalletScope.default)
        }.thenReturn(tagsToCopy)
        whenever { coreService.activity.tags(activityId, WalletScope.default) }.thenReturn(emptyList())
        whenever {
            coreService.activity.appendTags(activityId, tagsToCopy, WalletScope.default)
        }.thenReturn(Result.success(Unit))
        whenever { cacheStore.removeActivityFromPendingBoost(pendingBoost) }.thenReturn(Unit)

        val result = sut.syncActivities()

        assertTrue(result.isSuccess)
        // Verify replaceActivity was called (indirectly by checking the new activity was updated)
        verify(coreService.activity).update(eq(activityId), any())
        // Verify tags were copied from old activity to new activity
        verify(coreService.activity).tags(activityToDeleteId, WalletScope.default)
        verify(coreService.activity).appendTags(activityId, tagsToCopy, WalletScope.default)
        verify(cacheStore).removeActivityFromPendingBoost(pendingBoost)
    }

    @Test
    fun `boostPendingActivities skips when activity updatedAt is newer than pendingBoost updatedAt`() = test {
        val txId = "tx123"
        val activityId = "activity123"
        val updatedAt = 2000uL

        val existingActivity = createOnchainActivity(
            id = activityId,
            txId = txId,
            updatedAt = 3000uL // Newer than pendingBoost.updatedAt
        )

        val pendingBoost = PendingBoostActivity(
            txId = txId,
            updatedAt = updatedAt,
            activityToDelete = null,
            parentTxId = null
        )

        val cacheData = AppCacheData(pendingBoostActivities = listOf(pendingBoost))
        setupSyncActivitiesMocks(cacheData)
        whenever {
            coreService.activity.get(
                walletId = eq(WalletScope.default),
                filter = eq(ActivityFilter.ONCHAIN),
                txType = eq(PaymentType.SENT),
                tags = anyOrNull(),
                search = anyOrNull(),
                minDate = anyOrNull(),
                maxDate = anyOrNull(),
                limit = eq(10u),
                sortDirection = anyOrNull()
            )
        }.thenReturn(listOf(existingActivity))
        whenever { cacheStore.removeActivityFromPendingBoost(pendingBoost) }.thenReturn(Unit)

        val result = sut.syncActivities()

        assertTrue(result.isSuccess)
        // Verify update was NOT called (activity is newer)
        verify(coreService.activity, never()).update(eq(activityId), any())
        // Verify pending boost was removed (skipped)
        verify(cacheStore).removeActivityFromPendingBoost(pendingBoost)
    }

    @Test
    fun `savePendingLightningMessage stores the message by payment hash`() = test {
        val result = sut.savePendingLightningMessage("payment-hash", "thanks")

        assertTrue(result.isSuccess)
        verify(cacheStore).setPendingLightningMessage("payment-hash", "thanks")
    }

    @Test
    fun `clearPendingLightningMessage removes the message for the payment hash`() = test {
        val result = sut.clearPendingLightningMessage("payment-hash")

        assertTrue(result.isSuccess)
        verify(cacheStore).removePendingLightningMessage("payment-hash")
    }

    @Test
    fun `setLightningMessageIfEmpty delegates to the activity service`() = test {
        val result = sut.setLightningMessageIfEmpty("payment-hash", "thanks")

        assertTrue(result.isSuccess)
        verify(coreService.activity).setLightningMessageIfEmpty("payment-hash", "thanks")
    }

    @Test
    fun `setLightningMessageIfEmpty returns failure when the activity service fails`() = test {
        whenever(coreService.activity.setLightningMessageIfEmpty("payment-hash", "thanks"))
            .doSuspendableAnswer { throw AppError("db") }

        val result = sut.setLightningMessageIfEmpty("payment-hash", "thanks")

        assertTrue(result.isFailure)
    }

    private companion object {
        const val HARDWARE_WALLET_ID = "trezor:abc123"
        const val PAYEE = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    }
}
