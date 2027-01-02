package to.bitkit.services.paykit

import androidx.annotation.VisibleForTesting
import com.synonym.bitkitcore.LegacyPaykitBackupException
import com.synonym.paykit.AccountEvent
import com.synonym.paykit.AccountLoss
import com.synonym.paykit.AccountLossReason
import com.synonym.paykit.AllowList
import com.synonym.paykit.AllowedPeer
import com.synonym.paykit.DispatchRefusalKind
import com.synonym.paykit.FeedWake
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.LeaveOutcome
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.NoticeSubject
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.PaymentOutcome
import com.synonym.paykit.PeerAnswer
import com.synonym.paykit.ReconciliationFinish
import com.synonym.paykit.RecurringRequestList
import com.synonym.paykit.StorageException
import com.synonym.paykit.WalletConfig
import com.synonym.paykit.WalletEnrollment
import com.synonym.paykit.WalletEvent
import com.synonym.paykit.WalletEventData
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletFailure
import com.synonym.paykit.WalletHost
import com.synonym.paykit.WalletNoticeKind
import com.synonym.paykit.WalletStore
import dagger.Lazy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.lightningdevkit.ldknode.Event
import to.bitkit.async.appScope
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.PaykitLegacyBackupStore
import to.bitkit.data.backup.PaykitStoreBackupStore
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.data.keychain.isWipePendingOrUnreadable
import to.bitkit.data.keychain.requireWalletRestoreComplete
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.data.paykit.PaykitWalletStoreHandle
import to.bitkit.data.sharedpubky.RingUnavailableError
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.data.sharedpubky.SharedPubkyContract
import to.bitkit.di.IoDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.WipeDrainTimeout
import to.bitkit.ext.fromHex
import to.bitkit.ext.isPubkySessionRefused
import to.bitkit.ext.nowMillis
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.ext.withWipeLock
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PaykitStoreCopy
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PubkyContactError
import to.bitkit.repositories.PubkyRepo
import to.bitkit.repositories.PubkySignInEndedError
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.repositories.isTemporaryBackupFailure
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitAccountLoss.Companion.FIRST_GENERATION
import to.bitkit.services.paykit.PaykitAccountLoss.State
import to.bitkit.ui.screens.paymentrequests.PaymentRequestPresenter
import to.bitkit.usecases.KeepContactPaymentsOnUseCase
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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
    private val receipts: Lazy<PaykitReceipts>,
    private val contactLists: Lazy<PaykitContactLists>,
    private val locksReaders: Lazy<PaykitLocksReaders>,
    private val walletBackup: PaykitWalletBackupStore,
    private val publicEndpoints: Lazy<PublicPaykitRepo>,
    private val allowances: Lazy<PaykitWalletAllowances>,
    private val automaticPayments: Lazy<PaykitAutomaticPayments>,
    private val requestPresenter: Lazy<PaymentRequestPresenter>,
    private val reminders: Lazy<PaykitSubscriptionReminders>,
    private val requestNotifications: PaykitRequestNotifications,
    private val keepContactPaymentsOn: Lazy<KeepContactPaymentsOnUseCase>,
    private val pushRegistration: Lazy<PaykitPushRegistration>,
    private val sharedPubkyClient: SharedPubkyClient,
    private val backedUpRecords: Lazy<PaykitBackedUpRecords>,
    private val leftRecords: Lazy<PaykitLeftRecords>,
    private val storeBackups: PaykitStoreBackups,
    private val storeBackupStore: PaykitStoreBackupStore,
    private val legacyBackup: PaykitLegacyBackupStore,
    private val settingsStore: SettingsStore,
    private val accountLoss: PaykitAccountLoss,
    private val timeSource: TimeSource,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "PaykitWalletService"
        private const val FEED_WAIT_SECONDS = 60u
        private const val REMOVED_CODE = "app_removed"
        private const val PAUSED_CODE = "paused"
        private const val STOPPED_CODE = "stopped"
        private const val START_UNFINISHED_CODE = "account_start_unfinished"
        private const val ACCOUNT_UNKNOWN_CODE = "dispatch_not_found"
        private const val NO_CONNECTION_CODE = "transport"
        private const val NO_ANSWER_CODE = "transport_no_answer"
        private const val READ_OWED_CODE = "record_read_owed"

        // Of a call that sent nothing, these are for what it asked: made again as it was, it gets the same answer.
        private val REFUSED_CODES = setOf(
            "usage",
            "client_usage",
            "invalid_input",
            "message_too_large",
            "body_over_cap",
            "transport_invalid_request",
            "dispatch_too_large",
            "dispatch_not_admitted",
        )

        // A wake reads a few pages at most; the app's open reads the rest.
        private const val WAKE_READS = 5
        private val RETRY_DELAY = 30.seconds

        /** How long until a call that found the signer busy with another one is made again. */
        private val SIGNER_IN_USE_DELAY = 1.seconds

        /** The longest that a call which can hold the wallet for long lets the lists be read before it. */
        private val LISTS_FIRST = 2.seconds
        private val FIRST_READ_PAUSE = 1.seconds

        /** How long the parts of a feed may go on before the screens hear of what they brought so far. */
        private val PARTS_UNSHOWN = 3.seconds

        /** How often what was delivered is looked up while there is more to send. */
        private val SENT_PAUSE = 1.seconds

        /** How long a profile deletion waits for the homeserver to take the public endpoints down. */
        private val WITHDRAW_TIMEOUT = 15.seconds

        /** How long a wipe and the end of a sign-in wait for it: the rest of their network work needs time as well. */
        private val SIGN_OUT_WITHDRAW_TIMEOUT = 3.seconds

        /** How long the end of a sign-in and a wipe wait for the contacts' payment lists to be withdrawn. */
        private val WITHDRAW_LISTS_TIMEOUT = 3.seconds

        /** How long the server may take to answer before a wipe closes the wallet without withdrawing anything. */
        private val SIGN_OF_LIFE_LIMIT = 5.seconds

        /**
         * How long a wipe waits for the wallet to close. The sign of life and the withdrawals take up to 11 seconds,
         * and then one call of Paykit can hold it up for 40.
         */
        private val WIPE_CLOSE_LIMIT = 55.seconds

        /** How long a wallet that closes may take to say whether another phone goes on with it. */
        private val PAUSE_TIMEOUT = 1.seconds

        /**
         * How long a profile deletion waits for the feed that decides about it, and then for each step of deleting the
         * contacts. On Bitkit 3.2 each request had as long.
         */
        private val DELETION_LIMIT = 30.seconds

        /**
         * How many requests of [REMOVALS_IN_REQUEST] one call of [deleteAllContacts] takes: as many as Paykit sends at
         * the same time. More would need a second round within [DELETION_LIMIT], and leave open of more contacts
         * whether they went, once a call is cut off.
         */
        private const val REQUESTS_AT_ONCE = 4

        /** How many removals Paykit puts in one request. A contact who may also reply takes two, always in the same. */
        private const val REMOVALS_IN_REQUEST = 8

        /**
         * How long a profile deletion waits in all for the withdrawals of the payment lists to reach the contacts, the
         * sign-out that ends it included. What hasn't arrived by then can stay undelivered, as the wallet's store is
         * deleted next.
         */
        private val DELETION_SEND_LIMIT = 3.seconds

        /** How long a profile deletion waits to mark the contacts' requests as shown, which nothing depends on. */
        private val MARKING_LIMIT = 10.seconds

        /** How long the app may take to leave the Dispatch, the most Paykit waits. */
        private val LEAVE_LIMIT = 5.seconds

        /** How long removing the backup of a store that went may hold a profile deletion up. */
        private val REMOVE_BACKUP_TIMEOUT = 5.seconds

        /** Acknowledges through the last of the leading events this layer handles; the rest wait for the flows. */
        fun lastHandledId(events: List<WalletEvent>): ByteArray? {
            var through: ByteArray? = null
            for ((index, event) in events.withIndex()) {
                if (!isHandled(event.data) && !isEnded(event.data, events.drop(index + 1))) break
                through = event.id
            }
            return through
        }

        // An alarm of the Dispatch that ended is nothing the user has to see any more.
        private fun isEnded(data: WalletEventData, later: List<WalletEvent>): Boolean {
            val alarm = ((data as? WalletEventData.Account)?.event as? AccountEvent.Alarm)?.value ?: return false
            return later.any { event ->
                val ended = (event.data as? WalletEventData.Account)?.event as? AccountEvent.AlarmEnded
                ended?.alarm == alarm
            }
        }

        /**
         * Whether [error], from enrolling Bitkit's app with an identity's key, says that Bitkit doesn't manage the
         * identity: its record names another signer, or its Dispatch account is there and this wallet saved no signer.
         * Any other error, as when a server doesn't answer or the signer restore is used up, tells nothing.
         *
         * Trying it takes no identity from Pubky Ring. An account is only created when the Dispatch confirms it absent,
         * and the signer is only restored while the record names the one Bitkit saved. The call that takes signing over
         * from another signer is only made on the user's tap, see [manageHere].
         */
        fun isManagedElsewhere(error: Throwable): Boolean =
            error is WalletException.NotSigner || error is WalletException.SignerRestoreRequired

        /**
         * Whether [error] proves that Pubky Ring removed Bitkit's app from the identity: the one place that decides it.
         * Paykit says so only once it has read that in the identity's own record. An outage proves nothing, and neither
         * does an app that isn't current: a Dispatch that lost data answers that too.
         */
        fun isRemoved(error: Throwable): Boolean =
            error is WalletException.NeedsUser && error.failure.code() == REMOVED_CODE

        /** Whether [error] is the refusal of a wallet that another phone goes on with. */
        fun isPaused(error: Throwable): Boolean =
            error is WalletException.Recovery && error.failure.code() == PAUSED_CODE

        /** Whether [error] is the refusal of a signer that stopped, which no other call gets over. */
        fun isSignerStopped(error: Throwable): Boolean =
            error is WalletException.Recovery && error.failure.code() == STOPPED_CODE

        /**
         * Whether [error] is the refusal of a signer that began a start of the account and didn't end it. The call did
         * nothing, and can be made again after [finishAccountStart].
         */
        fun isStartUnfinished(error: Throwable): Boolean =
            error is WalletException.Recovery && error.failure.code() == START_UNFINISHED_CODE

        /** Whether [error] comes from a refusal of Paykit or this app because another phone goes on with the wallet. */
        fun isFromPause(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.any { it is PaykitRequestsError.WalletPaused || isPaused(it) }

        /** Whether a read that failed with [error] never works later, as of a paused wallet or a damaged file. */
        fun isLasting(error: Throwable): Boolean = isFromPause(error) || error is SerializationException

        /** Whether [error] says that the server doesn't know the account, which it then lost with all it had of it. */
        fun isAccountUnknown(error: Throwable): Boolean =
            error is WalletException.Permanent && error.failure.code() == ACCOUNT_UNKNOWN_CODE

        /**
         * Whether [error] kept the wallet closed only because a server couldn't be reached or has to be waited for, or
         * because this phone's keychain failed, which tells nothing about the wallet.
         */
        fun couldNotReach(error: Throwable): Boolean = error is WalletException.RetryLater || hadNoAnswer(error) ||
            error is RingApprovalUnanswered || error is PaykitStartTooEarly ||
            generateSequence(error) { it.cause }.any { it is KeychainError } || error.isTemporaryBackupFailure()

        /** Whether the call ended because its server gave no answer in time, so it may have done what it was to do. */
        fun hadNoAnswer(error: Throwable): Boolean =
            error is WalletException.OutcomeUnknown && error.failure.code() == NO_ANSWER_CODE

        /** Whether the call's server couldn't be connected to, or gave no answer in time. */
        fun isUnreachable(error: Throwable): Boolean = when (error) {
            is WalletException.RetryLater, is WalletException.OutcomeUnknown, is WalletException.NotSent ->
                error.walletFailure()?.code().let { it == NO_CONNECTION_CODE || it == NO_ANSWER_CODE }

            else -> false
        }

        /** Whether what made a call fail can pass, so it is worth making again. Otherwise Paykit's answer stays. */
        fun canPass(error: Throwable): Boolean = when (error) {
            is WalletException.NotSent -> error.failure.code() !in REFUSED_CODES
            is WalletException.Permanent, is WalletException.NeedsUser, is WalletException.InvalidInput -> false
            else -> true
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
            is AccountEvent.AlarmEnded -> "alarm_ended" to true
            is AccountEvent.RegisteredElsewhere -> "registered_elsewhere" to true
            is AccountEvent.IdentityUpdated -> "identity_updated" to true
            is AccountEvent.RenewalSeen -> "renewal_seen" to true
            is AccountEvent.CertificateTaken -> "certificate_taken" to true
            is AccountEvent.MemberDropped -> "member_dropped" to true
            is AccountEvent.MemberChanged -> "member_changed" to true
            is AccountEvent.CertificateRefused -> "certificate_refused" to false
            is AccountEvent.RecordPublishFailed -> "record_publish_failed" to true
            is AccountEvent.RecordEditsHeld -> "record_edits_held" to false
            is AccountEvent.RecordBaseUnread -> "record_base_unread" to true
            is AccountEvent.OwnRecordConflict -> "own_record_conflict" to false
            is AccountEvent.Removed -> "removed" to false
            is AccountEvent.Left -> "left" to false
            is AccountEvent.AccountGone -> "account_gone" to false
            is AccountEvent.AccountBack -> "account_back" to true
            is AccountEvent.ClockSkew -> "clock_skew" to false
            is AccountEvent.PeerEquivocation -> "peer_equivocation" to false
            is AccountEvent.DenyListChangeRefused -> "deny_list_change_refused" to false
            is AccountEvent.ListsUnverified ->
                "lists_unverified kept=${event.kept} replies=${event.replies} contributed=${event.contributed} " +
                    "left_out=${event.leftOut}" to true

            is AccountEvent.ListsDiffer ->
                "lists_differ added=${event.added} unverified_kept_peers=${event.unverifiedKeptPeers} " +
                    "withdrawn_codes=${event.withdrawnCodes}" to true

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
            WalletNoticeKind.DUPLICATE_PAYMENT_PROOF -> "duplicate_payment_proof"
            WalletNoticeKind.DROPPED_MESSAGES_LOST -> "dropped_messages_lost"
            WalletNoticeKind.FLOOR_RAISE_WAITING -> "floor_raise_waiting"
            WalletNoticeKind.STOP_NOT_RECORDED -> "stop_not_recorded"
            WalletNoticeKind.REQUESTS_NOT_RECORDED -> "requests_not_recorded"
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
            is NoticeSubject.DuplicateProof -> "duplicate_proof"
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
            is DispatchRefusalKind.Paused -> "paused"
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
                is WalletException.NotSigner -> "not_signer"
                is WalletException.NotJoined -> "not_joined"
                is WalletException.EnrollmentUnavailable -> "enrollment_unavailable"
                is WalletException.EnrollmentConflict -> "enrollment_conflict"
                is WalletException.SignerRestoreRequired -> "signer_restore_required"
                is WalletException.UpdateRequired -> "update_required"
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

            is PaykitSignerRestoreUsed -> "signer_restore_used"
            is PaykitOnOtherPhone -> "on_other_phone"
            is StorageException -> "storage ${storageName(error)}"
            is HomeserverException -> when (error) {
                is HomeserverException.Refused -> "homeserver refused"
                is HomeserverException.Timeout -> "homeserver timeout"
                is HomeserverException.TooLarge -> "homeserver too_large"
                is HomeserverException.Unavailable -> "homeserver unavailable"
            }

            is LegacyPaykitBackupException -> when (error) {
                is LegacyPaykitBackupException.InvalidBackup -> "legacy_backup invalid"
                is LegacyPaykitBackupException.UnsupportedVersion -> "legacy_backup unsupported_version"
                is LegacyPaykitBackupException.IdentityMismatch -> "legacy_backup identity_mismatch"
                is LegacyPaykitBackupException.StateUnavailable -> "legacy_backup unavailable"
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

    /** The key of the signed-in identity, and its pubky when Pubky Ring shares that key. */
    private class IdentityKey(val secretKeyHex: String, val ringPubky: String?) {
        /** Tells keys apart where the key itself mustn't be kept, as after a sign-out. */
        val digest: String by lazy {
            MessageDigest.getInstance("SHA-256").digest(secretKeyHex.encodeToByteArray()).toHex()
        }
    }

    /** Until when the server at [dispatchOrigin] asked the identity with the key of [keyDigest] to wait. */
    private class ServerWait(private val keyDigest: String, private val dispatchOrigin: String, val until: TimeMark) {
        fun holds(key: IdentityKey, dispatchOrigin: String): Boolean =
            until.hasNotPassedNow() && keyDigest == key.digest && this.dispatchOrigin == dispatchOrigin
    }

    /** An open wallet whose session is still to be checked, and the key of the identity it opened for. */
    private class UncheckedOpen(val wallet: NativeWallet, val secretKeyHex: String)

    /** The user's tap that has this phone sign for their pubky, which takes signing over once, while [mayStart]. */
    private class SigningTakeOver(val mayStart: () -> Boolean) {
        private var outcome: Result<Unit>? = null

        val isDone: Boolean get() = outcome?.isSuccess == true

        val failure: Throwable? get() = outcome?.exceptionOrNull()

        /** Runs [takeOver], or throws again what it failed with. Paykit did nothing of one that found it busy. */
        suspend fun once(takeOver: suspend () -> Unit) {
            val made = outcome ?: runSuspendCatching { takeOver() }
            if (!made.exceptionOrNull().isSignerInUse()) outcome = made
            made.getOrThrow()
        }
    }

    /** What a start found: that Ring manages the identity it started for. */
    private class RingManagedAnswer(val ringPubky: String?)

    private val scope = appScope(ioDispatcher, TAG)
    private val mutex = Mutex()

    // Held while contacts are saved, or removed or blocked, so one saved again during their removal stays.
    private val contactsMutex = Mutex()
    private var feedJob: Job? = null

    // Moved on first by every stop (shutdown, sign-out, wipe), so a start that began before it never opens after it.
    private val generation = AtomicLong(0L)

    // Moved on by every stop as it begins, so no payment of the wallet it closes goes out after it. Unlike the
    // generation it stays while a reset fails before it closed the wallet, which then goes on paying.
    private val closes = AtomicLong(0L)
    private val shutdownCount = MutableStateFlow(0L)
    private val closingForBackground = AtomicInteger(0)

    internal val isClosingForBackground: Boolean get() = closingForBackground.get() > 0

    // Moved on by what ends the identity's use of Paykit here, as it begins: a sign-out, a wipe, a deletion of the
    // profile, the user who turns Paykit off, and another pubky that signed in. A shutdown keeps it.
    private val identityEnds = AtomicLong(0L)

    // The wallet that one of those closes. It reads on until then, and no loss it still finds is told.
    @Volatile
    private var endingWallet: NativeWallet? = null

    // Whether the server had lost its account, or its signer had stopped, as far as this phone knew when that began.
    @Volatile
    private var isEndingLost = false

    private val _signInId = MutableStateFlow(0L)

    /**
     * Names the time an identity is signed in here, also while its session isn't restored: a new number at the start of
     * each sign-out, identity switch and wipe. A shutdown keeps it.
     */
    val signInId: StateFlow<Long> = _signInId.asStateFlow()

    // Set while a wallet reset removes the identity's state, so no start signs in or opens before it is all gone.
    @Volatile
    private var isTearingDown = false

    /** Whether the wipe under way withdrew what the identity shares, or tried to: it does so at most once. */
    @Volatile
    private var hasWithdrawnForWipe = false

    /** What is left of [DELETION_SEND_LIMIT], see [allowDeletionSend]. */
    @Volatile
    private var deletionSendLeft = DELETION_SEND_LIMIT

    private val _hasSignedOut = MutableStateFlow(false)

    /** Whether the last sign-in ended, though the identity's key may still be here, see [isWalletExpected]. */
    val hasSignedOut: Boolean get() = _hasSignedOut.value

    /** The [signInId] of who is signed in, null from the start of a sign-out on. */
    val currentSignIn: Long? get() = _signInId.value.takeUnless { hasSignedOut }

    /** Follows [currentSignIn]. */
    val signedIn: Flow<Long?> = combine(_signInId, _hasSignedOut) { id, hasSignedOut -> id.takeUnless { hasSignedOut } }

    private val isSignerRestoreAllowed = AtomicBoolean(false)

    /** Whether a store Paykit couldn't open made way since the app started. */
    private val hasReplacedStore = AtomicBoolean(false)

    /**
     * An open wallet, and the generation of its account in which it accounted for the payments from before. For
     * [isSinceLoss] see [isReconciledSinceLoss].
     */
    private class Reconciled(val wallet: NativeWallet, val generation: ULong, val isSinceLoss: Boolean)

    @Volatile
    private var reconciled: Reconciled? = null

    private val resumes by lazy { PaykitPaymentResumes(requests.get().paymentNews) }

    // What waits to be sent from the open wallet, or from the last one.
    @Volatile
    private var sendPasses: PaykitSendPasses? = null

    // Asks for a read of the feed that doesn't wait for news.
    private val feedReads = Channel<Unit>(Channel.CONFLATED)

    private val readsBegun = AtomicLong()

    // The reads that were handed on or failed.
    private val readsEnded = MutableStateFlow(0L)

    // The last read that left no message waiting, neither for a record nor for its sender.
    private val completeRead = MutableStateFlow(0L)

    // Whether the open wallet reads its feed, or waits for the next read of it.
    private val isFeedRead = MutableStateFlow(false)

    // Whether a read of the feed is under way, until it counts among [readsEnded].
    @Volatile
    private var isReading = false

    // The number of the last read that had all of the identity's own, and of the last one [noteFirstRead] is through
    // with.
    @Volatile
    private var wholeOwnRead = 0L
    private val notedRead = MutableStateFlow(0L)

    // The reads that got to the end of the feed with no message left waiting, also while one is still handled.
    private val wholeReadsAnswered = AtomicLong()

    // The numbers of the last feed read that was handed on, and of the last whose requests and payments were gone
    // through.
    @Volatile
    private var handedRead = 0L
    private val followedRead = MutableStateFlow(0L)

    // The reads begun when the Allowances were last looked at.
    private var allowancesSeenAt = 0L

    private val listingPauses = ReadPauses()
    private val reconciliationPauses = ReadPauses()

    // The host whose calls sign as the identity. It opened the wallet too, unless Ring has just approved Bitkit's app:
    // Paykit refuses the calls then, because Ring signs.
    @Volatile
    @VisibleForTesting
    internal var openSigningWallet: PaykitSigningWallet? = null

    /** The open wallet, for hosts that call it directly (paykit-wake). */
    @Volatile
    var nativeWallet: NativeWallet? = null
        private set

    private val _mayOpenLater = MutableStateFlow(false)

    /**
     * Whether the last start left the wallet closed, or its session unchecked, only because something couldn't be
     * reached.
     */
    val mayOpenLater: StateFlow<Boolean> = _mayOpenLater.asStateFlow()

    private val _isRefused = MutableStateFlow(false)

    /**
     * Whether the last start left the wallet closed in a way that another one would too, as where another installation
     * signs for the identity. Not where another phone goes on with the wallet, see [isPaused].
     */
    val isRefused: StateFlow<Boolean> = _isRefused.asStateFlow()

    private val _isFirstReadUnreached = MutableStateFlow(false)

    /**
     * Whether the open wallet still lacks a new app's first whole read, see [blockedPeers], as something couldn't be
     * reached, also the session it needs for that. Also while it is tried again.
     */
    val isFirstReadUnreached: StateFlow<Boolean> = _isFirstReadUnreached.asStateFlow()

    // The waits servers asked for as they refused a start. A sign-out ends none, a wipe all.
    @Volatile
    private var serverWaits: List<ServerWait> = emptyList()

    // When that ends for the identity and server of the last start, null where none kept that one closed.
    @Volatile
    private var mayStartAt: TimeMark? = null

    // When a server that asked to wait, as it refused a read of the open wallet, may be asked again.
    private val mayReadAt = AtomicReference<TimeMark?>()

    // The failure that a wait was noted for last.
    @Volatile
    private var lastRefusal: Throwable? = null

    private fun TimeMark?.remaining(): Duration =
        this?.let { -it.elapsedNow() }?.coerceAtLeast(Duration.ZERO) ?: Duration.ZERO

    /** How long the server still asks to wait since the last start: until then none reaches it again. */
    val askedToWait: Duration get() = mayStartAt.remaining()

    /** Waits out what [askedToWait] is now, and nothing a server asks for meanwhile. */
    suspend fun awaitMayStart() = delay(askedToWait)

    // Whether the last start failed in a way that another one would too, which isn't known while one is under way.
    @Volatile
    private var isOpenRefused = false

    // Whether it found that another app or device signs for the identity, which lasts. That the signer has to be
    // restored first doesn't say so: its ID can still come with the wallet backup.
    @Volatile
    private var isSignedElsewhere = false

    /**
     * Whether the closed wallet of [publicKey] was set up here and may open again, so nobody knows now what it holds. A
     * key store that can't be read fails the caller.
     */
    fun mayOpenAgain(publicKey: String): Boolean = !isOpenRefused &&
        KeychainPaykitEnrollmentStateStore(keychain, json).load()
            ?.takeIf { it.isFor(publicKey) && !it.isRemoved }?.appId != null

    /**
     * Whether this phone, whose wallet of [publicKey] is closed, has one or may still get one, so nobody knows what it
     * holds. One that was set up here counts whatever keeps it closed, also Paykit's switch. Where none was, as on a
     * phone just restored, none can come with Paykit switched off, once another app signs, or without a key that signs,
     * for a Ring identity the one Pubky Ring shares. Ring's approval brings one too, and only that does after Ring
     * removed the app. A build without payments or a Dispatch has none. A key store or backup that can't be read fails
     * the caller.
     */
    suspend fun mayHoldWallet(publicKey: String): Boolean =
        mayHoldWallet(publicKey, PaykitFeatureFlags.arePaymentsAvailable, Env.paykitDispatchOrigin)

    @VisibleForTesting
    internal suspend fun mayHoldWallet(
        publicKey: String,
        paymentsAvailable: Boolean,
        dispatchOrigin: String?,
    ): Boolean = withContext(ioDispatcher) {
        if (!paymentsAvailable || dispatchOrigin == null) return@withContext false
        val state = KeychainPaykitEnrollmentStateStore(keychain, json).load()?.takeIf { it.isFor(publicKey) }
        // Until the app after a removed one is installed, the marker names the removed one.
        val wasSetUp = state?.appId != null || state?.removedAppId != null
        // Switched off, none opens that could tell what it holds, and none is set up.
        if (!settingsStore.isPaykitSwitchOn.first()) return@withContext wasSetUp
        val ringPubky = ringPubky()
        if (isRemovedByRing(ringPubky)) return@withContext false
        when {
            state?.appId != null || ringPubky != null && ringSignIn.isApprovedFor(publicKey) -> true
            // Bitkit enrolls the app after a removed one by itself.
            ringPubky == null && wasSetUp -> true
            // With the key Ring shares, a start sets the wallet up without asking Ring.
            ringPubky != null && identityKey() == null -> false
            ringPubky == null && keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name) == null -> false
            !isSignedElsewhere -> true
            // An app this wallet had before, here or on another phone, goes on while another one signs.
            else -> loadRestorable(peer(publicKey)) != null
        }
    }

    private val _isPaused = MutableStateFlow(false)

    /**
     * Whether the wallet was restored on another phone, which goes on with it. This one then pays, sends, backs up and
     * withdraws nothing until the user goes on here with [useThisPhone]. It stays so while the wallet is closed, also
     * with Paykit switched off, until the sign-in ends. A wallet whose store can't be read here stays closed with it.
     */
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    // The other phone starts a lost account again. So what there was to start here goes at once, and a start under way
    // brings nothing of it back as it ends.
    private fun pause() {
        _isPaused.update { true }
        accountLoss.reset()
    }

    /**
     * The open wallet, for what shows its records and lets the user act on them. None from the end of the sign-in on,
     * though the wallet closes only once it finished its call and took back what the identity shares.
     */
    val listedWallet: NativeWallet? get() = nativeWallet.takeUnless { hasSignedOut }

    /**
     * The payments the user is told may have gone out, for the open wallet. Throws while warnings can be missing, see
     * [PaykitLeftRecords.paymentChecks], and while there is no [listedWallet], as nothing says then whose they are.
     */
    suspend fun warnedPayments(): List<PaykitPaymentCheck> = withContext(ioDispatcher) {
        val wallet = listedWallet ?: throw PaykitWalletClosedError()
        leftRecords.get().paymentChecks(wallet.identity())
    }

    /** The open wallet while it may pay. */
    val payingWallet: NativeWallet? get() = nativeWallet.takeUnless { isPaused.value }

    /**
     * The [payingWallet] while it may pay by itself: not out of use, nor once a sign-out or anything else that ends the
     * identity's use of Paykit here has begun, though it stays open for the store's last backup.
     */
    val allowanceWallet: NativeWallet?
        get() = payingWallet.takeIf { isInUse && !hasSignedOut && it !== endingWallet }

    // The installed wallet while it is open for a withdrawal alone.
    @Volatile
    private var withdrawingWallet: NativeWallet? = null

    // The installed wallet while it is open for a push message alone.
    @Volatile
    private var wakeWallet: NativeWallet? = null

    /** Whether the wallet the contacts' payment lists belong to is open, be it only to withdraw them. */
    internal val canWriteLists: Boolean get() = nativeWallet != null || withdrawingWallet != null

    /** Whether [wallet] is the open one, be it only for a withdrawal, or null while none is. */
    internal fun isOpen(wallet: NativeWallet?): Boolean = wallet === (nativeWallet ?: withdrawingWallet)

    /** Whether [wallet] is open, be it only for a push message or a withdrawal, and no other phone goes on with it. */
    internal fun isOpenHere(wallet: NativeWallet): Boolean =
        (wallet === wakeWallet || isOpen(wallet)) && !isPaused.value

    private val takeBackMutex = Mutex()

    // The other phone's backup, which the open that [useThisPhone] starts restores over the store it finds.
    @Volatile
    @VisibleForTesting
    internal var takenBack: PaykitTakenBack? = null
        private set

    private val opens = AtomicLong(0L)
    private val _openToken = MutableStateFlow(0L)

    /** Names the open wallet: a new number at each open, 0 while closed, so its contacts can be read while not 0. */
    val openToken: StateFlow<Long> = _openToken.asStateFlow()

    /**
     * Opens the wallet of the signed-in identity once [PubkyRepo] has restored its session. True when it stays closed
     * because Pubky Ring manages the identity, see [ringManagedPubky], so Bitkit has to sign in through Ring.
     */
    suspend fun start(): Boolean = isRing(tryStart())

    private suspend fun isRing(signer: OtherSigner?): Boolean =
        signer == OtherSigner.RING || signer == OtherSigner.UNKNOWN && ringManagedPubky() != null

    /**
     * As [start], for a caller about to sign. Throws [WalletException.NotSigner] when the wallet stays closed because
     * another app or device signs for the identity, whether that is one of Pubky Ring's or Bitkit's own, and
     * [WalletException.UpdateRequired] when only a newer version of Bitkit can.
     */
    suspend fun startSigner() {
        tryStart()?.let { throw it.error() }
    }

    private suspend fun tryStart(): OtherSigner? = withContext(ioDispatcher) {
        if (!PaykitFeatureFlags.arePaymentsAvailable) return@withContext null
        val dispatchOrigin = Env.paykitDispatchOrigin ?: return@withContext null
        tryStart(dispatchOrigin)
    }

    /**
     * The app was launched or a new sign-in begins, so its enrollment may restore the signer once. No retry restores it
     * again, one the user asks for neither, so none takes signing back from a device that took it over since. Only a
     * restore that failed in a way Paykit can safely repeat is allowed again.
     */
    fun allowSignerRestore() = isSignerRestoreAllowed.set(true)

    @VisibleForTesting
    internal fun mayRestoreSigner(isCurrent: () -> Boolean): Boolean =
        isCurrent() && isSignerRestoreAllowed.compareAndSet(true, false)

    /** Whether this build can open a wallet at all, whoever is signed in. */
    val canOpenInThisBuild: Boolean get() = PaykitFeatureFlags.arePaymentsAvailable

    /**
     * Whether a wallet can open for the signed-in identity: payments on, a Dispatch set and Bitkit's own key, or for a
     * Ring identity, which Ring may have to approve first, an app installed here.
     */
    suspend fun canOpen(): Boolean = canOpen(PaykitFeatureFlags.arePaymentsAvailable, Env.paykitDispatchOrigin)

    @VisibleForTesting
    internal suspend fun canOpen(paymentsAvailable: Boolean, dispatchOrigin: String?): Boolean {
        if (!paymentsAvailable || dispatchOrigin == null || !settingsStore.isPaykitSwitchOn.first()) return false
        // A key that can't be read fails the caller, never counts as none.
        val ringPubky = ringPubky() ?: return keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name) != null
        return KeychainPaykitEnrollmentStateStore(keychain, json).load()
            ?.takeIf { it.isFor(ringPubky) && !it.isRemoved }?.appId != null
    }

    /**
     * Whether a wallet that is closed now still opens for the signed-in identity, so that nobody knows yet what it
     * holds. A sign-out ends that at once, though it deletes the key last. One that another phone goes on with, and
     * whose store can't be read here, only opens once the user goes on here.
     */
    suspend fun isWalletExpected(): Boolean =
        isWalletExpected(PaykitFeatureFlags.arePaymentsAvailable, Env.paykitDispatchOrigin)

    @VisibleForTesting
    internal suspend fun isWalletExpected(paymentsAvailable: Boolean, dispatchOrigin: String?): Boolean =
        withContext(ioDispatcher) {
            !hasSignedOut && !(isOpenRefused && isPaused.value) &&
                runSuspendCatching { canOpen(paymentsAvailable, dispatchOrigin) }.getOrDefault(true)
        }

    /**
     * Whether this device has the key that signs for the identity's apps: payments on, a Dispatch set and Bitkit's own
     * key or the one Pubky Ring shares. Unlike [canOpen] it doesn't need the wallet set up here first, and it doesn't
     * tell whether another app signs for the identity: only a call that signs does.
     */
    suspend fun hasSignerKey(): Boolean =
        hasSignerKey(PaykitFeatureFlags.arePaymentsAvailable, Env.paykitDispatchOrigin)

    @VisibleForTesting
    internal suspend fun hasSignerKey(paymentsAvailable: Boolean, dispatchOrigin: String?): Boolean =
        withContext(ioDispatcher) {
            paymentsAvailable && dispatchOrigin != null && settingsStore.isPaykitSwitchOn.first() &&
                identityKey() != null
        }

    /**
     * Whether a wallet may still open with the key Pubky Ring shares for the signed-in identity: payments on, a
     * Dispatch set, and nothing says that Ring doesn't have the pubky. Unlike with [hasSignerKey], a key that can't be
     * read now counts, as while Ring is updated.
     */
    suspend fun mayGetRingKey(): Boolean =
        mayGetRingKey(PaykitFeatureFlags.arePaymentsAvailable, Env.paykitDispatchOrigin)

    @VisibleForTesting
    internal suspend fun mayGetRingKey(paymentsAvailable: Boolean, dispatchOrigin: String?): Boolean =
        withContext(ioDispatcher) {
            if (!paymentsAvailable || dispatchOrigin == null || !settingsStore.isPaykitSwitchOn.first()) {
                return@withContext false
            }
            val pubky = runSuspendCatching { ringPubky() }.getOrElse { return@withContext true }
                ?: return@withContext false
            sharedPubkyClient.listRingIdentities()
                .fold({ it.any { PubkyPublicKeyFormat.matches(it, pubky) } }, { it !is RingUnavailableError })
        }

    /**
     * Whether Pubky Ring removed Bitkit from [pubky], the signed-in one by default, and hasn't approved it again. Until
     * it has, Bitkit neither opens its app nor signs the identity in by itself.
     */
    fun isRemovedByRing(pubky: String? = ringPubky()): Boolean = unapproved(pubky)?.isRemoved == true

    /**
     * Whether Ring manages [pubky], the signed-in one by default. Bitkit then uses the key Ring shares by itself only
     * while its sign-in stands, or to finish one that Ring approved, see [checkApproval].
     */
    fun isManagedByRing(pubky: String? = ringPubky()): Boolean = pubky != null &&
        (ringSignIn.isApprovedFor(pubky) || unapproved(pubky)?.isManagedByRing == true)

    /**
     * Whether only Ring's approval signs [pubky] in: Ring removed Bitkit from it, or manages it and no app is installed
     * here. An app that is installed stays approved through a sign-out.
     */
    fun needsApproval(pubky: String): Boolean =
        unapproved(pubky)?.let { it.isRemoved || it.isManagedByRing && it.appId == null } == true

    /**
     * Whether the wallet of the signed-in identity opens only once Ring has approved Bitkit, also for one made in
     * Bitkit that Ring manages by now. Not for an app that is installed, whatever its wallet waits for.
     */
    suspend fun needsRingApproval(): Boolean {
        ringPubky()?.let { return needsApproval(it) }
        val pubky = ringManagedPubky() ?: return false
        return !ringSignIn.isApprovedFor(pubky) && installedEnrollment()?.isFor(pubky) != true
    }

    // The marker of [pubky], unless an approval of Ring's still waits to be used. The one of the app the marker names
    // was used, though it is kept until the relay deleted its copy.
    private fun unapproved(pubky: String?): PaykitEnrollmentState? {
        if (pubky == null) return null
        return KeychainPaykitEnrollmentStateStore(keychain, json).load()
            ?.takeIf { it.isFor(pubky) && !ringSignIn.isApprovedFor(pubky, installedAppId = it.appId) }
    }

    /** What Ring granted with the app installed for [pubky], or null, as once a sign-out ended it. */
    fun ringGrant(pubky: String): PaykitRingGrant? {
        val state = KeychainPaykitEnrollmentStateStore(keychain, json).load() ?: return null
        return PaykitRingGrant(state.ringSessionOf(pubky) ?: return null, state.appId ?: return null)
    }

    /**
     * Whether the approval of [pubky] that is kept can be used, or null when none is. It can have waited while Ring was
     * in front or Bitkit closed, and the user have ended Bitkit's sign-in in Ring meanwhile. Then it ends here, and
     * Bitkit is out as after [onSignInRevoked]. Without an answer it stays, and nothing may sign in with it. Null also
     * when it ended while a newer one took its place, which is left alone, or during a wipe.
     */
    suspend fun checkApproval(pubky: String): RingApproval? = checkApproval(pubky) { appId ->
        // In this service's own scope, so a caller that is cancelled while it waits for the lock leaves it to finish.
        scope.async { mutex.withLock { endApproval(pubky, appId) } }.await()
    }

    private suspend fun checkApproval(pubky: String, end: suspend (appId: String) -> Boolean): RingApproval? {
        val grant = ringSignIn.grant(pubky) ?: return null
        val isStanding = pubkyService.isAppGrantStanding(grant.sessionSecret, grant.appId)
        // Bitkit revokes the session itself when the approval is cancelled.
        if (ringSignIn.grant(pubky)?.appId != grant.appId) return null
        return when (isStanding) {
            true -> RingApproval.STANDING
            false -> RingApproval.ENDED.takeIf { end(grant.appId) }
            null -> RingApproval.UNKNOWN
        }
    }

    // The approval goes after the marker is saved: without one of the end, the next start would sign in with the key
    // Ring shares. It goes before the identity is disconnected, which with an approval counts as approved again.
    // Under the lock: a start that opens with it brings the identity's records back, and has its own marker saved.
    // False when nothing was ended.
    private suspend fun endApproval(pubky: String, appId: String): Boolean = withContext(NonCancellable) {
        // A wipe that begins later waits for the lock. One that has begun may clear the keychain at any time.
        if (isTearingDown) return@withContext false
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val saved = stateStore.load()
        val own = saved?.takeIf { it.isFor(pubky) }
        // The wallet can have opened with a newer approval until this had the lock.
        if (own?.appId != appId && ringSignIn.grant(pubky)?.appId != appId) return@withContext false
        if (isOwn(pubky)) {
            // Bitkit has the key of this one, so it stays signed in, and the next try asks Ring.
            ringSignIn.cancelApp(appId)
        } else if (own?.isRemoved == false) {
            endRingSignIn(pubky, approvedAppId = appId)
        } else if (PubkyPublicKeyFormat.matches(ringPubky(), pubky)) {
            if (own == null) keepRecordsUnlessResumable(saved, pubky)
            // A store that stays still holds what the app removed before left.
            val ended = own ?: stateStore.saveNew { PaykitEnrollmentState.fresh(pubky).after(it).revoked() }
            ringSignIn.cancelApp(appId)
            // The approval can have signed the identity in before.
            scope.launch { disconnectRemoved(ended, pubky) }
        } else {
            ringSignIn.cancelApp(appId)
        }
        Logger.warn("Ended an approval of Pubky Ring's that was taken back before its use", context = TAG)
        true
    }

    // Ring approved another app since this one, whose session ended then: that one is installed, and this one's records
    // are kept as at a removal. Not before the approval is known to stand.
    private suspend fun giveWayToApproved(identity: String, app: PaykitEnrollmentState): Boolean {
        val appId = app.appId ?: return false
        if (!ringSignIn.isApprovedFor(identity, appId)) return false
        if (checkApproval(identity) { endApproval(identity, appId = it) } != RingApproval.STANDING) return false
        // The identity may still list the app, so what it sent can be paid.
        requests.get().onAppRemoved(appId, wallet = null, endsSent = false)
        KeychainPaykitEnrollmentStateStore(keychain, json).update { saved ->
            saved.takeIf { it.reference == app.reference }?.revoked()
        }
        app.ringSession?.let { ringSignIn.revoke(it) }
        return true
    }

    // Asked right before, also when the sign-in just did: the wallet can open long after that.
    private suspend fun installApproved(identity: String): NativeWallet? =
        when (checkApproval(identity) { endApproval(identity, appId = it) }) {
            RingApproval.STANDING -> ringSignIn.install(identity)
            RingApproval.ENDED -> throw WalletException.NotSigner()
            RingApproval.UNKNOWN -> throw RingApprovalUnanswered
            // One that came while the one before it was asked about waits for the next start.
            null -> if (ringSignIn.grant(identity) != null) throw RingApprovalUnanswered else null
        }

    /**
     * Pubky Ring ended every sign-in of Bitkit for [pubky], which it manages, though its Dispatch may not know yet. So
     * Bitkit stays out as after a removal, until Ring approves it again. What follows isn't awaited, as the caller can
     * hold the identity's lock.
     */
    suspend fun onSignInRevoked(pubky: String) = endRingSignIn(pubky, approvedAppId = null)

    // With the approval of [approvedAppId], when one waits that ended too.
    private suspend fun endRingSignIn(pubky: String, approvedAppId: String?): Unit = withContext(NonCancellable) {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val wipesBefore = stateStore.wipes
        // A wipe that has begun may clear the keychain at any time.
        if (isTearingDown) return@withContext
        val state = stateStore.load()?.takeIf { it.isFor(pubky) && !it.isRemoved }
        // First, as the next sign-in would go on with an approval still kept for this app, without asking Ring.
        state?.appId?.let { ringSignIn.cancelApp(it) }
        // Another enrollment can have taken its place, as once a store went aside. Only what Ring approved since stays.
        val ended = stateStore.update(wipesBefore) { saved ->
            saved.takeIf { state != null && it.isFor(pubky) && !it.isRemoved && !it.isApprovedSince(state) }?.revoked()
        }
        if (state == null || ended == null) {
            // Another caller can have ended it just now, without that approval, or a wipe have begun.
            approvedAppId?.let { ringSignIn.cancelApp(it) }
            return@withContext
        }
        // At once, as Ring can approve Bitkit again before the wallet is closed.
        requests.get().forgetActions()
        approvedAppId?.let { ringSignIn.cancelApp(it) }
        Logger.warn("Closed the Paykit wallet, as Pubky Ring ended Bitkit's sign-in", context = TAG)
        scope.launch {
            shutdownRemoved(ended) {
                // The identity may still list the app, so what it sent can be paid.
                ended.appId?.let { requests.get().onAppRemoved(it, wallet = null, endsSent = false) }
            }
            // The one read before, as only that still has the session to revoke.
            disconnectRemoved(state, pubky)
        }
    }

    /**
     * Whether the homeserver refused the session of the signed-in identity, which was made in Bitkit, and there is no
     * new one yet. What that means while Pubky Ring manages the identity is for [PubkyRepo] to say.
     */
    suspend fun isSessionRefused(): Boolean = runSuspendCatching {
        ownPubky()?.let { KeychainPaykitEnrollmentStateStore(keychain, json).knownOf(it).isSessionRefused } == true
    }.onFailure { Logger.warn("Failed to read whether a session was refused", it, context = TAG) }.getOrDefault(false)

    /** As [isSessionRefused], but also while that can't be read for now: for what can wait. */
    suspend fun mayBeSessionRefused(): Boolean = runSuspendCatching {
        val known = ownPubky()?.let { KeychainPaykitEnrollmentStateStore(keychain, json).knownOf(it) }
        known != null && (known.isSessionRefused || known.mayBeReadLater)
    }.onFailure { Logger.warn("Failed to read whether a session was refused", it, context = TAG) }.getOrDefault(true)

    /** How many wipes began, for [noteSessionRefused]. */
    val wipes: Int get() = KeychainPaykitEnrollmentStateStore(keychain, json).wipes

    /**
     * The homeserver refused the session of [pubky], which was made in Bitkit and which Pubky Ring manages. Keeps
     * nothing during a wipe, or after one that began since the homeserver was asked: [wipesBefore] is [wipes] then.
     */
    suspend fun noteSessionRefused(pubky: String, wipesBefore: Int) {
        if (isTearingDown) return
        runSuspendCatching { KeychainPaykitEnrollmentStateStore(keychain, json).saveSessionRefused(pubky, wipesBefore) }
            .onFailure { Logger.warn("Failed to keep that a session was refused", it, context = TAG) }
    }

    /** The identity has a session again. */
    suspend fun forgetSessionRefused() {
        runSuspendCatching { KeychainPaykitEnrollmentStateStore(keychain, json).forgetSessionRefused() }
            .onFailure { Logger.warn("Failed to forget that a session was refused", it, context = TAG) }
    }

    private suspend fun forgetWhoManages() {
        runSuspendCatching { KeychainPaykitEnrollmentStateStore(keychain, json).onSignedOut() }
            .onFailure { Logger.warn("Failed to forget who manages the identity", it, context = TAG) }
    }

    // Paykit answered [wallet] that Bitkit isn't the signer of [pubky].
    private suspend fun noteSignedElsewhere(pubky: String, wallet: PaykitSigningWallet) =
        noteSignedElsewhere(pubky, wallet.wipesBefore) { wallet.signInId == signInId.value }

    private suspend fun noteSignedElsewhere(pubky: String, wipesBefore: Int, isCurrent: suspend () -> Boolean) {
        runSuspendCatching {
            KeychainPaykitEnrollmentStateStore(keychain, json).saveSignedElsewhere(pubky, wipesBefore, isCurrent)
        }.onFailure { Logger.warn("Failed to keep that Pubky Ring manages the identity", it, context = TAG) }
    }

    // This installation signs for [pubky], as after a takeover that ended before the marker said so.
    private suspend fun noteSignedHere(pubky: String, wipesBefore: Int) {
        runSuspendCatching {
            val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
            stateStore.update(wipesBefore) { state ->
                state.takeIf { it.isFor(pubky) && it.hasOtherSigner && it.ringSession == null }
                    ?.takeIf { ringPubky() == null }
                    ?.withSigner()
            }
            stateStore.forgetOtherSigner(pubky, wipesBefore)
        }.onFailure { Logger.warn("Failed to keep that this phone signs for the identity", it, context = TAG) }
    }

    private val startsUnderway = MutableStateFlow(0)

    /** How many starts are opening the wallet; while any is, its contacts are not read yet. */
    val startsInProgress: StateFlow<Int> = startsUnderway.asStateFlow()

    // The open that counts as a start until its contacts are read, 0 for none, so no screen shows none while Ring
    // contacts move first.
    private val unreadOpen = MutableStateFlow(0L)

    /** Ends the start [open] counts until [PubkyRepo] has read its contacts; a closed or later open keeps its own. */
    fun markContactsRead(open: Long) {
        if (open != 0L && unreadOpen.compareAndSet(open, 0L)) startsUnderway.update { it - 1 }
    }

    @VisibleForTesting
    internal suspend fun start(dispatchOrigin: String): Boolean = isRing(tryStart(dispatchOrigin))

    /** Who signs for the identity when that keeps the wallet closed, or null. */
    @VisibleForTesting
    internal suspend fun tryStart(dispatchOrigin: String): OtherSigner? = tryStart(dispatchOrigin, takeOver = null)

    // An app that is enrolled by the start needs the identity's signer, which [takeOver] makes this phone first.
    private suspend fun tryStart(
        dispatchOrigin: String,
        takeOver: SigningTakeOver?,
    ): OtherSigner? = withContext(ioDispatcher) {
        startsUnderway.update { it + 1 }
        isOpenRefused = false
        isSignedElsewhere = false
        var failure: Throwable? = null
        var isOvertaken = false
        try {
            // One that was cancelled, as when its caller goes away, tells nothing. Nor does one that a stop, a sign-out
            // or another start overtook, whether it failed or not.
            startLocked(dispatchOrigin, takeOver) { error, isCurrent ->
                failure = error
                isOvertaken = !isCurrent
                // Still under the lock, so a sign-out that follows ends it.
                if (isCurrent && error is PaykitOnOtherPhone) pause()
            }.also { signer ->
                if (isOvertaken) return@also
                val isUnreached = failure?.let { couldNotReach(it) } == true
                isOpenRefused = signer != null || failure != null && !isUnreached
                // One that only took the answer of another start leaves what that one found.
                if (signer == null || failure != null) isSignedElsewhere = failure is WalletException.NotSigner
                _isRefused.update { isOpenRefused && failure !is PaykitOnOtherPhone && nativeWallet == null }
                // Last, as it has the wallet opened again after that wait. Another start may have opened it meanwhile.
                _mayOpenLater.update { isUnreached && (nativeWallet == null || awaitsSessionCheck) }
                // The lists wait for a wallet that doesn't open.
                if (failure is PaykitOnOtherPhone) requests.get().notifyChanged()
            }
        } finally {
            startsUnderway.update { it - 1 }
        }
    }

    // The last start that found that Ring manages its identity. One that waited for it takes the answer for the same
    // identity, as when a new sign-in opens the wallet while the screen asks who manages it.
    @Volatile
    private var ringManagedAnswer: RingManagedAnswer? = null

    private fun isRingManagedSince(earlier: RingManagedAnswer?, key: IdentityKey): Boolean =
        ringManagedAnswer?.takeIf { it !== earlier }?.let { it.ringPubky == key.ringPubky } == true

    // [firstStartedAt] is the generation the first run began with, when this is the second. [onEnd] hears of a failure,
    // and that a start was overtaken also when it didn't fail.
    private suspend fun startLocked(
        dispatchOrigin: String,
        takeOver: SigningTakeOver?,
        firstStartedAt: Long? = null,
        onEnd: (failure: Throwable?, isCurrent: Boolean) -> Unit,
    ): OtherSigner? {
        val earlierAnswer = ringManagedAnswer
        closeOfAnotherKey()
        // Generation first: a reset sets the flag before it moves the generation, so one of the two catches it.
        val startedAt = firstStartedAt ?: generation.get()
        if (!isInUse || isTearingDown || pubkyRepo.get().isSigningOut) return null
        // Under the lock, so a wallet that is being closed doesn't count as open: this start opens the next one.
        mutex.withLock { nativeWallet }?.let {
            checkSession(it, onEnd)
            return null
        }
        if (isWipeOrRestorePending()) return null
        if (!settingsStore.isPaykitSwitchOn.first()) return null
        val key = identityKey() ?: return null
        // Outside the lock: a sign-out holds the identity's lock while it waits for this one.
        val isCurrent = {
            isInUse && !isTearingDown && !pubkyRepo.get().isSigningOut && generation.get() == startedAt
        }
        val isRemoved = runSuspendCatching { isRemovedByRing(key.ringPubky) }.getOrElse {
            Logger.warn("Failed to read whether Ring removed Bitkit", it, context = TAG)
            onEnd(it, isCurrent())
            return null
        }
        if (isRemoved) return OtherSigner.RING
        val isBeforeSignIn = opensBeforeSignIn(key)
        // A sign-out ends the sign-in first and deletes the key last. An app Ring approved opens without the identity's
        // session, whose lock a start would wait for.
        if (key.ringPubky != null && !isBeforeSignIn && pubkyRepo.get().currentSignIn() == null) return null
        // Not with an open wallet: another start opened it, and a sign-out that began since keeps it for a last backup.
        mutex.withLock { if (isCurrent() && nativeWallet == null) _hasSignedOut.update { false } }
        if (!isBeforeSignIn) {
            val failure = sessionFailure(ensureSession(key, isCurrent, isUsersChoice = takeOver != null), key)
            if (failure != null) {
                val signer = runSuspendCatching { signerWithout(failure, key) }
                val tells = !isReplaced(key) && isCurrent() && (nativeWallet == null || awaitsSessionCheck)
                // Without knowing who signs, the failure of the session doesn't tell either whether it is refused.
                onEnd(signer.exceptionOrNull() ?: failure, tells)
                return signer.getOrNull()
            }
        }
        var isAppDropped = false
        val otherSigner = mutex.withLock {
            // A stop, sign-out or switch since this start began wins, as does leaving the app: the wallet stays closed.
            if (!isCurrent() || nativeWallet != null) {
                onEnd(null, false)
                return@withLock null
            }
            // The start for the key that came meanwhile tells what it found.
            if (identityKey()?.secretKeyHex != key.secretKeyHex) {
                onEnd(null, false)
                return@withLock null
            }
            if (isRingManagedSince(earlierAnswer, key)) return@withLock OtherSigner.RING
            val serverWait = serverWaits.find { it.holds(key, dispatchOrigin) }
            // Under the lock, so what ends the waits after this start ends this one too.
            mayStartAt = serverWait?.until
            if (serverWait != null) {
                onEnd(PaykitStartTooEarly(serverWait.until), true)
                return@withLock null
            }
            val wipesBefore = wipes
            val wallet = runSuspendCatching { open(key, dispatchOrigin, takeOver, isCurrent) }.getOrElse {
                // First, as this start can be cancelled at the next step, and still under the lock another waits for.
                it.retryAfter()?.let { wait ->
                    val serverWait = ServerWait(key.digest, dispatchOrigin, timeSource.markNow() + wait)
                    serverWaits = serverWaits.filter { it.until.hasNotPassedNow() } + serverWait
                    mayStartAt = serverWait.until
                }
                Logger.error("Failed to open Paykit wallet: '${describe(it)}'", context = TAG)
                val tells = !isReplaced(key) && isCurrent()
                onEnd(it, tells)
                return@withLock otherSignerOf(it, key, tells, wipesBefore, isCurrent)
            }
            isAppDropped = wallet == null
            // A reset that began during the open finds the wallet closed, never running.
            wallet?.let { runIfCurrent(it, isCurrent, openedWith = key.secretKeyHex.takeIf { isBeforeSignIn }) }
            null
        }
        if (!isAppDropped || firstStartedAt != null) return otherSigner
        // Once more, as the identity's own session can't be ensured under the lock. A stop or sign-out since the first
        // run began still wins.
        return startLocked(dispatchOrigin, takeOver, startedAt, onEnd)
    }

    // What keeps the wallet of [key] closed without the [session], or null where it opens. A pubky made in Bitkit that
    // waits for Ring's approval is signed for elsewhere, and is tried again while nobody says whether Ring's stands. An
    // app that is still installed opens with what it holds, and learns from its feed that it is over.
    private suspend fun sessionFailure(session: Result<Unit>, key: IdentityKey): Throwable? {
        val error = session.exceptionOrNull() ?: return null
        Logger.warn("Failed to extend the Pubky session for Paykit", error, context = TAG)
        val isEnded = error is PubkySignInEndedError
        if (key.ringPubky != null || !isEnded && error !is RingApprovalUnanswered) return error
        if (enrollmentOf(key.secretKeyHex) != null) return null
        return if (isEnded) WalletException.NotSigner() else error
    }

    // Who signs for the identity of [key], as [failure] of its session says. That can be how the user's end of Bitkit's
    // sign-in was found.
    private fun signerWithout(failure: Throwable, key: IdentityKey): OtherSigner? = when (failure) {
        is WalletException.NotSigner -> OtherSigner.UNKNOWN
        else -> OtherSigner.RING.takeIf { isRemovedByRing(key.ringPubky) }
    }

    // Who signs for the identity of [key] instead of Bitkit, as the open that failed with [error] found. What a start
    // that [tells] nothing found isn't kept.
    private suspend fun otherSignerOf(
        error: Throwable,
        key: IdentityKey,
        tells: Boolean,
        wipesBefore: Int,
        isCurrent: () -> Boolean,
    ): OtherSigner? {
        val signer = when {
            error is WalletException.UpdateRequired -> OtherSigner.NEWER
            // Without a saved signer ID only the user's tap finishes that start, see [manageHere].
            key.ringPubky == null && isStartUnfinished(error) -> OtherSigner.UNKNOWN
            !isManagedElsewhere(error) -> null
            key.ringPubky != null -> OtherSigner.RING
            else -> OtherSigner.UNKNOWN
        }
        if (key.ringPubky == null && isManagedElsewhere(error) && tells) {
            val pubky = runSuspendCatching { ownPubky() }.getOrNull()
            val isElsewhere = error is WalletException.NotSigner || lacksSignerId(error, pubky)
            if (pubky != null && isElsewhere) noteSignedElsewhere(pubky, wipesBefore, isCurrent)
        }
        if (signer == OtherSigner.RING && tells) {
            ringManagedAnswer = RingManagedAnswer(key.ringPubky)
            key.ringPubky?.let { noteSignedElsewhere(it, wipesBefore, isCurrent) }
        }
        return signer
    }

    // Whether another key came since [key] was read: the start for that one tells what it found. One that can't be read
    // now is no other key.
    private suspend fun isReplaced(key: IdentityKey): Boolean =
        identityKey()?.let { it.secretKeyHex != key.secretKeyHex } == true

    // At launch the wallet this device enrolled doesn't wait for the identity's session, which takes the homeserver a
    // while and never comes without a connection. Its store is all it opens with, and only the identity's own files
    // need the session. Any other wallet is approved, or found removed, through the network first.
    private suspend fun opensBeforeSignIn(key: IdentityKey): Boolean {
        val pubkyRepo = pubkyRepo.get()
        if (pubkyRepo.currentSignIn() != null || !pubkyRepo.awaitsSession.value) return false
        return enrollmentOf(key.secretKeyHex)?.isRestoredUnread == false
    }

    // The open wallet that came before the session, until that turned out to be good for it.
    private val uncheckedOpen = MutableStateFlow<UncheckedOpen?>(null)

    /** Whether the open wallet still has to be started again, so it checks the session it opened before. */
    val awaitsSessionCheck: Boolean get() = uncheckedOpen.value != null

    // The user can sign in with another pubky while the session of the open wallet's never came.
    private suspend fun closeOfAnotherKey() {
        // Under the lock, so the wallet of an open still under way counts too.
        val open = mutex.withLock { uncheckedOpen.value } ?: return
        val key = identityKey() ?: return
        if (key.secretKeyHex == open.secretKeyHex) return
        // At once, though the lock may still be held.
        endingWallet = open.wallet
        stop {
            if (nativeWallet !== open.wallet) return@stop
            beginIdentityEnd()
            endSignInId()
            requests.get().forgetActions()
            removeNotifications()
            shutdownLocked()
            removeNotifications()
            forgetOffer()
            forgetWallet()
            allowSignerRestore()
        }
    }

    // Closes a wallet that opened before its session once that is known to be of no use to it. Without an answer, as
    // with no connection, it stays open, and the next start asks again.
    private suspend fun checkSession(wallet: NativeWallet, onEnd: (failure: Throwable?, isCurrent: Boolean) -> Unit) {
        if (uncheckedOpen.value?.wallet !== wallet || pubkyRepo.get().currentSignIn() == null) return
        val key = identityKey() ?: return
        val isCurrent = { nativeWallet === wallet && !isTearingDown }
        ensureSession(key, isCurrent).onSuccess {
            uncheckedOpen.update { open -> open?.takeIf { it.wallet !== wallet } }
            onEnd(null, isCurrent())
        }.onFailure {
            Logger.warn("Failed to extend the Pubky session of the open Paykit wallet", it, context = TAG)
            onEnd(it, isCurrent())
            if (!it.isPubkySessionRefused()) return
            stop { if (nativeWallet === wallet) shutdownLocked(opensAgain = true) }
        }
    }

    // An app Ring approved has the session Ring granted it until its identity signs out. From then on it writes through
    // the identity's own session, as one approved with the identity's key does. [isUsersChoice] is for [manageHere].
    private suspend fun ensureSession(
        key: IdentityKey,
        isCurrent: () -> Boolean,
        isUsersChoice: Boolean = false,
    ): Result<Unit> = runSuspendCatching {
        if (key.ringPubky != null && hasRingSession(key.ringPubky)) return@runSuspendCatching
        val pubkyRepo = pubkyRepo.get()
        when {
            isUsersChoice -> pubkyRepo.ensureDispatchSessionToManage(key.secretKeyHex, isCurrent)
            else -> pubkyRepo.ensureDispatchSession(key.secretKeyHex, isCurrent)
        }.getOrThrow()
    }

    // Not that of an enrollment the next open drops, which ends its session.
    private fun hasRingSession(pubky: String): Boolean =
        ringSignIn.isApprovedFor(pubky) || installedEnrollment()?.ringSessionOf(pubky) != null

    private fun isApprovedByRing(pubky: String): Boolean = ringSignIn.isApprovedFor(pubky) ||
        KeychainPaykitEnrollmentStateStore(keychain, json).load()?.let { it.isFor(pubky) && it.isRingApproved } == true

    /**
     * Whether a wipe has to be finished first, or a wallet restore: until that ends, the signer its backup names may be
     * missing here. A state that cannot be read counts as pending.
     */
    private fun isWipeOrRestorePending(): Boolean = keychain.isWipePendingOrUnreadable() ||
        runCatching { keychain.hasPendingWalletRestore() }
            .onFailure { Logger.warn("Failed to read the pending wallet restore for Paykit", it, context = TAG) }
            .getOrDefault(true)

    /**
     * Opens the wallet for a push wake, as from a WorkManager worker in a cold process: it reads the feed and returns
     * the requests that can be paid and the offers to answer, then always shuts down. It resumes no payment, pays
     * nothing and acknowledges no event, so the app's own open handles them. Null while the app holds the wallet or
     * once it asks for it, when payments are off, the identity isn't enrolled on this device, or the open or the read
     * fails.
     */
    suspend fun openForWake(): PaykitWakeRead? = withContext(ioDispatcher) {
        if (!PaykitFeatureFlags.arePaymentsAvailable || Env.paykitDispatchOrigin == null) return@withContext null
        openForWake(loadInstalled)
    }

    /** Opens the installed wallet for a short read or edit: it pays nothing. */
    @VisibleForTesting
    internal var loadInstalled: suspend (PaykitEnrollmentState) -> NativeWallet = {
        host(store, PaykitWakePaymentMethod(paymentMethod()), it).load(checkNotNull(it.appId).fromHex())
    }

    @VisibleForTesting
    internal suspend fun openForWake(
        load: suspend (PaykitEnrollmentState) -> NativeWallet,
    ): PaykitWakeRead? = openForWake(beforeLoad = { true }, load = load)

    private suspend fun openForWake(
        beforeLoad: suspend () -> Boolean,
        load: suspend (PaykitEnrollmentState) -> NativeWallet,
        mayRead: suspend () -> Boolean = { true },
    ): PaykitWakeRead? =
        withContext(ioDispatcher) {
            val startedAt = generation.get()
            if (nativeWallet != null || isTearingDown || keychain.isWipePendingOrUnreadable()) {
                return@withContext null
            }
            if (!settingsStore.isPaykitSwitchOn.first()) return@withContext null
            val key = identityKey() ?: return@withContext null
            val enrollment = enrollmentOf(key.secretKeyHex) ?: return@withContext null
            val isCurrent = { !isTearingDown && generation.get() == startedAt }
            // Outside the lock, as in a start: a sign-out holds the identity's lock while it waits for this one.
            ensureSession(key, isCurrent).onFailure {
                Logger.warn("Failed to extend the Pubky session for a Paykit wake", it, context = TAG)
                return@withContext null
            }
            // A start opening the wallet holds the lock: the app has it, so the wake leaves it alone.
            if (!mutex.tryLock()) return@withContext null
            try {
                if (!isCurrent() || nativeWallet != null || !beforeLoad()) return@withContext null
                lastShutdown = null
                // Loading only reads the store, so cancellation must not leave a native writer behind.
                val wallet = withContext(NonCancellable) {
                    runSuspendCatching { load(enrollment) }
                }.onFailure { Logger.warn("Failed to open Paykit for a wake: '${describe(it)}'", context = TAG) }
                    .getOrNull() ?: return@withContext null
                if (!currentCoroutineContext().isActive) {
                    shutdownWakeWallet(wallet)
                    currentCoroutineContext().ensureActive()
                }
                if (!isCurrent()) {
                    shutdownWakeWallet(wallet)
                    return@withContext null
                }
                readForWake(wallet, mayRead).takeIf { isCurrent() }
            } finally {
                mutex.unlock()
            }
        }

    // The installed one of the identity with this key.
    private suspend fun enrollmentOf(secretKeyHex: String): PaykitEnrollmentState? = runSuspendCatching {
        val identity = pubkyService.publicKeyFromSecret(secretKeyHex)
        installedEnrollment()?.takeIf { it.isFor(identity) }
    }.onFailure { Logger.warn("Failed to read the installed Paykit enrollment", it, context = TAG) }.getOrNull()

    // Only an enrollment installed for Bitkit's scopes, with its store: a short open never enrolls or drops one, which
    // the app's own open does.
    private fun installedEnrollment(): PaykitEnrollmentState? =
        KeychainPaykitEnrollmentStateStore(keychain, json).load()
            ?.takeIf(::isInstalled)

    private fun isInstalled(state: PaykitEnrollmentState): Boolean =
        state.scopes == PaykitEnrollmentState.SCOPES && state.appId != null && !state.isRemoved && store.exists

    /**
     * Has the open wallet read its feed, and returns once a read that began after this got all there was. One under way
     * can miss the message a push came for.
     */
    suspend fun awaitWakeRead() {
        val wallet = nativeWallet ?: throw PaykitWalletClosedError()
        val stopsBefore = shutdownCount.value
        val before = readsBegun.get()
        feedReads.trySend(Unit)
        combine(completeRead, shutdownCount) { read, stops ->
            read > before || stops != stopsBefore || nativeWallet !== wallet
        }.first { it }
        if (nativeWallet !== wallet) throw PaykitWalletClosedError()
    }

    // A receive can end on a sender whose record needs refreshing, even with no more pages.
    private suspend fun receiveForWake(wallet: NativeWallet, mayRead: suspend () -> Boolean): Boolean {
        var lookedUp = false
        repeat(WAKE_READS) {
            // Asked here as well, since a look at the requests and Allowances comes before each read.
            if (!mayRead()) return false
            val report = requests.get().receiveForWake(wallet, mayRead) ?: return false
            // Paykit tells of it once, so the next opening registers again.
            pushRegistration.get().onFeedRead(report.generation, isLost = report.hasLostPush())
            storeBackups.onRead(wallet, report)
            if (report.stopped || report.recordsUnlisted != null || report.scopeKeysAwaited || report.accountGone) {
                return false
            }
            if (!report.more) {
                // A message that waits for another record can be the end of a request.
                if (report.sendersAwaited == 0u) return PaykitFeedReadEnd.of(report) == PaykitFeedReadEnd.COMPLETE
                if (lookedUp || it == WAKE_READS - 1) return false
                lookedUp = true
                if (!mayRead()) return false
                // A flush can read the feed on its own, just like a record edit.
                requests.get().editingRecord(wallet) { if (mayRead()) wallet.flush() }
            }
        }
        return false
    }

    // The subscriptions, null while they can't be read. A wallet that is open for a wake alone removes the reminders of
    // what ended with them, and the next open schedules the others.
    private suspend fun subscriptionsOnWake(wallet: NativeWallet): RecurringRequestList? {
        val posted = requestNotifications.posted().filter(PaykitIncomingRequest::isPeriod).toSet()
        val list = kindOnWake("subscriptions") { wallet.recurringRequests().whole(wallet) } ?: return null
        if (wallet === wakeWallet) removeEndedReminders(list, posted)
        return list
    }

    private suspend fun removeEndedReminders(list: RecurringRequestList, posted: Set<String>) = runSuspendCatching {
        val requests = list.received(nowMillis())
        val hasAll = list.leftOut == 0uL
        reminders.get().removeEnded(requests, hasAll)
        // A subscription that can be missing keeps its own.
        val told = posted.filterTo(mutableSetOf()) { key ->
            hasAll || requests.any { PaykitIncomingRequest.isOf(key, PaykitIncomingRequest.key(it.id)) }
        }
        requestNotifications.removeSettled(told, requests.allDuePayments())
    }.onFailure { Logger.warn("Failed to remove ended reminders: '${describe(it)}'", context = TAG) }

    private fun RecurringRequestList.received(nowMs: Long): List<PaykitIncomingRequest> =
        entries.mapNotNull { request ->
            PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let { PaykitIncomingRequest.from(request, it, nowMs) }
        }

    private suspend fun readForWake(
        wallet: NativeWallet,
        mayRead: suspend () -> Boolean,
    ): PaykitWakeRead? = try {
        wakeWallet = wallet
        // Asked once it is open, as that takes time. A read moves the feed on and removes reminders of what ended.
        if (mayRead()) {
            // The app that opens meanwhile waits for the wallet, and reads the feed itself.
            merge(
                flow<PaykitWakeRead?> { emit(readOnWake(wallet, mayRead)) },
                startsUnderway.filter { it > 0 && isInUse }.map { null },
            ).first()
        } else {
            null
        }
    } finally {
        wakeWallet = null
        shutdownWakeWallet(wallet)
    }

    private suspend fun shutdownWakeWallet(wallet: NativeWallet) {
        withContext(NonCancellable) {
            runSuspendCatching { wallet.shutdown() }
                .onFailure { Logger.warn("Failed to shut down Paykit after a wake: '${describe(it)}'", context = TAG) }
        }
    }

    private suspend fun readOnWake(wallet: NativeWallet, mayRead: suspend () -> Boolean): PaykitWakeRead? {
        var isRead = false
        val read = runSuspendCatching {
            PaykitWakeRead.inTime(
                requests = {
                    isRead = receiveForWake(wallet, mayRead)
                    // Its requests are the other phone's to answer. A read that ended early may be due to that, too.
                    if (checkPause(wallet)) isRead = false
                    // Asked before each step, as each takes time. What isn't read now is left to the next read.
                    if (isRead && !mayRead()) isRead = false
                    if (isRead) requestsOnWake(wallet, mayRead)?.takeIf { mayRead() } else null
                },
                unpaid = { unpaidOnWake(wallet, it) },
                offers = { if (mayRead()) offersOnWake(wallet) else null },
            )
        }.onFailure {
            if (isFromPause(it)) pause()
            Logger.warn("Failed to read Paykit for a wake: '${describe(it)}'", context = TAG)
        }.getOrNull()
        // The reminders of what ended go without the requests as well.
        if (read == null && isRead && !isPaused.value) {
            runSuspendCatching { if (mayRead()) subscriptionsOnWake(wallet) }
        }
        return read
    }

    private suspend fun requestsOnWake(wallet: NativeWallet, mayRead: suspend () -> Boolean): PaykitWakeRead? {
        val blocked = blockedOn(wallet)
        if (!mayRead()) return null
        val nowMs = nowMillis()
        val list = wallet.requests().whole(wallet)
        val incoming = list.entries.mapNotNull { request ->
            PubkyPublicKeyFormat.fromBytes(request.id.payee)?.let { PaykitIncomingRequest.from(request, it, nowMs) }
        }
        return PaykitWakeRead(
            requests = incoming.filter { it.isOpen && it.payee !in blocked },
            endedBalanceNotices = incoming.endedBalanceNotices() + list.entries.blockedKeys {
                blocked.isNotEmpty() && PubkyPublicKeyFormat.fromBytes(it) in blocked
            },
            listed = list.entries.map { PaykitIncomingRequest.key(it.id) }.toSet(),
            hasAll = list.leftOut == 0uL,
        )
    }

    /**
     * What was [read] from [wallet], without the requests a payment may have gone out for, and with which of them an
     * Allowance pays, or may pay. The Allowances are read only now, as one can have come together with its request.
     * While that can't be told in time, each may be paid. [tried] are the ones a payment was already begun for.
     */
    suspend fun unpaidOnWake(
        wallet: NativeWallet,
        read: PaykitWakeRead,
        tried: Set<String> = emptySet(),
    ): PaykitWakeRead {
        val incoming = read.requests
        if (incoming.none { it.isPayable }) return read
        return runSuspendCatching {
            // The look at the Allowances ends by itself within this.
            withTimeoutOrNull(PaykitWakeRead.REST_TIMEOUT * 2) {
                val checks = leftRecords.get().paymentChecks(wallet.identity())
                val (covered, mayBeCovered) = automaticPayments.get().coveredOnWake(wallet, incoming, tried)
                val left = covered + mayBeCovered
                read.copy(
                    requests = incoming.filterNot { request -> checks.any { it.isFor(request) } }
                        .map { if (it.key in left) it.copy(awaitsAutomaticPayment = true) else it },
                    mayBeCovered = mayBeCovered,
                )
            }
        }.getOrElse {
            if (isFromPause(it)) throw it
            Logger.warn("Failed to read what is left to pay for a wake: '${describe(it)}'", context = TAG)
            null
        } ?: read.copy(
            requests = incoming.map { it.copy(awaitsAutomaticPayment = true) },
            mayBeCovered = incoming.map { it.key }.toSet(),
        )
    }

    /**
     * What contacts offered [wallet] that the user can answer now, also what they saw before. Null while that can't be
     * read.
     */
    suspend fun offersOnWake(wallet: NativeWallet): PaykitWakeOffers? = runSuspendCatching {
        val recurring = subscriptionsOnWake(wallet)
        val listed = PaykitListedAllowances.whileOn({ settingsStore.areAllowancesEnabled.first() }) {
            kindOnWake("Allowances") { allowances.get().listed(wallet) }
                ?: PaykitListedAllowances(emptyList(), hasAll = false)
        }
        val blocked = blockedOn(wallet)
        val nowMs = nowMillis()
        val received = recurring?.received(nowMs).orEmpty()
        val now = Instant.fromEpochMilliseconds(nowMs)
        val subscriptions = received.toOfferList(now, isWhole = recurring?.leftOut == 0uL) { it.payee !in blocked }
        // Paykit doesn't say what became of a blocked contact's proposal.
        val heldBack = received.filter { it.payee in blocked }
            .map { PaykitOffer.key(PaykitOffer.Kind.SUBSCRIPTION, it.key) }
        val asked = listed?.entries.orEmpty().filter { it.isAnswerable && it.isAllower }.map { it.toOffer().key }
        PaykitWakeOffers(
            subscriptions = subscriptions,
            allowances = listed?.toOfferList(),
            open = (subscriptions.waiting.map { it.key } + heldBack + asked).toSet(),
            hasAll = subscriptions.isWhole && listed?.hasAll != false,
        )
    }.onFailure { Logger.warn("Failed to read offers for a wake: '${describe(it)}'", context = TAG) }.getOrNull()

    // Null when it fails or takes too long, as the other kind is told all the same. A pause still ends both.
    private suspend fun <T> kindOnWake(name: String, read: suspend () -> T): T? = runSuspendCatching {
        withTimeoutOrNull(PaykitWakeRead.REST_TIMEOUT) { read() }
    }.getOrElse {
        if (isFromPause(it)) throw it
        Logger.warn("Failed to read $name for a wake: '${describe(it)}'", context = TAG)
        null
    }

    private suspend fun blockedOn(wallet: NativeWallet): Set<String> =
        wallet.blockedCounterparties().mapNotNullTo(mutableSetOf(), PubkyPublicKeyFormat::fromBytes)

    /** Paykit refused [wallet] a call because another phone goes on with it, which says nothing of one opened since. */
    fun onPaused(wallet: NativeWallet) {
        if (wallet === nativeWallet) pause()
    }

    /**
     * The user was told that a call was refused because another phone goes on. The open wallet says whether that is so
     * for it, as the refusal can be an earlier one's.
     */
    fun onPauseTold() {
        val wallet = nativeWallet ?: return
        scope.launch {
            runSuspendCatching { wallet.paused() }
                .onSuccess { if (it != null) onPaused(wallet) }
                .onFailure { Logger.warn("Failed to ask for a Paykit pause: '${describe(it)}'", context = TAG) }
        }
    }

    // Paykit answers from the store, without a request. When it can't, the next read finds a pause as well.
    private suspend fun checkPause(wallet: NativeWallet): Boolean = askForPause(wallet) ?: isPaused.value

    // Null when the wallet can't say.
    private suspend fun askForPause(wallet: NativeWallet): Boolean? = runSuspendCatching { wallet.paused() != null }
        .onSuccess { isPaused -> if (isPaused) pause() else _isPaused.update { false } }
        .onFailure { Logger.warn("Failed to ask for a Paykit pause: '${describe(it)}'", context = TAG) }
        .getOrNull()

    /**
     * Goes on with the wallet here, which pauses it on the other phone. Only the user's tap may ask for it. The other
     * phone's backup is restored over the store kept here, which keeps what only this phone holds. After a failure the
     * wallet is open and paused as before, and the user can try again.
     */
    suspend fun useThisPhone(): Result<Unit> = useThisPhone { start() }

    @VisibleForTesting
    internal suspend fun useThisPhone(start: suspend () -> Unit): Result<Unit> = runSuspendCatching {
        // In this service's own scope: a caller that is gone never leaves the wallet closed halfway.
        scope.async { takeBackMutex.withLock { takeBack(start) } }.await()
    }

    private suspend fun takeBack(start: suspend () -> Unit) {
        if (!isPaused.value) return
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val signIn = signInId.value
        val state = stateStore.load()
        // The newest one, as a paused wallet makes none.
        val copy = state?.identity?.let(PubkyPublicKeyFormat::toBytes)?.let { loadStoreBackup(it) }
            ?.takeIf { it.appId.toHex() == state.appId } ?: throw PaykitNotTakenBack()
        val back = PaykitTakenBack(checkNotNull(state.identity), copy)
        // The load takes a while, in which the user can sign out, delete the profile or sign in with another pubky.
        val isStillAsked = {
            isPaused.value && !isTearingDown && signInId.value == signIn &&
                stateStore.load()?.let { it.reference == state.reference && back.isOf(it) } == true
        }
        // Asked before the stop too, which would end a start of the next identity.
        if (!isStillAsked()) throw PaykitNotTakenBack()
        stop {
            if (!isStillAsked()) throw PaykitNotTakenBack()
            allowSignerRestore()
            shutdownLocked()
            // The other phone may have paid with the wallet.
            resumes.forget()
            takenBack = back
        }
        // A sign-out that began since keeps the wallet closed, and the next sign-in opens its own.
        val startIfSignedIn = suspend { if (signInId.value == signIn) start() }
        try {
            startIfSignedIn()
        } finally {
            takenBack = null
        }
        // What the wallet holds is readable again also when it couldn't be restored.
        if (nativeWallet == null) startIfSignedIn()
        if (nativeWallet == null || isPaused.value) throw PaykitNotTakenBack()
    }

    /**
     * Runs a wallet just opened, or shuts it down when a stop or sign-out overtook the open, even if the start is
     * cancelled. [openedWith] is the key of one that opened before its session.
     */
    @VisibleForTesting
    internal suspend fun runIfCurrent(wallet: NativeWallet, isCurrent: () -> Boolean, openedWith: String? = null) {
        withContext(NonCancellable) {
            // Another phone that goes on with the wallet starts a lost account again.
            if (!checkPause(wallet) && isCurrent()) noteLoss(wallet)
        }
        // Asked again, as what overtakes it can begin meanwhile. A start cancelled by then, as by a node stop, leaves
        // the wallet closed too.
        if (isCurrent() && currentCoroutineContext().isActive) {
            uncheckedOpen.update { openedWith?.let { UncheckedOpen(wallet, it) } }
            return runWallet(wallet)
        }
        withContext(NonCancellable) {
            runSuspendCatching { wallet.shutdown() }
                .onFailure { Logger.warn("Failed to shut down stale Paykit wallet: '${describe(it)}'", context = TAG) }
        }
    }

    /** The open wallet, for signer calls that belong together. Fails with [PaykitWalletClosedError] while none is. */
    fun signingWallet(): PaykitSigningWallet =
        openSigningWallet.takeIf { nativeWallet != null } ?: throw PaykitWalletClosedError()

    /** As [withSigner] on the wallet that is open now. */
    suspend fun <T> withSigner(block: suspend (PaykitSigner) -> T): T = withSigner(signingWallet(), block)

    /**
     * Runs [block] with the signer of [wallet]'s identity, whose key is read for this call and cleared afterwards.
     * Fails with [PaykitWalletClosedError] once that wallet is closed or the key can't be read, as when Pubky Ring
     * shares it no longer.
     *
     * Paykit finishes a call even when its caller stops waiting. So [block] runs to its end too, and a shutdown,
     * sign-out or wipe waits for it, though only for a few seconds, see [PaykitSigningWallet.awaitCalls].
     */
    suspend fun <T> withSigner(wallet: PaykitSigningWallet, block: suspend (PaykitSigner) -> T): T = scope.async {
        wallet.run { host ->
            val key = identityKey() ?: throw PaykitWalletClosedError()
            val secretKeyHex = key.secretKeyHex
            // After a switch the key is another identity's, which never signs in this wallet.
            val publicKey = pubkyService.publicKeyFromSecret(secretKeyHex)
            if (!PubkyPublicKeyFormat.matches(publicKey, wallet.publicKey)) throw PaykitWalletClosedError()
            val identitySecret = secretKeyHex.fromHex()
            try {
                notingSigner(wallet) { note ->
                    block(
                        PaykitSdkSigner(
                            host = host,
                            identitySecret = identitySecret,
                            grants = grantApprover(secretKeyHex),
                            onPeriodicWork = note,
                        ) { path -> pubkyService.endAppGrants(path, secretKeyHex) }
                    )
                }
            } catch (error: WalletException.NotSigner) {
                key.ringPubky?.let { noteSignedElsewhere(it, wallet) }
                throw error
            } finally {
                identitySecret.fill(0)
            }
        }
    }.await()

    // Notes whether the signer stopped, or waits for a start of the account to be finished. It signs again only after
    // that start, though the wallet itself goes on. That it does sign only its periodic work tells, as some calls work
    // for a stopped one too. That another app signs leaves nothing to start here. Any other failure, as without a
    // connection, tells nothing of it.
    private suspend fun <T> notingSigner(
        wallet: PaykitSigningWallet,
        call: suspend (note: suspend (WalletException?) -> Unit) -> T,
    ): T {
        val publicKey = wallet.publicKey
        val lossVersion = accountLoss.version
        val note: suspend (WalletException?) -> Unit = { error ->
            when {
                error == null -> {
                    accountLoss.signerFound(State.None, lossVersion)
                    noteSignedHere(publicKey, wallet.wipesBefore)
                }

                error is WalletException.NotSigner -> {
                    val isOwn = ringPubky() == null
                    if (isOwn) noteSignedElsewhere(publicKey, wallet)
                    // Where Ring has the key, its state says nothing of a refusal.
                    accountLoss.signedElsewhere(lossVersion, keepsRefused = isOwn)
                }

                isSignerStopped(error) || isStartUnfinished(error) ->
                    // While another phone goes on with the wallet there is nothing to start here, though this signer is
                    // still asked.
                    if (!isPaused.value) accountLoss.signerFound(lossState(null), lossVersion)
            }
        }
        return try {
            call(note)
        } catch (error: WalletException) {
            // Not so of periodic work that fails with it, as the answer then has the ID that this device signs by.
            note(if (lacksSignerId(error, publicKey)) WalletException.NotSigner() else error)
            throw error
        }
    }

    /**
     * Restores the signer of [wallet]'s identity after a call failed with [WalletException.SignerRestoreRequired],
     * because its records here are damaged. The call did nothing, so it can be made again after this. Fails in the same
     * way where Bitkit doesn't hold the key itself, and while another phone goes on with the wallet, and with
     * [PaykitSignerRestoreUsed] once the one restore of this launch or sign-in is made.
     */
    suspend fun repairSigner(wallet: PaykitSigningWallet) = scope.async {
        wallet.run { host ->
            if (isPaused.value) throw WalletException.SignerRestoreRequired()
            withOwnKey(wallet.publicKey) { identity, identitySecret ->
                notingSigner(wallet) {
                    val dispatchOrigin = Env.paykitDispatchOrigin ?: throw PaykitWalletClosedError()
                    enrollmentFlow(host, store, wallet)
                        .repairSigner(identity, identitySecret, dispatchOrigin, ::allowSignerRestore) {
                            mayRestoreSigner { openSigningWallet === wallet }
                        }
                }
            } ?: throw WalletException.SignerRestoreRequired()
        }
        Logger.info("Repaired the Paykit signer", context = TAG)
    }.await()

    /**
     * Starts the account again at its server, which lost it, or for this device's signer, which stopped. Only the
     * user's tap calls it. Paykit goes on with a start that had begun when it is asked for the same loss again, so one
     * that failed is made again as it was. It runs to its end without its caller too. False without one to begin, as
     * while another one runs, and for one that ended after the user signed out, wiped the wallet or turned Paykit off,
     * or after another phone went on with the wallet.
     */
    suspend fun startAccountAgain(): Boolean =
        runAccountStart(openSigningWallet.takeIf { nativeWallet != null }, isFinishing = false)

    /**
     * Finishes the start of the account that the signer of [wallet] began and was cut off in, see [isStartUnfinished].
     * The user confirmed that one already, so nobody is asked. No other start replaces one that can't go on, as only
     * the user's tap begins that. It does nothing while another start runs, or where there is none to finish.
     */
    suspend fun finishAccountStart(wallet: PaykitSigningWallet) {
        runAccountStart(wallet, isFinishing = true)
    }

    // Only ever for the sign-in and the [wallet] it was asked for: the next identity's account isn't lost for that.
    private suspend fun runAccountStart(wallet: PaykitSigningWallet?, isFinishing: Boolean): Boolean {
        val endsBefore = identityEnds.get()
        val begun = accountLoss.begin() ?: return false
        return scope.async {
            val start = runSuspendCatching {
                startAccountAgain(
                    wallet = wallet ?: throw PaykitWalletClosedError(),
                    loss = begun.loss.takeUnless { isFinishing },
                    isFinishing = isFinishing,
                ) { identityEnds.get() == endsBefore && openSigningWallet === wallet && !isPaused.value }
            }.onSuccess {
                Logger.info("Started the Paykit account again", context = TAG)
                // Nothing is paid by itself before a read of the account that started accounted for what was paid. What
                // the next identity's wallet reconciled stays.
                if (identityEnds.get() == endsBefore) reconciled = null
            }.onFailure {
                Logger.warn("Failed to start the Paykit account again: '${describe(it)}'", context = TAG)
            }
            val error = start.exceptionOrNull()
            val hasFailed = error != null && !isManagedElsewhere(error)
            val end = when {
                error == null -> State.None
                hasFailed -> begun.before
                else -> State.InRing(begun.loss, isRefused = true)
            }
            // What ends the identity's use of Paykit forgets the loss as it begins, and so does a takeover by another
            // phone.
            val isCurrent = accountLoss.ended(begun, end, hasFailed) &&
                identityEnds.get() == endsBefore && !isPaused.value
            // It tells how the account stands, also after a start whose answer was lost.
            feedReads.trySend(Unit)
            if (!isCurrent) return@async false
            start.getOrThrow()
            true
        }.await()
    }

    private suspend fun startAccountAgain(
        wallet: PaykitSigningWallet,
        loss: AccountLoss?,
        isFinishing: Boolean,
        mayStart: () -> Boolean,
    ) {
        val dispatchOrigin = Env.paykitDispatchOrigin ?: throw PaykitWalletClosedError()
        if (ringPubky() == null) {
            // First, as nothing starts without it, and the session Ring granted would be gone for that.
            if (!hasSignerId(wallet.publicKey)) throw WalletException.SignerRestoreRequired()
            useOwnSession(wallet.publicKey, mayStart)
        }
        whileSignerInUse {
            wallet.run { host ->
                withOwnKey(wallet.publicKey) { identity, identitySecret ->
                    enrollmentFlow(host, store, wallet)
                        .startAccountAgain(identity, identitySecret, dispatchOrigin, loss, isFinishing, mayStart)
                } ?: throw if (ringPubky() == null) PaykitWalletClosedError() else WalletException.NotSigner()
            }
        }
    }

    /**
     * Whether the user can have this phone manage the signed-in pubky while another installation does: one made in
     * Bitkit, which has its key. Not while another phone goes on with the wallet, see [useThisPhone].
     */
    suspend fun canManageHere(): Boolean = !isPaused.value && ownPubky() != null

    /**
     * What [error] of a call of the open wallet's signer says, as [startSigner] tells it of a closed one: that another
     * installation signs, where only [manageHere] can have this one do so.
     */
    suspend fun signerError(error: Throwable): Throwable {
        val pubky = ownPubky()?.takeUnless { isPaused.value } ?: return error
        return if (isStartUnfinished(error) || lacksSignerId(error, pubky)) WalletException.NotSigner() else error
    }

    // Whether [error] says that the account of [pubky], made in Bitkit, is there and this wallet never knew who signs
    // for it, as where Pubky Ring took it over from an older version of Bitkit. Paykit then asks for a restore, which
    // needs that ID, and doesn't say that another installation signs. While the wallet is paused it tells nothing.
    private suspend fun lacksSignerId(error: Throwable, pubky: String?): Boolean {
        if (error !is WalletException.SignerRestoreRequired || isPaused.value || ringPubky() != null) return false
        return pubky != null && !hasSignerId(pubky)
    }

    // Whether this wallet knows who signed for [pubky] last: by its backup, or by the app that came back from one.
    private suspend fun hasSignerId(pubky: String): Boolean {
        val enrollment = KeychainPaykitEnrollmentStateStore(keychain, json).load()
        if (enrollment?.takeIf { it.isFor(pubky) }?.missingSignerId != null) return true
        return PubkyPublicKeyFormat.toBytes(pubky)?.let { walletBackup.load().signerId(it) } != null
    }

    /**
     * Has this phone sign for the signed-in pubky, which was made in Bitkit, in place of the installation that does, be
     * it Pubky Ring or another phone. It takes signing over wherever that is, so only the user's tap on the button for
     * it calls this, and nothing repeats it. Where the server lost the account for good, that starts again with it.
     * Bitkit's app is enrolled again if it was removed. It runs to its end without its caller too, and fails unless
     * this phone signs then. An app that couldn't be enrolled after that fails no call: the next start does it.
     */
    suspend fun manageHere() = manageHere(Env.paykitDispatchOrigin ?: throw PaykitWalletClosedError())

    @VisibleForTesting
    internal suspend fun manageHere(dispatchOrigin: String) = scope.async {
        val endsBefore = identityEnds.get()
        if (!canManageHere()) throw PaykitWalletClosedError()
        val lossVersion = accountLoss.version
        val takeOver = SigningTakeOver { identityEnds.get() == endsBefore && !isPaused.value }
        if (nativeWallet == null) {
            val otherSigner = tryStart(dispatchOrigin, takeOver)
            takeOver.failure?.let { throw it }
            if (otherSigner != null && !takeOver.isDone) throw otherSigner.error()
        }
        // The start doesn't when an app opened that is installed, or that Ring approved meanwhile.
        if (!takeOver.isDone) takeOverSigning(signingWallet(), dispatchOrigin, takeOver)
        Logger.info("Took over signing for the identity", context = TAG)
        if (identityEnds.get() != endsBefore) return@async
        accountLoss.signerFound(State.None, lossVersion)
        // As after a start of the account, which this was where the server had lost it.
        reconciled = null
        feedReads.trySend(Unit)
    }.await()

    private suspend fun takeOverSigning(
        wallet: PaykitSigningWallet,
        dispatchOrigin: String,
        takeOver: SigningTakeOver,
    ) {
        useOwnSession(wallet.publicKey, takeOver.mayStart, isUsersChoice = true)
        whileSignerInUse {
            wallet.run { host ->
                withOwnKey(wallet.publicKey) { identity, identitySecret ->
                    takeOver.once {
                        enrollmentFlow(host, store, wallet)
                            .takeOverSigning(identity, identitySecret, dispatchOrigin, takeOver.mayStart)
                    }
                } ?: throw PaykitWalletClosedError()
            }
        }
    }

    // The session Ring granted the app it approved lacks the signer's own files, and Paykit never asks again for what
    // the homeserver refuses. The identity's own has the app's files too, so it takes over for good before the call:
    // Paykit can finish one that failed, or was cut off, by itself.
    private suspend fun useOwnSession(publicKey: String, mayStart: () -> Boolean, isUsersChoice: Boolean = false) {
        val key = identityKey() ?: throw PaykitWalletClosedError()
        ensureSession(key, mayStart, isUsersChoice).getOrThrow()
        if (!mayStart()) throw PaykitWalletClosedError()
        val enrollment = KeychainPaykitEnrollmentStateStore(keychain, json).load() ?: return
        endedRingSession = enrollment.ringSessionOf(publicKey) ?: return
        ringSignIn.endSession(enrollment)
    }

    // Paykit runs one signer call at a time. One that found the signer busy did nothing, so it is made again for as
    // long as the wallet is open.
    private suspend fun whileSignerInUse(call: suspend () -> Unit) {
        while (true) {
            val error = runSuspendCatching { call() }.exceptionOrNull() ?: return
            if (!error.isSignerInUse()) throw error
            delay(SIGNER_IN_USE_DELAY)
        }
    }

    /** Keeps the ID that [wallet]'s signer goes by, which a later restore needs. */
    suspend fun keepSignerId(wallet: PaykitSigningWallet, signerId: ByteArray) {
        runSuspendCatching {
            val identity = requireNotNull(PubkyPublicKeyFormat.toBytes(wallet.publicKey)) { "Invalid Pubky public key" }
            // Paykit can answer after a wipe began, whose wallet this would bring back.
            wallet.run {
                walletBackup.update { if (wipes == wallet.wipesBefore) it.withSignerId(identity, signerId) else it }
            }
        }.onFailure { Logger.warn("Failed to keep the Paykit signer ID: '${describe(it)}'", context = TAG) }
    }

    /** The App ID of this device's own app, as hex. */
    suspend fun appId(): String = (nativeWallet ?: throw PaykitWalletClosedError()).appId().toHex()

    // Signed out, wiped or switched meanwhile, the key is gone: the app would join an identity the user has left.
    @VisibleForTesting
    internal fun grantApprover(secretKeyHex: String) = PaykitGrantApprover(
        scope = scope,
        secretKeyHex = { secretKeyHex.takeIf { it == identityKey()?.secretKeyHex } },
        approve = pubkyService::approveAppGrant,
    )

    private val _isInUse = MutableStateFlow(false)

    /** Whether the wallet may be open, as [PaykitWalletStarter] follows the app, its node and the wipe gate. */
    var isInUse: Boolean
        get() = _isInUse.value
        set(value) = _isInUse.update { value }

    /** Waits until the wallet may be open, as when Pubky Ring answers while it is still in front of Bitkit. */
    suspend fun awaitInUse() {
        _isInUse.first { it }
    }

    private val _timesAppWasLeft = MutableStateFlow(0)

    /** How often the last screen of the app was left, as [PaykitWalletStarter] counts. */
    var timesAppWasLeft: Int
        get() = _timesAppWasLeft.value
        set(value) = _timesAppWasLeft.update { value }

    /**
     * As [awaitInUse], but false once the app was left since [timesAppWasLeft] read [since] and the wallet isn't in
     * use: it then waits for the app to come back.
     */
    suspend fun awaitInUseUnlessLeft(since: Int): Boolean =
        combine(_isInUse, _timesAppWasLeft) { isUsed, times -> isUsed to (times != since) }
            .first { (isUsed, isLeft) -> isUsed || isLeft }
            .first

    /** Opens the wallet of an identity that became active; one that did before is opened by [PaykitWalletStarter]. */
    fun startIfInUse() {
        if (isInUse) launchStart()
    }

    private fun isNodeRunning(): Boolean = lightningRepo.get().lightningState.value.nodeLifecycleState.isRunning()

    /** Opens the wallet in the background unless it is open, so a cancelled or failed start can retry. */
    fun launchStart(): Job = scope.launch { start() }

    @VisibleForTesting
    internal fun runWallet(wallet: NativeWallet) {
        lastShutdown = null
        nativeWallet = wallet
        hasWithdrawnForWipe = false
        _mayOpenLater.update { false }
        _isRefused.update { false }
        _isFirstReadUnreached.update { false }
        val isBeforeSignIn = pubkyRepo.get().publicKey.value == null
        openSigningWallet?.app = wallet
        listingPauses.reset()
        reconciliationPauses.reset()
        val open = opens.incrementAndGet()
        if (unreadOpen.getAndUpdate { open } == 0L) startsUnderway.update { it + 1 }
        // Lists that failed while the wallet was closed read it now.
        requests.get().onReset()
        allowances.get().reload()
        publicEndpoints.get().resume()
        _openToken.update { open }
        // A pause ends all that runs before the wallet stands still, which only another open ends.
        feedJob = scope.launch {
            if (isBeforeSignIn) launch { followSignIn() }
            isPaused.collectLatest { if (it) standStill(wallet) else follow(wallet) }
        }
    }

    // What the lists showed before the sign-in lacks what only the identity knows, and no request was presented then.
    // The wallet itself lists the same. What couldn't be sent without the session goes out now.
    private suspend fun followSignIn() {
        awaitSignIn()
        requests.get().reloadNow()
        sendQueued()
    }

    private suspend fun follow(wallet: NativeWallet) = coroutineScope {
        val watching = CompletableDeferred<Unit>()
        launch {
            runSuspendCatching { publicEndpoints.get().watchReceipts { watching.complete(Unit) } }
            watching.complete(Unit)
        }
        launch {
            runSuspendCatching {
                reminders.get().followNotifications {
                    withoutPaidWith { readingForReminders { requests.get().recurringRequests() } }
                }
            }
                .onFailure { Logger.warn("Failed to follow the notification setting", it, context = TAG) }
        }
        launch {
            awaitSignIn()
            runSuspendCatching { automaticPayments.get().follow() }
                .onFailure { Logger.warn("Failed to follow the automatic payments", it, context = TAG) }
        }
        // The watch's start clear goes first, so the first pass never republishes an invoice from before it.
        watching.await()
        runFeed(wallet)
    }

    /** Another phone goes on with [wallet]: what it held stays readable, and nothing else happens here. */
    private suspend fun standStill(wallet: NativeWallet) {
        Logger.info("Paused the Paykit wallet, as another phone goes on with it", context = TAG)
        // Also what a read under way found since.
        accountLoss.reset()
        _isFirstReadUnreached.update { false }
        storeBackups.forgetReads()
        storeBackups.forgetSent()
        reminders.get().removeAll()
        withBalanceNotice { requestNotifications.clearInsufficientBalance() }
        // They lead to this phone, and the other one gives each contact its own.
        contactLists.get().forgetAll()
        runSuspendCatching { lastHandledId(wallet.unacknowledgedEvents())?.let { wallet.acknowledgeEvents(it) } }
            .onFailure { Logger.warn("Failed to acknowledge Paykit events: '${describe(it)}'", context = TAG) }
        requests.get().notifyChanged()
        allowances.get().refresh()
    }

    /** The identities this one keeps as contacts on its Dispatch allow list. */
    suspend fun contacts(): List<String> = peers().contacts.toList()

    /** The contacts, and everyone blocked, on the Dispatch allow list. */
    suspend fun peers(): PaykitPeers = withContext(ioDispatcher) {
        whileOpen { allowList(openWallet()) }.also { requests.get().onBlocksFetched(it.deny) }.toPeers()
    }

    /**
     * Everyone this identity blocked, from the open wallet's own copy, which asks no server. Null while no wallet is
     * open, and after an enrollment until [noteFirstRead], which tells the request lists to reload.
     */
    suspend fun blockedPeers(): Set<String>? = withContext(ioDispatcher) {
        val wallet = nativeWallet ?: return@withContext null
        if (lacksFirstRead()) return@withContext null
        whileOpen { wallet.blockedCounterparties() }.mapNotNullTo(mutableSetOf(), PubkyPublicKeyFormat::fromBytes)
    }

    private fun lacksFirstRead(): Boolean =
        KeychainPaykitEnrollmentStateStore(keychain, json).load()?.isEnrolledUnread == true

    /** The identity of the open wallet, which can have opened before its sign-in, or null. */
    suspend fun openIdentity(): String? = withContext(ioDispatcher) {
        val wallet = listedWallet ?: return@withContext null
        whileOpen { wallet.identity() }.let(PubkyPublicKeyFormat::fromBytes)
    }

    private fun AllowList.toPeers() = PaykitPeers(
        contacts = this.contacts().toSet(),
        blocked = deny.mapNotNull(PubkyPublicKeyFormat::fromBytes).toSet(),
    )

    /**
     * Adds contacts the user chose: each is kept, then unblocked when blocked, so a save cut short leaves the block as
     * it was. Being kept alone lets a peer write first, so it needs no reply grant. One who can't be saved holds up no
     * other: this fails once all were tried. [onSaving] comes with all of them right before the call that may save
     * them, and at the end with those it may still save later and those it saved.
     */
    suspend fun keepContacts(
        publicKeys: List<String>,
        onSaving: (maySave: Set<String>, saved: Set<String>) -> Unit,
    ) = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            val peers = distinctPeers(publicKeys)
            val contacts = peers.mapNotNull(PubkyPublicKeyFormat::fromBytes)
            savingContacts {
                contactLists.get().contactsSaving(wallet, contacts)
                val list = listBeforeChange(wallet)
                noteReturning(wallet, peers, list)
                requireStillOpen(wallet)
                onSaving(contacts.toSet(), emptySet())
                val failures = keepPeers(wallet, peers).toMutableMap()
                val blocked = list.deny.mapNotNull(PubkyPublicKeyFormat::fromBytes).toSet()
                val saved = mutableSetOf<String>()
                try {
                    // The blocked ones last, as the wallet can close meanwhile.
                    (contacts - failures.keys).sortedBy { it in blocked }.forEach { contact ->
                        if (contact in blocked) {
                            requireStillOpen(wallet)
                            runSuspendCatching { wallet.unblock(peer(contact)) }.onFailure { failures[contact] = it }
                            requests.get().notifyChanged()
                        }
                        if (contact in failures) return@forEach
                        contactLists.get().contactSaved(wallet, contact)
                        saved += contact
                    }
                } finally {
                    onSaving(failures.filterValues { it.mayHaveApplied() }.keys, saved)
                }
                throwAny(failures)
            }
        }
    }

    /**
     * Adds those of [publicKeys] that are neither contacts nor blocked, as an import does, and returns them. One who
     * can't be added holds up no other: this fails once all were tried.
     */
    suspend fun importContacts(publicKeys: List<String>): List<String> = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            savingContacts {
                val list = listBeforeChange(wallet)
                val known = (list.deny + list.peers.filter { it.kept }.map { it.pubky }).map { it.toList() }.toSet()
                val new = distinctPeers(publicKeys).filter { it.toList() !in known }
                noteReturning(wallet, new, list)
                requireStillOpen(wallet)
                val failures = keepPeers(wallet, new)
                val added = new.mapNotNull(PubkyPublicKeyFormat::fromBytes)
                (added - failures.keys).forEach { contactLists.get().contactSaved(wallet, it) }
                throwAny(failures)
                added
            }
        }
    }

    /** Has [wallet] keep [peers], and returns whom it couldn't keep, and why. */
    private suspend fun keepPeers(wallet: NativeWallet, peers: List<ByteArray>): Map<String, Throwable> =
        if (peers.isEmpty()) emptyMap() else wallet.keepPeers(peers).failures(of = peers.size)

    private fun List<PeerAnswer>.failures(of: Int): Map<String, Throwable> {
        check(size == of) { "Paykit left one out" }
        return mapNotNull { answer ->
            answer.error?.let { checkNotNull(PubkyPublicKeyFormat.fromBytes(answer.peer)) to it }
        }.toMap()
    }

    // First one after which something may still arrive, as the caller has to know of that, and else one that can keep
    // others from being written too.
    private fun throwAny(failures: Map<String, Throwable>) {
        val errors = failures.values
        val error = errors.firstOrNull { it.mayHaveApplied() } ?: errors.firstOrNull { !it.isRefusedForGood() }
        (error ?: errors.firstOrNull())?.let { throw it }
    }

    /** Blocks the [PaykitPeers.missingBlocks] of [publicKeys]. One who holds a payment list has it withdrawn first. */
    suspend fun importBlocks(publicKeys: List<String>, takenOver: Set<String>) = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            contactsMutex.withLock {
                allowList(wallet).toPeers().missingBlocks(publicKeys, takenOver).forEach { publicKey ->
                    requireStillOpen(wallet)
                    contactLists.get().removing(wallet, publicKey) {
                        noting(wallet, peer(publicKey)) { wallet.block(it) }
                    }
                    requests.get().notifyChanged()
                }
            }
        }
    }

    // Once for all of them, also for those saved before one failed.
    private suspend fun <T> savingContacts(save: suspend () -> T): T = contactsMutex.withLock {
        try {
            save()
        } finally {
            contactLists.get().contactsSaved()
        }
    }

    // One entry per identity, whatever encodings of its key the input holds.
    private fun distinctPeers(publicKeys: List<String>): List<ByteArray> =
        publicKeys.map(::peer).distinctBy { it.toList() }

    /**
     * Refuses to delete the contact [publicKey], as 3.2.0 did, while a subscription runs with it: none ends without the
     * user ending it. An Allowance refuses nothing, as it pays no deleted contact.
     */
    private suspend fun requireNoActiveSubscription(publicKey: String) {
        val counterparties = requests.get().activeSubscriptions()
        if (counterparties.any { PubkyPublicKeyFormat.matches(it, publicKey) }) {
            throw PubkyContactError.ActiveSubscription()
        }
    }

    /**
     * Whether deleting the profile ends subscriptions, by what this phone read last, for what the user is asked before.
     * Not where one keeps the profile, which [requireDeletableProfile] refuses then.
     */
    suspend fun hasSubscriptionsToEnd(): Boolean = withContext(ioDispatcher) {
        withTimeoutOrNull(LISTS_FIRST) {
            runSuspendCatching { subscriptionsToEnd(openWallet(), canEnd = ringPubky() == null).isNotEmpty() }
                .onFailure { Logger.info("Found no subscriptions to end: '${describe(it)}'", context = TAG) }
                .getOrDefault(false)
        } ?: false
    }

    /**
     * Refuses a profile deletion while another phone goes on with the wallet, which uses the profile, or while a
     * subscription runs. With [endsSubscriptions], as the user was told, those end first, and it returns only once each
     * did and the contacts know. Where the user wasn't told of any it ends none, and fails with
     * [PubkyContactError.SubscriptionsToEnd]. None ends either where one can't, which is
     * [PubkyContactError.ActiveSubscription], as with a fixed end date or for an identity of Pubky Ring, which stays.
     *
     * What this phone last read can be old, so the feed is read anew first, and one that can't be read to its end in
     * time refuses too, with [PaykitRequestsError.NotUpToDate] whatever kept it from that. Only where no read can end
     * any more does what the wallet holds decide, as once Pubky Ring removed the app.
     *
     * A payment made here that Paykit hasn't answered yet refuses as well, before anything ends, with
     * [PaykitRequestsError.PaymentUnderWay]. None starts once the deletion is under way.
     */
    suspend fun requireDeletableProfile(endsSubscriptions: Boolean = false) = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            // All of it, as the wallet answers nothing else before the read it is at ends, also once nobody waits for
            // that.
            val found = withTimeoutOrNull(DELETION_LIMIT) {
                contactLists.get().withoutLists { checkDeletableProfile(wallet) }
            } ?: throw PaykitRequestsError.NotUpToDate()
            if (requests.get().hasUnansweredPayment) throw PaykitRequestsError.PaymentUnderWay()
            if (found.toEnd.isNotEmpty() && !endsSubscriptions) throw PubkyContactError.SubscriptionsToEnd
            if (found.toEnd.isNotEmpty() || found.hasCancelOnItsWay) endBeforeDeletion(wallet, found)
        }
    }

    /** What has to end before the profile goes, and whether a contact still has to hear of an earlier cancel. */
    private class BeforeDeletion(
        val toEnd: List<PaykitRunningSubscription>,
        val canEnd: Boolean,
        val hasCancelOnItsWay: Boolean,
    )

    private suspend fun checkDeletableProfile(wallet: NativeWallet): BeforeDeletion {
        val read = runSuspendCatching { requests.get().bringUpToDate(wallet) }
        requireStillOpen(wallet)
        val error = read.exceptionOrNull()
        requireNotPaused(wallet, error)
        if (error != null && isRemoved(error) && ringPubky() == null) {
            // An identity made in Bitkit gets a new app, which reads on, once the feed finds the removal too.
            feedReads.trySend(Unit)
            throw PaykitRequestsError.NotUpToDate(error)
        }
        val isUpToDate = read.getOrNull() == PaykitFeedReadEnd.COMPLETE
        val isAppGone = error != null && isRemoved(error)
        // Neither an app Ring removed nor an account its Dispatch lost can read the feed any more.
        if (!isUpToDate && !isAppGone && !isAccountLost(wallet)) {
            throw PaykitRequestsError.NotUpToDate(error)
        }
        // Nor does either record an end, or send a cancel that Paykit kept.
        val canEnd = isUpToDate && ringPubky() == null
        return BeforeDeletion(
            toEnd = subscriptionsToEnd(wallet, canEnd),
            canEnd = canEnd,
            hasCancelOnItsWay = isUpToDate && requests.get().isCancelOnItsWay(wallet),
        )
    }

    private suspend fun requireNotPaused(wallet: NativeWallet, error: Throwable? = null) {
        if (checkPause(wallet) || error != null && isPaused(error)) {
            onPaused(wallet)
            throw PaykitRequestsError.WalletPaused()
        }
    }

    // One with a blocked contact counts too, as it goes on though no screen shows it. Where none can end here it keeps
    // no profile, as before. Nothing ends before each is sure to: one refuses with a fixed end date or a payment that
    // may have gone out, and so does a record that can't be opened, as it can be of one more.
    private suspend fun subscriptionsToEnd(wallet: NativeWallet, canEnd: Boolean): List<PaykitRunningSubscription> {
        val found = requests.get().runningSubscriptions()
        // Else they can be of the next identity.
        requireStillOpen(wallet)
        val running = found.subscriptions.filter { it.isShown || canEnd }
        val canEndAll = canEnd && found.isWhole && running.all { it.endsAt == null && !it.mayBePaid }
        if (running.isEmpty() || canEndAll) return running
        val ends = running.mapNotNull { it.endsAt }
        throw PubkyContactError.ActiveSubscription(endsAt = ends.takeIf { it.size == running.size }?.max())
    }

    // In this service's own scope, so what began to end does also when nobody waits for it any more. All beside each
    // other, and so are the messages to the contacts: one whose server stays silent holds up no other.
    private suspend fun endBeforeDeletion(wallet: NativeWallet, found: BeforeDeletion) {
        val ends = found.toEnd.map {
            scope.async {
                runSuspendCatching { requests.get().end(it, wallet) }
                    .onFailure { Logger.warn("Failed to end a subscription: '${describe(it)}'", context = TAG) }
                    .getOrNull()
            }
        }
        withTimeoutOrNull(DELETION_LIMIT) {
            val sent = ends.awaitAll().filterNotNull().toSet()
            requireAllEnded(wallet, found.canEnd)
            awaitCancels(wallet, sent)
            requireAllEnded(wallet, found.canEnd)
        } ?: throw if (ends.all { it.isCompleted }) {
            PaykitRequestsError.DeletionTimeout()
        } else {
            PubkyContactError.ActiveSubscription()
        }
    }

    private suspend fun requireAllEnded(wallet: NativeWallet, canEnd: Boolean) {
        requireStillOpen(wallet)
        requireNotPaused(wallet)
        if (subscriptionsToEnd(wallet, canEnd).isNotEmpty()) throw PubkyContactError.ActiveSubscription()
    }

    private suspend fun awaitCancels(wallet: NativeWallet, sent: Set<String>) {
        if (!requests.get().isCancelOnItsWay(wallet, sent)) return
        val sending = scope.launch { besideFeed(wallet, "send what ended subscriptions") { flush(wallet) } }
        do {
            withTimeoutOrNull(SENT_PAUSE) { sending.join() }
            val isOver = sending.isCompleted
            if (!requests.get().isCancelOnItsWay(wallet, sent)) return
        } while (!isOver)
        throw PaykitRequestsError.DeletionTimeout()
    }

    /**
     * Whether the last read of the feed found that the Dispatch lost the account. Its allow list went with it, so there
     * is none to take contacts out of.
     */
    suspend fun isAccountLost(): Boolean = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            deleting { isAccountLost(wallet) }
        }
    }

    // One that only shows other data than before can still have the contacts and subscriptions. The wallet of an app
    // Ring removed, which can be since the last read, tells of no loss.
    private suspend fun isAccountLost(wallet: NativeWallet): Boolean =
        runSuspendCatching { wallet.accountLoss()?.reason == AccountLossReason.DATA_LOST }
            .getOrElse { if (isRemoved(it)) false else throw it }

    /**
     * Deletes a contact: its payment list is withdrawn and both reasons it was admitted go, so it can't write first
     * until the user adds it back. It is not blocked, so a request it sent before can still be paid by hand. Refused
     * while a subscription runs with it. [onRemoving] comes right before the call that may remove it, which isn't made
     * once that fails: without it, the contact surely stays.
     */
    suspend fun deleteContact(publicKey: String, onRemoving: suspend (String) -> Unit) = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            requireNoActiveSubscription(publicKey)
            val peer = peer(publicKey)
            markRequestsShown(listOfNotNull(PubkyPublicKeyFormat.fromBytes(peer)))
            try {
                removePeer(wallet, peer, onRemoving)
            } finally {
                requests.get().notifyChanged()
            }
        }
    }

    /** What [ask] gives, or null once Paykit's server gives no sign of an answer, see [PaykitWalletRequests]. */
    suspend fun <T : Any> untilSilent(ask: suspend () -> T): T? = requests.get().untilSilent(ask)

    /**
     * To be called before the deletion of [contacts] starts: until [onDeletionEnded], which has to follow, no Allowance
     * pays one of them, or another deleted contact the wallet still has.
     */
    fun onDeletionBegins(contacts: List<String>) = contactLists.get().onDeletionBegins(contacts)

    /** The deletion of [contacts] ended, however it did. */
    fun onDeletionEnded(contacts: List<String>) = contactLists.get().onDeletionEnded(contacts)

    /** Whether [contact] is being deleted here from [onDeletionBegins] on, or its removal may still have to arrive. */
    suspend fun isLeaving(contact: String): Boolean =
        withContext(ioDispatcher) { contactLists.get().isLeaving(openWallet(), contact) }

    /**
     * A profile deletion the user asked for begins: from here on its contacts have the time that sending to them may
     * take, once for all its tries and the sign-out that ends it.
     */
    fun allowDeletionSend() {
        deletionSendLeft = DELETION_SEND_LIMIT
    }

    /**
     * Deletes every contact, as deleting the profile does. Every payment list is taken back before the first one goes,
     * as the wallet's store is deleted after this; while the identity's own server keeps that from being done, nothing
     * is deleted. It goes on for as long as that server answers, and once it stays silent it ends with
     * [PaykitRequestsError.DeletionTimeout]. Sending that to the contacts takes only a short while and never
     * ends it: one who can't be reached by then can hold the list until it expires. One refused for good fails it only
     * once the others were tried.
     * [onRemoving] comes as in [deleteContact], with some of them at a time, and [onStaying] with those of them the
     * wallet then surely kept.
     */
    suspend fun deleteAllContacts(
        onRemoving: suspend (List<String>) -> Unit,
        onStaying: suspend (Set<String>) -> Unit,
    ) = withContext(ioDispatcher) {
        whileOpen {
            val wallet = openWallet()
            contactLists.get().whileDeletingAll {
                val groups = removalGroups(deleting { allowList(wallet) }.peers.filter { it.kept })
                val contacts = groups.flatten()
                takeListsBack(wallet, contacts)
                withTimeoutOrNull(MARKING_LIMIT) { markRequestsShown(contacts) }
                    ?: Logger.warn("Gave up marking the requests of deleted contacts as shown", context = TAG)
                try {
                    // One refused for good keeps no others from being removed. After any other failure the next call
                    // would most likely fail too, each after a long wait without a connection.
                    val failures = mutableMapOf<String, Throwable>()
                    for (group in groups) {
                        val (failed, isAllRefused) = deleting { removeTogether(wallet, group, onRemoving) }
                        failures += failed
                        val kept = failed.filterValues { !it.mayHaveApplied() }
                        if (kept.isNotEmpty()) onStaying(kept.keys)
                        if (isAllRefused || failed.values.any { !it.isRefusedForGood() }) break
                    }
                    throwAny(failures)
                } finally {
                    requests.get().notifyChanged()
                }
            }
        }
    }

    /** The contacts of [peers] in groups that Paykit removes in one round of requests, filled in order as it does. */
    private fun removalGroups(peers: List<AllowedPeer>): List<List<String>> {
        val groups = mutableListOf<MutableList<String>>()
        var requests = REQUESTS_AT_ONCE
        var inRequest = REMOVALS_IN_REQUEST
        for (peer in peers) {
            val contact = PubkyPublicKeyFormat.fromBytes(peer.pubky) ?: continue
            val removals = if (peer.reply == null) 1 else 2
            if (inRequest + removals > REMOVALS_IN_REQUEST) {
                if (requests == REQUESTS_AT_ONCE) {
                    groups += mutableListOf<String>()
                    requests = 0
                }
                requests++
                inRequest = 0
            }
            inRequest += removals
            groups.last() += contact
        }
        return groups
    }

    private suspend fun takeListsBack(wallet: NativeWallet, contacts: List<String>) {
        contactLists.get().takeAllBack(wallet, contacts) { deleting(it) }
        val left = deletionSendLeft
        val start = timeSource.markNow()
        // Paykit tries each message once and keeps what doesn't arrive: contacts who can't be reached take long.
        runSuspendCatching {
            if (!sendFor(left, wallet)) {
                Logger.warn("Gave up waiting for contacts before a deletion", context = TAG)
            }
        }.also {
            deletionSendLeft = left - start.elapsedNow()
        }.onFailure {
            if (canPass(it)) throw it
            Logger.warn("Failed to send the withdrawals before a deletion: '${describe(it)}'", context = TAG)
        }
        // Another phone can go on with the wallet by now, and has the contacts then.
        deleting { requireNotPaused(wallet) }
    }

    private suspend fun <T : Any> deleting(step: suspend () -> T): T =
        withTimeoutOrNull(DELETION_LIMIT) { step() } ?: throw PaykitRequestsError.DeletionTimeout()

    // Before [contacts] are removed: what an Allowance would have paid is the user's from then on. It stays in the
    // list, and doesn't ask by itself.
    private suspend fun markRequestsShown(contacts: List<String>) =
        requestPresenter.get().markRequestsShown(contacts.toSet())

    // The lists of [contacts] were taken back. A deletion cut short leaves the rest kept, and deleting all
    // contacts again finishes it. Returns whom the wallet couldn't remove and why, and whether it refused all at once.
    private suspend fun removeTogether(
        wallet: NativeWallet,
        contacts: List<String>,
        onRemoving: suspend (List<String>) -> Unit,
    ): Pair<Map<String, Throwable>, Boolean> = contactsMutex.withLock {
        var isAllRefused = false
        val failed = contactLists.get().removingAll(wallet, contacts) {
            requireStillOpen(wallet)
            onRemoving(contacts)
            requireStillOpen(wallet, removing = contacts)
            // One that was cut off can have removed any of them.
            var staying = emptySet<String>()
            try {
                runSuspendCatching { wallet.removePeers(contacts.map(::peer)).failures(of = contacts.size) }
                    .onFailure { isAllRefused = true }
                    .recoverCatching { error -> contacts.associateWith { error } }
                    .getOrThrow()
                    .also { failures -> staying = failures.filterValues { !it.mayHaveApplied() }.keys }
            } finally {
                noteRemoved(wallet, contacts - staying)
            }
        }
        failed to isAllRefused
    }

    // Calls only what the peer holds: removing a reason it lacks isn't documented as a no-op. [onRemoving] comes right
    // before the call after which the peer may be no contact any more, or first when it is none already. Once it fails,
    // no call follows.
    private suspend fun removePeer(
        wallet: NativeWallet,
        peer: ByteArray,
        onRemoving: suspend (String) -> Unit,
    ) = contactsMutex.withLock<Unit> {
        val publicKey = checkNotNull(PubkyPublicKeyFormat.fromBytes(peer))
        var isAsked = false
        suspend fun ask(remove: suspend (ByteArray) -> Unit) {
            isAsked = true
            noting(wallet, peer, remove)
            isAsked = false
        }
        // What fails while the wallet isn't asked is returned, not thrown, as no removal can arrive after it.
        contactLists.get().removing(wallet, publicKey) {
            runSuspendCatching {
                requireStillOpen(wallet)
                val allowed = listBeforeChange(wallet).peers.firstOrNull { it.pubky.contentEquals(peer) }
                requireStillOpen(wallet)
                if (allowed?.kept != true) {
                    onRemoving(publicKey)
                    requireStillOpen(wallet)
                }
                // Noted by itself, as what comes after it can fail.
                if (allowed?.reply != null) ask { wallet.removeReply(it) }
                requireStillOpen(wallet)
                if (allowed?.kept == true) {
                    onRemoving(publicKey)
                    requireStillOpen(wallet, removing = listOf(publicKey))
                }
                // Last, so a deletion cut short leaves the peer kept, and deleting all contacts again finishes it.
                ask { if (allowed?.kept == true) wallet.removeKeptPeer(it) }
            }.exceptionOrNull()?.also { if (isAsked) throw it }
        }?.let { throw it }
    }

    // Notes that [peer] is gone once [remove] ended, also when that was cut off or may still take effect: Paykit can
    // send it again with any later call.
    private suspend fun noting(wallet: NativeWallet, peer: ByteArray, remove: suspend (ByteArray) -> Unit) {
        val removal = runCatching { remove(peer) }
        val error = removal.exceptionOrNull()
        if (error == null || error.mayHaveApplied()) {
            noteRemoved(wallet, listOfNotNull(PubkyPublicKeyFormat.fromBytes(peer)))
        }
        removal.getOrThrow()
    }

    // Before any of [peers] is a contact again, unless [list] has them as one: a reply grant alone also admits someone
    // deleted. When it can't be noted they stay gone: the Allowances with them would go on, and pay what was asked for
    // meanwhile.
    private fun noteReturning(wallet: NativeWallet, peers: List<ByteArray>, list: AllowList) {
        requireStillOpen(wallet)
        val blocked = list.deny.map { it.toList() }.toSet()
        val kept = list.peers.filter { it.kept }.map { it.pubky.toList() }.toSet() - blocked
        val returning = peers.filter { it.toList() !in kept }.mapNotNull(PubkyPublicKeyFormat::fromBytes)
        automaticPayments.get().noteGone(returning) { nativeWallet === wallet }
    }

    // Another app of the identity can admit them again. A save here notes it once more, so nothing fails without it.
    // Once the wallet closed, the notes are the next identity's.
    private fun noteRemoved(wallet: NativeWallet, removed: List<String>) {
        if (nativeWallet !== wallet || removed.isEmpty()) return
        runCatching { automaticPayments.get().noteGone(removed) { nativeWallet === wallet } }
            .onFailure { Logger.warn("Failed to note a removed contact", it, context = TAG) }
    }

    private suspend fun allowList(wallet: NativeWallet): AllowList = contactLists.get().allowList(wallet)

    // Of a read, an unknown outcome is a plain failure: the change wasn't begun, so it surely doesn't go through later.
    private suspend fun listBeforeChange(wallet: NativeWallet): AllowList =
        runSuspendCatching { allowList(wallet) }.getOrElse {
            throw if (it is WalletException.OutcomeUnknown) WalletException.RetryLater(it.failure) else it
        }

    // A stop or sign-out on the way ends a contact change: what is left belongs to no one, or to the next identity.
    // [removing] are the contacts the wallet has and is asked to remove next.
    private fun requireStillOpen(wallet: NativeWallet, removing: Collection<String> = emptySet()) {
        if (nativeWallet !== wallet) throw PaykitWalletClosedError(staying = removing.toSet())
    }

    /**
     * Withdraws the public endpoints before a profile deletion, with a wallet open or not, as in 3.2.0. That another
     * phone goes on with the wallet, which this can be what finds, shows in [isPaused] afterwards.
     */
    suspend fun withdrawPublicEndpoints() {
        withTimeoutOrNull(WITHDRAW_TIMEOUT) {
            mutex.withLock { withdrawLocked(withdraw = ::takeDownEndpoints) }
        } ?: Logger.warn("Gave up withdrawing public endpoints", context = TAG)
    }

    /** Opening a wallet resets this confirmation. Check it before the next sign-in can begin. */
    internal val publicEndpointsWithdrawn: Boolean get() = publicEndpoints.get().isTakenDown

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
     * Ends the feed and releases the store's writer, so another handle can open it. The contacts keep their payment
     * lists and the public endpoints stay up, which can be paid meanwhile.
     */
    suspend fun shutdown() {
        closingForBackground.incrementAndGet()
        var tracked = false
        val job = try {
            stopAsync { shutdownLocked(opensAgain = true, forBackground = true) }.also {
                it.invokeOnCompletion { closingForBackground.decrementAndGet() }
                tracked = true
            }
        } finally {
            if (!tracked) closingForBackground.decrementAndGet()
        }
        job.await()
    }

    private var lastShutdown: WeakReference<NativeWallet>? = null

    /** A wake lost its open wallet to an ordinary shutdown. Wait for its writer, never a replacement's. */
    internal suspend fun readAfterShutdown(
        closed: NativeWallet?,
        signIn: Long,
        allowed: suspend () -> Boolean,
    ): PaykitWakeRead? {
        fun isCurrent() = !isInUse && !isTearingDown && !isPaused.value &&
            currentSignIn == signIn && !pubkyRepo.get().isSigningOut && !isWipeOrRestorePending()
        // Strongly pin the matched closed wallet across session preparation so GC cannot clear lastShutdown.
        val target = withTimeoutOrNull(PaykitWakeRead.REST_TIMEOUT) {
            if (!isCurrent()) return@withTimeoutOrNull null
            mutex.withLock {
                if (!isCurrent() || nativeWallet != null) return@withLock null
                lastShutdown?.get()?.takeIf { closed == null || it === closed }
            }
        } ?: return null
        if (!isCurrent() || !allowed()) return null
        return openForWake(
            beforeLoad = {
                if (!isCurrent() || nativeWallet != null || lastShutdown?.get() !== target || !allowed()) {
                    return@openForWake false
                }
                lastShutdown = null
                true
            },
            load = loadInstalled,
            mayRead = { isCurrent() && allowed() },
        )?.takeIf { allowed() && isCurrent() }?.copy(isEarly = true)
    }

    /**
     * The identity's sign-in ended, also as Pubky Ring removed Bitkit, or the user turned Paykit off: the contacts'
     * payment lists and the public endpoints are withdrawn, then the wallet shuts down. Where the server lost the
     * account, the next open finds that again. That another phone goes on with the wallet stays known until the sign-in
     * ends, so the next identity never counts as paused. [isForWipe] says that a wipe begins, maybe before the
     * keychain does: the withdrawal then waits only shortly for a silent server and is done once.
     */
    suspend fun close(isForWipe: Boolean = false) {
        beginIdentityEnd()
        // As this begins: the next identity can sign in before the wallet is closed.
        val hasSignInEnded = pubkyRepo.get().run { currentSignIn() == null && !awaitsSession.value }
        // With Paykit only off, what it kept is still sent once it is on again.
        if (hasSignInEnded) requests.get().forgetActions()
        stop {
            closeLocked(isForWipe = isForWipe)
            accountLoss.reset()
            isEndingLost = false
            if (hasSignInEnded) _isPaused.update { false }
        }
    }

    /**
     * Closes the open wallet where Ring has just approved [pubky], so the next start installs the app it approved. Not
     * while a payment has no answer from Paykit yet: that approval waits for the next try or start.
     */
    suspend fun closeForApproval(pubky: String) {
        val isWaiting = { ringSignIn.isApprovedFor(pubky, installedEnrollment()?.appId) }
        if (!isWaiting()) return
        // In this service's own scope as in [stop], but the close begins only under the lock: a wallet that opens until
        // then can have a payment too. One that begins after it moves no money any more.
        scope.async {
            mutex.withLock {
                if (isWaiting() && requests.get().closeUnlessPaying(::beginStop)) shutdownLocked(opensAgain = true)
            }
        }.await()
    }

    /**
     * Closes the wallet before a wipe erases anything, and waits for the call under way, which can take long while the
     * server is silent. What the identity shares is withdrawn before, with a wallet open or not, but only if the wipe
     * [withdraws]: a later try of the same wipe opens no wallet for it. After a failure the wallet goes on closing.
     */
    suspend fun closeForWipe(withdraws: Boolean) {
        withTimeoutOrNull(WIPE_CLOSE_LIMIT) {
            // In its turn, as the close of a try that gave up waiting may still have to withdraw.
            if (!withdraws) stop { hasWithdrawnForWipe = true }
            close(isForWipe = true)
        } ?: throw WipeDrainTimeout()
    }

    /**
     * The wipe gate is down: what closed the wallet behind it was no wipe or is over, so the next one withdraws. Noted
     * in its turn, as that close may still wait for its own.
     */
    suspend fun onWipeGateDown() = mutex.withLock { hasWithdrawnForWipe = false }

    /**
     * Sign-out or an identity switch: the contacts' payment lists and the public endpoints are withdrawn, then the
     * wallet stops, and its enrollment and store stay on this device, so the same identity opens the same app again
     * when it signs in. The session Pubky Ring granted for it ends, as the identity's own does.
     */
    suspend fun signOut() = endSignIn {
        closeLocked()
        forgetWallet()
        allowSignerRestore()
        runSuspendCatching { ringSignIn.endSession() }
            .onFailure { Logger.warn("Failed to forget the session Ring granted", it, context = TAG) }
        forgetWhoManages()
    }

    /**
     * The profile of [identity] is deleted: beside what a sign-out takes back, its app leaves the Dispatch for good,
     * and its enrollment and store go, whatever the Dispatch answered. Its backup goes only once the app left, as until
     * then another phone may go on with it. The next sign-in here enrolls a new app all the same, unless that phone
     * made the backup or the server had lost the account. The store and enrollment of another identity, which signed
     * out here before, stay for its next sign-in: this one's wallet never opened then.
     */
    suspend fun leave(identity: String?) = endSignIn {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val state = stateStore.load()?.takeIf { PubkyPublicKeyFormat.matches(it.identity, identity) }
        if (state != null) {
            // While the marker still says whose the records are.
            keepRecords()
            // Before the rest, so a leave cut short leaves only a store that no identity opens.
            stateStore.delete()
        }
        forgetWhoManages()
        val hasLeft = closeLocked(leaving = state)
        // Only now, as the leave can be the first to find another phone, which goes on with the open requests.
        if (state != null && !isPaused.value) endRequests(state, hasLeft)
        state?.ringSession?.let { ringSignIn.revoke(it) }
        // A lost account starts again only from its app, and no new one can be enrolled until then.
        val isAppOver = !isPaused.value && !isEndingLost
        forgetWallet()
        allowSignerRestore()
        if (state == null) return@endSignIn
        // Also when the store can't be deleted: no identity goes on with it.
        automaticPayments.get().forgetRemovals()
        // Before the store, with which this phone forgets how far it read and what it stored.
        if (hasLeft) removeStoreBackup(state)
        if (isAppOver) storeBackups.onProfileDeleted(state.appId)
        runSuspendCatching { removeStore { store.delete() } }
            // No identity opens what is left, and the next one to sign in deletes it.
            .onFailure { Logger.warn("Failed to delete the store of a deleted profile", it, context = TAG) }
    }

    // What the backup carries doesn't say which app sent a request, so it is kept again once they ended. While the app
    // may not have left, only what never went out ends: it goes with the store.
    private suspend fun endRequests(state: PaykitEnrollmentState, hasLeft: Boolean) {
        val identity = state.identity?.let(PubkyPublicKeyFormat::toBytes) ?: return
        val appId = state.appId ?: return
        requests.get().onAppRemoved(appId, wallet = null, endsUnknown = true, endsSent = hasLeft)
        keepRecords(identity)
    }

    // One that stays, as while its server can't be reached, does no harm: this phone never restores it, and another one
    // finds that the app left.
    private suspend fun removeStoreBackup(state: PaykitEnrollmentState) {
        val identity = state.identity?.let(PubkyPublicKeyFormat::toBytes) ?: return
        val appId = state.appId?.fromHex() ?: return
        runSuspendCatching { withTimeoutOrNull(REMOVE_BACKUP_TIMEOUT) { storeBackups.remove(identity, appId) } }
            .onSuccess { if (it == null) Logger.warn("Gave up removing the Paykit store's backup", context = TAG) }
            .onFailure { Logger.warn("Failed to remove the Paykit store's backup: '${describe(it)}'", context = TAG) }
    }

    /** The wallet wipe: the enrollment marker goes with the keychain wipe. */
    suspend fun wipe() = endSignIn {
        closeLocked()
        forgetWallet()
        allowSignerRestore()
        removeStore { store.wipe() }
        hasWithdrawnForWipe = false
        // Under the lock a start notes one with, so this ends also what came during the wipe.
        serverWaits = emptyList()
    }

    private fun forgetWallet() {
        accountLoss.reset()
        isEndingLost = false
        // What a start or a read found is of the identity it was for.
        isOpenRefused = false
        isSignedElsewhere = false
        mayStartAt = null
        mayReadAt.set(null)
        _isPaused.update { false }
        _mayOpenLater.update { false }
        _isRefused.update { false }
        _isFirstReadUnreached.update { false }
        allowances.get().reset()
        automaticPayments.get().reset()
    }

    // With [leaving] its app leaves the Dispatch too. Returns whether it did, and no other phone goes on with the
    // wallet: one that couldn't say whether it does counts as if it did.
    private suspend fun closeLocked(
        leaving: PaykitEnrollmentState? = null,
        isForWipe: Boolean = false,
    ): Boolean {
        // Ends a pass under way first, which could send another list or publish, and lets no approval start any more.
        feedJob?.cancel()
        // What follows can wait for a server.
        removeNotifications()
        val signingWallet = openSigningWallet
        openSigningWallet = null
        signingWallet?.close()
        // Side by side, so an approval that runs and the withdrawals hold a sign-out up no longer than one of them.
        val withdrawal = coroutineScope {
            launch { signingWallet?.awaitCalls() }
            withdrawOnClose(leaving, isForWipe)
        }
        val hasLeft = shutdownLocked(signingWallet, leaves = leaving != null) || withdrawal.hasLeft
        removeNotifications()
        return hasLeft && !withdrawal.mayBePaused
    }

    // They name who asks, and a tap on one would lead nowhere. The first feed pass of the next open brings the
    // reminders back. Each close does this once more after the wallet shut down: a payment made just before can
    // schedule a reminder meanwhile, and one that was due can still show.
    private fun removeNotifications() {
        reminders.get().removeAll()
        requestNotifications.clear()
    }

    private suspend fun withdrawOnClose(leaving: PaykitEnrollmentState?, isForWipe: Boolean): Withdrawal {
        if (leaving != null) {
            // Only a profile deletion leaves, and its contacts had some of the time already.
            return withdrawLocked(leaving) { withdrawPublished(it, sendLimit = deletionSendLeft) }
        }
        val isWiping = isForWipe || keychain.isWipePendingOrUnreadable()
        // A wipe that goes on after a restart, or that closed the wallet before, withdrew already.
        if (isWiping && hasWithdrawnForWipe) return Withdrawal(mayBePaused = isPaused.value)
        return withdrawLocked { if (isWiping) withdrawInTurn(it) else withdrawPublished(it) }
    }

    // A leave closes the wallet too, whatever it answers. One that another phone goes on with never leaves. Returns
    // whether its app left.
    private suspend fun closeWallet(wallet: NativeWallet, leaves: Boolean): Boolean {
        if (leaves && !isPaused.value) {
            // The deletion itself can be the first to find it.
            if (knowsLoss(wallet)) isEndingLost = true
            return leaveDispatch(wallet)
        }
        wallet.shutdown()
        return false
    }

    // Any other answer than that it left can mean that another phone goes on with the app.
    private suspend fun leaveDispatch(wallet: NativeWallet): Boolean {
        val outcome = wallet.leaveDispatch(LEAVE_LIMIT.inWholeMilliseconds.toULong())
        // Nothing told this phone before.
        if (outcome == LeaveOutcome.TAKEN_OVER) pause()
        Logger.info("Left the Dispatch with '$outcome'", context = TAG)
        return outcome == LeaveOutcome.LEFT
    }

    /** What a teardown found out as it took back what the identity shares. */
    private class Withdrawal(
        /** Another phone may go on with the wallet: also when the wallet was asked and couldn't say. */
        val mayBePaused: Boolean,
        /** The wallet opened for the withdrawal alone left the Dispatch. */
        val hasLeft: Boolean = false,
    )

    // Everything the identity leaves with others is taken back here, while a wallet can still reach them. With none
    // open, as before the node started, the installed one opens for the withdrawal alone, and leaves with [leaving]. It
    // shuts down under the same lock, so the store never has two.
    private suspend fun withdrawLocked(
        leaving: PaykitEnrollmentState? = null,
        withdraw: suspend (NativeWallet) -> Unit,
    ): Withdrawal {
        // What the identity shares is then the other phone's.
        val wallet = if (isPaused.value) null else nativeWallet ?: openForWithdrawal(leaving)
        if (wallet == null) {
            forgetOffer()
            return Withdrawal(mayBePaused = isPaused.value)
        }
        if (wallet === nativeWallet) return Withdrawal(withdrawFrom(wallet, withdraw))
        withdrawingWallet = wallet
        var hasLeft = false
        val mayBePaused = try {
            withdrawFrom(wallet, withdraw)
        } finally {
            withdrawingWallet = null
            withContext(NonCancellable) {
                runSuspendCatching { hasLeft = closeWallet(wallet, leaves = leaving != null) }.onFailure {
                    Logger.warn("Failed to shut down Paykit after a withdrawal: '${describe(it)}'", context = TAG)
                }
            }
        }
        return Withdrawal(mayBePaused, hasLeft)
    }

    // Whether another phone may go on with [wallet]. Its first write after an open may be what finds that phone, and is
    // then refused, so the pause is noted before the failure goes on to the caller.
    private suspend fun withdrawFrom(wallet: NativeWallet, withdraw: suspend (NativeWallet) -> Unit): Boolean {
        val withdrawal = runSuspendCatching { withdraw(wallet) }
        val mayBePaused = mayBePaused(wallet)
        withdrawal.onFailure { if (isPaused(it)) pause() }.getOrThrow()
        return mayBePaused
    }

    private suspend fun mayBePaused(wallet: NativeWallet): Boolean =
        withTimeoutOrNull(PAUSE_TIMEOUT) { askForPause(wallet) } != false

    // Null when nothing of the signed-in identity is left to withdraw, or no session to withdraw with. One that is
    // [leaving] opens anyway, as only the wallet can leave, and knows whether another phone goes on with it. Loading
    // only reads the store, so the time limit doesn't end it: a wallet left behind halfway would keep the store's
    // writer.
    private suspend fun openForWithdrawal(leaving: PaykitEnrollmentState?): NativeWallet? =
        withContext(NonCancellable) {
            runSuspendCatching {
                val enrollment = if (leaving != null) leaving.takeIf(::isInstalled) else enrollmentToWithdraw()
                if (enrollment == null) return@runSuspendCatching null
                val wallet = loadInstalled(enrollment)
                if (!checkPause(wallet)) return@runSuspendCatching wallet
                wallet.shutdown()
                null
            }.onFailure { Logger.warn("Failed to open Paykit for a withdrawal: '${describe(it)}'", context = TAG) }
                .getOrNull()
        }

    // Its store alone tells, without asking anybody.
    private suspend fun knowsLoss(wallet: NativeWallet): Boolean = runSuspendCatching { wallet.accountLoss() }
        .onFailure {
            Logger.warn("Failed to read whether the Paykit account was lost: '${describe(it)}'", context = TAG)
        }.getOrNull() != null

    private fun enrollmentToWithdraw(): PaykitEnrollmentState? {
        val enrollment = installedEnrollment() ?: return null
        val hasLists = contactLists.get().hasListsToWithdraw(enrollment.appId)
        val identity = enrollment.identity ?: return null
        if (!isSignedIn(identity) || homeserverSession(identity, enrollment) == null) return null
        if (publicEndpoints.get().isTakenDown && !hasLists && !pushRegistration.get().mayBeRegistered(enrollment)) {
            return null
        }
        return enrollment
    }

    // A sign-out keeps the enrollment, so it can be that of an identity that left before. Bitkit's own identity is
    // signed in while its session lives; one of Ring's may have only the session Ring granted.
    private fun isSignedIn(identity: String): Boolean {
        val ringPubky = ringPubky() ?: return pubkyService.sessionSecret(identity) != null
        return PubkyPublicKeyFormat.matches(ringPubky, identity)
    }

    private suspend fun removeStore(keepsFiles: Boolean = false, remove: () -> Unit) {
        // The app a sign-in through Ring asks for has its keys in the store.
        ringSignIn.cancel()
        changeStore(keepsFiles, remove)
    }

    // Everything read of the store and the files beside it is read again after [change]. With [keepsFiles] the same
    // identity goes on with these files.
    private suspend fun changeStore(keepsFiles: Boolean = false, change: () -> Unit) {
        requests.get().betweenOutcomes {
            val result = runCatching(change)
            if (!keepsFiles && result.isSuccess) automaticPayments.get().forgetRemovals()
            storeBackups.forgetReads()
            requests.get().forgetPayments()
            // The lists drop the requests of the store that went.
            requests.get().onStoreReplaced()
            requests.get().onReset()
            allowances.get().reload()
            paymentChecks.get().reload()
            usdtContacts.get().reload()
            receipts.get().reload()
            contactLists.get().reload()
            result.getOrThrow()
        }
    }

    private suspend fun forgetOffer() {
        runSuspendCatching { publicEndpoints.get().forgetOffer() }
            .onFailure { Logger.warn("Failed to forget the public endpoints: '${describe(it)}'", context = TAG) }
    }

    private suspend fun withdrawPublished(
        wallet: NativeWallet,
        sendLimit: Duration = WITHDRAW_LISTS_TIMEOUT,
    ): Unit = coroutineScope {
        launch { withdrawLists(wallet, sendLimit) }
        launch { withdrawEndpoints(wallet) }
    }

    // A wipe waits for every call begun here to end, also for one it gave up on, and a silent server makes each a long
    // one. So nothing begins before the server answered, and each call only after the answer of the one before.
    private suspend fun withdrawInTurn(wallet: NativeWallet) {
        hasWithdrawnForWipe = true
        if (!hasSignOfLife(wallet)) {
            Logger.warn("Withdrew nothing without a sign that the server answers", context = TAG)
            return
        }
        // The lists can take many calls, so the endpoints go before them, with a time of their own.
        if (!withdrawEach(SIGN_OUT_WITHDRAW_TIMEOUT, { takeDownEndpoints(wallet) })) return
        withdrawLists(wallet)
    }

    private suspend fun withdrawLists(
        wallet: NativeWallet,
        sendLimit: Duration = WITHDRAW_LISTS_TIMEOUT,
    ) = withdrawEach(
        WITHDRAW_LISTS_TIMEOUT,
        { contactLists.get().withdrawAll(wallet) },
        // Paykit only keeps the lists until it is told to send, like a payment's proof or a request made just before.
        // No feed read follows, and a deletion takes the store.
        { sendFor(sendLimit, wallet) },
        // Last, as nobody can pay through it.
        { pushRegistration.get().unregister(wallet) },
    )

    // Begins it in any case: Paykit goes on with it while the wallet closes, also once nobody waits for it. Returns
    // whether it ended within [limit].
    private suspend fun sendFor(limit: Duration, wallet: NativeWallet): Boolean = coroutineScope {
        val sending = launch(start = CoroutineStart.UNDISPATCHED) { flush(wallet) }
        withTimeoutOrNull(limit) { sending.join() }
        sending.isCompleted.also { sending.cancel() }
    }

    /** Whether each of [withdrawals] ended within [limit], also those that failed. */
    private suspend fun withdrawEach(limit: Duration, vararg withdrawals: suspend () -> Unit): Boolean {
        val hasEnded = withTimeoutOrNull(limit) {
            withdrawals.forEach { withdraw ->
                runSuspendCatching { withdraw() }.onFailure {
                    Logger.warn("Failed to withdraw what the identity shares: '${describe(it)}'", context = TAG)
                }
            }
            true
        } == true
        if (!hasEnded) Logger.warn("Gave up withdrawing what the identity shares", context = TAG)
        return hasEnded
    }

    // Asked for a pause, Paykit first reads again what a failed call left, without which the wait asks the server
    // nothing. The wait holds up no other call, but begins only once the wallet is free.
    private suspend fun hasSignOfLife(wallet: NativeWallet): Boolean = withTimeoutOrNull(SIGN_OF_LIFE_LIMIT) {
        askForPause(wallet) == false && runSuspendCatching { wallet.feedWait(0u) }.isSuccess
    } == true

    private suspend fun withdrawEndpoints(wallet: NativeWallet) {
        runSuspendCatching {
            withTimeoutOrNull(SIGN_OUT_WITHDRAW_TIMEOUT) { takeDownEndpoints(wallet) }
                ?: Logger.warn("Gave up withdrawing public endpoints", context = TAG)
        }.onFailure { Logger.warn("Failed to withdraw public endpoints: '${describe(it)}'", context = TAG) }
    }

    // Paykit reads the feed before this edit, but only so far, and refuses it until a later read reached the end. No
    // read follows a teardown, so one is made here.
    private suspend fun takeDownEndpoints(wallet: NativeWallet) {
        suspend fun withdraw() = requests.get().editingRecord(wallet) { publicEndpoints.get().withdraw(wallet) }
        runSuspendCatching { withdraw() }.onFailure {
            if (it !is WalletException.RetryLater || it.failure.code() != READ_OWED_CODE) throw it
            // What the feed brings a wallet opened for this alone is left to the next one that runs.
            requests.get().run { if (wallet === nativeWallet) readFeed(wallet) else receiveAside(wallet) }
            withdraw()
        }
    }

    /** Keeps the wallet closed, and every start refused, until [block] has removed the identity's state. */
    suspend fun <T> tearingDown(block: suspend () -> T): T {
        isTearingDown = true
        beginIdentityEnd()
        return try {
            generation.incrementAndGet()
            // Waits for an open already under way, which then shuts its wallet down instead of running it.
            mutex.withWipeLock {}
            // The one that counts first, as what is saved in the wallet backup goes by its count too.
            KeychainPaykitEnrollmentStateStore.beginWipe()
            walletBackup.beginWipe()
            block()
        } finally {
            isTearingDown = false
            // One that failed before it closed the wallet leaves it to go on.
            openSigningWallet?.onWipeFailed()
            endingWallet = null
            isEndingLost = false
        }
    }

    // Forgets a lost account at once, so none is started again while its wallet is being closed.
    private fun beginIdentityEnd() {
        identityEnds.incrementAndGet()
        endingWallet = nativeWallet
        // A wipe or deletion begins twice, and the first time already forgets the loss.
        if (accountLoss.offered.value != State.None) isEndingLost = true
        accountLoss.reset()
    }

    // The sign-in counts as ended first: what the user was told of it goes with its number, and nothing more may come.
    private fun endSignInId() {
        _hasSignedOut.update { true }
        _signInId.update { it + 1 }
    }

    // The generation first, so that no wallet which still opens for the old identity runs under the next number.
    private suspend fun endSignIn(block: suspend () -> Unit) {
        beginIdentityEnd()
        generation.incrementAndGet()
        endSignInId()
        // At once, though [block] may have to wait for a start under way.
        openSigningWallet?.close()
        // So do the lists, as the wallet finishes its call and takes back what the identity shares before it closes.
        endLists()
        stop(block)
    }

    /**
     * Empties the lists of an identity that signs out, and forgets what it had under way: the next one can sign in
     * before the wallet is closed. That can stay open, as for the store's last backup, and nothing waits for a payment
     * under an Allowance any more.
     */
    fun endLists() {
        _hasSignedOut.update { true }
        // Before that backup too, as it can wait for a server.
        removeNotifications()
        requests.get().endAutomaticPayment()
        requests.get().forgetActions()
        requests.get().onStoreReplaced()
        requests.get().notifyChanged()
        allowances.get().reload()
    }

    // The generation moves at the call, so a start in flight ends. The rest runs in this service's own scope: a caller
    // that is cancelled or stops waiting leaves it to finish, so the store's writer is released and a later start
    // waits for it.
    private fun <T> stopAsync(block: suspend () -> T): Deferred<T> {
        beginStop()
        return scope.async { mutex.withLock { block() } }
    }

    private suspend fun <T> stop(block: suspend () -> T): T = stopAsync(block).await()

    private fun beginStop() {
        generation.incrementAndGet()
        closes.incrementAndGet()
    }

    private suspend fun shutdownLocked(
        signingWallet: PaykitSigningWallet? = openSigningWallet,
        leaves: Boolean = false,
        opensAgain: Boolean = false,
        forBackground: Boolean = false,
    ): Boolean {
        lastShutdown = null
        val feed = feedJob
        feedJob = null
        feed?.cancel()
        val wallet = nativeWallet
        nativeWallet = null
        shutdownCount.update { it + 1 }
        uncheckedOpen.update { null }
        openSigningWallet = null
        signingWallet?.close()
        _openToken.update { 0L }
        if (unreadOpen.getAndUpdate { 0L } != 0L) startsUnderway.update { it - 1 }
        // Open lists and allowance screens drop what the closed wallet showed, unless the same store opens again.
        if (!opensAgain) requests.get().onStoreReplaced()
        // No backup waits for a wallet that stays closed. The one of an app that leaves goes by its last read.
        val forgetsReads = !opensAgain && !leaves
        if (forgetsReads) storeBackups.forgetReads()
        requests.get().onReset()
        allowances.get().reload(keepsEntries = opensAgain)
        val hasLeft = wallet != null && runSuspendCatching { closeWallet(wallet, leaves) }
            .onSuccess {
                if (forBackground && !isTearingDown) lastShutdown = WeakReference(wallet)
            }
            .onFailure { Logger.warn("Failed to shut down Paykit wallet: '${describe(it)}'", context = TAG) }
            .getOrDefault(false)
        // An approval that runs still uses the store and the identity's key. One that takes too long loses the store.
        signingWallet?.end()
        // A wipe clears the keychain and deletes the store next, so nothing may still write to either.
        allowances.get().awaitLimits()
        feed?.join()
        if (!opensAgain) pushRegistration.get().forgetRegistration()
        // A payment can have left a read behind, which notes what it brought: soon over, as the wallet answers no more.
        requests.get().awaitReadToPay()
        // A read waited for here can have ended only now.
        if (forgetsReads) storeBackups.forgetReads()
        endingWallet = null
        return hasLeft
    }

    // Bitkit's own key, or the one Pubky Ring shares, which is read at each use and never stored.
    private suspend fun identityKey(): IdentityKey? = runSuspendCatching {
        val ringPubky = ringPubky()
        val secretKeyHex = if (ringPubky != null) {
            sharedPubkyClient.ringCredential(ringPubky).getOrThrow()
        } else {
            keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
        }
        secretKeyHex?.let { IdentityKey(it, ringPubky) }
    }.onFailure { Logger.warn("Failed to read the Pubky identity key for Paykit", it, context = TAG) }.getOrNull()

    /** The pubky of the signed-in identity when it is one of Pubky Ring's. */
    fun ringPubky(): String? =
        SharedPubkyContract.ringPubky(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name))

    /** The pubky of the signed-in identity, whether it is one of Pubky Ring's or was made in Bitkit. */
    suspend fun signedInPubky(): String? = ringPubky() ?: ownPubky()

    // The pubky of the signed-in identity when it was made in Bitkit, written as Ring writes one.
    private suspend fun ownPubky(): String? {
        if (ringPubky() != null) return null
        val secretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name) ?: return null
        return PubkyPublicKeyFormat.normalizedStored(pubkyService.publicKeyFromSecret(secretKeyHex))
            ?.removePrefix("pubky")
    }

    private suspend fun isOwn(pubky: String): Boolean = PubkyPublicKeyFormat.matches(ownPubky(), pubky)

    /**
     * The pubky of the signed-in identity when Bitkit asks Pubky Ring on this phone for what only its signer can do:
     * one of Ring's, or one made in Bitkit that another installation signs for by now and that Ring has itself. All
     * else of that one stays Bitkit's own, as its key does.
     */
    suspend fun ringManagedPubky(): String? = ringPubky() ?: findOwnInRing().getOrNull()

    /**
     * As [ringManagedPubky], for a sign-in with the key Bitkit has, with whether its session was refused. Fails with
     * [RingApprovalUnanswered] while Ring doesn't say whether it has the pubky that another installation signs for, as
     * while it is updated, and while the key, or what says who manages the pubky, can't be read and Ring may have it.
     * The key, that and Ring's list are each read once, so no later read that fails lets the own key sign in.
     */
    suspend fun knownRingManagedPubky(): PaykitRingManaged? {
        ringPubky()?.let { return PaykitRingManaged(it, isSessionRefused = false) }
        val pubky = runSuspendCatching { ownPubky() }.getOrElse {
            Logger.warn("Failed to read the identity's own key", it, context = TAG)
            if (hasNoRingIdentities()) return null
            throw RingApprovalUnanswered
        } ?: return null
        val known = KeychainPaykitEnrollmentStateStore(keychain, json).knownOf(pubky)
        // While one of them isn't given out, it may say that Ring manages the pubky.
        if (!known.isSignedElsewhere && !known.mayBeReadLater) return null
        val listed = sharedPubkyClient.listRingIdentities().getOrElse {
            when {
                it is RingUnavailableError -> return null
                // Ring gives no answer while it is updated, so after a refusal only one that is gone gives the pubky
                // back.
                !known.mayBeReadLater && known.isSessionRefused -> listOf(pubky)
                else -> throw RingApprovalUnanswered
            }
        }
        val isListed = listed.any { PubkyPublicKeyFormat.matches(it, pubky) }
        if (!isListed) return null
        if (known.mayBeReadLater) throw RingApprovalUnanswered
        return PaykitRingManaged(pubky, known.isSessionRefused)
    }

    // Not while Ring gives no answer.
    private suspend fun hasNoRingIdentities(): Boolean =
        sharedPubkyClient.listRingIdentities().fold({ it.isEmpty() }, { it is RingUnavailableError })

    private suspend fun findOwnInRing(): Result<String?> = runSuspendCatching {
        val pubky = ownPubky() ?: return@runSuspendCatching null
        val known = KeychainPaykitEnrollmentStateStore(keychain, json).knownOf(pubky)
        if (!known.isSignedElsewhere) return@runSuspendCatching null
        // That another installation signs isn't enough, as that can be another phone's.
        sharedPubkyClient.listRingIdentities().getOrElse {
            when {
                it is RingUnavailableError -> emptyList()
                known.isSessionRefused -> listOf(pubky)
                else -> throw RingApprovalUnanswered
            }
        }.find { PubkyPublicKeyFormat.matches(it, pubky) }
    }.onFailure { Logger.warn("Failed to read whether Pubky Ring manages the identity", it, context = TAG) }

    /** The App ID of Bitkit's own app that was removed from [identity] last, or null. */
    fun removedAppId(identity: String): String? = runCatching {
        KeychainPaykitEnrollmentStateStore(keychain, json).load()?.takeIf { it.isFor(identity) }?.removedAppId
    }.onFailure { Logger.warn("Failed to read which app was removed", it, context = TAG) }.getOrNull()

    /**
     * The marker of an enrollment of [identity] this app can resume, or null once a stale one and the store it named
     * are gone.
     */
    @VisibleForTesting
    internal suspend fun resumableEnrollment(
        stateStore: PaykitEnrollmentStateStore,
        identity: String,
    ): PaykitEnrollmentState? {
        val saved = stateStore.load()
        val own = saved?.takeIf { it.isFor(identity) }
        // What a removed app left stays, beside the one Ring approves next.
        if (own?.isRemoved == true) return own
        keepRecordsUnlessResumable(saved, identity)
        // An enrollment for other scopes, even half done, or of the identity signed in before is dropped, and Bitkit
        // enrolls anew.
        val state = own?.takeIf { it.scopes == PaykitEnrollmentState.SCOPES }
        if (saved?.removedAppId != null && state == null && ringSignIn.isApprovedFor(identity)) {
            // The app Ring approved is in the store too, which stays. The marker does until that app's own takes over
            // which app was removed, as it can turn out that the approval ended.
            ringSignIn.endSession(saved)
        } else if (saved != null && state == null) {
            // A payment still open in an app Ring removed can only be looked up in its store, so that goes aside, and
            // before the marker that names the app.
            saved.removedAppId?.let { appId -> if (store.exists) removeStore { store.setAside(appId) } }
            stateStore.dropApp(saved, identity)
        }
        // No marker for this identity on this device: the store was copied or restored, or belongs to the identity
        // signed in before, so it never goes live; enroll anew. Unless Ring approved the app in it, which gets its
        // marker only once installed.
        if (state == null && store.hasFiles && !ringSignIn.isApprovedFor(identity)) removeStore { store.delete() }
        // An installed enrollment whose store is gone, as after a wipe cut short, can't load: enroll anew. One whose
        // store was set aside gets another.
        if (state?.appId != null && state.refusedStore == null && !store.exists) {
            stateStore.dropApp(state, identity)
            return null
        }
        return state
    }

    // The app of [state] never opens again, so nothing writes with the session Ring granted it.
    private suspend fun PaykitEnrollmentStateStore.dropApp(state: PaykitEnrollmentState, identity: String) {
        drop(identity)
        state.ringSession?.let { ringSignIn.revoke(it) }
    }

    // The store of another identity or other scopes goes, but not what the wallet backup carries of it. Read before its
    // marker goes, which says whose the requests are. Another identity's are put away besides: its store can also stay,
    // for an app of [identity] that Ring approved. While they can't be, that one never opens on them.
    private suspend fun keepRecordsUnlessResumable(marker: PaykitEnrollmentState?, identity: String) {
        if (marker == null || !store.hasFiles) return
        val isOwn = PubkyPublicKeyFormat.matches(marker.identity, identity)
        if (isOwn && marker.scopes == PaykitEnrollmentState.SCOPES) return
        keepRecords()
        if (!isOwn) changeStore { leftRecords.get().putAway(marker) }
    }

    private suspend fun keepRecords(identity: ByteArray? = null) {
        runSuspendCatching { backedUpRecords.get().keep(identity) }
            .onFailure { Logger.warn("Failed to keep a replaced store's records: '${describe(it)}'", context = TAG) }
    }

    /** Signs in with an identity whose key Pubky Ring holds. */
    val ringSignIn: PaykitRingSignIn<NativeWallet> by lazy {
        PaykitRingSignIn(
            scope = scope,
            steps = { PaykitSdkEnrollmentSteps(WalletEnrollment(store), host(store, paymentMethod(), it)) },
            relay = PaykitSdkRingRelay(pubkyService::initialize),
            signInStore = KeychainPaykitRingSignInStateStore(keychain, json),
            enrollmentStore = KeychainPaykitEnrollmentStateStore(keychain, json),
            clientId = PubkyService.clientId,
            hasStore = { store.exists },
        )
    }

    /** Has Pubky Ring approve a shop for a pubky it manages. */
    val ringShop: PaykitRingShopApproval by lazy {
        PaykitRingShopApproval(
            keychain = keychain,
            json = json,
            signedInPubky = ::signedInPubky,
            isBitkitApproved = ::isApprovedByRing,
            isSigningIn = { ringSignIn.isOpenFor(it) },
        )
    }

    /**
     * The payment method of the wallet opened next, which lets that one pay until a stop, and only while it is in use.
     * [usdt] follows the build: the user's USDT setting is checked when paying, so a toggle never reopens it.
     */
    @VisibleForTesting
    internal fun paymentMethod(
        usdt: PaykitUsdtRail? = usdtRail.get().takeIf { Env.isUsdtEnabled },
    ): PaykitWalletPaymentMethod {
        val isWalletOpen = openCheck()
        return PaykitWalletPaymentMethod(
            rails = rails.get(),
            usdt = usdt,
            journal = requests.get().journal,
            scope = scope,
            isUsdtEnabled = requests.get().isUsdtEnabled,
            onUsdtReceived = { attemptId, proof, received ->
                attemptId?.let { requests.get().onUsdtReceived(it, received) }
                PubkyPublicKeyFormat.fromBytes(proof.payer)
                    ?.let { usdtContacts.get().set(received.transfer, it, proof.payee) }
            },
            onVerified = { attemptId, payments, usdt -> requests.get().onPaymentVerified(attemptId, payments, usdt) },
            usdtRecordedBefore = legacyBackup::recordedUsdtTransfers,
            isWalletOpen = isWalletOpen,
        )
    }

    /**
     * Answers from now on whether a payment of the wallet that is open now, or opens next, may still go out: until
     * a stop begins, also one that lets the wallet open again, and only while it is in use. One that is no longer in
     * use can stay open for a while, as for the store's last backup.
     */
    fun openCheck(): () -> Boolean {
        val closesBefore = closes.get()
        return { isInUse && closes.get() == closesBefore }
    }

    // The session Ring granted the app of the open wallet, once the identity's own took its place.
    @Volatile
    private var endedRingSession: String? = null

    private fun ringSession(publicKey: String, enrollment: PaykitEnrollmentState?): String? =
        enrollment?.ringSessionOf(publicKey)?.takeIf { it != endedRingSession }

    // An app Ring approved writes with the session Ring granted it, any other with the identity's own.
    private fun homeserverSession(publicKey: String, enrollment: PaykitEnrollmentState?): String? =
        ringSession(publicKey, enrollment) ?: pubkyService.sessionSecret(publicKey)

    // As [homeserverSession], but none as long as the identity's own lacks some of Paykit's folders, as after a sign-in
    // that [checkSession] still has to extend: Paykit never asks again for what the homeserver refuses. What the user
    // didn't approve in Ring stays refused.
    private fun approvedSession(publicKey: String, enrollment: PaykitEnrollmentState?): String? =
        ringSession(publicKey, enrollment) ?: pubkyService.dispatchSessionSecret(publicKey)

    // As [approvedSession], once the restore at launch ended, which the wallet can open before. Waits only while the
    // wallet may be open, as a close waits for its calls.
    @VisibleForTesting
    internal suspend fun restoredSession(publicKey: String, enrollment: PaykitEnrollmentState?): String? {
        approvedSession(publicKey, enrollment)?.let { return it }
        combine(pubkyRepo.get().isRestoringSession, _isInUse) { isRestoring, isUsed -> isRestoring && isUsed }
            .first { !it }
        return approvedSession(publicKey, enrollment)
    }

    private fun host(store: WalletStore, method: PaymentMethod, enrollment: PaykitEnrollmentState?) = WalletHost(
        store,
        PaykitHomeserver(scope, { homeserverSession(it, enrollment) }) { restoredSession(it, enrollment) },
        method,
        PaykitWalletPaymentMethod.declaration,
        PaykitWalletPaymentMethod.endpoints(Env.isUsdtEnabled),
        // On for every open: public endpoints need it, and an empty offer is how sharing stops (host guide,
        // "Withdrawing public endpoints and paying offline").
        WalletConfig(publishesRecord = true),
    )

    // Null when it only dropped an app Ring approved. The next one writes with the identity's own session, which this
    // start didn't ensure.
    private suspend fun open(
        key: IdentityKey,
        dispatchOrigin: String,
        takeOver: SigningTakeOver?,
        isCurrent: () -> Boolean,
    ): NativeWallet? {
        val identity = pubkyService.publicKeyFromSecret(key.secretKeyHex)
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        finishRemovedAside()
        // Ring was asked, as another installation signs. Until it answers nothing takes the place of the app it was
        // asked for, whose keys are in the store.
        val isAskingRing = key.ringPubky == null && ringSignIn.openLink(identity) != null
        if (isAskingRing && installedEnrollment()?.isFor(identity) != true) {
            if (takeOver == null) throw WalletException.NotSigner()
            // The user chose Bitkit instead, whose own app comes next.
            ringSignIn.cancel()
        }
        // Only an identity never enrolled here takes its app from the backup: an enrollment under way goes on, and one
        // for other scopes needs a new approval.
        val isNew = stateStore.load()?.isFor(identity) != true
        val state = resumableEnrollment(stateStore, identity)
        val back = takenBack
        takenBack = null

        val handle = PaykitWalletStoreHandle(store)
        val host = host(handle, paymentMethod(), state)
        val signingWallet = PaykitSigningWallet(host, identity, signInId.value, handle::revoke)
        openSigningWallet = signingWallet
        val restore = PaykitStoreRestore(
            steps = PaykitSdkStoreRestoreSteps(
                host,
                mayRead = { mayReadAt.get().remaining() == Duration.ZERO },
                onFailed = ::noteWait,
                onRestored = storeBackups::onRestored,
                onRead = storeBackups::onRead,
            ),
            stateStore = stateStore,
            deleteStore = ::dropRemoved,
            load = ::loadRestorable,
            signerId = { if (key.ringPubky == null) walletBackup.load().signerId(it) else null },
        )
        val own = state?.takeUnless { it.isRemoved || giveWayToApproved(identity, it) }
        val opened = own?.let { app ->
            val taken = back?.takeIf { app.refusedStore == null }?.let { restore.takeBack(app, it) }
            taken ?: PaykitStoreReplacement(replacementSteps(host), stateStore, restore).open(app, back)
        }
        if (opened == null && own?.appId != null) {
            giveUpApp(key.ringPubky)
            // [host] still answers with the session Ring granted that app, which ended.
            if (own.ringSession != null) return null
        }
        val approved = opened ?: installApproved(identity)
        // Another caller can have ended the approval meanwhile. The key Ring shares enrolls nothing then.
        if (approved == null && key.ringPubky != null && isRemovedByRing(key.ringPubky)) {
            throw WalletException.NotSigner()
        }
        val installed = approved ?: if (isNew) restore.restore(identity) else null
        if (installed != null && restore.isStillInstalled(installed)) {
            if (opened == null) keepUnfinishedOfReplaced()
            bringBackRecords()
            scope.launch { ringSignIn.finish() }
            return installed
        }
        // The app of [state] was dropped, and [host] still answers with the session Ring granted it, which ended.
        if (installed != null && state?.ringSession != null) {
            // As an enrollment does first, so no open takes the identity for new and restores that app from its backup.
            stateStore.saveNew { PaykitEnrollmentState.fresh(identity).signedElsewhere() }
            return null
        }

        val identitySecret = key.secretKeyHex.fromHex()
        try {
            val flow = enrollmentFlow(host, handle, signingWallet)
            return enrolling(
                setAside = { setRemovedAside(identity) },
                mayRepeat = { takeOver?.failure == null },
            ) {
                flow.enroll(
                    identity = identity,
                    identitySecret = identitySecret,
                    dispatchOrigin = dispatchOrigin,
                    giveBackSignerRestore = ::allowSignerRestore,
                    beforeApproval = {
                        takeOver?.once {
                            flow.takeOverSigning(identity, identitySecret, dispatchOrigin, takeOver.mayStart)
                        }
                    },
                ) { mayRestoreSigner(isCurrent) }
            }.also {
                keepUnfinishedOfReplaced()
                bringBackRecords()
            }
        } catch (error: WalletException.NotSigner) {
            if (key.ringPubky == null) {
                endRefused(identity, signingWallet.wipesBefore) { isCurrent() && !isReplaced(key) }
            }
            throw error
        } finally {
            identitySecret.fill(0)
        }
    }

    // Another phone signs for [identity], and its copy of the wallet can be stored later. Without a marker the next
    // start looks for that copy again, and first deletes what this enrollment left in the store. Who signs is kept
    // first, so that the app never ends knowing neither. While that can't be saved the enrollment is refused again.
    private suspend fun endRefused(
        identity: String,
        wipesBefore: Int,
        isCurrent: suspend () -> Boolean,
    ) = withContext(NonCancellable) {
        runSuspendCatching {
            val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
            stateStore.saveSignedElsewhere(identity, wipesBefore, isCurrent)
            stateStore.drop(identity) { state ->
                state.takeIf { !it.isFor(identity) || !it.isFirst }
            }
        }.onFailure { Logger.warn("Failed to end a refused Paykit enrollment: '${describe(it)}'", context = TAG) }
    }

    /**
     * Begins a sign-in through Ring, see [PaykitRingSignIn.begin]. With [isOwn] it is a retry for the signed-in pubky
     * that was made in Bitkit, which begins nothing once that one signed out.
     */
    suspend fun beginRingSignIn(pubky: String, dispatchOrigin: String, isOwn: Boolean = false): String? {
        if (isOwn) return mutex.withLock { beginOwnRingSignIn(pubky, dispatchOrigin) }
        // Also one of another identity, whose files go where this app's store will be. Without one it waits for no
        // start under way.
        if (removedGoingAside() != null) mutex.withLock { finishRemovedAside() }
        return enrolling(setAside = { mutex.withLock { setRemovedAside(pubky) } }) {
            ringSignIn.begin(pubky, dispatchOrigin)
        }
    }

    // Under the lock, as Bitkit also opens the wallet of its own pubky by itself: a start under way would delete the
    // keys Ring is asked for, or enroll meanwhile. The next one finds the request. Asked again once the key was looked
    // at, as a sign-out can end by then, and nothing would cancel a request it hasn't seen.
    private suspend fun beginOwnRingSignIn(pubky: String, dispatchOrigin: String): String? {
        val startedAt = signInId.value
        val isCurrent = { !isTearingDown && !pubkyRepo.get().isSigningOut && signInId.value == startedAt }
        if (!isCurrent() || !isOwn(pubky) || !isCurrent()) return null
        finishRemovedAside()
        return enrolling(setAside = { setRemovedAside(pubky) }) {
            ringSignIn.begin(pubky, dispatchOrigin, isOwn = true)
        }
    }

    /**
     * Runs a step that enrolls the next app, which Paykit does in the store the last one left. Once that was found
     * unreadable twice in a row it goes aside, as in [PaykitStoreReplacement], or no app could ever be enrolled. Unless
     * it [mayRepeat] the step, the next start does all that.
     */
    private suspend fun <T> enrolling(
        setAside: suspend () -> Boolean,
        mayRepeat: () -> Boolean = { true },
        enroll: suspend () -> T,
    ): T = runSuspendCatching { enroll() }.getOrElse { first ->
        if (!PaykitStoreReplacement.isUnreadable(first) || !mayRepeat()) throw first
        // Only what was read of the file may be damaged, not the file.
        store.closeDatabase()
        runSuspendCatching { enroll() }.getOrElse {
            if (!PaykitStoreReplacement.isUnreadable(it) || !setAside()) throw it
            enroll()
        }
    }

    // False when an app of [identity] is still installed in the store, or one went aside since the app started.
    private suspend fun setRemovedAside(identity: String): Boolean {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val state = stateStore.load()?.takeIf { it.isFor(identity) && (it.isRemoved || it.appId == null) }
        if (state == null || !hasReplacedStore.compareAndSet(false, true)) return false
        Logger.error("Replacing the Paykit store a removed app left, which can't be read", context = TAG)
        val name = store.asideName(state.removedAppId ?: state.reference)
        // Named before it moves, so a start cut short goes on with the same one.
        stateStore.change(state) { it.refused(name) }
        finishRemovedAside()
        return true
    }

    // The marker of a removed app, or of the one after it that isn't installed yet, whose store still goes aside.
    private fun removedGoingAside(): PaykitEnrollmentState? =
        KeychainPaykitEnrollmentStateStore(keychain, json).load()
            ?.takeIf { it.refusedStore != null && (it.isRemoved || it.appId == null) }

    // Before anything is enrolled in the next store, which gets Bitkit's own files here. Only then the marker says that
    // the next app has to warn of what the store that went knew.
    private suspend fun finishRemovedAside() {
        val state = removedGoingAside() ?: return
        removeStore(keepsFiles = true) { store.replace(checkNotNull(state.refusedStore)) }
        // Again, as the removal can have come while the files were away.
        state.removedAppId?.let { requests.get().onAppRemoved(it, wallet = null, endsSent = false) }
        KeychainPaykitEnrollmentStateStore(keychain, json).update { saved ->
            val replaced = saved.takeIf { it.reference == state.reference }?.replaced()
            if (replaced?.isRemoved != false) return@update replaced
            PaykitEnrollmentState.fresh(checkNotNull(replaced.identity)).after(replaced).withSessionOf(saved)
        }
    }

    private fun replacementSteps(host: WalletHost) = object : PaykitStoreReplacementSteps<NativeWallet> {
        override suspend fun load(appId: ByteArray) = host.load(appId)

        override fun closeDatabase() = store.closeDatabase()

        override fun mayReplace() = hasReplacedStore.compareAndSet(false, true)

        override fun asideName(appId: String) = store.asideName(appId)

        override suspend fun setAside(name: String) = removeStore(keepsFiles = true) { store.replace(name) }

        override suspend fun backup(identity: ByteArray): PaykitStoreCopy? {
            keychain.requireWalletRestoreComplete()
            return storeBackupStore.loadOrRequireUpdate(identity)
        }

        override fun isOwn(copy: PaykitStoreCopy) = storeBackups.isOwn(copy)

        override suspend fun keepUnfinished() = requests.get().keepUnfinished()
    }

    /**
     * Another app has to take the place of the installed one, whose store can't be opened, nor brought back from a
     * backup. An identity made in Bitkit enrolls it next. For [ringPubky] Pubky Ring has to approve it, as after it
     * removed Bitkit, so this throws [WalletException.NotSigner].
     */
    private suspend fun giveUpApp(ringPubky: String?) {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val state = checkNotNull(stateStore.load())
        Logger.warn("Gave up a Paykit app whose store can't be read and has no usable backup", context = TAG)
        // The identity still lists it, so what it sent can be paid.
        state.appId?.let { requests.get().onAppRemoved(it, wallet = null, endsSent = false) }
        stateStore.update { saved ->
            saved.takeIf { it.reference == state.reference }?.removed()?.replaced()?.withoutRingSession()
        }
        if (ringPubky == null) {
            state.ringSession?.let { ringSignIn.revoke(it) }
            return
        }
        // Not awaited: it waits for this start.
        scope.launch { disconnectRemoved(state, ringPubky) }
        throw WalletException.NotSigner()
    }

    // The new app knows nothing of what the one it took the place of left open. After a failure the next open tries it.
    private suspend fun keepUnfinishedOfReplaced() = withContext(NonCancellable) {
        runSuspendCatching {
            val state = KeychainPaykitEnrollmentStateStore(keychain, json).load()
            if (state?.isReplacement == true) requests.get().keepUnfinished()
        }.onFailure { Logger.warn("Failed to keep the payments of a replaced store", it, context = TAG) }
    }

    // Of the identity whose wallet is about to show, from when another one signed in. After a failure the next open
    // tries it.
    private fun bringBackRecords() {
        runCatching {
            KeychainPaykitEnrollmentStateStore(keychain, json).load()?.let { leftRecords.get().bringBack(it) }
        }.onFailure { Logger.warn("Failed to bring back what an identity left: '${describe(it)}'", context = TAG) }
    }

    /**
     * Ends what the restored app of [state], which was removed, still has open, and deletes its store. The wallet
     * backup keeps its requests as ended. The session Ring granted is good for that app alone, so the next one loses
     * nothing.
     */
    @VisibleForTesting
    internal suspend fun dropRemoved(state: PaykitEnrollmentState) {
        state.appId?.let { requests.get().onAppRemoved(it, wallet = null) }
        keepRecords()
        removeStore { store.delete() }
        state.ringSession?.let { ringSignIn.revoke(it) }
    }

    private fun enrollmentFlow(host: WalletHost, store: WalletStore, wallet: PaykitSigningWallet) =
        PaykitEnrollmentFlow(
            steps = PaykitSdkEnrollmentSteps(WalletEnrollment(store), host),
            stateStore = KeychainPaykitEnrollmentStateStore(keychain, json),
            walletBackup = walletBackup,
            clientId = PubkyService.clientId,
            wipesBefore = { wallet.wipesBefore },
        )

    // Not before the wallet backup is restored, which brings the signer ID and what this device keeps beside the store.
    private suspend fun loadStoreBackup(identity: ByteArray): PaykitStoreCopy? {
        keychain.requireWalletRestoreComplete()
        return storeBackupStore.load(identity)
    }

    // The app that a phone without one goes on with. One whose profile the user deleted on this phone is over for it.
    private suspend fun loadRestorable(identity: ByteArray): PaykitStoreCopy? =
        loadStoreBackup(identity)?.takeUnless(storeBackups::isOfDeletedProfile)

    // The backup of the store doesn't bring back the signer of an identity created in Bitkit. The app works without it,
    // so nothing waits for it, and one that can't be restored now is tried again at a later open. Paykit finishes the
    // call even when nobody waits for it, so it runs to its end as any signer call does, and a close waits for it.
    private suspend fun restoreMissingSigner(wallet: NativeWallet) {
        if (KeychainPaykitEnrollmentStateStore(keychain, json).load()?.missingSignerId == null) return
        val signingWallet = openSigningWallet?.takeIf { nativeWallet === wallet } ?: return
        scope.async { signingWallet.run { restoreSigner(wallet, signingWallet, it) } }.await()
    }

    private suspend fun restoreSigner(wallet: NativeWallet, signingWallet: PaykitSigningWallet, host: WalletHost) {
        withOwnKey(signingWallet.publicKey) { identity, identitySecret ->
            notingSigner(signingWallet) {
                val dispatchOrigin = Env.paykitDispatchOrigin ?: throw PaykitWalletClosedError()
                val signsHere = enrollmentFlow(host, store, signingWallet)
                    .restoreMissingSigner(identity, identitySecret, dispatchOrigin, ::allowSignerRestore) {
                        mayRestoreSigner { nativeWallet === wallet }
                    }
                if (!signsHere) noteSignedElsewhere(identity, signingWallet)
            }
        }
    }

    // Runs [block] with the identity [publicKey] and its key, which is cleared afterwards. Null, without running it,
    // unless Bitkit itself holds that key.
    private suspend fun withOwnKey(publicKey: String, block: suspend (String, ByteArray) -> Unit): Unit? {
        val key = identityKey()?.takeIf { it.ringPubky == null } ?: return null
        val identity = pubkyService.publicKeyFromSecret(key.secretKeyHex)
        if (!PubkyPublicKeyFormat.matches(identity, publicKey)) return null
        val identitySecret = key.secretKeyHex.fromHex()
        return try {
            block(identity, identitySecret)
        } finally {
            identitySecret.fill(0)
        }
    }

    private suspend fun runFeed(wallet: NativeWallet) = coroutineScope {
        runSuspendCatching { backedUpRecords.get().restore(wallet) }
            .onFailure { Logger.warn("Failed to restore the backed up records: '${describe(it)}'", context = TAG) }
        endRequestsOfRemovedApp(wallet)
        allowances.get().refresh()
        allowances.get().refreshLedgerAlarm(wallet)
        val passes = PaykitSendPasses().also { sendPasses = it }
        val parts = FeedParts(timeSource)
        val reads = MutableStateFlow<FeedRead?>(null)
        val wholeReads = MutableStateFlow(0L)
        val beside = launch {
            launch {
                passes.run(before = { letListsBeRead(wallet) }) {
                    besideFeed(wallet, "send what waits for contacts") { flush(wallet) }
                }
            }
            // A request's proof can have been read before its payment was recorded or confirmed, and the next read can
            // be a while off. Payments that come during a read share the next one.
            launch {
                besideFeed(wallet, "follow received payments") {
                    lightningRepo.get().nodeEvents
                        .filter { it is Event.PaymentReceived || it is Event.OnchainTransactionConfirmed }
                        .collect { feedReads.trySend(Unit) }
                }
            }
            awaitSignIn()
            launch {
                runSuspendCatching { restoreMissingSigner(wallet) }
                    .onFailure { Logger.warn("Failed to restore the Paykit signer: '${describe(it)}'", context = TAG) }
            }
            launch {
                besideFeed(wallet, "look up open payments") {
                    requests.get().showOpenPayments()
                    paymentMethod().followOpenAttempts(requests.get().openPayments())
                }
            }
            launch { contactLists.get().follow(wallet) }
            launch { locksReaders.get().run(wallet) }
            launch { besideFeed(wallet, "follow the push token") { pushRegistration.get().follow(wallet) } }
            launch { noteFirstRead(wallet, reads.filterNotNull().filter { it.hasAllOwn }) }
            // As the wallet opened they couldn't be read when its server was away, and nothing else reads them again.
            launch {
                reads.filterNotNull().filter { it.isAtEnd }.collect {
                    besideFeed(wallet, "load the contacts") { pubkyRepo.get().loadContactsIfUnread() }
                }
            }
            // They go by the last read when several came meanwhile.
            launch {
                reads.filterNotNull().collect { besideFeed(wallet, "follow a feed read") { followRead(wallet, it) } }
            }
            launch {
                reads.filterNotNull().collect {
                    besideFeed(wallet, "schedule subscription reminders") { scheduleReminders(it) }
                }
            }
            launch {
                reads.filterNotNull().collect {
                    besideFeed(wallet, "reconcile the records since the loss") { reconcileSinceLoss(wallet, it) }
                }
            }
            launch {
                // Paykit repeats no payment before it read the whole feed.
                reads.first { it?.isAtEnd == true }
                besideFeed(wallet, "resume payments") { followPayments(wallet, wholeReads) }
            }
            // A Ring sign-in shares nothing before it knows whether its pubky has a profile.
            pubkyRepo.get().awaitRingAdoption()
            launch { reconcileEnrolled(wallet, reads.filterNotNull().filter { it.isAtEnd }) }
            launch {
                // Once before any read too, as the homeserver can answer while Paykit's server doesn't. And once more
                // when the session got Paykit's folders only after the wallet opened.
                merge(uncheckedOpen.map { null }, reads.filterNotNull().filter { it.isAtEnd }).conflate().collect {
                    besideFeed(wallet, "update the records of old payments") { updateHistory(wallet, after = it) }
                }
            }
            launch {
                besideFeed(wallet, "follow whether public endpoints are shared") {
                    publicEndpoints.get().followSharing(wallet)
                }
            }
            // An offer made without the node lacks what only the node knows, and the next read can be a while off.
            launch {
                nodeReceives().filter { parts.isHandedOver(reads.value) }.collect {
                    besideFeed(wallet, "publish endpoints for the node") {
                        requests.get().awaitAutomaticPayment()
                        publicEndpoints.get().syncIfOwed(wallet)
                    }
                }
            }
            launch { reads.filterNotNull().collect { besideFeed(wallet, "publish endpoints") { publish(wallet, it) } } }
        }
        // The wallet takes one call at a time, and the first read of the feed can take long. Back in the app the lists
        // show what they had. At launch the contacts are read with the sign-in, which is on its way when there is a
        // connection.
        withTimeoutOrNull(LISTS_FIRST) {
            if (!requests.get().hasReadLists) readLists(wallet)
            if (pubkyRepo.get().publicKey.value == null) unreadOpen.first { it == 0L }
        }
        val signIn = launch { noteUnreachedSession() }
        isFeedRead.update { true }
        try {
            readFeed(wallet, passes, parts) {
                handedRead = it.number
                // Before what follows the read, which else takes it for the next one.
                it.wholeRead?.let { number -> wholeReads.value = number }
                if (it.hasAllOwn) wholeOwnRead = it.number
                reads.value = it
                endRead()
            }
        } finally {
            isReading = false
            wholeOwnRead = 0L
            isFeedRead.update { false }
        }
        signIn.cancel()
        beside.cancel()
    }

    // Emits as the node starts to run, and as a channel gets ready to receive, but not for what is so already.
    private fun nodeReceives(): Flow<Unit> {
        val isRunning = lightningRepo.get().lightningState.map { it.nodeLifecycleState.isRunning() }
        val canReceive = lightningRepo.get().lightningState.map { state ->
            state.nodeLifecycleState.isRunning() && state.channels.any { it.isUsable }
        }
        return merge(isRunning.distinctUntilChanged().drop(1), canReceive.distinctUntilChanged().drop(1))
            .filter { it }
            .map {}
    }

    // A wallet that opened at launch shows what it has and reads its feed meanwhile. All that acts for the identity
    // follows its sign-in.
    private suspend fun awaitSignIn() {
        pubkyRepo.get().publicKey.first { it != null }
    }

    // The wallet takes one call at a time, so the lists that show what the feed or the user just changed would wait
    // for a long one that came first, and so would a payment an Allowance is about to make. Nothing keeps that waiting
    // for good, though.
    private suspend fun letListsBeRead(wallet: NativeWallet) {
        letFollowedBeListed(wallet)
        if (!requests.get().isAutomaticPaymentFirst) return
        requests.get().awaitAutomaticPayment()
        // Those waited for it too.
        letFollowedBeListed(wallet)
    }

    private suspend fun letFollowedBeListed(wallet: NativeWallet) = withTimeoutOrNull(LISTS_FIRST) {
        val handed = handedRead
        // A read is followed only once there is a sign-in.
        if (pubkyRepo.get().publicKey.value != null) followedRead.first { it >= handed }
        readLists(wallet)
    }

    private suspend fun readLists(wallet: NativeWallet) = runSuspendCatching { requests.get().readLists(wallet) }
        .onFailure { Logger.debug("Read no Paykit lists first: '${describe(it)}'", context = TAG) }

    /**
     * Has a new app learn once what the identity's earlier ones paid, which can take long: after one of [reads], and
     * while nobody waits for the wallet. One that fails follows the next of them, also at a later open.
     */
    private suspend fun reconcileEnrolled(wallet: NativeWallet, reads: Flow<FeedRead>) {
        var isOwed = true
        reads.takeWhile { isOwed }.collect { read ->
            besideFeed(wallet, "reconcile a new Paykit app") {
                isOwed = unreconciledEnrollment(wallet) != null
                if (!isOwed) return@besideFeed
                awaitIdle(wallet, read)
                reconciling.withLock { if (unreconciledEnrollment(wallet) != null) reconcile(wallet, read) }
            }
        }
    }

    // Until nobody waits for the wallet any more, neither the lists after [read], if there was one, nor a payment.
    private suspend fun awaitIdle(wallet: NativeWallet, read: FeedRead?) {
        read?.let { followedRead.first { followed -> followed >= it.number } }
        letListsBeRead(wallet)
        storeBackups.awaitPayScreenClosed()
        requests.get().paymentNews.first { !it.isPaying }
    }

    /**
     * Keeps what the wallet knows of the records of old payments at the user's homeserver current: once the wallet
     * opened, and [after] a read that left nothing to read. Paykit does it in small parts, and goes on from there the
     * next time when this is cut short. After a restore it loads those payments, which the lists show as they come.
     */
    private suspend fun updateHistory(wallet: NativeWallet, after: FeedRead?) {
        awaitIdle(wallet, after)
        var left = requests.get().missingPayments(wallet)
        var hasLoaded = false
        var hasMoved = false
        try {
            while (wallet.updateHistory()) {
                hasMoved = true
                if (left > 0) {
                    // More can be missing than before, as a step may first find out which ones there are.
                    val before = left
                    left = requests.get().showLoaded(wallet, before)
                    hasLoaded = hasLoaded || left < before
                }
                awaitIdle(wallet, after)
            }
        } finally {
            if (hasMoved) storeBackups.onHistoryMoved()
            requests.get().onHistoryUpdated(wallet, isStalled = left > 0 && !hasLoaded)
        }
    }

    /**
     * Notes a new app's first whole read after one of [reads], once its wallet knows whom the user blocked. A read gets
     * to its end without that list too, which the wallet then has as empty, so this asks the server for it. Only what
     * waits for the note waits for the answer. One that fails follows the next of them, also at a later open.
     */
    private suspend fun noteFirstRead(wallet: NativeWallet, reads: Flow<FeedRead>) {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        var isOwed = true
        reads.takeWhile { isOwed }.collect { read ->
            besideFeed(wallet, "note the first read of a new Paykit app") {
                val wipesBefore = stateStore.wipes
                val unread = stateStore.load()
                    ?.takeIf { it.isEnrolledUnread && it.appId == wallet.appId().toHex() }
                isOwed = unread != null
                if (unread == null) return@besideFeed
                letListsBeRead(wallet)
                awaitMayRead()
                runSuspendCatching { allowList(wallet) }.onFailure(::noteUnreachedRead).getOrThrow()
                // Anew, as the app can be removed or reconciled meanwhile.
                stateStore.update(wipesBefore) { state -> state.takeIf { it.appId == unread.appId }?.read() }
                _isFirstReadUnreached.update { false }
                requests.get().notifyChanged()
            }
            notedRead.value = read.number
        }
    }

    // [error] ended a read, or the look at whom the user blocked after it.
    private fun noteUnreachedRead(error: Throwable) {
        noteWait(error)
        if (couldNotReach(error)) noteFirstReadUnreached()
    }

    // A failed read says it as it ends and once a loss was looked for, and the wait counts from the first time.
    private fun noteWait(error: Throwable) {
        val wait = error.takeIf { it !== lastRefusal }?.retryAfter() ?: return
        lastRefusal = error
        noteReadWait(wait)
    }

    // The feed and the look at whom the user blocked can be refused at the same time, and the longer wait counts.
    @VisibleForTesting
    internal fun noteReadWait(wait: Duration) {
        mayReadAt.updateAndGet { if (wait > it.remaining()) timeSource.markNow() + wait else it }
    }

    // Also for a wait that a server asks for meanwhile.
    private suspend fun awaitMayRead() {
        do {
            val remaining = mayReadAt.get().remaining()
            delay(remaining)
        } while (remaining > Duration.ZERO)
    }

    // Whom the user blocked is asked only once there is a sign-in, see [noteFirstRead].
    private suspend fun noteUnreachedSession() {
        combine(pubkyRepo.get().awaitsSession, pubkyRepo.get().isRestoringSession) { isAwaited, isRestoring ->
            isAwaited && !isRestoring
        }.first { it }
        noteFirstReadUnreached()
    }

    private fun noteFirstReadUnreached() {
        if (runCatching { lacksFirstRead() }.getOrDefault(false)) _isFirstReadUnreached.update { true }
    }

    private fun endRead() {
        isReading = false
        readsEnded.update { it + 1 }
    }

    /**
     * Reads the feed again, now or as soon as a server that asked to wait allows it, unless a read is under way.
     * Returns once a read ended, also one that came before that by itself, and at once while nothing reads the feed. A
     * new app's first whole read ends once whom the user blocked is known too, or can't be, as without a sign-in.
     */
    suspend fun readAgain() {
        val before = readsEnded.value
        if (!isReading) feedReads.trySend(Unit)
        val signedIn = pubkyRepo.get().publicKey
        combine(isFeedRead, readsEnded, notedRead, isFirstReadUnreached, signedIn) { isRead, ended, noted, lacks, key ->
            // [noteFirstRead] can miss that read when another one follows at once.
            val isNoted = !lacks || key == null || noted >= wholeOwnRead || ended > before + 1
            !isRead || ended > before && isNoted
        }.first { it }
    }

    private suspend fun unreconciledEnrollment(wallet: NativeWallet): PaykitEnrollmentState? =
        KeychainPaykitEnrollmentStateStore(keychain, json).load()
            ?.takeIf { it.isUnreconciled && it.appId == wallet.appId().toHex() }

    // A new app and an account that started again each need one reconciliation, and the same one serves both.
    private val reconciling = Mutex()

    private suspend fun reconcile(wallet: NativeWallet, read: FeedRead) {
        val current = reconciled?.takeIf { it.wallet === wallet && it.generation == read.generation }
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val wipesBefore = stateStore.wipes
        try {
            val reconciliation = settling { wallet.reconcile() }
            requests.get().onReconciled()
            requests.get().handleOutcomes(reconciliation.resolved, wallet)
            unreconciledEnrollment(wallet)?.let { unreconciled ->
                stateStore.update(wipesBefore) { state ->
                    state.takeIf { it.appId == unreconciled.appId }?.reconciled()
                }
            }
            // The account can have started again meanwhile, which takes another one.
            if (current != null && reconciled === current) {
                // At once, as it can also start again while that is kept, for the generation it names alone.
                reconciled = Reconciled(wallet, read.generation, isSinceLoss = true)
                accountLoss.onReconciled(wallet, read.generation)
            }
            // What follows the next read asks about the credits that waited for this, so it doesn't wait for news.
            feedReads.trySend(Unit)
        } finally {
            onStoreChanged()
            requests.get().notifyChanged()
        }
    }

    // The app removed before this one closed for good with its removal, also when its requests couldn't be ended then.
    // This one can be found removed just as it opens, and what it sent may still be paid then. So may what an app sent
    // whose sign-in Ring ended, and what names no app can be this one's by now.
    private fun endRequestsOfRemovedApp(wallet: NativeWallet) {
        val state = runCatching {
            KeychainPaykitEnrollmentStateStore(keychain, json).load()?.takeUnless { it.isRemoved }
        }
            .onFailure { Logger.warn("Failed to read which Paykit app was removed", it, context = TAG) }
            .getOrNull()
        state?.removedAppId?.let {
            requests.get().onAppRemoved(it, wallet, endsSent = !state.isRemovalUnconfirmed, endsUnknown = false)
        }
    }

    // It can read the feed and the identity's lists too, and settles what was kept to be sent, also when it fails. The
    // next read of the feed tells only of some of that. What it delivered is looked up before the lists are told, and
    // also while it goes on, as it ends with the last message, which can be for a contact who can't be reached.
    private suspend fun flush(wallet: NativeWallet) = try {
        try {
            coroutineScope {
                val following = launch { followSent(wallet) }
                wallet.flush()
                following.cancel()
            }
        } finally {
            requests.get().followDeliveries(wallet)
        }
    } finally {
        requests.get().notifyChanged()
    }

    private suspend fun followSent(wallet: NativeWallet) {
        while (true) {
            delay(SENT_PAUSE)
            if (requests.get().followDeliveries(wallet)) requests.get().notifyChanged()
        }
    }

    // Neither what a read brought nor the next read waits for this. One that fails follows the next read or pass.
    private suspend fun besideFeed(wallet: NativeWallet, name: String, block: suspend () -> Unit) {
        runSuspendCatching { block() }.onFailure {
            // Closing the wallet ends it, and what wasn't sent yet stays queued for the next open.
            if (it is WalletException.Closed) return
            Logger.warn("Failed to $name: '${describe(it)}'", context = TAG)
            if (isPaused(it)) onPaused(wallet)
            // The feed finds the removal too, and ends with it.
            if (isRemoved(it)) feedReads.trySend(Unit)
        }
    }

    /**
     * Returns once the proof of a USDT payment just made went out, for an app that left the screen before the network
     * confirmed it. At once without such a payment, and when the wallet closes, stands still or its sign-in ends. It
     * only waits: the lookups and resumes beside the feed settle the payment.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun finishRecentPayments() = withContext(ioDispatcher) {
        val open = openToken.value to signInId.value
        val wallet = payingWallet ?: return@withContext
        combine(openToken, signInId, isPaused) { token, signIn, isPaused -> token to signIn == open && !isPaused }
            .distinctUntilChanged()
            .mapLatest { isOpen -> if (isOpen) sendRecentProofs(wallet) }
            .first()
    }

    private suspend fun sendRecentProofs(wallet: NativeWallet) =
        besideFeed(wallet, "send the proof of a payment just made") {
            if (!requests.get().hasRecentUsdt()) return@besideFeed
            sendQueued()
            requests.get().awaitRecentUsdt(wallet)
            // It also waits for what a pass is sending.
            flush(wallet)
        }

    // While the node is off the payment method can tell nothing, so the resumes start anew each time it runs. Only a
    // payment Paykit still has open doesn't wait for that: it can finish some without the method, and until then it
    // refuses to pay or decline their requests.
    private suspend fun followPayments(wallet: NativeWallet, wholeReads: StateFlow<Long>) {
        val key = signInId.value to wallet.appId().toHex()
        if (!isNodeRunning() && readPayments(wallet).orEmpty().any { it.isOpen }) resumePayments(wallet)
        lightningRepo.get().lightningState
            .map { it.nodeLifecycleState.isRunning() }
            .distinctUntilChanged()
            .collectLatest { isRunning ->
                if (isRunning) {
                    resumes.run(key, { readPayments(wallet) }, wholeReads) {
                        // The payment method tells nothing once the node stopped under it.
                        resumePayments(wallet, it).takeIf { isNodeRunning() }
                    }
                } else {
                    resumePaid(wallet)
                }
            }
    }

    // One learnt as paid while the node is off, as over Spark, doesn't wait for it: Paykit is asked once for each, or
    // with the next news again when that failed or left it uncertain. Not while another one is open, as the payment
    // method can tell nothing of that.
    private suspend fun resumePaid(wallet: NativeWallet) {
        var asked = emptySet<String>()
        var uncertain = emptySet<String>()
        requests.get().paymentNews.collect { news ->
            val paid = news.lateResults.filterValues { it == PaykitMethodAttempt.State.PAID }.keys
            if (asked.containsAll(paid)) return@collect
            val behind = readPayments(wallet).orEmpty()
                .filter { it.isOpen || it.attemptId in paid && it.isBehind(PaykitMethodAttempt.State.PAID) }
                .map { it.attemptId }
            if (asked.containsAll(behind) || !paid.containsAll(behind)) return@collect
            uncertain = resumePayments(wallet, uncertain)?.attemptIds ?: return@collect
            asked = asked + (behind - uncertain)
        }
    }

    private suspend fun readPayments(wallet: NativeWallet): List<PaymentEntry>? =
        runSuspendCatching { requests.get().payments(wallet) }.onFailure {
            if (it is WalletException.Closed) throw it
            Logger.warn("Failed to read the Paykit payments: '${describe(it)}'", context = TAG)
        }.getOrNull()

    private suspend fun readFeed(
        wallet: NativeWallet,
        passes: PaykitSendPasses,
        parts: FeedParts,
        wasRead: suspend (FeedRead) -> Unit,
    ) {
        while (currentCoroutineContext().isActive) {
            // Whoever asks for a read meanwhile. This one is for all who asked before it.
            awaitMayRead()
            feedReads.tryReceive()
            isReading = true
            runSuspendCatching { readFeedOnce(wallet, passes, parts, wasRead) }
                .onSuccess { shouldWait -> if (shouldWait) awaitRetry() }
                .onFailure {
                    // The last pass may have failed too.
                    passes.askAfterRead()
                    // A wallet shut down under the read has no feed left to read.
                    if (it is WalletException.Closed) return
                    Logger.warn("Failed to read Paykit feed: '${describe(it)}'", context = TAG)
                    if (isPaused(it)) onPaused(wallet)
                    if (isRemoved(it) && endRemoved(wallet)) return
                    noteUnreachedRead(it)
                    val last = parts.last
                    // A wallet that stands still has its lists read again, and the other phone follows the parts.
                    if (last != null && !isPaused.value) {
                        // One of them can have brought the key that a payment record waited for.
                        val isCurrent = accountLoss.version == last.lossVersion && !isRemoved(it)
                        val isClosed = runSuspendCatching {
                            if (isCurrent) finishReconciliation(wallet, last.generation)
                        }.isFailure
                        if (isClosed) return
                        requests.get().showRead(wallet, hasEvents = parts.show())
                        wasRead(last)
                        parts.end()
                        // After those, as a pass first lets what the last read brought be shown.
                        passes.ask()
                    } else {
                        endRead()
                    }
                    awaitRetry()
                }
        }
    }

    // A loss that an earlier read found shows as [wallet] opens, before the feed is read. That there is none any more,
    // as once Pubky Ring started the account again, only a read says.
    private suspend fun noteLoss(wallet: NativeWallet) {
        val version = accountLoss.version
        runSuspendCatching { wallet.accountLoss()?.let { lossState(it) } }
            .onSuccess { if (it != null) accountLoss.found(it, version) }
            .onFailure {
                Logger.warn("Failed to read whether the Paykit account was lost: '${describe(it)}'", context = TAG)
            }
    }

    // Notes whether a read of the feed that stopped, or failed with [error], did so as the server lost the account. The
    // wallet tells that from what it keeps, without asking anybody.
    private suspend fun lookForLoss(wallet: NativeWallet, version: Int, error: Throwable? = null) {
        if (wallet === endingWallet) return
        val loss = runSuspendCatching { wallet.accountLoss() }.getOrElse {
            Logger.warn("Failed to read whether the Paykit account is lost: '${describe(it)}'", context = TAG)
            return
        }
        // Any other failure, as without a connection, tells nothing of the account.
        if (loss == null && error != null && !isAccountUnknown(error)) return
        noteFound(if (loss == null && error == null) State.None else lossState(loss), version)
    }

    // What the user may pay from before a loss goes by this too, and a read that failed tells the lists nothing.
    private fun noteFound(state: State, version: Int) {
        if (accountLoss.found(state, version)) requests.get().notifyChanged()
    }

    private suspend fun lossState(loss: AccountLoss?): State =
        if (ringManagedPubky() == null) State.Lost(loss) else State.InRing(loss)

    // The sign-in of a wallet that opened without a connection shows that there is one again.
    private suspend fun awaitRetry() {
        val isSignedIn = pubkyRepo.get().publicKey.value != null
        withTimeoutOrNull(RETRY_DELAY) {
            unlessRead { if (isSignedIn) awaitCancellation() else awaitSignIn() }
        }
    }

    /** Waits for [wait], or null once the feed has to be read before that. */
    private suspend fun <T> unlessRead(wait: suspend () -> T): T? = coroutineScope {
        val waiting = async { wait() }
        select<T?> {
            waiting.onAwait { it }
            feedReads.onReceive { null }
        }.also { waiting.cancel() }
    }

    /**
     * Ends the reads of a [wallet] whose app was removed, and closes it. Where Pubky Ring did that, it is kept, the
     * session Ring granted the app ends and the identity is disconnected. An identity made in Bitkit signs for its apps
     * itself, so the next open enrolls a new one, beside what the removed one left. An app restored from a backup may
     * have been removed, or have left, long before: the next open drops it and enrolls. The removed app's open requests
     * end, as nobody can pay them any more. False when a removal can't be kept now.
     */
    private suspend fun endRemoved(wallet: NativeWallet): Boolean = runSuspendCatching {
        val stateStore = KeychainPaykitEnrollmentStateStore(keychain, json)
        val appId = wallet.appId().toHex()
        val state = stateStore.load()?.takeIf { it.appId == appId } ?: return@runSuspendCatching false
        requests.get().onAppRemoved(appId, wallet)
        // First, as an approval still kept for this app would count as a new one.
        ringSignIn.cancelApp(appId)
        val pubky = ringPubky()?.takeIf { state.isFor(it) }
        if (state.isRestoredUnread || pubky == null) {
            if (!state.isRestoredUnread) stateStore.keepRemoved(state)
            requests.get().forgetActions()
            Logger.warn("Closed a Paykit wallet to enroll anew, as its app was removed", context = TAG)
            // Not awaited: the shutdown waits for the feed, which ends with this.
            scope.launch {
                stop { shutdownLocked(opensAgain = true) }
                // Of an app Ring approved for one made in Bitkit. A restored one's goes as the next open drops it.
                state.ringSession?.takeUnless { state.isRestoredUnread }?.let { ringSignIn.revoke(it) }
                startIfInUse()
            }
            return@runSuspendCatching true
        }
        stateStore.keepRemoved(state)
        requests.get().forgetActions()
        Logger.warn("Closed the Paykit wallet, as Pubky Ring removed Bitkit", context = TAG)
        scope.launch {
            shutdownRemoved(state)
            disconnectRemoved(state, pubky)
        }
        true
    }.onFailure {
        Logger.warn("Failed to keep that Bitkit was removed: '${describe(it)}'", context = TAG)
    }.getOrDefault(false)

    private suspend fun PaykitEnrollmentStateStore.keepRemoved(state: PaykitEnrollmentState) = update { saved ->
        saved.takeIf { it.reference == state.reference }?.removed()?.withoutRingSession()
    }

    // Nobody waits for this, so Ring can have approved Bitkit again before it gets the lock. The wallet of the next app
    // stays open. It overtakes no start, as [stop] does: that opens the next app or finds the removal, and a wallet it
    // opened before closes here. [onClosed] runs under the lock too, before the next app opens.
    private suspend fun shutdownRemoved(removed: PaykitEnrollmentState, onClosed: () -> Unit = {}) {
        // First: once it moved on, that wallet closes already, and the one open by then can be the next app's.
        val closesBefore = closes.get()
        val wallet = nativeWallet
        if (!isStillRemoved(removed)) return
        // The removed app's own then, which pays nothing any more.
        if (wallet != null) closes.compareAndSet(closesBefore, closesBefore + 1)
        mutex.withLock {
            if (!isStillRemoved(removed)) return@withLock
            // Also for a wallet that a start opened meanwhile.
            closes.incrementAndGet()
            shutdownLocked(opensAgain = true)
            onClosed()
        }
    }

    // An app Ring approved since has its own marker once it is installed.
    private fun isStillRemoved(state: PaykitEnrollmentState): Boolean =
        KeychainPaykitEnrollmentStateStore(keychain, json).load()
            ?.let { it.isRemoved && it.reference == state.reference } == true

    private suspend fun disconnectRemoved(state: PaykitEnrollmentState, pubky: String) {
        state.ringSession?.let { ringSignIn.revoke(it) }
        pubkyRepo.get().disconnectRemovedIdentity(pubky)
            .onFailure { Logger.warn("Failed to disconnect an identity Ring removed", it, context = TAG) }
        // The start for a newer approval can have found the wallet still open.
        if (ringSignIn.isApprovedFor(pubky)) startIfInUse()
    }

    /**
     * Runs a [call] that settles payments. It can change what is listed, also when it fails or tells nothing, unless it
     * answers that it had nothing to do, see [hadNothing].
     */
    private suspend fun <T> settling(hadNothing: (T) -> Boolean = { false }, call: suspend () -> T): T {
        var mayHaveChanged = true
        return try {
            call().also { mayHaveChanged = !hadNothing(it) }
        } finally {
            if (mayHaveChanged) requests.get().expireReads()
        }
    }

    private suspend fun resumePayments(
        wallet: NativeWallet,
        known: Set<String> = emptySet(),
    ): PaykitUncertainPayments? {
        letListsBeRead(wallet)
        return lookUpPayments(wallet, known)
    }

    /**
     * Lets Paykit ask how its open payments ended and handles what it learned. Returns the payments it couldn't tell
     * of, now or before, as it says so only until that is acknowledged. While those from before can't be read they are
     * the [known] ones. Null when it couldn't ask, or named none and what it learned wasn't handled.
     */
    internal suspend fun lookUpPayments(
        wallet: NativeWallet,
        known: Set<String> = emptySet(),
    ): PaykitUncertainPayments? {
        // Kept before the outcomes are handled, as that can fail, and a read can end meanwhile.
        var resumed: PaykitUncertainPayments? = null
        val isHandled = runSuspendCatching {
            try {
                var answeredReads = 0L
                // At once, as the next read can be answered right after it.
                val outcomes = settling { wallet.resumePayments().also { answeredReads = wholeReadsAnswered.get() } }
                Logger.info("Resumed Paykit payments with '${outcomes.size}' outcomes", context = TAG)
                val uncertain = outcomes.filterIsInstance<PaymentOutcome.Uncertain>().map { it.attemptId }.toSet()
                resumed = PaykitUncertainPayments(uncertain, answeredReads)
                requests.get().handleOutcomes(outcomes, wallet)
            } finally {
                // It can leave messages to send, also when it fails. They wait for the outcomes, as the wallet takes
                // one call at a time.
                sendQueued()
            }
        }.onFailure {
            // A wallet shut down under the resume has no feed left to read.
            if (it is WalletException.Closed) throw it
            Logger.warn("Failed to resume Paykit payments: '${describe(it)}'", context = TAG)
        }.isSuccess
        return resumed
            ?.takeIf { isHandled || it.attemptIds.isNotEmpty() }
            ?.let { it.copy(attemptIds = it.attemptIds + (requests.get().uncertainPayments() ?: known)) }
    }

    /**
     * After a restore Paykit refuses every payment until this answers that it is done, which can take several reads.
     * Where nothing was restored it is done at once. An account that started again needs it anew, at its new
     * [generation]. Paykit is asked each time the feed was read, also once it was done: a payment record whose key
     * comes later is reconciled only then. An answer without anything in it changes nothing any more. Null while the
     * account is lost, and when it failed.
     */
    private suspend fun finishReconciliation(wallet: NativeWallet, generation: ULong): ReconciliationFinish? {
        if (accountLoss.state.value != State.None) return null
        val wasReconciled = isReconciled(wallet)
        return runSuspendCatching {
            val finish = settling({ wasReconciled && it.hadNothing }) { wallet.finishReconciliation() }
            if (wasReconciled && finish.hadNothing) return@runSuspendCatching finish
            when (finish) {
                is ReconciliationFinish.Done -> {
                    requests.get().onReconciled()
                    finish.report?.let {
                        requests.get().handleOutcomes(it.resolved, wallet)
                        // It changed the store also when it resolved nothing.
                        storeBackups.onChanged()
                        // Paykit reports one only once it listed the records.
                        accountLoss.onReconciled(wallet, generation)
                    }
                    val isSinceLoss = finish.report != null || accountLoss.isReconciled(wallet, generation)
                    reconciled = Reconciled(wallet, generation, isSinceLoss)
                    // The user may pay the requests from before the loss from now on.
                    if (isSinceLoss && generation > FIRST_GENERATION) requests.get().notifyChanged()
                }

                is ReconciliationFinish.Later -> Unit
            }
            finish
        }.onFailure {
            // A wallet shut down under it has no feed left to read.
            if (it is WalletException.Closed) throw it
            Logger.warn("Failed to finish the Paykit reconciliation: '${describe(it)}'", context = TAG)
        }.getOrNull()
    }

    /**
     * Whether [wallet] has accounted for the payments from before it opened, or from before its account started again,
     * as its last feed read found. It hasn't while the account is lost.
     */
    fun isReconciled(wallet: NativeWallet): Boolean =
        reconciled?.wallet === wallet && accountLoss.state.value == State.None

    /**
     * Whether [wallet] also reconciled all records of its account since the server lost it. Before that another app of
     * the user may have paid a request from before the loss, or tried to, and only a record still to come says so.
     */
    fun isReconciledSinceLoss(wallet: NativeWallet): Boolean = isReconciled(wallet) && reconciled?.isSinceLoss == true

    /**
     * Paykit finishes nothing for a wallet that joined the account after the loss, so [isReconciledSinceLoss] needs a
     * reconciliation of its own there, once [read] shows that all records are here. It asks the server for every
     * payment there was, so it is made once for each time the account started again.
     */
    private suspend fun reconcileSinceLoss(wallet: NativeWallet, read: FeedRead) = reconciling.withLock {
        val isOwed = reconciled?.let { it.generation == read.generation && !it.isSinceLoss } == true
        if (!isOwed || read.generation == FIRST_GENERATION || !isReconciled(wallet) || !read.isAtEnd) return@withLock
        reconcile(wallet, read)
    }

    /** A read of the feed, for what follows it. [number] counts the reads in the order they began. */
    internal class FeedRead(
        val number: Long,
        /** The number of the first part of the feed that this read ended, its own where the feed came in one. */
        val firstPart: Long,
        val end: PaykitFeedReadEnd,
        /** After an enrollment the records are listed over several reads. */
        val isListed: Boolean,
        /** Nothing more can be read now, also when the feed stopped at an event. */
        val isRead: Boolean,
        val isAtEnd: Boolean,
        /** See [PaykitFeedReadEnd.hasAllOwn]. */
        val hasAllOwn: Boolean,
        /** Its number among those with no message left waiting, null for another one. */
        val wholeRead: Long?,
        /** The account's, which rises when it starts again. */
        val generation: ULong,
        /** The contacts noted as gone as it began, see [PaykitWalletAllowances.onReading]. */
        val gone: PaykitGoneContacts,
        /** The version of the account's loss as it began, see [PaykitAccountLoss.version]. */
        val lossVersion: Int,
    )

    /**
     * The parts of the feed read since it was last shown and followed: the read that ends them, or fails, does that for
     * all of them.
     */
    internal class FeedParts(private val timeSource: TimeSource) {
        private var firstPart: Long? = null
        private var hasEvents = false
        private var unshownSince: TimeMark? = null

        /** Null while no part waits to be shown and followed. */
        @Volatile
        var last: FeedRead? = null
            private set

        /** Whether [read] is the last one of its feed, and no part of a later one was read since. */
        fun isHandedOver(read: FeedRead?): Boolean = read?.isRead == true && read.number > (last?.number ?: 0)

        fun firstPartOr(number: Long): Long = firstPart ?: number

        fun add(part: FeedRead, bringsEvents: Boolean) {
            firstPart = part.firstPart
            hasEvents = hasEvents || bringsEvents
            unshownSince = unshownSince ?: timeSource.markNow()
            last = part
        }

        fun isUnshownForLong(): Boolean = (unshownSince?.elapsedNow() ?: Duration.ZERO) >= PARTS_UNSHOWN

        /** The screens hear of the parts now. Returns whether one brought events since they last did. */
        fun show(): Boolean {
            unshownSince = null
            return hasEvents.also { hasEvents = false }
        }

        /** The read that ended the parts was handed over, so the next one begins anew. */
        fun end() {
            firstPart = null
            last = null
        }
    }

    /**
     * Reads the feed and shows what that brought, then waits for more. What can wait for the network goes by [wasRead].
     * A read that left more to read at once is one of the [parts], and what they brought is shown and followed once the
     * last one is there. True when the next read has to wait.
     */
    internal suspend fun readFeedOnce(
        wallet: NativeWallet,
        passes: PaykitSendPasses,
        parts: FeedParts = FeedParts(timeSource),
        wasRead: suspend (FeedRead) -> Unit,
    ): Boolean {
        val number = readsBegun.incrementAndGet()
        val lossVersion = accountLoss.version
        val removals = contactLists.get().onReading()
        val gone = allowances.get().onReading()
        // Counted at the wallet's answer, as it can tell of the payments again before what this brought is handled.
        var wholeRead: Long? = null
        val report = runSuspendCatching {
            requests.get().receive(wallet) { if (it.isWhole()) wholeRead = wholeReadsAnswered.incrementAndGet() }
        }
            .onFailure {
                // First, as a closing wallet cuts off what follows.
                noteWait(it)
                lookForLoss(wallet, lossVersion, it)
            }
            .getOrThrow()
        // The phone that goes on hears of the other one too, so Paykit says which of them this is.
        if (report.events.any { it.isRegisteredElsewhere } && checkPause(wallet)) return true
        if (reconciled?.generation != report.generation) reconciled = null
        // First, or what waits for the wallet comes between the request and its payment.
        automaticPayments.get().onArrived(report)
        pushRegistration.get().onFeedRead(report.generation, isLost = report.hasLostPush())
        val end = requests.get().onRead(wallet, report)
        val hasAllOwn = PaykitFeedReadEnd.hasAllOwn(report)
        contactLists.get().onRead(removals, hasSentAll = hasAllOwn)
        // After that, as the lists read anew once they hear of it.
        if (report.stopped) {
            lookForLoss(wallet, lossVersion)
        } else {
            noteFound(State.None, lossVersion)
        }
        storeBackups.onRead(wallet, report)
        report.events.forEach { Logger.debug("Received Paykit event '${eventName(it.data)}'", context = TAG) }
        lastHandledId(wallet.unacknowledgedEvents())?.let { wallet.acknowledgeEvents(it) }
        // Payments can't resume before the records are listed.
        val isListed = report.recordsUnlisted == null
        // Read whole since the open: the requests it brought can now be presented. A read with more to come, stopped at
        // an event or with records still unlisted lists only part of them, which would trim the shown ones it hasn't
        // reached yet.
        val isAtEnd = isListed && !report.more && !report.stopped
        val isRead = isListed && (report.stopped || !report.more)
        val read = FeedRead(
            number = number,
            firstPart = parts.firstPartOr(number),
            end = end,
            isListed = isListed,
            isRead = isRead,
            isAtEnd = isAtEnd,
            hasAllOwn = hasAllOwn,
            wholeRead = wholeRead,
            generation = report.generation,
            gone = gone,
            lossVersion = lossVersion,
        )
        // A stopped feed reports more until the event is handled, so it waits instead of reading again at once.
        if (report.more && !report.stopped) {
            // Not left for the last part, as the payment could go out before that.
            requests.get().stopEndedPayments(wallet)
            parts.add(read, bringsEvents = report.events.isNotEmpty())
            if (parts.isUnshownForLong()) {
                requests.get().showRead(wallet, hasEvents = parts.show())
                automaticPayments.get().onListed(follows = true)
            }
            return false
        }
        val wasReconciled = isReconciled(wallet)
        // A read that began before the account started again accounts for nothing after it. The next one does.
        val isCurrent = accountLoss.version == lossVersion
        val reconciliation = if (isCurrent) finishReconciliation(wallet, report.generation) else null
        // What it reconciled can leave messages to send, also when it isn't done or failed.
        val mayHaveSettled = !wasReconciled || isCurrent && reconciliation?.hadNothing != true
        val hasEvents = parts.show() || report.events.isNotEmpty()
        requests.get().showRead(wallet, hasEvents)
        if (isAtEnd) {
            requests.get().onSynced()
            contactLists.get().afterReceive()
        }
        automaticPayments.get().onListed(follows = isAtEnd)
        // The screens ask for what this brought right now, and the next read would take the wallet before them.
        if (hasEvents) withTimeoutOrNull(LISTS_FIRST) { readLists(wallet) }
        wasRead(read)
        if (isCurrent && end == PaykitFeedReadEnd.COMPLETE && report.sendersAwaited == 0u && !report.accountGone) {
            completeRead.update { number }
        }
        parts.end()
        passes.onRead(report, mayHaveSettled)
        if (report.stopped) {
            Logger.warn("Stopped Paykit feed at an event it needs handled", context = TAG)
            return true
        }
        if (!isListed) {
            delay(listingPauses.next())
            return false
        }
        listingPauses.reset()
        // The next read asks the contacts to send again what the restored wallet lacks.
        if (reconciliation is ReconciliationFinish.Done && reconciliation.report != null) return false
        // Only the wallet's next reads are missing then, and it pays nothing until they are made.
        val isWaitedFor = reconciliation is ReconciliationFinish.Later
        val wait = if (isWaitedFor) reconciliationPauses.next().inWholeSeconds.toUInt() else FEED_WAIT_SECONDS
        return when (unlessRead { wallet.feedWait(wait) }) {
            FeedWake.READY, FeedWake.QUIET, FeedWake.READ_NOW, null -> false
            FeedWake.READ_LATER, FeedWake.OTHER -> true
        }
    }

    /**
     * How long to wait before the next read while the records stay unlisted, or a reconciliation needs more reads:
     * twice as long each time, up to the usual retry delay.
     */
    private class ReadPauses {
        private var pause = FIRST_READ_PAUSE

        fun next(): Duration = pause.also { pause = minOf(it * 2, RETRY_DELAY) }

        fun reset() {
            pause = FIRST_READ_PAUSE
        }
    }

    /** Acts on what [read] brought. */
    internal suspend fun followRead(wallet: NativeWallet, read: FeedRead) {
        requests.get().afterReceive(wallet)
        followedRead.value = read.number
        // A message that waits for another record can still bring an Allowance.
        val gone = if (read.end == PaykitFeedReadEnd.COMPLETE) read.gone else PaykitGoneContacts()
        val generation = reconciled?.takeIf { isReconciled(wallet) }?.generation
        allowances.get().afterReceive(wallet, generation, read.isAtEnd, gone)
        allowances.get().refreshLedgerAlarm(wallet)
        if (read.end == PaykitFeedReadEnd.COMPLETE) locksReaders.get().check(requests.get().serviceRecords(), wallet)
        // Paykit pays nothing before its records are listed, as after an enrollment.
        if (!read.isListed) return
        // Another read can have begun since this one, before an Allowance seen now was there.
        val hasBegunSince = read.firstPart > allowancesSeenAt
        val mayStart = read.end == PaykitFeedReadEnd.COMPLETE && hasBegunSince
        automaticPayments.get().onReceived(read.isAtEnd, mayStart)
        allowancesSeenAt = readsBegun.get()
    }

    // By the requests as they are once [read] was followed, which waits for none of this.
    internal suspend fun scheduleReminders(read: FeedRead) {
        followedRead.first { it >= read.number }
        reminders.get().reschedule { withoutPaidWith { readingForReminders { requests.get().recurringRequests() } } }
    }

    /** Publishes what this wallet shares, also what [read] says is due. */
    internal suspend fun publish(wallet: NativeWallet, read: FeedRead) {
        requests.get().awaitAutomaticPayment()
        handleNotices(wallet)
        runSuspendCatching { keepContactPaymentsOn.get()() }
            .onFailure { Logger.warn("Failed to keep contact payments on: '${describe(it)}'", context = TAG) }
        // After the last read of a long feed. What fails stays owed, so the next read tries it again.
        if (read.isRead) publicEndpoints.get().syncIfOwed(wallet)
    }

    /**
     * The user came back to the app, or the app got back online. What couldn't be sent before is tried again. While the
     * account is lost the feed is read at once, as Pubky Ring may have started the account again meanwhile.
     */
    fun onReturn() {
        requests.get().onReturn()
        sendQueued()
        if (accountLoss.state.value != State.None) feedReads.trySend(Unit)
    }

    /** Has all that waits to be sent go out now, beside whatever runs. */
    fun sendQueued() {
        sendPasses?.ask()
    }

    /**
     * The app changed something in the wallet, or may have: what it queued goes out, and the store is backed up. Only
     * what the user just did doesn't wait for a payment under an Allowance, see
     * [PaykitWalletRequests.endAutomaticPayment].
     */
    fun onStoreChanged() {
        requests.get().expireReads()
        storeBackups.onChanged()
        sendQueued()
    }

    /** Waits until no Allowance is about to pay, see [PaykitWalletRequests.awaitAutomaticPayment]. */
    suspend fun awaitAutomaticPayment() = requests.get().awaitAutomaticPayment()

    /**
     * A call failed that can have left a message for a contact all the same. The next read of the feed finishes that,
     * and only then the message can go out. With [readsNow] that read doesn't wait for news.
     */
    fun onMessageLeft(readsNow: Boolean) {
        requests.get().expireReads()
        storeBackups.onChanged()
        sendPasses?.askAfterRead()
        if (readsNow) feedReads.trySend(Unit)
    }

    private val WalletEvent.isRegisteredElsewhere: Boolean
        get() = (data as? WalletEventData.Account)?.event is AccountEvent.RegisteredElsewhere

    private suspend fun handleNotices(wallet: NativeWallet) {
        val notices = wallet.notices()
        storeBackups.onNotices(notices)
        notices.forEach {
            Logger.info(
                "Received Paykit notice '${noticeName(it.kind)}' subject '${subjectName(it.settlement)}'",
                context = TAG,
            )
            runSuspendCatching { publicEndpoints.get().handleNotice(wallet, it) }
                .onFailure { e -> Logger.warn("Failed to handle Paykit notice: '${describe(e)}'", context = TAG) }
        }
    }
}

