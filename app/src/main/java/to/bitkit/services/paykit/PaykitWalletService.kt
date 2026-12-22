package to.bitkit.services.paykit

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.AccountEvent
import com.synonym.paykit.DispatchRefusalKind
import com.synonym.paykit.FeedWake
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.NoticeSubject
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletEnrollment
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletHost
import com.synonym.paykit.WalletNoticeKind
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import to.bitkit.async.appScope
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.withWipeLock
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.PubkyService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds

/**
 * Paykit v0.2's wallet on this device: it enrolls the user's own identity (or reopens the installed app), resumes the
 * payments a restart cut short and reads the feed. Off while [PaykitFeatureFlags] is off.
 */
@Singleton
class PaykitWalletService @Inject constructor(
    private val store: PaykitWalletStore,
    private val pubkyService: PubkyService,
    private val keychain: Keychain,
    private val json: Json,
    private val pubkyRepo: Lazy<PubkyRepo>,
    private val lightningRepo: Lazy<LightningRepo>,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitWalletService"
        private const val FEED_WAIT_SECONDS = 60u
        private val RETRY_DELAY = 30.seconds
        private val LISTING_DELAY = 1.seconds

        /** Acknowledges through the last of the leading events this layer handles; the rest wait for the flows. */
        fun lastHandledId(events: List<WalletEvent>): ByteArray? {
            var through: ByteArray? = null
            for (event in events) {
                if (!isHandled(event.data)) break
                through = event.id
            }
            return through
        }

        fun isHandled(data: WalletEventData): Boolean = when (data) {
            is WalletEventData.Account -> account(data.event).second
            is WalletEventData.Inbox, is WalletEventData.Delivery, is WalletEventData.Record,
            is WalletEventData.Key, is WalletEventData.Recovery,
            -> false

            is WalletEventData.Other -> true
        }

        fun eventName(data: WalletEventData): String = when (data) {
            is WalletEventData.Inbox -> "inbox"
            is WalletEventData.Delivery -> "delivery"
            is WalletEventData.Record -> "record"
            is WalletEventData.Key -> "key"
            is WalletEventData.Account -> "account.${account(data.event).first}"
            is WalletEventData.Recovery -> "recovery"
            is WalletEventData.Other -> "other"
        }

        /** Account events that only inform are handled here; those the user must see wait for the flows. */
        @Suppress("CyclomaticComplexMethod")
        fun account(event: AccountEvent): Pair<String, Boolean> = when (event) {
            is AccountEvent.Alarm -> "alarm" to false
            is AccountEvent.IdentityUpdated -> "identity_updated" to true
            is AccountEvent.RenewalSeen -> "renewal_seen" to true
            is AccountEvent.CertificateTaken -> "certificate_taken" to true
            is AccountEvent.MemberDropped -> "member_dropped" to true
            is AccountEvent.MemberChanged -> "member_changed" to true
            is AccountEvent.CertificateRefused -> "certificate_refused" to false
            is AccountEvent.RecordPublishFailed -> "record_publish_failed" to true
            is AccountEvent.RecordEditsHeld -> "record_edits_held" to false
            is AccountEvent.RecordBaseUnread -> "record_base_unread" to false
            is AccountEvent.OwnRecordConflict -> "own_record_conflict" to false
            is AccountEvent.Removed -> "removed" to false
            is AccountEvent.Left -> "left" to false
            is AccountEvent.AccountGone -> "account_gone" to false
            is AccountEvent.AccountBack -> "account_back" to true
            is AccountEvent.ClockSkew -> "clock_skew" to false
            is AccountEvent.PeerEquivocation -> "peer_equivocation" to false
            is AccountEvent.DenyListChangeRefused -> "deny_list_change_refused" to false
            is AccountEvent.ListsUnverified -> "lists_unverified" to false
            is AccountEvent.ListsDiffer -> "lists_differ" to false
            is AccountEvent.Other -> "other" to false
        }

        @Suppress("CyclomaticComplexMethod")
        fun noticeName(kind: WalletNoticeKind): String = when (kind) {
            WalletNoticeKind.PAID_AFTER_FAILED -> "paid_after_failed"
            WalletNoticeKind.HELD_WITHOUT_PAY -> "held_without_pay"
            WalletNoticeKind.MESSAGE_GIVEN_UP -> "message_given_up"
            WalletNoticeKind.ALLOWANCE_PLACEMENT_EXPIRED -> "allowance_placement_expired"
            WalletNoticeKind.ALLOWANCE_ACCEPTANCE_BEFORE_LOSS -> "allowance_acceptance_before_loss"
            WalletNoticeKind.ALLOWANCE_WITHDRAWAL_CONFIRMED -> "allowance_withdrawal_confirmed"
            WalletNoticeKind.POSSIBLY_DELIVERED -> "possibly_delivered"
            WalletNoticeKind.LIST_DELIVERY_UNKNOWN -> "list_delivery_unknown"
            WalletNoticeKind.BLOCKED_MESSAGES_LOST -> "blocked_messages_lost"
            WalletNoticeKind.SETTLEMENT_BUCKET_FULL -> "settlement_bucket_full"
            WalletNoticeKind.CREDIT_NEEDS_USER -> "credit_needs_user"
            WalletNoticeKind.SETTLEMENT_MARKS_CHANGED -> "settlement_marks_changed"
            WalletNoticeKind.SETTLEMENT_CREDITED_TWICE -> "settlement_credited_twice"
            WalletNoticeKind.SETTLEMENT_CREDITED_ELSEWHERE -> "settlement_credited_elsewhere"
            WalletNoticeKind.DROPPED_MESSAGES_LOST -> "dropped_messages_lost"
            WalletNoticeKind.BLOCK_FLOOR_HELD -> "block_floor_held"
            WalletNoticeKind.FLOOR_RAISE_WAITING -> "floor_raise_waiting"
            WalletNoticeKind.AUTOMATIC_PAYMENTS_HELD -> "automatic_payments_held"
            WalletNoticeKind.STOP_NOT_RECORDED -> "stop_not_recorded"
            WalletNoticeKind.PUBLIC_ENDPOINT_CHANGE_NOT_PUBLISHED -> "public_endpoint_change_not_published"
            WalletNoticeKind.OTHER -> "other"
        }

        fun subjectName(subject: NoticeSubject?): String = when (subject) {
            null -> "none"
            is NoticeSubject.Bucket -> "bucket"
            is NoticeSubject.Changed -> "changed"
            is NoticeSubject.Conflicting -> "conflicting"
            is NoticeSubject.Tag -> "tag"
            is NoticeSubject.RequestedProof -> "requested_proof"
            is NoticeSubject.CreditedElsewhere -> "credited_elsewhere"
            is NoticeSubject.Other -> "other"
        }

        @Suppress("CyclomaticComplexMethod")
        fun refusalName(kind: DispatchRefusalKind): String = when (kind) {
            is DispatchRefusalKind.Stopped -> "stopped"
            is DispatchRefusalKind.Left -> "left"
            is DispatchRefusalKind.Gone -> "gone"
            is DispatchRefusalKind.RecoveryRequired -> "recovery_required"
            is DispatchRefusalKind.Approval -> "approval"
            is DispatchRefusalKind.NotJoined -> "not_joined"
            is DispatchRefusalKind.RestoreQuestionOpen -> "restore_question_open"
            is DispatchRefusalKind.BackupNamingKey -> "backup_naming_key"
            is DispatchRefusalKind.NotNow -> "not_now"
            is DispatchRefusalKind.Usage -> "usage"
            is DispatchRefusalKind.Certificate -> "certificate"
            is DispatchRefusalKind.CarriedTooLarge -> "carried_too_large"
            is DispatchRefusalKind.PastReplayWindow -> "past_replay_window"
            is DispatchRefusalKind.DeliveryGivenUp -> "delivery_given_up"
            is DispatchRefusalKind.DeliveryTooLarge -> "delivery_too_large"
            is DispatchRefusalKind.KeptBatchesAhead -> "kept_batches_ahead"
            is DispatchRefusalKind.DutiesTooLarge -> "duties_too_large"
            is DispatchRefusalKind.DenyListFull -> "deny_list_full"
            is DispatchRefusalKind.Unknown -> "unknown"
        }

        /** A loggable description: Paykit's codes and context, never what a service, record or store said. */
        @Suppress("CyclomaticComplexMethod")
        fun describe(error: Throwable): String = when (error) {
            is WalletException -> when (error) {
                is WalletException.InvalidInput -> "invalid_input field=${error.field}"
                is WalletException.SourceDeviceUnaccountedFor -> "source_device_unaccounted_for"
                is WalletException.NotJoined -> "not_joined"
                is WalletException.RestoreQuestionOpen -> "restore_question_open"
                is WalletException.EnrollmentUnavailable -> "enrollment_unavailable"
                is WalletException.EnrollmentConflict -> "enrollment_conflict"
                is WalletException.SignerRestoreRequired -> "signer_restore_required"
                is WalletException.ApprovalRefused -> "approval_refused"
                is WalletException.RandomUnavailable -> "random_unavailable"
                is WalletException.Storage -> "storage ${storageName(error.failure)}"
                is WalletException.Closed -> "closed"
                is WalletException.Reentrant -> "reentrant"
                is WalletException.PaymentMethodWithoutLookup -> "payment_method_without_lookup"
                is WalletException.RuntimeUnavailable -> "runtime_unavailable"
                is WalletException.NeedsUser -> describe("needs_user", error.failure)
                is WalletException.RetryLater -> describe("retry_later", error.failure)
                is WalletException.OutcomeUnknown -> describe("outcome_unknown", error.failure)
                is WalletException.NotSent -> describe("not_sent", error.failure)
                is WalletException.Permanent -> describe("permanent", error.failure)
                is WalletException.Recovery -> describe("recovery", error.failure)
            }

            is StorageException -> "storage ${storageName(error)}"
            is HomeserverException -> when (error) {
                is HomeserverException.Refused -> "homeserver refused"
                is HomeserverException.Timeout -> "homeserver timeout"
                is HomeserverException.TooLarge -> "homeserver too_large"
                is HomeserverException.Unavailable -> "homeserver unavailable"
            }

            else -> "unexpected"
        }

        private fun storageName(error: StorageException): String = when (error) {
            is StorageException.Corrupt -> "corrupt"
            is StorageException.Full -> "full"
            is StorageException.InUse -> "in_use"
            is StorageException.NotOwner -> "not_owner"
            is StorageException.Other -> "other"
            is StorageException.TooLarge -> "too_large"
            is StorageException.Unavailable -> "unavailable"
            is StorageException.Unknown -> "unknown"
        }

        private fun describe(name: String, failure: WalletFailure): String {
            val refusal = failure.dispatchRefusal()?.let { " dispatch_refusal=${refusalName(it.kind())}" }.orEmpty()
            return "$name code=${failure.code()} context=${failure.context()}$refusal"
        }
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val mutex = Mutex()
    private var feedJob: Job? = null

    // Moved on first by every stop (shutdown, sign-out, wipe), so a start that began before it never opens after it.
    private val generation = AtomicLong(0L)

    // Set while a wallet reset removes the identity's state, so no start signs in or opens before it is all gone.
    @Volatile
    private var isTearingDown = false

    private val isSignerRestoreAllowed = AtomicBoolean(false)

    @Volatile
    private var resumedWallet: NativeWallet? = null

    // Doubles while the records stay unlisted, up to the usual retry delay.
    private var listingDelay = LISTING_DELAY

    /** The open wallet, for hosts that call it directly (paykit-wake). */
    @Volatile
    var nativeWallet: NativeWallet? = null
        private set

    private val opens = AtomicLong(0L)
    private val _openToken = MutableStateFlow(0L)

    /** Names the open wallet: a new number at each open, 0 while closed, so its contacts can be read while not 0. */
    val openToken: StateFlow<Long> = _openToken.asStateFlow()

    /** Opens the wallet of the signed-in identity once [PubkyRepo] has restored its session. */
    suspend fun start(): Unit = withContext(ioDispatcher) {
        if (!PaykitFeatureFlags.arePaymentsAvailable) return@withContext
        val dispatchOrigin = Env.paykitDispatchOrigin ?: return@withContext
        start(dispatchOrigin)
    }

    /**
     * The user opened the app or asked for the wallet, so its enrollment may restore the signer once. A retry that runs
     * by itself never restores it again, so two devices of one identity can't take signing from each other in turns.
     */
    fun allowSignerRestore() = isSignerRestoreAllowed.set(true)

    @VisibleForTesting
    internal fun mayRestoreSigner(isCurrent: () -> Boolean): Boolean =
        isCurrent() && isSignerRestoreAllowed.compareAndSet(true, false)

    /** Whether a wallet can open for the signed-in identity: payments on, a Dispatch set and Bitkit's own key. */
    fun canOpen(): Boolean = canOpen(PaykitFeatureFlags.arePaymentsAvailable, Env.paykitDispatchOrigin)

    @VisibleForTesting
    internal fun canOpen(paymentsAvailable: Boolean, dispatchOrigin: String?): Boolean {
        if (!paymentsAvailable || dispatchOrigin == null) return false
        // A key that can't be read fails the caller, never counts as none.
        return keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name) != null &&
            !keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)
    }

    private val startsUnderway = MutableStateFlow(0)

    /** How many starts are opening the wallet; while any is, its contacts are not read yet. */
    val startsInProgress: StateFlow<Int> = startsUnderway.asStateFlow()

    // The open that counts as a start until its contacts are read, 0 for none, so no screen shows none while Ring
    // contacts move first.
    private val unreadOpen = AtomicLong(0L)

    /** Ends the start [open] counts until [PubkyRepo] has read its contacts; a closed or later open keeps its own. */
    fun markContactsRead(open: Long) {
        if (open != 0L && unreadOpen.compareAndSet(open, 0L)) startsUnderway.update { it - 1 }
    }

    @VisibleForTesting
    internal suspend fun start(dispatchOrigin: String): Unit = withContext(ioDispatcher) {
        startsUnderway.update { it + 1 }
        try {
            startLocked(dispatchOrigin)
        } finally {
            startsUnderway.update { it - 1 }
        }
    }

    private suspend fun startLocked(dispatchOrigin: String) {
        // Generation first: a reset sets the flag before it moves the generation, so one of the two catches it.
        val startedAt = generation.get()
        // A wallet set but not yet named by its token is still opening: the lock below waits for it.
        val isRunning = nativeWallet != null && _openToken.value != 0L
        if (isRunning || isTearingDown) return
        val secretKeyHex = ownSecretKeyHex() ?: return
        // Outside the lock: a sign-out holds the identity's lock while it waits for this one.
        val isCurrent = { !isTearingDown && generation.get() == startedAt }
        pubkyRepo.get().ensureDispatchSession(secretKeyHex, isCurrent).onFailure {
            Logger.warn("Failed to extend the Pubky session for Paykit", it, context = TAG)
            return
        }
        mutex.withLock {
            // A stop, sign-out or switch since this start began wins: the wallet stays closed.
            if (!isCurrent() || nativeWallet != null || ownSecretKeyHex() != secretKeyHex) return@withLock
            val wallet = runSuspendCatching { open(secretKeyHex, dispatchOrigin, isCurrent) }
                .onFailure { Logger.error("Failed to open Paykit wallet: '${describe(it)}'", context = TAG) }
                .getOrNull() ?: return@withLock
            // A reset that began during the open finds the wallet closed, never running.
            runIfCurrent(wallet, isCurrent())
        }
    }

    /** Runs a wallet just opened, or shuts it down when a stop overtook the open, even if the start is cancelled. */
    @VisibleForTesting
    internal suspend fun runIfCurrent(wallet: NativeWallet, isCurrent: Boolean) {
        // A start cancelled meanwhile, as by a node stop, leaves the wallet closed too.
        if (isCurrent && currentCoroutineContext().isActive) return runWallet(wallet)
        withContext(NonCancellable) {
            runSuspendCatching { wallet.shutdown() }
                .onFailure { Logger.warn("Failed to shut down stale Paykit wallet: '${describe(it)}'", context = TAG) }
        }
    }

    /** A node start opens the wallet; an identity that becomes active after that (create, restore) opens it here. */
    fun startIfNodeRunning() {
        if (lightningRepo.get().lightningState.value.nodeLifecycleState.isRunning()) launchStart()
    }

    /** Opens the wallet in the background unless it is open, so a cancelled or failed start can retry. */
    fun launchStart(): Job = scope.launch { start() }

    @VisibleForTesting
    internal fun runWallet(wallet: NativeWallet) {
        nativeWallet = wallet
        listingDelay = LISTING_DELAY
        val open = opens.incrementAndGet()
        if (unreadOpen.getAndSet(open) == 0L) startsUnderway.update { it + 1 }
        _openToken.update { open }
        feedJob = scope.launch { runFeed(wallet) }
    }

    /** The identities this one keeps as contacts on its Dispatch allow list. */
    suspend fun contacts(): List<String> = withContext(ioDispatcher) {
        whileOpen {
            val list = openWallet().allowList()
            list.peers
                .filter { peer -> peer.kept && list.deny.none { it.contentEquals(peer.pubky) } }
                .mapNotNull { PubkyPublicKeyFormat.fromBytes(it.pubky) }
        }
    }

    /**
     * Adds contacts the user chose: a blocked peer is unblocked, then kept. Being kept alone lets a peer write first,
     * so it needs no reply grant.
     */
    suspend fun keepContacts(publicKeys: List<String>) = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            val denied = wallet.allowList().deny
            distinctPeers(publicKeys).forEach { peer ->
                requireStillOpen(wallet)
                if (denied.any { it.contentEquals(peer) }) wallet.unblock(peer)
                wallet.keepPeer(peer)
            }
        }
    }

    /** Adds those of [publicKeys] that are neither contacts nor blocked, as an import does, and returns them. */
    suspend fun importContacts(publicKeys: List<String>): List<String> = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            val list = wallet.allowList()
            val known = (list.deny + list.peers.filter { it.kept }.map { it.pubky }).map { it.toList() }.toSet()
            distinctPeers(publicKeys).filter { it.toList() !in known }.mapNotNull { peer ->
                requireStillOpen(wallet)
                wallet.keepPeer(peer)
                PubkyPublicKeyFormat.fromBytes(peer)
            }
        }
    }

    // One entry per identity, whatever encodings of its key the input holds.
    private fun distinctPeers(publicKeys: List<String>): List<ByteArray> =
        publicKeys.map(::peer).distinctBy { it.toList() }

    /**
     * Deletes a contact: both reasons it was admitted go, so it can't write first until the user adds it back. It is
     * not blocked, so a request it sent before can still be paid.
     */
    suspend fun deleteContact(publicKey: String) = withContext(ioDispatcher) {
        whileOpen {
            removePeer(openWallet(), peer(publicKey))
        }
    }

    /** Deletes every contact, as deleting the profile does. */
    suspend fun deleteAllContacts() = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            wallet.allowList().peers.filter { it.kept }.forEach { removePeer(wallet, it.pubky) }
        }
    }

    // Calls only what the peer holds: removing a reason it lacks isn't documented as a no-op.
    private suspend fun removePeer(wallet: NativeWallet, peer: ByteArray) {
        requireStillOpen(wallet)
        val allowed = wallet.allowList().peers.firstOrNull { it.pubky.contentEquals(peer) }
        if (allowed?.reply != null) wallet.removeReply(peer)
        requireStillOpen(wallet)
        // Last, so a deletion cut short leaves the peer kept, and deleting all contacts again finishes it.
        if (allowed?.kept == true) wallet.removeKeptPeer(peer)
    }

    // A stop or sign-out on the way ends a contact change: what is left belongs to no one, or to the next identity.
    private fun requireStillOpen(wallet: NativeWallet) {
        if (nativeWallet !== wallet) throw PaykitWalletClosedError()
    }

    private fun openWallet(): NativeWallet = nativeWallet ?: throw PaykitWalletClosedError()

    // A wallet shut down during a call fails it as closed, like one shut down before it.
    private inline fun <T> whileOpen(block: () -> T): T = try {
        block()
    } catch (_: WalletException.Closed) {
        throw PaykitWalletClosedError()
    }

    private fun peer(publicKey: String): ByteArray =
        requireNotNull(PubkyPublicKeyFormat.toBytes(publicKey)) { "Invalid Pubky public key" }

    /** Ends the feed and releases the store's writer, so another handle can open it. */
    suspend fun shutdown() = stop { shutdownLocked() }

    /**
     * Sign-out or an identity switch: the wallet stops, and its enrollment and store stay on this device, so the same
     * identity opens the same app again when it signs in.
     */
    suspend fun signOut() = stop {
        shutdownLocked()
        allowSignerRestore()
    }

    /** The wallet wipe: the enrollment marker goes with the keychain wipe. */
    suspend fun wipe() = stop {
        shutdownLocked()
        allowSignerRestore()
        store.delete()
    }

    /** Keeps the wallet closed, and every start refused, until [block] has removed the identity's state. */
    suspend fun <T> tearingDown(block: suspend () -> T): T {
        isTearingDown = true
        return try {
            generation.incrementAndGet()
            // Waits for an open already under way, which then shuts its wallet down instead of running it.
            mutex.withWipeLock {}
            block()
        } finally {
            isTearingDown = false
        }
    }

    // The generation moves at the call, so a start in flight ends. The rest runs in this service's own scope: a caller
    // that is cancelled or stops waiting leaves it to finish, so the store's writer is released and a later start
    // waits for it.
    private suspend fun <T> stop(block: suspend () -> T): T {
        generation.incrementAndGet()
        return scope.async { mutex.withLock { block() } }.await()
    }

    private suspend fun shutdownLocked() {
        val feed = feedJob
        feedJob = null
        feed?.cancel()
        val wallet = nativeWallet
        nativeWallet = null
        _openToken.update { 0L }
        if (unreadOpen.getAndSet(0L) != 0L) startsUnderway.update { it - 1 }
        if (wallet != null) {
            runSuspendCatching { wallet.shutdown() }
                .onFailure { Logger.warn("Failed to shut down Paykit wallet: '${describe(it)}'", context = TAG) }
        }
        // A wipe deletes the store next, so the feed must have stopped using it.
        feed?.join()
    }

    private fun ownSecretKeyHex(): String? = runCatching {
        keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
            ?.takeUnless { keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name) }
    }.onFailure { Logger.warn("Failed to read the Pubky identity key for Paykit", it, context = TAG) }.getOrNull()

    /**
     * The marker of an enrollment of [identity] this app can resume, or null once a stale one and the store it named
     * are gone.
     */
    @VisibleForTesting
    internal suspend fun resumableEnrollment(
        stateStore: PaykitEnrollmentStateStore,
        identity: String,
    ): PaykitEnrollmentState? {
        val loaded = stateStore.loadFor(identity)
        // An enrollment for other scopes, even half done, is dropped and Bitkit enrolls anew with its own.
        val state = loaded?.takeIf { it.scopes == PaykitEnrollmentState.SCOPES }
        if (loaded != null && state == null) stateStore.delete()
        // No marker for this identity on this device: the store was copied or restored, or belongs to the identity
        // signed in before, so it never goes live; enroll anew.
        if (state == null && store.exists) store.delete()
        // An installed enrollment whose store is gone, as after a wipe cut short, can't load: enroll anew.
        if (state?.appId != null && !store.exists) {
            stateStore.delete()
            return null
        }
        return state
    }

    private suspend fun open(
        secretKeyHex: String,
        dispatchOrigin: String,
        isCurrent: () -> Boolean,
    ): NativeWallet {
        val identity = pubkyService.publicKeyFromSecret(secretKeyHex)
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val state = resumableEnrollment(stateStore, identity)

        val host = WalletHost(
            store,
            PaykitHomeserver(scope, pubkyService::sessionSecret),
            PaykitRefusingPaymentMethod(),
            PaykitRefusingPaymentMethod.declaration,
            PaykitRefusingPaymentMethod.endpoints,
        )
        state?.appId?.let { return host.load(it.fromHex()) }

        val identitySecret = secretKeyHex.fromHex()
        try {
            val flow = PaykitEnrollmentFlow(
                steps = PaykitSdkEnrollmentSteps(WalletEnrollment(store), host),
                stateStore = stateStore,
                clientId = PubkyService.clientId,
            )
            return flow.enroll(identity, identitySecret, dispatchOrigin) { mayRestoreSigner(isCurrent) }
        } finally {
            identitySecret.fill(0)
        }
    }

    private suspend fun runFeed(wallet: NativeWallet) {
        while (currentCoroutineContext().isActive) {
            runSuspendCatching { readFeedOnce(wallet) }
                .onSuccess { shouldWait -> if (shouldWait) delay(RETRY_DELAY) }
                .onFailure {
                    // A wallet shut down under the read has no feed left to read.
                    if (it is WalletException.Closed) return
                    Logger.warn("Failed to read Paykit feed: '${describe(it)}'", context = TAG)
                    delay(RETRY_DELAY)
                }
        }
    }

    /** Resumes the payments of an open wallet; a resume that failed is tried again at the next read. */
    private suspend fun resumePaymentsOnce(wallet: NativeWallet) {
        if (resumedWallet === wallet) return
        runSuspendCatching { wallet.resumePayments() }
            .onSuccess {
                resumedWallet = wallet
                Logger.info("Resumed Paykit payments with '${it.size}' outcomes", context = TAG)
            }
            .onFailure {
                // A wallet shut down under the resume has no feed left to read.
                if (it is WalletException.Closed) throw it
                Logger.warn("Failed to resume Paykit payments: '${describe(it)}'", context = TAG)
            }
    }

    internal suspend fun readFeedOnce(wallet: NativeWallet): Boolean {
        val report = wallet.receive()
        report.events.forEach { Logger.debug("Received Paykit event '${eventName(it.data)}'", context = TAG) }
        lastHandledId(wallet.unacknowledgedEvents())?.let { wallet.acknowledgeEvents(it) }
        // After an enrollment the records are listed over several reads, and payments can't resume before that ends.
        val isListed = report.recordsUnlisted == null
        if (isListed && (report.stopped || !report.more)) resumePaymentsOnce(wallet)
        wallet.flush()
        wallet.notices().forEach {
            Logger.info(
                "Received Paykit notice '${noticeName(it.kind)}' subject '${subjectName(it.settlement)}'",
                context = TAG,
            )
        }
        // A stopped feed reports more until the event is handled, so it waits instead of reading again at once.
        if (report.stopped) {
            Logger.warn("Stopped Paykit feed at an event it needs handled", context = TAG)
            return true
        }
        if (report.more) return false
        if (!isListed) {
            delay(listingDelay)
            listingDelay = minOf(listingDelay * 2, RETRY_DELAY)
            return false
        }
        listingDelay = LISTING_DELAY
        return when (wallet.feedWait(FEED_WAIT_SECONDS)) {
            FeedWake.READY, FeedWake.QUIET, FeedWake.READ_NOW -> false
            FeedWake.READ_LATER, FeedWake.OTHER -> true
        }
    }
}

/** Contacts live on the wallet's allow list, which is reachable only while the wallet is open. */
class PaykitWalletClosedError : AppError("Paykit wallet is not open")
