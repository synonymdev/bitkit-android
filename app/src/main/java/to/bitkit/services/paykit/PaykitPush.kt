package to.bitkit.services.paykit

import com.google.firebase.messaging.FirebaseMessaging
import com.synonym.paykit.DeliveryEvent
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PushPlatform
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletPushRelay
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.WakeConfig
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Registers this device with the Pubky Dispatch push relay, so a Dispatch event wakes the app (Dispatch spec 9). Every
 * call runs in the background: it can wait out several network timeouts (paykit-rs#840).
 */
@Singleton
class PaykitPush internal constructor(
    private val keychain: Keychain,
    relayOrigin: String?,
    private val isAllowed: Flow<Boolean>,
    private val readToken: suspend () -> String?,
) {
    companion object {
        private const val TAG = "PaykitPush"
        private const val CLIENT_NOT_NOW = "client_not_now"
        private const val RELAY_REFUSED = "push_relay_refused"
        private const val RELAY_QUOTA_EXCEEDED = "push_relay_quota_exceeded"
        private const val RELAY_UNAVAILABLE = "push_relay_unavailable"

        /**
         * The wait before trying an unavailable relay again when it names none, and the first one after a failure
         * that may pass later (offline, Play Services busy), which doubles each time in a row up to [MAX_RETRY_DELAY].
         */
        val DEFAULT_RETRY_DELAY = 60.seconds

        /** The longest wait for an unavailable relay, as Paykit caps it. */
        val MAX_RETRY_DELAY = 1.hours

        /** The shortest wait for an unavailable relay, so a zero it names never retries in a tight loop. */
        val MIN_RETRY_DELAY = 1.seconds

        /** The relay URL the Dispatch posts wakes to. */
        fun relayUrl(relay: WalletPushRelay): String = relay.origin + "/v1/hook"

        fun isPushRemoved(event: WalletEvent): Boolean =
            (event.data as? WalletEventData.Delivery)?.event is DeliveryEvent.PushRemoved
    }

    /** The wake gateway's gate: Background Payments on, the notification permission granted, and not an E2E build. */
    @Inject
    constructor(
        keychain: Keychain,
        wakeConfig: WakeConfig,
        firebaseMessaging: FirebaseMessaging,
    ) : this(
        keychain = keychain,
        relayOrigin = Env.paykitPushRelayOrigin,
        isAllowed = wakeConfig.optedIn.map { it && wakeConfig.isRegistrationEnabled },
        readToken = { firebaseMessaging.token.await() },
    )

    private val relay = relayOrigin?.let { WalletPushRelay(origin = it, platform = PushPlatform.Fcm) }
    private val mutex = Mutex()

    // Held only for the keychain's token and the identity's generation, so a forget never waits on the network.
    private val tokenLock = Mutex()
    private var generation = 0L
    private val newToken = MutableStateFlow<String?>(null)

    // A sync asked for outside the gate's changes; true for the one repeat a `client_not_now` gets.
    private val owedSyncs = Channel<Boolean>(Channel.CONFLATED)
    private val isRepeatOwed = AtomicBoolean(false)

    // Held under [mutex]: the wait after the next failure that may pass later.
    private var transientWait = DEFAULT_RETRY_DELAY

    /** A new FCM token: the open wallet registers it. */
    fun onNewToken(token: String) = newToken.update { token }

    /**
     * Keeps the open [wallet]'s registration in step with the gate and the token until the wallet closes: the first
     * pass runs at once, as the wallet opens.
     */
    suspend fun follow(wallet: NativeWallet) = coroutineScope {
        val relay = relay ?: return@coroutineScope
        mutex.withLock { transientWait = DEFAULT_RETRY_DELAY }
        var retry: Job? = null
        val changes = combine(isAllowed, newToken) { _, _ -> false }
        merge(changes, owedSyncs.receiveAsFlow()).collect { isRepeat ->
            retry?.cancel()
            val retryAfter = sync(wallet, relay, isRepeat)
            retry = retryAfter?.let { launch { delay(it).also { owedSyncs.send(false) } } }
        }
    }

    /** After a receive: a removal the app didn't ask for registers again, and a `client_not_now` gets its repeat. */
    fun afterReceive(events: List<WalletEvent>) {
        val isRepeat = isRepeatOwed.getAndSet(false)
        if (events.any(::isPushRemoved)) {
            owedSyncs.trySend(false)
        } else if (isRepeat) {
            owedSyncs.trySend(true)
        }
    }

    /**
     * Stops pushes to this device at sign-out or wipe. Never at a restore: a backup restored on another phone shares
     * the App ID, and unregistering there would stop this phone's pushes too (paykit-rs#840).
     */
    suspend fun unregister(wallet: NativeWallet) = mutex.withLock { unregisterLocked(wallet) }

    /** The identity is gone, and the next one registers afresh. */
    suspend fun forget() {
        isRepeatOwed.set(false)
        // The token may be one a wipe deleted, and a sync asked for the old wallet is owed to no other.
        newToken.update { null }
        owedSyncs.tryReceive()
        tokenLock.withLock {
            // A registration still running for the identity gone saves nothing after this.
            generation++
            runSuspendCatching { keychain.delete(Keychain.Key.PAYKIT_PUSH_TOKEN.name) }
                .onFailure { Logger.warn("Failed to forget the Paykit push token", it, context = TAG) }
        }
    }

    // Returns how long to wait before trying an unavailable relay again.
    private suspend fun sync(wallet: NativeWallet, relay: WalletPushRelay, isRepeat: Boolean): Duration? =
        mutex.withLock {
            if (!isAllowed.first()) {
                unregisterLocked(wallet)
                return@withLock null
            }
            // Before the read, so a forget during it leaves the token it read unsaved.
            val startedIn = tokenLock.withLock { generation }
            val token = runSuspendCatching { newToken.value ?: readToken() }
                .onFailure { Logger.warn("Failed to read the push token for Paykit", it, context = TAG) }
                .getOrNull()
            if (token.isNullOrEmpty()) return@withLock transientRetry()
            register(wallet, relay, token, isRepeat, startedIn)
        }

    private suspend fun register(
        wallet: NativeWallet,
        relay: WalletPushRelay,
        token: String,
        isRepeat: Boolean,
        startedIn: Long,
        isRetried: Boolean = false,
    ): Duration? {
        val error = runSuspendCatching { registerOnce(wallet, relay, token, startedIn) }.exceptionOrNull()
        if (error == null) {
            transientWait = DEFAULT_RETRY_DELAY
            return null
        }
        when (error) {
            is WalletException.InvalidInput ->
                Logger.error("Refused Paykit push setup '${error.field}'", context = TAG)

            is WalletException.NeedsUser if error.failure.code() == RELAY_QUOTA_EXCEEDED -> {
                // Rotating registers again under a new key, with the token the refused call saved.
                runSuspendCatching { wallet.rotatePushKey(relay).also { saveToken(token, startedIn) } }
                    .onFailure { Logger.warn("Failed to rotate Paykit push key: '${describe(it)}'", context = TAG) }
            }

            is WalletException.NeedsUser if error.failure.code() == RELAY_REFUSED -> {
                // The saved setting holds the refused inputs, so the next try registers afresh.
                runSuspendCatching { deleteToken(startedIn) }
                    .onFailure { Logger.warn("Failed to drop the refused Paykit push token", it, context = TAG) }
                Logger.warn("Refused Paykit push registration at the relay", context = TAG)
            }

            // The same call made again may pass: once, after the feed's next receive.
            is WalletException.NeedsUser if error.failure.code() == CLIENT_NOT_NOW && !isRepeat ->
                isRepeatOwed.set(true)

            is WalletException.RetryLater if error.failure.code() == RELAY_UNAVAILABLE -> {
                // Clamped as the unsigned count it is, so no wait the relay names turns negative or zero.
                val retryAfterMs = error.failure.retryAfterMs() ?: return DEFAULT_RETRY_DELAY
                return retryAfterMs.coerceIn(
                    MIN_RETRY_DELAY.inWholeMilliseconds.toULong(),
                    MAX_RETRY_DELAY.inWholeMilliseconds.toULong(),
                ).toLong().milliseconds
            }

            // Offline or a relay call cut short: tried again while the wallet stays open.
            is WalletException.NotSent, is WalletException.RetryLater -> {
                Logger.warn("Failed to register Paykit push, will retry: '${describe(error)}'", context = TAG)
                return transientRetry()
            }

            // Each step resumes from the saved setting, so the same call is safe to repeat.
            // A repeat owed for "not now" still gets its one retry of an unknown outcome, and that retry no more.
            is WalletException.OutcomeUnknown if !isRetried ->
                return register(wallet, relay, token, isRepeat, startedIn, isRetried = true)
            else -> Logger.warn("Failed to register Paykit push: '${describe(error)}'", context = TAG)
        }
        return null
    }

    private fun transientRetry(): Duration = transientWait.also { transientWait = minOf(it * 2, MAX_RETRY_DELAY) }

    // The saved setting resumes an interrupted registration; none is kept after a restore or a removal.
    private suspend fun registerOnce(wallet: NativeWallet, relay: WalletPushRelay, token: String, startedIn: Long) {
        // An unreadable kept token registers afresh, which writes a readable one over it.
        val isKept = runSuspendCatching { keychain.loadString(Keychain.Key.PAYKIT_PUSH_TOKEN.name) == token }
            .getOrDefault(false)
        if (isKept && wallet.reregisterPush(relay) != null) return
        wallet.registerPush(relay, relayUrl(relay), token)
        saveToken(token, startedIn)
    }

    // Dropped when the identity went while the call ran: the next one registers afresh.
    private suspend fun saveToken(token: String, startedIn: Long) = tokenLock.withLock {
        if (generation == startedIn) keychain.upsertString(Keychain.Key.PAYKIT_PUSH_TOKEN.name, token)
    }

    private suspend fun deleteToken(startedIn: Long) = tokenLock.withLock {
        if (generation == startedIn) keychain.delete(Keychain.Key.PAYKIT_PUSH_TOKEN.name)
    }

    private suspend fun unregisterLocked(wallet: NativeWallet) {
        // Asked of Paykit even with no token kept: a registration can succeed before its token is saved, and
        // without a push setting the call changes nothing.
        runSuspendCatching {
            wallet.unregisterPush()
            keychain.delete(Keychain.Key.PAYKIT_PUSH_TOKEN.name)
        }.onFailure { Logger.warn("Failed to unregister Paykit push: '${describe(it)}'", context = TAG) }
    }

    private fun describe(error: Throwable) = PaykitWalletService.describe(error)
}
