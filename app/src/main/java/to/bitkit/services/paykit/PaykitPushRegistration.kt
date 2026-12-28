package to.bitkit.services.paykit

import android.content.Context
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PushPlatform
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletPushRelay
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json
import to.bitkit.data.SettingsStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.ui.areNotificationsEnabled
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Has the push relay wake Bitkit for new Paykit messages while it is closed. The device registers in the background:
 * once per app start, when the open wallet has read its feed, and again for a new push token. A push call can hold up
 * the wallet's other calls, so it is never made on a path the user waits on.
 */
@Singleton
class PaykitPushRegistration internal constructor(
    private val relayOrigin: String?,
    private val settingsStore: SettingsStore,
    private val keychain: Keychain,
    private val notificationsEnabled: () -> Boolean,
    private val requests: Lazy<PaykitWalletRequests>,
    private val pushToken: suspend (registersWithFcm: Boolean) -> String,
) {
    @Inject
    constructor(
        settingsStore: SettingsStore,
        keychain: Keychain,
        @ApplicationContext context: Context,
        requests: Lazy<PaykitWalletRequests>,
        firebaseMessaging: Lazy<FirebaseMessaging>,
        firebaseInstallations: Lazy<FirebaseInstallations>,
    ) : this(
        relayOrigin = Env.paykitPushRelayOrigin,
        settingsStore = settingsStore,
        keychain = keychain,
        notificationsEnabled = context::areNotificationsEnabled,
        requests = requests,
        pushToken = { registersWithFcm ->
            if (registersWithFcm) firebaseMessaging.get().register().await()
            firebaseInstallations.get().id.await()
        },
    )

    companion object {
        private const val TAG = "PaykitPushRegistration"
        private val RECORDS = Keychain.Key.PAYKIT_PUSH_REGISTRATIONS.name
        private const val HOOK_PATH = "/v1/hook"
        private const val ATTEMPTS = 3
        private const val CODE_NOT_NOW = "client_not_now"
        private const val CODE_QUOTA_EXCEEDED = "push_relay_quota_exceeded"

        private val RETRY_PAUSE = 30.seconds
        private val LONGEST_RETRY_PAUSE = 1.hours
    }

    private data class Registration(val owner: String, val token: String)

    // A sign-out may start before a cancelled registration finishes. Serialize changes to the relay and its record.
    private val mutex = Mutex()

    /** Counts the times FCM registered this install, each maybe under a new token. */
    private val fcmRegistrations = MutableStateFlow(0)

    /** What this process registered last. */
    @Volatile
    private var registered: Registration? = null

    // The keychain keeps only identity:appId and whether a withdrawal is owed. Never persist the Firebase token.
    private fun registrations(): Map<String, Boolean> =
        keychain.loadString(RECORDS)?.let { Json.decodeFromString<Map<String, Boolean>>(it) }.orEmpty()

    private suspend fun save(records: Map<String, Boolean>) {
        if (records.isEmpty()) {
            keychain.delete(RECORDS)
        } else {
            keychain.upsertString(RECORDS, Json.encodeToString(records))
        }
    }

    private suspend fun owner(wallet: NativeWallet) = "${wallet.identity().toHex()}:${wallet.appId().toHex()}"

    /** Whether this install may have registered the signed-in app, also before a restart. */
    fun mayBeRegistered(enrollment: PaykitEnrollmentState): Boolean {
        if (relayOrigin == null) return false
        val identity = enrollment.identity?.let(PubkyPublicKeyFormat::toBytes) ?: return false
        return "${identity.toHex()}:${enrollment.appId}" in registrations()
    }

    /** A replacement store can have the same app id, but its push registration was another phone's. */
    fun forgetRegistration() {
        registered = null
    }

    /** FCM registered this install, at its start or under a new token. */
    fun onFcmRegistered() = fcmRegistrations.update { it + 1 }

    /** Registers [wallet]'s app while the user allows notifications, until it is cancelled as the wallet closes. */
    suspend fun follow(wallet: NativeWallet) {
        if (relayOrigin == null) return
        val relay = WalletPushRelay(relayOrigin, PushPlatform.Fcm)
        val owner = owner(wallet)
        // A wipe has FCM forget this install, so the app that follows asks it to register again.
        var asksFcm = registered?.owner != owner
        requests.get().run { changes.onSubscription { emit(Unit) }.first { isSynced } }
        val isAllowed = settingsStore.data
            .map { it.notificationsGranted && notificationsEnabled() }
            .distinctUntilChanged()
        // Revoking permission must also stop a pending retry. FCM events themselves stay in order
        // because reading the token can cause FCM to report a new registration.
        isAllowed.collectLatest { allowed ->
            // Retry a failed withdrawal only once the same signed-in wallet is open again, never on its own.
            if (!allowed || registrations()[owner] == true) {
                runSuspendCatching { unregister(wallet) }.getOrElse {
                    Logger.warn("Could not withdraw request notifications", context = TAG)
                    return@collectLatest
                }
            }
            if (allowed) {
                fcmRegistrations.collect {
                    register(wallet, owner, relay) { readToken(asksFcm).also { asksFcm = false } }
                }
            }
        }
    }

    /** Keep a withdrawal owed across timeouts, unknown outcomes and restarts, until the relay confirms it. */
    suspend fun unregister(wallet: NativeWallet) {
        if (relayOrigin == null) return
        val owner = owner(wallet)
        mutex.withLock {
            registered = null
            val records = registrations()
            if (owner !in records) return
            if (records[owner] != true) save(records + (owner to true))
            // The other phone now uses this app id. Unregistering here would end its pushes too.
            if (wallet.paused() != null) return
            wallet.unregisterPush()
            save(records - owner)
        }
    }

    /** Asks up to [ATTEMPTS] times; after that the wallet's next opening or a new token does. */
    private suspend fun register(
        wallet: NativeWallet,
        owner: String,
        relay: WalletPushRelay,
        token: suspend () -> String?,
    ) {
        repeat(ATTEMPTS) { attempt ->
            if (wallet.paused() != null) return
            val registration = Registration(owner, token() ?: return)
            val error = mutex.withLock {
                if (registration == registered) return
                // Even a cancelled or unanswered call can have registered the device.
                val records = registrations()
                if (records[owner] == true) return
                if (owner !in records) save(records + (owner to false))
                runSuspendCatching { registerOrRotate(wallet, relay, registration.token) }
                    .onSuccess { registered = registration }
                    .exceptionOrNull()
            }
            if (error == null) {
                Logger.info("Registered for Paykit pushes", context = TAG)
                return
            }
            Logger.warn(
                "Failed to register for Paykit pushes: '${PaykitWalletService.describe(error)}'",
                context = TAG,
            )
            val pause = retryPause(error)
            if (pause == null || attempt == ATTEMPTS - 1) return
            delay(pause)
        }
    }

    private suspend fun registerOrRotate(wallet: NativeWallet, relay: WalletPushRelay, token: String) {
        try {
            wallet.registerPush(relay, relay.origin + HOOK_PATH, token)
        } catch (e: WalletException.NeedsUser) {
            if (e.failure.code() != CODE_QUOTA_EXCEEDED) throw e
            // The relay takes no more devices under the push key. A new key registers this device with it.
            wallet.rotatePushKey(relay)
        }
    }

    private suspend fun readToken(registersWithFcm: Boolean): String? =
        runSuspendCatching { pushToken(registersWithFcm) }
            .onFailure { Logger.warn("Failed to read the push token for Paykit", context = TAG) }
            .getOrNull()

    /** How long to wait before the same call may pass, or null when it won't. */
    private fun retryPause(error: Throwable): Duration? = when (error) {
        is WalletException.RetryLater ->
            error.failure.retryAfterMs()?.toLong()?.milliseconds?.coerceIn(RETRY_PAUSE, LONGEST_RETRY_PAUSE)
                ?: RETRY_PAUSE

        is WalletException.OutcomeUnknown -> RETRY_PAUSE
        is WalletException.NeedsUser -> RETRY_PAUSE.takeIf { error.failure.code() == CODE_NOT_NOW }
        else -> null
    }
}
