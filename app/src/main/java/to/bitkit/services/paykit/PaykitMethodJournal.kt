package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.OnchainSendInput
import java.io.File
import kotlin.time.Duration.Companion.minutes

/**
 * One payment Paykit asked the wallet's method to make, saved before anything is submitted so a lookup answers
 * `Pending`, never nothing, from the moment `pay` starts and across restarts.
 */
@Serializable
data class PaykitMethodAttempt(
    val attemptId: String,
    val endpoint: String,
    val payload: String,
    val amountValue: String,
    val rail: Rail,
    val createdAtMs: Long,
    val state: State = State.SUBMITTING,
    /** Why it ended unpaid, as the user is told; null when there is no more to say than that. */
    val failure: PaykitPaymentFailure? = null,
    /** The key of the request, or of the billing period of one, it pays; null when nobody asked for the payment. */
    val paysFor: String? = null,
    /** The key of who is paid, as lowercase hex. One saved by an older version doesn't say so. */
    val payee: String? = null,
    /** The key of who pays, as lowercase hex. One saved by an older version doesn't say so. */
    val payer: String? = null,
    /** The invoice paid, once known: the endpoint's own, or the one an LNURL gave. */
    val bolt11: String? = null,
    val paymentHash: String? = null,
    /** The Lightning wallet it left from, saved with the invoice right before; null until then. */
    val lightningRail: LightningRail? = null,
    /** Its invoice is saved, but the send to [lightningRail] was still being prepared, so nothing went out. */
    val awaitsLightningAdmission: Boolean = false,
    /** When the node last changed its record of an earlier try of the invoice, read right before the send. */
    val earlierNodeRecordMs: Long? = null,
    val preimage: String? = null,
    val txid: String? = null,
    /** Nothing of this on-chain payment was handed over yet. One saved by an older version doesn't say so. */
    val isUnsent: Boolean = false,
    val paidAtMs: Long? = null,
    /** The fee rate the user chose for an on-chain payment. */
    val satsPerVbyte: UInt? = null,
    /** An on-chain payment made from the spending balance. */
    val viaSpending: Boolean = false,
    /** The most an on-chain payment from spending may pay in fees, as the user reviewed it. */
    val spendingFeeCapSats: ULong? = null,
    /** The provider of the swap the user reviewed; null when Spark carries an on-chain payment from spending. */
    val swapProvider: String? = null,
    /** The most an on-chain payment from savings may pay in fees, as the user reviewed it. */
    val savingsFeeCapSats: ULong? = null,
    /** The most a Lightning payment may pay in routing fees; null for the wallet's own limit. */
    val lightningFeeCapMsats: ULong? = null,
    /** The coins the user picked for a payment from savings; null when the wallet picks them. */
    val coins: List<OnchainSendInput>? = null,
    /** A payment of everything in savings. */
    val sendMax: Boolean = false,
    val tags: List<String> = emptyList(),
    /** The transaction a hardware wallet signed for this payment, the only one it is ever made with. */
    val signedTransaction: PaykitSignedTransaction? = null,
    /** The most a USDT payment may pay in fees, in atomic units, as the user reviewed it. */
    val usdtFeeCap: ULong? = null,
    /** The USDT quote the user reviewed, the only one sent; null when the payment is quoted as it is made. */
    val usdtQuoteId: String? = null,
    /** The Pubky IDs of who pays and who is paid in USDT, saved before it is sent, as the proof signs them. */
    val usdtPayer: String? = null,
    val usdtPayee: String? = null,
    /** The USDT transfer sent, saved before it is sent. */
    val usdtTransferId: String? = null,
    /** The USDT proof's JSON once the transfer confirmed. */
    val usdtProofJson: String? = null,
    /** The record of the Allowance it was paid under, as hex; null for a payment the user made. */
    val allowance: String? = null,
    /** The user was told that this payment under an Allowance went through, which Paykit says only later. */
    val isToldPaid: Boolean = false,
) {
    /** The hash of the request it pays. */
    val requestHash: ByteArray? get() = paysFor?.let(PaykitIncomingRequest::requestHash)

    /** When the Billing Period it pays starts, in epoch milliseconds. */
    val periodStartsAt: ULong? get() = paysFor?.let(PaykitIncomingRequest::periodStartsAt)

    @Serializable
    enum class Rail { LIGHTNING, ONCHAIN, USDT }

    @Serializable
    enum class State {
        /** Saved before any submission; the rail may have been reached. */
        SUBMITTING,
        PAID,

        /** Definitively unpaid: the rail refused it before anything went out. */
        FAILED,
    }

    /**
     * Whether what is saved shows that nothing of it went out, unless its `pay` still runs: that saves what this goes
     * by before the payment leaves. A transaction a hardware wallet signed can be out from an earlier send, so only
     * its rail tells.
     */
    val isNeverSent: Boolean
        get() = state == State.SUBMITTING && when (rail) {
            Rail.LIGHTNING -> paymentHash == null || awaitsLightningAdmission
            Rail.ONCHAIN -> isUnsent && txid == null && signedTransaction == null
            Rail.USDT -> usdtTransferId == null
        }

    /** The bitcoin amount in whole sats, null for a fraction of a sat. */
    val sats: ULong? get() = PaykitBitcoin.sats(Amount(PaykitBitcoin.ASSET, amountValue))

    /** The bitcoin amount in millisats, null for a fraction of one. */
    val msats: ULong? get() = PaykitBitcoin.msats(Amount(PaykitBitcoin.ASSET, amountValue))
}

