package to.bitkit.ui.screens.paymentrequests

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitDestination
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Opens the sheet for each new payable request once, when nothing else is on screen. The app asks as it comes to the
 * foreground or is unlocked, when a sheet closes, and on every requests change once the wallet has read its feed, so a
 * request that arrives while the app is in use opens as master's does. A request whose sheet was visible, opened by
 * itself or from the list, never opens by itself again: the shown ones are kept per identity in [PaykitShownRequests],
 * so they last across launches and identity switches, trimmed to the requests the wallet still lists.
 */
@Singleton
class PaymentRequestPresenter internal constructor(
    private val requests: PaykitWalletRequests,
    private val shownRequests: PaykitShownRequests,
    private val identity: () -> String?,
) {
    @Inject
    constructor(requests: PaykitWalletRequests, shownRequests: PaykitShownRequests, pubkyRepo: PubkyRepo) : this(
        requests,
        shownRequests,
        { pubkyRepo.publicKey.value },
    )

    companion object {
        private const val TAG = "PaymentRequestPresenter"

        /**
         * The requests nothing has paid yet that weren't shown before. A request that may already be paid waits in the
         * list, where the user opens it on purpose.
         */
        fun unshown(requests: List<PaykitIncomingRequest>, presented: Set<String>): List<PaykitIncomingRequest> =
            requests.filter { it.status == PaykitIncomingRequest.Status.PAYABLE && it.key !in presented }
    }

    private val lock = Any()

    // The shown requests of [shownFor], as last read or saved.
    private val shown = mutableSetOf<String>()
    private var shownFor: String? = null

    // A check asked while one runs waits for it and reads again, so a change seen during the first is never lost.
    private val checkMutex = Mutex()
    private var generation = 0

    // The incoming requests the user can act on, by key, as of the last check.
    private val payable = MutableStateFlow<Set<String>>(emptySet())

    /** How many incoming requests wait for the user; one being paid waits no more. */
    val payableCount: Flow<Int> = combine(payable, requests.paying) { payable, paying -> (payable - paying).size }

    private val _expired = MutableSharedFlow<List<PaykitIncomingRequest>>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** The requests that expired since the last check, before the user paid or dismissed them. */
    val expired: SharedFlow<List<PaykitIncomingRequest>> = _expired.asSharedFlow()

    val changes = requests.changes

    /**
     * Reads the requests and, once the wallet has read its feed and when [canPresent] still holds, presents the next
     * one never shown that Paykit can pay now, with its ways. One it can't pay yet stays for a later check; one whose
     * sheet was visible, whether paid, declined or dismissed after, never opens again.
     */
    suspend fun presentNext(
        canPresent: suspend () -> Boolean,
        present: (PaykitIncomingRequest, List<PaykitDestination>) -> Unit,
    ) {
        checkMutex.withLock {
            // A reset while this check waits ends it: what it read belongs to the wallet before the reset.
            val started = synchronized(lock) { generation }
            val identity = identity() ?: return
            // Before the read, so a read of the store from before the feed's never takes the first presentation.
            val isSynced = requests.isSynced
            val incoming = runSuspendCatching { requests.incomingRequests() }.getOrElse {
                // The wallet opens after the node; the next change notification checks again.
                if (it !is PaykitWalletClosedError) Logger.warn("Failed to load payment requests", it, context = TAG)
                return
            }
            val expired = synchronized(lock) {
                if (generation != started) return
                val waiting = payable.getAndUpdate { incoming.filter { it.isPayable }.mapTo(mutableSetOf()) { it.key } }
                val unopened = waiting - requests.paying.value
                incoming.filter { it.status == PaykitIncomingRequest.Status.EXPIRED && it.key in unopened }
            }
            if (expired.isNotEmpty()) _expired.tryEmit(expired)
            // Until the feed was read, the store may still hold requests paid or withdrawn since.
            if (!isSynced) return
            val shownBefore = loadShown(identity, started) ?: return
            forgetUnlisted(shownBefore, incoming, identity, started)
            for (request in unshown(incoming, shownBefore)) {
                if (!canPresent()) return
                val destinations = runSuspendCatching { requests.destinations(request.id, request.held) }.getOrElse {
                    Logger.info("Kept a payment request Paykit can't pay now listed: '${it.message}'", context = TAG)
                    continue
                }
                if (!canPresent()) return
                if (synchronized(lock) { generation == started }) present(request, destinations)
                return
            }
        }
    }

    // One of a blocked payee is off the list only until the user unblocks them, so it stays shown.
    private suspend fun forgetUnlisted(
        shown: Set<String>,
        incoming: List<PaykitIncomingRequest>,
        identity: String,
        started: Int,
    ) {
        if (incoming.mapTo(mutableSetOf()) { it.key }.containsAll(shown)) return
        val listed = runSuspendCatching { requests.listedKeys() }.getOrElse {
            Logger.warn("Failed to read which shown payment requests are left", it, context = TAG)
            return
        }
        if (!listed.containsAll(shown)) saveShown(identity, started, shown intersect listed)
    }

    /**
     * Marks [request] shown once its sheet is visible, opened by itself or from the list, so it never opens by itself
     * again.
     */
    suspend fun markShown(request: PaykitIncomingRequest) = checkMutex.withLock {
        val started = synchronized(lock) { generation }
        val identity = identity() ?: return@withLock
        val shownBefore = loadShown(identity, started) ?: return@withLock
        if (request.key !in shownBefore) saveShown(identity, started, shownBefore + request.key)
    }

    // Fails closed: a set that can't be read presents nothing, and nothing is saved over it.
    private suspend fun loadShown(identity: String, started: Int): Set<String>? {
        synchronized(lock) {
            if (generation != started) return null
            if (shownFor == identity) return shown.toSet()
        }
        val stored = runSuspendCatching { shownRequests.load(identity) }.getOrElse {
            Logger.warn("Failed to read the shown payment requests", it, context = TAG)
            return null
        }
        return synchronized(lock) {
            if (generation != started) return null
            shown.clear()
            shown += stored
            shownFor = identity
            stored
        }
    }

    private suspend fun saveShown(identity: String, started: Int, keys: Set<String>) {
        synchronized(lock) {
            if (generation != started || shownFor != identity) return
            shown.clear()
            shown += keys
        }
        runSuspendCatching { shownRequests.save(identity, keys) }
            .onFailure { Logger.warn("Failed to save the shown payment requests", it, context = TAG) }
    }

    fun reset() = synchronized(lock) {
        generation++
        shown.clear()
        shownFor = null
        payable.update { emptySet() }
    }

    /** Resets, then waits out a check or mark under way, so none saves the shown requests after a wipe. */
    suspend fun resetForWipe() {
        reset()
        checkMutex.withLock {}
    }
}

/**
 * The payment requests whose sheet was shown, by identity, in the keychain as master keeps them: they outlast the
 * identity's Paykit store, so switching back to an identity opens none of them again, and a wipe clears them.
 */
@Singleton
class PaykitShownRequests @Inject constructor(
    private val keychain: Keychain,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private val KEY = Keychain.Key.PAYKIT_SHOWN_PAYMENT_REQUESTS.name
    }

    private val mutex = Mutex()

    /** The requests shown to [identity]; throws when the stored set can't be read. */
    suspend fun load(identity: String): Set<String> = withContext(ioDispatcher) { read()[identity].orEmpty() }

    /** Saves [keys] for [identity]; a stored set that can't be read is never saved over. */
    suspend fun save(identity: String, keys: Set<String>) = withContext(ioDispatcher) {
        mutex.withLock {
            val all = read()
            val next = if (keys.isEmpty()) all - identity else all + (identity to keys)
            keychain.upsertString(KEY, Json.encodeToString(next))
        }
    }

    private fun read(): Map<String, Set<String>> =
        keychain.loadString(KEY)?.let { Json.decodeFromString<Map<String, Set<String>>>(it) }.orEmpty()
}
