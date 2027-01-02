package to.bitkit.ui.screens.paymentrequests

import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PaykitWalletBackup
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitAllowance
import to.bitkit.services.paykit.PaykitDestination
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitListedAllowances
import to.bitkit.services.paykit.PaykitOffer
import to.bitkit.services.paykit.PaykitOfferList
import to.bitkit.services.paykit.PaykitPaymentCheck
import to.bitkit.services.paykit.PaykitReceivedRead
import to.bitkit.services.paykit.PaykitRecurringRead
import to.bitkit.services.paykit.PaykitRequestNotifications
import to.bitkit.services.paykit.PaykitSubscription
import to.bitkit.services.paykit.PaykitWalletAllowances
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletRequests
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.allDuePayments
import to.bitkit.services.paykit.destinationsOf
import to.bitkit.services.paykit.logListRead
import to.bitkit.services.paykit.toOffer
import to.bitkit.services.paykit.toOfferList
import to.bitkit.services.paykit.toProposals
import to.bitkit.services.paykit.withBalanceNotice
import to.bitkit.services.paykit.withoutPaidWith
import to.bitkit.utils.Logger
import to.bitkit.viewmodels.ContactPaymentContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Opens the sheet for each new payable request, and for each due period of a subscription the user pays, once, when
 * nothing else is on screen. The app asks as it comes to the foreground or is unlocked, when a sheet closes, and on
 * every requests change once the wallet has read its feed, so a request that arrives while the app is in use opens as
 * master's does. A request whose sheet was visible, opened by itself or from the list, never opens by itself again: the
 * shown ones are kept per identity in [PaykitShownRequests], so they last across launches and identity switches,
 * trimmed to the requests the wallet still lists. The payment of a tapped notification opens first, shown before or
 * not, and nothing opens in its place when it can't be paid any more. An Allowance a contact asks this wallet to pay
 * under and a subscription a contact proposes open the same way, before the requests; the shown ones are kept in the
 * wallet backup, so they also last across a restore. One whose notification was tapped opens as a tapped payment does.
 * Each read also takes away the notifications of requests and offers that no longer wait for the user.
 */
