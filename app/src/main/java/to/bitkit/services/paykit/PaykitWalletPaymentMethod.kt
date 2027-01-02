package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.EndpointCandidate
import com.synonym.paykit.EndpointSource
import com.synonym.paykit.EndpointSupport
import com.synonym.paykit.MethodDeclaration
import com.synonym.paykit.MethodException
import com.synonym.paykit.MethodHandoff
import com.synonym.paykit.MethodOutcome
import com.synonym.paykit.MethodPayment
import com.synonym.paykit.MethodProof
import com.synonym.paykit.MethodTransfer
import com.synonym.paykit.PaidFor
import com.synonym.paykit.PaymentMethod
import com.synonym.paykit.SelectedEndpoints
import com.synonym.paykit.UndecidedEndpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import org.lightningdevkit.ldknode.OutPoint
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.safe
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.SignedTransactionId
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/** The wallet's rails as the Paykit payment method uses them. The non-suspend reads answer from local state only. */
interface PaykitPaymentRails {
    /**
     * Whether the node runs. While it doesn't, no payment is made but one Spark alone can pay, and none is judged but
     * one Spark shows as paid.
     */
    fun isNodeRunning(): Boolean

    /**
     * Whether Spark alone can pay [sats] to a BOLT11 invoice while the node isn't running, so the payment needn't wait
     * for the node. False once the node runs, and whenever it can't be told, see [LightningRepo.canPayWithSparkAlone].
     */
    fun canPayWithSparkAlone(bolt11: String, sats: ULong): Boolean

    /**
     * Emits when the node starts and when a payment ended or a transaction changed, which may tell how an attempt still
     * open ended.
     */
    val paymentChanges: Flow<Unit>

    /** What each rail can send now, read from a cache with no network. */
    fun spendableSats(): PaykitSpendable

    /** The choice the user made for the payment Paykit is about to make, if one is staged. */
    fun stagedPlan(): PaykitPaymentPlan?

    /**
     * The attempt that pays the staged [plan] is saved, which Paykit's answer doesn't always name. False when another
     * one pays it, or it is no longer staged: then nothing may be sent.
     */
    fun began(plan: PaykitPaymentPlan, attemptId: String): Boolean

    /** Set while Paykit only asks where a payment would go, before the user made that choice. Nothing is paid then. */
    fun preview(): PaykitPreview?

    /** About what [amount] in another currency is in sats at this wallet's own rate; null when unknown. Never paid. */
    fun estimatedSats(amount: Amount): ULong?

    /** The payment hash of a BOLT11 invoice, lowercase hex, read locally; null for a malformed one. */
    fun paymentHash(bolt11: String): String?

    /**
     * Why this wallet can't pay [amountMsats] to a BOLT11 invoice, as far as it can tell without asking anyone; null
     * when it can. Without an amount only the rest is checked.
     */
    fun invoiceRefusal(bolt11: String, amountMsats: ULong?): PaykitPaymentFailure?

    /**
     * The invoice an LNURL-pay endpoint gives for [amountMsats]. An amount outside its limits asks for none. [comment]
     * goes along as far as the endpoint takes one, and shows on the payment. Asked for before Paykit is told to pay.
     */
    suspend fun invoice(lnurl: String, amountMsats: ULong, comment: String? = null): String

    /**
     * Submits the invoice for at most [maxRoutingFeeMsats] in routing fees, or the wallet's own limit when null, and
     * sets [tags] on its activity. With [sparkOnly] it leaves on Spark or not at all, and waits for no node.
     * [beforeSubmit] runs right before this send leaves, never for an invoice an earlier send paid or may still pay,
     * with how it leaves, and when it throws nothing is sent and this throws the same. Throws [PaykitRailNotSent] only
     * when nothing of this send went out.
     */
    suspend fun payLightning(
        bolt11: String,
        amountMsats: ULong,
        maxRoutingFeeMsats: ULong?,
        tags: List<String> = emptyList(),
        sparkOnly: Boolean = false,
        beforeSubmit: (PaykitLightningSubmission) -> Unit,
    )

    /**
     * The outbound payment of [paymentHash], paid or pending on any Lightning rail or failed on [rail], which sent it;
     * null when none is known.
     */
    suspend fun lightningPayment(paymentHash: String, rail: LightningRail?): PaykitRailPayment?

    /**
     * Whether a payment of the invoice [bolt11], of any origin, went through or still can, as pending then; null when
     * there is none or it failed. Throws when that can't be told, also not within a few seconds.
     */
    suspend fun earlierSend(bolt11: String, paymentHash: String): PaykitRailPayment.Status?

    /** Whether Spark lists every payment made since [sinceMs], so not one from before a restore. */
    suspend fun listsSparkPayments(sinceMs: Long): Boolean

    /**
     * Sends on-chain under the attempt's key and returns the txid: from savings at [satsPerVbyte] as [savings] says, or
     * with [viaSpending] from the spending balance (a Pubky Swap of [swapProvider], or a Spark withdrawal without one)
     * for at most [maxFeeSats] in fees and with only the tags of [savings]. [note] is the payment's note, empty for
     * none, and [payee] whom it pays, never by two ways at once. It doesn't start once [isWalletOpen] is false, so
     * nothing of it is saved for the next wallet. [onBegun] runs once the send is saved and before anything of it is
     * handed over; when it throws nothing is sent and this throws the same. [beforeSubmit] runs right before money
     * leaves, and when it throws nothing is sent. [onTxid] runs with the txid as soon as it is known. Throws
     * [PaykitRailNotSent] only when nothing went out.
     */
    @Suppress("LongParameterList")
    suspend fun sendOnchain(
        address: String,
        sats: ULong,
        satsPerVbyte: UInt,
        viaSpending: Boolean,
        maxFeeSats: ULong?,
        attemptId: String,
        note: String,
        savings: PaykitSavingsChoice = PaykitSavingsChoice(),
        payee: String? = null,
        swapProvider: String? = null,
        isWalletOpen: () -> Boolean = { true },
        onBegun: () -> Unit = {},
        beforeSubmit: () -> Unit = {},
        onTxid: suspend (String) -> Unit,
    ): String

    /**
     * Broadcasts [transaction], which pays [address] exactly [sats], under the attempt's key and returns its txid. The
     * same transaction can be broadcast again, another one for the attempt never is. As [sendOnchain] it doesn't start
     * once [isWalletOpen] is false, and [onBegun] runs once it is saved, also when an earlier send of the attempt was.
     * [beforeSubmit] runs right before it goes out, and when it throws nothing is sent. Throws [PaykitRailNotSent] only
     * when nothing went out.
     */
    suspend fun sendSigned(
        address: String,
        sats: ULong,
        transaction: PaykitSignedTransaction,
        attemptId: String,
        isWalletOpen: () -> Boolean = { true },
        onBegun: () -> Unit = {},
        beforeSubmit: () -> Unit = {},
    ): String

    /**
     * Whether the wallet's own history, from before a restore too, shows a payment to [address] from savings, spending
     * or a hardware wallet. Where that history can lack one, any payment to [address] counts. Throws when that can't be
     * read.
     */
    suspend fun hasPaid(address: String): Boolean

    /** Whether [txid] went out: the wallet sees it in the mempool or a block, or it is a spending send's own. */
    suspend fun isOnchainSent(txid: String): Boolean

    /** Where an on-chain send made under [attemptId] without a txid at hand stands. */
    suspend fun onchainSend(attemptId: String): PaykitRailOnchainStatus

    /**
     * What the chain shows of [transaction], which pays [address], whoever broadcast it: failed only once another
     * transaction that spent one of its coins is too deep in the chain to be replaced, and pending while the chain
     * shows neither or can't be read.
     */
    suspend fun signedSend(address: String, transaction: PaykitSignedTransaction): PaykitRailOnchainStatus

    /**
     * When this wallet received [paymentHash] over Lightning for at least [msats], in epoch milliseconds; null while
     * not settled here or for less. Throws when a rail that may have received it can't tell.
     */
    suspend fun receivedLightning(paymentHash: String, msats: ULong): Long?

    /**
     * The confirmed payments to the output [script] that first added up to [sats], ones spent since included and none
     * that isn't needed; null while they don't. Throws when the wallet can't tell.
     */
    suspend fun receivedOnchain(script: String, sats: ULong): PaykitOnchainReceived?

    /**
     * Has the wallet look at the chain, once for each [attemptId], for the payment to the output [script] that its
     * payer says is made, unless it sees one there already or [isWalletOpen] turned false. Nothing waits for the look,
     * and only [receivedOnchain] tells what arrived.
     */
    fun lookForOnchain(script: String, attemptId: String, isWalletOpen: () -> Boolean = { true })
}

data class PaykitSpendable(
    val lightning: ULong,
    val onchain: ULong,
    /** What spending can pay to an address, fees included: a Spark withdrawal may take its whole balance. */
    val spendingOnchain: ULong = lightning,
)

/** The payments to an address that together reached an amount. */
data class PaykitOnchainReceived(
    /** When the one that reached it confirmed, in epoch milliseconds. */
    val confirmedAtMs: Long,
    val txids: List<String>,
)

/**
 * A Lightning send right before it leaves: from which wallet, and when the node last changed its record of the invoice,
 * which is then of an earlier try; null without one. It [isLeaving] once nothing comes between its check and the send.
 */
data class PaykitLightningSubmission(
    val rail: LightningRail,
    val nodeRecordMs: Long? = null,
    val isLeaving: Boolean = true,
)

data class PaykitRailPayment(
    val status: Status,
    val preimage: String?,
    val timestampMs: Long?,
    /** Why it failed, when the rail said so. */
    val failure: PaykitPaymentFailure? = null,
    /** The Lightning wallet that lists it so. */
    val rail: LightningRail? = null,
) {
    enum class Status { PENDING, SUCCEEDED, FAILED }
}

