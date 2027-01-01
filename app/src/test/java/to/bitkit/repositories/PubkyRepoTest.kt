package to.bitkit.repositories

import androidx.datastore.core.DataStore
import app.cash.turbine.test
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import com.synonym.paykit.ContactRecord
import com.synonym.paykit.ContactUpdate
import com.synonym.paykit.PaykitException
import com.synonym.paykit.PaykitProfile
import com.synonym.paykit.PaykitProfileRecord
import com.synonym.paykit.PaykitSdk
import com.synonym.paykit.PaykitStateObservation
import com.synonym.paykit.ProfileResolution
import com.synonym.paykit.ProfileSource
import com.synonym.paykit.PubkyAuthCompanionClaim
import com.synonym.paykit.PubkyAuthDetails
import com.synonym.paykit.PubkyGrantLogout
import com.synonym.paykit.PubkyGrantLogoutReceipt
import com.synonym.paykit.PubkyProfileSnapshot
import com.synonym.paykit.PubkyProfileUpdate
import com.synonym.paykit.PubkySessionBootstrapResult
import com.synonym.paykit.PublicationStatus
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.nullableArgumentCaptor
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.mockito.verification.VerificationMode
import to.bitkit.data.ProfileRemovalState
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.PubkyCachedProfile
import to.bitkit.data.PubkyImageCacheEpoch
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.data.sharedpubky.SharedPubkyContract
import to.bitkit.ext.isPaykitTemporarilyUnavailable
import to.bitkit.ext.isWebLink
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthClaim.Item
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileData
import to.bitkit.models.PubkyProfileDataLink
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.PubkySessionBackupKind
import to.bitkit.models.PubkySessionBackupV1
import to.bitkit.services.PaykitProfileDeletionSnapshot
import to.bitkit.services.PaykitProfileLogout
import to.bitkit.services.PaykitReadLane
import to.bitkit.services.PaykitSdkService
import to.bitkit.services.PubkyRingAuthTimeoutError
import to.bitkit.services.PubkyService
import to.bitkit.services.isWalletWipeInProgress
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.forEachCase
import to.bitkit.test.noQueuedListRepo
import to.bitkit.usecases.ProfileRemovalCoordinator
import to.bitkit.usecases.ProfileRemovalFailure
import to.bitkit.utils.AppError
import java.io.IOException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import com.synonym.paykit.PubkyProfile as SdkPubkyProfile
import com.synonym.paykit.PubkyProfileLink as SdkPubkyProfileLink

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class PubkyRepoTest : BaseUnitTest() {
    companion object {
        /** Public reads `PaykitSdkService` runs at once. */
        private const val PUBLIC_READ_SLOTS = 6

        /** Time a busy follow read holds its read slot in the read slot tests, less than the follow timeout. */
        private val BUSY_READ_TIME = 7_000.milliseconds

        // Valid 52-char z-base-32 key (+ "pubky" prefix = 57 chars)
        private const val VALID_CONTACT_KEY_A = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val NON_CANONICAL_CONTACT_KEY_A = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val VALID_CONTACT_KEY_B = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val VALID_SELF_KEY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"

        private val LOCAL_SEED_BACKUP = PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed)

        /** More follows than `PaykitSdkService` runs public reads at once, so some wait for a read slot. */
        private const val MORE_FOLLOWS_THAN_READ_SLOTS = 8

        /** Saved contacts whose background lookups finish one after another in the batching test. */
        private const val BATCHED_CONTACTS = 20

        /** Virtual time between two background lookup results in the batching test. */
        private val BATCHED_LOOKUP_INTERVAL = 50.milliseconds
    }

    private lateinit var sut: PubkyRepo

    @Test
    fun `removal rejects every competing identity entry before it changes credentials or settings`() = test {
        advanceUntilIdle()
        whenever { pubkyService.withProfileRemoval<Unit>(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1).invoke()
        }
        val release = CompletableDeferred<Unit>()
        val removal = async { sut.performProfileRemoval(sut.profileOwner()) { release.await() } }
        runCurrent()
        clearInvocations(pubkyService, keychain, settingsStore)
        val entries = listOf<suspend () -> Result<*>>(
            { sut.initialize() },
            { sut.checkAdoptedSource() },
            { sut.adoptRingIdentity(VALID_SELF_KEY) },
            { sut.createIdentity("Name", "", emptyList(), emptyList(), null) },
            { sut.saveProfile("Name", "", emptyList(), emptyList(), null) },
            { sut.approveSignupAuth(directSignupRequest()) },
            { sut.approveAuth("auth", "capabilities", "client") },
            { sut.approveAuthWithCompanionClaim("auth", "client", byteArrayOf()) },
            { sut.restoreSessionBackupState(null) },
            { sut.signOut() },
            { sut.forgetUnrestoredIdentity() },
        )
        try {
            entries.forEach { assertSame(PubkyIdentityBusy, it().exceptionOrNull()) }
            assertFalse(sut.hasSecretKey())
            assertFalse(sut.restoreSessionIfNeeded())
            assertFailsWith<PubkyIdentityBusy> { sut.wipeLocalState() }
            verify(keychain, never()).delete(any())
            verify(keychain, never()).upsertString(any(), any())
            verify(settingsStore, never()).update(any())
            verify(pubkyService, never()).signOut()
            verify(pubkyService, never()).forgetSessionAccess()
        } finally {
            release.complete(Unit)
        }
        assertTrue(removal.await().isSuccess)
    }

    @Test
    fun `removal cannot start during the local tail of Ring adoption`() = test {
        advanceUntilIdle()
        val ringPubky = stubRingCredential()
        val releaseContacts = CompletableDeferred<Unit>()
        whenever(pubkyService.contactRecords()).doSuspendableAnswer {
            releaseContacts.await()
            emptyList()
        }
        val adoption = async { sut.adoptRingIdentity(ringPubky) }
        try {
            runCurrent()
            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
            assertFalse(adoption.isCompleted)
            val removal = sut.performProfileRemoval(sut.profileOwner()) { error("removal admitted during adoption") }
            assertSame(PubkyIdentityBusy, removal.exceptionOrNull())
        } finally {
            releaseContacts.complete(Unit)
        }
        assertTrue(adoption.await().isSuccess)
    }

    @Test
    fun `removal preserves its original owner and returns the ended generation after signout`() = test {
        authenticateForTesting()
        whenever { pubkyService.withProfileRemoval<Unit>(any(), any()) }.doSuspendableAnswer {
            assertTrue(it.getArgument<() -> Boolean>(0).invoke())
            it.getArgument<suspend () -> Unit>(1).invoke()
        }
        val original = sut.profileOwner()
        val completion = sut.performProfileRemoval(original) { sut.finishProfileRemovalLocally() }.getOrThrow()
        assertFalse(sut.isProfileOwnerCurrent(original))
        assertTrue(sut.isProfileOwnerCurrent(completion))
        assertNull(sut.publicKey.value)
        assertTrue(sut.performProfileRemoval(original) { error("obsolete owner admitted") }.isFailure)
    }

    @Test
    fun `completed removal schedules a new backup under its original admission`() = test {
        advanceUntilIdle()
        whenever { pubkyService.withProfileRemoval<Unit>(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1).invoke()
        }
        val version = sut.backupStateVersion.value
        sut.performProfileRemoval(sut.profileOwner()) {
            sut.notifyProfileRemovalCompleted()
        }.getOrThrow()
        assertEquals(version + 1, sut.backupStateVersion.value)
        assertFailsWith<IllegalStateException> { sut.notifyProfileRemovalCompleted() }
    }

    @Test
    fun `unreadable removal state fails restoration closed without escaping resume`() = test {
        var unavailable = true
        val store = ProfileRemovalStore(object : DataStore<ProfileRemovalState> {
            override val data = flow {
                if (unavailable) throw IOException("Local read unavailable")
                emit(ProfileRemovalState())
            }
            override suspend fun updateData(
                transform: suspend (ProfileRemovalState) -> ProfileRemovalState,
            ): ProfileRemovalState = error("Resume must not change recovery state")
        })
        val resumed = createSut(removalStore = store)
        try {
            assertFalse(resumed.restoreSessionIfNeeded())
            assertFalse(resumed.isRestoringSession.value)
            assertFalse(resumed.sessionRestorationFailed.value)
            assertTrue(resumed.requiresProfileRecovery())
        } finally {
            unavailable = false
        }
    }

    @Test
    fun `pending removal restart refuses activation and settles restoration without clearing credentials`() = test {
        advanceUntilIdle()
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved-session")
        clearInvocations(pubkyService, keychain)
        val restarted = createSut()
        advanceUntilIdle()
        assertFalse(restarted.isRestoringSession.value)
        assertFalse(restarted.sessionRestorationFailed.value)
        repeat(3) {
            restarted.clearSessionRestorationFailed()
            assertFalse(restarted.restoreSessionIfNeeded())
            assertFalse(restarted.sessionRestorationFailed.value)
            assertTrue(restarted.requiresProfileRecovery())
        }
        assertEquals(PubkyIdentityReadiness.RecoveryRequired, restarted.awaitIdentityReady())
        assertTrue(restarted.initialize().isFailure)
        verify(pubkyService, never()).initialize()
        verify(pubkyService, never()).initializeAndImportSession(any())
        verify(keychain, never()).delete(any())
        assertEquals(id, profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `pending removal rejects new identity and reports unavailable even with an old active profile`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
        clearInvocations(pubkyService, keychain)
        assertEquals(PubkyIdentityReadiness.RecoveryRequired, sut.awaitIdentityReady())
        assertTrue(sut.adoptRingIdentity(VALID_CONTACT_KEY_A).isFailure)
        assertTrue(sut.restoreSessionBackupState(null).isFailure)
        assertTrue(sut.republishIdentityIfNeeded().isFailure)
        verify(keychain, never()).delete(any())
        assertEquals(id, profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `pending removal grants exact marker scope before SDK admission`() = test {
        advanceUntilIdle()
        val id = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
        whenever { pubkyService.withProfileRemoval<Unit>(any(), any()) }.doSuspendableAnswer {
            profileRemovalStore.requireAccess()
            it.getArgument<suspend () -> Unit>(1).invoke()
        }
        var reached = false
        assertTrue(sut.performProfileRemoval(sut.profileOwner(), id) { reached = true }.isSuccess)
        assertTrue(reached)
        assertTrue(sut.performProfileRemoval(sut.profileOwner(), UUID.randomUUID().toString()) {}.isFailure)
        assertEquals(id, profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `strict local completion does not clear metadata when credentials cannot be forgotten`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val owner = sut.profileOwner()
        whenever { pubkyService.withProfileRemoval<Unit>(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1).invoke()
        }
        whenever { pubkyService.forgetLocalProfileAccess() }.thenAnswer { error("keychain unavailable") }
        clearInvocations(pubkyStore, settingsStore)
        assertTrue(sut.performProfileRemoval(owner) { sut.finishProfileRemovalLocally() }.isFailure)
        assertTrue(sut.isProfileOwnerCurrent(owner))
        verify(pubkyStore, never()).reset()
        verify(settingsStore, never()).update(any())
        verify(pubkyService, never()).signOut()
    }

    @Test
    fun `strict local completion ends old writers before reset and propagates cache failure`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val owner = sut.profileOwner()
        val version = sut.backupStateVersion.value
        whenever { pubkyService.withProfileRemoval<Unit>(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1).invoke()
        }
        whenever { pubkyStore.reset() }.thenAnswer {
            assertFalse(sut.isProfileOwnerCurrent(owner))
            error("cache unavailable")
        }
        assertTrue(sut.performProfileRemoval(owner) { sut.finishProfileRemovalLocally() }.isFailure)
        assertNull(sut.publicKey.value)
        assertTrue(sut.backupStateVersion.value > version)
        verify(pubkyService).forgetLocalProfileAccess()
    }

    @Test
    fun `failed wipe after pending removal does not resume identity loads`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        advanceUntilIdle()
        val id = UUID.randomUUID().toString()
        val wipeEntered = CompletableDeferred<Unit>()
        val failWipe = CompletableDeferred<Unit>()
        val wipe = async {
            runSuspendCatching {
                sut.withWalletWipeAdmission {
                    wipeEntered.complete(Unit)
                    failWipe.await()
                    profileRemovalStore.withAccess(id) { profileRemovalStore.begin(id) }
                    error("wipeStorage failed")
                }
            }
        }
        wipeEntered.await()
        assertFalse(sut.restoreSessionIfNeeded())
        clearInvocations(pubkyService)
        failWipe.complete(Unit)
        assertTrue(wipe.await().isFailure)
        advanceUntilIdle()
        assertTrue(sut.requiresProfileRecovery())
        verify(pubkyService, never()).fetchPaykitProfile(any())
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(any())
        verify(pubkyService, never()).observedContactRecords(any())
    }

    @Test
    fun `startup tail does not clear a later restore in flight`() = test {
        advanceUntilIdle()
        stubAdoptedRingSource()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(sharedPubkyClient.ringCredential(any())).thenReturn(Result.failure(TestAppError("Unavailable")))
        val ringCheck = CompletableDeferred<Unit>()
        whenever { sharedPubkyClient.listRingIdentities() }.doSuspendableAnswer {
            ringCheck.await()
            Result.success(persistentListOf(VALID_SELF_KEY.removePrefix("pubky")))
        }
        val retryImport = CompletableDeferred<Unit>()
        var imports = 0
        whenever { pubkyService.importSession("saved_session") }.doSuspendableAnswer {
            if (imports++ == 0) throw TestAppError("Offline")
            retryImport.await()
            VALID_SELF_KEY
        }
        val restarted = createSut()
        restarted.awaitInitialization()
        runCurrent()
        assertFalse(restarted.isRestoringSession.value)

        val retry = async { restarted.restoreSessionIfNeeded() }
        runCurrent()
        assertTrue(restarted.isRestoringSession.value, "retry restore should be in flight")
        ringCheck.complete(Unit)
        runCurrent()
        assertTrue(restarted.isRestoringSession.value, "startup completion cleared the in-flight restore flag")
        retryImport.complete(Unit)
        retry.await()
        assertFalse(restarted.isRestoringSession.value)
    }

    private val pubkyService = mock<PubkyService>()
    private val privatePaykitRepo = noQueuedListRepo()
    private val keychain = mock<Keychain>()
    private val sharedPubkyClient = mock<SharedPubkyClient>()
    private val imageLoader = mock<ImageLoader>()
    private val imageCacheEpoch = PubkyImageCacheEpoch()
    private val profileRemovalStore = ProfileRemovalStore.inMemoryForTesting()
    private val pubkyStore = mock<PubkyStore>()
    private val settingsStore = mock<SettingsStore>()
    private val settingsFlow = MutableStateFlow(SettingsData())
    private val profileSetupPending = MutableStateFlow(false)
    private var adoptedSource: String? = null
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(testDispatcher.scheduler.currentTime)
    }

    @Before
    fun setUp() = runBlocking {
        adoptedSource = null
        settingsFlow.value = SettingsData()
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
        whenever(settingsStore.data).thenReturn(settingsFlow)
        whenever(settingsStore.isPubkyProfileSetupPending).thenReturn(profileSetupPending)
        whenever { settingsStore.setPubkyProfileSetupPending(any()) }.thenAnswer {
            profileSetupPending.value = it.getArgument(0)
            Unit
        }
        whenever(pubkyService.contactRecords()).thenReturn(emptyList())
        whenever(pubkyService.currentPublicKey()).thenReturn(VALID_SELF_KEY)
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }.doSuspendableAnswer {
            val update = it.getArgument<PubkyProfileUpdate>(0)
            createSnapshot(
                VALID_SELF_KEY,
                SdkPubkyProfile(
                    name = update.name.orEmpty(),
                    bio = update.bio,
                    image = update.image?.ifEmpty { null },
                    links = update.links.orEmpty(),
                    status = null,
                ),
            )
        }
        whenever { pubkyService.observedContactRecords(any()) }.doSuspendableAnswer { pubkyService.contactRecords() }
        whenever { pubkyService.initializeAndImportSession(any()) }.doSuspendableAnswer {
            runSuspendCatching { pubkyService.importSession(it.getArgument(0)) }
        }
        whenever { settingsStore.update(any()) }.thenAnswer {
            val transform = it.getArgument<(SettingsData) -> SettingsData>(0)
            settingsFlow.value = transform(settingsFlow.value)
            Unit
        }
        whenever { keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name) }.thenAnswer { adoptedSource }
        whenever { keychain.upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any()) }.thenAnswer {
            adoptedSource = it.getArgument(1)
            Unit
        }
        whenever { keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name) }.thenAnswer {
            adoptedSource = null
            Unit
        }
        whenever { pubkyService.withProfileRemoval<Unit>(any(), any()) }.doSuspendableAnswer {
            check(it.getArgument<() -> Boolean>(0).invoke())
            it.getArgument<suspend () -> Unit>(1).invoke()
        }
        whenever { pubkyService.captureProfileDeletion(any(), any()) }.doSuspendableAnswer {
            PaykitProfileDeletionSnapshot(it.getArgument(0), "revision", pubkyService.contactRecords())
        }
        whenever { pubkyService.forgetLocalProfileAccess() }.doSuspendableAnswer {
            keychain.delete(Keychain.Key.PAYKIT_SESSION.name)
            keychain.delete(Keychain.Key.PUBKY_SECRET_KEY.name)
            keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        }
        whenever { pubkyService.captureProfileLogout(any(), any()) }.doSuspendableAnswer {
            val binding = PubkyGrantLogoutReceipt(it.getArgument(0), "homeserver", "original-grant", "bitkit")
            val native = mock<PubkyGrantLogout> { on { binding() }.thenReturn(binding) }
            PaykitProfileLogout(native, mock(), isOriginalLifecycle = it.getArgument(1))
        }
        whenever { pubkyService.executeProfileLogout(any()) }.doSuspendableAnswer {
            val logout = it.getArgument<PaykitProfileLogout>(0)
            logout.retainAcknowledgement(logout.binding)
        }
        whenever { pubkyService.eraseProfileLogoutCredentials(any(), any()) }.doSuspendableAnswer {
            pubkyService.forgetLocalProfileAccess()
        }
        whenever { pubkyService.removeBitkitPaymentEndpointsForRemoval(any(), any(), any(), any()) }
            .doSuspendableAnswer {
                pubkyService.removeBitkitPaymentEndpoints()
                it.getArgument<() -> Unit>(2).invoke()
                it.getArgument<() -> Unit>(3).invoke()
            }
        whenever { pubkyService.deletePubkyProfile(any(), any(), any()) }.doSuspendableAnswer {
            it.getArgument<() -> Unit>(2).invoke()
            Unit
        }
        whenever { pubkyService.deletePaykitProfile(any(), any()) }.doSuspendableAnswer {
            pubkyService.deletePaykitProfile(it.getArgument<PaykitProfileDeletionSnapshot>(0))
            it.getArgument<() -> Unit>(1).invoke()
        }
        sut = createSut()
    }

    private fun createSut(
        httpClient: HttpClient = mock(),
        removalStore: ProfileRemovalStore = profileRemovalStore,
    ) = PubkyRepo(
        ioDispatcher = testDispatcher,
        pubkyService = pubkyService,
        keychain = keychain,
        sharedPubkyClient = sharedPubkyClient,
        imageLoader = imageLoader,
        imageCacheEpoch = imageCacheEpoch,
        pubkyStore = pubkyStore,
        settingsStore = settingsStore,
        httpClient = httpClient,
        clock = clock,
        profileRemovalStore = removalStore,
        privatePaykitRepo = { privatePaykitRepo },
    )

    private fun PubkyRepo.removalCoordinatorForTest(): ProfileRemovalCoordinator {
        val privateRepo = mock<PrivatePaykitRepo>()
        val sharing = mock<ContactPaymentSettingsRepo>()
        whenever { sharing.withProfileRemoval<PubkyProfileOwner>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> PubkyProfileOwner>(0).invoke()
        }
        whenever { privateRepo.withProfileDeletionPaused<Unit>(any()) }.doSuspendableAnswer {
            it.getArgument<suspend (PrivatePaykitRepo.ProfileDeletionPause) -> Unit>(0)
                .invoke(PrivatePaykitRepo.ProfileDeletionPause())
        }
        whenever { privateRepo.removePublishedEndpointsForProfileRemoval(any()) }.thenAnswer {
            it.getArgument<() -> Unit>(0).invoke()
            Result.success(Unit)
        }
        whenever { privateRepo.finishProfileRemoval(any()) }.thenReturn(Result.success(Unit))
        return ProfileRemovalCoordinator(this, privateRepo, sharing, profileRemovalStore)
    }

    private suspend fun PubkyRepo.signOut(): Result<Unit> = runSuspendCatching {
        val coordinator = removalCoordinatorForTest()
        coordinator.remove(coordinator.prepareSignOut(profileOwner()).getOrThrow()).repositoryResult().getOrThrow()
    }

    private suspend fun PubkyRepo.deleteProfile(): Result<Unit> = runSuspendCatching {
        val coordinator = removalCoordinatorForTest()
        coordinator.remove(coordinator.prepareDeletion(profileOwner()).getOrThrow()).repositoryResult().getOrThrow()
    }

    private suspend fun PubkyRepo.forgetUnrestoredIdentity(): Result<Boolean> = runSuspendCatching {
        check(publicKey.value == null)
        signOut().getOrThrow()
        true
    }

    /** These cases assert the repository failure; coordinator failure metadata has its own integration coverage. */
    private fun Result<PubkyProfileOwner>.repositoryResult(): Result<Unit> = fold(
        onSuccess = { Result.success(Unit) },
        onFailure = { Result.failure((it as? ProfileRemovalFailure)?.cause ?: it) },
    )

    private fun stubAdoptedRingSource() {
        adoptedSource = SharedPubkyContract.RING_SOURCE_PREFIX + VALID_SELF_KEY.removePrefix("pubky")
    }

    @Test
    fun `import saves prepared profiles without network lookups and ignores duplicates`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        clearInvocations(pubkyService)
        val profiles = listOf(
            PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice"),
            PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Bob"),
        )
        val updates = profiles.map { ContactUpdate(it.publicKey, it.name) }
        whenever(pubkyService.saveContacts(eq(updates), eq(VALID_SELF_KEY), any())).thenReturn(emptyList())
        whenever(pubkyService.resolveContactProfile(any(), any(), any(), anyOrNull()))
            .thenAnswer { throw TestAppError("Offline") }

        val result = sut.importContacts(profiles + profiles)

        assertTrue(result.isSuccess)
        assertEquals(profiles, sut.contacts.value)
        assertTrue(sut.importContacts(profiles).isSuccess)
        verify(pubkyService).saveContacts(eq(updates), eq(VALID_SELF_KEY), any())
        verify(pubkyService, never()).saveContact(any(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        verify(pubkyService, never()).resolveContactProfile(any(), any(), any(), anyOrNull())
    }

    @Test
    fun `failed batch keeps existing contacts and retries all selected missing contacts`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val bob = PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Bob")
        val carol = PubkyProfile.placeholder("pubky8${VALID_CONTACT_KEY_A.removePrefix("pubky").drop(1)}")
            .copy(name = "Carol")
        val existingUpdate = listOf(ContactUpdate(alice.publicKey, alice.name))
        whenever(pubkyService.saveContacts(eq(existingUpdate), eq(VALID_SELF_KEY), any())).thenReturn(emptyList())
        assertTrue(sut.importContacts(listOf(alice)).isSuccess)
        val updates = listOf(bob, carol).map { ContactUpdate(it.publicKey, it.name) }
        whenever(pubkyService.saveContacts(eq(updates), eq(VALID_SELF_KEY), any()))
            .thenAnswer { throw TestAppError("Storage unavailable") }.thenReturn(emptyList())

        assertTrue(sut.importContacts(listOf(alice, bob, carol)).isFailure)
        assertEquals(listOf(alice), sut.contacts.value)
        assertTrue(sut.importContacts(listOf(alice, bob, carol)).isSuccess)
        assertEquals(listOf(alice, bob, carol), sut.contacts.value)
        verify(pubkyService).saveContacts(eq(existingUpdate), eq(VALID_SELF_KEY), any())
        verify(pubkyService, times(2)).saveContacts(eq(updates), eq(VALID_SELF_KEY), any())
    }

    @Test
    fun `prepareImport excludes own key and imports remaining follows`() = test {
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A)
        val ownProfile = checkNotNull(sut.profile.value)
        val ownKeys = listOf(
            VALID_CONTACT_KEY_A,
            VALID_CONTACT_KEY_A.removePrefix("pubky"),
            NON_CANONICAL_CONTACT_KEY_A,
            NON_CANONICAL_CONTACT_KEY_A.removePrefix("pubky"),
        )
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Alice")
        whenever(pubkyService.getContacts(VALID_CONTACT_KEY_A)).thenReturn(ownKeys + VALID_CONTACT_KEY_B)
        stubFollowLookup(VALID_CONTACT_KEY_B, "Alice")
        val updates = listOf(ContactUpdate(alice.publicKey, alice.name))
        whenever(pubkyService.saveContacts(eq(updates), eq(VALID_CONTACT_KEY_A), any())).thenReturn(emptyList())

        assertTrue(sut.prepareImport().isSuccess)
        assertEquals(ownProfile, sut.pendingImportProfile.value)
        assertEquals(listOf(alice), sut.pendingImportContacts.value)
        assertTrue(sut.importContacts(sut.pendingImportContacts.value).isSuccess)
        assertEquals(listOf(alice), sut.contacts.value)
        verify(pubkyService).saveContacts(eq(updates), eq(VALID_CONTACT_KEY_A), any())

        whenever(pubkyService.getContacts(VALID_CONTACT_KEY_A)).thenReturn(ownKeys)

        assertTrue(sut.prepareImport().isSuccess)
        assertEquals(ownProfile, sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `prepareImport leaves out the pubky app moderation accounts`() = test {
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A)
        val moderationKeys = listOf(
            "pubkyeuarj183st16psbzusb44usk8i1k5foubnw7zt3n3j8h9zxg6hro",
            "nto4u7kkagk5hfjk4wgueemzy61nssic811hid1ty9u81uatmqzy",
        )
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Alice")
        whenever(pubkyService.getContacts(VALID_CONTACT_KEY_A)).thenReturn(moderationKeys + VALID_CONTACT_KEY_B)
        stubFollowLookup(VALID_CONTACT_KEY_B, "Alice")

        assertTrue(sut.prepareImport().isSuccess)
        assertEquals(listOf(alice), sut.pendingImportContacts.value)

        whenever(pubkyService.getContacts(VALID_CONTACT_KEY_A)).thenReturn(moderationKeys)

        assertTrue(sut.prepareImport().isSuccess)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `initial state should have no public key`() = test {
        assertNull(sut.publicKey.value)
        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `Ring signup registers and authorizes before activating the local session`() = test {
        val events = mutableListOf<String>()
        val registeredSession = mock<PubkySessionBootstrapResult>()
        val request = ringSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenAnswer {
            events += "register"
            registeredSession
        }
        whenever(pubkyService.approveRingAuth(requireNotNull(request.authorizationUrl), "secret")).thenAnswer {
            events += "authorize"
        }
        whenever(pubkyService.activateRegisteredIdentity(registeredSession)).thenAnswer { events += "activate" }

        val result = sut.approveSignupAuth(request)

        assertTrue(result.isSuccess)
        assertEquals(listOf("register", "authorize", "activate"), events)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        assertTrue(profileSetupPending.value)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `Ring signup does not activate the registered session when authorization fails`() = test {
        val registeredSession = mock<PubkySessionBootstrapResult>()
        val request = ringSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        whenever(pubkyService.approveRingAuth(requireNotNull(request.authorizationUrl), "secret"))
            .thenThrow(IllegalStateException("authorization failed"))

        assertTrue(sut.approveSignupAuth(request).isFailure)
        verifyBlocking(pubkyService, never()) { activateRegisteredIdentity(any()) }
        assertFalse(profileSetupPending.value)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `grant signup retries app authorization before activating profile setup`() = test {
        val url = "pubkyauth://signup_grant?hs=homeserver&st=invite&cid=shop.pubky.app"
        val request = PubkyAuthRequest.parseGrantSignup(
            rawUrl = url,
            clientId = "shop.pubky.app",
            relay = "https://relay.example",
            capabilities = "/pub/pubky.app/:rw",
            homeserverPublicKey = "homeserver",
        ).getOrThrow()
        val registeredSession = mock<PubkySessionBootstrapResult>()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        whenever(pubkyService.approveAuth(url, request.capabilities, request.clientId, "secret"))
            .thenAnswer { throw TestAppError("authorization failed") }
            .thenReturn(Unit)

        assertTrue(sut.approveSignupAuth(request).isFailure)
        verifyBlocking(pubkyService, never()) { activateRegisteredIdentity(any()) }
        assertNull(sut.publicKey.value)
        assertFalse(profileSetupPending.value)

        assertTrue(sut.approveSignupAuth(request).isSuccess)
        verifyBlocking(pubkyService) { activateRegisteredIdentity(registeredSession) }
        verifyBlocking(pubkyService, never()) { approveRingAuth(any(), any(), any()) }
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
    }

    @Test
    fun `grant signup parsing retains SDK validation and homeserver details`() = test {
        val url = "pubkyauth://signup_grant?hs=homeserver&st=invite&cid=shop.pubky.app"
        val details = mock<PubkyAuthDetails>()
        whenever(details.clientId).thenReturn("shop.pubky.app")
        whenever(details.relayUrl).thenReturn("https://relay.example")
        whenever(details.capabilities).thenReturn("/pub/pubky.app/:rw")
        whenever(details.homeserverPublicKey).thenReturn("pubky_homeserver")
        whenever(pubkyService.parseAuthUrl(url)).thenReturn(details)

        val request = sut.parseAuthUrl(url).getOrThrow()

        assertEquals("pubky_homeserver", request.homeserverPublicKey)
        assertEquals("invite", request.signupToken)
        assertEquals("shop.pubky.app", request.clientId)
        assertEquals(url, request.authorizationUrl)
        verifyBlocking(pubkyService) { parseAuthUrl(url) }
        verifyBlocking(pubkyService, never()) { registerIdentity(any(), any(), anyOrNull()) }
    }

    @Test
    fun `Ring signup can retry after relay timeout without activating the timed out session`() = test {
        val registeredSession = mock<PubkySessionBootstrapResult>()
        val request = ringSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        whenever(pubkyService.approveRingAuth(requireNotNull(request.authorizationUrl), "secret"))
            .thenAnswer { throw AppError(PubkyRingAuthTimeoutError()) }
            .thenReturn(Unit)

        assertTrue(sut.approveSignupAuth(request).isFailure)
        verifyBlocking(pubkyService, never()) { activateRegisteredIdentity(any()) }
        assertNull(sut.publicKey.value)
        assertFalse(profileSetupPending.value)

        assertTrue(sut.approveSignupAuth(request).isSuccess)
        verifyBlocking(pubkyService) { activateRegisteredIdentity(registeredSession) }
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
    }

    @Test
    fun `Ring signup clears profile setup state when local activation fails`() = test {
        val registeredSession = mock<PubkySessionBootstrapResult>()
        val request = ringSignupRequest()
        profileSetupPending.value = true
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        whenever(pubkyService.activateRegisteredIdentity(registeredSession)).thenAnswer {
            throw TestAppError("activation failed")
        }

        assertTrue(sut.approveSignupAuth(request).isFailure)
        assertFalse(profileSetupPending.value)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `direct signup skips app authorization and activates the registered session`() = test {
        val registeredSession = mock<PubkySessionBootstrapResult>()
        val request = directSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)

        assertTrue(sut.approveSignupAuth(request).isSuccess)
        verifyBlocking(pubkyService, never()) { approveRingAuth(any(), any(), any()) }
        verifyBlocking(pubkyService) { activateRegisteredIdentity(registeredSession) }
        assertTrue(profileSetupPending.value)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `signup clears a stale ring reference before registering`() = test {
        val events = mutableListOf<String>()
        val registeredSession = mock<PubkySessionBootstrapResult>()
        stubSignupKeys()
        stubAdoptedRingSource()
        whenever(keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenAnswer { events += "clear" }
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenAnswer {
            events += "register"
            registeredSession
        }
        whenever(pubkyService.activateRegisteredIdentity(registeredSession)).thenAnswer { events += "activate" }

        assertTrue(sut.approveSignupAuth(directSignupRequest()).isSuccess)
        assertEquals(listOf("clear", "register", "activate"), events)
    }

    @Test
    fun `signup keeps the ring reference when already signed in`() = test {
        stubAdoptedRingSource()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session")

        assertTrue(sut.approveSignupAuth(directSignupRequest()).isFailure)
        verifyBlocking(keychain, never()) { delete(Keychain.Key.SHARED_PUBKY_SOURCE.name) }
        verifyBlocking(pubkyService, never()) { registerIdentity(any(), any(), any()) }
    }

    @Test
    fun `Ring signup stops when registration fails`() = test {
        val request = ringSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite"))
            .thenThrow(IllegalStateException("registration failed"))

        assertTrue(sut.approveSignupAuth(request).isFailure)
        verifyBlocking(pubkyService, never()) { approveRingAuth(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { activateRegisteredIdentity(any()) }
        assertFalse(profileSetupPending.value)
    }

    @Test
    fun `Ring signup clears credentials when pending setup persistence and rollback fail`() = test {
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite"))
            .thenReturn(mock<PubkySessionBootstrapResult>())
        whenever(settingsStore.setPubkyProfileSetupPending(true)).thenAnswer {
            throw TestAppError("persistence failed")
        }
        whenever(pubkyService.forgetSessionAccess()).thenAnswer {
            throw TestAppError("cleanup failed")
        }

        assertTrue(sut.approveSignupAuth(ringSignupRequest()).isFailure)

        verify(keychain).delete(Keychain.Key.PAYKIT_SESSION.name)
        verify(keychain).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
        assertNull(sut.publicKey.value)
        assertFalse(sut.isAuthenticated.value)
        assertFalse(profileSetupPending.value)
    }

    @Test
    fun `identity check fails closed when secure storage cannot be read`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenThrow(IllegalStateException("unavailable"))

        assertTrue(runSuspendCatching { sut.hasIdentity() }.isFailure)
    }

    @Test
    fun `approveAuth should forward requested capabilities`() = test {
        val authUrl = "pubkyauth://signin?caps=/pub/bitkit.to/:rw"
        val capabilities = "/pub/bitkit.to/:rw"
        val clientId = "paykit.test"
        val secretKey = "local_secret"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)

        val result = sut.approveAuth(authUrl, capabilities, clientId)

        assertTrue(result.isSuccess)
        verifyBlocking(pubkyService) { approveAuth(authUrl, capabilities, clientId, secretKey) }
    }

    @Test
    fun `approveAuth signs a grant sign-in that names this pubky`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val authUrl = "pubkyauth://signin_grant?caps=/pub/bitkit.to/:rw&spk=$signer"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(signer)

        val result = sut.approveAuth(authUrl, "/pub/bitkit.to/:rw", "paykit.test")

        assertTrue(result.isSuccess)
        verifyBlocking(pubkyService) { approveAuth(authUrl, "/pub/bitkit.to/:rw", "paykit.test", "local_secret") }
    }

    @Test
    fun `approval never signs a grant sign-in that names another pubky`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val other = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        val claim = PubkyAuthClaim(Item.PAYKIT_ACCESS_V1).wireValue
        val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/:rw&x-bitkit-claim=$claim&spk=$other"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(signer)

        val results = listOf(
            sut.approveAuth(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, "paykit.test"),
            sut.approveAuthWithCompanionClaim(authUrl, "paykit.test", byteArrayOf()),
        )

        results.forEach {
            assertEquals(PubkyAuthRequestError.SignerMismatch(other), it.exceptionOrNull())
        }
        verifyBlocking(pubkyService, never()) { approveAuth(any(), any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { approveAuthWithCompanionClaim(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `approval never signs a grant sign-in with a repeated or malformed expected signer`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val claim = PubkyAuthClaim(Item.PAYKIT_ACCESS_V1).wireValue
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(signer)

        listOf("spk=$signer&spk=$signer", "spk=pubky$signer", "spk=").forEach { query ->
            val authUrl = "pubkyauth://signin_grant?caps=/pub/paykit/:rw&x-bitkit-claim=$claim&$query"

            listOf(
                sut.approveAuth(authUrl, PubkyAuthClaim.REQUIRED_CAPABILITIES, "paykit.test"),
                sut.approveAuthWithCompanionClaim(authUrl, "paykit.test", byteArrayOf()),
            ).forEach { assertIs<PubkyAuthRequestError.InvalidUrl>(it.exceptionOrNull(), query) }
        }
        verifyBlocking(pubkyService, never()) { approveAuth(any(), any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { approveAuthWithCompanionClaim(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `expected signer that is not a public key makes the request invalid and is never signed`() = test {
        val notAKey = "ye" + "y".repeat(50)
        val authUrl = "pubkyauth://signin_grant?caps=/pub/bitkit.to/:rw&spk=$notAKey"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.validatePublicKey(notAKey)).thenAnswer { throw TestAppError("not a public key") }

        listOf(
            sut.parseAuthUrl(authUrl),
            sut.checkExpectedSigner(authUrl),
            sut.approveAuth(authUrl, "/pub/bitkit.to/:rw", "paykit.test"),
        ).forEach { assertIs<PubkyAuthRequestError.InvalidUrl>(it.exceptionOrNull()) }
        assertNull(sut.validExpectedSigner(authUrl))
        verifyBlocking(pubkyService, never()) { parseAuthUrl(any()) }
        verifyBlocking(pubkyService, never()) { approveAuth(any(), any(), any(), any()) }
    }

    @Test
    fun `validExpectedSigner names a pubky only for a request that parses in full`() = test {
        val other = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val authUrl = "pubkyauth://signin_grant?caps=/pub/locks.app/:rw&spk=$other"
        val details = mock<PubkyAuthDetails>()
        whenever(details.clientId).thenReturn("locks.test")
        whenever(details.capabilities).thenReturn("/pub/locks.app/:rw")
        whenever(details.relayUrl).thenReturn("https://relay.example/inbox/", "ftp://relay.example/inbox/")
        whenever(pubkyService.parseAuthUrl(authUrl)).thenReturn(details)

        assertEquals(other, sut.validExpectedSigner(authUrl))
        assertNull(sut.validExpectedSigner(authUrl))
        assertIs<PubkyAuthRequestError.InvalidUrl>(sut.parseAuthUrl(authUrl).exceptionOrNull())
        assertNull(sut.validExpectedSigner("pubkyauth://signin_grant?caps=/pub/locks.app/:rw"))
    }

    @Test
    fun `checkExpectedSigner fails for another pubky and passes for this one or none`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val other = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        val base = "pubkyauth://signin_grant?caps=/pub/bitkit.to/:rw"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(signer)

        assertTrue(sut.checkExpectedSigner(base).isSuccess)
        assertTrue(sut.checkExpectedSigner("$base&spk=$signer").isSuccess)
        assertEquals(
            PubkyAuthRequestError.SignerMismatch(other),
            sut.checkExpectedSigner("$base&spk=$other").exceptionOrNull(),
        )
    }

    @Test
    fun `grant signup with an existing identity is approved whatever its spk says`() = test {
        val capabilities = "/pub/pubky.app/:rw"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret"))
            .thenReturn("8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty")

        listOf("5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo", "not-a-public-key", "a&spk=b").forEach {
            val authUrl = "pubkyauth://signup_grant?hs=homeserver&cid=shop.pubky.app&spk=$it"

            assertTrue(sut.approveAuth(authUrl, capabilities, "shop.pubky.app").isSuccess, it)
            verifyBlocking(pubkyService) { approveAuth(authUrl, capabilities, "shop.pubky.app", "local_secret") }
        }
        verifyBlocking(pubkyService, never()) { validatePublicKey(any()) }
    }

    @Test
    fun `approveAuthWithCompanionClaim forwards exact claim identifiers and capability`() = test {
        val clientId = "paykit.test"
        val secretKey = "local_secret"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)

        val selections = listOf(
            PubkyAuthClaim(Item.PAYKIT_ACCESS_V1),
            PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
            PubkyAuthClaim(Item.PAYKIT_ACCESS_V1, Item.WATCH_ONLY_ACCOUNT_V1),
            requireNotNull(PubkyAuthClaim.fromWireValue("watch-only-account-v1.paykit-access-v1")),
        )
        for (claimType in selections) {
            val payload = if (claimType.includesWatchOnlyAccount) ByteArray(84).apply { this[0] = 1 } else byteArrayOf()
            val authUrl = "pubkyauth://signin?x-bitkit-claim=${claimType.wireValue}"
            val result = sut.approveAuthWithCompanionClaim(authUrl, clientId, payload)

            assertTrue(result.isSuccess)
            verifyBlocking(pubkyService) {
                approveAuthWithCompanionClaim(
                    authUrl = authUrl,
                    expectedCapabilities = PubkyAuthClaim.REQUIRED_CAPABILITIES,
                    approvedClientId = clientId,
                    secretKeyHex = secretKey,
                    claim = PubkyAuthCompanionClaim(
                        queryParameter = PubkyAuthClaim.QUERY_PARAMETER,
                        claimType = claimType.wireValue,
                        unsignedPayload = payload,
                    ),
                )
            }
        }
    }

    @Test
    fun `createIdentity should forget session when incomplete session revocation fails`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.deriveSecretKey("test mnemonic")).thenReturn("test-secret")
        whenever(pubkyService.publicKeyFromSecret("test-secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.signUp("test-secret", "test-homeserver", "test-code")).thenReturn(Unit)
        whenever(
            pubkyService.publishPubkyProfile(any(), anyOrNull(), any())
        ).thenAnswer { throw TestAppError("Publish failed") }
        whenever(pubkyService.signOut()).thenAnswer { throw TestAppError("Server error") }

        val result = sut.createIdentity(
            name = "Test",
            bio = "",
            links = emptyList(),
            tags = emptyList(),
            avatarBytes = null,
        )
        httpClient.close()

        assertTrue(result.isFailure)
        assertEquals("Publish failed", result.exceptionOrNull()?.message)
        verifyBlocking(pubkyService) { signUp("test-secret", "test-homeserver", "test-code") }
        verifyBlocking(pubkyService) { signOut() }
        verifyBlocking(pubkyService) { forgetSessionAccess() }
    }

    @Test
    fun `createIdentity clears stale pending signup without a session`() = test {
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn(null)

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertTrue(result.isFailure)
        assertFalse(profileSetupPending.value)
        verify(keychain).loadString(Keychain.Key.BIP39_MNEMONIC.name)
        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `createIdentity restores a stored local key without Homegate signup`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenReturn(mock())

        val result = sut.createIdentity("Restored", "", emptyList(), emptyList(), null)

        assertTrue(result.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertEquals("Restored", sut.profile.value?.name)
        assertFalse(profileSetupPending.value)
        assertTrue((httpClient.engine as MockEngine).requestHistory.isEmpty())
        verifyBlocking(pubkyService) { signIn("local-secret") }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verify(keychain, never()).loadString(Keychain.Key.BIP39_MNEMONIC.name)
        httpClient.close()
    }

    @Test
    fun `createIdentity stops when the local key cannot be read`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer {
            throw TestAppError("unavailable")
        }

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertEquals("unavailable", result.exceptionOrNull()?.message)
        verify(keychain, never()).loadString(Keychain.Key.BIP39_MNEMONIC.name)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `createIdentity retries local sign in without deleting the existing identity`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.signIn("local-secret")).thenAnswer { throw TestAppError("offline") }.thenReturn(Unit)
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenReturn(mock())

        val firstResult = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertEquals("offline", firstResult.exceptionOrNull()?.message)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }

        assertTrue(sut.createIdentity("Test", "", emptyList(), emptyList(), null).isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService, times(2)) { signIn("local-secret") }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { signOut() }
        verifyBlocking(pubkyService, never()) { forgetSessionAccess() }
        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    @Test
    fun `createIdentity preserves the existing identity when profile publication fails`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val existingProfile = sut.profile.value
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw TestAppError("offline") }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Updated")))

        val firstResult = sut.createIdentity("Updated", "", emptyList(), emptyList(), null)

        assertEquals("offline", firstResult.exceptionOrNull()?.message)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertEquals(existingProfile, sut.profile.value)
        assertTrue(sut.isAuthenticated.value)

        assertTrue(sut.createIdentity("Updated", "", emptyList(), emptyList(), null).isSuccess)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { signOut() }
        verifyBlocking(pubkyService, never()) { forgetSessionAccess() }
        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    @Test
    fun `createIdentity preserves local recovery after cancellation`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY)
        var cancelDuringSignIn: Boolean? = true
        var operationStarted = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("local-secret")).doSuspendableAnswer {
            if (cancelDuringSignIn == true) {
                operationStarted.complete(Unit)
                awaitCancellation()
            }
            Unit
        }
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any())).doSuspendableAnswer {
            if (cancelDuringSignIn == false) {
                operationStarted.complete(Unit)
                awaitCancellation()
            }
            createSnapshot(VALID_SELF_KEY, createPubkyProfile())
        }
        for (duringSignIn in listOf(true, false)) {
            cancelDuringSignIn = duringSignIn
            operationStarted = CompletableDeferred()

            val result = async { sut.createIdentity("Test", "", emptyList(), emptyList(), null) }
            operationStarted.await()
            result.cancelAndJoin()

            assertTrue(result.isCancelled)
            assertNull(sut.publicKey.value)
        }

        cancelDuringSignIn = null
        assertTrue(sut.createIdentity("Test", "", emptyList(), emptyList(), null).isSuccess)
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { signOut() }
        verifyBlocking(pubkyService, never()) { forgetSessionAccess() }
        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    @Test
    fun `createIdentity signs up when a Ring session has no local key`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSignupKeys()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("ring-session")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("")
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenReturn(mock())

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertTrue(result.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signUp("secret", "test-homeserver", "test-code") }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        httpClient.close()
    }

    @Test
    fun `createIdentity signs in when sign up finds the identity on another homeserver`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSignupKeys()
        whenever(pubkyService.signUp("secret", "test-homeserver", "test-code")).thenAnswer {
            throw AppError(PaykitException.Policy("policy_error", "Identity lives on another homeserver"))
        }
        whenever(pubkyService.signIn("secret")).thenReturn(Unit)
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenReturn(mock())

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)
        httpClient.close()

        assertTrue(result.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signIn("secret") }
    }

    @Test
    fun `createIdentity stops without signing in when a wallet wipe refuses sign up`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSignupKeys()
        val wipe = PaykitException.Storage("wallet_wipe_in_progress", "Paykit operation interrupted by wallet wipe")
        whenever(pubkyService.signUp("secret", "test-homeserver", "test-code")).thenAnswer { throw AppError(wipe) }

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)
        httpClient.close()

        assertTrue(result.exceptionOrNull()?.isWalletWipeInProgress() == true)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `createIdentity reports a transport failure without signing up again`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSignupKeys()
        val offline = PaykitException.Transport("transport_error", "Homeserver unavailable")
        whenever(pubkyService.signUp("secret", "test-homeserver", "test-code")).thenAnswer { throw AppError(offline) }
        whenever(pubkyService.signIn("secret")).thenAnswer { throw AppError(offline) }

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)
        httpClient.close()

        assertTrue(result.exceptionOrNull()?.isPaykitTemporarilyUnavailable() == true)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, times(1)) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { publishPaykitProfile(any(), any()) }
    }

    @Test
    fun `createIdentity should preserve signup session when pending profile publication fails`() = test {
        val registeredSession = mock<PubkySessionBootstrapResult>()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        assertTrue(sut.approveSignupAuth(ringSignupRequest()).isSuccess)
        clearInvocations(pubkyService)
        whenever(
            pubkyService.publishPubkyProfile(any(), anyOrNull(), any())
        ).thenAnswer { throw TestAppError("Publish failed") }

        val result = sut.createIdentity(
            name = "Test",
            bio = "",
            links = emptyList(),
            tags = emptyList(),
            avatarBytes = null,
        )

        assertTrue(result.isFailure)
        verifyBlocking(pubkyService) { publishPubkyProfile(any(), anyOrNull(), any()) }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { signOut() }
        assertTrue(profileSetupPending.value)
    }

    @Test
    fun `createIdentity reports a failed tag write and keeps the new identity`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSignupKeys()
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer { throw TestAppError("offline") }

        val result = sut.createIdentity("Test", "", emptyList(), listOf("vip"), null)
        httpClient.close()

        assertIs<PubkyProfileTagsNotSavedError>(result.exceptionOrNull())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertEquals("Test", sut.profile.value?.name)
        assertEquals(emptyList(), sut.profile.value?.tags)
        assertFalse(profileSetupPending.value)
        verifyBlocking(pubkyService, never()) { signOut() }
    }

    @Test
    fun `createIdentity completes while contacts are still loading`() = test {
        val contactsLoadStarted = CompletableDeferred<Unit>()
        val finishContactsLoad = CompletableDeferred<Unit>()
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.deriveSecretKey("test mnemonic")).thenReturn("test-secret")
        whenever(pubkyService.publicKeyFromSecret("test-secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.signUp("test-secret", "test-homeserver", "test-code")).thenReturn(Unit)
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenReturn(mock())
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile()))
        whenever(pubkyService.contactRecords()).doSuspendableAnswer {
            contactsLoadStarted.complete(Unit)
            finishContactsLoad.await()
            emptyList()
        }

        val result = async {
            sut.createIdentity(
                name = "Test",
                bio = "",
                links = emptyList(),
                tags = emptyList(),
                avatarBytes = null,
            )
        }
        contactsLoadStarted.await()

        try {
            assertTrue(result.isCompleted)
            assertTrue(result.await().isSuccess)
            assertTrue(sut.isAuthenticated.value)
            assertEquals("Test", sut.profile.value?.name)
            verifyBlocking(pubkyService, never()) { signOut() }
        } finally {
            finishContactsLoad.complete(Unit)
            result.join()
            httpClient.close()
        }
    }

    @Test
    fun `createIdentity returns cache failure after profile publication`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenReturn(mock())
        whenever { pubkyStore.update(any()) }.thenAnswer {
            throw TestAppError("cache failed")
        }

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertEquals("cache failed", result.exceptionOrNull()?.message)
    }

    @Test
    fun `createIdentity keeps the published profile without waiting for readback`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenReturn(mock())
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(null)
        clearInvocations(pubkyService)

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertTrue(result.isSuccess)
        assertEquals("Test", sut.profile.value?.name)
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(any())
    }

    @Test
    fun `wipe completes while identity creation waits for contact loading`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        val contactLoadStarted = CompletableDeferred<Unit>()
        val finishContactLoad = CompletableDeferred<Unit>()
        val profilePublished = CompletableDeferred<Unit>()
        whenever(pubkyService.contactRecords()).doSuspendableAnswer {
            if (!contactLoadStarted.isCompleted) {
                contactLoadStarted.complete(Unit)
                finishContactLoad.await()
            }
            emptyList()
        }
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any())).doSuspendableAnswer {
            profilePublished.complete(Unit)
            createSnapshot(VALID_SELF_KEY, createPubkyProfile())
        }
        val activeContactLoad = async { sut.loadContacts() }
        contactLoadStarted.await()

        val creation = async {
            sut.createIdentity("Test", "", emptyList(), emptyList(), null)
        }
        profilePublished.await()
        assertTrue(creation.await().isSuccess)

        try {
            sut.wipeLocalState()

            assertNull(sut.publicKey.value)
        } finally {
            finishContactLoad.complete(Unit)
        }

        activeContactLoad.await()
        assertTrue(creation.await().isSuccess)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `loadProfile should update profile on success`() = test {
        authenticateForTesting()

        val pk = checkNotNull(sut.publicKey.value) { "publicKey should be set after authentication" }
        val pubkyProfile = createPubkyProfile(
            name = "Profile Name",
            bio = "A bio",
            image = "pubky://image_uri",
            status = "active",
        )
        whenever(pubkyService.fetchPubkyProfileWithRevision(pk))
            .thenReturn(createSnapshot(pk, pubkyProfile))

        sut.loadProfile()

        val profile = sut.profile.value
        assertNotNull(profile)
        assertEquals("Profile Name", profile.name)
        assertEquals("A bio", profile.bio)
        assertEquals("pubky://image_uri", profile.imageUrl)
        assertEquals("active", profile.status)
    }

    @Test
    fun `saveProfile writes only the changed fields at the loaded revision`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")

        assertTrue(saveNewProfile().isSuccess)

        verifyBlocking(pubkyService) {
            publishPubkyProfile(
                PubkyProfileUpdate(name = "New", bio = null, image = null, links = null),
                "revision-Old",
                VALID_SELF_KEY,
            )
        }
        assertEquals("New", sut.profile.value?.name)
    }

    @Test
    fun `saveProfile without a tag change does not wait for the profile copy`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val finishCopy = CompletableDeferred<Unit>()
        whenever { pubkyService.publishPaykitProfile(any(), any()) }.doSuspendableAnswer {
            finishCopy.await()
            paykitRecord(it.getArgument(0))
        }
        clearInvocations(pubkyService)

        val save = async {
            sut.saveProfile(name = "Renamed", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)
        }
        runCurrent()

        assertTrue(save.isCompleted)
        save.await().getOrThrow()
        verifyBlocking(pubkyService) { publishPaykitProfile(any(), any()) }
        finishCopy.complete(Unit)
    }

    @Test
    fun `a background copy write keeps a later load's unread tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val finishCopy = CompletableDeferred<Unit>()
        whenever { pubkyService.publishPaykitProfile(any(), any()) }.doSuspendableAnswer {
            finishCopy.await()
            paykitRecord(it.getArgument(0))
        }
        sut.saveProfile(name = "Renamed", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)
            .getOrThrow()
        runCurrent()
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()

        finishCopy.complete(Unit)
        runCurrent()

        assertTrue(sut.profileEditBase().tagsUnread)
    }

    @Test
    fun `a failed profile refresh cannot mark the displayed empty tags as read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        assertEquals(emptyList(), sut.profile.value?.tags)
        assertTrue(sut.profileEditBase().tagsUnread)

        val storedTags = listOf("friend", "work")
        val record = paykitRecord(PubkyProfileData(name = "Test", bio = "", tags = storedTags).toPaykitProfile())
        doReturn(record).whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer { paykitRecord(it.getArgument(0)) }
        val refreshReading = CompletableDeferred<Unit>()
        val finishRefresh = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            refreshReading.complete(Unit)
            finishRefresh.await()
            throw TestAppError("public profile unavailable")
        }

        val refresh = async { sut.loadProfile() }
        refreshReading.await()
        val editBase = sut.profileEditBase()
        assertTrue(editBase.tagsUnread)
        finishRefresh.complete(Unit)
        refresh.await()
        assertTrue(sut.profileEditBase().tagsUnread)

        sut.saveProfile("Test", "", emptyList(), listOf("vip"), null, editBase).getOrThrow()

        val copy = argumentCaptor<PaykitProfile>()
        verifyBlocking(pubkyService) { publishPaykitProfile(copy.capture(), any()) }
        assertEquals(storedTags + "vip", PubkyProfileData.fromPaykitProfile(copy.firstValue).tags)
    }

    @Test
    fun `a save that reads the copy itself lets the next edit remove a tag`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("a", "b")).toPaykitProfile()
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { paykitRecord(copy) }
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            paykitRecord(copy)
        }
        sut.loadProfile()
        val editBase = sut.profileEditBase()
        doAnswer { throw TestAppError("offline") }.whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        sut.loadProfile()
        doAnswer { paykitRecord(copy) }.whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)

        sut.saveProfile(
            name = "Test",
            bio = "",
            links = emptyList(),
            tags = listOf("a"),
            imageUrl = null,
            editBase = editBase
        ).getOrThrow()
        runCurrent()
        sut.saveProfile(name = "Test", bio = "", links = emptyList(), tags = listOf("a"), imageUrl = null).getOrThrow()
        runCurrent()

        assertEquals(listOf("a"), PubkyProfileData.fromPaykitProfile(copy).tags)
    }

    @Test
    fun `saveProfile signs in again once when the session lacks the pubky app scope`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.signIn(secretKey)).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PaykitException.Identity("identity_error", "Missing capabilities") }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New")))

        assertTrue(saveNewProfile().isSuccess)

        verifyBlocking(pubkyService) { signIn(secretKey) }
        verifyBlocking(pubkyService, times(2)) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `an edit opened before a refresh saves against the revision it opened with`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        val editBase = sut.profileEditBase()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Newer")))
        sut.loadProfile()
        assertEquals("revision-Newer", sut.profileEditBase().revision)

        sut.saveProfile(
            name = "New",
            bio = "",
            links = emptyList(),
            tags = emptyList(),
            imageUrl = null,
            editBase = editBase
        )

        verifyBlocking(pubkyService) { publishPubkyProfile(any(), eq("revision-Old"), any()) }
    }

    @Test
    fun `loadProfile keeps the Bitkit avatar when moving it to pubky app fails`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(
            PaykitProfileRecord(
                publicKey = VALID_SELF_KEY,
                profile = createPaykitProfile("Bitkit Name", image = "pubky://self/pub/paykit/blobs/avatar.jpg"),
                path = "/pub/paykit/profile.json",
                revision = "paykit-revision",
                updatedAt = "2026-01-01T00:00:00Z",
            )
        )
        whenever(pubkyService.fetchFile(any(), any())).thenAnswer { throw TestAppError("offline") }
        clearInvocations(pubkyService)

        sut.loadProfile()

        assertEquals("pubky://self/pub/paykit/blobs/avatar.jpg", sut.profile.value?.imageUrl)
        verifyBlocking(pubkyService, never()) { publishPaykitProfile(any(), any()) }
    }

    @Test
    fun `createIdentity does not overwrite a pubky app profile its form was not filled from`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PaykitException.ConcurrentUpdate("concurrent_update", "Pubky profile changed") }

        val result = sut.createIdentity("Updated", "", emptyList(), emptyList(), null)

        assertIs<PubkyProfileChangedError>(result.exceptionOrNull())
        verifyBlocking(pubkyService, times(1)) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `createIdentity does not restore against a profile from an earlier lookup after a failed one`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(bio = "Existing bio")))
        checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenAnswer { throw TestAppError("offline") }
        assertTrue(sut.fetchRemoteProfile(VALID_SELF_KEY).isFailure)
        clearInvocations(pubkyService)

        sut.createIdentity("New Name", "", emptyList(), emptyList(), null)

        val revision = nullableArgumentCaptor<String>()
        verifyBlocking(pubkyService) { publishPubkyProfile(any(), revision.capture(), any()) }
        assertEquals(null, revision.firstValue)
    }

    @Test
    fun `createIdentity restores against the pubky app profile its form was filled from`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        clearInvocations(pubkyService)

        sut.createIdentity("Renamed", restored.bio, restored.links, restored.tags, null)

        verifyBlocking(pubkyService) {
            publishPubkyProfile(PubkyProfileUpdate("Renamed", null, null, null), "revision-Test", VALID_SELF_KEY)
        }
    }

    @Test
    fun `createIdentity keeps stored tags when the restore form could not read them`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        assertTrue(restored.tags.isEmpty())

        val storedTags = listOf("friend", "work")
        doReturn(
            paykitRecord(PubkyProfileData(name = "Test", bio = "", tags = storedTags).toPaykitProfile())
        ).whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer { paykitRecord(it.getArgument(0)) }
        sut.loadProfile()
        clearInvocations(pubkyService)

        sut.createIdentity("Renamed", restored.bio, restored.links, restored.tags, null).getOrThrow()

        assertEquals(storedTags, sut.profile.value?.tags)
        val copy = argumentCaptor<PaykitProfile>()
        verifyBlocking(pubkyService) { publishPaykitProfile(copy.capture(), any()) }
        assertEquals(storedTags, PubkyProfileData.fromPaykitProfile(copy.firstValue).tags)
    }

    @Test
    fun `an edit after restoring without the Paykit copy keeps the stored tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        val storedTags = listOf("friend", "work")
        val record = paykitRecord(PubkyProfileData(name = "Test", bio = "", tags = storedTags).toPaykitProfile())
        doReturn(record).whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        sut.loadProfile()

        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        clearInvocations(pubkyService)
        sut.createIdentity("Renamed", restored.bio, restored.links, restored.tags, null).getOrThrow()
        verifyBlocking(pubkyService, never()) { publishPaykitProfile(any(), any()) }

        doReturn(record).whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer { paykitRecord(it.getArgument(0)) }
        sut.saveProfile("Renamed Again", restored.bio, restored.links, restored.tags, null).getOrThrow()

        val copy = argumentCaptor<PaykitProfile>()
        verifyBlocking(pubkyService) { publishPaykitProfile(copy.capture(), any()) }
        assertEquals(storedTags, PubkyProfileData.fromPaykitProfile(copy.firstValue).tags)
    }

    @Test
    fun `a stale load cannot mark tags readable after restoring without the Paykit copy`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val storedTags = listOf("friend", "work")
        val record = paykitRecord(PubkyProfileData(name = "Test", bio = "", tags = storedTags).toPaykitProfile())
        val loadReading = CompletableDeferred<Unit>()
        val finishLoad = CompletableDeferred<Unit>()
        var reads = 0
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).doSuspendableAnswer {
            when (++reads) {
                1, 4 -> throw TestAppError("offline")
                3 -> {
                    loadReading.complete(Unit)
                    finishLoad.await()
                }
            }
            record
        }
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer { paykitRecord(it.getArgument(0)) }
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        sut.loadProfile()
        clearInvocations(pubkyService)

        val staleLoad = async { sut.loadProfile() }
        loadReading.await()
        sut.createIdentity("Renamed", restored.bio, restored.links, restored.tags, null).getOrThrow()
        finishLoad.complete(Unit)
        staleLoad.await()
        assertEquals("Renamed", sut.profile.value?.name)
        verifyBlocking(pubkyService, never()) { publishPaykitProfile(any(), any()) }

        sut.saveProfile("Renamed Again", restored.bio, restored.links, restored.tags, null).getOrThrow()

        val copy = argumentCaptor<PaykitProfile>()
        verifyBlocking(pubkyService) { publishPaykitProfile(copy.capture(), any()) }
        assertEquals(storedTags, PubkyProfileData.fromPaykitProfile(copy.firstValue).tags)
    }

    @Test
    fun `saveProfile publishes every link the profile editor accepts as a social v1 web URL`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val accepted = listOf("example.com", "Https://example.com", "HTTP://example.com/path")
        accepted.forEach { assertTrue(it.isWebLink(), it) }

        sut.saveProfile(
            name = "Test",
            bio = "",
            links = accepted.mapIndexed { i, url -> PubkyProfileLink(label = "Link $i", url = url) },
            tags = emptyList(),
            imageUrl = null,
        )

        val update = argumentCaptor<PubkyProfileUpdate>()
        verifyBlocking(pubkyService) { publishPubkyProfile(update.capture(), anyOrNull(), any()) }
        val rejectedByV1 = update.firstValue.links.orEmpty().map { it.url }
            .filterNot { it.startsWith("http://") || it.startsWith("https://") }
        assertEquals(emptyList(), rejectedByV1, "links social v1 rejects")
    }

    @Test
    fun `saveProfile reports a tag change it could not store while the tags cannot be read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()

        val result = sut.saveProfile(
            name = "Test",
            bio = "",
            links = emptyList(),
            tags = listOf("new"),
            imageUrl = null
        )

        val error = assertIs<PubkyProfileTagsNotSavedError>(result.exceptionOrNull())
        assertEquals("revision-", error.base.revision)
        verifyBlocking(pubkyService, never()) { publishPaykitProfile(any(), any()) }
    }

    @Test
    fun `avatar migration from a replaced sign-in cannot write even for the same key`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val originalSignIn = assertNotNull(sut.currentSignIn())
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(
            paykitRecord(createPaykitProfile("Old", image = "pubky://self/pub/paykit/blobs/avatar.jpg"))
        )
        val readStarted = CompletableDeferred<Unit>()
        val finishRead = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchFile(any(), any())).doSuspendableAnswer {
            readStarted.complete(Unit)
            finishRead.await()
            byteArrayOf(1)
        }
        val load = async { sut.loadProfile() }
        readStarted.await()
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.deriveSecretKey("test mnemonic")).thenReturn("restored_secret")
        whenever(pubkyService.publicKeyFromSecret("restored_secret")).thenReturn(VALID_SELF_KEY)
        sut.restoreSessionBackupState(PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed)).getOrThrow()
        assertFalse(sut.isCurrent(originalSignIn))
        clearInvocations(pubkyService)

        finishRead.complete(Unit)
        load.await()

        // The restore writes the credentials only, a sign-in after it brings the identity back
        assertNull(sut.publicKey.value)
        assertNull(sut.profile.value)
        verify(pubkyService, never()).uploadPubkyAppAvatar(any(), any(), any())
        verify(pubkyService, never()).publishPubkyProfile(any(), anyOrNull(), any())
        verify(pubkyService, never()).publishPaykitProfile(any(), any())
        assertEquals(PubkyStoreData(), store.data)
    }

    @Test
    fun `loadProfile keeps an avatar set on pubky app over a pending avatar move`() = test {
        whenever(pubkyStore.data).thenReturn(
            flowOf(
                PubkyStoreData(
                    pubkyAppProfileOwners = setOf(VALID_SELF_KEY),
                    pubkyAppAvatarPending = setOf(VALID_SELF_KEY)
                )
            )
        )
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(image = "pubky://self/pub/pubky.app/files/0000000000000"))
        )
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(
            PaykitProfileRecord(
                publicKey = VALID_SELF_KEY,
                profile = createPaykitProfile("Test", image = "pubky://self/pub/paykit/blobs/avatar.jpg"),
                path = "/pub/paykit/profile.json",
                revision = "paykit-revision",
                updatedAt = "2026-01-01T00:00:00Z",
            )
        )

        sut.loadProfile()

        assertEquals("pubky://self/pub/pubky.app/files/0000000000000", sut.profile.value?.imageUrl)
        verifyBlocking(pubkyService, never()) { fetchFile(any(), any()) }
    }

    @Test
    fun `loadProfile records the avatar move before it creates the pubky app profile`() = test {
        val store = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(store)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            store.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(store.value)
            Unit
        }
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(
            paykitRecord(createPaykitProfile("Bitkit Name", image = "pubky://self/pub/paykit/blobs/avatar.jpg"))
        )
        var pendingAtCreate: Set<String>? = null
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }.doSuspendableAnswer {
            pendingAtCreate = pendingAtCreate ?: store.value.pubkyAppAvatarPending
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Bitkit Name"))
        }
        store.value = PubkyStoreData()

        sut.loadProfile()

        assertEquals(setOf(VALID_SELF_KEY), pendingAtCreate)
    }

    @Test
    fun `loadProfile keeps a pending avatar move when the Paykit copy cannot be read`() = test {
        val store = MutableStateFlow(
            PubkyStoreData(pubkyAppProfileOwners = setOf(VALID_SELF_KEY), pubkyAppAvatarPending = setOf(VALID_SELF_KEY))
        )
        whenever(pubkyStore.data).thenReturn(store)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            store.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(store.value)
            Unit
        }
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        sut.loadProfile()
        doReturn(
            paykitRecord(createPaykitProfile("Test", image = "pubky://self/pub/paykit/blobs/avatar.jpg"))
        ).whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        clearInvocations(pubkyService)

        sut.loadProfile()

        verifyBlocking(pubkyService) { fetchFile(eq("pubky://self/pub/paykit/blobs/avatar.jpg"), any()) }
    }

    @Test
    fun `createIdentity fits a restored Bitkit-only profile to pubky app limits`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(
            paykitRecord(
                PubkyProfileData(
                    name = "Bitkit Name",
                    bio = "b".repeat(200),
                    links = listOf(PubkyProfileDataLink("City", "New York")) +
                        (1..6).map { PubkyProfileDataLink("Site $it", "site$it.com") },
                ).toPaykitProfile()
            )
        )
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        clearInvocations(pubkyService)

        sut.createIdentity(restored.name, restored.bio, restored.links, restored.tags, null)

        val update = argumentCaptor<PubkyProfileUpdate>()
        verifyBlocking(pubkyService) { publishPubkyProfile(update.capture(), anyOrNull(), any()) }
        assertEquals("b".repeat(160), update.firstValue.bio)
        assertEquals((1..5).map { "https://site$it.com" }, update.firstValue.links?.map { it.url })
    }

    @Test
    fun `saveProfile keeps the stored tags when a tag retry follows a failed read and write`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        doReturn(
            paykitRecord(PubkyProfileData(name = "Test", bio = "", tags = listOf("friend", "work")).toPaykitProfile())
        )
            .whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        whenever(pubkyService.publishPaykitProfile(any(), any()))
            .thenAnswer { throw TestAppError("offline") }
            .thenAnswer { paykitRecord(it.getArgument(0)) }

        val first = sut.saveProfile(name = "Test", bio = "", links = emptyList(), tags = listOf("vip"), imageUrl = null)
        val base = assertIs<PubkyProfileTagsNotSavedError>(first.exceptionOrNull()).base
        sut.saveProfile(
            name = "Test",
            bio = "",
            links = emptyList(),
            tags = listOf("vip"),
            imageUrl = null,
            editBase = base
        )

        val copy = argumentCaptor<PaykitProfile>()
        verifyBlocking(pubkyService, times(2)) { publishPaykitProfile(copy.capture(), any()) }
        assertEquals(listOf("friend", "work", "vip"), PubkyProfileData.fromPaykitProfile(copy.lastValue).tags)
    }

    @Test
    fun `a tag save after a failed read and write keeps the stored tags without the error's base`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        doReturn(
            paykitRecord(PubkyProfileData(name = "Test", bio = "", tags = listOf("friend", "work")).toPaykitProfile())
        )
            .whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        whenever(pubkyService.publishPaykitProfile(any(), any()))
            .thenAnswer { throw TestAppError("offline") }
            .thenAnswer { paykitRecord(it.getArgument(0)) }

        sut.saveProfile(name = "Test", bio = "", links = emptyList(), tags = listOf("vip"), imageUrl = null)
        sut.saveProfile(name = "Test", bio = "", links = emptyList(), tags = listOf("vip"), imageUrl = null)

        val copy = argumentCaptor<PaykitProfile>()
        verifyBlocking(pubkyService, times(2)) { publishPaykitProfile(copy.capture(), any()) }
        assertEquals(listOf("friend", "work", "vip"), PubkyProfileData.fromPaykitProfile(copy.lastValue).tags)
    }

    @Test
    fun `a name save after a failed read and write keeps the stored tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        doReturn(
            paykitRecord(PubkyProfileData(name = "Test", bio = "", tags = listOf("friend", "work")).toPaykitProfile())
        )
            .whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        whenever(pubkyService.publishPaykitProfile(any(), any()))
            .thenAnswer { throw TestAppError("offline") }
            .thenAnswer { paykitRecord(it.getArgument(0)) }

        sut.saveProfile(name = "Renamed", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)
        sut.saveProfile(name = "Renamed Again", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)

        val copy = argumentCaptor<PaykitProfile>()
        verifyBlocking(pubkyService, times(2)) { publishPaykitProfile(copy.capture(), any()) }
        assertEquals(listOf("friend", "work"), PubkyProfileData.fromPaykitProfile(copy.lastValue).tags)
    }

    @Test
    fun `saveProfile keeps the stored tags when the edit began while they could not be read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        val editBase = sut.profileEditBase()
        doReturn(
            paykitRecord(PubkyProfileData(name = "Test", bio = "", tags = listOf("friend", "work")).toPaykitProfile())
        ).whenever(pubkyService).fetchPaykitProfile(VALID_SELF_KEY)
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer { paykitRecord(it.getArgument(0)) }
        sut.loadProfile()

        sut.saveProfile(
            name = "Renamed",
            bio = "",
            links = emptyList(),
            tags = emptyList(),
            imageUrl = null,
            editBase = editBase
        ).getOrThrow()

        val copy = argumentCaptor<PaykitProfile>()
        verifyBlocking(pubkyService, atLeastOnce()) { publishPaykitProfile(copy.capture(), any()) }
        assertEquals(listOf("friend", "work"), PubkyProfileData.fromPaykitProfile(copy.lastValue).tags)
    }

    @Test
    fun `deleteProfile deletes the pubky app profile of a wallet identity`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        sut.deleteProfile()

        verifyBlocking(pubkyService) { deletePubkyProfile(eq("revision-Test"), eq(VALID_SELF_KEY), any()) }
    }

    @Test
    fun `profile confirmation refuses a later pubky revision before any deletion`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val coordinator = sut.removalCoordinatorForTest()
        val confirmation = coordinator.prepareDeletion(sut.profileOwner()).getOrThrow()
        assertEquals("revision-Test", confirmation.deletion?.pubkyProfileRevision)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Later")))
        assertTrue(coordinator.remove(confirmation).isFailure)
        verify(pubkyService, never()).deletePubkyProfile(any(), any(), any())
        verify(pubkyService, never()).deletePaykitProfile(any<PaykitProfileDeletionSnapshot>(), any())
    }

    @Test
    fun `acknowledged pubky deletion is not replayed after an uncertain Paykit deletion`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var remote: PubkyProfileSnapshot? = createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test"))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer { remote }
        whenever(pubkyService.deletePubkyProfile(any(), any(), any())).doSuspendableAnswer {
            remote = null
            it.getArgument<() -> Unit>(2).invoke()
            Unit
        }
        val uncertain = IllegalStateException("Paykit response lost")
        whenever(pubkyService.deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())).thenThrow(uncertain)
        val coordinator = sut.removalCoordinatorForTest()
        val original = coordinator.prepareDeletion(sut.profileOwner()).getOrThrow()
        val failure = coordinator.remove(original).exceptionOrNull() as ProfileRemovalFailure
        assertTrue(original.deletion!!.pubkyProfileAcknowledged.get())
        // Even an identical recreated public revision is outside acknowledged deletion intent.
        remote = createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test"))
        assertTrue(coordinator.reviewAgain(failure).isFailure)
        remote = null
        val reviewed = coordinator.reviewAgain(failure).getOrThrow()
        assertNull(reviewed.deletion!!.pubkyProfileRevision)
        assertTrue(reviewed.deletion.pubkyProfileAcknowledged.get())
        whenever(pubkyService.deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())).thenReturn(Unit)
        assertTrue(coordinator.remove(reviewed).isSuccess)
        val deleted = argumentCaptor<PaykitProfileDeletionSnapshot>()
        verify(pubkyService, times(2)).deletePaykitProfile(deleted.capture())
        assertEquals(listOf("revision", "revision"), deleted.allValues.map { it.profileRevision })
        verify(pubkyService, times(1)).deletePubkyProfile(eq("revision-Test"), eq(VALID_SELF_KEY), any())
    }

    @Test
    fun `an adopted Ring profile is excluded from both confirmation reads and deletion`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        clearInvocations(pubkyService)
        val deletion = sut.prepareProfileDeletion(sut.profileOwner()).getOrThrow()
        assertFalse(deletion.deletePubkyProfile)
        assertNull(deletion.pubkyProfileRevision)
        assertTrue(sut.deleteProfile().isSuccess)
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(any())
        verify(pubkyService, never()).deletePubkyProfile(any(), any(), any())
        verify(pubkyService).deletePaykitProfile(any<PaykitProfileDeletionSnapshot>(), any())
    }

    @Test
    fun `pubky app deletion does not renew the session or replay an identity error`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val identityError = PaykitException.Identity("identity_error", "Missing capabilities")
        whenever(pubkyService.deletePubkyProfile(eq("revision-Test"), eq(VALID_SELF_KEY), any()))
            .thenAnswer { throw identityError }
            .thenReturn(Unit)

        val result = sut.deleteProfile()

        assertSame(identityError, result.exceptionOrNull())
        verify(pubkyService).deletePubkyProfile(eq("revision-Test"), eq(VALID_SELF_KEY), any())
        verify(pubkyService, never()).signIn(any())
        verify(pubkyService, never()).deletePaykitProfile()
        verify(pubkyService, never()).signOut()
    }

    @Test
    fun `deleteProfile is not followed by a profile copy write from a load under way`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY))
            .thenReturn(paykitRecord(PubkyProfileData(name = "Old", bio = "").toPaykitProfile()))
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer { paykitRecord(it.getArgument(0)) }
        val snapshot = createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test"))
        val loadReading = CompletableDeferred<Unit>()
        val finishLoad = CompletableDeferred<Unit>()
        var reads = 0
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            if (reads++ == 0) {
                loadReading.complete(Unit)
                finishLoad.await()
            }
            snapshot
        }
        val copyDeleted = CompletableDeferred<Unit>()
        whenever(pubkyService.deletePaykitProfile(any<PaykitProfileDeletionSnapshot>(), any())).doSuspendableAnswer {
            copyDeleted.complete(Unit)
            it.getArgument<() -> Unit>(1).invoke()
            Unit
        }
        clearInvocations(pubkyService)

        val load = async { sut.loadProfile() }
        loadReading.await()
        val deletion = async { sut.deleteProfile() }
        copyDeleted.await()
        finishLoad.complete(Unit)
        deletion.await().getOrThrow()
        load.await()

        verifyBlocking(pubkyService, never()) { publishPaykitProfile(any(), any()) }
    }

    @Test
    fun `a load under way does not write back the tags a save replaced`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("old")).toPaykitProfile()
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { paykitRecord(copy) }
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            paykitRecord(copy)
        }
        sut.loadProfile()
        val loadReading = CompletableDeferred<Unit>()
        val finishLoad = CompletableDeferred<Unit>()
        val saved = createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New"))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            loadReading.complete(Unit)
            finishLoad.await()
            saved
        }

        val load = async { sut.loadProfile() }
        loadReading.await()
        sut.saveProfile(name = "New", bio = "", links = emptyList(), tags = listOf("new"), imageUrl = null).getOrThrow()
        finishLoad.complete(Unit)
        load.await()

        assertEquals(listOf("new"), PubkyProfileData.fromPaykitProfile(copy).tags)
    }

    @Test
    fun `a load during two saves does not write the profile copy back`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("old")).toPaykitProfile()
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenAnswer { paykitRecord(copy) }
        whenever(pubkyService.publishPaykitProfile(any(), any())).thenAnswer { paykitRecord(it.getArgument(0)) }
        sut.loadProfile()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Loaded")))
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New")))
        // Both saves wait between their pubky.app write and their copy write, outside the write lock.
        val savesWaiting = CompletableDeferred<Unit>()
        val finishSaves = CompletableDeferred<Unit>()
        var waiting = 0
        whenever { pubkyStore.update(any()) }.doSuspendableAnswer {
            if (++waiting <= 2) {
                if (waiting == 2) savesWaiting.complete(Unit)
                finishSaves.await()
            }
            Unit
        }
        clearInvocations(pubkyService)

        val saves = (1..2).map {
            async {
                sut.saveProfile(name = "New", bio = "", links = emptyList(), tags = listOf("new"), imageUrl = null)
            }
        }
        savesWaiting.await()
        sut.loadProfile()

        verifyBlocking(pubkyService, never()) { publishPaykitProfile(any(), any()) }
        finishSaves.complete(Unit)
        saves.awaitAll()
    }

    @Test
    fun `loadProfile moves a multi-line bio and scheme-less links to pubky app`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(
            PaykitProfileRecord(
                publicKey = VALID_SELF_KEY,
                profile = PubkyProfileData(
                    name = "Bitkit Name",
                    bio = "line one\nline two",
                    links = listOf(
                        PubkyProfileDataLink("Site", "example.com"),
                        PubkyProfileDataLink("Mail", "a@b.com"),
                        PubkyProfileDataLink("Medium", "medium.com/@alice"),
                        PubkyProfileDataLink("City", "New York"),
                        PubkyProfileDataLink("Date", "2024-01-01"),
                        PubkyProfileDataLink("Dotted", "555.123.4567"),
                        PubkyProfileDataLink("Version", "v1.2.3"),
                        PubkyProfileDataLink("Loopback", "https://127.1"),
                    ),
                ).toPaykitProfile(),
                path = "/pub/paykit/profile.json",
                revision = "paykit-revision",
                updatedAt = "2026-01-01T00:00:00Z",
            )
        )

        sut.loadProfile()

        verifyBlocking(pubkyService) {
            publishPubkyProfile(
                PubkyProfileUpdate(
                    name = "Bitkit Name",
                    bio = "line one line two",
                    image = null,
                    links = listOf(
                        SdkPubkyProfileLink(title = "Site", url = "https://example.com"),
                        SdkPubkyProfileLink(title = "Medium", url = "https://medium.com/@alice"),
                        SdkPubkyProfileLink(title = "Loopback", url = "https://127.1"),
                    ),
                ),
                null,
                VALID_SELF_KEY,
            )
        }
    }

    @Test
    fun `loadProfile shows the Bitkit profile when moving it to pubky app fails`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(
            PaykitProfileRecord(
                publicKey = VALID_SELF_KEY,
                profile = createPaykitProfile("Al"),
                path = "/pub/paykit/profile.json",
                revision = "paykit-revision",
                updatedAt = "2026-01-01T00:00:00Z",
            )
        )
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PaykitException.Protocol("protocol", "Pubky profile name must be 3 to 50 characters") }

        sut.loadProfile()

        assertEquals("Al", sut.profile.value?.name)
    }

    @Test
    fun `saveProfile reports a profile that changed in pubky app`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PaykitException.ConcurrentUpdate("concurrent_update", "Pubky profile changed") }

        val result = saveNewProfile()

        assertIs<PubkyProfileChangedError>(result.exceptionOrNull())
    }

    @Test
    fun `loadProfile moves a Bitkit-only profile to pubky app`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(
            PaykitProfileRecord(
                publicKey = VALID_SELF_KEY,
                profile = createPaykitProfile("Bitkit Name", bio = "b".repeat(200)),
                path = "/pub/paykit/profile.json",
                revision = "paykit-revision",
                updatedAt = "2026-01-01T00:00:00Z",
            )
        )

        sut.loadProfile()

        verifyBlocking(pubkyService) {
            publishPubkyProfile(
                PubkyProfileUpdate(name = "Bitkit Name", bio = "b".repeat(160), image = null, links = emptyList()),
                null,
                VALID_SELF_KEY,
            )
        }
        assertEquals("Bitkit Name", sut.profile.value?.name)
    }

    @Test
    fun `loadProfile should keep existing profile on failure`() = test {
        authenticateForTesting()
        val existingProfile = sut.profile.value
        assertNotNull(existingProfile)

        val pk = checkNotNull(sut.publicKey.value) { "publicKey should be set after authentication" }
        whenever(pubkyService.fetchPubkyProfileWithRevision(pk)).thenAnswer { throw TestAppError("Network error") }

        sut.loadProfile()

        assertEquals(existingProfile, sut.profile.value)
        assertFalse(sut.isLoadingProfile.value)
    }

    @Test
    fun `loadProfile retries a failed own profile resolution once`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenAnswer { throw TestAppError("Network error") }
        clearInvocations(pubkyService)

        sut.loadProfile()

        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
    }

    @Test
    fun `overlapping profile loads share success or failure and allow a later refresh`() = test {
        listOf(false, true).forEachCase({ "fails=$it" }) { fails ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            val finishLoad = CompletableDeferred<Unit>()
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
                finishLoad.await()
                if (fails) throw TestAppError("Offline")
                createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Loaded"))
            }
            clearInvocations(pubkyService)

            val loads = List(3) { async { sut.loadProfile() } }
            assertTrue(sut.isLoadingProfile.value)
            finishLoad.complete(Unit)
            loads.awaitAll()

            val attempts = if (fails) 2 else 1
            verify(pubkyService, times(attempts)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
            assertFalse(sut.isLoadingProfile.value)
            sut.loadProfile()
            verify(pubkyService, times(attempts * 2)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        }
    }

    @Test
    fun `profile load after a save does not reuse an outdated in-flight read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val finishLoad = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            finishLoad.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Loaded"))
        }
        clearInvocations(pubkyService)

        val first = async { sut.loadProfile() }
        assertTrue(saveNewProfile().isSuccess)
        val next = async { sut.loadProfile() }
        finishLoad.complete(Unit)
        first.await()
        next.await()

        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        assertEquals("Loaded", sut.profile.value?.name)
    }

    @Test
    fun `cancelled profile load leaves queued refresh available`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val finishLoad = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            finishLoad.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Loaded"))
        }
        clearInvocations(pubkyService)

        val first = launch { sut.loadProfile() }
        val next = async { sut.loadProfile() }
        first.cancelAndJoin()
        finishLoad.complete(Unit)
        next.await()

        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        assertEquals("Loaded", sut.profile.value?.name)
        assertFalse(sut.isLoadingProfile.value)
    }

    @Test
    fun `loadProfile should return early when no public key`() = test {
        sut.loadProfile()

        verify(pubkyService, never()).resolveContactProfile(any(), any(), any(), anyOrNull())
    }

    @Test
    fun `loadProfile should cache metadata on success`() = test {
        authenticateForTesting()

        val pk = checkNotNull(sut.publicKey.value) { "publicKey should be set after authentication" }
        val pubkyProfile = createPubkyProfile(name = "Cached Name", image = "pubky://cached_image")
        whenever(pubkyService.fetchPubkyProfileWithRevision(pk))
            .thenReturn(createSnapshot(pk, pubkyProfile))

        sut.loadProfile()

        verifyBlocking(pubkyStore, atLeastOnce()) { update(any()) }
    }

    @Test
    fun `loadProfile drops a result that a profile save or deletion overtook`() = test {
        listOf(
            ProfileOvertake("save", profileName = "New", owner = VALID_SELF_KEY) { saveNewProfile() },
            ProfileOvertake("deletion", profileName = null, owner = null) { sut.deleteProfile() },
        ).forEachCase({ it.name }) { case ->
            resetForCase()
            val store = stubGatedPubkyStore()
            authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
            val loadStarted = CompletableDeferred<Unit>()
            val finishLoad = CompletableDeferred<Unit>()
            var firstRead = true
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
                if (firstRead) {
                    firstRead = false
                    loadStarted.complete(Unit)
                    finishLoad.await()
                }
                createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Loaded"))
            }
            val load = async { sut.loadProfile() }
            loadStarted.await()

            val result = case.overtake()
            finishLoad.complete(Unit)
            load.await()

            assertTrue(result.isSuccess, case.name)
            assertProfileOutcome(case, store.data)
        }
    }

    @Test
    fun `loadProfile marks the profile as loading before its first suspension`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val finishLoad = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            finishLoad.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile())
        }
        assertFalse(sut.isLoadingProfile.value)

        val load = launch(start = CoroutineStart.UNDISPATCHED) { sut.loadProfile() }

        assertTrue(sut.isLoadingProfile.value)
        finishLoad.complete(Unit)
        load.join()
        assertFalse(sut.isLoadingProfile.value)
    }

    @Test
    fun `loadProfile does not restore cached metadata that a save or sign out replaced after its in-memory check`() =
        test {
            listOf(
                ProfileOvertake("save", profileName = "New", owner = VALID_SELF_KEY) { saveNewProfile() },
                ProfileOvertake("sign out", profileName = null, owner = null) { sut.signOut() },
                ProfileOvertake("sign out writing right after its reset", null, null, resetReleasesWrite = true) {
                    sut.signOut()
                },
            ).forEachCase({ it.name }) { case ->
                resetForCase()
                val store = stubGatedPubkyStore()
                if (case.resetReleasesWrite) {
                    whenever(pubkyStore.reset()).doSuspendableAnswer {
                        store.data = PubkyStoreData()
                        store.releaseGatedUpdate.complete(Unit)
                        store.gatedUpdateApplied.await()
                    }
                }
                authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
                gateNextProfileLoadStoreWrite(store, loadedName = "Loaded")
                val load = async { sut.loadProfile() }
                store.gatedUpdateStarted.await()

                val result = case.overtake()
                if (case.resetReleasesWrite) {
                    assertTrue(store.releaseGatedUpdate.isCompleted, case.name)
                } else {
                    store.releaseGatedUpdate.complete(Unit)
                }
                load.await()

                assertTrue(result.isSuccess, case.name)
                assertTrue(store.gatedUpdateApplied.isCompleted, case.name)
                assertProfileOutcome(case, store.data)
            }
        }

    @Test
    fun `display, import and contact reads resolve once without retrying a missing profile or an error`() = test {
        listOf<Triple<String, PaykitReadLane, suspend (String) -> Unit>>(
            Triple("fetchDisplayProfile", PaykitReadLane.Interactive) { case ->
                val missing = sut.fetchDisplayProfile(VALID_CONTACT_KEY_A.removePrefix("pubky"))
                val failed = sut.fetchDisplayProfile(VALID_CONTACT_KEY_B)
                assertTrue(missing.isSuccess, case)
                assertNull(missing.getOrNull(), case)
                assertTrue(failed.isFailure, case)
            },
            Triple("prepareImport", PaykitReadLane.Interactive) { case ->
                authenticateForTesting(publicKey = VALID_SELF_KEY)
                whenever(pubkyService.getContacts(VALID_SELF_KEY))
                    .thenReturn(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
                assertTrue(sut.prepareImport().isSuccess, case)
                assertEquals(
                    setOf(PubkyProfile.placeholder(VALID_CONTACT_KEY_A), PubkyProfile.placeholder(VALID_CONTACT_KEY_B)),
                    sut.pendingImportContacts.value.toSet(),
                    case,
                )
            },
            Triple("loadContacts", PaykitReadLane.Bulk) { case ->
                authenticateForTesting()
                val records = listOf(createContactRecord(VALID_CONTACT_KEY_A), createContactRecord(VALID_CONTACT_KEY_B))
                whenever(pubkyService.contactRecords()).thenReturn(records)
                sut.loadContacts()
                val keys = sut.contacts.value.map { it.publicKey }.toSet()
                assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), keys, case)
            },
        ).forEachCase({ it.first }) { (case, lane, readAndAssert) ->
            resetForCase()
            whenever(pubkyService.resolveContactProfile(eq(VALID_CONTACT_KEY_A), eq(true), eq(lane), anyOrNull()))
                .thenReturn(null)
            whenever(pubkyService.resolveContactProfile(eq(VALID_CONTACT_KEY_B), eq(true), eq(lane), anyOrNull()))
                .thenAnswer { throw TestAppError("Unreachable") }

            readAndAssert(case)

            listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).forEach {
                verify(pubkyService, times(1).description(case))
                    .resolveContactProfile(eq(it), eq(true), eq(lane), anyOrNull())
            }
        }
    }

    @Test
    fun `saveProfile should mark backup state changed`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY, secret = "test_session", profileName = "Alice")
        val backupVersion = sut.backupStateVersion.value

        val result = sut.saveProfile(
            name = "Alice Updated",
            bio = "Updated bio",
            links = emptyList(),
            tags = emptyList(),
            imageUrl = null,
        )

        assertTrue(result.isSuccess)
        assertEquals(backupVersion + 1, sut.backupStateVersion.value)
        verifyBlocking(pubkyService) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `credential availability remains readable while failed removal retains its identity`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("current_secret")
        whenever(pubkyService.publicKeyFromSecret("current_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever { pubkyService.withProfileRemoval<Unit>(any(), any()) }.doSuspendableAnswer {
            it.getArgument<suspend () -> Unit>(1).invoke()
        }
        val release = CompletableDeferred<Unit>()
        val removal = async {
            sut.performProfileRemoval(sut.profileOwner()) {
                release.await()
                throw TestAppError("unknown deletion outcome")
            }
        }
        try {
            runCurrent()
            assertTrue(sut.hasSecretKey(), "temporary removal admission is not absence of the credential")
        } finally {
            release.complete(Unit)
        }
        assertTrue(removal.await().isFailure)
        assertTrue(sut.hasSecretKey())
    }

    @Test
    fun `cancelled credential derivation preserves the managed secret`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("current_secret")
        val entered = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret("current_secret")).doSuspendableAnswer {
            entered.complete(Unit)
            awaitCancellation()
        }
        clearInvocations(keychain)
        val read = launch { sut.hasSecretKey() }
        entered.await()
        read.cancelAndJoin()
        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    @Test
    fun `credential validation drains before identity replacement can install its secret`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val ringPubky = stubRingCredential(VALID_CONTACT_KEY_A)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("current_secret")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret("current_secret")).doSuspendableAnswer {
            entered.complete(Unit)
            release.await()
            VALID_SELF_KEY.removePrefix("pubky")
        }
        val read = async { sut.hasSecretKey() }
        entered.await()
        val adoption = async { sut.adoptRingIdentity(ringPubky) }
        try {
            runCurrent()
            assertFalse(adoption.isCompleted, "replacement must not overtake managed credential validation")
            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        } finally {
            release.complete(Unit)
        }
        assertTrue(read.await())
        assertTrue(adoption.await().isSuccess)
        assertEquals(VALID_CONTACT_KEY_A, sut.publicKey.value)
    }

    @Test
    fun `credential availability never deletes a stale local secret`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val staleSecret = "stale_secret"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(staleSecret)
        whenever(pubkyService.publicKeyFromSecret(staleSecret)).thenReturn(VALID_CONTACT_KEY_A.removePrefix("pubky"))
        val backupVersion = sut.backupStateVersion.value
        clearInvocations(keychain)

        assertFalse(sut.hasSecretKey())

        assertEquals(backupVersion, sut.backupStateVersion.value)
        verify(keychain, never()).delete(any())
    }

    @Test
    fun `credential availability can read the matching Ring key without removing a stale local key`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("stale_secret")
        whenever(pubkyService.publicKeyFromSecret("stale_secret")).thenReturn(VALID_CONTACT_KEY_A.removePrefix("pubky"))
        whenever(sharedPubkyClient.ringCredential(VALID_SELF_KEY.removePrefix("pubky")))
            .thenReturn(Result.success("ring_secret"))
        clearInvocations(keychain)

        assertTrue(sut.hasSecretKey())
        verify(keychain, never()).delete(any())
    }

    @Test
    fun `authorization uses the matching Ring credential on its first attempt after stale key cleanup`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("stale_secret")
        whenever(pubkyService.publicKeyFromSecret("stale_secret")).thenReturn(VALID_CONTACT_KEY_A.removePrefix("pubky"))
        whenever(sharedPubkyClient.ringCredential(VALID_SELF_KEY.removePrefix("pubky")))
            .thenReturn(Result.success("ring_secret"))

        assertTrue(sut.hasSecretKey())
        assertTrue(sut.approveAuth("auth", "capabilities", "client").isSuccess)

        verify(keychain).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
        verify(pubkyService).approveAuth("auth", "capabilities", "client", "ring_secret")
    }

    @Test
    fun `authorization invalidates its captured owner when removing a stale managed credential`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("stale_secret")
        whenever(pubkyService.publicKeyFromSecret("stale_secret")).thenReturn(VALID_CONTACT_KEY_A.removePrefix("pubky"))
        val owner = sut.profileOwner()
        val backupVersion = sut.backupStateVersion.value

        assertTrue(sut.approveAuth("auth", "capabilities", "client").isFailure)

        assertFalse(sut.isProfileOwnerCurrent(owner))
        assertEquals(backupVersion + 1, sut.backupStateVersion.value)
        verify(keychain).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
        verify(pubkyService, never()).approveAuth(any(), any(), any(), any())
    }

    @Test
    fun `cancelled authorization derivation preserves the managed credential`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("current_secret")
        val entered = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret("current_secret")).doSuspendableAnswer {
            entered.complete(Unit)
            awaitCancellation()
        }
        clearInvocations(keychain)
        val approval = launch { sut.approveAuth("auth", "capabilities", "client") }
        entered.await()
        approval.cancelAndJoin()
        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    @Test
    fun `signOut should clear state and keychain`() = test {
        authenticateForTesting()
        clearInvocations(pubkyStore)

        val result = sut.signOut()

        assertTrue(result.isSuccess)
        assertNull(sut.publicKey.value)
        assertNull(sut.profile.value)
        assertFalse(sut.isAuthenticated.value)
        verifyBlocking(keychain, atLeastOnce()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(pubkyStore) { reset() }
    }

    @Test
    fun `signOut should clear public Paykit sharing settings`() = test {
        authenticateForTesting()
        settingsFlow.value = SettingsData(
            hasConfirmedPublicPaykitEndpoints = true,
            sharesPublicPaykitEndpoints = true,
            sharesPrivatePaykitEndpoints = true,
            publicPaykitBolt11 = "lnbc1old",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = 123L,
        )

        val result = sut.signOut()

        assertTrue(result.isSuccess)
        assertFalse(settingsFlow.value.hasConfirmedPublicPaykitEndpoints)
        assertFalse(settingsFlow.value.sharesPublicPaykitEndpoints)
        assertFalse(settingsFlow.value.sharesPrivatePaykitEndpoints)
        assertEquals("", settingsFlow.value.publicPaykitBolt11)
        assertEquals("", settingsFlow.value.publicPaykitBolt11PaymentHash)
        assertEquals(0, settingsFlow.value.publicPaykitBolt11ExpiresAtMillis)
    }

    @Test
    fun `removeBitkitPaymentEndpoints delegates to Pubky service cleanup`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        val result = sut.removeBitkitPaymentEndpoints()

        assertTrue(result.isSuccess)
        verifyBlocking(pubkyService) { removeBitkitPaymentEndpoints() }
    }

    @Test
    fun `signOut retains identity and durable recovery when endpoint cleanup fails`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        settingsFlow.value = SettingsData(
            hasConfirmedPublicPaykitEndpoints = true,
            sharesPublicPaykitEndpoints = true,
            publicPaykitBolt11 = "lnbc1old",
            publicPaykitBolt11PaymentHash = "010203",
            publicPaykitBolt11ExpiresAtMillis = 123L,
        )
        whenever(pubkyService.removeBitkitPaymentEndpoints()).thenAnswer { throw TestAppError("Cleanup failed") }

        val result = sut.signOut()

        assertTrue(result.isFailure)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.isAuthenticated.value)
        assertNotNull(profileRemovalStore.pendingAttempt())
        assertTrue(settingsFlow.value.hasConfirmedPublicPaykitEndpoints)
        assertTrue(settingsFlow.value.sharesPublicPaykitEndpoints)
        assertEquals("lnbc1old", settingsFlow.value.publicPaykitBolt11)
        assertEquals("010203", settingsFlow.value.publicPaykitBolt11PaymentHash)
        assertEquals(123L, settingsFlow.value.publicPaykitBolt11ExpiresAtMillis)
        verifyBlocking(pubkyService, never()) { signOut() }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
    }

    @Test
    fun `signOut preserves private sharing and pending removal on endpoint failure`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        settingsFlow.value = SettingsData(sharesPrivatePaykitEndpoints = true)
        whenever(pubkyService.removeBitkitPaymentEndpoints()).thenAnswer { throw TestAppError("Cleanup failed") }

        val result = sut.signOut()

        assertTrue(result.isFailure)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.isAuthenticated.value)
        assertNotNull(profileRemovalStore.pendingAttempt())
        assertTrue(settingsFlow.value.sharesPrivatePaykitEndpoints)
        verifyBlocking(pubkyService, never()) { signOut() }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
    }

    @Test
    fun `signOut should evict pubky images from caches`() = test {
        authenticateForTesting()
        val memoryCache = mock<MemoryCache>()
        val diskCache = mock<DiskCache>()
        val memoryCacheKey = MemoryCache.Key("pubky://image_uri")
        whenever(memoryCache.keys).thenReturn(setOf(memoryCacheKey))
        whenever(imageLoader.memoryCache).thenReturn(memoryCache)
        whenever(imageLoader.diskCache).thenReturn(diskCache)

        sut.signOut()

        verify(memoryCache).remove(memoryCacheKey)
        verify(diskCache).clear()
        verify(diskCache, never()).remove(any())
    }

    @Test
    fun `signOut advances the pubky image cache epoch before clearing the disk cache and survives a failed clear`() =
        test {
            listOf("clear succeeds" to false, "clear fails" to true).forEachCase({ it.first }) { (case, clearFails) ->
                resetForCase()
                authenticateForTesting()
                val diskCache = mock<DiskCache>()
                whenever(imageLoader.diskCache).thenReturn(diskCache)
                val epochBeforeSignOut = imageCacheEpoch.current()
                var epochAtClear: Long? = null
                doAnswer {
                    epochAtClear = imageCacheEpoch.current()
                    if (clearFails) error("disk cache unavailable")
                }.whenever(diskCache).clear()

                val result = sut.signOut()

                assertTrue(result.isSuccess, case)
                assertNull(sut.publicKey.value, case)
                assertEquals(epochBeforeSignOut + 1, epochAtClear, case)
            }
        }

    @Test
    fun `adoptRingIdentity clears the pubky image disk cache only when the identity changes`() = test {
        listOf(
            Triple("another identity", VALID_CONTACT_KEY_A, times(1)),
            Triple("same identity", VALID_SELF_KEY, never()),
        ).forEachCase({ it.first }) { (case, previousKey, clears) ->
            resetForCase()
            authenticateForTesting(publicKey = previousKey, profileName = "Previous")
            val diskCache = mock<DiskCache>()
            whenever(imageLoader.diskCache).thenReturn(diskCache)
            val ringPubky = stubRingCredential()
            whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)

            sut.adoptRingIdentity(ringPubky)

            verify(diskCache, clears.description(case)).clear()
        }
    }

    @Test
    fun `profile confirmation preserves typed subscription refusal through service errors`() = test {
        authenticateForTesting()
        whenever(pubkyService.captureProfileDeletion(any(), any()))
            .thenAnswer { throw AppError(PubkyContactError.ActiveSubscription) }
        assertSame(
            PubkyContactError.ActiveSubscription,
            sut.prepareProfileDeletion(sut.profileOwner()).exceptionOrNull()
        )
        verify(pubkyService, never()).removeContactsForProfile(any())
    }

    @Test
    fun `profile validation preserves subscription refusal before pending cleanup`() = test {
        authenticateForTesting()
        val owner = sut.profileOwner()
        val deletion = sut.prepareProfileDeletion(owner).getOrThrow()
        whenever(pubkyService.validateProfileDeletion(deletion.snapshot))
            .thenAnswer { throw AppError(PubkyContactError.ActiveSubscription) }
        val result = sut.performProfileRemoval(owner, UUID.randomUUID().toString()) {
            sut.validateProfileDeletion(deletion)
        }
        assertSame(PubkyContactError.ActiveSubscription, result.exceptionOrNull())
        verify(pubkyService, never()).removeContactsForProfile(any())
        assertNull(profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `deleteProfile stops public profile reads before deleting contacts`() = test {
        authenticateForTesting()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("test_secret")
        val records = listOf(
            createContactRecord(VALID_CONTACT_KEY_A, label = "Alice"),
            createContactRecord(VALID_CONTACT_KEY_B, label = "Bob"),
        )
        whenever(pubkyService.contactRecords()).thenReturn(records)
        whenever(pubkyService.removeContactsForProfile(records.map { it.publicKey })).thenReturn(records)
        val bulkCancelled = CompletableDeferred<Unit>()
        val screenCancelled = CompletableDeferred<Unit>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_B, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer {
                try {
                    awaitCancellation()
                } finally {
                    bulkCancelled.complete(Unit)
                }
            }
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive))
            .doSuspendableAnswer {
                try {
                    awaitCancellation()
                } finally {
                    screenCancelled.complete(Unit)
                }
            }
        sut.loadContacts()
        val screenLookup = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }
        val deletionStarted = CompletableDeferred<Unit>()
        val finishDeletion = CompletableDeferred<Unit>()
        whenever(pubkyService.removeContactsForProfile(records.map { it.publicKey })).doSuspendableAnswer {
            deletionStarted.complete(Unit)
            finishDeletion.await()
            records
        }
        val deletion = async { sut.deleteProfile() }
        deletionStarted.await()
        bulkCancelled.await()
        screenCancelled.await()
        assertFalse(deletion.isCompleted)
        finishDeletion.complete(Unit)
        deletion.await().getOrThrow()
        screenLookup.await()
        assertTrue(sut.contacts.value.isEmpty())
        verify(pubkyService).removeContactsForProfile(records.map { it.publicKey })
        verify(pubkyService, never()).removeContact(any(), any())
    }

    @Test
    fun `active subscription is preserved through service wrappers before profile cleanup`() = test {
        authenticateForTesting()
        val expected = PubkyContactError.ActiveProfileSubscriptions(1_800_000_000_000L)
        val wrapped = IllegalStateException("Service operation failed", expected)
        whenever(pubkyService.captureProfileDeletion(any(), any())).thenAnswer { throw wrapped }
        clearInvocations(pubkyStore, pubkyService)

        assertSame(expected, sut.prepareProfileDeletion(sut.profileOwner()).exceptionOrNull())
        assertSame(expected, sut.deleteProfile().exceptionOrNull())

        verify(pubkyService, never()).contactRecords()
        verify(pubkyService, never()).removeContactsForProfile(any())
        verify(pubkyService, never()).deletePaykitProfile()
        verify(pubkyService, never()).signOut()
        verify(pubkyStore, never()).update(any())
    }

    @Test
    fun `late subscription rejection retains contacts and credentials`() = test {
        authenticateForTesting()
        val records = listOf(createContactRecord(VALID_CONTACT_KEY_A, label = "Retained"))
        whenever(pubkyService.contactRecords()).thenReturn(records)
        sut.loadContacts()
        val expected = PubkyContactError.ActiveProfileSubscriptions(1_800_000_000_000L)
        val wrapped = IllegalStateException("Service operation failed", expected)
        whenever(pubkyService.removeContactsForProfile(any())).thenAnswer { throw wrapped }
        clearInvocations(pubkyStore)

        assertSame(expected, sut.deleteProfile().exceptionOrNull())

        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        verify(pubkyStore, never()).update(any())
        verify(pubkyService, never()).deletePaykitProfile()
        verify(pubkyService, never()).signOut()
    }

    @Test
    fun `subscription refusal at profile deletion preserves the session without contacts`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(emptyList())
        val expected = PubkyContactError.ActiveProfileSubscriptions(null)
        whenever(pubkyService.deletePaykitProfile(any(), any()))
            .thenAnswer { throw IllegalStateException("Service operation failed", expected) }
        clearInvocations(pubkyStore, settingsStore, keychain)

        assertSame(expected, sut.deleteProfile().exceptionOrNull())

        verify(pubkyService, never()).removeContactsForProfile(any())
        verify(pubkyService, never()).signOut()
        verify(pubkyService, never()).executeProfileLogout(any())
        verify(keychain, never()).delete(any())
        verify(pubkyStore, never()).update(any())
        verify(settingsStore, never()).update(any())
    }

    @Test
    fun `partial contact cleanup preserves retained contacts and stops profile deletion`() = test {
        authenticateForTesting()
        val records = listOf(
            createContactRecord(VALID_CONTACT_KEY_A, label = "Removed"),
            createContactRecord(VALID_CONTACT_KEY_B, label = "Retained"),
        )
        val overrides = records.associate {
            it.publicKey to PubkyProfile.placeholder(it.publicKey).toProfileData()
        }
        var stored = PubkyStoreData(contactProfileOverrides = overrides)
        whenever(pubkyStore.data).thenReturn(flowOf(stored))
        whenever(pubkyStore.update(any())).thenAnswer {
            stored = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored)
            Unit
        }
        whenever(pubkyService.contactRecords()).thenReturn(records)
        whenever(
            pubkyService.removeContactsForProfile(records.map { it.publicKey })
        ).thenReturn(listOf(records.first()))
        sut.loadContacts()

        val result = sut.deleteProfile()

        assertTrue(result.isFailure)
        assertEquals(listOf(VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey })
        assertEquals(setOf(VALID_CONTACT_KEY_B), stored.contactProfileOverrides.keys)
        verify(pubkyService, never()).deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())
        verify(pubkyService, never()).signOut()
    }

    @Test
    fun `unavailable contact read does not authorize profile deletion`() = test {
        authenticateForTesting()
        val error = TestAppError("Fetch failed: 404 missing session")
        whenever(pubkyService.contactRecords()).thenAnswer { throw error }
        clearInvocations(pubkyStore)

        val result = sut.deleteProfile()

        assertSame(error, result.exceptionOrNull())
        verify(pubkyStore, never()).update(any())
        verify(pubkyService, never()).removeContactsForProfile(any())
        verify(pubkyService, never()).deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())
        verify(pubkyService, never()).signOut()
    }

    @Test
    fun `uncertain contact cleanup preserves local evidence and stops profile deletion`() = test {
        authenticateForTesting()
        val record = createContactRecord(VALID_CONTACT_KEY_A, label = "Retained")
        val records = listOf(record)
        val error = TestAppError("Contact removal acknowledgement lost")
        whenever(pubkyService.contactRecords()).thenReturn(records)
        whenever(pubkyService.removeContactsForProfile(listOf(record.publicKey))).thenAnswer { throw error }
        sut.loadContacts()
        clearInvocations(pubkyStore)

        val result = sut.deleteProfile()

        assertSame(error, result.exceptionOrNull())
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        verify(pubkyStore, never()).update(any())
        verify(pubkyService, never()).deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())
        verify(pubkyService, never()).signOut()
    }

    @Test
    fun `profile deletion errors mentioning missing data do not authorize sign out`() = test {
        authenticateForTesting()
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            sharesPrivatePaykitEndpoints = true,
        )
        val error = TestAppError("Delete failed: HTTP 404 Not Found at session endpoint")
        whenever(pubkyService.deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())).thenAnswer { throw error }

        val result = sut.deleteProfile()

        assertSame(error, result.exceptionOrNull())
        assertTrue(sut.isAuthenticated.value)
        assertTrue(settingsFlow.value.sharesPublicPaykitEndpoints)
        assertTrue(settingsFlow.value.sharesPrivatePaykitEndpoints)
        verify(pubkyService, never()).signOut()
    }

    @Test
    fun `deleteProfile retains local evidence when revocation is uncertain`() = test {
        authenticateForTesting()
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            sharesPrivatePaykitEndpoints = true,
        )
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("test_secret")
        whenever(pubkyService.executeProfileLogout(any())).thenAnswer { throw TestAppError("Sign out failed") }

        val result = sut.deleteProfile()

        assertTrue(result.isFailure)
        assertTrue(settingsFlow.value.sharesPublicPaykitEndpoints)
        assertTrue(settingsFlow.value.sharesPrivatePaykitEndpoints)
        assertNotNull(profileRemovalStore.pendingAttempt())
        verify(pubkyService, never()).forgetLocalProfileAccess()
    }

    @Test
    fun `profile deletion does not replay after an uncertain response`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY, secret = "test_session")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val uncertainResponse = TestAppError("Connection closed after profile deletion")
        whenever(pubkyService.deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())).thenAnswer {
            throw uncertainResponse
        }.thenReturn(Unit)

        val result = sut.deleteProfile()

        assertSame(uncertainResponse, result.exceptionOrNull())
        verify(pubkyService).deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())
        verify(pubkyService, never()).signIn(any())
        verify(pubkyService, never()).signOut()
    }

    @Test
    fun `failed profile deletion does not restore an identity after sign out`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY, secret = "test_session")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val deletionStarted = CompletableDeferred<Unit>()
        val finishDeletion = CompletableDeferred<Unit>()
        val uncertainResponse = TestAppError("Connection closed after profile deletion")
        whenever(pubkyService.deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())).doSuspendableAnswer {
            deletionStarted.complete(Unit)
            withContext(NonCancellable) { finishDeletion.await() }
            throw uncertainResponse
        }
        val deletion = async { sut.deleteProfile() }
        deletionStarted.await()
        assertTrue(sut.signOut().isFailure)
        finishDeletion.complete(Unit)

        assertSame(uncertainResponse, deletion.await().exceptionOrNull())
        sut.signOut().getOrThrow()
        assertNull(sut.publicKey.value)
        assertFalse(sut.isAuthenticated.value)
        verify(pubkyService, never()).signIn(any())
        verify(pubkyService).deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())
    }

    @Test
    fun `local disconnect clears an expired imported grant without remote calls`() = test {
        sut.awaitInitialization()
        var session: String? = "expired_session"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(keychain.delete(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session = null }
        whenever(pubkyService.importSession("expired_session")).thenAnswer { throw TestAppError("Expired") }
        sut.initialize()
        assertTrue(sut.hasIdentity())
        assertNull(sut.publicKey.value)
        clearInvocations(pubkyService, pubkyStore)

        assertEquals(true, sut.forgetUnrestoredIdentity().getOrThrow())

        assertFalse(sut.hasIdentity())
        assertNull(sut.profile.value)
        assertTrue(sut.contacts.value.isEmpty())
        verify(pubkyService).forgetLocalProfileAccess()
        verify(pubkyService, never()).signOut()
        verify(pubkyService, never()).removeBitkitPaymentEndpoints()
        verify(pubkyService, never()).deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())
        verify(pubkyStore).reset()
    }

    @Test
    fun `local disconnect rejects an identity whose restoration is still admitted`() = test {
        sut.awaitInitialization()
        val importStarted = CompletableDeferred<Unit>()
        val finishImport = CompletableDeferred<String>()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).doSuspendableAnswer {
            importStarted.complete(Unit)
            finishImport.await()
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        val initialize = async { sut.initialize() }
        importStarted.await()
        val disconnect = async(start = CoroutineStart.UNDISPATCHED) { sut.forgetUnrestoredIdentity() }
        assertTrue(disconnect.isCompleted)
        finishImport.complete(VALID_SELF_KEY)
        initialize.await()

        assertSame(PubkyIdentityBusy, disconnect.await().exceptionOrNull())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verify(pubkyService, never()).forgetLocalProfileAccess()
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
    }

    @Test
    fun `signOut should preserve local state when grant revocation fails`() = test {
        authenticateForTesting()
        settingsFlow.value = SettingsData(
            sharesPublicPaykitEndpoints = true,
            sharesPrivatePaykitEndpoints = true,
        )
        whenever(pubkyService.executeProfileLogout(any())).thenAnswer { throw TestAppError("Server error") }

        val result = sut.signOut()

        assertTrue(result.isFailure)
        verifyBlocking(pubkyService, never()) { forgetLocalProfileAccess() }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        assertTrue(sut.isAuthenticated.value)
        assertTrue(settingsFlow.value.sharesPublicPaykitEndpoints)
        assertTrue(settingsFlow.value.sharesPrivatePaykitEndpoints)
        assertNotNull(profileRemovalStore.pendingAttempt())
    }

    @Test
    fun `cancelled unacknowledged signOut retains credentials and durable recovery`() = test {
        val revocationStarted = CompletableDeferred<Unit>()
        val finishRevocation = CompletableDeferred<Unit>()
        authenticateForTesting()
        whenever(pubkyService.executeProfileLogout(any())).doSuspendableAnswer {
            revocationStarted.complete(Unit)
            finishRevocation.await()
        }

        val result = async { sut.signOut() }
        revocationStarted.await()
        result.cancel()
        finishRevocation.complete(Unit)
        result.join()

        assertTrue(sut.isAuthenticated.value)
        assertNotNull(sut.publicKey.value)
        assertNotNull(profileRemovalStore.pendingAttempt())
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
    }

    @Test
    fun `clearPendingImport should only clear pending import state`() = test {
        authenticateForTesting()
        val existingContact = PubkyProfile(
            publicKey = VALID_CONTACT_KEY_B,
            name = "Existing Contact",
            bio = "",
            imageUrl = null,
            links = emptyList(),
            tags = emptyList(),
            status = null,
        )
        val pendingContactKey = "pubkypending-contact"
        val publicKey = checkNotNull(sut.publicKey.value)

        sut.addContact(existingContact.publicKey, existingProfile = existingContact)
        whenever(pubkyService.getContacts(publicKey)).thenReturn(listOf(pendingContactKey))
        stubFollowLookup(pendingContactKey, "Pending Contact")

        val prepareResult = sut.prepareImport()

        assertTrue(prepareResult.isSuccess)
        assertNotNull(sut.pendingImportProfile.value)
        assertEquals(1, sut.pendingImportContacts.value.size)

        sut.clearPendingImport()

        assertNull(sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
        assertEquals(listOf(existingContact), sut.contacts.value)
    }

    @Test
    fun `prepareImport reuses the loaded profile of the active identity`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Alice")
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(emptyList())
        clearInvocations(pubkyService)

        val result = sut.prepareImport()

        assertTrue(result.isSuccess)
        assertEquals("Alice", sut.pendingImportProfile.value?.name)
        assertEquals(sut.profile.value, sut.pendingImportProfile.value)
        verify(pubkyService, never()).resolveContactProfile(any(), any(), any(), anyOrNull())
    }

    @Test
    fun `prepareImport looks up the follows and the own profile on the interactive lane`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("test_secret")
        whenever(pubkyService.importSession("test_secret")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.contactRecords()).thenReturn(emptyList())
        sut.initialize()
        assertNull(sut.profile.value)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        whenever(pubkyService.resolveContactProfile(VALID_SELF_KEY, true, PaykitReadLane.Interactive))
            .thenReturn(createResolution(VALID_SELF_KEY, paykitProfile = createPaykitProfile("Me")))
        stubFollowLookup(VALID_CONTACT_KEY_A, "Alice")

        assertTrue(sut.prepareImport().isSuccess)

        assertEquals("Me", sut.pendingImportProfile.value?.name)
        assertEquals(listOf("Alice"), sut.pendingImportContacts.value.map { it.name })
        verify(pubkyService, never()).resolveContactProfile(any(), any(), eq(PaykitReadLane.Bulk), anyOrNull())
    }

    @Test
    fun `prepareImport discards its results when the identity changes meanwhile`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val followsStarted = CompletableDeferred<Unit>()
        val finishFollows = CompletableDeferred<Unit>()
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).doSuspendableAnswer {
            followsStarted.complete(Unit)
            finishFollows.await()
            listOf(VALID_CONTACT_KEY_A)
        }
        stubFollowLookup(VALID_CONTACT_KEY_A, "Bob")
        val preparation = async { sut.prepareImport() }
        followsStarted.await()

        sut.wipeLocalState()
        finishFollows.complete(Unit)

        assertTrue(preparation.await().isFailure)
        assertNull(sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `a follow lookup times out only after holding a read slot that long and then stays a placeholder`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val sdk = mock<PaykitSdk>()
        delegateProfileReadsTo(PaykitSdkService(mock(), mock(), mock(), settingsStore = mock()) { sdk })
        val firstRound = List(PUBLIC_READ_SLOTS) { "pubkyfirst-follow-$it" }
        val secondRound = List(PUBLIC_READ_SLOTS) { "pubkysecond-follow-$it" }
        val queued = "pubkyqueued-follow"
        val stuck = "pubkystuck-follow"
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(firstRound + secondRound + queued + stuck)
        val firstRoundDone = CompletableDeferred<Unit>()
        val secondRoundDone = CompletableDeferred<Unit>()
        var stuckReadCancelled = false
        whenever(sdk.resolveProfile(any(), any())).doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            when (key) {
                in firstRound -> firstRoundDone.await()
                in secondRound -> secondRoundDone.await()
                stuck -> try {
                    awaitCancellation()
                } finally {
                    stuckReadCancelled = true
                }
            }
            createResolution(key, paykitProfile = createPaykitProfile("Follow $key"))
        }

        val preparation = async { sut.prepareImport() }
        advanceTimeBy(BUSY_READ_TIME)
        firstRoundDone.complete(Unit)
        advanceTimeBy(BUSY_READ_TIME)
        secondRoundDone.complete(Unit)
        advanceTimeBy(PubkyRepo.IMPORT_FOLLOW_LOOKUP_TIMEOUT - 1.milliseconds)
        runCurrent()

        assertFalse(preparation.isCompleted)
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertTrue(preparation.isCompleted)
        assertTrue(preparation.await().isSuccess)
        assertTrue(stuckReadCancelled)
        assertEquals(
            ((firstRound + secondRound + queued).map { "Follow $it" } + PubkyProfile.placeholder(stuck).name)
                .sortedBy { it.lowercase() },
            sut.pendingImportContacts.value.map { it.name },
        )
    }

    @Test
    fun `a follow lookup that timed out gives its read slot to a later read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val sdk = mock<PaykitSdk>()
        delegateProfileReadsTo(PaykitSdkService(mock(), mock(), mock(), settingsStore = mock()) { sdk })
        val stuckFollows = List(MORE_FOLLOWS_THAN_READ_SLOTS) { "pubkystuck-follow-$it" }
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(stuckFollows)
        var startedReads = 0
        var cancelledReads = 0
        whenever(sdk.resolveProfile(any(), any())).doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            if (key == VALID_CONTACT_KEY_A) {
                return@doSuspendableAnswer createResolution(key, paykitProfile = createPaykitProfile("Alice"))
            }
            startedReads++
            try {
                awaitCancellation()
            } finally {
                cancelledReads++
            }
        }

        val preparation = async { sut.prepareImport() }
        val laterRead = async { sut.fetchDisplayProfile(VALID_CONTACT_KEY_A) }
        runCurrent()
        assertEquals(PUBLIC_READ_SLOTS, startedReads)
        assertFalse(laterRead.isCompleted)
        advanceTimeBy(PubkyRepo.IMPORT_FOLLOW_LOOKUP_TIMEOUT)
        runCurrent()

        assertTrue(laterRead.isCompleted)
        assertEquals("Alice", laterRead.await().getOrNull()?.name)
        assertFalse(preparation.isCompleted)
        advanceTimeBy(PubkyRepo.IMPORT_FOLLOW_LOOKUP_TIMEOUT)
        runCurrent()
        assertTrue(preparation.isCompleted)
        assertTrue(preparation.await().isSuccess)
        assertEquals(
            stuckFollows.map { PubkyProfile.placeholder(it).name }.sorted(),
            sut.pendingImportContacts.value.map { it.name }.sorted(),
        )
        assertEquals(stuckFollows.size, startedReads)
        assertEquals(startedReads, cancelledReads)
    }

    @Test
    fun `displayName should return null when no profile and no cache`() = test {
        sut.displayName.test(timeout = 500.milliseconds) {
            assertNull(awaitItem())
        }
    }

    @Test
    fun `displayImageUri should return null when no profile and no cache`() = test {
        sut.displayImageUri.test(timeout = 500.milliseconds) {
            assertNull(awaitItem())
        }
    }

    @Test
    fun `displayName should return cached name when no profile`() = test {
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData(cachedName = "Cached")))
        sut = createSut()

        sut.displayName.test(timeout = 500.milliseconds) {
            assertEquals("Cached", awaitItem())
        }
    }

    @Test
    fun `profile cache records the authenticated identity owner`() = test {
        var cached = PubkyStoreData()
        whenever { pubkyStore.update(any()) }.thenAnswer {
            cached = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(cached)
            Unit
        }

        authenticateForTesting(publicKey = VALID_SELF_KEY)

        assertEquals(VALID_SELF_KEY, cached.ownerPublicKey)
        assertEquals(VALID_SELF_KEY, cached.cachedProfileOwner)
    }

    @Test
    fun `contact profile overrides keep the cached profile owner of the previous identity`() = test {
        var cached = PubkyStoreData()
        whenever { pubkyStore.update(any()) }.thenAnswer {
            cached = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(cached)
            Unit
        }
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A, profileName = "Previous")
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        sut.adoptRingIdentity(ringPubky)

        sut.restoreContactProfileOverrides(emptyMap())

        assertEquals(VALID_SELF_KEY, cached.ownerPublicKey)
        assertEquals(VALID_CONTACT_KEY_A, cached.cachedProfileOwner)
        assertEquals("Previous", cached.cachedName)
    }

    @Test
    fun `cachedProfile exposes the cached profile with its owner`() = test {
        val data = PubkyStoreData(
            cachedProfileOwner = VALID_SELF_KEY,
            cachedName = "Cached",
            cachedImageUri = "pubky://a",
        )
        whenever(pubkyStore.data).thenReturn(flowOf(data))
        sut = createSut()

        sut.cachedProfile.test(timeout = 500.milliseconds) {
            assertEquals(PubkyCachedProfile(VALID_SELF_KEY, "Cached", "pubky://a"), awaitItem())
        }
    }

    @Test
    fun `snapshotSessionBackupState should prefer local seed over session secret`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session_secret")

        val result = sut.snapshotSessionBackupState()

        assertEquals(
            PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed),
            result.getOrNull(),
        )
    }

    @Test
    fun `snapshotSessionBackupState should return null for an adopted ring identity`() = test {
        whenever(keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(true)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session_secret")

        val result = sut.snapshotSessionBackupState()

        assertNull(result.getOrNull())
    }

    @Test
    fun `hasLocalSecretKey is true only for a stored key without a Ring source`() = test {
        whenever(keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(true)
        assertTrue(sut.hasLocalSecretKey())

        whenever(keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(true)
        assertFalse(sut.hasLocalSecretKey())

        whenever(keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(false)
        whenever(keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(false)
        assertFalse(sut.hasLocalSecretKey())
    }

    @Test
    fun `isRingAdoptedIdentity needs a Ring reference to the signed-in pubky`() = test {
        stubAdoptedRingSource()
        assertFalse(sut.isRingAdoptedIdentity(), "Signed out")

        adoptedSource = null
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertFalse(sut.isRingAdoptedIdentity(), "Bitkit-created identity")

        stubAdoptedRingSource()
        assertTrue(sut.isRingAdoptedIdentity(), "Ring reference matches the signed-in pubky")

        adoptedSource = SharedPubkyContract.RING_SOURCE_PREFIX + VALID_CONTACT_KEY_B.removePrefix("pubky")
        assertFalse(sut.isRingAdoptedIdentity(), "Ring reference to another pubky")

        adoptedSource = "to.bitkit.other:" + VALID_SELF_KEY.removePrefix("pubky")
        assertFalse(sut.isRingAdoptedIdentity(), "Reference from another app")

        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name))
            .thenAnswer { throw TestAppError("Keychain unavailable") }
        assertFalse(sut.isRingAdoptedIdentity(), "Keychain failure")
    }

    @Test
    fun `wakeIdentity proves pk only with a key for the signed-in pubky on this device`() = test {
        val bareKey = VALID_SELF_KEY.removePrefix("pubky")
        sut.awaitInitialization()
        assertNull(sut.wakeIdentity().getOrThrow(), "No profile")

        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertNull(sut.wakeIdentity().getOrThrow(), "Session without a local key")

        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("other_secret")
        whenever(pubkyService.publicKeyFromSecret("other_secret")).thenReturn(VALID_CONTACT_KEY_A.removePrefix("pubky"))
        assertNull(sut.wakeIdentity().getOrThrow(), "Key of another identity")

        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(bareKey)
        whenever(pubkyService.signWakeRegistration("local_secret", "message")).thenReturn("local_signature")
        assertEquals("pk:$bareKey", sut.wakeIdentity().getOrThrow(), "Local identity")
        assertEquals("local_signature", sut.signWakeRegistration("pk:$bareKey", "message").getOrThrow())
        assertTrue(sut.signWakeRegistration("pk:other", "message").isFailure, "Identity changed since preparing")
    }

    @Test
    fun `wakeIdentity decides a Ring-adopted identity without Ring, and signing reads its key just in time`() = test {
        val bareKey = VALID_SELF_KEY.removePrefix("pubky")
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        whenever(sharedPubkyClient.ringCredential(bareKey)).thenReturn(Result.success("ring_secret"))
        whenever(pubkyService.signWakeRegistration("ring_secret", "message")).thenReturn("ring_signature")

        assertEquals("pk:$bareKey", sut.wakeIdentity().getOrThrow())
        verify(sharedPubkyClient, never()).ringCredential(any())
        assertEquals("ring_signature", sut.signWakeRegistration("pk:$bareKey", "message").getOrThrow())

        whenever(sharedPubkyClient.ringCredential(bareKey)).thenReturn(Result.failure(TestAppError("Unavailable")))
        assertTrue(sut.signWakeRegistration("pk:$bareKey", "message").isFailure, "A Ring read failure fails signing")
    }

    @Test
    fun `localIdentityPublicKey needs a saved session and a stored key without a Ring source`() = test {
        whenever(keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(true)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        assertNull(sut.localIdentityPublicKey())

        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        assertEquals(VALID_SELF_KEY, sut.localIdentityPublicKey())

        whenever(keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(true)
        assertNull(sut.localIdentityPublicKey())
    }

    @Test
    fun `adoptRingIdentity should reject a mismatching credential without changing the source`() = test {
        val ringPubky = VALID_SELF_KEY.removePrefix("pubky")
        whenever(sharedPubkyClient.ringCredential(ringPubky)).thenReturn(Result.success("ring_secret"))
        whenever(pubkyService.publicKeyFromSecret("ring_secret"))
            .thenReturn(VALID_CONTACT_KEY_A.removePrefix("pubky"))

        val result = sut.adoptRingIdentity(ringPubky)

        assertTrue(result.isFailure)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(keychain, never()) { upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any()) }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.SHARED_PUBKY_SOURCE.name) }
    }

    @Test
    fun `adoptRingIdentity should not sign up when sign in fails for a published identity`() = test {
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenAnswer { throw TestAppError("Relay unavailable") }
        whenever(pubkyService.hasIdentityRecord(ringPubky)).thenReturn(true)

        val result = sut.adoptRingIdentity(ringPubky)

        assertTrue(result.isFailure)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(keychain) { delete(Keychain.Key.SHARED_PUBKY_SOURCE.name) }
    }

    @Test
    fun `a failed Ring adoption keeps a settled stored identity restoration settled`() = test {
        val session = "stale_session"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(pubkyService.importSession(session)).thenAnswer { throw TestAppError("Expired") }
        sut.initialize()
        assertTrue(sut.isIdentityRestorationSettled())
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenAnswer { throw TestAppError("Relay unavailable") }
        whenever(pubkyService.hasIdentityRecord(ringPubky)).thenReturn(true)

        assertTrue(sut.adoptRingIdentity(ringPubky).isFailure)

        assertTrue(sut.isIdentityRestorationSettled())
    }

    @Test
    fun `adoptRingIdentity should not sign up when the identity record check fails`() = test {
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenAnswer { throw TestAppError("Relay unavailable") }
        whenever(pubkyService.hasIdentityRecord(ringPubky)).thenAnswer { throw TestAppError("No responses") }

        val result = sut.adoptRingIdentity(ringPubky)

        assertTrue(result.isFailure)
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(keychain) { delete(Keychain.Key.SHARED_PUBKY_SOURCE.name) }
    }

    @Test
    fun `adoptRingIdentity should sign up a ring identity without a published record`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenAnswer { throw TestAppError("No homeserver") }
        whenever(pubkyService.hasIdentityRecord(ringPubky)).thenReturn(false)
        whenever(pubkyService.signUp("ring_secret", "test-homeserver", "test-code")).thenReturn(Unit)

        val result = sut.adoptRingIdentity(ringPubky)
        httpClient.close()

        assertTrue(result.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signUp("ring_secret", "test-homeserver", "test-code") }
    }

    @Test
    fun `adoptRingIdentity should mark profile setup pending when the pubky has no profile`() = test {
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)

        val result = sut.adoptRingIdentity(ringPubky)

        assertEquals(false, result.getOrNull())
        assertTrue(profileSetupPending.value)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `adoptRingIdentity should clear profile setup pending when the pubky has a profile`() = test {
        profileSetupPending.value = true
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile()))

        val result = sut.adoptRingIdentity(ringPubky)

        assertEquals(true, result.getOrNull())
        assertFalse(profileSetupPending.value)
    }

    @Test
    fun `adoptRingIdentity clears the previous identity while the new profile is unavailable`() = test {
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A, profileName = "Previous")
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)

        val result = sut.adoptRingIdentity(ringPubky)

        assertEquals(false, result.getOrNull())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertNull(sut.profile.value)
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `adoptRingIdentity seeds the handed off profile without resolving it again`() = test {
        var cached = PubkyStoreData()
        whenever(pubkyStore.update(any())).thenAnswer {
            cached = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(cached)
            Unit
        }
        profileSetupPending.value = true
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        val knownProfile = PubkyProfile.forDisplay(ringPubky, name = "Ring Profile", imageUrl = "pubky://avatar")

        val result = sut.adoptRingIdentity(ringPubky) { knownProfile }

        assertEquals(true, result.getOrNull())
        assertEquals(knownProfile.copy(publicKey = VALID_SELF_KEY), sut.profile.value)
        assertFalse(profileSetupPending.value)
        assertEquals(VALID_SELF_KEY, cached.ownerPublicKey)
        assertEquals("Ring Profile", cached.cachedName)
        verify(pubkyService, never()).resolveContactProfile(any(), any(), any(), anyOrNull())
    }

    @Test
    fun `adoptRingIdentity takes a profile handed off for its key once sign-in completes, else resolves it`() = test {
        listOf(
            RingHandoff("handed off", "Ring Profile", remoteName = null, adopted = true, resolves = never()) {
                PubkyProfile.forDisplay(it, name = "Ring Profile", imageUrl = null)
            },
            RingHandoff("none handed off", "Remote", remoteName = "Remote", adopted = true, resolves = times(1)) {
                null
            },
            RingHandoff("another key", null, remoteName = null, adopted = false, resolves = atLeastOnce()) {
                PubkyProfile.forDisplay(VALID_CONTACT_KEY_A, name = "Other", imageUrl = null)
            },
        ).forEachCase({ it.name }) { case ->
            resetForCase()
            val ringPubky = stubRingCredential()
            var signedIn = false
            whenever(pubkyService.signIn("ring_secret")).doSuspendableAnswer { signedIn = true }
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(
                case.remoteName?.let { createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = it)) },
            )
            val handoff = case.handoff(ringPubky)

            val result = sut.adoptRingIdentity(ringPubky) { handoff.takeIf { signedIn } }

            assertEquals(case.adopted, result.getOrNull(), case.name)
            assertEquals(case.profileName, sut.profile.value?.name, case.name)
            assertEquals(!case.adopted, profileSetupPending.value, case.name)
            verify(pubkyService, case.resolves.description(case.name)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        }
    }

    @Test
    fun `adoptRingIdentity revokes a session installed by a failed attempt`() = test {
        val ringPubky = VALID_SELF_KEY.removePrefix("pubky")
        var session: String? = null
        var source: String? = null
        whenever(sharedPubkyClient.ringCredential(ringPubky)).thenReturn(Result.success("ring_secret"))
        whenever(pubkyService.publicKeyFromSecret("ring_secret")).thenReturn(ringPubky)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenAnswer { source }
        whenever(keychain.upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any())).thenAnswer {
            source = it.getArgument(1)
            Unit
        }
        whenever(keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenAnswer {
            source = null
            Unit
        }
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            session = "installed_session"
            throw TestAppError("Cache reset failed")
        }
        whenever(pubkyService.hasIdentityRecord(ringPubky)).thenReturn(true)
        whenever(pubkyService.signOut()).thenAnswer {
            session = null
            Unit
        }

        val result = sut.adoptRingIdentity(ringPubky)

        assertTrue(result.isFailure)
        assertNull(session)
        assertNull(source)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService) { signOut() }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
    }

    @Test
    fun `adoptRingIdentity should not sign up when sign in saved a session before failing`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        val ringPubky = stubRingCredential()
        val reference = SharedPubkyContract.RING_SOURCE_PREFIX + ringPubky
        var session: String? = null
        var sourceAtSignOut: String? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            session = "installed_session"
            throw TestAppError("Activation failed")
        }
        whenever(pubkyService.hasIdentityRecord(ringPubky)).thenReturn(false)
        whenever(pubkyService.signUp("ring_secret", "test-homeserver", "test-code")).thenReturn(Unit)
        whenever(pubkyService.signOut()).thenAnswer {
            sourceAtSignOut = adoptedSource
            session = null
            Unit
        }

        val result = sut.adoptRingIdentity(ringPubky)
        httpClient.close()

        assertTrue(result.isFailure)
        assertNull(session)
        assertNull(adoptedSource)
        assertEquals(reference, sourceAtSignOut)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService) { signOut() }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
    }

    @Test
    fun `wipe completes while adopted identity profile loading remains in flight`() = test {
        sut.awaitInitialization()
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        val profileLoadStarted = CompletableDeferred<Unit>()
        val finishProfileLoad = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            profileLoadStarted.complete(Unit)
            finishProfileLoad.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile())
        }
        clearInvocations(pubkyStore)
        val adoption = async { sut.adoptRingIdentity(ringPubky) }
        profileLoadStarted.await()

        try {
            val wipe = async { sut.wipeLocalState() }
            wipe.await()

            assertFalse(adoption.isCompleted)
            assertNull(sut.publicKey.value)
        } finally {
            finishProfileLoad.complete(Unit)
        }

        assertTrue(adoption.await().isFailure)
        assertNull(sut.profile.value)
        assertTrue(sut.contacts.value.isEmpty())
        verify(pubkyStore).reset()
    }

    @Test
    fun `canceling an adopted identity after sign in signs out and clears the ring reference`() = test {
        sut.awaitInitialization()
        val ringPubky = stubRingCredential()
        val reference = SharedPubkyContract.RING_SOURCE_PREFIX + ringPubky
        var session: String? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            session = "installed_session"
            Unit
        }
        whenever(pubkyService.signOut()).thenAnswer {
            session = null
            adoptedSource = null
            Unit
        }
        val profileLoadStarted = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            profileLoadStarted.complete(Unit)
            awaitCancellation()
        }
        val adoption = async { sut.adoptRingIdentity(ringPubky) }
        profileLoadStarted.await()
        assertEquals(reference, adoptedSource)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)

        adoption.cancelAndJoin()

        assertNull(session)
        assertNull(adoptedSource)
        assertNull(sut.publicKey.value)
        assertNull(sut.profile.value)
        assertFalse(profileSetupPending.value)
        verifyBlocking(pubkyService) { signOut() }
    }

    @Test
    fun `canceling an adopted identity clears the session even when the revocation fails`() = test {
        sut.awaitInitialization()
        val ringPubky = stubRingCredential()
        var session: String? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(keychain.delete(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer {
            session = null
            Unit
        }
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            session = "installed_session"
            Unit
        }
        whenever(pubkyService.signOut()).thenAnswer { throw TestAppError("Offline") }
        whenever(pubkyService.forgetSessionAccess()).thenAnswer {
            session = null
            adoptedSource = null
            Unit
        }
        val profileLoadStarted = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            profileLoadStarted.complete(Unit)
            awaitCancellation()
        }
        val adoption = async { sut.adoptRingIdentity(ringPubky) }
        profileLoadStarted.await()

        adoption.cancelAndJoin()

        assertNull(session)
        assertNull(adoptedSource)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService) { forgetSessionAccess() }
    }

    @Test
    fun `canceling an older pick keeps a newer pick of the same pubky`() = test {
        sut.awaitInitialization()
        val ringPubky = stubRingCredential()
        val reference = SharedPubkyContract.RING_SOURCE_PREFIX + ringPubky
        var session: String? = null
        var signIns = 0
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            session = "session_${++signIns}"
            Unit
        }
        whenever(pubkyService.signOut()).thenAnswer {
            session = null
            adoptedSource = null
            Unit
        }
        val firstProfileLoadStarted = CompletableDeferred<Unit>()
        var profileLoads = 0
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            if (++profileLoads == 1) {
                firstProfileLoadStarted.complete(Unit)
                awaitCancellation()
            }
            createSnapshot(VALID_SELF_KEY, createPubkyProfile())
        }
        val firstPick = async { sut.adoptRingIdentity(ringPubky) }
        firstProfileLoadStarted.await()
        val secondPick = async { sut.adoptRingIdentity(ringPubky) }
        assertEquals(1, signIns)

        firstPick.cancelAndJoin()

        assertTrue(secondPick.await().isSuccess)
        assertEquals(2, signIns)
        assertEquals("session_2", session)
        assertEquals(reference, adoptedSource)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signOut() }
    }

    @Test
    fun `canceling a pick after a failed pick of another pubky signs out the installed session`() = test {
        sut.awaitInitialization()
        val ringPubky = stubRingCredential()
        val otherPubky = VALID_CONTACT_KEY_A.removePrefix("pubky")
        whenever(sharedPubkyClient.ringCredential(otherPubky)).thenReturn(Result.failure(TestAppError("Denied")))
        var session: String? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            session = "installed_session"
            Unit
        }
        whenever(pubkyService.signOut()).thenAnswer {
            session = null
            adoptedSource = null
            Unit
        }
        val profileLoadStarted = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            profileLoadStarted.complete(Unit)
            awaitCancellation()
        }
        val firstPick = async { sut.adoptRingIdentity(ringPubky) }
        profileLoadStarted.await()
        val secondPick = async { sut.adoptRingIdentity(otherPubky) }

        firstPick.cancelAndJoin()

        assertTrue(secondPick.await().isFailure)
        assertNull(session)
        assertNull(adoptedSource)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService) { signOut() }
    }

    @Test
    fun `canceling a pick while another pubky fails to sign in leaves no session or ring reference`() = test {
        sut.awaitInitialization()
        val ringPubky = stubRingCredential()
        val otherPubky = VALID_CONTACT_KEY_A.removePrefix("pubky")
        whenever(sharedPubkyClient.ringCredential(otherPubky)).thenReturn(Result.success("other_secret"))
        whenever(pubkyService.publicKeyFromSecret("other_secret")).thenReturn(otherPubky)
        whenever(pubkyService.signIn("other_secret")).thenAnswer { throw TestAppError("Relay unavailable") }
        whenever(pubkyService.hasIdentityRecord(otherPubky)).thenReturn(true)
        var session: String? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            session = "installed_session"
            Unit
        }
        whenever(pubkyService.signOut()).thenAnswer {
            session = null
            Unit
        }
        val profileLoadStarted = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            profileLoadStarted.complete(Unit)
            awaitCancellation()
        }
        val firstPick = async { sut.adoptRingIdentity(ringPubky) }
        profileLoadStarted.await()
        val secondPick = async { sut.adoptRingIdentity(otherPubky) }

        firstPick.cancelAndJoin()

        assertTrue(secondPick.await().isFailure)
        assertNull(session)
        assertNull(adoptedSource)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService) { signOut() }
    }

    @Test
    fun `adopted identity loads after previous identity loads finish`() = test {
        val oldPublicKey = VALID_SELF_KEY
        val newPublicKey = VALID_CONTACT_KEY_A
        authenticateForTesting(publicKey = oldPublicKey)
        val profileLoadStarted = CompletableDeferred<Unit>()
        val contactsLoadStarted = CompletableDeferred<Unit>()
        val finishOldProfileLoad = CompletableDeferred<Unit>()
        val finishOldContactsLoad = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(oldPublicKey)).doSuspendableAnswer {
            profileLoadStarted.complete(Unit)
            finishOldProfileLoad.await()
            createSnapshot(oldPublicKey, createPubkyProfile(name = "Old Profile"))
        }
        whenever(pubkyService.contactRecords()).doSuspendableAnswer {
            if (sut.publicKey.value == oldPublicKey) {
                contactsLoadStarted.complete(Unit)
                finishOldContactsLoad.await()
                emptyList()
            } else {
                listOf(createContactRecord(VALID_CONTACT_KEY_B, profile = createPaykitProfile("New Contact")))
            }
        }
        val oldProfileLoad = async { sut.loadProfile() }
        val oldContactsLoad = async { sut.loadContacts() }
        profileLoadStarted.await()
        contactsLoadStarted.await()

        sut.wipeLocalState()
        val ringPubky = newPublicKey.removePrefix("pubky")
        whenever(sharedPubkyClient.ringCredential(ringPubky)).thenReturn(Result.success("new_ring_secret"))
        whenever(pubkyService.publicKeyFromSecret("new_ring_secret")).thenReturn(ringPubky)
        whenever(pubkyService.signIn("new_ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(newPublicKey))
            .thenReturn(createSnapshot(newPublicKey, createPubkyProfile(name = "New Profile")))
        val adoption = async { sut.adoptRingIdentity(ringPubky) }

        assertFalse(adoption.isCompleted)
        finishOldProfileLoad.complete(Unit)
        finishOldContactsLoad.complete(Unit)
        oldProfileLoad.await()
        oldContactsLoad.await()
        assertTrue(adoption.await().isSuccess)

        assertEquals(newPublicKey, sut.publicKey.value)
        assertEquals("New Profile", sut.profile.value?.name)
        assertEquals(listOf("New Contact"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `initialize should clear an adopted identity that is gone from pubky ring`() = test {
        stubAdoptedRingSource()
        whenever(sharedPubkyClient.listRingIdentities())
            .thenReturn(Result.success(persistentListOf(VALID_CONTACT_KEY_A.removePrefix("pubky"))))

        sut.initialize()

        assertTrue(sut.adoptedSourceLost.value)
        verifyBlocking(pubkyService) { clearSessionAccess() }
    }

    @Test
    fun `initialize should keep an adopted identity when the ring listing fails`() = test {
        stubAdoptedRingSource()
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.failure(TestAppError("Unavailable")))

        sut.initialize()

        assertFalse(sut.adoptedSourceLost.value)
        verifyBlocking(pubkyService, never()) { clearSessionAccess() }
    }

    @Test
    fun `checkAdoptedSource should clear an adopted identity removed from pubky ring after startup`() = test {
        stubAdoptedRingSource()
        whenever(sharedPubkyClient.listRingIdentities())
            .thenReturn(Result.success(persistentListOf(VALID_CONTACT_KEY_A.removePrefix("pubky"))))

        val result = sut.checkAdoptedSource()

        assertTrue(result.isSuccess)
        assertTrue(sut.adoptedSourceLost.value)
        verifyBlocking(pubkyService) { clearSessionAccess() }
    }

    @Test
    fun `stale adopted source check does not clear a newly adopted identity`() = test {
        sut.awaitInitialization()
        val oldReference = SharedPubkyContract.RING_SOURCE_PREFIX + VALID_CONTACT_KEY_B.removePrefix("pubky")
        var source: String? = oldReference
        whenever(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenAnswer { source }
        whenever(keychain.upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any())).thenAnswer {
            source = it.getArgument(1)
            Unit
        }
        whenever(keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenAnswer {
            source = null
            Unit
        }
        val listingStarted = CompletableDeferred<Unit>()
        val finishListing = CompletableDeferred<Unit>()
        whenever(sharedPubkyClient.listRingIdentities()).doSuspendableAnswer {
            listingStarted.complete(Unit)
            finishListing.await()
            Result.success(persistentListOf())
        }
        val sourceCheck = async { sut.checkAdoptedSource() }
        listingStarted.await()

        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile()))
        val adoption = sut.adoptRingIdentity(ringPubky)
        finishListing.complete(Unit)
        sourceCheck.await()

        assertTrue(adoption.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertFalse(sut.adoptedSourceLost.value)
        verifyBlocking(pubkyService, never()) { clearSessionAccess() }
    }

    @Test
    fun `checkAdoptedSource should skip while initialization is running`() = test {
        val imported = CompletableDeferred<String>()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).doSuspendableAnswer { imported.await() }
        stubAdoptedRingSource()
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf()))
        val repo = createSut()

        repo.checkAdoptedSource()

        assertFalse(repo.adoptedSourceLost.value)
        verifyBlocking(pubkyService, never()) { clearSessionAccess() }
    }

    @Test
    fun `snapshotSessionBackupState should return null when no pubky credentials exist`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)

        val result = sut.snapshotSessionBackupState()

        assertNull(result.getOrNull())
    }

    @Test
    fun `scheduled restore activation returns while authentication is held and coalesces duplicates`() = test {
        sut.awaitInitialization()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        val release = CompletableDeferred<String>()
        whenever(pubkyService.importSession("restored_session")).doSuspendableAnswer { release.await() }
        clearInvocations(pubkyService)
        try {
            repeat(3) { sut.scheduleInitializationAfterRestore() }
            runCurrent()
            assertNull(sut.publicKey.value)
            assertFalse(sut.isAuthenticated.value)
            verify(pubkyService).importSession("restored_session")
        } finally {
            release.complete(VALID_SELF_KEY)
        }
        advanceUntilIdle()
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verify(pubkyService).importSession("restored_session")
    }

    @Test
    fun `scheduled metadata refresh preserves an identity already activated by restore`() = test {
        sut.awaitInitialization()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever(pubkyService.importSession("restored_session")).thenReturn(VALID_SELF_KEY)
        assertTrue(sut.restoreSessionIfNeeded())
        val originalSignIn = assertNotNull(sut.currentSignIn())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        clearInvocations(pubkyService)
        whenever(pubkyService.importSession("restored_session")).doSuspendableAnswer {
            throw PaykitException.Transport("transport_error", "controlled unavailable re-import")
        }
        val refreshed = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            refreshed.complete(Unit)
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Refreshed"))
        }
        sut.scheduleInitializationAfterRestore()
        yield()
        advanceUntilIdle()
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.isCurrent(originalSignIn))
        assertFalse(sut.sessionRestorationFailed.value)
        verify(pubkyService, never()).importSession(any())
        withTimeout(1.seconds) { refreshed.await() }
        verify(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
    }

    @Test
    fun `wipe drains a scheduled profile refresh without restoring its identity`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val credentials = mutableMapOf(
            Keychain.Key.PAYKIT_SESSION.name to "saved_session",
            Keychain.Key.PUBKY_SECRET_KEY.name to "local_secret",
        )
        whenever(keychain.loadString(any())).thenAnswer { credentials[it.getArgument<String>(0)] }
        whenever(keychain.delete(any())).thenAnswer {
            credentials.remove(it.getArgument<String>(0))
            Unit
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(paykitRecord(createPaykitProfile("Old")))
        val retryPublished = CompletableDeferred<Unit>()
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PaykitException.Identity("identity_error", "Missing capabilities") }
            .thenAnswer {
                retryPublished.complete(Unit)
                createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Old"))
            }
        var refreshed = false
        whenever(pubkyService.signIn("local_secret")).thenAnswer {
            refreshed = true
            Unit
        }
        val refreshStarted = CompletableDeferred<Unit>()
        val finishRefresh = CompletableDeferred<Unit>()
        whenever(pubkyService.publicKeyFromSecret("local_secret")).doSuspendableAnswer {
            if (refreshed) {
                refreshStarted.complete(Unit)
                finishRefresh.await()
            }
            VALID_SELF_KEY
        }

        sut.scheduleInitializationAfterRestore()
        refreshStarted.await()
        val wipe = async { sut.wipeLocalState() }
        runCurrent()
        finishRefresh.complete(Unit)
        retryPublished.await()
        wipe.await()
        advanceUntilIdle()

        assertNull(sut.publicKey.value)
        assertFalse(sut.hasIdentity())
        assertTrue(credentials.isEmpty())
        assertEquals(PubkyStoreData(), store.data)
    }

    @Test
    fun `reconnect skips expected missing profile until local setup completes`() = test {
        sut.awaitInitialization()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever(pubkyService.importSession("restored_session")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            throw PaykitException.Transport("transport_error", "offline")
        }
        assertTrue(sut.restoreSessionIfNeeded())
        val originalSignIn = assertNotNull(sut.currentSignIn())
        profileSetupPending.value = true
        clearInvocations(pubkyService)

        repeat(3) {
            assertFalse(sut.restoreSessionIfNeeded())
            yield()
            advanceUntilIdle()
        }

        assertTrue(sut.isCurrent(originalSignIn))
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        verify(pubkyService, never()).importSession(any())
        profileSetupPending.value = false
        doSuspendableAnswer {
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Completed"))
        }.whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        assertFalse(sut.restoreSessionIfNeeded())
        yield()
        advanceUntilIdle()
        assertEquals("Completed", sut.profile.value?.name)
        verify(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
    }

    @Test
    fun `active identity retries its missing profile on reconnect without delaying wallet maintenance`() = test {
        sut.awaitInitialization()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever(pubkyService.importSession("restored_session")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            throw PaykitException.Transport("transport_error", "offline")
        }
        assertTrue(sut.restoreSessionIfNeeded())
        val originalSignIn = assertNotNull(sut.currentSignIn())
        assertNull(sut.profile.value)

        val response = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            response.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Restored"))
        }.whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        clearInvocations(pubkyService)
        try {
            repeat(3) { assertFalse(sut.restoreSessionIfNeeded()) }
            yield()
            runCurrent()
            assertTrue(sut.isCurrent(originalSignIn))
            verify(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
            assertTrue(sut.isLoadingProfile.value)
            verify(pubkyService, never()).importSession(any())
        } finally {
            response.complete(Unit)
        }
        yield()
        advanceUntilIdle()
        assertEquals("Restored", sut.profile.value?.name)
        assertFalse(sut.restoreSessionIfNeeded())
        advanceUntilIdle()
        verify(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
    }

    @Test
    fun `reconnect profile result cannot restore an ended identity`() = test {
        sut.awaitInitialization()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever(pubkyService.importSession("restored_session")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            throw PaykitException.Transport("transport_error", "offline")
        }
        assertTrue(sut.restoreSessionIfNeeded())
        val response = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            response.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Old"))
        }.whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)

        try {
            assertFalse(sut.restoreSessionIfNeeded())
            yield()
            runCurrent()
            verify(pubkyService, times(3)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
            assertTrue(sut.isLoadingProfile.value)
            sut.restoreSessionBackupState(null).getOrThrow()
            assertNull(sut.currentSignIn())
        } finally {
            response.complete(Unit)
        }
        yield()
        advanceUntilIdle()
        assertNull(sut.profile.value)
    }

    @Test
    fun `new restored identity proceeds while old scheduled profile loading is held`() = test {
        sut.awaitInitialization()
        var session: String? = "first_session"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(keychain.delete(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session = null }
        whenever(pubkyService.importSession("first_session")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.importSession("second_session")).thenReturn(VALID_CONTACT_KEY_B)
        val releaseFirst = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            releaseFirst.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Obsolete"))
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)).doSuspendableAnswer {
            releaseSecond.await()
            createSnapshot(VALID_CONTACT_KEY_B, createPubkyProfile(name = "Current"))
        }
        try {
            sut.scheduleInitializationAfterRestore()
            runCurrent()
            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
            sut.restoreSessionBackupState(null).getOrThrow()
            assertNull(sut.publicKey.value)
            session = "second_session"
            sut.scheduleInitializationAfterRestore()
            runCurrent()
            assertEquals(VALID_CONTACT_KEY_B, sut.publicKey.value)
            releaseFirst.complete(Unit)
            runCurrent()
            sut.scheduleInitializationAfterRestore()
            runCurrent()
            verify(pubkyService).importSession("second_session")
        } finally {
            releaseFirst.complete(Unit)
            releaseSecond.complete(Unit)
        }
        advanceUntilIdle()
        assertEquals(VALID_CONTACT_KEY_B, sut.publicKey.value)
        assertEquals("Current", sut.profile.value?.name)
    }

    @Test
    fun `backup identity includes persisted and adopted credentials and fails on unreadable storage`() = test {
        sut.awaitInitialization()
        assertFalse(sut.hasIdentityForBackup())
        val identityKeys = listOf(
            Keychain.Key.PAYKIT_SESSION,
            Keychain.Key.PUBKY_SECRET_KEY,
            Keychain.Key.SHARED_PUBKY_SOURCE,
        )
        for (key in identityKeys) {
            whenever(keychain.loadString(key.name)).thenReturn("stored")
            assertTrue(sut.hasIdentityForBackup())
            whenever(keychain.loadString(key.name)).thenReturn(null)
        }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { throw TestAppError("unreadable") }
        assertTrue(runSuspendCatching { sut.hasIdentityForBackup() }.isFailure)
    }

    @Test
    fun `awaitInitialization shares startup and preserves it when a waiter is cancelled`() = test {
        val imported = CompletableDeferred<String>()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).doSuspendableAnswer { imported.await() }
        clearInvocations(pubkyService)
        val repo = createSut()
        val cancelledWaiter = async { repo.awaitInitialization() }
        val waiter = async { repo.awaitInitialization() }

        assertFalse(waiter.isCompleted)
        assertNull(repo.publicKey.value)
        cancelledWaiter.cancelAndJoin()
        imported.complete(VALID_SELF_KEY)
        waiter.await()

        assertEquals(VALID_SELF_KEY, repo.publicKey.value)
        verify(pubkyService, never()).initialize()
        verify(pubkyService).initializeAndImportSession("saved_session")
        verify(pubkyService).importSession("saved_session")
    }

    @Test
    fun `awaitInitialization completes before startup profile loading`() = test {
        val profileLoad = CompletableDeferred<Unit>()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            profileLoad.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile())
        }
        val repo = createSut()
        val waiter = async { repo.awaitInitialization() }

        try {
            assertTrue(waiter.isCompleted)
            assertEquals(VALID_SELF_KEY, repo.publicKey.value)
        } finally {
            profileLoad.complete(Unit)
        }
        waiter.await()
    }

    @Test
    fun `awaitInitialization completes without identity after startup failure`() = test {
        whenever(pubkyService.initialize()).thenAnswer { throw TestAppError("Startup failed") }
        val repo = createSut()

        repo.awaitInitialization()

        assertNull(repo.publicKey.value)
        assertFalse(repo.sessionRestorationFailed.value)
        verify(pubkyService, never()).importSession(any())
    }

    @Test
    fun `initialize should flag session restoration failure when service startup fails with identity error`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        doSuspendableAnswer {
            throw AppError(PaykitException.Identity("identity_error", "Missing capabilities"))
        }.whenever(pubkyService).initializeAndImportSession("saved_session")
        val repo = createSut()

        repo.awaitInitialization()

        assertTrue(repo.sessionRestorationFailed.value)
        assertFalse(repo.isAuthenticated.value)
        verify(pubkyService, never()).importSession(any())
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
    }

    @Test
    fun `initialize should not flag session restoration failure when service startup fails with non-identity error`() =
        test {
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
            doSuspendableAnswer {
                throw AppError(PaykitException.Storage("storage_error", "Corrupted state"))
            }.whenever(pubkyService).initializeAndImportSession("saved_session")
            val repo = createSut()

            repo.awaitInitialization()

            assertFalse(repo.sessionRestorationFailed.value)
            verify(pubkyService, never()).importSession(any())
        }

    @Test
    fun `initialize should flag an update when the saved session hits newer paykit state`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("secret_key")
        whenever(pubkyService.importSession("saved_session")).thenAnswer {
            throw AppError(PaykitException.Storage("storage_error", "unsupported SDK state blob version 6, expected 4"))
        }
        val repo = createSut()

        repo.awaitInitialization()

        assertTrue(repo.sessionRestorationNeedsUpdate.value)
        assertFalse(repo.sessionRestorationFailed.value)
        assertFalse(repo.isAuthenticated.value)
        verify(pubkyService, never()).signIn(any())
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
    }

    @Test
    fun `later restores of the same identity keep the update reason without repeating the prompt`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenAnswer {
            throw AppError(PaykitException.Storage("storage_error", "unsupported SDK state blob version 6, expected 4"))
        }
        val repo = createSut()
        repo.awaitInitialization()
        assertTrue(repo.sessionRestorationNeedsUpdate.value)
        repo.clearSessionRestorationNeedsUpdate()

        repo.restoreSessionIfNeeded()

        verify(pubkyService, times(2)).importSession("saved_session")
        assertFalse(repo.sessionRestorationNeedsUpdate.value)
        assertTrue(repo.restorationNeedsUpdate.value)
        assertFalse(repo.sessionRestorationFailed.value)
    }

    @Test
    fun `initialize should not flag session restoration failure on identity error without saved session`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        whenever(pubkyService.initialize()).thenAnswer {
            throw AppError(PaykitException.Identity("identity_error", "Missing capabilities"))
        }
        val repo = createSut()

        repo.awaitInitialization()

        assertFalse(repo.sessionRestorationFailed.value)
        assertFalse(repo.isAuthenticated.value)
        verify(pubkyService, never()).importSession(any())
    }

    @Test
    fun `initialize should restore saved session with prefixed public key`() = test {
        val session = "saved_session"
        val unprefixedPublicKey = VALID_SELF_KEY.removePrefix("pubky")
        val pubkyProfile = createPubkyProfile(name = "Restored User")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(pubkyService.importSession(session)).thenReturn(unprefixedPublicKey)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, pubkyProfile))

        sut.initialize()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `initialize preserves saved session on temporary failures`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        val failures = listOf(
            PaykitException.ConcurrentUpdate("concurrent_update", "Locked"),
            PaykitException.SharedStateBusy("shared_state_busy", "Pending write"),
            PaykitException.Transport("transport_error", "Offline"),
        )
        var currentFailure: PaykitException? = null
        whenever(pubkyService.importSession("saved_session")).thenAnswer {
            currentFailure?.let { throw AppError(it) }
            VALID_SELF_KEY
        }
        for (failure in failures) {
            currentFailure = failure
            sut = createSut()
            sut.awaitInitialization()
            assertFalse(sut.isAuthenticated.value)
            assertFalse(sut.sessionRestorationFailed.value)
            verify(pubkyService, never()).signIn(any())
            verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
        }
        verify(pubkyService, times(failures.size)).importSession("saved_session")

        currentFailure = null
        assertTrue(sut.restoreSessionIfNeeded())
        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `saved profile load waits for initial restoration without a duplicate public read`() = test {
        sut.awaitInitialization()
        val restore = stubSavedSessionRestore()
        val importGate = CompletableDeferred<Unit>()
        restore.answer = {
            importGate.await()
            VALID_SELF_KEY
        }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("saved-secret")
        whenever(pubkyService.publicKeyFromSecret("saved-secret")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Alice")))
        sut = createSut()

        val load = launch { sut.loadProfile() }
        runCurrent()
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        importGate.complete(Unit)
        load.join()
        advanceUntilIdle()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertEquals("Alice", sut.profile.value?.name)
        assertNull(sut.readOnlyProfile.value)
        verify(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
    }

    @Test
    fun `public profile remains readable while private session restore is deferred`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("saved-secret")
        whenever(pubkyService.publicKeyFromSecret("saved-secret")).thenReturn(VALID_SELF_KEY)
        val response = CompletableDeferred<Unit>()
        var profileUnavailable = false
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            response.await()
            if (profileUnavailable) throw AppError("Profile temporarily unavailable")
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Alice"))
        }
        sut.initialize()

        val load = launch { sut.loadProfile() }
        runCurrent()
        assertFalse(sut.restoreSessionIfNeeded())
        response.complete(Unit)
        load.join()

        assertEquals("Alice", sut.readOnlyProfile.value?.name)
        assertEquals(VALID_SELF_KEY, sut.readOnlyProfile.value?.publicKey)
        assertNull(sut.publicKey.value)
        assertNull(sut.profile.value)
        assertFalse(sut.isAuthenticated.value)
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)

        restore.answer = { VALID_SELF_KEY }
        profileUnavailable = true
        assertTrue(sut.restoreSessionIfNeeded())
        assertNull(sut.profile.value)
        assertEquals("Alice", sut.readOnlyProfile.value?.name)
        assertTrue(sut.isAuthenticated.value)

        profileUnavailable = false
        sut.loadProfile()
        assertEquals("Alice", sut.profile.value?.name)
        assertNull(sut.readOnlyProfile.value)
        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `saved public profile uses the adopted Ring credential without authenticating`() = test {
        val owner = stubRingCredential()
        adoptedSource = "${SharedPubkyContract.RING_SOURCE_PREFIX}$owner"
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Alice")))

        sut.loadProfile()

        assertEquals(VALID_SELF_KEY, sut.readOnlyProfile.value?.publicKey)
        assertFalse(sut.isAuthenticated.value)
        assertNull(sut.profile.value)
        verify(pubkyService, never()).signIn(any())
    }

    @Test
    fun `saved public profile ignores a late response after forgetting the identity`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("saved-secret")
        whenever(pubkyService.publicKeyFromSecret("saved-secret")).thenReturn(VALID_SELF_KEY)
        val response = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            response.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Alice"))
        }
        sut.initialize()
        val load = launch { sut.loadProfile() }
        runCurrent()

        assertTrue(sut.forgetUnrestoredIdentity().getOrThrow())
        response.complete(Unit)
        load.join()

        assertNull(sut.readOnlyProfile.value)
        assertNull(sut.publicKey.value)
        assertNull(sut.profile.value)
    }

    @Test
    fun `saved public profile requires the saved credential rather than cached metadata`() = test {
        whenever(pubkyStore.data).thenReturn(
            flowOf(
                PubkyStoreData(
                    cachedProfileOwner = VALID_SELF_KEY,
                    cachedName = "Alice",
                )
            )
        )
        sut = createSut()
        sut.awaitInitialization()
        clearInvocations(pubkyService)

        sut.loadProfile()

        assertNull(sut.readOnlyProfile.value)
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
    }

    @Test
    fun `temporary initial import result does not report an expired session`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.initializeAndImportSession("saved_session")).thenReturn(
            Result.failure(AppError(PaykitException.ConcurrentUpdate("concurrent_update", "Locked"))),
        )
        val repo = createSut()

        repo.awaitInitialization()

        assertFalse(repo.sessionRestorationFailed.value)
        assertFalse(repo.isAuthenticated.value)
        verify(pubkyService, never()).signIn(any())
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
    }

    @Test
    fun `saved identity guard survives deferred restoration but rejects explicit replacement or removal`() = test {
        for (action in listOf("restore", "wipe", "sign out", "backup", "adopt")) {
            resetForCase()
            val restore = stubSavedSessionRestore()
            restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
            val ownsIdentity = assertNotNull(sut.savedIdentityGuard())
            sut.initialize()
            assertTrue(ownsIdentity(), action)
            assertFalse(sut.restoreSessionIfNeeded())
            assertTrue(ownsIdentity(), action)
            restore.answer = { VALID_SELF_KEY }
            when (action) {
                "restore" -> assertTrue(sut.restoreSessionIfNeeded())
                "wipe" -> sut.wipeLocalState()
                "sign out" -> sut.signOut().getOrThrow()
                "backup" -> sut.restoreSessionBackupState(null).getOrThrow()
                "adopt" -> {
                    whenever(sharedPubkyClient.ringCredential(VALID_SELF_KEY)).thenReturn(Result.success("same-secret"))
                    whenever(pubkyService.publicKeyFromSecret("same-secret")).thenReturn(VALID_SELF_KEY)
                    whenever(pubkyService.signIn("same-secret")).thenAnswer { throw TestAppError("Offline") }
                    assertTrue(sut.adoptRingIdentity(VALID_SELF_KEY).isFailure)
                }
            }
            assertEquals(action == "restore", ownsIdentity(), action)
        }
    }

    @Test
    fun `saved identity guard rejects missing and unreadable credentials`() = test {
        assertNull(sut.savedIdentityGuard())
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { throw TestAppError("Unavailable") }
        assertNull(sut.savedIdentityGuard())
    }

    @Test
    fun `deferred restoration recovers without another foreground caller`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        sut.initialize()
        clearInvocations(pubkyService, keychain)

        val retry = launch { sut.retryDeferredSessionRestoration() }
        restore.answer = { VALID_SELF_KEY }
        advanceTimeBy(5.seconds)
        runCurrent()
        retry.join()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertFalse(sut.sessionRestorationFailed.value)
        verify(pubkyService).importSession("saved_session")
        verify(pubkyService).contactRecords()
        verify(keychain, never()).delete(any())
    }

    @Test
    fun `deferred restoration bounds repeated failures and permits a later caller`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        sut.initialize()
        clearInvocations(pubkyService)

        sut.retryDeferredSessionRestoration()

        verify(pubkyService, times(8)).importSession("saved_session")
        assertNull(sut.publicKey.value)
        assertFalse(sut.sessionRestorationFailed.value)
        restore.answer = { VALID_SELF_KEY }
        assertTrue(sut.restoreSessionIfNeeded())
    }

    @Test
    fun `deferred restoration asks for an update when it finds newer paykit state`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        sut.initialize()
        restore.answer = {
            throw PaykitException.Storage("storage_error", "unsupported SDK state blob version 6, expected 4")
        }

        sut.retryDeferredSessionRestoration()

        assertTrue(sut.sessionRestorationNeedsUpdate.value)
        assertFalse(sut.sessionRestorationFailed.value)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `deferred restoration shares in-flight work with foreground callers`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        sut.initialize()
        val finishRestore = CompletableDeferred<Unit>()
        restore.answer = {
            finishRestore.await()
            VALID_SELF_KEY
        }
        clearInvocations(pubkyService)

        val retry = launch { sut.retryDeferredSessionRestoration() }
        advanceTimeBy(5.seconds)
        runCurrent()
        val duplicate = launch { sut.retryDeferredSessionRestoration() }
        val foreground = async { sut.awaitIdentityReady() }
        assertFalse(foreground.isCompleted)
        finishRestore.complete(Unit)

        assertEquals(PubkyIdentityReadiness.Ready, foreground.await())
        retry.join()
        duplicate.join()
        verify(pubkyService).importSession("saved_session")
        verify(pubkyService).contactRecords()
    }

    @Test
    fun `deferred restoration stops when the identity is removed or replaced`() = test {
        listOf("wipe", "sign out", "replace").forEachCase({ it }) { action ->
            resetForCase()
            val restore = stubSavedSessionRestore()
            restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
            sut.initialize()
            val retry = launch { sut.retryDeferredSessionRestoration() }

            when (action) {
                "wipe" -> sut.wipeLocalState()
                "sign out" -> sut.signOut().getOrThrow()
                "replace" -> authenticateForTesting(VALID_CONTACT_KEY_A, "other_session")
            }
            clearInvocations(pubkyService)
            advanceUntilIdle()
            retry.join()

            verify(pubkyService, never()).importSession(any())
            assertEquals(VALID_CONTACT_KEY_A.takeIf { action == "replace" }, sut.publicKey.value)
        }
    }

    @Test
    fun `deferred restoration stops on permanent failure and preserves credentials`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        sut.initialize()
        restore.answer = { throw TestAppError("Revoked") }
        clearInvocations(pubkyService, keychain)

        sut.retryDeferredSessionRestoration()

        verify(pubkyService).importSession("saved_session")
        verify(keychain, never()).delete(any())
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `cancelling deferred restoration cancels admission but lets active SDK work finish`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PaykitException.SharedStateBusy("shared_state_busy", "Locked") }
        sut.initialize()
        val finishRestore = CompletableDeferred<Unit>()
        var completedSdkWork = false
        restore.answer = {
            withContext(NonCancellable) {
                finishRestore.await()
                completedSdkWork = true
            }
            VALID_SELF_KEY
        }
        clearInvocations(pubkyService)

        val active = launch { sut.retryDeferredSessionRestoration() }
        advanceTimeBy(5.seconds)
        runCurrent()
        val queued = launch { sut.retryDeferredSessionRestoration() }
        queued.cancelAndJoin()
        active.cancel()
        assertFalse(active.isCompleted)
        finishRestore.complete(Unit)
        active.join()

        assertTrue(completedSdkWork)
        advanceUntilIdle()
        verify(pubkyService).importSession("saved_session")
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
    }

    @Test
    fun `initialize completes failed contact observation without marking a successful load`() = test {
        val session = "saved_session"
        val unprefixedPublicKey = VALID_SELF_KEY.removePrefix("pubky")
        val pubkyProfile = createPubkyProfile(name = "Restored User")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(pubkyService.importSession(session)).thenReturn(unprefixedPublicKey)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, pubkyProfile))
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).thenAnswer { throw TestAppError("Offline") }

        sut.initialize()

        assertEquals(1L, sut.contactsLoadCompletionVersion.value)
        assertEquals(0L, sut.contactsLoadVersion.value)
        assertTrue(sut.contacts.value.isEmpty())
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `initialize should restore session from local secret key when saved session is missing`() = test {
        val secretKey = "local_secret"
        val publicKey = VALID_SELF_KEY.removePrefix("pubky")
        val pubkyProfile = createPubkyProfile(name = "Recovered User")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.signIn(secretKey)).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(publicKey)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, pubkyProfile))

        sut.initialize()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `initialize should keep saved session when re-sign-in is unavailable`() = test {
        val session = "stale_session"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(pubkyService.importSession(session)).thenAnswer { throw TestAppError("Expired") }

        sut.initialize()

        assertTrue(sut.sessionRestorationFailed.value)
        assertFalse(sut.isAuthenticated.value)
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
    }

    @Test
    fun `initialize should re-sign in an adopted identity with the ring credential`() = test {
        val session = "stale_session"
        stubAdoptedRingSource()
        val ringPubky = stubRingCredential()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(pubkyService.importSession(session)).thenAnswer { throw TestAppError("Expired") }
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(ringPubky)))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Ring User")))

        sut = createSut()
        sut.awaitInitialization()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertFalse(sut.sessionRestorationFailed.value)
        verifyBlocking(pubkyService) { signIn("ring_secret") }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
    }

    @Test
    fun `initialize should keep an adopted session when the ring credential is unavailable`() = test {
        val session = "stale_session"
        stubAdoptedRingSource()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(pubkyService.importSession(session)).thenAnswer { throw TestAppError("Expired") }
        whenever(sharedPubkyClient.ringCredential(VALID_SELF_KEY.removePrefix("pubky")))
            .thenReturn(Result.failure(TestAppError("Unavailable")))
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.failure(TestAppError("Unavailable")))

        sut.initialize()

        assertTrue(sut.sessionRestorationFailed.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain, never()) { delete(Keychain.Key.SHARED_PUBKY_SOURCE.name) }
    }

    @Test
    fun `restoration exposes progress and keeps saved identity available on failure`() = test {
        sut.awaitInitialization()
        val finishRestore = CompletableDeferred<Unit>()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).doSuspendableAnswer {
            finishRestore.await()
            throw TestAppError("Offline")
        }

        val retry = async { sut.restoreSessionIfNeeded() }
        assertTrue(sut.isRestoringSession.value)
        assertEquals(true, sut.identityExists.value)
        assertNull(sut.publicKey.value)
        finishRestore.complete(Unit)
        retry.await()
        assertFalse(sut.isRestoringSession.value)
        assertEquals(true, sut.identityExists.value)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `failed restoration preserves profile data and credentials for retry`() = test {
        val session = "saved_session"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        var canRestore = false
        whenever(pubkyService.importSession(session)).thenAnswer {
            if (canRestore) VALID_SELF_KEY else throw TestAppError("Clock skew")
        }
        whenever(pubkyService.signIn("local_secret")).thenAnswer { throw TestAppError("Clock skew") }
        clearInvocations(pubkyStore, keychain)

        sut.initialize()

        assertTrue(sut.sessionRestorationFailed.value)
        assertFalse(sut.isAuthenticated.value)
        verify(pubkyStore, never()).reset()
        verifyBlocking(keychain, never()) { delete(any()) }

        assertFalse(sut.restoreSessionIfNeeded())
        assertTrue(sut.sessionRestorationFailed.value)

        canRestore = true
        assertTrue(sut.restoreSessionIfNeeded())

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.isAuthenticated.value)
        assertFalse(sut.sessionRestorationFailed.value)
    }

    @Test
    fun `restoration retry recovers service startup failure and skips an active session`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        var isOnline = false
        doSuspendableAnswer {
            if (!isOnline) throw TestAppError("Offline")
            Result.success(VALID_SELF_KEY)
        }.whenever(pubkyService).initializeAndImportSession("saved_session")
        val repo = createSut()
        repo.awaitInitialization()
        assertNull(repo.publicKey.value)

        isOnline = true
        repo.restoreSessionIfNeeded()
        assertEquals(VALID_SELF_KEY, repo.publicKey.value)
        clearInvocations(pubkyService)

        repo.restoreSessionIfNeeded()
        verify(pubkyService, never()).initializeAndImportSession(any())
        verify(pubkyService, never()).importSession(any())
        verify(pubkyService, never()).signIn(any())
    }

    @Test
    fun `unreadable credentials preserve cached profile and remain retryable`() = test {
        var readable = false
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer {
            if (!readable) throw TestAppError("Keychain unavailable")
            "saved_session"
        }
        clearInvocations(pubkyStore)

        sut.initialize()

        assertTrue(sut.sessionRestorationFailed.value)
        verify(pubkyStore, never()).reset()
        readable = true
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)

        sut.restoreSessionIfNeeded()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `restoration retry publishes a readable empty identity check`() = test {
        var readable = false
        whenever(keychain.loadString(any())).thenAnswer {
            if (!readable) throw TestAppError("Keychain unavailable")
            null
        }
        sut.initialize()
        val previousVersion = sut.identityRefreshVersion.value

        readable = true
        sut.restoreSessionIfNeeded()

        assertEquals(previousVersion + 1, sut.identityRefreshVersion.value)
        assertFalse(sut.hasIdentity())
        assertEquals(false, sut.identityExists.value)
    }

    @Test
    fun `awaitIdentityReady waits for an in-flight restore retry and restores once`() = test {
        val restore = stubSavedSessionRestore()
        sut.initialize()
        assertNull(sut.publicKey.value)
        clearInvocations(pubkyService)
        val retryStarted = CompletableDeferred<Unit>()
        val finishRetry = CompletableDeferred<Unit>()
        restore.answer = {
            retryStarted.complete(Unit)
            finishRetry.await()
            VALID_SELF_KEY
        }
        val retry = async { sut.restoreSessionIfNeeded() }
        retryStarted.await()

        val readiness = async { sut.awaitIdentityReady() }
        assertFalse(readiness.isCompleted)
        finishRetry.complete(Unit)

        assertEquals(PubkyIdentityReadiness.Ready, readiness.await())
        retry.await()
        verify(pubkyService, times(1)).importSession("saved_session")
    }

    @Test
    fun `overlapping failed restoration retries share the attempt and allow a later retry`() = test {
        val restore = stubSavedSessionRestore()
        sut.initialize()
        val finishRetry = CompletableDeferred<Unit>()
        restore.answer = {
            finishRetry.await()
            throw PaykitException.ConcurrentUpdate("concurrent_update", "Locked")
        }
        clearInvocations(pubkyService)

        val retry = async { sut.restoreSessionIfNeeded() }
        val readiness = async { sut.awaitIdentityReady() }
        val otherRetry = async { sut.restoreSessionIfNeeded() }
        finishRetry.complete(Unit)

        assertFalse(retry.await())
        assertFalse(otherRetry.await())
        assertEquals(PubkyIdentityReadiness.Unavailable, readiness.await())
        verify(pubkyService, times(1)).importSession("saved_session")

        restore.answer = { VALID_SELF_KEY }
        assertTrue(sut.restoreSessionIfNeeded())
        verify(pubkyService, times(2)).importSession("saved_session")
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `cancelled restoration leaves a queued identity retry available`() = test {
        val restore = stubSavedSessionRestore()
        sut.initialize()
        val finishRetry = CompletableDeferred<Unit>()
        restore.answer = {
            finishRetry.await()
            VALID_SELF_KEY
        }
        clearInvocations(pubkyService)
        val retry = launch { sut.restoreSessionIfNeeded() }
        val readiness = async { sut.awaitIdentityReady() }

        restore.answer = { VALID_SELF_KEY }
        retry.cancelAndJoin()

        assertEquals(PubkyIdentityReadiness.Ready, readiness.await())
        verify(pubkyService, times(2)).importSession("saved_session")
    }

    @Test
    fun `session restoration loads contacts without waiting for the own profile`() = test {
        listOf("initialize", "restore", "readiness").forEachCase({ it }) { entry ->
            resetForCase()
            val restore = stubSavedSessionRestore()
            restore.answer = { VALID_SELF_KEY }
            val finishProfile = CompletableDeferred<Unit>()
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
                finishProfile.await()
                createSnapshot(VALID_SELF_KEY, createPubkyProfile())
            }
            var contactsLoaded = false
            whenever(pubkyService.contactRecords()).thenAnswer {
                contactsLoaded = true
                emptyList<ContactRecord>()
            }

            val restoration = async {
                when (entry) {
                    "initialize" -> sut.initialize()
                    "restore" -> sut.restoreSessionIfNeeded()
                    else -> sut.awaitIdentityReady()
                }
            }
            val loadedWhileProfilePending = contactsLoaded
            finishProfile.complete(Unit)
            restoration.await()

            assertTrue(loadedWhileProfilePending)
            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        }
    }

    @Test
    fun `awaitIdentityReady retries a failed startup restore without waiting for contacts`() = test {
        val restore = stubSavedSessionRestore()
        sut.initialize()
        assertNull(sut.publicKey.value)
        restore.answer = { VALID_SELF_KEY }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile()))
        val contactsRequested = CompletableDeferred<Unit>()
        val finishContacts = CompletableDeferred<List<ContactRecord>>()
        whenever(pubkyService.contactRecords()).doSuspendableAnswer {
            contactsRequested.complete(Unit)
            finishContacts.await()
        }

        assertEquals(PubkyIdentityReadiness.Ready, sut.awaitIdentityReady())

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        contactsRequested.await()
        assertTrue(sut.isLoadingContacts.value)
        finishContacts.complete(emptyList())
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `awaitIdentityReady reports a missing or unreadable identity without a network call`() = test {
        listOf(
            Triple("missing", false, PubkyIdentityReadiness.Missing),
            Triple("unreadable", true, PubkyIdentityReadiness.Unavailable),
        ).forEachCase({ it.first }) { (case, keychainFails, readiness) ->
            resetForCase()
            sut.awaitInitialization()
            if (keychainFails) {
                whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name))
                    .thenAnswer { throw TestAppError("Keychain unavailable") }
            }
            clearInvocations(pubkyService)

            assertEquals(readiness, sut.awaitIdentityReady(), case)

            verify(pubkyService, never().description(case)).initialize()
            verify(pubkyService, never().description(case)).importSession(any())
            verify(pubkyService, never().description(case)).signIn(any())
        }
    }

    @Test
    fun `awaitIdentityReady reports a saved identity it cannot restore without clearing it`() = test {
        stubSavedSessionRestore()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.signIn("local_secret")).thenAnswer { throw TestAppError("Clock skew") }
        sut.initialize()
        sut.clearSessionRestorationFailed()
        clearInvocations(pubkyStore, keychain)

        assertEquals(PubkyIdentityReadiness.Unavailable, sut.awaitIdentityReady())

        assertNull(sut.publicKey.value)
        assertFalse(sut.sessionRestorationFailed.value)
        verify(pubkyStore, never()).reset()
        verifyBlocking(keychain, never()) { delete(any()) }
    }

    @Test
    fun `awaitIdentityReady waits for an in-flight adoption`() = test {
        sut.awaitInitialization()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        val ringPubky = stubRingCredential()
        val signInStarted = CompletableDeferred<Unit>()
        val finishSignIn = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("ring_secret")).doSuspendableAnswer {
            signInStarted.complete(Unit)
            finishSignIn.await()
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile()))

        val adoption = async { sut.adoptRingIdentity(ringPubky) }
        signInStarted.await()
        val readiness = async { sut.awaitIdentityReady() }
        assertFalse(readiness.isCompleted)
        finishSignIn.complete(Unit)

        assertTrue(adoption.await().isSuccess)
        assertEquals(PubkyIdentityReadiness.Ready, readiness.await())
        verify(pubkyService, never()).importSession(any())
    }

    @Test
    fun `cancelling an identity wait does not cancel its restore`() = test {
        val restore = stubSavedSessionRestore()
        sut.initialize()
        val retryStarted = CompletableDeferred<Unit>()
        val finishRetry = CompletableDeferred<Unit>()
        restore.answer = {
            retryStarted.complete(Unit)
            finishRetry.await()
            VALID_SELF_KEY
        }
        val caller = launch { sut.awaitIdentityReady() }
        retryStarted.await()

        caller.cancelAndJoin()
        finishRetry.complete(Unit)

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `adoption excludes a queued restoration retry`() = test {
        sut.awaitInitialization()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        val ringPubky = stubRingCredential()
        val signInStarted = CompletableDeferred<Unit>()
        val finishSignIn = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("ring_secret")).doSuspendableAnswer {
            signInStarted.complete(Unit)
            finishSignIn.await()
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile()))

        val adoption = async { sut.adoptRingIdentity(ringPubky) }
        signInStarted.await()
        val retry = async { sut.restoreSessionIfNeeded() }
        assertFalse(retry.isCompleted)

        finishSignIn.complete(Unit)

        assertTrue(adoption.await().isSuccess)
        retry.await()
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verify(pubkyService, never()).importSession(any())
    }

    @Test
    fun `wipe waits for restoration then prevents a queued retry from resurrecting identity`() = test {
        val credentials = mutableMapOf(Keychain.Key.PAYKIT_SESSION.name to "saved_session")
        whenever(keychain.loadString(any())).thenAnswer { credentials[it.getArgument<String>(0)] }
        whenever(keychain.delete(any())).thenAnswer {
            credentials.remove(it.getArgument<String>(0))
            Unit
        }
        val restoreStarted = CompletableDeferred<Unit>()
        val finishRestore = CompletableDeferred<Unit>()
        whenever(pubkyService.importSession("saved_session")).doSuspendableAnswer {
            restoreStarted.complete(Unit)
            finishRestore.await()
            VALID_SELF_KEY
        }
        val restore = async { sut.restoreSessionIfNeeded() }
        restoreStarted.await()
        val wipe = async { sut.wipeLocalState() }
        assertFalse(wipe.isCompleted)
        finishRestore.complete(Unit)
        restore.await()
        wipe.await()
        clearInvocations(pubkyService)

        sut.restoreSessionIfNeeded()

        assertNull(sut.publicKey.value)
        assertFalse(sut.hasIdentity())
        verify(pubkyService, never()).importSession(any())
    }

    @Test
    fun `wipe completes while restoration profile loading remains in flight`() = test {
        val store = stubGatedPubkyStore()
        sut.awaitInitialization()
        val credentials = mutableMapOf(Keychain.Key.PAYKIT_SESSION.name to "saved_session")
        whenever(keychain.loadString(any())).thenAnswer { credentials[it.getArgument<String>(0)] }
        whenever(keychain.delete(any())).thenAnswer {
            credentials.remove(it.getArgument<String>(0))
            Unit
        }
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        val profileLoadStarted = CompletableDeferred<Unit>()
        val finishProfileLoad = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            profileLoadStarted.complete(Unit)
            finishProfileLoad.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile())
        }
        clearInvocations(pubkyStore)
        val restore = async { sut.restoreSessionIfNeeded() }
        profileLoadStarted.await()

        try {
            val wipe = async { sut.wipeLocalState() }
            wipe.await()

            assertFalse(restore.isCompleted)
            assertNull(sut.publicKey.value)
        } finally {
            finishProfileLoad.complete(Unit)
        }
        restore.await()

        assertNull(sut.profile.value)
        assertTrue(sut.contacts.value.isEmpty())
        verify(pubkyStore).reset()
        assertEquals(PubkyStoreData(), store.data)
    }

    @Test
    fun `wipe drains a missing profile setup update before clearing it`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchPaykitProfile(VALID_SELF_KEY)).thenReturn(null)
        val updateStarted = CompletableDeferred<Unit>()
        val finishUpdate = CompletableDeferred<Unit>()
        whenever(settingsStore.setPubkyProfileSetupPending(true)).doSuspendableAnswer {
            updateStarted.complete(Unit)
            finishUpdate.await()
            profileSetupPending.value = true
        }
        val load = async { sut.loadProfile() }
        updateStarted.await()
        val wipe = async { sut.wipeLocalState() }
        runCurrent()

        finishUpdate.complete(Unit)
        load.await()
        wipe.await()

        assertNull(sut.publicKey.value)
        assertFalse(profileSetupPending.value)
    }

    @Test
    fun `restoreSessionBackupState writes the key of a local seed backup, and the start signs in with it`() = test {
        val credentials = stubLocalSeedRestore()

        val result = sut.restoreSessionBackupState(LOCAL_SEED_BACKUP)

        assertTrue(result.isSuccess)
        assertNull(sut.publicKey.value)
        assertEquals("derived_secret", credentials[Keychain.Key.PUBKY_SECRET_KEY.name])
        assertNull(credentials[Keychain.Key.PAYKIT_SESSION.name])
        assertTrue(sut.hasIdentityForBackup())
        assertFalse(sut.isIdentityRestorationSettled())
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { forgetSessionAccess() }
        verifyBlocking(keychain, never()) { loadString(Keychain.Key.BIP39_PASSPHRASE.name) }

        sut.scheduleInitializationAfterRestore()
        advanceUntilIdle()
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        inOrder(pubkyService) {
            verify(pubkyService).forgetSessionAccess()
            verify(pubkyService).signIn("derived_secret")
        }
    }

    @Test
    fun `a homeserver that never answers holds up the sign-in after a restore, not the restore`() = test {
        stubLocalSeedRestore()
        whenever(pubkyService.signIn("derived_secret")).doSuspendableAnswer { awaitCancellation() }

        assertTrue(sut.restoreSessionBackupState(LOCAL_SEED_BACKUP).isSuccess)
        sut.scheduleInitializationAfterRestore()
        runCurrent()

        assertEquals(0L, testScheduler.currentTime)
        assertNull(sut.publicKey.value)
        // Pending, so a wallet backup waits and the wake registration stays
        assertTrue(sut.hasIdentityForBackup())
        assertFalse(sut.isIdentityRestorationSettled())
        val wakeIdentity = backgroundScope.async { sut.wakeIdentity() }
        runCurrent()
        assertFalse(wakeIdentity.isCompleted)
    }

    @Test
    fun `an app killed between a restore and its sign-in signs in at the next start`() = test {
        stubLocalSeedRestore()
        assertTrue(sut.restoreSessionBackupState(LOCAL_SEED_BACKUP).isSuccess)

        val restarted = createSut()
        restarted.awaitInitialization()
        advanceUntilIdle()

        assertEquals(VALID_SELF_KEY, restarted.publicKey.value)
        verifyBlocking(pubkyService) { signIn("derived_secret") }
    }

    @Test
    fun `a sign-in that fails after a restore keeps the key and settles the restoration`() = test {
        val credentials = stubLocalSeedRestore()
        whenever(pubkyService.signIn("derived_secret")).thenThrow(RuntimeException("refused"))

        assertTrue(sut.restoreSessionBackupState(LOCAL_SEED_BACKUP).isSuccess)
        sut.scheduleInitializationAfterRestore()
        advanceUntilIdle()

        assertEquals("derived_secret", credentials[Keychain.Key.PUBKY_SECRET_KEY.name])
        assertNull(sut.publicKey.value)
        assertFalse(sut.isAuthenticated.value)
        assertTrue(sut.isIdentityRestorationSettled())
        // Not "no profile", which would unregister the device
        assertTrue(sut.wakeIdentity().isFailure)
    }

    @Test
    fun `restored contact overrides belong to the restored identity before it signs in`() = test {
        val store = stubGatedPubkyStore()
        stubLocalSeedRestore()
        val overrides = mapOf(VALID_CONTACT_KEY_A to PubkyProfile.placeholder(VALID_CONTACT_KEY_A).toProfileData())

        assertTrue(sut.restoreSessionBackupState(LOCAL_SEED_BACKUP).isSuccess)
        assertTrue(sut.restoreContactProfileOverrides(overrides).isSuccess)

        assertNull(sut.publicKey.value)
        assertEquals(VALID_SELF_KEY, store.data.ownerPublicKey)
        assertEquals(overrides, store.data.contactProfileOverrides)
    }

    private fun stubLocalSeedRestore(): Map<String, String> {
        val credentials = mutableMapOf(Keychain.Key.BIP39_MNEMONIC.name to "test mnemonic")
        whenever(keychain.loadString(any())).thenAnswer { credentials[it.getArgument<String>(0)] }
        whenever { keychain.upsertString(any(), any()) }.thenAnswer {
            credentials[it.getArgument(0)] = it.getArgument(1)
            Unit
        }
        whenever { keychain.delete(any()) }.thenAnswer {
            credentials.remove(it.getArgument<String>(0))
            Unit
        }
        whenever { pubkyService.deriveSecretKey("test mnemonic") }.thenReturn("derived_secret")
        whenever { pubkyService.publicKeyFromSecret("derived_secret") }.thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        return credentials
    }

    @Test
    fun `restoreSessionBackupState should restore no identity for legacy external session backups`() = test {
        val result = sut.restoreSessionBackupState(
            PubkySessionBackupV1(kind = PubkySessionBackupKind.ExternalSession),
        )

        assertTrue(result.isSuccess)
        assertNull(sut.publicKey.value)
        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `a backup without pubky state ends the session here, and the start forgets its access`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        clearInvocations(pubkyService, keychain)

        val result = sut.restoreSessionBackupState(null)

        assertTrue(result.isSuccess)
        assertFalse(sut.isAuthenticated.value)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { forgetSessionAccess() }
        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }

        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        sut.scheduleInitializationAfterRestore()
        advanceUntilIdle()
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService) { forgetSessionAccess() }
    }

    @Test
    fun `loadContacts should populate contacts on success`() = test {
        authenticateForTesting()
        val contactKey = "pubkycontact1"
        whenever(pubkyService.contactRecords())
            .thenReturn(listOf(createContactRecord(contactKey, profile = createPaykitProfile("Alice", bio = "Hello"))))

        sut.loadContacts()

        val contacts = sut.contacts.value
        assertEquals(1, contacts.size)
        assertEquals("Alice", contacts.first().name)
        assertEquals(contactKey, contacts.first().publicKey)
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `contact refresh retries wrapped SDK review deferral without completing or holding the SDK lock`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val saved = createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Saved"))
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).thenReturn(listOf(saved))
        sut.loadContacts()
        val version = sut.contactsLoadVersion.value
        val completionVersion = sut.contactsLoadCompletionVersion.value
        val sdk = mock<PaykitSdk>()
        val observation = PaykitStateObservation(
            publicKey = VALID_SELF_KEY,
            keyGeneration = 0uL,
            observedAt = "2026-10-20T00:00:00Z",
            contacts = listOf(saved),
            linkedPeers = emptyList(),
            paymentRequests = emptyList(),
            receipts = emptyList(),
        )
        whenever(sdk.observeState()).thenReturn(observation)
        whenever(sdk.contactRecords()).thenReturn(listOf(saved))
        val paykit = PaykitSdkService(mock(), mock(), mock(), settingsStore = mock()) { sdk }
        val service = PubkyService(paykit)
        val deferred = CompletableDeferred<Throwable>()
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).doSuspendableAnswer {
            runSuspendCatching { service.observedContactRecords(VALID_SELF_KEY) }
                .onFailure { deferred.complete(it) }
                .getOrThrow()
        }
        val endReview = paykit.beginPaymentReview()
        val refresh = async { sut.refreshContacts() }
        try {
            assertSame(PaykitPaymentRequestError.OperationInProgress, deferred.await().cause)
            runCurrent()

            assertFalse(refresh.isCompleted)
            assertEquals(version, sut.contactsLoadVersion.value)
            assertEquals(completionVersion, sut.contactsLoadCompletionVersion.value)
            assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
            verify(sdk, never()).observeState()
            assertEquals(listOf(saved), service.contactRecords())

            endReview()
            advanceTimeBy(500.milliseconds)
            runCurrent()

            assertTrue(refresh.await())
            assertEquals(version + 1, sut.contactsLoadVersion.value)
            assertEquals(completionVersion + 1, sut.contactsLoadCompletionVersion.value)
            assertFalse(sut.isLoadingContacts.value)
            verify(sdk).observeState()
        } finally {
            endReview()
            refresh.cancelAndJoin()
        }
    }

    @Test
    fun `deferred contact load stops after cancellation or sign out`() = test {
        listOf("cancel", "sign out").forEachCase({ it }) { action ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            val version = sut.contactsLoadVersion.value
            val completionVersion = sut.contactsLoadCompletionVersion.value
            whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).doSuspendableAnswer {
                throw PaykitPaymentRequestError.OperationInProgress
            }
            clearInvocations(pubkyService)
            val load = launch { sut.loadContacts() }
            try {
                runCurrent()
                assertFalse(load.isCompleted)
                assertEquals(version, sut.contactsLoadVersion.value)
                assertEquals(completionVersion, sut.contactsLoadCompletionVersion.value)

                when (action) {
                    "cancel" -> load.cancel()
                    "sign out" -> sut.signOut().getOrThrow()
                }
                advanceUntilIdle()
                load.join()

                verify(pubkyService).observedContactRecords(VALID_SELF_KEY)
                assertFalse(sut.isLoadingContacts.value)
                assertEquals(if (action == "cancel") version else 0L, sut.contactsLoadVersion.value)
                assertEquals(if (action == "cancel") completionVersion else 0L, sut.contactsLoadCompletionVersion.value)
            } finally {
                load.cancelAndJoin()
            }
        }
    }

    @Test
    fun `refreshContacts coalesces overlapping reads and refreshes warm contacts`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val cached = createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Saved"))
        val added = createContactRecord(VALID_CONTACT_KEY_B, profile = createPaykitProfile("Shop"))
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).thenReturn(listOf(cached))
        sut.loadContacts()
        val released = CompletableDeferred<Unit>()
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).doSuspendableAnswer {
            released.await()
            listOf(cached, added)
        }
        clearInvocations(pubkyService)

        val foreground = async { sut.refreshContacts() }
        val checkout = async { sut.refreshContacts() }
        runCurrent()
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        verifyBlocking(pubkyService) { observedContactRecords(VALID_SELF_KEY) }

        released.complete(Unit)
        assertTrue(foreground.await())
        assertTrue(checkout.await())
        assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey }.toSet())
        assertTrue(sut.refreshContacts())
        verifyBlocking(pubkyService, times(2)) { observedContactRecords(VALID_SELF_KEY) }
    }

    @Test
    fun `cancelling one contact refresh does not cancel another waiter`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val added = createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Shop"))
        val released = CompletableDeferred<Unit>()
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).doSuspendableAnswer {
            released.await()
            listOf(added)
        }
        clearInvocations(pubkyService)
        val foreground = async { sut.refreshContacts() }
        val checkout = async { sut.refreshContacts() }
        runCurrent()

        foreground.cancel()
        foreground.join()
        runCurrent()
        assertFalse(checkout.isCompleted)
        released.complete(Unit)

        assertTrue(checkout.await())
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        verifyBlocking(pubkyService) { observedContactRecords(VALID_SELF_KEY) }
    }

    @Test
    fun `Shop import reads again after an older foreground refresh`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val released = CompletableDeferred<Unit>()
        val committed = CompletableDeferred<Unit>()
        val cached = createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Saved"))
        val added = createContactRecord(VALID_CONTACT_KEY_B, profile = createPaykitProfile("Shop"))
        var reads = 0
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).doSuspendableAnswer {
            if (++reads == 1) {
                released.await()
                listOf(cached)
            } else {
                listOf(cached, added)
            }
        }
        val seller = VALID_CONTACT_KEY_B.removePrefix("pubky")
        val root = "pubky://${VALID_SELF_KEY.removePrefix("pubky")}${ShopContactImporter.MARKER_PATH}"
        whenever(pubkyService.listPublicDirectoryPage(root, null, 10u)).thenReturn(listOf("$root$seller.json"))
        whenever(pubkyService.fetchPublicFile("$root$seller.json", ShopContactImporter.MARKER_MAX_BYTES))
            .thenReturn("{\"seller\":\"$seller\",\"completedAt\":1}".toByteArray())
        val shopUri = "pubky://$seller${ShopContactImporter.SHOP_PATH}"
        whenever(pubkyService.fetchPublicFile(shopUri, ShopContactImporter.SHOP_MAX_BYTES))
            .thenReturn("{\"schemaVersion\":1,\"recordType\":\"shop\",\"ownerPubky\":\"$seller\"}".toByteArray())
        whenever(pubkyService.importShopContacts(eq(listOf(VALID_CONTACT_KEY_B)), eq(VALID_SELF_KEY), any()))
            .doSuspendableAnswer {
                committed.complete(Unit)
                listOf(added)
            }
        val foreground = async { sut.refreshContacts() }
        runCurrent()
        val importing = async { sut.importShopContacts() }
        committed.await()
        released.complete(Unit)

        assertTrue(foreground.await())
        assertTrue(importing.await().isSuccess)
        assertEquals(2, reads)
        assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey }.toSet())
    }

    @Test
    fun `refreshContacts does not count an older successful read as its own success`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val released = CompletableDeferred<Unit>()
        val cached = createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Saved"))
        var reads = 0
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).doSuspendableAnswer {
            if (++reads == 1) {
                released.await()
                listOf(cached)
            } else {
                throw TestAppError("Offline")
            }
        }
        val older = launch { sut.loadContacts() }
        runCurrent()
        val refresh = async { sut.refreshContacts() }
        runCurrent()
        assertEquals(1, reads)
        released.complete(Unit)
        older.join()

        assertFalse(refresh.await())
        assertEquals(2, reads)
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        doReturn(emptyList<ContactRecord>()).whenever(pubkyService).observedContactRecords(VALID_SELF_KEY)
        assertTrue(sut.refreshContacts())
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `cancelling contact refresh preserves cache and permits another refresh`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val cached = createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Saved"))
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).thenReturn(listOf(cached))
        sut.loadContacts()
        val released = CompletableDeferred<Unit>()
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).doSuspendableAnswer {
            released.await()
            emptyList()
        }
        val refresh = launch { sut.refreshContacts() }
        runCurrent()
        refresh.cancel()
        refresh.join()
        runCurrent()

        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        assertFalse(sut.isLoadingContacts.value)
        released.complete(Unit)
        assertTrue(sut.refreshContacts())
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `addContact should replace existing contact with normalized key`() = test {
        authenticateForTesting()
        val original = PubkyProfile(
            publicKey = VALID_CONTACT_KEY_B,
            name = "Alice",
            bio = "",
            imageUrl = null,
            links = emptyList(),
            tags = listOf("old"),
            status = null,
        )
        val updated = original.copy(name = "Alice Updated", tags = listOf("new"))

        sut.addContact(VALID_CONTACT_KEY_B, existingProfile = original)
        sut.addContact(VALID_CONTACT_KEY_B, existingProfile = updated)

        val contacts = sut.contacts.value
        assertEquals(1, contacts.size)
        assertEquals(VALID_CONTACT_KEY_B, contacts.first().publicKey)
        assertEquals("Alice Updated", contacts.first().name)
        assertEquals(listOf("new"), contacts.first().tags)
    }

    @Test
    fun `addContact should canonicalize key before persistence`() = test {
        authenticateForTesting()
        val profile = PubkyProfile.placeholder(NON_CANONICAL_CONTACT_KEY_A)

        val result = sut.addContact(NON_CANONICAL_CONTACT_KEY_A, existingProfile = profile)

        assertTrue(result.isSuccess)
        assertEquals(VALID_CONTACT_KEY_A, sut.contacts.value.single().publicKey)
        verifyBlocking(pubkyService) {
            saveContact(VALID_CONTACT_KEY_A, profile.name, restorePrivateConnection = true)
        }
    }

    @Test
    fun `deletion during initial load preserves other saved contacts`() = test {
        authenticateForTesting()
        val snapshotReady = CompletableDeferred<Unit>()
        val resumeLoad = CompletableDeferred<Unit>()
        val survivor = createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Survivor"))
        var firstRead = true
        whenever(pubkyService.contactRecords()).doSuspendableAnswer {
            if (!firstRead) return@doSuspendableAnswer listOf(survivor)
            firstRead = false
            snapshotReady.complete(Unit)
            resumeLoad.await()
            listOf(survivor, createContactRecord(VALID_CONTACT_KEY_B, profile = createPaykitProfile("Deleted")))
        }
        val load = launch { sut.loadContacts() }
        snapshotReady.await()
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_B).isSuccess)
        resumeLoad.complete(Unit)
        load.join()
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `removeContact normalizes only wrapped active subscription errors`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Contact"))),
        )
        sut.loadContacts()
        val activeSubscriptionError = AppError(PubkyContactError.ActiveSubscription)
        var serviceError = activeSubscriptionError
        whenever(pubkyService.removeContact(VALID_CONTACT_KEY_A)).thenAnswer { throw serviceError }

        val activeResult = sut.removeContact(VALID_CONTACT_KEY_A)

        assertSame(PubkyContactError.ActiveSubscription, activeResult.exceptionOrNull())
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })

        val unrelatedError = AppError(TestAppError("remove failed"))
        serviceError = unrelatedError

        val unrelatedResult = sut.removeContact(VALID_CONTACT_KEY_A)

        assertSame(unrelatedError, unrelatedResult.exceptionOrNull())
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `failed contact observation preserves warm display without advancing successful load`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).thenReturn(
            listOf(createContactRecord(VALID_CONTACT_KEY_A, profile = createPaykitProfile("Saved"))),
        )
        sut.loadContacts()
        val contacts = sut.contacts.value
        val version = sut.contactsLoadVersion.value
        val completionVersion = sut.contactsLoadCompletionVersion.value
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY))
            .doSuspendableAnswer { throw PaykitException.SharedStateBusy("shared_state_busy", "Unavailable") }

        sut.loadContacts()

        assertEquals(contacts, sut.contacts.value)
        assertEquals(version, sut.contactsLoadVersion.value)
        assertEquals(completionVersion + 1, sut.contactsLoadCompletionVersion.value)
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `loadContacts should return early when no public key`() = test {
        sut.loadContacts()

        verify(pubkyService, never()).contactRecords()
    }

    @Test
    fun `loadContacts should allow retry when failure completion is observed`() = test {
        authenticateForTesting()
        val completionVersion = sut.contactsLoadCompletionVersion.value
        clearInvocations(pubkyService)
        whenever(pubkyService.contactRecords())
            .thenAnswer { throw TestAppError("Offline") }
            .thenReturn(emptyList())
        val retry = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            sut.contactsLoadCompletionVersion.first { it > completionVersion }
            sut.loadContacts()
        }

        sut.loadContacts()
        retry.join()

        verifyBlocking(pubkyService, times(2)) { contactRecords() }
        assertEquals(completionVersion + 2, sut.contactsLoadCompletionVersion.value)
    }

    @Test
    fun `loadContacts should use placeholder when profile fetch fails`() = test {
        authenticateForTesting()
        val contactKey = "pubkycontact2"
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(contactKey)))
        whenever(pubkyService.resolveContactProfile(contactKey, true, PaykitReadLane.Bulk))
            .thenAnswer { throw TestAppError("Network error") }

        sut.loadContacts()

        val contacts = sut.contacts.value
        assertEquals(1, contacts.size)
        assertEquals(contactKey, contacts.first().publicKey)
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `addContact retries a failed contact resolution once`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true))
            .thenAnswer { throw TestAppError("Network error") }
            .thenReturn(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice")))

        assertTrue(sut.addContact(VALID_CONTACT_KEY_A).isSuccess)

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(2)).resolveContactProfile(VALID_CONTACT_KEY_A, true)
    }

    @Test
    fun `importContacts keeps saving after its caller is cancelled`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val saveStarted = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Unit>()
        whenever(pubkyService.saveContacts(any(), eq(VALID_SELF_KEY), any()))
            .doSuspendableAnswer {
                saveStarted.complete(Unit)
                finishSave.await()
                listOf(createContactRecord(VALID_CONTACT_KEY_A))
            }
        assertFalse(sut.isImportingContacts.value)
        val caller = launch { sut.importContacts(listOf(alice)) }
        saveStarted.await()
        assertTrue(sut.isImportingContacts.value)

        caller.cancelAndJoin()
        finishSave.complete(Unit)

        assertEquals(listOf(alice), sut.contacts.value)
        assertFalse(sut.isImportingContacts.value)
    }

    @Test
    fun `importContacts discards a completed batch after the same identity signs in again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val bob = PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Bob")
        val saveStarted = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Unit>()
        var isStillCurrent: (() -> Boolean)? = null
        whenever(pubkyService.saveContacts(any(), eq(VALID_SELF_KEY), any()))
            .doSuspendableAnswer {
                isStillCurrent = it.getArgument(2)
                saveStarted.complete(Unit)
                finishSave.await()
                listOf(createContactRecord(VALID_CONTACT_KEY_A), createContactRecord(VALID_CONTACT_KEY_B))
            }
        val import = async { sut.importContacts(listOf(alice, bob)) }
        saveStarted.await()
        assertEquals(true, isStillCurrent?.invoke())

        sut.wipeLocalState()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertEquals(false, isStillCurrent?.invoke())
        finishSave.complete(Unit)

        assertTrue(import.await().isFailure)
        verify(pubkyService).saveContacts(any(), eq(VALID_SELF_KEY), any())
        assertTrue(sut.contacts.value.isEmpty())
        assertFalse(sut.isImportingContacts.value)
        assertNull(sut.contactImportFailure.value)
        assertEquals(0L, sut.contactImportVersion.value)
    }

    @Test
    fun `importContacts clears the pending import only once it succeeds`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        whenever(pubkyService.saveContacts(any(), eq(VALID_SELF_KEY), any()))
            .thenAnswer { throw TestAppError("Storage unavailable") }
            .thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A)))
        assertTrue(sut.prepareImport().isSuccess)
        assertEquals(1, sut.pendingImportContacts.value.size)

        assertTrue(sut.importContacts(sut.pendingImportContacts.value).isFailure)
        assertNotNull(sut.pendingImportProfile.value)
        assertEquals(1, sut.pendingImportContacts.value.size)
        assertEquals(0L, sut.contactImportVersion.value)

        assertTrue(sut.importContacts(sut.pendingImportContacts.value).isSuccess)

        assertNull(sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        assertEquals(1L, sut.contactImportVersion.value)
    }

    @Test
    fun `leaving during a failing import keeps the pending import and reports the failure`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        val saveStarted = CompletableDeferred<Unit>()
        val failSave = CompletableDeferred<Unit>()
        whenever(pubkyService.saveContacts(any(), eq(VALID_SELF_KEY), any()))
            .doSuspendableAnswer {
                saveStarted.complete(Unit)
                failSave.await()
                throw TestAppError("Storage unavailable")
            }
        assertTrue(sut.prepareImport().isSuccess)
        val pending = sut.pendingImportContacts.value
        val screen = launch { sut.importContacts(pending) }
        saveStarted.await()

        sut.discardPendingImport()
        screen.cancelAndJoin()
        assertEquals(pending, sut.pendingImportContacts.value)
        failSave.complete(Unit)

        assertFalse(sut.isImportingContacts.value)
        assertEquals("Storage unavailable", sut.contactImportFailure.value?.message)
        assertEquals(0L, sut.contactImportVersion.value)
        assertNotNull(sut.pendingImportProfile.value)
        assertEquals(pending, sut.pendingImportContacts.value)
        assertTrue(sut.contacts.value.isEmpty())

        sut.clearContactImportFailure()
        sut.discardPendingImport()
        assertNull(sut.contactImportFailure.value)
        assertNull(sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `loadContacts publishes saved records before their profile lookups finish`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(
                createContactRecord(VALID_CONTACT_KEY_A, label = "Saved label"),
                createContactRecord(VALID_CONTACT_KEY_B, profile = createPaykitProfile("Bob")),
            ),
        )
        val lookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { lookup.await() }
        val loadVersion = sut.contactsLoadVersion.value
        val completionVersion = sut.contactsLoadCompletionVersion.value

        sut.loadContacts()

        assertEquals(listOf("Bob", "Saved label"), sut.contacts.value.map { it.name })
        assertFalse(sut.isLoadingContacts.value)
        assertEquals(loadVersion + 1, sut.contactsLoadVersion.value)
        assertEquals(completionVersion + 1, sut.contactsLoadCompletionVersion.value)

        lookup.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice")))

        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
        assertEquals(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey })
        assertEquals(loadVersion + 1, sut.contactsLoadVersion.value)
        assertEquals(completionVersion + 1, sut.contactsLoadCompletionVersion.value)
        verify(pubkyService, never()).resolveContactProfile(eq(VALID_CONTACT_KEY_B), any(), any(), anyOrNull())
    }

    @Test
    fun `loadContacts shows a session profile without a lookup until it is stale, then while it refreshes`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        stubFollowLookup(VALID_CONTACT_KEY_A, "Alice")
        assertTrue(sut.prepareImport().isSuccess)
        val lookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { lookup.await() }
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A)))
        advanceTimeBy(PubkyRepo.CONTACT_PROFILE_FRESHNESS - 1.milliseconds)

        sut.loadContacts()

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        verify(pubkyService, never()).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)
        advanceTimeBy(1.milliseconds)

        sut.loadContacts()

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        lookup.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice Renamed")))
        assertEquals(listOf("Alice Renamed"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(1)).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)
    }

    @Test
    fun `loadContacts looks up only contacts without a profile resolved within the freshness window`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(
                createContactRecord(VALID_CONTACT_KEY_A, "Saved A"),
                createContactRecord(VALID_CONTACT_KEY_B, "Saved B"),
            ),
        )
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .thenReturn(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_B, true, PaykitReadLane.Bulk))
            .thenAnswer { throw TestAppError("offline") }
        sut.loadContacts()
        advanceTimeBy(PubkyRepo.CONTACT_PROFILE_FRESHNESS - 1.milliseconds)

        sut.loadContacts()

        assertEquals(listOf("Alice", "Saved B"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(1)).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)
        verify(pubkyService, times(2)).resolveContactProfile(VALID_CONTACT_KEY_B, true, PaykitReadLane.Bulk)
    }

    @Test
    fun `sign out forgets which contact profiles are fresh`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .thenReturn(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice")))
        sut.loadContacts()
        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })

        assertTrue(sut.signOut().isSuccess)
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        sut.loadContacts()

        assertEquals(listOf("Saved"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(2)).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)
    }

    @Test
    fun `sign out drops session contact profiles and stops their refresh`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        stubFollowLookup(VALID_CONTACT_KEY_A, "Alice")
        assertTrue(sut.prepareImport().isSuccess)
        val lookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { lookup.await() }
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A)))
        advanceTimeBy(PubkyRepo.CONTACT_PROFILE_FRESHNESS)
        sut.loadContacts()
        verify(pubkyService).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)

        sut.wipeLocalState()
        lookup.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice")))
        assertTrue(sut.contacts.value.isEmpty())
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A)))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        sut.loadContacts()

        assertEquals(listOf(PubkyProfile.placeholder(VALID_CONTACT_KEY_A).name), sut.contacts.value.map { it.name })
    }

    @Test
    fun `a contact profile refresh leaves an edited or removed contact alone`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(createContactRecord(VALID_CONTACT_KEY_A), createContactRecord(VALID_CONTACT_KEY_B)),
        )
        val lookups = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).associateWith { CompletableDeferred<Unit>() }
        lookups.forEach { (key, gate) ->
            whenever(pubkyService.resolveContactProfile(key, true, PaykitReadLane.Bulk)).doSuspendableAnswer {
                gate.await()
                createResolution(key, paykitProfile = createPaykitProfile("Resolved"))
            }
        }
        sut.loadContacts()

        val signIn = checkNotNull(sut.currentSignIn())
        assertTrue(
            sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Edited", "", null, emptyList(), emptyList()).isSuccess,
        )
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_B).isSuccess)
        lookups.values.forEach { it.complete(Unit) }

        assertEquals(listOf("Edited"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `contact observation from an ended sign-in is hidden after the same identity returns`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.observedContactRecords(VALID_SELF_KEY)).doSuspendableAnswer {
            release.await()
            listOf(createContactRecord(VALID_CONTACT_KEY_A, "Stale"))
        }
        val load = async { sut.loadContacts() }
        runCurrent()
        assertTrue(sut.signOut().isSuccess)
        assertTrue(sut.contacts.value.isEmpty())
        doReturn(emptyList<ContactRecord>()).whenever(pubkyService).observedContactRecords(VALID_SELF_KEY)
        val signIn = async { sut.initialize() }
        runCurrent()
        release.complete(Unit)
        load.await()
        signIn.await()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `a contact edit from an ended sign-in saves nothing, also once the same identity signs back in`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val signIn = checkNotNull(sut.currentSignIn())
        assertTrue(sut.isCurrent(signIn))

        assertTrue(sut.signOut().isSuccess)
        assertFalse(sut.isCurrent(signIn))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertFalse(sut.isCurrent(signIn))
        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        verify(pubkyService, never()).saveContact(any(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        assertEquals(emptyMap(), store.data.contactProfileOverrides)
        assertTrue(sut.isCurrent(checkNotNull(sut.currentSignIn())))
    }

    @Test
    fun `a contact edit saves nothing once its identity is adopted again after another identity`() = test {
        val store = stubGatedPubkyStore()
        val identity = stubRingCredential()
        val anotherIdentity = stubRingCredential(VALID_CONTACT_KEY_B, secret = "another_ring_secret")
        whenever(pubkyService.signIn(any())).thenReturn(Unit)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())

        assertTrue(sut.adoptRingIdentity(anotherIdentity).isSuccess)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertFalse(sut.isCurrent(signIn))
        verify(pubkyService, never()).saveContact(any(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        assertEquals(emptyMap(), store.data.contactProfileOverrides)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a contact edit saves nothing once its Ring identity is adopted again while signed in`() = test {
        val store = stubGatedPubkyStore()
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())

        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertFalse(sut.isCurrent(signIn))
        verify(pubkyService, never()).saveContact(any(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        assertEquals(emptyMap(), store.data.contactProfileOverrides)
        assertTrue(sut.isCurrent(checkNotNull(sut.currentSignIn())))
    }

    /**
     * The edit passes its first check before its identity is adopted again, but the SDK runs its save only once the
     * adoption has installed the new session and before the adoption publishes the key: both run on the SDK's one
     * queue. The identity check passes, as both sessions are of the same identity, so only the sign-in check stops it.
     */
    @Test
    fun `a contact edit whose save runs after a re-adoption installs its session saves nothing`() = test {
        val store = stubGatedPubkyStore()
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())
        val sessionInstalled = CompletableDeferred<Unit>()
        val queuedSaveRan = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("ring_secret")).doSuspendableAnswer {
            sessionInstalled.complete(Unit)
            queuedSaveRan.await()
        }
        var sdkSaves = 0
        whenever(pubkyService.saveContact(any(), anyOrNull(), any(), anyOrNull(), anyOrNull()))
            .doSuspendableAnswer {
                sessionInstalled.await()
                try {
                    val isStillCurrent = it.getArgument<(() -> Boolean)?>(4)
                    if (isStillCurrent?.invoke() == false) throw AppError(PubkyContactError.SignInChanged)
                    sdkSaves++
                    createContactRecord(VALID_CONTACT_KEY_A, "Alice")
                } finally {
                    queuedSaveRan.complete(Unit)
                }
            }

        val edit = async {
            sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))
        }
        val adoption = async { sut.adoptRingIdentity(identity) }

        assertTrue(adoption.await().isSuccess)
        val result = edit.await()
        assertEquals(0, sdkSaves)
        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertEquals(emptyMap(), store.data.contactProfileOverrides)
        assertFalse(sut.isCurrent(signIn))
        assertTrue(sut.isCurrent(checkNotNull(sut.currentSignIn())))
    }

    @Test
    fun `a Ring adoption that fails to sign in still ends the current sign-in`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())
        whenever(pubkyService.signIn("ring_secret")).thenAnswer { throw TestAppError("Relay unavailable") }
        whenever(pubkyService.hasIdentityRecord(identity)).thenReturn(true)

        assertTrue(sut.adoptRingIdentity(identity).isFailure)

        assertFalse(sut.isCurrent(signIn))
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.isCurrent(checkNotNull(sut.currentSignIn())))
    }

    @Test
    fun `a contact edit started before the session of its identity is restored still saves`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.signIn("local_secret")).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val signIn = checkNotNull(sut.currentSignIn())

        sut.initialize().getOrThrow()
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertTrue(result.isSuccess)
        assertTrue(sut.isCurrent(signIn))
        verify(pubkyService).saveContact(
            eq(VALID_CONTACT_KEY_A),
            eq("Alice"),
            eq(false),
            eq(VALID_SELF_KEY),
            any(),
        )
        assertEquals(listOf("Friend"), store.data.contactProfileOverrides[VALID_CONTACT_KEY_A]?.tags)
    }

    @Test
    fun `signOut ends old sign-in before durable reset and later restoration cannot revive it`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val signIn = checkNotNull(sut.currentSignIn())
        var resetObserved = false
        whenever(pubkyStore.reset()).thenAnswer {
            assertNull(sut.currentSignIn())
            assertFalse(sut.isCurrent(signIn))
            resetObserved = true
            store.data = PubkyStoreData()
            Unit
        }
        assertTrue(sut.signOut().isSuccess)
        assertTrue(resetObserved)

        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        verify(pubkyService, never()).saveContact(any(), anyOrNull(), any(), anyOrNull(), anyOrNull())
        assertEquals(emptyMap(), store.data.contactProfileOverrides)
    }

    @Test
    fun `a contact edit saves through the SDK for its own identity only`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        sut.loadContacts()

        val signIn = checkNotNull(sut.currentSignIn())
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertTrue(result.isSuccess)
        verify(pubkyService).saveContact(
            eq(VALID_CONTACT_KEY_A),
            eq("Alice"),
            eq(false),
            eq(VALID_SELF_KEY),
            any(),
        )
        assertEquals(listOf("Friend"), store.data.contactProfileOverrides[VALID_CONTACT_KEY_A]?.tags)
        assertEquals(VALID_SELF_KEY, store.data.ownerPublicKey)
        assertEquals(listOf("Alice" to listOf("Friend")), sut.contacts.value.map { it.name to it.tags })
    }

    @Test
    fun `resolvePendingContactProfile looks up a label-only contact once on the interactive lane`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        val lookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive))
            .doSuspendableAnswer { lookup.await() }
        sut.loadContacts()

        val callers = List(2) { async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) } }
        val alice = createPaykitProfile("Alice", bio = "Hello", image = "pubky://a")
        lookup.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = alice))
        callers.awaitAll()
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)

        assertEquals(
            listOf(Triple("Alice", "Hello", "pubky://a")),
            sut.contacts.value.map { Triple(it.name, it.bio, it.imageUrl) },
        )
        verify(pubkyService, times(1)).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive)
    }

    @Test
    fun `resolvePendingContactProfile leaves a contact showing a profile alone`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        stubFollowLookup(VALID_CONTACT_KEY_A, "Alice")
        assertTrue(sut.prepareImport().isSuccess)
        clearInvocations(pubkyService)
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(
                createContactRecord(VALID_CONTACT_KEY_A),
                createContactRecord(VALID_CONTACT_KEY_B, profile = createPaykitProfile("Bob")),
            ),
        )
        sut.loadContacts()

        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_B)

        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
        listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).forEach {
            verify(pubkyService, never()).resolveContactProfile(it, true, PaykitReadLane.Interactive)
        }
    }

    @Test
    fun `a failed screen lookup does not wait for the background lookup still in flight`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved"), createContactRecord(VALID_CONTACT_KEY_B)),
        )
        var queuedLookup: Job? = null
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer {
                queuedLookup = currentCoroutineContext().job
                awaitCancellation()
            }
        val otherLookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_B, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { otherLookup.await() }
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive))
            .doSuspendableAnswer { throw TestAppError("offline") }
        sut.loadContacts()

        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        assertTrue(resolve.isCompleted)
        assertEquals(true, queuedLookup?.isCancelled)
        val signIn = checkNotNull(sut.currentSignIn())
        assertTrue(
            sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Saved", "", null, emptyList(), listOf("Friend")).isSuccess,
        )
        otherLookup.complete(createResolution(VALID_CONTACT_KEY_B, paykitProfile = createPaykitProfile("Bob")))
        assertEquals(
            listOf("Bob" to emptyList(), "Saved" to listOf("Friend")),
            sut.contacts.value.map { it.name to it.tags },
        )
    }

    @Test
    fun `a background lookup taken over by a screen lookup applies no result`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        val backgroundLookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { withContext(NonCancellable) { backgroundLookup.await() } }
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive))
            .doSuspendableAnswer { throw TestAppError("offline") }
        sut.loadContacts()
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)

        val alice = createPaykitProfile("Alice", bio = "Hello", image = "pubky://a")
        backgroundLookup.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = alice))

        assertEquals(listOf(PubkyProfile.forDisplay(VALID_CONTACT_KEY_A, "Saved", imageUrl = null)), sut.contacts.value)
    }

    @Test
    fun `resolvePendingContactProfile leaves a contact whose background lookup finished alone`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(createContactRecord(VALID_CONTACT_KEY_A, "Alice"), createContactRecord(VALID_CONTACT_KEY_B, "Bob")),
        )
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { throw TestAppError("offline") }
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_B, true, PaykitReadLane.Bulk)).thenReturn(null)
        sut.loadContacts()

        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_B)

        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
        listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).forEach {
            verify(pubkyService, never()).resolveContactProfile(it, true, PaykitReadLane.Interactive)
        }
    }

    @Test
    fun `a screen lookup overtaken by a sign-out applies nothing`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        val lookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive))
            .doSuspendableAnswer { withContext(NonCancellable) { lookup.await() } }
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        sut.wipeLocalState()
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        sut.loadContacts()
        lookup.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice")))
        resolve.await()

        assertEquals(listOf("Saved"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `removeContact stops the screen lookup of the contact it removes`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        val screenCancelled = CompletableDeferred<Unit>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive))
            .doSuspendableAnswer {
                try {
                    awaitCancellation()
                } finally {
                    screenCancelled.complete(Unit)
                }
            }
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        sut.removeContact(VALID_CONTACT_KEY_A).getOrThrow()

        assertTrue(screenCancelled.isCompleted, "The removed contact's lookup gives up its interactive read")
        assertTrue(resolve.isCompleted)
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `a failed withdrawal keeps the contact and republishes its list`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        sut.loadContacts()
        whenever(pubkyService.removeContact(VALID_CONTACT_KEY_A))
            .thenAnswer { throw AppError(PubkyContactError.WithdrawalFailed) }

        assertSame(PubkyContactError.WithdrawalFailed, sut.removeContact(VALID_CONTACT_KEY_A).exceptionOrNull())

        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        verify(privatePaykitRepo).republishSavedContactEndpoints(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `a deletion refused for a subscription republishes nothing`() = test {
        authenticateForTesting()
        whenever(pubkyService.removeContact(VALID_CONTACT_KEY_A))
            .thenAnswer { throw AppError(PubkyContactError.ActiveSubscription) }

        sut.removeContact(VALID_CONTACT_KEY_A)

        verify(privatePaykitRepo, never()).republishSavedContactEndpoints(any())
    }

    @Test
    fun `a contact whose removal fails keeps its screen lookup`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        val heldRead = holdScreenLookup(VALID_CONTACT_KEY_A)
        whenever(pubkyService.removeContact(VALID_CONTACT_KEY_A))
            .thenAnswer { throw AppError(PubkyContactError.ActiveSubscription) }
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        assertSame(PubkyContactError.ActiveSubscription, sut.removeContact(VALID_CONTACT_KEY_A).exceptionOrNull())
        heldRead.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice", "Hi")))
        resolve.await()

        assertEquals(listOf("Alice" to "Hi"), sut.contacts.value.map { it.name to it.bio })
    }

    @Test
    fun `a screen lookup of a removed contact never replaces the profile the contact is added back with`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        val newRead = createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice", "New"))
        val oldRead = holdScreenLookup(VALID_CONTACT_KEY_A, laterRead = newRead)
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        sut.removeContact(VALID_CONTACT_KEY_A).getOrThrow()
        sut.addContact(VALID_CONTACT_KEY_A).getOrThrow()
        oldRead.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice", "Old")))
        resolve.await()
        assertEquals(listOf("Alice" to "New"), sut.contacts.value.map { it.name to it.bio })
        sut.loadContacts()

        assertEquals(
            listOf("Alice" to "New"),
            sut.contacts.value.map { it.name to it.bio },
            "A reload shows the profile the contact was added back with",
        )
        verify(pubkyService, times(1)).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)
    }

    @Test
    fun `a screen lookup of a contact a profile deletion removed never replaces the profile it is added back with`() =
        test {
            authenticateForTesting()
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("test_secret")
            val records = listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved"))
            whenever(pubkyService.removeContactsForProfile(records.map { it.publicKey })).thenReturn(records)
            whenever(pubkyService.deletePaykitProfile(any<PaykitProfileDeletionSnapshot>())).thenAnswer {
                throw TestAppError("Offline")
            }
            val newRead = createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice", "New"))
            val oldRead = holdScreenLookup(VALID_CONTACT_KEY_A, laterRead = newRead)
            val deletionStarted = CompletableDeferred<Unit>()
            val finishDeletion = CompletableDeferred<Unit>()
            whenever(pubkyService.contactRecords()).doSuspendableAnswer {
                if (deletionStarted.complete(Unit)) finishDeletion.await()
                records
            }
            val deletion = async { sut.deleteProfile() }
            deletionStarted.await()
            sut.loadContacts()
            val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }
            verify(pubkyService).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive)

            finishDeletion.complete(Unit)
            assertTrue(deletion.await().isFailure)
            assertNotNull(sut.publicKey.value)
            assertTrue(sut.contacts.value.isEmpty())
            sut.addContact(VALID_CONTACT_KEY_A).getOrThrow()
            oldRead.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice", "Old")))
            resolve.await()
            sut.loadContacts()

            assertEquals(listOf("Alice" to "New"), sut.contacts.value.map { it.name to it.bio })
        }

    @Test
    fun `a screen lookup that returns after its contact was removed applies nothing`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        val heldRead = holdScreenLookup(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        sut.removeContact(VALID_CONTACT_KEY_A).getOrThrow()
        heldRead.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice", "Hi")))
        resolve.await()

        assertTrue(sut.contacts.value.isEmpty())
        sut.loadContacts()
        assertEquals(
            listOf("Saved" to ""),
            sut.contacts.value.map { it.name to it.bio },
            "A contact saved again shows no profile the removed contact's lookup left behind",
        )
    }

    @Test
    fun `a screen lookup outlives a refresh that a later contact load replaces`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        val lookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive))
            .doSuspendableAnswer { lookup.await() }
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved"), createContactRecord(VALID_CONTACT_KEY_B, "Bob")),
        )
        sut.loadContacts()
        val joined = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        assertFalse(resolve.isCompleted)
        assertFalse(joined.isCompleted)
        lookup.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice", bio = "Hi")))
        listOf(resolve, joined).awaitAll()
        assertEquals(listOf("Alice" to "Hi", "Bob" to ""), sut.contacts.value.map { it.name to it.bio })
        verify(pubkyService, times(1)).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive)
    }

    @Test
    fun `a background refresh updates the contact list in sorted batches and applies the last one when it ends`() =
        test {
            authenticateForTesting()
            val keys = List(BATCHED_CONTACTS) { "pubkybatched-contact-$it" }
            val names = keys.indices.map { "Friend ${'A' + BATCHED_CONTACTS - it}" }
            whenever(pubkyService.contactRecords()).thenReturn(keys.map { createContactRecord(it, "Saved $it") })
            keys.forEachIndexed { index, key ->
                whenever(pubkyService.resolveContactProfile(key, true, PaykitReadLane.Bulk)).doSuspendableAnswer {
                    delay(BATCHED_LOOKUP_INTERVAL * index)
                    createResolution(key, paykitProfile = createPaykitProfile(names[index]))
                }
            }
            sut.loadContacts()
            val updates = mutableListOf<List<String>>()
            backgroundScope.launch { sut.contacts.collect { list -> updates += list.map { it.name } } }
            val start = currentTime

            advanceUntilIdle()

            assertEquals(BATCHED_LOOKUP_INTERVAL.inWholeMilliseconds * (BATCHED_CONTACTS - 1), currentTime - start)
            val refreshUpdates = updates.drop(1)
            assertTrue(refreshUpdates.size in 1..BATCHED_CONTACTS / 4, "updates: ${refreshUpdates.size}")
            assertTrue(refreshUpdates.all { it == it.sortedBy { name -> name.lowercase() } })
            assertEquals(names.sortedBy { it.lowercase() }, sut.contacts.value.map { it.name })
        }

    @Test
    fun `a refresh batch overtaken by a sign-out or an identity change is dropped`() = test {
        listOf("sign-out", "identity change").forEachCase({ it }) { case ->
            resetForCase()
            authenticateForTesting()
            val records = listOf(
                createContactRecord(VALID_CONTACT_KEY_A, "Saved A"),
                createContactRecord(VALID_CONTACT_KEY_B, "Saved B"),
            )
            whenever(pubkyService.contactRecords()).thenReturn(records)
            whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
                .thenReturn(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice")))
                .doSuspendableAnswer { awaitCancellation() }
            val slowLookup = CompletableDeferred<Unit>()
            whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_B, true, PaykitReadLane.Bulk))
                .doSuspendableAnswer {
                    withContext(NonCancellable) { slowLookup.await() }
                    null
                }
            sut.loadContacts()
            assertEquals(listOf("Saved A", "Saved B"), sut.contacts.value.map { it.name }, case)

            if (case == "sign-out") {
                sut.wipeLocalState()
                authenticateForTesting()
                whenever(pubkyService.contactRecords()).thenReturn(records)
                sut.loadContacts()
            } else {
                val ringPubky = stubRingCredential()
                whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
                assertTrue(sut.adoptRingIdentity(ringPubky).isSuccess, case)
            }
            advanceTimeBy(PubkyRepo.CONTACT_REFRESH_BATCH_WINDOW)
            runCurrent()

            assertEquals(listOf("Saved A", "Saved B"), sut.contacts.value.map { it.name }, case)
            slowLookup.complete(Unit)
        }
    }

    @Test
    fun `resolvePendingContactProfile applies a profile the refresh found but has not applied yet`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(createContactRecord(VALID_CONTACT_KEY_A, "Saved"), createContactRecord(VALID_CONTACT_KEY_B, "Bob")),
        )
        val alice = createPaykitProfile("Alice", bio = "Hello", image = "pubky://a")
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .thenReturn(createResolution(VALID_CONTACT_KEY_A, paykitProfile = alice))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_B, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { awaitCancellation() }
        sut.loadContacts()
        assertEquals(listOf("Bob", "Saved"), sut.contacts.value.map { it.name })

        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)

        assertEquals(
            listOf(Triple("Alice", "Hello", "pubky://a"), Triple("Bob", "", null)),
            sut.contacts.value.map { Triple(it.name, it.bio, it.imageUrl) },
        )
        verify(pubkyService, never()).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Interactive)
    }

    @Test
    fun `repeated contact loads share one background profile refresh`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A)))
        val lookup = CompletableDeferred<ProfileResolution?>()
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .doSuspendableAnswer { lookup.await() }

        sut.loadContacts()
        sut.loadContacts()
        lookup.complete(createResolution(VALID_CONTACT_KEY_A, paykitProfile = createPaykitProfile("Alice")))

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(1)).resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)
    }

    @Test
    fun `loadContacts should treat empty SDK contact records as empty`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords()).thenReturn(emptyList())

        sut.loadContacts()

        assertTrue(sut.contacts.value.isEmpty())
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `fetchContactProfile should return paykit profile when available`() = test {
        val contactKey = VALID_CONTACT_KEY_A
        whenever(pubkyService.resolveContactProfile(contactKey, true))
            .thenReturn(createResolution(contactKey, paykitProfile = createPaykitProfile("Bob", bio = "Bio")))

        val result = sut.fetchContactProfile(contactKey)

        assertTrue(result.isSuccess)
        assertEquals("Bob", result.getOrNull()?.name)
        assertEquals("Bio", result.getOrNull()?.bio)
        verify(pubkyService).resolveContactProfile(contactKey, true)
    }

    @Test
    fun `fetchContactProfile should use pubky profile fallback when SDK resolves one`() = test {
        val contactKey = VALID_CONTACT_KEY_A
        val contactProfile = createPubkyProfile(name = "Bob", bio = "Bio")
        whenever(pubkyService.resolveContactProfile(contactKey, true))
            .thenReturn(createResolution(contactKey, pubkyProfile = contactProfile))

        val result = sut.fetchContactProfile(contactKey)

        assertTrue(result.isSuccess)
        assertEquals("Bob", result.getOrNull()?.name)
    }

    @Test
    fun `fetchContactProfile should fall back to placeholder when remote profile is missing`() = test {
        val contactKey = VALID_CONTACT_KEY_A
        whenever(pubkyService.resolveContactProfile(contactKey, true)).thenReturn(null)

        val result = sut.fetchContactProfile(contactKey)

        assertTrue(result.isSuccess)
        assertEquals(PubkyProfile.placeholder(contactKey), result.getOrNull())
    }

    @Test
    fun `fetchContactProfile should fail for invalid pubky format`() = test {
        val result = sut.fetchContactProfile("pubkyinvalid-short")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is PubkyContactError.InvalidFormat)
    }

    @Test
    fun `addContact should fail when adding current pubky`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        val result = sut.addContact(VALID_SELF_KEY)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is PubkyContactError.CannotAddSelf)
    }

    @Test
    fun `uploadAvatar should publish avatar through Paykit SDK`() = test {
        val session = "test_session"
        val currentPublicKey = "pubkyalice"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(pubkyService.uploadPubkyAppAvatar(any(), any(), any())).thenReturn("pubky://avatar")

        authenticateForTesting(publicKey = currentPublicKey, secret = session, profileName = "Alice")

        val result = sut.uploadAvatar(byteArrayOf(1, 2, 3))

        assertTrue(result.isSuccess)
        assertEquals("pubky://avatar", result.getOrNull())
        verifyBlocking(pubkyService) { uploadPubkyAppAvatar(any(), any(), any()) }
    }

    @Test
    fun `uploadAvatar should fail when session is missing`() = test {
        val currentPublicKey = "pubkyalice"
        val session = "test_session"

        authenticateForTesting(publicKey = currentPublicKey, secret = session, profileName = "Alice")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)

        val result = sut.uploadAvatar(byteArrayOf(1, 2, 3))

        assertTrue(result.isFailure)
        verifyBlocking(pubkyService, never()) { uploadPubkyAppAvatar(any(), any(), any()) }
    }

    @Test
    fun `signOut should clear contacts`() = test {
        authenticateForTesting()
        val contactKey = "pubkycontact4"
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(createContactRecord(contactKey, profile = createPaykitProfile("Charlie"))),
        )

        sut.loadContacts()
        assertEquals(1, sut.contacts.value.size)

        sut.signOut()

        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `signOut should clear pending import`() = test {
        authenticateForTesting()
        val publicKey = checkNotNull(sut.publicKey.value)
        val pendingContactKey = "pubkypending-contact"
        whenever(pubkyService.getContacts(publicKey)).thenReturn(listOf(pendingContactKey))
        stubFollowLookup(pendingContactKey, "Pending Contact")

        sut.prepareImport()
        assertNotNull(sut.pendingImportProfile.value)
        assertEquals(1, sut.pendingImportContacts.value.size)

        sut.signOut()

        assertNull(sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `wipeLocalState should clear pubky state without server sign out`() = test {
        authenticateForTesting()
        clearInvocations(pubkyStore)
        val contact = PubkyProfile(
            publicKey = "pubkycontact4",
            name = "Charlie",
            bio = "",
            imageUrl = null,
            links = emptyList(),
            tags = emptyList(),
            status = null,
        )
        sut.addContact(contact.publicKey, existingProfile = contact)

        sut.wipeLocalState()

        assertNull(sut.publicKey.value)
        assertNull(sut.profile.value)
        assertTrue(sut.contacts.value.isEmpty())
        assertFalse(sut.isAuthenticated.value)
        verify(pubkyService, never()).signOut()
        verifyBlocking(pubkyService) { forgetSessionAccess() }
        verifyBlocking(pubkyStore) { reset() }
    }

    @Test
    fun `loadContacts should use contact label when profile is unavailable`() = test {
        authenticateForTesting()
        val contactKey = "pubkyabc123"
        whenever(pubkyService.contactRecords())
            .thenReturn(listOf(createContactRecord(contactKey, label = "Extracted")))
        whenever(pubkyService.resolveContactProfile(contactKey, true, PaykitReadLane.Bulk)).thenReturn(null)

        sut.loadContacts()

        assertEquals("Extracted", sut.contacts.value.first().name)
        assertEquals(contactKey, sut.contacts.value.first().publicKey)
    }

    @Test
    fun `loadContacts should use contact label when paykit profile has blank name`() = test {
        authenticateForTesting()
        val contactKey = "pubkyblankprofile"
        whenever(pubkyService.contactRecords())
            .thenReturn(
                listOf(
                    createContactRecord(
                        contactKey,
                        label = "Extracted",
                        profile = createPaykitProfile(name = "", bio = "Bio", image = "pubky://avatar"),
                    ),
                ),
            )

        sut.loadContacts()

        val contact = sut.contacts.value.first()
        assertEquals("Extracted", contact.name)
        assertEquals("Bio", contact.bio)
        assertEquals("pubky://avatar", contact.imageUrl)
    }

    @Test
    fun `loadContacts should replace legacy placeholder label when profile is unavailable`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords())
            .thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, label = "pubky…yw5xy")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)).thenReturn(null)

        sut.loadContacts()

        val contact = sut.contacts.value.first()
        assertEquals("3rsd...w5xy", contact.name)
        assertEquals(VALID_CONTACT_KEY_A, contact.publicKey)
    }

    @Test
    fun `loadContacts should replace legacy placeholder label when paykit profile has blank name`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords())
            .thenReturn(
                listOf(
                    createContactRecord(
                        VALID_CONTACT_KEY_A,
                        label = "pubky…yw5xy",
                        profile = createPaykitProfile(name = "", bio = "Bio", image = "pubky://avatar"),
                    ),
                ),
            )

        sut.loadContacts()

        val contact = sut.contacts.value.first()
        assertEquals("3rsd...w5xy", contact.name)
        assertEquals("Bio", contact.bio)
        assertEquals("pubky://avatar", contact.imageUrl)
    }

    @Test
    fun `loadContacts should replace legacy placeholder label when refreshed profile has blank name`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords())
            .thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, label = "pubky…yw5xy")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk))
            .thenReturn(
                createResolution(
                    VALID_CONTACT_KEY_A,
                    paykitProfile = createPaykitProfile(name = "", bio = "Refreshed bio"),
                ),
            )

        sut.loadContacts()

        val contact = sut.contacts.value.first()
        assertEquals("3rsd...w5xy", contact.name)
        assertEquals("Refreshed bio", contact.bio)
    }

    @Test
    fun `loadContacts should keep label matching legacy placeholder for a different key`() = test {
        authenticateForTesting()
        whenever(pubkyService.contactRecords())
            .thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, label = "pubky…1abcd")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)).thenReturn(null)

        sut.loadContacts()

        assertEquals("pubky…1abcd", sut.contacts.value.first().name)
    }

    @Test
    fun `loadContacts should replace legacy placeholder name in local override while keeping tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyStore.data).thenReturn(
            flowOf(
                PubkyStoreData(
                    ownerPublicKey = VALID_SELF_KEY,
                    contactProfileOverrides = mapOf(
                        VALID_CONTACT_KEY_A to PubkyProfileData(
                            name = "pubky…yw5xy",
                            bio = "",
                            tags = listOf("vip"),
                        ),
                    ),
                ),
            ),
        )
        whenever(pubkyService.contactRecords())
            .thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, label = "pubky…yw5xy")))

        sut.loadContacts()

        val contact = sut.contacts.value.single()
        assertEquals("3rsd...w5xy", contact.name)
        assertEquals(listOf("vip"), contact.tags)
        assertEquals(VALID_CONTACT_KEY_A, contact.publicKey)
    }

    @Test
    fun `loadContacts should keep custom and other-key names in local override with tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyStore.data).thenReturn(
            flowOf(
                PubkyStoreData(
                    ownerPublicKey = VALID_SELF_KEY,
                    contactProfileOverrides = mapOf(
                        VALID_CONTACT_KEY_A to PubkyProfileData(
                            name = "pubky…1abcd",
                            bio = "",
                            tags = listOf("vip"),
                        ),
                        VALID_CONTACT_KEY_B to PubkyProfileData(
                            name = "Alice",
                            bio = "",
                            tags = listOf("work"),
                        ),
                    ),
                ),
            ),
        )
        whenever(pubkyService.contactRecords()).thenReturn(
            listOf(
                createContactRecord(VALID_CONTACT_KEY_A, label = "pubky…1abcd"),
                createContactRecord(VALID_CONTACT_KEY_B, label = "Alice"),
            ),
        )

        sut.loadContacts()

        assertEquals(
            listOf("Alice" to listOf("work"), "pubky…1abcd" to listOf("vip")),
            sut.contacts.value.map { it.name to it.tags },
        )
    }

    @Test
    fun `updateContact should normalize legacy placeholder name before saving while keeping tags`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.contactRecords())
            .thenReturn(listOf(createContactRecord(VALID_CONTACT_KEY_A, label = "pubky…yw5xy")))
        whenever(pubkyService.resolveContactProfile(VALID_CONTACT_KEY_A, true, PaykitReadLane.Bulk)).thenReturn(null)
        sut.loadContacts()

        val signIn = checkNotNull(sut.currentSignIn())
        val result = sut.updateContact(
            signIn = signIn,
            publicKey = VALID_CONTACT_KEY_A,
            name = "pubky…yw5xy",
            bio = "",
            imageUrl = null,
            links = emptyList(),
            tags = listOf("vip"),
        )

        assertTrue(result.isSuccess)
        verify(pubkyService).saveContact(
            eq(VALID_CONTACT_KEY_A),
            eq("3rsd...w5xy"),
            eq(false),
            eq(VALID_SELF_KEY),
            any(),
        )
        val savedOverride = store.data.contactProfileOverrides[VALID_CONTACT_KEY_A]
        assertEquals("3rsd...w5xy", savedOverride?.name)
        assertEquals(listOf("vip"), savedOverride?.tags)
        assertEquals(listOf("3rsd...w5xy" to listOf("vip")), sut.contacts.value.map { it.name to it.tags })
    }

    private suspend fun authenticateForTesting(
        publicKey: String = "test_pk_12345",
        secret: String = "test_secret",
        profileName: String = "Test",
    ) {
        val prefixedPublicKey = publicKey.ensurePubkyPrefixForTest()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(secret)
        whenever { pubkyService.importSession(secret) }.thenReturn(publicKey)
        whenever { pubkyService.fetchPubkyProfileWithRevision(prefixedPublicKey) }
            .thenReturn(createSnapshot(prefixedPublicKey, createPubkyProfile(name = profileName)))
        whenever { pubkyService.resolveContactProfile(prefixedPublicKey, true) }
            .thenReturn(createResolution(prefixedPublicKey, pubkyProfile = createPubkyProfile(name = profileName)))
        whenever { pubkyService.contactRecords() }.thenReturn(emptyList())

        sut.initialize()
    }

    private fun stubSavedSessionRestore(): SavedSessionRestore {
        val restore = SavedSessionRestore()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever { pubkyService.importSession("saved_session") }.doSuspendableAnswer { restore.answer() }
        return restore
    }

    private fun resetForCase() {
        reset(pubkyService, keychain, sharedPubkyClient, imageLoader, pubkyStore, settingsStore)
        profileSetupPending.value = false
        setUp()
    }

    private suspend fun saveNewProfile() =
        sut.saveProfile(name = "New", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)

    private fun assertProfileOutcome(case: ProfileOvertake, data: PubkyStoreData) {
        assertEquals(case.profileName, sut.profile.value?.name, case.name)
        assertEquals(case.profileName, data.cachedName, case.name)
        assertEquals(case.owner, data.cachedProfileOwner, case.name)
        assertEquals(case.owner, data.ownerPublicKey, case.name)
    }

    private fun stubGatedPubkyStore(): GatedPubkyStore {
        val store = GatedPubkyStore()
        whenever { pubkyStore.update(any()) }.doSuspendableAnswer {
            val isGated = store.gateNextUpdate
            if (isGated) {
                store.gateNextUpdate = false
                store.gatedUpdateStarted.complete(Unit)
                store.releaseGatedUpdate.await()
            }
            store.data = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(store.data)
            if (isGated) store.gatedUpdateApplied.complete(Unit)
            Unit
        }
        whenever { pubkyStore.reset() }.thenAnswer {
            store.data = PubkyStoreData()
            Unit
        }
        return store
    }

    private fun gateNextProfileLoadStoreWrite(store: GatedPubkyStore, loadedName: String) {
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }.doSuspendableAnswer {
            store.gateNextUpdate = true
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = loadedName))
        }
    }

    private fun identityHttpClient() = HttpClient(
        MockEngine {
            respond(
                content = """{"signupCode":"test-code","homeserverPubky":"test-homeserver"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    ) {
        install(ContentNegotiation) { json() }
    }

    private fun createPubkyProfile(
        name: String = "Test",
        bio: String = "",
        image: String? = null,
        status: String? = null,
    ) = SdkPubkyProfile(
        name = name,
        bio = bio,
        image = image,
        links = emptyList(),
        status = status,
    )

    private suspend fun stubRingCredential(publicKey: String = VALID_SELF_KEY, secret: String = "ring_secret"): String {
        val ringPubky = publicKey.removePrefix("pubky")
        whenever(sharedPubkyClient.ringCredential(ringPubky)).thenReturn(Result.success(secret))
        whenever(pubkyService.publicKeyFromSecret(secret)).thenReturn(ringPubky)
        return ringPubky
    }

    private suspend fun stubSignupKeys() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("seed words")
        whenever(pubkyService.deriveSecretKey("seed words")).thenReturn("secret")
        whenever(pubkyService.publicKeyFromSecret("secret")).thenReturn(VALID_SELF_KEY)
    }

    private fun ringSignupRequest() = PubkyAuthRequest.parseSignup(
        "pubkyring://signup?hs=homeserver&relay=https%3A%2F%2Frelay.example" +
            "&secret=request&caps=%2Fpub%2Fexample%2F%3Arw&st=invite",
    ).getOrThrow()

    private fun directSignupRequest() = PubkyAuthRequest.parseSignup(
        "pubkyauth://direct_signup?hs=homeserver&st=invite",
    ).getOrThrow()

    private fun paykitRecord(profile: PaykitProfile) = PaykitProfileRecord(
        publicKey = VALID_SELF_KEY,
        profile = profile,
        path = "/pub/paykit/profile.json",
        revision = "paykit-revision",
        updatedAt = "2026-01-01T00:00:00Z",
    )

    private fun createPaykitProfile(
        name: String,
        bio: String = "",
        image: String? = null,
    ) = PubkyProfile(
        publicKey = "",
        name = name,
        bio = bio,
        imageUrl = image,
        links = emptyList(),
        tags = emptyList(),
        status = null,
    ).toProfileData().toPaykitProfile()

    private fun createContactRecord(
        publicKey: String,
        label: String? = null,
        profile: PaykitProfile? = null,
    ) = ContactRecord(
        publicKey = publicKey,
        label = label,
        profile = profile,
        profileFetchedAt = null,
        createdAt = "2026-01-01T00:00:00Z",
        updatedAt = "2026-01-01T00:00:00Z",
        publicContactMarkerStatus = PublicationStatus.NOT_PUBLISHED,
        publicContactPublishedAt = null,
        publicContactRemovedAt = null,
        publicContactLastError = null,
    )

    private fun createSnapshot(publicKey: String, profile: SdkPubkyProfile) = PubkyProfileSnapshot(
        publicKey = publicKey,
        profile = profile,
        revision = "revision-${profile.name}",
        fetchedAt = "2026-01-01T00:00:00Z",
    )

    private fun createResolution(
        publicKey: String,
        paykitProfile: PaykitProfile? = null,
        pubkyProfile: SdkPubkyProfile? = null,
    ) = ProfileResolution(
        publicKey = publicKey,
        source = if (paykitProfile != null) {
            ProfileSource.PAYKIT_PROFILE
        } else {
            ProfileSource.PUBKY_PROFILE
        },
        displayName = paykitProfile?.displayName ?: pubkyProfile?.name,
        imageUri = paykitProfile?.imageUri ?: pubkyProfile?.image,
        paykitProfile = paykitProfile,
        pubkyProfile = pubkyProfile,
        fetchedAt = "2026-01-01T00:00:00Z",
    )

    private fun stubFollowLookup(publicKey: String, name: String) {
        whenever {
            pubkyService.resolveContactProfile(
                publicKey = publicKey,
                allowPubkyProfileFallback = true,
                lane = PaykitReadLane.Interactive,
                timeout = PubkyRepo.IMPORT_FOLLOW_LOOKUP_TIMEOUT,
            )
        }.thenReturn(createResolution(publicKey, paykitProfile = createPaykitProfile(name)))
    }

    private fun holdScreenLookup(
        publicKey: String,
        laterRead: ProfileResolution? = null,
    ): CompletableDeferred<ProfileResolution?> {
        whenever { pubkyService.resolveContactProfile(publicKey, true, PaykitReadLane.Bulk) }
            .doSuspendableAnswer { awaitCancellation() }
        val heldRead = CompletableDeferred<ProfileResolution?>()
        whenever { pubkyService.resolveContactProfile(publicKey, true, PaykitReadLane.Interactive) }
            .doSuspendableAnswer { withContext(NonCancellable) { heldRead.await() } }
            .thenReturn(laterRead)
        return heldRead
    }

    private fun delegateProfileReadsTo(paykit: PaykitSdkService) {
        whenever { pubkyService.resolveContactProfile(any(), any(), any(), anyOrNull()) }.doSuspendableAnswer {
            paykit.resolveContactProfile(it.getArgument(0), it.getArgument(1), it.getArgument(2), it.getArgument(3))
        }
    }
}

private class TestAppError(message: String) : AppError(message)

private class SavedSessionRestore {
    var answer: suspend () -> String = { throw TestAppError("Offline") }
}

private class ProfileOvertake(
    val name: String,
    val profileName: String?,
    val owner: String?,
    val resetReleasesWrite: Boolean = false,
    val overtake: suspend () -> Result<Unit>,
)

private class RingHandoff(
    val name: String,
    val profileName: String?,
    val remoteName: String?,
    val adopted: Boolean,
    val resolves: VerificationMode,
    val handoff: (String) -> PubkyProfile?,
)

private class GatedPubkyStore {
    var data = PubkyStoreData()
    var gateNextUpdate = false
    val gatedUpdateStarted = CompletableDeferred<Unit>()
    val releaseGatedUpdate = CompletableDeferred<Unit>()
    val gatedUpdateApplied = CompletableDeferred<Unit>()
}

private fun String.ensurePubkyPrefixForTest(): String =
    if (startsWith("pubky")) this else "pubky$this"