/** A JSON file next to the Paykit store, so it goes with the store when the store is deleted. */
class PaykitJsonFile<T>(
    private val file: File,
    private val serializer: KSerializer<T>,
    private val json: Json = Json { ignoreUnknownKeys = true },
    /** The store the file sits next to: a write takes its lock and lands only while it is there. */
    private val store: PaykitWalletStore? = null,
    /** Whether a write may land, as while the wallet that started it is still the open one. */
    val canWrite: () -> Boolean = { true },
    private val empty: () -> T,
) {
    /** What the file holds, read while no deletion of the store can take it away. */
    fun load(): T = withFile { if (file.exists()) json.decodeFromString(serializer, file.readText()) else empty() }

    /** Writes to a temporary file first, so a crash leaves the old content or the new one, never half of it. */
    fun save(value: T, canWrite: () -> Boolean = this.canWrite) {
        val guarded = {
            if (!canWrite()) throw PaykitWalletClosedError()
            write(value)
        }
        store?.writeFile(guarded) ?: guarded()
    }

    /**
     * Saves what [change] makes of the file, unless that is the same, and returns it. The file can't become the next
     * identity's in between.
     */
    fun update(canWrite: () -> Boolean = this.canWrite, change: (T) -> T): T = withFile {
        val current = load()
        change(current).also { if (it != current) save(it, canWrite) }
    }

    /** Runs [block], in which the file can't become the next identity's: for a write that goes by what was read. */
    fun <R> withFile(block: () -> R): R = if (store == null) block() else store.withFiles(block)

    private fun write(value: T) {
        file.parentFile?.mkdirs()
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.outputStream().use {
            it.write(json.encodeToString(serializer, value).encodeToByteArray())
            it.fd.sync()
        }
        check(temporary.renameTo(file)) { "Failed to replace '${file.name}'" }
    }
}

/** The method's attempts by Paykit attempt ID. Every write reaches the file before it returns. */
class PaykitMethodJournal(private val file: PaykitJsonFile<List<PaykitMethodAttempt>>) {
    companion object {
        private val RECENT = 1.minutes
    }

    private val lock = Any()

    /** The attempts being paid now. Kept here, as a payment can outlast the wallet that asked for it. */
    val running = PaykitRunningPays()

    private val _open = MutableStateFlow<Set<String>>(emptySet())

    /** The IDs of the attempts neither known paid nor unpaid, as of the last read or write. */
    val open: StateFlow<Set<String>> = _open.asStateFlow()

    private val _news = MutableStateFlow(PaykitPaymentNews())

    /** What happened around the payments since the app started. */
    val news: StateFlow<PaykitPaymentNews> = _news.asStateFlow()

    fun note(change: (PaykitPaymentNews) -> PaykitPaymentNews) = _news.update(change)

    fun attempt(attemptId: String): PaykitMethodAttempt? =
        synchronized(lock) { load().firstOrNull { it.attemptId == attemptId } }

    fun attempts(): List<PaykitMethodAttempt> = synchronized(lock) { load() }

    /**
     * The USDT payments begun within the last minute at [nowMs], without those that failed. One that went out is
     * confirmed within seconds, and only asking the network tells so.
     */
    fun recentUsdt(nowMs: Long): List<PaykitMethodAttempt> = attempts().filter {
        it.rail == PaykitMethodAttempt.Rail.USDT && it.state != PaykitMethodAttempt.State.FAILED &&
            nowMs - it.createdAtMs in 0 until RECENT.inWholeMilliseconds
    }

    private fun <T> writing(block: () -> T): T = synchronized(lock) { file.withFile(block) }

    private fun load(): List<PaykitMethodAttempt> = file.load().also(::follow)

