package to.bitkit.services.paykit

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.paykit.AllowList
import com.synonym.paykit.KeptPeer
import com.synonym.paykit.ListCall
import com.synonym.paykit.ListWaitReason
import com.synonym.paykit.NativeWallet
import com.synonym.paykit.PrivateListEndpoint
import com.synonym.paykit.WalletException
import dagger.Lazy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.lightningdevkit.ldknode.Bolt11Invoice
import to.bitkit.data.PubkyStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.safe
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.SparkRepo
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The private payment list each contact holds: a savings address and an invoice made only for them, each to be paid
 * once, so a payment to either says who paid. Every contact always holds one unused list. Once it is used, ages or
 * can't be paid any more, they get a new one, never the old one in part changed.
 *
 * Which contact got which address is kept for good by [PrivatePaykitAddressReservationRepo]. The lists the contacts
 * hold now are kept beside the Paykit store and are not backed up: after a restore every contact gets a new one.
 */
@Singleton
class PaykitContactLists internal constructor(
    private val file: PaykitJsonFile<PaykitContactListsRecord>,
    private val addressReservationRepo: Lazy<PrivatePaykitAddressReservationRepo>,
    private val lightningRepo: Lazy<LightningRepo>,
    private val sparkRepo: Lazy<SparkRepo>,
    private val activityRepo: Lazy<ActivityRepo>,
    private val backupRepo: Lazy<BackupRepo>,
    private val requests: Lazy<PaykitWalletRequests>,
    private val isOpen: (NativeWallet) -> Boolean,
    /** The app enrolled here, as hex, also while its wallet is closed or busy. Null without one. */
    private val enrolledAppId: () -> String?,
    /** Whom the user deleted from the contacts of the wallet's identity. */
    private val deletedContacts: suspend (NativeWallet) -> Set<String> = { emptySet() },
    private val parseInvoice: (String) -> Bolt11Invoice = Bolt11Invoice::fromStr,
    private val onQueued: () -> Unit = {},
    private val clock: Clock = Clock.System,
) {
    companion object {
        private const val TAG = "PaykitContactLists"
        private const val FILE = "contact-lists.json"

        /** How many invoices of a contact's earlier lists still name them, as on Bitkit 3.2. */
        private const val MAX_PAYMENT_HASHES = 100

        /** A list is valid for as long, and Paykit asks for the next one halfway. */
        private val INVOICE_EXPIRY = 30.days

        /** How long the contacts read last count, as another app of this identity can change them. */
        private val CONTACTS_MAX_AGE = 15.minutes

        /** How long a list that couldn't be sent waits, twice as long after each try. */
        private val FIRST_SEND_PAUSE = 1.minutes
        private val LONGEST_SEND_PAUSE = 1.hours

        /**
         * How long a list that didn't reach its contact stays before a new one takes another address, as a contact who
         * never adds this identity back would use up addresses for good. One who wants to pay asks for a list sooner.
         */
        private val UNDELIVERED_PAUSE = 1.days

        /**
         * How long a list still to be sent keeps its invoice, as Paykit counts its 30 days from when it takes it. A new
         * one at every try would push the invoices of the lists sent before out of the last [MAX_PAYMENT_HASHES].
         */
        private val UNSENT_INVOICE_MAX_AGE = 1.days

        /** How long withdrawing all lists goes on, as sending them needs some of the 3 seconds too. */
        private val WITHDRAW_ALL_LIMIT = 2.seconds

        /** How long an address the server showed no money on isn't asked about again. */
        private val BALANCE_MAX_AGE = 1.days

        /** How long after a sync the server counts as reachable. The node syncs every ten seconds. */
        private val SYNC_MAX_AGE = 1.minutes

        /** Paykit takes a list with these endpoints no more and stored nothing, so the contact gets a new one. */
        private const val ENDPOINT_REUSED = "endpoint_reused"

        /** Paykit kept the withdrawal, and can't tell whether the contact got it. */
        private const val WITHDRAWN_BEFORE = "list_delivery_unknown"

        private const val LIGHTNING_READY = "lightning_ready"
        private const val RAIL_CHANGED = "rail_changed"

        // The list can still be paid, so it is only replaced by one with a new invoice.
        private val STILL_PAYABLE = setOf(LIGHTNING_READY, RAIL_CHANGED)

        private const val ADDRESS_PAID = "address_paid"

        /** How long an invoice stays on Spark or the channels when only their inbound moved past the limit. */
        private val RAIL_PAUSE = 1.days

        private const val SPARK = "spark"

        /**
         * How many contacts go in one call: as many as Paykit writes at a time, so more of them save little. Each
         * call of a deletion has a time limit, a sign-out waits only shortly for one under way, and on a slow phone
         * one contact can take over a second.
         */
        const val CONTACTS_AT_ONCE = 8

        /**
         * How many lists are made before they go out and the next are made: few at first, so those go out soon. Those
         * of contacts just added go out in one call, which a removal or a sign-out cuts short.
         */
        private const val FIRST_GROUP = 8
        private const val LATER_GROUP = 24

        /** How many addresses the server is asked about at a time, so one that doesn't answer is waited for once. */
        private const val BALANCES_AT_ONCE = 8

        /** How many invoices Spark makes at a time, as each waits for its server. */
        private const val INVOICES_AT_ONCE = 4
    }

    @Inject
    constructor(
        store: PaykitWalletStore,
        walletService: Lazy<PaykitWalletService>,
        addressReservationRepo: Lazy<PrivatePaykitAddressReservationRepo>,
        lightningRepo: Lazy<LightningRepo>,
        sparkRepo: Lazy<SparkRepo>,
        activityRepo: Lazy<ActivityRepo>,
        backupRepo: Lazy<BackupRepo>,
        requests: Lazy<PaykitWalletRequests>,
        pubkyStore: PubkyStore,
        keychain: Keychain,
        json: Json,
    ) : this(
        file = PaykitJsonFile(
            store.file(FILE),
            PaykitContactListsRecord.serializer(),
            store = store,
            canWrite = { walletService.get().canWriteLists },
        ) { PaykitContactListsRecord() },
        addressReservationRepo = addressReservationRepo,
        lightningRepo = lightningRepo,
        sparkRepo = sparkRepo,
        activityRepo = activityRepo,
        backupRepo = backupRepo,
        requests = requests,
        isOpen = { walletService.get().nativeWallet === it },
        enrolledAppId = { KeychainPaykitEnrollmentStateStore(keychain, json).load()?.appId },
        deletedContacts = { pubkyStore.deletedContacts(it) },
        onQueued = { walletService.get().sendQueued() },
    )

    private class SendPause(val length: Duration, val endsAtMs: Long)

    /** What is known of a wallet while it is open. */
    private class OpenWallet(val native: NativeWallet) {
        /**
         * The activities as of the last look for payments to the lists; null while one it found waits for a list, or
         * when it couldn't tell.
         */
        var checkedActivities: Long? = null

        /** What could take Lightning when an invoice showed payers no way to it, so none is made until it changes. */
        var routesWithoutHints: Any? = null

        /** Whether a list couldn't be made in this pass. The next would fail too, so the pass makes no more. */
        var hasFailed = false
    }

    /** What the server last said about an address: whether it holds money, and when. */
    private class BalanceCheck(val isFunded: Boolean, val atMs: Long)

    // Kept for as long as the app runs, as the wallet closes each time the app goes to the background.
    private val balanceChecks = ConcurrentHashMap<String, BalanceCheck>()

    /** The contacts whose list was paid, with the part, and those the activities couldn't be asked about. */
    private class PaidLists(val reasons: Map<String, String> = emptyMap(), val unchecked: Set<String> = emptySet())

    // Counts what the feed and the contacts ask for since the open wallet read its feed whole, null before.
    private val passes = MutableStateFlow<Long?>(null)

    // Moved on by each contact saved or removed here.
    private val contactsVersion = AtomicLong(0L)

    // An allow list and what it is as of: from before the read, so one that a change here overtook is read again.
    private class ReadAllowList(val wallet: NativeWallet, val version: Long, val atMs: Long, val list: AllowList)

    @Volatile
    private var lastRead: ReadAllowList? = null

    // Counts the removals Paykit may have kept to send again later, as those without an answer. The first stands for
    // any from before the app started.
    private val keptRemovals = AtomicLong(1L)

    // The count as of which Paykit sent everything it kept.
    private val sentRemovals = AtomicLong(0L)

    // Whom each removal kept since the app started was for, with its count: nothing else notes whom an import blocks.
    private val removedLater = ConcurrentHashMap<String, Long>()

    // How many deletions under way here each contact is in, from before they are noted as deleted.
    private val deletions = ConcurrentHashMap<String, Int>()

    // While every contact is deleted, see [whileDeletingAll].
    @Volatile
    private var isDeletingAll = false

    // While a call the user waits for has the wallet, see [withoutLists].
    @Volatile
    private var isMakingRoom = false

    // Active wave-sized publish call so sign-out, deletion, or urgent wallet calls preempt after at most one turn.
    private val activePublish = AtomicReference<Job?>(null)

    // Active address allocation outside [mutex] so removals, sign-out, and wipe never wait behind a wave.
    private val activeAllocation = AtomicReference<Job?>(null)

    // Non-zero while [withdrawAll] is waiting for or running withdrawals.
    private val withdrawalsInFlight = AtomicInteger(0)

    // Non-zero while [removing] is waiting for or running a single-contact removal.
    private val removalsInFlight = AtomicInteger(0)

    // Moved on by [withdrawAll] and [whileDeletingAll] so late allocations never restore cleared or withdrawn lists.
    private val withdrawalEpoch = AtomicLong(0L)

    // Moved on by [removing] and [removingAll] so in-flight allocations stop promptly before later contacts.
    private val removalEpoch = AtomicLong(0L)

    // Work stopped early for a removal so [removing] schedules a follow-up pass without extra idle passes.
    private val preemptedWork = AtomicInteger(0)

    /** A contact being added in [wallet], whether the save ended, and their [place] among those it is for. */
    private class AddedContact(val wallet: NativeWallet, val isSaved: Boolean, val place: Int)

    // Until a pass sent their list, for which it needn't read the contacts.
    private val added = ConcurrentHashMap<String, AddedContact>()

    // The contacts whose list the open wallet couldn't send, so one nobody can reach isn't tried at each pass.
    private val sendPauses = ConcurrentHashMap<String, SendPause>()

    // Held while one contact's list is made, sent or withdrawn, so none goes to a contact being removed.
    private val mutex = Mutex()

    private class Loaded(val record: PaykitContactListsRecord) {
        val contactsByPaymentHash by lazy {
            record.paymentHashes.flatMap { (contact, hashes) -> hashes.map { it to contact } }.toMap()
        }
    }

    // Read once for the many payments a wallet sync goes through.
    private val recordLock = Any()
    private var loaded: Loaded? = null

    /** Keeps every contact of [wallet] a list for as long as it is open, from its first whole read of the feed on. */
    suspend fun follow(wallet: NativeWallet) {
        val open = OpenWallet(wallet)
        try {
            combine(passes.filterNotNull(), walletChanges()) { _, _ -> }.conflate().collect {
                runSuspendCatching { pass(open) }.onFailure { warn("Failed to check the contacts' payment lists", it) }
            }
        } finally {
            passes.update { null }
            sendPauses.clear()
            added.clear()
        }
    }

    // What can make a contact's list due besides the feed: a payment, a channel or Spark.
    private fun walletChanges() = combine(
        activityRepo.get().activitiesChanged,
        lightningRepo.get().lightningState.map { state -> state.channels.map { it.channelId to it.isUsable } }
            .distinctUntilChanged(),
        sparkRepo.get().state.map { Triple(it.isReady, it.hasStartFailed, it.isExiting) }.distinctUntilChanged(),
    ) { _, _, _ -> }

    /** The feed was read whole, so Paykit knows which lists were used. */
    fun afterReceive() = passes.update { (it ?: 0L) + 1 }

    /** Reads the allow list of [wallet] from the server, for whatever reason: the next pass takes its contacts too. */
    suspend fun allowList(wallet: NativeWallet): AllowList = readAllowList(wallet).list

    /** A read of the feed begins, which sends again what Paykit kept. Its [onRead] takes what this returns. */
    fun onReading(): Long = keptRemovals.get()

    /**
     * That read returned. Until one [hasSentAll] that Paykit kept, each ends the use of the allow list read before it:
     * that can still have a contact whose removal only arrived with this read.
     */
    fun onRead(removals: Long, hasSentAll: Boolean) {
        if (hasKeptRemoval()) contactsVersion.incrementAndGet()
        // Reads can end in another order than they began.
        if (!hasSentAll) return
        val sent = sentRemovals.updateAndGet { maxOf(it, removals) }
        removedLater.values.removeIf { it <= sent }
    }

    /** The keys of the contacts of [wallet], as last read for the lists. */
    suspend fun contacts(wallet: NativeWallet): List<String> = currentAllowList(wallet).list.contacts()

    /**
     * The user saves [contacts] in [wallet]: their lists are made and backed up beside the save, and each goes out once
     * the contact was saved. The list of one who wasn't stays for the next save.
     */
    fun contactsSaving(wallet: NativeWallet, contacts: List<String>) {
        contacts.forEachIndexed { place, contact -> added[contact] = AddedContact(wallet, isSaved = false, place) }
        passes.update { it?.plus(1) }
    }

    /** One of the contacts of a save that goes on was saved. */
    fun contactSaved(wallet: NativeWallet, contact: String) {
        removedLater.remove(contact)
        added[contact] = AddedContact(wallet, isSaved = true, place = added[contact]?.place ?: added.size)
    }

    /** A save of contacts ended, also when it failed. Those it saved hold no list yet. */
    fun contactsSaved() {
        added.values.removeIf { !it.isSaved }
        contactsVersion.incrementAndGet()
        passes.update { it?.plus(1) }
    }

    /**
     * Removes [contact] with [remove] once their list is withdrawn, so no pass gives them another in between. It fails
     * when [wallet] closed before its turn, as the lists kept here are then the next wallet's.
     */
    suspend fun <T> removing(wallet: NativeWallet, contact: String, remove: suspend () -> T): T {
        if (!isOpen(wallet)) {
            return mutex.withLock { throw PaykitWalletClosedError() }
        }
        val startWithdrawalEpoch = withdrawalEpoch.get()
        removalsInFlight.incrementAndGet()
        var preempted = false
        return try {
            if (isOpen(wallet)) {
                removalEpoch.incrementAndGet()
                preempted = preemptActiveWork()
            }
            mutex.withLock {
                if (!isOpen(wallet)) throw PaykitWalletClosedError()
                added.remove(contact)
                var hasWithdrawn = false
                var mayArriveLater = false
                try {
                    hasWithdrawn = withdraw(wallet, contact)
                    // One cancelled on the way tells nothing of its end.
                    mayArriveLater = true
                    runSuspendCatching { remove() }
                        .onSuccess { mayArriveLater = false }
                        .onFailure { mayArriveLater = it.mayHaveApplied() }
                        .getOrThrow()
                } finally {
                    if (mayArriveLater) removedLater[contact] = keptRemovals.incrementAndGet()
                    if (hasWithdrawn) onQueued()
                    sendPauses.remove(contact)
                    contactsVersion.incrementAndGet()
                }
            }
        } finally {
            removalsInFlight.decrementAndGet()
            val hadPreemptedWork = preemptedWork.getAndSet(0) > 0
            if (
                (preempted || hadPreemptedWork) &&
                isOpen(wallet) && !isHalted() &&
                withdrawalEpoch.get() == startWithdrawalEpoch
            ) {
                passes.update { it?.plus(1) }
            }
        }
    }

    /**
     * Removes [contacts], whose lists were taken back, with [remove], which returns whom it couldn't remove and why. It
     * only throws what failed before the wallet was asked to. This fails as [removing] does.
     */
    suspend fun removingAll(
        wallet: NativeWallet,
        contacts: List<String>,
        remove: suspend () -> Map<String, Throwable>,
    ): Map<String, Throwable> = mutex.withLock {
        if (!isOpen(wallet)) throw PaykitWalletClosedError()
        // One cancelled on the way tells nothing of its end.
        var arrivingLater: Collection<String> = contacts
        try {
            runSuspendCatching { remove() }
                .onSuccess { failures -> arrivingLater = failures.filterValues { it.mayHaveApplied() }.keys }
                .onFailure { arrivingLater = emptyList() }
                .getOrThrow()
        } finally {
            if (arrivingLater.isNotEmpty()) {
                val removal = keptRemovals.incrementAndGet()
                arrivingLater.forEach { removedLater[it] = removal }
            }
            removalEpoch.incrementAndGet()
            contactsVersion.incrementAndGet()
        }
    }

    /**
     * Runs [ask], which the user waits for, while no list goes out: the wallet makes one call at a time, and with many
     * contacts it would come behind all of theirs. What is due goes out after it.
     */
    suspend fun <T> withoutLists(ask: suspend () -> T): T {
        isMakingRoom = true
        try {
            preemptActiveWork()
            return ask()
        } finally {
            isMakingRoom = false
            passes.update { it?.plus(1) }
        }
    }

    /**
     * Runs [delete], which takes every list back with [takeAllBack] before it removes the first contact. Nobody gets
     * a list meanwhile. Whoever is still a contact after that gets one again.
     */
    suspend fun <T> whileDeletingAll(delete: suspend () -> T): T {
        isDeletingAll = true
        withdrawalEpoch.incrementAndGet()
        try {
            preemptActiveWork()
            return delete()
        } finally {
            // Whom a pass under way knows from before is no contact any more. The next one reads who still is. Nobody
            // gets a list until the end, by when that pass has nobody left. It waits for no list still on its way.
            added.clear()
            contactsVersion.incrementAndGet()
            isDeletingAll = false
            passes.update { it?.plus(1) }
        }
    }

    /**
     * Takes back the list of each of the [contacts], and of everybody else who may hold one, some at a time, each time
     * in a [step] of its own. This fails once something that can pass kept one from being taken back. One that Paykit
     * refuses for good holds up nothing.
     */
    suspend fun takeAllBack(wallet: NativeWallet, contacts: List<String>, step: suspend (suspend () -> Unit) -> Unit) {
        var holders = contacts
        step {
            val appId = wallet.appId().toHex()
            // Behind a list just being made, which is the last one: its contact holds it too.
            mutex.withLock {
                change { it.of(appId) }
                holders = (contacts + record().run { lists.keys + withdrawing }).distinct()
            }
        }
        val listed = contacts.toSet()
        holders.chunked(CONTACTS_AT_ONCE).forEach { group ->
            step {
                mutex.withLock {
                    if (!isOpen(wallet)) throw PaykitWalletClosedError()
                    // A pass can have taken the last ones back meanwhile.
                    val holding = listed + record().run { lists.keys + withdrawing }
                    val (passing, final) = withdraw(wallet, group.filter { it in holding }).entries
                        .partition { PaykitWalletService.canPass(it.value) }
                    // Trying again changes nothing, and it would come after all was sent.
                    change { it.copy(withdrawing = it.withdrawing - final.map { (contact, _) -> contact }.toSet()) }
                    passing.firstOrNull()?.let { throw it.value }
                }
            }
        }
    }

    /**
     * Withdraws every contact's list, as the end of a sign-in and a wipe do, so each gets a new one at the next
     * sign-in. Some go at a time, as for [takeAllBack], so those done stay done once the time for it ran out. One that
     * couldn't be withdrawn is tried again then: it can be paid until it expires, and the money still arrives.
     */
    suspend fun withdrawAll(wallet: NativeWallet) {
        withdrawalsInFlight.incrementAndGet()
        try {
            withdrawalEpoch.incrementAndGet()
            preemptActiveWork()
            try {
                if (!record().hasLists) return
                // Before the first pass they can be those of an app removed since, which this one can't take back.
                val appId = wallet.appId().toHex()
                change { it.of(appId) }
                // What was withdrawn until then has still to be sent.
                withTimeoutOrNull(WITHDRAW_ALL_LIMIT) {
                    mutex.withLock {
                        val holders = record().run { lists.keys + withdrawing }
                        holders.chunked(CONTACTS_AT_ONCE).forEach { withdraw(wallet, it) }
                    }
                } ?: Logger.warn("Gave up withdrawing the rest of the contacts' payment lists", context = TAG)
            } finally {
                // A pass under way can still wait for an invoice. Whoever it is for gets no list with it any more.
                added.clear()
                contactsVersion.incrementAndGet()
                sendPauses.clear()
                change { it.copy(lists = emptyMap(), withdrawing = it.withdrawing + it.lists.keys) }
            }
        } finally {
            withdrawalsInFlight.decrementAndGet()
        }
    }

    private fun preemptActiveWork(): Boolean {
        val cancelledPublish = activePublish.get()?.also { it.cancel() } != null
        val cancelledAllocation = activeAllocation.get()?.also { it.cancel() } != null
        return cancelledPublish || cancelledAllocation
    }

    /**
     * Whether a contact may still hold a list of [appId] that the end of a sign-in or a wipe has to withdraw. What was
     * kept before the first pass names no app yet.
     */
    fun hasListsToWithdraw(appId: String?): Boolean =
        record().run { (this.appId == null || this.appId == appId) && hasLists }

    /** Forgets every list without taking one back: each contact gets a new one once the wallet goes on here. */
    fun forgetAll() = change { it.copy(lists = emptyMap()) }

    /** Reads the file again once the store it lives in was deleted. */
    fun reload() = synchronized(recordLock) {
        loaded = null
        // What it kept to send is gone with it.
        removedLater.clear()
    }

    /** Remembers that [senders] sent [wallet] a list: Paykit answers the same for a used-up list as for none at all. */
    fun listsReceived(wallet: NativeWallet, senders: Set<String>) {
        if (!isOpen(wallet)) return
        val appId = enrolledAppId() ?: return
        change { record -> record.of(appId).let { it.copy(senders = it.senders + senders) } }
    }

    /** Whether [contact] ever sent a list to this app of the identity. */
    fun hasSentList(contact: String): Boolean {
        val enrolled = runCatching(enrolledAppId).getOrNull() ?: return false
        return record().run { contact in senders && appId == enrolled }
    }

    /** Whom each invoice of a list was made for, by lowercase payment hash. */
    fun contactsByPaymentHash(): Map<String, String> = loaded().contactsByPaymentHash

    private suspend fun pass(open: OpenWallet) {
        lightningRepo.get().lightningState.first { it.hasSyncedSavings }
        val startWithdrawalEpoch = withdrawalEpoch.get()
        if (isStopped(open, startWithdrawalEpoch)) return
        open.hasFailed = false
        val appId = open.native.appId().toHex()
        change { it.of(appId) }
        sendFirstLists(open, startWithdrawalEpoch)
        // The end of the save starts the next pass, which sends the list just made.
        if (isStopped(open, startWithdrawalEpoch) || isAdding(open)) return
        val allowed = currentAllowList(open.native)
        val contacts = allowed.list.contacts() - awaitingRemoval(open.native)
        val activities = activitiesVersion()
        val due = dueLists(open, contacts, checksPayments = activities != open.checkedActivities) {
            waitingContacts(open.native, it)
        }
        val lists = record().lists
        val owed = contacts.filter { it in due.reasons || lists[it]?.isSent == false }
        val groups = owed.take(FIRST_GROUP).chunked(FIRST_GROUP) + owed.drop(FIRST_GROUP).chunked(LATER_GROUP)
        var isChecked = due.isChecked
        for (group in groups) {
            // The next pass goes on with the rest.
            if (isStopped(open, startWithdrawalEpoch) || isAdding(open)) {
                isChecked = false
                break
            }
            // Contacts that changed on the way are read again by the next pass.
            val renewal = renewLists(open, group, due.reasons.filterKeys { it in group }, startWithdrawalEpoch) {
                contactsVersion.get() == allowed.version && !isAdding(open)
            }
            isChecked = isChecked && renewal.isChecked
            if (!isStopped(open, startWithdrawalEpoch) && !isAdding(open)) {
                send(open, renewal.ready, renewal.activities, areAdded = false, startWithdrawalEpoch)
            }
        }
        if (isStopped(open, startWithdrawalEpoch)) return
        open.checkedActivities = activities.takeIf { isChecked }
        val hasWithdrawn = repeatWithdrawals(open, contacts)
        val hasTakenBack = takeBackFromRemoved(open, allowed.list.contacts())
        // Paykit only keeps them until it is told to send.
        if (hasWithdrawn || hasTakenBack) onQueued()
    }

    // The other contacts' lists wait for the next pass, which begins with the added ones.
    private fun isAdding(open: OpenWallet): Boolean = added.values.any { it.wallet === open.native }

    private fun isStopped(open: OpenWallet, startWithdrawalEpoch: Long): Boolean =
        !isOpen(open.native) || isHalted() || withdrawalEpoch.get() != startWithdrawalEpoch

    /**
     * Gives the contacts just added here their list before anything else is read. One who isn't saved yet by the time
     * the list is backed up gets it once they are, or in the pass that follows the save.
     */
    private suspend fun sendFirstLists(open: OpenWallet, startWithdrawalEpoch: Long) {
        val made = mutableSetOf<String>()
        var group = nextAdded(open, made)
        while (group.isNotEmpty() && !isStopped(open, startWithdrawalEpoch)) {
            val due = dueLists(open, group, checksPayments = true) { emptyMap() }
            val renewal = renewLists(open, group, due.reasons, startWithdrawalEpoch) { added.containsKey(it) }
            if (isStopped(open, startWithdrawalEpoch)) return
            made += group
            val saved = group.filter { added[it]?.run { wallet === open.native && isSaved } == true }
            added.keys.removeAll(saved)
            send(open, renewal.ready.filter { it in saved }, renewal.activities, areAdded = true, startWithdrawalEpoch)
            group = nextAdded(open, made)
        }
    }

    // The first of each save come first, so a contact the user adds alone doesn't wait for the rest of an import. The
    // groups stay small while one goes on, as the lists already [made] only go out once their contacts are saved.
    private fun nextAdded(open: OpenWallet, made: Set<String>): List<String> {
        val next = added.entries.filter { (contact, one) ->
            one.wallet === open.native && (one.isSaved || contact !in made)
        }.sortedBy { it.value.place }
        val size = if (next.all { it.value.isSaved }) LATER_GROUP else FIRST_GROUP
        return next.takeWhile { it.value.place < FIRST_GROUP }
            .take(FIRST_GROUP)
            .ifEmpty { next.take(size) }
            .map { it.key }
    }

    // Moves on after each write to the activities and to the transactions behind them.
    private fun activitiesVersion(): Long = activityRepo.get().activitiesChanged.value

    /** Whose list is due and why, and whether payments to all that went out could be looked up. */
    private class DueLists(val reasons: Map<String, String>, val isChecked: Boolean)

    private suspend fun dueLists(
        open: OpenWallet,
        contacts: List<String>,
        checksPayments: Boolean,
        waiting: suspend (Map<String, PaykitContactList>) -> Map<String, ListWaitReason>,
    ): DueLists {
        val lists = record().lists.filterKeys { it in contacts }
        // The others are looked up right before they go out.
        val sent = lists.filterValues { checksPayments && it.isSent }
        val paid = paidLists(sent)
        val due = dueContacts(open, contacts, lists, paid.reasons, waiting(lists))
        // The server isn't asked about a list that is replaced anyway.
        val funded = fundedLists(sent.filterKeys { (due[it] ?: LIGHTNING_READY) in STILL_PAYABLE })
        return DueLists(due + funded.reasons, paid.unchecked.isEmpty() && funded.unchecked.isEmpty())
    }

    /**
     * The contacts whose list can go out, with the activities as of when payments to them were looked up, and whether
     * all that were due were made and looked up.
     */
    private class Renewal(val ready: List<String>, val activities: Long, val isChecked: Boolean)

    /**
     * Makes the lists that are [due], and backs up all of [contacts] that didn't go out yet. Payments to those are
     * looked up first: a restore can bring back some to addresses past every reserved index. A paid one is replaced.
     */
    private suspend fun renewLists(
        open: OpenWallet,
        contacts: List<String>,
        due: Map<String, String>,
        startWithdrawalEpoch: Long,
        isCurrent: (String) -> Boolean,
    ): Renewal {
        // A list that can't be used any more doesn't go out, nor does one that may be paid already.
        val held = mutableSetOf<String>()
        // The server is asked about each address once, as every question waits long for one that doesn't answer.
        val asked = mutableSetOf<String>()
        var isChecked = true
        var activities: Long
        var reasons = due
        do {
            val left = makeLists(open, reasons, startWithdrawalEpoch, isCurrent)
            held += left.filter { reasons[it] !in STILL_PAYABLE }
            // Before the look, so that it is repeated if a payment is noted meanwhile.
            activities = activitiesVersion()
            val lists = record().lists.filterKeys { it in contacts && it !in held }.filterValues { !it.isSent }
            val paid = paidLists(lists)
            val unasked = (lists - paid.reasons.keys - paid.unchecked).filterValues { it.address !in asked }
            asked += unasked.values.map { it.address }
            val funded = fundedLists(unasked, areNew = true)
            held += paid.unchecked
            isChecked = isChecked && left.isEmpty() && paid.unchecked.isEmpty() && funded.unchecked.isEmpty()
            reasons = paid.reasons + funded.reasons
            // Nothing is noted for a list that no longer goes out: a restore can bring back a payment to its address.
            if (isStopped(open, startWithdrawalEpoch)) return Renewal(emptyList(), activities, isChecked = false)
            // An address paid before must not count as the contact's, so nothing may have been noted since the look.
        } while (reasons.isNotEmpty() || activities != activitiesVersion())
        val ready = unsent(contacts - held)
        addressReservationRepo.get().confirmUnpaid(ready.mapNotNull { record().lists[it]?.address })
        backUp(ready)
        return Renewal(ready, activities, isChecked)
    }

    // An app of the identity installed since, as after Pubky Ring removed the one before, has sent and got no list.
    private fun PaykitContactListsRecord.of(appId: String): PaykitContactListsRecord = when (this.appId) {
        appId -> this
        // Kept before the first pass, so it is this app's.
        null -> copy(appId = appId)
        else -> copy(appId = appId, lists = emptyMap(), withdrawing = emptySet(), senders = emptySet())
    }

    // A restore brings the addresses given before back late, and a wipe or a deletion of all contacts withdraws the
    // lists.
    private fun isHalted() = isDeletingAll || isMakingRoom || withdrawalsInFlight.get() > 0 ||
        backupRepo.get().run { isWiping.value || isRestoreInProgress() }

    /** [contacts] are to be noted as deleted, and removed then. Once that ended, [onDeletionEnded] has to follow. */
    fun onDeletionBegins(contacts: List<String>) = contacts.forEach { deletions.merge(it, 1, Int::plus) }

    /** A deletion of [contacts] that [onDeletionBegins] was called for ended, also when it failed. */
    fun onDeletionEnded(contacts: List<String>) = contacts.forEach { contact ->
        deletions.computeIfPresent(contact) { _, underWay -> (underWay - 1).takeIf { it > 0 } }
    }

    /** Whether [contact] is being deleted here now. */
    fun isBeingDeleted(contact: String): Boolean = deletions.containsKey(contact)

    /** Whether a contact is being deleted, or Paykit may still keep a removal, which can arrive with any call then. */
    fun hasPendingRemoval(): Boolean = deletions.isNotEmpty() || hasKeptRemoval()

    private fun hasKeptRemoval(): Boolean = sentRemovals.get() < keptRemovals.get()

    /**
     * Whom the user deleted or an import blocked, while a removal may still have to arrive. The allow list as read can
     * have them until then, and a list for them would go out right after the removal, as Paykit sends what it kept
     * first. That would also let a deleted one write to this identity again.
     */
    private suspend fun awaitingRemoval(wallet: NativeWallet): Set<String> =
        if (hasPendingRemoval()) deletedContacts(wallet) + removedLater.keys else emptySet()

    /** Whether the user is deleting [contact] here now, or did while the removal may still have to arrive. */
    suspend fun isLeaving(wallet: NativeWallet, contact: String): Boolean =
        isBeingDeleted(contact) || contact in awaitingRemoval(wallet)

    private suspend fun currentAllowList(wallet: NativeWallet): ReadAllowList =
        lastRead?.takeIf {
            it.wallet === wallet && it.version == contactsVersion.get() &&
                clock.nowMs() - it.atMs < CONTACTS_MAX_AGE.inWholeMilliseconds
        } ?: readAllowList(wallet)

    private suspend fun readAllowList(wallet: NativeWallet): ReadAllowList {
        val version = contactsVersion.get()
        return ReadAllowList(wallet, version, clock.nowMs(), wallet.allowList()).also { lastRead = it }
    }

    /**
     * Sends the lists of [contacts]. Making them takes long, and nothing here tells when another phone removes or
     * blocks a contact. So the contacts are read again first, unless they [areAdded] right now. If that fails, the
     * lists wait for the next pass, and so do those left once a contact is added meanwhile. Payments to them were
     * looked up as of [activities].
     */
    private suspend fun send(
        open: OpenWallet,
        contacts: List<String>,
        activities: Long,
        areAdded: Boolean,
        startWithdrawalEpoch: Long,
    ) {
        // Each by itself, as an invoice can take long and a removal or a sign-out waits for the lock.
        val listed = contacts.filter { contact -> mutex.withLock { freshen(open, contact) } }
        if (listed.isEmpty()) return
        // Also without the lock. Whoever is removed here meanwhile has no list any more.
        val current = if (areAdded) listed.toSet() else readAllowList(open.native).list.contacts().toSet()
        val ready = listed.filter { it in current }
        val chunkSize = if (areAdded) LATER_GROUP else CONTACTS_AT_ONCE
        ready.chunked(chunkSize).forEach { some ->
            if (isStopped(open, startWithdrawalEpoch) || (!areAdded && isAdding(open))) return
            // Paykit only keeps them until it is told to send.
            if (mutex.withLock { sendUnpaid(open, some.toSet(), activities, startWithdrawalEpoch) }) onQueued()
        }
    }

    // If the activities moved on since, as while the backup went up, payments are looked up again first. A list that
    // was paid is replaced in the pass that the change starts.
    private suspend fun sendUnpaid(
        open: OpenWallet,
        contacts: Set<String>,
        activities: Long,
        startWithdrawalEpoch: Long,
    ): Boolean {
        var left = contacts
        var lookedUpAsOf = activities
        while (lookedUpAsOf != activitiesVersion()) {
            lookedUpAsOf = activitiesVersion()
            val paid = paidLists(record().lists.filterKeys { it in left })
            left = left - paid.reasons.keys - paid.unchecked
        }
        return left.isNotEmpty() && sendGroup(open, left, startWithdrawalEpoch)
    }

    // The new lists, and those a crash or a failure may have kept from going out: the same again sends nothing twice.
    private fun unsent(contacts: List<String>): List<String> =
        contacts.filter { record().lists[it]?.isSent == false && !isPaused(it) }

    // A restore has to know whose each address is. While the server can't be reached they go out all the same. All that
    // one upload holds are marked at once, as another phone can send it back while the first of them goes out.
    private suspend fun backUp(contacts: List<String>) {
        val lists = record().lists.filter { (contact, list) -> contact in contacts && !list.isBackedUp }
        if (lists.isEmpty() || !backupRepo.get().backUpWalletBeforeSending()) return
        mutex.withLock {
            val current = record().lists
            val unchanged = lists.filter { (contact, list) -> current[contact] == list }
            val theirs = stillTheirs(unchanged)
            if (theirs.isEmpty()) return@withLock
            change { record ->
                val backedUp = theirs.mapNotNull { contact ->
                    val list = unchanged[contact]?.takeIf { record.lists[contact] == it } ?: return@mapNotNull null
                    contact to list.copy(isBackedUp = true)
                }.toMap()
                if (backedUp.isEmpty()) record else record.copy(lists = record.lists + backedUp)
            }
        }
    }

    // Another phone on this wallet may have given the same address away, as a backup merged since then shows.
    private suspend fun stillTheirs(lists: Map<String, PaykitContactList>): Set<String> {
        if (lists.isEmpty()) return emptySet()
        return addressReservationRepo.get().startSending(
            lists.mapValues { (_, list) -> list.address to list.isBackedUp },
        )
    }

    /** Sends the lists of [contacts], and returns whether Paykit took any. */
    private suspend fun sendGroup(
        open: OpenWallet,
        contacts: Set<String>,
        startWithdrawalEpoch: Long,
    ): Boolean {
        if (isStopped(open, startWithdrawalEpoch)) return false
        val currentLists = record().lists.filterKeys { it in contacts }
        val theirsKeys = stillTheirs(currentLists)
        val (theirs, taken) = currentLists.entries.partition { (contact, _) -> contact in theirsKeys }
        taken.forEach { (contact, _) ->
            Logger.info("Dropped a contact's payment list, as another phone took its address", context = TAG)
            dropRefused(contact)
        }
        if (taken.isNotEmpty() && !isStopped(open, startWithdrawalEpoch)) passes.update { it?.plus(1) }
        if (isStopped(open, startWithdrawalEpoch)) return false
        if (removalsInFlight.get() > 0) {
            notePendingRemoval(open, startWithdrawalEpoch)
            return false
        }
        // Noted first, as the app can end before Paykit answers.
        val lists = keepListed(open, theirs.associate { (contact, list) -> contact to list.copy(isGiven = true) })
        val failures = publish(open, lists, startWithdrawalEpoch) ?: return false
        val sent = lists - failures.keys
        // At once, as the second try below can be cut short.
        noteSent(sent)
        // Paykit holds these since an earlier try, and takes them only unchanged.
        val reused = lists.filter { (contact, list) ->
            list.earlierInvoice != null && failures[contact]?.let { isEndpointReused(it) } == true
        }
        // The wallet answered for the others with their fresh invoice, so that is the one it may hold from now on.
        val answered = (failures - reused.keys).filterValues { it !is WalletException.Closed }.keys
        // Keep the held invoice on disk before anything ends this, as a closed wallet or a waiting removal does, so the
        // next pass sends these lists unchanged.
        val held = keepListed(
            open,
            reused.mapValues { (_, list) ->
                list.copy(invoice = list.earlierInvoice, earlierInvoice = null, isHeld = true)
            },
        )
        keepListed(open, lists.filterKeys { it in answered }.mapValues { it.value.copy(earlierInvoice = null) })
        handleSendFailures(failures - reused.keys)
        val heldFailures = publish(open, held, startWithdrawalEpoch) ?: return sent.isNotEmpty()
        val heldSent = held - heldFailures.keys
        noteSent(heldSent)
        handleSendFailures(heldFailures)
        return sent.isNotEmpty() || heldSent.isNotEmpty()
    }

    private fun handleSendFailures(failures: Map<String, Throwable>) {
        failures.forEach { (contact, error) ->
            if (error is WalletException.Closed) throw error
            warn("Failed to send a contact their payment list", error)
            pauseSending(contact)
            if (isEndpointReused(error)) dropRefused(contact)
        }
    }

    // A fresh invoice for the list of [contact] where it needs one. Returns false when none is to go out: they were
    // removed meanwhile, or all are being withdrawn.
    private suspend fun freshen(open: OpenWallet, contact: String): Boolean {
        val list = record().lists[contact]
        if (list == null || isHalted()) return false
        withFreshInvoice(open, contact, list)
        return true
    }

    /**
     * Keeps [lists] and returns them, but only those of contacts who still have one: a sign-out waits only shortly for
     * the lock, and then has taken them all back without it.
     */
    private fun keepListed(open: OpenWallet, lists: Map<String, PaykitContactList>): Map<String, PaykitContactList> {
        if (lists.isEmpty() || isHalted() || !isOpen(open.native)) return emptyMap()
        var kept = emptyMap<String, PaykitContactList>()
        change { record ->
            kept = lists.filterKeys { it in record.lists }
            record.copy(lists = record.lists + kept)
        }
        return kept
    }

    /** Paykit took the lists of [sent]. One a sign-out wanted back meanwhile stays to be withdrawn. */
    private fun noteSent(sent: Map<String, PaykitContactList>) {
        sendPauses.keys.removeAll(sent.keys)
        change { record ->
            val listed = sent.filterKeys { it in record.lists }
            // Paykit took the address, so it never held the list with the invoice before, which nobody can pay.
            val hashes = listed.mapValues { (contact, list) ->
                record.paymentHashes[contact].orEmpty().filter { it != list.earlierInvoice?.paymentHash }
            }
            record.copy(
                lists = record.lists + listed.mapValues { it.value.copy(isSent = true, earlierInvoice = null) },
                paymentHashes = record.paymentHashes + hashes,
                // Paykit replaced the ones still to be withdrawn.
                withdrawing = record.withdrawing - listed.keys,
            )
        }
    }

    /** Has Paykit keep [lists] to send, and returns whose it didn't take (or null if preempted mid-wave). */
    private suspend fun publish(
        open: OpenWallet,
        lists: Map<String, PaykitContactList>,
        startWithdrawalEpoch: Long,
    ): Map<String, Throwable>? {
        if (lists.isEmpty()) return emptyMap()
        if (isStopped(open, startWithdrawalEpoch)) return null
        if (removalsInFlight.get() > 0) {
            notePendingRemoval(open, startWithdrawalEpoch)
            return null
        }
        if (lists.size <= CONTACTS_AT_ONCE) {
            return queue(open.native, lists.keys) { ListCall.Publish(peer(it), endpoints(lists.getValue(it))) }
        }
        return coroutineScope {
            val task = async {
                queue(open.native, lists.keys) { ListCall.Publish(peer(it), endpoints(lists.getValue(it))) }
            }
            activePublish.set(task)
            if (isStopped(open, startWithdrawalEpoch)) {
                task.cancel()
            } else if (removalsInFlight.get() > 0) {
                notePendingRemoval(open, startWithdrawalEpoch)
                task.cancel()
            }
            try {
                task.await()
            } catch (error: CancellationException) {
                if (!currentCoroutineContext().isActive) throw error
                null
            } finally {
                activePublish.compareAndSet(task, null)
            }
        }
    }

    // One whose [call] can't be made keeps none of the others from theirs.
    private suspend fun queue(
        wallet: NativeWallet,
        contacts: Collection<String>,
        call: (String) -> ListCall,
    ): Map<String, Throwable> {
        val made = contacts.associateWith { runCatching { call(it) } }
        val calls = made.mapNotNull { (contact, result) -> result.getOrNull()?.let { contact to it } }
        val unmade = made.mapNotNull { (contact, result) -> result.exceptionOrNull()?.let { contact to it } }.toMap()
        if (calls.isEmpty()) return unmade
        return unmade + runSuspendCatching {
            wallet.queueLists(calls.map { it.second }).also { check(it.size == calls.size) { "Paykit left one out" } }
        }.fold(
            onSuccess = { answers ->
                calls.zip(answers).mapNotNull { (call, answer) -> answer.error?.let { call.first to it } }.toMap()
            },
            onFailure = { error -> calls.associate { it.first to error } },
        )
    }

    private fun isEndpointReused(error: Throwable): Boolean = requests.get().refusalCode(error) == ENDPOINT_REUSED

    // For a list that waited to be sent, so its invoice lasts as long as Paykit keeps the list. The address stays, as a
    // backup knows whose it is. While no invoice can be made, the list goes out as it is. One whose fresh invoice got
    // no answer yet keeps it: Paykit holds the list with that one or the one before it, and would refuse a third.
    private suspend fun withFreshInvoice(
        open: OpenWallet,
        contact: String,
        list: PaykitContactList,
    ) {
        val expiresAtMs = list.invoice?.expiresAtMs?.takeUnless { list.isHeld || list.earlierInvoice != null } ?: return
        val ageMs = clock.nowMs() + INVOICE_EXPIRY.inWholeMilliseconds - expiresAtMs
        if (ageMs <= UNSENT_INVOICE_MAX_AGE.inWholeMilliseconds) return
        val invoice = newInvoices(open, count = 1).single()
            .onFailure { warn("Failed to make a fresh invoice for an unsent payment list", it) }
            .getOrNull() ?: return
        giveAll(mapOf(contact to (list.copy(invoice = invoice, earlierInvoice = list.invoice) to false)))
    }

    private fun isPaused(contact: String): Boolean = sendPauses[contact]?.let { it.endsAtMs > clock.nowMs() } == true

    private fun pauseSending(contact: String) {
        val length = sendPauses[contact]?.let { (it.length * 2).coerceAtMost(LONGEST_SEND_PAUSE) } ?: FIRST_SEND_PAUSE
        sendPauses[contact] = SendPause(length, clock.nowMs() + length.inWholeMilliseconds)
    }

    private fun endpoints(list: PaykitContactList) = listOfNotNull(
        list.invoice?.let { PrivateListEndpoint(PaykitBitcoin.LIGHTNING_BOLT11, it.bolt11, singleUse = true) },
        PrivateListEndpoint(
            identifier = checkNotNull(PaykitBitcoin.onchainIdentifier(list.address)),
            payload = list.address,
            singleUse = true,
        ),
        // The same for everyone, so it stays payable.
        list.usdtAddress?.let { PrivateListEndpoint(PaykitUsdtProfile.IDENTIFIER, it, singleUse = false) },
    )

    private suspend fun dueContacts(
        open: OpenWallet,
        contacts: List<String>,
        lists: Map<String, PaykitContactList>,
        paid: Map<String, String>,
        waiting: Map<String, ListWaitReason>,
    ): Map<String, String> {
        val unwatched = addressReservationRepo.get().unwatchedAddresses(lists.values.map { it.address })
        val usdt = usdtAddress()
        val canAddLightning = lightningRepo.get().canReceive() && open.routesWithoutHints != routes()
        val goesToSpark = lightningRepo.get().contactEndpointGoesToSpark()
        return contacts.mapNotNull { contact ->
            val list = lists[contact]
            val reason = when {
                list == null || list.isRefused -> "no_list"
                contact in paid -> paid.getValue(contact)
                list.invoice?.let { it.expiresAtMs <= clock.nowMs() } == true -> "invoice_expired"
                list.invoice?.let { isPayable(it) } == false -> "invoice_unpayable"
                list.address in unwatched -> "address_unwatched"
                usdt.getOrDefault(list.usdtAddress) != list.usdtAddress -> "usdt_changed"
                contact in waiting -> "waiting_${waiting.getValue(contact).name.lowercase()}"
                list.invoice == null && canAddLightning -> LIGHTNING_READY
                // Not before Paykit answered for its fresh invoice, as it would refuse a third.
                list.earlierInvoice == null && canAddLightning && isOnOtherRail(list, goesToSpark) -> RAIL_CHANGED
                else -> null
            }
            reason?.let { contact to it }
        }.toMap()
    }

    // Whose list Paykit says needs new endpoints. The reason is for the log: a used list doesn't mean money arrived.
    private suspend fun waitingContacts(
        wallet: NativeWallet,
        lists: Map<String, PaykitContactList>,
    ): Map<String, ListWaitReason> {
        val undeliveredBeforeMs = clock.nowMs() - UNDELIVERED_PAUSE.inWholeMilliseconds
        return wallet.listsWaitingForEndpoints()
            .mapNotNull { waiting -> PubkyPublicKeyFormat.fromBytes(waiting.recipient)?.let { it to waiting.reason } }
            .filter { (contact, reason) ->
                // Paykit speaks of the last list it got, not of one still to be sent.
                val list = lists[contact]?.takeIf { it.isSent } ?: return@filter false
                reason != ListWaitReason.NOT_DELIVERED || list.madeAtMs <= undeliveredBeforeMs
            }
            .toMap()
    }

    private suspend fun paidLists(lists: Map<String, PaykitContactList>): PaidLists {
        val areUsed = addressReservationRepo.get().areUsed(lists.values.map { it.address })
        val reasons = mutableMapOf<String, String>()
        val unchecked = mutableSetOf<String>()
        lists.forEach { (contact, list) ->
            val isAddressPaid = areUsed[list.address]
            // Paykit may still hold the earlier one, and would get it back unchanged.
            val invoices = listOfNotNull(list.invoice, list.earlierInvoice).map { isPaid(it) }
            val isInvoicePaid = if (true in invoices) true else false.takeUnless { null in invoices }
            when {
                isAddressPaid == true -> reasons[contact] = ADDRESS_PAID
                isInvoicePaid == true -> reasons[contact] = "invoice_paid"
                isAddressPaid == null || isInvoicePaid == null -> unchecked += contact
            }
        }
        return PaidLists(reasons, unchecked)
    }

    // The activities never show where a payment went whose event the app lost, as when it ended in that moment. The
    // server does, with a request per address, so each is asked about once the app starts and then once a day. Where
    // [areNew], it is asked however long ago the last sync was: no contact gets an address that holds money.
    private suspend fun fundedLists(lists: Map<String, PaykitContactList>, areNew: Boolean = false): PaidLists {
        val nowMs = clock.nowMs()
        balanceChecks.keys.retainAll(record().lists.values.mapTo(mutableSetOf()) { it.address })
        val due = lists.values.map { it.address }.filter { address ->
            balanceChecks[address]?.let {
                it.isFunded || nowMs - it.atMs in 0 until BALANCE_MAX_AGE.inWholeMilliseconds
            } != true
        }
        val groups = due.chunked(BALANCES_AT_ONCE)
        val unasked = if (areNew) {
            groups.filterNot { askServer(it, nowMs) }
        } else {
            groups.dropWhile { isServerReachable() && askServer(it, nowMs) }
        }.flatten()
        return PaidLists(
            reasons = lists.filterValues { balanceChecks[it.address]?.isFunded == true }.mapValues { ADDRESS_PAID },
            unchecked = lists.filterValues { it.address in unasked }.keys,
        )
    }

    // False when the server can't be reached. The node then says no for every address, after a long wait.
    private suspend fun askServer(addresses: List<String>, nowMs: Long): Boolean {
        val repo = addressReservationRepo.get()
        val answers = coroutineScope { addresses.map { async { it to repo.isFunded(it) } }.awaitAll() }
        val isReachable = isServerReachable()
        answers.forEach { (address, isFunded) ->
            if (isFunded == true || (isFunded == false && isReachable)) {
                balanceChecks[address] = BalanceCheck(isFunded, nowMs)
            }
        }
        return isReachable
    }

    // A sync the clock shows as still to come is from before it was set back.
    private fun isServerReachable(): Boolean {
        val syncedAt = lightningRepo.get().lastOnchainSyncAt ?: return false
        return clock.now() in syncedAt..syncedAt + SYNC_MAX_AGE
    }

    // Null when it can't be told now.
    private suspend fun isPaid(invoice: PaykitListInvoice): Boolean? =
        activityRepo.get().getActivity(invoice.paymentHash).map { activity ->
            (activity as? Activity.Lightning)?.v1
                ?.let { it.txType == PaymentType.RECEIVED && it.status == PaymentState.SUCCEEDED } == true
        }.getOrNull()

    // Spark not being connected yet says nothing: its invoice is paid without the app.
    private fun isPayable(invoice: PaykitListInvoice): Boolean {
        if (invoice.channelIds.isEmpty()) return !sparkRepo.get().state.value.isExiting
        val channels = lightningRepo.get().getChannels() ?: return true
        return channels.any { it.channelId in invoice.channelIds }
    }

    // At once when Spark or a channel became ready since. The channels' inbound can move around the limit all the time.
    // An invoice that stays on the channels also moves to one more that is ready, which it doesn't name.
    private fun isOnOtherRail(list: PaykitContactList, goesToSpark: Boolean?): Boolean {
        val invoice = list.invoice ?: return false
        if (goesToSpark == null) return false
        if (goesToSpark == invoice.channelIds.isEmpty()) {
            return !goesToSpark && !invoice.rails.containsAll(rails() - SPARK)
        }
        return !invoice.rails.containsAll(rails()) ||
            clock.nowMs() - list.madeAtMs >= RAIL_PAUSE.inWholeMilliseconds
    }

    private fun rails(): List<String> = listOfNotNull(SPARK.takeIf { sparkRepo.get().canReceive() }) +
        lightningRepo.get().getChannels().orEmpty().filter { it.isChannelReady }.map { it.channelId }

    // Null when USDT is off, a failure while the USDT wallet can't tell.
    private suspend fun usdtAddress(): Result<String?> = runSuspendCatching {
        if (requests.get().isUsdtEnabled()) requests.get().usdtEndpoint().payload else null
    }

    // The [due] contacts who got none. It ends once one fails, after those who have their invoice by then.
    private suspend fun makeLists(
        open: OpenWallet,
        due: Map<String, String>,
        startWithdrawalEpoch: Long,
        isCurrent: (String) -> Boolean,
    ): Set<String> {
        val left = due.keys.toMutableSet()
        // Without Lightning now, a list would need another address as soon as Spark is there.
        if (left.isEmpty() || open.hasFailed || (!lightningRepo.get().canReceive() && isSparkConnecting())) return left
        backupRepo.get().awaitReservationImport()
        val usdt = usdtAddress()
        var waiting = due.keys.toList()
        val pending = LinkedHashMap<String, PaykitListInvoice?>()
        runSuspendCatching {
            while (waiting.isNotEmpty()) {
                // Only Spark makes several at once. The node makes one by one, and a payment would wait behind all of
                // them. A channel can take over from Spark at any time.
                val atOnce = if (lightningRepo.get().contactEndpointGoesToSpark() == true) INVOICES_AT_ONCE else 1
                if (atOnce == 1 && pending.isNotEmpty()) {
                    makeListBatch(open, pending, due, usdt, startWithdrawalEpoch, isCurrent, left)
                    pending.clear()
                }
                val group = waiting.take(atOnce)
                waiting = waiting.drop(atOnce)
                val invoices = invoices(
                    open,
                    due.filterKeys { it in group && isCurrent(it) && !isStopped(open, startWithdrawalEpoch) },
                )
                invoices.forEach { (contact, result) ->
                    result.onSuccess { invoice -> pending[contact] = invoice }
                }
                val failure = invoices.values.firstNotNullOfOrNull { it.exceptionOrNull() }
                if (atOnce == 1 || failure != null || waiting.isEmpty() || isStopped(open, startWithdrawalEpoch)) {
                    if (pending.isNotEmpty()) {
                        makeListBatch(open, pending, due, usdt, startWithdrawalEpoch, isCurrent, left)
                        pending.clear()
                    }
                }
                if (failure != null) throw failure
                if (isStopped(open, startWithdrawalEpoch)) break
            }
        }.onFailure {
            open.hasFailed = true
            warn("Failed to make a contact's payment list", it)
        }
        return left
    }

    private fun isSparkConnecting() =
        sparkRepo.get().state.value.run { isSupported && !isReady && !hasStartFailed && !isExiting }

    // Outside the lock, so that a removal waits for none of them.
    private suspend fun invoices(
        open: OpenWallet,
        due: Map<String, String>,
    ): Map<String, Result<PaykitListInvoice?>> {
        val kept = due.mapNotNull { (contact, reason) ->
            record().lists[contact]?.unknownInvoice(reason)?.let { contact to Result.success(it) }
        }.toMap()
        val others = due.keys - kept.keys
        val new = others.zip(newInvoices(open, others.size)).toMap()
        return due.mapValues { (contact, _) -> kept[contact] ?: new.getValue(contact) }
    }

    private class PendingBatch(
        val startWithdrawalEpoch: Long,
        val startRemovalEpoch: Long,
        val reused: Map<String, Pair<PaykitContactList, PaykitContactList>>,
        val needAddress: List<Triple<String, String, PaykitListInvoice?>>,
    )

    // The invoice is made first: one that fails takes no address. Address derivation runs outside [mutex] so removals,
    // sign-out, and wipe never wait behind a wave, and commits are fenced by open state, halts, and withdrawal epochs.
    private suspend fun makeListBatch(
        open: OpenWallet,
        invoices: Map<String, PaykitListInvoice?>,
        due: Map<String, String>,
        usdt: Result<String?>,
        startWithdrawalEpoch: Long,
        isCurrent: (String) -> Boolean,
        left: MutableSet<String>,
    ) {
        val batch = prepareListBatch(open, invoices, due, startWithdrawalEpoch, isCurrent, left) ?: return
        val allocated = allocateAddresses(open, batch) ?: return
        commitBatchLists(open, batch, allocated, usdt, isCurrent, left)
        if (allocated.size < batch.needAddress.size) noteRemovalPreemption(open, batch)
    }

    private suspend fun prepareListBatch(
        open: OpenWallet,
        invoices: Map<String, PaykitListInvoice?>,
        due: Map<String, String>,
        startWithdrawalEpoch: Long,
        isCurrent: (String) -> Boolean,
        left: MutableSet<String>,
    ): PendingBatch? = mutex.withLock {
        // In this order, as the end of a deletion of all contacts leaves none current before it halts no more.
        if (isStopped(open, startWithdrawalEpoch)) return@withLock null
        val startRemovalEpoch = removalEpoch.get()
        val currentLists = record().lists
        val reused = LinkedHashMap<String, Pair<PaykitContactList, PaykitContactList>>()
        val needAddress = mutableListOf<Triple<String, String, PaykitListInvoice?>>()
        val nowMs = clock.nowMs()
        for ((contact, invoice) in invoices) {
            val reason = due.getValue(contact)
            if (isCurrent(contact) && (invoice != null || reason !in STILL_PAYABLE)) {
                val before = currentLists[contact]
                val unsent = before?.takeIf { reason == RAIL_CHANGED && !it.isSent && !it.isHeld }
                if (unsent != null) {
                    reused[contact] = unsent to unsent.copy(invoice = invoice, madeAtMs = nowMs)
                } else {
                    needAddress += Triple(contact, reason, invoice)
                }
            }
        }
        if (needAddress.isEmpty()) {
            if (reused.isNotEmpty()) {
                giveAll(reused.mapValues { (_, entry) -> entry.second to false })
                left -= reused.keys
            }
            return@withLock null
        }
        PendingBatch(startWithdrawalEpoch, startRemovalEpoch, reused, needAddress)
    }

    private suspend fun allocateAddresses(
        open: OpenWallet,
        batch: PendingBatch,
    ): Map<String, Result<String>>? {
        val contacts = batch.needAddress.map { it.first }
        val canContinue = {
            !isStopped(open, batch.startWithdrawalEpoch) &&
                removalEpoch.get() == batch.startRemovalEpoch &&
                removalsInFlight.get() == 0
        }
        if (!canContinue()) {
            noteRemovalPreemption(open, batch)
            return null
        }
        return coroutineScope {
            val task = async {
                // Paykit takes no list with an address it was given before, also when nobody paid there.
                addressReservationRepo.get().newContactAddresses(
                    contacts = contacts,
                    isForList = true,
                    shouldContinue = canContinue,
                )
            }
            activeAllocation.set(task)
            if (!canContinue()) {
                noteRemovalPreemption(open, batch)
                task.cancel()
            }
            try {
                task.await()
            } catch (error: CancellationException) {
                if (!currentCoroutineContext().isActive) throw error
                null
            } finally {
                activeAllocation.compareAndSet(task, null)
            }
        }
    }

    private fun notePendingRemoval(open: OpenWallet, startWithdrawalEpoch: Long) {
        if (isStopped(open, startWithdrawalEpoch)) return
        preemptedWork.incrementAndGet()
        if (
            removalsInFlight.get() == 0 &&
            preemptedWork.getAndSet(0) > 0 &&
            !isStopped(open, startWithdrawalEpoch)
        ) {
            passes.update { it?.plus(1) }
        }
    }

    private fun noteRemovalPreemption(open: OpenWallet, batch: PendingBatch) {
        if (isStopped(open, batch.startWithdrawalEpoch)) return
        if (removalsInFlight.get() > 0) {
            notePendingRemoval(open, batch.startWithdrawalEpoch)
        } else if (removalEpoch.get() != batch.startRemovalEpoch) {
            passes.update { it?.plus(1) }
        }
    }

    private suspend fun commitBatchLists(
        open: OpenWallet,
        batch: PendingBatch,
        allocated: Map<String, Result<String>>,
        usdt: Result<String?>,
        isCurrent: (String) -> Boolean,
        left: MutableSet<String>,
    ) = mutex.withLock {
        if (isStopped(open, batch.startWithdrawalEpoch)) return@withLock
        val currentLists = record().lists
        val updated = LinkedHashMap<String, Pair<PaykitContactList, Boolean>>()
        val nowMs = clock.nowMs()
        batch.reused.forEach { (contact, entry) ->
            val (before, refreshed) = entry
            if (isCurrent(contact) && currentLists[contact] == before) {
                updated[contact] = refreshed to false
            }
        }
        val addressFailure = collectAllocatedLists(batch, allocated, currentLists, usdt, isCurrent, nowMs, updated)
        if (updated.isNotEmpty()) {
            giveAll(updated)
            left -= updated.keys
        }
        addressFailure?.let { throw it }
    }

    private fun collectAllocatedLists(
        batch: PendingBatch,
        allocated: Map<String, Result<String>>,
        currentLists: Map<String, PaykitContactList>,
        usdt: Result<String?>,
        isCurrent: (String) -> Boolean,
        nowMs: Long,
        updated: MutableMap<String, Pair<PaykitContactList, Boolean>>,
    ): Throwable? {
        var failure: Throwable? = null
        val iterator = batch.needAddress.iterator()
        while (iterator.hasNext() && failure == null) {
            val (contact, reason, invoice) = iterator.next()
            val result = allocated[contact] ?: break
            val error = result.exceptionOrNull()
            if (error != null) {
                failure = error
            } else if (isCurrent(contact)) {
                val before = currentLists[contact]
                val list = PaykitContactList(
                    address = result.getOrThrow(),
                    invoice = invoice,
                    usdtAddress = usdt.getOrDefault(before?.usdtAddress),
                    madeAtMs = nowMs,
                )
                updated[contact] = list to true
                Logger.info("Made a contact's new payment list for reason '$reason'", context = TAG)
            }
        }
        return failure
    }

    // Of a list nobody was told of yet. Whoever paid to its address before leaves the invoice as it is.
    private fun PaykitContactList.unknownInvoice(reason: String): PaykitListInvoice? =
        invoice?.takeIf { reason == ADDRESS_PAID && !isSent && !isGiven && isPayable(it) }

    // One that isn't [isNew] only takes the place of theirs, which a sign-out can have taken back meanwhile.
    private fun giveAll(entries: Map<String, Pair<PaykitContactList, Boolean>>) = change { record ->
        val lists = record.lists.toMutableMap()
        val paymentHashes = record.paymentHashes.toMutableMap()
        entries.forEach { (contact, entry) ->
            val (list, isNew) = entry
            if (!isNew && contact !in lists) return@forEach
            val paymentHash = setOfNotNull(list.invoice?.paymentHash)
            val hashes = paymentHashes[contact].orEmpty() - paymentHash + paymentHash
            val isGiven = list.isGiven || lists[contact]?.run { isSent || isGiven } == true
            lists[contact] = list.copy(isGiven = isGiven)
            paymentHashes[contact] = hashes.takeLast(MAX_PAYMENT_HASHES)
        }
        record.copy(lists = lists, paymentHashes = paymentHashes)
    }

    // Each is null while the wallet can't take Lightning, or when payers would find no way to it.
    private suspend fun newInvoices(open: OpenWallet, count: Int): List<Result<PaykitListInvoice?>> {
        val routes = routes()
        val rails = rails()
        if (!lightningRepo.get().canReceive() || open.routesWithoutHints == routes) {
            return List(count) { Result.success(null) }
        }
        val invoices = coroutineScope {
            List(count) { async { runSuspendCatching { newInvoice(rails) } } }.awaitAll()
        }
        // Once for all of them, as they come back in any order.
        if (invoices.any { it.isSuccess }) {
            open.routesWithoutHints = routes.takeIf { invoices.all { it.getOrNull() == null } }
        }
        return invoices
    }

    private suspend fun newInvoice(rails: List<String>): PaykitListInvoice? {
        val lightning = lightningRepo.get()
        val bolt11 = lightning.createInvoice(
            description = "",
            expirySeconds = INVOICE_EXPIRY.inWholeSeconds.toUInt(),
            isContactEndpoint = true,
        ).getOrThrow()
        val invoice = parseInvoice(bolt11)
        val paymentHash = invoice.paymentHash().lowercase()
        val hints = invoice.routeHints().flatten().map { it.shortChannelId }
        // The node's private channels can't be found without one. Spark's invoice needs none.
        val hasRoute = hints.isNotEmpty() || sparkRepo.get().madeInvoice(bolt11, paymentHash)
        if (!hasRoute) return null
        val channels = lightning.getChannels().orEmpty().filter { channel ->
            listOfNotNull(channel.inboundScidAlias, channel.shortChannelId).any { it in hints }
        }
        val expiresAt = (invoice.secondsSinceEpoch().safe() + invoice.expiryTimeSeconds().safe()).toLong().seconds
        return PaykitListInvoice(
            bolt11 = bolt11,
            paymentHash = paymentHash,
            expiresAtMs = expiresAt.inWholeMilliseconds,
            channelIds = channels.map { it.channelId },
            rails = rails,
        )
    }

    private fun routes(): Any =
        sparkRepo.get().state.value.isReady to lightningRepo.get().getChannels()?.map { it.channelId to it.isUsable }

    // A removed contact could pay the list they hold until it expires. One being saved again gets the next instead.
    private suspend fun repeatWithdrawals(open: OpenWallet, contacts: List<String>): Boolean =
        (record().withdrawing - contacts.toSet()).filterNot { isPaused(it) }.chunked(CONTACTS_AT_ONCE).count { group ->
            mutex.withLock {
                val owed = group.filter { it in record().withdrawing && !added.containsKey(it) && !isHalted() }
                withdraw(open.native, owed).size < owed.size
            }
        } > 0

    // Paykit goes on renewing the list of a contact another app of the user removed or blocked. What was read can lack
    // one who still is a contact, so the wallet has to say it too. Whether Paykit took any withdrawal.
    private suspend fun takeBackFromRemoved(open: OpenWallet, contacts: List<String>): Boolean {
        // The list made for a save that failed stays for the next one.
        val others = record().lists.filterValues { it.isSent || it.isGiven } - contacts.toSet()
        return others.keys.count { contact ->
            mutex.withLock {
                !isHalted() && contact in record().lists && !added.containsKey(contact) &&
                    isRemoved(open.native, contact) && withdraw(open.native, contact)
            }
        } > 0
    }

    // Before the feed is read to its end, the wallet doesn't know of a contact added in another app.
    private suspend fun isRemoved(wallet: NativeWallet, contact: String): Boolean {
        if (!requests.get().wasLastReadToEnd(wallet)) return false
        val kept = runSuspendCatching { wallet.keptPeer(peer(contact)) }
            .onFailure {
                if (it is WalletException.Closed) throw it
                warn("Failed to look up who holds a payment list", it)
            }
            .getOrNull()
        return kept == KeptPeer.NOT_KEPT || kept == KeptPeer.BLOCKED
    }

    private suspend fun withdraw(wallet: NativeWallet, contact: String): Boolean =
        withdraw(wallet, listOf(contact)).isEmpty()

    // Forgotten first, so a contact whose removal is cut short gets a new list. A failure stops no removal: the passes
    // that follow try again, until Paykit kept the withdrawal and delivers it by itself, as long as the wallet's store
    // is there. Returns what kept it from it.
    private suspend fun withdraw(wallet: NativeWallet, contacts: Collection<String>): Map<String, Throwable> {
        change { it.copy(lists = it.lists - contacts.toSet(), withdrawing = it.withdrawing + contacts) }
        val failures = queue(wallet, contacts) { ListCall.Withdraw(peer(it)) }
            .filterValues { requests.get().refusalCode(it) != WITHDRAWN_BEFORE }
        val withdrawn = contacts - failures.keys
        sendPauses.keys.removeAll(withdrawn.toSet())
        change { it.copy(withdrawing = it.withdrawing - withdrawn.toSet()) }
        failures.forEach { (contact, error) ->
            if (error is WalletException.Closed) throw error
            warn("Failed to withdraw a contact's payment list", error)
            pauseSending(contact)
        }
        return failures
    }

    // The next pass makes another. That they may hold the one before it stays noted, for when they are no contact.
    private fun dropRefused(contact: String) = change {
        val refused = it.lists[contact]?.takeIf { list -> list.isGiven }?.copy(isRefused = true)
        it.copy(lists = if (refused == null) it.lists - contact else it.lists + (contact to refused))
    }

    private fun peer(contact: String): ByteArray = checkNotNull(PubkyPublicKeyFormat.toBytes(contact))

    private fun record(): PaykitContactListsRecord = loaded().record

    private fun loaded(): Loaded = synchronized(recordLock) {
        loaded ?: runCatching { file.load() }
            // Without it every contact gets a new list, and the addresses are kept elsewhere.
            .onFailure { Logger.warn("Failed to read the contacts' payment lists", it, context = TAG) }
            .getOrDefault(PaykitContactListsRecord())
            .let { record -> Loaded(record).also { loaded = it } }
    }

    private fun change(edit: (PaykitContactListsRecord) -> PaykitContactListsRecord) = synchronized(recordLock) {
        file.withFile {
            val current = record()
            val changed = edit(current)
            if (changed == current) return@withFile
            file.save(changed)
            loaded = Loaded(changed)
        }
    }

    private fun warn(message: String, error: Throwable) = when (error) {
        is WalletException -> Logger.warn("$message: '${PaykitWalletService.describe(error)}'", context = TAG)
        else -> Logger.warn(message, error, context = TAG)
    }
}

