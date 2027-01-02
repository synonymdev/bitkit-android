package to.bitkit.repositories

import app.cash.turbine.test
import coil3.ImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import com.synonym.bitkitcore.PubkyAuthDetails
import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.PubkyGrantSession
import com.synonym.bitkitcore.PubkyProfileSnapshot
import com.synonym.bitkitcore.PubkyProfileUpdate
import com.synonym.paykit.AppRequestView
import com.synonym.paykit.AppScope
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.vssclient.VssItem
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.kotlin.KInvocationOnMock
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.nullableArgumentCaptor
import org.mockito.kotlin.reset
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyBlocking
import org.mockito.kotlin.whenever
import org.mockito.verification.VerificationMode
import to.bitkit.data.AppCacheData
import to.bitkit.data.ProfileRemovalScope
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.PubkyCachedProfile
import to.bitkit.data.PubkyImageCacheEpoch
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.RingContact
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.isPublicPaykitWithdrawalOwed
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.data.sharedpubky.SharedPubkyContract
import to.bitkit.ext.isPubkyIdentityError
import to.bitkit.ext.isPubkyTemporarilyUnavailable
import to.bitkit.ext.isWebLink
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.BackupCategory
import to.bitkit.models.MetadataBackupV1
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyContactEdit
import to.bitkit.models.PubkyContactEdits
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileData
import to.bitkit.models.PubkyProfileDataLink
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.PubkySessionBackupKind
import to.bitkit.models.PubkySessionBackupV1
import to.bitkit.models.UNKNOWN_EDIT_IDENTITY
import to.bitkit.security.WipeCoordinator
import to.bitkit.security.WipeState
import to.bitkit.services.PubkyProfileIdentityChangedError
import to.bitkit.services.PubkyRingAuthTimeoutError
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.PaykitBackedUpRecords
import to.bitkit.services.paykit.PaykitPeers
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitRingGrant
import to.bitkit.services.paykit.PaykitRingManaged
import to.bitkit.services.paykit.PaykitRingShopAnswer
import to.bitkit.services.paykit.PaykitRingShopApproval
import to.bitkit.services.paykit.PaykitRingShopEnding
import to.bitkit.services.paykit.PaykitRingSignIn
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.PaykitWalletStarter
import to.bitkit.services.paykit.RingApproval
import to.bitkit.services.paykit.RingApprovalUnanswered
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.forEachCase
import to.bitkit.utils.AppError
import java.io.IOException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import com.synonym.bitkitcore.PubkyProfile as SdkPubkyProfile
import com.synonym.bitkitcore.PubkyProfileLink as CorePubkyProfileLink

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class PubkyRepoTest : BaseUnitTest() {
    companion object {
        // Valid 52-char z-base-32 key (+ "pubky" prefix = 57 chars)
        private const val VALID_CONTACT_KEY_A = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val VALID_CONTACT_KEY_B = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val NEW_RING_CONTACT_KEY = "pubky4rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val VALID_SELF_KEY = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        private const val NON_CANONICAL_CONTACT_KEY_A = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"

        /** Saved contacts whose background lookups finish one after another in the batching test. */
        private const val BATCHED_CONTACTS = 20

        /** Virtual time between two background lookup results in the batching test. */
        private val BATCHED_LOOKUP_INTERVAL = 50.milliseconds
        private const val SHOP_LINK =
            "pubkyauth://signin_grant?cid=shop.test&caps=/pub/pubky-dispatch/v1/apps/0707.json:rw"
    }

    private lateinit var sut: PubkyRepo

    private val pubkyService = mock<PubkyService>()
    private val ringSignIn = mock<PaykitRingSignIn<NativeWallet>>()
    private val ringShop = mock<PaykitRingShopApproval>()
    private val isWalletPaused = MutableStateFlow(false)
    private val paykitWalletService = mock<PaykitWalletService> {
        on { ringSignIn } doReturn ringSignIn
        on { ringShop } doReturn ringShop
        on { isPaused } doReturn isWalletPaused
        onBlocking { isAccountLost() } doReturn false
        onBlocking { awaitInUseUnlessLeft(any()) } doReturn true
    }
    private val keychain = mock<Keychain>()
    private val sharedPubkyClient = mock<SharedPubkyClient>()
    private val imageLoader = mock<ImageLoader>()
    private val imageCacheEpoch = PubkyImageCacheEpoch()
    private val profileRemovalStore = ProfileRemovalStore.inMemoryForTesting()
    private val vssBackupClient = mock<VssBackupClient>()
    private val paykitLegacyImport = mock<PaykitLegacyImport>()
    private val backupRepo = mock<BackupRepo> {
        onBlocking { finishPaykitStoreBackup() } doReturn Result.success(Unit)
    }
    private val pubkyStore = mock<PubkyStore>()
    private val settingsStore = mock<SettingsStore>()
    private val settingsFlow = MutableStateFlow(SettingsData())
    private val profileSetupPending = MutableStateFlow(false)
    private val isProfileUnread = MutableStateFlow(false)
    private val deletedProfile = MutableStateFlow<String?>(null)
    private var adoptedSource: String? = null
    private val walletOpenToken = MutableStateFlow(0L)
    private var walletOpens = 0L
    private var walletStart: () -> Job = { Job().apply { complete() } }
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(testDispatcher.scheduler.currentTime)
    }

    @Before
    fun setUp() = runBlocking {
        adoptedSource = null
        settingsFlow.value = SettingsData()
        // The wallet's seed gives another pubky than the Ring rows, unless a test says it is theirs.
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("seed words")
        whenever { pubkyService.secretKeyFromMnemonic("seed words") }.thenReturn("seed_secret")
        whenever { pubkyService.publicKeyFromSecret("seed_secret") }.thenReturn("seed_pubky")
        whenever(paykitWalletService.openToken).thenReturn(walletOpenToken)
        whenever(paykitWalletService.launchStart()).thenAnswer { walletStart() }
        whenever(paykitWalletService.canOpenInThisBuild).thenReturn(true)
        whenever(paykitWalletService.canOpen()).thenReturn(false)
        whenever(paykitWalletService.mayHoldWallet(any())).thenReturn(false)
        whenever(paykitWalletService.isSessionRefused()).thenReturn(false)
        whenever(paykitWalletService.mayBeSessionRefused()).thenReturn(false)
        // As when Paykit's server gives no sign of an answer.
        whenever { paykitWalletService.untilSilent<Any>(any()) }.doSuspendableAnswer {
            withTimeoutOrNull(9.seconds) { it.getArgument<suspend () -> Any>(0)() }
        }
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData()))
        whenever(settingsStore.data).thenReturn(settingsFlow)
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(flowOf(true))
        whenever(settingsStore.isPubkyProfileSetupPending).thenReturn(profileSetupPending)
        deletedProfile.value = null
        whenever(settingsStore.deletedPubkyProfile).thenReturn(deletedProfile)
        whenever { settingsStore.setDeletedPubkyProfile(anyOrNull()) }.thenAnswer {
            deletedProfile.value = it.getArgument(0)
            Unit
        }
        whenever { settingsStore.setPubkyProfileSetupPending(any()) }.thenAnswer {
            profileSetupPending.value = it.getArgument(0)
            isProfileUnread.value = false
        }
        whenever(settingsStore.isPubkyProfileUnread).thenReturn(isProfileUnread)
        whenever { settingsStore.setPubkyProfileUnread() }.thenAnswer { isProfileUnread.value = true }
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
        whenever { vssBackupClient.setup(any()) }.thenReturn(Result.success(Unit))
        whenever { vssBackupClient.getObject(BackupCategory.METADATA.name) }.thenReturn(Result.success(null))
        whenever(paykitLegacyImport.areBlocksIn()).thenReturn(true)
        sut = createSut()
    }

    private fun stubSignInDetails(authUrl: String) {
        val details = mock<PubkyAuthDetails> {
            on { clientId } doReturn "shop.test"
            on { relay } doReturn "https://relay.example/inbox/"
            on { capabilities } doReturn "/pub/pubky-dispatch/v1/apps/0707.json:rw"
        }
        whenever { pubkyService.parseAuthUrl(authUrl) }.thenReturn(details)
    }

    private fun shopRequest() = AppRequestView(
        appId = ByteArray(16) { 7 },
        clientId = "shop.test",
        scopes = listOf(AppScope.RequestLabel("shop-1"), AppScope.Settlements, AppScope.Contacts),
        expectedSigner = null,
        requestHash = ByteArray(32),
    )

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
        clock = clock,
        profileRemovalStore = profileRemovalStore,
        vssBackupClient = vssBackupClient,
        paykitLegacyImport = paykitLegacyImport,
        backupRepo = { backupRepo },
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
    fun `approveAuth signs nothing while bitkit waits for ring's approval, as without a key`() = test {
        val withoutKey = sut.approveAuth("auth", "/pub/bitkit.to/:rw", "paykit.test").exceptionOrNull()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(paykitWalletService.mayBeSessionRefused()).thenReturn(true)

        val refused = sut.approveAuth("auth", "/pub/bitkit.to/:rw", "paykit.test").exceptionOrNull()

        assertEquals(assertIs<IllegalArgumentException>(withoutKey).message, refused?.message)
        assertIs<IllegalArgumentException>(refused)
        verifyBlocking(pubkyService, never()) { approveAuth(any(), any(), any(), any()) }
    }

    @Test
    fun `approval never signs a grant sign-in that names another pubky`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        val other = "5jsjx1o6fzu6aeeo697r3i5rx15zq41kikcye8wtwdqm4nb4tryo"
        val authUrl = "pubkyauth://signin_grant?caps=/pub/bitkit.to/:rw&spk=$other"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(signer)

        val result = sut.approveAuth(authUrl, "/pub/bitkit.to/:rw", "paykit.test")

        assertEquals(PubkyAuthRequestError.SignerMismatch(other), result.exceptionOrNull())
        verifyBlocking(pubkyService, never()) { approveAuth(any(), any(), any(), any()) }
    }

    @Test
    fun `approval never signs a grant sign-in with a repeated or malformed expected signer`() = test {
        val signer = "8um71us3fyw6h8wbcxb5ar3rwusy1a6u49956ikzojg3gcwd1dty"
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(signer)

        listOf("spk=$signer&spk=$signer", "spk=pubky$signer", "spk=").forEach { query ->
            val authUrl = "pubkyauth://signin_grant?caps=/pub/bitkit.to/:rw&$query"

            listOf(
                sut.checkExpectedSigner(authUrl),
                sut.approveAuth(authUrl, "/pub/bitkit.to/:rw", "paykit.test"),
            ).forEach { assertIs<PubkyAuthRequestError.InvalidUrl>(it.exceptionOrNull(), query) }
        }
        verifyBlocking(pubkyService, never()) { approveAuth(any(), any(), any(), any()) }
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

        assertEquals(signer, sut.checkExpectedSigner(base).getOrThrow())
        assertEquals(signer, sut.checkExpectedSigner("$base&spk=$signer").getOrThrow())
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
    fun `a missing profile stops showing its saved name and picture until it returns`() = test {
        val stored = stubStoredPubky()
        sut = createSut()
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        stored.value = stored.value.copy(cachedImageUri = "pubky://old")
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)

        sut.loadProfile()
        runCurrent()

        assertTrue(profileSetupPending.value)
        assertNull(sut.profile.value)
        assertNull(sut.displayName.value)
        assertNull(sut.displayImageUri.value)
        assertNull(sut.cachedProfile.value)
        assertEquals(VALID_SELF_KEY, stored.value.ownerPublicKey)
        assertNull(stored.value.cachedProfileOwner)
        assertNull(stored.value.cachedName)
        assertNull(stored.value.cachedImageUri)

        stored.value = stored.value.copy(
            cachedProfileOwner = VALID_CONTACT_KEY_A,
            cachedName = "Other",
            cachedImageUri = "pubky://other",
        )
        runCurrent()
        assertEquals(VALID_CONTACT_KEY_A, sut.cachedProfile.value?.publicKey)
        assertNull(sut.displayName.value)
        assertNull(sut.displayImageUri.value)

        stubProfileRead(VALID_SELF_KEY, "New", image = "pubky://new")
        sut.loadProfile()
        runCurrent()
        assertEquals("New", sut.displayName.value)
        assertEquals("pubky://new", sut.displayImageUri.value)
        assertEquals("New", sut.cachedProfile.value?.name)
    }

    @Test
    fun `switching owners never shows the previous owner's cached name or image under the next owner`() = test {
        val stored = stubStoredPubky()
        sut = createSut()
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A, profileName = "Previous")
        stored.value = stored.value.copy(cachedImageUri = "pubky://previous")
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        // Simulate a failed store reset during sign-out so A's cached profile survives the switch to B.
        doAnswer { throw TestAppError("disk busy") }.whenever(pubkyStore).reset()
        assertTrue(sut.signOut().isSuccess)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        assertTrue(sut.adoptRingIdentity(ringPubky).isSuccess)
        runCurrent()

        // While B has no profile, A's cache stays stored and exposed under A's own key, never as B's display fields.
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
        assertNull(sut.displayName.value)
        assertNull(sut.displayImageUri.value)
        assertEquals(VALID_CONTACT_KEY_A, sut.cachedProfile.value?.publicKey)
        assertEquals("Previous", stored.value.cachedName)
        assertEquals("pubky://previous", stored.value.cachedImageUri)

        // Store updates (such as a contact edit setting ownerPublicKey = B while preserving cachedProfileOwner = A)
        // still keep A's cached name and image off B's display flows.
        stored.value = stored.value.copy(ownerPublicKey = VALID_SELF_KEY)
        runCurrent()
        assertNull(sut.displayName.value)
        assertNull(sut.displayImageUri.value)
        assertEquals(VALID_CONTACT_KEY_A, sut.cachedProfile.value?.publicKey)

        // When B loads its own profile without an avatar, B's name shows and cached avatars never leak.
        stubProfileRead(VALID_SELF_KEY, "Next", image = null)
        sut.loadProfile()
        runCurrent()
        assertEquals("Next", sut.displayName.value)
        assertNull(sut.displayImageUri.value)

        // Even if a stale cached image URI remains in storage, a live avatarless profile keeps displayImageUri null.
        stored.value = stored.value.copy(cachedImageUri = "pubky://stale")
        runCurrent()
        assertNull(sut.displayImageUri.value)
    }

    @Test
    fun `a missing profile check keeps the preview when the copy could not be read`() = test {
        val stored = stubStoredPubky()
        stored.value = PubkyStoreData(
            ownerPublicKey = VALID_SELF_KEY,
            cachedProfileOwner = VALID_SELF_KEY,
            cachedName = "Old",
            cachedImageUri = "pubky://old",
        )
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session")
        whenever { pubkyService.importSession("session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        sut = createSut()
        advanceUntilIdle()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertFalse(profileSetupPending.value)
        assertEquals("Old", sut.displayName.value)
        assertEquals("pubky://old", sut.displayImageUri.value)
        assertEquals(VALID_SELF_KEY, sut.cachedProfile.value?.publicKey)
        assertEquals(VALID_SELF_KEY, stored.value.cachedProfileOwner)
        assertEquals("Old", stored.value.cachedName)
        assertEquals("pubky://old", stored.value.cachedImageUri)
    }

    @Test
    fun `an offline restart with setup pending still shows an existing cached profile`() = test {
        val stored = stubStoredPubky()
        stored.value = PubkyStoreData(
            ownerPublicKey = VALID_SELF_KEY,
            cachedProfileOwner = VALID_SELF_KEY,
            cachedName = "BitkitOnly",
            cachedImageUri = "pubky://bitkit",
        )
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session")
        whenever { pubkyService.importSession("session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenAnswer { throw TestAppError("offline") }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
            .thenAnswer { throw TestAppError("offline") }

        sut = createSut()
        advanceUntilIdle()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
        assertEquals("BitkitOnly", sut.displayName.value)
        assertEquals("pubky://bitkit", sut.displayImageUri.value)
        assertEquals(VALID_SELF_KEY, sut.cachedProfile.value?.publicKey)
        assertEquals("BitkitOnly", stored.value.cachedName)
        assertEquals("pubky://bitkit", stored.value.cachedImageUri)
    }

    @Test
    fun `a missing profile stays hidden across restart while offline until it returns`() = test {
        val stored = stubStoredPubky()
        stored.value = PubkyStoreData(
            ownerPublicKey = VALID_SELF_KEY,
            cachedProfileOwner = VALID_SELF_KEY,
            cachedName = "Old",
            cachedImageUri = "pubky://old",
        )
        var mode = "missing"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session")
        whenever { pubkyService.importSession("session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            when (mode) {
                "missing" -> null
                "offline" -> throw TestAppError("offline")
                else -> createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New", image = "pubky://new"))
            }
        }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
            if (mode == "offline") throw TestAppError("offline") else null
        }

        // Confirm absence online, clearing cached preview fields while keeping ownerPublicKey.
        sut = createSut()
        advanceUntilIdle()
        assertEquals(VALID_SELF_KEY, stored.value.ownerPublicKey)
        assertNull(stored.value.cachedProfileOwner)
        assertNull(stored.value.cachedName)
        assertNull(stored.value.cachedImageUri)

        // Cold offline restart shows neither name nor photo.
        mode = "offline"
        sut = createSut()
        advanceUntilIdle()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
        assertNull(sut.profile.value)
        assertNull(sut.displayName.value)
        assertNull(sut.displayImageUri.value)
        assertNull(sut.cachedProfile.value)

        mode = "live"
        sut.loadProfile()
        advanceUntilIdle()

        assertFalse(profileSetupPending.value)
        assertEquals("New", sut.displayName.value)
        assertEquals("pubky://new", sut.displayImageUri.value)
        assertEquals("New", sut.cachedProfile.value?.name)
    }

    @Test
    fun `a legacy unowned cache clears on confirmed absence and stays hidden across offline restart`() = test {
        val stored = stubStoredPubky()
        stored.value = PubkyStoreData(cachedName = "Legacy", cachedImageUri = "pubky://legacy")
        var offline = false
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session")
        whenever { pubkyService.importSession("session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            if (offline) throw TestAppError("offline")
            null
        }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
            if (offline) throw TestAppError("offline")
            null
        }
        sut = createSut()
        advanceUntilIdle()

        assertTrue(profileSetupPending.value)
        assertNull(sut.displayName.value)
        assertNull(sut.displayImageUri.value)
        assertNull(stored.value.cachedProfileOwner)
        assertNull(stored.value.cachedName)
        assertNull(stored.value.cachedImageUri)

        // Cold offline restart keeps the cleared legacy cache hidden after session restore.
        offline = true
        sut = createSut()
        advanceUntilIdle()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
        assertNull(sut.displayName.value)
        assertNull(sut.displayImageUri.value)
    }

    @Test
    fun `a late missing-profile cache clear never touches the next owner's cache and failed writes do not throw`() =
        test {
            val stored = stubStoredPubky()
            sut = createSut()
            authenticateForTesting(publicKey = VALID_CONTACT_KEY_A, profileName = "OldA")
            stored.value = stored.value.copy(cachedImageUri = "pubky://oldA")

            val clearEntered = CompletableDeferred<Unit>()
            val releaseClear = CompletableDeferred<Unit>()
            var pauseNextUpdate = true
            doSuspendableAnswer { invocation ->
                val transform = invocation.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)
                if (pauseNextUpdate) {
                    pauseNextUpdate = false
                    clearEntered.complete(Unit)
                    releaseClear.await()
                }
                stored.value = transform(stored.value)
                Unit
            }.whenever(pubkyStore).update(any())
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).thenReturn(null)
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_CONTACT_KEY_A)).thenReturn(null)

            val missingLoad = async { sut.loadProfile() }
            clearEntered.await()

            // Sign out A and populate B's cached profile before A's delayed clear runs its store update lambda.
            assertTrue(sut.signOut().isSuccess)
            stored.value = PubkyStoreData(
                ownerPublicKey = VALID_SELF_KEY,
                cachedProfileOwner = VALID_SELF_KEY,
                cachedName = "NextB",
                cachedImageUri = "pubky://nextB",
            )

            releaseClear.complete(Unit)
            missingLoad.await()
            runCurrent()

            assertEquals(VALID_SELF_KEY, stored.value.ownerPublicKey)
            assertEquals(VALID_SELF_KEY, stored.value.cachedProfileOwner)
            assertEquals("NextB", stored.value.cachedName)
            assertEquals("pubky://nextB", stored.value.cachedImageUri)

            // A failed store write on confirmed absence is logged, never thrown, and missingProfile still hides.
            authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "SavedB")
            stored.value = stored.value.copy(cachedImageUri = "pubky://savedB")
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(null)
            doAnswer { throw TestAppError("disk full") }.whenever(pubkyStore).update(any())

            sut.loadProfile()
            runCurrent()

            assertTrue(profileSetupPending.value)
            assertNull(sut.displayName.value)
            assertNull(sut.displayImageUri.value)
            assertNull(sut.cachedProfile.value)
        }

    @Test
    fun `confirmed missing profile clears matching read-only profile after delayed sign-in while errors keep it`() =
        test {
            stubStoredPubky()
            val restore = stubSavedSessionRestore()
            restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("saved-secret")
            whenever(pubkyService.publicKeyFromSecret("saved-secret")).thenReturn(VALID_SELF_KEY)
            var mode = "public"
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
                when (mode) {
                    "public" -> createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "PublicOld"))
                    "offline" -> throw TestAppError("offline")
                    else -> null
                }
            }
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(null)
            sut.initialize()

            // Open Profile while session restoration is delayed so Bitkit loads the read-only public profile.
            sut.loadProfile()
            assertEquals("PublicOld", sut.readOnlyProfile.value?.name)
            assertNull(sut.publicKey.value)

            // Same account reconnects while profile read hits a temporary error: read-only profile stays.
            restore.answer = { VALID_SELF_KEY }
            mode = "offline"
            assertTrue(sut.restoreSessionIfNeeded())
            advanceUntilIdle()
            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
            assertEquals("PublicOld", sut.readOnlyProfile.value?.name)

            // Once deletion is confirmed, the matching read-only profile is cleared.
            mode = "missing"
            sut.loadProfile()
            advanceUntilIdle()
            assertNull(sut.readOnlyProfile.value)
            assertNull(sut.profile.value)
            assertTrue(profileSetupPending.value)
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
    fun `the ring row of the wallet's own pubky signs in with its own key and links nothing`() = test {
        val ownPubky = stubSeedPubky()

        val result = sut.adoptRingIdentity(ownPubky)

        assertTrue(result.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signIn("seed_secret") }
        verifyBlocking(sharedPubkyClient, never()) { ringCredential(any()) }
        verifyBlocking(keychain, never()) { upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any()) }
        assertNull(adoptedSource)
    }

    @Test
    fun `the wallet's own pubky signs in from its ring row also with a refusal left from before a sign-out`() = test {
        val ownPubky = stubSeedPubky()
        whenever(paykitWalletService.isSessionRefused()).thenReturn(true)
        whenever(paykitWalletService.mayBeSessionRefused()).thenReturn(true)
        whenever(paykitWalletService.knownRingManagedPubky()).thenReturn(PaykitRingManaged(ownPubky, true))

        assertTrue(sut.adoptRingIdentity(ownPubky).isSuccess)

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signIn("seed_secret") }
    }

    @Test
    fun `a ring row fails while the seed can't be read and never links by mistake`() = test {
        val pubky = stubRingCredential()
        for (read in listOf<() -> String?>({ null }, { throw TestAppError("Locked") })) {
            whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenAnswer { read() }

            val result = sut.adoptRingIdentity(pubky)

            assertTrue(result.isFailure)
            assertNull(sut.publicKey.value)
        }
        verifyBlocking(sharedPubkyClient, never()) { ringCredential(any()) }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(keychain, never()) { upsertString(eq(Keychain.Key.SHARED_PUBKY_SOURCE.name), any()) }
    }

    @Test
    fun `a sign-in with the own key that fails from a ring row clears that key again`() = test {
        val ownPubky = stubSeedPubky()
        whenever(pubkyService.signIn("seed_secret")).thenAnswer { throw TestAppError("Relay unavailable") }
        whenever(pubkyService.hasIdentityRecord(ownPubky)).thenReturn(true)

        val result = sut.adoptRingIdentity(ownPubky)

        assertTrue(result.isFailure)
        assertNull(sut.publicKey.value)
        verifyBlocking(keychain, atLeastOnce()) { delete(Keychain.Key.PUBKY_SECRET_KEY.name) }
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
    fun `reconnect discovers profile recreated elsewhere after offline restart via safe read-only refresh`() = test {
        val stored = stubStoredPubky()
        profileSetupPending.value = true
        var mode = "offline"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            when (mode) {
                "offline" -> throw PubkyException.Transport("offline")
                "recreated" -> createSnapshot(
                    VALID_SELF_KEY,
                    createPubkyProfile(name = "Recreated", image = "pubky://recreated"),
                )
                else -> null
            }
        }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
            if (mode == "offline") throw PubkyException.Transport("offline") else null
        }

        // Cold restart offline with setup pending restores session, fails initial profile load.
        sut = createSut()
        advanceUntilIdle()
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertNull(sut.profile.value)
        assertTrue(profileSetupPending.value)
        clearInvocations(pubkyService)

        // Profile recreated elsewhere; reconnect discovers it read-only without opening Profile or republishing.
        mode = "recreated"
        assertFalse(sut.restoreSessionIfNeeded())
        advanceUntilIdle()

        assertEquals("Recreated", sut.profile.value?.name)
        assertEquals("Recreated", sut.displayName.value)
        assertEquals("pubky://recreated", sut.displayImageUri.value)
        assertEquals("Recreated", stored.value.cachedName)
        assertFalse(profileSetupPending.value)
        verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        verify(pubkyService, never()).publishPubkyProfile(any(), anyOrNull(), any())
        verify(pubkyService, never()).publishBitkitProfileCopy(any(), any())
        verify(pubkyService, never()).uploadPubkyAppAvatar(any(), any(), any())
        verify(pubkyService, never()).signUp(any(), any(), any())

        // Subsequent reconnects make no extra profile requests once loaded.
        repeat(2) {
            assertFalse(sut.restoreSessionIfNeeded())
            advanceUntilIdle()
        }
        verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
    }

    @Test
    fun `reconnect after offline restart checks once when setup stays incomplete and drops stale sign-out results`() =
        test {
            stubStoredPubky()
            profileSetupPending.value = true
            var mode = "offline"
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
            whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
                if (mode == "offline") throw PubkyException.Transport("offline") else null
            }
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
                if (mode == "offline") throw PubkyException.Transport("offline") else null
            }

            sut = createSut()
            advanceUntilIdle()
            clearInvocations(pubkyService)

            // First reconnect confirms profile is still absent; setupPending stays true and later reconnects stop.
            mode = "missing"
            repeat(3) {
                assertFalse(sut.restoreSessionIfNeeded())
                advanceUntilIdle()
            }
            assertNull(sut.profile.value)
            assertTrue(profileSetupPending.value)
            verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
            verify(pubkyService, never()).publishPubkyProfile(any(), anyOrNull(), any())
            verify(pubkyService, never()).publishBitkitProfileCopy(any(), any())

            // Case 2: a stale reconnect response finishing after sign-out never restores profile or clears pending.
            mode = "offline"
            sut = createSut()
            advanceUntilIdle()
            val probeEntered = CompletableDeferred<Unit>()
            val releaseProbe = CompletableDeferred<Unit>()
            doSuspendableAnswer {
                probeEntered.complete(Unit)
                releaseProbe.await()
                createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Stale"))
            }.whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)

            assertFalse(sut.restoreSessionIfNeeded())
            probeEntered.await()
            assertTrue(sut.signOut().isSuccess)
            releaseProbe.complete(Unit)
            advanceUntilIdle()

            assertNull(sut.publicKey.value)
            assertNull(sut.profile.value)
        }

    @Test
    fun `queued full loadProfile still runs after background reconnect profile check finishes`() = test {
        stubStoredPubky()
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            throw PubkyException.Transport("offline")
        }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(null)

        sut = createSut()
        advanceUntilIdle()
        clearInvocations(pubkyService)

        val probeEntered = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        var attempts = 0
        doSuspendableAnswer {
            val call = ++attempts
            if (call == 1) {
                probeEntered.complete(Unit)
                releaseProbe.await()
                throw PubkyException.Transport("still offline")
            }
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Explicit"))
        }.whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)

        assertFalse(sut.restoreSessionIfNeeded())
        probeEntered.await()
        // A concurrent reconnect coalesces with the in-flight probe, while a queued explicit loadProfile still runs.
        assertFalse(sut.restoreSessionIfNeeded())
        val explicitLoad = async { sut.loadProfile() }
        runCurrent()

        releaseProbe.complete(Unit)
        explicitLoad.await()
        advanceUntilIdle()

        assertEquals("Explicit", sut.profile.value?.name)
        assertFalse(profileSetupPending.value)
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
    }

    @Test
    fun `reconnect rediscovery keeps interrupted deletion marker and public endpoint suppression intact`() = test {
        val stored = stubStoredPubky()
        deletedProfile.value = VALID_SELF_KEY
        profileSetupPending.value = true
        var mode = "offline"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            if (mode == "offline") {
                throw PubkyException.Transport("offline")
            } else {
                createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Recreated"))
            }
        }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(null)

        sut = createSut()
        advanceUntilIdle()
        clearInvocations(pubkyService, paykitWalletService)

        mode = "recreated"
        assertFalse(sut.restoreSessionIfNeeded())
        advanceUntilIdle()

        assertEquals("Recreated", sut.profile.value?.name)
        assertEquals("Recreated", stored.value.cachedName)
        // Interrupted deletion record stays set, setupPending stays true, and public endpoints never resume.
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        assertTrue(profileSetupPending.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
        verify(pubkyService, never()).publishPubkyProfile(any(), anyOrNull(), any())
        verify(pubkyService, never()).publishBitkitProfileCopy(any(), any())
        verify(pubkyService, never()).uploadPubkyAppAvatar(any(), any(), any())

        // A follow-up reconnect leaves the deletion marker, setupPending, and suppression unchanged.
        assertFalse(sut.restoreSessionIfNeeded())
        advanceUntilIdle()
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        assertTrue(profileSetupPending.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
    }

    @Test
    fun `reconnect rediscovery resets missingProfile after confirmed absence and retries after transient failure`() =
        test {
            val stored = stubStoredPubky()
            var mode = "missing"
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
            whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
                when (mode) {
                    "missing" -> null
                    "offline" -> throw PubkyException.Transport("offline")
                    else -> createSnapshot(
                        VALID_SELF_KEY,
                        createPubkyProfile(name = "Recreated", image = "pubky://recreated"),
                    )
                }
            }
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(null)

            // Confirm absence so missingProfile is marked for this sign-in and profileSetupPending is set.
            sut = createSut()
            advanceUntilIdle()
            assertNull(sut.profile.value)
            assertNull(sut.cachedProfile.value)
            assertTrue(profileSetupPending.value)

            // A transient lookup error while setup is pending arms pendingProfileRetrySignIn with missingProfile set.
            mode = "offline"
            sut.loadProfile()
            advanceUntilIdle()
            assertNull(sut.profile.value)
            assertTrue(profileSetupPending.value)
            clearInvocations(pubkyService)

            // First reconnect still fails transiently, keeping retry armed without clearing setupPending.
            assertFalse(sut.restoreSessionIfNeeded())
            advanceUntilIdle()
            assertNull(sut.profile.value)
            assertNull(sut.cachedProfile.value)
            assertTrue(profileSetupPending.value)

            // Second reconnect finds the recreated profile and resets missingProfile so cachedProfile is visible.
            mode = "recreated"
            assertFalse(sut.restoreSessionIfNeeded())
            advanceUntilIdle()

            assertEquals("Recreated", sut.profile.value?.name)
            assertEquals("Recreated", sut.cachedProfile.value?.name)
            assertEquals("pubky://recreated", sut.cachedProfile.value?.imageUri)
            assertEquals("Recreated", sut.displayName.value)
            assertEquals("pubky://recreated", sut.displayImageUri.value)
            assertEquals("Recreated", stored.value.cachedName)
            assertFalse(profileSetupPending.value)
            verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
            verify(pubkyService, never()).publishPubkyProfile(any(), anyOrNull(), any())
            verify(pubkyService, never()).publishBitkitProfileCopy(any(), any())
            verify(pubkyService, never()).uploadPubkyAppAvatar(any(), any(), any())
        }

    @Test
    fun `reconnect rediscovery preserves pending Paykit avatar across a subsequent name-only save`() = test {
        val stored = stubStoredPubky()
        val photo = "pubky://self/pub/paykit/blobs/avatar.jpg"
        stored.value = PubkyStoreData(pubkyAppAvatarPending = setOf(VALID_SELF_KEY))
        profileSetupPending.value = true
        var mode = "offline"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            if (mode == "offline") {
                throw PubkyException.Transport("offline")
            } else {
                createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Recreated", image = null))
            }
        }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
            if (mode == "offline") {
                throw PubkyException.Transport("offline")
            } else {
                PubkyProfileData(name = "Recreated", bio = "", image = photo, tags = listOf("btc"))
            }
        }

        sut = createSut()
        advanceUntilIdle()
        clearInvocations(pubkyService)

        mode = "recreated"
        assertFalse(sut.restoreSessionIfNeeded())
        advanceUntilIdle()

        assertEquals("Recreated", sut.profile.value?.name)
        assertEquals(photo, sut.profile.value?.imageUrl)
        assertEquals(emptyList(), sut.profile.value?.tags)
        assertTrue(VALID_SELF_KEY in stored.value.pubkyAppAvatarPending)
        verify(pubkyService, never()).publishPubkyProfile(any(), anyOrNull(), any())
        verify(pubkyService, never()).publishBitkitProfileCopy(any(), any())
        verify(pubkyService, never()).uploadPubkyAppAvatar(any(), any(), any())

        // Edit Profile name-only save uses profileEditBase() without calling loadProfile() (revision != null).
        val base = sut.profileEditBase()
        assertNotNull(base.revision)
        assertEquals(photo, base.profile?.imageUrl)
        var savedCopy: PubkyProfileData? = null
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.thenAnswer {
            savedCopy = it.getArgument(0)
            Unit
        }

        sut.saveProfile(
            name = "Renamed",
            bio = "",
            links = emptyList(),
            tags = base.profile?.tags.orEmpty(),
            imageUrl = base.profile?.imageUrl,
            editBase = base,
        ).getOrThrow()
        advanceUntilIdle()

        assertEquals("Renamed", sut.profile.value?.name)
        assertEquals(photo, sut.profile.value?.imageUrl)
        assertTrue(VALID_SELF_KEY in stored.value.pubkyAppAvatarPending)
        assertEquals(photo, savedCopy?.image)
        assertEquals(listOf("btc"), savedCopy?.tags)
    }

    @Test
    fun `reconnect rediscovery marks MissingCopy tags as unread so a later edit merges another phone's tags`() = test {
        val stored = stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        var remoteCopy: PubkyProfileData? = null
        var copyOnline = false
        var savedCopy: PubkyProfileData? = null
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { remoteCopy }
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.thenAnswer {
            if (!copyOnline) throw TestAppError("offline")
            savedCopy = it.getArgument(0)
            Unit
        }
        // Failed initial copy publish leaves MissingCopy recorded while marking VALID_SELF_KEY as a pubky.app owner.
        assertIs<PubkyProfileTagsNotSavedError>(
            sut.createIdentity("Initial", "", emptyList(), listOf("local"), null).exceptionOrNull(),
        )
        advanceUntilIdle()
        assertTrue(VALID_SELF_KEY in stored.value.pubkyAppProfileOwners)

        var fetchMode = "missing"
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            when (fetchMode) {
                "missing" -> null
                "offline" -> throw PubkyException.Transport("offline")
                else -> createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Recreated"))
            }
        }
        // Confirmed absence sets profileSetupPending = true; transient failure arms pendingProfileRetrySignIn.
        sut.loadProfile()
        advanceUntilIdle()
        assertNull(sut.profile.value)
        assertTrue(profileSetupPending.value)

        fetchMode = "offline"
        sut.loadProfile()
        advanceUntilIdle()

        // Profile recreated elsewhere with Bitkit copy still missing -> readProfileCopy returns MissingCopy.profile.
        fetchMode = "recreated"
        assertFalse(sut.restoreSessionIfNeeded())
        advanceUntilIdle()

        assertEquals("Recreated", sut.profile.value?.name)
        val editBase = sut.profileEditBase()
        assertTrue(editBase.tagsUnread)

        // Another phone saved tags to Bitkit's copy; a name-only edit must merge them instead of wiping them.
        remoteCopy = PubkyProfileData(name = "Recreated", bio = "", tags = listOf("other-phone"))
        copyOnline = true
        sut.saveProfile(
            name = "Renamed",
            bio = "",
            links = emptyList(),
            tags = editBase.profile?.tags.orEmpty(),
            imageUrl = editBase.profile?.imageUrl,
            editBase = editBase,
        ).getOrThrow()
        advanceUntilIdle()

        assertEquals(listOf("other-phone"), savedCopy?.tags)
        assertEquals(listOf("other-phone"), sut.profile.value?.tags)
    }

    @Test
    fun `reconnect rediscovery marks null Bitkit copy tags as unread so a later edit merges another phone's tags`() =
        checkTagsSavedElsewhereAreKept(copyAtReconnect = null)

    @Test
    fun `reconnect rediscovery marks a former profile's tags as unread so a later edit keeps another phone's tags`() =
        checkTagsSavedElsewhereAreKept(PubkyProfileData(name = "Old", bio = "", tags = listOf("old")))

    @Test
    fun `reconnect rediscovery marks tags as unread though a former profile was the same otherwise`() =
        checkTagsSavedElsewhereAreKept(PubkyProfileData(name = "Recreated", bio = "", tags = listOf("old")))

    private fun checkTagsSavedElsewhereAreKept(copyAtReconnect: PubkyProfileData?) =
        test {
            stubStoredPubky()
            profileSetupPending.value = true
            var mode = "offline"
            var remoteCopy = copyAtReconnect
            var savedCopy: PubkyProfileData? = null
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
            whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
                if (mode == "offline") {
                    throw PubkyException.Transport("offline")
                } else {
                    createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Recreated"))
                }
            }
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { remoteCopy }
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.thenAnswer {
                savedCopy = it.getArgument(0)
                Unit
            }

            sut = createSut()
            advanceUntilIdle()

            // Profile recreated elsewhere before the other phone finishes writing Bitkit's copy.
            mode = "recreated"
            assertFalse(sut.restoreSessionIfNeeded())
            advanceUntilIdle()

            assertEquals("Recreated", sut.profile.value?.name)
            val editBase = sut.profileEditBase()
            assertTrue(editBase.tagsUnread)
            assertEquals(emptyList(), editBase.profile?.tags)

            // The other phone's Bitkit copy lands with tags before a name-only edit on this phone.
            remoteCopy = PubkyProfileData(name = "Recreated", bio = "", tags = listOf("other-phone"))
            sut.saveProfile(
                name = "Renamed",
                bio = "",
                links = emptyList(),
                tags = editBase.profile?.tags.orEmpty(),
                imageUrl = editBase.profile?.imageUrl,
                editBase = editBase,
            ).getOrThrow()
            advanceUntilIdle()

            assertEquals(listOf("other-phone"), savedCopy?.tags)
            assertEquals(listOf("other-phone"), sut.profile.value?.tags)
        }

    @Test
    fun `reconnect rediscovery started before a partial profile deletion never installs or caches it`() = test {
        val stored = stubStoredPubky()
        stubContacts()
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            throw PubkyException.Transport("offline")
        }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
            throw TestAppError("offline")
        }

        sut = createSut()
        advanceUntilIdle()
        clearInvocations(pubkyService)

        val probeEntered = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        var heldProbe = false
        doSuspendableAnswer {
            if (!heldProbe) {
                heldProbe = true
                probeEntered.complete(Unit)
                releaseProbe.await()
            }
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Stale Deleted", image = "pubky://stale"))
        }.whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)

        assertFalse(sut.restoreSessionIfNeeded())
        probeEntered.await()

        // Server profile deletion succeeds while the later copy delete fails, so profileWriteGeneration stays put.
        assertTrue(sut.deleteProfile().isFailure)
        assertEquals(VALID_SELF_KEY, deletedProfile.value)

        releaseProbe.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.profile.value)
        assertNull(sut.cachedProfile.value)
        assertNull(sut.displayName.value)
        assertNull(stored.value.cachedName)
        assertFalse(VALID_SELF_KEY in stored.value.pubkyAppProfileOwners)
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        assertTrue(profileSetupPending.value)
    }

    @Test
    fun `reconnect rediscovery never installs a profile whose deletion is under way`() = test {
        val stored = stubStoredPubky()
        stubContacts()
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            throw PubkyException.Transport("offline")
        }
        sut = createSut()
        advanceUntilIdle()

        val probeEntered = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            // The deletion's own read isn't held.
            if (probeEntered.complete(Unit)) releaseProbe.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Going"))
        }.whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        val withdrawalEntered = CompletableDeferred<Unit>()
        val releaseWithdrawal = CompletableDeferred<Unit>()
        whenever { paykitWalletService.withdrawPublicEndpoints() }.doSuspendableAnswer {
            withdrawalEntered.complete(Unit)
            releaseWithdrawal.await()
        }

        assertFalse(sut.restoreSessionIfNeeded())
        probeEntered.await()
        val deletion = async { sut.deleteProfile() }
        withdrawalEntered.await()
        releaseProbe.complete(Unit)
        advanceUntilIdle()

        assertNull(sut.profile.value)
        assertNull(stored.value.cachedName)
        releaseWithdrawal.complete(Unit)
        deletion.await()
    }

    @Test
    fun `stale reconnect rediscovery finishing after owner change never leaks onto new owner`() = test {
        val stored = stubStoredPubky()
        profileSetupPending.value = true
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("restored_session")
        whenever { pubkyService.importSession("restored_session") }.thenReturn(VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            throw PubkyException.Transport("offline")
        }
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(null)

        sut = createSut()
        advanceUntilIdle()
        clearInvocations(pubkyService)

        val probeEntered = CompletableDeferred<Unit>()
        val releaseProbe = CompletableDeferred<Unit>()
        doSuspendableAnswer {
            probeEntered.complete(Unit)
            releaseProbe.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Stale Alice", image = "pubky://stale-a"))
        }.whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)

        assertFalse(sut.restoreSessionIfNeeded())
        probeEntered.await()

        // Owner changes to VALID_CONTACT_KEY_A while VALID_SELF_KEY's reconnect probe is still in flight.
        assertTrue(sut.signOut().isSuccess)
        val seenProfiles = mutableListOf<Pair<String?, String?>>()
        val seenCached = mutableListOf<Pair<String?, String?>>()
        val seenDisplayNames = mutableListOf<String?>()
        val seenStored = mutableListOf<Pair<String?, String?>>()
        val profileCollector = launch { sut.profile.collect { seenProfiles += it?.publicKey to it?.name } }
        val cachedCollector = launch { sut.cachedProfile.collect { seenCached += it?.publicKey to it?.name } }
        val displayCollector = launch { sut.displayName.collect { seenDisplayNames += it } }
        val storeCollector = launch { stored.collect { seenStored += it.cachedProfileOwner to it.cachedName } }
        try {
            val bobSignIn = async {
                authenticateForTesting(publicKey = VALID_CONTACT_KEY_A, profileName = "Current Bob")
            }
            runCurrent()
            assertEquals(VALID_CONTACT_KEY_A, sut.publicKey.value)

            releaseProbe.complete(Unit)
            bobSignIn.await()
            advanceUntilIdle()
        } finally {
            profileCollector.cancel()
            cachedCollector.cancel()
            displayCollector.cancel()
            storeCollector.cancel()
        }

        assertTrue(seenProfiles.none { it.first == VALID_SELF_KEY || it.second == "Stale Alice" })
        assertTrue(seenCached.none { it.first == VALID_SELF_KEY || it.second == "Stale Alice" })
        assertTrue(seenDisplayNames.none { it == "Stale Alice" })
        assertTrue(seenStored.none { it.first == VALID_SELF_KEY || it.second == "Stale Alice" })
        assertTrue(seenProfiles.any { it == (VALID_CONTACT_KEY_A to "Current Bob") })
        assertTrue(seenCached.any { it == (VALID_CONTACT_KEY_A to "Current Bob") })
        assertTrue(seenDisplayNames.any { it == "Current Bob" })
        assertEquals(VALID_CONTACT_KEY_A, sut.publicKey.value)
        assertEquals("Current Bob", sut.profile.value?.name)
        assertEquals("Current Bob", sut.cachedProfile.value?.name)
        assertEquals("Current Bob", sut.displayName.value)
        assertEquals("Current Bob", stored.value.cachedName)
        assertEquals(VALID_CONTACT_KEY_A, stored.value.cachedProfileOwner)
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
    fun `a restore put off by a failed read is over once the next read finds no identity`() = test {
        var readable = false
        whenever(keychain.loadString(any())).thenAnswer { if (readable) null else throw KeychainError.FailedToLoad("") }
        sut.initialize()
        assertFalse(sut.restoreSessionIfNeeded())
        assertTrue(sut.awaitsSession.value, "There may be one")

        readable = true
        assertFalse(sut.restoreSessionIfNeeded())

        assertFalse(sut.awaitsSession.value)
        assertFalse(sut.sessionRestorationFailed.value)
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
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)

        val result = sut.refreshSessionIfPossible(checkNotNull(sut.currentSignIn()))

        assertEquals(false, result.getOrNull())
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `a session refresh waiting on a sign-out leaves the ended sign-in signed out`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        val ending = checkNotNull(sut.currentSignIn())
        val revocation = holdRevocation()
        val signOut = async { sut.signOut() }
        revocation.started.await()

        val refresh = async { sut.refreshSessionIfPossible(ending) }
        advanceUntilIdle()
        revocation.release.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, refresh.await().exceptionOrNull())
        assertTrue(signOut.await().isSuccess)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `a save refreshing its session while a pending sign-up waits on the save fails without waiting`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.signIn("local_secret")).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)
        profileSetupPending.value = true
        // The save holds the profile write lock while its first publish waits, then fails on the session.
        val held = Held()
        var publishes = 0
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }.doSuspendableAnswer {
            val update = it.getArgument<PubkyProfileUpdate>(0)
            if (++publishes == 1) {
                held.started.complete(Unit)
                held.release.await()
                throw AppError(PubkyException.Identity("Session expired"))
            }
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = update.name ?: "Old"))
        }
        val save = async { saveNewProfile() }
        held.started.await()
        // The sign-up holds the initialize lock and waits for the save's profile write lock.
        val signUp = async { sut.createIdentity("Signup", "", emptyList(), emptyList(), null) }
        advanceUntilIdle()

        held.release.complete(Unit)
        advanceUntilIdle()

        assertTrue(save.isCompleted)
        assertTrue(signUp.isCompleted)
        assertTrue(save.await().isFailure)
        verifyBlocking(pubkyService, never()) { signIn("local_secret") }
    }

    @Test
    fun `an avatar upload a sign-out ends reports the sign-out without refreshing the session`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        val ending = checkNotNull(sut.currentSignIn())
        // The sign-out is revoking the session when the upload fails on it, so the sign-in has not ended yet.
        val revocation = holdRevocation()
        val signOut = async(start = CoroutineStart.LAZY) { sut.signOut() }
        whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
            signOut.start()
            revocation.started.await()
            throw AppError(PubkyException.Identity("Session revoked"))
        }

        val upload = async { sut.uploadAvatar(byteArrayOf(1), signIn = ending) }
        advanceUntilIdle()
        revocation.release.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, upload.await().exceptionOrNull())
        assertTrue(signOut.await().isSuccess)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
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
        isProfileUnread.value = false
        setUp()
    }

    /** Has the store keep what is written to it, also as an identity signs out. */
    private fun stubStoredPubky() = MutableStateFlow(PubkyStoreData()).also { stored ->
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        whenever { pubkyStore.reset() }.thenAnswer {
            stored.value = stored.value.signedOut()
            Unit
        }
    }

    /** Tells that the calls that remove [publicKeys] come now, as the wallet service does in a deletion. */
    private suspend fun KInvocationOnMock.removes(vararg publicKeys: String) {
        if (getArgument<Any>(0) is String) {
            val onRemoving = getArgument<suspend (String) -> Unit>(1)
            publicKeys.forEach { onRemoving(it) }
        } else if (publicKeys.isNotEmpty()) {
            getArgument<suspend (List<String>) -> Unit>(0)(publicKeys.toList())
        }
    }

    /** A failure of the wallet that surely changed nothing. */
    private fun refusal() = WalletException.NotSent(mock<WalletFailure> { on { code() } doReturn "refused" })

    private class Held {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
    }

    /** Holds the next sign-out's revocation, which runs after it closed the wallet, until released. */
    private fun holdRevocation(): Held {
        val held = Held()
        whenever { pubkyService.signOut() }.doSuspendableAnswer {
            held.started.complete(Unit)
            held.release.await()
        }
        return held
    }

    /** Holds the next own-profile publish until released, then answers it with [answer]. */
    private fun holdProfilePublish(answer: suspend () -> PubkyProfileSnapshot): Held {
        val held = Held()
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }.doSuspendableAnswer {
            held.started.complete(Unit)
            held.release.await()
            answer()
        }
        return held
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

    /** For the pubky signed in now, or the wallet's own one when none is. */
    private suspend fun PubkyRepo.createIdentity(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        avatarBytes: ByteArray?,
    ) = createIdentity(name, bio, links, tags, avatarBytes, onlyFor = publicKey.value)

    private suspend fun stubSeedPubky(): String {
        val pubky = VALID_SELF_KEY.removePrefix("pubky")
        whenever(pubkyService.publicKeyFromSecret("seed_secret")).thenReturn(pubky)
        return pubky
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
    fun `a profile saved after this wallet deleted one shares its endpoints again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        deletedProfile.value = VALID_SELF_KEY
        clearInvocations(paykitWalletService)

        assertTrue(saveNewProfile().isSuccess)

        assertNull(deletedProfile.value)
        verify(paykitWalletService).resumePublicEndpoints()
    }

    @Test
    fun `a profile created after a deletion clears its record and shares its endpoints again`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        deletedProfile.value = VALID_SELF_KEY
        stubSeedPubky()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

        assertTrue(sut.createIdentity("Again", "", emptyList(), emptyList(), null).isSuccess)

        assertNull(deletedProfile.value)
        verify(paykitWalletService).resumePublicEndpoints()
        httpClient.close()
    }

    @Test
    fun `a profile created again on pubky app needs no setup here any more`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        sut.loadProfile()
        assertNull(sut.profile.value)
        assertTrue(profileSetupPending.value, "deleted on pubky.app")

        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Again")))
        sut.loadProfile()

        assertEquals("Again", sut.profile.value?.name)
        assertFalse(profileSetupPending.value)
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
    fun `a profile deletion signs out even when the session can't be revoked`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.signOut()).thenAnswer { throw TestAppError("offline") }

        assertTrue(sut.deleteProfileWithSessionRetry().isSuccess)

        verify(pubkyService).clearSessionAccess()
        assertNull(sut.signIn.value)
    }

    @Test
    fun `only a profile deletion has the Paykit app leave, before the session goes`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        assertTrue(sut.deleteProfileWithSessionRetry().isSuccess)

        inOrder(paykitWalletService, pubkyService) {
            verifyBlocking(paykitWalletService) { leave(VALID_SELF_KEY) }
            verifyBlocking(pubkyService) { signOut() }
        }
        verifyBlocking(paykitWalletService, never()) { signOut() }

        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertTrue(sut.signOut().isSuccess)
        verifyBlocking(paykitWalletService, times(1)) { leave(any()) }
        verifyBlocking(paykitWalletService) { signOut() }
    }

    @Test
    fun `a profile deletion ends whatever becomes of the Paykit app`() = test {
        val answers = listOf<suspend () -> Unit>({ throw TestAppError("storage") }, { awaitCancellation() })
        var index = 0
        whenever(paykitWalletService.leave(any())).doSuspendableAnswer { answers[index]() }
        repeat(answers.size) {
            index = it
            authenticateForTesting(publicKey = VALID_SELF_KEY)

            assertTrue(sut.deleteProfileWithSessionRetry().isSuccess, "$index")

            assertNull(sut.signIn.value, "$index")
        }
        // One that failed may have left the wallet open.
        verifyBlocking(paykitWalletService, times(1)) { signOut() }
    }

    @Test
    fun `a profile deletion waits no longer than a sign-out for a wallet that couldn't leave`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.leave(any())).doSuspendableAnswer { throw TestAppError("storage") }
        val stopped = CompletableDeferred<Unit>()
        whenever(paykitWalletService.signOut()).doSuspendableAnswer { stopped.await() }

        val deletion = async { sut.deleteProfileWithSessionRetry() }
        advanceTimeBy(30.seconds)
        val hasEnded = deletion.isCompleted
        // Nothing cancels a deletion, so a failed test would never end.
        stopped.complete(Unit)

        assertTrue(hasEnded)
        assertTrue(deletion.await().isSuccess)
        assertNull(sut.signIn.value)
        // Its backup goes with the store.
        verifyBlocking(backupRepo, never()) { finishPaykitStoreBackup() }
    }

    @Test
    fun `a profile deletion a sign-out overtakes ends as the sign-in's change, not an error`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.currentPublicKey()).thenReturn(VALID_SELF_KEY)
        // The last step before the deletion's own sign-out: another sign-out runs first.
        whenever(pubkyService.deleteBitkitProfileCopy(any())).doSuspendableAnswer { sut.signOut().getOrThrow() }

        val error = sut.deleteProfileWithSessionRetry().exceptionOrNull()

        verifyBlocking(pubkyService) { deleteBitkitProfileCopy(any()) }
        assertEquals(PubkyContactError.SignInChanged, error)
    }

    @Test
    fun `deleteProfile withdraws the public endpoints before it deletes the profile`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        sut.deleteProfile()

        val order = inOrder(paykitWalletService, pubkyService)
        order.verify(paykitWalletService).withdrawPublicEndpoints()
        order.verify(pubkyService).deletePubkyProfile("revision-Test", VALID_SELF_KEY)
    }

    @Test
    fun `a profile deletion is under way until its sign-out ended`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val seen = mutableListOf<Boolean>()
        whenever(paykitWalletService.withdrawPublicEndpoints()).doSuspendableAnswer {
            seen += sut.isDeletingProfile()
        }
        var ended: Job? = null
        whenever(paykitWalletService.leave(any())).doSuspendableAnswer {
            seen += sut.isDeletingProfile()
            ended = backgroundScope.launch { sut.awaitProfileDeletion() }
            assertFalse(checkNotNull(ended).isCompleted)
        }
        assertFalse(sut.isDeletingProfile())
        sut.awaitProfileDeletion()

        assertTrue(sut.deleteProfile().isSuccess)
        runCurrent()

        assertEquals(listOf(true, true), seen)
        assertFalse(sut.isDeletingProfile())
        assertTrue(checkNotNull(ended).isCompleted)
    }

    @Test
    fun `a profile deletion with a lost reply keeps the record made before the request`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        settingsFlow.value = settingsFlow.value.copy(sharesPublicPaykitEndpoints = true)
        var recorded: String? = null
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY))).thenAnswer {
            recorded = deletedProfile.value
            throw TestAppError("lost reply")
        }

        assertTrue(sut.deleteProfile().isFailure)

        assertEquals(VALID_SELF_KEY, recorded)
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        assertTrue(settingsFlow.value.sharesPublicPaykitEndpoints)
        verify(paykitWalletService, never()).resumePublicEndpoints()
        verifyBlocking(pubkyService, never()) { deleteBitkitProfileCopy(any()) }
    }

    @Test
    fun `a profile deletion that cannot be recorded keeps the contacts and the addresses`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val contacts = sut.contacts.value
        val stored = store.data
        doAnswer { throw TestAppError("storage") }.whenever(settingsStore).setDeletedPubkyProfile(VALID_SELF_KEY)

        assertTrue(sut.deleteProfile().isFailure)

        assertEquals(listOf(VALID_CONTACT_KEY_A), contacts.map { it.publicKey })
        assertEquals(contacts, sut.contacts.value)
        assertEquals(stored, store.data)
        verifyBlocking(paykitWalletService, never()) { deleteAllContacts(any(), any()) }
        verifyBlocking(paykitWalletService, never()) { withdrawPublicEndpoints() }
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        verifyBlocking(pubkyService, never()) { deleteBitkitProfileCopy(any()) }
    }

    @Test
    fun `a profile deletion that can't look the profile up keeps the contacts and the subscriptions`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val stored = store.data
        stubContacts(VALID_CONTACT_KEY_A)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenAnswer { throw TestAppError("offline") }

        assertTrue(sut.deleteProfile(endsSubscriptions = true).isFailure)

        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        assertEquals(stored.deletedContacts, store.data.deletedContacts)
        assertNull(deletedProfile.value)
        verifyBlocking(settingsStore, never()) { setDeletedPubkyProfile(VALID_SELF_KEY) }
        verifyBlocking(paykitWalletService, never()) { requireDeletableProfile(any()) }
        verifyBlocking(paykitWalletService, never()) { deleteAllContacts(any(), any()) }
        verifyBlocking(paykitWalletService, never()) { withdrawPublicEndpoints() }
    }

    @Test
    fun `a save from before a profile deletion doesn't show the deleted profile again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test")))
        val reading = Held()
        var reads = 0
        whenever { pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY) }.doSuspendableAnswer {
            if (reads++ == 0) {
                reading.started.complete(Unit)
                reading.release.await()
            }
            createProfileCopy("Left copy")
        }
        val base = sut.profileEditBase().copy(tagsUnread = true, keepsDeletion = true)
        val save = async { sut.saveProfile("Test", "", emptyList(), listOf("vip"), null, base) }
        reading.started.await()

        whenever { pubkyService.deletePubkyProfile(any(), any()) }.doSuspendableAnswer {
            doReturn(null).whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
            Unit
        }
        whenever { pubkyService.deleteBitkitProfileCopy(any()) }.thenAnswer { throw TestAppError("offline") }
        assertTrue(sut.deleteProfile().isFailure)
        val left = sut.reloadAfterFailedDeletion(checkNotNull(sut.currentSignIn())).getOrThrow()
        val isSaveHeld = !save.isCompleted
        reading.release.complete(Unit)

        assertTrue(save.await().isFailure)
        assertTrue(isSaveHeld)
        assertEquals("Left copy", sut.profile.value?.name)
        assertNull(left.revision)
        assertEquals(left, sut.profileEditBase())
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
    }

    @Test
    fun `a copy write still running when a profile deletion is sent brings nothing back`() = test {
        listOf("read", "write").forEachCase({ "copy held at its $it" }) { heldAt ->
            resetForCase()
            stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("old", "gone"))
            val steps = mutableListOf<String>()
            val held = Held()
            var isHolding = false
            suspend fun hold(step: String) {
                if (!isHolding || step != heldAt) return
                isHolding = false
                held.started.complete(Unit)
                held.release.await()
            }
            whenever { pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY) }.doSuspendableAnswer {
                hold("read")
                copy
            }
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
                hold("write")
                steps += "copy"
                copy = it.getArgument(0)
            }
            sut.loadProfile()
            val opened = sut.profileEditBase()
            // Another phone took a tag out, which the copy write finds.
            copy = copy.copy(tags = listOf("old"))
            steps.clear()
            stubRename()
            isHolding = true
            sut.saveProfile("Again", "", emptyList(), listOf("old", "gone"), null, opened).getOrThrow()
            held.started.await()

            whenever { pubkyService.deletePubkyProfile(any(), any()) }.doSuspendableAnswer {
                steps += "delete"
                doReturn(null).whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
                Unit
            }
            whenever { pubkyService.deleteBitkitProfileCopy(any()) }.thenAnswer { throw TestAppError("offline") }
            val deletion = async { sut.deleteProfile() }
            advanceUntilIdle()
            // One that is being written lands first, and one that isn't yet is refused.
            assertEquals(heldAt == "write", !deletion.isCompleted)
            if (heldAt == "write") held.release.complete(Unit)
            assertTrue(deletion.await().isFailure)
            val left = sut.reloadAfterFailedDeletion(checkNotNull(sut.currentSignIn())).getOrThrow()
            held.release.complete(Unit)
            advanceUntilIdle()

            assertEquals(if (heldAt == "write") listOf("copy", "delete") else listOf("delete"), steps)
            assertNull(left.revision)
            assertEquals(listOf("old"), left.profile?.tags)
            assertEquals(left, sut.profileEditBase())
            assertEquals(VALID_SELF_KEY, deletedProfile.value)
        }
    }

    @Test
    fun `a profile deletion that stops before the request ends only its own record`() = test {
        listOf(null, VALID_SELF_KEY).forEachCase({ "recorded before: ${it != null}" }) { before ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            deletedProfile.value = before
            clearInvocations(paykitWalletService)
            var recorded: String? = null
            doAnswer {
                recorded = deletedProfile.value
                isWalletPaused.value = true
            }.whenever(paykitWalletService).withdrawPublicEndpoints()

            assertTrue(sut.deleteProfile().isFailure)
            isWalletPaused.value = false

            assertEquals(VALID_SELF_KEY, recorded)
            assertEquals(before, deletedProfile.value)
            verify(paykitWalletService, times(if (before == null) 1 else 0)).resumePublicEndpoints()
            verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        }
    }

    @Test
    fun `a live profile read during its deletion leaves the record`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Live")))
        val withdrawing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { paykitWalletService.withdrawPublicEndpoints() }.doSuspendableAnswer {
            withdrawing.complete(Unit)
            release.await()
        }
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)))
            .thenAnswer { throw TestAppError("lost reply") }
        val deletion = async { sut.deleteProfile() }
        withdrawing.await()

        sut.loadProfile()
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
        release.complete(Unit)
        assertTrue(deletion.await().isFailure)

        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
    }

    @Test
    fun `a profile deletion that stops leaves the record of another one that sent its request`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val withdrawing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { paykitWalletService.withdrawPublicEndpoints() }.doSuspendableAnswer {
            // Only the first deletion waits here.
            if (withdrawing.complete(Unit)) {
                release.await()
                isWalletPaused.value = true
            }
        }
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)))
            .thenAnswer { throw TestAppError("lost reply") }
        val first = async { sut.deleteProfile() }
        withdrawing.await()

        assertTrue(sut.deleteProfile().isFailure)
        release.complete(Unit)
        assertTrue(first.await().isFailure)

        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
    }

    @Test
    fun `a profile deletion that stops leaves the record of another one that began at the same time`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var reads = 0
        val releaseRead = CompletableDeferred<Unit>()
        whenever(settingsStore.deletedPubkyProfile).thenReturn(
            flow {
                val record = deletedProfile.value
                // Only the first deletion's read waits, and then tells what it saw before.
                if (++reads == 1) releaseRead.await()
                emit(record)
            },
        )
        val release = List(2) { CompletableDeferred<Unit>() }
        var withdrawals = 0
        whenever { paykitWalletService.withdrawPublicEndpoints() }.doSuspendableAnswer {
            release[withdrawals++].await()
        }
        val deletions = List(2) { async { sut.deleteProfile() } }
        advanceUntilIdle()
        val readsWhileHeld = reads
        // Before any check, as nothing cancels a deletion that makes its record.
        releaseRead.complete(Unit)
        advanceUntilIdle()
        // The other one looks for an earlier record only once this one made its own.
        assertEquals(1, readsWhileHeld)
        assertEquals(2, withdrawals)

        isWalletPaused.value = true
        release[0].complete(Unit)
        advanceUntilIdle()

        assertEquals(1, deletions.count { it.isCompleted })
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()

        release[1].complete(Unit)
        assertTrue(deletions.awaitAll().all { it.isFailure })

        assertNull(deletedProfile.value)
        verify(paykitWalletService).resumePublicEndpoints()
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
    }

    @Test
    fun `a profile deletion that can't look the profile up ends only its own record`() = test {
        listOf("fails" to null, "cancelled" to null, "fails" to VALID_SELF_KEY)
            .forEachCase({ "lookup: ${it.first}, recorded before: ${it.second != null}" }) { (lookup, before) ->
                resetForCase()
                authenticateForTesting(publicKey = VALID_SELF_KEY)
                var recorded: String? = null
                var lookups = 0
                whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }.doSuspendableAnswer {
                    // The first one comes before anything goes, the next one right before the request.
                    if (lookups++ > 0) {
                        recorded = deletedProfile.value
                        if (lookup == "cancelled") awaitCancellation()
                        throw TestAppError("offline")
                    }
                    createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test"))
                }
                deletedProfile.value = before
                clearInvocations(paykitWalletService)

                val deletion = async { sut.deleteProfile() }
                advanceUntilIdle()
                if (lookup == "cancelled") deletion.cancelAndJoin() else assertTrue(deletion.await().isFailure)

                assertEquals(VALID_SELF_KEY, recorded)
                assertEquals(before, deletedProfile.value)
                verify(paykitWalletService, times(if (before == null) 1 else 0)).resumePublicEndpoints()
                verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
            }
    }

    @Test
    fun `a profile created while a deletion sends its request leaves the record and no copy`() = test {
        // A copy with tags is written before the sign-in begins, and one without them after it.
        val cases = listOf(false to emptyList<String>(), true to emptyList(), true to listOf("new"))
        cases.forEachCase({ "deletion ends first: ${it.first}, tags: ${it.second}" }) { (endsFirst, tags) ->
            resetForCase()
            clearInvocations(paykitWalletService)
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            val withdrawing = CompletableDeferred<Unit>()
            val withdrawn = CompletableDeferred<Unit>()
            doSuspendableAnswer {
                withdrawing.complete(Unit)
                withdrawn.await()
            }.whenever(paykitWalletService).withdrawPublicEndpoints()
            val requested = CompletableDeferred<Unit>()
            val answered = CompletableDeferred<Unit>()
            whenever { pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)) }.doSuspendableAnswer {
                requested.complete(Unit)
                doReturn(null).whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
                answered.await()
                throw TestAppError("lost reply")
            }
            val deletion = async { sut.deleteProfile() }
            withdrawing.await()
            whenever { pubkyStore.update(any()) }.doSuspendableAnswer {
                if (withdrawn.complete(Unit)) {
                    // The created profile is out but its sign-in hasn't begun, so the deletion still goes on.
                    requested.await()
                    if (tags.isNotEmpty()) {
                        answered.complete(Unit)
                        deletion.join()
                    }
                } else if (endsFirst && requested.isCompleted && answered.complete(Unit)) {
                    deletion.join()
                }
            }

            val created = sut.createIdentity("Again", "", emptyList(), tags, null)

            // Tags that weren't saved are told.
            assertEquals(tags.isEmpty(), created.isSuccess)
            assertNull(sut.profileEditBase().revision)

            assertTrue(requested.isCompleted)
            assertEquals(endsFirst, deletion.isCompleted)
            answered.complete(Unit)
            assertTrue(deletion.await().isFailure)
            assertEquals(VALID_SELF_KEY, deletedProfile.value)
            verify(paykitWalletService, never()).resumePublicEndpoints()
            advanceUntilIdle()
            assertNull(sut.profileEditBase().revision)
            assertFalse("new" in sut.profile.value?.tags.orEmpty())
            verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
        }
    }

    @Test
    fun `a profile deletion cancelled while it notes the address removal leaves none owed`() = test {
        val stored = stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val deletion = launch(start = CoroutineStart.LAZY) { sut.deleteProfile() }
        var isCancelled = false
        whenever { settingsStore.update(any()) }.doSuspendableAnswer {
            // Between the two writes that note it.
            if (!isCancelled && stored.value.hasWithdrawnLegacyPaykitEndpoints(VALID_SELF_KEY)) {
                isCancelled = true
                deletion.cancel()
                currentCoroutineContext().ensureActive()
            }
        }

        deletion.join()

        assertTrue(isCancelled)
        assertFalse(stored.value.hasWithdrawnLegacyPaykitEndpoints(VALID_SELF_KEY))
        assertNull(deletedProfile.value)
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
    }

    @Test
    fun `what a failed deletion left is shown without deciding anything else`() = test {
        listOf("live", "copy", "nothing", "unknown").forEachCase({ "left: $it" }) { left ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            val image = "pubky://old-picture"
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
                .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test", image = image)))
            sut.loadProfile()
            assertEquals(image, sut.profile.value?.imageUrl)
            deletedProfile.value = VALID_SELF_KEY
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
                when (left) {
                    "live" -> createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Live"))
                    "unknown" -> throw TestAppError("offline")
                    else -> null
                }
            }
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
                .thenReturn(createProfileCopy("Copy").takeIf { left == "copy" })
            clearInvocations(paykitWalletService)

            val base = sut.reloadAfterFailedDeletion(checkNotNull(sut.currentSignIn()))

            val name = mapOf("live" to "Live", "copy" to "Copy").getOrDefault(left, "Test")
            assertEquals(name, sut.profile.value?.name)
            assertEquals(image.takeIf { left == "unknown" }, sut.profile.value?.imageUrl)
            assertEquals(left == "unknown", base.isFailure)
            assertEquals("revision-Live".takeIf { left == "live" }, base.getOrNull()?.revision)
            assertEquals(VALID_SELF_KEY, deletedProfile.value)
            assertFalse(profileSetupPending.value)
            verify(paykitWalletService, never()).resumePublicEndpoints()
        }
    }

    @Test
    fun `a save refused while a deletion is open shares nothing again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        deletedProfile.value = VALID_SELF_KEY
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw PubkyException.ConcurrentUpdate("Pubky profile changed") }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Live")))
        clearInvocations(paykitWalletService)

        assertIs<PubkyProfileChangedError>(saveNewProfile().exceptionOrNull())
        advanceUntilIdle()

        assertEquals("revision-Live", sut.profileEditBase().revision)
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
    }

    @Test
    fun `a profile deletion that stops leaves what it began to another one still under way`() = test {
        listOf(true, false).forEachCase({ "other one stops too: $it" }) { stopsToo ->
            resetForCase()
            clearInvocations(paykitWalletService)
            val stored = stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            val withdrawing = List(2) { CompletableDeferred<Unit>() }
            val release = List(2) { CompletableDeferred<Unit>() }
            var withdrawals = 0
            // Stubbed without a call, which would run the earlier case's answer.
            doSuspendableAnswer {
                val index = withdrawals++
                withdrawing[index].complete(Unit)
                release[index].await()
            }.whenever(paykitWalletService).withdrawPublicEndpoints()
            whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)))
                .thenAnswer { throw TestAppError("lost reply") }
            val first = async { sut.deleteProfile() }
            withdrawing[0].await()
            val second = async { sut.deleteProfile() }
            withdrawing[1].await()

            isWalletPaused.value = true
            release[0].complete(Unit)
            assertTrue(first.await().isFailure)

            assertEquals(VALID_SELF_KEY, deletedProfile.value)
            assertTrue(stored.value.hasWithdrawnLegacyPaykitEndpoints(VALID_SELF_KEY))
            verify(paykitWalletService, never()).resumePublicEndpoints()

            isWalletPaused.value = stopsToo
            release[1].complete(Unit)
            assertTrue(second.await().isFailure)
            isWalletPaused.value = false

            assertEquals(VALID_SELF_KEY.takeIf { !stopsToo }, deletedProfile.value)
            assertEquals(!stopsToo, stored.value.hasWithdrawnLegacyPaykitEndpoints(VALID_SELF_KEY))
            verify(paykitWalletService, times(if (stopsToo) 1 else 0)).resumePublicEndpoints()
            verifyBlocking(pubkyService, times(if (stopsToo) 0 else 1)) { deletePubkyProfile(any(), any()) }
        }
    }

    @Test
    fun `a stopped profile deletion of a Ring identity shares again though the record can't be read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        adoptedSource = SharedPubkyContract.RING_SOURCE_PREFIX + VALID_SELF_KEY.removePrefix("pubky")
        whenever(settingsStore.deletedPubkyProfile).thenReturn(flow { throw TestAppError("storage") })
        whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }

        assertTrue(sut.deleteProfile().isFailure)

        verifyBlocking(settingsStore, never()) { setDeletedPubkyProfile(VALID_SELF_KEY) }
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        verify(paykitWalletService).resumePublicEndpoints()
    }

    @Test
    fun `a profile deletion that cannot be recorded ends no subscription`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        doAnswer { throw TestAppError("storage") }.whenever(settingsStore).setDeletedPubkyProfile(VALID_SELF_KEY)

        assertTrue(sut.deleteProfile(endsSubscriptions = true).isFailure)

        verifyBlocking(paykitWalletService, never()) { requireDeletableProfile(any()) }
        verifyBlocking(paykitWalletService, never()) { withdrawPublicEndpoints() }
    }

    @Test
    fun `a profile deletion can finish after restart without moving the surviving copy back`() = test {
        listOf(false, true).forEachCase({ "known owner: $it" }) { known ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            val owners = if (known) setOf(VALID_SELF_KEY) else emptySet()
            whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData(pubkyAppProfileOwners = owners)))
            deletedProfile.value = VALID_SELF_KEY
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(createProfileCopy("Surviving"))
            clearInvocations(pubkyService, paykitWalletService)

            val restarted = createSut()
            restarted.initialize()

            assertEquals("Surviving", restarted.profile.value?.name)
            assertNull(restarted.profileEditBase().revision)
            assertEquals(VALID_SELF_KEY, deletedProfile.value)
            verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }
            verify(paykitWalletService, never()).resumePublicEndpoints()
            assertTrue(restarted.deleteProfile().isSuccess)
            verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
            verifyBlocking(pubkyService) { deleteBitkitProfileCopy(VALID_SELF_KEY) }
        }
    }

    @Test
    fun `a tag never creates a profile again whose deletion began meanwhile`() = test {
        listOf(null, "revision").forEachCase({ "revision: $it" }) { revision ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
                .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test")))
            val base = sut.profileEditBase().copy(revision = revision, keepsDeletion = true)
            deletedProfile.value = VALID_SELF_KEY
            clearInvocations(pubkyService, paykitWalletService)

            val saved = sut.saveProfile("Test", "", emptyList(), listOf("friend"), null, base)

            // With a revision the save only ever changes a profile that is still there.
            assertEquals(PubkyProfileDeletionOpenError.takeIf { revision == null }, saved.exceptionOrNull())
            verifyBlocking(pubkyService, times(if (revision == null) 0 else 1)) {
                publishPubkyProfile(any(), anyOrNull(), any())
            }
            assertEquals(VALID_SELF_KEY.takeIf { revision == null }, deletedProfile.value)
        }
    }

    @Test
    fun `a profile whose copy alone is left after a failed deletion shows as gone from pubky app at once`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }

        sut.isProfileOnPubkyApp.test {
            assertTrue(awaitItem())

            assertTrue(sut.deleteProfile().isFailure)

            assertFalse(awaitItem())
            assertEquals("Test", sut.profile.value?.name)
        }
    }

    @Test
    fun `a profile deletion counts as open while its record can't be read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertFalse(sut.isProfileDeletionOpen.first())
        whenever(settingsStore.deletedPubkyProfile).thenReturn(flow { throw TestAppError("storage") })

        assertTrue(sut.isProfileDeletionOpen.first())
    }

    @Test
    fun `saving the surviving copy of a deleted profile creates the profile again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        deletedProfile.value = VALID_SELF_KEY
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenReturn(createProfileCopy("Surviving"))
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Again")))
        val restarted = createSut()
        restarted.initialize()
        assertTrue(restarted.isProfileDeletionOpen.first())
        clearInvocations(pubkyService, paykitWalletService)

        assertTrue(restarted.saveProfile("Again", "", emptyList(), emptyList(), null).isSuccess)

        verifyBlocking(pubkyService) { publishPubkyProfile(any(), isNull(), eq(VALID_SELF_KEY)) }
        assertFalse(restarted.isProfileDeletionOpen.first())
        verify(paykitWalletService).resumePublicEndpoints()
    }

    // Tapping Save in Edit Profile asks for the profile, also without another change than a tag or none at all.
    @Test
    fun `saving the surviving copy as it is or with another tag creates the profile again`() = test {
        listOf(listOf("friend"), listOf("friend", "work")).forEachCase({ "tags: $it" }) { tags ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            deletedProfile.value = VALID_SELF_KEY
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
                .thenReturn(createProfileCopy("Surviving", bio = "Hello").copy(tags = listOf("friend")))
            val restarted = createSut()
            restarted.initialize()
            val base = restarted.profileEditBase()
            val shown = checkNotNull(base.profile)
            // Another phone adds a tag meanwhile.
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
                .thenReturn(createProfileCopy("Surviving", bio = "Hello").copy(tags = listOf("friend", "other")))
            clearInvocations(pubkyService, paykitWalletService)

            restarted.saveProfile(shown.name, shown.bio, shown.links, tags, shown.imageUrl, base).getOrThrow()

            assertEquals(listOf("friend", "other") + (tags - "friend"), restarted.profile.value?.tags)
            val update = argumentCaptor<PubkyProfileUpdate>()
            verifyBlocking(pubkyService) { publishPubkyProfile(update.capture(), isNull(), eq(VALID_SELF_KEY)) }
            assertEquals("Surviving" to "Hello", update.firstValue.name to update.firstValue.bio)
            assertNull(deletedProfile.value)
            verify(paykitWalletService).resumePublicEndpoints()
        }
    }

    @Test
    fun `a profile deletion that fails once the profile is gone never publishes its endpoints again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        settingsFlow.value = settingsFlow.value.copy(sharesPublicPaykitEndpoints = true)
        whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }

        assertTrue(sut.deleteProfile().isFailure)

        verify(paykitWalletService, never()).resumePublicEndpoints()
        assertFalse(settingsFlow.value.sharesPublicPaykitEndpoints)
        // Recorded, so nothing turns sharing back on, and the screen isn't sent to profile setup mid-deletion.
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        assertFalse(profileSetupPending.value)
    }

    @Test
    fun `a profile deletion that may have taken the profile keeps legacy removal due at the next start`() = test {
        // One owed before stays owed, whatever becomes of the profile.
        listOf(
            Triple("profile gone", "not", 1),
            Triple("lost reply", "not", 1),
            Triple("profile kept", "not", 0),
            Triple("profile kept", "here", 1),
            Triple("profile kept", "in 3.2", 1),
        ).forEachCase({ "${it.first}, owed before: ${it.second}" }) { (case, owedBefore, removals) ->
            resetForCase()
            whenever(paykitWalletService.canOpenInThisBuild).thenReturn(false)
            val stored = stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            stored.value = stored.value.withLegacyPaykitWithdrawal(VALID_SELF_KEY, isOwed = owedBefore == "here")
            settingsFlow.value = settingsFlow.value.copy(publicPaykitCleanupPending = owedBefore == "in 3.2")
            var isNoted = false
            if (case == "profile kept") {
                // Another phone goes on with the wallet, so the deletion stops before its request.
                doAnswer {
                    isNoted = stored.value.hasWithdrawnLegacyPaykitEndpoints(VALID_SELF_KEY)
                    isWalletPaused.value = true
                }.whenever(paykitWalletService).withdrawPublicEndpoints()
            }
            whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY))).thenAnswer {
                isNoted = stored.value.hasWithdrawnLegacyPaykitEndpoints(VALID_SELF_KEY)
                if (case == "lost reply") throw TestAppError("offline")
                Unit
            }
            whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }

            assertTrue(sut.deleteProfile().isFailure)
            isWalletPaused.value = false

            assertTrue(isNoted)
            verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(any()) }
            createSut().initialize()
            verifyBlocking(pubkyService, times(removals)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        }
    }

    @Test
    fun `a profile deletion that outlived its sign-in records nothing for the next identity`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        settingsFlow.value = settingsFlow.value.copy(sharesPublicPaykitEndpoints = true)
        whenever { pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)) }.doSuspendableAnswer {
            sut.signOut()
            Unit
        }

        sut.deleteProfile()

        assertNull(deletedProfile.value)
    }

    @Test
    fun `a retried profile deletion after the profile went never publishes its endpoints again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        assertTrue(sut.deleteProfile().isFailure)

        assertTrue(sut.deleteProfile().isFailure)

        verify(paykitWalletService, never()).resumePublicEndpoints()
    }

    @Test
    fun `a profile deletion cancelled during the request keeps the endpoints withdrawn`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever { pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)) }.doSuspendableAnswer {
            awaitCancellation()
        }

        val deletion = launch { sut.deleteProfile() }
        advanceUntilIdle()
        deletion.cancelAndJoin()

        verify(paykitWalletService).withdrawPublicEndpoints()
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
    }

    @Test
    fun `a profile deletion cancelled right before the request leaves nothing of it open`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var isCancelled = false
        val deletion = launch(start = CoroutineStart.LAZY) { sut.deleteProfile() }
        // The last call before the profile goes, which notices no cancellation itself.
        whenever(paykitWalletService.onDeletionEnded(any())).thenAnswer {
            isCancelled = true
            deletion.cancel()
        }

        deletion.join()

        assertTrue(isCancelled)
        assertNull(deletedProfile.value)
        verify(paykitWalletService).resumePublicEndpoints()
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
    }

    @Test
    fun `a profile deletion cancelled before the request stays cancelled when the record cannot be read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.withdrawPublicEndpoints()).thenAnswer {
            throw CancellationException("cancelled")
        }
        whenever(settingsStore.deletedPubkyProfile).thenReturn(flow { throw TestAppError("storage") })

        assertFailsWith<CancellationException> { sut.deleteProfile() }

        verify(paykitWalletService, never()).resumePublicEndpoints()
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
    }

    @Test
    fun `a profile deletion cancelled while it publishes the endpoints again ends cancelled`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.withdrawPublicEndpoints()).thenAnswer { isWalletPaused.value = true }
        var resumes = 0
        whenever(paykitWalletService.resumePublicEndpoints()).thenAnswer {
            if (resumes++ == 0) throw CancellationException("cancelled")
        }

        assertFailsWith<CancellationException> { sut.deleteProfile() }

        verify(paykitWalletService, times(2)).resumePublicEndpoints()
    }

    @Test
    fun `a live profile loaded after this wallet deleted one shares its endpoints again`() = test {
        authenticateForTesting()
        val pk = checkNotNull(sut.publicKey.value)
        deletedProfile.value = pk
        whenever(pubkyService.fetchPubkyProfileWithRevision(pk))
            .thenReturn(createSnapshot(pk, createPubkyProfile(name = "Again")))
        clearInvocations(paykitWalletService)

        sut.loadProfile()

        assertNull(deletedProfile.value)
        verify(paykitWalletService).resumePublicEndpoints()
    }

    @Test
    fun `a profile load that began before a deletion never shares the deleted profile's endpoints again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val fetching = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }.doSuspendableAnswer {
            // Only the load's read waits; the deletion's own reads go through.
            if (fetching.complete(Unit)) release.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Stale"))
        }
        // The profile goes but the deletion fails after it, so the identity stays signed in with its record.
        whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        val load = launch { sut.loadProfile() }
        fetching.await()

        assertTrue(sut.deleteProfile().isFailure)
        clearInvocations(paykitWalletService)
        release.complete(Unit)
        load.join()

        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        // Nor is it taken for a profile whose tags can change.
        assertNull(sut.profileEditBase().revision)
        verify(paykitWalletService, never()).resumePublicEndpoints()
    }

    @Test
    fun `a profile save that began during a deletion never shares the deleted profile's endpoints again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        val deleting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever { pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)) }.doSuspendableAnswer {
            deleting.complete(Unit)
            release.await()
            Unit
        }
        whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        val deletion = async { sut.deleteProfile() }
        deleting.await()

        val save = async { saveNewProfile() }
        advanceUntilIdle()
        release.complete(Unit)
        assertTrue(deletion.await().isFailure)
        save.await()

        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
    }

    @Test
    fun `a sign-out clears this wallet's deletion record`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        deletedProfile.value = VALID_SELF_KEY

        sut.signOut()

        assertNull(deletedProfile.value)
    }

    @Test
    fun `a sign-out leaves nothing to decide about its ring sign-in`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        sut.signOut()

        verifyBlocking(settingsStore) { setRingSignInUndecided(false) }
    }

    @Test
    fun `a session backup restore clears this wallet's deletion record`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        deletedProfile.value = VALID_SELF_KEY

        sut.restoreSessionBackupState(null).getOrThrow()

        assertNull(deletedProfile.value)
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
        // An empty answer for the own profile gets a second look too.
        stubProfileReads(VALID_SELF_KEY, { null }, { createPubkyProfile(name = "Found") })
        clearInvocations(pubkyService)

        sut.loadProfile()

        assertEquals("Found", sut.profile.value?.name)
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)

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
            ProfileOvertake("deletion", profileName = null, owner = null) { sut.deleteProfile().map { Unit } },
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
            // Also from a build that can't open a wallet.
            whenever(paykitWalletService.canOpenInThisBuild).thenReturn(false)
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
        // Without a wallet a launch leaves them, but not the sign-in after a sign-out that asked for the removal.
        listOf(true, false).forEachCase({ "wallet $it" }) { canOpen ->
            resetForCase()
            whenever(paykitWalletService.canOpenInThisBuild).thenReturn(canOpen)
            val stored = stubStoredPubky()
            var session: String? = "saved_session"
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
            whenever { keychain.delete(Keychain.Key.PAYKIT_SESSION.name) }.thenAnswer {
                session = null
                Unit
            }
            whenever(pubkyService.importSession(any())).thenReturn(VALID_SELF_KEY)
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
            val tries = if (canOpen) 2 else 1
            verifyBlocking(pubkyService, times(tries)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }

            session = "new_session"
            repeat(2) {
                sut = createSut()
                advanceUntilIdle()
            }
            verifyBlocking(pubkyService, times(tries + 1)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
            assertEquals(PubkyStoreData(legacyPaykitEndpointsRemoved = setOf(VALID_SELF_KEY)), stored.value)
        }
    }

    @Test
    fun `without a wallet only paykit v0_1 endpoints whose sharing was switched off in 3_2 are removed`() = test {
        // 3.2 left the same mark for endpoints it still had to publish.
        listOf(false, true).forEachCase({ "shared $it" }) { isShared ->
            resetForCase()
            whenever(paykitWalletService.canOpenInThisBuild).thenReturn(false)
            val stored = stubStoredPubky()
            settingsFlow.value = SettingsData(
                sharesPublicPaykitEndpoints = isShared,
                publicPaykitCleanupPending = true,
            )
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
            whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
            var offline = true
            whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer {
                if (offline) throw TestAppError("offline")
            }

            createSut().initialize()
            offline = false
            repeat(2) { createSut().initialize() }

            val tries = if (isShared) 0 else 2
            verifyBlocking(pubkyService, times(tries)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
            val removed = if (isShared) emptySet() else setOf(VALID_SELF_KEY)
            assertEquals(PubkyStoreData(legacyPaykitEndpointsRemoved = removed), stored.value, "Shared $isShared")
            // Named by then, so no later identity takes it for its own.
            assertFalse(settingsFlow.value.isPublicPaykitWithdrawalOwed)
        }
    }

    @Test
    fun `a paykit v0_1 removal 3_2 left with nobody signed in isn't made for the next identity`() = test {
        whenever(paykitWalletService.canOpenInThisBuild).thenReturn(false)
        stubStoredPubky()
        settingsFlow.value = SettingsData(publicPaykitCleanupPending = true)
        createSut().initialize()

        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        createSut().initialize()

        verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(any()) }
    }

    @Test
    fun `an identity signed out before its restore has its paykit v0_1 endpoints removed by its next sign-in`() = test {
        listOf(
            Triple("saved_session", "secret", 1),
            // The secret alone brings the identity back too.
            Triple(null, "secret", 1),
            // Whose session it was can't be told.
            Triple("saved_session", null, 0),
        ).forEachCase({ "session ${it.first}, key ${it.second}" }) { (savedSession, savedKey, removals) ->
            resetForCase()
            whenever(paykitWalletService.canOpenInThisBuild).thenReturn(false)
            stubStoredPubky()
            settingsFlow.value = SettingsData(publicPaykitCleanupPending = true)
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(savedSession)
            whenever(keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(savedKey != null)
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(savedKey)
            whenever { pubkyService.publicKeyFromSecret("secret") }.thenReturn(VALID_SELF_KEY)
            assertTrue(sut.forgetUnrestoredIdentity().getOrThrow())

            whenever(keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(false)
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
            // Another identity that signs in first takes nothing over.
            listOf(VALID_CONTACT_KEY_A, VALID_SELF_KEY).forEach {
                whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(it)
                whenever(pubkyService.importSession(it)).thenReturn(it)
                createSut().initialize()
            }

            verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(VALID_CONTACT_KEY_A) }
            verifyBlocking(pubkyService, times(removals)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        }
    }

    @Test
    fun `a sign-out that doesn't finish its paykit v0_1 removal has the next sign-in run it again`() = test {
        listOf<Triple<String, suspend () -> Unit, Boolean>>(
            Triple("homeserver refuses", { throw TestAppError("offline") }, false),
            Triple("homeserver never answers", { awaitCancellation() }, false),
            Triple("removal finishes", {}, true),
        ).forEachCase({ it.first }) { (case, answer, isRemoved) ->
            resetForCase()
            val stored = stubStoredPubky()
            stored.value = PubkyStoreData(legacyPaykitEndpointsRemoved = setOf(VALID_CONTACT_KEY_A, VALID_SELF_KEY))
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer { answer() }
            // The first thing a sign-out does, which can end there.
            var isNotedFirst = false
            whenever(backupRepo.finishPaykitStoreBackup()).doSuspendableAnswer {
                isNotedFirst = stored.value.hasWithdrawnLegacyPaykitEndpoints(VALID_SELF_KEY)
                Result.success(Unit)
            }

            assertTrue(sut.signOut().isSuccess, case)

            assertTrue(isNotedFirst, case)
            assertEquals(isRemoved, stored.value.hasRemovedLegacyPaykitEndpoints(VALID_SELF_KEY), case)
            assertTrue(stored.value.hasRemovedLegacyPaykitEndpoints(VALID_CONTACT_KEY_A), case)
        }
    }

    @Test
    fun `signOut signs out even when stopping the Paykit wallet fails`() = test {
        authenticateForTesting()
        whenever(paykitWalletService.signOut()).thenAnswer { throw TestAppError("storage") }

        val result = sut.signOut()

        assertTrue(result.isSuccess)
        verifyBlocking(keychain, atLeastOnce()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
        assertNull(sut.signIn.value)
    }

    @Test
    fun `signOut has the open Paykit store backed up before the wallet closes`() = test {
        authenticateForTesting()
        val signIn = assertNotNull(sut.signIn.value)
        var backedUp: PubkySignIn? = null
        whenever(backupRepo.finishPaykitStoreBackup()).doSuspendableAnswer {
            backedUp = sut.signIn.value
            Result.success(Unit)
        }

        sut.signOut().getOrThrow()

        // The wallet closes too once the sign-in has ended.
        assertEquals(signIn, backedUp)
        inOrder(backupRepo, paykitWalletService) {
            // The requests don't stay on screen for as long as the backup takes.
            verify(paykitWalletService).endLists()
            verifyBlocking(backupRepo) { finishPaykitStoreBackup() }
            verifyBlocking(paykitWalletService) { signOut() }
        }
    }

    @Test
    fun `an identity signs out from before the last backup of its store until that ended or failed`() = test {
        val seen = mutableListOf<Boolean>()
        whenever(backupRepo.finishPaykitStoreBackup()).doSuspendableAnswer {
            seen += sut.isSigningOut
            Result.success(Unit)
        }
        whenever(paykitWalletService.endLists()).thenAnswer { seen += sut.isSigningOut }
        whenever(paykitWalletService.signOut()).thenAnswer { seen += sut.isSigningOut }

        authenticateForTesting()
        assertFalse(sut.isSigningOut)
        sut.signOut().getOrThrow()
        assertEquals(List(3) { true }, seen)
        assertFalse(sut.isSigningOut)

        assertTrue(sut.forgetUnrestoredIdentity().getOrThrow())
        assertEquals(List(6) { true }, seen)
        assertFalse(sut.isSigningOut)

        authenticateForTesting()
        whenever(pubkyService.clearSessionAccess()).thenAnswer { throw TestAppError("keychain") }
        whenever(keychain.delete(any())).thenAnswer { throw TestAppError("keychain") }
        assertTrue(sut.signOut().isFailure)
        assertEquals(List(9) { true }, seen)
        assertFalse(sut.isSigningOut)
    }

    @Test
    fun `signOut makes no last backup of a paused wallet's store`() = test {
        authenticateForTesting()
        isWalletPaused.value = true

        sut.signOut().getOrThrow()

        verifyBlocking(backupRepo, never()) { finishPaykitStoreBackup() }
        verifyBlocking(paykitWalletService) { signOut() }
    }

    @Test
    fun `signOut goes on when the Paykit store's last backup fails, or after three seconds of it`() = test {
        val cases = listOf<Triple<String, Long, suspend () -> Result<Unit>>>(
            Triple("fails", 0L) { Result.failure(TestAppError("offline")) },
            Triple("never ends", 3_000L) { awaitCancellation() },
        )
        cases.forEachCase({ it.first }) { (case, wait, backUp) ->
            resetForCase()
            clearInvocations(backupRepo, paykitWalletService)
            authenticateForTesting()
            whenever(backupRepo.finishPaykitStoreBackup()).doSuspendableAnswer { backUp() }
            val startedAt = currentTime

            assertTrue(sut.signOut().isSuccess, case)

            assertEquals(wait, currentTime - startedAt, case)
            assertNull(sut.signIn.value, case)
            verifyBlocking(backupRepo) { finishPaykitStoreBackup() }
            verifyBlocking(paykitWalletService) { signOut() }
        }
    }

    @Test
    fun `signOut leaves public endpoint sharing for the next identity to choose`() = test {
        authenticateForTesting()
        settingsFlow.value = settingsFlow.value.copy(
            sharesPublicPaykitEndpoints = true,
            hasConfirmedPublicPaykitEndpoints = true,
        )

        sut.signOut().getOrThrow()

        assertFalse(settingsFlow.value.sharesPublicPaykitEndpoints)
        assertFalse(settingsFlow.value.hasConfirmedPublicPaykitEndpoints)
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
            clearInvocations(pubkyService)
            whenever(paykitWalletService.signOut()).doSuspendableAnswer { stopWallet() }
            val startedAt = currentTime
            whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer { answer() }
            whenever(pubkyService.signOut()).doSuspendableAnswer { answer() }

            val result = sut.signOut()

            assertTrue(result.isSuccess, case)
            assertTrue(currentTime - startedAt <= 5_000, case)
            assertNull(sut.publicKey.value, case)
            assertNull(sut.signIn.value, case)
            // None of its steps takes the time of another.
            verifyBlocking(paykitWalletService) { signOut() }
            verifyBlocking(pubkyService) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
            verifyBlocking(pubkyService) { signOut() }
            verifyBlocking(pubkyService) { clearSessionAccess() }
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

        val order = inOrder(paykitWalletService, pubkyService)
        order.verify(paykitWalletService).signOut()
        order.verify(pubkyService).clearSessionAccess()
        verifyBlocking(pubkyService, never()) { signOut() }
        verifyBlocking(keychain, atLeastOnce()) { delete(Keychain.Key.PAYKIT_SESSION.name) }
    }

    @Test
    fun `forgetUnrestoredIdentity has the Paykit store backed up, whose wallet opens before the session is back`() =
        test {
            assertTrue(sut.forgetUnrestoredIdentity().getOrThrow())

            inOrder(backupRepo, paykitWalletService) {
                verify(paykitWalletService).endLists()
                verifyBlocking(backupRepo) { finishPaykitStoreBackup() }
                verifyBlocking(paykitWalletService) { signOut() }
            }
        }

    @Test
    fun `ensureDispatchSession backs up a replaced session only`() = test {
        val version = sut.backupStateVersion.value
        whenever(pubkyService.ensureDispatchSession("secret")).thenReturn(false, true)

        assertTrue(sut.ensureDispatchSession("secret") { true }.isSuccess)
        assertEquals(version, sut.backupStateVersion.value)
        assertTrue(sut.ensureDispatchSession("secret") { true }.isSuccess)
        assertEquals(version + 1, sut.backupStateVersion.value)
        // The wallet's own start calls this, so it never starts the wallet again.
        verify(paykitWalletService, never()).startIfInUse()
    }

    @Test
    fun `ensureDispatchSession signs in nothing once its start is no longer current`() = test {
        assertTrue(sut.ensureDispatchSession("secret") { false }.isSuccess)

        verifyBlocking(pubkyService, never()) { ensureDispatchSession(any()) }
    }

    @Test
    fun `signOut should evict pubky images and contacts' photos from caches`() = test {
        authenticateForTesting()
        val memoryCache = mock<MemoryCache>()
        val diskCache = mock<DiskCache>()
        val memoryCacheKey = MemoryCache.Key("pubky://image_uri")
        val contactPhotoKey = MemoryCache.Key("contact-photo:${"a".repeat(64)}")
        whenever(memoryCache.keys).thenReturn(setOf(memoryCacheKey, contactPhotoKey))
        whenever(imageLoader.memoryCache).thenReturn(memoryCache)
        whenever(imageLoader.diskCache).thenReturn(diskCache)

        sut.signOut()

        verify(memoryCache).remove(memoryCacheKey)
        verify(memoryCache).remove(contactPhotoKey)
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
    fun `adoptRingIdentity shows no edits a failed sign-out left of another identity`() = test {
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A)
        whenever { paykitWalletService.contacts() }.thenAnswer { throw PaykitWalletClosedError() }
        val edits = contactEdit(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B, "Bob")
        var stored = PubkyStoreData(contactEdits = edits)
        whenever(pubkyStore.data).thenAnswer { flowOf(stored) }
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored)
            Unit
        }
        whenever { pubkyStore.reset() }.thenAnswer { throw TestAppError("Store unavailable") }
        assertTrue(sut.signOut().isSuccess)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)

        assertTrue(sut.adoptRingIdentity(ringPubky).isSuccess)

        assertTrue(sut.contacts.value.isEmpty())
        assertNull(sut.contactProfileOverrides(sut.snapshotContactEdits().getOrThrow()))
        assertEquals(edits, stored.contactEdits)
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
    fun `isRingAdoptedIdentity reads the stored source while a deferred restoration shows no key`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        stubAdoptedRingSource()
        assertNull(sut.publicKey.value)

        assertTrue(sut.isRingAdoptedIdentity())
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
    fun `a wake registration never proves a Ring identity, whose key is not bitkit's own`() = test {
        val bareKey = VALID_SELF_KEY.removePrefix("pubky")
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()

        assertNull(sut.wakeIdentity().getOrThrow())
        assertTrue(sut.signWakeRegistration("pk:$bareKey", "message").isFailure)
        verify(sharedPubkyClient, never()).ringCredential(any())
    }

    @Test
    fun `a key left beside a Ring identity signs no wake registration`() = test {
        val bareKey = VALID_SELF_KEY.removePrefix("pubky")
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(bareKey)
        whenever(pubkyService.signWakeRegistration("local_secret", "message")).thenReturn("local_signature")
        whenever(keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)).thenReturn(true)

        assertNull(sut.wakeIdentity().getOrThrow())
        assertTrue(sut.signWakeRegistration("pk:$bareKey", "message").isFailure)
        verify(pubkyService, never()).signWakeRegistration(any(), any())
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
    fun `storedIdentityPublicKey names a Ring identity only with a saved session, in canonical form`() = test {
        adoptedSource = SharedPubkyContract.RING_SOURCE_PREFIX + VALID_SELF_KEY.removePrefix("pubky").uppercase()
        assertNull(sut.storedIdentityPublicKey())

        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        assertEquals(VALID_SELF_KEY, sut.storedIdentityPublicKey())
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
    fun `adoptRingIdentity signs in a pubky that starts with the letters of the prefix`() = test {
        val ringPubky = "pubky" + "b".repeat(46) + "y"
        stubRingCredential(publicKey = "pubky$ringPubky")
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)

        val result = sut.adoptRingIdentity(ringPubky)

        assertTrue(result.isSuccess)
        assertEquals("pubky$ringPubky", sut.publicKey.value)
        verifyBlocking(keychain) {
            upsertString(Keychain.Key.SHARED_PUBKY_SOURCE.name, "${SharedPubkyContract.RING_SOURCE_PREFIX}$ringPubky")
        }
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
    fun `an adoption is awaited until it is known whether the pubky has a profile`() = test {
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        val lookup = CompletableDeferred<PubkyProfileSnapshot?>()
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }
            .doSuspendableAnswer { lookup.await() }
        sut.awaitRingAdoption()

        val adoption = launch { sut.adoptRingIdentity(ringPubky) }
        sut.publicKey.first { it != null }
        val isPending = async {
            sut.awaitRingAdoption()
            profileSetupPending.value
        }
        advanceTimeBy(1.seconds)
        assertFalse(isPending.isCompleted)
        // Pending opens the setup, which a pubky with a profile must not see.
        assertFalse(profileSetupPending.value)

        lookup.complete(null)
        adoption.join()
        assertTrue(isPending.await())
    }

    @Test
    fun `an adoption that fails is awaited until it is undone`() = test {
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenAnswer { throw TestAppError("Offline") }
        val undone = CompletableDeferred<Unit>()
        whenever { paykitWalletService.signOut() }.doSuspendableAnswer { undone.await() }

        val adoption = async { sut.adoptRingIdentity(ringPubky) }
        val awaited = async { sut.awaitRingAdoption() }
        advanceTimeBy(1.seconds)
        verifyBlocking(paykitWalletService) { signOut() }
        assertFalse(awaited.isCompleted)

        undone.complete(Unit)
        awaited.await()
        assertTrue(adoption.await().isFailure)
        assertNull(sut.publicKey.value)
        assertFalse(isProfileUnread.value)
    }

    @Test
    fun `an adoption notes that the profile isn't known before its session is saved, until it is`() = test {
        val known = createSnapshot(VALID_SELF_KEY, createPubkyProfile())
        listOf(null, known).forEachCase({ "Profile: ${it != null}" }) { stored ->
            resetForCase()
            val ringPubky = stubRingCredential()
            val noted = mutableListOf<Boolean>()
            whenever(pubkyService.signIn("ring_secret")).thenAnswer { noted += isProfileUnread.value }
            whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }.doSuspendableAnswer {
                noted += isProfileUnread.value
                stored
            }

            assertEquals(stored != null, sut.adoptRingIdentity(ringPubky).getOrThrow())

            assertEquals(setOf(true), noted.toSet())
            assertFalse(isProfileUnread.value)
            assertEquals(stored == null, profileSetupPending.value)
        }
    }

    @Test
    fun `a profile that wasn't known when the app was closed is known once a load ends`() = test {
        isProfileUnread.value = true
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertFalse(isProfileUnread.value)

        isProfileUnread.value = true
        var isOffline = true
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }
            .thenAnswer { if (isOffline) throw PubkyException.Transport("offline") else null }
        sut.loadProfile()
        assertTrue(isProfileUnread.value)

        // Bitkit's copy tells as well, until the profile is moved to pubky.app.
        isOffline = false
        whenever { pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY) }
            .thenReturn(PubkyProfileData(name = "Copy", bio = ""))
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }
            .thenAnswer { throw TestAppError("offline") }
        sut.loadProfile()
        assertFalse(isProfileUnread.value)
        assertFalse(profileSetupPending.value)
    }

    @Test
    fun `an adoption that ring has to approve first is undone, but never a later sign-in`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val adopted = checkNotNull(sut.currentSignIn())

        assertFalse(sut.abandonRingIdentity(PubkySignIn(VALID_SELF_KEY, adopted.generation + 1)).getOrThrow())
        assertEquals(adopted, sut.currentSignIn())

        assertTrue(sut.abandonRingIdentity(adopted).getOrThrow())
        assertNull(sut.currentSignIn())
        // The wallet first: it takes what the identity shares back with that session.
        val order = inOrder(paykitWalletService, pubkyService, keychain)
        order.verify(paykitWalletService).signOut()
        order.verify(pubkyService).signOut()
        order.verify(keychain).delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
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
        val order = inOrder(paykitWalletService, pubkyService, ringSignIn)
        order.verify(paykitWalletService).signOut()
        order.verify(pubkyService).clearSessionAccess()
        // One left open would sign the identity in again once Ring has it back.
        verifyBlocking(ringSignIn) { cancel() }
        verifyBlocking(ringShop) { cancel() }
    }

    @Test
    fun `checkAdoptedSource has the Paykit store backed up before the wallet closes, also when its caller stops`() =
        test {
            stubAdoptedRingSource()
            whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf()))
            val backup = CompletableDeferred<Unit>()
            whenever(backupRepo.finishPaykitStoreBackup()).doSuspendableAnswer {
                backup.await()
                Result.success(Unit)
            }

            val check = launch { sut.checkAdoptedSource() }
            verifyBlocking(paykitWalletService, never()) { signOut() }
            check.cancel()
            backup.complete(Unit)
            check.join()

            inOrder(backupRepo, paykitWalletService) {
                verify(paykitWalletService).endLists()
                verifyBlocking(backupRepo) { finishPaykitStoreBackup() }
                verifyBlocking(paykitWalletService) { signOut() }
            }
            assertTrue(sut.adoptedSourceLost.value)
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
        // A restore after the node started (wallet backup restore) opens the wallet too.
        verify(paykitWalletService).startIfInUse()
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
    fun `a build that can't open a wallet leaves the paykit v0_1 endpoints, and a later one removes them`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        whenever(paykitWalletService.canOpenInThisBuild).thenReturn(false)

        createSut().initialize()

        verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(any()) }
        assertTrue(stored.value.legacyPaykitEndpointsRemoved.isEmpty())

        whenever(paykitWalletService.canOpenInThisBuild).thenReturn(true)
        repeat(2) { createSut().initialize() }

        verifyBlocking(pubkyService, times(1)) { removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
        assertEquals(setOf(VALID_SELF_KEY), stored.value.legacyPaykitEndpointsRemoved)
    }

    @Test
    fun `a paykit v0_1 removal that failed at launch runs again for the signed-in identity`() = test {
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("saved_session")
        whenever(pubkyService.importSession("saved_session")).thenReturn(VALID_SELF_KEY)
        var isOnline = false
        whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer {
            if (!isOnline) error("offline")
        }
        sut = createSut()
        sut.initialize()
        assertTrue(stored.value.legacyPaykitEndpointsRemoved.isEmpty())
        isOnline = true

        assertFalse(sut.removeLegacyPaymentEndpointsFor(VALID_CONTACT_KEY_A))
        assertTrue(sut.removeLegacyPaymentEndpointsFor(VALID_SELF_KEY))

        verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(VALID_CONTACT_KEY_A) }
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
        // Not the record of the sign-out's own removal.
        whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer {
            armed = !recording.isCompleted
        }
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
        stubSeedPubky()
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
        sut.completeRingAdoption()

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

        // The adoption survives its failed profile load, but Ring may still take it back.
        verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(any()) }
        sut.completeRingAdoption()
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
    fun `an identity ring removed bitkit from is disconnected and the user told, with its keys kept`() = test {
        restoreRingIdentity()
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        clearInvocations(pubkyStore, keychain)
        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(true)

        assertTrue(sut.disconnectRemovedIdentity("another").isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertFalse(sut.sessionRestorationFailed.value)
        verifyBlocking(pubkyService, never()) { revokeSession() }

        whenever(pubkyService.revokeSession()).thenAnswer { throw TestAppError("offline") }
        assertTrue(sut.disconnectRemovedIdentity(VALID_SELF_KEY.removePrefix("pubky")).isSuccess)

        assertNull(sut.publicKey.value)
        assertTrue(sut.sessionRestorationFailed.value)
        assertTrue(sut.hasIdentity())
        verifyBlocking(pubkyService) { revokeSession() }
        verifyBlocking(pubkyService, never()) { clearSessionAccess() }
        verify(pubkyStore, never()).reset()
        verifyBlocking(keychain, never()) { delete(any()) }
    }

    // Closing the wallet can take so long that the user went back to Ring meanwhile.
    @Test
    fun `an identity ring approved again before it was disconnected stays signed in`() = test {
        restoreRingIdentity()
        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(false)

        assertTrue(sut.disconnectRemovedIdentity(VALID_SELF_KEY.removePrefix("pubky")).isSuccess)

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertFalse(sut.sessionRestorationFailed.value)
        verifyBlocking(pubkyService, never()) { revokeSession() }
    }

    // Its session is still the one the user ended, so the homeserver refuses the next call.
    @Test
    fun `an identity ring approved again before it was disconnected signs in again with its next save`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        stubRingCredential()
        val ringPubky = stubManagedByRing()
        var isRefused = true
        whenever(pubkyService.importSession("test_secret")).thenAnswer { throw unauthorized() }
        whenever(pubkyService.isGrantOver("test_secret")).thenReturn(true)
        whenever(pubkyService.signIn("ring_secret")).thenAnswer {
            isRefused = false
            Unit
        }
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any())).thenAnswer {
            if (isRefused) throw unauthorized()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New"))
        }
        assertTrue(saveNewProfile().isFailure)
        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }

        whenever(paykitWalletService.ringGrant(ringPubky)).thenReturn(PaykitRingGrant("app_session", "0102"))
        whenever(pubkyService.isAppGrantStanding("app_session", "0102")).thenReturn(true)
        sut.askAgainForRevocation()
        assertTrue(sut.disconnectRemovedIdentity(ringPubky).isSuccess)
        assertTrue(saveNewProfile().isSuccess)

        assertEquals("New", sut.profile.value?.name)
        verifyBlocking(pubkyService, times(1)) { signIn("ring_secret") }
        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }
    }

    @Test
    fun `an identity ring removed bitkit from stays disconnected after a restart, until ring approved again`() = test {
        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(true)
        restoreRingIdentity()

        assertFalse(sut.restoreSessionIfNeeded())
        assertEquals(PubkyIdentityReadiness.Unavailable, sut.awaitIdentityReady())

        assertNull(sut.publicKey.value)
        // The user was told when bitkit found it.
        assertFalse(sut.sessionRestorationFailed.value)
        assertTrue(sut.hasIdentity())
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { importSession(any()) }

        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(false)
        assertTrue(sut.restoreSessionIfNeeded())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a sign-in the user ended in ring stays ended over restarts, and the user is told once`() = test {
        var isRemoved = false
        val ringPubky = stubManagedByRing()
        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenAnswer { isRemoved }
        whenever(paykitWalletService.onSignInRevoked(ringPubky)).thenAnswer { isRemoved = true }
        whenever(pubkyService.isGrantOver("stale_session")).thenReturn(true)

        restoreRingIdentity(unauthorized())

        assertNull(sut.publicKey.value)
        assertTrue(sut.sessionRestorationFailed.value)
        assertTrue(sut.hasIdentity())
        repeat(2) {
            sut = createSut()
            sut.awaitInitialization()
            assertFalse(sut.restoreSessionIfNeeded())
            assertNull(sut.publicKey.value)
            assertFalse(sut.sessionRestorationFailed.value)
        }
        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }
        verifyBlocking(pubkyService, times(1)) { importSession(any()) }
        verifyBlocking(pubkyService, times(1)) { isGrantOver(any()) }
        verifyBlocking(pubkyService, never()) { signIn(any()) }

        // Ring approved it again.
        isRemoved = false
        whenever(paykitWalletService.isManagedByRing(ringPubky)).thenReturn(false)
        assertTrue(sut.restoreSessionIfNeeded())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService, times(1)) { signIn("ring_secret") }
    }

    @Test
    fun `a sign-in that came back is asked about again in the same run, as is a forgotten one`() = test {
        val ringPubky = stubManagedByRing()
        whenever(pubkyService.isGrantOver("stale_session")).thenReturn(true)
        restoreRingIdentity(unauthorized())
        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }

        // Ring approved it again.
        doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("stale_session")
        assertTrue(sut.restoreSessionIfNeeded())
        whenever(pubkyService.lacksDispatchAccess()).thenReturn(true)
        doAnswer { throw unauthorized() }.whenever(pubkyService).importSession("stale_session")
        repeat(2) { assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isFailure) }
        verifyBlocking(paykitWalletService, times(2)) { onSignInRevoked(ringPubky) }

        assertTrue(sut.signOut().isSuccess)
        // As a wallet backup brings it back.
        stubAdoptedRingSource()
        assertFalse(sut.restoreSessionIfNeeded())
        verifyBlocking(paykitWalletService, times(3)) { onSignInRevoked(ringPubky) }
    }

    @Test
    fun `a refusal without proof keeps the session of a pubky ring manages, and is asked about once a start`() = test {
        stubManagedByRing()
        whenever(pubkyService.isGrantOver("stale_session")).thenReturn(false)

        restoreRingIdentity(unauthorized())
        for (start in 1..2) {
            assertFalse(sut.restoreSessionIfNeeded())
            assertNull(sut.publicKey.value)
            assertTrue(sut.sessionRestorationFailed.value)
            verifyBlocking(pubkyService, times(start)) { isGrantOver("stale_session") }
            sut = createSut()
            sut.awaitInitialization()
        }

        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(paykitWalletService, never()) { onSignInRevoked(any()) }
        verifyBlocking(keychain, never()) { delete(any()) }

        // The clock is right again.
        doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("stale_session")
        assertTrue(sut.restoreSessionIfNeeded())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a refusal without proof that passed hides no revoke later in the same run`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val ringPubky = stubManagedByRing()
        whenever(pubkyService.lacksDispatchAccess()).thenReturn(true)
        whenever(pubkyService.ensureDispatchSession("ring_secret")).thenReturn(true)
        // The clock is wrong for a while.
        doAnswer { throw unauthorized() }.whenever(pubkyService).importSession("test_secret")
        whenever(pubkyService.isGrantOver("test_secret")).thenReturn(false)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isFailure)
        doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("test_secret")
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isSuccess)

        doAnswer { throw unauthorized() }.whenever(pubkyService).importSession("test_secret")
        whenever(pubkyService.isGrantOver("test_secret")).thenReturn(true)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isFailure)

        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }
    }

    @Test
    fun `a sign-in that an approval renews can end later in the same run`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val ringPubky = stubManagedByRing()
        whenever(pubkyService.lacksDispatchAccess()).thenReturn(true)
        whenever(pubkyService.ensureDispatchSession("ring_secret")).thenReturn(true)
        doAnswer { throw unauthorized() }.whenever(pubkyService).importSession("test_secret")
        whenever(pubkyService.isGrantOver("test_secret")).thenReturn(false)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isFailure)

        whenever(paykitWalletService.checkApproval(ringPubky)).thenReturn(RingApproval.STANDING)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isSuccess)

        // The approval was used, and the user ends the sign-in after that.
        whenever(paykitWalletService.checkApproval(ringPubky)).thenReturn(null)
        whenever(pubkyService.isGrantOver("test_secret")).thenReturn(true)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isFailure)
        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }
    }

    // It can have waited while Ring was in front or Bitkit closed.
    @Test
    fun `an approval that waited signs in, whatever refused the session before, only while it stands`() = test {
        val ringPubky = stubManagedByRing()
        val refusals = listOf(unauthorized(), AppError(PubkyException.Identity("restore grant session (HTTP 404)")))
        for (refusal in refusals) {
            for (approval in RingApproval.entries) {
                clearInvocations(pubkyService)
                whenever(paykitWalletService.checkApproval(ringPubky)).thenReturn(approval)
                val isStanding = approval == RingApproval.STANDING

                restoreRingIdentity(refusal)

                assertEquals(VALID_SELF_KEY.takeIf { isStanding }, sut.publicKey.value, "$approval")
                assertEquals(!isStanding, sut.sessionRestorationFailed.value, "$approval")
                assertTrue(sut.hasIdentity())
                verifyBlocking(pubkyService, times(if (isStanding) 1 else 0)) { signIn("ring_secret") }
                verifyBlocking(pubkyService, never()) { isGrantOver(any()) }
            }

            // The next try asks again.
            whenever(paykitWalletService.checkApproval(ringPubky)).thenReturn(RingApproval.STANDING)
            assertTrue(sut.restoreSessionIfNeeded())
            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        }
    }

    // Ring can approve a new app before Bitkit found that the user had ended the sign-in before.
    @Test
    fun `an old session that is over ends no app ring approved since, whose own session tells`() = test {
        val ringPubky = stubManagedByRing()
        whenever(pubkyService.isGrantOver("stale_session")).thenReturn(true)
        whenever(paykitWalletService.ringGrant(ringPubky)).thenReturn(PaykitRingGrant("app_session", "0102"))
        for ((isStanding, signIns) in listOf(null to 0, true to 1)) {
            whenever(pubkyService.isAppGrantStanding("app_session", "0102")).thenReturn(isStanding)

            restoreRingIdentity(unauthorized())

            assertEquals(VALID_SELF_KEY.takeIf { isStanding == true }, sut.publicKey.value)
            verifyBlocking(pubkyService, times(signIns)) { signIn("ring_secret") }
            verifyBlocking(paykitWalletService, never()) { onSignInRevoked(any()) }
        }

        whenever(pubkyService.lacksDispatchAccess()).thenReturn(true)
        whenever(pubkyService.ensureDispatchSession("ring_secret")).thenReturn(true)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isSuccess)
        verifyBlocking(pubkyService) { ensureDispatchSession("ring_secret") }

        // The user ends that one, too, still in the same run.
        whenever(pubkyService.isAppGrantStanding("app_session", "0102")).thenReturn(false)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isFailure)
        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }

        restoreRingIdentity(unauthorized())
        assertNull(sut.publicKey.value)
        verifyBlocking(paykitWalletService, times(2)) { onSignInRevoked(ringPubky) }
        verifyBlocking(pubkyService, times(1)) { signIn(any()) }
    }

    @Test
    fun `the user's tap asks again whether ring ended the sign-in`() = test {
        val ringPubky = stubManagedByRing()
        whenever(pubkyService.isGrantOver("stale_session")).thenReturn(false)
        restoreRingIdentity(unauthorized())

        whenever(pubkyService.isGrantOver("stale_session")).thenReturn(true)
        assertFalse(sut.restoreSessionIfNeeded())
        verifyBlocking(paykitWalletService, never()) { onSignInRevoked(any()) }

        sut.askAgainForRevocation()
        repeat(2) { assertFalse(sut.restoreSessionIfNeeded()) }
        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }
        verifyBlocking(pubkyService, times(2)) { isGrantOver("stale_session") }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `only a refusal with 401 has the homeserver asked, and an outage is waited for`() = test {
        stubManagedByRing()
        val refusals = listOf(
            "restore Pubky grant session (HTTP 404)",
            "restore Pubky grant session (authentication failure)",
        )
        for (reason in refusals) {
            restoreRingIdentity(AppError(PubkyException.Identity(reason)))
            assertNull(sut.publicKey.value, reason)
            assertFalse(sut.awaitsSession.value, reason)
        }

        restoreRingIdentity(AppError(PubkyException.Transport("offline")))
        assertNull(sut.publicKey.value)
        assertTrue(sut.awaitsSession.value)

        doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("stale_session")
        assertTrue(sut.restoreSessionIfNeeded())
        verifyBlocking(pubkyService, never()) { isGrantOver(any()) }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(paykitWalletService, never()) { onSignInRevoked(any()) }
    }

    @Test
    fun `a pubky ring shares but doesn't manage, or bitkit made, signs in again after a refusal`() = test {
        stubManagedByRing(isManaged = false)
        restoreRingIdentity(unauthorized())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signIn("ring_secret") }

        adoptedSource = null
        whenever(paykitWalletService.ringPubky()).thenReturn(null)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        sut = createSut()
        sut.awaitInitialization()
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signIn("local_secret") }

        verifyBlocking(pubkyService, never()) { isGrantOver(any()) }
    }

    @Test
    fun `a refused save signs a pubky ring manages in again only while its sign-in stands`() = test {
        verifyRenewsOnlyStandingSignIn(isSetupPending = false) { saveNewProfile() }
    }

    @Test
    fun `saving an unfinished profile signs a pubky ring manages in again only while its sign-in stands`() = test {
        verifyRenewsOnlyStandingSignIn(isSetupPending = true) {
            sut.createIdentity("New", "", emptyList(), emptyList(), null)
        }
    }

    private suspend fun verifyRenewsOnlyStandingSignIn(isSetupPending: Boolean, save: suspend () -> Result<*>) {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = isSetupPending
        stubAdoptedRingSource()
        stubRingCredential()
        val ringPubky = stubManagedByRing()
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any()))
            .thenAnswer { throw AppError(PubkyException.Identity("Missing capabilities")) }
        whenever(pubkyService.isGrantOver("test_secret")).thenReturn(true)

        assertTrue(save().isFailure)
        verifyBlocking(pubkyService, times(1)) { signIn("ring_secret") }
        verifyBlocking(pubkyService, never()) { isGrantOver(any()) }

        whenever(pubkyService.importSession("test_secret")).thenAnswer { throw unauthorized() }
        repeat(2) { assertTrue(save().isFailure) }
        verifyBlocking(pubkyService, times(1)) { signIn(any()) }
        verifyBlocking(pubkyService, times(1)) { isGrantOver("test_secret") }
        verifyBlocking(paykitWalletService, times(1)) { onSignInRevoked(ringPubky) }
    }

    @Test
    fun `the wallet's wider session of a pubky ring manages is only signed in while the one before stands`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val ringPubky = stubManagedByRing()
        whenever(pubkyService.lacksDispatchAccess()).thenReturn(true)
        whenever(pubkyService.ensureDispatchSession("ring_secret")).thenReturn(true)
        clearInvocations(pubkyService)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isSuccess)
        verifyBlocking(pubkyService) { importSession("test_secret") }
        verifyBlocking(pubkyService) { ensureDispatchSession("ring_secret") }

        whenever(pubkyService.importSession("test_secret")).thenAnswer { throw unauthorized() }
        whenever(pubkyService.isGrantOver("test_secret")).thenReturn(true)
        assertTrue(sut.ensureDispatchSession("ring_secret") { true }.isFailure)
        verifyBlocking(paykitWalletService) { onSignInRevoked(ringPubky) }

        whenever(paykitWalletService.isRemovedByRing(anyOrNull())).thenReturn(true)
        assertEquals(
            PubkySignInEndedError,
            sut.ensureDispatchSession("ring_secret") { true }.exceptionOrNull(),
        )
        verifyBlocking(pubkyService, times(1)) { ensureDispatchSession(any()) }
        verifyBlocking(pubkyService, times(2)) { importSession(any()) }
    }

    @Test
    fun `a pubky made in bitkit waits signed in for ring's approval once its session was refused`() = test {
        val remembered = PubkyStoreData(
            ownerPublicKey = VALID_SELF_KEY,
            cachedProfileOwner = VALID_SELF_KEY,
            cachedName = "Me",
            contactNames = mapOf(VALID_CONTACT_KEY_A to "Alice"),
        )
        whenever(pubkyStore.data).thenReturn(flowOf(remembered))
        whenever(pubkyService.fetchPubkyProfileWithRevision(any())).thenAnswer { throw TestAppError("Offline") }
        val isRefused = stubRefusedOwnSession()
        sut.awaitInitialization()
        clearInvocations(keychain, pubkyStore)

        repeat(2) {
            sut = createSut()
            sut.awaitInitialization()

            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
            assertNotNull(sut.currentSignIn())
            assertFalse(sut.sessionRestorationFailed.value)
            assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
            sut.cachedProfile.test(timeout = 500.milliseconds) {
                assertEquals("Me", awaitItem()?.name)
            }
            assertTrue(isRefused.value)
        }

        verifyBlocking(pubkyService, never()) { signIn(any()) }
        // Known from the first start on.
        verifyBlocking(pubkyService, times(1)) { isGrantOver("own_session") }
        verifyBlocking(paykitWalletService, times(1)) { noteSessionRefused(any(), any()) }
        verifyBlocking(paykitWalletService, never()) { onSignInRevoked(any()) }
        verifyBlocking(keychain, never()) { delete(any()) }
        verifyBlocking(pubkyStore, never()) { reset() }
    }

    @Test
    fun `a pubky made in bitkit signs in again as before where ring doesn't manage it`() = test {
        // Also with a refusal from when ring did, as once ring is gone or doesn't have the pubky any more.
        for (wasRefused in listOf(false, true)) {
            val isRefused = stubRefusedOwnSession()
            isRefused.value = wasRefused
            whenever(paykitWalletService.ringManagedPubky()).thenReturn(null)
            whenever(paykitWalletService.knownRingManagedPubky()).thenReturn(null)
            clearInvocations(pubkyService)

            sut = createSut()
            sut.awaitInitialization()

            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
            verifyBlocking(pubkyService, times(1)) { signIn("own_secret") }
            verifyBlocking(pubkyService, never()) { isGrantOver(any()) }
            assertFalse(isRefused.value)
        }
        verifyBlocking(paykitWalletService, never()) { noteSessionRefused(any(), any()) }
    }

    @Test
    fun `a keychain that gives nothing out for a moment puts the restore off, and nothing signs in`() = test {
        val pubky = VALID_SELF_KEY.removePrefix("pubky")
        stubRefusedOwnSession()
        // It isn't kept that the session was refused.
        whenever(paykitWalletService.noteSessionRefused(any(), any())).thenReturn(Unit)
        var unread: String? = null
        var wasRefused = false
        fun <T> read(name: String, value: T): T =
            if (unread == name) throw KeychainError.FailedToLoad(name) else value
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer {
            read(if (wasRefused) "session once refused" else "session", "own_session")
        }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenAnswer { read("key", "own_secret") }
        whenever(paykitWalletService.checkApproval(pubky)).thenAnswer { read("approval", null) }
        whenever(paykitWalletService.ringGrant(pubky)).thenAnswer { read("grant", null) }

        for (name in listOf("session", "key", "session once refused", "approval", "grant")) {
            unread = name
            wasRefused = false
            doAnswer {
                wasRefused = true
                throw unauthorized()
            }.whenever(pubkyService).importSession("own_session")
            sut = createSut()
            sut.awaitInitialization()

            assertTrue(sut.awaitsSession.value, name)
            assertFalse(sut.sessionRestorationFailed.value, name)
            verifyBlocking(pubkyService, never()) { signIn(any()) }

            unread = null
            doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("own_session")
            assertTrue(sut.restoreSessionIfNeeded(), name)
            assertEquals(VALID_SELF_KEY, sut.publicKey.value, name)
        }
    }

    @Test
    fun `a key that can't be read during the import puts the restore off, and the next try finds the removal`() = test {
        val unread = AppError(KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name))
        val isRefused = stubRefusedOwnSession(refusal = unread)
        sut = createSut()
        sut.awaitInitialization()

        assertTrue(sut.awaitsSession.value)
        assertFalse(sut.sessionRestorationFailed.value)
        assertFalse(isRefused.value)

        doAnswer { throw unauthorized() }.whenever(pubkyService).importSession("own_session")
        sut.restoreSessionIfNeeded()

        assertTrue(isRefused.value)
        assertFalse(sut.awaitsSession.value)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value, "It stays signed in without a session")
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `a save signs no pubky ring manages in while its key can't be read during the import`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val unread = AppError(KeychainError.FailedToLoad(Keychain.Key.PUBKY_SECRET_KEY.name))
        val isRefused = stubRefusedOwnSession(session = "test_secret", refusal = unread)
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any())).thenAnswer { throw unauthorized() }

        assertTrue(saveNewProfile().isFailure)

        assertFalse(isRefused.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `without a connection or a proof no refusal is kept for a pubky ring manages`() = test {
        val offline = AppError(PubkyException.Transport("offline"))
        val isRefused = stubRefusedOwnSession(refusal = offline)
        sut = createSut()
        sut.awaitInitialization()
        assertTrue(sut.awaitsSession.value)
        verifyBlocking(pubkyService, never()) { isGrantOver(any()) }

        // The refusal can come from a wrong clock.
        for (approval in listOf(null, RingApproval.UNKNOWN)) {
            stubRefusedOwnSession()
            whenever(pubkyService.isGrantOver("own_session")).thenReturn(false)
            whenever(paykitWalletService.checkApproval(VALID_SELF_KEY.removePrefix("pubky"))).thenReturn(approval)
            sut = createSut()
            sut.awaitInitialization()
            assertEquals(VALID_SELF_KEY, sut.publicKey.value, "$approval")
            assertFalse(sut.sessionRestorationFailed.value, "$approval")
        }

        assertFalse(isRefused.value)
        verifyBlocking(paykitWalletService, never()) { noteSessionRefused(any(), any()) }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `a refused save keeps a pubky ring manages signed in and fails until ring approved bitkit`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val isRefused = stubRefusedOwnSession(session = "test_secret")
        var isSignedIn = false
        whenever(pubkyService.signIn("own_secret")).thenAnswer { isSignedIn = true }
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any())).thenAnswer {
            if (!isSignedIn) throw unauthorized()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New"))
        }

        repeat(2) { assertTrue(assertNotNull(saveNewProfile().exceptionOrNull()).isPubkyIdentityError()) }
        assertTrue(isRefused.value)
        assertEquals("Test", sut.profile.value?.name)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }

        whenever(paykitWalletService.checkApproval(VALID_SELF_KEY.removePrefix("pubky")))
            .thenReturn(RingApproval.STANDING)
        assertTrue(saveNewProfile().isSuccess)
        assertEquals("New", sut.profile.value?.name)
        assertFalse(isRefused.value)
        verifyBlocking(pubkyService, times(1)) { signIn("own_secret") }
    }

    @Test
    fun `a save brings a pubky without a session a new one only after a refusal and as ring allows`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val isRefused = stubRefusedOwnSession(session = "test_secret")
        var isSignedIn = false
        whenever(pubkyService.signIn("own_secret")).thenAnswer { isSignedIn = true }
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any())).thenAnswer {
            if (!isSignedIn) throw AppError(PubkyProfileIdentityChangedError())
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New"))
        }
        val pubky = VALID_SELF_KEY.removePrefix("pubky")
        val waits = listOf(false to RingApproval.STANDING, true to RingApproval.ENDED, true to RingApproval.UNKNOWN)
        for ((wasRefused, approval) in waits) {
            isRefused.value = wasRefused
            whenever(paykitWalletService.checkApproval(pubky)).thenReturn(approval)

            assertIs<PubkyProfileIdentityChangedError>(saveNewProfile().exceptionOrNull()?.cause)
            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
            assertEquals("Test", sut.profile.value?.name)
        }
        verifyBlocking(pubkyService, never()) { signIn(any()) }

        whenever(paykitWalletService.checkApproval(pubky)).thenReturn(RingApproval.STANDING)
        assertTrue(saveNewProfile().isSuccess)
        assertEquals("New", sut.profile.value?.name)
        assertFalse(isRefused.value)
    }

    @Test
    fun `the paykit wallet gets a session of a pubky ring manages only with ring's approval`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val pubky = VALID_SELF_KEY.removePrefix("pubky")
        val isRefused = stubRefusedOwnSession(session = "test_secret")
        isRefused.value = true
        val approvals = listOf(
            PubkySignInEndedError to suspend {
                whenever(paykitWalletService.checkApproval(pubky)).thenReturn(RingApproval.ENDED)
            },
            // Asked again later.
            RingApprovalUnanswered to suspend {
                whenever(paykitWalletService.checkApproval(pubky)).thenReturn(RingApproval.UNKNOWN)
            },
            RingApprovalUnanswered to suspend {
                whenever(paykitWalletService.checkApproval(pubky)).thenReturn(null)
                whenever(paykitWalletService.ringGrant(pubky)).thenReturn(PaykitRingGrant("app_session", "0102"))
                whenever(pubkyService.isAppGrantStanding("app_session", "0102")).thenReturn(null)
            },
            PubkySignInEndedError to suspend {
                whenever(pubkyService.isAppGrantStanding("app_session", "0102")).thenReturn(false)
            },
        )
        for ((index, approval) in approvals.withIndex()) {
            val (error, answer) = approval
            answer()
            val result = sut.ensureDispatchSession("own_secret") { true }
            assertEquals<Throwable?>(error, result.exceptionOrNull(), "$index")
            assertEquals(error == PubkySignInEndedError, sut.needsRingForSession(), "$index")
            assertEquals(VALID_SELF_KEY, sut.publicKey.value, "$index")
        }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { signInForDispatch(any()) }
        verifyBlocking(pubkyService, never()) { ensureDispatchSession(any()) }
        assertTrue(isRefused.value)

        // The app ring approved is installed.
        whenever(pubkyService.isAppGrantStanding("app_session", "0102")).thenReturn(true)
        assertTrue(sut.ensureDispatchSession("own_secret") { true }.isSuccess)
        assertFalse(isRefused.value)
        assertTrue(sut.ensureDispatchSession("own_secret") { true }.isSuccess)
        verifyBlocking(pubkyService, times(1)) { signInForDispatch("own_secret") }
    }

    @Test
    fun `a refusal is forgotten with the first session after it, whatever fails then`() = test {
        val isRefused = stubRefusedOwnSession()
        isRefused.value = true
        val pubky = VALID_SELF_KEY.removePrefix("pubky")
        whenever(paykitWalletService.checkApproval(pubky)).thenReturn(RingApproval.ENDED)
        sut = createSut()
        sut.awaitInitialization()
        assertTrue(isRefused.value)

        whenever(paykitWalletService.checkApproval(pubky)).thenReturn(RingApproval.STANDING)
        assertTrue(sut.ensureDispatchSession("own_secret") { true }.isSuccess)
        assertFalse(isRefused.value)
        // One sign-in with all of its paths, which no second one extends.
        verifyBlocking(pubkyService, times(1)) { signInForDispatch("own_secret") }
        verifyBlocking(pubkyService, never()) { ensureDispatchSession(any()) }

        // The homeserver takes the saved session, as after a sign-in that the app didn't live to note.
        isRefused.value = true
        doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("own_session")
        sut = createSut()
        sut.awaitInitialization()
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertFalse(isRefused.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `a refusal is kept with the wipes that had begun before the homeserver was asked`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubRefusedOwnSession(session = "test_secret")
        var wipes = 1
        whenever(paykitWalletService.wipes).thenAnswer { wipes }
        doAnswer {
            wipes += 1
            throw unauthorized()
        }.whenever(pubkyService).importSession("test_secret")

        val refreshes = sut.identityRefreshVersion.value

        assertTrue(sut.needsRingForSession())

        verifyBlocking(paykitWalletService) { noteSessionRefused(VALID_SELF_KEY.removePrefix("pubky"), 1) }
        assertEquals(refreshes + 1, sut.identityRefreshVersion.value, "What is on screen learns it")
    }

    @Test
    fun `the user's tap to manage a pubky in bitkit signs it in without ring's approval, once`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val isRefused = stubRefusedOwnSession(session = "test_secret")
        isRefused.value = true

        whenever(pubkyService.signInForDispatch("own_secret")).thenAnswer { throw TestAppError("Offline") }
        assertTrue(sut.ensureDispatchSessionToManage("own_secret") { true }.isFailure)
        assertTrue(isRefused.value)
        // The tap says nothing for what comes after it.
        assertEquals(PubkySignInEndedError, sut.ensureDispatchSession("own_secret") { true }.exceptionOrNull())
        assertTrue(sut.ensureDispatchSessionToManage("own_secret") { false }.isSuccess)
        verifyBlocking(pubkyService, times(1)) { signInForDispatch(any()) }

        doReturn(Unit).whenever(pubkyService).signInForDispatch("own_secret")
        assertTrue(sut.ensureDispatchSessionToManage("own_secret") { true }.isSuccess)
        assertFalse(isRefused.value)
        verifyBlocking(pubkyService, times(2)) { signInForDispatch("own_secret") }

        // Nobody found this session refused before the tap.
        clearInvocations(pubkyService)
        assertTrue(sut.ensureDispatchSession("own_secret") { true }.isSuccess)
        verifyBlocking(pubkyService, never()) { importSession("test_secret") }
        assertTrue(sut.ensureDispatchSessionToManage("own_secret") { true }.isSuccess)
        assertFalse(isRefused.value)
        verifyBlocking(pubkyService, times(1)) { signInForDispatch("own_secret") }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `the user's tap replaces a session that is over also once ring is gone, and keeps one without an answer`() =
        test {
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            stubRefusedOwnSession(session = "test_secret", refusal = AppError(PubkyException.Transport("offline")))
            whenever(paykitWalletService.ringManagedPubky()).thenReturn(null)
            whenever(paykitWalletService.knownRingManagedPubky()).thenReturn(null)

            assertTrue(sut.ensureDispatchSessionToManage("own_secret") { true }.isSuccess)
            verifyBlocking(pubkyService, never()) { signInForDispatch(any()) }

            doAnswer { throw unauthorized() }.whenever(pubkyService).importSession("test_secret")
            assertTrue(sut.ensureDispatchSessionToManage("own_secret") { true }.isSuccess)
            verifyBlocking(pubkyService) { signInForDispatch("own_secret") }

            // The homeserver takes this one.
            doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("test_secret")
            assertTrue(sut.ensureDispatchSessionToManage("own_secret") { true }.isSuccess)
            verifyBlocking(pubkyService, times(1)) { signInForDispatch(any()) }
            verifyBlocking(pubkyService, never()) { signIn(any()) }
            // The homeserver was only asked, and no session ended for that.
            verifyBlocking(pubkyService, never()) { isGrantOver(any()) }
        }

    @Test
    fun `a refusal that couldn't be kept leaves the session for the next start to ask again`() = test {
        stubRefusedOwnSession()
        doReturn(Unit).whenever(paykitWalletService).noteSessionRefused(any(), any())

        repeat(2) {
            sut = createSut()
            sut.awaitInitialization()

            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
            verifyBlocking(paykitWalletService, times(it + 1)) { noteSessionRefused(any(), any()) }
        }

        verifyBlocking(keychain, never()) { delete(any()) }
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `ring's approval counts over a refusal that couldn't be forgotten, which the next start forgets`() = test {
        val pubky = VALID_SELF_KEY.removePrefix("pubky")
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubRefusedOwnSession(session = "test_secret").value = true
        doReturn(Unit).whenever(paykitWalletService).forgetSessionRefused()
        whenever(paykitWalletService.checkApproval(pubky)).thenReturn(RingApproval.STANDING)
        repeat(2) { assertTrue(sut.ensureDispatchSession("own_secret") { true }.isSuccess) }
        verifyBlocking(pubkyService, times(2)) { signInForDispatch("own_secret") }

        val isRefused = stubRefusedOwnSession(session = "test_secret")
        isRefused.value = true
        doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("test_secret")
        sut = createSut()
        sut.awaitInitialization()
        assertFalse(isRefused.value)
    }

    @Test
    fun `while ring doesn't say whether it has the pubky nothing but the user's tap signs it in`() = test {
        stubRefusedOwnSession()
        whenever(paykitWalletService.ringManagedPubky()).thenReturn(null)
        whenever(paykitWalletService.knownRingManagedPubky()).thenAnswer { throw RingApprovalUnanswered }
        sut.awaitInitialization()
        clearInvocations(keychain)

        sut = createSut()
        sut.awaitInitialization()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertFalse(sut.sessionRestorationFailed.value)
        whenever(pubkyService.currentPublicKey()).thenReturn(null)
        assertEquals(RingApprovalUnanswered, sut.ensureDispatchSession("own_secret") { true }.exceptionOrNull())
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { signInForDispatch(any()) }
        verifyBlocking(keychain, never()) { delete(any()) }

        assertTrue(sut.ensureDispatchSessionToManage("own_secret") { true }.isSuccess)
        verifyBlocking(pubkyService) { signInForDispatch("own_secret") }
    }

    @Test
    fun `a pubky that waits for ring's approval keeps its contacts and their edits, and other changes fail`() = test {
        val store = stubRingStore()
        pubkyStore.update {
            it.copy(ownerPublicKey = VALID_SELF_KEY, contactNames = mapOf(VALID_CONTACT_KEY_A to "Alice"))
        }
        stubRefusedOwnSession()
        whenever(paykitWalletService.contacts()).thenAnswer { throw PaykitWalletClosedError() }
        whenever(paykitWalletService.keepContacts(any(), any())).thenAnswer { throw PaykitWalletClosedError() }
        whenever(paykitWalletService.deleteContact(any(), any())).thenAnswer { throw PaykitWalletClosedError() }
        sut = createSut()
        sut.awaitInitialization()
        val signIn = checkNotNull(sut.currentSignIn())
        val bob = PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Bob")

        val tags = listOf("Friend")
        assertTrue(sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Ally", "Notes", null, emptyList(), tags).isSuccess)
        val changes = listOf(
            sut.addContact(VALID_CONTACT_KEY_B, existingProfile = bob),
            sut.importContacts(listOf(bob)),
            sut.removeContact(VALID_CONTACT_KEY_A),
        )

        changes.forEach { assertIs<PaykitWalletClosedError>(it.exceptionOrNull()) }
        assertIs<PaykitWalletClosedError>(sut.contactImportFailure.value)
        assertEquals("Notes", store().contactEdits[VALID_SELF_KEY]?.get(VALID_CONTACT_KEY_A)?.profile?.bio)
        val edited = listOf(Triple("Ally", "Notes", tags))
        fun shown() = sut.contacts.value.map { Triple(it.name, it.bio, it.tags) }
        assertEquals(edited, shown())

        // After a restart, and once the wallet opened with Ring's approval.
        sut = createSut()
        sut.awaitInitialization()
        assertEquals(edited, shown())
        doReturn(listOf(VALID_CONTACT_KEY_A)).whenever(paykitWalletService).contacts()
        sut.loadContacts()
        assertEquals(edited, shown())
    }

    @Test
    fun `a pubky whose session was refused stays signed in until ring's approval brought a new one`() = test {
        val pubky = VALID_SELF_KEY.removePrefix("pubky")
        val store = stubRingStore()
        pubkyStore.update {
            it.copy(ownerPublicKey = VALID_SELF_KEY, contactNames = mapOf(VALID_CONTACT_KEY_A to "Alice"))
        }
        whenever(paykitWalletService.contacts()).thenAnswer { throw PaykitWalletClosedError() }
        val offline = AppError(PubkyException.Transport("offline"))
        val starts = listOf(
            Triple(unauthorized(), RingApproval.STANDING, offline),
            Triple(unauthorized(), RingApproval.STANDING, TestAppError("Server error")),
            Triple(offline, RingApproval.UNKNOWN, null),
        )
        for ((index, start) in starts.withIndex()) {
            val (refusal, approval, signInError) = start
            val isRefused = stubRefusedOwnSession(refusal = refusal)
            isRefused.value = true
            whenever(paykitWalletService.checkApproval(pubky)).thenReturn(approval)
            doAnswer { signInError?.let { throw it } }.whenever(pubkyService).signIn("own_secret")

            sut = createSut()
            sut.awaitInitialization()

            assertEquals(VALID_SELF_KEY, sut.publicKey.value, "$index")
            assertFalse(sut.awaitsSession.value || sut.sessionRestorationFailed.value, "$index")
            val signIn = checkNotNull(sut.currentSignIn())
            val name = "Alice $index"
            assertTrue(sut.updateContact(signIn, VALID_CONTACT_KEY_A, name, "", null, emptyList(), listOf()).isSuccess)
            assertEquals(mapOf(VALID_CONTACT_KEY_A to name), store().editedNames(VALID_SELF_KEY))
            assertTrue(isRefused.value, "$index")

            // The next one comes with the wallet's start.
            whenever(paykitWalletService.checkApproval(pubky)).thenReturn(RingApproval.STANDING)
            assertTrue(sut.ensureDispatchSession("own_secret") { true }.isSuccess, "$index")
            assertFalse(isRefused.value, "$index")
        }
    }

    @Test
    fun `a profile isn't created with the key of a pubky that waits for ring's approval`() = test {
        stubSeedPubky()
        val isRefused = stubRefusedOwnSession()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        sut.awaitInitialization()
        isRefused.value = true

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)

        assertEquals(PubkySignInEndedError, result.exceptionOrNull())
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `a tap learns from the homeserver whether only ring's approval brings a session`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val isRefused = stubRefusedOwnSession(session = "test_secret")
        for (other in listOf(PubkyException.Transport("offline"), PubkyException.Identity("other"))) {
            doAnswer { throw AppError(other) }.whenever(pubkyService).importSession("test_secret")
            assertFalse(sut.needsRingForSession(), "$other")
        }
        doReturn(VALID_SELF_KEY).whenever(pubkyService).importSession("test_secret")
        assertFalse(sut.needsRingForSession())
        assertFalse(isRefused.value)

        doAnswer { throw unauthorized() }.whenever(pubkyService).importSession("test_secret")
        assertTrue(sut.needsRingForSession())
        assertTrue(isRefused.value)
        assertTrue(sut.needsRingForSession())
        verifyBlocking(pubkyService, times(1)) { isGrantOver("test_secret") }

        // One linked from ring is asked for in its own way.
        whenever(paykitWalletService.ringPubky()).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        assertFalse(sut.needsRingForSession())
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    /**
     * Ring manages a pubky made in Bitkit, and the homeserver answers its saved session with [refusal]. Returns what
     * the Paykit wallet keeps of that.
     */
    private suspend fun stubRefusedOwnSession(
        session: String = "own_session",
        refusal: Exception = unauthorized(),
    ): MutableStateFlow<Boolean> {
        val pubky = VALID_SELF_KEY.removePrefix("pubky")
        val isRefused = MutableStateFlow(false)
        whenever(paykitWalletService.signedInPubky()).thenReturn(pubky)
        whenever(paykitWalletService.ringManagedPubky()).thenReturn(pubky)
        whenever(paykitWalletService.knownRingManagedPubky()).thenAnswer { PaykitRingManaged(pubky, isRefused.value) }
        whenever(paykitWalletService.isSessionRefused()).thenAnswer { isRefused.value }
        whenever(paykitWalletService.noteSessionRefused(eq(pubky), any())).thenAnswer {
            isRefused.value = true
            Unit
        }
        whenever(paykitWalletService.forgetSessionRefused()).thenAnswer {
            isRefused.value = false
            Unit
        }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("own_secret")
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(pubkyService.publicKeyFromSecret("own_secret")).thenReturn(pubky)
        doAnswer { throw refusal }.whenever(pubkyService).importSession(session)
        whenever(pubkyService.isGrantOver(session)).thenReturn(true)
        whenever(pubkyService.ensureDispatchSession("own_secret")).thenReturn(false)
        return isRefused
    }

    private fun unauthorized() = AppError(PubkyException.Identity("restore Pubky grant session (HTTP 401)"))

    private fun stubManagedByRing(isManaged: Boolean = true): String {
        val ringPubky = VALID_SELF_KEY.removePrefix("pubky")
        whenever(paykitWalletService.ringPubky()).thenReturn(ringPubky)
        whenever(paykitWalletService.isManagedByRing(ringPubky)).thenReturn(isManaged)
        return ringPubky
    }

    // The session no longer works. Unless ring manages the pubky, the key it shares signs in again.
    private suspend fun restoreRingIdentity(refusal: Exception = TestAppError("Expired")) {
        val session = "stale_session"
        stubAdoptedRingSource()
        val ringPubky = stubRingCredential()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        doAnswer { throw refusal }.whenever(pubkyService).importSession(session)
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(ringPubky)))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Ring User")))
        sut = createSut()
        sut.awaitInitialization()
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
        verify(paykitWalletService, never()).startIfInUse()

        canRestore = true
        assertTrue(sut.restoreSessionIfNeeded())
        // The node may have started while the session was missing, so the wallet opens now.
        verify(paykitWalletService).startIfInUse()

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
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.signIn(secretKey)).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))

        val result = sut.refreshSessionIfPossible(checkNotNull(sut.currentSignIn()))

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
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val signingIn = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn(secretKey)).doSuspendableAnswer {
            signingIn.complete(Unit)
            release.await()
        }
        val refresh = async { sut.refreshSessionIfPossible(checkNotNull(sut.currentSignIn())) }
        signingIn.await()

        // The sign-out waits for the refresh under way, then ends the session it refreshed.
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
        val ending = checkNotNull(sut.currentSignIn())
        val revoking = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        whenever(pubkyService.signOut()).doSuspendableAnswer {
            revoking.complete(Unit)
            release.await()
        }
        val signOut = async { sut.signOut() }
        revoking.await()

        val refresh = async { sut.refreshSessionIfPossible(ending) }
        runCurrent()
        verifyBlocking(pubkyService, never()) { signIn("local_secret") }
        release.complete(Unit)

        assertTrue(signOut.await().isSuccess)
        assertEquals(PubkyContactError.SignInChanged, refresh.await().exceptionOrNull())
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
    fun `a write that fails while a sign-out forgets the session reads as the sign-out's`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.signOut()).thenAnswer { throw TestAppError("offline") }
        whenever(paykitWalletService.deleteContact(any(), any())).thenAnswer { throw TestAppError("Wallet busy") }
        var error: Throwable? = null
        whenever(pubkyService.clearSessionAccess()).thenAnswer {
            error = runBlocking { sut.removeContact(VALID_CONTACT_KEY_B).exceptionOrNull() }
            Unit
        }

        assertTrue(sut.signOut().isSuccess)

        assertEquals(PubkyContactError.SignInChanged, error)
        assertNull(sut.signIn.value)
    }

    @Test
    fun `work the adopted sign-in starts at once does not read the adoption as a teardown`() = test {
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever { paykitWalletService.deleteContact(any(), any()) }.thenAnswer { throw TestAppError("Wallet busy") }
        whenever { paykitWalletService.contacts() }.thenReturn(listOf(VALID_CONTACT_KEY_B))
        val errors = mutableListOf<Throwable?>()
        backgroundScope.launch(testDispatcher) {
            sut.signIn.filterNotNull().collect { errors += sut.removeContact(VALID_CONTACT_KEY_B).exceptionOrNull() }
        }

        assertTrue(sut.adoptRingIdentity(identity).isSuccess)

        assertIs<TestAppError>(errors.single())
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
        // The wallet first: it takes what the identity shares back with that session.
        val order = inOrder(paykitWalletService, pubkyService)
        order.verify(paykitWalletService).signOut()
        order.verify(pubkyService).signOut()
        // The identity may still be live on another device, so its Paykit v0.1 endpoints stay.
        verifyBlocking(pubkyService, never()) { removeLegacyPaymentEndpoints(any()) }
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
        // One left open would sign the identity in again later, or share an account of it.
        verifyBlocking(ringSignIn) { cancel() }
        verifyBlocking(ringShop) { cancel() }
    }

    @Test
    fun `a return from Ring reaches the sign-in and the shop's request, whichever it is for`() = test {
        val link = "bitkit://paykit-ring/success?nonce=1"
        val answer = PaykitRingShopAnswer("pubkyauth://signin_grant", PaykitRingShopEnding.APPROVED)
        whenever(ringShop.onReturn(link)).thenReturn(answer)

        sut.ringReturns.test {
            assertEquals(answer, sut.onRingReturn(link))
            awaitItem()
        }

        verify(ringSignIn).onReturn(link)
    }

    @Test
    fun `a wallet wipe waits until a shop's return from Ring is saved, and no other is taken before its end`() = test {
        val link = "bitkit://paykit-ring/success?nonce=1"
        val answer = PaykitRingShopAnswer("pubkyauth://signin_grant", PaykitRingShopEnding.APPROVED)
        val save = CompletableDeferred<Unit>()
        val finishWipe = CompletableDeferred<Unit>()
        val steps = mutableListOf<String>()
        whenever(ringShop.onReturn(link)).doSuspendableAnswer {
            steps += "read"
            save.await()
            steps += "saved"
            answer
        }

        val returned = async { sut.onRingReturn(link) }
        runCurrent()
        val wipe = async {
            sut.withWalletWipeAdmission {
                steps += "wiped"
                finishWipe.await()
            }
        }
        runCurrent()
        save.complete(Unit)
        assertEquals(answer, returned.await())
        runCurrent()
        assertEquals(listOf("read", "saved", "wiped"), steps)

        assertNull(sut.onRingReturn(link))
        verify(ringShop).onReturn(link)
        finishWipe.complete(Unit)
        wipe.await()
        assertEquals(answer, sut.onRingReturn(link))
    }

    @Test
    fun `a wallet wipe waits until a shop's request for Ring is saved, and none is saved before its end`() = test {
        var save = CompletableDeferred<Unit>()
        val steps = mutableListOf<String>()
        suspend fun saving() {
            steps += "read"
            save.await()
            steps += "saved"
        }
        whenever(ringShop.begin(any(), any(), any(), anyOrNull(), anyOrNull())).doSuspendableAnswer { saving() }
        whenever(ringShop.ringLink(any())).doSuspendableAnswer {
            saving()
            "pubkyring://"
        }
        val asks = listOf<suspend () -> Result<Any>>(
            { sut.beginRingShop("pubkyauth://signin_grant", VALID_SELF_KEY, "shop", null, null) },
            { sut.ringShopLink("pubkyauth://signin_grant") },
        )

        for (ask in asks) {
            save = CompletableDeferred()
            steps.clear()
            val finishWipe = CompletableDeferred<Unit>()
            val asking = async { ask() }
            runCurrent()
            val wipe = async {
                sut.withWalletWipeAdmission {
                    steps += "wiped"
                    finishWipe.await()
                }
            }
            runCurrent()
            save.complete(Unit)
            assertTrue(asking.await().isSuccess)
            runCurrent()
            assertEquals(listOf("read", "saved", "wiped"), steps)
            assertTrue(ask().isFailure)

            finishWipe.complete(Unit)
            wipe.await()
        }
    }

    @Test
    fun `a keychain that can't be read leaves nothing to go on with after Ring`() = test {
        whenever(ringShop.onReturn(any())).doSuspendableAnswer { error("keychain") }
        whenever(ringShop.resume()).doSuspendableAnswer { error("keychain") }

        assertNull(sut.onRingReturn("bitkit://paykit-ring/success?nonce=1"))
        assertNull(sut.resumeRingShop())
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
        assertEquals(true, sut.refreshSessionIfPossible(second).getOrNull())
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

        val result = sut.uploadAvatar(byteArrayOf(1, 2, 3), signIn = sut.currentSignIn())

        assertTrue(result.isFailure)
        verifyBlocking(pubkyService, never()) { uploadPubkyAppAvatar(any(), any(), any()) }
    }

    // region Contacts

    @Test
    fun `contacts are removed under their canonical key whatever form the caller passes`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)

        assertTrue(sut.removeContact("pubky" + VALID_CONTACT_KEY_A.removePrefix("pubky").uppercase()).isSuccess)

        verify(paykitWalletService).deleteContact(eq(VALID_CONTACT_KEY_A), any())
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `profile and contact reads resolve once without retrying a missing profile or an error`() = test {
        listOf<Pair<String, suspend (String) -> Unit>>(
            "fetchDisplayProfile" to { case ->
                val missing = sut.fetchDisplayProfile(VALID_CONTACT_KEY_A.removePrefix("pubky"))
                val failed = sut.fetchDisplayProfile(VALID_CONTACT_KEY_B)
                assertTrue(missing.isSuccess, case)
                assertNull(missing.getOrNull(), case)
                assertTrue(failed.isFailure, case)
            },
            "loadContacts" to { case ->
                authenticateForTesting()
                stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
                sut.loadContacts()
                val keys = sut.contacts.value.map { it.publicKey }.toSet()
                assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), keys, case)
            },
        ).forEachCase({ it.first }) { (case, readAndAssert) ->
            resetForCase()
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).thenReturn(null)
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B))
                .thenAnswer { throw TestAppError("Unreachable") }

            readAndAssert(case)

            listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).forEach {
                verify(pubkyService, times(1).description(case)).fetchPubkyProfileWithRevision(it)
            }
        }
    }

    @Test
    fun `loadContacts should populate contacts on success`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice", bio = "Hello")

        sut.loadContacts()

        val contacts = sut.contacts.value.map { Triple(it.publicKey, it.name, it.bio) }
        assertEquals(listOf(Triple(VALID_CONTACT_KEY_A, "Alice", "Hello")), contacts)
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `contacts load once the Paykit wallet opens`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        assertTrue(sut.contacts.value.isEmpty())

        openWallet()
        runCurrent()

        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `contacts that couldn't be read as the wallet opened load when asked for again, once`() = test {
        var isAway = true
        whenever(paykitWalletService.contacts()).thenAnswer {
            if (isAway) throw TestAppError("Unavailable")
            listOf(VALID_CONTACT_KEY_A)
        }
        authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = null)
        openWallet()
        runCurrent()
        sut.loadContactsIfUnread()
        assertEquals(0L, sut.contactsLoadVersion.value)

        isAway = false
        repeat(2) { sut.loadContactsIfUnread() }

        assertEquals(1L, sut.contactsLoadVersion.value)
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `an opened Paykit wallet counts as starting until its contacts are read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val read = CompletableDeferred<Unit>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            read.await()
            listOf(VALID_CONTACT_KEY_A)
        }

        openWallet()
        runCurrent()
        verify(paykitWalletService, never()).markContactsRead(any())
        read.complete(Unit)
        runCurrent()

        verify(paykitWalletService).markContactsRead(walletOpenToken.value)
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `a wallet opened before the sign-in reads its contacts once it is there, and nobody waits offline`() = test {
        val restore = stubSavedSessionRestore()
        val answer = CompletableDeferred<String>()
        restore.answer = { answer.await() }
        stubContacts(VALID_CONTACT_KEY_A)
        val opened = MutableStateFlow(7L)
        whenever(paykitWalletService.openToken).thenReturn(opened)
        sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
        runCurrent()
        verify(paykitWalletService, never()).markContactsRead(any())

        answer.completeExceptionally(PubkyException.ConcurrentUpdate("Locked"))
        runCurrent()
        verify(paykitWalletService).markContactsRead(7L)
        verifyBlocking(paykitWalletService, never()) { contacts() }
        val awaited = launch { sut.awaitContactsRead() }
        runCurrent()
        assertTrue(awaited.isCompleted)

        restore.answer = { VALID_SELF_KEY }
        assertTrue(sut.restoreSessionIfNeeded())
        runCurrent()
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `awaitContactsRead on an opened wallet waits while its contacts are read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val read = CompletableDeferred<Unit>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            read.await()
            listOf(VALID_CONTACT_KEY_A)
        }

        openWallet()
        val awaited = launch { sut.awaitContactsRead() }
        runCurrent()
        assertFalse(awaited.isCompleted)
        read.complete(Unit)
        runCurrent()

        assertTrue(awaited.isCompleted)
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `a Paykit wallet reopened while its contacts load marks each open read by its own token`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val read = CompletableDeferred<Unit>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            read.await()
            listOf(VALID_CONTACT_KEY_A)
        }

        openWallet()
        runCurrent()
        val first = walletOpenToken.value
        closeWallet()
        openWallet()
        runCurrent()
        verify(paykitWalletService).markContactsRead(first)
        verify(paykitWalletService, never()).markContactsRead(walletOpenToken.value)
        read.complete(Unit)
        runCurrent()

        verify(paykitWalletService).markContactsRead(walletOpenToken.value)
    }

    @Test
    fun `a closed Paykit wallet completes the contact load with no contacts`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val version = sut.contactsLoadVersion.value
        val completionVersion = sut.contactsLoadCompletionVersion.value
        whenever(paykitWalletService.contacts()).thenAnswer { throw PaykitWalletClosedError() }

        sut.loadContacts()

        assertTrue(sut.contacts.value.isEmpty())
        assertEquals(version, sut.contactsLoadVersion.value)
        assertEquals(completionVersion + 1, sut.contactsLoadCompletionVersion.value)
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `loadContacts publishes saved contacts before their profile lookups finish`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContactEdits(VALID_CONTACT_KEY_B to createProfileCopy("Bob"))
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        val lookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(VALID_CONTACT_KEY_A, { lookup.await() })
        val loadVersion = sut.contactsLoadVersion.value
        val completionVersion = sut.contactsLoadCompletionVersion.value

        sut.loadContacts()

        assertEquals(listOf(placeholderName(VALID_CONTACT_KEY_A), "Bob"), sut.contacts.value.map { it.name })
        assertFalse(sut.isLoadingContacts.value)
        assertEquals(loadVersion + 1, sut.contactsLoadVersion.value)
        assertEquals(completionVersion + 1, sut.contactsLoadCompletionVersion.value)

        lookup.complete(createPubkyProfile(name = "Alice"))

        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
        assertEquals(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey })
        assertEquals(loadVersion + 1, sut.contactsLoadVersion.value)
        assertEquals(completionVersion + 1, sut.contactsLoadCompletionVersion.value)
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)
    }

    @Test
    fun `loadContacts looks up a few contacts at once and the one a screen shows first`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val suffix = VALID_CONTACT_KEY_A.removePrefix("pubky").drop(1)
        val contacts = "ybndrfg8".map { "pubky$it$suffix" }
        stubContacts(*contacts.toTypedArray())
        val started = mutableListOf<String>()
        whenever { pubkyService.fetchPubkyProfileWithRevision(any()) }.doSuspendableAnswer { call ->
            started += call.getArgument<String>(0)
            awaitCancellation()
        }

        sut.loadContacts()

        assertEquals(PubkyRepo.CONTACT_REFRESH_LOOKUPS, started.size)
        val waiting = contacts.first { it !in started }
        val shown = launch { sut.resolvePendingContactProfile(waiting) }
        assertEquals(waiting, started.last())
        assertEquals(PubkyRepo.CONTACT_REFRESH_LOOKUPS + 1, started.size)

        advanceTimeBy(PubkyRepo.BULK_PROFILE_LOOKUP_TIMEOUT + 1.milliseconds)

        assertEquals(contacts.toSet(), started.toSet())
        shown.cancel()
    }

    @Test
    fun `loadContacts shows a session profile without a lookup until it is stale, then while it refreshes`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        val lookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(VALID_CONTACT_KEY_A, { createPubkyProfile(name = "Alice") }, { lookup.await() })
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        advanceTimeBy(PubkyRepo.CONTACT_PROFILE_FRESHNESS - 1.milliseconds)

        sut.loadContacts()

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
        advanceTimeBy(1.milliseconds)

        sut.loadContacts()

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        lookup.complete(createPubkyProfile(name = "Alice Renamed"))
        assertEquals(listOf("Alice Renamed"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `loadContacts looks up only contacts without a profile resolved within the freshness window`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B))
            .thenAnswer { throw TestAppError("offline") }
        sut.loadContacts()
        advanceTimeBy(PubkyRepo.CONTACT_PROFILE_FRESHNESS - 1.milliseconds)

        sut.loadContacts()

        assertEquals(listOf(placeholderName(VALID_CONTACT_KEY_B), "Alice"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)
    }

    @Test
    fun `sign out forgets which contact profiles are fresh`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        stubProfileReads(VALID_CONTACT_KEY_A, { createPubkyProfile(name = "Alice") }, { awaitCancellation() })
        sut.loadContacts()
        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })

        assertTrue(sut.signOut().isSuccess)
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()

        assertEquals(listOf(placeholderName(VALID_CONTACT_KEY_A)), sut.contacts.value.map { it.name })
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `sign out drops session contact profiles and stops their refresh`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        val lookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            { createPubkyProfile(name = "Alice") },
            { lookup.await() },
            { awaitCancellation() },
        )
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        advanceTimeBy(PubkyRepo.CONTACT_PROFILE_FRESHNESS)
        sut.loadContacts()
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)

        sut.wipeLocalState()
        lookup.complete(createPubkyProfile(name = "Alice"))
        assertTrue(sut.contacts.value.isEmpty())
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()

        assertEquals(listOf(placeholderName(VALID_CONTACT_KEY_A)), sut.contacts.value.map { it.name })
    }

    @Test
    fun `a contact profile refresh leaves an edited or removed contact alone`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        val lookups = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).associateWith { CompletableDeferred<Unit>() }
        lookups.forEach { (key, gate) ->
            stubProfileReads(key, {
                gate.await()
                createPubkyProfile(name = "Resolved")
            })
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
    fun `loadContacts should return early when no public key`() = test {
        sut.loadContacts()

        verify(paykitWalletService, never()).contacts()
    }

    @Test
    fun `loadContacts should allow retry when failure completion is observed`() = test {
        authenticateForTesting()
        val completionVersion = sut.contactsLoadCompletionVersion.value
        clearInvocations(paykitWalletService)
        whenever(paykitWalletService.contacts())
            .thenAnswer { throw TestAppError("Offline") }
            .thenReturn(emptyList())
        val retry = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            sut.contactsLoadCompletionVersion.first { it > completionVersion }
            sut.loadContacts()
        }

        sut.loadContacts()
        retry.join()

        verifyBlocking(paykitWalletService, times(2)) { contacts() }
        assertEquals(completionVersion + 2, sut.contactsLoadCompletionVersion.value)
    }

    @Test
    fun `loadContacts should use placeholder when profile fetch fails`() = test {
        authenticateForTesting()
        val contactKey = "pubkycontact2"
        stubContacts(contactKey)
        whenever(pubkyService.fetchPubkyProfileWithRevision(contactKey))
            .thenAnswer { throw TestAppError("Network error") }

        sut.loadContacts()

        assertEquals(listOf(PubkyProfile.placeholder(contactKey)), sut.contacts.value)
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `a contact shows its last seen name while its profile can't be read`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.contacts()).thenReturn(listOf(VALID_CONTACT_KEY_A))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A))
            .thenReturn(createSnapshot(VALID_CONTACT_KEY_A, createPubkyProfile(name = "Alice")))
        sut.loadContacts()
        advanceUntilIdle()
        assertEquals(mapOf(VALID_CONTACT_KEY_A to "Alice"), store.data.contactNames)

        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A) }
            .thenAnswer { throw TestAppError("offline") }
        sut = createSut()
        authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = listOf(VALID_CONTACT_KEY_A))
        sut.loadContacts()
        advanceUntilIdle()

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)
        assertEquals(emptyMap(), store.data.contactNames)
    }

    @Test
    fun `a contact shows its last seen picture while its profile can't be read`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice", image = "pubky://alice/picture")
        stubProfileRead(VALID_CONTACT_KEY_B, "Bob")
        sut.loadContacts()
        advanceUntilIdle()
        assertEquals(mapOf(VALID_CONTACT_KEY_A to "pubky://alice/picture"), store.data.contactImages)

        sut = createSut()
        authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        whenever { pubkyService.fetchPubkyProfileWithRevision(any()) }.thenAnswer { throw TestAppError("offline") }
        sut.loadContacts()
        advanceUntilIdle()

        assertEquals(
            mapOf("Alice" to "pubky://alice/picture", "Bob" to null),
            sut.contacts.value.associate { it.name to it.imageUrl },
        )
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)
        assertEquals(emptyMap(), store.data.contactImages)
    }

    @Test
    fun `a wallet opened at launch names the held identity's contacts as last seen until they are loaded`() = test {
        val stored = PubkyStoreData(
            ownerPublicKey = VALID_SELF_KEY,
            contactNames = mapOf(VALID_CONTACT_KEY_A to "Alice"),
            contactImages = mapOf(VALID_CONTACT_KEY_A to "pubky://alice/picture"),
        )
        for (end in listOf("loaded", "signed out", "of another identity")) {
            val isOwn = end != "of another identity"
            val owner = if (isOwn) VALID_SELF_KEY else VALID_CONTACT_KEY_B
            resetForCase()
            whenever(pubkyStore.data).thenReturn(flowOf(stored.copy(ownerPublicKey = owner)))
            whenever(keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(true)
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("saved-secret")
            whenever(pubkyService.publicKeyFromSecret("saved-secret")).thenReturn(VALID_SELF_KEY)
            val restore = stubSavedSessionRestore()
            val answer = CompletableDeferred<String>()
            restore.answer = { answer.await() }
            stubContacts(VALID_CONTACT_KEY_B)
            closeWallet()
            sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
            runCurrent()
            assertTrue(sut.namedContacts.value.isEmpty())

            openWallet()
            runCurrent()
            val seen = sut.namedContacts.value.map { it.name to it.imageUrl }
            assertEquals(if (isOwn) listOf("Alice" to "pubky://alice/picture") else emptyList(), seen, end)
            assertTrue(sut.contacts.value.isEmpty(), end)

            when (end) {
                "loaded" -> {
                    answer.complete(VALID_SELF_KEY)
                    runCurrent()
                    assertEquals(listOf(VALID_CONTACT_KEY_B), sut.namedContacts.value.map { it.publicKey })
                }

                "signed out" -> {
                    answer.completeExceptionally(PubkyException.ConcurrentUpdate("Locked"))
                    runCurrent()
                    assertEquals(listOf("Alice"), sut.namedContacts.value.map { it.name })
                    sut.signOut().getOrThrow()
                    runCurrent()
                    assertTrue(sut.namedContacts.value.isEmpty())
                }
            }
        }
    }

    @Test
    fun `the contacts last read show until the wallet answers, then its own list replaces them`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        store.data = PubkyStoreData(
            ownerPublicKey = VALID_SELF_KEY,
            contactNames = mapOf(VALID_CONTACT_KEY_A to "Alice", VALID_CONTACT_KEY_B to ""),
        )
        var isOpen = false
        whenever(paykitWalletService.contacts()).thenAnswer {
            if (!isOpen) throw PaykitWalletClosedError()
            listOf(VALID_CONTACT_KEY_B)
        }
        authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = null)

        sut.refreshContacts()

        assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey }.toSet())
        assertTrue(sut.contacts.value.any { it.name == "Alice" })
        assertEquals(0L, sut.contactsLoadVersion.value)
        assertEquals(2, store.data.contactNames.size)

        isOpen = true
        sut.refreshContacts()
        advanceUntilIdle()

        assertEquals(listOf(VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey })
        assertEquals(setOf(VALID_CONTACT_KEY_B), store.data.contactNames.keys)
    }

    @Test
    fun `loadContacts should treat an empty allow list as no contacts`() = test {
        authenticateForTesting()
        stubContacts()

        sut.loadContacts()

        assertTrue(sut.contacts.value.isEmpty())
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `failed contact load preserves warm display without advancing successful load`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val contacts = sut.contacts.value
        val version = sut.contactsLoadVersion.value
        val completionVersion = sut.contactsLoadCompletionVersion.value
        whenever(paykitWalletService.contacts()).thenAnswer { throw TestAppError("Unavailable") }

        sut.loadContacts()

        assertEquals(contacts, sut.contacts.value)
        assertEquals(version, sut.contactsLoadVersion.value)
        assertEquals(completionVersion + 1, sut.contactsLoadCompletionVersion.value)
        assertFalse(sut.isLoadingContacts.value)
    }

    @Test
    fun `deletion during initial load preserves other saved contacts`() = test {
        authenticateForTesting()
        val snapshotReady = CompletableDeferred<Unit>()
        val resumeLoad = CompletableDeferred<Unit>()
        var firstRead = true
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            if (!firstRead) return@doSuspendableAnswer listOf(VALID_CONTACT_KEY_A)
            firstRead = false
            snapshotReady.complete(Unit)
            resumeLoad.await()
            listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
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
    fun `a contact load from an ended sign-in is hidden after the same identity returns`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val release = CompletableDeferred<Unit>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            release.await()
            listOf(VALID_CONTACT_KEY_A)
        }
        val load = async { sut.loadContacts() }
        runCurrent()
        assertTrue(sut.signOut().isSuccess)
        assertTrue(sut.contacts.value.isEmpty())
        doReturn(emptyList<String>()).whenever(paykitWalletService).contacts()
        val signIn = async { sut.initialize() }
        runCurrent()
        release.complete(Unit)
        load.await()
        signIn.await()

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `refreshContacts coalesces overlapping reads and refreshes warm contacts`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val released = CompletableDeferred<Unit>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            released.await()
            listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        }
        clearInvocations(paykitWalletService)

        val foreground = async { sut.refreshContacts() }
        val checkout = async { sut.refreshContacts() }
        runCurrent()
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
        verifyBlocking(paykitWalletService) { contacts() }

        released.complete(Unit)
        assertTrue(foreground.await())
        assertTrue(checkout.await())
        assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey }.toSet())
        assertTrue(sut.refreshContacts())
        verifyBlocking(paykitWalletService, times(2)) { contacts() }
    }

    @Test
    fun `cancelling one contact refresh does not cancel another waiter`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val released = CompletableDeferred<Unit>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            released.await()
            listOf(VALID_CONTACT_KEY_A)
        }
        clearInvocations(paykitWalletService)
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
        verifyBlocking(paykitWalletService) { contacts() }
    }

    @Test
    fun `Shop import reads again after an older foreground refresh`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val released = CompletableDeferred<Unit>()
        val committed = CompletableDeferred<Unit>()
        var reads = 0
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            if (++reads == 1) {
                released.await()
                listOf(VALID_CONTACT_KEY_A)
            } else {
                listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
            }
        }
        val seller = VALID_CONTACT_KEY_B.removePrefix("pubky")
        val root = "pubky://${VALID_SELF_KEY.removePrefix("pubky")}${ShopContactImporter.MARKER_PATH}"
        whenever(pubkyService.listPublicDirectoryPage(root, null, 10u)).thenReturn(listOf("$root$seller.json"))
        whenever(pubkyService.fetchFile("$root$seller.json", ShopContactImporter.MARKER_MAX_BYTES))
            .thenReturn("{\"seller\":\"$seller\",\"completedAt\":1}".toByteArray())
        val shopUri = "pubky://$seller${ShopContactImporter.SHOP_PATH}"
        whenever(pubkyService.fetchFile(shopUri, ShopContactImporter.SHOP_MAX_BYTES))
            .thenReturn("{\"schemaVersion\":1,\"recordType\":\"shop\",\"ownerPubky\":\"$seller\"}".toByteArray())
        whenever(paykitWalletService.importContacts(listOf(VALID_CONTACT_KEY_B))).doSuspendableAnswer {
            committed.complete(Unit)
            listOf(VALID_CONTACT_KEY_B)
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
    fun `the Shop import leaves out a seller the user deleted until the user adds them again`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubShopPurchases(VALID_CONTACT_KEY_B)
        whenever(paykitWalletService.importContacts(any())).thenAnswer { it.getArgument<List<String>>(0) }
        val bob = PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Bob")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_B, existingProfile = bob).isSuccess)
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_B).isSuccess)

        assertTrue(sut.importShopContacts().isSuccess)

        verify(paykitWalletService, never()).importContacts(listOf(VALID_CONTACT_KEY_B))
        assertEquals(mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_B)), store.data.deletedContacts)

        assertTrue(sut.addContact(VALID_CONTACT_KEY_B, existingProfile = bob).isSuccess)

        assertEquals(mapOf(VALID_SELF_KEY to emptySet()), store.data.deletedContacts)
    }

    @Test
    fun `the Shop import leaves out a seller deleted on another device and waits until that is known`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        store.data = store.data.copy(deletedContacts = mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_A)))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubShopPurchases(VALID_CONTACT_KEY_B)
        whenever(paykitWalletService.importContacts(any())).thenAnswer { it.getArgument<List<String>>(0) }
        val copy = """{"version":1,"pubkyDeletedContacts":{"$VALID_SELF_KEY":["$VALID_CONTACT_KEY_B"]}}"""
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.failure(AppError("offline")))
            .thenReturn(Result.success(VssItem(BackupCategory.METADATA.name, copy.toByteArray(), 1)))

        assertTrue(sut.importShopContacts().isFailure)
        verify(paykitWalletService, never()).importContacts(any())

        assertTrue(sut.importShopContacts().isSuccess)
        verify(paykitWalletService, never()).importContacts(listOf(VALID_CONTACT_KEY_B))
        val both = mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        assertEquals(both, sut.snapshotDeletedContacts().getOrThrow())
    }

    @Test
    fun `the Shop import leaves out a seller deleted on another device while it added an earlier one`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubShopPurchases(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        val added = mutableListOf<String>()
        whenever(paykitWalletService.importContacts(any())).thenAnswer { call ->
            call.getArgument<List<String>>(0).also { added += it }
        }
        val copy = """{"version":1,"pubkyDeletedContacts":{"$VALID_SELF_KEY":["$VALID_CONTACT_KEY_B"]}}"""
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.success(null))
            .thenReturn(Result.success(VssItem(BackupCategory.METADATA.name, copy.toByteArray(), 1)))

        assertTrue(sut.importShopContacts().isSuccess)

        assertEquals(listOf(VALID_CONTACT_KEY_A), added)
    }

    @Test
    fun `the Shop import doesn't add back a listed seller another device deleted`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_B)
        sut.loadContacts()
        stubContacts()
        stubShopPurchases(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        val added = mutableListOf<String>()
        whenever(paykitWalletService.importContacts(any())).thenAnswer { call ->
            call.getArgument<List<String>>(0).also { added += it }
        }
        val copy = """{"version":1,"pubkyDeletedContacts":{"$VALID_SELF_KEY":["$VALID_CONTACT_KEY_B"]}}"""
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.success(VssItem(BackupCategory.METADATA.name, copy.toByteArray(), 1)))

        assertTrue(sut.importShopContacts().isSuccess)

        assertEquals(listOf(VALID_CONTACT_KEY_A), added)
    }

    @Test
    fun `an import never waits for a backup client that isn't set up to learn who was deleted elsewhere`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubShopPurchases(VALID_CONTACT_KEY_B)
        whenever { vssBackupClient.setup(any()) }.thenReturn(Result.failure(AppError("offline")))

        assertTrue(sut.importShopContacts().isFailure)

        verifyBlocking(vssBackupClient, never()) { getObject(any()) }
    }

    @Test
    fun `an opened wallet takes over the contacts of 3_2 before the Shop import, which waits for the blocks`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        whenever(paykitLegacyImport.areBlocksIn()).thenReturn(false)
        val blocksIn = CompletableDeferred<Unit>()
        whenever { paykitLegacyImport.run(any()) }.doSuspendableAnswer {
            blocksIn.await()
            whenever(paykitLegacyImport.areBlocksIn()).thenReturn(true)
            true
        }
        whenever(paykitWalletService.importContacts(any())).thenAnswer { it.getArgument<List<String>>(0) }
        stubShopPurchases(VALID_CONTACT_KEY_B)
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        walletOpenToken.value = ++walletOpens
        advanceUntilIdle()
        assertTrue(sut.importShopContacts().isSuccess)
        verify(paykitWalletService, never()).importContacts(any())

        blocksIn.complete(Unit)
        advanceUntilIdle()
        verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_B))
    }

    @Test
    fun `the import from 3_2 leaves out deleted contacts and ends with the sign-in`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("identity_secret")
        whenever(pubkyService.publicKeyFromSecret("identity_secret")).thenReturn(VALID_SELF_KEY)
        val copy = """{"version":1,"pubkyDeletedContacts":{"$VALID_SELF_KEY":["$VALID_CONTACT_KEY_B"]}}"""
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.success(VssItem(BackupCategory.METADATA.name, copy.toByteArray(), 1)))
        lateinit var contacts: PaykitLegacyImport.ContactList
        whenever { paykitLegacyImport.run(any()) }.doSuspendableAnswer {
            contacts = it.getArgument(0)
            true
        }
        assertTrue(sut.importLegacyContacts())

        assertEquals(VALID_SELF_KEY, contacts.publicKey)
        assertEquals("identity_secret", contacts.secretKey())
        assertEquals(setOf(VALID_CONTACT_KEY_B), contacts.deleted())
        contacts.block(listOf(VALID_CONTACT_KEY_B), takenOver = { setOf(VALID_CONTACT_KEY_A) })
        contacts.add(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))

        verify(paykitWalletService).importBlocks(listOf(VALID_CONTACT_KEY_B), setOf(VALID_CONTACT_KEY_A))
        verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_A))

        assertTrue(sut.signOut().isSuccess)

        assertFailsWith<PubkyContactError.SignInChanged> { contacts.requireCurrent() }
        assertFailsWith<PubkyContactError.SignInChanged> { contacts.secretKey() }
        assertFailsWith<PubkyContactError.SignInChanged> { contacts.block(listOf(VALID_CONTACT_KEY_B)) { emptySet() } }
        assertFailsWith<PubkyContactError.SignInChanged> { contacts.add(listOf(VALID_CONTACT_KEY_A)) }
        assertFalse(sut.importLegacyContacts())
    }

    @Test
    fun `the payments of 3_2 are those of the identity whose wallet opened before its sign-in`() = test {
        val payment = LegacyPaykitPayment(VALID_CONTACT_KEY_A, "5", "usd", 1L, LegacyPaykitPayment.Kind.PAID)
        whenever { paykitLegacyImport.payments(VALID_SELF_KEY, isLeftOut = true) }
            .thenReturn(mapOf("old" to payment))
        assertEquals(emptyMap(), sut.legacyPayments(), "Nobody's")

        whenever { paykitWalletService.openIdentity() }.thenReturn(VALID_SELF_KEY)
        assertEquals(mapOf("old" to payment), sut.legacyPayments())

        whenever { paykitLegacyImport.payments(VALID_SELF_KEY, isLeftOut = true) }.thenReturn(null)
        assertNull(sut.legacyPayments(), "Some can't be shown yet")
    }

    @Test
    fun `payments of 3_2 that can't be read are neither none nor unreached`() = test {
        stubSavedSessionRestore().answer = { throw PubkyException.ConcurrentUpdate("Locked") }
        whenever(paykitLegacyImport.isUnreached).thenReturn(MutableStateFlow(false))
        whenever { paykitWalletService.openIdentity() }.thenReturn(VALID_SELF_KEY)
        whenever { paykitLegacyImport.payments(any(), any()) }.thenReturn(null)
        sut = createSut()
        walletOpenToken.value = 1L
        assertTrue(sut.areLegacyPaymentsUnreached.first())

        whenever { paykitLegacyImport.payments(any(), any()) }.thenAnswer { throw TestAppError("Unavailable") }
        assertFailsWith<TestAppError> { sut.legacyPayments() }
        assertFalse(sut.areLegacyPaymentsUnreached.first())
    }

    /** Without a connection the wallet opens before its sign-in, which the import needs. */
    @Test
    fun `payments of 3_2 still to come are unreached while the import or its sign-in is`() = test {
        val offline = PubkyException.ConcurrentUpdate("Locked")
        val restore = stubSavedSessionRestore()
        val first = CompletableDeferred<String>()
        restore.answer = { first.await() }
        val isImportUnreached = MutableStateFlow(false)
        whenever(paykitLegacyImport.isUnreached).thenReturn(isImportUnreached)
        whenever { paykitLegacyImport.payments(VALID_SELF_KEY) }.thenReturn(null)
        whenever { paykitWalletService.openIdentity() }.thenReturn(VALID_SELF_KEY)
        val dispatcher = StandardTestDispatcher(testScheduler)
        sut = createSut(ioDispatcher = dispatcher)
        val isUnreached = mutableListOf<Boolean>()
        val collecting = launch(dispatcher) {
            sut.areLegacyPaymentsUnreached.distinctUntilChanged().collect { isUnreached += it }
        }
        walletOpenToken.value = 1L
        runCurrent()
        assertEquals(listOf(false), isUnreached, "Signing in")

        first.completeExceptionally(offline)
        runCurrent()
        assertEquals(listOf(false, true), isUnreached)

        restore.answer = { VALID_SELF_KEY }
        assertTrue(sut.restoreSessionIfNeeded())
        runCurrent()
        assertEquals(listOf(false, true, false), isUnreached, "The import can run")

        isImportUnreached.value = true
        runCurrent()
        assertEquals(listOf(false, true, false, true), isUnreached)
        collecting.cancel()
    }

    @Test
    fun `the import from 3_2 goes without the key only when Ring answers that it doesn't share it`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        val ringPubky = VALID_SELF_KEY.removePrefix("pubky")
        lateinit var contacts: PaykitLegacyImport.ContactList
        whenever { paykitLegacyImport.run(any()) }.doSuspendableAnswer {
            contacts = it.getArgument(0)
            true
        }
        sut.importLegacyContacts()
        whenever(sharedPubkyClient.ringCredential(ringPubky)).thenReturn(Result.failure(TestAppError("Unavailable")))

        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.failure(TestAppError("Unavailable")))
        assertFailsWith<TestAppError> { contacts.secretKey() }

        // Ring lists the identity also when it can't read its key.
        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf(ringPubky)))
        assertFails { contacts.secretKey() }

        whenever(sharedPubkyClient.listRingIdentities()).thenReturn(Result.success(persistentListOf("another")))
        assertNull(contacts.secretKey())

        whenever(sharedPubkyClient.ringCredential(ringPubky)).thenReturn(Result.success("ring_secret"))
        assertEquals("ring_secret", contacts.secretKey())
    }

    /** The user can have added back someone deleted on 3.2, whom the import would block. */
    @Test
    fun `an import from 3_2 tried again waits until the ring contacts are on the wallet`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val profile = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).doSuspendableAnswer {
            profile.await()
            null
        }
        whenever { paykitLegacyImport.run(any()) }.thenReturn(true)

        openWallet()
        runCurrent()
        val tryAgain = async { sut.importLegacyContacts() }
        runCurrent()
        verify(paykitLegacyImport, never()).run(any())

        profile.complete(Unit)
        assertTrue(tryAgain.await())
        val order = inOrder(paykitWalletService, paykitLegacyImport)
        order.verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_A))
        order.verify(paykitLegacyImport, atLeastOnce()).run(any())
    }

    /** A first try can have noted them from an older backup, before the homeserver says that they were deleted. */
    @Test
    fun `ring contacts count as added by the user before the wallet has them and they are dropped`() = test {
        val stored = stubRingStore(RingContact(VALID_CONTACT_KEY_A, ""))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var isOffline = true
        whenever(paykitWalletService.importContacts(any())).thenAnswer {
            if (isOffline) throw TestAppError("offline")
            Unit
        }
        val keptAtNote = mutableListOf<List<String>>()
        whenever { paykitLegacyImport.forget(VALID_SELF_KEY, setOf(VALID_CONTACT_KEY_A)) }.thenAnswer {
            keptAtNote += stored().ringContacts[VALID_SELF_KEY].orEmpty().map { it.publicKey }
            Unit
        }
        whenever { paykitLegacyImport.run(any()) }.thenReturn(true)
        openWallet()
        assertTrue(sut.importLegacyContacts())
        assertEquals(1, stored().ringContacts[VALID_SELF_KEY]?.size, "It couldn't move")

        isOffline = false
        assertTrue(sut.importLegacyContacts())

        assertTrue(stored().ringContacts[VALID_SELF_KEY].isNullOrEmpty())
        assertTrue(keptAtNote.isNotEmpty() && keptAtNote.all { it == listOf(VALID_CONTACT_KEY_A) })
        val order = inOrder(paykitLegacyImport, paykitWalletService)
        order.verify(paykitLegacyImport).forget(VALID_SELF_KEY, setOf(VALID_CONTACT_KEY_A))
        order.verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_A))
    }

    @Test
    fun `nobody is added while it can't be saved that the user did`() = test {
        val stored = stubRingStore(RingContact(VALID_CONTACT_KEY_A, ""))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever { paykitLegacyImport.forget(any(), any()) }.thenAnswer { throw TestAppError("locked") }
        openWallet()
        sut.importLegacyContacts()
        assertEquals(1, stored().ringContacts[VALID_SELF_KEY]?.size, "The next load moves it")
        verify(paykitWalletService, never()).importContacts(any())

        val profile = PubkyProfile.placeholder(VALID_CONTACT_KEY_B)
        assertTrue(sut.addContact(VALID_CONTACT_KEY_B, existingProfile = profile).isFailure)
        verify(paykitWalletService, never()).keepContacts(any(), any())
    }

    @Test
    fun `a seller the Shop import added to the ring contacts doesn't count as added by the user`() = test {
        val stored = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        stubShopPurchases(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        sut.loadContacts()
        assertTrue(sut.importShopContacts().isSuccess)
        lateinit var contacts: PaykitLegacyImport.ContactList
        whenever { paykitLegacyImport.run(any()) }.doSuspendableAnswer {
            contacts = it.getArgument(0)
            true
        }
        whenever(paykitWalletService.importContacts(any())).thenAnswer { throw TestAppError("offline") }
        openWallet()
        assertTrue(sut.importLegacyContacts())
        assertEquals(2, stored().ringContacts[VALID_SELF_KEY]?.size, "They couldn't move")

        contacts.block(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), takenOver = { emptySet() })

        verify(paykitWalletService).importBlocks(listOf(VALID_CONTACT_KEY_B), emptySet())
        verify(paykitLegacyImport, atLeastOnce()).forget(VALID_SELF_KEY, setOf(VALID_CONTACT_KEY_A))
        verify(paykitLegacyImport, atLeastOnce()).noteSellers(VALID_SELF_KEY, setOf(VALID_CONTACT_KEY_B))
    }

    /** Dropped with what was read before, nothing would tell any more that the user added them. */
    @Test
    fun `a seller the user added on another phone while the ring contacts move stays for the next move`() = test {
        val stored = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "", isFromShop = true))
        val backup = mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_A, "Alice")))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var isMerged = false
        whenever(paykitWalletService.importContacts(any())).doSuspendableAnswer {
            if (!isMerged) {
                isMerged = true
                backgroundScope.launch { sut.restoreRingContacts(backup) }
                yield()
                assertEquals(listOf(false), stored().ringContacts[VALID_SELF_KEY]?.map { it.isFromShop })
            }
            emptyList()
        }
        openWallet()
        repeat(2) { sut.importLegacyContacts() }

        verify(paykitLegacyImport).noteSellers(VALID_SELF_KEY, setOf(VALID_CONTACT_KEY_A))
        verify(paykitLegacyImport).forget(VALID_SELF_KEY, setOf(VALID_CONTACT_KEY_A))
        assertNull(stored().ringContacts[VALID_SELF_KEY])
    }

    @Test
    fun `a seller the user added on another phone counts as added by the user here too`() = test {
        val seller = RingContact(VALID_CONTACT_KEY_A, "", isFromShop = true)
        val stored = stubRingStore(seller, seller.copy(publicKey = VALID_CONTACT_KEY_B))
        val backup = listOf(RingContact(VALID_CONTACT_KEY_A, "Alice"), seller.copy(publicKey = VALID_CONTACT_KEY_B))

        sut.restoreRingContacts(mapOf(VALID_SELF_KEY to backup)).getOrThrow()

        val added = listOf(false, true)
        assertEquals(added, stored().ringContacts[VALID_SELF_KEY]?.map { it.isFromShop })
    }

    @Test
    fun `the import from 3_2 blocks no ring contact that couldn't move to the wallet`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, ""))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.importContacts(any())).thenAnswer { throw TestAppError("offline") }
        lateinit var contacts: PaykitLegacyImport.ContactList
        whenever { paykitLegacyImport.run(any()) }.doSuspendableAnswer {
            contacts = it.getArgument(0)
            true
        }
        openWallet()
        assertTrue(sut.importLegacyContacts())

        contacts.block(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), takenOver = { emptySet() })

        verify(paykitWalletService).importBlocks(listOf(VALID_CONTACT_KEY_B), emptySet())
    }

    @Test
    fun `a failed import from 3_2 has to be tried again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever { paykitLegacyImport.run(any()) }.thenAnswer { throw TestAppError("offline") }

        assertFalse(sut.importLegacyContacts())
    }

    @Test
    fun `a contact shows its edited name, else its public one, else the one it had on 3_2`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        val (edited, public) = VALID_CONTACT_KEY_A to VALID_CONTACT_KEY_B
        val (blank, none) = listOf('6', '7').map { VALID_SELF_KEY.replaceFirst('5', it) }
        val contacts = listOf(edited, public, blank, none)
        store.data = store.data.copy(
            ownerPublicKey = VALID_SELF_KEY,
            contactEdits = mapOf(
                VALID_SELF_KEY to mapOf(edited to PubkyContactEdit(PubkyProfileData(name = "Edited", bio = ""))),
            ),
        )
        whenever(paykitLegacyImport.names(VALID_SELF_KEY)).thenReturn(contacts.associateWith { "Old" })
        authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = contacts)
        stubProfileRead(public, name = "Public")
        stubProfileRead(blank, name = "")
        whenever(pubkyService.fetchPubkyProfileWithRevision(none)).thenReturn(null)

        repeat(2) {
            sut.loadContacts()
            advanceUntilIdle()

            val shown = sut.contacts.value.associate { it.publicKey to it.name }
            assertEquals(mapOf(edited to "Edited", public to "Public", blank to "Old", none to "Old"), shown)
        }
    }

    @Test
    fun `a Locks reader with a profile is added to the contacts`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(Result.success(null))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)).thenReturn(null)
        whenever(paykitWalletService.importContacts(any())).thenAnswer { it.getArgument<List<String>>(0) }

        assertTrue(sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B))
        verify(paykitWalletService, never()).importContacts(any())

        val bob = createSnapshot(VALID_CONTACT_KEY_B, createPubkyProfile(name = "Bob"))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)).thenReturn(bob)
        whenever(paykitWalletService.contacts()).thenReturn(listOf(VALID_CONTACT_KEY_B))
        sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B)

        verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_B))
        assertEquals(listOf(VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `a Locks reader waits until the people deleted on 3_2 are known`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(Result.success(null))
        stubProfileRead(VALID_CONTACT_KEY_B, name = "Bob")
        whenever(paykitWalletService.importContacts(any())).thenAnswer { it.getArgument<List<String>>(0) }

        whenever(paykitLegacyImport.areBlocksIn()).thenReturn(false)
        assertFalse(sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B))
        verify(paykitWalletService, never()).importContacts(any())

        whenever(paykitLegacyImport.areBlocksIn()).thenReturn(true)
        assertTrue(sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B))
        verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_B))
    }

    @Test
    fun `a Locks reader waits for the profile and the deleted contacts`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        assertFailsWith<PubkyContactError.SignInChanged> { sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B) }
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertFailsWith<PubkyContactError.SignInChanged> {
            sut.importLocksReader(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        }

        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(Result.success(null))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B))
            .thenAnswer { throw TestAppError("offline") }
        assertFails { sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B) }

        val bob = createSnapshot(VALID_CONTACT_KEY_B, createPubkyProfile(name = "Bob"))
        doReturn(bob).whenever(pubkyService).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
            .thenReturn(Result.failure(AppError("offline")))
        assertFails { sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B) }

        verify(paykitWalletService, never()).importContacts(any())
    }

    @Test
    fun `a Locks reader deleted on another phone during the profile look-up stays out`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val copy = """{"version":1,"pubkyDeletedContacts":{"$VALID_SELF_KEY":["$VALID_CONTACT_KEY_B"]}}"""
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(Result.success(null))
        val bob = createSnapshot(VALID_CONTACT_KEY_B, createPubkyProfile(name = "Bob"))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)).doSuspendableAnswer {
            whenever(vssBackupClient.getObject(BackupCategory.METADATA.name))
                .thenReturn(Result.success(VssItem(BackupCategory.METADATA.name, copy.toByteArray(), 1)))
            bob
        }
        whenever(paykitWalletService.importContacts(any())).thenAnswer { it.getArgument<List<String>>(0) }

        // The second time the reader is known as deleted, which needs neither a look-up nor a read.
        repeat(2) { assertTrue(sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B)) }

        verify(paykitWalletService, never()).importContacts(listOf(VALID_CONTACT_KEY_B))
        verifyBlocking(pubkyService) { fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B) }
        verifyBlocking(vssBackupClient) { getObject(BackupCategory.METADATA.name) }
    }

    @Test
    fun `a Locks reader another phone handled during the profile look-up isn't saved again`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(Result.success(null))
        whenever(paykitWalletService.importContacts(any())).thenAnswer { it.getArgument<List<String>>(0) }
        val bob = createSnapshot(VALID_CONTACT_KEY_B, createPubkyProfile(name = "Bob"))
        var isHandled = false
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)).doSuspendableAnswer {
            isHandled = true
            bob
        }

        assertTrue(sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B) { isHandled })

        verify(paykitWalletService, never()).importContacts(any())
    }

    @Test
    fun `a Locks reader the sign-out closes the wallet under is no failed look-up`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).thenReturn(Result.success(null))
        stubProfileRead(VALID_CONTACT_KEY_B, name = "Bob")
        val revocation = holdRevocation()
        val signOut = async(start = CoroutineStart.LAZY) { sut.signOut() }
        whenever { paykitWalletService.importContacts(any()) }.doSuspendableAnswer {
            signOut.start()
            revocation.started.await()
            throw PaykitWalletClosedError()
        }

        assertFailsWith<PubkyContactError.SignInChanged> { sut.importLocksReader(VALID_SELF_KEY, VALID_CONTACT_KEY_B) }
        revocation.release.complete(Unit)

        assertTrue(signOut.await().isSuccess)
    }

    @Test
    fun `a sign-out during the read of deleted contacts keeps them out`() = test {
        val store = stubGatedPubkyStore()
        whenever(pubkyStore.data).thenReturn(flow { emit(store.data) })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubShopPurchases(VALID_CONTACT_KEY_B)
        val copy = """{"version":1,"pubkyDeletedContacts":{"$VALID_SELF_KEY":["$VALID_CONTACT_KEY_B"]}}"""
        val released = CompletableDeferred<Unit>()
        whenever(vssBackupClient.getObject(BackupCategory.METADATA.name)).doSuspendableAnswer {
            released.await()
            Result.success(VssItem(BackupCategory.METADATA.name, copy.toByteArray(), 1))
        }

        val import = async { sut.importShopContacts() }
        runCurrent()
        sut.signOut()
        released.complete(Unit)

        assertTrue(import.await().isFailure)
        assertNull(sut.snapshotDeletedContacts().getOrThrow())
        verify(paykitWalletService, never()).importContacts(any())
    }

    @Test
    fun `refreshContacts does not count an older successful read as its own success`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val released = CompletableDeferred<Unit>()
        var reads = 0
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            if (++reads == 1) {
                released.await()
                listOf(VALID_CONTACT_KEY_A)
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
        doReturn(emptyList<String>()).whenever(paykitWalletService).contacts()
        assertTrue(sut.refreshContacts())
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `cancelling contact refresh preserves cache and permits another refresh`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val released = CompletableDeferred<Unit>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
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
    fun `addContact keeps the canonical key on the Paykit wallet`() = test {
        authenticateForTesting()
        val profile = PubkyProfile.placeholder(NON_CANONICAL_CONTACT_KEY_A)

        val result = sut.addContact(NON_CANONICAL_CONTACT_KEY_A, existingProfile = profile)

        assertTrue(result.isSuccess)
        assertEquals(VALID_CONTACT_KEY_A, sut.contacts.value.single().publicKey)
        verify(paykitWalletService).keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any())
    }

    @Test
    fun `whom the user adds is no contact of 3_2 any more before the wallet keeps them`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val added = PubkyProfile.placeholder(VALID_CONTACT_KEY_A)

        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = added).isSuccess)
        assertTrue(sut.importContacts(listOf(PubkyProfile.placeholder(VALID_CONTACT_KEY_B))).isSuccess)
        // One already listed keeps the name it had there.
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = added).isSuccess)

        val calls = inOrder(paykitLegacyImport, paykitWalletService)
        listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).forEach {
            // The other way round, a sign-out in between would leave them as one.
            calls.verify(paykitLegacyImport).forget(VALID_SELF_KEY, setOf(it))
            calls.verify(paykitWalletService).keepContacts(eq(listOf(it)), any())
        }
        verify(paykitLegacyImport, times(2)).forget(any(), any())
        verify(paykitLegacyImport, never()).remember(any(), any())
    }

    @Test
    fun `whom the wallet couldn't save stays a contact of 3_2`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val (saved, failed) = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).map(PubkyProfile::placeholder)
        whenever(paykitWalletService.keepContacts(any(), any())).thenAnswer { throw TestAppError("offline") }
        whenever { paykitWalletService.peers() }.thenReturn(PaykitPeers(emptySet(), emptySet()))

        assertTrue(sut.addContact(failed.publicKey, existingProfile = failed).isFailure)
        verify(paykitLegacyImport).remember(VALID_SELF_KEY, setOf(failed.publicKey))

        // An import that fails on the way saved the first of them.
        whenever { paykitWalletService.peers() }.thenReturn(PaykitPeers(setOf(saved.publicKey), emptySet()))
        assertTrue(sut.importContacts(listOf(saved, failed)).isFailure)
        verify(paykitLegacyImport, times(2)).remember(VALID_SELF_KEY, setOf(failed.publicKey))

        // Whether the wallet has them can't be told, so what the user chose counts.
        whenever { paykitWalletService.peers() }.thenAnswer { throw TestAppError("offline") }
        assertTrue(sut.addContact(failed.publicKey, existingProfile = failed).isFailure)
        verify(paykitLegacyImport, times(2)).remember(any(), any())
    }

    @Test
    fun `a failed save is unconfirmed unless it surely never was made, and is no contact of 3_2 then`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val kept = mock<WalletFailure> {
            on { code() } doReturn "transport_no_answer"
            on { keptBatch() } doReturn ByteArray(1)
        }
        val plain = mock<WalletFailure> { on { code() } doReturn "transport_no_answer" }
        whenever { paykitWalletService.peers() }.thenReturn(PaykitPeers(emptySet(), emptySet()))
        suspend fun saveEndsWith(error: Throwable): Throwable? {
            whenever(paykitWalletService.keepContacts(any(), any())).thenAnswer {
                it.getArgument<(Set<String>, Set<String>) -> Unit>(1)(setOf(VALID_CONTACT_KEY_A), emptySet())
                throw error
            }
            return sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).exceptionOrNull()
        }

        val unclear = listOf(
            WalletException.OutcomeUnknown(plain),
            WalletException.RetryLater(kept),
            WalletException.Storage(StorageException.Full()),
            WalletException.Recovery(plain),
            PaykitWalletClosedError(),
            TestAppError("unknown"),
        )
        for (error in unclear) {
            val cause = assertIs<PubkyContactError.Unconfirmed>(saveEndsWith(error), "$error").cause
            assertEquals(error::class, cause?.let { it::class })
        }
        verify(paykitLegacyImport, never()).remember(any(), any())

        val sure = listOf(
            WalletException.NotSent(plain),
            WalletException.RetryLater(plain),
            WalletException.NeedsUser(plain),
            WalletException.Permanent(plain),
            // These two surely changed nothing, whatever they carry.
            WalletException.NotSent(kept),
            WalletException.Permanent(kept),
        )
        sure.forEach { assertEquals(it, saveEndsWith(it)) }
        verify(paykitLegacyImport, times(sure.size)).remember(VALID_SELF_KEY, setOf(VALID_CONTACT_KEY_A))
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `a save that failed before anything was sent is a failed one, however unclear that failure is`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val kept = mock<WalletFailure> { on { keptBatch() } doReturn ByteArray(1) }
        whenever { paykitWalletService.peers() }.thenReturn(PaykitPeers(emptySet(), emptySet()))
        val errors = listOf(
            WalletException.OutcomeUnknown(mock<WalletFailure>()),
            WalletException.RetryLater(kept),
            PaykitWalletClosedError(),
        )
        for (error in errors) {
            whenever(paykitWalletService.keepContacts(any(), any())).thenAnswer { throw error }

            val failure = sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).exceptionOrNull()
            assertEquals(error::class, failure?.let { it::class })
        }
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `an import with one unclear save leaves whom it never began to save as they were on 3_2`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val (alice, bob) = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).map(PubkyProfile::placeholder)
        val unclear = WalletException.OutcomeUnknown(mock<WalletFailure>())
        whenever { paykitWalletService.peers() }.thenReturn(PaykitPeers(emptySet(), emptySet()))
        whenever(paykitWalletService.keepContacts(any(), any())).thenAnswer {
            it.getArgument<(Set<String>, Set<String>) -> Unit>(1)(setOf(alice.publicKey), emptySet())
            throw unclear
        }

        assertEquals(unclear, sut.importContacts(listOf(alice, bob)).exceptionOrNull())

        verify(paykitLegacyImport).remember(VALID_SELF_KEY, setOf(bob.publicKey))
    }

    @Test
    fun `an import that fails for one no longer knows as deleted whom it saved`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val (alice, bob) = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).map(PubkyProfile::placeholder)
        val both = setOf(alice.publicKey, bob.publicKey)
        pubkyStore.update { it.copy(deletedContacts = mapOf(VALID_SELF_KEY to both)) }
        whenever { paykitWalletService.peers() }.thenReturn(PaykitPeers(setOf(alice.publicKey), emptySet()))
        whenever(paykitWalletService.keepContacts(any(), any())).thenAnswer {
            val onSaving = it.getArgument<(Set<String>, Set<String>) -> Unit>(1)
            onSaving(both, emptySet())
            onSaving(emptySet(), setOf(alice.publicKey))
            throw TestAppError("refused")
        }

        assertEquals("refused", sut.importContacts(listOf(alice, bob)).exceptionOrNull()?.message)

        assertEquals(setOf(bob.publicKey), store().deletedContacts[VALID_SELF_KEY])
    }

    @Test
    fun `addContact retries a failed contact resolution once`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            { throw TestAppError("Network error") },
            { createPubkyProfile(name = "Alice") },
        )

        assertTrue(sut.addContact(VALID_CONTACT_KEY_A).isSuccess)

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)

        // The second try's empty answer is final.
        stubProfileReads(VALID_CONTACT_KEY_B, { throw TestAppError("Network error") }, { null })

        assertTrue(sut.addContact(VALID_CONTACT_KEY_B).isSuccess)

        assertEquals(
            setOf("Alice", placeholderName(VALID_CONTACT_KEY_B)),
            sut.contacts.value.map { it.name }.toSet(),
        )
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)
    }

    @Test
    fun `addContact reads a contact without a profile once and saves the placeholder`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        clearInvocations(pubkyService)
        val startedAt = testScheduler.currentTime

        assertTrue(sut.addContact(VALID_CONTACT_KEY_A).isSuccess)

        assertEquals(listOf(PubkyProfile.placeholder(VALID_CONTACT_KEY_A)), sut.contacts.value)
        verify(paykitWalletService).keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any())
        assertEquals(startedAt, testScheduler.currentTime)
        verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
        verify(pubkyService, times(1)).fetchBitkitProfileCopy(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `a contact saved offline or before the wallet opens fails and is not listed`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")

        for (error in listOf(TestAppError("offline"), PaykitWalletClosedError())) {
            whenever(paykitWalletService.keepContacts(any(), any())).thenAnswer { throw error }

            assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isFailure)
            assertTrue(sut.contacts.value.isEmpty())
        }
    }

    @Test
    fun `addContact should fail when adding current pubky`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        val result = sut.addContact(VALID_SELF_KEY)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is PubkyContactError.CannotAddSelf)
        verify(paykitWalletService, never()).keepContacts(any(), any())
    }

    @Test
    fun `removeContact deletes the contact from the Paykit wallet and drops its edit`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())
        assertTrue(
            sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend")).isSuccess,
        )

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)

        verify(paykitWalletService).deleteContact(eq(VALID_CONTACT_KEY_A), any())
        assertTrue(sut.contacts.value.isEmpty())
        assertEquals(emptyMap(), store.data.contactEdits)
    }

    @Test
    fun `a contact seen with an app is forgotten with it, and all of them with the profile`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val contacts = setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        store.data = store.data.copy(contactsWithApp = mapOf(VALID_SELF_KEY to contacts))

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)

        assertEquals(mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_B)), store.data.contactsWithApp)

        // Also when the deletion fails later on, which leaves the identity signed in.
        whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { throw TestAppError("offline") }
        assertTrue(sut.deleteProfile().isFailure)

        assertEquals(emptyMap(), store.data.contactsWithApp)
    }

    @Test
    fun `a contact is known as deleted before the wallet removes it, and no longer once that fails`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        fun deleted() = store().deletedContacts[VALID_SELF_KEY].orEmpty()
        var noted = emptySet<String>()
        val refused = refusal()
        whenever(paykitWalletService.deleteContact(eq(VALID_CONTACT_KEY_A), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            noted = deleted()
            throw refused
        }

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isFailure)
        assertEquals(setOf(VALID_CONTACT_KEY_A), noted)
        assertEquals(emptySet(), deleted())
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })

        // One gone from the wallet all the same stays deleted, and so does one another device deleted before.
        stubContacts()
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isFailure)
        assertEquals(setOf(VALID_CONTACT_KEY_A), deleted())
        stubContacts(VALID_CONTACT_KEY_A)
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isFailure)
        assertEquals(setOf(VALID_CONTACT_KEY_A), deleted())
    }

    @Test
    fun `a contact a subscription keeps is no longer noted as deleted at once, without asking the wallet`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        sut.loadContacts()
        // Another device deleted this one before.
        pubkyStore.update { it.copy(deletedContacts = mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_B))) }
        whenever(paykitWalletService.deleteContact(any(), any()))
            .thenAnswer { throw PubkyContactError.ActiveSubscription() }
        val answers = mapOf<String, suspend () -> List<String>>(
            "fails" to { throw TestAppError("offline") },
            "never answers" to { awaitCancellation() },
        )
        var answer = answers.values.first()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer { answer() }

        for ((name, answered) in answers) {
            answer = answered
            clearInvocations(paykitWalletService)
            for (contact in listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)) {
                val error = sut.removeContact(contact).exceptionOrNull()
                assertIs<PubkyContactError.ActiveSubscription>(error, name)
            }
            assertEquals(setOf(VALID_CONTACT_KEY_B), store().deletedContacts[VALID_SELF_KEY], name)
            verify(paykitWalletService, never()).contacts()
        }
    }

    @Test
    fun `a removal without an answer leaves the contact known as deleted, though the wallet still has it`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        sut.loadContacts()
        fun deleted() = store().deletedContacts[VALID_SELF_KEY].orEmpty()
        val plain = mock<WalletFailure> { on { code() } doReturn "transport" }
        val kept = mock<WalletFailure> {
            on { code() } doReturn "transport_no_answer"
            on { keptBatch() } doReturn ByteArray(1)
        }
        var error: Throwable = WalletException.NotSent(plain)
        whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            throw error
        }
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
            throw error
        }

        // Paykit sent and kept nothing.
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isFailure)
        assertEquals(emptySet(), deleted())

        // Paykit sends it again later, so the backup has to hold it too.
        error = WalletException.OutcomeUnknown(kept)
        val backupVersion = sut.backupStateVersion.value
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isFailure)
        assertEquals(setOf(VALID_CONTACT_KEY_A), deleted())
        assertTrue(sut.backupStateVersion.value > backupVersion)
        assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey }.toSet())
        error = WalletException.Recovery(kept)
        assertTrue(sut.deleteProfile().isFailure)
        assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), deleted())

        // Another try takes none off the list. The backup can come from a phone that saved them again meanwhile.
        for (refusal in listOf(WalletException.NotSent(plain), WalletException.OutcomeUnknown(kept))) {
            error = refusal
            val notedVersion = sut.backupStateVersion.value
            assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isFailure)
            assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), deleted())
            assertEquals(notedVersion + 1, sut.backupStateVersion.value)
        }
    }

    @Test
    fun `a contact deleted twice at once stays known as deleted when only the first deletion fails`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val answer = CompletableDeferred<Unit>()
        var removals = 0
        val refused = refusal()
        whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            if (++removals > 1) return@doSuspendableAnswer
            answer.await()
            throw refused
        }

        val first = async { sut.removeContact(VALID_CONTACT_KEY_A) }
        runCurrent()
        val second = async { sut.removeContact(VALID_CONTACT_KEY_A) }
        runCurrent()
        assertEquals(1, removals)
        answer.complete(Unit)

        assertTrue(first.await().isFailure)
        assertTrue(second.await().isSuccess)
        assertEquals(setOf(VALID_CONTACT_KEY_A), store().deletedContacts[VALID_SELF_KEY])
    }

    @Test
    fun `a deletion is under way from before it is noted until it ended, also when it failed`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val steps = mutableListOf<Pair<String, Set<String>>>()
        fun step(name: String) {
            steps += name to store().deletedContacts[VALID_SELF_KEY].orEmpty()
        }
        doAnswer { step("begins") }.whenever(paykitWalletService).onDeletionBegins(listOf(VALID_CONTACT_KEY_A))
        doAnswer { step("ended") }.whenever(paykitWalletService).onDeletionEnded(listOf(VALID_CONTACT_KEY_A))
        val refused = refusal()
        var error: Throwable? = refused
        whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer { call ->
            step("reads")
            call.removes(VALID_CONTACT_KEY_A)
            step("removes")
            error?.let { throw it }
        }
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            step("removes all")
            throw refused
        }

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isFailure)
        assertTrue(sut.deleteProfile().isFailure)
        error = null
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)

        val none = emptySet<String>()
        val noted = setOf(VALID_CONTACT_KEY_A)
        assertEquals(
            listOf(
                "begins" to none,
                "reads" to none,
                "removes" to noted,
                "ended" to none,
                // Whom the list shows, and then whom the wallet has.
                "begins" to none,
                "begins" to none,
                "removes all" to noted,
                "ended" to none,
                "ended" to none,
                "begins" to none,
                "reads" to none,
                "removes" to noted,
                "ended" to noted,
            ),
            steps,
        )
    }

    @Test
    fun `a contact is being deleted while the wallet service says so, however its key is written`() = test {
        whenever(paykitWalletService.isLeaving(any())).thenReturn(false)
        whenever(paykitWalletService.isLeaving(VALID_CONTACT_KEY_A)).thenReturn(true)

        assertTrue(sut.isDeletingContact(VALID_CONTACT_KEY_A))
        assertTrue(sut.isDeletingContact(VALID_CONTACT_KEY_A.removePrefix("pubky")))
        assertFalse(sut.isDeletingContact(VALID_CONTACT_KEY_B))
        assertFalse(sut.isDeletingContact("no key"))
    }

    @Test
    fun `a deletion is under way while an import has it wait, until it ends without its turn`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val underWay = mutableListOf<String>()
        doAnswer {
            underWay += it.getArgument<List<String>>(0)
            Unit
        }.whenever(paykitWalletService).onDeletionBegins(any())
        doAnswer { it.getArgument<List<String>>(0).forEach { contact -> underWay -= contact } }
            .whenever(paykitWalletService).onDeletionEnded(any())
        val finishSave = CompletableDeferred<Unit>()
        whenever(paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_B)), any()))
            .doSuspendableAnswer { finishSave.await() }
        val import = async { sut.importContacts(listOf(PubkyProfile.placeholder(VALID_CONTACT_KEY_B))) }
        runCurrent()

        val deletions = mapOf<String, suspend () -> Result<Unit>>(
            "a contact" to { sut.removeContact(VALID_CONTACT_KEY_A) },
            "the profile" to { sut.deleteProfile().map { Unit } },
        )
        for ((name, delete) in deletions) {
            val deletion = launch { delete() }
            runCurrent()
            assertEquals(listOf(VALID_CONTACT_KEY_A), underWay, name)
            deletion.cancelAndJoin()
            assertEquals(emptyList(), underWay, "$name, cancelled")
        }

        val deletion = async { sut.removeContact(VALID_CONTACT_KEY_A) }
        runCurrent()
        assertEquals(listOf(VALID_CONTACT_KEY_A), underWay)
        sut.wipeLocalState()
        finishSave.complete(Unit)
        assertEquals(PubkyContactError.SignInChanged, deletion.await().exceptionOrNull())
        assertEquals(emptyList(), underWay, "The sign-in ended")

        assertTrue(import.await().isFailure)
        verify(paykitWalletService, never()).deleteContact(any(), any())
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())
    }

    @Test
    fun `a deletion that waits for a silent save is under way until it ends, not only while its screen waits`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val finishSave = CompletableDeferred<Unit>()
        whenever(paykitWalletService.keepContacts(any(), any())).doSuspendableAnswer { finishSave.await() }
        val bob = PubkyProfile.placeholder(VALID_CONTACT_KEY_B)
        backgroundScope.launch { sut.addContact(VALID_CONTACT_KEY_B, existingProfile = bob) }
        val deletion = backgroundScope.async { sut.removeContact(VALID_CONTACT_KEY_A) }
        advanceTimeBy(10.seconds)
        assertTrue(deletion.isCompleted)
        assertIs<PubkyContactError.Unconfirmed>(deletion.await().exceptionOrNull())

        val contact = listOf(VALID_CONTACT_KEY_A)
        verify(paykitWalletService).onDeletionBegins(contact)
        verify(paykitWalletService, never()).onDeletionEnded(any())
        verify(paykitWalletService, never()).deleteContact(any(), any())
        finishSave.complete(Unit)
        runCurrent()
        val calls = inOrder(paykitWalletService)
        calls.verify(paykitWalletService).deleteContact(eq(VALID_CONTACT_KEY_A), any())
        calls.verify(paykitWalletService).onDeletionEnded(contact)
    }

    @Test
    fun `a contact of a Ring identity is known as deleted before its wallet removes it`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        openWallet()
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        assertFalse(sut.keepsRingContacts())
        var noted = emptySet<String>()
        whenever(paykitWalletService.deleteContact(eq(VALID_CONTACT_KEY_A), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            noted = store().deletedContacts[VALID_SELF_KEY].orEmpty()
        }

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)

        assertEquals(setOf(VALID_CONTACT_KEY_A), noted)
    }

    @Test
    fun `no contact is deleted while that can't be noted`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        whenever(pubkyStore.update(any())).thenAnswer { throw TestAppError("full") }
        var isRemoved = false
        whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            isRemoved = true
        }
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            isRemoved = true
        }

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isFailure)
        assertTrue(sut.deleteProfile().isFailure)

        assertFalse(isRemoved)
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `a contact added again is known as deleted until the wallet kept it`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        fun deleted() = store().deletedContacts[VALID_SELF_KEY].orEmpty()
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)
        var isOnline = false
        val noted = mutableListOf<Set<String>>()
        whenever(paykitWalletService.keepContacts(any(), any())).thenAnswer {
            noted += deleted()
            if (!isOnline) throw TestAppError("offline")
        }

        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isFailure)
        assertEquals(setOf(VALID_CONTACT_KEY_A), deleted())

        isOnline = true
        val backupVersion = sut.backupStateVersion.value
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        assertEquals(emptySet(), deleted())
        assertEquals(List(2) { setOf(VALID_CONTACT_KEY_A) }, noted)
        assertTrue(sut.backupStateVersion.value > backupVersion)
    }

    @Test
    fun `a contact removed and saved again is told from the one before`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val first = assertNotNull(sut.contactSave(VALID_CONTACT_KEY_A))
        assertTrue(sut.addContact(VALID_CONTACT_KEY_B, existingProfile = alice).isSuccess)
        assertEquals(first, sut.contactSave(VALID_CONTACT_KEY_A))

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)
        assertNull(sut.contactSave(VALID_CONTACT_KEY_A))
        assertTrue(sut.importContacts(listOf(alice)).isSuccess)
        val second = assertNotNull(sut.contactSave(VALID_CONTACT_KEY_A))
        assertNotEquals(first, second)

        assertTrue(sut.signOut().isSuccess)
        assertNull(sut.contactSave(VALID_CONTACT_KEY_A))
    }

    @Test
    fun `addContact finishes its save after its caller is cancelled`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val saveStarted = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Unit>()
        whenever(paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any())).doSuspendableAnswer {
            saveStarted.complete(Unit)
            finishSave.await()
        }
        val caller = launch { sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice) }
        saveStarted.await()

        caller.cancel()
        finishSave.complete(Unit)
        caller.join()

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `removeContact finishes its cleanup after its caller is cancelled`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())
        assertTrue(
            sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend")).isSuccess,
        )
        val deleteStarted = CompletableDeferred<Unit>()
        val finishDelete = CompletableDeferred<Unit>()
        whenever(paykitWalletService.deleteContact(eq(VALID_CONTACT_KEY_A), any())).doSuspendableAnswer {
            deleteStarted.complete(Unit)
            finishDelete.await()
        }
        val caller = launch { sut.removeContact(VALID_CONTACT_KEY_A) }
        deleteStarted.await()

        caller.cancel()
        finishDelete.complete(Unit)
        caller.join()

        assertTrue(sut.contacts.value.isEmpty())
        assertEquals(emptyMap(), store.data.contactEdits)
    }

    @Test
    fun `a deletion a silent server holds up goes on once its caller stopped waiting`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        fun deleted() = store().deletedContacts[VALID_SELF_KEY].orEmpty()
        fun shown() = sut.contacts.value.map { it.publicKey }
        for (failure in listOf(null, refusal())) {
            pubkyStore.update { it.copy(deletedContacts = emptyMap()) }
            stubContacts(VALID_CONTACT_KEY_A)
            sut.loadContacts()
            val answer = CompletableDeferred<Unit>()
            whenever(paykitWalletService.deleteContact(eq(VALID_CONTACT_KEY_A), any())).doSuspendableAnswer {
                it.removes(VALID_CONTACT_KEY_A)
                answer.await()
                failure?.let { error -> throw error }
            }

            val deletion = backgroundScope.async { sut.removeContact(VALID_CONTACT_KEY_A) }
            advanceTimeBy(8.9.seconds)
            assertFalse(deletion.isCompleted)
            advanceTimeBy(0.2.seconds)

            assertTrue(deletion.isCompleted, "$failure")
            assertIs<PubkyContactError.Unconfirmed>(deletion.await().exceptionOrNull())
            assertEquals(listOf(VALID_CONTACT_KEY_A), shown())
            assertEquals(setOf(VALID_CONTACT_KEY_A), deleted())

            answer.complete(Unit)
            runCurrent()

            assertEquals(if (failure == null) emptyList() else listOf(VALID_CONTACT_KEY_A), shown())
            assertEquals(if (failure == null) setOf(VALID_CONTACT_KEY_A) else emptySet(), deleted())
        }
    }

    @Test
    fun `a save a silent server holds up goes on once its caller stopped waiting`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val answer = CompletableDeferred<Unit>()
        whenever(paykitWalletService.keepContacts(any(), any())).doSuspendableAnswer { answer.await() }
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")

        val save = backgroundScope.async { sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice) }
        advanceTimeBy(8.9.seconds)
        assertFalse(save.isCompleted)
        advanceTimeBy(0.2.seconds)

        assertTrue(save.isCompleted)
        assertIs<PubkyContactError.Unconfirmed>(save.await().exceptionOrNull())
        assertEquals(emptyList(), sut.contacts.value)

        answer.complete(Unit)
        runCurrent()

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `an edit behind a deletion a silent server holds up is kept, also once its screen is left`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        sut.loadContacts()
        val signIn = checkNotNull(sut.currentSignIn())
        val answer = CompletableDeferred<Unit>()
        whenever(paykitWalletService.deleteContact(eq(VALID_CONTACT_KEY_A), any()))
            .doSuspendableAnswer { answer.await() }
        backgroundScope.launch { sut.removeContact(VALID_CONTACT_KEY_A) }
        advanceTimeBy(10.seconds)

        val screen = CoroutineScope(testDispatcher + Job())
        val edit = screen.async {
            sut.updateContact(signIn, VALID_CONTACT_KEY_B, "Bob", "", null, emptyList(), listOf("Friend"))
        }
        advanceTimeBy(8.9.seconds)
        assertFalse(edit.isCompleted)
        advanceTimeBy(0.2.seconds)
        val isOver = edit.isCompleted
        val result = if (isOver) edit.await() else null
        screen.cancel()

        assertTrue(isOver)
        assertIs<PubkyContactError.Unconfirmed>(result?.exceptionOrNull())
        assertEquals(emptyMap(), store().contactEdits)

        answer.complete(Unit)
        runCurrent()

        assertEquals(listOf("Bob" to listOf("Friend")), sut.contacts.value.map { it.name to it.tags })
        assertEquals(mapOf(VALID_CONTACT_KEY_B to "Bob"), store().editedNames(VALID_SELF_KEY))
    }

    @Test
    fun `a failed deletion is unconfirmed unless the contact surely stays`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val kept = mock<WalletFailure> {
            on { code() } doReturn "transport_no_answer"
            on { keptBatch() } doReturn ByteArray(1)
        }
        val unanswered = WalletException.OutcomeUnknown(kept)
        val refused = refusal()
        val sent = setOf(VALID_CONTACT_KEY_A)
        suspend fun delete(begun: Set<String>, cause: Throwable): Pair<Throwable?, Set<String>> {
            pubkyStore.update { it.copy(deletedContacts = emptyMap()) }
            clearInvocations(paykitWalletService)
            whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer {
                it.removes(*begun.toTypedArray())
                throw cause
            }
            val error = sut.removeContact(VALID_CONTACT_KEY_A).exceptionOrNull()
            return error to store().deletedContacts[VALID_SELF_KEY].orEmpty()
        }

        val (error, deleted) = delete(sent, unanswered)
        assertEquals(unanswered, assertIs<PubkyContactError.Unconfirmed>(error).cause)
        assertEquals(sent, deleted)
        val unclear = listOf(
            WalletException.Storage(StorageException.Full()),
            WalletException.Recovery(kept),
            PaykitWalletClosedError(),
            TestAppError("unknown"),
        )
        for (cause in unclear) {
            val (failure, noted) = delete(sent, cause)
            assertEquals(cause::class, assertIs<PubkyContactError.Unconfirmed>(failure).cause?.let { it::class })
            assertEquals(sent, noted, "$cause")
        }

        // The wallet closed right before it was asked, so it still has the contact and can't be asked any more.
        val (closed, noted) = delete(sent, PaykitWalletClosedError(staying = sent))
        assertIs<PaykitWalletClosedError>(closed)
        assertEquals(emptySet(), noted)
        assertEquals(sent.toList(), sut.contacts.value.map { it.publicKey })
        verify(paykitWalletService, never()).contacts()

        // Nothing of the removal went out, so nobody has to ask the wallet.
        assertEquals(unanswered to emptySet(), delete(emptySet(), unanswered))
        verify(paykitWalletService, never()).contacts()
        assertEquals(refused to emptySet(), delete(sent, refused))
    }

    @Test
    fun `a contact is known as deleted right before the removal goes out, also when the app ends then`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val read = CompletableDeferred<Unit>()
        whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer {
            read.await()
            it.removes(VALID_CONTACT_KEY_A)
            awaitCancellation()
        }
        val backupVersion = sut.backupStateVersion.value
        backgroundScope.launch { sut.removeContact(VALID_CONTACT_KEY_A) }
        runCurrent()
        assertEquals(emptyMap(), store().deletedContacts)
        assertEquals(backupVersion, sut.backupStateVersion.value)

        read.complete(Unit)
        runCurrent()

        assertEquals(mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_A)), store().deletedContacts)
        assertEquals(backupVersion + 1, sut.backupStateVersion.value)
    }

    @Test
    fun `a deletion that fails before the removal keeps what another phone noted meanwhile`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val merged = mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_A))
        val refused = refusal()
        val deletions = mapOf<String, suspend () -> Result<Unit>>(
            "a contact" to { sut.removeContact(VALID_CONTACT_KEY_A) },
            "the profile" to { sut.deleteProfile().map { Unit } },
        )
        val fail: suspend (Any) -> Unit = {
            pubkyStore.update { it.copy(deletedContacts = merged) }
            throw refused
        }
        whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer { fail(it) }
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer { fail(it) }

        for ((name, delete) in deletions) {
            pubkyStore.update { it.copy(deletedContacts = emptyMap()) }

            assertEquals(refused, delete().exceptionOrNull(), name)

            assertEquals(merged, store().deletedContacts, name)
        }
    }

    @Test
    fun `a failed deletion tells the wallet's error also when the contact stays noted as deleted`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val refused = refusal()
        whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            whenever(pubkyStore.update(any())).thenAnswer { throw TestAppError("full") }
            throw refused
        }

        assertEquals(refused, sut.removeContact(VALID_CONTACT_KEY_A).exceptionOrNull())

        assertEquals(setOf(VALID_CONTACT_KEY_A), store().deletedContacts[VALID_SELF_KEY])
    }

    @Test
    fun `a contact's change leaves the caller's thread at once`() = test {
        sut = createSut(ioDispatcher = StandardTestDispatcher(testDispatcher.scheduler))
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { sut.removeContact(VALID_CONTACT_KEY_A) }
        verify(paykitWalletService, never()).onDeletionBegins(any())
        runCurrent()

        verify(paykitWalletService).onDeletionBegins(listOf(VALID_CONTACT_KEY_A))
    }

    @Test
    fun `a save writes to no wallet once its sign-in ended right before`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever { paykitLegacyImport.forget(any(), any()) }.doSuspendableAnswer { switchToContactB() }
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")

        val result = sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice)

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        verify(paykitWalletService, never()).keepContacts(any(), any())
    }

    @Test
    fun `a deletion asks no wallet once its sign-in ended right before`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        openWallet()
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        closeWallet()
        val canOpen = CompletableDeferred<Boolean>()
        var isHeld = true
        whenever(paykitWalletService.canOpen()).doSuspendableAnswer { if (isHeld) canOpen.await() else true }
        val deletion = backgroundScope.async { sut.removeContact(VALID_CONTACT_KEY_A) }
        runCurrent()
        verify(paykitWalletService).onDeletionBegins(listOf(VALID_CONTACT_KEY_A))

        isHeld = false
        switchToContactB()
        canOpen.complete(true)
        runCurrent()

        assertTrue(deletion.isCompleted)
        assertEquals(PubkyContactError.SignInChanged, deletion.await().exceptionOrNull())
        verify(paykitWalletService, never()).deleteContact(any(), any())
    }

    @Test
    fun `an edit that writes nothing once its sign-in ended asks for no backup`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())
        store.gateNextUpdate = true
        val edit = backgroundScope.async {
            sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alicia", "", null, emptyList(), emptyList())
        }
        runCurrent()
        assertTrue(store.gatedUpdateStarted.isCompleted)
        switchToContactB()
        val backupVersion = sut.backupStateVersion.value

        store.releaseGatedUpdate.complete(Unit)
        runCurrent()

        assertTrue(edit.isCompleted)
        assertEquals(emptyMap(), store.data.contactEdits)
        assertEquals(backupVersion, sut.backupStateVersion.value)
    }

    @Test
    fun `a contact's change goes on beside a sign-out, and its end leaves the next identity alone`() = test {
        assertLateChangesLeaveTheNextIdentityAlone { assertTrue(sut.signOut().isSuccess) }
    }

    @Test
    fun `a contact's change goes on beside a wipe, and its end leaves the next wallet alone`() = test {
        assertLateChangesLeaveTheNextIdentityAlone { sut.wipeLocalState() }
    }

    @Test
    fun `the end of a contact's change isn't told once the sign-in ended before its screen went on`() = test {
        val changes = mapOf<String, suspend () -> Result<Unit>>(
            "a deletion" to { sut.removeContact(VALID_CONTACT_KEY_A) },
            "a save" to { sut.addContact(NEW_RING_CONTACT_KEY, PubkyProfile.placeholder(NEW_RING_CONTACT_KEY)) },
        )
        for ((name, change) in changes) {
            for (failure in listOf(null, TestAppError("refused"))) {
                val case = "$name, $failure"
                val answer = CompletableDeferred<Unit>()
                val held: suspend (Any) -> Unit = {
                    answer.await()
                    failure?.let { throw it }
                }
                whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer { held(it) }
                whenever(paykitWalletService.keepContacts(any(), any())).doSuspendableAnswer { held(it) }
                authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = listOf(VALID_CONTACT_KEY_A))
                sut.loadContacts()
                var result: Result<Unit>? = null
                backgroundScope.launch(StandardTestDispatcher(testScheduler)) { result = change() }
                runCurrent()

                answer.complete(Unit)
                switchToContactB()
                assertNull(result, "$case, before its screen goes on")
                runCurrent()

                assertEquals(PubkyContactError.SignInChanged, checkNotNull(result).exceptionOrNull(), case)
                assertTrue(sut.signOut().isSuccess)
            }
        }
    }

    /** The changes of a contact end after [endSignIn] and the next sign-in, whose identity has the same contact. */
    private suspend fun TestScope.assertLateChangesLeaveTheNextIdentityAlone(endSignIn: suspend () -> Unit) {
        val store = stubRingStore()
        val changes = mapOf<String, suspend () -> Result<Unit>>(
            "a deletion" to { sut.removeContact(VALID_CONTACT_KEY_A) },
            "a save" to { sut.addContact(NEW_RING_CONTACT_KEY, PubkyProfile.placeholder(NEW_RING_CONTACT_KEY)) },
        )
        val cases = changes.flatMap { (name, change) ->
            listOf(null, TestAppError("refused")).map { Triple("$name, $it", change, it) }
        }
        for ((case, change, failure) in cases) {
            val answer = CompletableDeferred<Unit>()
            val held: suspend (Any) -> Unit = {
                answer.await()
                failure?.let { throw it }
            }
            whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer { held(it) }
            whenever(paykitWalletService.keepContacts(any(), any())).doSuspendableAnswer { held(it) }
            whenever(paykitWalletService.peers()).thenReturn(PaykitPeers(emptySet(), emptySet()))
            authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = listOf(VALID_CONTACT_KEY_A))
            sut.loadContacts()
            fun kept() = store().let { Triple(it.deletedContacts, it.contactEdits, it.ringContacts) }
            val keptBefore = kept()
            val waiting = backgroundScope.async { change() }
            advanceTimeBy(1.seconds)

            val end = backgroundScope.async { endSignIn() }
            runCurrent()
            assertTrue(end.isCompleted, "$case holds it up")
            end.await()
            authenticateForTesting(
                publicKey = VALID_CONTACT_KEY_B,
                secret = "next_secret",
                contacts = listOf(VALID_CONTACT_KEY_A),
            )
            sut.loadContacts()
            advanceTimeBy(10.seconds)
            assertTrue(waiting.isCompleted, case)
            assertEquals(PubkyContactError.SignInChanged, waiting.await().exceptionOrNull(), case)
            val before = Triple(store(), sut.contacts.value, sut.backupStateVersion.value)
            clearInvocations(paykitLegacyImport)

            answer.complete(Unit)
            advanceTimeBy(1.seconds)

            assertEquals(before, Triple(store(), sut.contacts.value, sut.backupStateVersion.value), case)
            assertEquals(keptBefore, kept(), case)
            assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey }, case)
            verify(paykitLegacyImport, never()).remember(any(), any())
            assertTrue(sut.signOut().isSuccess)
        }
    }

    @Test
    fun `an edit of a contact removed meanwhile fails and writes nothing back`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)

        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertEquals(PubkyContactError.NotSaved, result.exceptionOrNull())
        assertEquals(emptyMap(), store.data.contactEdits)
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `an edit that starts while a removal writes waits for it and writes nothing back`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())
        store.gateNextUpdate = true
        val removal = async { sut.removeContact(VALID_CONTACT_KEY_A) }
        store.gatedUpdateStarted.await()

        val edit = async {
            sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))
        }
        runCurrent()
        assertFalse(edit.isCompleted)
        store.releaseGatedUpdate.complete(Unit)

        assertTrue(removal.await().isSuccess)
        assertEquals(PubkyContactError.NotSaved, edit.await().exceptionOrNull())
        assertEquals(emptyMap(), store.data.contactEdits)
    }

    @Test
    fun `an edit that starts while a profile deletion deletes the contacts waits and writes nothing back`() =
        test {
            val store = stubGatedPubkyStore()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
            assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
            val signIn = checkNotNull(sut.currentSignIn())
            val walletDeleting = CompletableDeferred<Unit>()
            val finishWalletDelete = CompletableDeferred<Unit>()
            whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
                walletDeleting.complete(Unit)
                finishWalletDelete.await()
            }
            val deletion = async { sut.deleteProfile() }
            walletDeleting.await()

            val edit = async {
                sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))
            }
            runCurrent()
            assertFalse(edit.isCompleted)
            finishWalletDelete.complete(Unit)
            deletion.await()

            assertTrue(edit.await().isFailure)
            assertEquals(emptyMap(), store.data.contactEdits)
        }

    @Test
    fun `contacts are available at once from an open wallet`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()

        assertTrue(sut.awaitContactsAvailable())
        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `contacts start a closed wallet and wait while the start runs`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val start = Job()
        walletStart = { start }
        val wait = async { sut.awaitContactsAvailable() }
        runCurrent()
        assertFalse(wait.isCompleted)

        openWallet()
        start.complete()

        assertTrue(wait.await())
        verify(paykitWalletService).launchStart()
    }

    @Test
    fun `contacts wait on a wallet start of their own, never on one under way that may be of an ended sign-in`() =
        test {
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            // The start under way never ends while the caller waits.
            val underWay = Job()
            walletStart = { underWay }
            val earlier = async { sut.awaitContactsAvailable() }
            runCurrent()
            assertFalse(earlier.isCompleted)
            walletStart = {
                openWallet()
                Job().apply { complete() }
            }

            assertTrue(sut.awaitContactsAvailable())
            verify(paykitWalletService, times(2)).launchStart()
            underWay.complete()
            assertTrue(earlier.await())
        }

    @Test
    fun `contacts wait until the wallet may be open, then start it once`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val inUse = CompletableDeferred<Boolean>()
        whenever(paykitWalletService.awaitInUseUnlessLeft(0)).doSuspendableAnswer { inUse.await() }
        walletStart = {
            openWallet()
            Job().apply { complete() }
        }
        val wait = async { sut.awaitContactsAvailable(waitsForUseSince = 0) }
        runCurrent()
        assertFalse(wait.isCompleted)
        verify(paykitWalletService, never()).launchStart()

        inUse.complete(true)

        assertTrue(wait.await())
        verify(paykitWalletService).launchStart()
    }

    @Test
    fun `contacts wait no further once a start of a wallet in use fails`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        val wait = async { sut.awaitContactsAvailable(waitsForUseSince = 0) }
        runCurrent()

        assertTrue(wait.isCompleted)
        assertFalse(wait.await())
        verify(paykitWalletService).launchStart()
    }

    @Test
    fun `contacts start nothing once the app was left before the wallet was in use`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.awaitInUseUnlessLeft(0)).thenReturn(false)

        assertFalse(sut.awaitContactsAvailable(waitsForUseSince = 0))

        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `contacts stop waiting for the wallet to be in use once the sign-in ends`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.awaitInUseUnlessLeft(0)).doSuspendableAnswer { awaitCancellation() }
        val wait = async { sut.awaitContactsAvailable(waitsForUseSince = 0) }
        runCurrent()
        assertFalse(wait.isCompleted)

        sut.wipeLocalState()

        assertFalse(wait.await())
        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `contacts stop waiting for the wallet to be in use once another sign-in starts`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.awaitInUseUnlessLeft(0)).doSuspendableAnswer { awaitCancellation() }
        val wait = async { sut.awaitContactsAvailable(waitsForUseSince = 0) }
        runCurrent()

        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A)

        assertFalse(wait.await())
    }

    @Test
    fun `contacts allow the start no signer restore and wait no longer once it ends without opening`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        assertFalse(sut.awaitContactsAvailable())

        verify(paykitWalletService).launchStart()
        verify(paykitWalletService, never()).allowSignerRestore()
    }

    @Test
    fun `the contacts bitkit keeps for a Ring identity start no wallet and allow no signer restore`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()

        assertFalse(sut.awaitContactsAvailable())

        verify(paykitWalletService, never()).allowSignerRestore()
        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `only a Ring identity's wallet is pending, until it first opened`() = test {
        val pending = mutableListOf<Boolean>()
        backgroundScope.launch { sut.isRingWalletPending().collect { pending.add(it) } }
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        advanceUntilIdle()
        assertEquals(listOf(false), pending)

        stubAdoptedRingSource()
        walletOpenToken.value = 1L
        advanceUntilIdle()
        assertEquals(listOf(false), pending)

        walletOpenToken.value = 0L
        advanceUntilIdle()
        assertEquals(listOf(false, true), pending)

        whenever(paykitWalletService.canOpen()).thenReturn(true)
        walletOpenToken.value = 2L
        walletOpenToken.value = 0L
        advanceUntilIdle()
        assertEquals(listOf(false, true, false), pending)
    }

    @Test
    fun `a return from Ring during a wallet wipe changes nothing`() = test {
        val link = "bitkit://paykit-ring/success?nonce=nonce"
        val finishWipe = CompletableDeferred<Unit>()
        val wipe = async { sut.withWalletWipeAdmission { finishWipe.await() } }
        runCurrent()

        sut.onRingReturn(link)
        verify(ringSignIn, never()).onReturn(any())

        finishWipe.complete(Unit)
        wipe.await()
        sut.onRingReturn(link)
        verify(ringSignIn).onReturn(link)
    }

    @Test
    fun `a Ring identity whose app cannot be read keeps no contacts itself, so none are lost or left behind`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        whenever(paykitWalletService.canOpen()).thenAnswer { throw TestAppError("keychain") }

        assertFalse(sut.keepsRingContacts())
    }

    @Test
    fun `a Ring identity's contacts wait for its wallet once that opened here, and never read as none`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.contacts()).thenAnswer { throw PaykitWalletClosedError() }
        val start = Job()
        walletStart = { start }

        val loaded = sut.contactsLoadVersion.value
        val load = async { sut.loadContacts() }
        runCurrent()
        assertFalse(load.isCompleted)
        start.complete()
        load.await()
        assertEquals(loaded, sut.contactsLoadVersion.value)

        walletStart = {
            openWallet()
            Job().apply { complete() }
        }
        assertTrue(sut.awaitContactsAvailable())
    }

    @Test
    fun `contacts wait not at all without a signed-in identity`() = test {
        assertFalse(sut.awaitContactsAvailable())
        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `contacts are not available once the identity signs out during the start`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val start = Job()
        walletStart = { start }
        val wait = async { sut.awaitContactsAvailable() }
        runCurrent()

        assertTrue(sut.signOut().isSuccess)
        openWallet()
        start.complete()

        assertFalse(wait.await())
    }

    @Test
    fun `a sign-out during a contact refresh ends it as not loaded without cancelling the caller`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.contacts()).doSuspendableAnswer { awaitCancellation() }
        val refresh = async { sut.refreshContacts() }
        runCurrent()

        assertTrue(sut.signOut().isSuccess)

        assertFalse(refresh.await())
    }

    @Test
    fun `a profile deletion goes on without contacts with Paykit off where no wallet was ever set up`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.canOpen()).thenReturn(false)
        whenever(paykitWalletService.mayHoldWallet(VALID_SELF_KEY)).thenReturn(false)
        whenever(paykitWalletService.deleteAllContacts(any(), any())).thenAnswer { throw PaykitWalletClosedError() }

        val result = sut.deleteProfile()

        assertEquals(ProfileDeletion.COMPLETE, result.getOrThrow())
        verify(paykitWalletService, never()).launchStart()
    }

    @Test
    fun `a ring identity's profile deletion goes on past a wallet that can't open`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        val otherIdentity = VALID_CONTACT_KEY_B to listOf(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        sut.restoreRingContacts(mapOf(otherIdentity))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        adoptedSource = SharedPubkyContract.RING_SOURCE_PREFIX + VALID_SELF_KEY.removePrefix("pubky")
        whenever(paykitWalletService.canOpen()).thenReturn(false)
        whenever(paykitWalletService.deleteAllContacts(any(), any())).thenAnswer { throw PaykitWalletClosedError() }

        val result = sut.deleteProfile()

        assertEquals(ProfileDeletion.COMPLETE, result.getOrThrow())
        assertNull(sut.publicKey.value)
        // Its profile is Ring's: only Bitkit's own copy goes.
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        verifyBlocking(pubkyService) { deleteBitkitProfileCopy(VALID_SELF_KEY) }
        assertEquals(mapOf(otherIdentity), store().ringContacts)
    }

    @Test
    fun `a profile deletion stops before anything goes where it can't tell whose the profile is`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.canOpen()).thenReturn(false)
        whenever { keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name) }
            .thenAnswer { throw KeychainError.FailedToLoad(Keychain.Key.SHARED_PUBKY_SOURCE.name) }

        assertIs<KeychainError.FailedToLoad>(sut.deleteProfile().exceptionOrNull())

        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(paykitWalletService, never()) { withdrawPublicEndpoints() }
        verifyBlocking(paykitWalletService, never()) { deleteAllContacts(any(), any()) }
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        verifyBlocking(pubkyService, never()) { deleteBitkitProfileCopy(any()) }
    }

    @Test
    fun `an active subscription refuses a profile deletion before anything of the profile goes`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        val refusals = listOf(PubkyContactError.ActiveSubscription(), PubkyContactError.SubscriptionsToEnd)
        var refusal = refusals.first()
        whenever(paykitWalletService.requireDeletableProfile()).thenAnswer { throw refusal }

        for (expected in refusals) {
            refusal = expected

            assertEquals(expected, sut.deleteProfileWithSessionRetry().exceptionOrNull())
        }

        // Asked once: a fresh session ends no subscription.
        verify(paykitWalletService, times(refusals.size)).requireDeletableProfile()
        verifyNothingDeleted()
    }

    @Test
    fun `a phone known to be paused deletes nothing of the profile, also while its wallet is closed`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        // Closed for a while as the user goes on with it here.
        walletStart = { Job() }
        isWalletPaused.value = true
        val startedAt = testScheduler.currentTime

        val result = sut.deleteProfileWithSessionRetry()

        assertIs<PaykitRequestsError.WalletPaused>(result.exceptionOrNull())
        assertEquals(startedAt, testScheduler.currentTime, "It waits for no wallet")
        verify(paykitWalletService, never()).requireDeletableProfile()
        verifyNothingDeleted()
    }

    @Test
    fun `a check that no fresh session changes refuses a profile deletion once, before anything goes`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        // A fresh session is there to be had.
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.signIn(secretKey)).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        val refusals = listOf(
            PaykitRequestsError.WalletPaused(),
            PaykitRequestsError.NotUpToDate(),
            PaykitRequestsError.PaymentUnderWay(),
        )
        var refusal: PaykitRequestsError = refusals.first()
        whenever(paykitWalletService.requireDeletableProfile()).thenAnswer { throw refusal }

        for (expected in refusals) {
            refusal = expected

            val error = assertNotNull(sut.deleteProfileWithSessionRetry().exceptionOrNull())

            assertEquals(expected::class, error::class)
        }

        verify(paykitWalletService, times(refusals.size)).requireDeletableProfile()
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyNothingDeleted()
    }

    @Test
    fun `a profile deletion changes nothing while the wallet can't be brought up to date`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.requireDeletableProfile()).thenAnswer { throw PaykitRequestsError.NotUpToDate() }

        assertIs<PaykitRequestsError.NotUpToDate>(sut.deleteProfile().exceptionOrNull())

        verifyNothingDeleted()
    }

    @Test
    fun `a profile deletion cancelled while the wallet is brought up to date changes nothing`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.requireDeletableProfile()).doSuspendableAnswer { awaitCancellation() }

        val deletion = launch { sut.deleteProfile() }
        runCurrent()
        deletion.cancelAndJoin()

        verify(paykitWalletService).requireDeletableProfile()
        verifyNothingDeleted()
    }

    @Test
    fun `a pause only the withdrawal of a profile deletion finds still keeps the profile`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        val failure = mock<WalletFailure> { on { code() } doReturn "paused" }
        // Paykit refuses it, or the wallet hears of the other phone without that.
        val findings = listOf<() -> Unit>({ throw WalletException.Recovery(failure) }, { isWalletPaused.value = true })
        var finding = findings.first()
        whenever(paykitWalletService.withdrawPublicEndpoints()).thenAnswer { finding() }

        for ((index, next) in findings.withIndex()) {
            finding = next

            val error = assertNotNull(sut.deleteProfileWithSessionRetry().exceptionOrNull(), "$index")

            assertTrue(PaykitWalletService.isFromPause(error), "$index")
        }

        verify(paykitWalletService, times(findings.size)).withdrawPublicEndpoints()
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        verifyBlocking(pubkyService, never()) { deleteBitkitProfileCopy(any()) }
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `deleting checks withdrawal after opening the wallet and leaving`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        closeWallet()
        walletStart = {
            openWallet()
            Job().apply { complete() }
        }
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.publicEndpointsWithdrawn).thenReturn(false)

        assertEquals(ProfileDeletion.ADDRESSES_UNCONFIRMED, sut.deleteProfileWithSessionRetry().getOrThrow())

        val order = inOrder(paykitWalletService)
        order.verify(paykitWalletService).launchStart()
        order.verify(paykitWalletService).requireDeletableProfile()
        order.verify(paykitWalletService).withdrawPublicEndpoints()
        order.verify(paykitWalletService).publicEndpointsWithdrawn
        order.verify(paykitWalletService).leave(VALID_SELF_KEY)
        order.verify(paykitWalletService).publicEndpointsWithdrawn
    }

    @Test
    fun `deletion keeps a confirmed withdrawal when leaving cannot confirm it again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        var confirmed = false
        whenever(paykitWalletService.withdrawPublicEndpoints()).thenAnswer { confirmed = true }
        whenever(paykitWalletService.leave(VALID_SELF_KEY)).thenAnswer { confirmed = false }
        whenever(paykitWalletService.publicEndpointsWithdrawn).thenAnswer { confirmed }

        assertEquals(ProfileDeletion.COMPLETE, sut.deleteProfile().getOrThrow())
        verify(paykitWalletService).leave(VALID_SELF_KEY)
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `once the wallet goes on here a profile is deleted as before, after the wallet was asked`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        isWalletPaused.value = true
        assertTrue(sut.deleteProfile().isFailure)
        isWalletPaused.value = false
        // The first attempt failed, but leaving confirmed the withdrawal.
        whenever(paykitWalletService.publicEndpointsWithdrawn).thenReturn(false, true)

        assertEquals(ProfileDeletion.COMPLETE, sut.deleteProfile().getOrThrow())

        val order = inOrder(paykitWalletService, pubkyService)
        order.verify(paykitWalletService).requireDeletableProfile()
        order.verify(paykitWalletService).withdrawPublicEndpoints()
        order.verify(paykitWalletService).deleteAllContacts(any(), any())
        order.verify(pubkyService).deletePubkyProfile(any(), eq(VALID_SELF_KEY))
        assertNull(sut.publicKey.value)
    }

    private fun verifyNothingDeleted() {
        verifyBlocking(paykitWalletService, never()) { withdrawPublicEndpoints() }
        // Nor published again, as nothing was withdrawn.
        verify(paykitWalletService, never()).resumePublicEndpoints()
        verifyBlocking(paykitWalletService, never()) { deleteAllContacts(any(), any()) }
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        verifyBlocking(pubkyService, never()) { deleteBitkitProfileCopy(any()) }
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `deleted contacts of a profile don't come back from another device's copy`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        val edits = contactEdit(VALID_SELF_KEY, VALID_CONTACT_KEY_B, "Bob")
        // Taken over from another device while neither is on the list shown.
        val stored = metadataBackup(
            ringContacts = mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_A, "Alice"))),
            edits = edits,
        )
        sut.mergeStoredContacts(stored).getOrThrow()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertTrue(sut.contacts.value.isEmpty())

        assertTrue(sut.deleteProfile().isSuccess)
        sut.mergeStoredContacts(stored).getOrThrow()

        assertNull(sut.snapshotRingContacts().getOrThrow())
        assertNull(sut.snapshotContactEdits().getOrThrow())
        val deleted = mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        assertEquals(deleted, sut.snapshotDeletedContacts().getOrThrow())
    }

    @Test
    fun `a profile deletion waits for a wallet still opening and deletes its contacts`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        val start = Job()
        walletStart = { start }
        val deletion = async { sut.deleteProfile() }
        runCurrent()
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())

        openWallet()
        start.complete()

        assertTrue(deletion.await().isSuccess)
        verify(paykitWalletService).deleteAllContacts(any(), any())
    }

    @Test
    fun `a profile deletion deletes no contacts once its identity ended while the wallet opened`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        val start = Job()
        walletStart = { start }
        val deletion = async { sut.deleteProfile() }
        runCurrent()

        // The same key signs in again: a new sign-in, whose contacts this deletion never touches.
        sut.signOut()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        start.complete()

        assertTrue(deletion.await().isFailure)
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())
    }

    @Test
    fun `a profile deletion goes on where this phone can't have a wallet`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.mayOpenAgain(VALID_SELF_KEY)).thenReturn(false)
        whenever(paykitWalletService.contacts()).thenAnswer { throw PaykitWalletClosedError() }
        walletStart = { Job().apply { complete() } }

        assertTrue(sut.deleteProfile().isSuccess)

        verify(paykitWalletService, never()).requireDeletableProfile()
        assertNull(sut.publicKey.value)
    }

    @Test
    fun `a profile deletion changes nothing while this phone has or may get a wallet that isn't open`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.mayOpenAgain(VALID_SELF_KEY)).thenReturn(false)
        whenever(paykitWalletService.mayHoldWallet(VALID_SELF_KEY)).thenReturn(true)
        walletStart = { Job().apply { complete() } }

        // Refused for good, never set up here since a restore, without the key that opens it, or with Paykit off.
        for (canOpen in listOf(true, false)) {
            whenever(paykitWalletService.canOpen()).thenReturn(canOpen)

            assertIs<PaykitWalletClosedError>(sut.deleteProfile().exceptionOrNull(), "Can open: $canOpen")
        }

        verify(paykitWalletService, never()).requireDeletableProfile()
        verifyNothingDeleted()
    }

    @Test
    fun `a profile deletion changes nothing while nobody can tell whether this phone may have a wallet`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.mayHoldWallet(VALID_SELF_KEY)).thenAnswer { throw TestAppError("key store") }

        assertIs<TestAppError>(sut.deleteProfile().exceptionOrNull())

        verifyNothingDeleted()
    }

    @Test
    fun `a profile deletion changes nothing while the wallet stays closed but may open again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.mayOpenAgain(VALID_SELF_KEY)).thenReturn(true)
        walletStart = { Job().apply { complete() } }

        assertIs<PaykitWalletClosedError>(sut.deleteProfile().exceptionOrNull())

        verify(paykitWalletService, never()).withdrawPublicEndpoints()
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a profile stays with its contacts when the wallet closes on the way and can't open again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.mayOpenAgain(VALID_SELF_KEY)).thenReturn(false)
        whenever(paykitWalletService.mayHoldWallet(VALID_SELF_KEY)).thenReturn(true)
        whenever(paykitWalletService.withdrawPublicEndpoints()).thenAnswer { closeWallet() }
        whenever(paykitWalletService.contacts()).thenAnswer { throw PaykitWalletClosedError() }

        assertIs<PaykitWalletClosedError>(sut.deleteProfile().exceptionOrNull())

        verify(paykitWalletService).withdrawPublicEndpoints()
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a profile deletion fails when the wallet that can open never does`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.mayOpenAgain(VALID_SELF_KEY)).thenReturn(true)
        walletStart = { Job() }

        val deletion = async { sut.deleteProfile() }
        advanceTimeBy(PubkyRepo.CONTACTS_WALLET_OPEN_TIMEOUT + 1.seconds)

        assertIs<PaykitWalletClosedError>(deletion.await().exceptionOrNull())
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a profile deletion stops when the contacts can't be deleted`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.deleteAllContacts(any(), any())).thenAnswer { throw TestAppError("offline") }

        val result = sut.deleteProfile()

        assertTrue(result.isFailure)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
    }

    @Test
    fun `a profile deletion knows as deleted whom the wallet has, also before the list is loaded`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var contacts = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        whenever(paykitWalletService.contacts()).thenAnswer { contacts }
        fun deleted() = store().deletedContacts[VALID_SELF_KEY].orEmpty()
        // The second one can't be deleted at first.
        var isRefused = true
        val refused = refusal()
        val noted = mutableListOf<Set<String>>()
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
            noted += deleted()
            contacts = if (isRefused) listOf(VALID_CONTACT_KEY_B) else emptyList()
            if (isRefused) throw refused
        }
        assertTrue(sut.contacts.value.isEmpty())

        assertTrue(sut.deleteProfile().isFailure)
        assertEquals(setOf(VALID_CONTACT_KEY_A), deleted())

        isRefused = false
        assertTrue(sut.deleteProfile().isSuccess)
        assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), deleted())
        assertEquals(List(2) { setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B) }, noted, "Before the wallet did it")
    }

    @Test
    fun `a profile whose account the server lost goes too, and its contacts stay deleted`() = test {
        val store = stubRingStore()
        pubkyStore.update {
            it.copy(ownerPublicKey = VALID_SELF_KEY, contactNames = mapOf(VALID_CONTACT_KEY_A to "Alice"))
        }
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.isAccountLost()).thenReturn(true)
        // There is no allow list any more.
        val failure = mock<WalletFailure> { on { code() } doReturn "recovery_required" }
        whenever(paykitWalletService.contacts()).thenAnswer { throw WalletException.Recovery(failure) }
        whenever(paykitWalletService.deleteAllContacts(any(), any()))
            .thenAnswer { throw WalletException.Recovery(failure) }
        authenticateForTesting(publicKey = VALID_SELF_KEY, contacts = null)
        openWallet()

        assertTrue(sut.deleteProfile().isSuccess)

        verifyBlocking(paykitWalletService) { leave(VALID_SELF_KEY) }
        assertNull(sut.publicKey.value)
        assertEquals(setOf(VALID_CONTACT_KEY_A), store().deletedContacts[VALID_SELF_KEY])
    }

    @Test
    fun `a profile deletion ends in time while the wallet can't name its contacts`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.contacts()).doSuspendableAnswer { awaitCancellation() }

        val deletion = async { sut.deleteProfileWithSessionRetry() }
        advanceTimeBy(31.seconds)

        assertTrue(deletion.isCompleted)
        assertIs<PaykitRequestsError.DeletionTimeout>(deletion.await().exceptionOrNull())
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())
        assertTrue(store().deletedContacts.isEmpty())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `contacts whose deletion got no answer stay deleted, without asking the silent server again`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.contacts()).thenReturn(listOf(VALID_CONTACT_KEY_A))
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            throw PaykitRequestsError.DeletionTimeout()
        }
        clearInvocations(paykitWalletService)

        val result = sut.deleteProfileWithSessionRetry()

        assertIs<PaykitRequestsError.DeletionTimeout>(result.exceptionOrNull())
        verify(paykitWalletService, times(1)).contacts()
        assertEquals(setOf(VALID_CONTACT_KEY_A), store().deletedContacts[VALID_SELF_KEY])
    }

    @Test
    fun `a deletion that ends early keeps as deleted only whose removal was sent`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.contacts()).thenReturn(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        fun deleted() = store().deletedContacts[VALID_SELF_KEY].orEmpty()
        val kept = mock<WalletFailure> {
            on { code() } doReturn "transport_no_answer"
            on { keptBatch() } doReturn ByteArray(1)
        }
        val noted = mutableListOf<Set<String>>()
        suspend fun deletionEnds(begun: Set<String>, error: Throwable) {
            whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
                noted += deleted()
                it.removes(*begun.toTypedArray())
                throw error
            }
        }
        for (error in listOf(PaykitRequestsError.DeletionTimeout(), WalletException.OutcomeUnknown(kept))) {
            for (begun in listOf(emptySet(), setOf(VALID_CONTACT_KEY_A))) {
                pubkyStore.update { it.copy(deletedContacts = emptyMap()) }
                deletionEnds(begun, error)
                val backupVersion = sut.backupStateVersion.value

                assertEquals(error, sut.deleteProfileWithSessionRetry().exceptionOrNull())

                assertEquals(begun, deleted(), "$error")
                assertEquals(backupVersion + begun.size, sut.backupStateVersion.value, "Only when noted")
            }
        }
        assertEquals(List(4) { emptySet() }, noted, "Before the first removal")

        // Whether one that failed for good went is known by the wallet, which still has both here.
        val refused = refusal()
        deletionEnds(setOf(VALID_CONTACT_KEY_A), refused)
        pubkyStore.update { it.copy(deletedContacts = emptyMap()) }
        assertEquals(refused, sut.deleteProfileWithSessionRetry().exceptionOrNull())
        assertTrue(deleted().isEmpty())
    }

    @Test
    fun `a contact the wallet surely kept isn't known as deleted while another's removal may still arrive`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val kept = mock<WalletFailure> {
            on { code() } doReturn "transport_no_answer"
            on { keptBatch() } doReturn ByteArray(1)
        }
        val unanswered = WalletException.OutcomeUnknown(kept)
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
            it.getArgument<suspend (Set<String>) -> Unit>(1)(setOf(VALID_CONTACT_KEY_A))
            throw unanswered
        }

        assertEquals(unanswered, sut.deleteProfileWithSessionRetry().exceptionOrNull())

        assertEquals(setOf(VALID_CONTACT_KEY_B), store().deletedContacts[VALID_SELF_KEY])
    }

    @Test
    fun `only those are known as deleted whose removal the wallet was asked for before it closed`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            it.removes(VALID_CONTACT_KEY_A)
            it.removes(VALID_CONTACT_KEY_B)
            clearInvocations(paykitWalletService)
            throw PaykitWalletClosedError(staying = setOf(VALID_CONTACT_KEY_B))
        }

        assertIs<PaykitWalletClosedError>(sut.deleteProfile().exceptionOrNull())

        assertEquals(setOf(VALID_CONTACT_KEY_A), store().deletedContacts[VALID_SELF_KEY])
        // Nor does the user wait for a closed wallet to say so.
        verify(paykitWalletService, never()).contacts()
    }

    @Test
    fun `contacts stay deleted once the wallet can't say whether it has them after a deletion failed`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var contacts: suspend () -> List<String> = { emptyList() }
        val refused = refusal()
        val fail: suspend (KInvocationOnMock, String) -> Unit = { call, contact ->
            call.removes(contact)
            contacts = { awaitCancellation() }
            throw refused
        }
        whenever(paykitWalletService.contacts()).doSuspendableAnswer { contacts() }
        whenever(paykitWalletService.deleteAllContacts(any(), any()))
            .doSuspendableAnswer { fail(it, VALID_CONTACT_KEY_A) }
        whenever(paykitWalletService.deleteContact(any(), any())).doSuspendableAnswer { fail(it, VALID_CONTACT_KEY_B) }
        val deletions = mapOf<String, suspend () -> Result<Unit>>(
            VALID_CONTACT_KEY_A to { sut.deleteProfileWithSessionRetry().map { Unit } },
            VALID_CONTACT_KEY_B to { sut.removeContact(VALID_CONTACT_KEY_B) },
        )
        for ((contact, delete) in deletions) {
            contacts = { listOf(contact) }

            val deletion = async { delete() }
            advanceTimeBy(31.seconds)

            assertTrue(deletion.isCompleted)
            val error = deletion.await().exceptionOrNull()
            if (contact == VALID_CONTACT_KEY_B) {
                // Its user is told earlier, while the wallet is still asked.
                assertIs<PubkyContactError.Unconfirmed>(error)
            } else {
                assertEquals(refused, assertIs<PaykitRequestsError.DeletionTimeout>(error).cause)
            }
            assertTrue(contact in store().deletedContacts[VALID_SELF_KEY].orEmpty())
        }
        verify(paykitWalletService).deleteAllContacts(any(), any())
    }

    @Test
    fun `a profile deletion stops when a sign-out closes the wallet under it`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val revocationStarted = CompletableDeferred<Unit>()
        val finishRevocation = CompletableDeferred<Unit>()
        whenever(pubkyService.signOut()).doSuspendableAnswer {
            revocationStarted.complete(Unit)
            finishRevocation.await()
        }
        val signOut = CompletableDeferred<Result<Unit>>()
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            // The sign-out shuts the wallet and waits on its revocation, before it ends the sign-in.
            launch { signOut.complete(sut.signOut()) }
            revocationStarted.await()
            throw PaykitWalletClosedError()
        }

        val result = sut.deleteProfile()

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        finishRevocation.complete(Unit)
        assertTrue(signOut.await().isSuccess)
    }

    @Test
    fun `a profile deletion that outlasts its sign-in leaves the next state alone`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            assertTrue(sut.signOut().isSuccess)
        }

        val result = sut.deleteProfileWithSessionRetry()

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        verify(paykitWalletService, times(1)).deleteAllContacts(any(), any())
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
    }

    @Test
    fun `a profile deletion leaves another identity signed in after the contacts deletion alone`() = test {
        listOf<Pair<String, suspend () -> Unit>>(
            "during the contacts deletion" to {
                whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer { switchToContactB() }
            },
            "during the profile deletion, which then fails" to {
                whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY))).doSuspendableAnswer {
                    switchToContactB()
                    throw TestAppError("Expired")
                }
            },
            "during the profile copy deletion" to {
                whenever(pubkyService.deleteBitkitProfileCopy(VALID_SELF_KEY)).doSuspendableAnswer {
                    switchToContactB()
                }
            },
        ).forEachCase({ it.first }) { (name, stubSwitch) ->
            resetForCase()
            whenever(paykitWalletService.deleteAllContacts(any(), any())).thenReturn(Unit)
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            // A session retry could refresh: it must not run for the next identity.
            whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
            stubSwitch()

            val result = sut.deleteProfileWithSessionRetry()

            assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull(), name)
            assertEquals(VALID_CONTACT_KEY_B, sut.publicKey.value, name)
            // Counted from the switch on: nothing more for either identity.
            verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
            verifyBlocking(pubkyService, never()) { deleteBitkitProfileCopy(any()) }
            verifyBlocking(pubkyService, never()) { signIn(any()) }
            verifyBlocking(pubkyService, never()) { signOut() }
        }
    }

    @Test
    fun `a profile deletion leaves contact writes of the same identity signed in again alone`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var added: Result<*>? = null
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY))).doSuspendableAnswer {
            assertTrue(sut.signOut().isSuccess)
            authenticateForTesting(publicKey = VALID_SELF_KEY, secret = "next_secret")
            val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
            added = sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice)
        }

        val result = sut.deleteProfile()

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertEquals(true, added?.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a profile deletion for an ended sign-in deletes nothing of the identity signed in now`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val ended = assertNotNull(sut.currentSignIn())
        switchToContactB()

        val result = sut.deleteProfile(ended)

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertEquals(VALID_CONTACT_KEY_B, sut.publicKey.value)
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
        verifyBlocking(pubkyService, never()) { signOut() }
    }

    @Test
    fun `a profile deletion begun signed out leaves an identity signed in since alone`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        val result = sut.deleteProfile(signIn = null)

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())
        verifyBlocking(pubkyService, never()) { signOut() }
    }

    @Test
    fun `a profile deletion while the session restore waits keeps the session and the profile`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session")

        val result = sut.deleteProfileWithSessionRetry(signIn = null)

        assertEquals(PubkyIdentityUnavailableError, result.exceptionOrNull())
        verify(paykitWalletService, never()).deleteAllContacts(any(), any())
        verifyBlocking(pubkyService, never()) { deleteBitkitProfileCopy(any()) }
        verifyBlocking(pubkyService, never()) { signOut() }
        verify(keychain, never()).delete(Keychain.Key.PAYKIT_SESSION.name)
    }

    @Test
    fun `a profile deletion begun signed out never refreshes the session into a sign-in`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("session")
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.signOut()).thenAnswer { throw TestAppError("Expired") }

        val result = sut.deleteProfileWithSessionRetry()

        assertTrue(result.isFailure)
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
    }

    @Test
    fun `a sign-out meant for nobody signed in leaves one signed in meanwhile alone`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)

        val result = sut.signOut(whileSignedOut = true)

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { signOut() }
    }

    @Test
    fun `a removal begun after a sign-out reports the sign-out, not a failure`() = test {
        assertEquals(PubkyContactError.SignInChanged, sut.removeContact(VALID_CONTACT_KEY_A).exceptionOrNull())
    }

    @Test
    fun `a profile deletion stopped by a sign-in switch keeps the next identity's contact edits`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(paykitWalletService.deleteAllContacts(any(), any()))
            .doSuspendableAnswer { store.gateNextUpdate = true }
        val deletion = async { sut.deleteProfile() }
        store.gatedUpdateStarted.await()

        switchToContactB()
        val edit = PubkyContactEdit(createProfileCopy("Alice"))
        val nextEdits = mapOf(VALID_CONTACT_KEY_B to mapOf(VALID_CONTACT_KEY_A to edit))
        store.data = store.data.copy(contactEdits = nextEdits)
        store.releaseGatedUpdate.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, deletion.await().exceptionOrNull())
        assertEquals(nextEdits, store.data.contactEdits)
        assertEquals(VALID_CONTACT_KEY_B, sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { deletePubkyProfile(any(), any()) }
    }

    @Test
    fun `a background lookup of a removed contact never brings its old profile back`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val oldRead = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            { withContext(NonCancellable) { oldRead.await() } },
            { createPubkyProfile(name = "Alice", bio = "New") },
        )
        sut.loadContacts()

        sut.removeContact(VALID_CONTACT_KEY_A).getOrThrow()
        sut.addContact(VALID_CONTACT_KEY_A).getOrThrow()
        oldRead.complete(createPubkyProfile(name = "Alice", bio = "Old"))
        advanceUntilIdle()
        sut.loadContacts()

        assertEquals(listOf("Alice" to "New"), sut.contacts.value.map { it.name to it.bio })
    }

    @Test
    fun `import saves prepared profiles without network lookups and ignores duplicates`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        clearInvocations(pubkyService)
        val profiles = listOf(
            PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice"),
            PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Bob"),
        )

        val result = sut.importContacts(profiles + profiles)

        assertTrue(result.isSuccess)
        assertEquals(profiles, sut.contacts.value)
        assertTrue(sut.importContacts(profiles).isSuccess)
        verify(paykitWalletService).keepContacts(eq(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)), any())
        verify(paykitWalletService, times(1)).keepContacts(any(), any())
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(any())
    }

    @Test
    fun `failed batch keeps existing contacts and retries all selected missing contacts`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val bob = PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Bob")
        val carol = PubkyProfile.placeholder("pubky8${VALID_CONTACT_KEY_A.removePrefix("pubky").drop(1)}")
            .copy(name = "Carol")
        assertTrue(sut.importContacts(listOf(alice)).isSuccess)
        val missing = listOf(bob.publicKey, carol.publicKey)
        whenever(paykitWalletService.keepContacts(eq(missing), any()))
            .thenAnswer { throw TestAppError("Storage unavailable") }
            .thenReturn(Unit)

        assertTrue(sut.importContacts(listOf(alice, bob, carol)).isFailure)
        assertEquals(listOf(alice), sut.contacts.value)
        assertTrue(sut.importContacts(listOf(alice, bob, carol)).isSuccess)
        assertEquals(listOf(alice, bob, carol), sut.contacts.value)
        verify(paykitWalletService).keepContacts(eq(listOf(alice.publicKey)), any())
        verify(paykitWalletService, times(2)).keepContacts(eq(missing), any())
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
        stubProfileRead(VALID_CONTACT_KEY_B, "Alice")

        assertTrue(sut.prepareImport().isSuccess)
        assertEquals(ownProfile, sut.pendingImportProfile.value)
        assertEquals(listOf(alice), sut.pendingImportContacts.value)
        assertTrue(sut.importContacts(sut.pendingImportContacts.value).isSuccess)
        assertEquals(listOf(alice), sut.contacts.value)
        verify(paykitWalletService).keepContacts(eq(listOf(VALID_CONTACT_KEY_B)), any())

        whenever(pubkyService.getContacts(VALID_CONTACT_KEY_A)).thenReturn(ownKeys)

        assertTrue(sut.prepareImport().isSuccess)
        assertEquals(ownProfile, sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `prepareImport shows all follows at once and each profile as it is found`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val suffix = VALID_CONTACT_KEY_A.removePrefix("pubky").drop(1)
        val follows = "ybndrfg8ejkm".map { "pubky$it$suffix" }
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(follows)
        // Each read is well within its time limit, which starts only as it runs: the last ones wait for the first.
        whenever { pubkyService.fetchPubkyProfileWithRevision(any()) }.doSuspendableAnswer { call ->
            val key = call.getArgument<String>(0)
            delay(6.seconds)
            createSnapshot(key, createPubkyProfile(name = "Name ${key.removePrefix("pubky").first()}"))
        }
        val startedAt = currentTime

        assertTrue(sut.prepareImport().isSuccess)

        assertEquals(startedAt, currentTime)
        assertEquals(follows.map(PubkyProfile::placeholder).toSet(), sut.pendingImportContacts.value.toSet())

        advanceTimeBy(6.seconds + PubkyRepo.CONTACT_REFRESH_BATCH_WINDOW)
        runCurrent()
        assertEquals(6, sut.pendingImportContacts.value.count { it.name.startsWith("Name ") })

        advanceTimeBy(6.seconds)
        runCurrent()
        val names = sut.pendingImportContacts.value.map { it.name }
        assertTrue(names.all { it.startsWith("Name ") })
        assertEquals(names.sorted(), names)
    }

    @Test
    fun `follows that never answer hold up neither the import nor the others for long`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val suffix = VALID_CONTACT_KEY_A.removePrefix("pubky").drop(1)
        val follows = "ybndrfg8ejkm".map { "pubky$it$suffix" }
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(follows)
        val asked = mutableSetOf<String>()
        whenever { pubkyService.fetchPubkyProfileWithRevision(any()) }.doSuspendableAnswer {
            asked += it.getArgument<String>(0)
            awaitCancellation()
        }
        val startedAt = currentTime

        assertTrue(sut.prepareImport().isSuccess)
        assertTrue(sut.importContacts(sut.pendingImportContacts.value).isSuccess)

        assertEquals(startedAt, currentTime)
        assertEquals(follows.toSet(), sut.contacts.value.map { it.publicKey }.toSet())
        // The contacts' own refresh goes on with them, four at once.
        advanceTimeBy(PubkyRepo.BULK_PROFILE_LOOKUP_TIMEOUT * 2)
        runCurrent()
        assertEquals(follows.toSet(), asked)
    }

    @Test
    fun `an imported follow gets the profile found while or after the wallet saves it`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        val found = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).associateWith { CompletableDeferred<Unit>() }
        whenever { pubkyService.fetchPubkyProfileWithRevision(any()) }.doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            found.getValue(key).await()
            createSnapshot(key, createPubkyProfile(name = if (key == VALID_CONTACT_KEY_A) "Alice" else "Bob"))
        }
        whenever { paykitWalletService.keepContacts(any(), any()) }.doSuspendableAnswer {
            found.getValue(VALID_CONTACT_KEY_A).complete(Unit)
            Unit
        }
        assertTrue(sut.prepareImport().isSuccess)

        assertTrue(sut.importContacts(sut.pendingImportContacts.value).isSuccess)
        sut.discardPendingImport()

        val bob = PubkyProfile.placeholder(VALID_CONTACT_KEY_B)
        assertEquals(setOf("Alice", bob.name), sut.contacts.value.map { it.name }.toSet())
        found.getValue(VALID_CONTACT_KEY_B).complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `a name found just before an import or before leaving it is kept`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        stubProfileReads(VALID_CONTACT_KEY_B, { awaitCancellation() })
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")
        val saveEnds = CompletableDeferred<Unit>()
        var fails = true
        whenever { paykitWalletService.keepContacts(any(), any()) }.doSuspendableAnswer {
            saveEnds.await()
            if (fails) throw TestAppError("Storage unavailable")
        }
        assertTrue(sut.prepareImport().isSuccess)
        assertTrue(sut.pendingImportContacts.value.none { it.name == "Alice" }, "Shown a few together")
        val shown = sut.pendingImportContacts.value

        val saving = launch { sut.importContacts(shown) }
        sut.discardPendingImport()
        saveEnds.complete(Unit)
        saving.join()

        assertTrue(sut.pendingImportContacts.value.any { it.name == "Alice" })
        fails = false
        assertTrue(sut.importContacts(shown).isSuccess)
        assertTrue(sut.contacts.value.any { it.name == "Alice" })
    }

    @Test
    fun `an import looks up again whom a refresh under way didn't find`() = test {
        authenticateForTesting()
        val slow = "pubkyy" + VALID_CONTACT_KEY_A.removePrefix("pubky").drop(1)
        stubContacts(VALID_CONTACT_KEY_A, slow)
        stubProfileReads(VALID_CONTACT_KEY_A, { null }, { createPubkyProfile(name = "Alice") })
        stubProfileReads(slow, { awaitCancellation() })
        stubProfileReads(VALID_CONTACT_KEY_B, { createPubkyProfile(name = "Bob") })
        sut.loadContacts()
        assertTrue(sut.contacts.value.none { it.name == "Alice" })

        assertTrue(sut.importContacts(listOf(PubkyProfile.placeholder(VALID_CONTACT_KEY_B))).isSuccess)
        advanceUntilIdle()

        assertTrue(sut.contacts.value.map { it.name }.containsAll(listOf("Alice", "Bob")))
    }

    @Test
    fun `an import leaves the profile refresh of the other contacts under way`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        whenever(pubkyStore.data)
            .thenReturn(flowOf(PubkyStoreData(contactNames = mapOf(VALID_CONTACT_KEY_A to "Ali"))))
        val lookup = CompletableDeferred<Unit>()
        stubProfileReads(VALID_CONTACT_KEY_A, {
            lookup.await()
            createPubkyProfile(name = "Alice")
        }, { throw TestAppError("Offline") })
        stubProfileReads(VALID_CONTACT_KEY_B, { createPubkyProfile(name = "Bob") })
        sut.loadContacts()
        assertEquals(listOf("Ali"), sut.contacts.value.map { it.name })

        assertTrue(sut.importContacts(listOf(PubkyProfile.placeholder(VALID_CONTACT_KEY_B))).isSuccess)
        lookup.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `an import keeps the profile a refresh found just before it`() = test {
        authenticateForTesting()
        val slow = "pubkyy" + VALID_CONTACT_KEY_A.removePrefix("pubky").drop(1)
        stubContacts(VALID_CONTACT_KEY_A, slow)
        whenever(pubkyStore.data)
            .thenReturn(flowOf(PubkyStoreData(contactNames = mapOf(VALID_CONTACT_KEY_A to "Ali"))))
        stubProfileReads(VALID_CONTACT_KEY_A, { createPubkyProfile(name = "Alice") }, { null })
        stubProfileReads(slow, { awaitCancellation() })
        stubProfileReads(VALID_CONTACT_KEY_B, { createPubkyProfile(name = "Bob") })
        sut.loadContacts()

        assertTrue(sut.importContacts(listOf(PubkyProfile.placeholder(VALID_CONTACT_KEY_B))).isSuccess)
        advanceUntilIdle()

        assertTrue(sut.contacts.value.map { it.name }.containsAll(listOf("Alice", "Bob")))
    }

    @Test
    fun `leaving the import ends the look-ups of its follows`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        var isEnded = false
        whenever { pubkyService.fetchPubkyProfileWithRevision(any()) }.doSuspendableAnswer {
            try {
                awaitCancellation()
            } finally {
                isEnded = true
            }
        }
        assertTrue(sut.prepareImport().isSuccess)
        assertFalse(isEnded)

        sut.discardPendingImport()

        assertTrue(isEnded)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `prepareImport keeps one canonical row per follow and skips malformed keys`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val uppercase = "pubky" + VALID_CONTACT_KEY_A.removePrefix("pubky").uppercase()
        whenever(pubkyService.getContacts(VALID_SELF_KEY))
            .thenReturn(listOf(uppercase, "pubkynotakey", VALID_CONTACT_KEY_A))
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")

        assertTrue(sut.prepareImport().isSuccess)

        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.pendingImportContacts.value.map { it.publicKey })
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
        stubProfileRead(VALID_CONTACT_KEY_B, "Alice")

        assertTrue(sut.prepareImport().isSuccess)
        assertEquals(listOf(alice), sut.pendingImportContacts.value)

        whenever(pubkyService.getContacts(VALID_CONTACT_KEY_A)).thenReturn(moderationKeys)

        assertTrue(sut.prepareImport().isSuccess)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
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
        val pendingContactKey = VALID_CONTACT_KEY_A
        val publicKey = checkNotNull(sut.publicKey.value)

        sut.addContact(existingContact.publicKey, existingProfile = existingContact)
        whenever(pubkyService.getContacts(publicKey)).thenReturn(listOf(pendingContactKey))
        stubProfileRead(pendingContactKey, "Pending Contact")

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
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(any())
    }

    @Test
    fun `prepareImport looks up the follows and the own profile when it is not loaded`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("test_secret")
        whenever(pubkyService.importSession("test_secret")).thenReturn(VALID_SELF_KEY)
        stubContacts()
        sut.initialize()
        assertNull(sut.profile.value)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        stubProfileReads(VALID_SELF_KEY, { null }, { createPubkyProfile(name = "Me") })
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")
        clearInvocations(pubkyService)

        assertTrue(sut.prepareImport().isSuccess)

        assertEquals("Me", sut.pendingImportProfile.value?.name)
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_SELF_KEY)
        val follows = sut.pendingImportContacts.first { follows -> follows.all { it.name == "Alice" } }
        assertEquals(listOf(VALID_CONTACT_KEY_A), follows.map { it.publicKey })
    }

    @Test
    fun `prepareImport fails and leaves nothing pending when the own profile can't be read`() = test {
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn("test_secret")
        whenever(pubkyService.importSession("test_secret")).thenReturn(VALID_SELF_KEY)
        stubContacts()
        sut.initialize()
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }
            .thenAnswer { throw TestAppError("offline") }
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")

        assertTrue(sut.prepareImport().isFailure)

        assertNull(sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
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
        stubProfileRead(VALID_CONTACT_KEY_A, "Bob")
        val preparation = async { sut.prepareImport() }
        followsStarted.await()

        sut.wipeLocalState()
        finishFollows.complete(Unit)

        assertTrue(preparation.await().isFailure)
        assertNull(sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `prepareImport discards its results after a sign-out back into the same identity`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val followsStarted = CompletableDeferred<Unit>()
        val finishFollows = CompletableDeferred<Unit>()
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).doSuspendableAnswer {
            followsStarted.complete(Unit)
            finishFollows.await()
            listOf(VALID_CONTACT_KEY_A)
        }
        stubProfileRead(VALID_CONTACT_KEY_A, "Bob")
        val preparation = async { sut.prepareImport() }
        followsStarted.await()

        sut.wipeLocalState()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        finishFollows.complete(Unit)

        assertTrue(preparation.await().isFailure)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `prepareImport fails with SignInChanged when signed out before it starts`() = test {
        val result = sut.prepareImport()

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        verifyBlocking(pubkyService, never()) { getContacts(any()) }
    }

    @Test
    fun `prepareImport fails with SignInChanged when the follows read fails after a sign-out`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).doSuspendableAnswer {
            sut.wipeLocalState()
            error("Session cleared")
        }

        val result = sut.prepareImport()

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `prepareImport stops looking up follows once the sign-in ends`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A) }.doSuspendableAnswer {
            sut.wipeLocalState()
            null
        }

        sut.prepareImport()

        verifyBlocking(pubkyService, never()) { fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B) }
        assertTrue(sut.pendingImportContacts.value.isEmpty())
    }

    @Test
    fun `prepareImport never resolves its own profile after the sign-in ends during the follows read`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        clearInvocations(pubkyService)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).doSuspendableAnswer {
            sut.wipeLocalState()
            emptyList()
        }

        val result = sut.prepareImport()

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        verifyBlocking(pubkyService, never()) { fetchPubkyProfileWithRevision(VALID_SELF_KEY) }
        assertNull(sut.pendingImportProfile.value)
    }

    @Test
    fun `import and contact reads resolve once without retrying a missing profile or an error`() = test {
        listOf<Pair<String, suspend (String) -> Unit>>(
            "fetchDisplayProfile" to { case ->
                val missing = sut.fetchDisplayProfile(VALID_CONTACT_KEY_A.removePrefix("pubky"))
                val failed = sut.fetchDisplayProfile(VALID_CONTACT_KEY_B)
                assertTrue(missing.isSuccess, case)
                assertNull(missing.getOrNull(), case)
                assertTrue(failed.isFailure, case)
            },
            "prepareImport" to { case ->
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
            "loadContacts" to { case ->
                authenticateForTesting()
                stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
                sut.loadContacts()
                val keys = sut.contacts.value.map { it.publicKey }.toSet()
                assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), keys, case)
            },
        ).forEachCase({ it.first }) { (case, readAndAssert) ->
            resetForCase()
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).thenReturn(null)
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B))
                .thenAnswer { throw TestAppError("Unreachable") }

            readAndAssert(case)

            listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).forEach {
                verify(pubkyService, times(1).description(case)).fetchPubkyProfileWithRevision(it)
            }
        }
    }

    @Test
    fun `importContacts keeps saving after its caller is cancelled`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val saveStarted = CompletableDeferred<Unit>()
        val finishSave = CompletableDeferred<Unit>()
        whenever(paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any())).doSuspendableAnswer {
            saveStarted.complete(Unit)
            finishSave.await()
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
        whenever(paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)), any()))
            .doSuspendableAnswer {
                saveStarted.complete(Unit)
                finishSave.await()
            }
        val import = async { sut.importContacts(listOf(alice, bob)) }
        saveStarted.await()

        sut.wipeLocalState()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        finishSave.complete(Unit)

        assertTrue(import.await().isFailure)
        assertTrue(sut.contacts.value.isEmpty())
        assertFalse(sut.isImportingContacts.value)
        assertNull(sut.contactImportFailure.value)
        assertEquals(0L, sut.contactImportVersion.value)
    }

    @Test
    fun `importContacts clears the pending import only once it succeeds`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        whenever(paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any()))
            .thenAnswer { throw TestAppError("Storage unavailable") }
            .thenReturn(Unit)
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
        whenever(paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any())).doSuspendableAnswer {
            saveStarted.complete(Unit)
            failSave.await()
            throw TestAppError("Storage unavailable")
        }
        var isLookupEnded = false
        stubProfileReads(VALID_CONTACT_KEY_A, {
            try {
                awaitCancellation()
            } finally {
                isLookupEnded = true
            }
        })
        assertTrue(sut.prepareImport().isSuccess)
        val pending = sut.pendingImportContacts.value
        val screen = launch { sut.importContacts(pending) }
        saveStarted.await()

        assertFalse(isLookupEnded)

        sut.discardPendingImport()
        assertTrue(isLookupEnded)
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
    fun `an import the sign-out closes the wallet under reports nothing`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        val revocation = holdRevocation()
        val signOut = async(start = CoroutineStart.LAZY) { sut.signOut() }
        whenever { paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any()) }.doSuspendableAnswer {
            signOut.start()
            revocation.started.await()
            throw PaykitWalletClosedError()
        }

        val result = sut.importContacts(listOf(alice))
        revocation.release.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertNull(sut.contactImportFailure.value)
        assertTrue(signOut.await().isSuccess)
    }

    @Test
    fun `an import begun signed out reports the sign-out, not a failure`() = test {
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")

        val result = sut.importContacts(listOf(alice))

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertNull(sut.contactImportFailure.value)
    }

    @Test
    fun `signOut should clear pending import`() = test {
        authenticateForTesting()
        val publicKey = checkNotNull(sut.publicKey.value)
        val pendingContactKey = VALID_CONTACT_KEY_A
        whenever(pubkyService.getContacts(publicKey)).thenReturn(listOf(pendingContactKey))
        stubProfileRead(pendingContactKey, "Pending Contact")

        sut.prepareImport()
        assertNotNull(sut.pendingImportProfile.value)
        assertEquals(1, sut.pendingImportContacts.value.size)

        sut.signOut()

        assertNull(sut.pendingImportProfile.value)
        assertTrue(sut.pendingImportContacts.value.isEmpty())
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `a ring identity's contacts load from the store and keep their names over their profile names`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_B, "Bob"), RingContact(VALID_CONTACT_KEY_A, ""))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        clearInvocations(paykitWalletService)
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")
        stubProfileRead(VALID_CONTACT_KEY_B, "Robert")

        sut.loadContacts()
        advanceUntilIdle()

        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
        verify(paykitWalletService, never()).contacts()
        assertEquals(2, store().ringContacts.getValue(VALID_SELF_KEY).size)
    }

    @Test
    fun `the Shop import adds a new seller to the contacts bitkit keeps for a ring identity`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        stubShopPurchases(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        sut.loadContacts()

        assertTrue(sut.importShopContacts().isSuccess)
        advanceUntilIdle()

        val seller = RingContact(VALID_CONTACT_KEY_B, "", isFromShop = true)
        assertEquals(listOf(RingContact(VALID_CONTACT_KEY_A, "Alice"), seller), store().ringContacts[VALID_SELF_KEY])
        assertEquals(setOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey }.toSet())
        verify(paykitWalletService, never()).importContacts(any())
    }

    @Test
    fun `a ring identity's add, name edit and removal write the contacts bitkit keeps`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")
        val signIn = checkNotNull(sut.currentSignIn())

        assertTrue(sut.addContact(VALID_CONTACT_KEY_A).isSuccess)
        assertEquals(listOf(RingContact(VALID_CONTACT_KEY_A, "Alice")), store().ringContacts[VALID_SELF_KEY])

        val edit = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Al", "", null, emptyList(), emptyList())
        assertTrue(edit.isSuccess)
        assertEquals(listOf(RingContact(VALID_CONTACT_KEY_A, "Al")), store().ringContacts[VALID_SELF_KEY])
        assertEquals(listOf("Al"), sut.contacts.value.map { it.name })

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_A).isSuccess)
        assertNull(store().ringContacts[VALID_SELF_KEY])
        assertTrue(sut.contacts.value.isEmpty())
        verify(paykitWalletService, never()).keepContacts(any(), any())
        verify(paykitWalletService, never()).deleteContact(any(), any())
    }

    @Test
    fun `a ring identity's import keeps the follows in bitkit`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")

        assertTrue(sut.importContacts(listOf(alice, PubkyProfile.placeholder(VALID_CONTACT_KEY_B))).isSuccess)

        assertEquals(
            listOf(RingContact(VALID_CONTACT_KEY_A, "Alice"), RingContact(VALID_CONTACT_KEY_B, "")),
            store().ringContacts[VALID_SELF_KEY],
        )
        assertEquals(1L, sut.contactImportVersion.value)
        verify(paykitWalletService, never()).keepContacts(any(), any())
    }

    @Test
    fun `a ring adoption shows the contacts bitkit kept for the identity`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile()))

        assertTrue(sut.adoptRingIdentity(ringPubky).isSuccess)

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `an open wallet takes the contacts bitkit kept for its identity once`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"), RingContact(VALID_CONTACT_KEY_B, "Bob"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).thenReturn(null)
        stubProfileRead(VALID_CONTACT_KEY_B, "Robert")
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)

        openWallet()
        advanceUntilIdle()

        verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B))
        assertTrue(store().ringContacts.isEmpty())
        assertEquals(mapOf(VALID_CONTACT_KEY_A to "Alice"), store().editedNames(VALID_SELF_KEY))
        assertEquals(listOf("Alice", "Robert"), sut.contacts.value.map { it.name })

        closeWallet()
        advanceUntilIdle()
        openWallet()
        advanceUntilIdle()
        verify(paykitWalletService, times(1)).importContacts(any())
        // Keeping a contact as the user's own choice lifts a block; the move must not.
        verify(paykitWalletService, never()).keepContacts(any(), any())
    }

    @Test
    fun `a kept name leaves an edit of no known identity to the contact it is for`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).thenReturn(null)
        val overrides = mapOf(VALID_CONTACT_KEY_A to createProfileCopy("Al", bio = "Edited"))
        sut.restoreContactEdits(metadataBackup(overrides = overrides)).getOrThrow()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)

        openWallet()
        advanceUntilIdle()

        assertTrue(store().ringContacts.isEmpty())
        val edit = PubkyContactEdit(overrides.getValue(VALID_CONTACT_KEY_A))
        assertEquals(mapOf(VALID_SELF_KEY to mapOf(VALID_CONTACT_KEY_A to edit)), store().contactEdits)
        assertEquals(listOf("Al"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `a contact load while kept contacts move onto the wallet waits for them`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")
        val kept = CompletableDeferred<Unit>()
        var allowList = emptyList<String>()
        whenever(paykitWalletService.importContacts(any())).doSuspendableAnswer {
            kept.await()
            allowList = listOf(VALID_CONTACT_KEY_A)
            allowList
        }
        whenever(paykitWalletService.contacts()).doSuspendableAnswer { allowList }

        openWallet()
        runCurrent()
        val load = async { sut.loadContacts() }
        runCurrent()
        assertFalse(load.isCompleted)
        kept.complete(Unit)
        load.await()

        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `names the wallet takes from kept contacts belong to the signed-in identity`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).thenReturn(null)
        pubkyStore.reset()
        assertNull(store().ownerPublicKey)

        openWallet()
        advanceUntilIdle()

        assertEquals(mapOf(VALID_CONTACT_KEY_A to "Alice"), store().editedNames(VALID_SELF_KEY))
        assertEquals(VALID_SELF_KEY, store().ownerPublicKey)
    }

    @Test
    fun `a moved ring contact keeps its name when the lookup of its profile gets no answer`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"), RingContact(VALID_CONTACT_KEY_B, "Bob"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A))
            .doSuspendableAnswer { awaitCancellation() }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)).thenAnswer {
            throw TestAppError("offline")
        }

        openWallet()
        advanceUntilIdle()

        assertTrue(store().ringContacts.isEmpty())
        assertTrue(store().contactEdits.isEmpty())
        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `the name of a blocked ring contact is not remembered when its profile can't be looked up`() = test {
        val contacts = listOf(RingContact(VALID_CONTACT_KEY_A, "Alice"), RingContact(VALID_CONTACT_KEY_B, "Bob"))
        var stored = PubkyStoreData(ringContacts = mapOf(VALID_SELF_KEY to contacts))
        val remembered = mutableSetOf<String>()
        whenever(pubkyStore.data).thenAnswer { flowOf(stored) }
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored)
            remembered += stored.contactNames.keys
            Unit
        }
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        // The wallet leaves out the contact it blocks.
        stubContacts(VALID_CONTACT_KEY_A)
        whenever(pubkyService.fetchPubkyProfileWithRevision(any())).thenAnswer { throw TestAppError("offline") }

        openWallet()
        advanceUntilIdle()

        assertTrue(stored.ringContacts.isEmpty())
        assertEquals(setOf(VALID_CONTACT_KEY_A), remembered)
        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `contacts the wallet failed to take stay kept and move with a later contact load`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var allowList = emptyList<String>()
        var isOffline = true
        whenever(paykitWalletService.importContacts(any())).thenAnswer {
            if (isOffline) throw TestAppError("offline")
            allowList = listOf(VALID_CONTACT_KEY_A)
            allowList
        }
        whenever(paykitWalletService.contacts()).thenAnswer { allowList }

        openWallet()
        advanceUntilIdle()

        assertEquals(listOf(RingContact(VALID_CONTACT_KEY_A, "Alice")), store().ringContacts[VALID_SELF_KEY])
        assertTrue(store().contactEdits.isEmpty())

        isOffline = false
        sut.loadContacts()

        assertTrue(store().ringContacts.isEmpty())
        assertEquals(listOf(VALID_CONTACT_KEY_A), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `contacts a restore brings while the wallet is open move with the next contact load`() = test {
        val store = stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var allowList = emptyList<String>()
        whenever(paykitWalletService.importContacts(any())).thenAnswer {
            allowList = it.getArgument(0)
            allowList
        }
        whenever(paykitWalletService.contacts()).thenAnswer { allowList }
        openWallet()
        advanceUntilIdle()
        val backup = mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_B, "Bob")))
        assertTrue(sut.restoreRingContacts(backup).isSuccess)

        sut.loadContacts()

        assertTrue(store().ringContacts.isEmpty())
        assertEquals(listOf(VALID_CONTACT_KEY_B), sut.contacts.value.map { it.publicKey })
    }

    @Test
    fun `ring contacts restored while the wallet takes the kept ones stay for the next load`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val lookupStarted = CompletableDeferred<Unit>()
        val finishLookup = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).doSuspendableAnswer {
            lookupStarted.complete(Unit)
            finishLookup.await()
            null
        }

        openWallet()
        lookupStarted.await()
        val backup = mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_B, "Bob")))
        assertTrue(sut.restoreRingContacts(backup).isSuccess)
        finishLookup.complete(Unit)
        advanceUntilIdle()

        verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_A))
        assertEquals(listOf(RingContact(VALID_CONTACT_KEY_B, "Bob")), store().ringContacts[VALID_SELF_KEY])
    }

    @Test
    fun `a ring contact deleted while the wallet takes the kept ones stays deleted`() = test {
        val store = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"), RingContact(VALID_CONTACT_KEY_B, "Bob"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)).thenReturn(null)
        val lookupStarted = CompletableDeferred<Unit>()
        val finishLookup = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_B)).doSuspendableAnswer {
            lookupStarted.complete(Unit)
            finishLookup.await()
            null
        }

        openWallet()
        lookupStarted.await()
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_B).isSuccess)
        finishLookup.complete(Unit)
        advanceUntilIdle()

        // An imported one would get a private payment list again.
        verify(paykitWalletService).importContacts(listOf(VALID_CONTACT_KEY_A))
        assertTrue(store().ringContacts.isEmpty())
        assertEquals(mapOf(VALID_CONTACT_KEY_A to "Alice"), store().editedNames(VALID_SELF_KEY))
        assertEquals(setOf(VALID_CONTACT_KEY_B), store().deletedContacts[VALID_SELF_KEY])
    }

    @Test
    fun `restored ring contacts merge per identity and skip those already kept`() = test {
        var stored = PubkyStoreData(
            ringContacts = mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_A, "Kept"))),
        )
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored)
            Unit
        }
        val backup = mapOf(
            VALID_SELF_KEY to listOf(
                RingContact(NON_CANONICAL_CONTACT_KEY_A, "Backed up"),
                RingContact(VALID_CONTACT_KEY_B, "Bob"),
            ),
            VALID_CONTACT_KEY_B to listOf(RingContact(VALID_CONTACT_KEY_A, "Alice")),
        )

        assertTrue(sut.restoreRingContacts(backup).isSuccess)

        assertEquals(
            mapOf(
                VALID_SELF_KEY to listOf(
                    RingContact(VALID_CONTACT_KEY_A, "Kept"),
                    RingContact(VALID_CONTACT_KEY_B, "Bob"),
                ),
                VALID_CONTACT_KEY_B to listOf(RingContact(VALID_CONTACT_KEY_A, "Alice")),
            ),
            stored.ringContacts,
        )
    }

    @Test
    fun `another device's ring contacts and edits join this one's and show`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Mine"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        val stored = metadataBackup(
            ringContacts = mapOf(
                VALID_SELF_KEY to listOf(
                    RingContact(VALID_CONTACT_KEY_A, "Theirs"),
                    RingContact(VALID_CONTACT_KEY_B, "Bob"),
                ),
            ),
            edits = contactEdit(VALID_SELF_KEY, VALID_CONTACT_KEY_B, "Bobby", updatedAt = 5),
        )

        sut.mergeStoredContacts(stored).getOrThrow()
        advanceUntilIdle()

        assertEquals(
            mapOf(
                VALID_SELF_KEY to listOf(
                    RingContact(VALID_CONTACT_KEY_A, "Mine"),
                    RingContact(VALID_CONTACT_KEY_B, "Bob"),
                ),
            ),
            sut.snapshotRingContacts().getOrThrow(),
        )
        assertEquals(stored.pubkyContactEdits, sut.snapshotContactEdits().getOrThrow())
        assertEquals(listOf("Bobby", "Mine"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `a contact deleted on either device is not taken from another device's copy`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"), RingContact(VALID_CONTACT_KEY_B, "Bob"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        sut.loadContacts()
        assertTrue(sut.removeContact(VALID_CONTACT_KEY_B).isSuccess)
        val theirs = listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B, NEW_RING_CONTACT_KEY)
        val stored = metadataBackup(
            ringContacts = mapOf(VALID_SELF_KEY to theirs.map { RingContact(it, "Theirs") }),
            edits = mapOf(VALID_SELF_KEY to theirs.associateWith { PubkyContactEdit(createProfileCopy("Theirs"), 0) }),
            deleted = mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_A, NEW_RING_CONTACT_KEY)),
        )

        sut.mergeStoredContacts(stored).getOrThrow()

        // This device's own contact stays: the deletion can be older than adding the contact back here.
        assertEquals(
            mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_A, "Alice"))),
            sut.snapshotRingContacts().getOrThrow(),
        )
        assertNull(sut.snapshotContactEdits().getOrThrow())
        assertEquals(
            mapOf(VALID_SELF_KEY to theirs.toSet()),
            sut.snapshotDeletedContacts().getOrThrow(),
        )
    }

    @Test
    fun `an edit of no known identity stays when only the wallet's own identity deleted its contact`() = test {
        val store = stubRingStore()
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        whenever(pubkyService.publicKeyFromSecret("derived_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val stored = metadataBackup(
            overrides = mapOf(VALID_CONTACT_KEY_A to createProfileCopy("Alice")),
            deleted = mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_A)),
        )

        sut.mergeStoredContacts(stored).getOrThrow()
        assertEquals(contactEdit(UNKNOWN_EDIT_IDENTITY, VALID_CONTACT_KEY_A, "Alice"), store().contactEdits)

        // Another identity can be the one that made the edit.
        stubRingStore()
        val deleted = mapOf(VALID_CONTACT_KEY_B to setOf(VALID_CONTACT_KEY_A))
        sut.mergeStoredContacts(stored.copy(pubkyDeletedContacts = deleted)).getOrThrow()
        assertNull(sut.snapshotContactEdits().getOrThrow())
    }

    @Test
    fun `a merge while a contact is removed doesn't bring it back`() = test {
        val stored = stubRingStore(RingContact(VALID_CONTACT_KEY_A, "Alice"), RingContact(VALID_CONTACT_KEY_B, "Bob"))
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubAdoptedRingSource()
        sut.loadContacts()
        val theirs = metadataBackup(ringContacts = stored().ringContacts)
        var data = stored()
        var isMerging = false
        whenever(pubkyStore.data).thenAnswer { flowOf(data) }
        whenever { pubkyStore.update(any()) }.doSuspendableAnswer {
            data = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(data)
            // After each write of the removal, another device's copy is merged.
            if (!isMerging) {
                isMerging = true
                sut.mergeStoredContacts(theirs).getOrThrow()
                isMerging = false
            }
        }

        assertTrue(sut.removeContact(VALID_CONTACT_KEY_B).isSuccess)

        val kept = mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_A, "Alice")))
        assertEquals(kept, sut.snapshotRingContacts().getOrThrow())
        assertEquals(mapOf(VALID_SELF_KEY to setOf(VALID_CONTACT_KEY_B)), sut.snapshotDeletedContacts().getOrThrow())
    }

    @Test
    fun `an edit made while a backup is built doesn't leave the one before without its identity`() = test {
        stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        editContact(VALID_CONTACT_KEY_A, "First")

        val edits = sut.snapshotContactEdits().getOrThrow()
        editContact(VALID_CONTACT_KEY_A, "Second")
        val overrides = sut.contactProfileOverrides(edits)

        assertEquals(listOf("First"), overrides?.values?.map { it.name })
        stubRingStore()
        sut.restoreContactEdits(metadataBackup(overrides = overrides, edits = edits)).getOrThrow()
        assertEquals(edits, sut.snapshotContactEdits().getOrThrow())
    }

    @Test
    fun `of two devices' edits of a contact the later one stays`() = test {
        stubRingStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        advanceTimeBy(100)
        editContact(VALID_CONTACT_KEY_A, "First", tags = listOf("friend"))
        val first = checkNotNull(sut.snapshotContactEdits().getOrThrow())
        // Undone at the same moment: the later save still counts as the later edit.
        editContact(VALID_CONTACT_KEY_A, "Alice", tags = emptyList())
        val undone = sut.snapshotContactEdits().getOrThrow()

        sut.mergeStoredContacts(metadataBackup(edits = first)).getOrThrow()
        assertEquals(undone, sut.snapshotContactEdits().getOrThrow())

        val later = contactEdit(VALID_SELF_KEY, VALID_CONTACT_KEY_A, "Later", updatedAt = 200)
        sut.mergeStoredContacts(metadataBackup(edits = later)).getOrThrow()
        advanceUntilIdle()
        assertEquals(later, sut.snapshotContactEdits().getOrThrow())
        assertEquals(listOf("Later"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `an identity's edits outlast its sign-out and never show for another one`() = test {
        stubRingStore()
        stubProfileReads(VALID_CONTACT_KEY_A, { null })
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        editContact(VALID_CONTACT_KEY_A, "Alice")

        assertTrue(sut.signOut().isSuccess)
        authenticateForTesting(VALID_CONTACT_KEY_B, secret = "next_secret", contacts = listOf(VALID_CONTACT_KEY_A))
        sut.loadContacts()
        assertEquals(listOf(placeholderName(VALID_CONTACT_KEY_A)), sut.contacts.value.map { it.name })

        assertTrue(sut.signOut().isSuccess)
        authenticateForTesting(VALID_SELF_KEY, contacts = listOf(VALID_CONTACT_KEY_A))
        sut.loadContacts()
        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `edits restored on a clean device show once their Ring identity signs in`() = test {
        stubRingStore()
        val backup = metadataBackup(
            edits = mapOf(
                VALID_SELF_KEY to mapOf(VALID_CONTACT_KEY_A to PubkyContactEdit(createProfileCopy("Alice"), 5)),
                VALID_CONTACT_KEY_B to mapOf(VALID_CONTACT_KEY_A to PubkyContactEdit(createProfileCopy("Other"), 9)),
            ),
        )
        sut.restoreContactEdits(backup).getOrThrow()
        sut.restoreRingContacts(mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_A, "")))).getOrThrow()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)

        assertTrue(sut.adoptRingIdentity(stubRingCredential()).isSuccess)

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        assertEquals(backup.pubkyContactEdits, sut.snapshotContactEdits().getOrThrow())
    }

    @Test
    fun `an older backup's edits belong to the wallet's own identity, whoever signs in`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, ""), identity = VALID_CONTACT_KEY_B)
        whenever(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)).thenReturn("test mnemonic")
        whenever(pubkyService.secretKeyFromMnemonic("test mnemonic")).thenReturn("derived_secret")
        whenever(pubkyService.publicKeyFromSecret("derived_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        stubProfileReads(VALID_CONTACT_KEY_A, { null })
        val backup = metadataBackup(
            session = PubkySessionBackupV1(PubkySessionBackupKind.LocalSeed),
            overrides = mapOf(VALID_CONTACT_KEY_A to createProfileCopy("Alice")),
        )

        // The wallet's own identity can't sign in just now.
        sut.restoreContactEdits(backup).getOrThrow()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        assertTrue(sut.adoptRingIdentity(stubRingCredential(VALID_CONTACT_KEY_B)).isSuccess)

        assertEquals(listOf(placeholderName(VALID_CONTACT_KEY_A)), sut.contacts.value.map { it.name })
        assertEquals(
            contactEdit(VALID_SELF_KEY, VALID_CONTACT_KEY_A, "Alice"),
            sut.snapshotContactEdits().getOrThrow(),
        )
    }

    @Test
    fun `an older backup's edits of no known identity wait for one that has the contact`() = test {
        stubRingStore(RingContact(VALID_CONTACT_KEY_A, ""))
        stubProfileReads(VALID_CONTACT_KEY_A, { null })
        whenever(pubkyService.signIn(any())).thenReturn(Unit)
        val overrides = mapOf(VALID_CONTACT_KEY_A to createProfileCopy("Alice"))
        sut.restoreContactEdits(metadataBackup(overrides = overrides)).getOrThrow()

        assertTrue(sut.adoptRingIdentity(stubRingCredential(VALID_CONTACT_KEY_B, secret = "other_secret")).isSuccess)
        assertEquals(overrides, sut.contactProfileOverrides(sut.snapshotContactEdits().getOrThrow()))
        assertTrue(sut.signOut().isSuccess)
        assertTrue(sut.adoptRingIdentity(stubRingCredential()).isSuccess)

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        val edits = contactEdit(VALID_SELF_KEY, VALID_CONTACT_KEY_A, "Alice")
        assertEquals(edits, sut.snapshotContactEdits().getOrThrow())
        assertTrue(sut.signOut().isSuccess)
        assertNull(sut.contactProfileOverrides(sut.snapshotContactEdits().getOrThrow()))
        // Another device that never saw it claimed still carries it without its identity.
        sut.mergeStoredContacts(metadataBackup(overrides = overrides)).getOrThrow()
        assertEquals(edits, sut.snapshotContactEdits().getOrThrow())
    }

    @Test
    fun `the ring contacts snapshot leaves out identities without contacts`() = test {
        val kept = mapOf(VALID_SELF_KEY to listOf(RingContact(VALID_CONTACT_KEY_A, "Alice")))
        val stored = PubkyStoreData(ringContacts = kept + (VALID_CONTACT_KEY_B to emptyList()))
        whenever(pubkyStore.data).thenReturn(flowOf(stored))

        assertEquals(kept, sut.snapshotRingContacts().getOrThrow())
    }

    @Test
    fun `contact edits restored after the contacts loaded show at once`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        stubProfileReads(VALID_CONTACT_KEY_A, { awaitCancellation() })
        openWallet()
        sut.loadContacts()
        assertEquals(listOf(placeholderName(VALID_CONTACT_KEY_A)), sut.contacts.value.map { it.name })

        val restored = contactEdit(VALID_SELF_KEY, VALID_CONTACT_KEY_A, "Alice")
        stubContactEdits(VALID_CONTACT_KEY_A to createProfileCopy("Alice"))
        assertTrue(sut.restoreContactEdits(metadataBackup(edits = restored)).isSuccess)

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `an add whose lookup outlasts its sign-in saves nothing`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val lookup = CompletableDeferred<Unit>()
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A) }.doSuspendableAnswer {
            lookup.await()
            createSnapshot(VALID_CONTACT_KEY_A, createPubkyProfile(name = "Alice"))
        }
        val add = async { sut.addContact(VALID_CONTACT_KEY_A) }
        runCurrent()

        assertTrue(sut.signOut().isSuccess)
        lookup.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, add.await().exceptionOrNull())
        verify(paykitWalletService, never()).keepContacts(any(), any())
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `an add begun after a sign-out reports the sign-out, not a failure`() = test {
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")

        val result = sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice)

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        verify(paykitWalletService, never()).keepContacts(any(), any())
    }

    @Test
    fun `an add the sign-out closes the wallet under reports the sign-out, not a failure`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        // The sign-out has closed the wallet and is still revoking the session, so the sign-in has not ended yet.
        val revocation = holdRevocation()
        val signOut = async(start = CoroutineStart.LAZY) { sut.signOut() }
        whenever { paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any()) }.doSuspendableAnswer {
            signOut.start()
            revocation.started.await()
            throw PaykitWalletClosedError()
        }

        val result = sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice)
        revocation.release.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertTrue(signOut.await().isSuccess)
    }

    @Test
    fun `a removal the sign-out closes the wallet under reports the sign-out, not a failure`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        val revocation = holdRevocation()
        val signOut = async(start = CoroutineStart.LAZY) { sut.signOut() }
        whenever { paykitWalletService.deleteContact(eq(VALID_CONTACT_KEY_A), any()) }.doSuspendableAnswer {
            signOut.start()
            revocation.started.await()
            throw PaykitWalletClosedError()
        }

        val result = sut.removeContact(VALID_CONTACT_KEY_A)
        revocation.release.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertTrue(signOut.await().isSuccess)
    }

    @Test
    fun `an add the wipe closes the wallet under reports the sign-out, not a failure`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        // The wipe has closed the wallet and has not yet ended the sign-in.
        val teardown = Held()
        whenever { settingsStore.setPubkyProfileSetupPending(false) }.doSuspendableAnswer {
            teardown.started.complete(Unit)
            teardown.release.await()
        }
        val wipe = async(start = CoroutineStart.LAZY) { sut.wipeLocalState() }
        whenever { paykitWalletService.keepContacts(eq(listOf(VALID_CONTACT_KEY_A)), any()) }.doSuspendableAnswer {
            wipe.start()
            teardown.started.await()
            throw PaykitWalletClosedError()
        }

        val result = sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice)
        teardown.release.complete(Unit)
        wipe.await()

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
    }

    @Test
    fun `an add whose lookup fails after its sign-in ended reports the sign-out`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val lookup = CompletableDeferred<Unit>()
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A) }.doSuspendableAnswer {
            lookup.await()
            throw TestAppError("Network error")
        }
        val add = async { sut.addContact(VALID_CONTACT_KEY_A) }
        runCurrent()

        assertTrue(sut.signOut().isSuccess)
        lookup.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, add.await().exceptionOrNull())
    }

    @Test
    fun `a delete that outlasts its sign-in leaves the next state alone`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_A).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_A, existingProfile = alice).isSuccess)
        whenever { paykitWalletService.deleteContact(eq(VALID_CONTACT_KEY_A), any()) }.doSuspendableAnswer {
            assertTrue(sut.signOut().isSuccess)
        }

        assertEquals(PubkyContactError.SignInChanged, sut.removeContact(VALID_CONTACT_KEY_A).exceptionOrNull())

        assertNull(store.data.ownerPublicKey)
    }

    @Test
    fun `fetchContactProfile should return the pubky profile when available`() = test {
        stubProfileRead(VALID_CONTACT_KEY_A, "Bob", bio = "Bio")

        val result = sut.fetchContactProfile(VALID_CONTACT_KEY_A)

        assertTrue(result.isSuccess)
        assertEquals("Bob", result.getOrNull()?.name)
        assertEquals("Bio", result.getOrNull()?.bio)
        verify(pubkyService, never()).fetchBitkitProfileCopy(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `fetchContactProfile should use the Bitkit profile copy when there is no pubky profile`() = test {
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_CONTACT_KEY_A))
            .thenReturn(createProfileCopy("Bob", bio = "Bio"))

        val result = sut.fetchContactProfile(VALID_CONTACT_KEY_A)

        assertTrue(result.isSuccess)
        assertEquals("Bob" to "Bio", result.getOrNull()?.let { it.name to it.bio })
    }

    @Test
    fun `fetchContactProfile should fall back to placeholder when remote profile is missing`() = test {
        val startedAt = testScheduler.currentTime

        val result = sut.fetchContactProfile(VALID_CONTACT_KEY_A)

        assertTrue(result.isSuccess)
        assertEquals(PubkyProfile.placeholder(VALID_CONTACT_KEY_A), result.getOrNull())
        assertEquals(startedAt, testScheduler.currentTime)
        verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
        verify(pubkyService, times(1)).fetchBitkitProfileCopy(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `fetchContactProfile should fail for invalid pubky format`() = test {
        val result = sut.fetchContactProfile("pubkyinvalid-short")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is PubkyContactError.InvalidFormat)
    }

    @Test
    fun `resolvePendingContactProfile looks up a placeholder contact once`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val lookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(VALID_CONTACT_KEY_A, { awaitCancellation() }, { lookup.await() })
        sut.loadContacts()

        val callers = List(2) { async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) } }
        lookup.complete(createPubkyProfile(name = "Alice", bio = "Hello", image = "pubky://a"))
        callers.awaitAll()
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)

        assertEquals(
            listOf(Triple("Alice", "Hello", "pubky://a")),
            sut.contacts.value.map { Triple(it.name, it.bio, it.imageUrl) },
        )
        verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `resolvePendingContactProfile leaves a contact showing a profile alone`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(pubkyService.getContacts(VALID_SELF_KEY)).thenReturn(listOf(VALID_CONTACT_KEY_A))
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice")
        stubContactEdits(VALID_CONTACT_KEY_B to createProfileCopy("Bob"))
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        sut.loadContacts()
        clearInvocations(pubkyService)

        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_B)

        assertEquals(listOf("Alice", "Bob"), sut.contacts.value.map { it.name })
        verify(pubkyService, never()).fetchPubkyProfileWithRevision(any())
    }

    @Test
    fun `a failed screen lookup does not wait for the background lookup still in flight`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        var queuedLookup: Job? = null
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            {
                queuedLookup = currentCoroutineContext().job
                awaitCancellation()
            },
            { throw TestAppError("offline") },
        )
        val otherLookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(VALID_CONTACT_KEY_B, { otherLookup.await() })
        sut.loadContacts()

        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        assertTrue(resolve.isCompleted)
        assertEquals(true, queuedLookup?.isCancelled)
        val signIn = checkNotNull(sut.currentSignIn())
        assertTrue(
            sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Saved", "", null, emptyList(), listOf("Friend")).isSuccess,
        )
        otherLookup.complete(createPubkyProfile(name = "Bob"))
        assertEquals(
            listOf("Bob" to emptyList(), "Saved" to listOf("Friend")),
            sut.contacts.value.map { it.name to it.tags },
        )
    }

    @Test
    fun `a background lookup taken over by a screen lookup applies no result`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val backgroundLookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            { withContext(NonCancellable) { backgroundLookup.await() } },
            { throw TestAppError("offline") },
        )
        sut.loadContacts()
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)

        backgroundLookup.complete(createPubkyProfile(name = "Alice", bio = "Hello", image = "pubky://a"))

        assertEquals(listOf(PubkyProfile.forDisplay(VALID_CONTACT_KEY_A, null, imageUrl = null)), sut.contacts.value)
    }

    @Test
    fun `resolvePendingContactProfile leaves a contact whose background lookup finished alone`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A))
            .thenAnswer { throw TestAppError("offline") }
        sut.loadContacts()

        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_B)

        assertEquals(
            listOf(VALID_CONTACT_KEY_B, VALID_CONTACT_KEY_A).map { placeholderName(it) },
            sut.contacts.value.map { it.name },
        )
        listOf(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B).forEach {
            verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(it)
        }
    }

    @Test
    fun `a screen lookup overtaken by a sign-out applies nothing`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val lookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            { awaitCancellation() },
            { withContext(NonCancellable) { lookup.await() } },
            { awaitCancellation() },
        )
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        sut.wipeLocalState()
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        lookup.complete(createPubkyProfile(name = "Alice"))
        resolve.await()

        assertEquals(listOf(placeholderName(VALID_CONTACT_KEY_A)), sut.contacts.value.map { it.name })
    }

    @Test
    fun `removeContact stops the screen lookup of the contact it removes`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val screenCancelled = CompletableDeferred<Unit>()
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            { awaitCancellation() },
            {
                try {
                    awaitCancellation()
                } finally {
                    screenCancelled.complete(Unit)
                }
            },
        )
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        sut.removeContact(VALID_CONTACT_KEY_A).getOrThrow()

        assertTrue(screenCancelled.isCompleted, "The removed contact's lookup gives up its read")
        assertTrue(resolve.isCompleted)
        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `a contact whose removal fails keeps its screen lookup`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val heldRead = holdScreenLookup(VALID_CONTACT_KEY_A)
        whenever(paykitWalletService.deleteContact(eq(VALID_CONTACT_KEY_A), any()))
            .thenAnswer { throw TestAppError("Remove failed") }
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        assertEquals("Remove failed", sut.removeContact(VALID_CONTACT_KEY_A).exceptionOrNull()?.message)
        heldRead.complete(createPubkyProfile(name = "Alice", bio = "Hi"))
        resolve.await()

        assertEquals(listOf("Alice" to "Hi"), sut.contacts.value.map { it.name to it.bio })
    }

    @Test
    fun `a screen lookup of a removed contact never replaces the profile the contact is added back with`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val oldRead = holdScreenLookup(VALID_CONTACT_KEY_A, laterRead = createPubkyProfile(name = "Alice", bio = "New"))
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        sut.removeContact(VALID_CONTACT_KEY_A).getOrThrow()
        sut.addContact(VALID_CONTACT_KEY_A).getOrThrow()
        oldRead.complete(createPubkyProfile(name = "Alice", bio = "Old"))
        resolve.await()
        assertEquals(listOf("Alice" to "New"), sut.contacts.value.map { it.name to it.bio })
        sut.loadContacts()

        assertEquals(
            listOf("Alice" to "New"),
            sut.contacts.value.map { it.name to it.bio },
            "A reload shows the profile the contact was added back with",
        )
        verify(pubkyService, times(3)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `a screen lookup of a contact a profile deletion removed never replaces the profile it is added back with`() =
        test {
            authenticateForTesting()
            whenever(pubkyService.deleteBitkitProfileCopy(any())).thenAnswer { throw TestAppError("Offline") }
            val oldRead = holdScreenLookup(
                VALID_CONTACT_KEY_A,
                laterRead = createPubkyProfile(name = "Alice", bio = "New"),
            )
            stubContacts(VALID_CONTACT_KEY_A)
            val deletionStarted = CompletableDeferred<Unit>()
            val finishDeletion = CompletableDeferred<Unit>()
            whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
                deletionStarted.complete(Unit)
                finishDeletion.await()
            }
            val deletion = async { sut.deleteProfile() }
            deletionStarted.await()
            sut.loadContacts()
            val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }
            verify(pubkyService, times(2)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)

            finishDeletion.complete(Unit)
            assertTrue(deletion.await().isFailure)
            assertNotNull(sut.publicKey.value)
            assertTrue(sut.contacts.value.isEmpty())
            sut.addContact(VALID_CONTACT_KEY_A).getOrThrow()
            oldRead.complete(createPubkyProfile(name = "Alice", bio = "Old"))
            resolve.await()
            sut.loadContacts()

            assertEquals(listOf("Alice" to "New"), sut.contacts.value.map { it.name to it.bio })
        }

    @Test
    fun `a screen lookup that returns after its contact was removed applies nothing`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val heldRead = holdScreenLookup(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        sut.removeContact(VALID_CONTACT_KEY_A).getOrThrow()
        heldRead.complete(createPubkyProfile(name = "Alice", bio = "Hi"))
        resolve.await()

        assertTrue(sut.contacts.value.isEmpty())
        sut.loadContacts()
        assertEquals(
            listOf(placeholderName(VALID_CONTACT_KEY_A) to ""),
            sut.contacts.value.map { it.name to it.bio },
            "A contact saved again shows no profile the removed contact's lookup left behind",
        )
    }

    @Test
    fun `a screen lookup outlives a refresh that a later contact load replaces`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val lookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(VALID_CONTACT_KEY_A, { awaitCancellation() }, { lookup.await() }, { awaitCancellation() })
        sut.loadContacts()
        val resolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        sut.loadContacts()
        val joined = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }

        assertFalse(resolve.isCompleted)
        assertFalse(joined.isCompleted)
        lookup.complete(createPubkyProfile(name = "Alice", bio = "Hi"))
        listOf(resolve, joined).awaitAll()
        assertEquals(
            listOf(placeholderName(VALID_CONTACT_KEY_B) to "", "Alice" to "Hi"),
            sut.contacts.value.map { it.name to it.bio },
        )
        verify(pubkyService, times(3)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `a background refresh updates the contact list in sorted batches and applies the last one when it ends`() =
        test {
            authenticateForTesting()
            val keys = List(BATCHED_CONTACTS) { "pubkybatched-contact-$it" }
            val names = keys.indices.map { "Friend ${'A' + BATCHED_CONTACTS - it}" }
            stubContacts(*keys.toTypedArray())
            keys.forEachIndexed { index, key ->
                stubProfileReads(key, {
                    // A few run at once, so one ends after each interval.
                    delay(BATCHED_LOOKUP_INTERVAL * minOf(index + 1, PubkyRepo.CONTACT_REFRESH_LOOKUPS))
                    createPubkyProfile(name = names[index])
                })
            }
            sut.loadContacts()
            val updates = mutableListOf<List<String>>()
            backgroundScope.launch { sut.contacts.collect { list -> updates += list.map { it.name } } }
            val start = currentTime

            advanceUntilIdle()

            assertEquals(BATCHED_LOOKUP_INTERVAL.inWholeMilliseconds * BATCHED_CONTACTS, currentTime - start)
            val refreshUpdates = updates.drop(1)
            assertTrue(refreshUpdates.size in 1..BATCHED_CONTACTS / 4, "updates: ${refreshUpdates.size}")
            assertTrue(refreshUpdates.all { it == it.sortedBy { name -> name.lowercase() } })
            assertEquals(names.sortedBy { it.lowercase() }, sut.contacts.value.map { it.name })
        }

    @Test
    fun `a refresh batch overtaken by a sign-out or an identity change is dropped`() = test {
        listOf("sign-out", "identity change").forEachCase({ it }) { case ->
            resetForCase()
            // The Ring identity the change adopts keeps the same contacts in Bitkit.
            stubRingStore(RingContact(VALID_CONTACT_KEY_A, ""), RingContact(VALID_CONTACT_KEY_B, ""))
            authenticateForTesting()
            stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
            stubProfileReads(VALID_CONTACT_KEY_A, { createPubkyProfile(name = "Alice") }, { awaitCancellation() })
            val slowLookup = CompletableDeferred<Unit>()
            stubProfileReads(VALID_CONTACT_KEY_B, {
                withContext(NonCancellable) { slowLookup.await() }
                null
            })
            val placeholders = listOf(VALID_CONTACT_KEY_B, VALID_CONTACT_KEY_A).map { placeholderName(it) }
            sut.loadContacts()
            assertEquals(placeholders, sut.contacts.value.map { it.name }, case)

            if (case == "sign-out") {
                sut.wipeLocalState()
                authenticateForTesting()
                stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
                sut.loadContacts()
            } else {
                sut.wipeLocalState()
                whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
                val ringPubky = stubRingCredential()
                whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
                assertTrue(sut.adoptRingIdentity(ringPubky).isSuccess, case)
            }
            advanceTimeBy(PubkyRepo.CONTACT_REFRESH_BATCH_WINDOW)
            runCurrent()

            assertEquals(placeholders, sut.contacts.value.map { it.name }, case)
            slowLookup.complete(Unit)
        }
    }

    @Test
    fun `a sign-out stops the contact profile refresh of the sign-in it ended`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        val stopped = CompletableDeferred<Unit>()
        stubProfileReads(VALID_CONTACT_KEY_A, {
            try {
                awaitCancellation()
            } finally {
                stopped.complete(Unit)
            }
        })
        sut.loadContacts()
        runCurrent()
        assertFalse(stopped.isCompleted)
        assertTrue(sut.signOut().isSuccess)
        runCurrent()

        assertTrue(stopped.isCompleted)
    }

    @Test
    fun `a screen lookup after signing in again looks the contact up for the new sign-in`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        val staleLookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            { awaitCancellation() },
            { staleLookup.await() },
            { awaitCancellation() },
            { createPubkyProfile(name = "Alice") },
        )
        sut.loadContacts()
        val staleResolve = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }
        runCurrent()
        assertTrue(sut.signOut().isSuccess)
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)

        sut.loadContacts()
        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)

        assertTrue(staleResolve.isCompleted)
        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
    }

    @Test
    fun `resolvePendingContactProfile applies a profile the refresh found but has not applied yet`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        stubProfileRead(VALID_CONTACT_KEY_A, "Alice", bio = "Hello", image = "pubky://a")
        stubProfileReads(VALID_CONTACT_KEY_B, { awaitCancellation() })
        sut.loadContacts()
        assertEquals(
            listOf(VALID_CONTACT_KEY_B, VALID_CONTACT_KEY_A).map { placeholderName(it) },
            sut.contacts.value.map { it.name },
        )

        sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A)

        assertEquals(
            listOf(Triple(placeholderName(VALID_CONTACT_KEY_B), "", null), Triple("Alice", "Hello", "pubky://a")),
            sut.contacts.value.map { Triple(it.name, it.bio, it.imageUrl) },
        )
        verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `repeated contact loads share one background profile refresh`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A)
        val lookup = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(VALID_CONTACT_KEY_A, { lookup.await() })

        sut.loadContacts()
        sut.loadContacts()
        lookup.complete(createPubkyProfile(name = "Alice"))

        assertEquals(listOf("Alice"), sut.contacts.value.map { it.name })
        verify(pubkyService, times(1)).fetchPubkyProfileWithRevision(VALID_CONTACT_KEY_A)
    }

    @Test
    fun `deleteProfile stops profile lookups before forgetting contacts`() = test {
        authenticateForTesting()
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)
        val bulkCancelled = CompletableDeferred<Unit>()
        val screenCancelled = CompletableDeferred<Unit>()
        stubProfileReads(
            VALID_CONTACT_KEY_A,
            { awaitCancellation() },
            {
                try {
                    awaitCancellation()
                } finally {
                    screenCancelled.complete(Unit)
                }
            },
        )
        stubProfileReads(VALID_CONTACT_KEY_B, {
            try {
                awaitCancellation()
            } finally {
                bulkCancelled.complete(Unit)
            }
        })
        sut.loadContacts()
        val screenLookup = async { sut.resolvePendingContactProfile(VALID_CONTACT_KEY_A) }
        val deletionStarted = CompletableDeferred<Unit>()
        val finishDeletion = CompletableDeferred<Unit>()
        whenever(paykitWalletService.deleteAllContacts(any(), any())).doSuspendableAnswer {
            deletionStarted.complete(Unit)
            finishDeletion.await()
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
        verify(paykitWalletService).deleteAllContacts(any(), any())
        verify(paykitWalletService, never()).deleteContact(any(), any())
    }

    @Test
    fun `signOut should clear contacts`() = test {
        authenticateForTesting()
        val contactKey = "pubkycontact4"
        stubContacts(contactKey)
        stubProfileRead(contactKey, "Charlie")

        sut.loadContacts()
        assertEquals(1, sut.contacts.value.size)

        sut.signOut()

        assertTrue(sut.contacts.value.isEmpty())
    }

    @Test
    fun `wipeLocalState should clear pubky state without server sign out`() = test {
        authenticateForTesting()
        clearInvocations(pubkyStore)
        val contact = PubkyProfile.placeholder("pubkycontact4").copy(name = "Charlie")
        sut.addContact(contact.publicKey, existingProfile = contact)

        sut.wipeLocalState()

        assertNull(sut.publicKey.value)
        assertNull(sut.profile.value)
        assertTrue(sut.contacts.value.isEmpty())
        assertFalse(sut.isAuthenticated.value)
        verify(pubkyService, never()).signOut()
        verifyBlocking(pubkyService) { clearSessionAccess() }
        verifyBlocking(pubkyStore) { reset() }
    }

    @Test
    fun `a contact edit keeps the cached profile owner of the previous identity`() = test {
        var cached = PubkyStoreData()
        whenever { pubkyStore.update(any()) }.thenAnswer {
            cached = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(cached)
            Unit
        }
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A, profileName = "Previous")
        val ringPubky = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        assertTrue(sut.signOut().isSuccess)
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        assertTrue(sut.adoptRingIdentity(ringPubky).isSuccess)

        val alice = PubkyProfile.placeholder(VALID_CONTACT_KEY_B).copy(name = "Alice")
        assertTrue(sut.addContact(VALID_CONTACT_KEY_B, existingProfile = alice).isSuccess)
        editContact(VALID_CONTACT_KEY_B, "Al")

        assertEquals(VALID_SELF_KEY, cached.ownerPublicKey)
        assertEquals(VALID_CONTACT_KEY_A, cached.cachedProfileOwner)
        assertEquals("Previous", cached.cachedName)
    }

    @Test
    fun `loadContacts should replace legacy placeholder name in a contact edit while keeping tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContactEdits(
            VALID_CONTACT_KEY_A to PubkyProfileData(name = "pubky…yw5xy", bio = "", tags = listOf("vip")),
        )
        stubContacts(VALID_CONTACT_KEY_A)

        sut.loadContacts()

        val contact = sut.contacts.value.single()
        assertEquals("3rsd...w5xy", contact.name)
        assertEquals(listOf("vip"), contact.tags)
        assertEquals(VALID_CONTACT_KEY_A, contact.publicKey)
    }

    @Test
    fun `loadContacts should keep custom and other-key names in contact edits with tags`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContactEdits(
            VALID_CONTACT_KEY_A to PubkyProfileData(name = "pubky…1abcd", bio = "", tags = listOf("vip")),
            VALID_CONTACT_KEY_B to PubkyProfileData(name = "Alice", bio = "", tags = listOf("work")),
        )
        stubContacts(VALID_CONTACT_KEY_A, VALID_CONTACT_KEY_B)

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
        stubContacts(VALID_CONTACT_KEY_A)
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
        val savedEdit = store.data.contactEdits[VALID_SELF_KEY]?.get(VALID_CONTACT_KEY_A)?.profile
        assertEquals("3rsd...w5xy", savedEdit?.name)
        assertEquals(listOf("vip"), savedEdit?.tags)
        assertEquals(listOf("3rsd...w5xy" to listOf("vip")), sut.contacts.value.map { it.name to it.tags })
    }

    @Test
    fun `a contact edit is saved for its own identity`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        stubProfileReads(VALID_CONTACT_KEY_A, { awaitCancellation() })
        sut.loadContacts()

        val signIn = checkNotNull(sut.currentSignIn())
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertTrue(result.isSuccess)
        assertEquals(listOf("Friend"), store.data.contactEdits[VALID_SELF_KEY]?.get(VALID_CONTACT_KEY_A)?.profile?.tags)
        assertEquals(VALID_SELF_KEY, store.data.ownerPublicKey)
        assertEquals(listOf("Alice" to listOf("Friend")), sut.contacts.value.map { it.name to it.tags })
        verify(paykitWalletService, never()).keepContacts(any(), any())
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
        assertEquals(emptyMap(), store.data.contactEdits)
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

        assertTrue(sut.signOut().isSuccess)
        assertTrue(sut.adoptRingIdentity(anotherIdentity).isSuccess)
        assertTrue(sut.signOut().isSuccess)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertFalse(sut.isCurrent(signIn))
        assertEquals(emptyMap(), store.data.contactEdits)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
    }

    @Test
    fun `a contact edit saves nothing once its Ring identity is adopted again after a sign-out`() = test {
        val store = stubGatedPubkyStore()
        val identity = stubRingCredential()
        whenever(pubkyService.signIn("ring_secret")).thenReturn(Unit)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val signIn = checkNotNull(sut.currentSignIn())

        assertTrue(sut.signOut().isSuccess)
        assertTrue(sut.adoptRingIdentity(identity).isSuccess)
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertFalse(sut.isCurrent(signIn))
        assertEquals(emptyMap(), store.data.contactEdits)
        assertTrue(sut.isCurrent(checkNotNull(sut.currentSignIn())))
    }

    @Test
    fun `a contact edit started before the session of its identity is restored still saves`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.signIn("local_secret")).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val signIn = checkNotNull(sut.currentSignIn())

        sut.initialize().getOrThrow()
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertTrue(result.isSuccess)
        assertTrue(sut.isCurrent(signIn))
        assertEquals(listOf("Friend"), store.data.contactEdits[VALID_SELF_KEY]?.get(VALID_CONTACT_KEY_A)?.profile?.tags)
    }

    @Test
    fun `a contact edit started before the session of its identity is refreshed still saves`() = test {
        val store = stubGatedPubkyStore()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        stubContacts(VALID_CONTACT_KEY_A)
        sut.loadContacts()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local_secret")
        whenever(pubkyService.signIn("local_secret")).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret("local_secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val signIn = checkNotNull(sut.currentSignIn())

        assertEquals(true, sut.refreshSessionIfPossible(signIn).getOrNull())
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertTrue(result.isSuccess)
        assertTrue(sut.isCurrent(signIn))
        assertEquals(listOf("Friend"), store.data.contactEdits[VALID_SELF_KEY]?.get(VALID_CONTACT_KEY_A)?.profile?.tags)
    }

    @Test
    fun `a sign-up cancelled after its profile is published leaves no profile revision`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        profileSetupPending.value = true
        stubSeedPubky()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val copyWrite = CompletableDeferred<Unit>()
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).doSuspendableAnswer {
            copyWrite.complete(Unit)
            awaitCancellation()
        }

        try {
            val creation = async { sut.createIdentity("Test", "", emptyList(), listOf("tag"), null) }
            copyWrite.await()
            creation.cancelAndJoin()

            verifyBlocking(pubkyService) { publishPubkyProfile(any(), anyOrNull(), any()) }
            assertNull(sut.profileEditBase().revision)
        } finally {
            httpClient.close()
        }
    }

    @Test
    fun `createIdentity completes while contacts are still loading`() = test {
        val contactsLoadStarted = CompletableDeferred<Unit>()
        val finishContactsLoad = CompletableDeferred<Unit>()
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        profileSetupPending.value = true
        stubSeedPubky()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("local-secret")
        whenever(pubkyService.publicKeyFromSecret("local-secret")).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            contactsLoadStarted.complete(Unit)
            finishContactsLoad.await()
            emptyList()
        }

        val result = async { sut.createIdentity("Test", "", emptyList(), emptyList(), null) }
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
    fun `wipe completes while identity creation waits for contact loading`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)
        val contactLoadStarted = CompletableDeferred<Unit>()
        val finishContactLoad = CompletableDeferred<Unit>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            if (!contactLoadStarted.isCompleted) {
                contactLoadStarted.complete(Unit)
                finishContactLoad.await()
            }
            emptyList()
        }
        val activeContactLoad = async { sut.loadContacts() }
        contactLoadStarted.await()

        val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), null) }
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
    fun `initialize completes a failed contact load without marking a successful load`() = test {
        val session = "saved_session"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)
        whenever(pubkyService.importSession(session)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        stubProfileRead(VALID_SELF_KEY, "Restored User")
        whenever(paykitWalletService.contacts()).thenAnswer { throw TestAppError("Offline") }

        sut.initialize()

        assertEquals(1L, sut.contactsLoadCompletionVersion.value)
        assertEquals(0L, sut.contactsLoadVersion.value)
        assertTrue(sut.contacts.value.isEmpty())
        assertFalse(sut.isLoadingContacts.value)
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
            whenever(paykitWalletService.contacts()).thenAnswer {
                contactsLoaded = true
                emptyList<String>()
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

            assertTrue(loadedWhileProfilePending, entry)
            assertEquals(VALID_SELF_KEY, sut.publicKey.value, entry)
        }
    }

    @Test
    fun `awaitIdentityReady retries a failed startup restore without waiting for contacts`() = test {
        val restore = stubSavedSessionRestore()
        sut.initialize()
        assertNull(sut.publicKey.value)
        restore.answer = { VALID_SELF_KEY }
        stubProfileRead(VALID_SELF_KEY, "Test")
        val contactsRequested = CompletableDeferred<Unit>()
        val finishContacts = CompletableDeferred<List<String>>()
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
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
    fun `adopted identity loads after previous identity loads finish`() = test {
        val oldPublicKey = VALID_SELF_KEY
        val newPublicKey = VALID_CONTACT_KEY_A
        stubRingStore(RingContact(VALID_CONTACT_KEY_B, ""), identity = newPublicKey)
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
        whenever(paykitWalletService.contacts()).doSuspendableAnswer {
            if (sut.publicKey.value == oldPublicKey) {
                contactsLoadStarted.complete(Unit)
                finishOldContactsLoad.await()
                emptyList()
            } else {
                listOf(VALID_CONTACT_KEY_B)
            }
        }
        stubProfileRead(VALID_CONTACT_KEY_B, "New Contact")
        val oldProfileLoad = async { sut.loadProfile() }
        val oldContactsLoad = async { sut.loadContacts() }
        profileLoadStarted.await()
        contactsLoadStarted.await()

        sut.wipeLocalState()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        val ringPubky = newPublicKey.removePrefix("pubky")
        whenever(sharedPubkyClient.ringCredential(ringPubky)).thenReturn(Result.success("new_ring_secret"))
        whenever(pubkyService.publicKeyFromSecret("new_ring_secret")).thenReturn(ringPubky)
        whenever(pubkyService.signIn("new_ring_secret")).thenReturn(Unit)
        stubProfileRead(newPublicKey, "New Profile")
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

    // endregion

    private suspend fun authenticateForTesting(
        publicKey: String = "test_pk_12345",
        secret: String = "test_secret",
        profileName: String = "Test",
        contacts: List<String>? = emptyList(),
    ) {
        val prefixedPublicKey = publicKey.ensurePubkyPrefixForTest()
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(secret)
        whenever { pubkyService.importSession(secret) }.thenReturn(publicKey)
        whenever { pubkyService.fetchPubkyProfileWithRevision(prefixedPublicKey) }
            .thenReturn(createSnapshot(prefixedPublicKey, createPubkyProfile(name = profileName)))
        if (contacts != null) stubContacts(*contacts.toTypedArray())

        sut.initialize()
    }

    private suspend fun switchToContactB() {
        assertTrue(sut.signOut().isSuccess)
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_B, secret = "next_secret")
        clearInvocations(pubkyService)
    }

    /** The signed-in identity bought from [sellers], each with a public storefront. */
    private fun stubShopPurchases(vararg sellers: String) {
        val root = "pubky://${VALID_SELF_KEY.removePrefix("pubky")}${ShopContactImporter.MARKER_PATH}"
        val keys = sellers.map { it.removePrefix("pubky") }
        whenever { pubkyService.listPublicDirectoryPage(root, null, 10u) }.thenReturn(keys.map { "$root$it.json" })
        keys.forEach {
            whenever { pubkyService.fetchFile("$root$it.json", ShopContactImporter.MARKER_MAX_BYTES) }
                .thenReturn("{\"seller\":\"$it\",\"completedAt\":1}".toByteArray())
            whenever {
                val shop = "pubky://$it${ShopContactImporter.SHOP_PATH}"
                pubkyService.fetchFile(shop, ShopContactImporter.SHOP_MAX_BYTES)
            }.thenReturn(
                "{\"schemaVersion\":1,\"recordType\":\"shop\",\"ownerPubky\":\"$it\"}".toByteArray()
            )
        }
    }

    // Backs the store with data the test can read, starting with the signed-in identity's contacts.
    private fun stubRingStore(
        vararg contacts: RingContact,
        identity: String = VALID_SELF_KEY,
    ): () -> PubkyStoreData {
        var stored = PubkyStoreData(
            ringContacts = if (contacts.isEmpty()) emptyMap() else mapOf(identity to contacts.toList()),
        )
        whenever(pubkyStore.data).thenAnswer { flowOf(stored) }
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored)
            Unit
        }
        whenever { pubkyStore.reset() }.thenAnswer {
            stored = stored.signedOut()
            Unit
        }
        return { stored }
    }

    private fun openWallet() {
        walletOpenToken.value = ++walletOpens
    }

    private fun closeWallet() {
        walletOpenToken.value = 0L
    }

    private fun stubContacts(vararg publicKeys: String) {
        whenever { paykitWalletService.contacts() }.thenReturn(publicKeys.toList())
    }

    private fun stubContactEdits(vararg profiles: Pair<String, PubkyProfileData>) {
        val edits = profiles.toMap().mapValues { PubkyContactEdit(it.value) }
        whenever(pubkyStore.data).thenReturn(flowOf(PubkyStoreData(contactEdits = mapOf(VALID_SELF_KEY to edits))))
    }

    private fun contactEdit(identity: String, contact: String, name: String, updatedAt: Long = 0): PubkyContactEdits =
        mapOf(identity to mapOf(contact to PubkyContactEdit(createProfileCopy(name), updatedAt)))

    private fun PubkyStoreData.editedNames(identity: String) =
        contactEdits[identity].orEmpty().mapValues { it.value.profile.name }

    private fun stubProfileRead(publicKey: String, name: String, bio: String = "", image: String? = null) {
        whenever { pubkyService.fetchPubkyProfileWithRevision(publicKey) }
            .thenReturn(createSnapshot(publicKey, createPubkyProfile(name = name, bio = bio, image = image)))
    }

    /** Answers the profile reads of [publicKey] in call order, repeating the last answer. */
    private fun stubProfileReads(publicKey: String, vararg reads: suspend () -> SdkPubkyProfile?) {
        var call = 0
        whenever { pubkyService.fetchPubkyProfileWithRevision(publicKey) }.doSuspendableAnswer {
            reads[minOf(call++, reads.lastIndex)]()?.let { createSnapshot(publicKey, it) }
        }
    }

    /**
     * Holds the screen lookup of a contact shown as a placeholder: its background lookup never returns, the screen
     * lookup that takes it over returns what the result completes with, even once cancelled, and later reads return
     * [laterRead].
     */
    private fun holdScreenLookup(
        publicKey: String,
        laterRead: SdkPubkyProfile? = null,
    ): CompletableDeferred<SdkPubkyProfile?> {
        val heldRead = CompletableDeferred<SdkPubkyProfile?>()
        stubProfileReads(
            publicKey,
            { awaitCancellation() },
            { withContext(NonCancellable) { heldRead.await() } },
            { laterRead },
        )
        return heldRead
    }

    private fun placeholderName(publicKey: String) = PubkyProfile.placeholder(publicKey).name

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
    fun `a signup has its profile setup pending before its sign-in shows`() = test {
        stubSignupKeys()
        whenever(pubkyService.registerIdentity("secret", "homeserver", "invite")).thenReturn(mock<PubkyGrantSession>())
        var signedInBefore: String? = "none"
        whenever { settingsStore.setPubkyProfileSetupPending(true) }.thenAnswer {
            signedInBefore = sut.publicKey.value
            profileSetupPending.value = true
        }

        assertTrue(sut.approveSignupAuth(directSignupRequest()).isSuccess)

        assertNull(signedInBefore)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        assertTrue(profileSetupPending.value)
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

        val order = inOrder(paykitWalletService, pubkyService)
        order.verify(paykitWalletService).signOut()
        order.verify(pubkyService).clearSessionAccess()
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
    fun `a link with an app request is never read as an ordinary sign-in`() = test {
        val requests = listOf("x-pubky-dispatch-request=a", "x-pubky-dispatch-origin=a", "%78-pubky-dispatch-claim=a")
        for (request in requests) {
            val authUrl = "$SHOP_LINK&$request"
            stubSignInDetails(authUrl)
            whenever { pubkyService.readAppRequest(authUrl) }.thenAnswer { throw TestAppError("not a request") }

            val refused = sut.parseAuthUrl(authUrl, arePaymentsAvailable = true)
            assertIs<PubkyAuthRequestError.InvalidUrl>(refused.exceptionOrNull(), request)
            verifyBlocking(pubkyService) { readAppRequest(authUrl) }
        }
    }

    @Test
    fun `a shop's request is read from its link and nothing else asks Paykit`() = test {
        val shopLink = "$SHOP_LINK&x-pubky-dispatch-request=a"
        stubSignInDetails(shopLink)
        stubSignInDetails(SHOP_LINK)
        whenever { pubkyService.readAppRequest(shopLink) }.thenReturn(shopRequest())

        assertEquals("shop-1", sut.parseAuthUrl(shopLink, arePaymentsAvailable = true).getOrThrow().shop?.label)
        assertNull(sut.parseAuthUrl(SHOP_LINK, arePaymentsAvailable = true).getOrThrow().shop)
        verifyBlocking(pubkyService, never()) { readAppRequest(SHOP_LINK) }
    }

    @Test
    fun `with payments off a shop's link is refused before anything reads it, and an ordinary sign-in is not`() = test {
        val shopLink = "$SHOP_LINK&x-pubky-dispatch-request=a"
        stubSignInDetails(shopLink)
        stubSignInDetails(SHOP_LINK)
        whenever { pubkyService.readAppRequest(shopLink) }.thenReturn(shopRequest())

        val refused = sut.parseAuthUrl(shopLink, arePaymentsAvailable = false)

        assertIs<PubkyAuthRequestError.InvalidUrl>(refused.exceptionOrNull())
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(flowOf(false))
        val switchedOff = sut.parseAuthUrl(shopLink, arePaymentsAvailable = true)
        assertIs<PubkyAuthRequestError.InvalidUrl>(switchedOff.exceptionOrNull())
        verifyBlocking(pubkyService, never()) { readAppRequest(any()) }
        assertTrue(sut.parseAuthUrl(SHOP_LINK, arePaymentsAvailable = false).isSuccess)
    }

    @Test
    fun `a signup carrying an app request is refused before anything reads it`() = test {
        val signups = listOf(
            "pubkyauth://signup_grant?hs=homeserver&st=invite&cid=shop.test&x-pubky-dispatch-request=a",
            "pubkyauth://signup?hs=homeserver&x-pubky-dispatch-request=a",
        )
        for (authUrl in signups) {
            val refused = sut.parseAuthUrl(authUrl, arePaymentsAvailable = true)
            assertIs<PubkyAuthRequestError.InvalidUrl>(refused.exceptionOrNull(), authUrl)
        }
        verifyBlocking(pubkyService, never()) { readAppRequest(any()) }
        verifyBlocking(pubkyService, never()) { parseAuthUrl(any()) }
    }

    @Test
    fun `a shop's link keeps the receiving details it asks for`() = test {
        val authUrl = "$SHOP_LINK&x-pubky-dispatch-request=a&x-bitkit-claim=watch-only-account-v1"
        stubSignInDetails(authUrl)
        whenever { pubkyService.readAppRequest(authUrl) }.thenReturn(shopRequest())

        val request = sut.parseAuthUrl(authUrl, arePaymentsAvailable = true).getOrThrow()
        assertEquals(PubkyAuthClaim.WatchOnlyAccount, request.bitkitClaim)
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
        stubSeedPubky()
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
        verify(paykitWalletService).startIfInUse()
        httpClient.close()
    }

    @Test
    fun `create profile after unlinking the wallet's own pubky from ring signs in with the own key`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSeedPubky()
        stubAdoptedRingSource()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        assertTrue(sut.signOut().isSuccess)
        assertNull(adoptedSource)
        verifyBlocking(paykitWalletService) { signOut() }
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(null)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null)
        httpClient.close()

        assertTrue(result.isSuccess, "${result.exceptionOrNull()}")
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        verifyBlocking(pubkyService) { signUp("seed_secret", "test-homeserver", "test-code") }
        assertNull(adoptedSource)
    }

    @Test
    fun `createIdentity for a pubky that isn't signed in any more writes nothing`() = test {
        stubSeedPubky()
        val ringPubky = VALID_CONTACT_KEY_A
        authenticateForTesting(publicKey = ringPubky)
        assertTrue(sut.abandonRingIdentity(checkNotNull(sut.currentSignIn())).getOrThrow())
        clearInvocations(pubkyService, keychain)

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null, onlyFor = ringPubky)

        assertIs<PubkyProfileIdentityChangedError>(result.exceptionOrNull())
        assertNull(sut.publicKey.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }
        verifyBlocking(keychain, never()) { delete(any()) }
    }

    @Test
    fun `createIdentity for the wallet's own pubky writes nothing under another one`() = test {
        stubSeedPubky()
        profileSetupPending.value = true
        authenticateForTesting(publicKey = VALID_CONTACT_KEY_A)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)

        val refused = sut.createIdentity("Test", "", emptyList(), emptyList(), null, onlyFor = null)

        assertIs<PubkyProfileIdentityChangedError>(refused.exceptionOrNull())
        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }

        // It is signed in already when an earlier try got as far as its sign-up.
        assertTrue(sut.signOut().isSuccess)
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        sut.createIdentity("Test", "", emptyList(), emptyList(), null, onlyFor = null).getOrThrow()
        verifyBlocking(pubkyService) { publishPubkyProfile(any(), anyOrNull(), eq(VALID_SELF_KEY)) }
    }

    @Test
    fun `createIdentity signs in with no key of another pubky than the wallet's own`() = test {
        stubSeedPubky()
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("other-secret")
        whenever(pubkyService.publicKeyFromSecret("other-secret")).thenReturn(VALID_CONTACT_KEY_A)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)
        sut.awaitInitialization()
        profileSetupPending.value = true
        isProfileUnread.value = true

        val result = sut.createIdentity("Test", "", emptyList(), emptyList(), null, onlyFor = null)

        assertIs<PubkyProfileIdentityChangedError>(result.exceptionOrNull())
        assertNull(sut.publicKey.value)
        verifyBlocking(settingsStore, never()) { setPubkyProfileSetupPending(any()) }
        assertTrue(profileSetupPending.value && isProfileUnread.value)
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { signUp(any(), any(), any()) }
        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }
        verifyBlocking(keychain, never()) { delete(any()) }
    }

    @Test
    fun `createIdentity retries local sign in without deleting the existing identity`() = test {
        stubSeedPubky()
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
        stubSeedPubky()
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
    fun `a cancelled sign-up discards its session`() = test {
        val httpClient = identityHttpClient()
        sut = createSut(httpClient)
        stubSignupKeys()
        val publishing = CompletableDeferred<Unit>()
        whenever(pubkyService.publishPubkyProfile(any(), anyOrNull(), any())).doSuspendableAnswer {
            publishing.complete(Unit)
            awaitCancellation()
        }

        try {
            val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), null) }
            publishing.await()
            creation.cancel()
            creation.join()

            assertTrue(creation.isCancelled)
            verifyBlocking(pubkyService) { signOut() }
        } finally {
            httpClient.close()
        }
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
    fun `createIdentity waits neither for its profile copy nor for the old payment addresses`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        val steps = mutableListOf<String>()
        val copy = Held()
        val removal = Held()
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
            steps += "copy ${it.getArgument<PubkyProfileData>(0).name}"
            copy.release.await()
        }
        whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer {
            steps += "old addresses"
            removal.release.await()
        }
        whenever(paykitWalletService.startIfInUse()).thenAnswer { steps += "wallet" }

        val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), null) }
        runCurrent()
        assertTrue(creation.isCompleted)
        assertTrue(creation.await().isSuccess)
        assertEquals(listOf("copy Test"), steps)

        // An edit right after: its copy is the one that stays.
        val edit = async {
            sut.saveProfile(name = "Edited", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null)
        }
        runCurrent()
        copy.release.complete(Unit)
        assertTrue(edit.await().isSuccess)
        runCurrent()
        assertEquals(listOf("copy Test", "old addresses"), steps - "copy Edited")
        removal.release.complete(Unit)
        runCurrent()
        assertEquals(listOf("copy Test", "copy Edited"), steps.filter { it.startsWith("copy") })
        assertEquals(listOf("copy Test", "old addresses", "wallet"), steps - "copy Edited")
    }

    @Test
    fun `a new profile takes no tags from the copy an earlier one left`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        stubPubkyApp(mutableListOf())
        var copy = PubkyProfileData(name = "Earlier", bio = "", tags = listOf("old"))
        val write = Held()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test")))
        whenever { pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY) }.thenAnswer { copy }
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
            write.release.await()
            copy = it.getArgument(0)
        }
        sut.createIdentity("Test", "", emptyList(), emptyList(), null).getOrThrow()

        // Profile opens while the new copy is still being written.
        val load = async { sut.loadProfile() }
        runCurrent()
        assertEquals(emptyList(), sut.profile.value?.tags)
        write.release.complete(Unit)
        load.await()
        runCurrent()

        assertEquals("Test" to emptyList<String>(), sut.profile.value?.run { name to tags })
        assertEquals("Test" to emptyList<String>(), copy.run { name to tags })
    }

    @Test
    fun `a pubky that comes back takes no old tags while its new profile's copy is written`() = test {
        listOf("lands", "fails").forEachCase({ it }) { case ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            stubPubkyApp(mutableListOf())
            var copy = PubkyProfileData(name = "Earlier", bio = "", tags = listOf("old"))
            val write = Held()
            whenever { pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY) }.thenAnswer { copy }
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
                write.started.complete(Unit)
                val isFirst = !write.release.isCompleted
                write.release.await()
                if (isFirst && case == "fails") throw TestAppError("signed out")
                copy = it.getArgument(0)
            }
            sut.createIdentity("Test", "", emptyList(), emptyList(), null).getOrThrow()
            write.started.await()
            sut.signOut().getOrThrow()

            // What Create Profile fills its form with, and the load after the sign-in.
            val form = async { sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow() }
            val back = async { authenticateForTesting(publicKey = VALID_SELF_KEY) }
            runCurrent()
            assertTrue(form.isCompleted && back.isCompleted)
            assertEquals(emptyList(), form.await()?.tags)
            write.release.complete(Unit)
            runCurrent()
            sut.loadProfile()
            runCurrent()

            // Once the write failed, the stored one can be another phone's, so it keeps its tags.
            val tags = if (case == "fails") listOf("old") else emptyList()
            assertEquals("Test" to tags, sut.profile.value?.run { name to this.tags })
            assertEquals("Test" to tags, copy.run { name to this.tags })
        }
    }

    @Test
    fun `a new profile whose tags failed takes those of the copy that is there`() = test {
        listOf(
            "new, with no copy there",
            "new, with another copy there",
            "made from the copy",
            "made from the copy and edited",
        ).forEachCase({ it }) { case ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            stubPubkyApp(mutableListOf())
            var copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("old")).takeIf { "no copy" !in case }
            var isOffline = true
            whenever { pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY) }.thenAnswer { copy }
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.thenAnswer {
                if (isOffline) throw TestAppError("offline")
                copy = it.getArgument(0)
            }
            val tags = if ("new" in case) {
                listOf("vip")
            } else {
                whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
                checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow()).tags
            }
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
                .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test")))
            val result = sut.createIdentity("Test", "", emptyList(), tags, null)
            assertIs<PubkyProfileTagsNotSavedError>(result.exceptionOrNull())
            runCurrent()

            isOffline = false
            if (case == "made from the copy and edited") {
                sut.saveProfile("Edited", "", emptyList(), emptyList(), null).getOrThrow()
            } else {
                sut.loadProfile()
            }
            runCurrent()

            val expected = if ("no copy" in case) emptyList() else listOf("old")
            assertEquals(expected, sut.profile.value?.tags)
            assertEquals(expected, copy?.tags)
        }
    }

    @Test
    fun `a new profile's copy that lands while the profile is loaded isn't written again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        stubPubkyApp(mutableListOf())
        val copy = Held()
        val read = Held()
        val wallet = CompletableDeferred<Unit>()
        var copies = 0
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
            copies++
            copy.release.await()
        }
        whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }.doSuspendableAnswer {
            read.started.complete(Unit)
            read.release.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test", image = "pubky://avatar"))
        }
        whenever(paykitWalletService.startIfInUse()).thenAnswer { wallet.complete(Unit) }
        sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)).getOrThrow()

        val load = async { sut.loadProfile() }
        read.started.await()
        copy.release.complete(Unit)
        // It opens once the copy is written.
        wallet.await()
        read.release.complete(Unit)
        load.await()

        assertEquals("pubky://avatar", sut.profile.value?.imageUrl)
        assertEquals(1, copies)
    }

    @Test
    fun `a load while a new profile's copy fails leaves the one another phone saved`() = test {
        listOf("the clean-up", "the copy's write", "the photo", "nothing").forEachCase({ it }) { running ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            stubPubkyApp(mutableListOf())
            whenever(pubkyStore.data).thenReturn(MutableStateFlow(PubkyStoreData()))
            val creating = Held()
            val read = Held()
            val wallet = CompletableDeferred<Unit>()
            var copy: PubkyProfileData? = null
            var isOffline = true
            suspend fun hold(step: String) {
                if (step != running) return
                creating.started.complete(Unit)
                creating.release.await()
            }
            whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
                .doSuspendableAnswer { hold("the clean-up") }
            whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
                hold("the photo")
                throw TestAppError("offline")
            }
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
                if (isOffline) {
                    hold("the copy's write")
                    throw TestAppError("offline")
                }
                copy = it.getArgument(0)
            }
            whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }.doSuspendableAnswer {
                read.started.complete(Unit)
                read.release.await()
                createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test"))
            }
            // It opens once the creation is over.
            whenever(paykitWalletService.startIfInUse()).thenAnswer { wallet.complete(Unit) }
            val photo = byteArrayOf(1).takeIf { running == "the photo" }
            val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), photo) }
            if (running == "nothing") wallet.await() else creating.started.await()

            val load = async { sut.loadProfile() }
            read.started.await()
            copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("other"))
            creating.release.complete(Unit)
            creation.await().getOrThrow()
            wallet.await()
            isOffline = false
            read.release.complete(Unit)
            load.await()

            assertEquals(listOf("other"), copy?.tags)
            assertEquals(listOf("other"), sut.profile.value?.tags)
            sut.loadProfile()
            assertEquals(listOf("other"), sut.profile.value?.tags)
            assertEquals(listOf("other"), copy?.tags)
        }
    }

    @Test
    fun `a profile made from Bitkit's copy keeps its photo to be moved until it is moved`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        stubPubkyApp(mutableListOf())
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        val photo = "pubky://self/pub/paykit/blobs/avatar.jpg"
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
            .thenReturn(createProfileCopy("Test", image = photo))
        whenever(pubkyService.fetchFile(any(), any())).thenAnswer { throw TestAppError("offline") }
        val copy = Held()
        val copies = mutableListOf<String?>()
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
            copies += it.getArgument<PubkyProfileData>(0).image
            copy.release.await()
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        assertEquals(photo, sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow()?.imageUrl)
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test")).copy(revision = "revision-1"))
        sut.createIdentity("Test", "", emptyList(), emptyList(), null).getOrThrow()

        val load = async { sut.loadProfile() }
        runCurrent()

        assertTrue(load.isCompleted)
        assertEquals(photo, sut.profile.value?.imageUrl)
        assertEquals(setOf(VALID_SELF_KEY), stored.value.pubkyAppAvatarPending)
        copy.release.complete(Unit)

        // Restored once more, as after a sign-out, which keeps that it is still to be moved.
        assertEquals(photo, sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow()?.imageUrl)
        profileSetupPending.value = true
        sut.createIdentity("Test", "", emptyList(), emptyList(), null).getOrThrow()
        runCurrent()

        assertEquals(photo, sut.profile.value?.imageUrl)
        assertEquals(setOf(VALID_SELF_KEY), stored.value.pubkyAppAvatarPending)
        assertEquals(listOf<String?>(photo), copies.distinct())
    }

    @Test
    fun `an edit removes a photo still to be moved while a new profile's copy is missing`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        stubPubkyApp(mutableListOf())
        val stored = MutableStateFlow(PubkyStoreData())
        whenever(pubkyStore.data).thenReturn(stored)
        whenever { pubkyStore.update(any()) }.thenAnswer {
            stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
            Unit
        }
        val photo = "pubky://self/pub/paykit/blobs/avatar.jpg"
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
            .thenReturn(createProfileCopy("Test", image = photo))
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.thenAnswer { throw TestAppError("offline") }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        assertEquals(photo, sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow()?.imageUrl)
        sut.createIdentity("Test", "", emptyList(), emptyList(), null).getOrThrow()
        runCurrent()
        assertEquals(photo, sut.profile.value?.imageUrl)

        sut.saveProfile("Test", "", emptyList(), emptyList(), null).getOrThrow()

        assertNull(sut.profile.value?.imageUrl)
        assertEquals(emptySet(), stored.value.pubkyAppAvatarPending)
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
    fun `createIdentity adds the photo of a new profile once the profile is there`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        val steps = mutableListOf<String>()
        stubPubkyApp(steps)
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenReturn(Unit)
        whenever(paykitWalletService.startIfInUse()).thenAnswer { steps += "wallet" }

        val result = sut.createIdentity("Test", "Bio", emptyList(), listOf("vip"), byteArrayOf(1))

        assertTrue(result.isSuccess)
        assertEquals(listOf("save null", "upload", "save pubky://avatar", "wallet"), steps)
        val profile = checkNotNull(sut.profile.value)
        assertEquals("pubky://avatar", profile.imageUrl)
        assertEquals(listOf("Test", "Bio"), listOf(profile.name, profile.bio))
        assertEquals(listOf("vip"), profile.tags)
        assertFalse(profileSetupPending.value)
    }

    @Test
    fun `the wallet opens only once a new profile has its photo and copy and no old addresses`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        val steps = mutableListOf<String>()
        stubPubkyApp(steps)
        val uploading = Held()
        whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
            uploading.started.complete(Unit)
            uploading.release.await()
            steps += "upload"
            "pubky://avatar"
        }
        val copying = Held()
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
            copying.release.await()
            steps += "copy ${it.getArgument<PubkyProfileData>(0).image}"
        }
        whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.thenAnswer { steps += "old addresses" }
        whenever { pubkyService.ensureDispatchSession("secret") }.thenAnswer { steps.add("wallet") }
        // As the wallet service does before it opens.
        whenever { paykitWalletService.start() }.doSuspendableAnswer {
            sut.ensureDispatchSession("secret") { true }
            false
        }
        walletStarter().start(backgroundScope)
        runCurrent()
        assertTrue("wallet" in steps)
        steps.clear()

        // The sign-in of the new profile opens the wallet by itself, while the photo still goes out.
        val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)) }
        uploading.started.await()
        runCurrent()
        verifyBlocking(paykitWalletService, times(2)) { start() }
        assertFalse("wallet" in steps)
        uploading.release.complete(Unit)
        runCurrent()
        assertTrue(creation.isCompleted, "It waits for no copy")
        assertTrue(creation.await().isSuccess)
        assertFalse("wallet" in steps)
        copying.release.complete(Unit)
        runCurrent()

        assertTrue("wallet" in steps)
        val before = steps.takeWhile { it != "wallet" }
        assertEquals(
            listOf("save null", "upload", "save pubky://avatar", "copy pubky://avatar", "old addresses"),
            before
        )
    }

    // The real one, which opens the wallet by itself as an identity signs in.
    private fun walletStarter(): PaykitWalletStarter {
        val lightningRepo = mock<LightningRepo> {
            on { lightningState } doReturn MutableStateFlow(LightningState())
            on { isRecoveryMode } doReturn MutableStateFlow(false)
            on { monitoredTypesVersion } doReturn MutableStateFlow(0L)
        }
        val connectivityRepo = mock<ConnectivityRepo> {
            on { isOnline } doReturn MutableStateFlow(ConnectivityState.CONNECTED)
        }
        val wipeCoordinator = mock<WipeCoordinator> { on { state } doReturn MutableStateFlow(WipeState.Idle) }
        val backedUpRecords = mock<PaykitBackedUpRecords> { on { signerIdMerges } doReturn MutableStateFlow(0) }
        val backupStore = mock<PaykitWalletBackupStore> { on { backupStateVersion } doReturn MutableStateFlow(0L) }
        whenever(paykitWalletService.mayOpenLater).thenReturn(MutableStateFlow(false))
        return PaykitWalletStarter(
            { lightningRepo },
            { sut },
            { connectivityRepo },
            { paykitWalletService },
            { mock<PrivatePaykitAddressReservationRepo>() },
            { mock<RingSignInRepo>() },
            { mock<PaykitAppsRepo>() },
            { wipeCoordinator },
            { settingsStore },
            { backedUpRecords },
            { backupRepo },
            { backupStore },
            testDispatcher,
        ).apply { onForeground() }
    }

    @Test
    fun `a wallet start from before a new profile's sign-in waits for its photo too`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        val steps = mutableListOf<String>()
        stubPubkyApp(steps)
        val saving = Held()
        val uploading = Held()
        doSuspendableAnswer {
            saving.started.complete(Unit)
            saving.release.await()
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test"))
        }.whenever(pubkyService).publishPubkyProfile(any(), anyOrNull(), any())
        doSuspendableAnswer {
            uploading.started.complete(Unit)
            uploading.release.await()
            steps += "upload"
            "pubky://avatar"
        }.whenever(pubkyService).uploadPubkyAppAvatar(any(), any(), any())
        whenever { pubkyService.ensureDispatchSession("secret") }.thenAnswer { steps.add("wallet") }
        val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)) }
        saving.started.await()

        // It waits for the lock the creation holds, not for a creation it could see.
        val wallet = async { sut.ensureDispatchSession("secret") { true } }
        runCurrent()
        saving.release.complete(Unit)
        uploading.started.await()
        runCurrent()
        assertFalse(wallet.isCompleted)
        uploading.release.complete(Unit)

        assertTrue(creation.await().isSuccess)
        assertTrue(wallet.await().isSuccess)
        assertEquals(listOf("upload", "wallet"), steps)
    }

    @Test
    fun `the next pubky waits for no profile copy of the one before`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        stubPubkyApp(mutableListOf())
        val copy = Held()
        whenever { pubkyService.publishBitkitProfileCopy(any(), eq(VALID_SELF_KEY)) }.doSuspendableAnswer {
            copy.started.complete(Unit)
            copy.release.await()
        }
        sut.createIdentity("Test", "", emptyList(), emptyList(), null).getOrThrow()
        copy.started.await()
        profileSetupPending.value = false

        // Its own copy is behind its profile, so the load writes it again.
        whenever { pubkyService.fetchBitkitProfileCopy(VALID_CONTACT_KEY_B) }
            .thenReturn(PubkyProfileData(name = "Before", bio = ""))
        switchToContactB()
        val load = async { sut.loadProfile() }
        val wallet = async { sut.ensureDispatchSession("next_secret") { true } }
        runCurrent()

        assertTrue(load.isCompleted)
        assertTrue(wallet.isCompleted)
        assertEquals(VALID_CONTACT_KEY_B, sut.profile.value?.publicKey)
        verifyBlocking(pubkyService) { publishBitkitProfileCopy(any(), eq(VALID_CONTACT_KEY_B)) }
        copy.release.complete(Unit)
    }

    @Test
    fun `the wallet waits no longer for a new profile whose creation or sign-in ended`() = test {
        listOf("cancelled", "signed out").forEachCase({ it }) { ending ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            stubPubkyApp(mutableListOf())
            holdOldAddresses()
            val copies = mutableListOf<String?>()
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }
                .thenAnswer { copies += it.getArgument<PubkyProfileData>(0).image }
            val uploading = Held()
            whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
                uploading.started.complete(Unit)
                uploading.release.await()
                "pubky://avatar"
            }
            val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)) }
            uploading.started.await()
            val wallet = async { sut.ensureDispatchSession("secret") { true } }
            // Another creation that fails ends nothing of this one.
            assertTrue(sut.createIdentity("B", "", emptyList(), emptyList(), null, VALID_CONTACT_KEY_B).isFailure)
            runCurrent()
            assertFalse(wallet.isCompleted)
            verifyBlocking(pubkyService, never()) { ensureDispatchSession(any()) }

            if (ending == "cancelled") creation.cancelAndJoin() else sut.signOut().getOrThrow()
            val endedAt = currentTime
            wallet.join()

            assertEquals(endedAt, currentTime)
            assertEquals(if (ending == "cancelled") listOf(null) else emptyList(), copies)
            uploading.release.complete(Unit)
            creation.join()
        }
    }

    @Test
    fun `the wallet waits only so long for a new profile's copy and the old payment addresses`() = test {
        listOf("copy", "old addresses").forEachCase({ it }) { hanging ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            stubPubkyApp(mutableListOf())
            val stored = MutableStateFlow(PubkyStoreData())
            whenever(pubkyStore.data).thenReturn(stored)
            whenever { pubkyStore.update(any()) }.thenAnswer {
                stored.value = it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0)(stored.value)
                Unit
            }
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
                if (hanging == "copy") awaitCancellation()
            }
            whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer {
                if (hanging == "old addresses") awaitCancellation()
            }
            whenever { pubkyService.ensureDispatchSession("secret") }.thenReturn(false)
            sut.createIdentity("Test", "", emptyList(), emptyList(), null).getOrThrow()
            val wallet = async { sut.ensureDispatchSession("secret") { true } }
            runCurrent()
            assertFalse(wallet.isCompleted)

            advanceTimeBy(31.seconds)

            assertTrue(wallet.isCompleted)
            assertTrue(wallet.await().isSuccess)
            verifyBlocking(pubkyService) { ensureDispatchSession("secret") }
            assertEquals(emptySet(), stored.value.legacyPaykitEndpointsRemoved, "Still owed")
        }
    }

    @Test
    fun `the wallet waits no longer for a new profile whose creation failed after its sign-in`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        holdOldAddresses()
        doAnswer { throw TestAppError("full disk") }.whenever(settingsStore).setPubkyProfileSetupPending(any())
        val before = sut.currentSignIn()

        assertTrue(sut.createIdentity("Test", "", emptyList(), emptyList(), null).isFailure)
        assertNotEquals(before, assertNotNull(sut.currentSignIn()))
        val wallet = async { sut.ensureDispatchSession("secret") { true } }
        runCurrent()

        assertTrue(wallet.isCompleted)
        verifyBlocking(pubkyService) { ensureDispatchSession("secret") }
    }

    /** The removal of the old payment addresses is still to do, and doesn't end. */
    private fun holdOldAddresses() {
        whenever(pubkyStore.data).thenReturn(MutableStateFlow(PubkyStoreData()))
        whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }
            .doSuspendableAnswer { awaitCancellation() }
    }

    @Test
    fun `createIdentity keeps a new profile whose photo fails`() = test {
        listOf("upload", "save").forEachCase({ it }) { failing ->
            resetForCase()
            val httpClient = identityHttpClient()
            sut = createSut(httpClient)
            stubSignupKeys()
            var session: String? = null
            whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenAnswer { session }
            whenever(pubkyService.signUp("secret", "test-homeserver", "test-code")).thenAnswer { session = "session" }
            val steps = mutableListOf<String>()
            stubPubkyApp(steps, failing)
            val copies = mutableListOf<PubkyProfileData>()
            val copied = CompletableDeferred<Unit>()
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.thenAnswer {
                copies += it.getArgument<PubkyProfileData>(0)
                copied.complete(Unit)
                Unit
            }

            val result = sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1))
            httpClient.close()
            copied.await()

            assertTrue(result.isSuccess)
            assertEquals(listOf("save null", "upload"), steps)
            assertEquals(VALID_SELF_KEY, sut.publicKey.value)
            assertEquals("Test", sut.profile.value?.name)
            assertNull(sut.profile.value?.imageUrl)
            assertEquals(listOf("Test" to null), copies.map { it.name to it.image })
            assertFalse(profileSetupPending.value)
            verifyBlocking(pubkyService, never()) { signOut() }
        }
    }

    @Test
    fun `a photo sent before a failed profile deletion is not saved after it`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        val steps = mutableListOf<String>()
        stubPubkyApp(steps)
        val uploading = Held()
        whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
            uploading.started.complete(Unit)
            uploading.release.await()
            "pubky://avatar"
        }
        whenever { pubkyService.deletePubkyProfile(any(), any()) }.thenAnswer { throw TestAppError("offline") }
        val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)) }
        uploading.started.await()
        clearInvocations(paykitWalletService)
        assertTrue(sut.deleteProfile().isFailure)

        uploading.release.complete(Unit)
        creation.await()
        advanceUntilIdle()

        assertEquals(listOf("save null"), steps)
        assertEquals(VALID_SELF_KEY, deletedProfile.value)
        verify(paykitWalletService, never()).resumePublicEndpoints()
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
    }

    @Test
    fun `a photo that fails leaves the copy of an edit made meanwhile`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        stubPubkyApp(mutableListOf())
        val uploading = Held()
        whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
            uploading.started.complete(Unit)
            uploading.release.await()
            throw TestAppError("offline")
        }
        val firstCopy = Held()
        val copies = mutableListOf<String>()
        whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.doSuspendableAnswer {
            val name = it.getArgument<PubkyProfileData>(0).name
            if (name == "First edit") {
                firstCopy.started.complete(Unit)
                firstCopy.release.await()
                throw TestAppError("offline")
            }
            copies += name
        }
        val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)) }
        uploading.started.await()

        // Both edits are on pubky.app before either writes its copy.
        val storing = listOf(Held(), Held())
        var updates = 0
        whenever { pubkyStore.update(any()) }.doSuspendableAnswer {
            storing.getOrNull(updates++)?.release?.await()
            Unit
        }
        val first = async { sut.saveProfile("First edit", "", emptyList(), emptyList(), null) }
        runCurrent()
        val second = async { sut.saveProfile("Second edit", "", emptyList(), listOf("vip"), null) }
        runCurrent()
        storing[0].release.complete(Unit)
        firstCopy.started.await()
        // The photo fails while the first edit's copy goes out, and the second edit waits for that one too.
        uploading.release.complete(Unit)
        runCurrent()
        storing[1].release.complete(Unit)
        runCurrent()
        firstCopy.release.complete(Unit)

        assertTrue(first.await().isSuccess && second.await().isSuccess && creation.await().isSuccess)
        runCurrent()
        assertEquals(listOf("Second edit"), copies)
    }

    @Test
    fun `a photo that fails leaves any copy there but the one the profile was made from`() = test {
        listOf(
            "none",
            "none, and saved on another phone since",
            "none, which can't be read",
            "an earlier profile's",
            "the profile's own",
            "the profile's own, and saved on another phone since",
            "the profile's own, which can't be read",
        ).forEachCase({ it }) { case ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            stubPubkyApp(mutableListOf())
            val uploading = Held()
            whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
                uploading.started.complete(Unit)
                uploading.release.await()
                throw TestAppError("offline")
            }
            val old = PubkyProfileData(name = "Test", bio = "", tags = listOf("old"))
            var copy = old.takeIf { "none" !in case }
            var isOffline = false
            whenever { pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY) }.thenAnswer {
                if (isOffline) throw TestAppError("offline")
                copy
            }
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.thenAnswer {
                copy = it.getArgument(0)
                Unit
            }
            val wallet = CompletableDeferred<Unit>()
            whenever(paykitWalletService.startIfInUse()).thenAnswer { wallet.complete(Unit) }
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
            if ("own" in case) assertEquals(old.tags, sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow()?.tags)
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
                .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test")))
            val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)) }
            uploading.started.await()

            if ("another phone" in case) copy = old.copy(tags = listOf("other"))
            isOffline = "can't be read" in case
            val copyBefore = copy
            uploading.release.complete(Unit)
            creation.await().getOrThrow()
            // It opens once the copy without the photo is written, or isn't needed.
            wallet.await()

            val expected = when {
                "another phone" in case -> listOf("other")
                case == "an earlier profile's" -> listOf("old")
                else -> emptyList()
            }
            assertEquals(if (isOffline) copyBefore?.tags else expected, copy?.tags)
            // One that couldn't be read is looked at again by the next load.
            isOffline = false
            sut.loadProfile()
            runCurrent()
            assertEquals(expected, sut.profile.value?.tags)
            assertEquals(expected, copy?.tags)
        }
    }

    @Test
    fun `a creation that ends late leaves the copy of a newer one still to come`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val uploads = listOf(Held(), Held())
        var started = 0
        fun create(): Deferred<Result<Unit>> {
            profileSetupPending.value = true
            stubPubkyApp(mutableListOf())
            whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
                val upload = uploads[started++]
                upload.started.complete(Unit)
                upload.release.await()
                throw TestAppError("offline")
            }
            return async { sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)) }
        }
        val first = create()
        uploads[0].started.await()
        assertTrue(sut.signOut().isSuccess)
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val second = create()
        uploads[1].started.await()

        uploads[0].release.complete(Unit)
        assertEquals(PubkyContactError.SignInChanged, first.await().exceptionOrNull())
        runCurrent()

        // An earlier profile's copy is still there while the newer one's photo goes out.
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
            .thenReturn(PubkyProfileData(name = "Test", bio = "", tags = listOf("old")))
        sut.loadProfile()
        assertEquals(emptyList(), sut.profile.value?.tags)

        uploads[1].release.complete(Unit)
        second.await().getOrThrow()
    }

    @Test
    fun `an edit opened while a new profile's copy is missing keeps the tags another phone saved`() = test {
        listOf(
            "after the creation",
            "after a load",
            "after a load, with another load before the save",
            "after a load beside the clean-up",
            "after a load beside the clean-up, once the photo failed",
        ).forEachCase({ it }) { opened ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            stubPubkyApp(mutableListOf())
            whenever(pubkyStore.data).thenReturn(MutableStateFlow(PubkyStoreData()))
            whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(
                createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test")).copy(revision = "revision-1")
            )
            val other = PubkyProfileData(name = "Test", bio = "", tags = listOf("other"))
            var copy: PubkyProfileData? = null
            var isOffline = true
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
            whenever { pubkyService.publishBitkitProfileCopy(any(), any()) }.thenAnswer {
                if (isOffline) throw TestAppError("offline")
                copy = it.getArgument(0)
                Unit
            }
            whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.thenAnswer {
                copy = other
                throw TestAppError("offline")
            }
            val isCleaning = "clean-up" in opened
            val cleaning = Held()
            whenever { pubkyService.removeLegacyPaymentEndpoints(VALID_SELF_KEY) }.doSuspendableAnswer {
                cleaning.started.complete(Unit)
                if (isCleaning) cleaning.release.await()
            }
            val wallet = CompletableDeferred<Unit>()
            whenever(paykitWalletService.startIfInUse()).thenAnswer { wallet.complete(Unit) }
            val photo = byteArrayOf(1).takeIf { "photo" in opened }
            sut.createIdentity("Test", "", emptyList(), emptyList(), photo).getOrThrow()
            // It opens once the creation is over.
            if (isCleaning) cleaning.started.await() else wallet.await()

            if (isCleaning) copy = other
            if ("after a load" in opened) sut.loadProfile()
            if (isCleaning) assertEquals(other.tags, sut.profile.value?.tags)
            val form = sut.profileEditBase()
            copy = other
            if ("another load" in opened) sut.loadProfile()
            isOffline = false
            sut.saveProfile("Edited", "", emptyList(), form.profile?.tags.orEmpty(), null, form).getOrThrow()
            runCurrent()
            cleaning.release.complete(Unit)

            assertEquals("Edited" to listOf("other"), copy?.run { name to tags })
            assertEquals("Edited" to listOf("other"), sut.profile.value?.run { name to tags })
        }
    }

    @Test
    fun `createIdentity fails once its sign-in ended while the photo went out`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        profileSetupPending.value = true
        stubPubkyApp(mutableListOf())
        val uploading = Held()
        whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.doSuspendableAnswer {
            uploading.started.complete(Unit)
            uploading.release.await()
            "pubky://avatar"
        }

        val creation = async { sut.createIdentity("Test", "", emptyList(), emptyList(), byteArrayOf(1)) }
        uploading.started.await()
        assertTrue(sut.signOut().isSuccess)
        uploading.release.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, creation.await().exceptionOrNull())
    }

    @Test
    fun `createIdentity tells a tag error only while the save with the photo leaves it`() = test {
        listOf(true, false).forEachCase({ "Repaired: $it" }) { isRepaired ->
            resetForCase()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            profileSetupPending.value = true
            val steps = mutableListOf<String>()
            stubPubkyApp(steps)
            whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
                if (isRepaired && steps.size > 1) Unit else throw TestAppError("offline")
            }

            val result = sut.createIdentity("Test", "", emptyList(), listOf("vip"), byteArrayOf(1))

            assertEquals(isRepaired, result.isSuccess)
            if (!isRepaired) assertIs<PubkyProfileTagsNotSavedError>(result.exceptionOrNull())
            assertEquals("pubky://avatar", sut.profile.value?.imageUrl)
            assertEquals(if (isRepaired) listOf("vip") else emptyList(), sut.profile.value?.tags)
        }
    }

    @Test
    fun `createIdentity restores a profile with a new photo in one save`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        val restored = checkNotNull(sut.fetchRemoteProfile(VALID_SELF_KEY).getOrThrow())
        val steps = mutableListOf<String>()
        stubPubkyApp(steps, stored = createSnapshot(VALID_SELF_KEY, createPubkyProfile()))

        val result = sut.createIdentity("Renamed", restored.bio, restored.links, restored.tags, byteArrayOf(1))

        assertTrue(result.isSuccess)
        assertEquals(listOf("upload", "save pubky://avatar"), steps)
        assertEquals("pubky://avatar", sut.profile.value?.imageUrl)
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

        val result = sut.createIdentity("New", "", emptyList(), emptyList(), null)

        assertTrue(result.isSuccess, result.exceptionOrNull().toString())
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
        val refresh = async { sut.refreshSessionIfPossible(checkNotNull(sut.currentSignIn())) }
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
        stubSeedPubky()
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
    fun `a profile save that outlasts its sign-in leaves the next session's revision alone`() = test {
        val store = stubGatedPubkyStore()
        val publish = holdProfilePublish { createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "New")) }
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        val save = async { saveNewProfile() }
        publish.started.await()

        switchToContactB()
        advanceUntilIdle()
        publish.release.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, save.await().exceptionOrNull())
        assertEquals("revision-Test", sut.profileEditBase().revision)
        assertFalse(VALID_SELF_KEY in store.data.pubkyAppProfileOwners)
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), eq(VALID_SELF_KEY)) }
    }

    @Test
    fun `a profile save begun signed out reports the sign-out`() = test {
        assertEquals(PubkyContactError.SignInChanged, saveNewProfile().exceptionOrNull())
    }

    @Test
    fun `a profile save overtaken in pubky app after its sign-in ended leaves the next session alone`() = test {
        val publish = holdProfilePublish { throw PubkyException.ConcurrentUpdate("Pubky profile changed") }
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        val save = async { saveNewProfile() }
        publish.started.await()

        switchToContactB()
        advanceUntilIdle()
        clearInvocations(pubkyService)
        publish.release.complete(Unit)
        val result = save.await()
        advanceUntilIdle()

        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertEquals("revision-Test", sut.profileEditBase().revision)
        verifyBlocking(pubkyService, never()) { fetchPubkyProfileWithRevision(any()) }
    }

    @Test
    fun `a profile save refused for its session after its sign-in ended refreshes no session`() = test {
        val publish = holdProfilePublish { throw AppError(PubkyException.Identity("Missing capabilities")) }
        authenticateForTesting(publicKey = VALID_SELF_KEY, profileName = "Old")
        val save = async { saveNewProfile() }
        publish.started.await()

        switchToContactB()
        advanceUntilIdle()
        clearInvocations(pubkyService)
        publish.release.complete(Unit)

        assertEquals(PubkyContactError.SignInChanged, save.await().exceptionOrNull())
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { publishPubkyProfile(any(), anyOrNull(), any()) }
    }

    @Test
    fun `an avatar upload begun signed out reports the sign-out`() = test {
        assertEquals(PubkyContactError.SignInChanged, sut.uploadAvatar(byteArrayOf(1)).exceptionOrNull())
        verifyBlocking(pubkyService, never()) { uploadPubkyAppAvatar(any(), any(), any()) }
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
        // Both tries share the time for sending to the contacts.
        inOrder(paykitWalletService) {
            verify(paykitWalletService).allowDeletionSend()
            verify(paykitWalletService, times(2)).deleteAllContacts(any(), any())
        }
        verify(paykitWalletService).allowDeletionSend()
    }

    @Test
    fun `a profile deletion stays under way while the session is refreshed for another try, until that ended`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)))
            .thenAnswer { throw TestAppError("Expired") }
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val refreshing = CompletableDeferred<Unit>()
        val finishRefresh = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn(secretKey)).doSuspendableAnswer {
            refreshing.complete(Unit)
            finishRefresh.await()
        }

        val deletion = async { sut.deleteProfileWithSessionRetry() }
        refreshing.await()
        val isDeletingMeanwhile = sut.isDeletingProfile()
        finishRefresh.complete(Unit)

        assertTrue(deletion.await().isFailure)
        assertTrue(isDeletingMeanwhile)
        verifyBlocking(pubkyService, times(2)) { deletePubkyProfile(any(), eq(VALID_SELF_KEY)) }
        assertFalse(sut.isDeletingProfile())
    }

    @Test
    fun `a profile deletion cancelled while the session is refreshed is under way no more`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)))
            .thenAnswer { throw TestAppError("Expired") }
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        val refreshing = CompletableDeferred<Unit>()
        whenever(pubkyService.signIn(secretKey)).doSuspendableAnswer {
            refreshing.complete(Unit)
            awaitCancellation()
        }

        val deletion = async { sut.deleteProfileWithSessionRetry() }
        refreshing.await()
        deletion.cancelAndJoin()

        assertFalse(sut.isDeletingProfile())
    }

    @Test
    fun `a profile deletion ends the subscriptions as the user was told, also with a fresh session`() = test {
        val secretKey = "local_secret"
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(secretKey)
        whenever(pubkyService.deletePubkyProfile(any(), eq(VALID_SELF_KEY)))
            .thenAnswer { throw TestAppError("Expired") }.thenReturn(Unit)
        whenever(pubkyService.signIn(secretKey)).thenReturn(Unit)
        whenever(pubkyService.publicKeyFromSecret(secretKey)).thenReturn(VALID_SELF_KEY.removePrefix("pubky"))
        openWallet()
        whenever(paykitWalletService.canOpen()).thenReturn(true)

        assertTrue(sut.deleteProfileWithSessionRetry(endsSubscriptions = true).isSuccess)

        verify(paykitWalletService, times(2)).requireDeletableProfile(endsSubscriptions = true)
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
    fun `a saved session is awaited until it is restored, refused or given up, not while there is no answer`() = test {
        val offline = PubkyException.ConcurrentUpdate("Locked")
        listOf("restored", "refused", "sign out", "wipe").forEachCase({ it }) { end ->
            resetForCase()
            val restore = stubSavedSessionRestore()
            val first = CompletableDeferred<String>()
            restore.answer = { first.await() }
            sut = createSut(ioDispatcher = StandardTestDispatcher(testScheduler))
            runCurrent()
            assertTrue(sut.awaitsSession.value)
            first.completeExceptionally(offline)
            runCurrent()
            assertTrue(sut.awaitsSession.value)
            assertFalse(sut.isRestoringSession.value)

            when (end) {
                "restored" -> {
                    restore.answer = { VALID_SELF_KEY }
                    assertTrue(sut.restoreSessionIfNeeded())
                }

                "refused" -> {
                    restore.answer = { throw TestAppError("Revoked") }
                    assertFalse(sut.restoreSessionIfNeeded())
                }

                "sign out" -> sut.signOut().getOrThrow()
                "wipe" -> sut.wipeLocalState()
            }

            assertFalse(sut.awaitsSession.value)
        }
    }

    @Test
    fun `without a saved session none is awaited`() = test {
        assertFalse(sut.awaitsSession.value)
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
    fun `deferred restoration retries after a second and then every five`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PubkyException.ConcurrentUpdate("Locked") }
        sut.initialize()
        clearInvocations(pubkyService)

        val retry = launch { sut.retryDeferredSessionRestoration() }
        advanceTimeBy(1.seconds)
        runCurrent()
        verify(pubkyService).importSession("saved_session")
        advanceTimeBy(4.seconds)
        runCurrent()
        verify(pubkyService).importSession("saved_session")
        advanceTimeBy(1.seconds)
        runCurrent()
        verify(pubkyService, times(2)).importSession("saved_session")
        retry.cancelAndJoin()
    }

    @Test
    fun `the paykit wallet waits for a deferred restoration instead of signing in`() = test {
        val restore = stubSavedSessionRestore()
        restore.answer = { throw PubkyException.Transport("Offline") }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn("own_secret")
        whenever(paykitWalletService.ringManagedPubky()).thenReturn(null)
        var session: String? = null
        whenever(pubkyService.currentPublicKey()).thenAnswer { session }
        whenever(pubkyService.ensureDispatchSession("own_secret")).thenAnswer {
            checkNotNull(session) { "No Pubky session to extend" }
            false
        }
        sut.initialize()
        assertTrue(sut.awaitsSession.value)

        assertTrue(sut.ensureDispatchSession("own_secret") { true }.isFailure)
        assertTrue(sut.awaitsSession.value)

        restore.answer = { VALID_SELF_KEY.also { session = it } }
        assertTrue(sut.restoreSessionIfNeeded())
        assertTrue(sut.ensureDispatchSession("own_secret") { true }.isSuccess)
        assertEquals(VALID_SELF_KEY, sut.publicKey.value)
        // The saved session stays the only one.
        verifyBlocking(pubkyService, never()) { signIn(any()) }
        verifyBlocking(pubkyService, never()) { signInForDispatch(any()) }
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
        sut.completeRingAdoption()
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
        stubSeedPubky()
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
        val result = sut.updateContact(signIn, VALID_CONTACT_KEY_A, "Alice", "", null, emptyList(), listOf("Friend"))

        assertFalse(sut.isCurrent(signIn))
        assertEquals(PubkyContactError.SignInChanged, result.exceptionOrNull())
        assertEquals(emptyMap(), store.data.contactEdits)
    }

    @Test
    fun `uploadAvatar should publish avatar through Paykit SDK`() = test {
        val session = "test_session"
        val currentPublicKey = "pubkyalice"
        whenever(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)).thenReturn(session)
        whenever(pubkyService.uploadPubkyAppAvatar(any(), any(), any())).thenReturn("pubky://avatar")

        authenticateForTesting(publicKey = currentPublicKey, secret = session, profileName = "Alice")

        val result = sut.uploadAvatar(byteArrayOf(1, 2, 3), signIn = sut.currentSignIn())

        assertTrue(result.isSuccess)
        assertEquals("pubky://avatar", result.getOrNull())
        verifyBlocking(pubkyService) { uploadPubkyAppAvatar(any(), any(), any()) }
    }

    /**
     * A pubky.app with the profile [stored], which takes an avatar only for a profile it has and a save only at its
     * last revision. [steps] gets what it took; an "upload", or the "save" of an uploaded avatar, fails as [failing].
     */
    private fun stubPubkyApp(
        steps: MutableList<String>,
        failing: String? = null,
        stored: PubkyProfileSnapshot? = null,
    ) {
        var current = stored
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }.thenAnswer {
            val update = it.getArgument<PubkyProfileUpdate>(0)
            val known = current?.profile
            if (it.getArgument<String?>(1) != current?.revision || (failing == "save" && update.image != null)) {
                throw PubkyException.ConcurrentUpdate("Pubky profile changed")
            }
            steps += "save ${update.image}"
            PubkyProfileSnapshot(
                publicKey = VALID_SELF_KEY,
                profile = SdkPubkyProfile(
                    name = update.name ?: known?.name.orEmpty(),
                    bio = update.bio ?: known?.bio,
                    image = (update.image ?: known?.image)?.ifEmpty { null },
                    links = update.links ?: known?.links,
                    status = null,
                ),
                revision = "revision-${steps.size}",
                fetchedAt = "0",
            ).also { saved -> current = saved }
        }
        whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.thenAnswer {
            steps += "upload"
            if (current == null) throw PubkyException.InvalidInput("publish the Pubky app profile before its avatar")
            if (failing == "upload") throw TestAppError("offline")
            "pubky://avatar"
        }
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
    fun `saveProfile records the avatar move before it creates the pubky app profile`() = test {
        val store = stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        // Only the copy is left, which a load then doesn't move by itself.
        deletedProfile.value = VALID_SELF_KEY
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(null)
        val photo = "pubky://self/pub/paykit/blobs/avatar.jpg"
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
            .thenReturn(createProfileCopy("Test", image = photo))
        sut.loadProfile()
        assertEquals(emptySet(), store.value.pubkyAppAvatarPending)
        var pendingAtCreate: Set<String>? = null
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }.doSuspendableAnswer {
            pendingAtCreate = store.value.pubkyAppAvatarPending
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Test"))
        }

        sut.saveProfile("Test", "", emptyList(), emptyList(), photo).getOrThrow()

        assertEquals(setOf(VALID_SELF_KEY), pendingAtCreate)
        assertEquals(setOf(VALID_SELF_KEY), store.value.pubkyAppAvatarPending)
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
    fun `loadProfile moves a pending avatar that is not in the copy any more`() = test {
        val photo = "pubky://self/pub/paykit/blobs/avatar.jpg"
        listOf(false to false, false to true, true to false, true to true)
            .forEachCase({ "restarted: ${it.first}, copy unread: ${it.second}" }) { (isRestarted, isUnread) ->
                resetForCase()
                val store = stubStoredPubky()
                authenticateForTesting(publicKey = VALID_SELF_KEY)
                // As an earlier version left it, without the avatar.
                store.value = PubkyStoreData(
                    pubkyAppProfileOwners = setOf(VALID_SELF_KEY),
                    pubkyAppAvatarPending = setOf(VALID_SELF_KEY),
                )
                var copy: () -> PubkyProfileData = { createProfileCopy("Test", image = photo) }
                whenever { pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY) }.doSuspendableAnswer { copy() }
                var file: () -> ByteArray = { throw TestAppError("offline") }
                whenever { pubkyService.fetchFile(eq(photo), any()) }.doSuspendableAnswer { file() }
                whenever { pubkyService.uploadPubkyAppAvatar(any(), any(), any()) }.thenReturn("pubky://avatar")
                whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }
                    .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(image = "pubky://avatar")))
                sut.loadProfile()
                assertEquals(photo, sut.profile.value?.imageUrl)

                copy = { if (isUnread) throw TestAppError("offline") else createProfileCopy("Test") }
                if (isRestarted) {
                    sut = createSut()
                    authenticateForTesting(publicKey = VALID_SELF_KEY)
                }
                sut.loadProfile()
                assertEquals(photo, sut.profile.value?.imageUrl)
                file = { byteArrayOf(1) }
                sut.loadProfile()

                assertEquals("pubky://avatar", sut.profile.value?.imageUrl)
                assertEquals(emptySet(), store.value.pubkyAppAvatarPending)
                assertEquals(emptyMap(), store.value.pubkyAppAvatarUris)
            }
    }

    @Test
    fun `a pending avatar is forgotten once its profile may be gone`() = test {
        listOf("deleted here", "deleted elsewhere").forEachCase({ it }) { how ->
            resetForCase()
            val store = stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            store.value = PubkyStoreData(
                pubkyAppProfileOwners = setOf(VALID_SELF_KEY),
                pubkyAppAvatarPending = setOf(VALID_SELF_KEY),
                pubkyAppAvatarUris = mapOf(VALID_SELF_KEY to "pubky://self/pub/paykit/blobs/avatar.jpg"),
            )
            if (how == "deleted here") {
                whenever { pubkyService.deletePubkyProfile(any(), any()) }.thenAnswer { throw TestAppError("offline") }
                assertTrue(sut.deleteProfile().isFailure)
            } else {
                whenever { pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY) }.thenReturn(null)
                sut.loadProfile()
            }

            assertEquals(emptyMap(), store.value.pubkyAppAvatarUris)
            // A copy that stays still has the avatar.
            assertEquals(setOf(VALID_SELF_KEY), store.value.pubkyAppAvatarPending)
        }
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
    fun `a load keeps the tags another phone saves between its two reads`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("old"))
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            Unit
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            copy = PubkyProfileData(name = "Renamed", bio = "", tags = listOf("new"))
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed"))
        }

        sut.loadProfile()

        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
        assertEquals("Renamed" to listOf("new"), sut.profile.value?.let { it.name to it.tags })

        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Again")))
        val tags = checkNotNull(sut.profile.value).tags
        sut.saveProfile(name = "Again", bio = "", links = emptyList(), tags = tags, imageUrl = null).getOrThrow()

        assertEquals("Again" to listOf("new"), copy.name to copy.tags)
    }

    @Test
    fun `a rename keeps the first tag another phone saved while a known profile loaded again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy: PubkyProfileData? = null
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            Unit
        }
        val snapshot = createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed"))
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenReturn(snapshot)
        sut.loadProfile()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            copy = PubkyProfileData(name = "Renamed", bio = "", tags = listOf("new"))
            snapshot
        }
        sut.loadProfile()

        stubRename()
        val tags = checkNotNull(sut.profile.value).tags
        sut.saveProfile(name = "Again", bio = "", links = emptyList(), tags = tags, imageUrl = null).getOrThrow()
        runCurrent()

        assertEquals("Again" to listOf("new"), copy?.name to copy?.tags)
    }

    @Test
    fun `a save changes only the tags its form changed`() = test {
        val opened = listOf("a", "b", "b", "c")
        // The tags stored by the time of the save, those of its form, and those stored after it.
        val cases = listOf(
            Triple(listOf("a", "c", "d"), opened, listOf("a", "c", "d")),
            Triple(listOf("a", "c", "d"), listOf("a", "b", "e"), listOf("a", "d", "b", "e")),
            Triple(opened, listOf("c", "b", "a"), listOf("c", "b", "a")),
        )
        for ((stored, tags, expected) in cases) {
            resetForCase()
            stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = opened)
            stubCopy(read = { copy }, write = { copy = it })
            sut.loadProfile()
            val base = sut.profileEditBase()
            copy = copy.copy(tags = stored)

            stubRename()
            sut.saveProfile("Again", "", emptyList(), tags, imageUrl = null, editBase = base).getOrThrow()
            runCurrent()

            assertEquals("Again" to expected, copy.name to copy.tags)
            assertEquals(expected, sut.profile.value?.tags)
        }
    }

    @Test
    fun `a rename keeps a tag another phone added after a save that wrote no tags`() = test {
        for (isUnreadAtOpening in listOf(true, false)) {
            resetForCase()
            checkRenameAfterUnreadSave(isUnreadAtOpening, hasLostSave = false)
        }
        val refusals = listOf(
            PubkyProfileIdentityChangedError(),
            PubkyException.Refused("refused"),
            PubkyException.WriteFailed("Server responded with an error: 429 Too Many Requests - slow down"),
            PubkyException.WriteFailed("Server responded with an error: 507 Insufficient Storage - full"),
        )
        for (refusal in refusals) {
            resetForCase()
            checkRenameAfterUnreadSave(isUnreadAtOpening = false, hasLostSave = false, refusal = refusal)
        }
        resetForCase()
        val unsent = PubkyException.Transport("check Pubky session (request timeout)")
        checkRenameAfterUnreadSave(isUnreadAtOpening = true, hasLostSave = false, refusal = unsent)
    }

    @Test
    fun `a rename after a lost answer and a failed read takes out only the tag that can be stored`() = test {
        for (isUnreadAtOpening in listOf(true, false)) {
            resetForCase()
            checkRenameAfterUnreadSave(isUnreadAtOpening, hasLostSave = true)
        }
    }

    // A save adds "new" but can't read the stored tags, or its write stores nothing. The form takes it out again and
    // another phone adds it.
    private suspend fun TestScope.checkRenameAfterUnreadSave(
        isUnreadAtOpening: Boolean,
        hasLostSave: Boolean,
        refusal: Throwable? = null,
    ) {
        stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("old"))
        var isOffline = isUnreadAtOpening
        var isAnswerLost = false
        var writeRefusal: Throwable? = null
        // Neither tells whether the write was stored: an answer without a status, and a server's own failure.
        val lostReason = if (isUnreadAtOpening) "timeout" else "Server responded with an error: 500 Server Error"
        stubCopy(
            read = { if (isOffline) throw TestAppError("offline") else copy },
            write = {
                writeRefusal?.let { error -> throw AppError(error) }
                copy = it
                if (isAnswerLost) throw AppError(PubkyException.WriteFailed(lostReason))
            },
        )
        sut.loadProfile()
        var base = sut.profileEditBase()
        val opened = checkNotNull(base.profile).tags
        stubRename()
        if (hasLostSave) {
            isOffline = false
            isAnswerLost = true
            base = failedTagSave(opened + "lost", base)
            isAnswerLost = false
            assertTrue("lost" in copy.tags.orEmpty())
        }
        isOffline = refusal == null
        writeRefusal = refusal
        base = failedTagSave(opened + "new", base)
        isOffline = false
        writeRefusal = null
        copy = copy.copy(tags = copy.tags.orEmpty() + "new")

        sut.saveProfile("Again", "", emptyList(), opened, imageUrl = null, editBase = base).getOrThrow()
        runCurrent()

        assertEquals("Again" to listOf("old", "new"), copy.name to copy.tags)
    }

    @Test
    fun `a saved profile has the tags its save stored`() = test {
        stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("old", "gone"))
        stubCopy(read = { copy }, write = { copy = it })
        sut.loadProfile()
        val opened = sut.profileEditBase()
        copy = copy.copy(tags = listOf("old", "theirs"))
        stubRename()

        sut.saveProfile("Again", "", emptyList(), listOf("old", "gone", "mine"), null, opened).getOrThrow()

        assertEquals(listOf("old", "theirs", "mine"), copy.tags)
        assertEquals(copy.tags, sut.profile.value?.tags)
        val base = sut.profileEditBase()
        assertEquals(copy.tags, base.profile?.tags)
        val again = checkNotNull(base.profile).tags + "gone"
        sut.saveProfile("Again", "", emptyList(), again, imageUrl = null, editBase = base).getOrThrow()
        assertEquals(listOf("old", "theirs", "mine", "gone"), copy.tags)
    }

    @Test
    fun `a retry takes out a copy of a tag that a lost save can have stored`() = test {
        stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("a", "b", "b"))
        var isAnswerLost = true
        stubCopy(
            read = { copy },
            write = {
                copy = it
                if (isAnswerLost) throw TestAppError("timeout")
            },
        )
        sut.loadProfile()
        stubRename()
        val base = failedTagSave(listOf("b", "b"), sut.profileEditBase())
        assertEquals(listOf("b", "b"), copy.tags)
        isAnswerLost = false

        sut.saveProfile("Again", "", emptyList(), listOf("b"), imageUrl = null, editBase = base).getOrThrow()
        runCurrent()

        assertEquals(listOf("b"), copy.tags)
    }

    @Test
    fun `a save takes out one copy of a tag and keeps one another phone added`() = test {
        stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("b", "b"))
        stubCopy(read = { copy }, write = { copy = it })
        sut.loadProfile()
        val opened = sut.profileEditBase()
        copy = copy.copy(tags = listOf("b", "b", "c"))
        stubRename()

        sut.saveProfile("Again", "", emptyList(), listOf("b"), imageUrl = null, editBase = opened).getOrThrow()
        runCurrent()

        assertEquals(listOf("c", "b"), copy.tags)
    }

    @Test
    fun `a tag another phone removed can be added again after a rename`() = test {
        stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("old", "gone"))
        stubCopy(read = { copy }, write = { copy = it })
        sut.loadProfile()
        val opened = sut.profileEditBase()
        copy = copy.copy(tags = listOf("old"))
        stubRename()

        val shown = listOf("old", "gone")
        sut.saveProfile("Again", "", emptyList(), shown, imageUrl = null, editBase = opened).getOrThrow()
        runCurrent()
        val base = sut.profileEditBase()
        val tags = checkNotNull(base.profile).tags + "gone"
        sut.saveProfile("Again", "", emptyList(), tags, imageUrl = null, editBase = base).getOrThrow()

        assertEquals(listOf("old", "gone"), copy.tags)
    }

    @Test
    fun `a profile loaded before a save's copy write ends is left as loaded`() = test {
        val gate = stubGatedRename()
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Again")))
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
            .thenReturn(PubkyProfileData(name = "Again", bio = "", tags = listOf("newer")))
        sut.loadProfile()

        gate.complete(Unit)
        runCurrent()

        assertEquals(listOf("newer"), sut.profile.value?.tags)
    }

    @Test
    fun `a later save isn't overwritten by an earlier save's copy write`() = test {
        val gate = stubGatedRename()
        val base = sut.profileEditBase()
        val tags = checkNotNull(base.profile).tags + "mine"
        val later = async { sut.saveProfile("Again", "", emptyList(), tags, imageUrl = null, editBase = base) }

        gate.complete(Unit)
        later.await().getOrThrow()
        runCurrent()

        assertEquals(listOf("old", "mine"), sut.profile.value?.tags)
    }

    // A rename whose copy write, which drops the tag another phone removed, waits for the returned gate.
    private suspend fun TestScope.stubGatedRename(): CompletableDeferred<Unit> {
        stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("old", "gone"))
        val gate = CompletableDeferred<Unit>()
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).doSuspendableAnswer {
            gate.await()
            copy = it.getArgument(0)
        }
        sut.loadProfile()
        val opened = sut.profileEditBase()
        copy = copy.copy(tags = listOf("old"))
        stubRename()
        val shown = listOf("old", "gone")
        sut.saveProfile("Again", "", emptyList(), shown, imageUrl = null, editBase = opened).getOrThrow()
        runCurrent()
        return gate
    }

    @Test
    fun `a save that can't read the stored tags writes none and reports only a change`() = test {
        val old = listOf("old")
        val cases = listOf(
            Triple(old, emptySet<String>(), false),
            Triple(emptyList<String>(), emptySet<String>(), true),
            Triple(old, setOf("new"), true),
        )
        for ((tags, tried, isReported) in cases) {
            resetForCase()
            stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = old)
            var isOffline = false
            stubCopy(read = { if (isOffline) throw TestAppError("offline") else copy }, write = { copy = it })
            sut.loadProfile()
            val base = sut.profileEditBase().copy(triedTags = tried)
            isOffline = true

            stubRename()
            val saved = sut.saveProfile("Again", "", emptyList(), tags, imageUrl = null, editBase = base)
            runCurrent()

            if (isReported) assertIs<PubkyProfileTagsNotSavedError>(saved.exceptionOrNull()) else saved.getOrThrow()
            assertEquals("Test" to old, copy.name to copy.tags)
        }
    }

    // The first try fails, though its tags can be stored, and another phone adds "theirs" before the next one.
    @Test
    fun `a retry keeps the tags another phone added`() = test {
        val tried = listOf("old", "new")
        val cases = listOf(
            Triple(false, tried to tried, listOf("old", "theirs", "new")),
            Triple(true, tried to tried, listOf("old", "theirs", "new")),
            Triple(true, tried to listOf("old"), listOf("old", "theirs")),
            Triple(true, emptyList<String>() to listOf("old"), listOf("theirs", "old")),
        )
        for ((isStored, tries, expected) in cases) {
            resetForCase()
            stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("old"))
            var isFailing = true
            stubCopy(
                read = { copy },
                write = {
                    if (!isFailing || isStored) copy = it
                    if (isFailing) throw TestAppError("timeout")
                },
            )
            sut.loadProfile()
            stubRename()
            val error = sut.saveProfile("Again", "", emptyList(), tries.first, imageUrl = null).exceptionOrNull()
            val base = assertIs<PubkyProfileTagsNotSavedError>(error).base
            assertEquals(if (isStored) tries.first else listOf("old"), copy.tags)
            copy = copy.copy(tags = copy.tags + "theirs")

            isFailing = false
            sut.saveProfile("Again", "", emptyList(), tries.second, imageUrl = null, editBase = base).getOrThrow()
            runCurrent()

            assertEquals(expected, copy.tags)
        }
    }

    // The first save's tags are stored, the second's aren't, and both fail. Another phone then adds "theirs" and takes
    // out "gone", before the form is saved as it is.
    @Test
    fun `a save after two failed ones stores what the form shows`() = test {
        val cases = listOf(
            FailedSaves(false, listOf("old", "kept", "gone"), listOf("kept", "gone"), listOf("kept", "gone", "old")),
            FailedSaves(false, listOf("kept", "gone"), listOf("kept", "gone", "new"), listOf("kept", "gone")),
            FailedSaves(true, listOf("kept", "gone"), listOf("new"), emptyList()),
        )
        val expected = listOf(listOf("kept", "theirs", "old"), listOf("kept", "theirs"), listOf("kept", "theirs"))
        for ((case, tags) in cases.zip(expected)) {
            resetForCase()
            stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = case.stored)
            var isOffline = case.isUnread
            var isTaken = true
            var isFailing = true
            stubCopy(
                read = { if (isOffline) throw TestAppError("offline") else copy },
                write = {
                    if (isTaken) copy = it
                    if (isFailing) throw TestAppError("timeout")
                },
            )
            sut.loadProfile()
            isOffline = false
            val opened = sut.profileEditBase()
            assertEquals(case.isUnread, opened.tagsUnread)

            stubRename()
            val first = failedTagSave(case.first, opened)
            val taken = copy.tags
            assertEquals(if (case.isUnread) case.stored + case.first else case.first, taken)
            isTaken = false
            val second = failedTagSave(case.second, first)
            assertEquals(taken, copy.tags)
            copy = copy.copy(tags = copy.tags - "gone" + "theirs")

            isTaken = true
            isFailing = false
            sut.saveProfile("Again", "", emptyList(), case.second, imageUrl = null, editBase = second).getOrThrow()
            runCurrent()

            assertEquals(tags, copy.tags)
        }
    }

    // The form showed the tags, a load since then couldn't read them, and another phone changed them too.
    @Test
    fun `a save after a failed read still goes by the tags its form showed`() = test {
        val shown = listOf("work", "kept")
        val cases = listOf(
            Triple(listOf("kept"), shown + "theirs", listOf("kept", "theirs")),
            Triple(shown, listOf("kept"), listOf("kept")),
            Triple(shown, null, shown),
        )
        for ((tags, elsewhere, expected) in cases) {
            resetForCase()
            stubStoredPubky()
            authenticateForTesting(publicKey = VALID_SELF_KEY)
            var copy: PubkyProfileData? = PubkyProfileData(name = "Test", bio = "", image = null, tags = shown)
            var isOffline = false
            whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY))
                .thenAnswer { if (isOffline) throw TestAppError("offline") else copy }
            whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
                copy = it.getArgument(0)
                Unit
            }
            sut.loadProfile()
            val opened = sut.profileEditBase()
            assertEquals(shown, opened.profile?.tags)
            isOffline = true
            sut.loadProfile()
            assertTrue(sut.profileEditBase().tagsUnread)
            isOffline = false
            copy = elsewhere?.let { PubkyProfileData(name = "Test", bio = "", image = null, tags = it) }

            stubRename()
            sut.saveProfile("Again", "", emptyList(), tags, imageUrl = null, editBase = opened).getOrThrow()
            runCurrent()

            assertEquals(expected, copy?.tags)
        }
    }

    private class FailedSaves(
        val isUnread: Boolean,
        val stored: List<String>,
        val first: List<String>,
        val second: List<String>,
    )

    private suspend fun failedTagSave(tags: List<String>, base: ProfileEditBase): ProfileEditBase {
        val saved = sut.saveProfile("Again", "", emptyList(), tags, imageUrl = null, editBase = base)
        return assertIs<PubkyProfileTagsNotSavedError>(saved.exceptionOrNull()).base
    }

    // pubky.app has none of a profile that is only in Bitkit's copy, whose last tag the form takes out.
    @Test
    fun `a tag taken out of a profile that is only in Bitkit's copy is told when it isn't stored`() = test {
        stubStoredPubky()
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", image = null, tags = listOf("friend", "work"))
        var isFailing = true
        stubCopy(
            read = { copy },
            write = {
                if (isFailing) throw TestAppError("offline")
                copy = it
            },
        )
        stubRename()
        val shown = checkNotNull(sut.profile.value).copy(tags = copy.tags)
        val opened = ProfileEditBase(shown, revision = null, signIn = sut.profileEditBase().signIn)

        val base = failedTagSave(emptyList(), opened)
        assertEquals(copy.tags, base.profile?.tags)
        assertEquals(setOf("friend", "work"), base.triedTags)

        isFailing = false
        sut.saveProfile("Again", "", emptyList(), emptyList(), imageUrl = null, editBase = base).getOrThrow()
        runCurrent()
        assertEquals(emptyList(), copy.tags)
    }

    private suspend fun stubCopy(read: () -> PubkyProfileData, write: (PubkyProfileData) -> Unit) {
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { read() }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer { write(it.getArgument(0)) }
    }

    private fun stubRename() {
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Again")))
    }

    @Test
    fun `a load updates a profile copy that is unchanged`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("old"))
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            Unit
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed")))

        sut.loadProfile()

        assertEquals("Renamed" to listOf("old"), copy.name to copy.tags)
        assertFalse(sut.profileEditBase().tagsUnread)
    }

    @Test
    fun `a load shows the tags of a profile copy saved after it found none`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy: PubkyProfileData? = null
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            copy = PubkyProfileData(name = "Renamed", bio = "", tags = listOf("work"))
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed"))
        }

        sut.loadProfile()

        assertEquals(listOf("work"), sut.profile.value?.tags)
        assertFalse(sut.profileEditBase().tagsUnread)
    }

    @Test
    fun `a load does not write over a profile copy that only its second look found`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy: PubkyProfileData? = null
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            copy = PubkyProfileData(name = "Newer", bio = "", tags = listOf("work"))
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed"))
        }

        sut.loadProfile()

        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
        assertEquals(listOf("work"), sut.profile.value?.tags)
    }

    @Test
    fun `a rename after a load that found no profile copy keeps the tags another phone saved`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy: PubkyProfileData? = null
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer { copy }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            Unit
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed")))
        sut.loadProfile()
        assertTrue(sut.profileEditBase().tagsUnread)
        copy = PubkyProfileData(name = "Renamed", bio = "", tags = listOf("work"))
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Again")))

        sut.saveProfile(name = "Again", bio = "", links = emptyList(), tags = emptyList(), imageUrl = null).getOrThrow()
        runCurrent()

        assertEquals("Again" to listOf("work"), copy?.let { it.name to it.tags })
    }

    @Test
    fun `a profile without a copy has its tags read once it is loaded again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var reads = 0
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
            reads++
            null
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed")))
        sut.loadProfile()
        assertTrue(sut.profileEditBase().tagsUnread)

        sut.loadProfile()

        assertFalse(sut.profileEditBase().tagsUnread)
        assertEquals(3, reads)
    }

    @Test
    fun `a load writes no profile copy when it cannot read it again`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var reads = 0
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
            if (++reads > 1) throw TestAppError("offline")
            PubkyProfileData(name = "Test", bio = "", tags = listOf("old"))
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY))
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed")))

        sut.loadProfile()

        assertEquals(2, reads)
        verifyBlocking(pubkyService, never()) { publishBitkitProfileCopy(any(), any()) }
        assertEquals(emptyList(), sut.profile.value?.tags)
        assertTrue(sut.profileEditBase().tagsUnread)
    }

    @Test
    fun `a rename after a load that could not read the copy again keeps the tags another phone saved`() = test {
        authenticateForTesting(publicKey = VALID_SELF_KEY)
        var copy = PubkyProfileData(name = "Test", bio = "", tags = listOf("old", "kept"))
        var isOffline = false
        whenever(pubkyService.fetchBitkitProfileCopy(VALID_SELF_KEY)).thenAnswer {
            if (isOffline) throw TestAppError("offline")
            copy
        }
        whenever(pubkyService.publishBitkitProfileCopy(any(), any())).thenAnswer {
            copy = it.getArgument(0)
            Unit
        }
        whenever(pubkyService.fetchPubkyProfileWithRevision(VALID_SELF_KEY)).thenAnswer {
            // Another phone removes a tag and adds one, and this one can't read that.
            copy = PubkyProfileData(name = "Renamed", bio = "", tags = listOf("kept", "new"))
            isOffline = true
            createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Renamed"))
        }
        whenever { pubkyService.publishPubkyProfile(any(), anyOrNull(), any()) }
            .thenReturn(createSnapshot(VALID_SELF_KEY, createPubkyProfile(name = "Again")))

        sut.loadProfile()
        isOffline = false
        val tags = checkNotNull(sut.profile.value).tags
        sut.saveProfile(name = "Again", bio = "", links = emptyList(), tags = tags, imageUrl = null).getOrThrow()

        assertEquals("Again" to listOf("kept", "new"), copy.name to copy.tags)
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

    private suspend fun editContact(publicKey: String, name: String, tags: List<String> = emptyList()) {
        val signIn = checkNotNull(sut.currentSignIn())
        sut.updateContact(signIn, publicKey, name, "", null, emptyList(), tags).getOrThrow()
    }

    private fun metadataBackup(
        session: PubkySessionBackupV1? = null,
        overrides: Map<String, PubkyProfileData>? = null,
        edits: PubkyContactEdits? = null,
        ringContacts: Map<String, List<RingContact>>? = null,
        deleted: Map<String, Set<String>>? = null,
    ) = MetadataBackupV1(
        createdAt = 1,
        tagMetadata = emptyList(),
        cache = AppCacheData(),
        pubkySession = session,
        pubkyContactProfileOverrides = overrides,
        pubkyContactEdits = edits,
        pubkyRingContacts = ringContacts,
        pubkyDeletedContacts = deleted,
    )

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
