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
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.ui.areNotificationsEnabled
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Has the push relay wake Bitkit for new Paykit messages while it is closed. The device registers in the background:
 * once per app start, when the open wallet has read its feed, and again for a new push token, after a day and once
 * Paykit lost it. A push call can hold up the wallet's other calls, so it is never made on a path the user waits on and
 * goes after the payments.
 */
@Singleton
class PaykitPushRegistration internal constructor(
    private val relayOrigin: String?,
    private val settingsStore: SettingsStore,
    private val keychain: Keychain,
    private val notificationsEnabled: () -> Boolean,
    private val requests: Lazy<PaykitWalletRequests>,
    private val nowMs: () -> Long = { nowMillis() },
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
        private const val CODE_NOT_NOW = "client_not_now"
        private const val CODE_QUOTA_EXCEEDED = "push_relay_quota_exceeded"

        private val RETRY_PAUSE = 30.seconds
        private val LONGEST_RETRY_PAUSE = 1.hours
        private val LONGEST_AGE = 1.days
    }

    private data class Registration(val owner: String, val token: String)

    private enum class Call { REGISTER, WITHDRAW }

    /** A payment opened right before a push call, which waits for that one too. */
    private class PaymentFirst : AppError("A payment goes before the push call")

    private data class Pause(val owner: String, val length: Duration, val sinceMs: Long)

    // A sign-out may start before a cancelled registration finishes. Serialize changes to the relay and its record.
    private val mutex = Mutex()

    /** Counts the reasons to register again: FCM registered this install, or the registration is old or lost. */
    private val occasions = MutableStateFlow(0)

    /** What this process registered last, and when. */
    @Volatile
    private var registered: Registration? = null

    @Volatile
    private var registeredAtMs = 0L

    @Volatile
    private var lastGeneration: ULong? = null

    // After a failed call, for the next of its kind alone: a relay that registers nobody now can still withdraw. Kept
    // across the openings of the same app, as each such call can have held up its wallet.
    private val pauses = ConcurrentHashMap<Call, Pause>()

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
    fun onFcmRegistered() = occasions.update { it + 1 }

    /**
     * The open wallet read its feed. Nobody tells when the relay drops a device, so one registered over a day ago
     * registers again, as does one whose registration Paykit reports as gone with [isLost]. An account that started
     * again is at another [generation], and has none, also where the answer to that start was lost.
     */
    fun onFeedRead(generation: ULong, isLost: Boolean) {
        val isOld = registered != null && nowMs() - registeredAtMs !in 0..LONGEST_AGE.inWholeMilliseconds
        val isNew = generation != (lastGeneration ?: generation)
        lastGeneration = generation
        if (!isLost && !isOld && !isNew) return
        registered = null
        occasions.update { it + 1 }
    }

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
            // Retry a failed withdrawal only while the same signed-in wallet is open, never by opening it for that.
            while (!allowed || registrations()[owner] == true) {
                if (owner in registrations()) {
                    awaitPause(Call.WITHDRAW, owner)
                    awaitPayments()
                }
                val last = pauses[Call.WITHDRAW]
                val error = runSuspendCatching { withdraw(wallet, isUrgent = false) }.exceptionOrNull() ?: break
                if (error !is PaymentFirst) {
                    Logger.warn("Could not withdraw request notifications", context = TAG)
                    // Without a new pause it isn't one that may pass.
                    if (pauses[Call.WITHDRAW] === last) return@collectLatest
                }
            }
            if (allowed) {
                occasions.collect {
                    register(wallet, owner, relay) { readToken(asksFcm).also { asksFcm = false } }
                }
            }
        }
    }

    /** Keep a withdrawal owed across timeouts, unknown outcomes and restarts, until the relay confirms it. */
    suspend fun unregister(wallet: NativeWallet) {
        withdraw(wallet, isUrgent = true)
    }

    private suspend fun withdraw(wallet: NativeWallet, isUrgent: Boolean) {
        if (relayOrigin == null) return
        val owner = owner(wallet)
        mutex.withLock {
            registered = null
            val records = registrations()
            if (owner !in records) return
            if (records[owner] != true) save(records + (owner to true))
            // The other phone now uses this app id. Unregistering here would end its pushes too.
            if (wallet.paused() != null) return
            runSuspendCatching { editing(wallet, isUrgent) { wallet.unregisterPush() } }
                .onFailure { pauseAfter(Call.WITHDRAW, it, owner) }
                .getOrThrow()
            pauses -= Call.WITHDRAW
            save(records - owner)
        }
    }

    /** Asks until it is registered, after twice the pause each time. What is refused waits for the next opening. */
    private suspend fun register(
        wallet: NativeWallet,
        owner: String,
        relay: WalletPushRelay,
        token: suspend () -> String?,
    ) {
        // The relay takes no more devices under the push key. A new key registers what Paykit kept of this call, so a
        // token that changed since is registered after that.
        var refused: Registration? = null
        while (true) {
            awaitPause(Call.REGISTER, owner)
            awaitPayments()
            if (wallet.paused() != null) return
            val registration = refused ?: Registration(owner, token() ?: return)
            // Firebase can take a while, in which a payment can open.
            awaitPayments()
            val error = mutex.withLock {
                if (registration == registered) return
                // Even a cancelled or unanswered call can have registered the device.
                val records = registrations()
                if (records[owner] == true) return
                if (owner !in records) save(records + (owner to false))
                runSuspendCatching {
                    editing(wallet) {
                        if (refused != null) {
                            wallet.rotatePushKey(relay)
                        } else {
                            wallet.registerPush(relay, relay.origin + HOOK_PATH, registration.token)
                        }
                    }
                }.onSuccess {
                    registered = registration
                    registeredAtMs = nowMs()
                    pauses -= Call.REGISTER
                }.exceptionOrNull()
            }
            if (error == null) {
                Logger.info("Registered for Paykit pushes", context = TAG)
                return
            }
            if (error !is PaymentFirst) {
                val isKeyFull = (error as? WalletException.NeedsUser)?.failure?.code() == CODE_QUOTA_EXCEEDED
                refused = registration.takeIf { isKeyFull && refused == null }
            }
            // The new key waits for payments too.
            if (error is PaymentFirst || refused != null) continue
            Logger.warn(
                "Failed to register for Paykit pushes: '${PaykitWalletService.describe(error)}'",
                context = TAG,
            )
            if (!pauseAfter(Call.REGISTER, error, owner)) return
        }
    }

    private suspend fun awaitPause(call: Call, owner: String) {
        val pause = pauses[call]?.takeIf { it.owner == owner } ?: return
        val length = pause.length.inWholeMilliseconds
        // A clock that was set back never makes it longer.
        delay((pause.sinceMs + length - nowMs()).coerceIn(0, length))
    }

    /** Whether the [call] of [owner] that failed with [error] may pass later. The next one then waits. */
    private fun pauseAfter(call: Call, error: Throwable, owner: String): Boolean {
        val last = pauses[call]?.takeIf { it.owner == owner }?.length ?: Duration.ZERO
        pauses[call] = Pause(owner, nextRetryPause(error, last) ?: return false, nowMs())
        return true
    }

    // Paykit makes one call at a time, and one that asks the relay can take as long as that is silent.
    private suspend fun awaitPayments() = requests.get().run {
        awaitNothingToPay()
        awaitAutomaticPayment()
        // One can open meanwhile.
        awaitNothingToPay()
    }

    // Each push [call] can read the feed by itself. Unless it [isUrgent], it isn't made once a payment opened since the
    // caller waited for none, see [PaymentFirst].
    private suspend fun editing(wallet: NativeWallet, isUrgent: Boolean = false, call: suspend () -> Unit) =
        requests.get().run {
            editingRecord(wallet) {
                if (!isUrgent && isSomethingToPay) throw PaymentFirst()
                call()
            }
        }

    private suspend fun readToken(registersWithFcm: Boolean): String? =
        runSuspendCatching { pushToken(registersWithFcm) }
            .onFailure { Logger.warn("Failed to read the push token for Paykit", context = TAG) }
            .getOrNull()

    /** How long to wait before the same call may pass, after a pause of [last], or null when it won't. */
    private fun nextRetryPause(error: Throwable, last: Duration): Duration? {
        val twice = (last * 2).coerceIn(RETRY_PAUSE, LONGEST_RETRY_PAUSE)
        return when (error) {
            is WalletException.RetryLater ->
                error.failure.retryAfterMs()?.toLong()?.milliseconds?.coerceIn(twice, LONGEST_RETRY_PAUSE) ?: twice

            is WalletException.OutcomeUnknown -> twice
            is WalletException.NeedsUser -> twice.takeIf { error.failure.code() == CODE_NOT_NOW }
            else -> null
        }
    }
}
