package to.bitkit.services.paykit

import android.content.Context
import androidx.core.content.edit
import com.google.firebase.messaging.FirebaseMessaging
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PushPlatform
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletPushRegistration
import com.synonym.paykit.WalletPushRelay
import dagger.Lazy
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.async.appScope
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.Logger
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps this device's FCM token registered with the Paykit push relay, so a new payment request wakes the app
 * ([PaykitRequestCheck]). It registers in the background when the wallet opens and when FCM hands out a new token,
 * never on a path the user waits on, as the push calls can block receive and pay for several network timeouts.
 *
 * It never calls `unregisterPush`: installs sharing one App ID, such as a restored backup's source device that kept
 * running, share one registration, and unregistering on one silently stops pushes to all (pubky/paykit-rs#840). A
 * restore keeps no push setting, so after one `reregisterPush` finds none and the device registers anew.
 */
@Singleton
class PaykitPushRegistration @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
    private val walletService: Lazy<PaykitWalletService>,
    private val requests: Lazy<PaykitWalletRequests>,
    private val firebaseMessaging: Lazy<FirebaseMessaging>,
) {
    companion object {
        private const val TAG = "PaykitPushRegistration"
        private const val PREFERENCES_NAME = "paykit-push"
        private const val KEY_TOKEN = "registered-token"
        private const val HOOK_PATH = "/v1/hook"

        private const val CODE_CLIENT_NOT_NOW = "client_not_now"
        private const val CODE_RELAY_REFUSED = "push_relay_refused"
        private const val CODE_RELAY_QUOTA_EXCEEDED = "push_relay_quota_exceeded"
        private const val CODE_RELAY_UNAVAILABLE = "push_relay_unavailable"

        /** How often an unavailable relay is asked again before the next open or token waits for it. */
        private const val RELAY_RETRIES = 3

        /** The wait before asking an unavailable relay again when it names none. */
        val RELAY_RETRY_DEFAULT = 30.seconds

        /** The longest wait a relay may ask for, as the bindings cap it. */
        val RELAY_RETRY_MAX = 1.hours

        /** How long a refused call waits for the wallet's feed read before it is tried once more. */
        val FEED_READ_TIMEOUT = 20.seconds

        fun relayRetryDelay(retryAfterMs: ULong?): Duration =
            retryAfterMs?.toLong()?.milliseconds?.coerceAtMost(RELAY_RETRY_MAX) ?: RELAY_RETRY_DEFAULT
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val started = AtomicBoolean()
    private val syncJob = AtomicReference<Job?>()
    private val preferences get() = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    private val _needsAttention = MutableStateFlow(false)

    /**
     * Push setup was refused in a way the app can't fix by itself, so new payment requests show only once the app is
     * open. Cleared by the next registration that passes, when the wallet next opens or FCM hands out a new token.
     */
    val needsAttention: StateFlow<Boolean> = _needsAttention.asStateFlow()

    /** Registers each time the wallet opens, for the whole process. */
    fun start() {
        if (Env.paykitPushRelayOrigin == null || !started.compareAndSet(false, true)) return
        scope.launch { walletService.get().openToken.filter { it != 0L }.collect { launchSync(null) } }
    }

    /** FCM handed out a new token: it replaces the registered one, now or when the wallet next opens. */
    fun onNewToken(token: String) {
        if (Env.paykitPushRelayOrigin == null) return
        launchSync(token)
    }

    private fun launchSync(token: String?) {
        syncJob.getAndSet(scope.launch { sync(token) })?.cancel()
    }

    private suspend fun sync(newToken: String?) {
        val origin = Env.paykitPushRelayOrigin ?: return
        val wallet = walletService.get().nativeWallet ?: return
        val token = newToken ?: runSuspendCatching { firebaseMessaging.get().token.await() }.getOrElse {
            Logger.warn("Failed to read the FCM token for Paykit push", it, context = TAG)
            return
        }
        val relay = WalletPushRelay(origin, PushPlatform.Fcm)
        val isNewToken = fingerprint(token) != preferences.getString(KEY_TOKEN, null)
        val register: suspend () -> WalletPushRegistration? = {
            if (isNewToken) wallet.registerPush(relay, origin + HOOK_PATH, token) else wallet.reregisterPush(relay)
        }
        runSuspendCatching { register() ?: wallet.registerPush(relay, origin + HOOK_PATH, token) }
            .recoverCatching { recover(it, wallet, relay, token, origin) }
            .onSuccess {
                preferences.edit { putString(KEY_TOKEN, fingerprint(token)) }
                _needsAttention.update { false }
                Logger.info("Registered Paykit push with '${it.handles}' handles", context = TAG)
            }
            .onFailure { onFailed(it) }
    }

    private suspend fun recover(
        error: Throwable,
        wallet: NativeWallet,
        relay: WalletPushRelay,
        token: String,
        origin: String,
    ): WalletPushRegistration = when (error) {
        is WalletException.NeedsUser if error.failure.code() == CODE_RELAY_QUOTA_EXCEEDED -> wallet.rotatePushKey(relay)
        is WalletException.NeedsUser if error.failure.code() == CODE_CLIENT_NOT_NOW -> {
            // The Dispatch client's refusal for now: once the feed is read the same call may pass, so it is tried once.
            awaitFeedRead()
            wallet.registerPush(relay, origin + HOOK_PATH, token)
        }
        is WalletException.RetryLater if error.failure.code() == CODE_RELAY_UNAVAILABLE ->
            retryUnavailable(wallet, relay, relayRetryDelay(error.failure.retryAfterMs()))
        is WalletException.OutcomeUnknown -> wallet.reregisterPush(relay) ?: throw error
        else -> throw error
    }

    private suspend fun retryUnavailable(
        wallet: NativeWallet,
        relay: WalletPushRelay,
        wait: Duration,
        retriesLeft: Int = RELAY_RETRIES,
    ): WalletPushRegistration {
        delay(wait)
        return runSuspendCatching { checkNotNull(wallet.reregisterPush(relay)) { "No saved push setting" } }
            .getOrElse {
                if (retriesLeft <= 1 || it !is WalletException.RetryLater) throw it
                retryUnavailable(wallet, relay, relayRetryDelay(it.failure.retryAfterMs()), retriesLeft - 1)
            }
    }

    private suspend fun awaitFeedRead() {
        val requests = requests.get()
        withTimeoutOrNull(FEED_READ_TIMEOUT) { requests.changes.onStart { emit(Unit) }.first { requests.isSynced } }
    }

    private fun onFailed(error: Throwable) {
        val description = PaykitWalletService.describe(error)
        when (error) {
            is WalletException.InvalidInput -> Logger.error("Refused Paykit push setup '$description'", context = TAG)
            is WalletException.NeedsUser -> {
                // A refused registration may have replaced the working one: the next trigger registers anew.
                if (error.failure.code() == CODE_RELAY_REFUSED) preferences.edit { remove(KEY_TOKEN) }
                _needsAttention.update { true }
                Logger.warn("Failed to register Paykit push '$description'", context = TAG)
            }
            is WalletException.Closed -> Unit
            else -> Logger.warn("Failed to register Paykit push '$description'", context = TAG)
        }
    }

    private fun fingerprint(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }
}