@Singleton
class PaymentRequestPresenter internal constructor(
    private val requests: PaykitWalletRequests,
    private val allowances: PaykitWalletAllowances,
    private val shownRequests: PaykitShownRequests,
    private val walletBackup: PaykitWalletBackupStore,
    private val ioDispatcher: CoroutineDispatcher,
    /** The payments that may have paid. */
    private val checks: suspend () -> List<PaykitPaymentCheck>,
    private val notifications: PaykitRequestNotifications,
    private val clock: Clock = Clock.System,
    private val identity: () -> String?,
) {
    @Inject
    constructor(
        requests: PaykitWalletRequests,
        allowances: PaykitWalletAllowances,
        shownRequests: PaykitShownRequests,
        walletBackup: PaykitWalletBackupStore,
        walletService: Lazy<PaykitWalletService>,
        notifications: PaykitRequestNotifications,
        pubkyRepo: PubkyRepo,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        requests,
        allowances,
        shownRequests,
        walletBackup,
        ioDispatcher,
        checks = { walletService.get().warnedPayments() },
        notifications = notifications,
        identity = { pubkyRepo.publicKey.value },
    )

    companion object {
        private const val TAG = "PaymentRequestPresenter"
        private val TAP_TIMEOUT = 10.seconds
        private val TAP_RETRY_PAUSE = 1.seconds

        /**
         * The requests nothing has paid yet that weren't shown before. A request that may already be paid, or that an
         * Allowance may still pay, waits in the list, where the user opens it on purpose.
         */
        fun unshown(requests: List<PaykitIncomingRequest>, presented: Set<String>): List<PaykitIncomingRequest> =
            requests.filter {
                it.status == PaykitIncomingRequest.Status.PAYABLE && !it.isUnread && !it.awaitsAutomaticPayment &&
                    it.key !in presented
            }
    }

    private val lock = Any()

    // The shown requests of [shownFor], as last read or saved.
    private val shown = mutableSetOf<String>()
    private var shownFor: String? = null

    // The key of the payment or offer a tapped notification is for, until it opens or is told to be settled.
    private var requested: String? = null

    // A check asked while one runs waits for it and reads again, so a change seen during the first is never lost.
    private val checkMutex = Mutex()

    // Held while the shown requests are read or saved, never while a contact is asked for their payment list.
    private val shownMutex = Mutex()
    private var generation = 0

    // The incoming requests that wait for the user, by key, as of the last check.
    private val payable = MutableStateFlow<Set<String>>(emptySet())

    /** How many incoming requests wait for the user; one being paid waits no more. */
    val payableCount: Flow<Int> = combine(payable, requests.paying) { payable, paying -> (payable - paying).size }

    private val _expired = MutableSharedFlow<List<PaykitIncomingRequest>>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** The requests that expired since the last check, before the user paid or dismissed them. */
    val expired: SharedFlow<List<PaykitIncomingRequest>> = _expired.asSharedFlow()

    /**
     * Request and Allowance changes, and the wallet opening or closing, so the badge and the next request follow. Those
     * during a check fold into one more. The `map` is for that: a `merge` alone drops no change, conflated or not.
     */
    val changes: Flow<Unit> = merge(requests.changes, allowances.updates).map {}.conflate()

    /** Opens the payment or offer [key] names next, also when it was shown before; the others wait for it. */
    fun open(key: String) = synchronized(lock) { requested = key }

    /**
     * Opens the next one the user hasn't seen, once the wallet has read its feed and when [canPresent] still holds: an
     * Allowance this wallet is asked to pay under, unless they are off, see [areAllowancesOn], then a proposed
     * subscription, then a request that Paykit can pay now, with its ways. One look decides about all three, so none
     * waits behind another's reading. A request Paykit can't pay yet stays for a later check, as does one whose review
     * would warn the user; one whose sheet was visible, whether paid, declined or dismissed after, never opens again.
     * A tapped notification's payment comes before all of them and without its ways, so its sheet says when it can't be
     * paid, and so does a tapped offer, once the feed was read. When it is settled or gone, that is what is presented.
     */
    suspend fun presentNext(
        areAllowancesOn: suspend () -> Boolean,
        canPresent: suspend () -> Boolean,
        present: (PaykitNextToOpen) -> Unit,
    ) {
        // The kind the tap gave up on while it was still read: this check doesn't wait for it again.
        var unread: PaykitOffer.Kind? = null
        if (presentTappedOffer(areAllowancesOn, canPresent, present) { unread = it }) return
        checking {
            // A reset while this check waits ends it: what it read belongs to the wallet before the reset.
            val started = synchronized(lock) { generation }
            val identity = identity() ?: return
            // Before the reads, so a read of the store from before the feed's never takes the first presentation.
            val isSynced = requests.isSynced
            val proposals = Proposals(identity, started, areAllowancesOn, canPresent, present).takeIf { isSynced }
            // Before the lists as well: a notification that comes meanwhile can be for what they don't have yet.
            val notified = notifications.posted()
            val notifiedOffers = notifications.postedOffers()
            val notifiedInsufficient = withBalanceNotice { notifications.postedInsufficientBalance() }.orEmpty()
            if (unread != PaykitOffer.Kind.ALLOWANCE && proposals?.presentAllowance() == true) return
            val recurring = if (unread == PaykitOffer.Kind.SUBSCRIPTION) null else recurring().getOrElse { return }
            if (isSynced && recurring != null) removeSettledReminders(notified, recurring)
            if (recurring != null && proposals?.presentSubscription(recurring.requests) == true) return
            val isOpened = presentRequest(
                identity,
                started,
                isSynced,
                recurring,
                notified,
                notifiedInsufficient,
                canPresent,
                present,
            )
            if (!isSynced || isOpened) return
            if (recurring != null) removeSettledSubscriptions(notifiedOffers, recurring)
            // Without a read there is nothing to tell but that they are off.
            if (unread != PaykitOffer.Kind.ALLOWANCE || !areAllowancesOn()) {
                removeSettledAllowances(notifiedOffers, areAllowancesOn)
            }
        }
    }

    // Null while they can't be read, which holds up nothing else. It fails while the wallet is closed: that opens after
    // the node, and the next change notification checks again.
    private suspend fun recurring(): Result<PaykitRecurringRead?> =
        runSuspendCatching { withoutPaidWith { requests.recurringForLists() } }.recoverCatching {
            if (it is PaykitWalletClosedError) throw it
            it.logListRead(TAG) { Logger.warn("Failed to load subscriptions", it, context = TAG) }
            null
        }

    /**
     * Opens the offer whose notification the user tapped, shown before or not, or tells that it waits no more, and
     * answers whether it did either. It holds the others back until the feed was read and nothing else is on screen.
     * Then it goes by a read that began after the tap. One that says neither is made again for [TAP_TIMEOUT] at most,
     * without holding up a wipe. After that the tap is over, and the others open. [onUnread] hears its kind when the
     * last read failed or was still under way.
     */
    private suspend fun presentTappedOffer(
        areAllowancesOn: suspend () -> Boolean,
        canPresent: suspend () -> Boolean,
        present: (PaykitNextToOpen) -> Unit,
        onUnread: (PaykitOffer.Kind) -> Unit,
    ): Boolean {
        val (key, started) = synchronized(lock) { requested to generation }
        val kind = key?.let(PaykitOffer::kindOf) ?: return false
        requests.awaitNothingToPay()
        fun isWaiting() = requests.isSynced && synchronized(lock) { requested == key && generation == started }
        if (!isWaiting() || !canPresent()) return false
        var isRead = true
        val next = withTimeoutOrNull(TAP_TIMEOUT) {
            while (isWaiting()) {
                isRead = false
                val read = tappedOffer(key, kind, areAllowancesOn)
                read.getOrNull()?.let { return@withTimeoutOrNull it }
                isRead = read.isSuccess
                delay(TAP_RETRY_PAUSE)
            }
            null
        }

        // One tapped meanwhile, and one whose wallet closed, is the next check's.
        fun answer() = synchronized(lock) { isWaiting().also { if (it) requested = null } }
        if (next == null) {
            if (answer()) Logger.warn("Gave up on a tapped offer Paykit can't list", context = TAG)
            if (!isRead) onUnread(kind)
            return false
        }
        return checkMutex.withLock {
            // Allowances can be off since the read.
            val isLeft = next !is PaykitNextToOpen.Allowance || areAllowancesOn()
            val isAnswered = canPresent() && answer()
            if (isAnswered) present(if (isLeft) next else PaykitNextToOpen.GoneOffer(kind))
            isAnswered
        }
    }

    /** What the tap on the offer [key] names opens or tells, null while Paykit's list doesn't say. */
    private suspend fun tappedOffer(
        key: String,
        kind: PaykitOffer.Kind,
        areAllowancesOn: suspend () -> Boolean,
    ): Result<PaykitNextToOpen?> = runSuspendCatching {
        val (found, isGone) = when (kind) {
            PaykitOffer.Kind.SUBSCRIPTION -> requests.listedProposals().run {
                entries.firstOrNull { it.toOffer().key == key }?.let(PaykitNextToOpen::Subscription) to
                    (isWhole || listed.any { PaykitOffer.key(kind, it) == key })
            }

            PaykitOffer.Kind.ALLOWANCE -> listedAllowances(areAllowancesOn).let { listed ->
                listed?.entries.orEmpty().firstOrNull { it.waitsForUser && it.toOffer().key == key }
                    ?.let(PaykitNextToOpen::Allowance) to (listed?.toOfferList()?.isOver(key) != false)
            }
        }
        found ?: PaykitNextToOpen.GoneOffer(kind).takeIf { isGone }
    }.onFailure {
        if (it !is PaykitWalletClosedError) Logger.warn("Failed to read a tapped offer", it, context = TAG)
    }

    private suspend fun listedAllowances(areOn: suspend () -> Boolean): PaykitListedAllowances? =
        PaykitListedAllowances.whileOn(areOn) { allowances.listed() }

    /**
     * Whether one opened or a tapped one holds the others back, or this check is over. Without [recurring], which
     * weren't read, it goes by the one-time requests alone and leaves the rest as it was.
     */
    private suspend fun presentRequest(
        identity: String,
        started: Int,
        isSynced: Boolean,
        recurring: PaykitRecurringRead?,
        notified: Set<String>,
        notifiedInsufficient: Set<String>,
        canPresent: suspend () -> Boolean,
        present: (PaykitNextToOpen) -> Unit,
    ): Boolean {
        val (incoming, unpaid, oneTime) = runSuspendCatching { readIncoming(recurring?.requests.orEmpty()) }.getOrElse {
            if (it !is PaykitWalletClosedError) {
                it.logListRead(TAG) { Logger.warn("Failed to load payment requests", it, context = TAG) }
            }
            return false
        }
        val listed = oneTime.listed
        // While another phone goes on with the wallet none waits for an answer here.
        val open = unpaid.filter { it.isOpen && !requests.isWalletPaused }.mapTo(mutableSetOf()) { it.key }
        val expired = synchronized(lock) {
            if (generation != started) return true
            val waiting = payable.getAndUpdate { last ->
                if (recurring == null) open + last.filter(PaykitIncomingRequest::isPeriod) else open
            }
            // The end of the tapped one is told as the answer to the tap.
            val unopened = waiting - requests.paying.value - setOfNotNull(requested)
            incoming.filter { it.status == PaykitIncomingRequest.Status.EXPIRED && it.key in unopened }
        }
        if (expired.isNotEmpty()) _expired.tryEmit(expired)
        val isOpened =
            presentRequested(incoming, unpaid, listed, recurring, isSynced, started, canPresent, present) ||
                // Until the feed was read, the store may still hold requests paid or withdrawn since.
                isSynced && presentUnshown(identity, started, unpaid, canPresent, present)
        // Only then, as what tidies up asks the wallet too, and the payment that opened needs it now.
        if (isSynced && !isOpened) {
            // Each says itself whether it is settled, and one of a blocked contact waits for nothing.
            val read = notified.intersect(listed)
            if (read.isNotEmpty()) notifications.removeSettled(read, unpaid)
            val readInsufficient = notifiedInsufficient.intersect(listed)
            if (readInsufficient.isNotEmpty()) {
                withBalanceNotice {
                    notifications.removeSettledInsufficientBalance(readInsufficient, incoming, oneTime.blocked)
                }
            }
            // That goes by the subscriptions too.
            if (recurring != null) tidyUp(identity, started, incoming, unpaid, notified, notifiedInsufficient)
        }
        return isOpened
    }

    /** Whether one of [unpaid] opened, or this check is over. */
    private suspend fun presentUnshown(
        identity: String,
        started: Int,
        unpaid: List<PaykitIncomingRequest>,
        canPresent: suspend () -> Boolean,
        present: (PaykitNextToOpen) -> Unit,
    ): Boolean {
        val shownBefore = loadShown(identity, started) ?: return false
        for (request in unshown(unpaid, shownBefore)) {
            // One tapped while the ways of another were read waits for the ways of no further one.
            if (synchronized(lock) { generation != started || requested != null }) return true
            if (!canPresent()) return false
            val destinations = waysWithoutWarning(request) ?: continue
            if (!canPresent()) return false
            // The user can delete its contact while the ways of this one or of one before it are read.
            val isShown = synchronized(lock) {
                if (generation != started || requested != null) return true
                request.key in shown
            }
            if (!isShown && !isDismissed(request)) {
                present(PaykitNextToOpen.Request(request, destinations))
                return true
            }
        }
        return false
    }

    // They go by their own subscription alone, so nothing that is read after those, or can't be, keeps a settled one.
    private suspend fun removeSettledReminders(notified: Set<String>, recurring: PaykitRecurringRead) {
        val reminders = notified.filter { key ->
            PaykitIncomingRequest.isPeriod(key) && (recurring.hasAll || recurring.hasRead(key))
        }.toSet()
        if (reminders.isEmpty()) return
        val due = runSuspendCatching { withoutWarned(recurring.requests.allDuePayments()) }.getOrElse {
            if (it !is PaykitWalletClosedError) Logger.warn("Failed to read which reminders stay", it, context = TAG)
            return
        }
        notifications.removeSettled(reminders, due)
    }

    // Takes away the notifications of the requests the wallet lists no more, and forgets those of them that were shown.
    // One that isn't listed may be among those that can't be read.
    private suspend fun tidyUp(
        identity: String,
        started: Int,
        incoming: List<PaykitIncomingRequest>,
        unpaid: List<PaykitIncomingRequest>,
        notified: Set<String>,
        notifiedInsufficient: Set<String>,
    ) {
        val listed = incoming.mapTo(mutableSetOf()) { it.key }
        val unlisted = loadShown(identity, started).orEmpty().filterNot { it in listed }
        val missing = notified.filterNot { PaykitIncomingRequest.isPeriod(it) || it in listed }
        val missingInsufficient = notifiedInsufficient.filterNot { it in listed }
        if (missing.isEmpty() && missingInsufficient.isEmpty() && unlisted.isEmpty()) return
        val kept = runSuspendCatching { requests.listedKeys() }.getOrElse {
            Logger.warn("Failed to read which shown payment requests are left", it, context = TAG)
            return
        } ?: return
        // One that can be read only by now is the next check's.
        val settled = missing.filterNot { it in kept }.toSet()
        if (settled.isNotEmpty()) notifications.removeSettled(settled, unpaid)
        val settledInsufficient = missingInsufficient.filterNot { it in kept }.toSet()
        if (settledInsufficient.isNotEmpty()) {
            withBalanceNotice { notifications.removeInsufficientBalance(settledInsufficient) }
        }
        // One of a blocked payee is off the list only until the user unblocks them, so it stays shown.
        val gone = unlisted.filterNot { key -> kept.any { PaykitIncomingRequest.isOf(key, it) } }
        if (gone.isNotEmpty()) updateShown(identity, started) { it - gone.toSet() }
    }

    // Takes away those of the [notified] offers that are subscriptions and wait no more.
    private fun removeSettledSubscriptions(notified: Set<String>, recurring: PaykitRecurringRead) {
        if (notified.isEmpty()) return
        val offers = recurring.requests.toOfferList(clock.now(), recurring.hasAll)
        val listed = recurring.listed.map { PaykitOffer.key(PaykitOffer.Kind.SUBSCRIPTION, it) }.toSet()
        notifications.removeSettledOffers(notified, offers.copy(listed = listed))
    }

    // Takes away those of the [notified] offers that are Allowances and wait no more.
    private suspend fun removeSettledAllowances(notified: Set<String>, areAllowancesOn: suspend () -> Boolean) {
        if (notified.none { PaykitOffer.kindOf(it) == PaykitOffer.Kind.ALLOWANCE }) return
        val asked = runSuspendCatching { listedAllowances(areAllowancesOn) }.getOrElse {
            if (it !is PaykitWalletClosedError) Logger.warn("Failed to read which offers are left", it, context = TAG)
            return
        }
        // While Allowances are off, none waits.
        notifications.removeSettledOffers(
            notified,
            asked?.toOfferList() ?: PaykitOfferList(PaykitOffer.Kind.ALLOWANCE),
        )
    }

    // Nothing opens over a request open to pay or a payment by hand the user waits for, whose review and answer would
    // wait for what is read here, and so would a payment an Allowance is about to make. That goes after what the user
    // tapped, though. A check that has the lock waits for none of them, as a wipe waits for that check.
    private suspend inline fun <T> checking(check: () -> T): T {
        requests.awaitNothingToPay()
        if (synchronized(lock) { requested } == null) requests.awaitAutomaticPayment()
        return checkMutex.withLock(action = check)
    }

    // Null where [request] waits in the list: Paykit can't pay it now, or its review says what to check before that, as
    // of a subscription's payment that may have been made before the server lost the account.
    private suspend fun waysWithoutWarning(request: PaykitIncomingRequest): List<PaykitDestination>? {
        val destinations = runSuspendCatching { requests.destinationsOf(request) }.getOrElse {
            Logger.info("Kept a payment request Paykit can't pay now listed: '${it.message}'", context = TAG)
            return null
        }
        return destinations.takeIf { ContactPaymentContext(request.payee, request, it).warnings.isEmpty() }
    }

    /**
     * The incoming requests, those of them that no payment may have gone out for, and the one-time read
     * including blocked requests. A saved warning holds a request back also when Paykit lists it as open,
     * and none opens while the warnings can't be read.
     */
    private suspend fun readIncoming(
        recurring: List<PaykitIncomingRequest>,
    ): Triple<List<PaykitIncomingRequest>, List<PaykitIncomingRequest>, PaykitReceivedRead> {
        // Nothing here shows how one was paid.
        val read = withoutPaidWith { requests.incomingRead() }
        val incoming = recurring.allDuePayments() + read.requests
        return Triple(incoming, withoutWarned(incoming), read)
    }

    private suspend fun withoutWarned(incoming: List<PaykitIncomingRequest>): List<PaykitIncomingRequest> {
        val open = checks()
        return incoming.filterNot { request -> open.any { it.isFor(request) } }
    }

    /** What contacts proposed, of one check: each opens once, and none while another one the user tapped does. */
    private inner class Proposals(
        private val identity: String,
        private val started: Int,
        private val areAllowancesOn: suspend () -> Boolean,
        private val canPresent: suspend () -> Boolean,
        private val present: (PaykitNextToOpen) -> Unit,
    ) {
        /**
         * An offered Allowance costs this wallet nothing, so it needs no answer. One opens only as Paykit lists it now:
         * its contact can be blocked, or its record not open any more, since the last read.
         */
        suspend fun presentAllowance(): Boolean {
            if (!areAllowancesOn() || isNotificationTapped()) return false
            val asked = runSuspendCatching {
                val last = allowances.allowances(isShared = true).filter { it.isAnswerable && it.isAllower }
                val listed = if (last.isEmpty()) null else listedAllowances(areAllowancesOn)
                listed?.entries.orEmpty().filter { it.waitsForUser }
            }.getOrElse {
                if (it !is PaykitWalletClosedError) Logger.warn("Failed to load Allowances", it, context = TAG)
                return false
            }
            return presentUnseen(
                asked,
                PaykitWalletBackup::presentedAllowances,
                { it.id },
                PaykitNextToOpen::Allowance,
                // They can be off since the read.
                areStillAsked = areAllowancesOn,
            )
        }

        suspend fun presentSubscription(recurring: List<PaykitIncomingRequest>): Boolean = presentUnseen(
            recurring.toProposals(clock.now()),
            PaykitWalletBackup::presentedSubscriptions,
            { it.id },
            PaykitNextToOpen::Subscription,
        )

        private suspend fun <T> presentUnseen(
            asked: List<T>,
            shown: PaykitWalletBackup.(ByteArray) -> Set<String>,
            key: (T) -> String,
            toOpen: (T) -> PaykitNextToOpen,
            areStillAsked: suspend () -> Boolean = { true },
        ): Boolean {
            if (asked.isEmpty() || isNotificationTapped()) return false
            val identity = PubkyPublicKeyFormat.toBytes(identity) ?: return false
            // Fails closed, as the shown requests do.
            val shownBefore = runSuspendCatching {
                withContext(ioDispatcher) { walletBackup.load().shown(identity) }
            }.getOrElse {
                Logger.warn("Failed to read the shown proposals", it, context = TAG)
                return false
            }
            val next = asked.firstOrNull { key(it) !in shownBefore } ?: return false
            if (!areStillAsked() || !canPresent()) return false
            val isCurrent = synchronized(lock) { generation == started && requested == null }
            if (isCurrent) present(toOpen(next))
            return isCurrent
        }

        private fun isNotificationTapped(): Boolean = synchronized(lock) { requested != null }
    }

    /**
     * Whether a tapped notification holds the others back: its payment opens from what the wallet stored, and one that
     * can't be paid any more once the feed was read, as paid or dismissed elsewhere, is told to be gone. One missing
     * while Paykit can't open some records may still wait, so its tap ends without a word. [listed] are the keys of the
     * one-time requests that were read, also of those of a blocked contact, which are gone for the user.
     */
    private suspend fun presentRequested(
        incoming: List<PaykitIncomingRequest>,
        unpaid: List<PaykitIncomingRequest>,
        listed: Set<String>,
        recurring: PaykitRecurringRead?,
        isSynced: Boolean,
        started: Int,
        canPresent: suspend () -> Boolean,
        present: (PaykitNextToOpen) -> Unit,
    ): Boolean {
        val key = synchronized(lock) { requested } ?: return false
        // Until it can open.
        if (PaykitOffer.kindOf(key) != null || recurring == null && PaykitIncomingRequest.isPeriod(key)) return true
        val next = tappedPayment(key, incoming, unpaid, listed, recurring)
            ?: if (isSynced) missingPayment(key) else null
        if (next !is PaykitNextToOpen.Request && !isSynced || !canPresent()) return true
        synchronized(lock) {
            // One tapped meanwhile is the next check's.
            if (generation != started || requested != key) return true
            requested = null
        }
        val isGone = next is PaykitNextToOpen.Request && isDismissed(next.request)
        (if (isGone) PaykitNextToOpen.Gone(null) else next)?.let(present)
        return next != null
    }

    // Whether the user dismissed this period of a subscription, which can be after it was read. It is never due again.
    private fun isDismissed(request: PaykitIncomingRequest) =
        request.isDuePeriod && request.key in requests.dismissed.value

    private fun tappedPayment(
        key: String,
        incoming: List<PaykitIncomingRequest>,
        unpaid: List<PaykitIncomingRequest>,
        listed: Set<String>,
        recurring: PaykitRecurringRead?,
    ): PaykitNextToOpen? {
        val request = unpaid.firstOrNull { it.key == key && it.isOpen }
        if (request != null) return PaykitNextToOpen.Request(request, destinations = null)
        val over = incoming.firstOrNull { it.key == key }
            ?: recurring?.requests?.firstNotNullOfOrNull { it.payment(key) }
        // One that was read but isn't among them is a blocked contact's.
        val isGone = over != null || key in listed || recurring?.hasRead(key) == true
        return if (isGone) PaykitNextToOpen.Gone(over) else null
    }

    // The tapped one that the lists lacked is gone, unless Paykit can open it by now, whatever else it can't open. Null
    // while that can't be told.
    private suspend fun missingPayment(key: String): PaykitNextToOpen? {
        // They need every list, so without them the one of its own kind still tells.
        val kept = runSuspendCatching { requests.listedKeys() }.getOrNull()
        if (kept != null && key !in kept) return PaykitNextToOpen.Gone(null)
        return runSuspendCatching {
            if (PaykitIncomingRequest.isPeriod(key)) {
                val recurring = recurring().getOrThrow()
                val due = recurring?.requests.orEmpty().allDuePayments()
                tappedPayment(key, due, withoutWarned(due), listed = emptySet(), recurring)
            } else {
                val (incoming, unpaid, read) = readIncoming(recurring = emptyList())
                tappedPayment(key, incoming, unpaid, read.listed, recurring = null)
            }
        }.getOrNull()
    }

    /**
     * Marks [request] shown once its sheet is visible, opened by itself or from the list, so it never opens by itself
     * again.
     */
    suspend fun markShown(request: PaykitIncomingRequest) = checkMutex.withLock {
        val started = synchronized(lock) { generation }
        val identity = identity() ?: return@withLock
        updateShown(identity, started) { it + request.key }
    }

    /**
     * Marks the open requests of [payees] shown, whom the user deletes: they stay in the list, and none opens. This
     * never waits for a check, which can wait for another contact. The check looks for new marks before it presents.
     */
    suspend fun markRequestsShown(payees: Set<String>) {
        if (payees.isEmpty()) return
        val started = synchronized(lock) { generation }
        val identity = identity() ?: return
        // Nothing depends on it, so it never keeps a contact from being deleted.
        val open = runSuspendCatching { requests.receivedRequests() }.getOrElse {
            Logger.warn("Failed to read the requests of deleted contacts", it, context = TAG)
            return
        }.filter { !it.isOver && it.payee in payees }.map { it.key }
        if (open.isNotEmpty()) updateShown(identity, started) { it + open }
    }

    /** Marks [request] shown, which the user declines. It never waits for a check, as [markRequestsShown]. */
    suspend fun markDeclined(request: PaykitIncomingRequest) {
        val started = synchronized(lock) { generation }
        val identity = identity() ?: return
        updateShown(identity, started) { it + request.key }
    }

    /** Marks the Allowance [id] names shown once its sheet is visible. */
    suspend fun markAllowanceShown(id: String) = markProposalShown { withAllowancePresented(it, id) }

    /** Marks the proposed subscription [id] names shown once its sheet is visible. */
    suspend fun markSubscriptionShown(id: String) = markProposalShown { withSubscriptionPresented(it, id) }

    private suspend fun markProposalShown(mark: PaykitWalletBackup.(ByteArray) -> PaykitWalletBackup) =
        checkMutex.withLock {
            val identity = identity()?.let(PubkyPublicKeyFormat::toBytes) ?: return@withLock
            runSuspendCatching { withContext(ioDispatcher) { walletBackup.update { it.mark(identity) } } }
                .onFailure { Logger.warn("Failed to save a shown proposal", it, context = TAG) }
        }

    // Fails closed: a set that can't be read presents nothing, and nothing is saved over it.
    private suspend fun loadShown(identity: String, started: Int): Set<String>? =
        shownMutex.withLock { readShown(identity, started) }

    private suspend fun updateShown(identity: String, started: Int, update: (Set<String>) -> Set<String>) =
        shownMutex.withLock {
            val before = readShown(identity, started) ?: return@withLock
            val after = update(before)
            if (after != before) saveShown(identity, started, after)
        }

    private suspend fun readShown(identity: String, started: Int): Set<String>? {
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
        requested = null
        payable.update { emptySet() }
        notifications.clear()
    }

    /** Resets, then waits out a check or mark under way, so none saves the shown requests after a wipe. */
    suspend fun resetForWipe() {
        reset()
        checkMutex.withLock {}
        shownMutex.withLock {}
    }
}