/**
 * Who signs for the signed-in identity when Bitkit doesn't: Pubky Ring, or for Bitkit's own key another device. Or a
 * newer version than this one, which can't read what that keeps.
 */
internal enum class OtherSigner {
    RING, UNKNOWN, NEWER;

    fun error(): WalletException = if (this == NEWER) WalletException.UpdateRequired() else WalletException.NotSigner()
}

/** What the homeserver says of an approval of Pubky Ring's that Bitkit kept. */
enum class RingApproval { STANDING, ENDED, UNKNOWN }

data object RingApprovalUnanswered : AppError("The homeserver didn't say whether Pubky Ring's approval stands")

/** The start came before the server that refused an earlier one may be asked again. */
private class PaykitStartTooEarly(val until: TimeMark) : AppError("The server asked to wait before another start")

/** The identities on the allow list as `pubky` and z32: the [contacts], none of them blocked, and the [blocked]. */
class PaykitPeers(val contacts: Set<String>, val blocked: Set<String>) {
    /** Those of [publicKeys] an import has to block. A contact not [takenOver] by it stays: the user added that one. */
    fun missingBlocks(publicKeys: List<String>, takenOver: Set<String>): Set<String> =
        publicKeys.toSet() - blocked - (contacts - takenOver)
}

/** The wallet couldn't go on here, so it stays paused. */
class PaykitNotTakenBack : AppError("Paykit is still paused on this phone")

/**
 * Contacts live on the wallet's allow list, which is reachable only while the wallet is open. It closed right before it
 * was asked to remove those [staying], so it surely still has them.
 */
class PaykitWalletClosedError(val staying: Set<String> = emptySet()) : AppError("Paykit wallet is not open")

/** Whether Paykit had nothing to reconcile. */
private val ReconciliationFinish.hadNothing: Boolean
    get() = this is ReconciliationFinish.Done && report == null

/** Whether Paykit did nothing of a signer's call, as another one was under way. */
private fun Throwable?.isSignerInUse(): Boolean =
    (this as? WalletException.Storage)?.failure is StorageException.InUse
