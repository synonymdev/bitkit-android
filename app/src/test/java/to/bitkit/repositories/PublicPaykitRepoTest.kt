package to.bitkit.repositories

import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.Scanner
import com.synonym.paykit.EndpointSyncChange
import com.synonym.paykit.EndpointSyncReport
import com.synonym.paykit.IdentityStatus
import com.synonym.paykit.PaykitAppCapabilities
import com.synonym.paykit.PaykitAppRegistry
import com.synonym.paykit.PaykitSdk
import com.synonym.paykit.PubkyIdentityCapability
import com.synonym.paykit.PublicationStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.services.CoreService
import to.bitkit.services.PaykitPublicContactPaymentResolution
import to.bitkit.services.PaykitResolvedPaymentEndpoint
import to.bitkit.services.PaykitSdkOperationLock.Priority
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.PublicEndpointSync
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class)
class PublicPaykitRepoTest : BaseUnitTest() {
    companion object {
        private const val NOW_MILLIS = 1_000L
        private const val PUBLIC_BOLT11_EXPIRY_SECONDS = 86_400u
        private const val PUBLIC_BOLT11 = "lnbcrt1public"
    }

    private val pubkyRepo = mock<PubkyRepo>()
    private val addressReservationRepo = mock<PrivatePaykitAddressReservationRepo>()
    private val lightningRepo = mock<LightningRepo>()
    private val coreService = mock<CoreService>()
    private val paykitSdkService = mock<PaykitSdkService>()
    private val settingsStore = mock<SettingsStore>()
    private val clock = mock<Clock>()
    private val usdtRepo = mock<UsdtRepo> {
        on { state }.thenReturn(MutableStateFlow(UsdtWalletState()))
    }

    private val publicKey = MutableStateFlow<String?>("pubkyself")
    private val isRestoringSession = MutableStateFlow(false)
    private val settingsFlow = MutableStateFlow(SettingsData())

    private lateinit var sut: PublicPaykitRepo