/** What [PaymentRequestPresenter.presentNext] opens by itself. */
sealed interface PaykitNextToOpen {
    data class Allowance(val allowance: PaykitAllowance) : PaykitNextToOpen
    data class Subscription(val subscription: PaykitSubscription) : PaykitNextToOpen

    /** Without its [destinations] it is the one of a notification the user tapped. */
    data class Request(
        val request: PaykitIncomingRequest,
        val destinations: List<PaykitDestination>?,
    ) : PaykitNextToOpen

    /** The user tapped a notification whose [request] can't be paid any more, or isn't listed when it is null. */
    data class Gone(val request: PaykitIncomingRequest?) : PaykitNextToOpen

    /** The user tapped the notification of an offer of this [kind] that waits for no answer any more. */
    data class GoneOffer(val kind: PaykitOffer.Kind) : PaykitNextToOpen
}

/**
 * The payment requests whose sheet was shown, by identity, in the keychain as master keeps them: they outlast the
 * identity's Paykit store, so switching back to an identity opens none of them again, and a wipe clears them.
 */
@Singleton
class PaykitShownRequests @Inject constructor(
    keychain: Keychain,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) : PaykitRequestRecord(Keychain.Key.PAYKIT_SHOWN_PAYMENT_REQUESTS, keychain, ioDispatcher)