    private fun save(attempts: List<PaykitMethodAttempt>, canWrite: () -> Boolean = file.canWrite) {
        file.save(attempts, canWrite)
        follow(attempts)
    }

    private fun follow(attempts: List<PaykitMethodAttempt>) = _open.update {
        attempts.filter { it.state == PaykitMethodAttempt.State.SUBMITTING }.map { it.attemptId }.toSet()
    }

    /**
     * Saves [attempt] unless one with its ID is saved already; returns the saved one and whether it is new. Throws once
     * its wallet isn't open any more, as [isWalletOpen] says: a payment can outlast its wallet, and the journal be the
     * next one's by then.
     */
    fun begin(
        attempt: PaykitMethodAttempt,
        isWalletOpen: () -> Boolean = { true },
    ): Pair<PaykitMethodAttempt, Boolean> = writing {
        val attempts = load()
        attempts.firstOrNull { it.attemptId == attempt.attemptId }?.let { return@writing it to false }
        save(attempts + attempt) { isWalletOpen() && file.canWrite() }
        attempt to true
    }

    /**
     * Ends those of the attempts [isAsked] for whose `pay` stopped before anything went out, as when the app ended
     * meanwhile. That needs no rail, so it can be told before the node runs. Once it is saved nothing can send them any
     * more, as a send is only made for an attempt that is still open.
     */
    fun endNeverSent(isAsked: (PaykitMethodAttempt) -> Boolean) = writing {
        val since = running.events()
        load().filter { it.isNeverSent && isAsked(it) && !running.isMoving(it.attemptId, since, ownCalls = 0) }
            .forEach { attempt -> update(attempt.attemptId) { it.copy(state = PaykitMethodAttempt.State.FAILED) } }
    }

    /**
     * Saves that [attemptId] is about to pay [bolt11] as [submission] says, once it is the only attempt that may: an
     * invoice is paid once, so a payment a rail shows of it is that of the one attempt that sent it. Throws
     * [PaykitRailNotSent] when another attempt paid it or still may.
     */
    fun claimInvoice(
        attemptId: String,
        bolt11: String,
        paymentHash: String,
        submission: PaykitLightningSubmission,
    ): PaykitMethodAttempt? = writing {
        endNeverSent { it.attemptId != attemptId && it.paymentHash.equals(paymentHash, ignoreCase = true) }
        val others = load().filter {
            it.attemptId != attemptId && it.state != PaykitMethodAttempt.State.FAILED &&
                it.paymentHash.equals(paymentHash, ignoreCase = true)
        }
        if (others.any { it.state == PaykitMethodAttempt.State.PAID }) {
            throw PaykitRailNotSent("invoice already paid", PaykitPaymentFailure.ALREADY_PAID)
        }
        if (others.isNotEmpty()) {
            throw PaykitRailNotSent("invoice being paid by another attempt", PaykitPaymentFailure.INVOICE_PENDING)
        }
        update(attemptId) {
            if (it.state != PaykitMethodAttempt.State.SUBMITTING) return@update it
            it.copy(
                bolt11 = bolt11,
                paymentHash = paymentHash,
                lightningRail = submission.rail,
                earlierNodeRecordMs = submission.nodeRecordMs,
                awaitsLightningAdmission = !submission.isLeaving,
            )
        }
    }

    /**
     * Whether the invoice of [paymentHash] was paid for another request or period than [paysFor], or without one. A
     * payment for none can't have one either that still may be paid, see [claimInvoice].
     */
    fun hasPaidInvoice(paymentHash: String, paysFor: String?): Boolean {
        // One that can't be ended still counts.
        runCatching { endNeverSent { it.paymentHash.equals(paymentHash, ignoreCase = true) } }
        return attempts().any {
            val isTaken = it.state == PaykitMethodAttempt.State.PAID ||
                paysFor == null && it.state == PaykitMethodAttempt.State.SUBMITTING
            isTaken && (it.paysFor == null || it.paysFor != paysFor) &&
                it.paymentHash.equals(paymentHash, ignoreCase = true)
        }
    }

    /** The attempts that paid the invoice of [paymentHash] or still may. */
    fun attemptsPaying(paymentHash: String): List<PaykitMethodAttempt> {
        // One that can't be ended still counts.
        runCatching { endNeverSent { it.paymentHash.equals(paymentHash, ignoreCase = true) } }
        return attempts().filter {
            it.state != PaykitMethodAttempt.State.FAILED && it.paymentHash.equals(paymentHash, ignoreCase = true)
        }
    }

