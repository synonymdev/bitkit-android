package to.bitkit.ui.screens.paymentrequests

import androidx.annotation.StringRes
import androidx.compose.runtime.Stable
import androidx.compose.ui.graphics.Color
import com.synonym.paykit.Amount
import to.bitkit.R
import to.bitkit.ext.toHex
import to.bitkit.models.PaykitAmount
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.PaykitIncomingRequest
import to.bitkit.services.paykit.PaykitMethodAttempt
import to.bitkit.services.paykit.PaykitSentRequest
import to.bitkit.ui.theme.Colors
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

/** A request this identity received or sent, as its card and its details show it, or a payment of Bitkit 3.2. */
@Stable
data class PaymentRequestItem(
    val key: String,
    /** Names the request in test tags. */
    val tagId: String,
    val counterparty: String,
    val isIncoming: Boolean,
    val amount: PaykitAmount?,
    val note: String,
    /** When it was requested, null while Paykit doesn't say it for a request this identity received. */
    val createdAtMs: Long?,
    @StringRes val statusRes: Int,
    /** Whether it still waits on someone: the user to pay a received one, the payer to answer a sent one. */
    val isActive: Boolean,
    /** Whether a payment of it was made and, for a sent one, credited, so its amount moved. */
    val isPaid: Boolean = false,
    /** Whether its payer reported a payment that isn't credited: still to be confirmed, too small or too late. */
    val isUnconfirmed: Boolean = false,
    /** The status shown with the amount, in place of its value in the other currency. */
    @StringRes val amountStatusRes: Int? = null,
    /** The USDT units that arrived for it, shown after that status. */
    val receivedUsdtUnits: ULong? = null,
    val paidWith: PaykitMethodAttempt.Rail? = null,
    /** Whether an Allowance paid it without asking. */
    val isAutoPaid: Boolean = false,
    /** Whether it is a Billing Period of a subscription, whose name [note] is. */
    val isSubscription: Boolean = false,
    /** The received request behind it, for the user to pay or dismiss; null when neither is offered. */
    val payable: PaykitIncomingRequest? = null,
    /** A dismissal is under way. */
    val isBusy: Boolean = false,
    /** From a shop, which is paid rather than a contact. */
    val isMerchantRequest: Boolean = false,
    /** Why the other side ended it, in its own words. */
    val stopReason: String? = null,
    /** An Allowance is paying it now, so there is nothing to decide and only its details show it. */
    val isUnlisted: Boolean = false,
    /** A payment of Bitkit 3.2, which can only be looked at: tags chosen for it would go nowhere. */
    val isReadOnly: Boolean = false,
) {
    companion object {
        fun from(id: String, payment: LegacyPaykitPayment): PaymentRequestItem {
            val isPending = payment.kind == LegacyPaykitPayment.Kind.PENDING
            val pendingRes = R.string.wallet__payment_request_pending
            return PaymentRequestItem(
                key = id,
                tagId = id,
                counterparty = payment.contact,
                isIncoming = payment.kind != LegacyPaykitPayment.Kind.RECEIVED,
                amount = Amount(payment.asset, payment.value).toPaykitAmount(),
                note = payment.note,
                createdAtMs = payment.at,
                statusRes = if (isPending) pendingRes else R.string.wallet__payment_request_status_paid,
                isActive = false,
                isPaid = !isPending,
                isUnconfirmed = isPending,
                amountStatusRes = pendingRes.takeIf { isPending },
                isAutoPaid = payment.isAutoPaid,
                isReadOnly = true,
            )
        }

        fun from(
            request: PaykitIncomingRequest,
            needsCheck: Boolean = false,
            isBusy: Boolean = false,
        ): PaymentRequestItem {
            val mayBePaid = needsCheck && request.status != PaykitIncomingRequest.Status.PAID
            // A payment that may already have gone out is never offered again.
            val isPayable = request.isPayable && !mayBePaid
            return PaymentRequestItem(
                key = request.key,
                tagId = listOfNotNull(
                    request.id.requestHash.toHex(),
                    request.period?.takeIf { request.isDuePeriod }?.startsAt,
                ).joinToString("-"),
                counterparty = request.payee,
                isIncoming = true,
                amount = request.amount.toPaykitAmount(),
                note = request.note,
                createdAtMs = request.createdAtMs,
                statusRes = if (mayBePaid) {
                    R.string.wallet__payment_request_needs_check
                } else {
                    PaymentRequestDisplay.statusRes(request.status)
                },
                isActive = request.isOpen && !mayBePaid,
                isPaid = request.status == PaykitIncomingRequest.Status.PAID,
                paidWith = request.paidWith,
                isAutoPaid = request.isAutoPaid,
                isSubscription = request.isDuePeriod,
                payable = request.takeIf { isPayable },
                isBusy = isBusy,
                isMerchantRequest = request.isMerchantRequest,
                stopReason = request.stopReason,
                isUnlisted = request.awaitsAutomaticPayment && !request.isOpen && !mayBePaid,
            )
        }

        fun from(request: PaykitSentRequest, nowMs: Long): PaymentRequestItem {
            val isActive = PaymentRequestDisplay.isActive(request, nowMs)
            val isUnconfirmed = request.status == PaykitSentRequest.Status.PROOF_RECEIVED
            val usdtResult = request.usdtResult
            return PaymentRequestItem(
                key = request.id,
                tagId = request.id,
                counterparty = request.payer,
                isIncoming = false,
                amount = request.amount,
                note = request.note,
                createdAtMs = request.createdAtMs,
                statusRes = PaymentRequestDisplay.statusRes(request, nowMs),
                isActive = isActive,
                isPaid = request.status == PaykitSentRequest.Status.PAID,
                isUnconfirmed = isUnconfirmed,
                amountStatusRes = usdtResult?.let(::usdtStatusRes)
                    ?: R.string.wallet__payment_request_pending.takeIf { isActive || isUnconfirmed },
                receivedUsdtUnits = request.usdtReceived?.units?.takeIf { usdtResult != null },
                paidWith = PaykitMethodAttempt.Rail.USDT.takeIf { usdtResult != null } ?: request.paidWith,
                stopReason = request.stopReason,
            )
        }

        @StringRes
        private fun usdtStatusRes(result: PaykitSentRequest.UsdtResult): Int = when (result) {
            PaykitSentRequest.UsdtResult.BEFORE_REQUEST -> R.string.wallet__payment_request_before_request
            PaykitSentRequest.UsdtResult.UNDERPAID -> R.string.wallet__payment_request_underpaid
            PaykitSentRequest.UsdtResult.AFTER_EXPIRY -> R.string.wallet__payment_request_after_expiry
            PaykitSentRequest.UsdtResult.VERIFIED -> R.string.wallet__payment_request_payment_verified
        }
    }

    /** The sign of the money that moved; a request nothing paid has none. */
    val amountPrefix: String
        get() = when {
            !isPaid -> ""
            isIncoming -> "-"
            else -> "+"
        }

    /** Whether it says that a payment of it may already have been made. */
    val needsCheck: Boolean get() = statusRes == R.string.wallet__payment_request_needs_check
}