/** The payment requests a notification told the user about, kept as the shown ones are. */
@Singleton
class PaykitNotifiedRequests @Inject constructor(
    keychain: Keychain,
    @IoDispatcher ioDispatcher: CoroutineDispatcher,
) : PaykitRequestRecord(Keychain.Key.PAYKIT_NOTIFIED_PAYMENT_REQUESTS, keychain, ioDispatcher)

/** Keys of payment requests by identity, in the keychain under [key]. */
sealed class PaykitRequestRecord(
    key: Keychain.Key,
    private val keychain: Keychain,
    private val ioDispatcher: CoroutineDispatcher,
) {
    private val keychainKey = key.name
    private val mutex = Mutex()

    /** The requests recorded for [identity]; throws when the stored set can't be read. */
    suspend fun load(identity: String): Set<String> = withContext(ioDispatcher) { read()[identity].orEmpty() }

    /** Saves [keys] for [identity]; a stored set that can't be read is never saved over. */
    suspend fun save(identity: String, keys: Set<String>) = withContext(ioDispatcher) {
        mutex.withLock {
            val all = read()
            val next = if (keys.isEmpty()) all - identity else all + (identity to keys)
            keychain.upsertString(keychainKey, Json.encodeToString(next))
        }
    }

    private fun read(): Map<String, Set<String>> =
        keychain.loadString(keychainKey)?.let { Json.decodeFromString<Map<String, Set<String>>>(it) }.orEmpty()
}