    /** The attempt [signed] pays for: the one already paid with it, else the first still open. */
    fun attemptSettledBy(signed: PaykitSignedTransaction): PaykitMethodAttempt? {
        val holders = attempts().filter {
            it.state != PaykitMethodAttempt.State.FAILED &&
                it.signedTransaction?.txid.equals(signed.txid, ignoreCase = true)
        }
        return holders.firstOrNull { it.state == PaykitMethodAttempt.State.PAID } ?: holders.firstOrNull()
    }

    /** Whether the address [attempt] pays was paid, or may have been, for another request or billing period. */
    fun hasPaidAddress(attempt: PaykitMethodAttempt): Boolean {
        val script = PaykitBitcoin.script(attempt.payload)
        return attempts().any {
            it.rail == PaykitMethodAttempt.Rail.ONCHAIN && it.state != PaykitMethodAttempt.State.FAILED &&
                it.paysFor != null && it.paysFor != attempt.paysFor && PaykitBitcoin.script(it.payload) == script
        }
    }

    /** Writes an attempt that stays the same too: what is sent next needs to know that it can still be kept. */
    fun update(attemptId: String, change: (PaykitMethodAttempt) -> PaykitMethodAttempt): PaykitMethodAttempt? =
        writing {
            val attempts = load()
            val index = attempts.indexOfFirst { it.attemptId == attemptId }
            if (index < 0) return@writing null
            val changed = change(attempts[index])
            save(attempts.toMutableList().also { it[index] = changed })
            if (changed.state != attempts[index].state) {
                note { it.copy(results = it.results + (attemptId to changed.state)) }
            }
            changed
        }

    /**
     * Saves that [attemptId] was paid with the transaction [txid]. One a hardware wallet signed pays for one attempt,
     * so the attempt stays as it is when that paid for another already. It does too once it ended as failed, as the
     * transaction is another attempt's then, whatever an older look-up still found.
     */
    fun markPaidOnchain(attemptId: String, txid: String): PaykitMethodAttempt? = writing {
        val isTaken = load().any {
            it.attemptId != attemptId && it.state == PaykitMethodAttempt.State.PAID &&
                it.txid.equals(txid, ignoreCase = true)
        }
        update(attemptId) {
            val hasFailed = it.state == PaykitMethodAttempt.State.FAILED
            if (it.signedTransaction != null && (isTaken || hasFailed)) return@update it
            it.copy(txid = txid, state = PaykitMethodAttempt.State.PAID)
        }
    }

    /** Saves that the user was told that [attemptId] was paid. */
    fun noteToldPaid(attemptId: String) {
        update(attemptId) { it.copy(isToldPaid = true) }
    }
}

/** The attempts whose `pay` runs in this process, and when each last started or ended. */
class PaykitRunningPays {
    // Counted per call: a repeated `pay` never ends the mark of one still sending.
    private val counts = mutableMapOf<String, Int>()
    private val lastEvent = mutableMapOf<String, Long>()
    private val requests = mutableMapOf<String, PaykitReviewedRequest>()
    private val refused = mutableSetOf<String>()
    private var events = 0L

    @Synchronized
    fun start(attemptId: String, request: PaykitReviewedRequest? = null) {
        counts[attemptId] = (counts[attemptId] ?: 0) + 1
        lastEvent[attemptId] = ++events
        request?.let { requests[attemptId] = it }
    }

    @Synchronized
    fun end(attemptId: String) {
        val count = (counts[attemptId] ?: 0) - 1
        if (count > 0) {
            counts[attemptId] = count
        } else {
            counts.remove(attemptId)
            requests.remove(attemptId)
        }
        lastEvent[attemptId] = ++events
    }

    /**
     * Paykit answered its call for the attempt before the payment method began it. The method can still be told to pay
     * it, as when the app stood still, and begins it no more: what is staged by then is for another payment.
     */
    @Synchronized
    fun refuse(attemptId: String) {
        refused += attemptId
    }

    @Synchronized
    fun isRefused(attemptId: String): Boolean = attemptId in refused

    /** The requests and billing periods being paid now. */
    @Synchronized
    fun requests(): List<PaykitReviewedRequest> = requests.values.toList()

    /** The count of starts and ends so far, to pass to [isMoving]. */
    @Synchronized
    fun events(): Long = events

    /** Whether more than [ownCalls] pay the attempt now, or one started or ended after [since]. */
    @Synchronized
    fun isMoving(attemptId: String, since: Long, ownCalls: Int): Boolean =
        (counts[attemptId] ?: 0) > ownCalls || (lastEvent[attemptId] ?: 0L) > since

    /** Whether any attempt is paid now, or one started or ended after [since]. */
    @Synchronized
    fun isAnyMoving(since: Long): Boolean = counts.isNotEmpty() || events > since
}
