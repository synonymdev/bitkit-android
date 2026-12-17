package to.bitkit.services.paykit

import com.synonym.bitkitcore.LnurlPayData
import com.synonym.bitkitcore.Scanner
import dagger.Lazy
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import org.lightningdevkit.ldknode.Bolt11Invoice
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.PaymentDetails
import org.lightningdevkit.ldknode.PaymentDirection
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.PaymentStatus
import to.bitkit.data.CacheStore
import to.bitkit.data.PaykitSwapHold
import to.bitkit.data.paykit.PaykitWalletStore
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.TransactionSpeed
import to.bitkit.repositories.LightningRepo
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendBlockedError
import to.bitkit.repositories.OnchainSendOutcome
import to.bitkit.repositories.OnchainSendPendingError
import to.bitkit.repositories.PrivatePaykitAddressReservationRepo
import to.bitkit.repositories.PubkySwapsRouteRepo
import to.bitkit.repositories.SparkLightningSend
import to.bitkit.repositories.SparkRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.services.CoreService
import to.bitkit.services.LightningService
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import breez_sdk_spark.PaymentStatus as SparkPaymentStatus

/**
 * The wallet's real rails under the Paykit payment method: Lightning through [LightningRepo] (channels, else Spark),
 * LNURL-pay through bitkit-core, on-chain from savings, or from spending as a Spark withdrawal, else a Pubky Swaps
 * route.
 */
