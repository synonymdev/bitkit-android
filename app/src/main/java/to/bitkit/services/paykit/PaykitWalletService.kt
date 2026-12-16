package to.bitkit.services.paykit

import androidx.annotation.VisibleForTesting
import com.synonym.paykit.AccountEvent
import com.synonym.paykit.BackupDevice
import com.synonym.paykit.DispatchRefusalKind
import com.synonym.paykit.FeedWake
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.NoticeSubject
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletConfig
import com.synonym.paykit.WalletEnrollment
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletHost
import com.synonym.paykit.WalletHostInterface
import com.synonym.paykit.WalletNoticeKind
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import to.bitkit.async.appScope
import to.bitkit.data.backup.PaykitWalletBackupRecord
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.fromBase64
import to.bitkit.ext.fromHex
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toBase64
import to.bitkit.ext.toHex
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.services.PubkyService
import to.bitkit.usecases.KeepContactPaymentsOnUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
    private val requests: Lazy<PaykitWalletRequests>,
    private val rails: Lazy<PaykitLivePaymentRails>,
    private val usdtRail: Lazy<PaykitUsdtLiveRail>,
    private val paymentChecks: Lazy<PaykitPaymentChecks>,
    private val usdtContacts: Lazy<PaykitUsdtContacts>,
    private val publicEndpoints: Lazy<PublicPaykitRepo>,
    private val allowances: Lazy<PaykitWalletAllowances>,
    private val reminders: Lazy<PaykitSubscriptionReminders>,
    private val keepContactPaymentsOn: Lazy<KeepContactPaymentsOnUseCase>,
    private val backupStore: PaykitWalletBackupStore,
    private val restore: Lazy<PaykitWalletRestore>,
    private val push: Lazy<PaykitPush>,
    private val receipts: Lazy<PaykitReceipts>,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitWalletService"
        private const val FEED_WAIT_SECONDS = 60u

        // A wake reads a few pages at most; the app's open reads the rest.
        private const val WAKE_READS = 5
        private val RETRY_DELAY = 30.seconds

        /** How long a teardown waits for the homeserver to take the public endpoints down. */
        private val WITHDRAW_TIMEOUT = 15.seconds
        private const val BACKUP_NAMING_KEY = "backup_naming_key"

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
            // Raised as a notice here: nothing to confirm, as a later record ends it.
            is AccountEvent.OwnRecordConflict -> "own_record_conflict" to true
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

        /** Whether the Dispatch refused a restore because the backup's naming key isn't authenticated. */
        fun isBackupNamingKey(error: Throwable): Boolean =
            (error as? WalletException.Recovery)?.failure?.code() == BACKUP_NAMING_KEY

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

    // A wallet restored or enrolled that hasn't run yet: its first run marks the backup changed, as one a stop
    // overtook is loaded again later without a change of its own.
    private var isBackupOwed = false

    // Moved on first by every stop (shutdown, sign-out, wipe), so a start that began before it never opens after it.
    @VisibleForTesting
    internal val generation = AtomicLong(0L)

    // Set while a wallet reset removes the identity's state, so no start signs in or opens before it is all gone.
    @Volatile
    private var isTearingDown = false

    private val _signerTakeoverNeeded = MutableStateFlow(false)

    /** Enrollment found another signer for this identity and waits for the user's yes to take signing over. */
    val signerTakeoverNeeded: StateFlow<Boolean> = _signerTakeoverNeeded.asStateFlow()

    private val takeoverLock = Any()

    // The yeses whose start still runs: each holds only for the start it launched, a second yes, as from a double tap,
    // doesn't void the first, and a stop voids them all.
    private val takeoverConsents = mutableSetOf<TakeoverConsent>()

    // Moved on by every answer, so a start that began before the user answered never asks again.
    @VisibleForTesting
    internal val takeoverAnswers = AtomicLong(0L)

    private val _restoreDeviceNeeded = MutableStateFlow(false)

    /** A restored backup waits to install its wallet here until the user says who has the device it came from. */
    val restoreDeviceNeeded: StateFlow<Boolean> = _restoreDeviceNeeded.asStateFlow()

    private val _isBackupNamingKeyRefused = MutableStateFlow(false)

    /**
     * The Dispatch couldn't authenticate the backup's naming key (Dispatch spec 12.4): restoring needs a backup with a
     * signed part, or this device approves the app again as a new one.
     */
    val isBackupNamingKeyRefused: StateFlow<Boolean> = _isBackupNamingKeyRefused.asStateFlow()

    private val _hasOwnRecordConflict = MutableStateFlow(false)

    /** Two records of this app share one update time, so the earlier accepted one stays until a later one ends it. */
    val hasOwnRecordConflict: StateFlow<Boolean> = _hasOwnRecordConflict.asStateFlow()

    // The generation the restore question was asked in: an answer after a stop or sign-out answers nothing.
    @VisibleForTesting
    internal val restoreAskedIn = AtomicReference<Long?>(null)

    // Own record conflicts already raised, so one the acknowledgement can't pass yet isn't raised every pass.
    private val raisedConflicts = ConcurrentHashMap.newKeySet<String>()

    // The user's answer and its generation, held only for the start it triggers, so no later start restores unasked.
    @Volatile
    private var restoreDevice: Pair<Long, BackupDevice>? = null

    private val _backupVersion = MutableStateFlow(0L)

    /** Moves on when the wallet may hold something its last backup doesn't, as v0.2 has no backup counter. */
    val backupVersion: StateFlow<Long> = _backupVersion.asStateFlow()

    /** The open wallet, for hosts that call it directly (paykit-wake). */
    @Volatile
    var nativeWallet: NativeWallet? = null
        private set

    // The identity the open wallet was opened for, so its backup names that one whatever the keychain holds since.
    @Volatile
    private var openedFor: Pair<NativeWallet, String?>? = null

    private val opens = AtomicLong(0L)
    private val _openToken = MutableStateFlow(0L)

    /** Names the open wallet: a new number at each open, 0 while closed, so its contacts can be read while not 0. */
    val openToken: StateFlow<Long> = _openToken.asStateFlow()

    /** Opens the wallet of the signed-in identity once [PubkyRepo] has restored its session. */
    suspend fun start(): Unit = start(takeoverConsent = null)

    private suspend fun start(takeoverConsent: TakeoverConsent?): Unit = withContext(ioDispatcher) {
        if (!PaykitFeatureFlags.arePaymentsAvailable) return@withContext
        val dispatchOrigin = Env.paykitDispatchOrigin ?: return@withContext
        start(dispatchOrigin, takeoverConsent)
    }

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
    internal suspend fun start(dispatchOrigin: String, takeoverConsent: TakeoverConsent? = null): Unit =
        withContext(ioDispatcher) {
            startsUnderway.update { it + 1 }
            try {
                startLocked(dispatchOrigin, takeoverConsent)
            } finally {
                startsUnderway.update { it - 1 }
            }
        }

    private suspend fun startLocked(dispatchOrigin: String, takeoverConsent: TakeoverConsent?) {
        // Generation first: a reset sets the flag before it moves the generation, so one of the two catches it.
        val startedAt = generation.get()
        // While the takeover question is open only its answer starts the wallet, so a joined start can't open past it.
        // A wallet set but not yet named by its token is still opening: the lock below waits for it.
        val isRunning = nativeWallet != null && _openToken.value != 0L
        if (isRunning || isTearingDown || _signerTakeoverNeeded.value) return
        // A backup restore under way may still bring this identity's wallet: enrolling before it would strand it.
        if (keychain.exists(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name)) return
        val answersAtStart = takeoverAnswers.get()
        val secretKeyHex = ownSecretKeyHex() ?: return
        // Outside the lock: a sign-out holds the identity's lock while it waits for this one.
        val isCurrent = { !isTearingDown && generation.get() == startedAt }
        pubkyRepo.get().ensureDispatchSession(secretKeyHex, isCurrent).onFailure {
            Logger.warn("Failed to extend the Pubky session for Paykit", it, context = TAG)
            return
        }
        mutex.withLock {
            // A stop, sign-out or switch since this start began wins: the wallet stays closed.
            val isAsking = _signerTakeoverNeeded.value
            if (!isCurrent() || nativeWallet != null || isAsking || ownSecretKeyHex() != secretKeyHex) {
                return@withLock
            }
            // Derived before the open: nothing suspends between a live wallet and its run, so none leaks.
            val identity = runSuspendCatching { pubkyService.publicKeyFromSecret(secretKeyHex) }.getOrNull()
            val wallet = runSuspendCatching {
                open(secretKeyHex, dispatchOrigin, answersAtStart, takeoverConsent, startedAt)
            }
                .onFailure { Logger.error("Failed to open Paykit wallet: '${describe(it)}'", context = TAG) }
                .getOrNull() ?: return@withLock
            // A reset that began during the open finds the wallet closed, never running.
            runIfCurrent(wallet, isCurrent(), identity)
        }
    }

    /**
     * Opens the wallet for a push wake, as from a WorkManager worker in a cold process: it reads the feed and returns
     * the requests that can be paid, then always shuts down. It resumes no payment, pays nothing and acknowledges no
     * event, so the app's own open handles them. Null while the app holds the wallet, when payments are off, the
     * identity isn't enrolled on this device, or the open or the read fails.
     */
    suspend fun openForWake(): List<PaykitIncomingRequest>? = withContext(ioDispatcher) {
        if (!PaykitFeatureFlags.arePaymentsAvailable || Env.paykitDispatchOrigin == null) return@withContext null
        openForWake { appId -> host(PaykitWakePaymentMethod(paymentMethod())).load(appId) }
    }

    @VisibleForTesting
    internal suspend fun openForWake(load: suspend (ByteArray) -> NativeWallet): List<PaykitIncomingRequest>? =
        withContext(ioDispatcher) {
            val startedAt = generation.get()
            if (nativeWallet != null || isTearingDown) return@withContext null
            val secretKeyHex = ownSecretKeyHex() ?: return@withContext null
            val appId = wakeAppId(secretKeyHex) ?: return@withContext null
            val isCurrent = { !isTearingDown && generation.get() == startedAt }
            // Outside the lock, as in a start: a sign-out holds the identity's lock while it waits for this one.
            pubkyRepo.get().ensureDispatchSession(secretKeyHex, isCurrent).onFailure {
                Logger.warn("Failed to extend the Pubky session for a Paykit wake", it, context = TAG)
                return@withContext null
            }
            // A start opening the wallet holds the lock: the app has it, so the wake leaves it alone.
            if (!mutex.tryLock()) return@withContext null
            try {
                if (!isCurrent() || nativeWallet != null) return@withContext null
                val wallet = runSuspendCatching { load(appId) }
                    .onFailure { Logger.warn("Failed to open Paykit for a wake: '${describe(it)}'", context = TAG) }
                    .getOrNull() ?: return@withContext null
                readForWake(wallet)
            } finally {
                mutex.unlock()
            }
        }

    // Only an enrollment installed for this identity and Bitkit's scopes, with its store: a wake never enrolls or
    // drops one, which the app's own open does.
    private suspend fun wakeAppId(secretKeyHex: String): ByteArray? = runSuspendCatching {
        val identity = pubkyService.publicKeyFromSecret(secretKeyHex)
        KeychainPaykitEnrollmentStateStore(keychain, json).load()
            ?.takeIf { it.scopes == PaykitEnrollmentState.SCOPES }
            ?.takeIf { it.identity?.let { key -> PubkyPublicKeyFormat.matches(key, identity) } == true }
            ?.appId
            ?.takeIf { store.exists }
            ?.fromHex()
    }.onFailure { Logger.warn("Failed to read the Paykit enrollment for a wake", it, context = TAG) }.getOrNull()

    private suspend fun readForWake(wallet: NativeWallet): List<PaykitIncomingRequest>? = try {
        runSuspendCatching {
            var reads = 0
            do {
                val report = wallet.receive()
                reads++
            } while (report.more && !report.stopped && reads < WAKE_READS)
            wallet.requests().mapNotNull { request ->
                PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let { PaykitIncomingRequest.from(request, it) }
            }.filter { it.status == PaykitIncomingRequest.Status.PAYABLE }
        }.onFailure { Logger.warn("Failed to read Paykit for a wake: '${describe(it)}'", context = TAG) }.getOrNull()
    } finally {
        withContext(NonCancellable) {
            runSuspendCatching { wallet.shutdown() }
                .onFailure { Logger.warn("Failed to shut down Paykit after a wake: '${describe(it)}'", context = TAG) }
        }
    }

    /** Runs a wallet just opened, or shuts it down when a stop overtook the open, even if the start is cancelled. */
    @VisibleForTesting
    internal suspend fun runIfCurrent(wallet: NativeWallet, isCurrent: Boolean, identity: String? = null) {
        // A start cancelled meanwhile, as by a node stop, leaves the wallet closed too.
        if (isCurrent && currentCoroutineContext().isActive) {
            runWallet(wallet, identity)
            if (isBackupOwed) markBackupChanged()
            isBackupOwed = false
            return
        }
        withContext(NonCancellable) {
            runSuspendCatching { wallet.shutdown() }
                .onFailure { Logger.warn("Failed to shut down stale Paykit wallet: '${describe(it)}'", context = TAG) }
        }
    }

    /** A node start opens the wallet; an identity that becomes active after that (create, restore) opens it here. */
    fun startIfNodeRunning() {
        if (lightningRepo.get().lightningState.value.nodeLifecycleState.isRunning()) launchStart()
    }

    /** Opens the wallet in the background unless it is open, so a declined, cancelled or failed start can retry. */
    fun launchStart(): Job = scope.launch { start() }

    @VisibleForTesting
    internal fun runWallet(wallet: NativeWallet, identity: String? = null) {
        openedFor = wallet to identity
        nativeWallet = wallet
        // Opened all the same, by the yes or by a start that needed none: nothing is left to ask.
        _signerTakeoverNeeded.update { false }
        _restoreDeviceNeeded.update { false }
        _isBackupNamingKeyRefused.update { false }
        restoreAskedIn.set(null)
        val opened = CompletableDeferred<Unit>()
        feedJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Data changes only, subscribed before the open shows: the lists reading again changes nothing to back up.
            launch(start = CoroutineStart.UNDISPATCHED) { requests.get().dataChanges.collect { markBackupChanged() } }
            launch(start = CoroutineStart.UNDISPATCHED) { allowances.get().changes.collect { markBackupChanged() } }
            opened.await()
            val watching = CompletableDeferred<Unit>()
            launch {
                runSuspendCatching { publicEndpoints.get().watchReceipts { watching.complete(Unit) } }
                watching.complete(Unit)
            }
            launch {
                runSuspendCatching { push.get().follow(wallet) }
                    .onFailure { Logger.warn("Failed to follow Paykit push registration", it, context = TAG) }
            }
            launch {
                runSuspendCatching { reminders.get().followNotifications { requests.get().recurringRequests() } }
                    .onFailure { Logger.warn("Failed to follow the notification setting", it, context = TAG) }
            }
            // The watch's start clear goes first, so the first pass never republishes an invoice from before it.
            watching.await()
            runFeed(wallet)
        }
        val open = opens.incrementAndGet()
        if (unreadOpen.getAndSet(open) == 0L) startsUnderway.update { it + 1 }
        // Lists that failed while the wallet was closed read it now.
        requests.get().onReset()
        allowances.get().reload()
        publicEndpoints.get().resume()
        _openToken.update { open }
        opened.complete(Unit)
    }

    /** The user's answer to [signerTakeoverNeeded]: a yes lets only the start it triggers restore the signer here. */
    fun answerSignerTakeover(takeOver: Boolean) {
        // Read now, so a stop before the launch runs voids this yes. Held before the question closes, so a start in
        // between finds a yes under way instead of asking again.
        val consent = if (takeOver) holdConsent() else null
        // Underway before the question closes, so the screen that asked goes from it to loading, never to empty.
        if (takeOver) startsUnderway.update { it + 1 }
        // Counted once and at once: a start that begins after the answer must still be able to ask.
        recordSignerTakeoverAnswer()
        if (consent == null) return
        // On the service's scope: leaving the screen that asked must not stop the takeover.
        scope.launch { takeOverSigner(consent) { start(it) } }
            .invokeOnCompletion { startsUnderway.update { it - 1 } }
    }

    @VisibleForTesting
    internal suspend fun answerSignerTakeover(takeOver: Boolean, start: suspend (TakeoverConsent) -> Unit) {
        val consent = if (takeOver) holdConsent() else null
        recordSignerTakeoverAnswer()
        if (consent != null) takeOverSigner(consent, start)
    }

    private fun holdConsent() = TakeoverConsent(generation.get()).also {
        synchronized(takeoverLock) { takeoverConsents += it }
    }

    private fun recordSignerTakeoverAnswer() {
        _signerTakeoverNeeded.update { false }
        takeoverAnswers.incrementAndGet()
    }

    private suspend fun takeOverSigner(consent: TakeoverConsent, start: suspend (TakeoverConsent) -> Unit) {
        try {
            start(consent)
        } finally {
            synchronized(takeoverLock) { takeoverConsents -= consent }
        }
    }

    /**
     * The user's answer to [restoreDeviceNeeded]. A device that is lost, stolen or not known to be wiped can't have its
     * wallet restored here (Dispatch spec 12.4): the backup is dropped and this device enrolls anew.
     */
    fun answerRestoreDevice(device: BackupDevice) {
        // On the service's scope: leaving the screen that asked must not stop the restore.
        scope.launch { answerRestoreDevice(device) { start() } }
    }

    /** The user saw that the earlier record of this app stays until a later one. */
    fun dismissOwnRecordConflict() = _hasOwnRecordConflict.update { false }

    @VisibleForTesting
    internal suspend fun answerRestoreDevice(device: BackupDevice, start: suspend () -> Unit) {
        // Taken once under the lock, so of two answers only the first counts, a start in between never asks again,
        // and a wipe or sign-out under way never gets the old backup written back.
        val answer = mutex.withLock {
            val askedIn = restoreAskedIn.getAndSet(null)
            // A stop or teardown since the question was asked leaves the answer unused, and the next question up.
            if (askedIn == null || isTearingDown || generation.get() != askedIn) return
            _restoreDeviceNeeded.update { false }
            _isBackupNamingKeyRefused.update { false }
            val answer = askedIn to device
            if (device != BackupDevice.UNACCOUNTED_FOR) {
                restoreDevice = answer
            } else {
                backupStore.load()?.let { backupStore.save(it.copy(restorePending = false)) }
            }
            answer
        }
        if (device == BackupDevice.UNACCOUNTED_FOR) return start()
        try {
            start()
        } finally {
            if (restoreDevice === answer) restoreDevice = null
            // A start that failed before the backup installed, as offline, asks again so the user can retry.
            val isStillPending = nativeWallet == null && restoreAskedIn.get() == null &&
                backupStore.load()?.restorePending == true
            if (isStillPending) askRestore(answer.first) { _restoreDeviceNeeded.update { true } }
        }
    }

    /**
     * The open wallet's backup, or null while it is closed, when the last one is carried instead. A failed read of an
     * open wallet throws, so the upload fails rather than carrying a stale one.
     */
    suspend fun backup(): PaykitWalletBackup? {
        // One read takes the wallet with its identity, so a close while the backup is read never leaves it unnamed.
        val (wallet, identity) = openedFor ?: return null
        return runSuspendCatching {
            val appId = wallet.appId().toHex()
            val state = wallet.backup().toBase64()
            val outcomes = requests.get().outcomeLedger()
            // A close or switch while the ledger was read leaves the outcomes another's: the last backup is carried.
            PaykitWalletBackup(appId = appId, state = state, outcomes = outcomes, identity = identity)
                .takeIf { openedFor?.first === wallet }
        }.recoverCatching {
            // Closed under the read: as when it was closed before, the last backup is carried.
            if (it is WalletException.Closed && openedFor?.first !== wallet) null else throw it
        }.onFailure { Logger.warn("Failed to back up Paykit wallet: '${describe(it)}'", context = TAG) }.getOrThrow()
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

    /** Adds contacts as 3.2.0 did: a peer an earlier delete blocked is unblocked, then kept and let connect first. */
    suspend fun keepContacts(publicKeys: List<String>) = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            val denied = wallet.allowList().deny
            distinctPeers(publicKeys).forEach { peer ->
                requireStillOpen(wallet)
                if (denied.any { it.contentEquals(peer) }) wallet.unblock(peer)
                wallet.keepPeer(peer)
                wallet.allowConnect(peer)
            }
        }
        markBackupChanged()
    }

    /**
     * Adds those of [publicKeys] that are neither contacts nor blocked, as an import does, and returns them. A peer
     * kept without its connect grant, as a failure between the two writes leaves it, is finished and returned too.
     */
    suspend fun importContacts(publicKeys: List<String>): List<String> = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            val list = wallet.allowList()
            val denied = list.deny.map { it.toList() }.toSet()
            val kept = list.peers.filter { it.kept }.associateBy { it.pubky.toList() }
            distinctPeers(publicKeys).filter { it.toList() !in denied }.mapNotNull { peer ->
                val held = kept[peer.toList()]
                if (held?.reply != null) return@mapNotNull null
                requireStillOpen(wallet)
                if (held == null) wallet.keepPeer(peer)
                wallet.allowConnect(peer)
                PubkyPublicKeyFormat.fromBytes(peer)
            }
        }.also { if (it.isNotEmpty()) markBackupChanged() }
    }

    // One entry per identity, whatever encodings of its key the input holds.
    private fun distinctPeers(publicKeys: List<String>): List<ByteArray> =
        publicKeys.map(::peer).distinctBy { it.toList() }

    /** Deletes a contact as 3.2.0 did: both reasons it was admitted go, and it is blocked. */
    suspend fun deleteContact(publicKey: String) = withContext(ioDispatcher) {
        whileOpen {
            removePeer(openWallet(), peer(publicKey))
        }
        markBackupChanged()
    }

    /** Deletes every contact, as deleting the profile does; each is blocked like a single delete. */
    suspend fun deleteAllContacts() = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            wallet.allowList().peers.filter { it.kept }.forEach {
                // A stop or sign-out on the way ends the delete: what is left belongs to no one, or to the next
                // identity.
                if (nativeWallet !== wallet) throw PaykitWalletClosedError()
                removePeer(wallet, it.pubky)
            }
        }
        markBackupChanged()
    }

    // A change to what the wallet holds: the next backup takes it.
    internal fun markBackupChanged() = _backupVersion.update { it + 1 }

    // Calls only what the peer holds: removing a reason it lacks isn't documented as a no-op.
    private suspend fun removePeer(wallet: NativeWallet, peer: ByteArray) {
        requireStillOpen(wallet)
        val list = wallet.allowList()
        val allowed = list.peers.firstOrNull { it.pubky.contentEquals(peer) }
        if (allowed?.reply != null) wallet.removeReply(peer)
        requireStillOpen(wallet)
        if (list.deny.none { it.contentEquals(peer) }) wallet.block(peer)
        requireStillOpen(wallet)
        // Last, so a deletion cut short leaves the peer kept, and deleting all contacts again finishes it.
        if (allowed?.kept == true) wallet.removeKeptPeer(peer)
    }

    // A stop or sign-out on the way ends a contact change: what is left belongs to no one, or to the next identity.
    private fun requireStillOpen(wallet: NativeWallet) {
        if (nativeWallet !== wallet) throw PaykitWalletClosedError()
    }

    /** Withdraws the public endpoints before a profile deletion, as in 3.2.0, bounded like a teardown's withdrawal. */
    suspend fun withdrawPublicEndpoints() {
        val wallet = openWallet()
        withTimeoutOrNull(WITHDRAW_TIMEOUT) { publicEndpoints.get().withdraw(wallet) }
            ?: Logger.warn("Gave up withdrawing public endpoints", context = TAG)
    }

    /** A profile deletion that failed after withdrawing leaves the profile in place: its endpoints publish again. */
    fun resumePublicEndpoints() = publicEndpoints.get().resume()

    private fun openWallet(): NativeWallet = nativeWallet ?: throw PaykitWalletClosedError()

    // A wallet shut down during a call fails it as closed, like one shut down before it.
    private inline fun <T> whileOpen(block: () -> T): T = try {
        block()
    } catch (_: WalletException.Closed) {
        throw PaykitWalletClosedError()
    }

    private fun peer(publicKey: String): ByteArray =
        requireNotNull(PubkyPublicKeyFormat.toBytes(publicKey)) { "Invalid Pubky public key" }

    /**
     * Ends the feed and releases the store's writer, so another handle can open it. A node stop leaves the public
     * endpoints up, so payers can still pay offline.
     */
    suspend fun shutdown() = stop {
        withContext(NonCancellable) {
            shutdownLocked()
            restore.get().reset()
        }
    }

    /**
     * The identity's sign-in ends: its public endpoints are withdrawn, then the wallet shuts down and keeps its store.
     * A sign-out's first step: the identity's state is forgotten only once the revocation succeeds ([forgetIdentity]),
     * so a sign-out that fails leaves the reopened wallet all of it.
     */
    suspend fun close() = stop { closeLocked { restore.get().reset() } }

    /**
     * Sign-out or an identity switch: the wallet stops and its store goes, and the next start enrolls the identity then
     * signed in.
     */
    suspend fun forgetIdentity(keepsBackup: Boolean = false) = stop {
        closeLocked {
            forgetIdentityState()
            // An abandoned sign-up keeps it: the record belongs to the identity it names, which never signed out.
            if (!keepsBackup) forgetBackup()
            synchronized(takeoverLock) { takeoverConsents.clear() }
            _signerTakeoverNeeded.update { false }
            keychain.delete(Keychain.Key.PAYKIT_ENROLLMENT.name)
            deleteStore()
        }
    }

    /** The wallet wipe: the enrollment marker goes with the keychain wipe. */
    suspend fun wipe() = stop {
        closeLocked {
            forgetIdentityState()
            forgetBackup()
            synchronized(takeoverLock) { takeoverConsents.clear() }
            _signerTakeoverNeeded.update { false }
            deleteStore()
        }
    }

    // Withdraws the public endpoints, then closes the wallet and runs [cleanup] even when the caller is cancelled
    // during the withdrawal, so the store's writer is released and the identity's state goes.
    private suspend fun closeLocked(cleanup: suspend () -> Unit = {}) {
        // Stops a feed pass first, so a sync under way leaves the publishing to the withdrawal.
        feedJob?.cancel()
        try {
            withdrawLocked()
        } finally {
            withContext(NonCancellable) {
                shutdownLocked()
                cleanup()
            }
        }
    }

    /** The identity's subscription reminders and the allowance state kept in memory go with it. */
    private suspend fun forgetIdentityState() {
        push.get().forget()
        requests.get().resetCreditQuestions()
        reminders.get().removeAll()
        allowances.get().reset()
        requests.get().reset()
        restore.get().reset()
        _restoreDeviceNeeded.update { false }
        _isBackupNamingKeyRefused.update { false }
        _hasOwnRecordConflict.update { false }
        raisedConflicts.clear()
        restoreAskedIn.set(null)
        restoreDevice = null
        isBackupOwed = false
    }

    /** Drops the waiting backup unless it names [identity], as an adoption of that identity commits. */
    suspend fun forgetBackupUnlessOf(identity: String) = mutex.withLock {
        val named = backupStore.load()?.backup?.identity
        if (named == null || !PubkyPublicKeyFormat.matches(named, identity)) forgetBackup()
    }

    // The backup kept here is the identity's: the next one never restores or uploads it as its own.
    private suspend fun forgetBackup() = runSuspendCatching { backupStore.clear() }
        .onFailure { Logger.warn("Failed to forget the Paykit wallet backup", it, context = TAG) }

    private suspend fun deleteStore() = requests.get().betweenOutcomes {
        store.delete()
        // The lists drop the requests of the store that went.
        requests.get().onReset()
        paymentChecks.get().reload()
        usdtContacts.get().reload()
        receipts.get().reload()
    }

    /** Keeps the wallet closed, and every start refused, until [block] has removed the identity's state. */
    suspend fun <T> tearingDown(block: suspend () -> T): T {
        isTearingDown = true
        return try {
            nextGeneration()
            // Waits for an open already under way, which then shuts its wallet down instead of running it.
            mutex.withLock {}
            block()
        } finally {
            isTearingDown = false
        }
    }

    // The generation moves at the call, so even a stop cancelled before it runs ends a start in flight. The rest runs
    // on the IO dispatcher, as the keychain, store and Keystore calls under it block.
    private suspend fun <T> stop(block: suspend () -> T): T {
        nextGeneration()
        return withContext(ioDispatcher) { mutex.withLock { block() } }
    }

    // A question asked in an earlier generation can no longer be answered: the next start asks again if it must.
    private fun nextGeneration() {
        generation.incrementAndGet()
        restoreAskedIn.set(null)
        _restoreDeviceNeeded.update { false }
        _isBackupNamingKeyRefused.update { false }
    }

    // Push stops with the endpoints at every teardown, each the identity leaving this device: both run at once under
    // one deadline, so together they fit the wipe's bound.
    private suspend fun withdrawLocked() {
        val wallet = nativeWallet ?: return publicEndpoints.get().forgetOffer()
        withTimeoutOrNull(WITHDRAW_TIMEOUT) {
            coroutineScope {
                launch {
                    runSuspendCatching { publicEndpoints.get().withdraw(wallet) }.onFailure {
                        Logger.warn("Failed to withdraw public endpoints: '${describe(it)}'", context = TAG)
                    }
                }
                launch {
                    runSuspendCatching { push.get().unregister(wallet) }
                        .onFailure { Logger.warn("Failed to unregister Paykit push: '${describe(it)}'", context = TAG) }
                }
            }
        } ?: Logger.warn("Gave up withdrawing public endpoints and push", context = TAG)
    }

    private suspend fun shutdownLocked() {
        // A cancelled caller still closes the wallet it cleared, so its store's writer is released.
        withContext(NonCancellable) {
            val feed = feedJob
            feedJob = null
            feed?.cancel()
            val wallet = nativeWallet
            nativeWallet = null
            openedFor = null
            _openToken.update { 0L }
            if (unreadOpen.getAndSet(0L) != 0L) startsUnderway.update { it - 1 }
            // Open lists and allowance screens drop what the closed wallet showed.
            requests.get().onReset()
            allowances.get().reload()
            if (wallet != null) {
                runSuspendCatching { wallet.shutdown() }
                    .onFailure { Logger.warn("Failed to shut down Paykit wallet: '${describe(it)}'", context = TAG) }
            }
            // A wipe deletes the store next, so the feed must have stopped using it.
            feed?.join()
        }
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
        // No marker for this identity on this device: the store was copied or restored, or another identity's sign-out
        // could not drop its marker, so it never goes live; enroll anew.
        if (state == null && store.exists) deleteStore()
        // An installed enrollment whose store is gone, as after a wipe cut short, can't load: enroll anew.
        if (state?.appId != null && !store.exists) {
            stateStore.delete()
            return null
        }
        return state
    }

    // The rail follows the build: the user's USDT setting is checked when paying, so a toggle never reopens it.
    private fun paymentMethod() = PaykitWalletPaymentMethod(
        rails = rails.get(),
        usdt = usdtRail.get().takeIf { Env.isUsdtEnabled },
        journal = requests.get().journal,
        isUsdtEnabled = requests.get().isUsdtEnabled,
        onVerified = receipts.get()::noteVerified,
    )

    private fun host(method: PaymentMethod) = WalletHost(
        store,
        PaykitHomeserver(pubkyService::sessionSecret),
        method,
        PaykitWalletPaymentMethod.declaration,
        PaykitWalletPaymentMethod.endpoints(Env.isUsdtEnabled),
        // On for every open: public endpoints need it, and an empty offer is how sharing stops (host guide,
        // "Withdrawing public endpoints and paying offline").
        WalletConfig(publishesRecord = true),
    )

    private suspend fun open(
        secretKeyHex: String,
        dispatchOrigin: String,
        answersAtStart: Long,
        takeoverConsent: TakeoverConsent?,
        startedAt: Long,
    ): NativeWallet? {
        val identity = pubkyService.publicKeyFromSecret(secretKeyHex)
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val state = resumableEnrollment(stateStore, identity)

        val host = host(paymentMethod())
        state?.appId?.let { appId ->
            // A restore that installed its app but failed to note so is done: the live wallet is backed up again.
            backupStore.load()?.takeIf { it.restorePending }?.let { backupStore.save(it.copy(restorePending = false)) }
            return host.load(appId.fromHex())
        }
        pendingRestore(secretKeyHex)?.let {
            return restore(host, stateStore, it, identity, startedAt)?.also { isBackupOwed = true }
        }

        val identitySecret = secretKeyHex.fromHex()
        try {
            val flow = PaykitEnrollmentFlow(
                steps = PaykitSdkEnrollmentSteps(WalletEnrollment(store), host),
                stateStore = stateStore,
                clientId = PubkyService.clientId,
            )
            // Taking over signing from another device needs the user's yes, which the contacts flow asks for.
            // A new wallet backs up at once, so a restore never finds an older one.
            return flow.enroll(identity, identitySecret, dispatchOrigin) {
                confirmSignerTakeover(answersAtStart, takeoverConsent)
            }.also { isBackupOwed = true }
        } finally {
            identitySecret.fill(0)
        }
    }

    // A naming key refusal is asked again as its own question, whose Set Up as New answers it.
    @VisibleForTesting
    internal fun noteRestoreFailure(error: Throwable, startedAt: Long = generation.get()) {
        if (!isBackupNamingKey(error)) return
        askRestore(startedAt) { _isBackupNamingKeyRefused.update { true } }
    }

    // A start a stop overtook asks nothing: the stop cleared the questions, and the next start asks again if it must.
    private fun askRestore(startedAt: Long, ask: () -> Unit) {
        if (isTearingDown || generation.get() != startedAt) return
        restoreAskedIn.set(startedAt)
        ask()
        // A stop that moved the generation while this asked may have cleared before it: this clears after it.
        if (generation.get() == startedAt) return
        restoreAskedIn.updateAndGet { asked -> asked.takeIf { it != startedAt } }
        _restoreDeviceNeeded.update { false }
        _isBackupNamingKeyRefused.update { false }
    }

    /** The backup waiting to install here. Another identity's never does: it is dropped and the start enrolls anew. */
    @VisibleForTesting
    internal suspend fun pendingRestore(secretKeyHex: String): PaykitWalletBackupRecord? {
        val record = backupStore.load()?.takeIf { it.restorePending } ?: return null
        val identity = record.backup.identity
        // The key this start opens for, never the session's, which may not be loaded yet.
        val current = pubkyService.publicKeyFromSecret(secretKeyHex)
        if (identity == null || PubkyPublicKeyFormat.matches(identity, current)) return record
        backupStore.save(record.copy(restorePending = false))
        return null
    }

    // Never asks under the lock: the question stops this start, and the user's answer starts again.
    @VisibleForTesting
    internal suspend fun restore(
        host: WalletHostInterface,
        stateStore: PaykitEnrollmentStateStore,
        record: PaykitWalletBackupRecord,
        identity: String,
        startedAt: Long,
    ): NativeWallet? {
        val backup = record.backup
        val device = restoreDevice?.takeIf { it.first == startedAt }?.second ?: run {
            // A naming key refusal stays the question up: its own answer starts again.
            askRestore(startedAt) { if (!_isBackupNamingKeyRefused.value) _restoreDeviceNeeded.update { true } }
            return null
        }
        val appId = backup.appId.fromHex()
        val wallet = runSuspendCatching { host.restore(appId, backup.state.fromBase64(), device) }
            .onFailure { noteRestoreFailure(it, startedAt) }
            .getOrThrow()
        var isKept = false
        try {
            // Only once the backup installed, so a refused one leaves no ledger to a wallet enrolled anew.
            // The wallet runs only after this open, so the write holds while no stop or sign-out overtook the start.
            requests.get().restoreOutcomeLedger(backup.outcomes) { !isTearingDown && generation.get() == startedAt }
            // The marker makes the next start load the restored app, as after an enrollment on this device.
            stateStore.save(PaykitEnrollmentState.fresh(identity).installed(appId))
            backupStore.save(record.copy(restorePending = false))
            isKept = true
        } finally {
            // A failure after the open closes the wallet, so its store's writer is released for the next start.
            if (!isKept) {
                withContext(NonCancellable) {
                    runSuspendCatching { wallet.shutdown() }.onFailure {
                        Logger.warn("Failed to shut down Paykit wallet: '${describe(it)}'", context = TAG)
                    }
                }
            }
        }
        Logger.info("Restored Paykit wallet from backup", context = TAG)
        return wallet
    }

    // Never waits for the user under the lock: a no stops this start, and the user's yes starts again. Only the start
    // a yes launched takes over, once; another start meanwhile neither takes over nor asks again. A start that began
    // before an answer doesn't ask again, so a dismissed question stays dismissed.
    @VisibleForTesting
    internal fun confirmSignerTakeover(
        answersAtStart: Long = takeoverAnswers.get(),
        takeoverConsent: TakeoverConsent? = null,
    ): Boolean {
        val (confirmed, isYesUnderway) = synchronized(takeoverLock) {
            val current = takeoverConsents.filter { it.generation == generation.get() }
            val consent = takeoverConsent?.takeIf { it in current }
            val confirmed = consent?.isUsed?.compareAndSet(false, true) == true
            confirmed to current.isNotEmpty()
        }
        if (!confirmed && !isYesUnderway && takeoverAnswers.get() == answersAtStart) {
            _signerTakeoverNeeded.update { true }
        }
        return confirmed
    }

    private suspend fun runFeed(wallet: NativeWallet) {
        allowances.get().showLedgerAlarm(wallet, isOpen = true)
        runSuspendCatching {
            val outcomes = wallet.resumePayments()
            Logger.info("Resumed Paykit payments with '${outcomes.size}' outcomes", context = TAG)
            requests.get().handleOutcomes(outcomes, wallet)
        }
            .onFailure {
                // A wallet shut down under the resume has no feed left to read.
                if (it is WalletException.Closed) return
                Logger.warn("Failed to resume Paykit payments: '${describe(it)}'", context = TAG)
            }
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

    internal suspend fun readFeedOnce(wallet: NativeWallet): Boolean {
        val report = wallet.receive()
        report.events.forEach { Logger.debug("Received Paykit event '${eventName(it.data)}'", context = TAG) }
        if (report.events.isNotEmpty()) markBackupChanged()
        push.get().afterReceive(report.events)
        val pending = wallet.unacknowledgedEvents()
        raiseConflicts(pending)
        lastHandledId(pending)?.let { wallet.acknowledgeEvents(it) }
        requests.get().afterReceive(wallet, hasEvents = report.events.isNotEmpty())
        allowances.get().afterReceive(wallet)
        // An account alarm event shows the alarm again; any other receive only a new one.
        val hasAlarmEvent = report.events.any { (it.data as? WalletEventData.Account)?.event is AccountEvent.Alarm }
        allowances.get().showLedgerAlarm(wallet, isOpen = hasAlarmEvent)
        runSuspendCatching { restore.get().afterReceive(wallet) }
            .onFailure { Logger.warn("Failed to follow up Paykit restore: '${describe(it)}'", context = TAG) }
        runSuspendCatching { reminders.get().reschedule { requests.get().recurringRequests() } }
            .onFailure { Logger.warn("Failed to schedule subscription reminders: '${describe(it)}'", context = TAG) }
        handleNotices(wallet)
        runSuspendCatching { keepContactPaymentsOn.get()() }
            .onFailure { Logger.warn("Failed to keep contact payments on: '${describe(it)}'", context = TAG) }
        publicEndpoints.get().syncIfOwed(wallet)
        // Read whole since the open: the requests it brought can now be presented. A read with more to come, or
        // stopped at an event, lists only part of them, which would trim the shown ones it hasn't reached yet.
        if (!report.more && !report.stopped) requests.get().onSynced()
        wallet.flush()
        // A stopped feed reports more until the event is handled, so it waits instead of reading again at once.
        if (report.stopped) {
            Logger.warn("Stopped Paykit feed at an event it needs handled", context = TAG)
            return true
        }
        if (report.more) return false
        return when (wallet.feedWait(FEED_WAIT_SECONDS)) {
            FeedWake.READY, FeedWake.QUIET, FeedWake.READ_NOW -> false
            FeedWake.READ_LATER, FeedWake.OTHER -> true
        }
    }

    /** Raises each own record conflict once: one the acknowledgement can't pass yet stays across passes. */
    @VisibleForTesting
    internal fun raiseConflicts(pending: List<WalletEvent>) {
        val conflicts = pending.filter {
            (it.data as? WalletEventData.Account)?.event is AccountEvent.OwnRecordConflict
        }
        // Every one is recorded, so a dismissed conflict isn't raised again by one recorded later.
        val raised = conflicts.count { raisedConflicts.add(it.id?.toHex().orEmpty()) }
        if (raised > 0) _hasOwnRecordConflict.update { true }
    }

    private suspend fun handleNotices(wallet: NativeWallet) {
        wallet.notices().forEach {
            Logger.info(
                "Received Paykit notice '${noticeName(it.kind)}' subject '${subjectName(it.settlement)}'",
                context = TAG,
            )
            runSuspendCatching { publicEndpoints.get().handleNotice(wallet, it) }
                .onFailure { e -> Logger.warn("Failed to handle Paykit notice: '${describe(e)}'", context = TAG) }
        }
    }
}

/** Contacts live on the wallet's allow list, which is reachable only while the wallet is open. */
class PaykitWalletClosedError : AppError("Paykit wallet is not open")

/** The wallet opens only once the user lets this device take signing over, which the contacts list asks. */
class PaykitSignerTakeoverNeededError : AppError("Paykit signing must move to this device first")

/** The user's yes to taking signing over, good once and only for the start it launched in [generation]. */
internal class TakeoverConsent(val generation: Long) {
    val isUsed = AtomicBoolean(false)
}
