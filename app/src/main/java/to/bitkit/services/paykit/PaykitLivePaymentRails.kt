package to.bitkit.services.paykit

import androidx.annotation.VisibleForTesting
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.DecodingException
import com.synonym.bitkitcore.LightningInvoice
import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import com.synonym.bitkitcore.Scanner
import com.synonym.paykit.Amount
import dagger.Lazy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.NodeException
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import org.lightningdevkit.ldknode.SpendableUtxo
import to.bitkit.async.appScope
import to.bitkit.data.CacheStore
import to.bitkit.data.PaykitSwapHold
import to.bitkit.data.SettingsStore
import to.bitkit.data.SparkPayoutChain
import to.bitkit.data.SparkPayoutChain.Companion.RULED_OUT_CONFIRMATIONS
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.isDefiniteHardwarePreBroadcastFailure
import to.bitkit.ext.isHardwareBroadcastNotSubmitted
import to.bitkit.ext.isProvenHardwareRefusal
import to.bitkit.ext.isSameAddress
import to.bitkit.ext.limitComment
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.toHex
import to.bitkit.models.TransactionSpeed
import to.bitkit.models.safe
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.CurrencyRepo
import to.bitkit.repositories.EarlierSend
import to.bitkit.repositories.LightningRail
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.LnurlInvoiceTimeoutError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendInput
import to.bitkit.repositories.OnchainSendNotDispatchedError
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.OnchainSendPendingError
import to.bitkit.repositories.PaymentPendingException
import to.bitkit.repositories.PreActivityMetadataRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.QuickPayRepo
import to.bitkit.repositories.SparkLightningSend
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.TrezorRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.CoreService
import to.bitkit.services.LightningService
import to.bitkit.services.paykit.PaykitPaymentFailure.ALREADY_PAID
import to.bitkit.services.paykit.PaykitPaymentFailure.INVOICE_PENDING
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import to.bitkit.utils.NetworkValidationHelper
import to.bitkit.utils.asNodeException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

/**
 * The wallet's real rails under the Paykit payment method: Lightning through [LightningRepo] (channels, else Spark),
 * LNURL-pay through bitkit-core, on-chain from savings, as a hardware wallet signed it, or from spending as a Spark
 * withdrawal, else a Pubky Swaps route.
 */
