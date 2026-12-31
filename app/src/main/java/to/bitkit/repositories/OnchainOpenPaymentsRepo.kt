package to.bitkit.repositories

import com.synonym.bitkitcore.OnchainActivity
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.onchain.OnchainPendingBroadcastEntry
import to.bitkit.onchain.OnchainWalletNotOpen
import to.bitkit.onchain.OnchainWalletService
import to.bitkit.onchain.redacted
import to.bitkit.onchain.sameOnchainAddress
import to.bitkit.services.CoreService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A payment from Savings whose outcome is open: it can still go through, and nothing says that it did.
 *
 * @property txid Its newest transaction the wallet has a record of.
 * @property txids Every transaction of it that is known here, oldest first and in lower case. Its activity, contact
 * or proof can hang on an older one.
 * @property attempt The send journal's attempt while it is open, null for a payment known by its record alone.
 * @property isTransfer It moves the user's own money, to Spending or to a Spark exit, and pays no other person.
 * @property isPaidOtherwise The user made another payment instead.
 * @property isReplaced A newer payment with the same coins can go through or did, so only one of the two can. It takes
 * the wallet's records to tell: without them it is false.
 */
data class OnchainOpenPayment(
    val txid: String,
    val txids: List<String>,
    val state: State,
    val attempt: OnchainSendAttempt? = null,
    val isTransfer: Boolean = false,
    val isPaidOtherwise: Boolean = false,
    val isReplaced: Boolean = false,
) {
    /** [DROPPED]: the network lost it and its coins are spendable again. [UNKNOWN] says nothing about it. */
    enum class State { UNKNOWN, DROPPED }
}

/** What the cache keeps of an [OnchainOpenPayment], on this phone only. */
@Serializable
data class StoredOnchainOpenPayment(
    val txids: List<String>,
    val isPaidOtherwise: Boolean = false,
    /** The newer payment the user made with the same coins, in every version that is known. */
    val replacedByTxids: List<String> = emptyList(),
)

/**
 * A payment request that is left to the user. On this phone only.
 *
 * @property txid The payment that was open when an allowance left the request to the user.
 * @property isUnmarked The mark for it could not be set at Paykit, so only this keeps an allowance from paying it.
 */
@Serializable
data class HeldPaymentRequest(
    val requestId: PaykitPaymentRequestId,
    val txid: String? = null,
    val isUnmarked: Boolean = false,
)

/**
 * A payment request whose payment [txids] the user replaced by [byTxid], so its proof can name a transaction that never
 * confirms. On this phone only.
 */
@Serializable
data class ReplacedPaymentRequest(val requestId: PaykitPaymentRequestId, val txids: List<String>, val byTxid: String)

/** The records that tell which payments are open could not be read. */
class OnchainOpenPaymentsUnreadable : AppError("The open payments cannot be read")

/** Whom an open payment is to, as far as this phone knows. The contacts are public keys. */
data class OnchainOpenPaymentRecipient(
    val requests: List<PaykitPaymentRequestId>,
    val addresses: List<String>,
    val contacts: List<String>,
)

/** What is known of a payment that is about to be made. Each part can be missing. */
data class OnchainPaymentEvidence(
    val address: String? = null,
    val contactPublicKey: String? = null,
    val requestId: PaykitPaymentRequestId? = null,
)

/** Whether a new payment may be for the same thing as an open one. */
sealed interface OnchainOpenPaymentConflict {
    /** No payment to a person is open. */
    data object None : OnchainOpenPaymentConflict

    /** Every open payment is to somebody else. */
    data object Other : OnchainOpenPaymentConflict

    /** Nothing tells whether [payment] is to the same person. */
    data class Unknown(val payment: OnchainOpenPayment) : OnchainOpenPaymentConflict
    data class Same(val payment: OnchainOpenPayment) : OnchainOpenPaymentConflict
}