/** What [PaykitContactLists] keeps, each by the contact's public key. */
@Serializable
data class PaykitContactListsRecord(
    /** The identity's app that sent the lists. */
    val appId: String? = null,
    /** The list each contact holds now. */
    val lists: Map<String, PaykitContactList> = emptyMap(),
    /** The payment hashes of the invoices each contact got, the latest last, kept after their list is gone. */
    val paymentHashes: Map<String, List<String>> = emptyMap(),
    /** Those whose list Paykit still has to withdraw, until one saved again got the next. */
    val withdrawing: Set<String> = emptySet(),
    /** Those who ever sent the app a list, also after they were removed. */
    val senders: Set<String> = emptySet(),
) {
    val hasLists: Boolean get() = lists.isNotEmpty() || withdrawing.isNotEmpty()
}

/** The one payment list a contact holds, made only for them. */
@Serializable
data class PaykitContactList(
    val address: String,
    val invoice: PaykitListInvoice? = null,
    val usdtAddress: String? = null,
    val madeAtMs: Long,
    /** Whether the wallet backup knows whose its address is. */
    val isBackedUp: Boolean = false,
    /** The one before [invoice], which Paykit may hold, until it answered for the list with [invoice]. */
    val earlierInvoice: PaykitListInvoice? = null,
    /** Whether Paykit kept it at a try that failed, so its invoice can't change any more. */
    val isHeld: Boolean = false,
    /** Whether Paykit took it, and so brings it to the contact. */
    val isSent: Boolean = false,
    /** Whether the contact may hold one all the same: the one before it, or this one since the first try to send it. */
    val isGiven: Boolean = false,
    /** Whether it can't go out any more, so it is replaced. */
    val isRefused: Boolean = false,
)

@Serializable
data class PaykitListInvoice(
    val bolt11: String,
    val paymentHash: String,
    val expiresAtMs: Long,
    /** The node's channels it can be paid through; none for an invoice Spark made. */
    val channelIds: List<String> = emptyList(),
    /** The ready channels when it was made, and Spark if it was ready. */
    val rails: List<String> = emptyList(),
)

/** Whom the user deleted from the contacts of [wallet]'s identity, see `PubkyStoreData.deletedContacts`. */
internal suspend fun PubkyStore.deletedContacts(wallet: NativeWallet): Set<String> =
    data.first().deletedContacts[PubkyPublicKeyFormat.fromBytes(wallet.identity())].orEmpty()

/** Whom this identity keeps as a contact and hasn't blocked, by public key. */
internal fun AllowList.contacts(): List<String> = peers
    .filter { peer -> peer.kept && deny.none { it.contentEquals(peer.pubky) } }
    .mapNotNull { PubkyPublicKeyFormat.fromBytes(it.pubky) }