@Singleton
class PaykitLivePaymentRails @Inject constructor(
    private val lightningRepo: Lazy<LightningRepo>,
    private val lightningService: Lazy<LightningService>,
    private val sparkRepo: Lazy<SparkRepo>,
    private val walletRepo: Lazy<WalletRepo>,
    private val coreService: Lazy<CoreService>,
    private val swaps: Lazy<PubkySwapsRouteRepo>,
    private val trezorRepo: Lazy<TrezorRepo>,
    private val currencyRepo: Lazy<CurrencyRepo>,
    private val chain: SparkPayoutChain,
    private val settingsStore: SettingsStore,
    private val store: PaykitWalletStore,
    private val stage: PaykitPaymentPlanStage,
    private val cacheStore: CacheStore,
    private val activityRepo: Lazy<ActivityRepo>,
    private val preActivityMetadataRepo: Lazy<PreActivityMetadataRepo>,
    private val quickPayRepo: Lazy<QuickPayRepo>,
    @BgDispatcher bgDispatcher: CoroutineDispatcher,
) : PaykitPaymentRails, PaykitHoldPayer {
    companion object {
        private const val TAG = "PaykitRails"
        private const val MSATS_PER_SAT = 1000uL
        private const val MS_PER_SECOND = 1000L
        private const val ONCHAIN_SENDS_FILE = "paykit-onchain-sends.json"

        /** Well below the 30 seconds Paykit waits for a payment method. */
        private val ADDRESS_LOOKUP_TIMEOUT = 10.seconds

        /** How long the service of an LNURL has to say what it takes, before it is asked for an invoice. */
        private val LNURL_LIMITS_TIMEOUT = 9.seconds

        /** As long as Send waits to hear of an earlier payment of an invoice. */
        private val EARLIER_SEND_TIMEOUT = 3.seconds

        /** Spark has no limit of its own for a quote, which can take it minutes. */
        private val SPENDING_QUOTE_TIMEOUT = 3.minutes

        /** Which of the wallet's calls to a Lightning send's check comes right before the send leaves. */
        private const val LAST_CHECK = 2

        /**
         * Whether a refused send went nowhere: it isn't [known], or, for an invoice paid only this once such as a
         * swap's hold, its one try failed. A user's own invoice may be tried again under the same hash, so a failure
         * there can be an older try's.
         */
        fun isUnsent(known: PaykitRailPayment?, isFreshInvoice: Boolean): Boolean =
            known == null || isFreshInvoice && known.status == PaykitRailPayment.Status.FAILED

        /** As much of [comment] as an LNURL-pay endpoint takes, null when it takes none. */
        fun acceptedComment(data: LnurlPayData, comment: String?): String? =
            comment?.let(data::limitComment)?.takeIf { it.isNotBlank() }

        /**
         * Where the savings [send] in doubt stands, of which [candidateTxid] or a later try may have gone out. While
         * the wallet's on-chain send journal holds it, its evidence decides; once a later send replaced it, only a
         * confirmed try proves it paid. It is unpaid only once the user canceled it and the coins' way back or another
         * spend of one of them ([isSpentElsewhere]) is deep enough in the chain of [tipHeight] that no try can confirm
         * any more, see [isFinal]. Anything short of that stays pending: the send went to the wallet, and a false
         * failure would pay twice.
         */
        fun savingsStatus(
            send: PaykitRailOnchainSend,
            candidateTxid: String,
            current: OnchainSendAttempt?,
            payments: List<PaymentDetails>?,
            isSpentElsewhere: Boolean = false,
            tipHeight: UInt? = null,
        ): PaykitRailOnchainStatus {
            val heldTxids = current?.let { listOfNotNull(it.txid) + it.candidateTxids }.orEmpty()
            val isHeld = heldTxids.any { it.equals(candidateTxid, ignoreCase = true) }
            if (current != null && isHeld) {
                val txid = current.txid?.takeIf { current.hasPositiveEvidence }
                return txid?.let { PaykitRailOnchainStatus.Sent(it) } ?: PaykitRailOnchainStatus.Pending
            }
            payments ?: return PaykitRailOnchainStatus.Pending
            val paid = (listOf(candidateTxid) + send.retriedTxids).firstOrNull { txid ->
                payments.onchain(txid).any { it.status is ConfirmationStatus.Confirmed }
            }
            val isReturned = send.releaseTxid?.let { payments.onchain(it) }.orEmpty().any { it.isFinal(tipHeight) }
            val isRuledOut = isSpentElsewhere || isReturned
            return when {
                paid != null -> PaykitRailOnchainStatus.Sent(paid)
                send.released && isRuledOut -> PaykitRailOnchainStatus.Failed
                else -> PaykitRailOnchainStatus.Pending
            }
        }

        private fun List<PaymentDetails>.onchain(txid: String): List<PaymentKind.Onchain> =
            mapNotNull { it.kind as? PaymentKind.Onchain }.filter { it.txid.equals(txid, ignoreCase = true) }

        /** Whether another spend of this transaction's coins is ruled out. Not while the [tipHeight] isn't known. */
        private fun PaymentKind.Onchain.isFinal(tipHeight: UInt?): Boolean {
            val height = (status as? ConfirmationStatus.Confirmed)?.height ?: return false
            return tipHeight != null && tipHeight.toLong() - height.toLong() + 1 >= RULED_OUT_CONFIRMATIONS.toLong()
        }

        /**
         * One outcome from both rails, since an invoice retried on the other rail is listed by each: a settled payment
         * is settled whichever rail paid it, and a failure counts only on the [rail] that sent it, or on either when
         * that isn't known, while neither rail has it pending or can't tell.
         */
        fun combined(node: PaykitRailPayment?, spark: PaykitRailPayment?, rail: LightningRail?): PaykitRailPayment? {
            val both = listOfNotNull(node, spark)
            return both.firstOrNull { it.status == PaykitRailPayment.Status.SUCCEEDED }
                ?: both.firstOrNull { it.status == PaykitRailPayment.Status.PENDING }
                ?: both.firstOrNull { rail == null || it.rail == rail }
        }

        /** Whether the node refused a send before anything went out: it is stopped, or can't start this payment. */
        private fun isRefusedByNode(error: Throwable): Boolean = when (error.asNodeException()) {
            is NodeException.NotRunning,
            is NodeException.InvalidInvoice,
            is NodeException.InvalidAmount,
            is NodeException.PaymentSendingFailed,
            -> true
            else -> false
        }
    }

    private val scope = appScope(bgDispatcher, TAG)

    // Why the node gave up on a payment, by payment hash: only its event says so, its payment list doesn't.
    private val nodeFailures = ConcurrentHashMap<String, PaykitPaymentFailure>()
    private val failureWatch = scope.launch(start = CoroutineStart.LAZY) {
        lightningRepo.get().nodeEvents.filterIsInstance<Event.PaymentFailed>().collect(::noteFailure)
    }

    private fun noteFailure(event: Event.PaymentFailed) {
        val hash = event.paymentHash?.lowercase() ?: return
        nodeFailures[hash] = PaykitPaymentFailure.of(event.reason) ?: return
    }

    // The comment sent for each LNURL invoice, by payment hash, until the invoice is paid.
    private val sentComments = ConcurrentHashMap<String, String>()

    // The payers' attempts the wallet looked at the chain for, as Paykit asks about a payment until it has arrived.
    private val lookedFor = ConcurrentHashMap.newKeySet<String>()

    private val spending by lazy {
        PaykitSpendingOnchain(
            sparkRepo = sparkRepo.get(),
            swaps = swaps.get(),
            holds = this,
            sends = PaykitRailOnchainSends(
                PaykitJsonFile(
                    store.file(ONCHAIN_SENDS_FILE),
                    MapSerializer(String.serializer(), PaykitRailOnchainSend.serializer()),
                    store = store,
                ) { emptyMap() },
            ),
        )
    }

    /** What is kept of an on-chain attempt's send, null for others and for one that can't be read. */
    fun onchainRecord(attemptId: String): PaykitRailOnchainSend? = spending.record(attemptId)

    /** Keeps every transaction of a savings send before it goes out again, or throws and it must not. */
    fun noteSavingsRetried(attemptId: String, txids: List<String>) = spending.noteRetried(attemptId, txids)

    /** Keeps that a savings send of [inputs] was canceled and what takes them back, or throws and they stay held. */
    fun noteSavingsReleased(attemptId: String, releaseTxid: String?, inputs: List<OnchainSendInput>) =
        spending.noteReleased(attemptId, releaseTxid, inputs)

    /**
     * What paying [sats] to [address] from spending costs now, shown for review and then the payment's cap, or why
     * spending can't pay it, as when no quote comes in time. A swap never pays a request. Reserves and commits nothing.
     */
    suspend fun spendingOnchainQuote(
        address: String,
        sats: ULong,
        contact: String?,
        isRequest: Boolean,
    ): PaykitSpendingQuote =
        withTimeoutOrNull(SPENDING_QUOTE_TIMEOUT) { spending.quote(address, sats, contact, allowsSwap = !isRequest) }
            ?: PaykitSpendingQuote.NoRoute.also {
                Logger.warn("Timed out quoting an on-chain payment from spending", context = TAG)
            }

    override fun isNodeRunning(): Boolean = lightningRepo.get().lightningState.value.nodeLifecycleState.isRunning()

    override fun canPayWithSparkAlone(bolt11: String, sats: ULong): Boolean =
        lightningRepo.get().canPayWithSparkAlone(sats, bolt11)

    override val paymentChanges: Flow<Unit>
        get() {
            val repo = lightningRepo.get()
            val starts = repo.lightningState.map { it.nodeLifecycleState.isRunning() }.distinctUntilChanged()
                .drop(1).filter { it }.map {}
            val changes = repo.nodeEvents.filter {
                when (it) {
                    // Its reason is needed before the payment is looked up.
                    is Event.PaymentFailed -> noteFailure(it).let { true }
                    is Event.PaymentSuccessful, is Event.OnchainTransactionConfirmed,
                    is Event.OnchainTransactionEvicted, is Event.OnchainTransactionReceived,
                    is Event.OnchainTransactionReplaced, is Event.OnchainTransactionReorged,
                    -> true

                    else -> false
                }
            }.map {}
            return merge(starts, changes)
        }

    override fun spendableSats(): PaykitSpendable {
        // Only while a payment is made: right after the node's start, a look ahead would lower the shown limit before
        // the channels are published.
        val wallet = walletRepo.get()
        val balances = if (stagedPlan() != null) wallet.refreshMaxSendLightning() else wallet.balanceState.value
        val withdrawable = sparkRepo.get().state.value.run { if (isUsable) balanceSats else 0uL }
        return PaykitSpendable(
            lightning = balances.maxSendLightningSats,
            onchain = balances.maxSendOnchainSats,
            spendingOnchain = maxOf(balances.maxSendLightningSats, withdrawable),
        )
    }

    override fun stagedPlan(): PaykitPaymentPlan? = stage.plans.current

    override fun began(plan: PaykitPaymentPlan, attemptId: String): Boolean = stage.plans.began(plan, attemptId)

    override fun preview(): PaykitPreview? = stage.plans.preview

    override fun estimatedSats(amount: Amount): ULong? = amount.value.toBigDecimalOrNull()?.let {
        currencyRepo.get().convertFiatToSats(it, amount.asset.uppercase()).getOrNull()
    }

    override fun paymentHash(bolt11: String): String? =
        runCatching { Bolt11Invoice.fromStr(bolt11).paymentHash().lowercase() }.getOrNull()

    override fun invoiceRefusal(bolt11: String, amountMsats: ULong?): PaykitPaymentFailure? {
        val invoice = runCatching { Bolt11Invoice.fromStr(bolt11) }.getOrNull()
            ?: return PaykitPaymentFailure.ENDPOINT_UNUSABLE
        return refusal(invoice, amountMsats)
    }

    @VisibleForTesting
    internal fun refusal(invoice: Bolt11Invoice, amountMsats: ULong?): PaykitPaymentFailure? {
        val asked = invoice.amountMilliSatoshis()
        return when {
            NetworkValidationHelper.isNetworkMismatch(invoice.network(), Env.network) ->
                PaykitPaymentFailure.ENDPOINT_UNUSABLE

            invoice.isExpired() -> PaykitPaymentFailure.INVOICE_EXPIRED
            amountMsats != null && asked != null && asked != amountMsats -> PaykitPaymentFailure.INVOICE_MISMATCH
            invoice.routeHints().any { it.isNotEmpty() } -> null
            lightningRepo.get().canRouteWithoutHints(invoice.recoverPayeePubKey()) -> null
            else -> PaykitPaymentFailure.ENDPOINT_UNUSABLE
        }
    }

    override suspend fun invoice(lnurl: String, amountMsats: ULong, comment: String?): String {
        // On a job of its own, as the call itself doesn't end with its caller. No invoice is asked for after its time.
        val decoding = scope.async { runSuspendCatching { coreService.get().decode(lnurl) } }
        val scan = (withTimeoutOrNull(LNURL_LIMITS_TIMEOUT) { decoding.await() } ?: throw LnurlInvoiceTimeoutError())
            .getOrElse { if (it is DecodingException.InvalidFormat) null else throw it }
        val data = (scan as? Scanner.LnurlPay)?.data
        val limits = PaykitLnurlLimits(minMsats = data?.minSendable ?: 0uL, maxMsats = data?.maxSendable ?: 0uL)
        val refusal = limits.refusal(amountMsats)
        if (data == null || refusal != null) {
            throw PaykitRailNotSent(
                reason = "LNURL can't take the amount",
                failure = refusal,
                minimumSats = limits.minimumSats.takeIf { refusal == PaykitPaymentFailure.BELOW_MINIMUM },
            )
        }
        val sentComment = acceptedComment(data, comment)
        val invoice = lightningRepo.get().fetchLnurlInvoice(data, amountMsats, sentComment).getOrThrow()
        val invoiceMsats = invoiceMsats(invoice.bolt11)
        if (invoiceMsats != amountMsats) {
            throw PaykitRailNotSent("LNURL invoice amount differs", PaykitPaymentFailure.INVOICE_MISMATCH)
        }
        if (sentComment != null) keepComment(invoice, sentComment)
        return invoice.bolt11
    }

    /** Shows [comment] on the payment of [invoice] once it is sent, unless the invoice says something. */
    @VisibleForTesting
    internal fun keepComment(invoice: LightningInvoice, comment: String) {
        if (!invoice.description.isNullOrEmpty()) return
        sentComments[invoice.paymentHash.toHex()] = comment
    }

    override suspend fun payLightning(
        bolt11: String,
        amountMsats: ULong,
        maxRoutingFeeMsats: ULong?,
        tags: List<String>,
        sparkOnly: Boolean,
        beforeSubmit: (PaykitLightningSubmission) -> Unit,
    ) {
        val invoiceMsats = invoiceMsats(bolt11)
        val sats = when {
            invoiceMsats != null && invoiceMsats != amountMsats ->
                throw PaykitRailNotSent("invoice amount differs", PaykitPaymentFailure.INVOICE_MISMATCH)

            invoiceMsats != null -> null
            // The rails take whole sats here, so a fraction is rounded up, as the review showed it.
            else -> PaykitBitcoin.satsRoundedUp(amountMsats)
        }
        val paymentHash = paymentHash(bolt11) ?: throw PaykitRailNotSent("invalid invoice")
        labelled(paymentHash, tags) { setLabels ->
            submit(
                paymentHash = paymentHash,
                bolt11 = bolt11,
                sats = sats,
                reason = "lightning send refused",
                maxRoutingFeeMsat = maxRoutingFeeMsats,
                sparkOnly = sparkOnly,
                onAdmitted = setLabels,
                beforeSubmit = beforeSubmit,
            )
        }
    }

    /**
     * Runs [send], which sets [tags] and the comment once the payment may leave, as the wallet can record it at any
     * moment then. Not earlier, as a payment of the invoice that settles meanwhile would take them. When nothing went
     * out, what an earlier payment of the invoice had is put back.
     */
    @VisibleForTesting
    internal suspend fun labelled(
        paymentHash: String,
        tags: List<String>,
        send: suspend (setLabels: suspend () -> Unit) -> Unit,
    ) {
        val comment = sentComments.remove(paymentHash)
        var putBack: suspend () -> Unit = {}
        try {
            send {
                // A payment that may leave isn't stopped by a cancellation any more.
                withContext(NonCancellable) {
                    runSuspendCatching { label(paymentHash, tags, comment) }
                        .onSuccess { putBack = it }
                        .onFailure { Logger.warn("Failed to label a payment", it, context = TAG) }
                }
            }
        } catch (error: PaykitRailNotSent) {
            putBack()
            throw error
        }
        runSuspendCatching {
            cacheStore.data.first().pendingLightningMessages[paymentHash]
                ?.let { activityRepo.get().setLightningMessageIfEmpty(paymentHash, it) }
        }.onFailure { Logger.warn("Failed to show the comment of a payment", it, context = TAG) }
    }

    // Returns what puts back the labels an earlier payment of the invoice had.
    private suspend fun label(paymentHash: String, tags: List<String>, comment: String?): suspend () -> Unit {
        val metadata = preActivityMetadataRepo.get()
        val activity = activityRepo.get()
        val earlierComment = cacheStore.data.first().pendingLightningMessages[paymentHash]
        val earlierTags = if (tags.isEmpty()) null else metadata.getPreActivityMetadata(paymentHash).getOrNull()
        if (comment != null) activity.savePendingLightningMessage(paymentHash, comment)
        if (tags.isNotEmpty()) {
            metadata.savePreActivityMetadata(
                id = paymentHash,
                paymentHash = paymentHash,
                address = "",
                isReceive = false,
                tags = tags,
            )
        }
        return {
            when {
                tags.isEmpty() -> Unit
                earlierTags != null -> metadata.addPreActivityMetadata(earlierTags)
                else -> metadata.deletePreActivityMetadata(paymentHash)
            }
            when {
                comment == null -> Unit
                earlierComment != null -> activity.savePendingLightningMessage(paymentHash, earlierComment)
                else -> activity.clearPendingLightningMessage(paymentHash)
            }
        }
    }

    override fun lightningSpendableSats(): ULong = spendableSats().lightning

    override suspend fun labelHold(paymentHash: String, hold: PaykitSwapHold) =
        cacheStore.addPaykitSwapHold(paymentHash, hold)

    override suspend fun payHold(
        bolt11: String,
        maxRoutingFeeSats: ULong?,
        tags: List<String>,
        beforeSubmit: () -> Unit,
    ) {
        val paymentHash = paymentHash(bolt11) ?: throw PaykitRailNotSent("invalid invoice")
        labelled(paymentHash, tags) { setLabels ->
            submit(
                paymentHash = paymentHash,
                bolt11 = bolt11,
                sats = null,
                reason = "swap hold invoice refused",
                isFreshInvoice = true,
                maxRoutingFeeMsat = maxRoutingFeeSats?.let { it.safe() * MSATS_PER_SAT.safe() },
                onAdmitted = setLabels,
                beforeSubmit = { beforeSubmit() },
            )
        }
    }

    @VisibleForTesting
    internal suspend fun submit(
        paymentHash: String,
        bolt11: String,
        sats: ULong?,
        reason: String,
        isFreshInvoice: Boolean = false,
        maxRoutingFeeMsat: ULong? = null,
        sparkOnly: Boolean = false,
        onAdmitted: suspend () -> Unit = {},
        beforeSubmit: (PaykitLightningSubmission) -> Unit = {},
    ) {
        val repo = lightningRepo.get()
        failureWatch.start()
        // Asked once the invoice's earlier sends were checked, and again as the last step before this one leaves.
        var checks = 0
        var refusal: Throwable? = null
        var sentOver: LightningRail? = null
        var earlierOnSpark: SparkPaymentStatus? = null
        val result = repo.payInvoiceRecheckedAtSubmission(bolt11, sats, null, maxRoutingFeeMsat, sparkOnly) { rail ->
            checks++
            sentOver = rail
            if (checks < LAST_CHECK) {
                // A Spark send of the invoice is another payment's. Spark answers with it, so nothing is sent for this
                // one, and one still in doubt keeps its own retry.
                val earlier = sparkSendStatus(paymentHash).also { earlierOnSpark = it }
                if (earlier == SparkPaymentStatus.COMPLETED || earlier == SparkPaymentStatus.PENDING) {
                    return@payInvoiceRecheckedAtSubmission false
                }
            }
            val ask = { isLeaving: Boolean ->
                runCatching { beforeSubmit(submission(rail, paymentHash, isLeaving)) }.exceptionOrNull()
            }
            if (checks >= LAST_CHECK) refusal = ask(checks > LAST_CHECK)
            if (checks == LAST_CHECK && refusal == null) {
                onAdmitted()
                // That took a moment, so it is asked again.
                refusal = ask(true)
            }
            // A try the node is about to send doesn't keep the reason the one before ended with.
            val isSubmitting = checks >= LAST_CHECK && refusal == null && rail == LightningRail.Ldk
            if (isSubmitting) nodeFailures.remove(paymentHash.lowercase())
            refusal == null
        }
        // Spark asks again before it repeats a try, whose end only the rails can tell then.
        if (checks <= LAST_CHECK) refusal?.let { throw it }
        val error = result.exceptionOrNull()
        if (checks < LAST_CHECK) {
            // The answer is that of an earlier send of the invoice, or says why this one never left.
            Logger.warn("Refused Paykit Lightning send before submission", error, context = TAG)
            val failure = when {
                error == null || earlierOnSpark == SparkPaymentStatus.COMPLETED -> ALREADY_PAID
                error is PaymentPendingException || earlierOnSpark == SparkPaymentStatus.PENDING -> INVOICE_PENDING
                else -> PaykitPaymentFailure.of(error)
            }
            throw PaykitRailNotSent(reason, failure)
        }
        error ?: return
        if (isRefusedByNode(error)) {
            Logger.warn("Refused Paykit Lightning send in the node", error, context = TAG)
            throw PaykitRailNotSent(reason, PaykitPaymentFailure.of(error))
        }
        if (error.asNodeException() is NodeException.DuplicatePayment) {
            Logger.warn("Refused Paykit Lightning send of an invoice sent before", error, context = TAG)
            val earlier = runSuspendCatching { lightningPayment(paymentHash, sentOver) }.getOrNull()?.status
            val failure = when (earlier) {
                PaykitRailPayment.Status.SUCCEEDED -> ALREADY_PAID
                PaykitRailPayment.Status.FAILED -> null
                // The wallet's own invoice, which the node refuses the same way, has no earlier send.
                else -> INVOICE_PENDING.takeIf { error is PaymentPendingException }
            }
            throw PaykitRailNotSent(reason, failure)
        }
        // The node saves its record only after sending, so when it couldn't, the payment may be out.
        if (error is PaymentPendingException && sentOver == LightningRail.Ldk) throw error
        // Only a send its own rail lacks and the other has neither pending nor paid, both having listed their payments,
        // is one that went nowhere.
        val known = runSuspendCatching { lightningPayment(paymentHash, sentOver) }.getOrElse { throw error }
        if (isUnsent(known, isFreshInvoice) && repo.canListSparkPayments()) {
            Logger.warn("Refused Paykit Lightning send before submission", error, context = TAG)
            throw PaykitRailNotSent(reason, PaykitPaymentFailure.of(refusal ?: error))
        }
        throw error
    }

    private suspend fun sparkSendStatus(paymentHash: String): SparkPaymentStatus? =
        (lightningRepo.get().sparkLightningSend(paymentHash) as? SparkLightningSend.Found)?.status

    private fun submission(rail: LightningRail, paymentHash: String, isLeaving: Boolean) = PaykitLightningSubmission(
        rail = rail,
        nodeRecordMs = lightningRepo.get().takeIf { rail == LightningRail.Ldk }?.nodePayment(paymentHash)?.changedAtMs,
        isLeaving = isLeaving,
    )

    private val PaymentDetails.changedAtMs: Long get() = latestUpdateTimestamp.toLong() * MS_PER_SECOND

    override suspend fun lightningPayment(paymentHash: String, rail: LightningRail?): PaykitRailPayment? {
        val repo = lightningRepo.get()
        // One that Spark sent and has as paid needs nothing from the node, whose list can wait for a wallet sync.
        if (rail == LightningRail.Spark) {
            sparkPayment(paymentHash)
                ?.takeIf { it.status == PaykitRailPayment.Status.SUCCEEDED && it.preimage != null }
                ?.let { return it }
        }
        // A node that can't list its payments may hold this one, so it can't tell yet. A starting one answers only once
        // it runs, which a payment that left on Spark needn't wait for.
        val payments = if (rail == LightningRail.Spark && !isNodeRunning()) {
            null
        } else {
            // One that went through is asked for alone first: the list of all payments waits for a wallet sync.
            repo.paidNodeSend(paymentHash)?.let(::listOf) ?: repo.listPaymentsOrNull()
        }
        val node = if (payments == null) {
            PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        } else {
            // The node lists payments in no order, so a paid attempt beats a pending one, which beats a failed one.
            payments.filter {
                it.direction == PaymentDirection.OUTBOUND &&
                    (it.kind as? PaymentKind.Bolt11)?.hash.equals(paymentHash, ignoreCase = true)
            }.maxByOrNull {
                when (it.status) {
                    PaymentStatus.SUCCEEDED -> 2
                    PaymentStatus.PENDING -> 1
                    PaymentStatus.FAILED -> 0
                }
            }?.let {
                PaykitRailPayment(
                    status = when (it.status) {
                        PaymentStatus.PENDING -> PaykitRailPayment.Status.PENDING
                        PaymentStatus.SUCCEEDED -> PaykitRailPayment.Status.SUCCEEDED
                        PaymentStatus.FAILED -> PaykitRailPayment.Status.FAILED
                    },
                    preimage = (it.kind as PaymentKind.Bolt11).preimage,
                    timestampMs = it.changedAtMs,
                    failure = nodeFailures[paymentHash.lowercase()]?.takeIf { _ -> it.status == PaymentStatus.FAILED },
                    rail = LightningRail.Ldk,
                )
            }
        }
        return combined(node, sparkPayment(paymentHash), rail)
    }

    private suspend fun sparkPayment(paymentHash: String): PaykitRailPayment? =
        when (val send = lightningRepo.get().sparkLightningSend(paymentHash)) {
            is SparkLightningSend.Found -> PaykitRailPayment(
                status = when (send.status) {
                    SparkPaymentStatus.COMPLETED -> PaykitRailPayment.Status.SUCCEEDED
                    SparkPaymentStatus.FAILED -> PaykitRailPayment.Status.FAILED
                    SparkPaymentStatus.PENDING -> PaykitRailPayment.Status.PENDING
                },
                preimage = send.preimage,
                timestampMs = send.timestampSeconds?.let { it.toLong() * MS_PER_SECOND },
                rail = LightningRail.Spark,
            )

            SparkLightningSend.NotFound -> null
            SparkLightningSend.Unavailable -> PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        }

    override suspend fun earlierSend(bolt11: String, paymentHash: String): PaykitRailPayment.Status? {
        val lightning = lightningRepo.get()
        val told = withTimeoutOrNull(EARLIER_SEND_TIMEOUT) { askEarlierSend(bolt11, paymentHash) }
            ?: Result.failure(AppError("Earlier send of an invoice not found out in time"))
        when (told.getOrNull()) {
            is EarlierSend.Paid -> return PaykitRailPayment.Status.SUCCEEDED
            is EarlierSend.Pending -> return PaykitRailPayment.Status.PENDING
            null -> Unit
        }
        // One kept as given to a rail is open while that can't tell its end, as when it isn't running.
        val isOpen = told.isFailure && lightning.isKeptSparkSendOpen(paymentHash) ||
            lightning.isNodeSendOpen(paymentHash)
        if (isOpen) return PaykitRailPayment.Status.PENDING
        told.onFailure { throw it }
        return null
    }

    /** What the app knows itself comes first, as a rail may not run or can take too long to tell. */
    private suspend fun askEarlierSend(bolt11: String, paymentHash: String): Result<EarlierSend?> {
        // An activity that can't be read says nothing of a payment.
        val activity = activityRepo.get().getActivity(paymentHash).getOrNull() as? Activity.Lightning
        when (activity?.v1?.takeIf { it.txType == PaymentType.SENT }?.status) {
            PaymentState.SUCCEEDED -> return Result.success(EarlierSend.Paid(paymentHash))
            PaymentState.PENDING -> return Result.success(EarlierSend.Pending(paymentHash))
            PaymentState.FAILED, null -> Unit
        }
        // QuickPay has one open before a rail gets it, and while none can tell how it ended.
        if (hasOpenQuickPay(paymentHash)) return Result.success(EarlierSend.Pending(paymentHash))
        return lightningRepo.get().earlierSend(bolt11, paymentHash)
    }

    private suspend fun hasOpenQuickPay(paymentHash: String): Boolean =
        runSuspendCatching { quickPayRepo.get().hasOpen(paymentHash) }
            .onFailure { Logger.warn("Failed to look for an open QuickPay of an invoice", it, context = TAG) }
            .getOrDefault(false)

    override suspend fun listsSparkPayments(sinceMs: Long): Boolean =
        !sparkRepo.get().mayLackPayments(madeAt = sinceMs / MS_PER_SECOND)

    override suspend fun sendOnchain(
        address: String,
        sats: ULong,
        satsPerVbyte: UInt,
        viaSpending: Boolean,
        maxFeeSats: ULong?,
        attemptId: String,
        note: String,
        savings: PaykitSavingsChoice,
        payee: String?,
        swapProvider: String?,
        isWalletOpen: () -> Boolean,
        onBegun: () -> Unit,
        beforeSubmit: () -> Unit,
        onTxid: suspend (String) -> Unit,
    ): String {
        if (viaSpending) {
            return spending.send(
                address = address,
                sats = sats,
                maxFeeSats = maxFeeSats,
                attemptId = attemptId,
                note = note,
                tags = savings.tags,
                contact = payee,
                swapProvider = swapProvider,
                isWalletOpen = isWalletOpen,
                onBegun = onBegun,
                beforeSubmit = beforeSubmit,
                onTxid = onTxid,
            )
        }
        // Saved before the wallet is asked to send, and given the prepared transaction's txid before it goes out, so a
        // restart finds the send; only a refusal marks it never sent.
        spending.beginSavingsSend(attemptId, address, sats, isWalletOpen, onBegun)
        var isPrepared = false
        var broadcast: String? = null
        val outcome = lightningRepo.get().sendOnChain(
            address = address,
            sats = sats,
            speed = TransactionSpeed.Custom(satsPerVbyte),
            // The wallet reads a coin's value itself, as when it recovers a send from its saved inputs.
            utxosToSpend = savings.coins?.map { SpendableUtxo(OutPoint(it.txid, it.vout), 0uL) },
            isMaxAmount = savings.sendMax && isWholeWallet(savings.coins),
            tags = savings.tags,
            // A prepared fee above the reviewed one sends nothing.
            approvedMiningFeeSats = maxFeeSats,
            recheckBeforeSubmission = { beforeSubmit() },
            onPrepared = { txid ->
                isPrepared = true
                spending.notePrepared(attemptId, txid)
            },
            onBroadcast = { txid ->
                broadcast = txid
                spending.noteSavingsBroadcast(attemptId, txid)
                onTxid(txid)
            },
            paykitAttemptId = attemptId,
        ).getOrElse {
            // The send may have been dispatched: its candidate is kept, so a later look-up tells whether it paid.
            if (it is OnchainSendPendingError && broadcast == null) {
                it.txid?.let { txid -> spending.noteSavingsInDoubt(attemptId, txid) }
                throw PaykitRailInDoubt()
            }
            // Without a transaction nothing can be out. With one, only an error that says so shows it never left.
            if (!isPrepared || it is OnchainSendNotDispatchedError || it is OnchainSendBlockedError) {
                spending.noteNotSent(attemptId)
                Logger.warn("Refused Paykit on-chain send before broadcast", it, context = TAG)
                throw PaykitRailNotSent("on-chain send not sent", PaykitPaymentFailure.of(it))
            }
            throw it
        }
        return when (outcome) {
            is OnchainSendOutcome.Accepted -> {
                // Not waited for: the payment is made, and Paykit waits for the answer.
                scope.launch {
                    lightningRepo.get().sync()
                    activityRepo.get().syncActivities()
                }
                outcome.txid
            }

            is OnchainSendOutcome.Rejected, is OnchainSendOutcome.Unknown -> {
                spending.noteSavingsInDoubt(attemptId, outcome.txid)
                throw PaykitRailInDoubt()
            }
        }
    }

    // A send of everything sweeps whatever the wallet holds, so it is one only while the user picked every coin; else
    // the picked coins alone pay the amount.
    private suspend fun isWholeWallet(coins: List<OnchainSendInput>?): Boolean {
        coins ?: return true
        val spendable = lightningRepo.get().listSpendableOutputs().getOrNull() ?: return false
        return spendable.map { OnchainSendInput(it.outpoint.txid, it.outpoint.vout) }.toSet() == coins.toSet()
    }

    override suspend fun sendSigned(
        address: String,
        sats: ULong,
        transaction: PaykitSignedTransaction,
        attemptId: String,
        isWalletOpen: () -> Boolean,
        onBegun: () -> Unit,
        beforeSubmit: () -> Unit,
    ): String {
        if (!transaction.pays(address, sats)) throw PaykitRailNotSent("signed transaction pays something else")
        val mayBeOut = spending.beginSignedSend(attemptId, address, sats, transaction.txid, isWalletOpen, onBegun)
        var isHandedOver = false
        trezorRepo.get().broadcastRawTxAtBoundary(transaction.bytes, paymentDeadlineAt = null) {
            beforeSubmit()
            spending.notePrepared(attemptId, transaction.txid)
            isHandedOver = true
        }.onFailure {
            // Nothing about this broadcast tells what became of one before it.
            val isRefused = it.isProvenHardwareRefusal() &&
                !spending.mayBeOutForAnother(attemptId, transaction.txid)
            val isUnsent = !isHandedOver || it.isDefiniteHardwarePreBroadcastFailure() ||
                it.isHardwareBroadcastNotSubmitted() || isRefused
            if (mayBeOut || transaction.mayBeOut || !isUnsent) throw PaykitRailInDoubt()
            spending.noteSignedNotSent(attemptId)
            throw PaykitRailNotSent("signed transaction not broadcast", PaykitPaymentFailure.of(it))
        }
        // An earlier payment made with the same transaction can have been found paid meanwhile.
        if (!spending.claimSent(attemptId, transaction.txid)) throw PaykitRailInDoubt()
        return transaction.txid
    }

    // The node never sees a hardware wallet's transaction, so the payee's address shows whether it went out, or its
    // block once the payee spent it.
    private suspend fun signedStatus(address: String, txid: String): PaykitRailOnchainStatus {
        val outputs = runSuspendCatching {
            answeredInTime { coreService.get().onchain.unspentOutputs(address, it, Env.network) }
        }.onFailure { Logger.warn("Failed to look up signed transaction '$txid'", it, context = TAG) }.getOrNull()
        val isOut = outputs?.any { it.txid.equals(txid, ignoreCase = true) } == true || chain.isMined(txid) == true
        return if (isOut) PaykitRailOnchainStatus.Sent(txid) else PaykitRailOnchainStatus.Pending
    }

    override suspend fun signedSend(address: String, transaction: PaykitSignedTransaction): PaykitRailOnchainStatus {
        val sent = signedStatus(address, transaction.txid)
        if (sent is PaykitRailOnchainStatus.Sent) return sent
        val spender = transaction.inputs()
            .firstNotNullOfOrNull { chain.confirmedSpender(it.txid, it.vout, own = transaction.txid) }
        return when {
            spender == null -> PaykitRailOnchainStatus.Pending
            spender.equals(transaction.txid, ignoreCase = true) -> PaykitRailOnchainStatus.Sent(transaction.txid)
            else -> PaykitRailOnchainStatus.Failed
        }
    }

    override suspend fun isOnchainSent(txid: String): Boolean =
        spending.isSent(txid) || lightningService.get().walletKnowsTransaction(txid)

    override suspend fun onchainSend(attemptId: String): PaykitRailOnchainStatus =
        spending.status(attemptId) { send ->
            val candidate = send.candidateTxid ?: return@status unpreparedStatus(send)
            if (send.route == PaykitRailOnchainSend.Route.SIGNED) return@status signedStatus(send.address, candidate)
            val current = runSuspendCatching { lightningRepo.get().currentOnchainSendAttempt() }.getOrElse {
                return@status PaykitRailOnchainStatus.Pending
            }
            // Read before the payments and after: a reorganization between the two can drop one and add blocks, or take
            // some away. The lower one counts.
            val tipBefore = if (send.released) lightningService.get().status?.currentBestBlock?.height else null
            val payments = lightningRepo.get().listPaymentsOrNull()
            val tipHeight = tipBefore?.let { before ->
                lightningService.get().status?.currentBestBlock?.height?.let { minOf(before, it) }
            }
            val isSpentElsewhere = isSpentElsewhere(send, payments.orEmpty(), tipHeight)
            savingsStatus(send, candidate, current, payments, isSpentElsewhere, tipHeight)
        }

    // Whether a transaction of the wallet that no other can replace any more spent a coin of the canceled savings
    // [send]. Its own tries do too, so they are looked for first.
    private suspend fun isSpentElsewhere(
        send: PaykitRailOnchainSend,
        payments: List<PaymentDetails>,
        tipHeight: UInt?,
    ): Boolean {
        if (send.releasedInputs.isEmpty()) return false
        val service = lightningService.get()
        return payments.mapNotNull { it.kind as? PaymentKind.Onchain }
            .filter { it.isFinal(tipHeight) }
            .any { spend ->
                val inputs = service.getTransactionDetails(spend.txid, service.currentWalletIndex)?.inputs.orEmpty()
                inputs.any { OnchainSendInput(it.txid.lowercase(), it.vout) in send.releasedInputs }
            }
    }

    // The txid is saved before the transaction goes out, so a send without one stopped before that and sent nothing.
    // The wallet's own guard must agree: while it holds a send to the address, or can't be read, the send stays open.
    // That says nothing of an earlier broadcast of a signed transaction, which its `mayBeOut` tells.
    private suspend fun unpreparedStatus(send: PaykitRailOnchainSend): PaykitRailOnchainStatus {
        if (send.route == PaykitRailOnchainSend.Route.SIGNED) return PaykitRailOnchainStatus.NeverSent
        val held = runSuspendCatching { lightningRepo.get().currentOnchainSendAttempt() }.getOrElse {
            return PaykitRailOnchainStatus.Pending
        }
        val mayBeThisOne = held?.blocksNextSend == true && held.address.isSameAddress(send.address)
        return if (mayBeThisOne) PaykitRailOnchainStatus.Pending else PaykitRailOnchainStatus.NeverSent
    }

    override suspend fun receivedLightning(paymentHash: String, msats: ULong): Long? {
        val payments = lightningRepo.get().listPaymentsOrNull()
        val node = payments?.firstOrNull {
            it.direction == PaymentDirection.INBOUND && it.status == PaymentStatus.SUCCEEDED &&
                (it.kind as? PaymentKind.Bolt11)?.hash.equals(paymentHash, ignoreCase = true)
        }
        if (node != null) {
            return node.latestUpdateTimestamp.toLong().times(MS_PER_SECOND).takeIf { (node.amountMsat ?: 0uL) >= msats }
        }
        val sparkPayments = sparkRepo.get().receivedLightning()
        val spark = sparkPayments?.get(paymentHash.lowercase())
        if (spark == null) {
            if (payments == null || sparkPayments == null) throw PaykitRailUnavailable()
            return null
        }
        if (spark.sats < PaykitBitcoin.satsRoundedUp(msats)) return null
        return spark.timestampSeconds.toLong() * MS_PER_SECOND
    }

    override suspend fun hasPaid(address: String): Boolean {
        if (coreService.get().activity.hasSentOnchainTo(address)) return true
        if (sparkRepo.get().hasWithdrawnTo(address) ?: throw PaykitRailUnavailable()) return true
        val service = lightningService.get()
        // Until a restored wallet has synced once, the node lists none of its earlier payments.
        if (service.status?.latestOnchainWalletSyncTimestamp == null) throw PaykitRailUnavailable()
        val payments = lightningRepo.get().listPaymentsOrNull() ?: throw PaykitRailUnavailable()
        val script = PaykitBitcoin.script(address)
        val isListed = payments
            .filter { it.direction == PaymentDirection.OUTBOUND && it.status != PaymentStatus.FAILED }
            .mapNotNull { (it.kind as? PaymentKind.Onchain)?.txid }
            .distinct()
            .any { txid ->
                // One the node no longer holds was replaced or dropped, so it paid nothing.
                service.getTransactionDetails(txid, service.currentWalletIndex)?.outputs.orEmpty()
                    .any { it.scriptpubkey.equals(script, ignoreCase = true) }
            }
        // A request's address is given out for it alone, so the chain knows of any payment these lists lack.
        return isListed || sparkRepo.get().mayLackPayments() && isUsed(address)
    }

    private suspend fun isUsed(address: String): Boolean =
        answeredInTime { coreService.get().onchain.isUsed(address, it, Env.network) } ?: throw PaykitRailUnavailable()

    // A server that takes the question and never answers would outlast Paykit, which then calls a payment nobody sent
    // pending. The core queue can't cancel its work, so the lookup runs on its own and only the wait for it ends.
    private suspend fun <T : Any> answeredInTime(lookup: suspend (electrumUrl: String) -> T): T? {
        val electrumUrl = settingsStore.data.first().electrumServer
        val answer = CoroutineScope(currentCoroutineContext() + SupervisorJob()).async { lookup(electrumUrl) }
        return withTimeoutOrNull(ADDRESS_LOOKUP_TIMEOUT) { answer.await() }
    }

    override suspend fun receivedOnchain(script: String, sats: ULong): PaykitOnchainReceived? {
        val payments = lightningRepo.get().listPaymentsOrNull() ?: throw PaykitRailUnavailable()
        // A send of our own, a self-send to the request's address included, is no payment received.
        val confirmed = payments.filter { it.direction == PaymentDirection.INBOUND }
            .mapNotNull { it.kind as? PaymentKind.Onchain }
            .mapNotNull { kind -> (kind.status as? ConfirmationStatus.Confirmed)?.let { kind.txid to it } }
            .distinctBy { (txid, _) -> txid }
            .groupBy { (_, status) -> status.height }
            .toSortedMap()
        val service = lightningService.get()
        val earlier = mutableListOf<OnchainPart>()
        var hasUnread = false
        for (block in confirmed.values) {
            val parts = block.mapNotNull { (txid, _) ->
                val outputs = service.getTransactionDetails(txid, service.currentWalletIndex)?.outputs
                if (outputs == null) hasUnread = true
                val paid = outputs.orEmpty().filter { it.scriptpubkey.equals(script, ignoreCase = true) }
                    .fold(0uL) { total, output -> total.safe() + output.value.coerceAtLeast(0L).toULong().safe() }
                OnchainPart(txid, paid).takeIf { paid > 0uL }
            }.sortedWith(OnchainPart.smallestFirst)
            if (total(earlier + parts) >= sats) {
                val confirmedAtMs = block.first().second.timestamp.toLong() * MS_PER_SECOND
                return PaykitOnchainReceived(confirmedAtMs, needed(sats, earlier, parts).map { it.txid })
            }
            earlier += parts
        }
        if (hasUnread) throw PaykitRailUnavailable()
        return null
    }

    override fun lookForOnchain(script: String, attemptId: String, isWalletOpen: () -> Boolean) {
        if (!lookedFor.add(attemptId)) return
        scope.launch {
            if (!seesUnconfirmed(script) && isWalletOpen()) lightningRepo.get().sync()
        }
    }

    /** Whether the wallet sees a payment to [script] that only waits for its block, which no look brings sooner. */
    private suspend fun seesUnconfirmed(script: String): Boolean {
        val service = lightningService.get()
        return lightningRepo.get().listPaymentsOrNull().orEmpty()
            .filter { it.direction == PaymentDirection.INBOUND }
            .mapNotNull { it.kind as? PaymentKind.Onchain }
            .filter { it.status is ConfirmationStatus.Unconfirmed }
            .any { kind ->
                service.getTransactionDetails(kind.txid, service.currentWalletIndex)?.outputs.orEmpty()
                    .any { it.scriptpubkey.equals(script, ignoreCase = true) }
            }
    }

    /** What one transaction paid to a request's address. */
    private data class OnchainPart(val txid: String, val sats: ULong) {
        companion object {
            val smallestFirst = compareBy<OnchainPart>({ it.sats }, { it.txid })
            val largestFirst = compareByDescending<OnchainPart> { it.sats }.thenBy { it.txid }
        }
    }

    private fun total(parts: List<OnchainPart>): ULong =
        parts.fold(0uL) { total, part -> total.safe() + part.sats.safe() }

    /**
     * The payments that covered [sats], the same ones each time and none it doesn't need. Of [last], the block that
     * reached it, that is the smallest one that covers what the [earlier] blocks left open, else its largest ones.
     */
    private fun needed(sats: ULong, earlier: List<OnchainPart>, last: List<OnchainPart>): List<OnchainPart> {
        val missing = sats.safe() - total(earlier).safe()
        val reached = last.firstOrNull { it.sats >= missing }?.let { listOf(it) }
            ?: last.sortedWith(OnchainPart.largestFirst).let { parts ->
                parts.filterIndexed { index, _ -> total(parts.take(index)) < missing }
            }
        var surplus = total(earlier + reached).safe() - sats.safe()
        val unneeded = earlier.sortedWith(OnchainPart.smallestFirst).filter { part ->
            (part.sats <= surplus).also { if (it) surplus -= part.sats }
        }
        return earlier - unneeded.toSet() + reached
    }

    override fun invoiceMsats(bolt11: String): ULong? =
        runCatching { Bolt11Invoice.fromStr(bolt11).amountMilliSatoshis() }.getOrNull()
}

/** The send may have gone out; its outcome comes from a later look-up. */
class PaykitRailInDoubt : AppError("Paykit send may have gone out")

/** A rail could not read its payments, so the look-up can't tell. */
class PaykitRailUnavailable : AppError("Paykit rail can't read its payments")