/** The payments from Savings whose outcome is open: the send journal's attempt and the wallet's broadcast records. */
@Singleton
@Suppress("TooManyFunctions")
class OnchainOpenPaymentsRepo @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val onchainWallet: OnchainWalletService,
    private val attemptStore: OnchainSendAttemptStore,
    private val proofStore: PaykitPaymentProofStore,
    private val coreService: CoreService,
    private val cacheStore: CacheStore,
    private val lightningRepo: LightningRepo,
) {
    companion object {
        private const val TAG = "OnchainOpenPaymentsRepo"
    }

    /** The Spark exit of a wallet, read from its stores; null when it cannot be read. */
    internal var sparkExit: (Int) -> SparkExitFundingRelease.Exit? = SparkExitFundingRelease::storedExit

    private val scope = appScope(bgDispatcher, TAG)
    private val turn = Mutex()

    @Volatile
    private var isLoaded = false

    private val _openPayments = MutableStateFlow<List<OnchainOpenPayment>>(emptyList())

    /** One element per payment, oldest first, the open attempt last. */
    val openPayments: StateFlow<List<OnchainOpenPayment>> = _openPayments.asStateFlow()

    /** Follows the wallet and the send journal. To be called once, at the app's start. */
    fun start() {
        scope.launch {
            merge(onchainWallet.drains, attemptStore.backupStateVersion.map { }).conflate().collect {
                runSuspendCatching { refresh() }
                    .onFailure { Logger.warn("Failed to read the open payments: ${redacted(it)}", context = TAG) }
            }
        }
        // A wipe, a restore and a new wallet clear the stored copy
        scope.launch {
            cacheStore.data.map { it.openPayments }.distinctUntilChanged().collect { dropForgotten() }
        }
    }

    private suspend fun dropForgotten() = turn.withLock {
        val stored = cacheStore.data.first().openPayments
        _openPayments.update { payments -> payments.filter { payment -> stored.any { it.isOf(payment.txids) } } }
    }

    /**
     * Reads the list again. While the wallet's records or the journal cannot be read, the last list stays. Returns
     * whether a payment no user sees can rely on it: the journal could be read, the list is stored, and it was read
     * with the wallet's records, now or, when no payment in it has a note of a newer one, at any time before.
     */
    suspend fun refresh(): Boolean = withContext(bgDispatcher) {
        turn.withLock {
            // Taken before anything is read: a wipe does not wait for this
            val isSameWallet = lightningRepo.notWipedSinceNow()
            val cached = cacheStore.data.first()
            val stored = cached.openPayments
            val journal = runSuspendCatching { attemptStore.current() }
                .onFailure { Logger.warn("Failed to read the open send: ${redacted(it)}", context = TAG) }
            val attempt = journal.getOrNull()?.takeIf { it.isUnresolved && it.versions.isNotEmpty() }
            val entries = runSuspendCatching { onchainWallet.pendingBroadcasts() }
                .onFailure {
                    if (it is OnchainWalletNotOpen) return@onFailure
                    Logger.warn("Failed to read the broadcast records: ${redacted(it)}", context = TAG)
                }
                .getOrNull()
            val isComplete = entries != null && journal.isSuccess
            val found = if (entries != null && journal.isSuccess) {
                read(entries, attempt, stored)
            } else {
                kept(stored, attempt, isJournalRead = journal.isSuccess)
            }
            val read = found.map { withNotes(it, stored, entries, journal) }
            val payments = read.map { it.first }
            // What a wipe, a restore or a new wallet cleared in between stays cleared
            var isCurrent = true
            cacheStore.update { data ->
                isCurrent = isSameWallet() && data.openPayments == stored &&
                    data.isOpenPaymentsRead == cached.isOpenPaymentsRead
                if (!isCurrent) return@update data
                val copies = read.map { (it, replacedBy) ->
                    StoredOnchainOpenPayment(it.txids, it.isPaidOtherwise, replacedBy)
                }
                data.copy(openPayments = copies, isOpenPaymentsRead = data.isOpenPaymentsRead || isComplete)
            }
            if (!isCurrent) return@withLock false
            _openPayments.update { payments }
            isLoaded = true
            isComplete ||
                (journal.isSuccess && cached.isOpenPaymentsRead && read.all { (_, replacedBy) -> replacedBy.isEmpty() })
        }
    }

    /** The open payments by the wallet's records of now. Throws when these cannot be read. */
    suspend fun readNow(): List<OnchainOpenPayment> = withContext(bgDispatcher) {
        // Asked for itself, as the last list is kept without them
        onchainWallet.pendingBroadcasts()
        // Once more when the stored copy changed under the first read
        if (!refresh() && !refresh()) throw OnchainOpenPaymentsUnreadable()
        openPayments.value
    }

    /** Whether the wallet's record of the transaction [txid] says that the network lost it. */
    suspend fun isDropped(txid: String): Boolean = withContext(bgDispatcher) {
        onchainWallet.pendingBroadcasts().any {
            it.txid.equals(txid, ignoreCase = true) && it.state == OnchainPendingBroadcastEntry.State.DROPPED
        }
    }

    /**
     * Whether [payment] may be for the same thing as an open payment, from what is stored on this phone: it asks no
     * server and waits for no wallet. Of several open payments the newest one with the clearest answer counts. An
     * invoice, its payee, an amount and a note say nothing about the person.
     */
    suspend fun openPaymentConflict(payment: OnchainPaymentEvidence): OnchainOpenPaymentConflict =
        withContext(bgDispatcher) {
            if (!isLoaded) refresh()
            conflictOf(payment) { runSuspendCatching { proofStore.load() }.getOrDefault(emptyList()) }
        }

    private suspend fun conflictOf(
        payment: OnchainPaymentEvidence,
        loadProofs: suspend () -> List<PendingPaykitPaymentProof>,
    ): OnchainOpenPaymentConflict {
        val open = openPayments.value.filterNot { it.isTransfer || it.isReplaced }.reversed()
        if (open.isEmpty()) return OnchainOpenPaymentConflict.None
        // Only the proofs stored here: the SDK, which holds the delivered ones, can make a caller wait
        val proofs = loadProofs()
        val answers = open.map { compare(payment, it, proofs) }
        return answers.firstOrNull { it is OnchainOpenPaymentConflict.Same }
            ?: answers.firstOrNull { it is OnchainOpenPaymentConflict.Unknown }
            ?: OnchainOpenPaymentConflict.Other
    }

    /** The dropped payments to the person of [payment] whose send is closed, the newest first. */
    suspend fun droppedToSame(payment: OnchainPaymentEvidence): List<OnchainOpenPayment> = withContext(bgDispatcher) {
        val proofs = runSuspendCatching { proofStore.load() }.getOrDefault(emptyList())
        openPayments.value.reversed().filter {
            it.state == OnchainOpenPayment.State.DROPPED && it.attempt == null && !it.isTransfer && !it.isReplaced &&
                compare(payment, it, proofs) is OnchainOpenPaymentConflict.Same
        }
    }

    /**
     * [openPaymentConflict] for a payment no user sees, from records read now. Fails when the list cannot be relied on,
     * see [refresh], or when what tells to whom an open payment went cannot be read.
     */
    suspend fun unattendedPaymentConflict(payment: OnchainPaymentEvidence): Result<OnchainOpenPaymentConflict> =
        withContext(bgDispatcher) {
            runSuspendCatching {
                if (!refresh()) throw OnchainOpenPaymentsUnreadable()
                conflictOf(payment) {
                    // Read once more by the comparison, which takes what it cannot read for nothing
                    openPayments.value.forEach { coreService.activity.onchainActivitiesByTxId(it.txids) }
                    proofStore.load()
                }
            }
        }

    /** Notes that the allowance left [requestId] to the user as [payment] was open. The latest note counts. */
    suspend fun noteHeldRequest(requestId: PaykitPaymentRequestId, payment: OnchainOpenPayment) = cacheStore.update {
        val others = it.heldRequests.filterNot { held -> held.requestId == requestId }
        it.copy(heldRequests = others + HeldPaymentRequest(requestId, payment.txid))
    }

    /** Notes that [requestId] is left to the user, for the time until Paykit can mark it. */
    suspend fun noteUnmarkedRequest(requestId: PaykitPaymentRequestId) = cacheStore.update {
        val (known, others) = it.heldRequests.partition { held -> held.requestId == requestId }
        it.copy(heldRequests = others + HeldPaymentRequest(requestId, known.firstOrNull()?.txid, isUnmarked = true))
    }

    /** Takes back [noteUnmarkedRequest]. The payment an allowance held the request for stays noted. */
    suspend fun forgetUnmarkedRequest(requestId: PaykitPaymentRequestId) = cacheStore.update { data ->
        val held = data.heldRequests.map { if (it.requestId == requestId) it.copy(isUnmarked = false) else it }
        data.copy(heldRequests = held.filter { it.isUnmarked || it.txid != null })
    }

    /** Whether [requestId] was left to the user while Paykit could not mark it. */
    suspend fun isUnmarkedRequest(requestId: PaykitPaymentRequestId): Boolean =
        cacheStore.data.first().heldRequests.any { it.requestId == requestId && it.isUnmarked }

    /** The payment that was open when the allowance left [requestId] to the user, null when there is no note. */
    suspend fun heldRequestTxid(requestId: PaykitPaymentRequestId): String? =
        cacheStore.data.first().heldRequests.find { it.requestId == requestId }?.txid

    /**
     * Forgets the notes of requests that are no longer [pending]. One Paykit could not mark stays until its request is
     * known as [ended]: a request that is only being paid is not pending, and can be open again.
     */
    suspend fun keepHeldRequests(pending: Set<PaykitPaymentRequestId>, ended: Set<PaykitPaymentRequestId>) {
        fun isKept(held: HeldPaymentRequest) =
            if (held.isUnmarked) held.requestId !in ended else held.requestId in pending
        if (cacheStore.data.first().heldRequests.all(::isKept)) return
        cacheStore.update { data -> data.copy(heldRequests = data.heldRequests.filter(::isKept)) }
    }

    private suspend fun compare(
        new: OnchainPaymentEvidence,
        open: OnchainOpenPayment,
        proofs: List<PendingPaykitPaymentProof>,
    ): OnchainOpenPaymentConflict {
        val known = recipientOf(open, proofs)
        val isSameRequest = new.requestId != null && new.requestId in known.requests
        val isSameContact = known.contacts.any { PubkyPublicKeyFormat.matches(it, new.contactPublicKey) }
        return when {
            isSameRequest || isSameContact || known.isAt(new.address) -> OnchainOpenPaymentConflict.Same(open)
            new.contactPublicKey.isNullOrBlank() || known.contacts.isEmpty() -> OnchainOpenPaymentConflict.Unknown(open)
            else -> OnchainOpenPaymentConflict.Other
        }
    }

    suspend fun recipientOf(payment: OnchainOpenPayment): OnchainOpenPaymentRecipient = withContext(bgDispatcher) {
        recipientOf(payment, runSuspendCatching { proofStore.load() }.getOrDefault(emptyList()))
    }

    private suspend fun recipientOf(
        payment: OnchainOpenPayment,
        proofs: List<PendingPaykitPaymentProof>,
    ): OnchainOpenPaymentRecipient {
        val attempt = payment.attempt
        val activities = activitiesOf(payment.txids)
        val own = proofs.filter { it.kind == PaykitPaymentProofKind.Onchain && it.namesOneOf(payment.txids) }
        val requests = own.map { it.requestId } + listOfNotNull(attempt?.requestId)
        val contacts = activities.mapNotNull { it.contact } + requests.map { it.counterparty } +
            listOfNotNull((attempt?.backupFollowup?.contact as? JsonPrimitive)?.contentOrNull)
        return OnchainOpenPaymentRecipient(
            requests = requests,
            addresses = activities.map { it.address } + own.mapNotNull { it.onchainAddress } +
                listOfNotNull(attempt?.address),
            contacts = contacts.filter { it.isNotBlank() },
        )
    }

    /**
     * The newest open payment that its activity or its attempt calls a transfer. One that only pays the address of a
     * Spark exit is no transfer to Spending.
     */
    suspend fun openTransfer(): OnchainOpenPayment? = withContext(bgDispatcher) {
        if (!isLoaded) refresh()
        openPayments.value.filter { it.isTransfer }.reversed().firstOrNull { payment ->
            payment.attempt?.isTransfer == true || activitiesOf(payment.txids).any { it.isTransfer }
        }
    }

    /**
     * Notes at the open payment with [txids] whether the user made another payment instead. True when that was not
     * noted so before.
     */
    suspend fun markPaidOtherwise(
        txids: List<String>,
        isPaidOtherwise: Boolean = true,
    ): Boolean = withContext(bgDispatcher) {
        turn.withLock {
            var isChanged = false
            cacheStore.update { data ->
                isChanged = data.openPayments.any { it.isOf(txids) && it.isPaidOtherwise != isPaidOtherwise }
                val marked = data.openPayments.map {
                    if (it.isOf(txids)) it.copy(isPaidOtherwise = isPaidOtherwise) else it
                }
                data.copy(openPayments = marked)
            }
            _openPayments.update { payments ->
                payments.map { payment ->
                    if (payment.txids.any { it in txids }) payment.copy(isPaidOtherwise = isPaidOtherwise) else payment
                }
            }
            isChanged
        }
    }

    /**
     * Notes at the open payment with [txids] that [byTxid], which is being prepared, spends its coins. It counts once
     * the journal or the wallet has [byTxid], and is forgotten when that ends before.
     */
    suspend fun markReplaced(txids: List<String>, byTxid: String) = withContext(bgDispatcher) {
        turn.withLock {
            cacheStore.update { data ->
                val marked = data.openPayments.map {
                    if (it.isOf(txids)) it.copy(replacedByTxids = listOf(byTxid.lowercase())) else it
                }
                data.copy(openPayments = marked)
            }
        }
    }

    /** Notes that the payment [txids] of [requestId] is replaced by [byTxid]. The latest note of a request counts. */
    suspend fun noteReplacedRequest(requestId: PaykitPaymentRequestId, txids: List<String>, byTxid: String) =
        cacheStore.update {
            val others = it.replacedRequests.filterNot { note -> note.requestId == requestId }
            it.copy(replacedRequests = others + ReplacedPaymentRequest(requestId, txids, byTxid.lowercase()))
        }

    // With the versions of the newer payment that replaces it, as far as the note of that is still true
    private fun withNotes(
        payment: OnchainOpenPayment,
        stored: List<StoredOnchainOpenPayment>,
        entries: List<OnchainPendingBroadcastEntry>?,
        journal: Result<OnchainSendAttempt?>,
    ): Pair<OnchainOpenPayment, List<String>> {
        val versions = journal.getOrNull()?.versions
        val noted = stored.findLast { it.replacedByTxids.isNotEmpty() && it.isOf(payment.txids) }
            ?.replacedByTxids.orEmpty()
        val journaled = versions.orEmpty().takeIf { own -> own.any { it in noted } }.orEmpty()
        val replacedBy = (noted + journaled).distinct()
        val records = recordsOf(replacedBy, entries.orEmpty())
        // One that neither the wallet nor the journal has was never sent. One only the journal has can be out
        val isKnown = records.isNotEmpty() || journaled.isNotEmpty()
        val isOut = records.isEmpty() || records.any { it.state != OnchainPendingBroadcastEntry.State.DROPPED }
        // While a send is prepared, the note can name the transaction it is about to get
        val isPreparing = versions?.isEmpty() == true
        val isRead = entries != null && journal.isSuccess
        return payment.copy(
            isPaidOtherwise = stored.any { it.isPaidOtherwise && it.isOf(payment.txids) },
            isReplaced = entries != null && isKnown && isOut,
        ) to replacedBy.takeIf { isKnown || isPreparing || !isRead }.orEmpty()
    }

    // Of the transactions themselves and of their fee bumps
    private fun recordsOf(
        txids: List<String>,
        entries: List<OnchainPendingBroadcastEntry>,
    ): List<OnchainPendingBroadcastEntry> {
        val replaced = entries.associate { it.txid to it.replacesTxid }
        return entries.filter { entry ->
            generateSequence(entry.txid) { replaced[it] }.take(entries.size + 1).any { it in txids }
        }
    }

    // The last list, or the stored one before the first read, with the journal's attempt as it is now
    private suspend fun kept(
        stored: List<StoredOnchainOpenPayment>,
        attempt: OnchainSendAttempt?,
        isJournalRead: Boolean,
    ): List<OnchainOpenPayment> {
        val last = openPayments.value
        val payments = stored.filter { it.txids.isNotEmpty() }.map { record ->
            val known = last.find { record.isOf(it.txids) }
            // An attempt the journal has closed cannot be retried. An open one is put back below
            known?.copy(attempt = known.attempt.takeUnless { isJournalRead }) ?: OnchainOpenPayment(
                txid = record.txids.last(),
                txids = record.txids,
                state = OnchainOpenPayment.State.UNKNOWN,
                isTransfer = isTransfer(record.txids, attempt = null),
            )
        }
        if (attempt == null) return payments
        val (own, others) = payments.partition { payment -> payment.txids.any { it in attempt.versions } }
        val known = own.lastOrNull()
        return others + OnchainOpenPayment(
            txid = known?.txid ?: attempt.versions.last(),
            txids = (own.flatMap { it.txids } + attempt.versions).distinct(),
            state = known?.state ?: OnchainOpenPayment.State.UNKNOWN,
            attempt = attempt,
            isTransfer = isTransfer(attempt.versions, attempt),
        )
    }

    private suspend fun read(
        entries: List<OnchainPendingBroadcastEntry>,
        attempt: OnchainSendAttempt?,
        stored: List<StoredOnchainOpenPayment>,
    ): List<OnchainOpenPayment> {
        val byTxid = entries.associateBy { it.txid }
        val versions = attempt?.versions.orEmpty()
        // What each version replaced: as the wallet's records name it, else the one before it in the journal
        val replaced = versions.zipWithNext { older, newer -> newer to older }.toMap() +
            entries.mapNotNull { entry -> entry.replacesTxid?.let { entry.txid to it } }

        // A version after all the ones before it, as far as they are known
        fun chainOf(txid: String): List<String> =
            generateSequence(txid) { replaced[it] }.take(replaced.size + 1).toList().reversed()

        val open = entries.filter { entry ->
            val isPayment = entry.kind != OnchainPendingBroadcastEntry.Kind.CPFP &&
                entry.state != OnchainPendingBroadcastEntry.State.ACCEPTED
            // While a server lists a version before it, that one is the payment
            val isBumpOfAccepted = entry.kind == OnchainPendingBroadcastEntry.Kind.FEE_BUMP &&
                entry.state == OnchainPendingBroadcastEntry.State.UNKNOWN &&
                chainOf(entry.txid).any { byTxid[it]?.state == OnchainPendingBroadcastEntry.State.ACCEPTED }
            isPayment && !isBumpOfAccepted && entry.txid != attempt?.releaseTxid?.lowercase()
        }.map { it.txid }
        val parts = listOfNotNull(versions.ifEmpty { null }) + open.map { listOf(it) }
        val payments = groupVersions(parts, stored, ::chainOf)
        val own = payments.firstOrNull().takeIf { attempt != null }
        val others = payments.drop(if (own == null) 0 else 1).mapNotNull { txids ->
            val newest = byTxid.getValue(txids.last { it in open })
            if (paysOwnWallet(newest)) return@mapNotNull null
            OnchainOpenPayment(newest.txid, txids, newest.openState(), isTransfer = isTransfer(txids, null))
        }
        if (attempt == null || own == null) return others
        val newest = own.reversed().firstNotNullOfOrNull { byTxid[it] }
        return others + OnchainOpenPayment(
            txid = newest?.txid ?: own.last(),
            txids = own,
            state = newest?.openState() ?: OnchainOpenPayment.State.UNKNOWN,
            attempt = attempt,
            isTransfer = isTransfer(own, attempt),
        )
    }

    // The versions of each payment, the newest last. The stored copy links the ones around a version whose record the
    // wallet no longer has.
    private fun groupVersions(
        parts: List<List<String>>,
        stored: List<StoredOnchainOpenPayment>,
        chainOf: (String) -> List<String>,
    ): List<List<String>> {
        val groups = mutableListOf<LinkedHashSet<String>>()
        for (part in parts) {
            val chain = part.flatMap(chainOf)
            val known = stored.filter { it.isOf(chain) }.flatMap { it.txids }
            val txids = (known + chain).flatMap(chainOf)
            val linked = groups.filter { group -> txids.any { it in group } }
            val group = linked.firstOrNull() ?: LinkedHashSet<String>().also { groups += it }
            linked.drop(1).forEach { other ->
                group += other
                groups.removeAll { it === other }
            }
            group += txids
        }
        return groups.map { it.toList() }
    }

    // A cancel, or another payment to an own address: the wallet loses the fee and nothing else
    private suspend fun paysOwnWallet(entry: OnchainPendingBroadcastEntry): Boolean {
        val details = runSuspendCatching { coreService.activity.storedOnchainTransaction(entry.txid) }.getOrNull()
        return details?.netSats == -entry.feeSats.toLong()
    }

    // An exit that cannot be read marks nothing: the payment is compared with a person then
    private suspend fun isTransfer(txids: List<String>, attempt: OnchainSendAttempt?): Boolean {
        if (attempt?.isTransfer == true) return true
        val activities = activitiesOf(txids)
        if (activities.any { it.isTransfer }) return true
        val exit = sparkExit(attempt?.walletIndex ?: 0) ?: return false
        return (activities.map { it.address } + listOfNotNull(attempt?.address))
            .any { SparkExitFundingRelease.isFundingAddress(it, exit) }
    }

    private suspend fun activitiesOf(txids: List<String>): List<OnchainActivity> =
        runSuspendCatching { coreService.activity.onchainActivitiesByTxId(txids).values.toList() }
            .getOrDefault(emptyList())

    private fun OnchainPendingBroadcastEntry.openState() = when (state) {
        OnchainPendingBroadcastEntry.State.DROPPED -> OnchainOpenPayment.State.DROPPED
        else -> OnchainOpenPayment.State.UNKNOWN
    }

    private fun StoredOnchainOpenPayment.isOf(txids: List<String>) = this.txids.any { it in txids }

    private val OnchainSendAttempt.versions: List<String>
        get() = candidateTxids.ifEmpty { listOfNotNull(txid) }.map { it.lowercase() }.distinct()
}

/** Whether one of the addresses is [address]. */
internal fun OnchainOpenPaymentRecipient.isAt(address: String?): Boolean =
    !address.isNullOrBlank() && addresses.any { sameOnchainAddress(it, address) }

/** Whether the proof is of a payment with one of these transactions. */
internal fun PendingPaykitPaymentProof.namesOneOf(txids: List<String>): Boolean =
    txids.any { it.equals(proofData ?: paymentIdentifier, ignoreCase = true) }