    @Before
    fun setUp() = test {
        sut = createRepo()
        settingsFlow.value = SettingsData(sharesPublicPaykitEndpoints = true, publicPaykitUsdtEnabled = false)
        publicKey.value = "pubkyself"
        isRestoringSession.value = false

        whenever(pubkyRepo.publicKey).thenReturn(publicKey)
        whenever(lightningRepo.needsSparkInvoice(any(), any())).thenReturn(false)
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn("pubkyself", 0L))
        whenever(pubkyRepo.isCurrent(any())).thenReturn(true)
        whenever(pubkyRepo.isRestoringSession).thenReturn(isRestoringSession)
        whenever(settingsStore.data).thenReturn(settingsFlow)
        whenever(settingsStore.isPaykitEnabled).thenReturn(MutableStateFlow(true))
        whenever(clock.now()).thenReturn(Instant.fromEpochMilliseconds(NOW_MILLIS))
        whenever(paykitSdkService.syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())).thenReturn(syncReport())
        whenever { addressReservationRepo.currentOrRotatedPublicAddress(any()) }.thenReturn(Result.success("bc1ptest"))
        doSuspendableAnswer {
            it.getArgument<suspend (Boolean) -> Unit>(2)(true)
        }.whenever(addressReservationRepo).withPublicAddressMatch(any(), any(), any())
        whenever { settingsStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsFlow.value = transform(settingsFlow.value)
        }
        whenever { lightningRepo.hasRouteHints(any()) }.thenReturn(true)
    }

    @Test
    fun `implicit private capability is resolved by the SDK while explicit overrides are preserved`() = test {
        for (enabled in listOf(false, true)) {
            settingsFlow.value = settingsFlow.value.copy(sharesPrivatePaykitEndpoints = enabled)
            sut.syncPaykitApp().getOrThrow()
        }
        verifyBlocking(paykitSdkService, times(2)) { syncPaykitApp(isNull(), eq(Priority.Ordered)) }
        sut.syncPaykitApp(privateSharingEnabled = false).getOrThrow()
        verifyBlocking(paykitSdkService) { syncPaykitApp(false, Priority.Ordered) }
    }

    @Test
    fun `automatic registry refresh preserves a completed private sharing toggle`() = test {
        val observed = mutableListOf<List<Boolean>>()
        for (initiallyEnabled in listOf(false, true)) {
            settingsFlow.value = settingsFlow.value.copy(sharesPrivatePaykitEndpoints = initiallyEnabled)
            val sdk = mock<PaykitSdk>()
            val published = mutableListOf<Boolean>()
            whenever(sdk.identityStatus())
                .thenReturn(IdentityStatus("pubkyself", PubkyIdentityCapability.PRIVATE_LINK_CAPABLE))
            whenever(sdk.publishPaykitApp(any(), any())).thenAnswer {
                published += it.getArgument<PaykitAppCapabilities>(1).privatePayments
                mock<PaykitAppRegistry>()
            }
            val service = PaykitSdkService(mock(), mock(), mock(), settingsStore = settingsStore) { sdk }
            val repo = createRepo(paykitSdkService = service)
            val validationEntered = CompletableDeferred<Unit>()
            val resumeValidation = CompletableDeferred<Unit>()
            var firstValidation = true
            val refresh = async {
                repo.syncPaykitApp(canSync = {
                    if (firstValidation) {
                        firstValidation = false
                        validationEntered.complete(Unit)
                        resumeValidation.await()
                    }
                    true
                }).getOrThrow()
            }
            validationEntered.await()
            settingsFlow.value = settingsFlow.value.copy(sharesPrivatePaykitEndpoints = !initiallyEnabled)
            service.syncPaykitApp(privatePaymentsEnabled = !initiallyEnabled)
            resumeValidation.complete(Unit)
            refresh.await()
            observed += published.toList()
        }
        assertEquals(listOf(listOf(true, true), listOf(false, false)), observed)
    }

    @Test
    fun `zero contact registry failures retry the private capability without publishing endpoints`() = test {
        val privateRepo = mock<PrivatePaykitRepo>()
        whenever(pubkyRepo.contacts).thenReturn(MutableStateFlow(emptyList()))
        whenever(pubkyRepo.currentSignIn()).thenReturn(PubkySignIn("pubkyself", 0L))
        whenever(pubkyRepo.isCurrent(any())).thenReturn(true)
        whenever(privateRepo.hasPrivatePaymentAccess()).thenReturn(true)
        whenever(privateRepo.isProfileDeletionInProgress).thenReturn(MutableStateFlow(false))
        whenever(privateRepo.enableSharingAndPrepareSavedContacts(any<() -> Collection<String>>(), any()))
            .thenReturn(Result.success(Unit))
        whenever(privateRepo.disableSharingAndPruneUnsavedContactState(any<Collection<String>>(), any()))
            .thenReturn(Result.success(Unit))
        val sharing = ContactPaymentSettingsRepo(settingsStore, sut, privateRepo, pubkyRepo, testDispatcher)
        var registryAvailable = false
        whenever(paykitSdkService.syncPaykitApp(anyOrNull(), any())).doSuspendableAnswer {
            if (!registryAvailable) throw AppError("registry unavailable")
            Unit
        }
        whenever(paykitSdkService.syncPaykitApp(anyOrNull(), any(), any())).doSuspendableAnswer {
            val admission = it.getArgument<suspend () -> Boolean>(2)
            if (!admission()) return@doSuspendableAnswer false
            if (!registryAvailable) throw AppError("registry unavailable")
            true
        }
        for (privateEnabled in listOf(false, true)) {
            registryAvailable = false
            settingsFlow.value = SettingsData(sharesPrivatePaykitEndpoints = privateEnabled)

            assertTrue(sharing.setEnabled(privateEnabled).isFailure)
            assertTrue(settingsFlow.value.publicPaykitCleanupPending)
            assertFalse(settingsFlow.value.sharesPublicPaykitEndpoints)
            assertEquals(privateEnabled, settingsFlow.value.sharesPrivatePaykitEndpoints)

            registryAvailable = true
            clearInvocations(paykitSdkService)
            val signIn = checkNotNull(pubkyRepo.currentSignIn())
            sut.syncPublishedEndpoints(false, Priority.Ordered) { pubkyRepo.isCurrent(signIn) }.getOrThrow()

            verifyBlocking(paykitSdkService) {
                syncPaykitApp(isNull(), eq(Priority.Ordered), any())
            }
            verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(eq(emptyList()), any(), anyOrNull()) }
            assertFalse(settingsFlow.value.publicPaykitCleanupPending)
            assertFalse(settingsFlow.value.sharesPublicPaykitEndpoints)
        }
        verifyNoInteractions(addressReservationRepo, lightningRepo)
    }

    @Test
    fun `syncCurrentPublishedEndpoints configures SDK public endpoints`() = test {
        stubPublicInvoice("lnbc1public", byteArrayOf(1, 2, 3))

        val result = sut.syncCurrentPublishedEndpoints()

        assertTrue(result.isSuccess)
        assertEquals("lnbc1public", settingsFlow.value.publicPaykitBolt11)
        assertEquals("010203", settingsFlow.value.publicPaykitBolt11PaymentHash)

        val captor = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(captor.capture(), any(), anyOrNull()) }
        assertEquals(
            listOf(MethodId.Bolt11, MethodId.P2tr),
            captor.firstValue.map { it.methodId },
        )
    }

    @Test
    fun `busy publication admission retains paid invalidation for foreground retry`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitOnchainEnabled = false,
            publicPaykitUsdtEnabled = false,
            publicPaykitBolt11 = "lnbc1paid",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
        )
        stubPublicInvoice("lnbc1replacement", byteArrayOf(4, 5, 6))
        var admissionAttempted = false
        sut.refreshPublishedBolt11ForPayment("010203", admitPublication = {
            admissionAttempted = true
            assertEquals("", settingsFlow.value.publicPaykitBolt11)
            assertTrue(settingsFlow.value.publicPaykitCleanupPending)
        }).getOrThrow()

        assertTrue(admissionAttempted)
        verifyNoInteractions(paykitSdkService, addressReservationRepo)
        verifyBlocking(lightningRepo, never()) { createInvoice(null, "", PUBLIC_BOLT11_EXPIRY_SECONDS) }
        sut.syncCurrentPublishedEndpoints().getOrThrow()
        assertEquals("lnbc1replacement", settingsFlow.value.publicPaykitBolt11)
        assertFalse(settingsFlow.value.publicPaykitCleanupPending)
    }

    @Test
    fun `paid invalidation queued on IO cannot capture a replacement sign in`() = test {
        var signIn = PubkySignIn("same-public-key", 0L)
        whenever(pubkyRepo.currentSignIn()).thenAnswer { signIn }
        whenever(pubkyRepo.isCurrent(any())).thenAnswer { it.getArgument<PubkySignIn>(0) == signIn }
        val replacement = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitBolt11 = "lnbc1replacement",
            publicPaykitBolt11PaymentHash = "same-hash",
        )
        settingsFlow.value = replacement
        val repo = createRepo(ioDispatcher = StandardTestDispatcher(testScheduler))
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            repo.refreshPublishedBolt11ForPayment("same-hash", admitPublication = { it() })
        }
        signIn = PubkySignIn("same-public-key", 1L)
        pending.await().getOrThrow()

        assertEquals(replacement, settingsFlow.value)
        verifyNoInteractions(paykitSdkService, addressReservationRepo)
    }

    @Test
    fun `paid invalidation checks the current hash at the persisted settings update`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitBolt11 = "lnbc1paid",
            publicPaykitBolt11PaymentHash = "paid",
        )
        val newer = settingsFlow.value.copy(publicPaykitBolt11 = "lnbc1newer", publicPaykitBolt11PaymentHash = "newer")
        whenever { settingsStore.update(any()) }.thenAnswer {
            settingsFlow.value = it.getArgument<(SettingsData) -> SettingsData>(0)(newer)
        }
        sut.refreshPublishedBolt11ForPayment("paid", canPublish = { false }, admitPublication = { it() }).getOrThrow()

        assertEquals(newer, settingsFlow.value)
        verifyNoInteractions(paykitSdkService, addressReservationRepo)
    }

    @Test
    fun `deferred paid invoice replacement clears the cache before publication resumes`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitOnchainEnabled = false,
            publicPaykitUsdtEnabled = false,
            publicPaykitBolt11 = "lnbc1paid",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
        )
        stubPublicInvoice("lnbc1replacement", byteArrayOf(4, 5, 6))

        sut.refreshPublishedBolt11ForPayment(
            "unrelated",
            canPublish = { false },
            admitPublication = { it() }
        ).getOrThrow()
        assertEquals("lnbc1paid", settingsFlow.value.publicPaykitBolt11)
        sut.refreshPublishedBolt11ForPayment("010203", canPublish = { false }, admitPublication = { it() }).getOrThrow()
        assertEquals("", settingsFlow.value.publicPaykitBolt11)
        assertEquals("", settingsFlow.value.publicPaykitBolt11PaymentHash)
        verifyNoInteractions(paykitSdkService)

        sut.syncCurrentPublishedEndpoints().getOrThrow()
        val endpoints = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(endpoints.capture(), any(), anyOrNull()) }
        assertEquals("lnbc1replacement", endpoints.firstValue.single().value)
        assertEquals("040506", settingsFlow.value.publicPaykitBolt11PaymentHash)
    }

    @Test
    fun `paid invoice refresh leaves metadata intact when its receive session ends before clearing`() = test {
        val invoiceSettings = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitBolt11 = "lnbc1paid",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
        )
        settingsFlow.value = invoiceSettings
        var isReceiveSessionCurrent = true
        whenever(settingsStore.update(any())).doSuspendableAnswer {
            isReceiveSessionCurrent = false
            settingsFlow.value = it.getArgument<(SettingsData) -> SettingsData>(0)(settingsFlow.value)
        }

        sut.refreshPublishedBolt11ForPayment(
            "010203",
            isStillCurrent = { isReceiveSessionCurrent },
            admitPublication = { it() },
        ).getOrThrow()

        assertEquals(invoiceSettings, settingsFlow.value)
        verifyNoInteractions(paykitSdkService)
    }

    @Test
    fun `paid public invoice replacement checks deletion after invoice preparation`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitOnchainEnabled = false,
            publicPaykitUsdtEnabled = false,
            publicPaykitBolt11 = "lnbc1paid",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
        )
        stubPublicInvoice("lnbc1replacement", byteArrayOf(4, 5, 6))
        val invoiceStarted = CompletableDeferred<Unit>()
        val resumeInvoice = CompletableDeferred<Unit>()
        whenever(lightningRepo.createInvoice(null, "", PUBLIC_BOLT11_EXPIRY_SECONDS)).doSuspendableAnswer {
            invoiceStarted.complete(Unit)
            resumeInvoice.await()
            Result.success("lnbc1replacement")
        }
        var deleting = false
        val replacement = async {
            sut.refreshPublishedBolt11ForPayment(
                "010203",
                canPublish = { !deleting },
                admitPublication = { it() }
            ).getOrThrow()
        }
        invoiceStarted.await()
        assertEquals("", settingsFlow.value.publicPaykitBolt11PaymentHash)
        deleting = true
        resumeInvoice.complete(Unit)
        replacement.await()

        verifyBlocking(paykitSdkService, never()) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
        assertTrue(settingsFlow.value.publicPaykitCleanupPending)
        deleting = false
        sut.syncCurrentPublishedEndpoints().getOrThrow()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
        assertFalse(settingsFlow.value.publicPaykitCleanupPending)
    }

    @Test
    fun `public publication rechecks admission after identity lookup without cancelling admitted writes`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        publicKey.value = null
        val identityStarted = CompletableDeferred<Unit>()
        val resumeIdentity = CompletableDeferred<Unit>()
        whenever(pubkyRepo.currentPublicKey()).doSuspendableAnswer {
            identityStarted.complete(Unit)
            resumeIdentity.await()
            Result.success("pubkyself")
        }
        var deleting = false
        val preparation = async { sut.syncCurrentPublishedEndpoints(canPublish = { !deleting }) }
        identityStarted.await()
        deleting = true
        resumeIdentity.complete(Unit)
        preparation.await().getOrThrow()
        verifyBlocking(paykitSdkService, never()) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }

        publicKey.value = "pubkyself"
        deleting = false
        val writeStarted = CompletableDeferred<Unit>()
        val resumeWrite = CompletableDeferred<Unit>()
        whenever(paykitSdkService.syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())).doSuspendableAnswer {
            writeStarted.complete(Unit)
            resumeWrite.await()
            syncReport()
        }
        val admittedWrite = async { sut.syncCurrentPublishedEndpoints(canPublish = { !deleting }) }
        writeStarted.await()
        deleting = true
        resumeWrite.complete(Unit)
        admittedWrite.await().getOrThrow()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
    }

    @Test
    fun `paid public invoice replacement stays pending after failure until an admitted retry succeeds`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
            publicPaykitBolt11PaymentHash = "paid",
        )
        var offline = true
        whenever(paykitSdkService.syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())).thenAnswer {
            if (offline) throw AppError("offline")
            syncReport()
        }
        assertTrue(sut.refreshPublishedBolt11ForPayment("paid", admitPublication = { it() }).isFailure)
        assertEquals("", settingsFlow.value.publicPaykitBolt11PaymentHash)
        assertTrue(settingsFlow.value.publicPaykitCleanupPending)

        sut.syncCurrentPublishedEndpoints(canPublish = { false }).getOrThrow()
        assertTrue(settingsFlow.value.publicPaykitCleanupPending)
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
        offline = false
        sut.syncCurrentPublishedEndpoints().getOrThrow()
        assertFalse(settingsFlow.value.publicPaykitCleanupPending)
        verifyBlocking(paykitSdkService, times(2)) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
    }

    @Test
    fun `SDK admission skip keeps public invoice replacement pending`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
            publicPaykitCleanupPending = true,
        )
        lateinit var admission: suspend () -> Boolean
        whenever(paykitSdkService.syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())).thenAnswer {
            admission = it.getArgument(1)
            null
        }
        var canPublish = true
        sut.syncCurrentPublishedEndpoints(canPublish = { canPublish }).getOrThrow()

        assertTrue(settingsFlow.value.publicPaykitCleanupPending)
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
        assertTrue(admission())
        canPublish = false
        assertFalse(admission())
    }

    @Test
    fun `admitted public publication cannot acknowledge a later paid invoice invalidation`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitOnchainEnabled = false,
            publicPaykitUsdtEnabled = false,
            publicPaykitBolt11 = "lnbc1paid",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
        )
        stubPublicInvoice("lnbc1paid", byteArrayOf(1, 2, 3))
        val writeStarted = CompletableDeferred<Unit>()
        val resumeWrite = CompletableDeferred<Unit>()
        whenever(paykitSdkService.syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())).doSuspendableAnswer {
            writeStarted.complete(Unit)
            resumeWrite.await()
            syncReport()
        }
        val publication = async { sut.syncCurrentPublishedEndpoints() }
        writeStarted.await()
        sut.refreshPublishedBolt11ForPayment("010203", canPublish = { false }, admitPublication = { it() }).getOrThrow()
        resumeWrite.complete(Unit)
        publication.await().getOrThrow()

        assertEquals("", settingsFlow.value.publicPaykitBolt11PaymentHash)
        assertTrue(settingsFlow.value.publicPaykitCleanupPending)
    }

    @Test
    fun `older publication after an acknowledged replacement keeps the replacement pending`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitOnchainEnabled = false,
            publicPaykitUsdtEnabled = false,
            publicPaykitBolt11 = "lnbc1paid",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
        )
        stubPublicInvoice("lnbc1replacement", byteArrayOf(4, 5, 6))
        val appSyncStarted = CompletableDeferred<Unit>()
        val resumeAppSync = CompletableDeferred<Unit>()
        whenever(paykitSdkService.syncPaykitApp(anyOrNull(), any(), any())).doSuspendableAnswer {
            appSyncStarted.complete(Unit)
            resumeAppSync.await()
            true
        }
        val older = async { sut.syncCurrentPublishedEndpoints() }
        appSyncStarted.await()
        sut.refreshPublishedBolt11ForPayment("010203", admitPublication = { it() }).getOrThrow()
        assertEquals("lnbc1replacement", settingsFlow.value.publicPaykitBolt11)
        assertFalse(settingsFlow.value.publicPaykitCleanupPending)
        resumeAppSync.complete(Unit)
        older.await().getOrThrow()

        val endpoints = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService, times(2)) {
            syncPublicEndpointsWithEpoch(endpoints.capture(), any(), anyOrNull())
        }
        assertEquals(listOf("lnbc1replacement", "lnbc1paid"), endpoints.allValues.map { it.single().value })
        assertTrue(settingsFlow.value.publicPaykitCleanupPending)
        sut.syncCurrentPublishedEndpoints().getOrThrow()
        verifyBlocking(paykitSdkService, times(3)) {
            syncPublicEndpointsWithEpoch(endpoints.capture(), any(), anyOrNull())
        }
        assertEquals("lnbc1replacement", endpoints.lastValue.single().value)
        assertFalse(settingsFlow.value.publicPaykitCleanupPending)
    }

    @Test
    fun `older onchain publication after an acknowledged rotation keeps the replacement pending`() = test {
        for (cancelAfterAdmission in listOf(false, true)) {
            clearInvocations(paykitSdkService)
            settingsFlow.value = SettingsData(
                sharesPublicPaykitEndpoints = true,
                publicPaykitLightningEnabled = false,
                publicPaykitOnchainEnabled = true,
                publicPaykitUsdtEnabled = false,
                publicPaykitCleanupPending = true,
            )
            var reservedAddress = "bc1qpublic"
            doSuspendableAnswer {
                Result.success(reservedAddress)
            }.whenever(addressReservationRepo).currentOrRotatedPublicAddress(eq("pubkyself"))
            doSuspendableAnswer {
                it.getArgument<suspend (Boolean) -> Unit>(2)(it.getArgument<String>(1) == reservedAddress)
            }.whenever(addressReservationRepo).withPublicAddressMatch(eq("pubkyself"), any(), any())
            val appSyncStarted = CompletableDeferred<Unit>()
            val resumeAppSync = CompletableDeferred<Unit>()
            val writeStarted = CompletableDeferred<Unit>()
            val resumeWrite = CompletableDeferred<Unit>()
            var remoteAddress: String? = null
            doSuspendableAnswer {
                val address = it.getArgument<List<Endpoint>>(0).single().value
                if (cancelAfterAdmission && address == "bc1qpublic") {
                    withContext(NonCancellable) {
                        writeStarted.complete(Unit)
                        resumeWrite.await()
                        remoteAddress = address
                    }
                    currentCoroutineContext().ensureActive()
                } else {
                    remoteAddress = address
                }
                syncReport()
            }.whenever(paykitSdkService).syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())
            whenever(paykitSdkService.syncPaykitApp(anyOrNull(), any(), any())).doSuspendableAnswer {
                if (!appSyncStarted.isCompleted) {
                    appSyncStarted.complete(Unit)
                    resumeAppSync.await()
                }
                true
            }
            val older = async { sut.syncCurrentPublishedEndpoints().getOrThrow() }
            appSyncStarted.await()
            reservedAddress = "bc1qrotated"
            sut.syncCurrentPublishedEndpoints().getOrThrow()
            assertFalse(settingsFlow.value.publicPaykitCleanupPending)
            resumeAppSync.complete(Unit)
            if (cancelAfterAdmission) {
                writeStarted.await()
                older.cancel()
                resumeWrite.complete(Unit)
                assertFailsWith<CancellationException> { older.await() }
            } else {
                older.await()
            }

            val endpoints = argumentCaptor<List<Endpoint>>()
            verifyBlocking(paykitSdkService, times(2)) {
                syncPublicEndpointsWithEpoch(endpoints.capture(), any(), anyOrNull())
            }
            assertEquals(listOf("bc1qrotated", "bc1qpublic"), endpoints.allValues.map { it.single().value })
            assertTrue(endpoints.allValues.all { it.single().methodId == MethodId.P2wpkh })
            assertEquals("bc1qpublic", remoteAddress)
            assertTrue(settingsFlow.value.publicPaykitCleanupPending)
            sut.syncCurrentPublishedEndpoints().getOrThrow()
            verifyBlocking(paykitSdkService, times(3)) {
                syncPublicEndpointsWithEpoch(endpoints.capture(), any(), anyOrNull())
            }
            assertEquals("bc1qrotated", endpoints.lastValue.single().value)
            assertEquals("bc1qrotated", remoteAddress)
            assertFalse(settingsFlow.value.publicPaykitCleanupPending)
            verifyNoInteractions(lightningRepo, coreService)
        }
    }

    @Test
    fun `public address preparation and acknowledgement retain their original sign in`() = test {
        for (boundary in listOf("reservation", "acknowledgement")) {
            clearInvocations(paykitSdkService)
            val original = PubkySignIn("pubkyself", 0L)
            var signIn = original
            whenever(pubkyRepo.currentSignIn()).thenAnswer { signIn }
            whenever(pubkyRepo.isCurrent(any())).thenAnswer { it.getArgument<PubkySignIn>(0) === signIn }
            settingsFlow.value = SettingsData(
                sharesPublicPaykitEndpoints = true,
                publicPaykitLightningEnabled = false,
                publicPaykitUsdtEnabled = false,
            )
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var acknowledging = false
            doSuspendableAnswer {
                assertEquals(original.publicKey, it.getArgument<String>(0))
                if (boundary == "reservation") {
                    entered.complete(Unit)
                    release.await()
                }
                Result.success("bc1qpublic")
            }.whenever(addressReservationRepo).currentOrRotatedPublicAddress(any())
            doSuspendableAnswer {
                assertEquals(original.publicKey, it.getArgument<String>(0))
                acknowledging = true
                it.getArgument<suspend (Boolean) -> Unit>(2)(true)
            }.whenever(addressReservationRepo).withPublicAddressMatch(any(), any(), any())
            doSuspendableAnswer {
                if (acknowledging) {
                    entered.complete(Unit)
                    release.await()
                }
                settingsFlow.value = it.getArgument<(SettingsData) -> SettingsData>(0)(settingsFlow.value)
            }.whenever(settingsStore).update(any())
            val publication = async { sut.syncCurrentPublishedEndpoints() }
            entered.await()
            signIn = PubkySignIn(if (boundary == "reservation") "replacement" else original.publicKey, 1L)
            val replacement = settingsFlow.value.copy(
                publicPaykitBolt11 = "replacement invoice",
                publicPaykitCleanupPending = boundary == "acknowledgement",
            )
            settingsFlow.value = replacement
            release.complete(Unit)
            publication.await().getOrThrow()

            assertEquals(replacement, settingsFlow.value, boundary)
            verifyBlocking(paykitSdkService, times(if (boundary == "reservation") 0 else 1)) {
                syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())
            }
        }
    }

    @Test
    fun `cancelled public address preparation restores repair after reservation delivery`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
            publicPaykitCleanupPending = true,
        )
        whenever(addressReservationRepo.currentOrRotatedPublicAddress(any())).doSuspendableAnswer {
            settingsFlow.value = settingsFlow.value.copy(publicPaykitCleanupPending = false)
            currentCoroutineContext().cancel()
            Result.success("bc1qrotated")
        }
        val publication = async { sut.syncCurrentPublishedEndpoints() }

        assertFailsWith<CancellationException> { publication.await() }
        assertTrue(settingsFlow.value.publicPaykitCleanupPending)
        verifyNoInteractions(paykitSdkService)
    }

    @Test
    fun `automatic refresh reuses matching endpoints after setup acknowledgement`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            if (!entered.isCompleted) {
                entered.complete(Unit)
                release.await()
            }
            it.getArgument<suspend (Boolean) -> Unit>(2)(true)
        }.whenever(addressReservationRepo).withPublicAddressMatch(any(), any(), any())
        val published = syncReport()
        whenever(paykitSdkService.syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())).thenReturn(published)
        val first = async { sut.syncPublishedEndpoints(publish = true) }
        entered.await()
        val later = async { sut.syncCurrentPublishedEndpoints() }

        assertFalse(later.isCompleted)
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
        release.complete(Unit)
        first.await().getOrThrow()
        later.await().getOrThrow()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), eq(published)) }
        assertFalse(settingsFlow.value.publicPaykitCleanupPending)
        sut.syncCurrentPublishedEndpoints().getOrThrow()
        verifyBlocking(paykitSdkService, times(2)) { syncPublicEndpointsWithEpoch(any(), any(), isNull()) }
        assertFalse(settingsFlow.value.publicPaykitCleanupPending)
    }

    @Test
    fun `overlapping refresh can reuse a paid invoice replacement after acknowledgement`() = test {
        for (cancelBeforeAcknowledgement in listOf(false, true)) {
            sut = createRepo()
            clearInvocations(paykitSdkService)
            settingsFlow.value = SettingsData(
                sharesPublicPaykitEndpoints = true,
                publicPaykitUsdtEnabled = false,
                publicPaykitBolt11 = "lnbc1paid",
                publicPaykitBolt11PaymentHash = "010203",
                publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
            )
            stubPublicInvoice("lnbc1replacement", byteArrayOf(4, 5, 6))
            val published = syncReport()
            whenever(paykitSdkService.syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())).thenReturn(published)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            doSuspendableAnswer {
                if (entered.complete(Unit)) release.await()
                it.getArgument<suspend (Boolean) -> Unit>(2)(true)
            }.whenever(addressReservationRepo).withPublicAddressMatch(any(), any(), any())

            val paid = async { sut.refreshPublishedBolt11ForPayment("010203", admitPublication = { it() }) }
            entered.await()
            val refresh = async { sut.syncCurrentPublishedEndpoints() }
            assertFalse(refresh.isCompleted)
            if (cancelBeforeAcknowledgement) {
                paid.cancelAndJoin()
            } else {
                release.complete(Unit)
                paid.await().getOrThrow()
            }
            refresh.await().getOrThrow()

            if (cancelBeforeAcknowledgement) {
                verifyBlocking(paykitSdkService, times(2)) { syncPublicEndpointsWithEpoch(any(), any(), isNull()) }
            } else {
                verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), isNull()) }
                verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), eq(published)) }
            }
            assertEquals("lnbc1replacement", settingsFlow.value.publicPaykitBolt11)
            assertFalse(settingsFlow.value.publicPaykitCleanupPending)
        }
    }

    @Test
    fun `publication acknowledged after a separate endpoint change stays pending`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitUsdtEnabled = false,
        )
        var epoch = 0L
        whenever(paykitSdkService.publicEndpointSyncEpoch()).thenAnswer { epoch }
        val acknowledgeEntered = CompletableDeferred<Unit>()
        val releaseAcknowledgement = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            acknowledgeEntered.complete(Unit)
            releaseAcknowledgement.await()
            it.getArgument<suspend (Boolean) -> Unit>(2)(true)
        }.whenever(addressReservationRepo).withPublicAddressMatch(any(), any(), any())

        val publication = async { sut.syncCurrentPublishedEndpoints() }
        acknowledgeEntered.await()
        epoch = 2L
        releaseAcknowledgement.complete(Unit)
        publication.await().getOrThrow()

        assertTrue(settingsFlow.value.publicPaykitCleanupPending)
    }

    @Test
    fun `syncCurrentPublishedEndpoints waits only for session restoration and remains cancellable`() = test {
        isRestoringSession.value = true
        publicKey.value = null
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )

        val cancelledPublication = async { sut.syncCurrentPublishedEndpoints() }
        assertFalse(cancelledPublication.isCompleted)
        cancelledPublication.cancelAndJoin()
        assertTrue(cancelledPublication.isCancelled)
        verifyNoInteractions(paykitSdkService)

        val publication = async { sut.syncCurrentPublishedEndpoints() }
        assertFalse(publication.isCompleted)
        verifyNoInteractions(paykitSdkService)
        publicKey.value = "pubkyself"
        isRestoringSession.value = false

        publication.await().getOrThrow()
        verifyBlocking(paykitSdkService) { syncPaykitApp(isNull(), eq(Priority.Background), any()) }
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
        verifyBlocking(pubkyRepo, never()) { currentPublicKey() }
        verifyBlocking(pubkyRepo, never()) { awaitInitialization() }
        verifyBlocking(pubkyRepo, never()) { initialize() }
    }

    @Test
    fun `syncPublishedEndpoints uses the reserved public onchain endpoint`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitUsdtEnabled = false,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        whenever { addressReservationRepo.currentOrRotatedPublicAddress(any()) }.thenReturn(Result.success("bc1qfresh"))

        val result = sut.syncPublishedEndpoints(publish = true)

        assertTrue(result.isSuccess)
        val captor = argumentCaptor<List<Endpoint>>()
        verifyBlocking(addressReservationRepo) { currentOrRotatedPublicAddress("pubkyself") }
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(captor.capture(), any(), anyOrNull()) }
        assertEquals(listOf(MethodId.P2wpkh), captor.firstValue.map { it.methodId })
        assertEquals("bc1qfresh", captor.firstValue.single().value)
    }

    @Test
    fun `syncPublishedEndpoints publishes a spark invoice once spark is ready`() = test {
        settingsFlow.value = settingsFlow.value.copy(publicPaykitOnchainEnabled = false)
        stubPublicInvoice(PUBLIC_BOLT11, byteArrayOf(1, 2, 3))
        whenever(lightningRepo.canReceive()).thenReturn(true)

        val result = sut.syncPublishedEndpoints(publish = true)

        assertTrue(result.isSuccess)
        verifyBlocking(lightningRepo) { awaitSparkReady() }
        val captor = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(captor.capture(), any(), anyOrNull()) }
        assertEquals(PUBLIC_BOLT11, captor.firstValue.first { it.methodId == MethodId.Bolt11 }.value)
    }

    @Test
    fun `syncPublishedEndpoints replaces a cached node invoice with a spark one`() = test {
        settingsFlow.value = settingsFlow.value.copy(
            publicPaykitOnchainEnabled = false,
            publicPaykitBolt11 = "lnbc1node",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
        )
        stubPublicInvoice(PUBLIC_BOLT11, byteArrayOf(4, 5, 6))
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.needsSparkInvoice("lnbc1node", "010203")).thenReturn(true)

        sut.syncPublishedEndpoints(publish = true).getOrThrow()

        val captor = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(captor.capture(), any(), anyOrNull()) }
        assertEquals(PUBLIC_BOLT11, captor.firstValue.first { it.methodId == MethodId.Bolt11 }.value)
        assertEquals(PUBLIC_BOLT11, settingsFlow.value.publicPaykitBolt11)
    }

    @Test
    fun `syncPublishedEndpoints keeps the cached invoice when its spark replacement fails`() = test {
        settingsFlow.value = settingsFlow.value.copy(
            publicPaykitOnchainEnabled = false,
            publicPaykitBolt11 = "lnbc1node",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
        )
        stubPublicInvoice(PUBLIC_BOLT11, byteArrayOf(4, 5, 6))
        whenever(
            lightningRepo.createInvoice(
                amountSats = null,
                description = "",
                expirySeconds = PUBLIC_BOLT11_EXPIRY_SECONDS,
            )
        ).thenReturn(Result.failure(AppError("spark unavailable")))
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(lightningRepo.needsSparkInvoice("lnbc1node", "010203")).thenReturn(true)

        sut.syncPublishedEndpoints(publish = true).getOrThrow()

        val captor = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(captor.capture(), any(), anyOrNull()) }
        assertEquals("lnbc1node", captor.firstValue.first { it.methodId == MethodId.Bolt11 }.value)
        assertEquals("lnbc1node", settingsFlow.value.publicPaykitBolt11)
        assertTrue(settingsFlow.value.publicPaykitCleanupPending, "The Spark replacement is retried")

        stubPublicInvoice(PUBLIC_BOLT11, byteArrayOf(4, 5, 6))
        sut.syncPublishedEndpoints(publish = true).getOrThrow()

        assertEquals(PUBLIC_BOLT11, settingsFlow.value.publicPaykitBolt11)
        assertFalse(settingsFlow.value.publicPaykitCleanupPending, "A replacement that succeeds ends the retry")
    }

    @Test
    fun `syncPublishedEndpoints publishes the savings address alone while spark cannot receive`() = test {
        whenever(lightningRepo.canReceive()).thenReturn(false)

        sut.syncPublishedEndpoints(publish = true).getOrThrow()

        val captor = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(captor.capture(), any(), anyOrNull()) }
        assertTrue(captor.firstValue.none { it.methodId == MethodId.Bolt11 })
        assertEquals("bc1ptest", captor.firstValue.single().value)
    }

    @Test
    fun `syncPublishedEndpoints publishes lightning alone while savings give no address`() = test {
        stubPublicInvoice(PUBLIC_BOLT11, byteArrayOf(1, 2, 3))
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(addressReservationRepo.currentOrRotatedPublicAddress(any()))
            .thenReturn(Result.failure(OnchainWalletNotOpen()))

        sut.syncPublishedEndpoints(publish = true).getOrThrow()

        val captor = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(captor.capture(), any(), anyOrNull()) }
        assertEquals(PUBLIC_BOLT11, captor.firstValue.single().value)
    }

    @Test
    fun `syncPublishedEndpoints publishes savings alone when the new invoice has no route hints`() = test {
        stubPublicInvoice(PUBLIC_BOLT11, byteArrayOf(1, 2, 3))
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever { lightningRepo.hasRouteHints(PUBLIC_BOLT11) }.thenReturn(false)

        sut.syncPublishedEndpoints(publish = true).getOrThrow()

        val captor = argumentCaptor<List<Endpoint>>()
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(captor.capture(), any(), anyOrNull()) }
        assertEquals("bc1ptest", captor.firstValue.single().value)
        assertEquals("", settingsFlow.value.publicPaykitBolt11)
    }

    @Test
    fun `syncPublishedEndpoints fails and publishes nothing when the address fails for another reason`() = test {
        stubPublicInvoice(PUBLIC_BOLT11, byteArrayOf(1, 2, 3))
        whenever(lightningRepo.canReceive()).thenReturn(true)
        val error = AppError("ledger unreadable")
        whenever(addressReservationRepo.currentOrRotatedPublicAddress(any())).thenReturn(Result.failure(error))

        assertEquals(error, sut.syncPublishedEndpoints(publish = true).exceptionOrNull())
        verifyBlocking(paykitSdkService, never()) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
    }

    @Test
    fun `syncPublishedEndpoints fails when only lightning is offered and spark cannot receive`() = test {
        settingsFlow.value = settingsFlow.value.copy(publicPaykitOnchainEnabled = false)
        stubPublicInvoice(PUBLIC_BOLT11, byteArrayOf(1, 2, 3))
        whenever(lightningRepo.canReceive()).thenReturn(false)

        val result = sut.syncPublishedEndpoints(publish = true)

        assertEquals(PublicPaykitError.RouteHintsUnavailable, result.exceptionOrNull())
        verifyBlocking(paykitSdkService, never()) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
    }

    @Test
    fun `syncPublishedEndpoints does not publish endpoints when app registration fails`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitUsdtEnabled = false,
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = true,
        )
        val appError = RuntimeException("app registration failed")
        whenever { paykitSdkService.syncPaykitApp(isNull(), eq(Priority.Ordered), any()) }
            .thenThrow(appError)

        val error = sut.syncPublishedEndpoints(publish = true).exceptionOrNull()

        assertEquals(appError, error)
        verifyBlocking(paykitSdkService, never()) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
    }

    @Test
    fun `syncPublishedEndpoints remove clears SDK public endpoints and metadata`() = test {
        for (priority in listOf(Priority.Ordered, Priority.Interactive)) {
            clearInvocations(paykitSdkService)
            settingsFlow.value = SettingsData(
                publicPaykitUsdtEnabled = false,
                publicPaykitBolt11 = "lnbc1old",
                publicPaykitBolt11PaymentHash = "010203",
                publicPaykitBolt11ExpiresAtMillis = freshExpiryMillis(),
                publicPaykitCleanupPending = true,
            )

            val result = if (priority == Priority.Ordered) {
                sut.syncPublishedEndpoints(publish = false)
            } else {
                sut.syncPublishedEndpoints(publish = false, appSyncPriority = priority)
            }

            assertTrue(result.isSuccess)
            assertEquals("", settingsFlow.value.publicPaykitBolt11)
            assertEquals(false, settingsFlow.value.publicPaykitCleanupPending)
            inOrder(paykitSdkService) {
                verify(paykitSdkService).syncPublicEndpointsWithEpoch(eq(emptyList()), any(), anyOrNull())
                verify(paykitSdkService).syncPaykitApp(privatePaymentsEnabled = null, priority = priority)
            }
        }
    }

    @Test
    fun `intentional public removal does not require the sharing preference to be disabled first`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitBolt11 = "lnbc1old",
            publicPaykitCleanupPending = true,
        )

        sut.syncPublishedEndpoints(false).getOrThrow()

        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(eq(emptyList()), any(), anyOrNull()) }
        verifyBlocking(paykitSdkService) { syncPaykitApp(null, Priority.Ordered) }
        assertTrue(settingsFlow.value.sharesPublicPaykitEndpoints)
        assertEquals("", settingsFlow.value.publicPaykitBolt11)
        assertFalse(settingsFlow.value.publicPaykitCleanupPending)
    }

    @Test
    fun `syncPublishedEndpoints remove keeps cleanup pending when app capability update fails`() = test {
        settingsFlow.value = SettingsData(publicPaykitCleanupPending = true)
        val appError = RuntimeException("app registration failed")
        whenever { paykitSdkService.syncPaykitApp(privatePaymentsEnabled = null, priority = Priority.Ordered) }
            .thenThrow(appError)

        val error = sut.syncPublishedEndpoints(publish = false).exceptionOrNull()

        assertEquals(appError, error)
        assertTrue(settingsFlow.value.publicPaykitCleanupPending)
        verifyBlocking(paykitSdkService) { syncPublicEndpointsWithEpoch(eq(emptyList()), any(), anyOrNull()) }
    }

    @Test
    fun `syncPublishedEndpoints remove preserves both cleanup failures`() = test {
        val endpointError = RuntimeException("endpoint failed")
        val appError = RuntimeException("app registration failed")
        whenever {
            paykitSdkService.syncPublicEndpointsWithEpoch(eq(emptyList()), any(), anyOrNull())
        }.thenThrow(endpointError)
        whenever { paykitSdkService.syncPaykitApp(privatePaymentsEnabled = null, priority = Priority.Interactive) }
            .thenThrow(appError)

        val error = sut.syncPublishedEndpoints(
            publish = false,
            appSyncPriority = Priority.Interactive,
        ).exceptionOrNull()

        assertEquals(endpointError, error)
        assertEquals(listOf(appError), error?.suppressedExceptions)
        inOrder(paykitSdkService) {
            verify(paykitSdkService).syncPublicEndpointsWithEpoch(eq(emptyList()), any(), anyOrNull())
            verify(paykitSdkService).syncPaykitApp(privatePaymentsEnabled = null, priority = Priority.Interactive)
        }
    }

    @Test
    fun `syncCurrentPublishedEndpoints returns publication failed when SDK sync fails`() = test {
        whenever(paykitSdkService.syncPublicEndpointsWithEpoch(any(), any(), anyOrNull())).thenReturn(
            syncReport(
                failed = listOf(
                    EndpointSyncChange(
                        identifier = MethodId.P2tr.rawValue,
                        status = PublicationStatus.PENDING_PUBLICATION,
                        error = "failed",
                    ),
                ),
            ),
        )

        val error = sut.syncCurrentPublishedEndpoints().exceptionOrNull()

        assertEquals(PublicPaykitError.PublicationFailed, error)
    }

    @Test
    fun `syncCurrentPublishedEndpoints returns NoSupportedEndpoint when endpoint is required`() = test {
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            publicPaykitUsdtEnabled = false,
            publicPaykitOnchainEnabled = false,
        )
        whenever(lightningRepo.canReceive()).thenReturn(false)

        val error = sut.syncCurrentPublishedEndpoints(requireEndpoint = true).exceptionOrNull()

        assertEquals(PublicPaykitError.NoSupportedEndpoint, error)
        verifyBlocking(paykitSdkService, never()) { syncPublicEndpointsWithEpoch(any(), any(), anyOrNull()) }
    }

    @Test
    fun `beginPayment opens SDK resolved public endpoint`() = test {
        whenever {
            paykitSdkService.resolvePublicContactPayment("pubkycontact")
        }.thenReturn(
            resolution(
                resolvedEndpoint(
                    methodId = MethodId.Bolt11,
                    value = PUBLIC_BOLT11,
                ),
            ),
        )
        whenever(coreService.decode(PUBLIC_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PUBLIC_BOLT11, byteArrayOf(4, 5, 6))))

        val result = sut.beginPayment("pubkycontact").getOrThrow()

        assertEquals(
            PublicPaykitPaymentResult.Opened(
                PUBLIC_BOLT11,
                endpoints = listOf(
                    Endpoint(
                        MethodId.Bolt11,
                        PUBLIC_BOLT11,
                        rawPayload = PublicPaykitRepo.serializePayload(PUBLIC_BOLT11),
                        appId = "bitkit"
                    )
                )
            ),
            result
        )
    }

    @Test
    fun `beginPayment retains payable alternatives regardless of app order`() = test {
        val unavailableInvoice = "lnbcrt1unavailable"
        val endpoints = listOf(
            resolvedEndpoint(MethodId.Bolt11, unavailableInvoice),
            resolvedEndpoint(MethodId.Bolt11, PUBLIC_BOLT11).copy(appId = "another-wallet"),
        )
        whenever(coreService.decode(unavailableInvoice)).thenThrow(IllegalArgumentException("Invalid invoice"))
        whenever(coreService.decode(PUBLIC_BOLT11))
            .thenReturn(Scanner.Lightning(lightningInvoice(PUBLIC_BOLT11, byteArrayOf(4, 5, 6))))

        for (ordered in listOf(endpoints, endpoints.reversed())) {
            whenever { paykitSdkService.resolvePublicContactPayment("pubkycontact") }
                .thenReturn(resolution(*ordered.toTypedArray()))

            val result = sut.beginPayment("pubkycontact").getOrThrow()

            assertEquals(
                PublicPaykitPaymentResult.Opened(
                    PUBLIC_BOLT11,
                    endpoints = listOf(
                        Endpoint(
                            MethodId.Bolt11,
                            PUBLIC_BOLT11,
                            rawPayload = PublicPaykitRepo.serializePayload(PUBLIC_BOLT11),
                            appId = "another-wallet"
                        )
                    )
                ),
                result
            )
        }
    }

    @Test
    fun `payment launch results have reason specific incoming request failures`() {
        assertEquals(
            null,
            PublicPaykitPaymentResult.Opened(PUBLIC_BOLT11).incomingPaymentRequestFailureReason,
        )
        assertEquals(
            IncomingPaykitPaymentRequestFailureReason.NoSupportedEndpoint,
            PublicPaykitPaymentResult.NoEndpoint.incomingPaymentRequestFailureReason,
        )
        assertEquals(
            IncomingPaykitPaymentRequestFailureReason.EndpointNotPayable,
            PublicPaykitPaymentResult.NotOpened.incomingPaymentRequestFailureReason,
        )
        assertEquals(
            IncomingPaykitPaymentRequestFailureReason.PaymentDetailsPending,
            PublicPaykitPaymentResult.WaitingForUpdatedPaymentList.incomingPaymentRequestFailureReason,
        )
        assertEquals("presentation", IncomingPaykitPaymentRequestFailureReason.RequestExpired.category)
        assertEquals("request_expired", IncomingPaykitPaymentRequestFailureReason.RequestExpired.logValue)
    }

    private fun createRepo(
        pubkyRepo: PubkyRepo = this.pubkyRepo,
        lightningRepo: LightningRepo = this.lightningRepo,
        coreService: CoreService = this.coreService,
        paykitSdkService: PaykitSdkService = this.paykitSdkService,
        settingsStore: SettingsStore = this.settingsStore,
        clock: Clock = this.clock,
        ioDispatcher: CoroutineDispatcher = testDispatcher,
    ) = PublicPaykitRepo(
        ioDispatcher = ioDispatcher,
        pubkyRepo = pubkyRepo,
        addressReservationRepo = addressReservationRepo,
        lightningRepo = lightningRepo,
        coreService = coreService,
        usdtRepo = usdtRepo,
        paykitSdkService = paykitSdkService,
        settingsStore = settingsStore,
        clock = clock,
    )

    @Test
    fun `reservation failure prevents publication`() = test {
        settingsFlow.value = settingsFlow.value.copy(publicPaykitLightningEnabled = false)
        whenever(addressReservationRepo.currentOrRotatedPublicAddress(any()))
            .thenReturn(Result.failure(AppError("reservation storage unavailable")))

        assertTrue(sut.syncCurrentPublishedEndpoints().isFailure)
        verifyNoInteractions(paykitSdkService)
    }

    @Test
    fun `explicit publication API cannot enable sharing by itself`() = test {
        settingsFlow.value = SettingsData(sharesPrivatePaykitEndpoints = true)
        sut.syncPublishedEndpoints(publish = true).getOrThrow()
        verifyNoInteractions(addressReservationRepo, paykitSdkService)
        assertFalse(settingsFlow.value.sharesPublicPaykitEndpoints)
        assertTrue(settingsFlow.value.sharesPrivatePaykitEndpoints)
    }

    private fun resolution(vararg endpoints: PaykitResolvedPaymentEndpoint) = PaykitPublicContactPaymentResolution(
        payableEndpoints = endpoints.toList(),
    )

    private fun resolvedEndpoint(
        methodId: MethodId,
        value: String,
    ): PaykitResolvedPaymentEndpoint {
        return PaykitResolvedPaymentEndpoint(
            appId = "bitkit",
            identifier = methodId.rawValue,
            payload = PublicPaykitRepo.serializePayload(value),
        )
    }

    private fun syncReport(
        failed: List<EndpointSyncChange> = emptyList(),
    ) = PublicEndpointSync(EndpointSyncReport(emptyList(), emptyList(), failed), epoch = 0L)

    private fun freshExpiryMillis() = NOW_MILLIS + 1.hours.inWholeMilliseconds

    private suspend fun stubPublicInvoice(
        bolt11: String,
        paymentHash: ByteArray,
    ) {
        whenever(lightningRepo.canReceive()).thenReturn(true)
        whenever(
            lightningRepo.createInvoice(
                amountSats = null,
                description = "",
                expirySeconds = PUBLIC_BOLT11_EXPIRY_SECONDS,
            )
        ).thenReturn(Result.success(bolt11))
        whenever(coreService.decode(bolt11)).thenReturn(Scanner.Lightning(lightningInvoice(bolt11, paymentHash)))
    }

    private fun lightningInvoice(bolt11: String, paymentHash: ByteArray) = LightningInvoice(
        bolt11 = bolt11,
        paymentHash = paymentHash,
        amountSatoshis = 0uL,
        timestampSeconds = 0uL,
        expirySeconds = PUBLIC_BOLT11_EXPIRY_SECONDS.toULong(),
        isExpired = false,
        description = "",
        networkType = NetworkType.REGTEST,
        payeeNodeId = null,
    )
}