@Singleton
class PaykitLivePaymentRails @Inject constructor(
    private val lightningRepo: Lazy<LightningRepo>,
    private val lightningService: Lazy<LightningService>,
    private val sparkRepo: Lazy<SparkRepo>,
    private val walletRepo: Lazy<WalletRepo>,
    private val coreService: Lazy<CoreService>,
    private val addressReservations: Lazy<PrivatePaykitAddressReservationRepo>,
    private val swaps: Lazy<PubkySwapsRouteRepo>,
    private val store: PaykitWalletStore,
    private val stage: PaykitPaymentPlanStage,
    private val cacheStore: CacheStore,
) : PaykitPaymentRails, PaykitHoldPayer {
    companion object {
        private const val TAG = "PaykitRails"
        private const val MSATS_PER_SAT = 1000uL
        private const val MS_PER_SECOND = 1000L
        private const val ONCHAIN_SENDS_FILE = "paykit-onchain-sends.json"

        /**
         * Whether a refused send went nowhere: neither rail knows it, or, for an invoice paid only this once such as a
         * swap's hold, its one try failed. A user's own invoice may be tried again under the same hash, so a failure
         * there can be an older try's.
         */
        fun isUnsent(known: PaykitRailPayment?, isFreshInvoice: Boolean): Boolean =
            known == null || isFreshInvoice && known.status == PaykitRailPayment.Status.FAILED

        /** Whether an LNURL-pay endpoint takes exactly [amountMsats], checked in millisats so no rounding widens it. */
        fun lnurlAccepts(data: LnurlPayData, amountMsats: ULong): Boolean =
            amountMsats > 0uL && amountMsats >= data.minSendable && amountMsats <= data.maxSendable

        /**
         * Where a savings send in doubt stands. While the wallet's on-chain send journal holds it, its evidence
         * decides; once a later send replaced it or it was released, only a confirmed [candidateTxid] proves it paid,
         * and a candidate the wallet no longer knows was released unpaid.
         */
        fun savingsStatus(
            candidateTxid: String,
            current: OnchainSendAttempt?,
            payments: List<PaymentDetails>?,
        ): PaykitRailOnchainStatus {
            val heldTxids = current?.let { listOfNotNull(it.txid) + it.candidateTxids }.orEmpty()
            val isHeld = heldTxids.any { it.equals(candidateTxid, ignoreCase = true) }
            if (current != null && isHeld) {
                val txid = current.txid?.takeIf { current.hasPositiveEvidence }
                return txid?.let { PaykitRailOnchainStatus.Sent(it) } ?: PaykitRailOnchainStatus.Pending
            }
            payments ?: return PaykitRailOnchainStatus.Pending
            val kind = payments.firstNotNullOfOrNull { payment ->
                (payment.kind as? PaymentKind.Onchain)?.takeIf { it.txid.equals(candidateTxid, ignoreCase = true) }
            }
            return when (kind?.status) {
                is ConfirmationStatus.Confirmed -> PaykitRailOnchainStatus.Sent(candidateTxid)
                is ConfirmationStatus.Unconfirmed -> PaykitRailOnchainStatus.Pending
                null -> PaykitRailOnchainStatus.Failed
            }
        }

        /** The txid of the wallet's on-chain send of [send], when the wallet still holds it. */
        fun savingsCandidate(send: PaykitRailOnchainSend, current: OnchainSendAttempt?): String? =
            current?.takeIf { isSavingsSend(send, it) }?.txid

        /** Whether [current] is the wallet's own record of the savings [send]. */
        fun isSavingsSend(send: PaykitRailOnchainSend, current: OnchainSendAttempt?): Boolean =
            current != null && current.address == send.address && current.amountSats == send.sats && !current.isTransfer

        /**
         * One outcome from both rails, since an invoice retried on the other rail is listed by each: a settled payment
         * is settled whichever rail paid it, and a failure counts only while neither rail has it pending or can't
         * tell.
         */
        fun combined(node: PaykitRailPayment?, spark: PaykitRailPayment?): PaykitRailPayment? {
            val both = listOfNotNull(node, spark)
            return both.firstOrNull { it.status == PaykitRailPayment.Status.SUCCEEDED }
                ?: both.firstOrNull { it.status == PaykitRailPayment.Status.PENDING }
                ?: both.firstOrNull()
        }
    }

    private val spending by lazy {
        PaykitSpendingOnchain(
            sparkRepo = sparkRepo.get(),
            swaps = swaps.get(),
            holds = this,
            sends = PaykitRailOnchainSends(
                PaykitJsonFile(
                    store.file(ONCHAIN_SENDS_FILE),
                    MapSerializer(String.serializer(), PaykitRailOnchainSend.serializer()),
                ) { emptyMap() },
            ),
        )
    }

    /** The Lightning payment hash a swap-routed on-chain attempt shows as in the activity, null for others. */
    fun swapHoldHash(attemptId: String): String? = spending.holdHash(attemptId)

    /** The fee paying [sats] on-chain from spending costs now, shown for review and then the payment's cap. */
    suspend fun spendingOnchainFeeSats(sats: ULong): ULong? {
        val address = walletRepo.get().getOnchainAddress()
        if (sats == 0uL || address.isBlank()) return null
        return spending.quoteFee(address, sats)
    }

    override fun spendableSats(): PaykitSpendable = walletRepo.get().balanceState.value.let {
        PaykitSpendable(lightning = it.maxSendLightningSats, onchain = it.maxSendOnchainSats)
    }

    override fun stagedPlan(): PaykitPaymentPlan? = stage.plans.current

    override fun paymentHash(bolt11: String): String? =
        runCatching { Bolt11Invoice.fromStr(bolt11).paymentHash().lowercase() }.getOrNull()

    override suspend fun invoice(lnurl: String, amountMsats: ULong): String {
        val data = (coreService.get().decode(lnurl) as? Scanner.LnurlPay)?.data
            ?: throw PaykitRailNotSent("not an LNURL-pay endpoint")
        if (!lnurlAccepts(data, amountMsats)) {
            throw PaykitRailNotSent("amount outside the LNURL limits")
        }
        val invoice = lightningRepo.get().fetchLnurlInvoice(data, amountMsats).getOrThrow()
        val invoiceMsats = invoiceMsats(invoice.bolt11)
        if (invoiceMsats != amountMsats) throw PaykitRailNotSent("LNURL invoice amount differs")
        return invoice.bolt11
    }

    override suspend fun payLightning(bolt11: String, amountMsats: ULong) {
        val invoiceMsats = invoiceMsats(bolt11)
        val sats = when {
            invoiceMsats != null && invoiceMsats != amountMsats -> throw PaykitRailNotSent("invoice amount differs")
            invoiceMsats != null -> null
            amountMsats % MSATS_PER_SAT != 0uL -> throw PaykitRailNotSent("fraction of a sat")
            else -> amountMsats / MSATS_PER_SAT
        }
        submit(bolt11, sats, reason = "lightning send refused")
    }

    override fun lightningSpendableSats(): ULong = spendableSats().lightning

    override suspend fun labelHold(paymentHash: String, hold: PaykitSwapHold) =
        cacheStore.addPaykitSwapHold(paymentHash, hold)

    override suspend fun payHold(bolt11: String) =
        submit(bolt11, sats = null, reason = "swap hold invoice refused", isFreshInvoice = true)

    private suspend fun submit(bolt11: String, sats: ULong?, reason: String, isFreshInvoice: Boolean = false) {
        val hash = paymentHash(bolt11) ?: throw PaykitRailNotSent("invalid invoice")
        lightningRepo.get().payInvoice(bolt11, sats).onFailure { error ->
            // Only a send neither rail knows of, both having listed their payments, is one that went nowhere.
            val known = runSuspendCatching { lightningPayment(hash) }.getOrElse { throw error }
            if (isUnsent(known, isFreshInvoice) && lightningRepo.get().canListSparkPayments()) {
                Logger.warn("Refused Paykit Lightning send before submission", error, context = TAG)
                throw PaykitRailNotSent(reason)
            }
            throw error
        }
    }

    override suspend fun lightningPayment(paymentHash: String): PaykitRailPayment? {
        val repo = lightningRepo.get()
        // A node that can't list its payments may hold this one, so it can't tell yet.
        val payments = repo.listPaymentsOrNull()
        val node = if (payments == null) {
            PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        } else {
            payments.lastOrNull {
                it.direction == PaymentDirection.OUTBOUND &&
                    (it.kind as? PaymentKind.Bolt11)?.hash.equals(paymentHash, ignoreCase = true)
            }?.let {
                PaykitRailPayment(
                    status = when (it.status) {
                        PaymentStatus.PENDING -> PaykitRailPayment.Status.PENDING
                        PaymentStatus.SUCCEEDED -> PaykitRailPayment.Status.SUCCEEDED
                        PaymentStatus.FAILED -> PaykitRailPayment.Status.FAILED
                    },
                    preimage = (it.kind as PaymentKind.Bolt11).preimage,
                    timestampMs = it.latestUpdateTimestamp.toLong() * MS_PER_SECOND,
                )
            }
        }
        val spark = when (val send = repo.sparkLightningSend(paymentHash)) {
            is SparkLightningSend.Found -> PaykitRailPayment(
                status = when (send.status) {
                    SparkPaymentStatus.COMPLETED -> PaykitRailPayment.Status.SUCCEEDED
                    SparkPaymentStatus.FAILED -> PaykitRailPayment.Status.FAILED
                    SparkPaymentStatus.PENDING -> PaykitRailPayment.Status.PENDING
                },
                preimage = send.preimage,
                timestampMs = send.timestampSeconds?.let { it.toLong() * MS_PER_SECOND },
            )

            SparkLightningSend.NotFound -> null
            SparkLightningSend.Unavailable -> PaykitRailPayment(PaykitRailPayment.Status.PENDING, null, null)
        }
        return combined(node, spark)
    }

    override suspend fun sendOnchain(
        address: String,
        sats: ULong,
        satsPerVbyte: UInt,
        viaSpending: Boolean,
        maxFeeSats: ULong?,
        attemptId: String,
        note: String,
        onTxid: suspend (String) -> Unit,
    ): String {
        if (viaSpending) return spending.send(address, sats, maxFeeSats, attemptId, note, onTxid)
        // Saved before it goes out, so a restart during the send still finds it.
        spending.beginSavingsSend(attemptId, address, sats)
        var broadcast: String? = null
        val outcome = lightningRepo.get().sendOnChain(
            address = address,
            sats = sats,
            speed = TransactionSpeed.Custom(satsPerVbyte),
            onBroadcast = { txid ->
                broadcast = txid
                spending.noteSavingsBroadcast(attemptId, txid)
                onTxid(txid)
            },
        ).getOrElse {
            // The send may have been dispatched: its candidate is kept, so a later look-up tells whether it paid.
            if (it is OnchainSendPendingError && broadcast == null) {
                spending.saveSavingsInDoubt(attemptId, address, sats, it.txid)
                throw PaykitRailInDoubt()
            }
            if (it is OnchainSendBlockedError || broadcast == null) {
                spending.noteSavingsUnsent(attemptId)
                Logger.warn("Refused Paykit on-chain send before broadcast", it, context = TAG)
                throw PaykitRailNotSent("on-chain send not sent")
            }
            throw it
        }
        return when (outcome) {
            is OnchainSendOutcome.Accepted -> outcome.txid
            is OnchainSendOutcome.Rejected, is OnchainSendOutcome.Unknown -> {
                spending.saveSavingsInDoubt(attemptId, address, sats, outcome.txid)
                throw PaykitRailInDoubt()
            }
        }
    }

    override suspend fun isOnchainSent(txid: String): Boolean =
        spending.isSent(txid) || lightningService.get().walletKnowsTransaction(txid)

    override suspend fun onchainSend(attemptId: String): PaykitRailOnchainStatus =
        spending.status(attemptId) { send ->
            val current = runSuspendCatching { lightningRepo.get().currentOnchainSendAttempt() }.getOrElse {
                return@status PaykitRailOnchainStatus.Pending
            }
            // A restart during the send leaves no candidate: the wallet's own record of the same send has it.
            val candidate = send.candidateTxid ?: savingsCandidate(send, current)
            if (candidate == null && isSavingsSend(send, current)) return@status PaykitRailOnchainStatus.Pending
            val payments = lightningRepo.get().listPaymentsOrNull()
            // The wallet holds one send at a time, so a later send or a restart can take this one's record. Only the
            // wallet's own transactions can then show it went out; none proves it never did, so it stays pending.
            val sent = candidate ?: walletSendOf(send, payments) ?: return@status PaykitRailOnchainStatus.Pending
            savingsStatus(sent, current, payments)
        }

    private suspend fun walletSendOf(send: PaykitRailOnchainSend, payments: List<PaymentDetails>?): String? {
        val service = lightningService.get()
        return payments.orEmpty()
            .filter { it.direction == PaymentDirection.OUTBOUND }
            .filter { it.latestUpdateTimestamp.toLong() >= send.startedAtMs / MS_PER_SECOND }
            .mapNotNull { (it.kind as? PaymentKind.Onchain)?.txid }
            .filterNot { spending.isSent(it) }
            .firstOrNull { txid ->
                val details = runSuspendCatching { service.getTransactionDetails(txid, service.currentWalletIndex) }
                    .getOrNull() ?: return@firstOrNull false
                details.outputs.any {
                    it.scriptpubkeyAddress.equals(send.address, ignoreCase = true) &&
                        it.value.coerceAtLeast(0L).toULong() == send.sats
                }
            }
    }

    override suspend fun receivedLightning(paymentHash: String, msats: ULong): Long? {
        val node = lightningRepo.get().listPaymentsOrNull()?.firstOrNull {
            it.direction == PaymentDirection.INBOUND && it.status == PaymentStatus.SUCCEEDED &&
                (it.kind as? PaymentKind.Bolt11)?.hash.equals(paymentHash, ignoreCase = true)
        }
        if (node != null) {
            return node.latestUpdateTimestamp.toLong().times(MS_PER_SECOND).takeIf { (node.amountMsat ?: 0uL) >= msats }
        }
        val spark = sparkRepo.get().receivedLightning()[paymentHash.lowercase()] ?: return null
        if (spark.sats < PaykitBitcoin.satsRoundedUp(msats)) return null
        return spark.timestampSeconds.toLong() * MS_PER_SECOND
    }

    override suspend fun receivedOnchain(txid: String, address: String?, sats: ULong): Long? {
        val payments = lightningRepo.get().listPaymentsOrNull() ?: throw PaykitRailUnavailable()
        // A send of our own, a self-send to an endpoint address included, is no payment received.
        val payment = payments.firstOrNull {
            it.direction == PaymentDirection.INBOUND &&
                (it.kind as? PaymentKind.Onchain)?.txid.equals(txid, ignoreCase = true)
        } ?: return null
        val kind = payment.kind as? PaymentKind.Onchain ?: return null
        val confirmedAt = (kind.status as? ConfirmationStatus.Confirmed)?.timestamp ?: return null
        val service = lightningService.get()
        val details = service.getTransactionDetails(kind.txid, service.currentWalletIndex) ?: return null
        // With no address named, only outputs to an address handed out as an endpoint count: a channel close or
        // sweep, or a Spark withdrawal, pays this wallet its own funds to other addresses, and a peer knows its txid.
        // A failed lookup throws, so the proof stays unproven until a later check.
        val paidTo = address?.let { setOf(it.lowercase()) } ?: addressReservations.get().endpointAddresses()
        val paid = details.outputs
            .filter { it.scriptpubkeyAddress?.lowercase() in paidTo }
            .fold(0uL) { total, output -> total + output.value.coerceAtLeast(0L).toULong() }
        return if (paid >= sats) confirmedAt.toLong() * MS_PER_SECOND else null
    }

    private fun invoiceMsats(bolt11: String): ULong? =
        runCatching { Bolt11Invoice.fromStr(bolt11).amountMilliSatoshis() }.getOrNull()
}

/** The send may have gone out; its outcome comes from a later look-up. */
class PaykitRailInDoubt : AppError("Paykit send may have gone out")

/** A rail could not list its payments, so the look-up can't tell. */
class PaykitRailUnavailable : AppError("Paykit rail can't list its payments")
