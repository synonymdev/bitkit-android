package to.bitkit.repositories

import com.google.android.gms.tasks.Task
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import com.synonym.bitkitcore.WakeEnvironment
import com.synonym.bitkitcore.WakeException
import com.synonym.bitkitcore.WakeIdentityProof
import com.synonym.bitkitcore.WakePlatform
import com.synonym.bitkitcore.WakeRegistration
import com.synonym.bitkitcore.WakeRegistrationRequest
import com.synonym.bitkitcore.WakeServerInfo
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.WakeCredentialStore
import to.bitkit.data.WakeRegistrationState
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.json
import to.bitkit.models.NodeLifecycleState
import to.bitkit.services.WakeCredentials
import to.bitkit.services.WakeService
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

@OptIn(ExperimentalTime::class, ExperimentalCoroutinesApi::class)
class WakeRepoTest : BaseUnitTest() {
    companion object {
        private const val GATEWAY_URL = "http://127.0.0.1:9020"
        private const val AUDIENCE = "wake.localhost"
        private const val PUSH_TOKEN = "cKz0-9_aBcDeFgHiJkLmNo"
        private const val NEW_INSTALLATION_ID = "dQw4-9_aBcDeFgHiJkLmNo"
        private const val NODE_ID = "023c72addb4fdf09af94f0c94d7fe92a386a7e70cf8a1d85916386bb2535c7b1b1"
        private const val PUBKY_KEY = "47cz1q7hnqtedgwnxt5k5pz5in1ji5oyx7r9fwr3fsc5ojppftry"
        private const val NOW_SECS = 1_790_000_000L
        private const val MESSAGE = "wake-register-v1"
        private const val LN_SIGNATURE = "ln-signature"
        private const val PK_SIGNATURE = "pk-signature"
        private const val LN_IDENTITY = "ln:$NODE_ID"
        private const val PK_IDENTITY = "pk:$PUBKY_KEY"

        private val ACCEPTED = WakeRegistration(
            deviceId = "device-1",
            identities = listOf(LN_IDENTITY),
            topics = WakeRepo.TOPICS,
            unknownTopics = emptyList(),
            serverTime = NOW_SECS.toULong(),
        )

        private fun lost() = AppError(WakeException.RequestFailed("timed out"))

        private val CREDENTIALS = WakeCredentials(
            installId = "AAAAAAAAAAAAAAAAAAAAAA",
            encryptionSecretKey = "55".repeat(32),
            encryptionPublicKey = "02" + "9a".repeat(32),
            deviceSecret = "wkd_test_secret",
            deviceSecretSha256 = "a4".repeat(32),
        )
    }

