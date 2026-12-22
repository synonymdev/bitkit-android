package to.bitkit.repositories

import app.cash.turbine.test
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import com.synonym.bitkitcore.PubkyAuthCompanionClaim
import com.synonym.bitkitcore.PubkyAuthDetails
import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.PubkyGrantSession
import com.synonym.bitkitcore.PubkyProfileSnapshot
import com.synonym.bitkitcore.PubkyProfileUpdate
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import to.bitkit.data.ProfileRemovalScope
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
import to.bitkit.ext.isPubkyTemporarilyUnavailable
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
import to.bitkit.services.PubkyRingAuthTimeoutError
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.forEachCase
import to.bitkit.utils.AppError
import java.io.IOException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import com.synonym.bitkitcore.PubkyProfile as SdkPubkyProfile
import com.synonym.bitkitcore.PubkyProfileLink as CorePubkyProfileLink

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class PubkyRepoTest : BaseUnitTest() {
    companion object {
        // Valid 52-char z-base-32 key (+ "pubky" prefix = 57 chars)
        private const val VALID_CONTACT_KEY_A = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val VALID_CONTACT_KEY_B = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val VALID_SELF_KEY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
    }

    private lateinit var sut: PubkyRepo

    private val pubkyService = mock<PubkyService>()
    private val paykitWalletService = mock<PaykitWalletService>()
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
        whenever(pubkyService.currentPublicKey()).thenReturn(VALID_SELF_KEY)
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }.doSuspendableAnswer {
            val update = it.getArgument<PubkyProfileUpdate>(0)
            PubkyProfileSnapshot(
                publicKey = VALID_SELF_KEY,
                profile = SdkPubkyProfile(update.name.orEmpty(), update.bio, update.image, update.links, null),
                revision = "revision",
                fetchedAt = "0",
            )
        }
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
        sut = createSut()
    }

    private fun createSut(
        httpClient: HttpClient = mock(),
        ioDispatcher: CoroutineDispatcher = testDispatcher,
    ) = PubkyRepo(
        ioDispatcher = ioDispatcher,
        pubkyService = pubkyService,
        keychain = keychain,
        sharedPubkyClient = sharedPubkyClient,
        imageLoader = imageLoader,
        imageCacheEpoch = imageCacheEpoch,
        pubkyStore = pubkyStore,
        settingsStore = settingsStore,
        httpClient = httpClient,
        paykitWalletService = paykitWalletService,
        profileRemovalStore = profileRemovalStore,
    )

    private fun stubAdoptedRingSource() {
        adoptedSource = SharedPubkyContract.RING_SOURCE_PREFIX + VALID_SELF_KEY.removePrefix("pubky")
    }

    @Test
    fun `initial state should have no public key`() = test {
        assertNull(sut.publicKey.value)
        assertFalse(sut.isAuthenticated.value)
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
        val claim = PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1).wireValue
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
        val claim = PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1).wireValue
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
    fun `initialize should keep an adopted identity when the ring listing fails`() = test {
        stubAdoptedRingSource()
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.failure(TestAppError("Unavailable")))

        sut.initialize()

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
            throw PubkyException.Transport("controlled unavailable re-import")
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
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(createProfileCopy("Old"))
        val retryPublished = CompletableDeferred<Unit>()
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.Identity("Missing capabilities") }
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
            throw PubkyException.Transport("offline")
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
            throw PubkyException.Transport("offline")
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
            throw PubkyException.Transport("offline")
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
    fun `awaitInitialization completes without identity after startup failure`() = test {
        whenever(pubkyService.initialize()).thenAnswer { throw TestAppError("Startup failed") }
        val repo = createSut()

        repo.awaitInitialization()

        assertNull(repo.publicKey.value)
        assertFalse(repo.sessionRestorationFailed.value)
        verify(pubkyService, never()).importSession(any())
    }

    @Test
    fun `saved identity guard rejects missing and unreadable credentials`() = test {
        assertNull(sut.savedIdentityGuard())
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { throw TestAppError("Unavailable") }
        assertNull(sut.savedIdentityGuard())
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
    fun `refreshSessionIfPossible should return false when local secret key is missing`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)

        val result = sut.refreshSessionIfPossible()

        assertEquals(false, result.getOrNull())
        assertNull(sut.publicKey.value)
        assertFalse(sut.isAuthenticated.value)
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
    fun `a restore whose service can't start clears the old identity and fails without signing in`() = test {
        whenever(pubkyService.initialize()).thenAnswer { throw TestAppError("Startup failed") }
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        val repo = createSut()
        repo.awaitInitialization()
        val version = repo.backupStateVersion.value

        val result = repo.restoreSessionBackupState(PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed))

        assertTrue(result.isFailure)
        assertTrue(repo.backupStateVersion.value > version)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(keychain) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
        assertNull(repo.publicKey.value)
    }

    @Test
    fun `an external session restore succeeds although the service can't start`() = test {
        whenever(pubkyService.initialize()).thenAnswer { throw TestAppError("Startup failed") }
        val repo = createSut()
        repo.awaitInitialization()

        val result = repo.restoreSessionBackupState(PubkySessionBackupV1(kind = PubkySessionBackupKind.ExternalSession))

        assertTrue(result.isSuccess)
        assertNull(repo.publicKey.value)
    }

    @Test
    fun `a teardown clears the public key before the sign-out finishes`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val revoking = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.signOut()).doSuspendableAnswer {
            revoking.complete(Unit)
            release.await()
        }

        val signOut = async { sut.signOut() }
        revoking.await()

        assertNull(sut.publicKey.value)
        assertNull(sut.signIn.value)
        release.complete(Unit)
        assertTrue(signOut.await().isSuccess)
    }

    @Test
    fun `a load started during a Ring adoption waits for the adoption's own load`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        val loading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            loading.complete(Unit)
            release.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Adopted"))
        }
        val adoption = async { sut.adoptRingIdentity(identity) }
        loading.await()

        val load = async { sut.loadProfile() }
        runCurrent()

        assertFalse(load.isCompleted)
        verifyBlocking(pubkyService, times(1)) { fetchPubkyProfileWithRevision(VALID_SELF_KEY) }
        release.complete(Unit)
        assertTrue(adoption.await().isSuccess)
        load.await()
        assertEquals("Adopted", sut.profile.value?.name)
    }

    @Test
    fun `a local seed restore that fails after its sign-in rolls it back and ends signed out`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        whenever(pubkyService.signIn("derived_secret")).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret("derived_secret")).thenAnswer { throw TestAppError("Bad key") }
        whenever(pubkyService.clearSessionAccess()).thenAnswer { throw TestAppError("Keychain busy") }

        val result = sut.restoreSessionBackupState(PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed))

        assertTrue(result.isFailure)
        // Once by the restore's teardown, once by the rollback.
        verifyBlocking(pubkyService, times(2)) { clearSessionAccess() }
        verifyBlocking(keychain, times(2)) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain, times(2)) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
        assertNull(sut.publicKey.value)
        assertNull(sut.signIn.value)
    }

    @Test
    fun `a teardown's backup state notice sees the keys and signed-in state already cleared`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val deleted = mutableSetOf<String>()
        whenever(keychain.delete(any())).thenAnswer {
            deleted += it.getArgument<String>(0)
            Unit
        }
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sut.backupStateVersion.drop(1).collect {
                seen += Keychain.Key.PUBKY_SECRET_KEY.name in deleted && sut.profile.value == null &&
                    sut.publicKey.value == null
            }
        }

        assertTrue(sut.signOut().isSuccess)

        assertTrue(seen.isNotEmpty())
        assertTrue(seen.all { it })
    }

    @Test
    fun `a load started while a Ring adoption caches its handed-off profile waits for it`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        var armed = false
        val caching = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyStore.update(any())).doSuspendableAnswer {
            if (armed) {
                armed = false
                caching.complete(Unit)
                release.await()
            }
            Unit
        }
        val handoff = PubkyProfile.forDisplay(identity, name = "Ring Profile", imageUrl = null)
        val adoption = async {
            sut.adoptRingIdentity(identity) {
                armed = true
                handoff
            }
        }
        caching.await()

        val load = async { sut.loadProfile() }
        runCurrent()

        assertFalse(load.isCompleted)
        verifyBlocking(pubkyService, never()) { fetchPubkyProfileWithRevision(VALID_SELF_KEY) }
        release.complete(Unit)
        assertTrue(adoption.await().isSuccess)
        load.await()
    }

    @Test
    fun `a local seed restore cancelled during its teardown signs nothing in`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        val clearing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.clearSessionAccess()).doSuspendableAnswer {
            clearing.complete(Unit)
            release.await()
        }
        val backup = PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed)
        val restore = async { sut.restoreSessionBackupState(backup) }
        clearing.await()

        restore.cancel()
        release.complete(Unit)
        restore.join()

        verifyBlocking(pubkyService, never()) { signIn("derived_secret") }
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `a local seed restore cancelled during its sign-in still completes it`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        whenever(pubkyService.publicKeyFromSecret("derived_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val signingIn = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("derived_secret")).doSuspendableAnswer {
            signingIn.complete(Unit)
            release.await()
        }
        val backup = PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed)
        val restore = async { sut.restoreSessionBackupState(backup) }
        signingIn.await()

        restore.cancel()
        release.complete(Unit)
        restore.join()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService, times(1)) { clearSessionAccess() }
    }

    @Test
    fun `restoreSessionBackupState stops the Paykit wallet before it switches identity`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        sut.restoreSessionBackupState(null).getOrThrow()

        val order = inOrder(paykitWalletService, pubkyService)
        order.verify(paykitWalletService).signOut()
        order.verify(pubkyService).clearSessionAccess()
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

    private suspend fun stubRingCredential(publicKey: String = VALID_SELF_KEY, secret: String = "ring_secret"): String {
        val ringPubky = publicKey.removePrefix("pubky")
        whenever(sharedPubkyClient.ringCredential(ringPubky)).thenReturn(Result.success(secret))
        whenever(pubkyService.publicKeyFromSecret(secret)).thenReturn(ringPubky)
        return ringPubky
    }

    private fun directSignupRequest() = PubkyAuthRequest.parseSignup(
        "pubkyauth://direct_signup?hs=homeserver&st=invite",
    ).getOrThrow()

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
    fun `deleteProfile deletes the pubky app profile of a wallet identity`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        sut.deleteProfile()

        verifyBlocking(pubkyService) { deletePubkyProfile("revision-Test", VALID_SELF_KEY) }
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
    fun `hasSecretKey reports no key for a stale local secret and leaves it stored`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val staleSecret = "stale_secret"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(staleSecret)
        whenever(pubkyService.publicKeyFromSecret(staleSecret)).thenReturn(VALID_CONTACT_KEY_A.removePrefix("pubky"))
        val backupVersion = sut.backupStateVersion.value

        val result = sut.hasSecretKey()

        assertFalse(result)
        assertEquals(backupVersion, sut.backupStateVersion.value)
        verifyBlocking(keychain, never()) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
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
        val order = inOrder(paykitWalletService, pubkyService)
        order.verify(paykitWalletService).signOut()
        order.verify(pubkyService).signOut()
    }

    @Test
    fun `a sign-out the user asks for removes the paykit v0_1 endpoints before it revokes the session`() =
        test {
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            clearInvocations(pubkyService)

            sut.signOut()

            val order = inOrder(pubkyService)
            order.verifyBlocking(pubkyService) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
            order.verifyBlocking(pubkyService) { signOut() }
        }

    @Test
    fun `the Ring picker names an identity from Bitkit's copy only when pubky_app has no profile`() = test {
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(createProfileCopy("Copy"))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        assertEquals("Copy", sut.fetchDisplayProfile(VALID_SELF_KEY).getOrThrow()?.name)

        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Published")))
        assertEquals("Published", sut.fetchDisplayProfile(VALID_SELF_KEY).getOrThrow()?.name)

        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `a paykit v0_1 removal that fails at sign-out is retried by the next sign-in, not by a launch`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        var session: String? = "saved_session"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever { keychain.delete(Keychain.Key.PAYKIT_SESSION.name) }.thenAnswer {
            session = null
            Unit
        }
        whenever(pubkyService.importSession(any())).thenReturn(VALID_SELF_KEY)
        whenever { pubkyStore.reset() }.thenAnswer {
            stored.value = PubkyStoreData(legacyPaykitEndpointsRemoved = stored.value.legacyPaykitEndpointsRemoved)
            Unit
        }
        var offline = true
        whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer {
            if (offline) throw TestAppError("offline")
        }
        sut = createSut()
        advanceUntilIdle()

        assertTrue(sut.signOut().isSuccess)

        assertNull(sut.publicKey.value)
        assertTrue(stored.value.legacyPaykitEndpointsRemoved.isEmpty())
        offline = false
        sut = createSut()
        advanceUntilIdle()
        // Startup and the sign-out: the next launch has no session to try with.
        verifyBlocking(pubkyService, times(2)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }

        session = "new_session"
        sut = createSut()
        advanceUntilIdle()
        verifyBlocking(pubkyService, times(3)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        assertEquals(setOf(VALID_SELF_KEY), stored.value.legacyPaykitEndpointsRemoved)
    }

    @Test
    fun `a sign-out that doesn't finish its paykit v0_1 removal has the next sign-in run it again`() = test {
        val removedOnce = setOf("other", VALID_SELF_KEY)
        listOf<Triple<String, suspend () -> Unit, Set<String>>>(
            Triple("homeserver refuses", { throw TestAppError("offline") }, setOf("other")),
            Triple("homeserver never answers", { awaitCancellation() }, setOf("other")),
            Triple("removal finishes", {}, removedOnce),
        ).forEachCase({ it.first }) { (case, answer, expected) ->
            resetForCase()
            val stored = MutableStateFlow(PubkyStoreData(legacyPaykitEndpointsRemoved = removedOnce))
            whenever(pubkyStore.data).thenReturn(stored)
            whenever { pubkyStore.update(any()) }.thenAnswer {
                stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
                Unit
            }
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer { answer() }

            assertTrue(sut.signOut().isSuccess, case)

            assertEquals(expected, stored.value.legacyPaykitEndpointsRemoved, case)
        }
    }

    @Test
    fun `signOut still signs out when the Paykit wallet fails to stop`() = test {
        authenticateForTesting()
        whenever(paykitWalletService.signOut()).thenAnswer { throw TestAppError("store") }

        val result = sut.signOut()

        assertTrue(result.isSuccess)
        verifyBlocking(paykitWalletService) { signOut() }
        verifyBlocking(keychain, atLeastOnce()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        assertNull(sut.signIn.value)
    }

    @Test
    fun `signOut ends on this phone within seconds whatever the network does`() = test {
        val cases = listOf<Triple<String, suspend () -> Unit, suspend () -> Unit>>(
            Triple("homeserver refuses", { throw TestAppError("offline") }, {}),
            Triple("homeserver never answers", { awaitCancellation() }, {}),
            Triple("wallet never stops", {}, { awaitCancellation() }),
        )
        cases.forEachCase({ it.first }) { (case, answer, stopWallet) ->
            resetForCase()
            clearInvocations(paykitWalletService)
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            whenever(paykitWalletService.signOut()).doSuspendableAnswer { stopWallet() }
            val startedAt = currentTime
            whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer { answer() }
            whenever(pubkyService.signOut()).doSuspendableAnswer { answer() }

            val result = sut.signOut()

            assertTrue(result.isSuccess, case)
            assertTrue(currentTime - startedAt <= 5_000, case)
            assertNull(sut.publicKey.value, case)
            assertNull(sut.signIn.value, case)
            verifyBlocking(pubkyService) { clearSessionAccess() }
            verifyBlocking(paykitWalletService) { signOut() }
            verifyBlocking(keychain, atLeastOnce()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        }
    }

    @Test
    fun `signOut fails while the profile key can't be deleted and the next one finishes it`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        clearInvocations(pubkyStore)
        var isKeychainAvailable = false
        whenever { pubkyService.clearSessionAccess() }.thenAnswer {
            if (!isKeychainAvailable) throw TestAppError("Keychain unavailable")
        }
        whenever { keychain.delete(any()) }.thenAnswer {
            if (!isKeychainAvailable) throw TestAppError("Keychain unavailable")
        }

        assertTrue(sut.signOut().isFailure, "Disconnect reported success with the profile key still stored")
        assertTrue(sut.forgetUnrestoredIdentity().isFailure)
        verify(pubkyStore, never()).reset()

        isKeychainAvailable = true
        assertEquals(true, sut.forgetUnrestoredIdentity().getOrThrow())
        verify(pubkyStore).reset()
        assertNull(sut.signIn.value)
    }

    @Test
    fun `a profile removal an earlier build never finished holds back neither restore nor disconnect`() = test {
        val attempt = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(attempt, ProfileRemovalScope.PROFILE) { profileRemovalStore.begin(attempt) }

        authenticateForTesting(publicKey = VALID_SELF_KEY)

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.signOut().isSuccess)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `forgetUnrestoredIdentity needs no homeserver`() = test {
        whenever(pubkyService.signOut()).doSuspendableAnswer { awaitCancellation() }
        whenever { pubkyService.removeLegacyPaymentEndpoints(any()) }.doSuspendableAnswer { awaitCancellation() }

        assertTrue(sut.forgetUnrestoredIdentity().getOrThrow())

        verifyBlocking(pubkyService) { clearSessionAccess() }
        verifyBlocking(pubkyService, never()) { signOut() }
        verifyBlocking(keychain, atLeastOnce()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
    }

    @Test
    fun `ensureDispatchSession backs up a replaced session only`() = test {
        val version = sut.backupStateVersion.value
        whenever(pubkyService.ensureDispatchSession("secret")).thenReturn(false, true)

        assertTrue(sut.ensureDispatchSession("secret") { true }.isSuccess)
        assertEquals(version, sut.backupStateVersion.value)
        assertTrue(sut.ensureDispatchSession("secret") { true }.isSuccess)
        assertEquals(version + 1, sut.backupStateVersion.value)
    }

    @Test
    fun `ensureDispatchSession signs in nothing once its start is no longer current`() = test {
        assertTrue(sut.ensureDispatchSession("secret") { false }.isSuccess)

        verifyBlocking(pubkyService, never()) { ensureDispatchSession(any()) }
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
    fun `adoptRingIdentity clears the pubky image disk cache`() = test {
        val diskCache = mock<DiskCache>()
        whenever(imageLoader.diskCache).thenReturn(diskCache)
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)

        assertTrue(sut.adoptRingIdentity(ringPubky).isSuccess)

        verify(diskCache).clear()
    }

    @Test
    fun `signOut should finish clearing state after caller cancellation`() = test {
        val revocationStarted = CompletableDeferred<Unit>()
        val finishRevocation = CompletableDeferred<Unit>()
        authenticateForTesting()
        whenever(pubkyService.signOut()).doSuspendableAnswer {
            revocationStarted.complete(Unit)
            finishRevocation.await()
        }

        val result = async { sut.signOut() }
        revocationStarted.await()
        result.cancel()
        finishRevocation.complete(Unit)
        result.join()

        assertFalse(sut.isAuthenticated.value)
        assertNull(sut.publicKey.value)
        verifyBlocking(keychain, atLeastOnce()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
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
    fun `initialize should clear an adopted identity that is gone from pubky ring`() = test {
        stubAdoptedRingSource()
        whenever(sharedPubkyClient.listRingIdentities())
            .thenReturn(Result.success(persistentListOf(VALID_CONTACT_KEY_A.removePrefix("pubky"))))

        sut.initialize()

        assertTrue(sut.adoptedSourceLost.value)
        verifyBlocking(pubkyService) { clearSessionAccess() }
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
    fun `a restored identity removes its paykit v0_1 endpoints once and remembers it`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        sut = createSut()

        sut.initialize()
        sut.restoreSessionIfNeeded()

        verifyBlocking(pubkyService, times(1)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        assertEquals(setOf(VALID_SELF_KEY), stored.value.legacyPaykitEndpointsRemoved)
    }

    @Test
    fun `removing paykit v0_1 endpoints with no identity signed in reports that nothing ran`() = test {
        sut.awaitInitialization()

        assertEquals(false, sut.removeLegacyPaymentEndpoints().getOrThrow())
        verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(any()) }
    }

    @Test
    fun `a paykit v0_1 removal that outlives its sign-in is not remembered`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        val removing = CompletableDeferred<Unit>()
        val finishRemoval = CompletableDeferred<Unit>()
        whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer {
            if (!removing.isCompleted) {
                removing.complete(Unit)
                finishRemoval.await()
            }
        }
        sut = createSut()

        val restore = async { sut.initialize() }
        removing.await()
        sut.signOut()
        finishRemoval.complete(Unit)
        restore.await()

        assertTrue(stored.value.legacyPaykitEndpointsRemoved.isEmpty())
    }

    @Test
    fun `a paykit v0_1 removal whose sign-in ends while it is recorded is not remembered`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        var armed = false
        val recording = CompletableDeferred<Unit>()
        val finishRecording = CompletableDeferred<Unit>()
        whenever { pubkyStore.update(any()) }.doSuspendableAnswer {
            if (armed) {
                armed = false
                recording.complete(Unit)
                finishRecording.await()
            }
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer { armed = true }
        sut = createSut()

        val restore = async { sut.initialize() }
        recording.await()
        sut.signOut()
        finishRecording.complete(Unit)
        restore.await()

        assertTrue(stored.value.legacyPaykitEndpointsRemoved.isEmpty())
    }

    @Test
    fun `createIdentity succeeds when recording its paykit v0_1 removal fails and leaves it owed`() = test {
        val stored = failLegacyRemovalRecording()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertTrue(result.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        assertTrue(stored.value.legacyPaykitEndpointsRemoved.isEmpty())
    }

    @Test
    fun `adoptRingIdentity succeeds when recording its paykit v0_1 removal fails and leaves it owed`() = test {
        val stored = failLegacyRemovalRecording()
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)

        val result = sut.adoptRingIdentity(ringPubky)

        assertTrue(result.isSuccess)
        assertTrue(sut.isAuthenticated.value)
        verifyBlocking(pubkyService) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        assertTrue(stored.value.legacyPaykitEndpointsRemoved.isEmpty())
    }

    private suspend fun failLegacyRemovalRecording(): MutableStateFlow<PubkyStoreData> {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            val updated = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            if (updated.legacyPaykitEndpointsRemoved != stored.value.legacyPaykitEndpointsRemoved) {
                throw IOException("Store write failed")
            }
            stored.value = updated
            Unit
        }
        return stored
    }

    @Test
    fun `removing paykit v0_1 endpoints restores a deferred session first`() = test {
        val restore = stubSavedSessionRestore()
        sut.initialize()
        assertNull(sut.publicKey.value)
        restore.answer = { VALID_SELF_KEY }

        assertEquals(true, sut.removeLegacyPaymentEndpoints().getOrThrow())
        advanceUntilIdle()

        // A wipe calls this, so the restore starts no profile load and no second removal.
        verifyBlocking(pubkyService, times(1)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        verifyBlocking(pubkyService, never()) { fetchPubkyProfileWithRevision(any()) }
    }

    @Test
    fun `a wipe retried after a restart removes the paykit v0_1 endpoints with the saved session`() = test {
        val attempt = UUID.randomUUID().toString()
        profileRemovalStore.withAccess(attempt, ProfileRemovalScope.WALLET_WIPE) { profileRemovalStore.begin(attempt) }
        stubSavedSessionRestore().answer = { VALID_SELF_KEY }
        sut.initialize()
        assertFalse(sut.restoreSessionIfNeeded())
        assertNull(sut.publicKey.value)

        assertEquals(true, sut.removeLegacyPaymentEndpoints().getOrThrow())

        verifyBlocking(pubkyService) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
    }

    @Test
    fun `removing paykit v0_1 endpoints during a Ring adoption leaves them`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        val loading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            loading.complete(Unit)
            release.await()
            throw TestAppError("Profile load failed")
        }
        val adoption = async { sut.adoptRingIdentity(identity) }
        loading.await()

        // The adopted identity shows, but its adoption may still roll back.
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertEquals(false, sut.removeLegacyPaymentEndpoints().getOrThrow())
        verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(any()) }
        release.complete(Unit)
        adoption.await()

        // The adoption survives its failed profile load, so the removal runs once it ends.
        verifyBlocking(pubkyService, times(1)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
    }

    @Test
    fun `a Ring adoption whose rollback throws still ends the adoption`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        var cacheFails = false
        whenever(imageLoader.memoryCache).thenAnswer {
            if (cacheFails) throw TestAppError("Memory cache failed")
            null
        }

        val adoption = sut.adoptRingIdentity(identity) {
            cacheFails = true
            throw TestAppError("Profile handoff failed")
        }
        cacheFails = false
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        assertTrue(adoption.isFailure)
        assertEquals(true, sut.removeLegacyPaymentEndpoints().getOrThrow())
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
    fun `awaitIdentityReady waits for an in-flight adoption`() = test {
        sut.awaitInitialization()
        var session: String? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        val ringPubky = stubRingCredential()
        val signInStarted = CompletableDeferred<Unit>()
        val finishSignIn = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("ring_secret")).doSuspendableAnswer {
            session = "saved_session"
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
        var session: String? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        val ringPubky = stubRingCredential()
        val signInStarted = CompletableDeferred<Unit>()
        val finishSignIn = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("ring_secret")).doSuspendableAnswer {
            session = "saved_session"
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
    fun `refreshSessionIfPossible should refresh session when local secret key exists`() = test {
        val secretKey = "local_secret"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.signIn(secretKey)).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))

        val result = sut.refreshSessionIfPossible()

        assertEquals(true, result.getOrNull())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.isAuthenticated.value)
    }

    @Test
    fun `wipe drains a missing profile setup update before clearing it`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(null)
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
    fun `a sign-out started during a refresh waits for it and ends signed out`() = test {
        val secretKey = "local_secret"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        assertEquals(true, sut.refreshSessionIfPossible().getOrNull())
        val signingIn = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn(secretKey)).doSuspendableAnswer {
            signingIn.complete(Unit)
            release.await()
        }
        val refresh = async { sut.refreshSessionIfPossible() }
        signingIn.await()

        val signOut = async { sut.signOut() }
        runCurrent()
        verifyBlocking(pubkyService, never()) { signOut() }
        release.complete(Unit)

        assertEquals(true, refresh.await().getOrNull())
        assertTrue(signOut.await().isSuccess)
        assertNull(sut.publicKey.value)
        assertNull(sut.signIn.value)
        verifyBlocking(pubkyService) { signOut() }
    }

    @Test
    fun `a refresh started during a sign-out waits for it and the app ends signed out`() = test {
        var secretKey: String? = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer { secretKey }
        whenever(keychain.delete(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer { secretKey = null }
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val revoking = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.signOut()).doSuspendableAnswer {
            revoking.complete(Unit)
            release.await()
        }
        val signOut = async { sut.signOut() }
        revoking.await()

        val refresh = async { sut.refreshSessionIfPossible() }
        runCurrent()
        verifyBlocking(pubkyService, never()) { signIn("local_secret") }
        release.complete(Unit)

        assertTrue(signOut.await().isSuccess)
        assertEquals(false, refresh.await().getOrNull())
        assertNull(sut.publicKey.value)
        assertNull(sut.signIn.value)
        verifyBlocking(pubkyService, never()) { signIn("local_secret") }
    }

    @Test
    fun `a Ring adoption whose profile load its session refuses fails without a refresh`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(createProfileCopy(name = "Copy"))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.Identity("Missing capabilities") }

        assertTrue(sut.adoptRingIdentity(identity).isFailure)

        verifyBlocking(pubkyService, times(1)) { signIn("ring_secret") }
        assertNull(adoptedSource)
        assertNull(sut.signIn.value)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `a restore cancelled during its teardown still leaves the app signed out`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val clearing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.clearSessionAccess()).doSuspendableAnswer {
            clearing.complete(Unit)
            release.await()
        }
        val restore = async { sut.restoreSessionBackupState(null) }
        clearing.await()

        restore.cancel()
        release.complete(Unit)
        restore.join()

        assertNull(sut.signIn.value)
        assertNull(sut.publicKey.value)
        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
    }

    @Test
    fun `a Ring adoption under way shows no sign-in until the adopted one starts`() = test {
        val identity = stubRingCredential()
        val signedIn = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("ring_secret")).doSuspendableAnswer { signedIn.await() }

        val adoption = async { sut.adoptRingIdentity(identity) }
        runCurrent()

        assertNull(sut.signIn.value)
        assertNull(sut.currentSignIn())
        signedIn.complete(Unit)
        assertTrue(adoption.await().isSuccess)
        assertEquals(VALID_SELF_KEY, sut.signIn.value?.publicKey)
        assertEquals(sut.currentSignIn(), sut.signIn.value)
    }

    @Test
    fun `a Ring adoption needs no identity in the app`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val before = checkNotNull(sut.signIn.value)
        val identity = stubRingCredential(publicKey = VALID_CONTACT_KEY_B)

        assertTrue(sut.adoptRingIdentity(identity).isFailure)

        assertEquals(before, sut.signIn.value)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertNull(adoptedSource)
        verifyBlocking(sharedPubkyClient, never()) { ringCredential(any()) }
        verifyBlocking(paykitWalletService, never()) { signOut() }
    }

    @Test
    fun `a Ring adoption cancelled during its sign-in leaves the app signed out with nothing of it left`() = test {
        val identity = stubRingCredential()
        val signingIn = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("ring_secret")).doSuspendableAnswer {
            signingIn.complete(Unit)
            awaitCancellation()
        }
        whenever(pubkyService.currentPublicKey()).thenReturn(null)
        val adoption = async { sut.adoptRingIdentity(identity) }
        signingIn.await()

        adoption.cancelAndJoin()

        assertNull(adoptedSource)
        assertNull(sut.signIn.value)
        assertNull(sut.publicKey.value)
        verifyBlocking(paykitWalletService) { signOut() }
        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_SESSION.name) }
    }

    @Test
    fun `a Ring adoption that fails after its sign-in revokes the session and signs out`() = test {
        val identity = stubRingCredential()
        var session: String? = null
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            session = "installed_session"
            Unit
        }

        val result = sut.adoptRingIdentity(identity) { throw TestAppError("Profile handoff failed") }

        assertTrue(result.isFailure)
        verifyBlocking(pubkyService) { signOut() }
        // The identity may still be live on another device, so its Paykit v0.1 endpoints stay.
        verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(any()) }
        verifyBlocking(paykitWalletService) { signOut() }
        assertNull(adoptedSource)
        assertNull(sut.signIn.value)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `a Ring adoption started before startup runs waits for it`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        // Startup is queued on this dispatcher; the adoption starts on it at once, ahead of startup.
        val startup = StandardTestDispatcher(testScheduler)
        sut = createSut(ioDispatcher = startup)
        var result: Result<Boolean>? = null

        launch(startup, start = CoroutineStart.UNDISPATCHED) { result = sut.adoptRingIdentity(identity) }
        advanceUntilIdle()

        // Startup, finding no saved session, ran first, so it signed nothing out of the adopted identity.
        assertTrue(checkNotNull(result).isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a sign-out started before startup runs waits for it`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Saved")))
        // Startup is queued on this dispatcher; the sign-out starts on it at once, ahead of startup.
        val startup = StandardTestDispatcher(testScheduler)
        sut = createSut(ioDispatcher = startup)
        var result: Result<Unit>? = null

        launch(startup, start = CoroutineStart.UNDISPATCHED) { result = sut.signOut() }
        advanceUntilIdle()

        // Startup restored the saved session first, so the sign-out ended it instead of startup bringing it back.
        assertTrue(checkNotNull(result).isSuccess)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService) { signOut() }
    }

    @Test
    fun `a wipe during a Ring adoption's profile load waits for the adoption to finish`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        val loading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).doSuspendableAnswer {
            loading.complete(Unit)
            release.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Adopted"))
        }
        val adoption = async { sut.adoptRingIdentity(identity) }
        loading.await()

        val wipe = async { sut.wipeLocalState() }
        runCurrent()
        assertFalse(wipe.isCompleted)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        release.complete(Unit)

        assertTrue(adoption.await().isSuccess)
        wipe.await()
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `signing out a Ring identity leaves no Ring source behind`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()

        assertTrue(sut.signOut().isSuccess)

        assertNull(adoptedSource)
    }

    @Test
    fun `a Ring adoption cancelled while it saves its source leaves no source behind`() = test {
        val identity = stubRingCredential()
        whenever(keychain.upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any())).thenAnswer {
            // The write lands, then the caller is cancelled before it returns.
            adoptedSource = it.getArgument(1)
            throw CancellationException("cancelled")
        }

        assertFailsWith<CancellationException> { sut.adoptRingIdentity(identity) }

        assertNull(adoptedSource)
        assertNull(sut.signIn.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `a secret key check cancelled while it derives the key keeps the stored key`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("stored_secret")
        whenever(pubkyService.publicKeyFromSecret("stored_secret"))
            .thenAnswer { throw CancellationException("cancelled") }

        assertFailsWith<CancellationException> { sut.hasSecretKey() }

        verifyBlocking(keychain, never()) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
    }

    @Test
    fun `a failed keychain delete leaves the other deletes and the sign-out to run`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        whenever(keychain.delete(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { throw TestAppError("Keychain busy") }

        sut.wipeLocalState()

        verifyBlocking(keychain) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
        assertNull(adoptedSource)
        assertNull(sut.signIn.value)
    }

    @Test
    fun `a cancelled keychain delete cancels the wipe`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.delete(Keychain.Key.PAYKIT_SESSION.name))
            .thenAnswer { throw CancellationException("cancelled") }

        assertFailsWith<CancellationException> { sut.wipeLocalState() }

        verifyBlocking(keychain, never()) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
    }

    @Test
    fun `a Ring adoption whose source can't be saved leaves the app signed out without signing in`() = test {
        val identity = stubRingCredential()
        whenever(keychain.upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any()))
            .thenAnswer { throw TestAppError("Keychain unavailable") }

        assertTrue(sut.adoptRingIdentity(identity).isFailure)

        assertNull(sut.signIn.value)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `signIn changes for a same-key sign-in, holds across a refresh and clears on sign-out`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val first = checkNotNull(sut.signIn.value)
        assertTrue(sut.signOut().isSuccess)

        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val second = checkNotNull(sut.signIn.value)
        assertEquals(VALID_SELF_KEY, second.publicKey)
        assertNotEquals(first, second)
        assertEquals(second, sut.currentSignIn())

        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("ring_secret")
        assertEquals(true, sut.refreshSessionIfPossible().getOrNull())
        assertEquals(second, sut.signIn.value)

        assertTrue(sut.signOut().isSuccess)
        assertNull(sut.signIn.value)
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

        sut.initialize()
    }

    private fun gateNextProfileLoadStoreWrite(store: GatedPubkyStore, loadedName: String) {
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }.doSuspendableAnswer {
            store.gateNextUpdate = true
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = loadedName))
        }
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

    private fun createSnapshot(publicKey: String, profile: SdkPubkyProfile) = PubkyProfileSnapshot(
        publicKey = publicKey,
        profile = profile,
        revision = "revision-${profile.name}",
        fetchedAt = "2026-01-01T00:00:00Z",
    )

    @Test
    fun `Ring signup registers and authorizes before activating the local session`() = test {
        val events = mutableListOf<String>()
        val registeredSession = mock<PubkyGrantSession>()
        val request = ringSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenAnswer {
            events += "register"
            registeredSession
        }
        whenever(pubkyService.approveRingAuth(requireNotNull(request.authorizationUrl), "secret")).thenAnswer {
            events += "authorize"
        }
        whenever(pubkyService.activateRegisteredIdentity(registeredSession, "secret"))
            .thenAnswer { events += "activate" }

        val result = sut.approveSignupAuth(request)

        assertTrue(result.isSuccess)
        assertEquals(listOf("register", "authorize", "activate"), events)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        assertTrue(profileSetupPending.value)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `Ring signup does not activate the registered session when authorization fails`() = test {
        val registeredSession = mock<PubkyGrantSession>()
        val request = ringSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        whenever(pubkyService.approveRingAuth(requireNotNull(request.authorizationUrl), "secret"))
            .thenThrow(IllegalStateException("authorization failed"))

        assertTrue(sut.approveSignupAuth(request).isFailure)
        verifyBlocking(pubkyService, never()) { activateRegisteredIdentity(any(), any()) }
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
        val registeredSession = mock<PubkyGrantSession>()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        whenever(pubkyService.approveAuth(url, request.capabilities, request.clientId, "secret"))
            .thenAnswer { throw TestAppError("authorization failed") }
            .thenReturn(Unit)

        assertTrue(sut.approveSignupAuth(request).isFailure)
        verifyBlocking(pubkyService, never()) { activateRegisteredIdentity(any(), any()) }
        assertNull(sut.publicKey.value)
        assertFalse(profileSetupPending.value)

        assertTrue(sut.approveSignupAuth(request).isSuccess)
        verifyBlocking(pubkyService) { activateRegisteredIdentity(registeredSession, "secret") }
        verifyBlocking(pubkyService, never()) { approveRingAuth(any(), any()) }
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
    }

    @Test
    fun `grant signup parsing retains SDK validation and homeserver details`() = test {
        val url = "pubkyauth://signup_grant?hs=homeserver&st=invite&cid=shop.pubky.app"
        val details = mock<PubkyAuthDetails>()
        whenever(details.clientId).thenReturn("shop.pubky.app")
        whenever(details.relay).thenReturn("https://relay.example")
        whenever(details.capabilities).thenReturn("/pub/pubky.app/:rw")
        whenever(details.homeserver).thenReturn("pubky_homeserver")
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
        val registeredSession = mock<PubkyGrantSession>()
        val request = ringSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        whenever(pubkyService.approveRingAuth(requireNotNull(request.authorizationUrl), "secret"))
            .thenAnswer { throw AppError(PubkyRingAuthTimeoutError()) }
            .thenReturn(Unit)

        assertTrue(sut.approveSignupAuth(request).isFailure)
        verifyBlocking(pubkyService, never()) { activateRegisteredIdentity(any(), any()) }
        assertNull(sut.publicKey.value)
        assertFalse(profileSetupPending.value)

        assertTrue(sut.approveSignupAuth(request).isSuccess)
        verifyBlocking(pubkyService) { activateRegisteredIdentity(registeredSession, "secret") }
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
    }

    @Test
    fun `Ring signup clears profile setup state when local activation fails`() = test {
        val registeredSession = mock<PubkyGrantSession>()
        val request = ringSignupRequest()
        profileSetupPending.value = true
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)
        whenever(pubkyService.activateRegisteredIdentity(registeredSession, "secret")).thenAnswer {
            throw TestAppError("activation failed")
        }

        assertTrue(sut.approveSignupAuth(request).isFailure)
        assertFalse(profileSetupPending.value)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `direct signup skips app authorization and activates the registered session`() = test {
        val registeredSession = mock<PubkyGrantSession>()
        val request = directSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(registeredSession)

        assertTrue(sut.approveSignupAuth(request).isSuccess)
        verifyBlocking(pubkyService, never()) { approveRingAuth(any(), any()) }
        verifyBlocking(pubkyService) { activateRegisteredIdentity(registeredSession, "secret") }
        assertTrue(profileSetupPending.value)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `signup clears a stale ring reference before registering`() = test {
        val events = mutableListOf<String>()
        val registeredSession = mock<PubkyGrantSession>()
        stubSignupKeys()
        stubAdoptedRingSource()
        whenever(keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenAnswer { events += "clear" }
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenAnswer {
            events += "register"
            registeredSession
        }
        whenever(pubkyService.activateRegisteredIdentity(registeredSession, "secret"))
            .thenAnswer { events += "activate" }

        assertTrue(sut.approveSignupAuth(directSignupRequest()).isSuccess)
        assertEquals(listOf("clear", "register", "activate"), events)
    }

    @Test
    fun `Ring signup stops when registration fails`() = test {
        val request = ringSignupRequest()
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite"))
            .thenThrow(IllegalStateException("registration failed"))

        assertTrue(sut.approveSignupAuth(request).isFailure)
        verifyBlocking(pubkyService, never()) { approveRingAuth(any(), any()) }
        verifyBlocking(pubkyService, never()) { activateRegisteredIdentity(any(), any()) }
        assertFalse(profileSetupPending.value)
    }

    @Test
    fun `Ring signup clears credentials when pending setup persistence and rollback fail`() = test {
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite"))
            .thenReturn(mock<PubkyGrantSession>())
        whenever(settingsStore.setPubkyProfileSetupPending(true)).thenAnswer {
            throw TestAppError("persistence failed")
        }
        whenever(pubkyService.clearSessionAccess()).thenAnswer {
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
    fun `validExpectedSigner names a pubky only for a request that parses in full`() = test {
        val other = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val authUrl = "pubkyauth://signin_grant?caps=/pub/locks.app/:rw&spk=$other"
        val details = mock<PubkyAuthDetails>()
        whenever(details.clientId).thenReturn("locks.test")
        whenever(details.capabilities).thenReturn("/pub/locks.app/:rw")
        whenever(details.relay).thenReturn("https://relay.example/inbox/", "ftp://relay.example/inbox/")
        whenever(pubkyService.parseAuthUrl(authUrl)).thenReturn(details)

        assertEquals(other, sut.validExpectedSigner(authUrl))
        assertNull(sut.validExpectedSigner(authUrl))
        assertIs<PubkyAuthRequestError.InvalidUrl>(sut.parseAuthUrl(authUrl).exceptionOrNull())
        assertNull(sut.validExpectedSigner("pubkyauth://signin_grant?caps=/pub/locks.app/:rw"))
    }

    @Test
    fun `approveAuthWithCompanionClaim forwards exact claim identifiers and capability`() = test {
        val clientId = "paykit.test"
        val secretKey = "local_secret"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)

        val selections = listOf(
            PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
            PubkyAuthClaim.USDT_ADDRESS_V1,
            PubkyAuthClaim.BITCOIN_AND_USDT,
            requireNotNull(PubkyAuthClaim.fromWireValue("usdt-address-v1.watch-only-account-v1")),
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
    fun `approveAuthWithCompanionClaim rejects the removed Paykit access claim alone or combined`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")

        val claims = listOf(
            "paykit-access-v1",
            "paykit-access-v1.watch-only-account-v1",
            "watch-only-account-v1.paykit-access-v1",
            "usdt-address-v1.paykit-access-v1",
        )
        for (claim in claims) {
            val authUrl = "pubkyauth://signin?caps=/pub/paykit/:rw&x-bitkit-claim=$claim"
            val result = sut.approveAuthWithCompanionClaim(authUrl, "paykit.test", ByteArray(84))

            assertIs<PubkyAuthRequestError.UnsupportedBitkitClaim>(result.exceptionOrNull(), claim)
        }
        verifyBlocking(pubkyService, never()) { approveAuthWithCompanionClaim(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `createIdentity should forget session when incomplete session revocation fails`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("test-secret")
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
        verifyBlocking(pubkyService) { clearSessionAccess() }
    }

    @Test
    fun `createIdentity restores a stored local key without Homegate signup`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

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
    fun `createIdentity retries local sign in without deleting the existing identity`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.signIn("local-secret")).thenAnswer { throw TestAppError("offline") }.thenReturn(Unit)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

        val firstResult = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertEquals("offline", firstResult.exceptionOrNull()?.message)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }

        assertTrue(sut.createIdentity("Test", "", emptyList(), emptyList(), null).isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService, times(2)) { signIn("local-secret") }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { signOut() }
        verifyBlocking(pubkyService, never()) { clearSessionAccess() }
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
        verifyBlocking(pubkyService, never()) { clearSessionAccess() }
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
        verifyBlocking(pubkyService, never()) { clearSessionAccess() }
        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    @Test
    fun `createIdentity signs up when a Ring session has no local key`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSignupKeys()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("ring-session")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("")
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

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
            throw AppError(PubkyException.Refused("Identity lives on another homeserver"))
        }
        whenever(pubkyService.signIn("secret")).thenReturn(Unit)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)
        httpClient.close()

        assertTrue(result.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signIn("secret") }
    }

    @Test
    fun `createIdentity reports a transport failure without signing in`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSignupKeys()
        val offline = PubkyException.Transport("Homeserver unavailable")
        whenever(pubkyService.signUp("secret", "test-homeserver", "test-code")).thenAnswer { throw AppError(offline) }

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)
        httpClient.close()

        assertTrue(result.exceptionOrNull()?.isPubkyTemporarilyUnavailable() == true)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, times(1)) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
    }

    @Test
    fun `createIdentity should preserve signup session when pending profile publication fails`() = test {
        val registeredSession = mock<PubkyGrantSession>()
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
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { throw TestAppError("offline") }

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
    fun `createIdentity returns cache failure after profile publication`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)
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
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(null)
        clearInvocations(pubkyService)

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertTrue(result.isSuccess)
        assertEquals("Test", sut.profile.value?.name)
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(any())
    }

    @Test
    fun `saveProfile signs in again once when the session lacks the pubky app scope`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.signIn(secretKey)).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.Identity("Missing capabilities") }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New")))

        assertTrue(saveNewProfile().isSuccess)

        verifyBlocking(pubkyService) { signIn(secretKey) }
        verifyBlocking(pubkyService, times(2)) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `a profile write under the initialize lock refreshes its session in place`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.signIn("local_secret")).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.Identity("Missing capabilities") }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New")))

        assertTrue(sut.createIdentity("New", "", emptyList(), emptyList(), null).isSuccess)

        verifyBlocking(pubkyService) { signIn("local_secret") }
        verifyBlocking(pubkyService, times(2)) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `a profile write while the initialize lock is busy fails without waiting for it`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val signingIn = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn("local_secret")).doSuspendableAnswer {
            signingIn.complete(Unit)
            release.await()
        }
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.Identity("Missing capabilities") }
        val refresh = async { sut.refreshSessionIfPossible() }
        signingIn.await()

        val save = async { saveNewProfile() }
        runCurrent()

        assertTrue(save.isCompleted)
        assertTrue(save.await().isFailure)
        verifyBlocking(pubkyService, times(1)) { signIn("local_secret") }
        release.complete(Unit)
        refresh.await()
    }

    @Test
    fun `a new identity's profile write its session refuses fails without a refresh`() = test {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.signIn("local-secret")).thenReturn(Unit)
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.Identity("Missing capabilities") }

        assertTrue(sut.createIdentity("Test", "", emptyList(), emptyList(), null).isFailure)

        verifyBlocking(pubkyService, times(1)) { signIn("local-secret") }
        verifyBlocking(pubkyService, times(1)) { publishPubkyProfile(any(), anyOrNull(), any()) }
        assertNull(sut.publicKey.value)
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
    fun `createIdentity does not overwrite a pubky app profile its form was not filled from`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.ConcurrentUpdate("Pubky profile changed") }

        val result = sut.createIdentity("Updated", "", emptyList(), emptyList(), null)

        assertIs<PubkyProfileChangedError>(result.exceptionOrNull())
        verifyBlocking(pubkyService, times(1)) { publishPubkyProfile(any(), anyOrNull(), any()) }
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
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()

        val result = sut.saveProfile(
            name = "Test",
            bio = "",
            links = emptyList(),
            tags = listOf("new"),
            imageUrl = null
        )

        val error = assertIs<PubkyProfileTagsNotSavedError>(result.exceptionOrNull())
        assertEquals("revision", error.base.revision)
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
    }

    @Test
    fun `avatar migration from a replaced sign-in cannot write even for the same key`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val originalSignIn = assertNotNull(sut.currentSignIn())
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(
            createProfileCopy("Old", image = "pubky://self/pub/paykit/blobs/avatar.jpg")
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
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("restored_secret")
        whenever(pubkyService.publicKeyFromSecret("restored_secret")).thenReturn(VALID_SELF_KEY)
        sut.restoreSessionBackupState(PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed)).getOrThrow()
        assertFalse(sut.isCurrent(originalSignIn))
        clearInvocations(pubkyService)

        finishRead.complete(Unit)
        load.await()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertNull(sut.profile.value)
        verify(pubkyService, never()).uploadPubkyAppAvatar(any(), any(), any())
        verify(pubkyService, never()).publishPubkyProfile(any(), anyOrNull(), any())
        verify(pubkyService, never()).publishBitkitProfileCopy(any(), any())
        // The new sign-in removed its v0.1 endpoints; the replaced one wrote nothing.
        assertEquals(PubkyStoreData(legacyPaykitEndpointsRemoved = setOf(VALID_SELF_KEY)), store.data)
    }

    @Test
    fun `saveProfile reports a profile that changed in pubky app`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.ConcurrentUpdate("Pubky profile changed") }

        val result = saveNewProfile()

        assertIs<PubkyProfileChangedError>(result.exceptionOrNull())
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
    fun `authorization uses the matching Ring credential past a stale local key, which it keeps`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("stale_secret")
        whenever(pubkyService.publicKeyFromSecret("stale_secret")).thenReturn(VALID_CONTACT_KEY_A.removePrefix("pubky"))
        whenever(sharedPubkyClient.ringCredential(VALID_SELF_KEY.removePrefix("pubky")))
            .thenReturn(Result.success("ring_secret"))

        assertTrue(sut.hasSecretKey())
        assertTrue(sut.approveAuth("auth", "capabilities", "client").isSuccess)

        verify(keychain, never()).delete(Keychain.Key.PUBKY_SECRET_KEY.name)
        verify(pubkyService).approveAuth("auth", "capabilities", "client", "ring_secret")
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
    fun `deleteProfileWithSessionRetry should refresh session and retry delete`() = test {
        val expiredSession = "expired_session"
        val newSession = "new_session"
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY, secret = expiredSession)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(expiredSession, newSession)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)))
            .thenAnswer { throw TestAppError("Expired") }.thenReturn(Unit)
        whenever(pubkyService.signIn(secretKey)).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))

        val result = sut.deleteProfileWithSessionRetry()

        assertTrue(result.isSuccess)
        verifyBlocking(pubkyService, times(2)) { deletePubkyProfile(any(), eq(VALID_SELF_KEY)) }
    }

    @Test
    fun `deleteProfileWithSessionRetry should return failure when session cannot refresh`() = test {
        val expiredSession = "expired_session"
        authenticateForTesting(publicKey = VALID_SELF_KEY, secret = expiredSession)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(expiredSession)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)))
            .thenAnswer { throw TestAppError("Expired") }

        val result = sut.deleteProfileWithSessionRetry()

        assertTrue(result.isFailure)
        verifyBlocking(pubkyService) { deletePubkyProfile(any(), eq(VALID_SELF_KEY)) }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `forgetUnrestoredIdentity preserves identity restored while waiting for auth lock`() = test {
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
        assertFalse(disconnect.isCompleted)
        finishImport.complete(VALID_SELF_KEY)
        initialize.await()

        assertEquals(false, disconnect.await().getOrThrow())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verify(pubkyService, never()).clearSessionAccess()
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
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
        whenever(pubkyService.clearSessionAccess()).thenAnswer {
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
        verifyBlocking(pubkyService) { clearSessionAccess() }
    }

    @Test
    fun `initialize should flag session restoration failure when service startup fails with identity error`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        doSuspendableAnswer {
            throw AppError(PubkyException.Identity("Missing capabilities"))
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
                throw AppError(PubkyException.WriteFailed("Corrupted state"))
            }.whenever(pubkyService).initializeAndImportSession("saved_session")
            val repo = createSut()

            repo.awaitInitialization()

            assertFalse(repo.sessionRestorationFailed.value)
            verify(pubkyService, never()).importSession(any())
        }

    @Test
    fun `initialize should not flag session restoration failure on identity error without saved session`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        whenever(pubkyService.initialize()).thenAnswer {
            throw AppError(PubkyException.Identity("Missing capabilities"))
        }
        val repo = createSut()

        repo.awaitInitialization()

        assertFalse(repo.sessionRestorationFailed.value)
        assertFalse(repo.isAuthenticated.value)
        verify(pubkyService, never()).importSession(any())
    }

    @Test
    fun `initialize preserves saved session on temporary failures`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        val failures = listOf(
            PubkyException.ConcurrentUpdate("Locked"),
            PubkyException.ConcurrentUpdate("Pending write"),
            PubkyException.Transport("Offline"),
        )
        var currentFailure: PubkyException? = null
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
    fun `public profile remains readable while private session restore is deferred`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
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
    fun `saved public profile ignores a late response after forgetting the identity`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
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
    fun `temporary initial import result does not report an expired session`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.initializeAndImportSession("saved_session")).thenReturn(
            Result.failure(AppError(PubkyException.ConcurrentUpdate("Locked"))),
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
            restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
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
            // An adoption needs no identity in the app, so it leaves the saved one as it was.
            assertEquals(action == "restore" || action == "adopt", ownsIdentity(), action)
        }
    }

    @Test
    fun `deferred restoration bounds repeated failures and permits a later caller`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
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
    fun `deferred restoration stops when the identity is removed or replaced`() = test {
        listOf("wipe", "sign out", "replace").forEachCase({ it }) { action ->
            resetForCase()
            val restore = stubSavedSessionRestore()
            restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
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
        restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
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
        restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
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
    fun `overlapping failed restoration retries share the attempt and allow a later retry`() = test {
        val restore = stubSavedSessionRestore()
        sut.initialize()
        val finishRetry = CompletableDeferred<Unit>()
        restore.answer = {
            finishRetry.await()
            throw PubkyException.ConcurrentUpdate("Locked")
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
    fun `restoreSessionBackupState should derive local secret key for local seed backups`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        whenever(pubkyService.signIn("derived_secret")).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret("derived_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))

        val result = sut.restoreSessionBackupState(
            PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed),
        )

        assertTrue(result.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain, never()) { loadString(Keychain.Key.BIP39_PASSPHRASE.name) }
    }

    @Test
    fun `a local seed restored from backup removes its paykit v0_1 endpoints and remembers it`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        whenever(pubkyService.signIn("derived_secret")).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret("derived_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        sut = createSut()

        sut.restoreSessionBackupState(PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed)).getOrThrow()
        sut.restoreSessionIfNeeded()

        verifyBlocking(pubkyService, times(1)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        assertEquals(setOf(VALID_SELF_KEY), stored.value.legacyPaykitEndpointsRemoved)
    }

    @Test
    fun `an adopted Ring identity removes its paykit v0_1 endpoints and remembers it`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        sut = createSut()
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)

        sut.adoptRingIdentity(identity).getOrThrow()
        sut.restoreSessionIfNeeded()

        verifyBlocking(pubkyService, times(1)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        assertEquals(setOf(VALID_SELF_KEY), stored.value.legacyPaykitEndpointsRemoved)
    }

    @Test
    fun `createIdentity with a stored local key removes its paykit v0_1 endpoints and remembers it`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        sut = createSut()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

        sut.createIdentity("Restored", "", emptyList(), emptyList(), null).getOrThrow()
        sut.restoreSessionIfNeeded()

        verifyBlocking(pubkyService, times(1)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        assertEquals(setOf(VALID_SELF_KEY), stored.value.legacyPaykitEndpointsRemoved)
    }

    @Test
    fun `an offline local seed sign-in leaves no saved key and notifies the backup state`() = test {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        whenever(pubkyService.signIn("derived_secret")).thenThrow(RuntimeException("offline"))
        val version = sut.backupStateVersion.value

        val result = sut.restoreSessionBackupState(
            PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed),
        )

        assertTrue(result.isFailure)
        assertTrue(sut.backupStateVersion.value > version)
        verifyBlocking(keychain, never()) { upsertString(eq(Keychain.Key.PUBKY_SECRET_KEY.name), any()) }
        // Once by the restore's teardown, once by the sign-in's rollback.
        verifyBlocking(pubkyService, times(2)) { clearSessionAccess() }
        verifyBlocking(keychain, times(2)) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain, never()) { loadString(Keychain.Key.BIP39_PASSPHRASE.name) }
        assertNull(sut.publicKey.value)
        assertFalse(sut.isAuthenticated.value)
    }

    @Test
    fun `restoreSessionBackupState should forget current session when backup has no pubky state`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        clearInvocations(pubkyService, keychain)

        val result = sut.restoreSessionBackupState(null)

        assertTrue(result.isSuccess)
        assertFalse(sut.isAuthenticated.value)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService) { clearSessionAccess() }
        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
    }

    @Test
    fun `restore without backup clears credentials when forgetting current session fails`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.clearSessionAccess()).thenAnswer { throw TestAppError("Forget failed") }

        val result = sut.restoreSessionBackupState(null)

        assertTrue(result.isSuccess)
        assertFalse(sut.isAuthenticated.value)
        assertNull(sut.publicKey.value)
        verifyBlocking(keychain) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        verifyBlocking(keychain) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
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
        assertFalse(sut.isCurrent(signIn))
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

    private suspend fun stubSignupKeys() {
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("seed words")
        whenever(pubkyService.secretKeyFromMnemonic("seed words")).thenReturn("secret")
        whenever(pubkyService.publicKeyFromSecret("secret")).thenReturn(VALID_SELF_KEY)
    }

    private fun ringSignupRequest() = PubkyAuthRequest.parseSignup(
        "pubkyring://signup?hs=homeserver&relay=https%3A%2F%2Frelay.example" +
            "&secret=request&caps=%2Fpub%2Fexample%2F%3Arw&st=invite",
    ).getOrThrow()

    @Test
    fun `saveProfile without a tag change does not wait for the profile copy`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val finishCopy = CompletableDeferred<Unit>()
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
            finishCopy.await()
            Unit
        }
        clearInvocations(pubkyService)

        val save = async {
            sut.saveProfile(name = "Renamed", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)
        }
        runCurrent()

        assertTrue(save.isCompleted)
        save.await().getOrThrow()
        verifyBlocking(pubkyService) { publishBitkitProfileCopy(any(), any()) }
        finishCopy.complete(Unit)
    }

    @Test
    fun `a background copy write keeps a later load's unread tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val finishCopy = CompletableDeferred<Unit>()
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
            finishCopy.await()
            Unit
        }
        sut.saveProfile(name = "Renamed", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)
            .getOrThrow()
        runCurrent()
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()

        finishCopy.complete(Unit)
        runCurrent()

        assertTrue(sut.profileEditBase().tagsUnread)
    }

    @Test
    fun `a failed profile refresh cannot mark the displayed empty tags as read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        assertEquals(emptyList(), sut.profile.value?.tags)
        assertTrue(sut.profileEditBase().tagsUnread)

        val storedTags = listOf("friend", "work")
        val record = PubkyProfileData(name = "Test", bio = "", tags = storedTags)
        doReturn(record).whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { Unit }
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

        val copy = argumentCaptor<PubkyProfileData>()
        verifyBlocking(pubkyService) { publishBitkitProfileCopy(copy.capture(), any()) }
        assertEquals(storedTags + "vip", copy.firstValue.tags)
    }

    @Test
    fun `a save that reads the copy itself lets the next edit remove a tag`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("a", "b"))
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            Unit
        }
        sut.loadProfile()
        val editBase = sut.profileEditBase()
        doAnswer { throw TestAppError("offline") }.whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        sut.loadProfile()
        doAnswer { copy }.whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)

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

        assertEquals(listOf("a"), copy.tags)
    }

    @Test
    fun `loadProfile keeps the Bitkit avatar when moving it to pubky app fails`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(
            createProfileCopy("Bitkit Name", image = "pubky://self/pub/paykit/blobs/avatar.jpg")
        )
        whenever(pubkyService.fetchFile(any(), any())).thenAnswer { throw TestAppError("offline") }
        clearInvocations(pubkyService)

        sut.loadProfile()

        assertEquals("pubky://self/pub/paykit/blobs/avatar.jpg", sut.profile.value?.imageUrl)
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
    }

    @Test
    fun `createIdentity keeps stored tags when the restore form could not read them`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        assertTrue(restored.tags.isEmpty())

        val storedTags = listOf("friend", "work")
        doReturn(
            PubkyProfileData(name = "Test", bio = "", tags = storedTags)
        ).whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { Unit }
        sut.loadProfile()
        clearInvocations(pubkyService)

        sut.createIdentity("Renamed", restored.bio, restored.links, restored.tags, null).getOrThrow()

        assertEquals(storedTags, sut.profile.value?.tags)
        val copy = argumentCaptor<PubkyProfileData>()
        verifyBlocking(pubkyService) { publishBitkitProfileCopy(copy.capture(), any()) }
        assertEquals(storedTags, copy.firstValue.tags)
    }

    @Test
    fun `an edit after restoring without the Paykit copy keeps the stored tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        val storedTags = listOf("friend", "work")
        val record = PubkyProfileData(name = "Test", bio = "", tags = storedTags)
        doReturn(record).whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        sut.loadProfile()

        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        clearInvocations(pubkyService)
        sut.createIdentity("Renamed", restored.bio, restored.links, restored.tags, null).getOrThrow()
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }

        doReturn(record).whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { Unit }
        sut.saveProfile("Renamed Again", restored.bio, restored.links, restored.tags, null).getOrThrow()

        val copy = argumentCaptor<PubkyProfileData>()
        verifyBlocking(pubkyService) { publishBitkitProfileCopy(copy.capture(), any()) }
        assertEquals(storedTags, copy.firstValue.tags)
    }

    @Test
    fun `a stale load cannot mark tags readable after restoring without the Paykit copy`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val storedTags = listOf("friend", "work")
        val record = PubkyProfileData(name = "Test", bio = "", tags = storedTags)
        val loadReading = CompletableDeferred<Unit>()
        val finishLoad = CompletableDeferred<Unit>()
        var reads = 0
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).doSuspendableAnswer {
            when (++reads) {
                1, 4 -> throw TestAppError("offline")
                3 -> {
                    loadReading.complete(Unit)
                    finishLoad.await()
                }
            }
            record
        }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { Unit }
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        sut.loadProfile()
        clearInvocations(pubkyService)

        val staleLoad = async { sut.loadProfile() }
        loadReading.await()
        sut.createIdentity("Renamed", restored.bio, restored.links, restored.tags, null).getOrThrow()
        finishLoad.complete(Unit)
        staleLoad.await()
        assertEquals("Renamed", sut.profile.value?.name)
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }

        sut.saveProfile("Renamed Again", restored.bio, restored.links, restored.tags, null).getOrThrow()

        val copy = argumentCaptor<PubkyProfileData>()
        verifyBlocking(pubkyService) { publishBitkitProfileCopy(copy.capture(), any()) }
        assertEquals(storedTags, copy.firstValue.tags)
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
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(
            createProfileCopy("Test", image = "pubky://self/pub/paykit/blobs/avatar.jpg")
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
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(
            createProfileCopy("Bitkit Name", image = "pubky://self/pub/paykit/blobs/avatar.jpg")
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
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        sut.loadProfile()
        doReturn(
            createProfileCopy("Test", image = "pubky://self/pub/paykit/blobs/avatar.jpg")
        ).whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        clearInvocations(pubkyService)

        sut.loadProfile()

        verifyBlocking(pubkyService) { fetchFile(eq("pubky://self/pub/paykit/blobs/avatar.jpg"), any()) }
    }

    @Test
    fun `createIdentity fits a restored Bitkit-only profile to pubky app limits`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(
            PubkyProfileData(
                name = "Bitkit Name",
                bio = "b".repeat(200),
                links = listOf(PubkyProfileDataLink("City", "New York")) +
                    (1..6).map { PubkyProfileDataLink("Site $it", "site$it.com") },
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
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        doReturn(
            PubkyProfileData(name = "Test", bio = "", tags = listOf("friend", "work"))
        )
            .whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any()))
            .thenAnswer { throw TestAppError("offline") }
            .thenAnswer { Unit }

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

        val copy = argumentCaptor<PubkyProfileData>()
        verifyBlocking(pubkyService, times(2)) { publishBitkitProfileCopy(copy.capture(), any()) }
        assertEquals(listOf("friend", "work", "vip"), copy.lastValue.tags)
    }

    @Test
    fun `a tag save after a failed read and write keeps the stored tags without the error's base`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        doReturn(
            PubkyProfileData(name = "Test", bio = "", tags = listOf("friend", "work"))
        )
            .whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any()))
            .thenAnswer { throw TestAppError("offline") }
            .thenAnswer { Unit }

        sut.saveProfile(name = "Test", bio = "", links = emptyList(), tags = listOf("vip"), imageUrl = null)
        sut.saveProfile(name = "Test", bio = "", links = emptyList(), tags = listOf("vip"), imageUrl = null)

        val copy = argumentCaptor<PubkyProfileData>()
        verifyBlocking(pubkyService, times(2)) { publishBitkitProfileCopy(copy.capture(), any()) }
        assertEquals(listOf("friend", "work", "vip"), copy.lastValue.tags)
    }

    @Test
    fun `a name save after a failed read and write keeps the stored tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        doReturn(
            PubkyProfileData(name = "Test", bio = "", tags = listOf("friend", "work"))
        )
            .whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any()))
            .thenAnswer { throw TestAppError("offline") }
            .thenAnswer { Unit }

        sut.saveProfile(name = "Renamed", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)
        sut.saveProfile(name = "Renamed Again", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)

        val copy = argumentCaptor<PubkyProfileData>()
        verifyBlocking(pubkyService, times(2)) { publishBitkitProfileCopy(copy.capture(), any()) }
        assertEquals(listOf("friend", "work"), copy.lastValue.tags)
    }

    @Test
    fun `saveProfile keeps the stored tags when the edit began while they could not be read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        val editBase = sut.profileEditBase()
        doReturn(
            PubkyProfileData(name = "Test", bio = "", tags = listOf("friend", "work"))
        ).whenever(pubkyService).fetchBitkitProfileCopy(VALID_SELF_KEY)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { Unit }
        sut.loadProfile()

        sut.saveProfile(
            name = "Renamed",
            bio = "",
            links = emptyList(),
            tags = emptyList(),
            imageUrl = null,
            editBase = editBase
        ).getOrThrow()

        val copy = argumentCaptor<PubkyProfileData>()
        verifyBlocking(pubkyService, atLeastOnce()) { publishBitkitProfileCopy(copy.capture(), any()) }
        assertEquals(listOf("friend", "work"), copy.lastValue.tags)
    }

    @Test
    fun `deleteProfile is not followed by a profile copy write from a load under way`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
            .thenReturn(PubkyProfileData(name = "Old", bio = ""))
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { Unit }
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
        whenever(pubkyService.deleteBitkitProfileCopy(any())).doSuspendableAnswer {
            copyDeleted.complete(Unit)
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

        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
    }

    @Test
    fun `a load under way does not write back the tags a save replaced`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("old"))
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            Unit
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

        assertEquals(listOf("new"), copy.tags)
    }

    @Test
    fun `a load during two saves does not write the profile copy back`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("old"))
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { Unit }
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

        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
        finishSaves.complete(Unit)
        saves.awaitAll()
    }

    @Test
    fun `loadProfile moves a multi-line bio and scheme-less links to pubky app`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(
            PubkyProfileData(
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
                        CorePubkyProfileLink(title = "Site", url = "https://example.com"),
                        CorePubkyProfileLink(title = "Medium", url = "https://medium.com/@alice"),
                        CorePubkyProfileLink(title = "Loopback", url = "https://127.1"),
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
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(
            createProfileCopy("Al")
        )
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.InvalidInput("Pubky profile name must be 3 to 50 characters") }

        sut.loadProfile()

        assertEquals("Al", sut.profile.value?.name)
    }

    @Test
    fun `loadProfile moves a Bitkit-only profile to pubky app`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(
            createProfileCopy("Bitkit Name", bio = "b".repeat(200))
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

    private fun createProfileCopy(
        name: String,
        bio: String = "",
        image: String? = null,
    ) = PubkyProfileData(name = name, bio = bio, image = image)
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
