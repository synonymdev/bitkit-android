package to.bitkit.services.paykit

import com.synonym.bitkitcore.LegacyPaykitPaymentAttempt
import com.synonym.bitkitcore.LegacyPaykitPaymentOutcome
import com.synonym.bitkitcore.LegacyPaykitReceipt

/** A payment as bitkit-core reads it from the state of Bitkit 3.2; [period] is a subscription's start and end. */
internal fun legacyAttempt(
    id: String,
    counterparty: String,
    request: String = "request-$id",
    period: Pair<String, String>? = null,
    amount: String = "12.34",
    asset: String = "usd",
    at: String = "2026-06-22T13:00:00Z",
    outcome: LegacyPaykitPaymentOutcome = LegacyPaykitPaymentOutcome.SUCCEEDED,
    isAutomatic: Boolean = false,
    note: String? = null,
) = LegacyPaykitPaymentAttempt(
    counterparty = counterparty.removePrefix("pubky"),
    paymentRequestId = request,
    periodStartsAt = period?.first,
    periodEndsAt = period?.second,
    attemptId = id,
    amount = amount,
    asset = asset,
    admittedAt = at,
    outcome = outcome,
    isAutomatic = isAutomatic,
    note = note,
)

internal fun legacyReceipt(
    id: String,
    counterparty: String,
    request: String? = "request-$id",
    period: Pair<String, String>? = null,
    amount: String? = "12.34",
    asset: String? = "usd",
    at: String = "2026-06-22T13:00:00Z",
    preparedLocally: Boolean = false,
    note: String? = null,
) = LegacyPaykitReceipt(
    counterparty = counterparty.removePrefix("pubky"),
    appId = "bitkit",
    receiptId = id,
    paymentReference = "reference-$id",
    paymentRequestId = request,
    periodStartsAt = period?.first,
    periodEndsAt = period?.second,
    paymentEndpointIdentifier = "btc-lightning-bolt11",
    amount = amount,
    asset = asset,
    preparedLocally = preparedLocally,
    recordedAt = at,
    note = note,
)