sealed interface PaykitRailOnchainStatus {
    /** Not settled yet, or what is kept of it can't be read. */
    data object Pending : PaykitRailOnchainStatus

    /** Nothing is kept of a send for the attempt. */
    data object NoRecord : PaykitRailOnchainStatus
    data class Sent(val txid: String) : PaykitRailOnchainStatus

    /** Ended without paying the payee: nothing went out, or what went out came back. */
    data object Failed : PaykitRailOnchainStatus

    /** The rail marked its send refused before anything went out: unsent once its `pay` call is over. */
    data object NeverSent : PaykitRailOnchainStatus
}

/** Nothing went out, and nothing will for this call. [reason] is for the log, [failure] what the user is told. */
class PaykitRailNotSent(
    val reason: String,
    val failure: PaykitPaymentFailure? = null,
    /** The least amount the endpoint takes, when the payment was below it. */
    val minimumSats: ULong? = null,
) : AppError(reason)

/** The amounts an LNURL-pay endpoint takes; a [maxMsats] of zero for one that takes none. */
class PaykitLnurlLimits(private val minMsats: ULong, private val maxMsats: ULong) {
    /** The least it takes, in whole sats. */
    val minimumSats: ULong get() = PaykitBitcoin.satsRoundedUp(minMsats.coerceAtLeast(1uL))

    /** Why it doesn't take exactly [amountMsats], checked in millisats so no rounding widens its limits. */
    fun refusal(amountMsats: ULong): PaykitPaymentFailure? = when {
        maxMsats == 0uL -> PaykitPaymentFailure.ENDPOINT_UNUSABLE
        amountMsats < minMsats.coerceAtLeast(1uL) -> PaykitPaymentFailure.BELOW_MINIMUM
        amountMsats > maxMsats -> PaykitPaymentFailure.ABOVE_MAXIMUM
        else -> null
    }
}

/**
 * The request, or the billing period of one, a payment is for. Preparing a payment takes time, so each rail asks once
 * more right before money leaves whether it can still be paid.
 */
class PaykitReviewedRequest(
    /** The request's key, or its period's. */
    val key: String,
    private val expiresAtMs: Long?,
    private val clock: Clock = Clock.System,
    /** What it is for, as [PaykitIncomingRequest.note] says it: the note its payment's activity gets. */
    val note: String = "",
    /** The ID of the Allowance it is paid under, null when the user pays it. */
    val allowance: String? = null,
    /** Its payment reference as Paykit has it, which the payment made for it has to name. */
    val paymentReference: String? = null,
) {
    @Volatile
    private var isClosed = false

    /**
     * Called once the wallet learns that it was cancelled, declined or paid elsewhere, or its payee blocked, and when
     * the user ends its [allowance].
     */
    fun close() {
        isClosed = true
    }

    /** The last moment it can be paid at, null when it doesn't expire. */
    val expiresAt: Instant? get() = expiresAtMs?.let(Instant::fromEpochMilliseconds)

    /** Why it can't be paid any more, null while it can. It expires after the last millisecond it can be paid in. */
    val refusal: PaykitPaymentFailure?
        get() = when {
            isClosed -> PaykitPaymentFailure.REQUEST_UNAVAILABLE
            expiresAtMs != null && clock.nowMs() > expiresAtMs -> PaykitPaymentFailure.REQUEST_EXPIRED
            else -> null
        }
}

/** What the user picked for a payment from savings beside its fee. */
data class PaykitSavingsChoice(
    /** The only coins the payment may spend; null when the wallet picks them. */
    val coins: List<OnchainSendInput>? = null,
    val sendMax: Boolean = false,
    val tags: List<String> = emptyList(),
)

/**
 * A transaction a hardware wallet signed, its consensus-encoded [bytes] in hex. It [mayBeOut] already when the wallet
 * holds the same bytes from an ordinary send.
 */
@Serializable
data class PaykitSignedTransaction(
    val txid: String,
    val bytes: String,
    val feeSats: ULong,
    val mayBeOut: Boolean = false,
) {
    /** Whether [bytes] are the transaction of [txid] and pay [address] exactly [sats]. */
    fun pays(address: String, sats: ULong): Boolean {
        val script = PaykitBitcoin.script(address) ?: return false
        val transaction = runCatching { SignedTransactionId.decode(bytes) }.getOrNull() ?: return false
        val paid = transaction.outputs.filter { it.script == script }
            .fold(0uL) { total, output -> total.safe() + output.sats.safe() }
        return transaction.txid.equals(txid, ignoreCase = true) && paid == sats
    }

    /** The coins it spends, none when [bytes] can't be read. */
    fun inputs(): List<OnchainSendInput> =
        runCatching { SignedTransactionId.decode(bytes).inputs }.getOrDefault(emptyList())
}

/** The user's choice for the next payment Paykit makes: which rail, for on-chain the fee rate, for USDT the fee cap. */
data class PaykitPaymentPlan(
    val rail: PaykitMethodAttempt.Rail,
    val amountSats: ULong = 0uL,
    val satsPerVbyte: UInt? = null,
    /**
     * An on-chain endpoint paid from the spending balance. With [rail] Lightning, the spending balance pays either kind
     * of endpoint: Lightning first, an on-chain one within [spendingFeeCapSats].
     */
    val viaSpending: Boolean = false,
    /** The most an on-chain payment from spending may pay in fees, as the user reviewed it. */
    val spendingFeeCapSats: ULong? = null,
    /** The provider of the swap the user reviewed; null when Spark carries an on-chain payment from spending. */
    val swapProvider: String? = null,
    /** The most an on-chain payment from savings may pay in fees, as the user reviewed it. */
    val savingsFeeCapSats: ULong? = null,
    /** The most a Lightning payment may pay in routing fees; null for the wallet's own limit. */
    val lightningFeeCapMsats: ULong? = null,
    /** The USDT amount in atomic units. */
    val usdtUnits: ULong? = null,
    /** The most the USDT payment may pay in fees, in atomic units: the reviewed quote's maximum fee. */
    val usdtFeeCap: ULong? = null,
    /** For a payment from savings, the only coins it may spend; null when the wallet picks them. */
    val coins: List<OutPoint>? = null,
    /** For a payment from savings of everything in it. Never for a request, whose amount is fixed. */
    val sendMax: Boolean = false,
    /** The tags the payment's activity gets. A hardware wallet's own send sets them itself. */
    val tags: List<String> = emptyList(),
    /** What the user wrote to the payee of an LNURL-pay endpoint. */
    val comment: String? = null,
    /**
     * The invoice an LNURL-pay endpoint gave for exactly this payment. It is asked for before Paykit pays, which waits
     * only so long for the payment method.
     */
    val lnurlInvoice: String? = null,
    /** The quote the user reviewed, the only one sent; null to quote the transfer as it is paid. */
    val usdtQuoteId: String? = null,
    /** The payment as the user's hardware wallet signed it: paying only broadcasts it. */
    val signedTransaction: PaykitSignedTransaction? = null,
    /** What the payment is for; null when nobody asked for it. */
    val request: PaykitReviewedRequest? = null,
    /** The public key of whom it pays, and nobody else. */
    val payee: String? = null,
    /** Where it pays, and nowhere else; null under an Allowance, where Paykit picks one of the request's invoices. */
    val destination: PaykitDestination? = null,
    /** What the user was asked before a payment to a contact with earlier ones still open. */
    val payAgain: PaykitPayAgain? = null,
) {
    /** Whether the user reviewed the plan for paying [amount]: a payment of any other amount needs a new review. */
    fun isFor(amount: Amount?): Boolean {
        amount ?: return false
        if (rail == PaykitMethodAttempt.Rail.USDT) return PaykitUsdtProfile.units(amount) == usdtUnits
        return PaykitBitcoin.satsRoundedUp(amount) == amountSats
    }

    /**
     * Whether [payment] is the one the user reviewed, or one that Paykit makes under the plan's Allowance. Paykit hands
     * over the reference of the request a payment is for, and none for a payment without a request. Two requests with
     * the same reference look the same, see [PaykitRunningPays.refuse].
     */
    fun isFor(payment: MethodPayment): Boolean {
        val allowance = request?.allowance
        val isStartedAlike = payment.userStarted == (allowance == null) &&
            payment.allowanceRecordKey?.toHex() == allowance
        val isSentThere = destination?.let { it.endpoint == payment.endpoint && it.payload == payment.payload }
            ?: (allowance != null)
        return isStartedAlike && isSentThere && request?.paymentReference == payment.paymentReference &&
            isFor(payment.amount) && payee == PubkyPublicKeyFormat.fromBytes(payment.payee)
    }

    /** Whether the user picked something only a payment from savings or from a hardware wallet can honor. */
    val isSavingsOnly: Boolean get() = coins != null || sendMax || signedTransaction != null

    /** Whether the plan pays an endpoint on [rail]. */
    fun covers(rail: PaykitMethodAttempt.Rail): Boolean = this.rail == rail ||
        this.rail == PaykitMethodAttempt.Rail.LIGHTNING && viaSpending && rail == PaykitMethodAttempt.Rail.ONCHAIN &&
        spendingFeeCapSats != null
}

/**
 * The wallet's payment method: Lightning (BOLT11 and LNURL), on-chain bitcoin and USDT, journaled per Paykit attempt
 * ID so a payment is never submitted twice and its lookup survives a restart. Paykit calls it off the main thread.
 */
