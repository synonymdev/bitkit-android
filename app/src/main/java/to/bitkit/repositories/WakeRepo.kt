package to.bitkit.repositories

import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import com.synonym.bitkitcore.WakeDevice
import com.synonym.bitkitcore.WakeException
import com.synonym.bitkitcore.WakeIdentityProof
import com.synonym.bitkitcore.WakeRegistration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.data.WakeCredentialStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.services.WakeCredentials
import to.bitkit.services.WakeService
import to.bitkit.services.wakeRejection
import to.bitkit.utils.Logger
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

/**
 * Registers this install with the wake gateway by the key of its Pubky profile and keeps the registration in step,
 * holds a presence lease while the app is open, and unregisters on opt-out and wipe. Does nothing unless [WakeConfig]
 * turns wakes on.
 */
@OptIn(ExperimentalTime::class)
@Singleton
class WakeRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val wakeService: WakeService,
    private val wakeConfig: WakeConfig,
    private val credentialStore: WakeCredentialStore,
    private val pubkyRepo: PubkyRepo,
    private val firebaseMessaging: FirebaseMessaging,
    private val firebaseInstallations: FirebaseInstallations,
    private val clock: Clock,
) {
    companion object {
        private const val TAG = "WakeRepo"
        private const val HTTP_UNAUTHORIZED = 401

        /**
         * The topics this install subscribes to. Patterns, so a topic the gateway adds to one of these namespaces
         * arrives without an app release. `wake.test` needs no subscription, since the gateway sends it only to the
         * device that asked for it, and `blocktank.*` is left out because nothing sends it.
         */
        val TOPICS = listOf("paykit.*", "swap.*")

        /** How often the presence lease is renewed while the app is open. */
        val PRESENCE_RENEW_INTERVAL = 60.seconds

        /** How long one presence lease lasts, longer than [PRESENCE_RENEW_INTERVAL] so a late renewal keeps it. */
        val PRESENCE_TTL = 90.seconds

        /** The wait before the first retry of a sync that failed for a transient reason. It doubles after each. */
        val SYNC_RETRY_FIRST = 30.seconds

        /** The longest wait between two retries of a failed sync, unless the gateway asks for longer. */
        val SYNC_RETRY_MAX = 15.minutes

        /** The longest a gateway's `Retry-After` is followed, as on iOS. */
        val SYNC_RETRY_AFTER_MAX = 1.hours

        /**
         * How long an unchanged registration stands before it is sent again. The gateway retires a device that had no
         * accepted push or registration for 270 days (`retention.idle_device_days`), and presence does not count, so
         * an install that rarely gets a wake registers again long before that.
         */
        val REGISTRATION_MAX_AGE = 30.days
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val registrationMutex = Mutex()
    private val presenceMutex = Mutex()

    @Volatile
    private var registrationJob: Job? = null

    @Volatile
    private var presenceJob: Job? = null

    private val pushTokenJob = AtomicReference<Job?>()

    /** Asks the running presence loop to renew the lease now, after a registration changed what it covers. */
    private val presenceRenewal = Channel<Unit>(Channel.CONFLATED)

    /** Counts the returns to the foreground, each of which has the registration observer sync again. */
    private val foregroundReturns = MutableStateFlow(0)

    /** Whether the registration observer's sync is still under way, its retry waits included. */
    @Volatile
    private var isRegistrationSyncing = false

    /**
     * Keeps the registration in step with the opt-in and the Pubky identity from now on, checks again on
     * each later return whether it reached [REGISTRATION_MAX_AGE], and holds a presence lease until [onAppBackground],
     * so the gateway holds back fallback alerts while the app is open.
     */
    fun onAppForeground() {
        if (wakeConfig.gatewayUrl == null) return
        if (registrationJob?.isActive == true) {
            // A sync still under way checks the max age itself when it sends, and restarting it would cut its wait.
            if (!isRegistrationSyncing) foregroundReturns.update { it + 1 }
        } else {
            registrationJob = scope.launch { observeRegistration() }
        }
        if (presenceJob?.isActive != true) presenceJob = scope.launch { holdPresence() }
    }

    /** Ends the presence lease once the app leaves the foreground. */
    fun onAppBackground() {
        if (wakeConfig.gatewayUrl == null) return
        presenceJob?.cancel()
        presenceJob = null
        scope.launch { clearPresence() }
    }

    /**
     * Syncs after FCM registered this install by its push token, the Firebase Installation ID, retrying as
     * [syncUntilSettled] does. FCM has registered it, so these syncs skip `register()`, whose success FCM reports here
     * again. Each attempt reads the current id, so a retry never sends one FCM has since replaced. The gateway keeps
     * one device per install id, so a new id replaces the old one there; an id the gateway already has ends at the
     * unchanged-registration check. Skipped while the registration observer syncs: each of its attempts registers and
     * sends the current id, and waits as long as the gateway asked.
     */
    fun onFcmRegistered() {
        if (isRegistrationSyncing) return
        pushTokenJob.getAndSet(scope.launch { syncUntilSettled(registerWithFcm = false) })?.cancel()
    }

    /**
     * Registers this install, updates its registration or, after an opt-out, unregisters it. Skips the gateway when
     * nothing changed since the registration it last accepted, unless [force] is set.
     */
    suspend fun syncRegistration(force: Boolean = false): Result<WakeSync> =
        syncRegistration(force = force, registerWithFcm = true)

    private suspend fun syncRegistration(force: Boolean, registerWithFcm: Boolean): Result<WakeSync> =
        withContext(ioDispatcher) {
            registrationMutex.withLock {
                runSuspendCatching { sync(force, registerWithFcm) }
                    .onSuccess { Logger.debug("Synced wake registration '$it'", context = TAG) }
                    .onFailure { Logger.warn("Failed to sync wake registration", it, context = TAG) }
            }
        }

    /** Unregisters this install so its device secret stops working. Best effort, for the wallet wipe. */
    suspend fun unregister(): Result<Unit> = withContext(ioDispatcher) {
        registrationMutex.withLock {
            runSuspendCatching {
                val gatewayUrl = wakeConfig.gatewayUrl ?: return@runSuspendCatching
                val credentials = credentialStore.load() ?: return@runSuspendCatching
                unregisterDevice(gatewayUrl, credentials)
            }
        }
    }

    /** The device as the gateway stores it. */
    suspend fun getDevice(): Result<WakeDevice> = withContext(ioDispatcher) {
        runSuspendCatching {
            val device = requireDevice()
            wakeService.getDevice(device.gatewayUrl, device.credentials.deviceSecret)
        }
    }

    /** Asks the gateway to send `wake.test` to this device alone. Returns the wake id. */
    suspend fun sendTest(): Result<String> = withContext(ioDispatcher) {
        runSuspendCatching {
            val device = requireDevice()
            wakeService.sendTest(device.gatewayUrl, device.credentials.deviceSecret)
        }
    }

    private suspend fun sync(force: Boolean, registerWithFcm: Boolean): WakeSync {
        val gatewayUrl = wakeConfig.gatewayUrl
        if (gatewayUrl == null || !wakeConfig.isRegistrationEnabled) return WakeSync.Off
        if (!wakeConfig.isOptedIn()) {
            return if (unregisterHeldDevice(gatewayUrl)) WakeSync.Unregistered else WakeSync.NotOptedIn
        }
        val pubkyIdentity = pubkyRepo.wakeIdentity().getOrElse {
            Logger.warn("Skipped wake registration until the Pubky identity can be read", it, context = TAG)
            return WakeSync.Waiting
        } ?: return if (unregisterHeldDevice(gatewayUrl)) WakeSync.Unregistered else WakeSync.NoProfile
        val registration = PendingRegistration(
            gatewayUrl = gatewayUrl,
            pushToken = installationId(registerWithFcm),
            credentials = credentialStore.loadOrCreate(),
            pubkyIdentity = pubkyIdentity,
        )
        val fingerprint = registration.fingerprint()
        val state = credentialStore.registrationState()
        val isFresh = !isRegistrationDue(nowSecs = clock.now().epochSeconds, lastSecs = state.lastTimestampSecs)
        if (!force && state.fingerprint == fingerprint && isFresh) return WakeSync.UpToDate

        val accepted = runSuspendCatching { register(registration) }.getOrElse {
            val isHeldByNode = !state.isWithoutNode && (state.mayBeRegistered || state.fingerprint != null)
            if (!isHeldByNode || it.wakeRejection() == null || it.isTransientWakeFailure()) throw it
            Logger.info("Replacing the wake registration of an earlier version, its change was refused", context = TAG)
            unregisterDevice(gatewayUrl, registration.credentials)
            register(registration)
        }
        credentialStore.updateRegistrationState { it.copy(fingerprint = fingerprint, isWithoutNode = true) }
        if (presenceJob?.isActive == true) presenceRenewal.trySend(Unit)
        return WakeSync.Registered(deviceId = accepted.deviceId, unknownTopics = accepted.unknownTopics)
    }

    private suspend fun installationId(registerWithFcm: Boolean): String {
        if (registerWithFcm) firebaseMessaging.register().await()
        return firebaseInstallations.id.await()
    }

    private suspend fun register(registration: PendingRegistration): WakeRegistration {
        val audience = wakeService.serverInfo(registration.gatewayUrl).audience
        val timestampSecs = nextRegistrationTimestamp(
            nowSecs = clock.now().epochSeconds,
            lastSecs = credentialStore.registrationState().lastTimestampSecs,
        )
        return runSuspendCatching { registerAt(registration, audience, timestampSecs) }.getOrElse {
            val serverTimeSecs = it.staleTimestampServerTime() ?: throw it
            Logger.info("Retrying wake registration at the gateway time '$serverTimeSecs'", context = TAG)
            registerAt(registration, audience, serverTimeSecs)
        }
    }

    private suspend fun registerAt(
        registration: PendingRegistration,
        audience: String,
        timestampSecs: Long,
    ): WakeRegistration {
        val request = wakeService.prepareRegistration(
            audience = audience,
            credentials = registration.credentials,
            pushToken = registration.pushToken,
            identities = registration.identities,
            topics = TOPICS,
            timestampSecs = timestampSecs,
        )
        val proof = WakeIdentityProof(
            identity = registration.pubkyIdentity,
            signature = pubkyRepo.signWakeRegistration(registration.pubkyIdentity, request.message).getOrThrow(),
        )
        // The gateway may store this registration even when its answer is lost, so until an answer says otherwise
        // the last accepted content is unknown and an opt-out has something to unregister.
        credentialStore.updateRegistrationState {
            it.copy(lastTimestampSecs = timestampSecs, fingerprint = null, mayBeRegistered = true)
        }
        return wakeService.register(registration.gatewayUrl, request, listOf(proof))
    }

    /** Unregisters the device when the gateway may hold it, also one that an earlier version registered by its node. */
    private suspend fun unregisterHeldDevice(gatewayUrl: String): Boolean {
        val state = credentialStore.registrationState()
        if (!state.mayBeRegistered && state.fingerprint == null) return false
        val credentials = credentialStore.load() ?: return false
        unregisterDevice(gatewayUrl, credentials)
        return true
    }

    private suspend fun unregisterDevice(gatewayUrl: String, credentials: WakeCredentials) {
        runSuspendCatching { wakeService.unregister(gatewayUrl, credentials.deviceSecret) }
            .recoverCatching { if (it.wakeRejection()?.status?.toInt() != HTTP_UNAUTHORIZED) throw it }
            .getOrThrow()
        credentialStore.updateRegistrationState {
            it.copy(fingerprint = null, mayBeRegistered = false, isWithoutNode = true)
        }
    }

    /**
     * Syncs on each change of the inputs and on each return to the foreground while no sync is under way. A process
     * the foreground service keeps alive can see no change for longer than [REGISTRATION_MAX_AGE], and a sync with
     * nothing to send makes no request.
     */
    private suspend fun observeRegistration() {
        val inputs = combine(wakeConfig.optedIn, pubkyRepo.publicKey, ::Pair).distinctUntilChanged()
        combine(inputs, foregroundReturns) { _, _ -> }
            .collectLatest {
                isRegistrationSyncing = true
                try {
                    syncUntilSettled()
                } finally {
                    isRegistrationSyncing = false
                }
            }
    }

    /**
     * Syncs, and after a transient failure syncs again, waiting [SYNC_RETRY_FIRST] and then twice as long each time up
     * to [SYNC_RETRY_MAX], or longer when the gateway asks for it, up to [SYNC_RETRY_AFTER_MAX]. A failure that would
     * repeat is left to the next change. The observer cancels it when the inputs change, and [onFcmRegistered] when FCM
     * registers again. [registerWithFcm] is passed to each attempt.
     */
    internal suspend fun syncUntilSettled(registerWithFcm: Boolean = true) {
        var wait = SYNC_RETRY_FIRST
        while (true) {
            val failure = syncRegistration(force = false, registerWithFcm = registerWithFcm).exceptionOrNull() ?: return
            if (!failure.isTransientWakeFailure()) return
            val retryAfter = failure.wakeRejection()?.retryAfterSecs?.toLong()?.seconds ?: Duration.ZERO
            delay(maxOf(wait, minOf(retryAfter, SYNC_RETRY_AFTER_MAX)))
            wait = minOf(wait * 2, SYNC_RETRY_MAX)
        }
    }

    /** Renews the lease every [PRESENCE_RENEW_INTERVAL], or at once when a registration asks for it. */
    private suspend fun holdPresence() {
        presenceRenewal.tryReceive()
        while (currentCoroutineContext().isActive) {
            setPresence()
            withTimeoutOrNull(PRESENCE_RENEW_INTERVAL) { presenceRenewal.receive() }
        }
    }

    private suspend fun setPresence() {
        presenceMutex.withLock {
            runSuspendCatching {
                val device = registeredDevice() ?: return@runSuspendCatching
                val ttlSecs = PRESENCE_TTL.inWholeSeconds.toInt()
                val expiresAtSecs = wakeService.setPresence(device.gatewayUrl, device.credentials.deviceSecret, ttlSecs)
                Logger.verbose("Set wake presence until '$expiresAtSecs'", context = TAG)
            }.onFailure { Logger.warn("Failed to set wake presence", it, context = TAG) }
        }
    }

    private suspend fun clearPresence() {
        presenceMutex.withLock {
            if (presenceJob?.isActive == true) return
            runSuspendCatching {
                val device = registeredDevice() ?: return@runSuspendCatching
                wakeService.clearPresence(device.gatewayUrl, device.credentials.deviceSecret)
            }.onFailure { Logger.warn("Failed to clear wake presence", it, context = TAG) }
        }
    }

    /** The device while the gateway may hold it, even when the answer to its last registration was lost. */
    private suspend fun registeredDevice(): RegisteredDevice? {
        val gatewayUrl = wakeConfig.gatewayUrl ?: return null
        val state = credentialStore.registrationState()
        if (state.fingerprint == null && !state.mayBeRegistered) return null
        val credentials = credentialStore.load() ?: return null
        return RegisteredDevice(gatewayUrl, credentials)
    }

    private suspend fun requireDevice(): RegisteredDevice {
        val gatewayUrl = checkNotNull(wakeConfig.gatewayUrl) { "No wake gateway in this build" }
        val credentials = checkNotNull(credentialStore.load()) { "Not registered for wakes" }
        return RegisteredDevice(gatewayUrl, credentials)
    }

    private fun Throwable.staleTimestampServerTime(): Long? = wakeRejection()
        ?.takeIf { it.status.toInt() == HTTP_UNAUTHORIZED && it.code == WakeService.STALE_TIMESTAMP }
        ?.serverTime
        ?.toLong()

    private class RegisteredDevice(val gatewayUrl: String, val credentials: WakeCredentials)

    private class PendingRegistration(
        val gatewayUrl: String,
        val pushToken: String,
        val credentials: WakeCredentials,
        val pubkyIdentity: String,
    ) {
        val identities: List<String> get() = listOf(pubkyIdentity)

        fun fingerprint(): String = wakeRegistrationFingerprint(gatewayUrl, pushToken, credentials, identities, TOPICS)
    }
}

/** What [WakeRepo.syncRegistration] did. */
sealed interface WakeSync {
    /** Wakes are off in this build, or it is an E2E build. */
    data object Off : WakeSync

    /** The user has not opted in, and nothing is registered. */
    data object NotOptedIn : WakeSync

    /** The user opted out or has no Pubky profile, so the registration was removed. */
    data object Unregistered : WakeSync

    /** The wallet has no Pubky profile, whose key registers a device, and nothing is registered. */
    data object NoProfile : WakeSync

    /** Waiting for the Pubky identity to be readable, which triggers the next attempt. */
    data object Waiting : WakeSync

    /** Nothing changed since the registration the gateway last accepted. */
    data object UpToDate : WakeSync

    data class Registered(val deviceId: String, val unknownTopics: List<String>) : WakeSync
}

/**
 * Whether a failed sync is worth trying again unchanged: no answer from the gateway, its 5xx or 429, or a failure
 * before the request (such as the push token or a signature). Any other gateway 4xx, or a request core refused to
 * build, fails the same way again.
 */
internal fun Throwable.isTransientWakeFailure(): Boolean =
    when (val error = generateSequence(this) { it.cause }.filterIsInstance<WakeException>().firstOrNull()) {
        null, is WakeException.RequestFailed -> true
        is WakeException.GatewayRejected -> error.status.toInt()
            .let { it >= HTTP_SERVER_ERROR || it == HTTP_TOO_MANY_REQUESTS }
        else -> false
    }

private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR = 500

/** `max(now, last + 1)`: the gateway refuses a registration older than the install's last one with a 409. */
internal fun nextRegistrationTimestamp(nowSecs: Long, lastSecs: Long?): Long =
    if (lastSecs == null) nowSecs else maxOf(nowSecs, lastSecs + 1)

/**
 * Whether an unchanged registration last sent at [lastSecs] is sent again, so the gateway never retires the device as
 * idle (see [WakeRepo.REGISTRATION_MAX_AGE]). One with no recorded time is sent again once.
 */
internal fun isRegistrationDue(nowSecs: Long, lastSecs: Long?): Boolean =
    lastSecs == null || nowSecs - lastSecs >= WakeRepo.REGISTRATION_MAX_AGE.inWholeSeconds

/** The `pk:` wake identity of a Pubky public key: the gateway wants the 52 bare characters, without `pubky`. */
internal fun pubkyWakeIdentity(publicKey: String): String = "pk:${publicKey.removePrefix("pubky")}"

/** A hash of all a registration sends but its timestamp, to tell whether anything changed since the last one. */
internal fun wakeRegistrationFingerprint(
    gatewayUrl: String,
    pushToken: String,
    credentials: WakeCredentials,
    identities: List<String>,
    topics: List<String>,
): String {
    val canonical = listOf(
        gatewayUrl,
        pushToken,
        credentials.installId,
        credentials.encryptionPublicKey,
        credentials.deviceSecretSha256,
        identities.sorted().joinToString(","),
        topics.sorted().joinToString(","),
    ).joinToString("\n")
    return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray()).toHex()
}
