package to.bitkit.repositories

import android.app.Activity
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.Scanner
import com.synonym.bitkitcore.UsdtPaymentRequest
import com.synonym.bitkitcore.usdtParsePaymentRequest
import com.synonym.paykit.ContactRecord
import com.synonym.paykit.IdentityStatus
import com.synonym.paykit.LinkedPeerHandshakeReport
import com.synonym.paykit.LinkedPeerRecord
import com.synonym.paykit.LinkedPeerState
import com.synonym.paykit.OutboundPrivateSendReport
import com.synonym.paykit.PaykitAppRegistry
import com.synonym.paykit.PaykitException
import com.synonym.paykit.PaykitSdk
import com.synonym.paykit.PaymentRequestLifecycleState
import com.synonym.paykit.PrivateMessageSchedulingSnapshot
import com.synonym.paykit.PrivatePaymentListAcknowledgement
import com.synonym.paykit.PrivatePaymentListDeliveryFailure
import com.synonym.paykit.PrivatePaymentListDeliveryReport
import com.synonym.paykit.PrivatePaymentListReservationUpdateInput
import com.synonym.paykit.PrivatePaymentListSyncChange
import com.synonym.paykit.PrivatePaymentResolutionState
import com.synonym.paykit.PrivatePaymentResolutionStatus
import com.synonym.paykit.PubkyGrantLogout
import com.synonym.paykit.PubkyGrantLogoutReceipt
import com.synonym.paykit.PubkyIdentityCapability
import com.synonym.paykit.PublicationStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import to.bitkit.App
import to.bitkit.CurrentActivity
import to.bitkit.data.PrivatePaykitCacheData
import to.bitkit.data.PrivatePaykitCacheStore
import to.bitkit.data.PrivatePaykitContactCacheData
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.UsdtPreference
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.NodeLifecycleState
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitUsdt
import to.bitkit.onchain.OnchainWalletScanOwed
import to.bitkit.services.CoreService
import to.bitkit.services.PaykitPreparedPrivateContactPayment
import to.bitkit.services.PaykitPrivateContactPaymentResolution
import to.bitkit.services.PaykitProfileDeletionSnapshot
import to.bitkit.services.PaykitProfileLogout
import to.bitkit.services.PaykitResolvedPaymentEndpoint
import to.bitkit.services.PaykitSdkBackupExport
import to.bitkit.services.PaykitSdkOperationLock.Priority
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.PubkyService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.readyOnchainReadiness
import to.bitkit.usecases.ProfileRemovalCoordinator
import to.bitkit.usecases.ProfileRemovalFailure
import to.bitkit.utils.AppError
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class PrivatePaykitRepoTest : BaseUnitTest(StandardTestDispatcher()) {
    companion object {
        private const val CONTACT_KEY = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val OTHER_CONTACT_KEY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val OWN_KEY = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val PRIVATE_ADDRESS = "bcrt1qs04g2ka4pr9s3mv73nu32tvfy7r3cxd27wkyu8"
        private const val OTHER_PRIVATE_ADDRESS = "bcrt1q9x0pz2tqf8clz0lq6m9wj8t47zffnrdz2tkt6v"
        private const val PRIVATE_BOLT11 = "lnbcrt1private"
        private const val SERVER_PRIVATE_BOLT11 = "lnbcrt1serverprivate"
        private const val PRIVATE_BOLT11_EXPIRY_SECONDS = 86_400u
        private const val NOW_SECONDS = 1_700_000_000L
        private val PAYEE_NODE_ID = ByteArray(33) { 2 }
        private val PAYEE_NODE_ID_HEX = "02".repeat(33)
    }

    private val paykitSdkService = mock<PaykitSdkService>()
    private val pubkyService = mock<PubkyService>()
    private val profileRemovalStore = ProfileRemovalStore.inMemoryForTesting()
    private val cacheStore = mock<PrivatePaykitCacheStore>()
    private val settingsStore = mock<SettingsStore>()
    private val addressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val sparkRepo = mock<SparkRepo>()
    private val walletRepo = mock<WalletRepo>()
    private val publicPaykitRepo = mock<PublicPaykitRepo>()
    private val paymentRequestRepo = mock<PaykitPaymentRequestRepo>()
    private val coreService = mock<CoreService>()
    private val usdtRepo = mock<UsdtRepo> {
        on { state }.thenReturn(MutableStateFlow(UsdtWalletState()))
    }
    private val clock = mock<Clock>()

    private val cacheData = MutableStateFlow(PrivatePaykitCacheData())
    private val settingsData = MutableStateFlow(SettingsData(publicPaykitUsdtEnabled = false))
    private val onchainReadiness = readyOnchainReadiness()
    private val lightningState = MutableStateFlow(
        LightningState(nodeLifecycleState = NodeLifecycleState.Running),
    )

    private lateinit var sut: PrivatePaykitRepo

    @Before
    fun setUp() = test {
        cacheData.value = PrivatePaykitCacheData()
        settingsData.value = SettingsData(publicPaykitUsdtEnabled = false)

        whenever(cacheStore.data).thenReturn(cacheData)
        whenever { cacheStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(PrivatePaykitCacheData) -> PrivatePaykitCacheData>(0)
            cacheData.value = transform(cacheData.value)
        }
        whenever { cacheStore.reset() }.thenAnswer {
            cacheData.value = PrivatePaykitCacheData()
        }
        whenever(settingsStore.data).thenReturn(settingsData)
        whenever(settingsStore.isPaykitEnabled).thenReturn(MutableStateFlow(true))
        whenever(settingsStore.update(any())).thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsData.value = transform(settingsData.value)
        }
        whenever(lightningRepo.lightningState).thenReturn(lightningState)
        whenever(clock.now()).thenReturn(Instant.fromEpochSeconds(NOW_SECONDS))
        whenever(pubkyService.currentPublicKey()).thenReturn(OWN_KEY)
        whenever(paykitSdkService.hasPrivatePaymentAccess()).thenReturn(true)
        whenever(paykitSdkService.identityStatus())
            .thenReturn(IdentityStatus(OWN_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
        whenever(walletRepo.walletExists()).thenReturn(true)
        whenever { walletRepo.refreshReusableReceiveAddressIfReserved() }.thenReturn(Result.success(Unit))
        whenever { addressReservationRepo.reconcileReservedIndexesWithLdk() }.thenReturn(Result.success(Unit))
        whenever { addressReservationRepo.currentOrRotatedAddress(CONTACT_KEY) }
            .thenReturn(Result.success(PRIVATE_ADDRESS))
        whenever { paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any()) }
            .thenReturn(privateListDeliveryReport(queuedCounterparties = listOf(CONTACT_KEY)))
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any(), any())).doSuspendableAnswer {
            paykitSdkService.syncPrivatePaymentListsWithReservations(it.getArgument(0), it.getArgument(1))
        }
        whenever { paykitSdkService.linkedPeers() }.thenReturn(emptyList())
        whenever { paykitSdkService.hasPaykitNoiseKeyAuthorization(any()) }.thenReturn(true)
        whenever { paykitSdkService.ensureLinkWithPeer(any(), any(), eq(Priority.Ordered)) }.thenAnswer {
            LinkedPeerHandshakeReport(it.getArgument(0), LinkedPeerState.LINKED, 1uL, null)
        }
        stubContactPreparationPriorities()
        whenever { paykitSdkService.pendingOutboundPrivateCounterparties() }.thenReturn(emptyList())
        whenever(paykitSdkService.linkedPeers(any())).doSuspendableAnswer { paykitSdkService.linkedPeers() }
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties(any())).doSuspendableAnswer {
            paykitSdkService.pendingOutboundPrivateCounterparties()
        }
        doSuspendableAnswer {
            val priority = it.getArgument<Priority>(0)
            PrivateMessageSchedulingSnapshot(
                paykitSdkService.linkedPeers(priority),
                paykitSdkService.pendingOutboundPrivateCounterparties(priority),
            )
        }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(any())
        whenever(paykitSdkService.processOutboundPrivateMessages(any(), any())).doSuspendableAnswer {
            paykitSdkService.processOutboundPrivateMessages(it.getArgument(0))
        }
        whenever(paykitSdkService.receivePrivateMessages(any(), any())).doSuspendableAnswer {
            paykitSdkService.receivePrivateMessages(it.getArgument(0))
        }
        whenever { paykitSdkService.clearPrivatePaymentLists(any(), anyOrNull()) }.thenAnswer {
            privateListDeliveryReport(clearedCounterparties = it.getArgument(0))
        }
        whenever(paykitSdkService.clearPrivatePaymentLists(any(), anyOrNull(), any())).doSuspendableAnswer {
            paykitSdkService.clearPrivatePaymentLists(it.getArgument(0), it.getArgument(1)).also { report ->
                if (report != null) it.getArgument<(PrivatePaymentListDeliveryReport) -> Unit>(2).invoke(report)
            }
        }
        whenever { publicPaykitRepo.beginPayment(any()) }
            .thenReturn(Result.success(PublicPaykitPaymentResult.Opened("bitcoin:bcrt1qpublic")))
        whenever { publicPaykitRepo.payableEndpoints(any()) }.thenAnswer { it.getArgument<List<Endpoint>>(0) }
        whenever { publicPaykitRepo.syncPaykitApp(anyOrNull(), canSync = anyOrNull()) }.thenReturn(Result.success(Unit))
        whenever { paymentRequestRepo.refreshEligibleTarget(any()) }
            .thenReturn(Result.success(PaykitPaymentRequestTargetCheck(null, isComplete = true)))
        whenever(lightningRepo.getPayments()).thenReturn(Result.success(emptyList()))
        whenever { sparkRepo.receivedLightningPaymentHashes() }.thenReturn(emptySet())
        whenever { sparkRepo.attemptedLightningPaymentHashes() }.thenReturn(emptySet())
        whenever(coreService.getAddressUsage(any())).doSuspendableAnswer {
            it.getArgument<Collection<String>>(0).associateWith { address ->
                Result.success(coreService.isAddressUsed(address))
            }
        }

        PublicPaykitRepo.lightningRouteHintsValidator = { true }
        App.currentActivity = CurrentActivity().also { it.onActivityStarted(mock<Activity>()) }
        sut = createSut()
    }

    @After
    fun tearDown() {
        PublicPaykitRepo.lightningRouteHintsValidator = null
        App.currentActivity = null
    }

    private var deletionPause: PrivatePaykitRepo.ProfileDeletionPause? = null

    private suspend fun beginProfileDeletion() {
        deletionPause = sut.beginProfileDeletion()
    }

    private suspend fun endProfileDeletion() {
        deletionPause?.let { sut.endProfileDeletion(it) }
        deletionPause = null
    }

    @Test
    fun `recovery admission rejects a cold attribution result after pending begins`() = test {
        val old = PrivatePaykitCacheData(
            contacts = mapOf(
                CONTACT_KEY to PrivatePaykitContactCacheData(receivedInvoicePaymentHashes = listOf("old-hash"))
            )
        )
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(cacheStore.data).thenReturn(
            flow {
                ready.complete(Unit)
                release.await()
                emit(old)
            }
        )
        val reading = async { sut.contactPublicKeyForPrivateInvoicePaymentHash("old-hash") }
        ready.await()
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
        release.complete(Unit)
        assertNull(reading.await())
        assertEquals(id, profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `recovery admission prevents an old cold cache read overwriting completed local teardown`() = test {
        val old = PrivatePaykitCacheData(
            contacts = mapOf(
                CONTACT_KEY to PrivatePaykitContactCacheData(receivedInvoicePaymentHashes = listOf("old-hash"))
            )
        )
        val ready = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(cacheStore.data).thenReturn(
            flow {
                ready.complete(Unit)
                release.await()
                emit(old)
            }
        )
        val reading = async { sut.contactPublicKeyForPrivateInvoicePaymentHash("old-hash") }
        ready.await()
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) {
            profileRemovalStore.begin(id)
            sut.withProfileDeletionPaused { pause -> sut.finishProfileRemoval(pause).getOrThrow() }
            profileRemovalStore.complete(id)
        }
        release.complete(Unit)
        assertNull(reading.await())
        assertNull(sut.contactPublicKeyForPrivateInvoicePaymentHash("old-hash"))
        assertTrue(cacheData.value.contacts.isEmpty())
    }

    @Test
    fun `profile removal recovery leaves ordinary incoming payment attribution optional`() = test {
        assertNull(sut.contactPublicKeyForPrivateInvoicePaymentHash("ordinary-payment"))
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
        assertNull(sut.contactPublicKeyForPrivateInvoicePaymentHash("ordinary-payment"))
    }

    @Test
    fun `pending removal prevents a complete backup before touching authenticated identity`() = test {
        whenever(paykitSdkService.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(pubkyService.currentPublicKey()).thenReturn(null)
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
        clearInvocations(pubkyService, paykitSdkService)
        assertTrue(sut.backupSnapshot().isFailure)
        verify(pubkyService, never()).currentPublicKey()
        verify(paykitSdkService, never()).exportBackupState(any())
    }

    @Test
    fun `pending removal prevents destructive cache clearing while credentials may survive`() = test {
        val id = UUID.randomUUID().toString()
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(
                CONTACT_KEY to PrivatePaykitContactCacheData(consumedPrivatePaymentListVersion = 7uL)
            )
        )
        val original = cacheData.value
        profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
        assertTrue(sut.closeAndClear().isFailure)
        assertTrue(sut.restoreBackup(null).isFailure)
        assertEquals(original, cacheData.value)
        verify(paykitSdkService, never()).clearState()
        verify(addressReservationRepo, never()).clearContactAssignments(any(), anyOrNull())
    }

    @Test
    fun `pending removal survives process recreation and ending a temporary pause`() = test {
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
        val restarted = createSut()
        runCurrent()
        assertTrue(restarted.isProfileDeletionInProgress.value)
        val pause = restarted.beginProfileDeletion()
        restarted.endProfileDeletion(pause)
        assertTrue(restarted.isProfileDeletionInProgress.value)
        profileRemovalStore.withAccess(id) { profileRemovalStore.complete(id) }
        runCurrent()
        assertFalse(restarted.isProfileDeletionInProgress.value)
    }

    @Test
    fun `cancellation while returning a deletion pause cannot retain it`() = test {
        val returns = ArrayDeque<Runnable>()
        val caller = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                returns.addLast(block)
            }
        }
        var entered = false
        val removal = launch(caller) { sut.withProfileDeletionPaused { entered = true } }
        returns.removeFirst().run()
        runCurrent()
        assertTrue(sut.isProfileDeletionInProgress.value)
        removal.cancel()
        while (returns.isNotEmpty()) {
            returns.removeFirst().run()
            runCurrent()
        }
        assertTrue(removal.isCompleted)
        assertFalse(entered)
        assertFalse(sut.isProfileDeletionInProgress.value)
    }

    @Test
    fun `ending one removal pause cannot unpause another owner`() = test {
        val first = sut.beginProfileDeletion()
        val second = sut.beginProfileDeletion()
        sut.endProfileDeletion(first)
        assertTrue(sut.isProfileDeletionInProgress.value)
        sut.endProfileDeletion(first)
        assertTrue(sut.isProfileDeletionInProgress.value)
        sut.endProfileDeletion(second)
        assertFalse(sut.isProfileDeletionInProgress.value)
    }

    @Test
    fun `profile removal finalization is local and rejects an ended pause`() = test {
        val pause = sut.beginProfileDeletion()
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) {
            profileRemovalStore.begin(id)
            assertTrue(sut.finishProfileRemoval(pause).isSuccess)
            profileRemovalStore.complete(id)
        }
        val beforeCompletion = sut.backupStateVersion.value
        sut.notifyProfileRemovalCompleted(pause)
        assertEquals(beforeCompletion + 1, sut.backupStateVersion.value)
        verify(paykitSdkService, never()).clearState()
        sut.endProfileDeletion(pause)
        clearInvocations(cacheStore)
        assertTrue(sut.finishProfileRemoval(pause).isFailure)
        assertFailsWith<IllegalStateException> { sut.notifyProfileRemovalCompleted(pause) }
        assertEquals(beforeCompletion + 1, sut.backupStateVersion.value)
        verify(cacheStore, never()).reset()
    }

    @Test
    fun `obsolete contact sync preserves the admitted retry and its original priority deadline`() = test {
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        val resumeAdvance = CompletableDeferred<Unit>()
        var finished = false
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).doSuspendableAnswer {
            resumeAdvance.await()
            finished = true
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKING, 1uL, null)
        }
        sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        advanceTimeBy(12_000)

        sut.enableSharingAndPrepareSavedContacts({ listOf(CONTACT_KEY) }).getOrThrow()
        sut.scheduleSavedContactPreparation(emptyList()) { false }.getOrThrow()
        sut.pruneUnsavedContactState(emptyList()) { false }.getOrThrow()
        sut.removeSavedContacts(listOf(CONTACT_KEY)) { false }.getOrThrow()
        sut.enableSharingAndPrepareSavedContacts({ emptyList() }) { false }.getOrThrow()

        verifyNoInteractions(addressReservationRepo)
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, 1u, Priority.Interactive)
        resumeAdvance.complete(Unit)
        runCurrent()
        assertTrue(finished)
        advanceTimeBy(12_000)
        runCurrent()
        verify(paykitSdkService, times(3)).ensureLinkWithPeer(CONTACT_KEY, 1u, Priority.Interactive)
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, 1u, Priority.Background)
        sut.closeAndClear()
    }

    @Test
    fun `pruning rechecks contact snapshot after cold cache load`() = test {
        cacheData.update { PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact())) }
        val loadStarted = CompletableDeferred<Unit>()
        val resumeLoad = CompletableDeferred<Unit>()
        var holdLoad = true
        var isCurrent = true
        whenever(cacheStore.data).thenReturn(
            flow {
                if (holdLoad) {
                    loadStarted.complete(Unit)
                    resumeLoad.await()
                }
                emit(cacheData.value)
            },
        )
        sut = createSut()
        sut.setContactPreparationActive(false)
        val prune = async { sut.pruneUnsavedContactState(emptyList()) { isCurrent } }
        loadStarted.await()

        isCurrent = false
        holdLoad = false
        sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
        resumeLoad.complete(Unit)
        prune.await().getOrThrow()

        assertTrue(cacheData.value.contacts.containsKey(CONTACT_KEY))
        verifyNoInteractions(addressReservationRepo)
        verify(paykitSdkService, never()).clearPrivatePaymentLists(any(), anyOrNull())
        sut.setContactPreparationActive(true)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, 1u, Priority.Interactive)
        sut.closeAndClear()
    }

    @Test
    fun `contact readd during withdrawal preserves cache assignments and explicit retry`() = test {
        cacheData.update { PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact())) }
        sut = createSut()
        sut.setContactPreparationActive(false)
        val withdrawalStarted = CompletableDeferred<Unit>()
        val resumeWithdrawal = CompletableDeferred<Unit>()
        var isCurrent = true
        whenever(paykitSdkService.clearPrivatePaymentLists(any(), any())).doSuspendableAnswer {
            withdrawalStarted.complete(Unit)
            resumeWithdrawal.await()
            privateListDeliveryReport(clearedCounterparties = listOf(CONTACT_KEY))
        }
        val removal = async { sut.removeSavedContacts(listOf(CONTACT_KEY)) { isCurrent } }
        withdrawalStarted.await()

        isCurrent = false
        sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
        resumeWithdrawal.complete(Unit)
        removal.await().getOrThrow()

        assertEquals(cachedPublishedContact(), cacheData.value.contacts[CONTACT_KEY])
        assertTrue(cacheData.value.deletedContactCleanupPendingPublicKeys.isEmpty())
        verifyNoInteractions(addressReservationRepo)
        sut.setContactPreparationActive(true)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, 1u, Priority.Interactive)
        sut.closeAndClear()
    }

    @Test
    fun `enabling sharing rechecks sign in inside cleanup flag update`() = test {
        cacheData.update { it.copy(cleanupPending = true) }
        val updateStarted = CompletableDeferred<Unit>()
        val resumeUpdate = CompletableDeferred<Unit>()
        var isCurrent = true
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(PrivatePaykitCacheData) -> PrivatePaykitCacheData>(0)
            updateStarted.complete(Unit)
            resumeUpdate.await()
            cacheData.update(transform)
        }
        val enabling = async { sut.enableSharingAndPrepareSavedContacts({ listOf(CONTACT_KEY) }) { isCurrent } }
        updateStarted.await()
        isCurrent = false
        resumeUpdate.complete(Unit)

        enabling.await().getOrThrow()

        assertTrue(cacheData.value.cleanupPending)
        verifyNoInteractions(paykitSdkService, addressReservationRepo)
    }

    @Test
    fun `enabling sharing reschedules current contacts after pending cleanup skipped preparation`() = test {
        settingsData.update {
            SettingsData(
                sharesPrivatePaykitEndpoints = true,
                publicPaykitLightningEnabled = false,
                publicPaykitUsdtEnabled = false
            )
        }
        cacheData.update {
            it.copy(cleanupPending = true, contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
        }
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService).checkRefreshAdmission(Priority.Background)
        verifyNoMoreInteractions(paykitSdkService)
        verifyNoInteractions(addressReservationRepo)

        val updateStarted = CompletableDeferred<Unit>()
        val resumeUpdate = CompletableDeferred<Unit>()
        var holdUpdate = true
        var contacts = listOf(CONTACT_KEY)
        whenever(cacheStore.update(any())).doSuspendableAnswer {
            val transform = it.getArgument<(PrivatePaykitCacheData) -> PrivatePaykitCacheData>(0)
            cacheData.update(transform)
            if (holdUpdate) {
                holdUpdate = false
                updateStarted.complete(Unit)
                resumeUpdate.await()
            }
        }
        val enabling = async { sut.enableSharingAndPrepareSavedContacts({ contacts }) { true } }
        updateStarted.await()
        contacts = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        resumeUpdate.complete(Unit)
        enabling.await().getOrThrow()
        sut.retryPendingEndpointRemoval(contacts).getOrThrow()
        runCurrent()
        sut.awaitContactPreparation()

        assertFalse(cacheData.value.cleanupPending)
        verify(paykitSdkService, never()).clearPrivatePaymentLists(any(), anyOrNull())
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
        verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY)
        sut.closeAndClear()
    }

    @Test
    fun `handleOnchainActivity skips SDK access when publication is locally unnecessary`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        clearInvocations(paykitSdkService, pubkyService)

        for (unavailable in listOf("unused address", "background", "wallet", "receive")) {
            whenever(addressReservationRepo.contactsWithUsedReservedAddresses())
                .thenReturn(if (unavailable == "unused address") emptyList() else listOf(CONTACT_KEY))
            App.currentActivity = if (unavailable == "background") {
                null
            } else {
                CurrentActivity().also { it.onActivityStarted(mock<Activity>()) }
            }
            whenever(walletRepo.walletExists()).thenReturn(unavailable != "wallet")
            lightningState.value = LightningState(
                nodeLifecycleState = if (unavailable == "receive") {
                    NodeLifecycleState.Stopped
                } else {
                    NodeLifecycleState.Running
                },
            )
            // Neither the node nor savings: one of them is enough to go on
            onchainReadiness.update { it.copy(scanOwed = unavailable == "receive") }

            sut.handleOnchainActivity().getOrThrow()
        }

        verify(paykitSdkService, never()).hasPrivatePaymentAccess()
        verify(paykitSdkService, never()).identityStatus()
        verify(pubkyService, never()).currentPublicKey()
    }

    @Test
    fun `hasPrivatePaymentAccess uses one SDK identity check`() = test {
        assertTrue(sut.hasPrivatePaymentAccess())

        verify(paykitSdkService).hasPrivatePaymentAccess()
        verify(pubkyService, never()).currentPublicKey()
    }

    @Test
    fun `private publication refreshes Bitcoin during USDT failure and retries USDT`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = true,
            usdtPreference = UsdtPreference.ENABLED,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        sut.setContactPreparationActive(false)
        UsdtEndpointTestWallet(testDispatcher).use { wallet ->
            whenever(usdtRepo.paymentEndpoint()).doSuspendableAnswer { wallet.repo.paymentEndpoint() }
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
            wallet.available = true
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
            wallet.derivationAvailable = false
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()

            wallet.passphrase = "other wallet"
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
            wallet.derivationAvailable = true
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
            settingsData.value = settingsData.value.copy(publicPaykitUsdtEnabled = false)
            wallet.available = false
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
            val updates = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
            verify(paykitSdkService, times(6)).syncPrivatePaymentListsWithReservations(updates.capture(), eq(false))
            val reservations = updates.allValues.map { it.single().reservations }
            assertEquals(
                listOf(
                    null,
                    UsdtEndpointTestWallet.ADDRESS,
                    UsdtEndpointTestWallet.ADDRESS,
                    null,
                    UsdtEndpointTestWallet.OTHER_ADDRESS,
                    null,
                ),
                reservations.map { list ->
                    list.firstOrNull { it.identifier == MethodId.UsdtArbitrum.rawValue }
                        ?.payload?.let(PaykitUsdt::address)
                },
            )
            assertTrue(reservations.all { list -> list.any { it.identifier == MethodId.P2wpkh.rawValue } })
        }
        settingsData.value = settingsData.value.copy(publicPaykitUsdtEnabled = true)
        whenever(usdtRepo.paymentEndpoint()).thenReturn(Result.failure(CancellationException()))
        assertFailsWith<CancellationException> {
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)
        }
    }

    @Test
    fun `private expired Lightning invoice renews while USDT preparation fails`() = test {
        sut.setContactPreparationActive(false)
        preparePrivateLightningContact()
        settingsData.value = settingsData.value.copy(
            publicPaykitUsdtEnabled = true, usdtPreference = UsdtPreference.ENABLED,
        )
        whenever(usdtRepo.paymentEndpoint()).thenReturn(Result.failure(AppError("USDT unavailable")))
        whenever(coreService.decode(PRIVATE_BOLT11)).thenReturn(
            Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9)).copy(isExpired = true))
        )
        val renewed = "lnbcrt1renewed"
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.success(renewed))
        whenever(coreService.decode(renewed))
            .thenReturn(Scanner.Lightning(lightningInvoice(renewed, byteArrayOf(8, 8, 8))))
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
        val updates = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verify(paykitSdkService, times(2)).syncPrivatePaymentListsWithReservations(updates.capture(), eq(false))
        val reservation = updates.secondValue.single().reservations.single()
        assertEquals(MethodId.Bolt11.rawValue, reservation.identifier)
        assertEquals(PublicPaykitRepo.serializePayload(renewed), reservation.payload)
        verify(lightningRepo, times(2)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
    }

    @Test
    fun `prepareSavedContacts publishes private reservations through SDK`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))

        sut.setContactPreparationActive(false)
        val result = sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        val captor = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verifyBlocking(paykitSdkService) { syncPrivatePaymentListsWithReservations(captor.capture(), eq(false)) }

        val update = captor.firstValue.single()
        val reservation = update.reservations.single()
        assertEquals(CONTACT_KEY, update.counterparty)
        assertEquals(MethodId.P2wpkh.rawValue, reservation.identifier)
        assertEquals(PublicPaykitRepo.serializePayload(PRIVATE_ADDRESS), reservation.payload)
        assertTrue(
            reservation.reservationId.startsWith(
                "$CONTACT_KEY:${MethodId.P2wpkh.rawValue}:",
            ),
        )
        assertTrue(reservation.reservationId.length <= 128)
        assertEquals("private_paykit", reservation.attribution["type"])
        assertEquals(CONTACT_KEY, reservation.attribution["counterparty"])
        assertEquals(
            true,
            cacheData.value.contacts.getValue(CONTACT_KEY).hasPublishedPrivatePaymentList,
        )
        verify(paykitSdkService, never()).ensureLinkWithPeer(CONTACT_KEY)
        verify(paykitSdkService, never()).processPendingPrivateMessages()
        verify(paykitSdkService, never()).receivePrivateMessagesFromLinkedPeers()
        verify(paykitSdkService).identityStatus()
        verify(paykitSdkService).hasPrivatePaymentAccess()
        verify(pubkyService, times(2)).currentPublicKey()

        clearInvocations(paykitSdkService, pubkyService)
        whenever(paykitSdkService.identityStatus()).thenReturn(null)

        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()

        verify(paykitSdkService).identityStatus()
        verify(paykitSdkService, times(2)).hasPrivatePaymentAccess()
        verify(pubkyService, times(3)).currentPublicKey()
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(any(), eq(false))
    }

    @Test
    fun `hasPrivatePaymentAccess propagates SDK errors and cancellation`() = test {
        val failures = listOf(AppError("Paykit unavailable"), CancellationException("Cancelled"))
        var failure: Throwable = failures.first()
        whenever(paykitSdkService.hasPrivatePaymentAccess()).thenAnswer { throw failure }
        for (nextFailure in failures) {
            failure = nextFailure
            assertEquals(failure, assertFailsWith<Throwable> { sut.hasPrivatePaymentAccess() })
        }
    }

    @Test
    fun `prepareSavedContacts propagates identity errors and cancellation`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        val failures = listOf(AppError("Identity unavailable"), CancellationException("Cancelled"))
        var failure: Throwable = failures.first()
        whenever(paykitSdkService.identityStatus()).thenAnswer { throw failure }
        for (nextFailure in failures) {
            failure = nextFailure

            if (failure is CancellationException) {
                assertFailsWith<CancellationException> { sut.prepareSavedContacts(listOf(CONTACT_KEY)) }
            } else {
                assertEquals(failure, sut.prepareSavedContacts(listOf(CONTACT_KEY)).exceptionOrNull())
            }
        }
        verify(addressReservationRepo, never()).currentOrRotatedAddress(any())
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
    }

    @Test
    fun `publication checks identity capability and settings after identity lookup`() = test {
        for (unavailable in listOf("identity", "capability", "sharing", "cleanup")) {
            settingsData.value = SettingsData(
                sharesPrivatePaykitEndpoints = true,
                publicPaykitLightningEnabled = false,
                publicPaykitUsdtEnabled = false,
            )
            cacheData.value = PrivatePaykitCacheData()
            val status = CompletableDeferred<IdentityStatus>()
            whenever(paykitSdkService.identityStatus()) doSuspendableAnswer { status.await() }
            val publication = async {
                sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)
            }
            runCurrent()
            assertFalse(publication.isCompleted)
            if (unavailable == "sharing") {
                settingsData.value = settingsData.value.copy(sharesPrivatePaykitEndpoints = false)
            }
            if (unavailable == "cleanup") cacheData.value = cacheData.value.copy(cleanupPending = true)
            status.complete(
                IdentityStatus(
                    if (unavailable == "identity") OTHER_CONTACT_KEY else OWN_KEY,
                    if (unavailable == "capability") {
                        PubkyIdentityCapability.PUBLIC_ONLY
                    } else {
                        PubkyIdentityCapability.PRIVATE_LINK_CAPABLE
                    },
                ),
            )

            assertIs<PrivatePaykitError.PrivateUnavailable>(publication.await().exceptionOrNull())
        }
        verify(addressReservationRepo, never()).currentOrRotatedAddress(any())
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
    }

    @Test
    fun `publication rechecks identity after wallet reservation`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        val address = CompletableDeferred<String>()
        whenever(addressReservationRepo.currentOrRotatedAddress(CONTACT_KEY)) doSuspendableAnswer {
            Result.success(address.await())
        }
        val publication = async {
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)
        }
        runCurrent()
        assertFalse(publication.isCompleted)
        verify(paykitSdkService).identityStatus()
        whenever(pubkyService.currentPublicKey()).thenReturn(OTHER_CONTACT_KEY)
        address.complete(PRIVATE_ADDRESS)

        assertIs<PrivatePaykitError.PrivateUnavailable>(publication.await().exceptionOrNull())
        verify(pubkyService, times(2)).currentPublicKey()
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
    }

    @Test
    fun `prepareSavedContacts links contacts when endpoint sharing is disabled`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        whenever { paykitSdkService.contactRecord(CONTACT_KEY) }
            .thenReturn(contactRecord(CONTACT_KEY))
        val result = sut.prepareSavedContacts(listOf(CONTACT_KEY))

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        verifyBlocking(paykitSdkService) { ensureLinkWithPeer(CONTACT_KEY) }
        verifyBlocking(paykitSdkService, never()) { syncPrivatePaymentListsWithReservations(any(), any()) }
        verify(addressReservationRepo, never()).currentOrRotatedAddress(any())
    }

    @Test
    fun `publication failure retains pending link retries`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = true)
        var linkPrepared = false
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).thenAnswer {
            linkPrepared = true
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKING, 1uL, null)
        }
        whenever(paykitSdkService.identityStatus()).doSuspendableAnswer {
            if (linkPrepared) throw PaykitException.Transport("offline", "Unavailable homeserver")
            IdentityStatus(OWN_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE)
        }

        try {
            assertTrue(sut.prepareSavedContacts(listOf(CONTACT_KEY)).isFailure)
            advanceTimeBy(1_000)
            runCurrent()
            linkPrepared = false
            advanceTimeBy(3_000)
            runCurrent()
            verify(paykitSdkService, times(2)).ensureLinkWithPeer(CONTACT_KEY)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `explicit publication retries queue failures after its priority window expires`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        val completion = CompletableDeferred<Unit>()
        var publications = 0
        var deliveryPending = false
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenAnswer {
            if (deliveryPending) listOf(CONTACT_KEY) else emptyList()
        }
        whenever(paykitSdkService.processOutboundPrivateMessages(CONTACT_KEY)).thenAnswer {
            deliveryPending = false
            mock<OutboundPrivateSendReport>()
        }
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any())).doSuspendableAnswer {
            when (++publications) {
                1 -> {
                    completion.await()
                    throw PaykitException.Transport("offline", "Unavailable homeserver")
                }
                2 -> privateListDeliveryReport(failedToQueue = listOf(privateListSyncChange(CONTACT_KEY)))
                else -> {
                    deliveryPending = true
                    privateListDeliveryReport(queuedCounterparties = listOf(CONTACT_KEY))
                }
            }
        }

        try {
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            assertEquals(1, publications)
            advanceTimeBy(30_000)
            completion.complete(Unit)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(2, publications)
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(3, publications)
            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(3, publications)
            assertFalse(deliveryPending)
            verify(paykitSdkService).processOutboundPrivateMessages(CONTACT_KEY)
        } finally {
            completion.complete(Unit)
            sut.closeAndClear()
        }
    }

    @Test
    fun `cached identity schedules without SDK reads and validates before linking`() = test {
        val identity = CompletableDeferred<IdentityStatus>()
        whenever(paykitSdkService.identityStatus()).doSuspendableAnswer { identity.await() }
        whenever(pubkyService.currentPublicKey()).doSuspendableAnswer { awaitCancellation() }

        try {
            val scheduled = async {
                sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY), OWN_KEY) { true }
            }
            runCurrent()
            assertTrue(scheduled.isCompleted)
            scheduled.await().getOrThrow()
            verify(pubkyService, never()).currentPublicKey()
            verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())

            identity.complete(IdentityStatus(OTHER_CONTACT_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
            runCurrent()
            advanceTimeBy(120_000)
            runCurrent()
            verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
            verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `contact refresh checks sign in after loading cleanup state`() = test {
        val cleanup = CompletableDeferred<Unit>()
        var isCurrent = true
        whenever(cacheStore.data).thenReturn(
            flow {
                cleanup.await()
                emit(PrivatePaykitCacheData())
            },
        )

        try {
            val scheduled = async {
                sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY), OWN_KEY) { isCurrent }
            }
            runCurrent()
            assertFalse(scheduled.isCompleted)
            isCurrent = false
            cleanup.complete(Unit)
            assertTrue(scheduled.await().isSuccess)
            advanceTimeBy(120_000)
            runCurrent()
            verifyNoInteractions(paykitSdkService, pubkyService)
        } finally {
            cleanup.complete(Unit)
            sut.closeAndClear()
        }
    }

    @Test
    fun `unavailable peer retires explicit publication until refreshed`() = test {
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.NOT_LINKED)))
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(listOf(OTHER_CONTACT_KEY))
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY))
            .thenAnswer { throw PaykitException.NotFound("not_found", "No App Registry") }

        for (sharingEnabled in listOf(true, false)) {
            settingsData.value = SettingsData(
                sharesPrivatePaykitEndpoints = sharingEnabled,
                publicPaykitLightningEnabled = false,
            )
            clearInvocations(paykitSdkService)
            try {
                sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
                runCurrent()
                advanceTimeBy(1_000)
                runCurrent()
                verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
                verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
                clearInvocations(paykitSdkService)

                advanceTimeBy(600_000)
                runCurrent()
                verifyNoInteractions(paykitSdkService)

                sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
                runCurrent()
                verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
            } finally {
                sut.closeAndClear()
            }
        }
    }

    @Test
    fun `unavailable peer retains queued delivery until drained`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.NOT_LINKED)))
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY))
            .thenAnswer { throw PaykitException.NotFound("not_found", "No App Registry") }
        var deliveryPending = true
        var deliveries = 0
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenAnswer {
            if (deliveryPending) listOf(CONTACT_KEY) else emptyList()
        }
        whenever(paykitSdkService.processOutboundPrivateMessages(CONTACT_KEY)).thenAnswer {
            if (++deliveries == 1) throw PaykitException.Transport("offline", "Unavailable homeserver")
            deliveryPending = false
            mock<OutboundPrivateSendReport>()
        }

        try {
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(1, deliveries)
            assertTrue(deliveryPending)

            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(2, deliveries)
            assertFalse(deliveryPending)
            clearInvocations(paykitSdkService)
            advanceTimeBy(600_000)
            runCurrent()
            verifyNoInteractions(paykitSdkService)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `unavailable peer that links during queued delivery retries failed intake`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        var peerState = LinkedPeerState.NOT_LINKED
        whenever(paykitSdkService.linkedPeers()).thenAnswer { listOf(linkedPeer(CONTACT_KEY, peerState)) }
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY))
            .thenAnswer { throw PaykitException.NotFound("not_found", "No App Registry") }
        var deliveryPending = true
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenAnswer {
            if (deliveryPending) listOf(CONTACT_KEY) else emptyList()
        }
        whenever(paykitSdkService.processOutboundPrivateMessages(CONTACT_KEY)).thenAnswer {
            if (peerState != LinkedPeerState.LINKED) {
                throw PaykitException.Transport("offline", "Unavailable homeserver")
            }
            deliveryPending = false
            mock<OutboundPrivateSendReport>()
        }
        whenever(paykitSdkService.receivePrivateMessages(CONTACT_KEY))
            .thenAnswer { throw PaykitException.Transport("offline", "Unavailable homeserver") }
            .thenReturn(mock())

        try {
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertTrue(deliveryPending)
            verify(paykitSdkService).processOutboundPrivateMessages(CONTACT_KEY, Priority.Interactive)

            peerState = LinkedPeerState.LINKED
            advanceTimeBy(3_000)
            runCurrent()
            assertFalse(deliveryPending)
            verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY, Priority.Interactive)
            verifyNoInteractions(paymentRequestRepo)

            advanceTimeBy(8_000)
            runCurrent()
            verify(paykitSdkService, times(2)).receivePrivateMessages(CONTACT_KEY, Priority.Interactive)
            verify(paymentRequestRepo).refreshEligibleTarget(CONTACT_KEY)
            clearInvocations(paykitSdkService, paymentRequestRepo)
            advanceTimeBy(600_000)
            runCurrent()
            verifyNoInteractions(paykitSdkService, paymentRequestRepo)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `unavailable peer that links after identity check failure retries failed intake`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        var peerState = LinkedPeerState.NOT_LINKED
        var failIdentityCheck = false
        whenever(paykitSdkService.linkedPeers()).thenAnswer { listOf(linkedPeer(CONTACT_KEY, peerState)) }
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).thenAnswer {
            failIdentityCheck = true
            throw PaykitException.NotFound("not_found", "No App Registry")
        }
        whenever(paykitSdkService.identityStatus()).thenAnswer {
            if (failIdentityCheck) throw PaykitException.Transport("offline", "Unavailable identity")
            IdentityStatus(OWN_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE)
        }
        whenever(paykitSdkService.receivePrivateMessages(CONTACT_KEY))
            .thenAnswer { throw PaykitException.Transport("offline", "Unavailable homeserver") }
            .thenReturn(mock())

        try {
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            assertTrue(failIdentityCheck)
            verifyNoInteractions(paymentRequestRepo)

            failIdentityCheck = false
            peerState = LinkedPeerState.LINKED
            advanceTimeBy(1_000)
            runCurrent()
            verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY, Priority.Interactive)
            verifyNoInteractions(paymentRequestRepo)

            advanceTimeBy(3_000)
            runCurrent()
            verify(paykitSdkService, times(2)).receivePrivateMessages(CONTACT_KEY, Priority.Interactive)
            verify(paymentRequestRepo).refreshEligibleTarget(CONTACT_KEY)
            verify(paykitSdkService, never()).processOutboundPrivateMessages(any(), any())
            clearInvocations(paykitSdkService, paymentRequestRepo)
            advanceTimeBy(600_000)
            runCurrent()
            verifyNoInteractions(paykitSdkService, paymentRequestRepo)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `blocked peer retires an unpublished explicit retry`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.BLOCKED)))

        try {
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
            clearInvocations(paykitSdkService)
            advanceTimeBy(120_000)
            runCurrent()
            verify(paykitSdkService, never()).identityStatus(any())
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `repeated refreshes preserve pending link retry backoff`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        advanceTimeBy(1_000)
        runCurrent()
        clearInvocations(paykitSdkService)

        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        advanceTimeBy(2_000)
        runCurrent()
        verify(paykitSdkService, never()).ensureLinkWithPeer(CONTACT_KEY)
        advanceTimeBy(1_000)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
        sut.closeAndClear()
    }

    @Test
    fun `due peers share scheduling reads and recheck state after each advance`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        val keys = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        val states = keys.associateWith { LinkedPeerState.LINKING }.toMutableMap()
        val pending = mutableSetOf<String>()
        whenever(paykitSdkService.linkedPeers()).thenAnswer { states.map { linkedPeer(it.key, it.value) } }
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenAnswer { pending.toList() }
        doSuspendableAnswer {
            PrivateMessageSchedulingSnapshot(states.map { linkedPeer(it.key, it.value) }, pending.toList())
        }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(any())
        sut.prepareSavedContacts(keys).getOrThrow()
        clearInvocations(paykitSdkService)
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).thenAnswer {
            states[CONTACT_KEY] = LinkedPeerState.LINKED
            pending += CONTACT_KEY
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKED, 1uL, null)
        }
        whenever(paykitSdkService.processOutboundPrivateMessages(CONTACT_KEY)).thenAnswer {
            pending -= CONTACT_KEY
            mock<OutboundPrivateSendReport>()
        }

        try {
            advanceTimeBy(1_000)
            runCurrent()
            verify(paykitSdkService, times(2)).privateMessageSchedulingSnapshot(Priority.Background)
            verify(paykitSdkService, times(4)).linkedPeers(Priority.Background)
            verify(paykitSdkService, times(2)).pendingOutboundPrivateCounterparties(Priority.Background)
            verify(paykitSdkService).processOutboundPrivateMessages(CONTACT_KEY, Priority.Background)
            verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY, Priority.Background)
            verify(paykitSdkService, never()).receivePrivateMessages(OTHER_CONTACT_KEY, Priority.Background)

            clearInvocations(paykitSdkService)
            advanceTimeBy(3_000)
            runCurrent()
            verify(paykitSdkService, never()).ensureLinkWithPeer(eq(CONTACT_KEY), any(), any())
            verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY, priority = Priority.Background)
            states[OTHER_CONTACT_KEY] = LinkedPeerState.BLOCKED
            advanceTimeBy(8_000)
            runCurrent()
            clearInvocations(paykitSdkService)
            advanceTimeBy(120_000)
            runCurrent()
            verifyNoInteractions(paykitSdkService)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `failed scheduling snapshot retains retry intent until a fresh read succeeds`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        doSuspendableAnswer {
            throw IllegalStateException("Scheduling unavailable")
        }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(any())
        try {
            advanceTimeBy(1_000)
            runCurrent()
            clearInvocations(paykitSdkService)
            doSuspendableAnswer {
                throw PaykitPaymentRequestError.OperationInProgress
            }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(any())
            advanceTimeBy(3_000)
            runCurrent()
            verify(paykitSdkService, atLeast(1)).privateMessageSchedulingSnapshot(Priority.Background)
            verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
            verify(paykitSdkService, never()).receivePrivateMessages(any(), any())
            verify(paykitSdkService, never()).processOutboundPrivateMessages(any(), any())
            doSuspendableAnswer {
                PrivateMessageSchedulingSnapshot(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)), emptyList())
            }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(any())
            advanceTimeBy(8_000)
            runCurrent()
            clearInvocations(paykitSdkService)
            advanceTimeBy(120_000)
            runCurrent()
            verifyNoInteractions(paykitSdkService)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `shared scheduling reads retain each due peers foreground priority`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        val keys = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        whenever(paykitSdkService.linkedPeers()).thenReturn(keys.map { linkedPeer(it, LinkedPeerState.LINKING) })
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        sut.refreshSavedContactEndpoints(OTHER_CONTACT_KEY, keys).getOrThrow()
        runCurrent()
        clearInvocations(paykitSdkService)

        try {
            advanceTimeBy(1_000)
            runCurrent()
            verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Background)
            verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY, priority = Priority.Interactive)
            verify(paykitSdkService, times(3)).linkedPeers(Priority.Background)
            verify(paykitSdkService, times(3)).linkedPeers(Priority.Interactive)
            verify(paykitSdkService, never()).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Interactive)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `shared scheduling reads discard invalidated work and pause until foreground`() = test {
        val keys = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        for (invalidation in listOf("background", "identity", "deletion")) {
            settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
            doSuspendableAnswer {
                val priority = it.getArgument<Priority>(0)
                PrivateMessageSchedulingSnapshot(
                    paykitSdkService.linkedPeers(priority),
                    paykitSdkService.pendingOutboundPrivateCounterparties(priority),
                )
            }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(any())
            whenever(paykitSdkService.linkedPeers(any())).doSuspendableAnswer { paykitSdkService.linkedPeers() }
            whenever(paykitSdkService.linkedPeers()).thenReturn(keys.map { linkedPeer(it, LinkedPeerState.LINKING) })
            sut.prepareSavedContacts(keys).getOrThrow()
            val completion = CompletableDeferred<Unit>()
            doSuspendableAnswer {
                withContext(NonCancellable) { completion.await() }
                PrivateMessageSchedulingSnapshot(keys.map { linkedPeer(it, LinkedPeerState.LINKING) }, emptyList())
            }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(Priority.Background)
            clearInvocations(paykitSdkService)

            try {
                advanceTimeBy(1_000)
                runCurrent()
                verify(paykitSdkService).privateMessageSchedulingSnapshot(Priority.Background)
                when (invalidation) {
                    "background" -> sut.setContactPreparationActive(false)
                    "identity" -> whenever(paykitSdkService.identityStatus()).thenReturn(
                        IdentityStatus(OTHER_CONTACT_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE),
                    )
                    "deletion" -> beginProfileDeletion()
                }
                completion.complete(Unit)
                runCurrent()
                verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
                verify(paykitSdkService, never()).processOutboundPrivateMessages(any(), any())
                verify(paykitSdkService, never()).receivePrivateMessages(any(), any())
                verifyNoInteractions(paymentRequestRepo)
                if (invalidation == "background") {
                    verify(paykitSdkService, never()).pendingOutboundPrivateCounterparties(any())
                    sut.setContactPreparationActive(true)
                    runCurrent()
                    keys.forEach { verify(paykitSdkService).ensureLinkWithPeer(it, priority = Priority.Background) }
                }
            } finally {
                completion.complete(Unit)
                sut.closeAndClear()
                endProfileDeletion()
                whenever(paykitSdkService.identityStatus()).thenReturn(
                    IdentityStatus(OWN_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE),
                )
            }
        }
    }

    @Test
    fun `removing one waiter preserves shared scheduling reads for other due peers`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        val keys = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        whenever(paykitSdkService.linkedPeers()).thenReturn(keys.map { linkedPeer(it, LinkedPeerState.LINKING) })
        sut.prepareSavedContacts(keys).getOrThrow()
        whenever(paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY))).thenReturn(privateListDeliveryReport())
        val completion = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            completion.await()
            PrivateMessageSchedulingSnapshot(keys.map { linkedPeer(it, LinkedPeerState.LINKING) }, emptyList())
        }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(Priority.Background)
        try {
            advanceTimeBy(1_000)
            runCurrent()
            val removal = async { sut.removeSavedContact(CONTACT_KEY) }
            runCurrent()
            clearInvocations(paykitSdkService)
            completion.complete(Unit)
            removal.await().getOrThrow()
            runCurrent()
            verify(paykitSdkService, never()).ensureLinkWithPeer(eq(CONTACT_KEY), any(), any())
            verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY, priority = Priority.Background)
        } finally {
            completion.complete(Unit)
            sut.closeAndClear()
        }
    }

    @Test
    fun `later due peer starts fresh scheduling reads without joining an earlier snapshot`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        val states = mutableMapOf(CONTACT_KEY to LinkedPeerState.LINKING, OTHER_CONTACT_KEY to LinkedPeerState.LINKING)
        whenever(paykitSdkService.linkedPeers()).thenAnswer { states.map { linkedPeer(it.key, it.value) } }
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        advanceTimeBy(500)
        sut.prepareSavedContacts(states.keys).getOrThrow()
        states[OTHER_CONTACT_KEY] = LinkedPeerState.LINKED
        val completion = CompletableDeferred<Unit>()
        var reads = 0
        doSuspendableAnswer {
            val snapshot = PrivateMessageSchedulingSnapshot(states.map { linkedPeer(it.key, it.value) }, emptyList())
            if (++reads == 1) completion.await()
            snapshot
        }.whenever(paykitSdkService).privateMessageSchedulingSnapshot(Priority.Background)
        clearInvocations(paykitSdkService)

        try {
            advanceTimeBy(500)
            runCurrent()
            verify(paykitSdkService).privateMessageSchedulingSnapshot(Priority.Background)
            states[OTHER_CONTACT_KEY] = LinkedPeerState.LINKING
            advanceTimeBy(500)
            runCurrent()
            verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY, priority = Priority.Background)
            verify(paykitSdkService, never()).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Background)
            completion.complete(Unit)
            runCurrent()
            verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Background)
        } finally {
            completion.complete(Unit)
            sut.closeAndClear()
        }
    }

    @Test
    fun `new peer retries independently of a peer at maximum backoff`() = test {
        whenever(paykitSdkService.linkedPeers()).thenReturn(
            listOf(CONTACT_KEY, OTHER_CONTACT_KEY).map { linkedPeer(it, LinkedPeerState.LINKING) },
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        advanceTimeBy(167_000)
        runCurrent()
        clearInvocations(paykitSdkService)

        sut.prepareSavedContacts(listOf(CONTACT_KEY, OTHER_CONTACT_KEY)).getOrThrow()
        verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY)
        advanceTimeBy(1_000)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY, priority = Priority.Background)
        verify(paykitSdkService, never()).ensureLinkWithPeer(eq(CONTACT_KEY), any(), any())

        advanceTimeBy(89_000)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Background)
        sut.closeAndClear()
    }

    @Test
    fun `explicit peer wakes promptly and duplicate intent does not extend interactive retries`() = test {
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        whenever(paykitSdkService.linkedPeers()).thenReturn(
            listOf(CONTACT_KEY, OTHER_CONTACT_KEY).map { linkedPeer(it, LinkedPeerState.LINKING) },
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        advanceTimeBy(167_000)
        runCurrent()
        clearInvocations(paykitSdkService)

        sut.refreshSavedContactEndpoints(OTHER_CONTACT_KEY, listOf(CONTACT_KEY, OTHER_CONTACT_KEY)).getOrThrow()
        runCurrent()
        advanceTimeBy(12_000)
        runCurrent()
        sut.refreshSavedContactEndpoints(OTHER_CONTACT_KEY, listOf(CONTACT_KEY, OTHER_CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService, times(4)).ensureLinkWithPeer(OTHER_CONTACT_KEY, 1u, Priority.Interactive)
        verify(paykitSdkService, never()).ensureLinkWithPeer(eq(CONTACT_KEY), any(), any())

        advanceTimeBy(20_000)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY, 1u, Priority.Background)
        verify(paykitSdkService, times(4)).ensureLinkWithPeer(OTHER_CONTACT_KEY, 1u, Priority.Interactive)
        verify(paykitSdkService, never()).ensureLinkWithPeer(eq(CONTACT_KEY), any(), any())
        sut.closeAndClear()
    }

    @Test
    fun `waking an explicit peer does not cancel another admitted advance`() = test {
        val completion = CompletableDeferred<Unit>()
        var finished = false
        whenever(paykitSdkService.linkedPeers()).thenReturn(
            listOf(CONTACT_KEY, OTHER_CONTACT_KEY).map { linkedPeer(it, LinkedPeerState.LINKING) },
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).doSuspendableAnswer {
            completion.await()
            finished = true
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKING, 1uL, null)
        }
        advanceTimeBy(1_000)
        runCurrent()

        sut.refreshSavedContactEndpoints(OTHER_CONTACT_KEY, listOf(CONTACT_KEY, OTHER_CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY, 1u, Priority.Interactive)
        assertFalse(finished)
        completion.complete(Unit)
        runCurrent()
        assertTrue(finished)
        sut.closeAndClear()
    }

    @Test
    fun `explicit refresh joins admitted maintenance and refreshes only that linked target`() = test {
        val completion = CompletableDeferred<Unit>()
        var peerState = LinkedPeerState.LINKING
        whenever(paykitSdkService.linkedPeers()).thenAnswer { listOf(linkedPeer(CONTACT_KEY, peerState)) }
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).doSuspendableAnswer {
            completion.await()
            peerState = LinkedPeerState.LINKED
            LinkedPeerHandshakeReport(CONTACT_KEY, peerState, 1uL, null)
        }
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        repeat(2) { sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow() }
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)

        completion.complete(Unit)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
        verify(paymentRequestRepo).refreshEligibleTarget(CONTACT_KEY)
        verify(paymentRequestRepo, never()).refreshEligibleTargets(any(), any())
        verify(publicPaykitRepo, never()).beginPayment(any())
        advanceTimeBy(120_000)
        runCurrent()
        verify(paymentRequestRepo).refreshEligibleTarget(CONTACT_KEY)
        sut.closeAndClear()
    }

    @Test
    fun `explicit link retry resumes after invalid metadata is corrected`() = test {
        var peerState = LinkedPeerState.LINKING
        whenever(paykitSdkService.linkedPeers()).thenAnswer { listOf(linkedPeer(CONTACT_KEY, peerState)) }
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY))
            .thenAnswer { throw PaykitException.Protocol("link_observation_failed", "Invalid link metadata") }
            .thenAnswer {
                peerState = LinkedPeerState.LINKED
                LinkedPeerHandshakeReport(CONTACT_KEY, peerState, 1uL, null)
            }

        try {
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            verifyNoInteractions(paymentRequestRepo)
            verify(paykitSdkService, never()).receivePrivateMessages(any(), any())

            advanceTimeBy(1_000)
            runCurrent()

            verify(paykitSdkService, times(2)).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Interactive)
            verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY, Priority.Interactive)
            verify(paymentRequestRepo).refreshEligibleTarget(CONTACT_KEY)
            verify(publicPaykitRepo, never()).beginPayment(any())
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `explicit linked readiness retries transient intake failure without pending outbound`() = test {
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        whenever(paykitSdkService.receivePrivateMessages(CONTACT_KEY))
            .thenAnswer { throw PaykitException.Transport("offline", "Unavailable homeserver") }
            .thenReturn(mock())

        try {
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            verifyNoInteractions(paymentRequestRepo)
            advanceTimeBy(1_000)
            runCurrent()

            verify(paykitSdkService, times(2)).receivePrivateMessages(CONTACT_KEY, Priority.Interactive)
            verify(paymentRequestRepo).refreshEligibleTarget(CONTACT_KEY)
            advanceTimeBy(120_000)
            runCurrent()
            verify(paymentRequestRepo).refreshEligibleTarget(CONTACT_KEY)
            verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `explicit readiness retries failed or incomplete discovery only within active window`() = test {
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        whenever(paymentRequestRepo.refreshEligibleTarget(CONTACT_KEY)).thenReturn(
            Result.failure(AppError("Discovery unavailable")),
            Result.success(PaykitPaymentRequestTargetCheck(null, isComplete = false)),
            Result.success(PaykitPaymentRequestTargetCheck(null, isComplete = true)),
        )

        try {
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            verify(paymentRequestRepo, times(2)).refreshEligibleTarget(CONTACT_KEY)
            advanceTimeBy(3_000)
            runCurrent()
            verify(paymentRequestRepo, times(3)).refreshEligibleTarget(CONTACT_KEY)
            advanceTimeBy(120_000)
            runCurrent()
            verify(paymentRequestRepo, times(3)).refreshEligibleTarget(CONTACT_KEY)

            clearInvocations(paymentRequestRepo)
            whenever(paymentRequestRepo.refreshEligibleTarget(CONTACT_KEY))
                .thenReturn(Result.failure(AppError("Discovery unavailable")))
            sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            advanceTimeBy(120_000)
            runCurrent()
            verify(paymentRequestRepo, times(4)).refreshEligibleTarget(CONTACT_KEY)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `explicit admitted write finishes in background and resumes at ordinary priority after expiry`() = test {
        whenever(clock.now()).thenAnswer {
            Instant.fromEpochSeconds(NOW_SECONDS) + testDispatcher.scheduler.currentTime.milliseconds
        }
        val completion = CompletableDeferred<Unit>()
        var peerState = LinkedPeerState.LINKING
        var finished = false
        whenever(paykitSdkService.linkedPeers()).thenAnswer { listOf(linkedPeer(CONTACT_KEY, peerState)) }
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).doSuspendableAnswer {
            withContext(NonCancellable) { completion.await() }
            finished = true
            peerState = LinkedPeerState.LINKED
            LinkedPeerHandshakeReport(CONTACT_KEY, peerState, 1uL, null)
        }
        sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, 1u, Priority.Interactive)
        sut.setContactPreparationActive(false)
        clearInvocations(paykitSdkService)
        completion.complete(Unit)
        runCurrent()
        assertTrue(finished)
        advanceTimeBy(30_000)
        runCurrent()
        verify(paykitSdkService, never()).pendingOutboundPrivateCounterparties(any())
        verifyNoInteractions(paymentRequestRepo)

        sut.setContactPreparationActive(true)
        runCurrent()
        verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY, Priority.Background)
        verify(paykitSdkService, never()).receivePrivateMessages(CONTACT_KEY, Priority.Interactive)
        verifyNoInteractions(paymentRequestRepo)
        sut.closeAndClear()
    }

    @Test
    fun `backgrounding queued retry publication does not block explicit publication`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        val completion = CompletableDeferred<Unit>()
        var firstLookup = true
        whenever(paykitSdkService.identityStatus()).doSuspendableAnswer {
            if (firstLookup) {
                firstLookup = false
                completion.await()
            }
            IdentityStatus(OWN_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE)
        }
        val initialPublication = async { sut.prepareSavedContacts(listOf(CONTACT_KEY)) }
        runCurrent()
        assertFalse(initialPublication.isCompleted)
        sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()

        try {
            sut.setContactPreparationActive(false)
            completion.complete(Unit)
            runCurrent()
            initialPublication.await().getOrThrow()
            val explicitPublication = async {
                sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)
            }
            runCurrent()

            assertTrue(explicitPublication.isCompleted)
            explicitPublication.await().getOrThrow()
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `explicit retries discard a changed identity before another advance`() = test {
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        clearInvocations(paykitSdkService)
        whenever(paykitSdkService.identityStatus())
            .thenReturn(IdentityStatus(OTHER_CONTACT_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))

        advanceTimeBy(120_000)
        runCurrent()
        verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
        verify(paykitSdkService, never()).receivePrivateMessages(any(), any())
        verifyNoInteractions(paymentRequestRepo)
        sut.closeAndClear()
    }

    @Test
    fun `profile deletion invalidates an explicit admitted advance before followup work`() = test {
        val completion = CompletableDeferred<Unit>()
        var finished = false
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).doSuspendableAnswer {
            withContext(NonCancellable) {
                completion.await()
                finished = true
            }
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKED, 1uL, null)
        }
        sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        beginProfileDeletion()
        clearInvocations(paykitSdkService)
        completion.complete(Unit)
        advanceTimeBy(120_000)
        runCurrent()

        assertTrue(finished)
        verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
        verify(paykitSdkService, never()).receivePrivateMessages(any(), any())
        verify(paykitSdkService, never()).processOutboundPrivateMessages(any(), any())
        verifyNoInteractions(paymentRequestRepo)
        sut.closeAndClear()
    }

    @Test
    fun `queued automatic publication reads retain contacts when payment starts`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        for (read in listOf("capability", "identity")) {
            sut = createSut()
            val queued = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var paymentActive = false
            suspend fun awaitAdmission(priority: Priority) {
                queued.complete(Unit)
                release.await()
                if (paymentActive && priority == Priority.Background) {
                    throw PaykitPaymentRequestError.OperationInProgress
                }
            }
            doSuspendableAnswer {
                if (read == "capability") awaitAdmission(it.getArgument(0))
                paykitSdkService.hasPrivatePaymentAccess()
            }.whenever(paykitSdkService).hasPrivatePaymentAccess(any())
            doSuspendableAnswer {
                if (read == "identity") awaitAdmission(it.getArgument(0))
                paykitSdkService.identityStatus()
            }.whenever(paykitSdkService).identityStatus(any())
            clearInvocations(paykitSdkService, addressReservationRepo)

            sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            assertTrue(queued.isCompleted, read)
            paymentActive = true
            release.complete(Unit)
            runCurrent()

            verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any(), any())
            verify(addressReservationRepo, never()).currentOrRotatedAddress(any())
            assertEquals(0L, sut.backupStateVersion.value)
            assertFalse(cacheData.value.contacts[CONTACT_KEY]?.hasPublishedPrivatePaymentList == true)

            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
            verify(paykitSdkService).identityStatus(Priority.Ordered)
            verify(paykitSdkService).syncPrivatePaymentListsWithReservations(any(), eq(false), eq(false))

            paymentActive = false
            advanceTimeBy(1_000)
            runCurrent()
            verify(paykitSdkService).syncPrivatePaymentListsWithReservations(any(), eq(false), eq(true))
            assertTrue(cacheData.value.contacts.getValue(CONTACT_KEY).hasPublishedPrivatePaymentList)
            sut.closeAndClear()
        }
    }

    @Test
    fun `deferred automatic publication retains contacts and releases explicit publication`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        var automaticCalls = 0
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), eq(false), eq(true)))
            .doSuspendableAnswer {
                automaticCalls++
                if (automaticCalls == 1) throw PaykitPaymentRequestError.OperationInProgress
                privateListDeliveryReport(queuedCounterparties = listOf(CONTACT_KEY))
            }
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        assertEquals(1, automaticCalls)
        assertEquals(0L, sut.backupStateVersion.value)
        assertFalse(cacheData.value.contacts[CONTACT_KEY]?.hasPublishedPrivatePaymentList == true)

        sut.refreshSavedContactEndpoints(CONTACT_KEY, listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService, atLeast(1)).linkedPeers(Priority.Interactive)
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(any(), eq(false), eq(false))
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
        verify(paykitSdkService, times(2)).syncPrivatePaymentListsWithReservations(any(), eq(false), eq(false))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, automaticCalls)
        assertTrue(cacheData.value.contacts.getValue(CONTACT_KEY).hasPublishedPrivatePaymentList)
        sut.closeAndClear()
    }

    @Test
    fun `deferred preparation cannot resume after reset or profile deletion`() = test {
        for (close in listOf(false, true)) {
            sut = createSut()
            sut.setContactPreparationActive(true)
            var blocked = true
            doAnswer {
                if (blocked) throw PaykitPaymentRequestError.OperationInProgress
                Unit
            }.whenever(paykitSdkService).checkRefreshAdmission(Priority.Background)
            sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
            runCurrent()
            clearInvocations(paykitSdkService)
            if (close) sut.closeAndClear().getOrThrow() else sut.beginProfileDeletion()
            blocked = false
            advanceTimeBy(1_000)
            runCurrent()
            verify(paykitSdkService, never()).linkedPeers(any())
            verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any(), any())
            sut.closeAndClear()
        }
    }

    @Test
    fun `scheduled preparation waits for foreground and retains selected contacts`() = test {
        sut.setContactPreparationActive(false)
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService, never()).linkedPeers(any())
        verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())

        sut.setContactPreparationActive(true)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Background)
        sut.closeAndClear()
    }

    @Test
    fun `backgrounding finishes active preparation before pausing the next peer`() = test {
        val completion = CompletableDeferred<Unit>()
        var finished = false
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).doSuspendableAnswer {
            completion.await()
            finished = true
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKED, 1uL, null)
        }
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY, OTHER_CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Background)

        sut.setContactPreparationActive(false)
        completion.complete(Unit)
        runCurrent()
        assertTrue(finished)
        verify(paykitSdkService, never()).ensureLinkWithPeer(eq(OTHER_CONTACT_KEY), any(), any())

        sut.setContactPreparationActive(true)
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(OTHER_CONTACT_KEY, priority = Priority.Background)
        sut.closeAndClear()
    }

    @Test
    fun `transport recovery waits for foreground and preserves background priority`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(paykitSdkService.linkedPeers(any())).thenReturn(emptyList())
        val completion = CompletableDeferred<Unit>()
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).doSuspendableAnswer {
            completion.await()
            throw PaykitException.Transport("offline", "Unavailable homeserver")
        }
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Background)
        clearInvocations(paykitSdkService)

        sut.setContactPreparationActive(false)
        completion.complete(Unit)
        runCurrent()
        verify(paykitSdkService, never()).linkedPeers()
        verify(paykitSdkService, never()).linkedPeers(any())

        sut.setContactPreparationActive(true)
        runCurrent()
        verify(paykitSdkService).linkedPeers(Priority.Background)
        verify(paykitSdkService, never()).linkedPeers(Priority.Ordered)
        sut.closeAndClear()
    }

    @Test
    fun `profile deletion invalidates paused transport recovery`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(paykitSdkService.linkedPeers(any())).thenReturn(emptyList())
        val completion = CompletableDeferred<Unit>()
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).doSuspendableAnswer {
            completion.await()
            throw PaykitException.Transport("offline", "Unavailable homeserver")
        }
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        sut.setContactPreparationActive(false)
        completion.complete(Unit)
        runCurrent()
        beginProfileDeletion()
        clearInvocations(paykitSdkService)

        sut.setContactPreparationActive(true)
        runCurrent()
        verify(paykitSdkService, never()).linkedPeers()
        verify(paykitSdkService, never()).linkedPeers(any())
        sut.closeAndClear()
    }

    @Test
    fun `pending retries pause in background and resume with background transport priority`() = test {
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        sut.setContactPreparationActive(false)
        clearInvocations(paykitSdkService)
        advanceTimeBy(120_000)
        runCurrent()
        verify(paykitSdkService, never()).linkedPeers(any())

        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(listOf(CONTACT_KEY))
        sut.setContactPreparationActive(true)
        runCurrent()
        verify(paykitSdkService).processOutboundPrivateMessages(CONTACT_KEY, Priority.Background)
        verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY, Priority.Background)
        sut.closeAndClear()
    }

    @Test
    fun `profile deletion invalidates paused preparation and retries`() = test {
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        sut.setContactPreparationActive(false)
        sut.scheduleSavedContactPreparation(listOf(OTHER_CONTACT_KEY)).getOrThrow()
        advanceTimeBy(2_000)
        runCurrent()
        beginProfileDeletion()
        clearInvocations(paykitSdkService)

        sut.setContactPreparationActive(true)
        advanceTimeBy(120_000)
        runCurrent()
        verify(paykitSdkService, never()).linkedPeers(any())
        verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
        sut.closeAndClear()
    }

    @Test
    fun `private retries stop after linking and delivering pending messages`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()

        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(listOf(CONTACT_KEY))
        clearInvocations(paykitSdkService)
        advanceTimeBy(2_000)
        runCurrent()
        verify(paykitSdkService, atLeast(1)).processOutboundPrivateMessages(CONTACT_KEY)

        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(emptyList())
        advanceTimeBy(2_000)
        runCurrent()
        clearInvocations(paykitSdkService)
        advanceTimeBy(120_000)
        runCurrent()
        verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
        verify(paykitSdkService, never()).receivePrivateMessages(any())
        verify(paykitSdkService, never()).receivePrivateMessagesFromLinkedPeers()
        sut.closeAndClear()
    }

    @Test
    fun `endpoint cleanup cancels pending link retries before local state is cleared`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()

        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        assertTrue(sut.removePublishedEndpointsForCleanup("test").isSuccess)
        clearInvocations(pubkyService, paykitSdkService)
        advanceTimeBy(30_000)
        runCurrent()

        verify(paykitSdkService, never()).ensureLinkWithPeer(CONTACT_KEY)
        verifyBlocking(paykitSdkService, never()) { syncPrivatePaymentListsWithReservations(any(), any()) }
        sut.closeAndClear()
    }

    @Test
    fun `prepareSavedContacts defers reservations while link preparation is unavailable`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).thenAnswer {
            throw PaykitException.Transport("offline", "Unavailable homeserver")
        }

        val result = sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
        verify(addressReservationRepo, never()).currentOrRotatedAddress(any())
    }

    @Test
    fun `private message drain keeps retrying while link is still pending`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        whenever { paykitSdkService.linkedPeers() }
            .thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))

        val result = sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        advanceTimeBy(257_000)
        runCurrent()
        sut.closeAndClear()

        verifyBlocking(paykitSdkService, atLeast(8)) { ensureLinkWithPeer(CONTACT_KEY) }
        verify(paykitSdkService, atLeast(1)).linkedPeers(Priority.Background)
        verify(paykitSdkService, atLeast(1)).ensureLinkWithPeer(CONTACT_KEY, priority = Priority.Background)
        verify(paykitSdkService, atLeast(1)).pendingOutboundPrivateCounterparties(Priority.Background)
        verify(paykitSdkService, never()).processOutboundPrivateMessages(any())
        verify(paykitSdkService, never()).receivePrivateMessages(any())
        verify(paykitSdkService, never()).processPendingPrivateMessages()
        verify(paykitSdkService, never()).receivePrivateMessagesFromLinkedPeers()
    }

    @Test
    fun `private message drain normalizes targets and skips unrelated blocked peers`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        var state = LinkedPeerState.LINKING
        whenever(paykitSdkService.linkedPeers()).thenAnswer {
            listOf(
                linkedPeer(OTHER_CONTACT_KEY.removePrefix("pubky"), LinkedPeerState.LINKED),
                linkedPeer(CONTACT_KEY.removePrefix("pubky"), state),
                linkedPeer(CONTACT_KEY, state),
            )
        }
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(
            listOf(OTHER_CONTACT_KEY.removePrefix("pubky"), CONTACT_KEY.removePrefix("pubky"), CONTACT_KEY),
        )
        whenever(paykitSdkService.processPendingPrivateMessages()).doSuspendableAnswer { awaitCancellation() }
        whenever(paykitSdkService.receivePrivateMessagesFromLinkedPeers()).doSuspendableAnswer { awaitCancellation() }
        whenever(paykitSdkService.processOutboundPrivateMessages(OTHER_CONTACT_KEY))
            .doSuspendableAnswer { awaitCancellation() }
        whenever(paykitSdkService.receivePrivateMessages(OTHER_CONTACT_KEY)).doSuspendableAnswer { awaitCancellation() }
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).thenAnswer {
            state = LinkedPeerState.LINKED
            LinkedPeerHandshakeReport(CONTACT_KEY, state, 1uL, null)
        }

        val preparation = async { sut.prepareSavedContacts(listOf(CONTACT_KEY.removePrefix("pubky"), CONTACT_KEY)) }
        runCurrent()
        try {
            assertTrue(preparation.isCompleted)
            preparation.await().getOrThrow()
            verify(paykitSdkService).processOutboundPrivateMessages(CONTACT_KEY)
            verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY)
            verify(paykitSdkService, never()).processOutboundPrivateMessages(OTHER_CONTACT_KEY)
            verify(paykitSdkService, never()).receivePrivateMessages(OTHER_CONTACT_KEY)
            verify(paykitSdkService, never()).processPendingPrivateMessages()
            verify(paykitSdkService, never()).receivePrivateMessagesFromLinkedPeers()
        } finally {
            preparation.cancel()
            sut.closeAndClear()
        }
    }

    @Test
    fun `overlapping link preparation retries after failure or cancellation`() = test {
        for (cancel in listOf(false, true)) {
            val completion = CompletableDeferred<Unit>()
            var state = LinkedPeerState.LINKING
            clearInvocations(paykitSdkService)
            whenever(paykitSdkService.linkedPeers(any())).thenAnswer { listOf(linkedPeer(CONTACT_KEY, state)) }
            whenever(paykitSdkService.ensureLinkWithPeer(any(), any(), eq(Priority.Ordered))).doSuspendableAnswer {
                completion.await()
                throw PaykitException.Transport("offline", "Unavailable homeserver")
            }
            val first = async { sut.prepareSavedContacts(listOf(CONTACT_KEY)) }
            runCurrent()
            val second = async { sut.prepareSavedContacts(listOf(CONTACT_KEY)) }
            try {
                runCurrent()
                verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
                assertTrue(second.isCompleted)
                second.await().getOrThrow()
                if (cancel) first.cancel() else completion.complete(Unit)
                runCurrent()
                if (!cancel) first.await().getOrThrow()
                whenever(paykitSdkService.ensureLinkWithPeer(any(), any(), eq(Priority.Ordered))).thenAnswer {
                    state = LinkedPeerState.LINKED
                    LinkedPeerHandshakeReport(CONTACT_KEY, state, 1uL, null)
                }
                advanceTimeBy(1_000)
                runCurrent()
                verify(paykitSdkService, times(2)).ensureLinkWithPeer(CONTACT_KEY)
            } finally {
                first.cancel()
                second.cancel()
                sut.closeAndClear()
            }
        }
    }

    @Test
    fun `invalidated link preparation cannot release new preparation`() = test {
        val oldCompletion = CompletableDeferred<Unit>()
        val newCompletion = CompletableDeferred<Unit>()
        var advances = 0
        whenever(paykitSdkService.ensureLinkWithPeer(any(), any(), eq(Priority.Ordered))).doSuspendableAnswer {
            advances += 1
            when (advances) {
                1 -> oldCompletion.await()
                2 -> newCompletion.await()
            }
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKED, 1uL, null)
        }
        val old = async { sut.prepareSavedContacts(listOf(CONTACT_KEY)) }
        runCurrent()
        assertEquals(1, advances)
        beginProfileDeletion()
        endProfileDeletion()
        val current = async { sut.prepareSavedContacts(listOf(CONTACT_KEY)) }
        try {
            runCurrent()
            assertEquals(2, advances)
            oldCompletion.complete(Unit)
            old.await().getOrThrow()
            sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
            assertEquals(2, advances)
            newCompletion.complete(Unit)
            current.await().getOrThrow()
        } finally {
            old.cancel()
            current.cancel()
            sut.closeAndClear()
        }
    }

    @Test
    fun `private message drain and retries do not wait for linked peer advancement`() = test {
        val keys = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        whenever(paykitSdkService.linkedPeers()).thenReturn(
            keys.map { linkedPeer(it.removePrefix("pubky"), LinkedPeerState.LINKED) },
        )
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(keys)
        whenever(paykitSdkService.ensureLinkWithPeer(any(), any(), eq(Priority.Ordered))).doSuspendableAnswer {
            awaitCancellation()
        }

        val preparation = async { sut.prepareSavedContacts(keys) }
        try {
            runCurrent()
            assertTrue(preparation.isCompleted)
            preparation.await().getOrThrow()
            advanceTimeBy(1_000)
            runCurrent()

            verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
            keys.forEach {
                verify(paykitSdkService, times(2)).processOutboundPrivateMessages(it)
                verify(paykitSdkService, times(2)).receivePrivateMessages(it)
            }
        } finally {
            preparation.cancel()
            sut.closeAndClear()
        }
    }

    @Test
    fun `private message drain advances recovery detected during send on next retry`() = test {
        var state = LinkedPeerState.LINKED
        var sends = 0
        whenever(paykitSdkService.linkedPeers()).thenAnswer { listOf(linkedPeer(CONTACT_KEY, state)) }
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(listOf(CONTACT_KEY))
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).thenAnswer {
            assertEquals(LinkedPeerState.RECOVERY_REQUIRED, state)
            state = LinkedPeerState.LINKED
            LinkedPeerHandshakeReport(CONTACT_KEY, state, 1uL, null)
        }
        whenever(paykitSdkService.processOutboundPrivateMessages(CONTACT_KEY)).thenAnswer {
            sends += 1
            if (sends == 1) {
                state = LinkedPeerState.RECOVERY_REQUIRED
                throw PaykitException.Transport("recovery", "Peer requires recovery")
            }
            mock()
        }

        try {
            sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
            verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
            verify(paykitSdkService, never()).receivePrivateMessages(any())
            advanceTimeBy(1_000)
            runCurrent()

            verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
            verify(paykitSdkService, times(2)).processOutboundPrivateMessages(CONTACT_KEY)
            verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY)
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `private message drain isolates send and receive failures per peer`() = test {
        val keys = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        whenever(paykitSdkService.linkedPeers()).thenReturn(keys.map { linkedPeer(it, LinkedPeerState.LINKED) })
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(keys)
        val failure = PaykitException.Transport("offline", "Unavailable homeserver")
        whenever(paykitSdkService.processOutboundPrivateMessages(CONTACT_KEY)).thenAnswer { throw failure }
        whenever(paykitSdkService.receivePrivateMessages(CONTACT_KEY)).thenAnswer { throw failure }

        sut.prepareSavedContacts(keys).getOrThrow()

        verify(paykitSdkService).processOutboundPrivateMessages(OTHER_CONTACT_KEY)
        verify(paykitSdkService).receivePrivateMessages(OTHER_CONTACT_KEY)
        verify(paykitSdkService, never()).processPendingPrivateMessages()
        verify(paykitSdkService, never()).receivePrivateMessagesFromLinkedPeers()
        sut.closeAndClear()
    }

    @Test
    fun `private message drain stops after cancellation or preparation invalidation`() = test {
        val keys = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        whenever(paykitSdkService.linkedPeers()).thenReturn(keys.map { linkedPeer(it, LinkedPeerState.LINKED) })
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(keys)
        for (cancel in listOf(false, true)) {
            val releaseSend = CompletableDeferred<Unit>()
            whenever(paykitSdkService.processOutboundPrivateMessages(CONTACT_KEY)).doSuspendableAnswer {
                releaseSend.await()
                mock()
            }
            val preparation = async { sut.prepareSavedContacts(keys) }
            runCurrent()
            verify(paykitSdkService).processOutboundPrivateMessages(CONTACT_KEY)
            if (cancel) preparation.cancel() else sut.closeAndClear().getOrThrow()
            releaseSend.complete(Unit)
            if (cancel) {
                assertFailsWith<CancellationException> { preparation.await() }
            } else {
                preparation.await().getOrThrow()
            }
            verify(paykitSdkService, never()).processOutboundPrivateMessages(OTHER_CONTACT_KEY)
            verify(paykitSdkService, never()).receivePrivateMessages(any())
            sut.closeAndClear().getOrThrow()
            clearInvocations(paykitSdkService)
        }
    }

    @Test
    fun `private message drain processes outbound queued during advancement without a linked peer`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        var pendingOutbound = emptyList<String>()
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenAnswer { pendingOutbound }
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).thenAnswer {
            pendingOutbound = listOf(CONTACT_KEY)
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKING, 1uL, null)
        }

        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        sut.closeAndClear()

        verify(paykitSdkService).processOutboundPrivateMessages(CONTACT_KEY)
        verify(paykitSdkService, never()).receivePrivateMessages(any())
        verify(paykitSdkService, never()).receivePrivateMessagesFromLinkedPeers()
    }

    @Test
    fun `prepareSavedContacts includes lightning payment hash in reservation attribution`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = true,
            publicPaykitOnchainEnabled = false,
        )
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever {
            lightningRepo.createInvoice(
                amountSats = null,
                description = "",
                expirySeconds = PRIVATE_BOLT11_EXPIRY_SECONDS,
                isContactEndpoint = true,
            )
        }.thenReturn(Result.success(PRIVATE_BOLT11))
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))

        val result = sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        val captor = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verifyBlocking(paykitSdkService) { syncPrivatePaymentListsWithReservations(captor.capture(), eq(false)) }

        val reservation = captor.firstValue.single().reservations.single()
        assertEquals(MethodId.Bolt11.rawValue, reservation.identifier)
        assertEquals(PublicPaykitRepo.serializePayload(PRIVATE_BOLT11), reservation.payload)
        assertEquals("090909", reservation.attribution["payment_hash"])
    }

    @Test
    fun `publication skips contacts without Paykit and cleanup has nothing to withdraw`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        whenever { paykitSdkService.ensureLinkWithPeer(CONTACT_KEY) }
            .thenAnswer { throw PaykitException.NotFound("not_found", "No App Registry") }

        val publication = sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)
        val cleanup = sut.disableSharingAndPruneUnsavedContactState(listOf(CONTACT_KEY))

        assertTrue(publication.isSuccess, publication.exceptionOrNull().toString())
        assertTrue(cleanup.isSuccess, cleanup.exceptionOrNull().toString())
        verifyBlocking(addressReservationRepo, never()) { currentOrRotatedAddress(any()) }
        verifyBlocking(paykitSdkService, never()) { syncPrivatePaymentListsWithReservations(any(), any()) }
        verifyBlocking(paykitSdkService, never()) { clearPrivatePaymentLists(any(), anyOrNull()) }
    }

    @Test
    fun `full cleanup discovers remote peers and retries failed discovery without local state`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        val recoveringPublicKey = "pubky6rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        var failLookup = true
        var linked = false
        var canAdvance = false
        val pendingOutbound = mutableSetOf(OTHER_CONTACT_KEY, recoveringPublicKey)
        whenever(paykitSdkService.linkedPeers()).thenAnswer {
            if (failLookup) throw AppError("Peer lookup unavailable")
            listOf(
                linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED),
                linkedPeer(OTHER_CONTACT_KEY, if (linked) LinkedPeerState.LINKED else LinkedPeerState.LINKING),
                linkedPeer(
                    recoveringPublicKey,
                    if (linked) LinkedPeerState.LINKED else LinkedPeerState.RECOVERY_REQUIRED,
                ),
            )
        }
        whenever(paykitSdkService.ensureLinkWithPeer(any(), any(), eq(Priority.Ordered))).thenAnswer {
            linked = canAdvance
            LinkedPeerHandshakeReport(
                it.getArgument(0),
                if (linked) LinkedPeerState.LINKED else LinkedPeerState.LINKING,
                1uL,
                null,
            )
        }
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenAnswer {
            if (linked) pendingOutbound.toList() else emptyList()
        }
        whenever(paykitSdkService.processOutboundPrivateMessages(any())).thenAnswer {
            pendingOutbound.remove(it.getArgument<String>(0))
            OutboundPrivateSendReport(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        }

        assertTrue(sut.disableSharingAndPruneUnsavedContactState(emptyList()).isFailure)
        assertTrue(cacheData.value.contacts.isEmpty())
        assertTrue(cacheData.value.cleanupPending)
        verify(paykitSdkService, never()).clearPrivatePaymentLists(any(), anyOrNull())

        failLookup = false
        assertTrue(sut.retryPendingEndpointRemoval(emptyList()).isFailure)
        assertTrue(cacheData.value.cleanupPending)
        verify(publicPaykitRepo, never()).syncPaykitApp()

        canAdvance = true
        sut.retryPendingEndpointRemoval(emptyList()).getOrThrow()

        verify(paykitSdkService, times(2)).clearPrivatePaymentLists(
            listOf(CONTACT_KEY, OTHER_CONTACT_KEY, recoveringPublicKey),
        )
        verify(paykitSdkService, times(2)).ensureLinkWithPeer(OTHER_CONTACT_KEY)
        verify(paykitSdkService, times(2)).ensureLinkWithPeer(recoveringPublicKey)
        assertTrue(pendingOutbound.isEmpty())
        assertFalse(cacheData.value.cleanupPending)
        verify(publicPaykitRepo).syncPaykitApp()
    }

    @Test
    fun `full cleanup preserves registry failures and retries with or without contacts`() = test {
        val cleanups = listOf<suspend () -> Result<Unit>>(
            { sut.disableSharingAndPruneUnsavedContactState(emptyList()) },
            { sut.retryPendingEndpointRemoval(emptyList()) },
            { sut.removePublishedEndpointsForCleanup("test") },
        )
        val failure = AppError("Registry unavailable")
        for (cleanup in cleanups) {
            for (hasContacts in listOf(false, true)) {
                settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
                cacheData.value = PrivatePaykitCacheData(
                    contacts = if (hasContacts) mapOf(CONTACT_KEY to cachedPublishedContact()) else emptyMap(),
                    cleanupPending = true,
                )
                whenever(paykitSdkService.linkedPeers()).thenReturn(
                    if (hasContacts) listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)) else emptyList(),
                )
                whenever(publicPaykitRepo.syncPaykitApp()).thenReturn(Result.failure(failure), Result.success(Unit))
                clearInvocations(publicPaykitRepo)
                sut = createSut()

                assertEquals(failure, cleanup().exceptionOrNull())
                assertTrue(cacheData.value.cleanupPending)
                assertTrue(settingsData.value.publicPaykitCleanupPending)
                verify(publicPaykitRepo).syncPaykitApp()
                clearInvocations(publicPaykitRepo)

                cleanup().getOrThrow()

                assertFalse(cacheData.value.cleanupPending)
                assertTrue(cacheData.value.contacts.isEmpty())
                verify(publicPaykitRepo).syncPaykitApp()

                clearInvocations(paykitSdkService, publicPaykitRepo)
                sut.retryPendingEndpointRemoval(emptyList()).getOrThrow()
                verifyNoInteractions(paykitSdkService, publicPaykitRepo)
            }
        }
    }

    @Test
    fun `cancelled registry synchronization leaves private cleanup pending`() = test {
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
        sut = createSut()
        whenever(publicPaykitRepo.syncPaykitApp()).doSuspendableAnswer { awaitCancellation() }

        val cleanup = async { sut.disableSharingAndPruneUnsavedContactState(listOf(CONTACT_KEY)) }
        runCurrent()
        try {
            verify(publicPaykitRepo).syncPaykitApp()
            assertTrue(cacheData.value.cleanupPending)
        } finally {
            cleanup.cancel()
        }

        assertFailsWith<CancellationException> { cleanup.await() }
        assertTrue(cacheData.value.cleanupPending)
    }

    @Test
    fun `sharing callers retain ownership through real registry admission and cleanup acknowledgements`() = test {
        val callers = listOf(
            "public enable", "public refresh", "private enable", "private disable", "private rollback",
            "selective cleanup", "cleanup retry", "enable failure", "disable failure", "rollback failure",
        )
        for (caller in callers) {
            val rollback = caller.endsWith("rollback") || caller == "rollback failure"
            val admittedFailure = caller.endsWith("failure")
            val original = PubkySignIn(OWN_KEY, 1L)
            var signIn = original
            val deleting = MutableStateFlow(false)
            val ownsOperation = { signIn === original && !deleting.value }
            val pubkyRepo = mock<PubkyRepo>()
            whenever(pubkyRepo.currentSignIn()).thenAnswer { signIn }
            whenever(pubkyRepo.isCurrent(any())).thenAnswer { it.getArgument<PubkySignIn>(0) === signIn }
            whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow(OWN_KEY))
            whenever(pubkyRepo.isRestoringSession).thenReturn(MutableStateFlow(false))
            whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
            settingsData.value = SettingsData(
                sharesPublicPaykitEndpoints = caller == "public refresh",
                sharesPrivatePaykitEndpoints = caller == "private disable" || caller == "disable failure",
                publicPaykitLightningEnabled = false,
                publicPaykitUsdtEnabled = false,
                publicPaykitCleanupPending = true,
            )
            cacheData.value = PrivatePaykitCacheData(cleanupPending = caller == "cleanup retry")
            whenever(addressReservationRepo.currentOrRotatedPublicAddress(OWN_KEY))
                .thenReturn(Result.success(PRIVATE_ADDRESS))
            whenever(lightningRepo.executeWhenNodeRunning<Unit>(any(), any(), any()))
                .thenReturn(Result.success(Unit))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val sdk = mock<PaykitSdk>()
            var lookups = 0
            var writes = 0
            whenever(sdk.identityStatus()).doSuspendableAnswer {
                lookups++
                if (!admittedFailure && (!rollback || lookups > 1)) {
                    entered.complete(Unit)
                    release.await()
                }
                IdentityStatus(OWN_KEY, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE)
            }
            whenever(sdk.publishPaykitApp(any(), any())).doSuspendableAnswer {
                writes++
                if (rollback && writes == 1) throw AppError("initial registration failed")
                if (admittedFailure) {
                    entered.complete(Unit)
                    release.await()
                    throw AppError("admitted registration failed")
                }
                mock<PaykitAppRegistry>()
            }
            val registryService = PaykitSdkService(mock(), mock(), mock(), settingsStore = settingsStore) { sdk }
            val publicRepo = PublicPaykitRepo(
                ioDispatcher = testDispatcher,
                pubkyRepo = pubkyRepo,
                lightningRepo = lightningRepo,
                coreService = coreService,
                paykitSdkService = registryService,
                settingsStore = settingsStore,
                clock = clock,
                usdtRepo = usdtRepo,
                addressReservationRepo = addressReservationRepo,
            )
            sut = createSut(publicRepo)
            val privateControls = mock<PrivatePaykitRepo>()
            whenever(privateControls.isProfileDeletionInProgress).thenReturn(deleting)
            whenever(privateControls.hasPrivatePaymentAccess()).thenReturn(true)
            whenever(privateControls.enableSharingAndPrepareSavedContacts(any(), any()))
                .thenReturn(Result.success(Unit))
            whenever(privateControls.disableSharingAndPruneUnsavedContactState(any(), any()))
                .doSuspendableAnswer {
                    sut.disableSharingAndPruneUnsavedContactState(it.getArgument(0), it.getArgument(1))
                }
            val controls = ContactPaymentSettingsRepo(
                settingsStore,
                publicRepo,
                privateControls,
                pubkyRepo,
                testDispatcher,
            )
            val operation = async {
                when (caller) {
                    "public enable" -> controls.setPublicEnabled(true)
                    "public refresh" -> publicRepo.syncCurrentPublishedEndpoints(canPublish = ownsOperation)
                    "private enable", "private rollback", "enable failure", "rollback failure" ->
                        controls.setEnabled(true)
                    "private disable", "disable failure" -> controls.setEnabled(false)
                    "selective cleanup" -> sut.removeSavedContacts(listOf(CONTACT_KEY), ownsOperation)
                    else -> sut.retryPendingEndpointRemoval(emptyList(), ownsOperation)
                }
            }
            entered.await()
            assertFalse(operation.isCompleted, caller)
            if (rollback) assertFalse(settingsData.value.sharesPrivatePaykitEndpoints, caller)
            val writesAtBoundary = writes
            val replacement = SettingsData(
                sharesPrivatePaykitEndpoints = true,
                sharesPublicPaykitEndpoints = caller != "public enable",
                publicPaykitCleanupPending = !admittedFailure,
                publicPaykitBolt11 = "replacement invoice",
            )
            val replacementCache = PrivatePaykitCacheData(
                cleanupPending = true,
                deletedContactCleanupPendingPublicKeys = setOf(CONTACT_KEY),
            )
            when (caller) {
                "public enable" -> Unit // The same sign-in withdrew public consent while registry admission waited.
                "private enable", "selective cleanup" -> deleting.value = true
                else -> signIn = PubkySignIn(OWN_KEY, 2L)
            }
            settingsData.value = replacement
            cacheData.value = replacementCache
            release.complete(Unit)

            assertEquals(rollback || admittedFailure, operation.await().isFailure, caller)
            assertEquals(writesAtBoundary, writes, caller)
            assertEquals(replacement, settingsData.value, caller)
            assertEquals(replacementCache, cacheData.value, caller)
            verify(privateControls, never()).enableSharingAndPrepareSavedContacts(any(), any())
            sut.closeAndClear()
        }
    }

    @Test
    fun `disabled cleanup uses existing capability and retries withdrawal and registry failures`() = test {
        val publicRepo = PublicPaykitRepo(
            ioDispatcher = testDispatcher,
            pubkyRepo = mock(),
            addressReservationRepo = addressReservationRepo,
            lightningRepo = lightningRepo,
            coreService = coreService,
            paykitSdkService = paykitSdkService,
            settingsStore = settingsStore,
            usdtRepo = mock { on { state }.thenReturn(MutableStateFlow(UsdtWalletState())) },
            clock = clock,
        )
        for (failureStage in listOf("withdraw", "disable capability")) {
            cacheData.value = PrivatePaykitCacheData(
                contacts = mapOf(CONTACT_KEY to PrivatePaykitContactCacheData(hasPublishedPrivatePaymentList = true)),
            )
            settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
            sut = createSut(publicRepo)
            var capability = true
            var failed = false
            var registryCalls = 0
            doSuspendableAnswer {
                registryCalls++
                val enabled = it.getArgument<Boolean?>(0) ?: settingsData.value.sharesPrivatePaykitEndpoints
                assertFalse(enabled, "Cleanup must not enable private payments")
                if (!failed && failureStage == "disable capability") {
                    failed = true
                    throw AppError("Registration unavailable")
                }
                capability = enabled
            }.whenever(paykitSdkService).syncPaykitApp(anyOrNull(), eq(Priority.Ordered))
            doSuspendableAnswer {
                assertTrue(capability, "Withdrawal requires the private capability")
                if (!failed && failureStage == "withdraw") {
                    failed = true
                    throw AppError("Delivery unavailable")
                }
                privateListDeliveryReport()
            }.whenever(paykitSdkService).clearPrivatePaymentLists(listOf(CONTACT_KEY))

            val result = sut.disableSharingAndPruneUnsavedContactState(listOf(CONTACT_KEY))

            assertTrue(result.isFailure, failureStage)
            assertTrue(failed, failureStage)
            assertTrue(cacheData.value.cleanupPending, failureStage)
            assertTrue(capability, failureStage)
            assertTrue(settingsData.value.publicPaykitCleanupPending, failureStage)
            assertEquals(if (failureStage == "withdraw") 0 else 1, registryCalls)

            sut.retryPendingEndpointRemoval(listOf(CONTACT_KEY)).getOrThrow()

            assertFalse(capability, failureStage)
            assertFalse(cacheData.value.cleanupPending, failureStage)
            assertFalse(cacheData.value.contacts[CONTACT_KEY]?.hasPublishedPrivatePaymentList == true, failureStage)
            assertEquals(if (failureStage == "withdraw") 1 else 2, registryCalls)
        }
    }

    @Test
    fun `failed deleted contact cleanup does not enable private payments`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        val failure = AppError("Peer lookup unavailable")
        whenever(paykitSdkService.linkedPeers()).thenAnswer { throw failure }

        val result = sut.removeSavedContact(CONTACT_KEY)

        assertEquals(failure, result.exceptionOrNull())
        verifyBlocking(publicPaykitRepo, never()) { syncPaykitApp(anyOrNull(), canSync = anyOrNull()) }
        assertTrue(settingsData.value.publicPaykitCleanupPending)
        assertTrue(CONTACT_KEY in cacheData.value.deletedContactCleanupPendingPublicKeys)
    }

    @Test
    fun `deleted contact cleanup retries registry update after withdrawal`() = test {
        settingsData.value = SettingsData(sharesPrivatePaykitEndpoints = false)
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
        sut = createSut()
        whenever(publicPaykitRepo.syncPaykitApp()).thenReturn(
            Result.failure(AppError("Registry unavailable")),
            Result.success(Unit),
        )

        assertTrue(sut.removeSavedContact(CONTACT_KEY).isFailure)
        assertTrue(settingsData.value.publicPaykitCleanupPending)
        assertTrue(CONTACT_KEY in cacheData.value.deletedContactCleanupPendingPublicKeys)

        sut.retryPendingEndpointRemoval(emptyList()).getOrThrow()

        assertFalse(CONTACT_KEY in cacheData.value.deletedContactCleanupPendingPublicKeys)
        verifyBlocking(publicPaykitRepo, never()) { syncPaykitApp(true) }
        verifyBlocking(publicPaykitRepo, times(2)) { syncPaykitApp() }
    }

    @Test
    fun `disable sharing removes onchain-only private publications from cache`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)

        val result = sut.disableSharingAndPruneUnsavedContactState(listOf(CONTACT_KEY))

        assertTrue(result.isSuccess)
        verifyBlocking(paykitSdkService) { clearPrivatePaymentLists(listOf(CONTACT_KEY)) }
        verify(publicPaykitRepo).syncPaykitApp()
        assertTrue(cacheData.value.contacts.isEmpty())
    }

    @Test
    fun `disable sharing reports unavailable endpoint cleanup and retains retry state`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
        settingsData.value = settingsData.value.copy(sharesPrivatePaykitEndpoints = false)
        whenever { paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY)) }.thenReturn(
            privateListDeliveryReport(
                failedToQueue = listOf(
                    PrivatePaymentListSyncChange(
                        counterparty = CONTACT_KEY,
                        outboundMessageId = null,
                        error = mock(),
                    ),
                ),
            ),
        )

        val result = sut.disableSharingAndPruneUnsavedContactState(listOf(CONTACT_KEY))

        assertEquals(PrivatePaykitError.PrivateUnavailable, result.exceptionOrNull())
        assertTrue(cacheData.value.cleanupPending)
        assertTrue(cacheData.value.contacts.getValue(CONTACT_KEY).hasPublishedPrivatePaymentList)
        verifyBlocking(addressReservationRepo, never()) { clearContactAssignments(any(), anyOrNull()) }
    }

    @Test
    fun `enabling sharing supersedes deferred cleanup`() = test {
        cacheData.value = cacheData.value.copy(cleanupPending = true)
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )

        val result = sut.enableSharingAndPrepareSavedContacts({ listOf(CONTACT_KEY) })

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        assertFalse(cacheData.value.cleanupPending)
    }

    @Test
    fun `disabled sharing retries cached publications without cleanup marker`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
        cacheData.value = cacheData.value.copy(cleanupPending = false)
        settingsData.value = settingsData.value.copy(sharesPrivatePaykitEndpoints = false)

        sut.retryPendingEndpointRemoval(listOf(CONTACT_KEY)).getOrThrow()

        verifyBlocking(paykitSdkService) { clearPrivatePaymentLists(listOf(CONTACT_KEY)) }
        assertFalse(cacheData.value.cleanupPending)
    }

    @Test
    fun `disabled publication recovery remains pending when local cleanup fails`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
        cacheData.value = cacheData.value.copy(cleanupPending = false)
        settingsData.value = settingsData.value.copy(sharesPrivatePaykitEndpoints = false)
        whenever { addressReservationRepo.clearContactAssignments(any(), anyOrNull()) }
            .thenThrow(IllegalStateException("storage unavailable"))

        val result = sut.retryPendingEndpointRemoval(listOf(CONTACT_KEY))

        assertTrue(result.isFailure)
        assertTrue(cacheData.value.cleanupPending)
        assertTrue(
            cacheData.value.contacts.values.all { !it.hasPublishedPrivatePaymentList },
        )
    }

    @Test
    fun `profile removal requires a matching acknowledgement for every original clear`() = test {
        val validClear = PrivatePaymentListSyncChange(CONTACT_KEY, 17uL, null)
        val validAck = PrivatePaymentListAcknowledgement(CONTACT_KEY, 17uL)
        val reports = listOf(
            null,
            privateListDeliveryReport(),
            privateListDeliveryReport().copy(cleared = listOf(validClear)),
            privateListDeliveryReport().copy(acknowledged = listOf(validAck)),
            privateListDeliveryReport().copy(
                cleared = listOf(validClear),
                acknowledged = listOf(PrivatePaymentListAcknowledgement(OTHER_CONTACT_KEY, 17uL)),
            ),
            privateListDeliveryReport().copy(
                cleared = listOf(validClear),
                acknowledged = listOf(PrivatePaymentListAcknowledgement(CONTACT_KEY, 18uL)),
            ),
            privateListDeliveryReport().copy(
                cleared = listOf(validClear.copy(outboundMessageId = null)),
                acknowledged = listOf(validAck),
            ),
            privateListDeliveryReport().copy(
                cleared = listOf(validClear.copy(error = mock())),
                acknowledged = listOf(validAck),
            ),
            privateListDeliveryReport(failedToQueue = listOf(validClear)).copy(
                cleared = listOf(validClear),
                acknowledged = listOf(validAck),
            ),
            privateListDeliveryReport(
                failedToDeliver = listOf(PrivatePaymentListDeliveryFailure(CONTACT_KEY, null, null, mock())),
            ).copy(cleared = listOf(validClear), acknowledged = listOf(validAck)),
            privateListDeliveryReport().copy(
                cleared = listOf(validClear, validClear.copy(outboundMessageId = 18uL)),
                acknowledged = listOf(validAck),
            ),
        )
        for ((index, report) in reports.withIndex()) {
            cacheData.value = PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
            sut = createSut()
            whenever(paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY))).thenReturn(report)

            val result = sut.removePublishedEndpointsForProfileRemoval()

            assertTrue(result.isFailure, "Withdrawal report $index must remain unacknowledged")
            assertTrue(cacheData.value.cleanupPending)
            assertTrue(cacheData.value.contacts.getValue(CONTACT_KEY).hasPublishedPrivatePaymentList)
        }
        verify(publicPaykitRepo, never()).syncPaykitApp()
        verify(paykitSdkService, never()).processOutboundPrivateMessages(any(), any())
    }

    @Test
    fun `profile removal accepts only the exact clear receipt without a registry sync`() = test {
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(
                CONTACT_KEY to cachedPublishedContact().copy(
                    consumedPrivatePaymentListVersion = 88uL,
                    consumedPrivatePaymentListOwner = CONTACT_KEY,
                )
            )
        )
        sut = createSut()
        whenever(paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY))).thenReturn(
            privateListDeliveryReport().copy(
                cleared = listOf(PrivatePaymentListSyncChange(CONTACT_KEY, 17uL, null)),
                acknowledged = listOf(PrivatePaymentListAcknowledgement(CONTACT_KEY, 17uL)),
            ),
        )

        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(listOf(CONTACT_KEY))

        sut.removePublishedEndpointsForProfileRemoval().getOrThrow()

        assertTrue(cacheData.value.cleanupPending)
        val retained = cacheData.value.contacts.getValue(CONTACT_KEY)
        assertFalse(retained.hasPublishedPrivatePaymentList)
        assertEquals(88uL, retained.consumedPrivatePaymentListVersion)
        assertEquals(CONTACT_KEY, retained.consumedPrivatePaymentListOwner)
        verify(publicPaykitRepo, never()).syncPaykitApp()
        verify(paykitSdkService, never()).processOutboundPrivateMessages(any(), any())
        verify(paykitSdkService, times(1)).clearPrivatePaymentLists(listOf(CONTACT_KEY))
    }

    @Test
    fun `profile removal cannot infer an empty cleanup scope from invalid stored keys`() = test {
        val invalid = "not-a-pubky"
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(invalid to cachedPublishedContact()))
        sut = createSut()

        assertTrue(sut.removePublishedEndpointsForProfileRemoval().isFailure)

        assertTrue(cacheData.value.contacts.getValue(invalid).hasPublishedPrivatePaymentList)
        assertTrue(cacheData.value.cleanupPending)
        verify(paykitSdkService, never()).clearPrivatePaymentLists(any(), anyOrNull())
    }

    @Test
    fun `profile removal retains all intended targets when the report acknowledges only one`() = test {
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(CONTACT_KEY to cachedPublishedContact(), OTHER_CONTACT_KEY to cachedPublishedContact()),
        )
        sut = createSut()
        whenever(paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY, OTHER_CONTACT_KEY))).thenReturn(
            privateListDeliveryReport().copy(
                cleared = listOf(PrivatePaymentListSyncChange(CONTACT_KEY, 17uL, null)),
                acknowledged = listOf(PrivatePaymentListAcknowledgement(CONTACT_KEY, 17uL)),
            ),
        )

        assertTrue(sut.removePublishedEndpointsForProfileRemoval().isFailure)

        assertTrue(cacheData.value.contacts.values.all { it.hasPublishedPrivatePaymentList })
        assertTrue(cacheData.value.cleanupPending)
        verify(paykitSdkService, never()).processOutboundPrivateMessages(any(), any())
    }

    @Test
    fun `a contact counts as having a queued list only once one was queued for it`() = test {
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
        sut = createSut()

        assertTrue(sut.withQueuedPrivatePaymentList(CONTACT_KEY) { it })
        assertFalse(sut.withQueuedPrivatePaymentList(OTHER_CONTACT_KEY) { it })
        assertFalse(sut.withQueuedPrivatePaymentList("not a key") { it })

        cacheData.value = PrivatePaykitCacheData(receiptSourceReadable = false)
        sut = createSut()
        assertTrue(sut.withQueuedPrivatePaymentList(OTHER_CONTACT_KEY) { it })
    }

    @Test
    fun `profile removal needs no acknowledgement from a blocked peer`() = test {
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(CONTACT_KEY to cachedPublishedContact(), OTHER_CONTACT_KEY to cachedPublishedContact()),
        )
        sut = createSut()
        whenever(paykitSdkService.linkedPeers()).thenReturn(
            listOf(
                linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED),
                linkedPeer(OTHER_CONTACT_KEY, LinkedPeerState.BLOCKED),
            ),
        )
        whenever(paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY, OTHER_CONTACT_KEY))).thenReturn(
            privateListDeliveryReport().copy(
                cleared = listOf(PrivatePaymentListSyncChange(CONTACT_KEY, 17uL, null)),
                acknowledged = listOf(PrivatePaymentListAcknowledgement(CONTACT_KEY, 17uL)),
            ),
        )
        var acknowledged = false

        sut.removePublishedEndpointsForProfileRemoval { acknowledged = true }.getOrThrow()

        assertTrue(acknowledged)
    }

    @Test
    fun `profile removal finishes when its only published peer is blocked`() = test {
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(OTHER_CONTACT_KEY to cachedPublishedContact()))
        sut = createSut()
        whenever(paykitSdkService.linkedPeers()).thenReturn(
            listOf(linkedPeer(OTHER_CONTACT_KEY, LinkedPeerState.BLOCKED)),
        )
        whenever(paykitSdkService.clearPrivatePaymentLists(any(), anyOrNull(), any())).thenReturn(null)
        var acknowledged = false

        sut.removePublishedEndpointsForProfileRemoval { acknowledged = true }.getOrThrow()

        assertTrue(acknowledged)
        verify(paykitSdkService).clearPrivatePaymentLists(eq(listOf(OTHER_CONTACT_KEY)), anyOrNull(), any())
    }

    @Test
    fun `profile removal refuses an unreadable linked counterparty instead of treating scope as empty`() = test {
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer("invalid-key", LinkedPeerState.LINKED)))

        assertTrue(sut.removePublishedEndpointsForProfileRemoval().isFailure)

        assertTrue(cacheData.value.cleanupPending)
        verify(paykitSdkService, never()).clearPrivatePaymentLists(any(), anyOrNull())
    }

    @Test
    fun `profile removal accepts an explicitly empty withdrawal scope`() = test {
        sut.removePublishedEndpointsForProfileRemoval().getOrThrow()

        assertTrue(cacheData.value.cleanupPending)
        verify(paykitSdkService, never()).clearPrivatePaymentLists(any(), anyOrNull())
        verify(publicPaykitRepo, never()).syncPaykitApp()
    }

    @Test
    fun `review preserves acknowledged withdrawal after profile deletion fails with private sharing disabled`() = test {
        reviewAfterAcknowledgedWithdrawal(failPublicWithdrawal = false)
    }

    @Test
    fun `review preserves acknowledged withdrawal when public withdrawal disables sharing then fails`() = test {
        reviewAfterAcknowledgedWithdrawal(failPublicWithdrawal = true)
    }

    private suspend fun reviewAfterAcknowledgedWithdrawal(failPublicWithdrawal: Boolean) {
        val owner = PubkyProfileOwner(PubkySignIn(OWN_KEY, 1), 1)
        val ended = PubkyProfileOwner(null, 2)
        var current = owner
        var privatePaymentsEnabled = true
        var failOnce = true
        val deletion = PubkyProfileDeletion(
            owner,
            1,
            PaykitProfileDeletionSnapshot(OWN_KEY, "revision", listOf(contactRecord(CONTACT_KEY))),
            deletePubkyProfile = false,
            pubkyProfileRevision = null,
        )
        val pubky = mock<PubkyRepo>()
        val sharing = mock<ContactPaymentSettingsRepo>()
        whenever(pubky.profileOwner()).thenAnswer { current }
        whenever(pubky.isProfileOwnerCurrent(any())).thenAnswer { it.getArgument<PubkyProfileOwner>(0) === current }
        whenever(pubky.prepareProfileDeletion(owner)).thenReturn(Result.success(deletion))
        val binding = PubkyGrantLogoutReceipt(OWN_KEY, "homeserver", "original-grant", "bitkit")
        val native = mock<PubkyGrantLogout> { on { binding() }.thenReturn(binding) }
        val logout = PaykitProfileLogout(native, mock()) { current === owner }
        whenever(pubky.captureProfileLogout(owner)).thenReturn(Result.success(logout))
        whenever(pubky.executeProfileLogout(logout)).thenAnswer { logout.retainAcknowledgement(binding) }
        whenever(sharing.withProfileRemoval<PubkyProfileOwner>(any())).doSuspendableAnswer {
            it.getArgument<suspend () -> PubkyProfileOwner>(0).invoke()
        }
        whenever(pubky.performProfileRemoval(any(), any(), any())).doSuspendableAnswer {
            val admittedOwner = it.getArgument<PubkyProfileOwner>(0)
            val attempt = it.getArgument<String>(1)
            val operation = it.getArgument<suspend () -> Unit>(2)
            runSuspendCatching {
                check(admittedOwner === current)
                profileRemovalStore.withAccess(attempt) { operation() }
                current
            }
        }
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        whenever(paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY))).thenAnswer {
            if (!privatePaymentsEnabled) {
                null
            } else {
                privateListDeliveryReport().copy(
                    cleared = listOf(PrivatePaymentListSyncChange(CONTACT_KEY, 17uL, null)),
                    acknowledged = listOf(PrivatePaymentListAcknowledgement(CONTACT_KEY, 17uL)),
                )
            }
        }
        whenever(pubky.removeBitkitPaymentEndpointsForRemoval(any(), any(), any(), any())).doSuspendableAnswer {
            privatePaymentsEnabled = false
            if (failPublicWithdrawal && failOnce) {
                failOnce = false
                Result.failure<Unit>(IllegalStateException("public withdrawal response lost"))
            } else {
                it.getArgument<() -> Unit>(2).invoke()
                it.getArgument<() -> Unit>(3).invoke()
                Result.success(Unit)
            }
        }
        whenever(pubky.deleteProfile(eq(deletion), any())).doSuspendableAnswer {
            if (failOnce) {
                failOnce = false
                Result.failure<Unit>(IllegalStateException("profile deletion response lost"))
            } else {
                it.getArgument<() -> Unit>(1).invoke()
                Result.success(Unit)
            }
        }
        whenever(pubky.finishProfileRemovalLocally(eq(logout), any())).thenAnswer { current = ended }
        val coordinator = ProfileRemovalCoordinator(pubky, sut, sharing, profileRemovalStore)
        val original = coordinator.prepareDeletion(owner).getOrThrow()
        val failure = assertIs<ProfileRemovalFailure>(coordinator.remove(original).exceptionOrNull())
        assertTrue(failure.canReview)
        assertFalse(privatePaymentsEnabled)
        assertEquals(original.attemptId, profileRemovalStore.pendingAttempt())

        val reviewed = coordinator.reviewAgain(failure).getOrThrow()
        verify(paykitSdkService, times(1)).clearPrivatePaymentLists(listOf(CONTACT_KEY))
        assertEquals(original.attemptId, reviewed.attemptId)
        assertEquals(ended, coordinator.remove(reviewed).getOrThrow())
        assertNull(profileRemovalStore.pendingAttempt())
        verify(paykitSdkService, times(1)).clearPrivatePaymentLists(listOf(CONTACT_KEY))
        verify(pubky, times(2)).prepareProfileDeletion(owner)
        verify(pubky, times(1)).executeProfileLogout(logout)
    }

    @Test
    fun `profile deletion withdraws private lists without an intermediate registry sync`() = test {
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
        sut = createSut()

        sut.removePublishedEndpointsForCleanup("profile deletion", deferAppSync = true).getOrThrow()

        verify(paykitSdkService).clearPrivatePaymentLists(listOf(CONTACT_KEY))
        verify(publicPaykitRepo, never()).syncPaykitApp()
        assertTrue(cacheData.value.contacts.isEmpty())
        assertTrue(cacheData.value.cleanupPending)

        sut.closeAndClear().getOrThrow()
        assertFalse(cacheData.value.cleanupPending)
    }

    @Test
    fun `interrupted profile deletion retries registry sync from persisted cleanup state`() = test {
        sut.removePublishedEndpointsForCleanup("profile deletion", deferAppSync = true).getOrThrow()
        assertTrue(cacheData.value.cleanupPending)
        sut = createSut()
        whenever(publicPaykitRepo.syncPaykitApp()).thenReturn(Result.failure(AppError("Offline")))

        assertTrue(sut.retryPendingEndpointRemoval(emptyList()).isFailure)
        assertTrue(cacheData.value.cleanupPending)
        assertTrue(settingsData.value.publicPaykitCleanupPending)

        whenever(publicPaykitRepo.syncPaykitApp()).thenReturn(Result.success(Unit))
        sut.retryPendingEndpointRemoval(emptyList()).getOrThrow()
        assertFalse(cacheData.value.cleanupPending)
        verify(publicPaykitRepo, times(2)).syncPaykitApp()
    }

    @Test
    fun `cancelled profile withdrawal preserves cleanup for retry`() = test {
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
        sut = createSut()
        val started = CompletableDeferred<Unit>()
        whenever(paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY))).doSuspendableAnswer {
            started.complete(Unit)
            awaitCancellation()
        }
        val cleanup = async { sut.removePublishedEndpointsForCleanup("profile deletion", deferAppSync = true) }
        started.await()
        cleanup.cancel()
        assertFailsWith<CancellationException> { cleanup.await() }

        assertTrue(cacheData.value.cleanupPending)
        assertTrue(cacheData.value.contacts.getValue(CONTACT_KEY).hasPublishedPrivatePaymentList)
        verify(publicPaykitRepo, never()).syncPaykitApp()
    }

    @Test
    fun `deferred registry sync does not acknowledge undelivered private withdrawals`() = test {
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
        sut = createSut()
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(listOf(CONTACT_KEY))

        val result = sut.removePublishedEndpointsForCleanup("profile deletion", deferAppSync = true)

        assertTrue(result.isFailure)
        assertTrue(cacheData.value.cleanupPending)
        assertTrue(cacheData.value.contacts.getValue(CONTACT_KEY).hasPublishedPrivatePaymentList)
        verify(publicPaykitRepo, never()).syncPaykitApp()
        sut.closeAndClear().getOrThrow()
    }

    @Test
    fun `cleanup removal marks cleanup pending when private endpoint removal fails`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)
        whenever { paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY)) }.thenReturn(
            privateListDeliveryReport(
                failedToQueue = listOf(
                    PrivatePaymentListSyncChange(
                        counterparty = CONTACT_KEY,
                        outboundMessageId = null,
                        error = mock(),
                    ),
                ),
            ),
        )

        val result = sut.removePublishedEndpointsForCleanup("test")

        assertTrue(result.isFailure)
        assertEquals(true, cacheData.value.cleanupPending)
    }

    @Test
    fun `cleanup remains pending until queued clear is delivered`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)
        whenever { paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY)) }
            .thenReturn(privateListDeliveryReport(clearedCounterparties = listOf(CONTACT_KEY)))
        whenever { paykitSdkService.pendingOutboundPrivateCounterparties() }
            .thenReturn(listOf(CONTACT_KEY))

        val result = sut.removePublishedEndpointsForCleanup("test")

        assertTrue(result.isFailure)
        assertTrue(cacheData.value.cleanupPending)
        assertEquals(
            true,
            cacheData.value.contacts.getValue(CONTACT_KEY).hasPublishedPrivatePaymentList,
        )
        sut.closeAndClear()
    }

    @Test
    fun `invalid deleted contact key is dropped from cleanup state`() = test {
        val invalidPublicKey = "not-a-pubky"
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(invalidPublicKey to cachedPublishedContact()),
            deletedContactCleanupPendingPublicKeys = setOf(invalidPublicKey),
        )
        sut = createSut()

        val result = sut.retryPendingEndpointRemoval(emptyList())

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        assertTrue(cacheData.value.contacts.isEmpty())
        assertTrue(cacheData.value.deletedContactCleanupPendingPublicKeys.isEmpty())
        verifyBlocking(paykitSdkService, never()) { clearPrivatePaymentLists(any(), anyOrNull()) }
    }

    @Test
    fun `cleanup skips the drain when cleared contacts have no pending work`() = test {
        cacheData.value = PrivatePaykitCacheData(contacts = mapOf(CONTACT_KEY to cachedPublishedContact()))
        sut = createSut()
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties()).thenReturn(listOf(OTHER_CONTACT_KEY))

        val result = sut.removePublishedEndpointsForCleanup("test")

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        verify(paykitSdkService).clearPrivatePaymentLists(listOf(CONTACT_KEY))
        verify(publicPaykitRepo).syncPaykitApp()
        verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
        verify(paykitSdkService, never()).processOutboundPrivateMessages(any())
        verify(paykitSdkService, never()).receivePrivateMessages(any())
        verify(paykitSdkService, never()).processPendingPrivateMessages()
        verify(paykitSdkService, never()).receivePrivateMessagesFromLinkedPeers()
        assertTrue(cacheData.value.contacts.isEmpty())
        assertFalse(cacheData.value.cleanupPending)
    }

    @Test
    fun `cleanup drains only pending peers using normalized SDK keys`() = test {
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(
                CONTACT_KEY to cachedPublishedContact(),
                OTHER_CONTACT_KEY to cachedPublishedContact(),
            ),
        )
        sut = createSut()
        whenever(paykitSdkService.linkedPeers()).thenReturn(
            listOf(
                linkedPeer(CONTACT_KEY.removePrefix("pubky"), LinkedPeerState.LINKED),
                linkedPeer(OTHER_CONTACT_KEY.removePrefix("pubky"), LinkedPeerState.LINKED),
            ),
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY, OTHER_CONTACT_KEY)).getOrThrow()
        clearInvocations(paykitSdkService)
        val pendingKeys = listOf(CONTACT_KEY.removePrefix("pubky"))
        whenever(paykitSdkService.pendingOutboundPrivateCounterparties())
            .thenReturn(pendingKeys, pendingKeys, emptyList())

        sut.setContactPreparationActive(false)
        val result = sut.removePublishedEndpointsForCleanup("test")

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        verifyBlocking(paykitSdkService) { clearPrivatePaymentLists(listOf(CONTACT_KEY, OTHER_CONTACT_KEY)) }
        verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())
        verifyBlocking(paykitSdkService, atLeast(1)) { linkedPeers() }
        verifyBlocking(paykitSdkService, times(3)) { pendingOutboundPrivateCounterparties() }
        verify(paykitSdkService, times(3)).pendingOutboundPrivateCounterparties(Priority.Ordered)
        verify(paykitSdkService, never()).pendingOutboundPrivateCounterparties(Priority.Background)
        verify(paykitSdkService, never()).linkedPeers(Priority.Background)
        verify(paykitSdkService).processOutboundPrivateMessages(CONTACT_KEY)
        verify(paykitSdkService).receivePrivateMessages(CONTACT_KEY)
        verify(paykitSdkService, never()).processOutboundPrivateMessages(OTHER_CONTACT_KEY)
        verify(paykitSdkService, never()).receivePrivateMessages(OTHER_CONTACT_KEY)
        verify(paykitSdkService, never()).processPendingPrivateMessages()
        verify(paykitSdkService, never()).receivePrivateMessagesFromLinkedPeers()
        assertTrue(cacheData.value.contacts.isEmpty())
    }

    @Test
    fun `deleted contact retry cleans all pending contacts in one batch`() = test {
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(
                CONTACT_KEY to cachedPublishedContact(),
                OTHER_CONTACT_KEY to cachedPublishedContact(),
            ),
            deletedContactCleanupPendingPublicKeys = setOf(CONTACT_KEY, OTHER_CONTACT_KEY),
        )
        sut = createSut()

        val result = sut.retryPendingEndpointRemoval(emptyList())

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
        verifyBlocking(paykitSdkService) { clearPrivatePaymentLists(listOf(CONTACT_KEY, OTHER_CONTACT_KEY)) }
        verifyBlocking(paykitSdkService, atLeast(1)) { linkedPeers() }
        assertTrue(cacheData.value.contacts.isEmpty())
        assertTrue(cacheData.value.deletedContactCleanupPendingPublicKeys.isEmpty())
    }

    @Test
    fun `cleanup retains the batch when drain inspection fails`() = test {
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(
                CONTACT_KEY to cachedPublishedContact(),
                OTHER_CONTACT_KEY to cachedPublishedContact(),
            ),
        )
        sut = createSut()
        whenever { paykitSdkService.linkedPeers() }
            .thenThrow(IllegalStateException("drain inspection failed"))

        val result = sut.removePublishedEndpointsForCleanup("test")

        assertTrue(result.isFailure)
        assertTrue(CONTACT_KEY in cacheData.value.contacts)
        assertTrue(OTHER_CONTACT_KEY in cacheData.value.contacts)
        assertTrue(cacheData.value.cleanupPending)
    }

    @Test
    fun `cleanup retains endpoint cache updated during remote removal`() = test {
        cacheData.value = PrivatePaykitCacheData(
            contacts = mapOf(CONTACT_KEY to cachedPublishedContact()),
        )
        sut = createSut()
        val cleanupStarted = CompletableDeferred<Unit>()
        val resumeCleanup = CompletableDeferred<Unit>()
        whenever { paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY)) }
            .doSuspendableAnswer {
                cleanupStarted.complete(Unit)
                resumeCleanup.await()
                privateListDeliveryReport(clearedCounterparties = listOf(CONTACT_KEY))
            }
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        }.thenReturn(resolution(resolvedEndpoint(MethodId.P2wpkh, PRIVATE_ADDRESS), version = 7uL))
        whenever(coreService.isAddressUsed(PRIVATE_ADDRESS)).thenReturn(false)

        val cleanup = async { sut.removePublishedEndpointsForCleanup("test") }
        cleanupStarted.await()
        sut.beginPaymentRequest(
            paymentRequest(acceptedEndpointIdentifiers = listOf(MethodId.P2wpkh.rawValue)),
        ).getOrThrow()
        resumeCleanup.complete(Unit)

        assertTrue(cleanup.await().isFailure)
        assertTrue(cacheData.value.contacts.getValue(CONTACT_KEY).remoteEndpoints.isNotEmpty())
        assertTrue(cacheData.value.cleanupPending)
    }

    @Test
    fun `cleanup isolates a failed contact while clearing successful contacts`() = test {
        for (failQueue in listOf(true, false)) {
            cacheData.value = PrivatePaykitCacheData(
                contacts = mapOf(
                    CONTACT_KEY to cachedPublishedContact(),
                    OTHER_CONTACT_KEY to cachedPublishedContact(),
                ),
            )
            sut = createSut()
            whenever(paykitSdkService.clearPrivatePaymentLists(listOf(CONTACT_KEY, OTHER_CONTACT_KEY))).thenReturn(
                privateListDeliveryReport(
                    clearedCounterparties = listOf(OTHER_CONTACT_KEY),
                    failedToQueue = if (failQueue) listOf(privateListSyncChange(CONTACT_KEY)) else emptyList(),
                    failedToDeliver = if (failQueue) {
                        emptyList()
                    } else {
                        listOf(PrivatePaymentListDeliveryFailure(CONTACT_KEY.removePrefix("pubky"), null, null, mock()))
                    },
                ),
            )

            val result = sut.removePublishedEndpointsForCleanup("test")

            assertTrue(result.isFailure)
            assertTrue(CONTACT_KEY in cacheData.value.contacts)
            assertTrue(OTHER_CONTACT_KEY !in cacheData.value.contacts)
            assertTrue(cacheData.value.cleanupPending)
        }
    }

    @Test
    fun `prepareSavedContacts records queued contacts when another contact cannot publish`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        whenever { addressReservationRepo.currentOrRotatedAddress(CONTACT_KEY) }
            .thenReturn(Result.failure(PrivatePaykitTestAppError("address unavailable")))
        whenever { addressReservationRepo.currentOrRotatedAddress(OTHER_CONTACT_KEY) }
            .thenReturn(Result.success(OTHER_PRIVATE_ADDRESS))
        whenever { paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any()) }.thenReturn(
            privateListDeliveryReport(queuedCounterparties = listOf(OTHER_CONTACT_KEY)),
        )

        val result = sut.prepareSavedContacts(listOf(CONTACT_KEY, OTHER_CONTACT_KEY))

        assertTrue(result.isSuccess)
        assertEquals(
            true,
            cacheData.value.contacts.getValue(OTHER_CONTACT_KEY).hasPublishedPrivatePaymentList,
        )
    }

    @Test
    fun `prepareSavedContacts does not require a cached contact record`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        whenever { paykitSdkService.contactRecord(CONTACT_KEY) }
            .thenThrow(IllegalStateException("contact unavailable"))
        whenever { addressReservationRepo.currentOrRotatedAddress(OTHER_CONTACT_KEY) }
            .thenReturn(Result.success(OTHER_PRIVATE_ADDRESS))
        whenever { paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any()) }.thenAnswer {
            privateListDeliveryReportForUpdates(it.getArgument(0))
        }

        val result = sut.prepareSavedContacts(listOf(CONTACT_KEY, OTHER_CONTACT_KEY))

        assertTrue(result.isSuccess)
        val captor = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verifyBlocking(paykitSdkService) { syncPrivatePaymentListsWithReservations(captor.capture(), eq(false)) }
        assertEquals(listOf(CONTACT_KEY, OTHER_CONTACT_KEY), captor.firstValue.map { it.counterparty })
    }

    @Test
    fun `prepareSavedContacts does not publish while cleanup is pending`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        cacheData.value = cacheData.value.copy(
            cleanupPending = true,
            deletedContactCleanupPendingPublicKeys = setOf(OTHER_CONTACT_KEY),
        )

        val result = sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true)

        assertTrue(result.isFailure)
        assertEquals(true, cacheData.value.cleanupPending)
        assertEquals(setOf(OTHER_CONTACT_KEY), cacheData.value.deletedContactCleanupPendingPublicKeys)
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
    }

    @Test
    fun `enabling returns before contact linking and repeated preparation is coalesced`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
        )
        val linkStarted = CompletableDeferred<Unit>()
        val resumeLink = CompletableDeferred<Unit>()
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)) doSuspendableAnswer {
            linkStarted.complete(Unit)
            resumeLink.await()
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKED, 1uL, null)
        }

        assertTrue(sut.enableSharingAndPrepareSavedContacts({ listOf(CONTACT_KEY) }).isSuccess)
        runCurrent()
        assertTrue(linkStarted.isCompleted)
        repeat(3) { sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow() }
        val preparation = async { sut.awaitContactPreparation() }
        runCurrent()
        assertFalse(preparation.isCompleted)
        resumeLink.complete(Unit)
        runCurrent()
        preparation.await()

        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(any(), eq(false))
        sut.closeAndClear()
    }

    @Test
    fun `payment option changes requeue an active contact publication`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
        )
        val publicationStarted = CompletableDeferred<Unit>()
        val resumePublication = CompletableDeferred<Unit>()
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), eq(false))) doSuspendableAnswer {
            if (!publicationStarted.isCompleted) {
                publicationStarted.complete(Unit)
                resumePublication.await()
            }
            privateListDeliveryReport()
        }
        sut.enableSharingAndPrepareSavedContacts({ listOf(CONTACT_KEY) }).getOrThrow()
        runCurrent()
        assertTrue(publicationStarted.isCompleted)
        sut.refreshKnownSavedContactEndpoints("payment options", requeueActive = true).getOrThrow()
        resumePublication.complete(Unit)
        runCurrent()
        sut.awaitContactPreparation()
        verify(paykitSdkService, times(2)).syncPrivatePaymentListsWithReservations(any(), eq(false))
        sut.closeAndClear()
    }

    @Test
    fun `a contact refused an address in the running batch is published with one after the scan`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        val refused = CompletableDeferred<Unit>()
        val resumeBatch = CompletableDeferred<Unit>()
        whenever { addressReservationRepo.currentOrRotatedAddress(CONTACT_KEY) }
            .thenReturn(Result.failure(OnchainWalletScanOwed()), Result.success(PRIVATE_ADDRESS))
        whenever(addressReservationRepo.currentOrRotatedAddress(OTHER_CONTACT_KEY)) doSuspendableAnswer {
            refused.complete(Unit)
            resumeBatch.await()
            Result.success(OTHER_PRIVATE_ADDRESS)
        }
        val published = mutableListOf<PrivatePaymentListReservationUpdateInput>()
        whenever { paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any()) }.thenAnswer {
            val updates = it.getArgument<List<PrivatePaymentListReservationUpdateInput>>(0)
            published += updates
            privateListDeliveryReportForUpdates(updates)
        }
        sut.enableSharingAndPrepareSavedContacts({ listOf(CONTACT_KEY, OTHER_CONTACT_KEY) }).getOrThrow()
        runCurrent()
        assertTrue(refused.isCompleted)

        // The scan ends while the batch still runs
        sut.refreshKnownSavedContactEndpoints("savings address available", requeueActive = true).getOrThrow()
        resumeBatch.complete(Unit)
        runCurrent()
        sut.awaitContactPreparation()

        assertTrue(published.any { it.counterparty == CONTACT_KEY && it.reservations.isNotEmpty() })
        sut.closeAndClear()
    }

    @Test
    fun `profile deletion stops preparation and avoids repeated withdrawal`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        beginProfileDeletion()
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY, OTHER_CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService, never()).ensureLinkWithPeer(any(), any(), any())

        sut.removeSavedContacts(listOf(CONTACT_KEY, OTHER_CONTACT_KEY)).getOrThrow()
        verify(paykitSdkService, never()).clearPrivatePaymentLists(any(), anyOrNull())
        verify(addressReservationRepo).removeContactAssignments(setOf(CONTACT_KEY, OTHER_CONTACT_KEY))

        endProfileDeletion()
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)
        sut.closeAndClear()
    }

    @Test
    fun `deferred private Lightning refresh survives cleanup and failed publication`() = test {
        preparePrivateLightningContact()
        beginProfileDeletion()
        clearInvocations(paykitSdkService, pubkyService)
        sut.refreshKnownSavedContactEndpoints("channel ready", forceRefreshLightning = true).getOrThrow()
        verifyNoInteractions(paykitSdkService, pubkyService)

        whenever(paykitSdkService.clearPrivatePaymentLists(any(), anyOrNull()))
            .thenAnswer { throw AppError("cleanup unavailable") }
        assertTrue(sut.removePublishedEndpointsForCleanup("profile deletion").isFailure)
        endProfileDeletion()
        settingsData.update { it.copy(sharesPrivatePaykitEndpoints = false) }
        sut.refreshKnownSavedContactEndpoints("foreground").getOrThrow()
        runCurrent()
        verify(lightningRepo).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)

        settingsData.update { it.copy(sharesPrivatePaykitEndpoints = true) }
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any())).thenReturn(
            privateListDeliveryReport(failedToQueue = listOf(privateListSyncChange(CONTACT_KEY))),
        )
        sut.enableSharingAndPrepareSavedContacts({ listOf(CONTACT_KEY) }).getOrThrow()
        runCurrent()
        verify(lightningRepo, times(2)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)

        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any())).thenReturn(
            privateListDeliveryReport(queuedCounterparties = listOf(CONTACT_KEY)),
        )
        sut.refreshKnownSavedContactEndpoints("foreground").getOrThrow()
        runCurrent()
        verify(lightningRepo, times(3)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        sut.refreshKnownSavedContactEndpoints("foreground").getOrThrow()
        runCurrent()
        verify(lightningRepo, times(3)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        val publications = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verify(paykitSdkService, times(3)).syncPrivatePaymentListsWithReservations(publications.capture(), eq(false))
        assertEquals(CONTACT_KEY, publications.secondValue.single().counterparty)
        assertEquals(MethodId.Bolt11.rawValue, publications.secondValue.single().reservations.single().identifier)
        sut.closeAndClear()
    }

    @Test
    fun `private Lightning preparation failure does not publish a partial replacement`() = test {
        preparePrivateLightningContact()
        settingsData.update { it.copy(publicPaykitOnchainEnabled = true) }
        clearInvocations(paykitSdkService)
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.failure(AppError("invoice unavailable")))
        sut.refreshKnownSavedContactEndpoints("channel ready", forceRefreshLightning = true).getOrThrow()
        runCurrent()
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())

        val refreshedInvoice = "lnbcrt1refreshed"
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.success(refreshedInvoice))
        whenever(coreService.decode(refreshedInvoice))
            .thenReturn(Scanner.Lightning(lightningInvoice(refreshedInvoice, byteArrayOf(8, 8, 8))))
        sut.refreshKnownSavedContactEndpoints("foreground").getOrThrow()
        runCurrent()
        val publication = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(publication.capture(), eq(false))
        val invoices = publication.firstValue.single().reservations.filter { it.identifier == MethodId.Bolt11.rawValue }
        assertEquals(PublicPaykitRepo.serializePayload(refreshedInvoice), invoices.single().payload)
        sut.closeAndClear()
    }

    @Test
    fun `private Lightning invoice paid through Spark is replaced`() = test {
        preparePrivateLightningContact()
        val refreshedInvoice = "lnbcrt1refreshed"
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.success(refreshedInvoice))
        whenever(coreService.decode(refreshedInvoice))
            .thenReturn(Scanner.Lightning(lightningInvoice(refreshedInvoice, byteArrayOf(8, 8, 8))))
        whenever(sparkRepo.receivedLightningPaymentHashes()).thenReturn(setOf("090909"))
        clearInvocations(paykitSdkService)

        sut.refreshKnownSavedContactEndpoints("foreground").getOrThrow()
        runCurrent()

        val publication = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(publication.capture(), eq(false))
        assertEquals(
            PublicPaykitRepo.serializePayload(refreshedInvoice),
            publication.firstValue.single().reservations.single().payload,
        )
        sut.closeAndClear()
    }

    @Test
    fun `received payment reconciliation rotates a private invoice paid through Spark`() = test {
        preparePrivateLightningContact()
        val refreshedInvoice = "lnbcrt1refreshed"
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.success(refreshedInvoice))
        whenever(coreService.decode(refreshedInvoice))
            .thenReturn(Scanner.Lightning(lightningInvoice(refreshedInvoice, byteArrayOf(8, 8, 8))))
        whenever(sparkRepo.receivedLightningPaymentHashes()).thenReturn(setOf("090909"))
        clearInvocations(paykitSdkService)

        sut.reconcileReceivedPayments().getOrThrow()
        runCurrent()

        val publication = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(publication.capture(), eq(false))
        assertEquals(
            PublicPaykitRepo.serializePayload(refreshedInvoice),
            publication.firstValue.single().reservations.single().payload,
        )
        sut.closeAndClear()
    }

    @Test
    fun `forced private Lightning refresh includes contacts loaded later`() = test {
        preparePrivateLightningContact()
        sut.scheduleSavedContactPreparation(emptyList()).getOrThrow()
        runCurrent()
        sut.refreshKnownSavedContactEndpoints("channel usable", forceRefreshLightning = true).getOrThrow()
        runCurrent()

        val refreshedInvoice = "lnbcrt1refreshed"
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.success(refreshedInvoice))
        whenever(coreService.decode(refreshedInvoice))
            .thenReturn(Scanner.Lightning(lightningInvoice(refreshedInvoice, byteArrayOf(8, 8, 8))))
        clearInvocations(paykitSdkService)
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        sut.awaitContactPreparation()

        val publication = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(publication.capture(), eq(false))
        assertEquals(
            PublicPaykitRepo.serializePayload(refreshedInvoice),
            publication.firstValue.single().reservations.single().payload,
        )
        verify(lightningRepo, times(2)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        sut.awaitContactPreparation()
        verify(lightningRepo, times(2)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        sut.closeAndClear()
    }

    @Test
    fun `deferred private Lightning refresh cannot consume a newer request during publication`() = test {
        preparePrivateLightningContact()
        val publicationStarted = CompletableDeferred<Unit>()
        val resumePublication = CompletableDeferred<Unit>()
        var holdPublication = true
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any())).doSuspendableAnswer {
            if (holdPublication) {
                holdPublication = false
                publicationStarted.complete(Unit)
                resumePublication.await()
            }
            privateListDeliveryReport(queuedCounterparties = listOf(CONTACT_KEY))
        }
        sut.refreshKnownSavedContactEndpoints("channel ready", forceRefreshLightning = true).getOrThrow()
        runCurrent()
        assertTrue(publicationStarted.isCompleted)
        sut.refreshKnownSavedContactEndpoints("channel usable", forceRefreshLightning = true).getOrThrow()
        resumePublication.complete(Unit)
        runCurrent()
        sut.awaitContactPreparation()

        verify(lightningRepo, times(3)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        sut.refreshKnownSavedContactEndpoints("foreground").getOrThrow()
        runCurrent()
        verify(lightningRepo, times(3)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        sut.closeAndClear()
    }

    @Test
    fun `deferred private Lightning refresh does not follow a replaced sign in`() = test {
        preparePrivateLightningContact()
        sut.scheduleSavedContactPreparation(emptyList()).getOrThrow()
        runCurrent()
        var isCurrent = true
        beginProfileDeletion()
        sut.refreshKnownSavedContactEndpoints(
            "channel ready",
            forceRefreshLightning = true,
            isStillCurrent = { isCurrent },
        ).getOrThrow()
        isCurrent = false
        endProfileDeletion()
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()

        verify(lightningRepo).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        sut.closeAndClear()
    }

    @Test
    fun `deferred private Lightning refresh only retries peers that failed to queue`() = test {
        val keys = listOf(CONTACT_KEY, OTHER_CONTACT_KEY)
        preparePrivateLightningContact(keys)
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any())).thenReturn(
            privateListDeliveryReport(
                queuedCounterparties = listOf(CONTACT_KEY),
                failedToQueue = listOf(privateListSyncChange(OTHER_CONTACT_KEY)),
            ),
        )
        sut.refreshKnownSavedContactEndpoints("channel ready", forceRefreshLightning = true).getOrThrow()
        runCurrent()
        verify(lightningRepo, times(4)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)

        val refreshedInvoice = "lnbcrt1refreshed"
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.success(refreshedInvoice))
        whenever(coreService.decode(refreshedInvoice))
            .thenReturn(Scanner.Lightning(lightningInvoice(refreshedInvoice, byteArrayOf(8, 8, 8))))
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any())).thenReturn(
            privateListDeliveryReport(queuedCounterparties = keys),
        )
        clearInvocations(paykitSdkService)
        sut.scheduleSavedContactPreparation(keys).getOrThrow()
        runCurrent()
        verify(lightningRepo, times(5)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        val publication = argumentCaptor<List<PrivatePaymentListReservationUpdateInput>>()
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(publication.capture(), eq(false))
        assertEquals(
            mapOf(CONTACT_KEY to PRIVATE_BOLT11, OTHER_CONTACT_KEY to refreshedInvoice)
                .mapValues { PublicPaykitRepo.serializePayload(it.value) },
            publication.firstValue.associate { it.counterparty to it.reservations.single().payload },
        )
        sut.refreshKnownSavedContactEndpoints("foreground").getOrThrow()
        runCurrent()
        verify(lightningRepo, times(5)).createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true)
        sut.closeAndClear()
    }

    @Test
    fun `profile deletion records received invoices without rotating private endpoints`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = true,
            publicPaykitOnchainEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.success(PRIVATE_BOLT11))
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
        beginProfileDeletion()
        clearInvocations(paykitSdkService)

        sut.handleReceivedPayment("090909").getOrThrow()

        assertEquals(CONTACT_KEY, sut.contactPublicKeyForPrivateInvoicePaymentHash("090909"))
        assertEquals(listOf("090909"), cacheData.value.contacts.getValue(CONTACT_KEY).receivedInvoicePaymentHashes)
        verifyNoInteractions(paykitSdkService)
        endProfileDeletion()
        sut.refreshKnownSavedContactEndpoints("deletion ended").getOrThrow()
        runCurrent()
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(any(), eq(false))
        sut.closeAndClear()
    }

    @Test
    fun `profile deletion defers onchain rotation until the retained contacts resume`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
        whenever(addressReservationRepo.contactsWithUsedReservedAddresses()).thenReturn(listOf(CONTACT_KEY))
        whenever(addressReservationRepo.currentContactPublicKeyForReservedAddress(PRIVATE_ADDRESS))
            .thenReturn(CONTACT_KEY)
        beginProfileDeletion()
        clearInvocations(paykitSdkService)

        sut.handleOnchainActivity().getOrThrow()
        sut.handleOnchainActivity(listOf(PRIVATE_ADDRESS)).getOrThrow()

        verifyNoInteractions(paykitSdkService)
        endProfileDeletion()
        sut.refreshKnownSavedContactEndpoints("deletion ended").getOrThrow()
        runCurrent()
        verify(paykitSdkService).syncPrivatePaymentListsWithReservations(any(), eq(false))
        sut.closeAndClear()
    }

    @Test
    fun `private publication rechecks deletion generation after final identity lookup`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
        whenever(addressReservationRepo.contactsWithUsedReservedAddresses()).thenReturn(listOf(CONTACT_KEY))
        var prepared = false
        whenever(addressReservationRepo.currentOrRotatedAddress(CONTACT_KEY)).thenAnswer {
            prepared = true
            Result.success(PRIVATE_ADDRESS)
        }
        val identityStarted = CompletableDeferred<Unit>()
        val resumeIdentity = CompletableDeferred<Unit>()
        whenever(pubkyService.currentPublicKey()).doSuspendableAnswer {
            if (prepared) {
                identityStarted.complete(Unit)
                resumeIdentity.await()
            }
            OWN_KEY
        }
        clearInvocations(paykitSdkService)
        val rotation = async { sut.handleOnchainActivity() }
        runCurrent()
        assertTrue(identityStarted.isCompleted)
        beginProfileDeletion()
        endProfileDeletion()
        resumeIdentity.complete(Unit)
        rotation.await().getOrThrow()
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
        sut.closeAndClear()
    }

    @Test
    fun `invalidated publication eligibility cannot fall back to new link preparation`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        val settingsStarted = CompletableDeferred<Unit>()
        val resumeSettings = CompletableDeferred<Unit>()
        whenever(settingsStore.data).thenReturn(
            flow {
                if (!settingsStarted.isCompleted) {
                    settingsStarted.complete(Unit)
                    resumeSettings.await()
                }
                emit(settingsData.value)
            }
        )
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        assertTrue(settingsStarted.isCompleted)
        beginProfileDeletion()
        sut.removePublishedEndpointsForCleanup("profile deletion").getOrThrow()
        assertFalse(cacheData.value.cleanupPending)
        clearInvocations(paykitSdkService)
        resumeSettings.complete(Unit)
        runCurrent()
        sut.awaitContactPreparation()

        verifyNoInteractions(paykitSdkService)
        endProfileDeletion()
        sut.closeAndClear()
    }

    @Test
    fun `cleanup stops a stalled preparation before later contacts are visited`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        val linkStarted = CompletableDeferred<Unit>()
        val resumeLink = CompletableDeferred<Unit>()
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)) doSuspendableAnswer {
            linkStarted.complete(Unit)
            resumeLink.await()
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKED, 1uL, null)
        }
        val publication = async {
            sut.prepareSavedContacts(listOf(CONTACT_KEY, OTHER_CONTACT_KEY), requireImmediatePublication = true)
        }
        runCurrent()
        assertTrue(linkStarted.isCompleted)

        sut.removePublishedEndpointsForCleanup("test").getOrThrow()
        resumeLink.complete(Unit)
        runCurrent()

        assertTrue(publication.await().isFailure)
        verify(paykitSdkService, never()).ensureLinkWithPeer(OTHER_CONTACT_KEY)
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
        sut.closeAndClear()
    }

    @Test
    fun `preparation drops contacts removed while linking`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        val resumeLink = CompletableDeferred<Unit>()
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)) doSuspendableAnswer {
            resumeLink.await()
            LinkedPeerHandshakeReport(CONTACT_KEY, LinkedPeerState.LINKED, 1uL, null)
        }
        sut.scheduleSavedContactPreparation(listOf(CONTACT_KEY)).getOrThrow()
        runCurrent()
        sut.removeSavedContact(CONTACT_KEY).getOrThrow()
        resumeLink.complete(Unit)
        runCurrent()

        verify(addressReservationRepo, never()).currentOrRotatedAddress(CONTACT_KEY)
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
        sut.closeAndClear()
    }

    @Test
    fun `unavailable contacts are retried after a cooldown`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY))
            .thenAnswer { throw PaykitException.NotFound("not_found", "No App Registry") }
        repeat(3) { sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow() }
        verify(paykitSdkService).ensureLinkWithPeer(CONTACT_KEY)

        whenever(clock.now()).thenReturn(Instant.fromEpochSeconds(NOW_SECONDS + 301))
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        verify(paykitSdkService, times(2)).ensureLinkWithPeer(CONTACT_KEY)
        sut.closeAndClear()
    }

    @Test
    fun `transport failures only defer contacts without a handshake after advancement`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        var state: LinkedPeerState? = null
        var nextState: LinkedPeerState? = null
        whenever(paykitSdkService.linkedPeers()).thenAnswer {
            state?.let { listOf(linkedPeer(CONTACT_KEY, it)) } ?: emptyList<LinkedPeerRecord>()
        }
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY)).thenAnswer {
            state = nextState
            throw PaykitException.Transport("offline", "Unavailable homeserver")
        }
        val states = listOf(
            null,
            LinkedPeerState.NOT_LINKED,
            LinkedPeerState.LINKING,
            LinkedPeerState.RECOVERY_REQUIRED,
        )
        for (stateAfterFailure in states) {
            sut = createSut()
            state = null
            nextState = null

            sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
            nextState = stateAfterFailure
            sut.prepareSavedContacts(listOf(CONTACT_KEY), requireImmediatePublication = true).getOrThrow()
            advanceTimeBy(1_000)
            runCurrent()
            sut.closeAndClear()

            val hasNoHandshake = stateAfterFailure == null || stateAfterFailure == LinkedPeerState.NOT_LINKED
            val expectedAttempts = if (hasNoHandshake) 2 else 3
            verify(paykitSdkService, times(expectedAttempts)).ensureLinkWithPeer(CONTACT_KEY)
            clearInvocations(paykitSdkService)
        }
    }

    @Test
    fun `removed contacts do not retain unavailable link cooldown`() = test {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(paykitSdkService.ensureLinkWithPeer(CONTACT_KEY))
            .thenAnswer { throw PaykitException.NotFound("not_found", "No App Registry") }

        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        sut.removeSavedContact(CONTACT_KEY).getOrThrow()
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        sut.prepareSavedContacts(emptyList()).getOrThrow()
        sut.prepareSavedContacts(listOf(CONTACT_KEY)).getOrThrow()
        sut.closeAndClear()

        verify(paykitSdkService, times(3)).ensureLinkWithPeer(CONTACT_KEY)
    }

    @Test
    fun `closeAndClear clears SDK state`() = test {
        val result = sut.closeAndClear()

        assertTrue(result.isSuccess)
        verifyBlocking(paykitSdkService) { clearState() }
        assertTrue(cacheData.value.contacts.isEmpty())
    }

    @Test
    fun `beginSavedContactPayment waits for the private link while Noise link is not established`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.NO_ENDPOINT,
                state = PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT,
                linkState = LinkedPeerState.LINKING,
                version = null,
            ),
        )

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        sut.closeAndClear()
    }

    @Test
    fun `beginSavedContactPayment pays public endpoints only without any private payment path`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever { paykitSdkService.hasPaykitNoiseKeyAuthorization(CONTACT_KEY) }.thenReturn(false)

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.Opened("bitcoin:bcrt1qpublic"), result)
        verifyBlocking(publicPaykitRepo) { beginPayment(CONTACT_KEY) }
        verifyBlocking(paykitSdkService, never()) {
            prepareAndResolvePrivateContactPayment(any(), anyOrNull(), anyOrNull())
        }
    }

    @Test
    fun `beginSavedContactPayment pays a contact without private records publicly for a public-only identity`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever(paykitSdkService.identityStatus())
            .thenReturn(IdentityStatus(OWN_KEY, PubkyIdentityCapability.PUBLIC_ONLY))

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.Opened("bitcoin:bcrt1qpublic"), result)
        verifyBlocking(publicPaykitRepo) { beginPayment(CONTACT_KEY) }
        verifyBlocking(paykitSdkService, never()) {
            prepareAndResolvePrivateContactPayment(any(), anyOrNull(), anyOrNull())
        }
        verifyBlocking(paykitSdkService, never()) { hasPaykitNoiseKeyAuthorization(any()) }
    }

    @Test
    fun `beginSavedContactPayment fails for a public-only identity when the contact has private state`() = test {
        cacheData.update {
            PrivatePaykitCacheData(
                contacts = mapOf(CONTACT_KEY to PrivatePaykitContactCacheData(consumedPrivatePaymentListVersion = 3uL)),
            )
        }
        sut = createSut()
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever(paykitSdkService.identityStatus())
            .thenReturn(IdentityStatus(OWN_KEY, PubkyIdentityCapability.PUBLIC_ONLY))

        val result = sut.beginSavedContactPayment(CONTACT_KEY)

        assertEquals(PublicPaykitError.SessionNotActive, result.exceptionOrNull())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        verifyBlocking(paykitSdkService, never()) {
            prepareAndResolvePrivateContactPayment(any(), anyOrNull(), anyOrNull())
        }
        verifyBlocking(paykitSdkService, never()) { hasPaykitNoiseKeyAuthorization(any()) }
    }

    @Test
    fun `beginSavedContactPayment fails for a public-only identity when the contact has a linked peer`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever(paykitSdkService.linkedPeers())
            .thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.NOT_LINKED)))
        whenever(paykitSdkService.identityStatus())
            .thenReturn(IdentityStatus(OWN_KEY, PubkyIdentityCapability.PUBLIC_ONLY))

        val result = sut.beginSavedContactPayment(CONTACT_KEY)

        assertEquals(PublicPaykitError.SessionNotActive, result.exceptionOrNull())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        verifyBlocking(paykitSdkService, never()) { hasPaykitNoiseKeyAuthorization(any()) }
    }

    @Test
    fun `beginSavedContactPayment keeps a signed out or unknown identity on the contact decision`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.NO_ENDPOINT,
                state = PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT,
                linkState = LinkedPeerState.LINKING,
                version = null,
            ),
        )

        try {
            for (capability in listOf(PubkyIdentityCapability.SIGNED_OUT, PubkyIdentityCapability.UNKNOWN)) {
                whenever(paykitSdkService.identityStatus()).thenReturn(IdentityStatus(OWN_KEY, capability))

                val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

                assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result, "Capability '$capability'")
            }
            verifyBlocking(paykitSdkService, times(2)) { prepareAndResolvePrivateContactPayment(CONTACT_KEY, null) }
            verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `beginSavedContactPayment fails for a saved contact when this identity has no public key`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever(paykitSdkService.identityStatus())
            .thenReturn(IdentityStatus(null, PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))

        val result = sut.beginSavedContactPayment(CONTACT_KEY)

        assertEquals(PublicPaykitError.SessionNotActive, result.exceptionOrNull())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginSavedContactPayment pays an unsaved key publicly without a contact lookup when there is no identity`() =
        test {
            for (identity in listOf(null, IdentityStatus(null, PubkyIdentityCapability.SIGNED_OUT))) {
                whenever(paykitSdkService.identityStatus()).thenReturn(identity)

                val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

                assertEquals(PublicPaykitPaymentResult.Opened("bitcoin:bcrt1qpublic"), result)
            }
            verifyBlocking(publicPaykitRepo, times(2)) { beginPayment(CONTACT_KEY) }
            verifyBlocking(paykitSdkService, never()) { contactRecord(any()) }
        }

    @Test
    fun `beginSavedContactPayment does not register a saved contact while the profile is being deleted`() = test {
        whenever(paykitSdkService.contactRecord(CONTACT_KEY)).thenReturn(contactRecord(CONTACT_KEY))
        whenever(paykitSdkService.hasPaykitNoiseKeyAuthorization(CONTACT_KEY)).thenReturn(false)
        val pause = sut.beginProfileDeletion()

        repeat(2) {
            val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()
            assertEquals(PublicPaykitPaymentResult.Opened("bitcoin:bcrt1qpublic"), result)
        }

        verifyBlocking(paykitSdkService, times(2)) { contactRecord(CONTACT_KEY) }
        sut.endProfileDeletion(pause)
    }

    @Test
    fun `beginSavedContactPayment waits for the link when private details exist but none is payable yet`() = test {
        whenever(paykitSdkService.contactRecord(CONTACT_KEY)).thenReturn(contactRecord(CONTACT_KEY))
        val unestablished = listOf(
            null,
            LinkedPeerState.NOT_LINKED,
            LinkedPeerState.LINKING,
            LinkedPeerState.RECOVERY_REQUIRED,
        )

        for (linkState in unestablished + LinkedPeerState.LINKED) {
            whenever {
                paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
            }.thenReturn(
                resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL, linkState = linkState),
            )
            clearInvocations(pubkyService)
            try {
                val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

                if (linkState in unestablished) {
                    assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result, "Link state '$linkState'")
                    verifyBlocking(pubkyService) { currentPublicKey() }
                } else {
                    assertEquals(PublicPaykitPaymentResult.NotOpened, result)
                    verifyBlocking(pubkyService, never()) { currentPublicKey() }
                }
            } finally {
                sut.closeAndClear()
            }
        }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginSavedContactPayment fails without public payment when this identity cannot be read`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        var failure: Throwable? = PaykitException.Transport("transport", "Connection unavailable")
        whenever(paykitSdkService.identityStatus()).doSuspendableAnswer {
            failure?.let { throw it }
            null
        }

        val unreadable = sut.beginSavedContactPayment(CONTACT_KEY)

        assertIs<PaykitException.Transport>(unreadable.exceptionOrNull())

        failure = null
        val missing = sut.beginSavedContactPayment(CONTACT_KEY)

        assertEquals(PublicPaykitError.SessionNotActive, missing.exceptionOrNull())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        verifyBlocking(paykitSdkService, never()) {
            prepareAndResolvePrivateContactPayment(any(), anyOrNull(), anyOrNull())
        }
    }

    @Test
    fun `beginSavedContactPayment fails without public payment when the authorization lookup fails`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever(paykitSdkService.hasPaykitNoiseKeyAuthorization(CONTACT_KEY)).doSuspendableAnswer {
            throw PaykitException.Transport("transport", "Connection unavailable")
        }

        val result = sut.beginSavedContactPayment(CONTACT_KEY)

        assertIs<PaykitException.Transport>(result.exceptionOrNull())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        verifyBlocking(paykitSdkService, never()) {
            prepareAndResolvePrivateContactPayment(any(), anyOrNull(), anyOrNull())
        }
    }

    @Test
    fun `beginSavedContactPayment keeps a contact with past private payments on the private path`() = test {
        cacheData.update {
            PrivatePaykitCacheData(
                contacts = mapOf(CONTACT_KEY to PrivatePaykitContactCacheData(consumedPrivatePaymentListVersion = 3uL)),
            )
        }
        sut = createSut()
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever { paykitSdkService.hasPaykitNoiseKeyAuthorization(CONTACT_KEY) }.thenReturn(false)
        whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKING)))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, 3uL)
        }.thenThrow(IllegalStateException("private unavailable"))

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        verifyBlocking(paykitSdkService, never()) { hasPaykitNoiseKeyAuthorization(any()) }
        sut.closeAndClear()
    }

    @Test
    fun `beginSavedContactPayment keeps a contact with an unlinked peer record on the private path`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever { paykitSdkService.hasPaykitNoiseKeyAuthorization(CONTACT_KEY) }.thenReturn(false)
        whenever(paykitSdkService.linkedPeers())
            .thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.NOT_LINKED)))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.NO_ENDPOINT,
                state = PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT,
                linkState = LinkedPeerState.NOT_LINKED,
                version = null,
            ),
        )

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        sut.closeAndClear()
    }

    @Test
    fun `beginSavedContactPayment keeps a saved contact on the private path before contact sync`() = test {
        whenever { paykitSdkService.contactRecord(CONTACT_KEY) }.thenReturn(contactRecord(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.NO_ENDPOINT,
                state = PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT,
                linkState = null,
                version = null,
            ),
        )

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        verifyBlocking(paykitSdkService) { prepareAndResolvePrivateContactPayment(CONTACT_KEY, null) }
        sut.closeAndClear()
    }

    @Test
    fun `beginSavedContactPayment fails without public payment when the saved contact lookup fails`() = test {
        whenever(paykitSdkService.contactRecord(CONTACT_KEY)).doSuspendableAnswer {
            throw PaykitException.SharedStateBusy("shared_state_busy", "Contacts are busy")
        }

        val result = sut.beginSavedContactPayment(CONTACT_KEY)

        assertIs<PaykitException.SharedStateBusy>(result.exceptionOrNull())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        verifyBlocking(paykitSdkService, never()) {
            prepareAndResolvePrivateContactPayment(any(), anyOrNull(), anyOrNull())
        }
    }

    @Test
    fun `beginSavedContactPayment pays an unsaved profile through public endpoints`() = test {
        whenever { paykitSdkService.contactRecord(CONTACT_KEY) }.thenReturn(null)

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.Opened("bitcoin:bcrt1qpublic"), result)
        verifyBlocking(publicPaykitRepo) { beginPayment(CONTACT_KEY) }
        verifyBlocking(paykitSdkService, never()) {
            prepareAndResolvePrivateContactPayment(any(), anyOrNull(), anyOrNull())
        }
    }

    @Test
    fun `beginSavedContactPayment reports no endpoint when a linked contact has no private list`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.NO_ENDPOINT,
                state = PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT,
                linkState = LinkedPeerState.LINKED,
                version = null,
            ),
        )

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.NoEndpoint, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginSavedContactPayment uses cached private resolution without live SDK session`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever(paykitSdkService.hasPrivatePaymentAccess()).thenReturn(false)
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL))
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(
            PublicPaykitPaymentResult.Opened(
                paymentRequest = PRIVATE_BOLT11,
                privatePaymentContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        PRIVATE_BOLT11,
                        rawPayload = PublicPaykitRepo.serializePayload(PRIVATE_BOLT11),
                        appId = "bitkit"
                    )
                ),
            ),
            result,
        )
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginSavedContactPayment resolves before starting local endpoint publication`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        clearInvocations(paykitSdkService)
        val releaseResolution = CompletableDeferred<Unit>()
        val publishStarted = CompletableDeferred<Unit>()
        val stalledPublish = CompletableDeferred<Unit>()
        whenever { paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any()) }.doSuspendableAnswer {
            publishStarted.complete(Unit)
            stalledPublish.await()
            privateListDeliveryReport(queuedCounterparties = listOf(CONTACT_KEY))
        }
        whenever(paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)).doSuspendableAnswer {
            releaseResolution.await()
            resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL)
        }
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))

        val payment = async { sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow() }
        runCurrent()
        verify(paykitSdkService, never()).syncPrivatePaymentListsWithReservations(any(), any())
        releaseResolution.complete(Unit)
        val result = payment.await()

        assertIs<PublicPaykitPaymentResult.Opened>(result)
        publishStarted.await()
        stalledPublish.complete(Unit)
    }

    @Test
    fun `beginSavedContactPayment runs one endpoint publish per contact at a time`() = test {
        settingsData.value = SettingsData(
            publicPaykitUsdtEnabled = false,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        val publishStarted = CompletableDeferred<Unit>()
        val stalledPublish = CompletableDeferred<Unit>()
        var publishes = 0
        whenever { paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any()) }.doSuspendableAnswer {
            publishes += 1
            publishStarted.complete(Unit)
            stalledPublish.await()
            privateListDeliveryReport(queuedCounterparties = listOf(CONTACT_KEY))
        }
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL))
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))

        sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()
        publishStarted.await()
        sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()
        sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()
        stalledPublish.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, publishes)
    }

    @Test
    fun `beginSavedContactPayment opens private endpoint with its list version`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL))
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(
            PublicPaykitPaymentResult.Opened(
                paymentRequest = PRIVATE_BOLT11,
                privatePaymentContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        PRIVATE_BOLT11,
                        rawPayload = PublicPaykitRepo.serializePayload(PRIVATE_BOLT11),
                        appId = "bitkit"
                    )
                ),
            ),
            result,
        )
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `USDT only private contacts retain their endpoint and list version`() = test {
        val address = "0x1111111111111111111111111111111111111111"
        Mockito.mockStatic(Class.forName("com.synonym.bitkitcore.Bitkitcore_androidKt")).use { core ->
            core.`when`<UsdtPaymentRequest> { usdtParsePaymentRequest(address) }
                .thenReturn(UsdtPaymentRequest(address, null, null))
            val endpoint = PaykitUsdt.endpoint(address).copy(appId = "bitkit")
            sut.prepareSavedContacts(listOf(CONTACT_KEY))
            whenever {
                paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
            }.thenReturn(
                resolution(
                    PaykitResolvedPaymentEndpoint(
                        appId = "bitkit",
                        identifier = endpoint.methodId.rawValue,
                        payload = endpoint.rawPayload,
                    ),
                    version = 7uL,
                )
            )

            val result = assertIs<PublicPaykitPaymentResult.Opened>(
                sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()
            )

            assertEquals(listOf(endpoint), result.endpoints)
            assertEquals(PaykitUsdt.paymentUri(address), result.paymentRequest)
            assertEquals(7uL, result.privatePaymentContext?.paymentListVersion)
            verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        }
    }

    @Test
    fun `beginSavedContactPayment never falls back while linked recovery is pending`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.NO_ENDPOINT,
                state = PrivatePaymentResolutionState.RECOVERY_PENDING,
                linkState = LinkedPeerState.RECOVERY_REQUIRED,
                version = null,
            ),
        )

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginPaymentRequest waits for a linking peer before opening cached details`() = test {
        val request = paymentRequest()
        whenever(
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        ).thenReturn(
            resolution(
                resolvedEndpoint(MethodId.Bolt11, SERVER_PRIVATE_BOLT11),
                version = 7uL,
                linkState = LinkedPeerState.LINKING,
            ),
            resolution(
                resolvedEndpoint(MethodId.Bolt11, SERVER_PRIVATE_BOLT11),
                version = 7uL,
                linkState = LinkedPeerState.LINKED,
            ),
        )
        whenever(coreService.decode(SERVER_PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(SERVER_PRIVATE_BOLT11, byteArrayOf(8, 8, 8))))

        val pending = sut.beginPaymentRequest(request).getOrThrow()
        val opened = sut.beginPaymentRequest(request).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, pending)
        assertEquals(
            PublicPaykitPaymentResult.Opened(
                paymentRequest = SERVER_PRIVATE_BOLT11,
                privatePaymentContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        SERVER_PRIVATE_BOLT11,
                        rawPayload = PublicPaykitRepo.serializePayload(SERVER_PRIVATE_BOLT11),
                        appId = "bitkit"
                    )
                ),
            ),
            opened,
        )
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginPaymentRequest rejects cached details when the peer is not linked`() = test {
        val request = paymentRequest()
        whenever(
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        ).thenReturn(
            resolution(
                resolvedEndpoint(MethodId.Bolt11, SERVER_PRIVATE_BOLT11),
                version = 7uL,
                linkState = null,
            ),
        )

        val result = sut.beginPaymentRequest(request).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.NoEndpoint, result)
        verify(coreService, never()).decode(any())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginPaymentRequest keeps failing when preparation fails while the peer is not linked yet`() = test {
        val request = paymentRequest()
        whenever(
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        ).doSuspendableAnswer {
            throw PaykitException.Transport("transport", "Connection unavailable")
        }

        try {
            for (linkState in listOf(LinkedPeerState.NOT_LINKED, LinkedPeerState.LINKING)) {
                whenever(paykitSdkService.linkedPeers()).thenReturn(listOf(linkedPeer(CONTACT_KEY, linkState)))

                val result = sut.beginPaymentRequest(request)

                assertIs<PaykitException.Transport>(result.exceptionOrNull(), "Link state '$linkState'")
            }
            verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        } finally {
            sut.closeAndClear()
        }
    }

    @Test
    fun `beginPaymentRequest keeps typed recovery failures pending`() = test {
        val request = paymentRequest()
        whenever(
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        ).doSuspendableAnswer {
            throw PaykitException.RecoveryRequired("recovery_required", "Handshake is in progress")
        }

        val result = sut.beginPaymentRequest(request).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginSavedContactPayment retries a newer private list without public fallback`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.WAITING_FOR_UPDATED_PAYMENT_LIST,
                state = PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT,
                linkState = LinkedPeerState.LINKED,
                version = null,
            ),
            resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL),
        )
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(
            PublicPaykitPaymentResult.Opened(
                paymentRequest = PRIVATE_BOLT11,
                privatePaymentContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        PRIVATE_BOLT11,
                        rawPayload = PublicPaykitRepo.serializePayload(PRIVATE_BOLT11),
                        appId = "bitkit"
                    )
                ),
            ),
            result,
        )
        verifyBlocking(paykitSdkService, times(2)) {
            prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginSavedContactPayment waits for the private link after failure when Noise link is absent`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenThrow(IllegalStateException("private unavailable"))

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        sut.closeAndClear()
    }

    @Test
    fun `beginSavedContactPayment waits for link recovery when a linked contact requires it`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever(paykitSdkService.linkedPeers())
            .thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.doSuspendableAnswer {
            throw PaykitException.RecoveryRequired("recovery_required", "Handshake is in progress")
        }

        val result = sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.PrivateLinkPending, result)
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
        sut.closeAndClear()
    }

    @Test
    fun `beginSavedContactPayment propagates failure when Noise link exists`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenThrow(IllegalStateException("private unavailable"))
        whenever(paykitSdkService.linkedPeers())
            .thenReturn(listOf(linkedPeer(CONTACT_KEY, LinkedPeerState.LINKED)))

        assertFailsWith<IllegalStateException> {
            sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()
        }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `consumePrivatePaymentList persists version clears list and rejects reuse`() = test {
        val context = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL)

        sut.consumePrivatePaymentList(CONTACT_KEY, context).getOrThrow()

        assertEquals(
            7uL,
            cacheData.value.contacts.getValue(CONTACT_KEY)
                .consumedPrivatePaymentListVersion,
        )
        assertFailsWith<PrivatePaykitError.PaymentListAlreadyConsumed> {
            sut.consumePrivatePaymentList(CONTACT_KEY, context).getOrThrow()
        }
    }

    @Test
    fun `unsent hardware release preserves previously consumed boundary`() = test {
        sut.consumePrivatePaymentList(CONTACT_KEY, PrivatePaykitPaymentContext(emptyMap(), 6uL)).getOrThrow()
        sut.consumePrivatePaymentList(CONTACT_KEY, PrivatePaykitPaymentContext(emptyMap(), 7uL)).getOrThrow()
        sut.releasePrivatePaymentListVersion(CONTACT_KEY, 7uL, 6uL).getOrThrow()
        assertEquals(6uL, cacheData.value.contacts.getValue(CONTACT_KEY).consumedPrivatePaymentListVersion)
    }

    @Test
    fun `releasePrivatePaymentList gives a list back only to the owner that consumed it`() = test {
        val context = PrivatePaykitPaymentContext(emptyMap(), 7uL)
        fun consumed() = cacheData.value.contacts[CONTACT_KEY]?.consumedPrivatePaymentListVersion

        sut.consumePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-b").getOrThrow()
        sut.releasePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-a").getOrThrow()
        sut.releasePrivatePaymentList(CONTACT_KEY, context).getOrThrow()
        assertEquals(7uL, consumed())

        sut.releasePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-b").getOrThrow()
        assertNull(consumed())
        assertNull(cacheData.value.contacts[CONTACT_KEY]?.consumedPrivatePaymentListOwner)

        sut.consumePrivatePaymentList(CONTACT_KEY, context).getOrThrow()
        sut.releasePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-a").getOrThrow()
        assertEquals(7uL, consumed())
    }

    @Test
    fun `a release overlapping another release's failed write still gives the list back`() = test {
        val context = PrivatePaykitPaymentContext(emptyMap(), 7uL)
        sut.consumePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-a").getOrThrow()
        val firstWrite = CompletableDeferred<Unit>()
        var writes = 0
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            if (++writes == 1) {
                firstWrite.await()
                throw AppError("write")
            }
            val transform = it.getArgument<(PrivatePaykitCacheData) -> PrivatePaykitCacheData>(0)
            cacheData.value = transform(cacheData.value)
        }

        val first = async { sut.releasePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-a") }
        runCurrent()
        val second = async { sut.releasePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-a") }
        runCurrent()
        firstWrite.complete(Unit)

        assertTrue(first.await().isFailure)
        assertTrue(second.await().isSuccess)
        assertNull(cacheData.value.contacts[CONTACT_KEY]?.consumedPrivatePaymentListVersion)
    }

    @Test
    fun `releasePrivatePaymentList makes matching version reusable without clearing newer consumption`() = test {
        val releasedContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL)
        val newerContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 8uL)

        sut.consumePrivatePaymentList(CONTACT_KEY, releasedContext).getOrThrow()
        sut.releasePrivatePaymentList(CONTACT_KEY, releasedContext).getOrThrow()

        assertNull(
            cacheData.value.contacts[CONTACT_KEY]
                ?.consumedPrivatePaymentListVersion,
        )
        sut.consumePrivatePaymentList(CONTACT_KEY, releasedContext).getOrThrow()
        sut.consumePrivatePaymentList(CONTACT_KEY, newerContext).getOrThrow()

        sut.releasePrivatePaymentList(CONTACT_KEY, releasedContext).getOrThrow()

        assertEquals(
            8uL,
            cacheData.value.contacts.getValue(CONTACT_KEY)
                .consumedPrivatePaymentListVersion,
        )
    }

    @Test
    fun `beginSavedContactPayment passes consumed list version to private resolver`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        sut.consumePrivatePaymentList(
            CONTACT_KEY,
            PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
        ).getOrThrow()
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, 7uL)
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.WAITING_FOR_UPDATED_PAYMENT_LIST,
                state = PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT,
                linkState = LinkedPeerState.LINKED,
                version = null,
            ),
        )

        sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()

        verifyBlocking(paykitSdkService, times(4)) {
            prepareAndResolvePrivateContactPayment(CONTACT_KEY, 7uL)
        }
    }

    @Test
    fun `beginSavedContactPayment does not fall back when private resolution is cancelled`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        whenever {
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, null)
        }.thenThrow(CancellationException("cancelled"))

        assertFailsWith<CancellationException> {
            sut.beginSavedContactPayment(CONTACT_KEY)
        }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginPaymentRequestWaitingForUpdatedList retries a newer private list`() = test {
        val request = paymentRequest()
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        }.thenReturn(
            resolution(
                status = PrivatePaymentResolutionStatus.WAITING_FOR_UPDATED_PAYMENT_LIST,
                state = PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT,
                linkState = LinkedPeerState.LINKED,
                version = null,
            ),
            resolution(resolvedEndpoint(MethodId.Bolt11, SERVER_PRIVATE_BOLT11), version = 7uL),
        )
        whenever(coreService.decode(SERVER_PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(SERVER_PRIVATE_BOLT11, byteArrayOf(8, 8, 8))))

        val result = sut.beginPaymentRequestWaitingForUpdatedList(request).getOrThrow()

        assertEquals(
            PublicPaykitPaymentResult.Opened(
                paymentRequest = SERVER_PRIVATE_BOLT11,
                privatePaymentContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        SERVER_PRIVATE_BOLT11,
                        rawPayload = """{"value":"$SERVER_PRIVATE_BOLT11"}""",
                        appId = "bitkit"
                    )
                ),
            ),
            result,
        )
        verifyBlocking(paykitSdkService, times(2)) {
            prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        }
    }

    @Test
    fun `beginPaymentRequest resolves only accepted private endpoints with the requested amount`() = test {
        val request = paymentRequest(acceptedEndpointIdentifiers = listOf(MethodId.Bolt11.rawValue))
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        }.thenReturn(
            resolution(
                resolvedEndpoint(MethodId.P2wpkh, PRIVATE_ADDRESS),
                resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11),
                version = 7uL,
            ),
        )
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))

        val result = sut.beginPaymentRequest(request).getOrThrow()

        assertEquals(
            PublicPaykitPaymentResult.Opened(
                paymentRequest = PRIVATE_BOLT11,
                privatePaymentContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        PRIVATE_BOLT11,
                        rawPayload = PublicPaykitRepo.serializePayload(PRIVATE_BOLT11),
                        appId = "bitkit"
                    )
                ),
            ),
            result,
        )
        verifyBlocking(paykitSdkService) {
            prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginPaymentRequest uses cached private resolution without live SDK session`() = test {
        val request = paymentRequest()
        whenever(paykitSdkService.hasPrivatePaymentAccess()).thenReturn(false)
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        }.thenReturn(
            resolution(
                resolvedEndpoint(MethodId.Bolt11, SERVER_PRIVATE_BOLT11),
                version = 7uL,
            ),
        )
        whenever(coreService.decode(SERVER_PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(SERVER_PRIVATE_BOLT11, byteArrayOf(8, 8, 8))))

        val result = sut.beginPaymentRequest(request).getOrThrow()

        assertEquals(
            PublicPaykitPaymentResult.Opened(
                paymentRequest = SERVER_PRIVATE_BOLT11,
                privatePaymentContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        SERVER_PRIVATE_BOLT11,
                        rawPayload = PublicPaykitRepo.serializePayload(SERVER_PRIVATE_BOLT11),
                        appId = "bitkit"
                    )
                ),
            ),
            result,
        )
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `bound requests keep their own addresses after contact list updates without consuming the list`() = test {
        sut.prepareSavedContacts(listOf(CONTACT_KEY))
        sut.consumePrivatePaymentList(CONTACT_KEY, PrivatePaykitPaymentContext(emptyMap(), 7uL)).getOrThrow()
        whenever(
            paykitSdkService.prepareAndResolvePrivateContactPayment(CONTACT_KEY, 7uL),
        ).thenReturn(resolution(resolvedEndpoint(MethodId.P2wpkh, "latest-address"), version = 8uL))
        whenever(coreService.isAddressUsed(any())).thenReturn(false)
        sut.beginSavedContactPayment(CONTACT_KEY).getOrThrow()
        val cachedEndpoints = cacheData.value.contacts.getValue(CONTACT_KEY).remoteEndpoints
        val addresses = mapOf("invoice-a" to PRIVATE_ADDRESS, "invoice-b" to OTHER_PRIVATE_ADDRESS)
        whenever(
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(eq(CONTACT_KEY), any(), eq(7uL)),
        ).thenAnswer {
            resolution(resolvedEndpoint(MethodId.P2wpkh, addresses.getValue(it.getArgument(1))), version = null)
        }

        for (id in listOf("invoice-a", "invoice-b", "invoice-a")) {
            val request = paymentRequest(listOf(MethodId.P2wpkh.rawValue)).copy(paymentRequestId = id)
            val result = sut.beginPaymentRequest(request).getOrThrow()
            val context = PrivatePaykitPaymentContext(mapOf(MethodId.P2wpkh.rawValue to "bitkit"), null)
            assertEquals(
                PublicPaykitPaymentResult.Opened(
                    addresses.getValue(id),
                    context,
                    listOf(
                        Endpoint(
                            MethodId.P2wpkh,
                            addresses.getValue(id),
                            rawPayload = PublicPaykitRepo.serializePayload(addresses.getValue(id)),
                            appId = "bitkit"
                        )
                    )
                ),
                result
            )
            sut.consumePrivatePaymentList(CONTACT_KEY, context).getOrThrow()
            sut.releasePrivatePaymentList(CONTACT_KEY, context).getOrThrow()
            assertEquals(7uL, cacheData.value.contacts.getValue(CONTACT_KEY).consumedPrivatePaymentListVersion)
            assertEquals(cachedEndpoints, cacheData.value.contacts.getValue(CONTACT_KEY).remoteEndpoints)
        }
        verifyBlocking(paykitSdkService, times(1)) { prepareAndResolvePrivateContactPayment(CONTACT_KEY, 7uL) }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `bound request with no payable candidate never falls back to contact or public endpoints`() = test {
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null)
        }.thenReturn(resolution(version = null, linkState = LinkedPeerState.LINKED))

        assertEquals(PublicPaykitPaymentResult.NoEndpoint, sut.beginPaymentRequest(paymentRequest()).getOrThrow())
        verifyBlocking(paykitSdkService, never()) { prepareAndResolvePrivateContactPayment(any(), any(), any()) }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `bound request keeps wallet address usage validation`() = test {
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null)
        }.thenReturn(resolution(resolvedEndpoint(MethodId.P2wpkh, PRIVATE_ADDRESS), version = null))
        whenever(coreService.isAddressUsed(PRIVATE_ADDRESS)).thenReturn(true)

        val request = paymentRequest(listOf(MethodId.P2wpkh.rawValue))
        assertEquals(PublicPaykitPaymentResult.NotOpened, sut.beginPaymentRequest(request).getOrThrow())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `bound request opens an invoice without route hints when the payee has public channels`() = test {
        PublicPaykitRepo.lightningRouteHintsValidator = { false }
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null)
        }.thenReturn(resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL))
        whenever(coreService.decode(PRIVATE_BOLT11)).thenReturn(
            Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9), PAYEE_NODE_ID)),
        )
        whenever(lightningRepo.canRouteWithoutHints(PAYEE_NODE_ID_HEX)).thenReturn(true)

        val result = sut.beginPaymentRequest(paymentRequest()).getOrThrow()

        assertEquals(
            PublicPaykitPaymentResult.Opened(
                paymentRequest = PRIVATE_BOLT11,
                privatePaymentContext = PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        PRIVATE_BOLT11,
                        rawPayload = PublicPaykitRepo.serializePayload(PRIVATE_BOLT11),
                        appId = "bitkit",
                    ),
                ),
            ),
            result,
        )
    }

    @Test
    fun `bound request opens a routable invoice without route hints whatever its amount`() = test {
        PublicPaykitRepo.lightningRouteHintsValidator = { false }
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null)
        }.thenReturn(resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL))
        val invoice = lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9), PAYEE_NODE_ID)
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(invoice.copy(amountSatoshis = 50_000uL)))
        whenever(lightningRepo.canRouteWithoutHints(PAYEE_NODE_ID_HEX)).thenReturn(true)

        val result = sut.beginPaymentRequest(paymentRequest()).getOrThrow()

        assertEquals(PRIVATE_BOLT11, assertIs<PublicPaykitPaymentResult.Opened>(result).paymentRequest)
        verify(lightningRepo, never()).canSend(any())
    }

    @Test
    fun `bound request ignores an invoice without route hints when the payee has no public channels`() = test {
        PublicPaykitRepo.lightningRouteHintsValidator = { false }
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null)
        }.thenReturn(resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL))
        whenever(coreService.decode(PRIVATE_BOLT11)).thenReturn(
            Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9), PAYEE_NODE_ID)),
        )
        whenever(lightningRepo.canRouteWithoutHints(PAYEE_NODE_ID_HEX)).thenReturn(false)

        val result = sut.beginPaymentRequest(paymentRequest()).getOrThrow()

        assertEquals(PublicPaykitPaymentResult.NotOpened, result)
        verifyBlocking(lightningRepo) { canRouteWithoutHints(PAYEE_NODE_ID_HEX) }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `bound request opens an invoice with route hints without a network graph lookup`() = test {
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null)
        }.thenReturn(resolution(resolvedEndpoint(MethodId.Bolt11, PRIVATE_BOLT11), version = 7uL))
        whenever(coreService.decode(PRIVATE_BOLT11)).thenReturn(
            Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9), PAYEE_NODE_ID)),
        )

        val result = sut.beginPaymentRequest(paymentRequest()).getOrThrow()

        assertEquals(PRIVATE_BOLT11, assertIs<PublicPaykitPaymentResult.Opened>(result).paymentRequest)
        verifyBlocking(lightningRepo, never()) { canRouteWithoutHints(any()) }
    }

    @Test
    fun `private endpoint candidates use one batch and reject failed address checks`() = test {
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null)
        }.thenReturn(
            resolution(
                resolvedEndpoint(MethodId.P2wpkh, PRIVATE_ADDRESS),
                resolvedEndpoint(MethodId.P2tr, OTHER_PRIVATE_ADDRESS),
                version = null,
            ),
        )
        val request = paymentRequest(listOf(MethodId.P2wpkh.rawValue, MethodId.P2tr.rawValue))
        for (firstUsage in listOf(Result.success(true), Result.failure(AppError("Usage unavailable")))) {
            doSuspendableAnswer {
                mapOf(PRIVATE_ADDRESS to firstUsage, OTHER_PRIVATE_ADDRESS to Result.success(false))
            }.whenever(coreService).getAddressUsage(listOf(PRIVATE_ADDRESS, OTHER_PRIVATE_ADDRESS))

            val result = assertIs<PublicPaykitPaymentResult.Opened>(sut.beginPaymentRequest(request).getOrThrow())

            assertEquals(listOf(OTHER_PRIVATE_ADDRESS), result.endpoints.map { it.value })
        }
        verify(coreService, times(2)).getAddressUsage(listOf(PRIVATE_ADDRESS, OTHER_PRIVATE_ADDRESS))
        verify(coreService, never()).isAddressUsed(any())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `recurring request can reuse its fixed onchain destination but not a consumed private list`() = test {
        val endpoint = resolvedEndpoint(MethodId.P2wpkh, PRIVATE_ADDRESS)
        whenever(
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null),
        ).thenReturn(resolution(endpoint, version = null))
        whenever(coreService.isAddressUsed(PRIVATE_ADDRESS)).thenReturn(false)
        val request = paymentRequest(listOf(MethodId.P2wpkh.rawValue)).copy(
            lifecycleState = PaymentRequestLifecycleState.ACTIVE_RECURRING,
            billingPeriod = PaykitBillingPeriod(
                Instant.parse("2027-01-01T08:00:00Z"),
                Instant.parse("2027-02-01T08:00:00Z"),
            ),
        )
        val expected = PublicPaykitPaymentResult.Opened(
            PRIVATE_ADDRESS,
            PrivatePaykitPaymentContext(mapOf(MethodId.P2wpkh.rawValue to "bitkit"), null),
            endpoints = listOf(
                Endpoint(
                    MethodId.P2wpkh,
                    PRIVATE_ADDRESS,
                    rawPayload = PublicPaykitRepo.serializePayload(PRIVATE_ADDRESS),
                    appId = "bitkit",
                ),
            ),
        )
        assertEquals(expected, sut.beginPaymentRequest(request).getOrThrow())

        whenever(coreService.isAddressUsed(PRIVATE_ADDRESS)).thenReturn(true)
        val nextPeriod = request.copy(
            billingPeriod = PaykitBillingPeriod(
                Instant.parse("2027-02-01T08:00:00Z"),
                Instant.parse("2027-03-01T08:00:00Z"),
            ),
        )
        assertEquals(expected, sut.beginPaymentRequest(nextPeriod).getOrThrow())

        whenever(
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(CONTACT_KEY, "request-id", null),
        ).thenReturn(resolution(endpoint, version = 7uL))
        assertEquals(PublicPaykitPaymentResult.NotOpened, sut.beginPaymentRequest(nextPeriod).getOrThrow())
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `beginPaymentRequest rechecks proposal and payment deadlines after private resolution`() = test {
        whenever {
            paykitSdkService.prepareAndResolvePrivatePaymentRequest(
                eq(CONTACT_KEY),
                eq("request-id"),
                eq(null),
            )
        }.thenReturn(
            resolution(
                resolvedEndpoint(MethodId.Bolt11, SERVER_PRIVATE_BOLT11),
                version = 7uL,
            ),
        )
        whenever(coreService.decode(SERVER_PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(SERVER_PRIVATE_BOLT11, byteArrayOf(8, 8, 8))))

        val requests = listOf(
            paymentRequest(),
            paymentRequest().copy(
                lifecycleState = PaymentRequestLifecycleState.ACCEPTED,
                expiresAt = Instant.fromEpochSeconds(NOW_SECONDS - 1),
                paymentDeadlineAt = Instant.fromEpochSeconds(NOW_SECONDS + 60),
            ),
        )
        requests.forEach { request ->
            whenever(clock.now()).thenReturn(
                Instant.fromEpochSeconds(NOW_SECONDS),
                Instant.fromEpochSeconds(NOW_SECONDS + 61),
            )
            assertFailsWith<PaykitPaymentRequestError.RequestExpired> {
                sut.beginPaymentRequest(request).getOrThrow()
            }
        }
        verifyBlocking(publicPaykitRepo, never()) { beginPayment(any()) }
    }

    @Test
    fun `backupSnapshot and restoreBackup use SDK backup state`() = test {
        val backup = "sdk-backup"
        whenever(paykitSdkService.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitSdkService.exportBackupState(Priority.Interactive)).thenReturn(PaykitSdkBackupExport(backup, 0))
        sut.consumePrivatePaymentList(
            CONTACT_KEY,
            PrivatePaykitPaymentContext(mapOf(MethodId.Bolt11.rawValue to "bitkit"), 7uL),
        ).getOrThrow()

        val snapshot = sut.backupSnapshot().getOrThrow().state
        sut.restoreBackup(snapshot).getOrThrow()

        assertTrue(snapshot?.contains(backup) == true)
        assertEquals(
            7uL,
            cacheData.value.contacts.getValue(CONTACT_KEY)
                .consumedPrivatePaymentListVersion,
        )
        verifyBlocking(paykitSdkService) { retainRecoveryBackup(backup) }
    }

    @Test
    fun `a restored payment list can still be given back by the attempt that consumed it`() = test {
        val context = PrivatePaykitPaymentContext(emptyMap(), 7uL)
        whenever(paykitSdkService.backupStateVersion).thenReturn(MutableStateFlow(0L))
        whenever(paykitSdkService.exportBackupState(Priority.Interactive)).thenReturn(PaykitSdkBackupExport("sdk", 0))
        sut.consumePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-a").getOrThrow()

        val snapshot = sut.backupSnapshot().getOrThrow().state
        sut.restoreBackup(snapshot).getOrThrow()
        sut.releasePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-b").getOrThrow()
        assertEquals(7uL, cacheData.value.contacts[CONTACT_KEY]?.consumedPrivatePaymentListVersion)

        sut.releasePrivatePaymentList(CONTACT_KEY, context, owner = "attempt-a").getOrThrow()
        assertNull(cacheData.value.contacts[CONTACT_KEY]?.consumedPrivatePaymentListVersion)
    }

    private fun stubContactPreparationPriorities() {
        for (priority in listOf(Priority.Background, Priority.Interactive)) {
            whenever { paykitSdkService.ensureLinkWithPeer(any(), any(), eq(priority)) }
                .doSuspendableAnswer { paykitSdkService.ensureLinkWithPeer(it.getArgument(0)) }
        }
        whenever { paykitSdkService.identityStatus(any()) }.doSuspendableAnswer { paykitSdkService.identityStatus() }
        whenever { paykitSdkService.hasPrivatePaymentAccess(any()) }
            .doSuspendableAnswer { paykitSdkService.hasPrivatePaymentAccess() }
    }

    private suspend fun preparePrivateLightningContact(keys: List<String> = listOf(CONTACT_KEY)) {
        settingsData.value = SettingsData(
            sharesPrivatePaykitEndpoints = true,
            publicPaykitOnchainEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.createInvoice(null, "", PRIVATE_BOLT11_EXPIRY_SECONDS, true))
            .thenReturn(Result.success(PRIVATE_BOLT11))
        whenever(coreService.decode(PRIVATE_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PRIVATE_BOLT11, byteArrayOf(9, 9, 9))))
        whenever(paykitSdkService.linkedPeers()).thenReturn(keys.map { linkedPeer(it, LinkedPeerState.LINKED) })
        whenever(paykitSdkService.syncPrivatePaymentListsWithReservations(any(), any())).thenReturn(
            privateListDeliveryReport(queuedCounterparties = keys),
        )
        sut.prepareSavedContacts(keys, requireImmediatePublication = true).getOrThrow()
    }

    private fun createSut(publicPaykitRepo: PublicPaykitRepo = this.publicPaykitRepo) = PrivatePaykitRepo(
        ioDispatcher = testDispatcher,
        paykitSdkService = paykitSdkService,
        pubkyService = pubkyService,
        cacheStore = cacheStore,
        settingsStore = settingsStore,
        addressReservationRepo = addressReservationRepo,
        lightningRepo = lightningRepo,
        sparkRepo = sparkRepo,
        walletRepo = walletRepo,
        publicPaykitRepo = publicPaykitRepo,
        paymentRequestRepo = paymentRequestRepo,
        usdtRepo = usdtRepo,
        coreService = coreService,
        clock = clock,
        profileRemovalStore = profileRemovalStore,
        onchainReadiness = onchainReadiness,
    ).also { it.setContactPreparationActive(true) }

    private fun resolution(
        vararg endpoints: PaykitResolvedPaymentEndpoint,
        status: PrivatePaymentResolutionStatus = if (endpoints.isEmpty()) {
            PrivatePaymentResolutionStatus.NO_ENDPOINT
        } else {
            PrivatePaymentResolutionStatus.PAYABLE
        },
        state: PrivatePaymentResolutionState = if (endpoints.isEmpty()) {
            PrivatePaymentResolutionState.NO_PRIVATE_ENDPOINT
        } else {
            PrivatePaymentResolutionState.AVAILABLE
        },
        version: ULong? = 1uL,
        linkState: LinkedPeerState? = LinkedPeerState.LINKED,
    ) = PaykitPreparedPrivateContactPayment(
        resolution = PaykitPrivateContactPaymentResolution(
            status = status,
            state = state,
            privatePaymentListVersion = version,
            payableEndpoints = endpoints.toList(),
        ),
        linkState = linkState,
    )

    private fun resolvedEndpoint(
        methodId: MethodId,
        value: String,
    ): PaykitResolvedPaymentEndpoint {
        return PaykitResolvedPaymentEndpoint(
            identifier = methodId.rawValue,
            payload = PublicPaykitRepo.serializePayload(value),
            appId = "bitkit",
        )
    }

    private fun paymentRequest(
        acceptedEndpointIdentifiers: List<String> = listOf(MethodId.Bolt11.rawValue),
    ) = PaykitPaymentRequest(
        paymentRequestId = "request-id",
        counterparty = CONTACT_KEY,
        paymentReference = "test-reference",
        amount = PaykitAmount(PaykitAsset.BTC, 2_500uL),
        expiresAt = Instant.fromEpochSeconds(NOW_SECONDS + 60),
        acceptedPaymentEndpointIdentifiers = acceptedEndpointIdentifiers,
    )

    private fun privateListDeliveryReport(
        queuedCounterparties: List<String> = emptyList(),
        clearedCounterparties: List<String> = emptyList(),
        failedToQueue: List<PrivatePaymentListSyncChange> = emptyList(),
        failedToDeliver: List<PrivatePaymentListDeliveryFailure> = emptyList(),
    ) = PrivatePaymentListDeliveryReport(
        queued = queuedCounterparties.map {
            PrivatePaymentListSyncChange(
                counterparty = it,
                outboundMessageId = null,
                error = null,
            )
        },
        cleared = clearedCounterparties.map {
            PrivatePaymentListSyncChange(
                counterparty = it,
                outboundMessageId = null,
                error = null,
            )
        },
        acknowledged = emptyList(),
        failedToQueue = failedToQueue,
        failedToDeliver = failedToDeliver,
    )

    private fun cachedPublishedContact() = PrivatePaykitContactCacheData(
        hasPublishedPrivatePaymentList = true,
    )

    private fun privateListDeliveryReportForUpdates(
        updates: List<PrivatePaymentListReservationUpdateInput>,
    ) = PrivatePaymentListDeliveryReport(
        queued = updates
            .filter { it.reservations.isNotEmpty() }
            .map { privateListSyncChange(it.counterparty) },
        cleared = updates
            .filter { it.reservations.isEmpty() }
            .map { privateListSyncChange(it.counterparty) },
        acknowledged = emptyList(),
        failedToQueue = emptyList(),
        failedToDeliver = emptyList(),
    )

    private fun privateListSyncChange(
        counterparty: String,
    ) = PrivatePaymentListSyncChange(
        counterparty = counterparty,
        outboundMessageId = null,
        error = null,
    )

    private fun contactRecord(publicKey: String) = ContactRecord(
        publicKey = publicKey,
        label = null,
        profile = null,
        profileFetchedAt = null,
        createdAt = "2026-01-01T00:00:00Z",
        updatedAt = "2026-01-01T00:00:00Z",
        publicContactMarkerStatus = PublicationStatus.NOT_PUBLISHED,
        publicContactPublishedAt = null,
        publicContactRemovedAt = null,
        publicContactLastError = null,
    )

    private fun linkedPeer(
        publicKey: String,
        state: LinkedPeerState,
    ) = LinkedPeerRecord(
        counterparty = publicKey,
        state = state,
        lastSyncAt = null,
        lastPrivateReceiveAt = null,
        failureCount = 0u,
        localRecoveryAttemptId = null,
        localRecoveryMarkerCreatedAt = null,
        localRecoveryMarkerLastError = null,
        remoteRecoveryAttemptId = null,
        remoteRecoveryMarkerObservedAt = null,
    )

    private fun lightningInvoice(
        bolt11: String,
        paymentHash: ByteArray,
        payeeNodeId: ByteArray? = null,
    ) = LightningInvoice(
        bolt11 = bolt11,
        paymentHash = paymentHash,
        amountSatoshis = 0uL,
        timestampSeconds = NOW_SECONDS.toULong(),
        expirySeconds = PRIVATE_BOLT11_EXPIRY_SECONDS.toULong(),
        isExpired = false,
        description = "",
        networkType = NetworkType.REGTEST,
        payeeNodeId = payeeNodeId,
    )
}

private class PrivatePaykitTestAppError(message: String) : AppError(message)