    private val wakeService = mock<WakeService>()
    private val wakeConfig = mock<WakeConfig>()
    private val keychain = mock<Keychain>()
    private val lightningRepo = mock<LightningRepo>()
    private val pubkyRepo = mock<PubkyRepo>()
    private val firebaseMessaging = mock<FirebaseMessaging>()
    private val registerTask = mock<Task<Void>> {
        on { isComplete } doReturn true
    }
    private val firebaseInstallations = mock<FirebaseInstallations>()
    private val keychainValues = mutableMapOf<String, String>()
    private val preparedTimestamps = mutableListOf<Long>()
    private val preparedIdentities = mutableListOf<List<String>>()
    private val preparedTokens = mutableListOf<String>()
    private val sentProofs = mutableListOf<List<WakeIdentityProof>>()
    private var nowSecs = NOW_SECS
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(nowSecs)
    }

    private lateinit var sut: WakeRepo

    @Before
    fun setUp() {
        whenever(wakeConfig.gatewayUrl).thenReturn(GATEWAY_URL)
        whenever(wakeConfig.isRegistrationEnabled).thenReturn(true)
        whenever { wakeConfig.isOptedIn() }.thenReturn(true)
        whenever(keychain.loadString(any())).thenAnswer { keychainValues[it.getArgument(0)] }
        whenever { keychain.upsertString(any(), any()) }.thenAnswer {
            keychainValues[it.getArgument(0)] = it.getArgument(1)
            Unit
        }
        whenever { wakeService.generateCredentials() }.thenReturn(CREDENTIALS)
        whenever { wakeService.serverInfo(GATEWAY_URL) }.thenReturn(
            WakeServerInfo(audience = AUDIENCE, serverTime = NOW_SECS.toULong(), version = "1.0.0"),
        )
        whenever { wakeService.prepareRegistration(any(), any(), any(), any(), any(), any()) }.thenAnswer {
            val identities = it.getArgument<List<String>>(3)
            val timestampSecs = it.getArgument<Long>(5)
            preparedIdentities += identities
            preparedTokens += it.getArgument<String>(2)
            preparedTimestamps += timestampSecs
            WakeRegistrationRequest(
                audience = it.getArgument(0),
                app = WakeService.APP,
                installId = CREDENTIALS.installId,
                platform = WakePlatform.FCM,
                environment = WakeEnvironment.PRODUCTION,
                pushToken = it.getArgument(2),
                encryptionPublicKey = CREDENTIALS.encryptionPublicKey,
                secretSha256 = CREDENTIALS.deviceSecretSha256,
                identities = identities,
                topics = it.getArgument(4),
                timestamp = timestampSecs.toULong(),
                message = MESSAGE,
            )
        }
        whenever { wakeService.register(any(), any(), any()) }.thenAnswer {
            val proofs = it.getArgument<List<WakeIdentityProof>>(2)
            sentProofs += proofs
            WakeRegistration(
                deviceId = "device-1",
                identities = proofs.map(WakeIdentityProof::identity),
                topics = WakeRepo.TOPICS,
                unknownTopics = emptyList(),
                serverTime = NOW_SECS.toULong(),
            )
        }
        whenever { wakeService.unregister(any(), any()) }.thenReturn(Unit)
        whenever(lightningRepo.getNodeId()).thenReturn(NODE_ID)
        whenever { lightningRepo.signMessage(MESSAGE) }.thenReturn(Result.success(LN_SIGNATURE))
        whenever { pubkyRepo.wakeIdentity() }.thenReturn(Result.success(null))
        whenever { pubkyRepo.signWakeRegistration(PK_IDENTITY, MESSAGE) }.thenReturn(Result.success(PK_SIGNATURE))
        whenever(firebaseMessaging.register()).thenReturn(registerTask)
        val installationId = installationIdTask(PUSH_TOKEN)
        whenever(firebaseInstallations.id).thenReturn(installationId)
        sut = createSut()
    }

    private fun replaceInstallationIdOnRegister(during: () -> Unit = {}) {
        var current = installationIdTask(PUSH_TOKEN)
        val replaced = installationIdTask(NEW_INSTALLATION_ID)
        whenever(firebaseInstallations.id).thenAnswer { current }
        whenever(firebaseMessaging.register()).thenAnswer {
            current = replaced
            during()
            registerTask
        }
    }

    private fun installationIdTask(installationId: String) = mock<Task<String>> {
        on { isComplete } doReturn true
        on { result } doReturn installationId
    }

    private fun createSut(dispatcher: CoroutineDispatcher = testDispatcher) = WakeRepo(
        ioDispatcher = dispatcher,
        wakeService = wakeService,
        wakeConfig = wakeConfig,
        credentialStore = WakeCredentialStore(dispatcher, keychain, wakeService),
        lightningRepo = lightningRepo,
        pubkyRepo = pubkyRepo,
        firebaseMessaging = firebaseMessaging,
        firebaseInstallations = firebaseInstallations,
        clock = clock,
    )

    @Test
    fun `a wallet without a Pubky identity registers ln alone`() = test {
        val result = sut.syncRegistration().getOrThrow()

        assertEquals(WakeSync.Registered(deviceId = "device-1", unknownTopics = emptyList()), result)
        assertEquals(listOf(listOf(LN_IDENTITY)), preparedIdentities)
        assertEquals(listOf(listOf(WakeIdentityProof(LN_IDENTITY, LN_SIGNATURE))), sentProofs)
        assertTrue(Keychain.Key.WAKE_CREDENTIALS.name in keychainValues, "Credentials are kept for the next launch")
    }

    @Test
    fun `a sync registers with FCM and sends the installation id`() = test {
        sut.syncRegistration().getOrThrow()

        verify(firebaseMessaging).register()
        assertEquals(listOf(PUSH_TOKEN), preparedTokens)
    }

    @Test
    fun `FCM's report of a sync's own register sends nothing again`() = test {
        whenever(firebaseMessaging.register()).thenAnswer {
            sut.onFcmRegistered()
            registerTask
        }

        sut.syncRegistration().getOrThrow()
        advanceUntilIdle()

        assertEquals(listOf(PUSH_TOKEN), preparedTokens)
        verify(firebaseMessaging, times(1)).register()
    }

    @Test
    fun `a sync FCM's report starts sends the installation id without registering again`() = test {
        sut.onFcmRegistered()
        advanceUntilIdle()

        assertEquals(listOf(PUSH_TOKEN), preparedTokens)
        verify(firebaseMessaging, never()).register()
    }

    @Test
    fun `a new installation id from FCM syncs with it`() = test {
        sut.syncRegistration().getOrThrow()

        val rotated = installationIdTask(NEW_INSTALLATION_ID)
        whenever(firebaseInstallations.id).thenReturn(rotated)
        sut.onFcmRegistered()
        advanceUntilIdle()

        assertEquals(listOf(PUSH_TOKEN, NEW_INSTALLATION_ID), preparedTokens)
    }

    @Test
    fun `a sync sends the installation id FCM registered when register replaces it`() = test {
        replaceInstallationIdOnRegister { sut.onFcmRegistered() }

        sut.syncRegistration().getOrThrow()
        advanceUntilIdle()

        assertEquals(listOf(NEW_INSTALLATION_ID), preparedTokens)
    }

    @Test
    fun `FCM's report after a failed register syncs at once`() = test {
        val failedTask = mock<Task<Void>> {
            on { isComplete } doReturn true
            on { exception } doReturn IllegalStateException("SERVICE_NOT_AVAILABLE")
        }
        whenever(firebaseMessaging.register()).thenReturn(failedTask)
        assertTrue(sut.syncRegistration().isFailure)

        sut.onFcmRegistered()
        advanceTimeBy(1.seconds)

        assertEquals(listOf(PUSH_TOKEN), preparedTokens)
    }

    @Test
    fun `a wallet with a Pubky identity registers ln and pk`() = test {
        whenever(pubkyRepo.wakeIdentity()).thenReturn(Result.success(PK_IDENTITY))

        sut.syncRegistration().getOrThrow()

        assertEquals(listOf(listOf(LN_IDENTITY, PK_IDENTITY)), preparedIdentities)
        assertEquals(
            listOf(listOf(WakeIdentityProof(LN_IDENTITY, LN_SIGNATURE), WakeIdentityProof(PK_IDENTITY, PK_SIGNATURE))),
            sentProofs,
        )
    }

    @Test
    fun `registration waits while the Pubky identity cannot be read rather than dropping pk`() = test {
        whenever(pubkyRepo.wakeIdentity()).thenReturn(Result.failure(PubkyIdentityUnavailableError))

        val result = sut.syncRegistration().getOrThrow()

        assertEquals(WakeSync.Waiting, result)
        verify(wakeService, never()).register(any(), any(), any())
    }

    @Test
    fun `registration waits for the node`() = test {
        whenever(lightningRepo.getNodeId()).thenReturn(null)

        assertEquals(WakeSync.Waiting, sut.syncRegistration().getOrThrow())
        verify(wakeService, never()).register(any(), any(), any())
    }

    @Test
    fun `nothing is sent again until something changed`() = test {
        sut.syncRegistration().getOrThrow()

        assertEquals(WakeSync.UpToDate, sut.syncRegistration().getOrThrow())
        assertEquals(WakeSync.UpToDate, createSut().syncRegistration().getOrThrow(), "Across launches")
        val rotated = installationIdTask(NEW_INSTALLATION_ID)
        whenever(firebaseInstallations.id).thenReturn(rotated)
        assertIs<WakeSync.Registered>(sut.syncRegistration().getOrThrow())
        assertEquals(2, sentProofs.size)
    }

    @Test
    fun `a registration is sent again before the gateway retires the device as idle`() = test {
        sut.syncRegistration().getOrThrow()
        // synonymdev/wake retires a device with no accepted push or registration for retention.idle_device_days (270)
        // and then answers 401 to its secret; presence does not count as activity.
        nowSecs += 271.days.inWholeSeconds

        val result = sut.syncRegistration().getOrThrow()

        assertIs<WakeSync.Registered>(result, "Got '$result' 271 days after the only registration")
    }

    @Test
    fun `an unchanged registration is sent again once it reaches its max age, and not before`() = test {
        sut.syncRegistration().getOrThrow()

        nowSecs += WakeRepo.REGISTRATION_MAX_AGE.inWholeSeconds - 1
        assertEquals(WakeSync.UpToDate, sut.syncRegistration().getOrThrow())

        nowSecs += 1
        assertIs<WakeSync.Registered>(sut.syncRegistration().getOrThrow())
        assertEquals(WakeSync.UpToDate, sut.syncRegistration().getOrThrow(), "The age restarts from the new one")
        assertEquals(listOf(NOW_SECS, NOW_SECS + WakeRepo.REGISTRATION_MAX_AGE.inWholeSeconds), preparedTimestamps)
    }

    @Test
    fun `isRegistrationDue sends again from the max age, and once when no time is recorded`() {
        val maxAgeSecs = WakeRepo.REGISTRATION_MAX_AGE.inWholeSeconds
        assertTrue(isRegistrationDue(nowSecs = NOW_SECS, lastSecs = null))
        assertFalse(isRegistrationDue(nowSecs = NOW_SECS, lastSecs = NOW_SECS))
        assertFalse(isRegistrationDue(nowSecs = NOW_SECS, lastSecs = NOW_SECS - maxAgeSecs + 1))
        assertTrue(isRegistrationDue(nowSecs = NOW_SECS, lastSecs = NOW_SECS - maxAgeSecs))
        assertFalse(isRegistrationDue(nowSecs = NOW_SECS, lastSecs = NOW_SECS + 5), "A clock stepped back waits")
    }

    @Test
    fun `each registration is timestamped after the last one, even within the same second`() = test {
        sut.syncRegistration().getOrThrow()
        sut.syncRegistration(force = true).getOrThrow()

        assertEquals(listOf(NOW_SECS, NOW_SECS + 1), preparedTimestamps)
    }

    @Test
    fun `the timestamp stays past the last one across launches and clock steps`() = test {
        keychainValues[Keychain.Key.WAKE_REGISTRATION.name] =
            json.encodeToString(WakeRegistrationState(lastTimestampSecs = NOW_SECS + 5))

        createSut().syncRegistration().getOrThrow()

        assertEquals(listOf(NOW_SECS + 6), preparedTimestamps)
    }

    @Test
    fun `nextRegistrationTimestamp is max of now and last plus one`() {
        assertEquals(NOW_SECS, nextRegistrationTimestamp(nowSecs = NOW_SECS, lastSecs = null))
        assertEquals(NOW_SECS, nextRegistrationTimestamp(nowSecs = NOW_SECS, lastSecs = NOW_SECS - 10))
        assertEquals(NOW_SECS + 1, nextRegistrationTimestamp(nowSecs = NOW_SECS, lastSecs = NOW_SECS))
        assertEquals(NOW_SECS + 6, nextRegistrationTimestamp(nowSecs = NOW_SECS, lastSecs = NOW_SECS + 5))
    }

    @Test
    fun `a stale timestamp is signed again once at the gateway time`() = test {
        val serverTimeSecs = NOW_SECS - 700
        var attempts = 0
        whenever(wakeService.register(any(), any(), any())).thenAnswer {
            attempts++
            if (attempts == 1) {
                throw AppError(
                    WakeException.GatewayRejected(401u, "stale_timestamp", "stale", serverTimeSecs.toULong(), null),
                )
            }
            WakeRegistration("device-1", listOf(LN_IDENTITY), WakeRepo.TOPICS, emptyList(), NOW_SECS.toULong())
        }

        assertIs<WakeSync.Registered>(sut.syncRegistration().getOrThrow())
        assertEquals(listOf(NOW_SECS, serverTimeSecs), preparedTimestamps)
        assertEquals(2, attempts)
    }

    @Test
    fun `other rejections are not retried`() = test {
        var attempts = 0
        whenever(wakeService.register(any(), any(), any())).thenAnswer {
            attempts++
            throw AppError(WakeException.GatewayRejected(409u, "stale_registration", "stale", null, null))
        }

        assertTrue(sut.syncRegistration().isFailure)
        assertEquals(1, attempts)
        assertNull(WakeCredentialStore(testDispatcher, keychain, wakeService).registrationState().fingerprint)
    }

    @Test
    fun `nothing registers unless opted in, and opting out unregisters`() = test {
        whenever(wakeConfig.isOptedIn()).thenReturn(false)
        assertEquals(WakeSync.NotOptedIn, sut.syncRegistration().getOrThrow())
        verify(wakeService, never()).generateCredentials()

        whenever(wakeConfig.isOptedIn()).thenReturn(true)
        sut.syncRegistration().getOrThrow()
        whenever(wakeConfig.isOptedIn()).thenReturn(false)

        assertEquals(WakeSync.Unregistered, sut.syncRegistration().getOrThrow())
        verify(wakeService).unregister(GATEWAY_URL, CREDENTIALS.deviceSecret)

        whenever(wakeConfig.isOptedIn()).thenReturn(true)
        assertIs<WakeSync.Registered>(sut.syncRegistration().getOrThrow(), "Opting in again registers again")
    }

    @Test
    fun `wakes stay off without a gateway and in E2E builds`() = test {
        whenever(wakeConfig.isRegistrationEnabled).thenReturn(false)
        assertEquals(WakeSync.Off, sut.syncRegistration().getOrThrow())

        whenever(wakeConfig.isRegistrationEnabled).thenReturn(true)
        whenever(wakeConfig.gatewayUrl).thenReturn(null)
        assertEquals(WakeSync.Off, sut.syncRegistration().getOrThrow())

        verify(wakeService, never()).generateCredentials()
        verify(wakeService, never()).register(any(), any(), any())
    }

    @Test
    fun `the app lifecycle starts no wake work without a gateway`() = test {
        whenever(wakeConfig.gatewayUrl).thenReturn(null)

        sut.onAppForeground()
        sut.onAppBackground()

        verify(lightningRepo, never()).lightningState
        verify(wakeService, never()).setPresence(any(), any(), any())
        verify(wakeService, never()).clearPresence(any(), any())
    }

    @Test
    fun `unregister revokes the device secret and treats an unknown secret as done`() = test {
        sut.syncRegistration().getOrThrow()
        whenever(wakeService.unregister(any(), any())).thenAnswer {
            throw AppError(WakeException.GatewayRejected(401u, "unauthorized", "unauthorized", null, null))
        }

        assertTrue(sut.unregister().isSuccess)
        verify(wakeService).unregister(GATEWAY_URL, CREDENTIALS.deviceSecret)
    }

    @Test
    fun `a sync that failed for a transient reason is retried until it succeeds`() = test {
        var attempts = 0
        whenever(wakeService.register(any(), any(), any())).thenAnswer {
            attempts++
            when (attempts) {
                1 -> throw lost()
                2 -> throw AppError(WakeException.GatewayRejected(429u, "rate_limited", "later", null, 120uL))
                else -> ACCEPTED
            }
        }

        sut.syncUntilSettled()

        assertEquals(3, attempts)
        assertEquals(150_000L, currentTime, "30 s, then the gateway's 120 s over the doubled 60 s")
        assertEquals(WakeSync.UpToDate, sut.syncRegistration().getOrThrow())
    }

    @Test
    fun `a Retry-After longer than an hour is cut to an hour`() = test {
        var attempts = 0
        whenever(wakeService.register(any(), any(), any())).thenAnswer {
            attempts++
            if (attempts == 1) {
                throw AppError(WakeException.GatewayRejected(503u, "unavailable", "later", null, 86_400uL))
            }
            ACCEPTED
        }

        sut.syncUntilSettled()

        assertEquals(2, attempts)
        assertEquals(WakeRepo.SYNC_RETRY_AFTER_MAX.inWholeMilliseconds, currentTime)
    }

    @Test
    fun `a sync the gateway refuses for good is left to the next change`() = test {
        var attempts = 0
        whenever(wakeService.register(any(), any(), any())).thenAnswer {
            attempts++
            throw AppError(WakeException.GatewayRejected(400u, "invalid_request", "bad", null, null))
        }

        sut.syncUntilSettled()

        assertEquals(1, attempts)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `opting out unregisters a registration whose answer was lost`() = test {
        whenever(wakeService.register(any(), any(), any())).thenAnswer { throw lost() }
        assertTrue(sut.syncRegistration().isFailure)
        whenever(wakeConfig.isOptedIn()).thenReturn(false)

        assertEquals(WakeSync.Unregistered, sut.syncRegistration().getOrThrow())
        verify(wakeService).unregister(GATEWAY_URL, CREDENTIALS.deviceSecret)
        assertEquals(WakeSync.NotOptedIn, sut.syncRegistration().getOrThrow(), "Nothing is left to unregister")
    }

    @Test
    fun `a change whose answer was lost is sent again when it is undone`() = test {
        sut.syncRegistration().getOrThrow()
        whenever(pubkyRepo.wakeIdentity()).thenReturn(Result.success(PK_IDENTITY))
        whenever(wakeService.register(any(), any(), any())).thenAnswer { throw lost() }
        assertTrue(sut.syncRegistration().isFailure)

        whenever(pubkyRepo.wakeIdentity()).thenReturn(Result.success(null))
        whenever(wakeService.register(any(), any(), any())).thenReturn(ACCEPTED)

        assertIs<WakeSync.Registered>(sut.syncRegistration().getOrThrow(), "The gateway may hold the pk change")
        assertEquals(
            listOf(listOf(LN_IDENTITY), listOf(LN_IDENTITY, PK_IDENTITY), listOf(LN_IDENTITY)),
            preparedIdentities,
        )
    }

    @Test
    fun `a registration renews presence while the app is open, and not once it left`() = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever(wakeConfig.optedIn).thenReturn(MutableStateFlow(true))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow<String?>(null))
        whenever { wakeService.setPresence(any(), any(), any()) }.thenReturn(NOW_SECS + 90)
        whenever { wakeService.clearPresence(any(), any()) }.thenReturn(Unit)
        val sut = createSut(dispatcher)
        sut.syncRegistration().getOrThrow()

        sut.onAppForeground()
        runCurrent()
        verify(wakeService, times(1)).setPresence(GATEWAY_URL, CREDENTIALS.deviceSecret, 90)
        sut.syncRegistration(force = true).getOrThrow()
        runCurrent()
        verify(wakeService, times(2)).setPresence(GATEWAY_URL, CREDENTIALS.deviceSecret, 90)

        // A registration asks for a renewal, and the app leaves before the presence loop gets to it.
        launch(dispatcher) {
            sut.syncRegistration(force = true).getOrThrow()
            sut.onAppBackground()
        }
        runCurrent()

        verify(wakeService, times(2)).setPresence(GATEWAY_URL, CREDENTIALS.deviceSecret, 90)
        verify(wakeService).clearPresence(GATEWAY_URL, CREDENTIALS.deviceSecret)
    }

    @Test
    fun `a return to the foreground sends a registration that reached its max age while the app stayed alive`() = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever(wakeConfig.optedIn).thenReturn(MutableStateFlow(true))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow<String?>(null))
        whenever { wakeService.setPresence(any(), any(), any()) }.thenReturn(NOW_SECS + 90)
        whenever { wakeService.clearPresence(any(), any()) }.thenReturn(Unit)
        val sut = createSut(dispatcher)
        val maxAgeSecs = WakeRepo.REGISTRATION_MAX_AGE.inWholeSeconds

        sut.onAppForeground()
        runCurrent()
        assertEquals(listOf(NOW_SECS), preparedTimestamps)

        // The node keeps running in the background, so none of the observed inputs change.
        sut.onAppBackground()
        nowSecs += maxAgeSecs
        sut.onAppForeground()
        runCurrent()
        assertEquals(listOf(NOW_SECS, NOW_SECS + maxAgeSecs), preparedTimestamps)

        sut.onAppBackground()
        sut.onAppForeground()
        runCurrent()
        assertEquals(listOf(NOW_SECS, NOW_SECS + maxAgeSecs), preparedTimestamps, "A fresh one is not sent again")

        sut.onAppBackground()
        runCurrent()
    }

    @Test
    fun `FCM's report of an observer retry waits as long as the gateway asked`() = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever(wakeConfig.optedIn).thenReturn(MutableStateFlow(true))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow<String?>(null))
        whenever(wakeService.setPresence(any(), any(), any())).thenReturn(NOW_SECS + 90)
        whenever(wakeService.clearPresence(any(), any())).thenReturn(Unit)
        var attempts = 0
        whenever(wakeService.register(any(), any(), any())).thenAnswer {
            attempts++
            if (attempts == 1) throw AppError(WakeException.GatewayRejected(429u, "rate_limited", "later", null, 120uL))
            ACCEPTED
        }
        whenever(firebaseMessaging.register()).thenAnswer {
            sut.onFcmRegistered()
            registerTask
        }
        sut = createSut(dispatcher)

        sut.onAppForeground()
        runCurrent()
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(1, attempts, "The gateway asked for 120 s")

        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(2, attempts)

        sut.onAppBackground()
        runCurrent()
    }

    @Test
    fun `a return to the foreground leaves a retry to wait as long as the gateway asked`() = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever(wakeConfig.optedIn).thenReturn(MutableStateFlow(true))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow<String?>(null))
        whenever { wakeService.setPresence(any(), any(), any()) }.thenReturn(NOW_SECS + 90)
        whenever { wakeService.clearPresence(any(), any()) }.thenReturn(Unit)
        var attempts = 0
        whenever(wakeService.register(any(), any(), any())).thenAnswer {
            attempts++
            if (attempts == 1) throw AppError(WakeException.GatewayRejected(429u, "rate_limited", "later", null, 120uL))
            ACCEPTED
        }
        val sut = createSut(dispatcher)

        sut.onAppForeground()
        runCurrent()
        assertEquals(1, attempts)

        advanceTimeBy(60.seconds)
        sut.onAppBackground()
        sut.onAppForeground()
        runCurrent()
        assertEquals(1, attempts, "The gateway asked for 120 s")

        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(2, attempts)

        sut.onAppBackground()
        runCurrent()
    }

    @Test
    fun `presence is renewed and cleared while the answer to an update is lost`() = test {
        val dispatcher = StandardTestDispatcher(testScheduler)
        whenever(lightningRepo.lightningState)
            .thenReturn(MutableStateFlow(LightningState(nodeLifecycleState = NodeLifecycleState.Running)))
        whenever(wakeConfig.optedIn).thenReturn(MutableStateFlow(true))
        whenever(pubkyRepo.publicKey).thenReturn(MutableStateFlow<String?>(null))
        whenever { wakeService.setPresence(any(), any(), any()) }.thenReturn(NOW_SECS + 90)
        whenever { wakeService.clearPresence(any(), any()) }.thenReturn(Unit)
        val sut = createSut(dispatcher)
        sut.syncRegistration().getOrThrow()
        sut.onAppForeground()
        runCurrent()
        whenever(pubkyRepo.wakeIdentity()).thenReturn(Result.success(PK_IDENTITY))
        whenever(wakeService.register(any(), any(), any())).thenAnswer { throw lost() }
        assertTrue(sut.syncRegistration().isFailure)

        advanceTimeBy(WakeRepo.PRESENCE_RENEW_INTERVAL + 1.seconds)
        verify(wakeService, times(2)).setPresence(GATEWAY_URL, CREDENTIALS.deviceSecret, 90)
        sut.onAppBackground()
        runCurrent()

        verify(wakeService).clearPresence(GATEWAY_URL, CREDENTIALS.deviceSecret)
    }

    @Test
    fun `a retry sends the installation id current at that attempt`() = test {
        whenever(wakeService.register(any(), any(), any())).thenAnswer { throw lost() }

        sut.onFcmRegistered()
        advanceTimeBy(WakeRepo.SYNC_RETRY_FIRST + 1.seconds)
        assertEquals(listOf(PUSH_TOKEN, PUSH_TOKEN), preparedTokens)

        val rotated = installationIdTask(NEW_INSTALLATION_ID)
        whenever(firebaseInstallations.id).thenReturn(rotated)
        whenever(wakeService.register(any(), any(), any())).thenReturn(ACCEPTED)
        advanceUntilIdle()

        assertEquals(listOf(PUSH_TOKEN, PUSH_TOKEN, NEW_INSTALLATION_ID), preparedTokens)
        assertEquals(WakeSync.UpToDate, sut.syncRegistration().getOrThrow())
    }

    @Test
    fun `a new installation id from FCM replaces a retry for the old one`() = test {
        whenever(wakeService.register(any(), any(), any())).thenAnswer { throw lost() }
        sut.onFcmRegistered()
        advanceTimeBy(WakeRepo.SYNC_RETRY_FIRST + 1.seconds)
        assertEquals(listOf(PUSH_TOKEN, PUSH_TOKEN), preparedTokens)

        val rotated = installationIdTask(NEW_INSTALLATION_ID)
        whenever(firebaseInstallations.id).thenReturn(rotated)
        whenever(wakeService.register(any(), any(), any())).thenReturn(ACCEPTED)
        sut.onFcmRegistered()
        advanceUntilIdle()

        assertEquals(listOf(PUSH_TOKEN, PUSH_TOKEN, NEW_INSTALLATION_ID), preparedTokens)
        verify(lightningRepo, times(3)).getNodeId()
        assertEquals(WakeSync.UpToDate, sut.syncRegistration().getOrThrow())
    }

    @Test
    fun `wake identities use the bare keys the gateway expects`() {
        assertEquals(LN_IDENTITY, lightningWakeIdentity(NODE_ID))
        assertEquals(PK_IDENTITY, pubkyWakeIdentity("pubky$PUBKY_KEY"))
        val bareKey = "pubky" + "b".repeat(46) + "y"
        assertEquals("pk:$bareKey", pubkyWakeIdentity(bareKey))
        assertEquals("pk:$bareKey", pubkyWakeIdentity("pubky$bareKey"))
    }
}