@Suppress("TooManyFunctions")
class PaykitWalletPaymentMethod(
    private val rails: PaykitPaymentRails,
    private val usdt: PaykitUsdtRail?,
    private val journal: PaykitMethodJournal,
    /** Where payments run. It outlives the wallet, so one under way ends by itself. */
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    /** How long `pay` waits for a Lightning payment to settle before answering `Pending`, as Send does. */
    private val lightningWait: Duration = LightningRepo.SEND_LN_TIMEOUT,
    private val lightningPoll: Duration = LIGHTNING_POLL,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val isUsdtEnabled: suspend () -> Boolean = { true },
    /**
     * Told of each USDT transfer to this wallet that [verify] finds signed by the proof's payer, also one of another
     * amount than the payment's, and again each time Paykit asks again. The attempt is null without a request.
     */
    private val onUsdtReceived: (attemptId: String?, MethodProof, PaykitUsdtReceived) -> Unit = { _, _, _ -> },
    /**
     * Told what the payment that [verify] confirms for an attempt is known by: its Lightning payment hash, on-chain
     * transaction IDs or USDT transfer ID, and with the last the transfer. Told again each time Paykit asks again, and
     * never for a payment without a request.
     */
    private val onVerified: (attemptId: String, payments: List<String>, usdt: PaykitUsdtReceived?) -> Unit =
        { _, _, _ -> },
    /**
     * The settlement IDs of the USDT transfers recorded before Paykit v0.2, which pay nothing any more. Throws while
     * they can't be read.
     */
    private val usdtRecordedBefore: () -> Set<String> = { emptySet() },
    /**
     * Whether the wallet that pays by this method is still open and in use. Otherwise it hands no payment to a rail and
     * waits for no USDT server.
     */
    private val isWalletOpen: () -> Boolean = { true },
) : PaymentMethod {
    companion object {
        private const val TAG = "PaykitPaymentMethod"
        private const val UNREVIEWED = "needs the user"
        private const val NODE_OFF = "the node is off"
        private const val SIGNED_FOR_ANOTHER = "signed transaction pays something else"
        private const val MS_PER_SECOND = 1000L

        val LIGHTNING_POLL = 1.seconds

        /** The pause before an open attempt is looked up again: it doubles with each lookup, up to the longest. */
        private val FIRST_LOOKUP_PAUSE = 5.seconds
        private val LONGEST_LOOKUP_PAUSE = 10.minutes

        /** The pause between the lookups of recent USDT payments, one at a time as the servers limit the requests. */
        private val RECENT_LOOKUP_PAUSE = 2.seconds

        private val CLOSING_POLL = 250.milliseconds

        /**
         * Idempotent under the attempt's key through the journal, and the journal is the history; it lives on this
         * device only.
         *
         * Keep these values: with them Paykit never repeats a `pay` after a restart and only asks [payment], so the
         * user's choice can stay in memory until `pay` writes it into the attempt.
         */
        val declaration = MethodDeclaration(
            idempotent = true,
            idempotencyRetentionMs = null,
            history = true,
            historyRetentionMs = null,
            historySurvivesRestore = false,
            longestCompletionMs = 1.days.inWholeMilliseconds.toULong(),
            paymentTimeToleranceMs = 2.hours.inWholeMilliseconds.toULong(),
        )

        fun endpoints(isUsdtEnabled: Boolean): List<EndpointSupport> =
            PaykitBitcoin.endpointSupport() + listOfNotNull(PaykitUsdtProfile.endpointSupport.takeIf { isUsdtEnabled })

        fun rail(identifier: String): PaykitMethodAttempt.Rail? = when {
            PaykitBitcoin.isLightning(identifier) -> PaykitMethodAttempt.Rail.LIGHTNING
            PaykitBitcoin.isOnchain(identifier) -> PaykitMethodAttempt.Rail.ONCHAIN
            identifier == PaykitUsdtProfile.IDENTIFIER -> PaykitMethodAttempt.Rail.USDT
            else -> null
        }

        /** USDT and BOLT11 first, then LNURL, then on-chain in the wallet's order. */
        private fun rank(identifier: String): Int = when (identifier) {
            PaykitUsdtProfile.IDENTIFIER, PaykitBitcoin.LIGHTNING_BOLT11 -> 0
            PaykitBitcoin.LIGHTNING_LNURL -> 1
            else -> 2 + PaykitBitcoin.onchainIdentifiers().indexOf(identifier).let { if (it < 0) 9 else it }
        }

        fun paidOutcome(attempt: PaykitMethodAttempt): MethodOutcome {
            val paidAt = attempt.paidAtMs?.toULong()
            attempt.usdtProofJson?.let { return MethodOutcome.Paid(it.encodeToByteArray(), paidAt) }
            attempt.preimage?.let { return MethodOutcome.Paid(PaykitBitcoin.Proof.Lightning(it).json, paidAt) }
            // Always there: only a payload that is an address is ever paid.
            val script = attempt.txid?.let { PaykitBitcoin.script(attempt.payload) } ?: return MethodOutcome.Pending
            return MethodOutcome.Paid(PaykitBitcoin.Proof.Onchain(script, attempt.txid).json, paidAt)
        }
    }

    private val running = journal.running

    // region Selection

    /**
     * An endpoint this payment never goes to is in neither list: Paykit then pays another, or says that the payee
     * offers none this wallet pays. An undecided one can't be paid now, so Paykit asks the payee for nothing. Only a
     * preview gets every way there is: for the payment Paykit hands over no other than the one the user approved.
     */
    override fun selectEndpoints(candidates: List<EndpointCandidate>, requestedAmount: Amount?): SelectedEndpoints {
        val preview = rails.preview()
        val staged = rails.stagedPlan()
        // The review of a request with rates showed what it comes to in USDT.
        val hasRates = preview?.hasRates ?: (staged?.rail == PaykitMethodAttempt.Rail.USDT)
        val supported = candidates.filter { isPayable(it, requestedAmount, hasRates) }
        if (preview != null) {
            if (preview.paysFor != null) lookForPayments(candidates, preview)
            val offered = supported.filterNot { isPaidByAnother(it, preview.paysFor) }
            return SelectedEndpoints(previewed(offered, requestedAmount), emptyList())
        }
        val selecting = staged?.takeIf { isSelecting(it, requestedAmount) }
        // Asked before the node is: once that started meanwhile, it all goes as ever.
        val (bySpark, others) = supported.partition { paysWithSparkAlone(selecting, it.identifier, it.payload) }
        if (bySpark.isNotEmpty() || !rails.isNodeRunning()) {
            return SelectedEndpoints(bySpark.map { it.id }, others.map { notNow(it, NODE_OFF) })
        }
        val plan = selecting ?: return SelectedEndpoints(emptyList(), supported.map { notNow(it, UNREVIEWED) })
        val (covered, short) = supported.filter { isChosen(it, plan) }.partition { hasBalance(it, plan) }
        return SelectedEndpoints(
            payable = covered.sortedBy { rank(it.identifier) }.map { it.id },
            undecided = short.map { notNow(it, "balance too low") },
        )
    }

    // Only for a request or a billing period of one: a payment nobody asked for waits for the node.
    private fun paysWithSparkAlone(plan: PaykitPaymentPlan?, endpoint: String, payload: String): Boolean =
        plan?.request != null && plan.rail == PaykitMethodAttempt.Rail.LIGHTNING && !plan.isSavingsOnly &&
            endpoint == PaykitBitcoin.LIGHTNING_BOLT11 && rails.canPayWithSparkAlone(payload, plan.amountSats)

    // A contact can still list an invoice that another payment paid, as while its phone is off, and one is paid once.
    private fun isPaidByAnother(candidate: EndpointCandidate, paysFor: String?): Boolean {
        if (candidate.identifier != PaykitBitcoin.LIGHTNING_BOLT11) return false
        val paymentHash = rails.paymentHash(candidate.payload) ?: return false
        // With a journal that can't be read the payment itself says that it is paid.
        return runCatching { journal.hasPaidInvoice(paymentHash, paysFor) }.getOrDefault(false)
    }

    // Only for invoices made for just this payment. One of a payment list or a public one came with no request, and one
    // that a subscription gives for all its periods can have paid another.
    private fun lookForPayments(candidates: List<EndpointCandidate>, preview: PaykitPreview) = candidates
        .filter { it.identifier == PaykitBitcoin.LIGHTNING_BOLT11 }
        .filter {
            val isForPeriod = it.paidFor == PaidFor.BILLING_PERIOD
            it.source == if (isForPeriod) EndpointSource.PERIOD_DETAILS else EndpointSource.REQUEST
        }
        .forEach { invoice ->
            preview.requestInvoices.getOrPut(invoice.payload) { scope.async { refusalByPaymentOf(invoice.payload) } }
        }

    /**
     * Why what [invoice] came with is paid no other way: a payment for no request, as of the invoice's own code, paid
     * it or still can. One for another request or period is another debt, and one for the same Paykit handles itself.
     * Null also when that can't be told.
     */
    private suspend fun refusalByPaymentOf(invoice: String): PaykitPaymentFailure? {
        val paymentHash = rails.paymentHash(invoice) ?: return null
        val sent = runSuspendCatching { rails.earlierSend(invoice, paymentHash) }
        // After the rails, as an attempt is saved with its invoice before that leaves.
        val attempts = runCatching { journal.attemptsPaying(paymentHash) }.getOrElse { return null }
        val status = sent.getOrNull()
        return when {
            attempts.any { it.paysFor != null } -> null

            status == PaykitRailPayment.Status.SUCCEEDED ||
                attempts.any { it.state == PaykitMethodAttempt.State.PAID } -> PaykitPaymentFailure.ALREADY_PAID

            // One made to a contact is still open while no rail can tell.
            status == PaykitRailPayment.Status.PENDING || sent.isFailure && attempts.isNotEmpty() ->
                PaykitPaymentFailure.INVOICE_PENDING

            else -> null
        }
    }

    // Asked again right before a payment another way leaves, as the review can be open for long. Not for the invoice
    // with [paidHash], the one about to be paid, as a rail never pays one twice.
    private suspend fun refusalByInvoices(plan: PaykitPaymentPlan?, paidHash: String? = null): PaykitPaymentFailure? {
        val invoices = plan?.destination?.requestInvoices.orEmpty().filter { rails.paymentHash(it) != paidHash }
        return coroutineScope { invoices.map { async { refusalByPaymentOf(it) } }.awaitAll() }
            .firstNotNullOfOrNull { it }
    }

    private fun notNow(candidate: EndpointCandidate, reason: String) =
        UndecidedEndpoint(candidate.id, MethodException.NotSubmitted(reason))

    private fun isSelecting(plan: PaykitPaymentPlan, amount: Amount?): Boolean {
        if (plan.isFor(amount)) return true
        // Paykit works out what each endpoint gets for a price in another currency only after this, and then pays no
        // other amount than the reviewed one.
        return when (amount?.asset) {
            null, PaykitUsdtProfile.ASSET -> false
            PaykitBitcoin.ASSET -> plan.rail == PaykitMethodAttempt.Rail.USDT
            else -> true
        }
    }

    // Where a payment can go before the user picks a balance: every endpoint this wallet pays, also one no balance
    // covers now, as a hardware wallet may pay it. Lightning comes first while spending covers it, then on-chain.
    private fun previewed(payable: List<EndpointCandidate>, amount: Amount?): List<UInt> {
        val sats = amount?.let { PaykitBitcoin.satsRoundedUp(it) ?: rails.estimatedSats(it) }
        val units = amount?.takeIf { it.asset == PaykitUsdtProfile.ASSET || it.asset == PaykitUsdtProfile.PEG }
            ?.let { PaykitBitcoin.units(it.value, PaykitUsdtProfile.FRACTION_DIGITS) }
        val isSpendingEnough = sats != null && rails.spendableSats().lightning >= sats
        val isUsdtEnough = units != null && (usdt?.spendableUnits() ?: 0uL) >= units
        fun order(candidate: EndpointCandidate): Int = when (rail(candidate.identifier)) {
            PaykitMethodAttempt.Rail.USDT -> if (isUsdtEnough) 0 else 4
            PaykitMethodAttempt.Rail.LIGHTNING -> if (isSpendingEnough) 1 else 3
            else -> 2
        }
        return payable.sortedWith(compareBy({ order(it) }, { rank(it.identifier) })).map { it.id }
    }

    // A price in bitcoin goes to USDT only if its request [hasRates], so any other still has Paykit ask the payee for
    // details this wallet can pay. None is paid in bitcoin to a public address or invoice, which anyone may have paid.
    // A payment in USDT names its payer.
    private fun isPayable(candidate: EndpointCandidate, amount: Amount?, hasRates: Boolean): Boolean {
        val rail = rail(candidate.identifier)
        val isPublic = candidate.source == EndpointSource.PUBLIC
        if (isPublic && candidate.paidFor != PaidFor.UNREQUESTED && rail != PaykitMethodAttempt.Rail.USDT) return false
        val takesAmount = when (amount?.asset) {
            PaykitBitcoin.ASSET ->
                (rail != PaykitMethodAttempt.Rail.USDT || hasRates) && PaykitBitcoin.msats(amount) != null

            PaykitUsdtProfile.ASSET ->
                rail == PaykitMethodAttempt.Rail.USDT && PaykitUsdtProfile.units(amount) != null

            // Paykit prices it by the rate its request agreed; one without a rate is refused by [transfer].
            else -> true
        }
        return takesAmount && !isZero(amount) && when (rail) {
            PaykitMethodAttempt.Rail.LIGHTNING ->
                lightningRefusal(candidate.identifier, candidate.payload, amount) == null

            PaykitMethodAttempt.Rail.ONCHAIN -> PaykitBitcoin.isAddress(candidate.identifier, candidate.payload)
            PaykitMethodAttempt.Rail.USDT -> usdt != null && PaykitUsdtProfile.address(candidate.payload) != null
            null -> false
        }
    }

    // Nothing shows that zero was paid, so the payee's app credits no payment of it.
    private fun isZero(amount: Amount?): Boolean = amount?.value?.toBigDecimalOrNull()?.signum() == 0

    // Why an invoice can't be paid, as far as the wallet knows without asking anyone. What depends on the amount counts
    // only once that is in bitcoin: Paykit prices any other and then asks [transfer]. In a preview it counts once the
    // user entered it. An LNURL's limits are the review's to read, which then pays another way or says what they are.
    private fun lightningRefusal(identifier: String, payload: String, amount: Amount?): PaykitPaymentFailure? {
        if (identifier != PaykitBitcoin.LIGHTNING_BOLT11) return null
        return rails.invoiceRefusal(
            bolt11 = payload,
            amountMsats = amount?.let(PaykitBitcoin::msats).takeIf { rails.preview()?.judgesAmount != false },
        )
    }

    private fun isChosen(candidate: EndpointCandidate, plan: PaykitPaymentPlan): Boolean =
        rail(candidate.identifier)?.let(plan::covers) == true &&
            // A transaction a hardware wallet signed pays its own address only.
            plan.signedTransaction?.pays(candidate.payload, plan.amountSats) != false

    private fun hasBalance(candidate: EndpointCandidate, plan: PaykitPaymentPlan): Boolean {
        // A hardware wallet's own coins pay, so this wallet's balance doesn't matter.
        if (plan.signedTransaction != null) return true
        val balances = rails.spendableSats()
        return when (rail(candidate.identifier)) {
            PaykitMethodAttempt.Rail.USDT -> isEnough(usdt?.spendableUnits(), plan.usdtUnits, plan.usdtFeeCap)
            PaykitMethodAttempt.Rail.ONCHAIN if plan.viaSpending ->
                isEnough(balances.spendingOnchain, plan.amountSats, plan.spendingFeeCapSats ?: 0uL)

            PaykitMethodAttempt.Rail.ONCHAIN -> isEnough(balances.onchain, plan.amountSats)
            else -> isEnough(balances.lightning, plan.amountSats)
        }
    }

    private fun isEnough(balance: ULong?, amount: ULong?, fee: ULong? = 0uL): Boolean {
        // A balance that isn't known yet, as while the node starts, reads as too low.
        if (balance == null || amount == null || fee == null) return false
        // A sum too large to hold is refused, never wrapped round to a small one.
        val needed = amount.safe() + fee.safe()
        return needed < ULong.MAX_VALUE && balance >= needed
    }

    override fun transfer(endpoint: String, payload: String, amount: Amount): MethodTransfer {
        val isSupported = when (rail(endpoint)) {
            null -> false
            PaykitMethodAttempt.Rail.USDT -> PaykitUsdtProfile.units(amount) != null
            else -> PaykitBitcoin.msats(amount) != null
        }
        if (!isSupported) throw MethodException.NotSubmitted("unsupported amount")
        // Paykit then takes the next endpoint.
        lightningRefusal(endpoint, payload, amount)?.let { throw MethodException.NotSubmitted(it.name) }
        return MethodTransfer(amount)
    }

    // endregion

    // region Paying

    // Paykit can stop waiting at any moment, on a thread of its own. That never cuts a payment short, so this isn't
    // [runPaykitCall], which would cancel it: it runs to its end in [scope], saves how it ended, and [payment] tells.
    // Started at once, so its attempt is saved before Paykit can ask for it.
    override suspend fun pay(payment: MethodPayment): MethodOutcome =
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            Logger.info("Paykit's payment method began", context = TAG)
            runSuspendCatching { payToTheEnd(payment) }.also {
                Logger.info("Paykit's payment method ended with '${logName(it)}'", context = TAG)
            }.getOrThrow()
        }.await()

    private fun logName(ended: Result<MethodOutcome>): String = ended.fold(
        onSuccess = {
            when (it) {
                is MethodOutcome.Paid -> "paid"
                MethodOutcome.Failed -> "failed"
                MethodOutcome.Pending -> "pending"
            }
        },
        onFailure = { if (it is MethodException.NotSubmitted) "not submitted" else "unknown" },
    )

    private suspend fun payToTheEnd(payment: MethodPayment): MethodOutcome {
        val reviewed = rails.stagedPlan()?.takeIf { it.isFor(payment) }
        val sparkOnly = paysWithSparkAlone(reviewed, payment.endpoint, payment.payload) && !isBegun(payment)
        // Nothing else that is new is paid, nor journaled, while the node is off. An attempt begun before may have gone
        // out.
        if (!sparkOnly && !rails.isNodeRunning()) {
            if (!isBegun(payment)) throw MethodException.NotSubmitted(NODE_OFF)
            return lookUpWithoutNode(payment.attemptId)
        }
        val rail = rail(payment.endpoint) ?: throw MethodException.NotSubmitted("unsupported endpoint")
        if (rail == PaykitMethodAttempt.Rail.USDT) return payUsdt(payment)
        val msats = PaykitBitcoin.msats(payment.amount) ?: throw MethodException.NotSubmitted("unsupported endpoint")
        val plan = planFor(rail, payment)
        val fresh = PaykitMethodAttempt(
            attemptId = payment.attemptId,
            endpoint = payment.endpoint,
            payload = payment.payload,
            amountValue = payment.amount.value,
            rail = rail,
            createdAtMs = clock.nowMs(),
            paysFor = plan?.request?.key,
            payee = payment.payee.toHex(),
            payer = payment.payer.toHex(),
            satsPerVbyte = plan?.satsPerVbyte,
            viaSpending = rail == PaykitMethodAttempt.Rail.ONCHAIN && plan?.viaSpending == true,
            spendingFeeCapSats = plan?.spendingFeeCapSats,
            swapProvider = plan?.swapProvider,
            savingsFeeCapSats = plan?.savingsFeeCapSats,
            lightningFeeCapMsats = plan?.lightningFeeCapMsats,
            coins = plan?.coins?.map { OnchainSendInput(it.txid, it.vout) },
            sendMax = plan?.sendMax == true,
            tags = plan?.tags.orEmpty(),
            signedTransaction = plan?.signedTransaction,
            isUnsent = rail == PaykitMethodAttempt.Rail.ONCHAIN,
            allowance = payment.allowanceRecordKey?.toHex(),
        )
        return payOnce(fresh, plan) { attempt ->
            when {
                // Never paid from a balance the user didn't choose.
                plan == null -> markFailed(attempt, UNREVIEWED)
                plan.isSavingsOnly && (rail != PaykitMethodAttempt.Rail.ONCHAIN || plan.viaSpending) ->
                    markFailed(attempt, "not a savings payment")

                plan.coins?.isEmpty() == true -> markFailed(attempt, "no coins picked")
                rail == PaykitMethodAttempt.Rail.LIGHTNING -> payLightning(attempt, msats, plan, sparkOnly)
                else -> payOnchain(attempt, plan)
            }
        }
    }

    // The choice staged for this payment, which the attempt keeps. Without one for exactly this payment nothing is
    // paid: the user, or an allowance the user gave, decides each payment. Only an attempt already begun needs none.
    private fun planFor(rail: PaykitMethodAttempt.Rail, payment: MethodPayment): PaykitPaymentPlan? {
        // Read before it is asked whether this payment is refused, which it is before the next one is staged.
        val plan = rails.stagedPlan()?.takeIf { it.covers(rail) && it.isFor(payment) }
        if (plan != null && !running.isRefused(payment.attemptId)) return plan
        if (!isBegun(payment)) throw MethodException.NotSubmitted(UNREVIEWED)
        return null
    }

    private fun isBegun(payment: MethodPayment): Boolean =
        runCatching { journal.attempt(payment.attemptId) != null }.getOrElse {
            throw MethodException.Unknown("journal unavailable")
        }

    // The last word before money leaves.
    private fun ensurePayable(plan: PaykitPaymentPlan?) {
        // Preparing a payment goes on after its wallet closed or is no longer in use.
        if (!isWalletOpen()) throw PaykitRailNotSent("wallet closed")
        plan?.request?.refusal?.let { throw PaykitRailNotSent("request ended", it) }
        val hasEarlierPaid = runCatching { plan?.payAgain?.attemptIds.orEmpty().any(::isPaid) }
            .getOrElse { throw PaykitRailNotSent("journal unavailable") }
        if (hasEarlierPaid) throw PaykitRailNotSent("earlier payment went through", PaykitPaymentFailure.EARLIER_PAID)
    }

    private fun isPaid(attemptId: String): Boolean =
        journal.attempt(attemptId)?.state == PaykitMethodAttempt.State.PAID

    private suspend fun payOnce(
        fresh: PaykitMethodAttempt,
        plan: PaykitPaymentPlan?,
        send: suspend (PaykitMethodAttempt) -> MethodOutcome,
    ): MethodOutcome {
        // Marked before the journal is read, so no lookup finds a live send unsent. A retry answers from what was saved
        // and drops its own mark first, so only a call still sending keeps the attempt pending, and a duplicate call
        // never ends the mark of one still sending.
        running.start(fresh.attemptId, plan?.request)
        var isMarked = true
        try {
            val (attempt, isNew) = begin(fresh)
            // Not before it is saved: one that couldn't be, as once its wallet closed, never began and isn't pending.
            if (isNew && plan != null && !rails.began(plan, attempt.attemptId)) {
                markFailed(attempt, UNREVIEWED)
                throw MethodException.NotSubmitted(UNREVIEWED)
            }
            if (isNew) return send(attempt)
            running.end(fresh.attemptId)
            isMarked = false
            // Read again after its own mark ended, so a pay that ended before is seen and a later one is not missed.
            val since = running.events()
            // Never the attempt read before: a pay that ended since may have sent under it.
            val current = runSuspendCatching { journal.attempt(attempt.attemptId) }.getOrNull()
                ?: return MethodOutcome.Pending
            return outcome(current, since)
        } finally {
            if (isMarked) running.end(fresh.attemptId)
        }
    }

    private fun begin(attempt: PaykitMethodAttempt): Pair<PaykitMethodAttempt, Boolean> =
        runCatching { journal.begin(attempt, isWalletOpen) }.getOrElse {
            throw MethodException.NotSubmitted("journal unavailable")
        }

    private suspend fun payLightning(
        attempt: PaykitMethodAttempt,
        msats: ULong,
        plan: PaykitPaymentPlan,
        sparkOnly: Boolean,
    ): MethodOutcome {
        val bolt11 = if (attempt.endpoint == PaykitBitcoin.LIGHTNING_LNURL) plan.lnurlInvoice else attempt.payload
        if (bolt11 == null) return markFailed(attempt, "no invoice of the LNURL")
        val paymentHash = rails.paymentHash(bolt11)
            ?: return markFailed(attempt, "invalid invoice", PaykitPaymentFailure.ENDPOINT_UNUSABLE)
        refusalByInvoices(plan, paymentHash)?.let { return markFailed(attempt, "invoice paid otherwise", it) }
        // Heard from before the send, so no news of its end is missed.
        return hearingPayments { changed ->
            runSuspendCatching {
                rails.payLightning(bolt11, msats, attempt.lightningFeeCapMsats, attempt.tags, sparkOnly) { submission ->
                    ensurePayable(plan)
                    claimInvoice(attempt.attemptId, bolt11, paymentHash, submission)
                }
            }.onFailure {
                if (it is PaykitRailNotSent) return@hearingPayments markFailed(attempt, it.reason, it.failure)
                throw it as? MethodException ?: MethodException.Unknown("lightning send unanswered")
            }
            // The node replaced its record of an earlier try, so a failure is this send's now, also in the same second.
            saveAfterSend(attempt.attemptId) { it.copy(earlierNodeRecordMs = null) }
            awaitLightning(attempt.attemptId, changed)
        }
    }

    /** How the Lightning payment just sent ended, looked at again once a payment [changed], or after a while. */
    private suspend fun awaitLightning(attemptId: String, changed: ReceiveChannel<Unit>): MethodOutcome {
        val deadline = timeSource.markNow() + lightningWait
        while (deadline.hasNotPassedNow()) {
            val since = running.events()
            val current = runSuspendCatching { journal.attempt(attemptId) }.getOrNull()
            if (current != null) {
                // This call's own send has ended; only another call still sending keeps it open.
                val outcome = outcome(current, since, ownMarks = 1)
                if (outcome != MethodOutcome.Pending) return outcome
            }
            // Never past the end of the wait.
            withTimeoutOrNull(minOf(lightningPoll, -deadline.elapsedNow())) { changed.receive() }
        }
        return MethodOutcome.Pending
    }

    /** Runs [block] with news of each payment that changes from now on; news not yet taken up counts once. */
    private suspend fun <T> hearingPayments(block: suspend (ReceiveChannel<Unit>) -> T): T = coroutineScope {
        val changed = Channel<Unit>(Channel.CONFLATED)
        val listening = launch(start = CoroutineStart.UNDISPATCHED) {
            // Without the news the payment is looked at all the same, so this never fails it.
            runSuspendCatching { rails.paymentChanges.collect { changed.trySend(Unit) } }
                .onFailure { Logger.warn("Failed to hear of payments that changed", it, context = TAG) }
        }
        try {
            block(changed)
        } finally {
            listening.cancel()
        }
    }

    private suspend fun payOnchain(
        attempt: PaykitMethodAttempt,
        plan: PaykitPaymentPlan,
    ): MethodOutcome {
        if (!PaykitBitcoin.isAddress(attempt.endpoint, attempt.payload)) return markFailed(attempt, "invalid address")
        // An address gets whole sats: the reviewed ones, which are the payment's amount rounded up.
        val sats = plan.amountSats
        val signed = attempt.signedTransaction
        if (signed?.pays(attempt.payload, sats) == false) return markFailed(attempt, SIGNED_FOR_ANOTHER)
        // Only the user picks an on-chain fee, so an on-chain payment nobody reviewed is not made.
        val isReviewed = signed != null || attempt.satsPerVbyte != null ||
            attempt.viaSpending && attempt.spendingFeeCapSats != null
        if (!isReviewed) return markFailed(attempt, UNREVIEWED)
        // The proof of an on-chain payment names the address it paid, so a payee credits one request or billing period
        // by it. An invoice needs no such check, as a rail never pays one twice.
        if (attempt.paysFor != null) {
            // The journal knows a send still in doubt too, the history one from before a restore.
            val isPaid = runSuspendCatching { journal.hasPaidAddress(attempt) || rails.hasPaid(attempt.payload) }
                .getOrElse { return failUnsent(attempt, "payment history unavailable") }
            if (isPaid) return failUnsent(attempt, "address already paid", PaykitPaymentFailure.ADDRESS_ALREADY_PAID)
            refusalByInvoices(plan)?.let { return failUnsent(attempt, "invoice paid otherwise", it) }
        }
        val txid = runSuspendCatching {
            if (signed != null) {
                return@runSuspendCatching rails.sendSigned(
                    address = attempt.payload,
                    sats = sats,
                    transaction = signed,
                    attemptId = attempt.attemptId,
                    isWalletOpen = isWalletOpen,
                    onBegun = { markHandedOver(attempt.attemptId) },
                    beforeSubmit = { ensurePayable(plan) },
                )
            }
            rails.sendOnchain(
                address = attempt.payload,
                sats = sats,
                satsPerVbyte = attempt.satsPerVbyte ?: 0u,
                viaSpending = attempt.viaSpending,
                maxFeeSats = if (attempt.viaSpending) attempt.spendingFeeCapSats else attempt.savingsFeeCapSats,
                attemptId = attempt.attemptId,
                note = plan.request?.note.orEmpty(),
                savings = PaykitSavingsChoice(attempt.coins, attempt.sendMax, attempt.tags),
                payee = plan.payee,
                swapProvider = attempt.swapProvider,
                isWalletOpen = isWalletOpen,
                onBegun = { markHandedOver(attempt.attemptId) },
                beforeSubmit = { ensurePayable(plan) },
            ) { txid -> saveAfterSend(attempt.attemptId) { it.copy(txid = txid) } }
        }.getOrElse {
            if (it is PaykitRailNotSent) return failUnsent(attempt, it.reason, it.failure)
            // The journal couldn't be saved, which is asked before anything is handed over.
            if (it is MethodException) throw it
            // Only a positive not-sent ends it unsent; a send that may be in flight is pending, found by the lookup.
            Logger.warn("On-chain send unanswered for a Paykit attempt", context = TAG)
            return MethodOutcome.Pending
        }
        return paidOnchain(attempt.attemptId, txid)
    }

    private suspend fun payUsdt(payment: MethodPayment): MethodOutcome {
        val usdt = usdt ?: throw MethodException.NotSubmitted("unsupported endpoint")
        val units = PaykitUsdtProfile.units(payment.amount) ?: throw MethodException.NotSubmitted("unsupported amount")
        // Without both no proof could be made for a payment that went out.
        val payer = PaykitUsdtProfile.pubkyId(payment.payer)
        val payee = PaykitUsdtProfile.pubkyId(payment.payee)
        if (payer == null || payee == null) throw MethodException.NotSubmitted("unsupported identity")
        val plan = planFor(PaykitMethodAttempt.Rail.USDT, payment)
        val fresh = PaykitMethodAttempt(
            attemptId = payment.attemptId,
            endpoint = payment.endpoint,
            payload = payment.payload,
            amountValue = payment.amount.value,
            rail = PaykitMethodAttempt.Rail.USDT,
            createdAtMs = clock.nowMs(),
            paysFor = plan?.request?.key,
            payee = payment.payee.toHex(),
            payer = payment.payer.toHex(),
            usdtFeeCap = plan?.usdtFeeCap,
            usdtQuoteId = plan?.usdtQuoteId,
            usdtPayer = payer,
            usdtPayee = payee,
        )
        return payOnce(fresh, plan) { sendUsdt(usdt, it, units, plan) }
    }

    private suspend fun sendUsdt(
        usdt: PaykitUsdtRail,
        attempt: PaykitMethodAttempt,
        units: ULong,
        plan: PaykitPaymentPlan?,
    ): MethodOutcome {
        // The rail is registered by the build; a fresh attempt also needs the user's setting on. A retry of an attempt
        // already journaled never comes here: it answers from the lookup.
        if (!runSuspendCatching { isUsdtEnabled() }.getOrDefault(false)) return markFailed(attempt, "usdt off")
        // Only the user approves a USDT fee, so a payment nobody reviewed is not made.
        val feeCap = attempt.usdtFeeCap ?: return markFailed(attempt, UNREVIEWED)
        val address = PaykitUsdtProfile.address(attempt.payload) ?: return markFailed(attempt, "invalid address")
        val quoteId = attempt.usdtQuoteId
        val quote = runSuspendCatching {
            if (quoteId == null) usdt.quote(address, units) else usdt.quoted(quoteId)
        }.getOrElse { return markFailed(attempt, "quote unavailable", PaykitPaymentFailure.of(it)) }
        // The app keeps the quote the user reviewed only until it expires.
        if (quote == null || quote.expiresAtSeconds <= clock.nowMs() / MS_PER_SECOND) {
            return markFailed(attempt, "quote expired", PaykitPaymentFailure.USDT_QUOTE_EXPIRED)
        }
        if (quote.maximumFee > feeCap) {
            return markFailed(attempt, "fee above the approved cap", PaykitPaymentFailure.FEE_CHANGED)
        }
        val matches = quote.units == units && quote.isArbitrum && quote.recipient.lowercase() == address
        if (!matches) return markFailed(attempt, "quote does not match")
        refusalByInvoices(plan)?.let { return markFailed(attempt, "invoice paid otherwise", it) }
        val saved = saveBeforeSend(attempt.attemptId) { it.copy(usdtTransferId = quote.id) }
        if (saved.state != PaykitMethodAttempt.State.SUBMITTING) return outcome(saved, running.events())
        // Core prepares the transfer after the last check here, so it gets the end of the request and the quote too.
        val request = plan?.request
        val deadline = listOfNotNull(Instant.fromEpochSeconds(quote.expiresAtSeconds), request?.expiresAt).min()
        runSuspendCatching { usdt.send(quote.id, deadline) { ensurePayable(plan) } }.onFailure {
            if (it is PaykitRailNotSent) return markFailed(attempt, it.reason, request?.refusal ?: it.failure)
            throw MethodException.Unknown("usdt send unanswered")
        }
        return MethodOutcome.Pending
    }

    override suspend fun payment(attemptId: String): MethodOutcome? = runPaykitCall(scope) {
        if (rails.isNodeRunning()) lookUp(attemptId) else lookUpWithoutNode(attemptId)
    }

    /**
     * Looks up the [attempts] still open whenever something may have ended one, and else soon at first and then less
     * and less often, so the journal learns how each ended. Paykit asks only when told to, which costs far more.
     */
    suspend fun followOpenAttempts(attempts: Flow<Set<String>>) = attempts.collectLatest { open ->
        if (open.isEmpty()) return@collectLatest
        coroutineScope {
            launch { followRecentUsdt(open) }
            // Each on its own, as a USDT server that doesn't answer holds up the lookup of its payment.
            open.forEach { launch { follow(it) } }
        }
    }

    private suspend fun follow(attemptId: String) = coroutineScope {
        val changed = Channel<Unit>(Channel.CONFLATED)
        launch { rails.paymentChanges.collect { changed.trySend(Unit) } }
        var pause = FIRST_LOOKUP_PAUSE
        while (true) {
            val hasChanged = withTimeoutOrNull(pause) { changed.receive() } != null
            // One that can't be looked up now stays open.
            runSuspendCatching { payment(attemptId) }
            pause = if (hasChanged) FIRST_LOOKUP_PAUSE else (pause * 2).coerceAtMost(LONGEST_LOOKUP_PAUSE)
        }
    }

    /**
     * Looks up those of [open] that are recent USDT payments in turn, until none is recent any more. The lookups of all
     * and Paykit can look up the same one meanwhile. That does no harm: the USDT wallet answers each in turn how the
     * one transfer ended, and the journal tells of that end only once.
     */
    private suspend fun followRecentUsdt(open: Set<String>) {
        var turn = 0
        while (true) {
            delay(RECENT_LOOKUP_PAUSE)
            // One that can't be read now says nothing of what is recent.
            val attempts = runSuspendCatching { journal.recentUsdt(clock.nowMs()) }.getOrNull() ?: continue
            val recent = attempts.filter { it.attemptId in open }.ifEmpty { return }
            runSuspendCatching { payment(recent[turn++ % recent.size].attemptId) }
        }
    }

    private suspend fun lookUp(attemptId: String): MethodOutcome? {
        val since = running.events()
        // An unreadable journal may hide a send that went out, so the attempt stays open.
        val attempt = runSuspendCatching { journal.attempt(attemptId) }.getOrElse { return MethodOutcome.Pending }
            // Nor is one never sent whose `pay` hasn't saved it yet, or saved it after the read.
            ?: return MethodOutcome.Pending.takeIf { running.isMoving(attemptId, since, ownCalls = 0) }
        return outcome(attempt, since)
    }

    // While the node is off only the end the journal holds counts, and one that left on Spark and that Spark shows as
    // paid. All else is unknown, also an attempt the journal lacks or can't be read for: null or Failed would let
    // Paykit pay it again.
    private suspend fun lookUpWithoutNode(attemptId: String): MethodOutcome {
        val since = running.events()
        val attempt = runSuspendCatching { journal.attempt(attemptId) }.getOrNull()
        val isOpen = attempt?.state == PaykitMethodAttempt.State.SUBMITTING
        if (attempt == null || isOpen && attempt.lightningRail != LightningRail.Spark) {
            throw MethodException.Unknown(NODE_OFF)
        }
        val outcome = outcome(attempt, since)
        // Only a `pay` still under way tells that it is pending.
        val isTold = outcome != MethodOutcome.Pending || running.isMoving(attemptId, since, ownCalls = 0)
        return if (isTold) outcome else throw MethodException.Unknown(NODE_OFF)
    }

    private suspend fun outcome(attempt: PaykitMethodAttempt, since: Long, ownMarks: Int = 0): MethodOutcome {
        // From the journal, refreshed from the rail while open. `since` is the pay event count from before the read:
        // a lookup ends the attempt unpaid only while no other `pay` of it runs and none started or ended since, as
        // one may have sent after the read or while the rail was asked.
        val lookup = Lookup(attempt, since, ownMarks)
        return when (attempt.state) {
            PaykitMethodAttempt.State.PAID -> paidOutcome(attempt)
            PaykitMethodAttempt.State.FAILED -> MethodOutcome.Failed
            // A pay under way is still sending: the rail is not asked, as it may not know of the send yet.
            PaykitMethodAttempt.State.SUBMITTING if isPayMoving(lookup) -> MethodOutcome.Pending
            PaykitMethodAttempt.State.SUBMITTING -> when (attempt.rail) {
                PaykitMethodAttempt.Rail.LIGHTNING -> lightningOutcome(lookup)
                PaykitMethodAttempt.Rail.ONCHAIN -> onchainOutcome(lookup)
                PaykitMethodAttempt.Rail.USDT -> usdtOutcome(lookup)
            }
        }
    }

    private class Lookup(val attempt: PaykitMethodAttempt, val since: Long, val ownMarks: Int)

    private suspend fun lightningOutcome(lookup: Lookup): MethodOutcome {
        val attempt = lookup.attempt
        // The payment hash and then the send's admission are saved right before it leaves, so once `pay` stopped
        // without both nothing went out, whatever the rails show of an earlier try of the invoice.
        val paymentHash = attempt.paymentHash?.takeUnless { attempt.awaitsLightningAdmission }
            ?: return endUnpaid(lookup, "never sent")
        val payment = runSuspendCatching { rails.lightningPayment(paymentHash, attempt.lightningRail) }
            .getOrElse { return MethodOutcome.Pending }
            ?: return if (isNeverSent(attempt)) endUnpaid(lookup, "never sent") else MethodOutcome.Pending
        return when (payment.status) {
            PaykitRailPayment.Status.PENDING -> MethodOutcome.Pending
            // A failed attempt can be retried by the rail under the same hash, so only the rail's last word counts.
            PaykitRailPayment.Status.FAILED if isEarlierTry(attempt, payment) -> MethodOutcome.Pending
            PaykitRailPayment.Status.FAILED -> endUnpaid(lookup, "lightning payment failed", payment.failure)
            PaykitRailPayment.Status.SUCCEEDED -> {
                val preimage = payment.preimage ?: return MethodOutcome.Pending
                // A preimage of another hash proves nothing to the payee, so it is neither kept nor sent.
                val hash = runCatching { PaykitBitcoin.Proof.Lightning(preimage).settlementId.toHex() }.getOrNull()
                if (!hash.equals(paymentHash, ignoreCase = true)) {
                    Logger.warn("Ignored a preimage that did not match '$paymentHash'", context = TAG)
                    return MethodOutcome.Pending
                }
                saveAfterSend(attempt.attemptId) {
                    it.copy(preimage = preimage, paidAtMs = payment.timestampMs, state = PaykitMethodAttempt.State.PAID)
                }?.let(::paidOutcome) ?: MethodOutcome.Pending
            }
        }
    }

    /**
     * Whether the failed [payment] is an earlier try of the invoice that [attempt] pays again. The node replaces its
     * record of that try only after sending, so until then its failure says nothing of this send.
     */
    private fun isEarlierTry(attempt: PaykitMethodAttempt, payment: PaykitRailPayment): Boolean =
        attempt.lightningRail == LightningRail.Ldk && payment.timestampMs == attempt.earlierNodeRecordMs

    /**
     * Whether an attempt neither Lightning wallet knows never went out. Spark shows a payment it may still send as
     * pending until its invoice expired. The node saves one only after sending it, so it may lack one that went out.
     */
    private suspend fun isNeverSent(attempt: PaykitMethodAttempt): Boolean =
        attempt.lightningRail == LightningRail.Spark &&
            runSuspendCatching { rails.listsSparkPayments(sinceMs = attempt.createdAtMs) }.getOrDefault(false)

    private suspend fun onchainOutcome(lookup: Lookup): MethodOutcome {
        val attempt = lookup.attempt
        // Before the rail is asked: it can hold a record of a send that stopped right before it was handed over.
        if (attempt.isNeverSent) return endUnpaid(lookup, "never sent")
        val txid = attempt.txid
        // A send in doubt, a Spark withdrawal or a swap claim gets its txid after `pay` answered, so the rail's record
        // has it, or says the send ended unsent.
        val sent = if (txid == null) {
            val status = when (val signed = attempt.signedTransaction) {
                null -> runSuspendCatching { rails.onchainSend(attempt.attemptId) }.getOrNull()
                else -> signedStatus(attempt, signed)
            }
            when (status) {
                is PaykitRailOnchainStatus.Sent -> status.txid
                PaykitRailOnchainStatus.Failed -> return endUnpaid(lookup, "on-chain send failed")
                // Only the rail's own refusal mark says so.
                PaykitRailOnchainStatus.NeverSent -> return endUnpaid(lookup, "never sent")
                // The rail has its record before anything is handed over, which is noted right before, so nothing went
                // out once `pay` stopped without both. One handed over lost its record, as after a restore.
                PaykitRailOnchainStatus.NoRecord ->
                    if (attempt.isUnsent) return endUnpaid(lookup, "never sent") else null

                PaykitRailOnchainStatus.Pending, null -> null
            }
        } else {
            txid.takeIf { runSuspendCatching { rails.isOnchainSent(it) }.getOrDefault(false) }
        } ?: return MethodOutcome.Pending
        return paidOnchain(attempt.attemptId, sent)
    }

    // Pending when a signed transaction paid for another attempt meanwhile: the next look-up tells that this one ended.
    private fun paidOnchain(attemptId: String, txid: String): MethodOutcome =
        runCatching { journal.markPaidOnchain(attemptId, txid) }
            .onFailure { Logger.warn("Failed to save Paykit method attempt '$attemptId'", it, context = TAG) }
            .getOrNull()?.takeIf { it.state == PaykitMethodAttempt.State.PAID }?.let(::paidOutcome)
            ?: MethodOutcome.Pending

    /**
     * A server may have a stored signed transaction whatever became of the attempt, as from an earlier send of the
     * hardware wallet. So the attempt stays open until the chain shows that transaction or another spend of its coins,
     * unless no server had it before and the rail kept that it was never handed over or its only broadcast refused, or
     * the rail kept that it paid for another attempt.
     */
    private suspend fun signedStatus(
        attempt: PaykitMethodAttempt,
        signed: PaykitSignedTransaction,
    ): PaykitRailOnchainStatus {
        // One transaction pays once.
        val settled = runCatching { journal.attemptSettledBy(signed) }.getOrNull()
            ?: return PaykitRailOnchainStatus.Pending
        if (settled.attemptId != attempt.attemptId) {
            val isPaid = settled.state == PaykitMethodAttempt.State.PAID
            return if (isPaid) PaykitRailOnchainStatus.Failed else PaykitRailOnchainStatus.Pending
        }
        val kept = runSuspendCatching { rails.onchainSend(attempt.attemptId) }.getOrNull()
        val isNeverSent = kept == PaykitRailOnchainStatus.NeverSent ||
            kept == PaykitRailOnchainStatus.NoRecord && attempt.isUnsent
        val isSettled = kept is PaykitRailOnchainStatus.Sent || kept == PaykitRailOnchainStatus.Failed
        val isKept = isSettled || isNeverSent && !signed.mayBeOut
        if (kept != null && isKept) return kept
        return runSuspendCatching { rails.signedSend(attempt.payload, signed) }
            .getOrDefault(PaykitRailOnchainStatus.Pending)
    }

    private suspend fun usdtOutcome(lookup: Lookup): MethodOutcome {
        val attempt = lookup.attempt
        val usdt = usdt ?: return MethodOutcome.Pending
        // Nothing is sent before the transfer ID is saved, so once `pay` stopped without one nothing went out.
        val transferId = attempt.usdtTransferId ?: return endUnpaid(lookup, "never sent")
        val transfer = runSuspendCatching { untilClosing { usdt.transfer(transferId) } }
            .getOrElse { return MethodOutcome.Pending }
            ?: return endUnpaid(lookup, "never sent")
        return when (transfer.status) {
            PaykitUsdtTransfer.Status.FAILED -> endUnpaid(lookup, "usdt transfer failed")
            PaykitUsdtTransfer.Status.PENDING -> MethodOutcome.Pending
            PaykitUsdtTransfer.Status.CONFIRMED -> {
                val payer = attempt.usdtPayer ?: return MethodOutcome.Pending
                val payee = attempt.usdtPayee ?: return MethodOutcome.Pending
                val proof = runSuspendCatching { untilClosing { usdt.proof(transferId, payer, payee) } }.getOrNull()
                    ?: return MethodOutcome.Pending
                saveAfterSend(attempt.attemptId) {
                    it.copy(
                        usdtProofJson = proof.json.decodeToString(),
                        paidAtMs = transfer.timestampSeconds * MS_PER_SECOND,
                        state = PaykitMethodAttempt.State.PAID,
                    )
                }?.let(::paidOutcome) ?: MethodOutcome.Pending
            }
        }
    }

    /**
     * What [ask] answers. Throws once the wallet closes, as its shutdown waits for the lookups Paykit makes, and
     * nothing cancels those. One that begins later doesn't ask at all.
     */
    private suspend fun <T> untilClosing(ask: suspend () -> T): T = coroutineScope {
        val answer = async(start = CoroutineStart.LAZY) { ask() }
        do {
            if (!isWalletOpen()) throw MethodException.Unknown("wallet closed")
        } while (withTimeoutOrNull(CLOSING_POLL) { answer.join() } == null)
        answer.await()
    }

    private fun endUnpaid(lookup: Lookup, reason: String, failure: PaykitPaymentFailure? = null): MethodOutcome {
        // Nor once the node stopped while the rail was asked, as then nothing is judged.
        if (!rails.isNodeRunning() || isPayMoving(lookup)) return MethodOutcome.Pending
        // Ended only once the journal holds it, so an unsaved end never reads as failed, and only from submitting in
        // the same update, so an attempt that ended meanwhile keeps how it ended.
        val saved = saveAfterSend(lookup.attempt.attemptId) {
            if (it.state != PaykitMethodAttempt.State.SUBMITTING) return@saveAfterSend it
            it.copy(state = PaykitMethodAttempt.State.FAILED, failure = failure)
        } ?: return MethodOutcome.Pending
        return when (saved.state) {
            PaykitMethodAttempt.State.PAID -> paidOutcome(saved)
            PaykitMethodAttempt.State.SUBMITTING -> MethodOutcome.Pending
            PaykitMethodAttempt.State.FAILED -> {
                Logger.info("Failed Paykit method attempt: '$reason'", context = TAG)
                MethodOutcome.Failed
            }
        }
    }

    private fun isPayMoving(lookup: Lookup): Boolean =
        running.isMoving(lookup.attempt.attemptId, lookup.since, lookup.ownMarks)

    // The journal covers this device only, never the whole account.
    override suspend fun allowanceHistory(payer: ByteArray): List<MethodHandoff>? = null

    // endregion

    // region Payee side

    override suspend fun verify(proof: MethodProof): ULong? = runPaykitCall(scope) { receivedAtMs(proof) }

    private suspend fun receivedAtMs(proof: MethodProof): ULong? {
        if (proof.endpoint == PaykitUsdtProfile.IDENTIFIER) return verifyUsdt(proof)
        // Any payment this wallet received would cover zero.
        if (isZero(proof.amount)) return null
        val parsed = PaykitBitcoin.Proof.parse(proof.proofJson)?.takeIf { it.isForEndpoint(proof.endpoint) }
        val received = when (parsed) {
            is PaykitBitcoin.Proof.Lightning -> receivedLightning(proof, parsed)
            is PaykitBitcoin.Proof.Onchain if PaykitBitcoin.isOnchain(proof.endpoint) -> receivedOnchain(proof, parsed)
            else -> null
        }
        return received?.toULong()
    }

    private suspend fun receivedLightning(proof: MethodProof, parsed: PaykitBitcoin.Proof.Lightning): Long? {
        // Bitkit offers no LNURL. Without the invoice it offered, any payment of this wallet may be a stranger's.
        val invoice = proof.payload?.takeIf { proof.endpoint == PaykitBitcoin.LIGHTNING_BOLT11 } ?: return null
        // The preimage proves a payment of the hash, not its amount, which the received payment must cover.
        val hash = parsed.settlementId.toHex()
        val msats = PaykitBitcoin.msats(proof.amount) ?: return null
        if (rails.paymentHash(invoice)?.lowercase() != hash) return null
        return received { rails.receivedLightning(hash, msats) }?.also { tellVerified(proof, listOf(hash)) }
    }

    private suspend fun receivedOnchain(proof: MethodProof, parsed: PaykitBitcoin.Proof.Onchain): Long? {
        // A request that named no address says nothing about which receive paid it: a payment to any other address of
        // this wallet may be a stranger's.
        val script = proof.payload?.let { PaykitBitcoin.script(it) } ?: return null
        val sats = PaykitBitcoin.satsRoundedUp(proof.amount) ?: return null
        if (parsed.script != script) return null
        val received = received { rails.receivedOnchain(script, sats) }
        if (received == null) {
            // The proof can be here before the wallet's next look at the chain
            requestAttemptId(proof)?.let { rails.lookForOnchain(script, it, isWalletOpen) }
            return null
        }
        tellVerified(proof, received.txids)
        return received.confirmedAtMs
    }

    private fun tellVerified(proof: MethodProof, payments: List<String>, usdt: PaykitUsdtReceived? = null) {
        requestAttemptId(proof)?.let { onVerified(it, payments, usdt) }
    }

    // Paykit also asks about payments without a request, for the payer's next list. No order or receipt takes what is
    // told of them, so it would stay kept.
    private fun requestAttemptId(proof: MethodProof): String? =
        proof.attemptId.takeUnless { proof.paidFor == PaidFor.UNREQUESTED }

    // Null says that not enough arrived yet. A failed read can't say that, so it is thrown. Paykit asks again after
    // either.
    private suspend fun <T> received(read: suspend () -> T): T = runSuspendCatching { read() }.getOrElse {
        Logger.warn("Failed to read received payments", it, context = TAG)
        throw MethodException.Unknown("received payments unavailable")
    }

    private suspend fun isRecordedBefore(proof: PaykitUsdtProfile.Proof): Boolean {
        val recorded = runSuspendCatching { usdtRecordedBefore() }.getOrElse {
            // The error isn't logged, because it would quote a receipt.
            Logger.warn("Failed to read the USDT transfers recorded before", context = TAG)
            throw MethodException.Unknown("received payments unavailable")
        }
        return proof.settlementId.decodeToString() in recorded
    }

    private suspend fun verifyUsdt(proof: MethodProof): ULong? {
        val usdt = usdt ?: return null
        val parsed = PaykitUsdtProfile.Proof.parse(proof.proofJson) ?: return null
        val units = PaykitUsdtProfile.units(proof.amount) ?: return null
        val payer = PaykitUsdtProfile.pubkyId(proof.payer) ?: return null
        val payee = PaykitUsdtProfile.pubkyId(proof.payee) ?: return null
        val own = received { usdt.ownAddress().lowercase() }
        val payload = proof.payload
        if (payload != null && PaykitUsdtProfile.address(payload) != own) return null
        val verified = received { usdt.verify(payer, payee, parsed) } ?: return null
        if (verified.recipient.lowercase() != own) return null
        // Before anyone is told of it, as it would show with this request. Paykit asks again while this can't be read.
        if (isRecordedBefore(parsed)) return null
        val receivedAtMs = verified.timestampSeconds * MS_PER_SECOND
        val received = PaykitUsdtReceived(verified.transferId.lowercase(), verified.units, receivedAtMs)
        runCatching { onUsdtReceived(requestAttemptId(proof), proof, received) }
            .onFailure { Logger.warn("Failed to report a received USDT transfer", it, context = TAG) }
        // No transfer shows that zero was paid. A request may be paid more than it asks for. Without one the payer
        // states the amount, which Paykit records as the amount paid, so the transfer must be exactly that.
        val isPaid = units > 0uL &&
            if (proof.paidFor == PaidFor.UNREQUESTED) verified.units == units else verified.units >= units
        if (!isPaid) return null
        tellVerified(proof, listOf(received.transfer), received)
        return receivedAtMs.toULong()
    }

    /**
     * Whether [sender] made a payment without a request that [verify] confirmed. For USDT it did so only with the
     * sending account's signature over the payer's identity, so nobody else paid it. No other endpoint shows who paid.
     */
    override suspend fun paidBy(proof: MethodProof, sender: ByteArray): Boolean {
        if (proof.endpoint != PaykitUsdtProfile.IDENTIFIER) throw MethodException.Unknown("payer not shown")
        return proof.payer.contentEquals(sender)
    }

    override fun settlementId(endpoint: String, proofJson: ByteArray): ByteArray? =
        if (endpoint == PaykitUsdtProfile.IDENTIFIER) {
            PaykitUsdtProfile.Proof.parse(proofJson)?.settlementId
        } else {
            PaykitBitcoin.Proof.parse(proofJson)?.takeIf { it.isForEndpoint(endpoint) }?.settlementId
        }

    // endregion

    /** Fails an attempt this payment sent nothing for, unless a server may have had its signed transaction before. */
    private fun failUnsent(
        attempt: PaykitMethodAttempt,
        reason: String,
        failure: PaykitPaymentFailure? = null,
    ): MethodOutcome {
        if (attempt.signedTransaction?.mayBeOut == true) return MethodOutcome.Pending
        return markFailed(attempt, reason, failure)
    }

    private fun markFailed(
        attempt: PaykitMethodAttempt,
        reason: String,
        failure: PaykitPaymentFailure? = null,
    ): MethodOutcome {
        // Only from submitting, so an attempt that ended meanwhile keeps how it ended.
        val saved = save(attempt.attemptId) {
            if (it.state != PaykitMethodAttempt.State.SUBMITTING) return@save it
            it.copy(state = PaykitMethodAttempt.State.FAILED, failure = failure)
        }
        if (saved?.state == PaykitMethodAttempt.State.PAID) return paidOutcome(saved)
        Logger.info("Failed Paykit method attempt before sending: '$reason'", context = TAG)
        return MethodOutcome.Failed
    }

    private fun save(attemptId: String, change: (PaykitMethodAttempt) -> PaykitMethodAttempt): PaykitMethodAttempt? =
        runCatching { journal.update(attemptId, change) }.getOrElse {
            throw MethodException.Unknown("journal unavailable")
        }

    private fun claimInvoice(
        attemptId: String,
        bolt11: String,
        paymentHash: String,
        submission: PaykitLightningSubmission,
    ) {
        val claimed = runCatching { journal.claimInvoice(attemptId, bolt11, paymentHash, submission) }
            .getOrElse { if (it is PaykitRailNotSent) throw it else null }
            ?: throw MethodException.NotSubmitted("journal unavailable")
        if (claimed.state != PaykitMethodAttempt.State.SUBMITTING) throw PaykitRailNotSent("attempt ended")
    }

    // Only once the rail saved its record, which tells from then on whether the payment went out.
    private fun markHandedOver(attemptId: String) {
        val saved = saveBeforeSend(attemptId) { it.copy(isUnsent = false) }
        if (saved.state != PaykitMethodAttempt.State.SUBMITTING) throw PaykitRailNotSent("attempt ended")
    }

    // Saved only on an attempt still submitting; nothing is sent unless it is.
    private fun saveBeforeSend(
        attemptId: String,
        change: (PaykitMethodAttempt) -> PaykitMethodAttempt,
    ): PaykitMethodAttempt = runCatching {
        journal.update(attemptId) { if (it.state == PaykitMethodAttempt.State.SUBMITTING) change(it) else it }
    }.getOrNull() ?: throw MethodException.NotSubmitted("journal unavailable")

    // Once something may have gone out, a journal failure leaves the attempt pending, never unknown or failed.
    private fun saveAfterSend(
        attemptId: String,
        change: (PaykitMethodAttempt) -> PaykitMethodAttempt,
    ): PaykitMethodAttempt? = runCatching { journal.update(attemptId, change) }
        .onFailure { Logger.warn("Failed to save Paykit method attempt '$attemptId'", it, context = TAG) }
        .getOrNull()
}