/** The color of an icon and of the circle behind it. */
internal data class RailColors(val icon: Color, val background: Color)

/**
 * The colors of a payment by the way its money went. Where this wallet can't tell that way, it is purple once paid, so
 * that it doesn't read as on-chain, and stays orange until then.
 */
internal fun PaykitMethodAttempt.Rail?.colors(isPaid: Boolean = true): RailColors = when (this) {
    PaykitMethodAttempt.Rail.USDT -> RailColors(Colors.Usdt, Colors.Usdt16)
    PaykitMethodAttempt.Rail.LIGHTNING -> RailColors(Colors.Purple, Colors.Purple16)
    PaykitMethodAttempt.Rail.ONCHAIN -> RailColors(Colors.Brand, Colors.Brand16)
    null -> if (isPaid) RailColors(Colors.Purple, Colors.Purple16) else RailColors(Colors.Brand, Colors.Brand16)
}

/** The requests as the list shows them, newest first: the ones that wait on someone, then the others by period. */
internal data class PaymentRequestSections(
    val active: List<PaymentRequestItem>,
    val history: List<Pair<PaymentRequestPeriod, List<PaymentRequestItem>>>,
) {
    companion object {
        fun from(items: List<PaymentRequestItem>, nowMs: Long): PaymentRequestSections {
            val (active, past) = items
                .sortedWith { first, second -> compareValues(second.createdAtMs, first.createdAtMs) }
                .partition { it.isActive }
            val byPeriod = past.groupBy { PaymentRequestPeriod.of(it.createdAtMs, nowMs) }
            return PaymentRequestSections(
                active = active,
                history = PaymentRequestPeriod.entries.mapNotNull { period -> byPeriod[period]?.let { period to it } },
            )
        }
    }
}

internal enum class PaymentRequestPeriod(@StringRes val titleRes: Int) {
    Today(R.string.wallet__payment_requests_today),
    ThisWeek(R.string.wallet__payment_requests_this_week),
    ThisMonth(R.string.wallet__payment_requests_this_month),
    ThisYear(R.string.wallet__payment_requests_this_year),
    Earlier(R.string.wallet__payment_requests_earlier),
    ;

    companion object {
        fun of(
            createdAtMs: Long?,
            nowMs: Long,
            zone: ZoneId = ZoneId.systemDefault(),
            locale: Locale = Locale.getDefault(),
        ): PaymentRequestPeriod {
            fun date(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
            val date = createdAtMs?.let(::date) ?: return Earlier
            val today = date(nowMs)
            val startOfWeek = today.with(TemporalAdjusters.previousOrSame(WeekFields.of(locale).firstDayOfWeek))
            return when {
                date == today -> Today
                !date.isBefore(startOfWeek) -> ThisWeek
                date.year == today.year && date.month == today.month -> ThisMonth
                date.year == today.year -> ThisYear
                else -> Earlier
            }
        }
    }
}
