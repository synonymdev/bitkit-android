package to.bitkit.services.paykit

import com.synonym.paykit.Amount
import com.synonym.paykit.BillingPeriod
import com.synonym.paykit.PayeeRequest
import com.synonym.paykit.Recurrence
import com.synonym.paykit.RecurrenceUnit
import com.synonym.paykit.RequestConversion
import com.synonym.paykit.RequestId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import to.bitkit.env.Env
import to.bitkit.ext.toHex
import to.bitkit.models.MethodId
import to.bitkit.models.PaykitAmount
import to.bitkit.models.PaykitAsset
import to.bitkit.models.PaykitBillingPeriod
import to.bitkit.models.PubkyPublicKeyFormat
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Instant

enum class PaykitSubscriptionRole { Payer, Payee }

/**
 * How the payee presents a subscription beside its note, which is its name. It travels as the request's metadata,
 * which is any text a sender likes.
 */
data class PaykitSubscriptionMetadata(
    val description: String? = null,
    val benefits: List<String> = emptyList(),
    val iconUri: String? = null,
) {
    companion object {
        const val MAX_NAME_LENGTH = 256
        const val MAX_DESCRIPTION_LENGTH = 1024
        private const val MAX_BENEFITS = 8
        private const val MAX_BENEFIT_LENGTH = 160
        private const val MAX_ICON_URI_LENGTH = 512
        private const val VERSION = "1"

        /** What Bitkit can show of [json], everything it can't read left out. */
        fun parse(json: String?): PaykitSubscriptionMetadata {
            val metadata = json?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() } as? JsonObject
            val subscription = metadata?.get("subscription") as? JsonObject
            if ((subscription?.get("version") as? JsonPrimitive)?.contentOrNull != VERSION) {
                return PaykitSubscriptionMetadata()
            }
            return PaykitSubscriptionMetadata(
                description = subscription["description"].clean(MAX_DESCRIPTION_LENGTH),
                benefits = (subscription["benefits"] as? JsonArray).orEmpty().take(MAX_BENEFITS)
                    .mapNotNull { it.clean(MAX_BENEFIT_LENGTH) },
                iconUri = subscription["icon_uri"].clean(MAX_ICON_URI_LENGTH)?.takeIf { it.startsWith("pubky://") },
            )
        }

        private fun JsonElement?.clean(limit: Int): String? =
            (this as? JsonPrimitive)?.contentOrNull?.trim()?.take(limit)?.takeIf(String::isNotEmpty)
    }

    fun toJson(note: String): String = buildJsonObject {
        put("note", note)
        putJsonObject("subscription") {
            put("version", VERSION.toInt())
            put("description", description.orEmpty())
            putJsonArray("benefits") { benefits.forEach { add(JsonPrimitive(it)) } }
            iconUri?.let { put("icon_uri", it) }
        }
    }.toString()
}

/** A subscription as the user fills it in, before it is proposed. */
data class PaykitSubscriptionDraft(
    val amount: PaykitAmount,
    val name: String,
    val description: String,
    val frequency: SubscriptionFrequency,
    val expiresIn: Duration,
    val acceptedEndpointIdentifiers: List<String>,
    /** Where the icon was uploaded. */
    val iconUri: String? = null,
)

/** A subscription as the screens show it, from either side: one a contact proposed, or one this identity created. */
data class PaykitSubscription(
    /** The received request's key, or the sent request's ID. */
    val id: String,
    val counterparty: String,
    val amount: PaykitAmount,
    val note: String?,
    val proposalExpiresAt: Instant?,
    val recurrence: Recurrence,
    val metadata: PaykitSubscriptionMetadata = PaykitSubscriptionMetadata(),
    val role: PaykitSubscriptionRole = PaykitSubscriptionRole.Payer,
    val state: State,
    /** Whether a proposal this identity created reached the payer's inbox. */
    val isDelivered: Boolean = true,
    /** Whether a proposal this identity created failed without a Paykit record, even if it has a request hash. */
    val wasNeverSent: Boolean = false,
    /** Whether a proposal this identity created was never sent, or its delivery failed. */
    val hasFailed: Boolean = false,
    /** Whether Paykit has a proposal this identity created, see [PaykitSentRequest.isWithPaykit]. */
    val isWithPaykit: Boolean = true,
    /** Whether the user subscribed to it at some time. */
    val wasAccepted: Boolean = true,
    /** Whether the user's cancel isn't recorded yet, see [PaykitIncomingRequest.isCancelUnrecorded]. */
    val isCancelUnrecorded: Boolean = false,
    /** Whether it takes an answer now: not while another phone goes on with the wallet, nor while it is unread. */
    val isAnswerable: Boolean = true,
    /** Whether Paykit pays nothing of it for now, though it still runs: its record needs a check first. */
    val isUnavailable: Boolean = false,
    /** Whether Bitkit can pay its amount. */
    val isAmountSupported: Boolean = true,
    /** The payee may have canceled it after the backup this wallet was restored from. */
    val isHeldAfterRestore: Boolean = false,
    /** Its record wasn't read since its proposal expired, so one still to come may say that it was accepted. */
    val mayBeBehind: Boolean = false,
    /** The ways to pay the payee chose; empty when it takes any. */
    val acceptedEndpointIdentifiers: List<String> = emptyList(),
    val paidPeriods: List<PaykitBillingPeriod>,
    /** What the payer says is paid; [paidPeriods] are those this wallet confirmed, for one this identity created. */
    val submittedPeriods: List<PaykitBillingPeriod> = paidPeriods,
    /** How this wallet paid each period, where it knows. */
    val paidWith: Map<PaykitBillingPeriod, PaykitMethodAttempt.Rail> = emptyMap(),
) {
    enum class State { PROPOSED, ACTIVE, CANCELED, ENDED, REJECTED, PROPOSAL_EXPIRED }

    companion object {
        private val UNSUPPORTED_UNITS = setOf(RecurrenceUnit.MINUTE, RecurrenceUnit.HOUR)
        private val EXPIRED = setOf(State.CANCELED, State.ENDED, State.REJECTED, State.PROPOSAL_EXPIRED)
    }

    val isPayer: Boolean get() = role == PaykitSubscriptionRole.Payer

    val isCreatedByUser: Boolean get() = role == PaykitSubscriptionRole.Payee

    val startsAt: Instant get() = recurrence.startsAt.toInstant()

    val endsAt: Instant? get() = recurrence.endsAt?.toInstant()

    /** Whether the payee takes only USDT for it. */
    val takesOnlyUsdt: Boolean get() = acceptedEndpointIdentifiers == listOf(MethodId.UsdtArbitrum.rawValue)

    /**
     * The way a period of it went, for its colors: as this wallet noted it, else for a paid one this identity
     * receives the one way its terms accept. Null where neither tells.
     */
    fun railOf(period: PaykitBillingPeriod): PaykitMethodAttempt.Rail? = paidWith[period]
        ?: acceptedEndpointIdentifiers.takeIf { isCreatedByUser && period in paidPeriods }
            ?.map { PaykitWalletPaymentMethod.rail(it) }
            ?.distinct()
            ?.singleOrNull()

    val isRecurrenceSupported: Boolean get() = recurrence.unit !in UNSUPPORTED_UNITS

    fun isProposalVisible(now: Instant): Boolean =
        state == State.PROPOSED && !isProposalExpired(now) && !isPast(endsAt, now)

    /** Whether it can still be accepted or withdrawn, by what is known of it. */
    private fun isProposalOpen(now: Instant): Boolean = isProposalVisible(now) && !isPast(proposalExpiresAt, now)

    private fun isProposalExpired(now: Instant): Boolean = !mayBeBehind && isPast(proposalExpiresAt, now)

    /** Whether the user can subscribe: only to one Bitkit could then pay. */
    fun isProposalActionable(now: Instant): Boolean =
        isProposalOpen(now) && isRecurrenceSupported && isAmountSupported && isAnswerable

    fun isActive(now: Instant): Boolean = state == State.ACTIVE && !isPast(endsAt, now)

    fun isCreatedVisible(now: Instant): Boolean =
        isCreatedByUser && (isProposalVisible(now) || isActive(now) || paidPeriods.isNotEmpty())

    fun canCancel(now: Instant): Boolean =
        endsAt == null && (isActive(now) || isCreatedByUser && isProposalOpen(now))

    fun isExpired(now: Instant): Boolean = state in EXPIRED || isPast(endsAt, now) ||
        state == State.PROPOSED && isProposalExpired(now)

    /** A canceled subscription is paid for up to its last paid period, whatever its fixed end date. */
    fun canceledPaidThrough(): Instant? =
        if (state == State.CANCELED) paidPeriods.maxOfOrNull { it.endsAt } else null

    /** Active, or canceled with its last paid period still ahead: it keeps running until it is paid through. */
    fun runsUntilPaidThrough(now: Instant): Boolean =
        isActive(now) || canceledPaidThrough()?.let { it > now } == true

    /** The billing period [now] is in, the one subscribing pays first; null before the first one starts. */
    fun periodAt(now: Instant): PaykitBillingPeriod? {
        if (now < startsAt) return null
        return PaykitBillingPeriods.at(recurrence, now.toEpochMilliseconds().toULong())?.toPaykitBillingPeriod()
    }

    fun nextPeriodAfter(now: Instant): PaykitBillingPeriod? =
        PaykitBillingPeriods.upcoming(recurrence, emptyList(), now.toEpochMilliseconds()).firstOrNull()
            ?.toPaykitBillingPeriod()

    /** As a list read at [atMs] has it: its proposal doesn't expire by one from before that. */
    fun asReadAt(atMs: Long): PaykitSubscription =
        copy(mayBeBehind = mayBeBehind || !isPast(proposalExpiresAt, Instant.fromEpochMilliseconds(atMs)))

    private fun isPast(date: Instant?, now: Instant): Boolean = date != null && date <= now
}

/** A subscription that still runs, whichever side pays it, as a profile deletion looks at it, which has to end it. */
data class PaykitRunningSubscription(
    /** As [PaykitSubscription.id]. */
    val id: String,
    /** The request the user subscribed to, null for a subscription this identity created. */
    val received: RequestId? = null,
    /** Its fixed end date, before which the user can't end it. */
    val endsAt: Instant? = null,
    /** Whether the Subscriptions screen shows it as active: not one with a blocked contact, nor one just canceled. */
    val isShown: Boolean = true,
    /** Whether a payment of it, or its acceptance, is under way here or may have gone out. */
    val mayBePaid: Boolean = false,
)

/** The running [subscriptions], and whether each record could be read, as another one may be one more of them. */
data class PaykitRunningSubscriptions(val subscriptions: List<PaykitRunningSubscription>, val isWhole: Boolean)

/**
 * The proposed subscriptions that wait for the user, and whether none can be missing. The IDs of all that are [listed]
 * say of the others that they are over.
 */
data class PaykitListedProposals(
    val entries: List<PaykitSubscription>,
    val isWhole: Boolean,
    val listed: Set<String> = emptySet(),
)

/** The proposed subscriptions among these requests that the user can answer at [now]. */
fun List<PaykitIncomingRequest>.toProposals(now: Instant): List<PaykitSubscription> =
    mapNotNull { it.toSubscription() }.filter { it.isProposalActionable(now) }

/**
 * Null for a one-time request, for an amount Bitkit can't show, and for a proposal Paykit takes no answer to, as one
 * that contradicts another or whose record is still owed.
 */
fun PaykitIncomingRequest.toSubscription(isUsdtEnabled: Boolean = Env.isUsdtEnabled): PaykitSubscription? {
    val recurrence = recurrence ?: return null
    if (!isSubscribed && status == PaykitIncomingRequest.Status.UNAVAILABLE) return null
    return PaykitSubscription(
        id = PaykitIncomingRequest.key(id),
        counterparty = payee,
        amount = paykitAmount(amount) ?: return null,
        note = note.ifBlank { null },
        proposalExpiresAt = expiresAtMs?.let(Instant::fromEpochMilliseconds),
        recurrence = recurrence,
        metadata = metadata,
        role = PaykitSubscriptionRole.Payer,
        state = when (status) {
            PaykitIncomingRequest.Status.DECLINED -> PaykitSubscription.State.REJECTED
            PaykitIncomingRequest.Status.EXPIRED -> PaykitSubscription.State.PROPOSAL_EXPIRED
            // One the user subscribed to that reads canceled reached its fixed end date.
            PaykitIncomingRequest.Status.CANCELLED if isSubscribed -> PaykitSubscription.State.ENDED
            PaykitIncomingRequest.Status.CANCELLED -> PaykitSubscription.State.CANCELED
            else if isSubscribed -> PaykitSubscription.State.ACTIVE
            else -> PaykitSubscription.State.PROPOSED
        },
        wasAccepted = isSubscribed || acceptedAtMs != null || paidPeriods.isNotEmpty(),
        isCancelUnrecorded = isCancelUnrecorded,
        isAnswerable = isPayable,
        isUnavailable = isSubscribed && status == PaykitIncomingRequest.Status.UNAVAILABLE,
        isAmountSupported = isAmountSupported(isUsdtEnabled),
        isHeldAfterRestore = held != null,
        mayBeBehind = mayBeBehind,
        acceptedEndpointIdentifiers = acceptedEndpointIdentifiers,
        paidPeriods = paidPeriods.map { it.toPaykitBillingPeriod() },
        paidWith = periodsPaidWith.mapKeys { (period, _) -> period.toPaykitBillingPeriod() },
    )
}

/** Whether one of the ways to pay the payee takes is Bitkit's and reaches the amount, in every period. */
private fun PaykitIncomingRequest.isAmountSupported(isUsdtEnabled: Boolean): Boolean =
    PaykitWalletPaymentMethod.endpoints(isUsdtEnabled).map { it.identifier }
        .filter { acceptedEndpointIdentifiers.isEmpty() || it in acceptedEndpointIdentifiers }
        .filter { endpoint -> sharedEndpoints?.let { endpoint in it && isPaidAgain(endpoint) } != false }
        .any(::isPricedFor)

// An invoice is paid once, and Bitkit pays an address for one period only.
private fun isPaidAgain(endpoint: String): Boolean =
    endpoint != PaykitBitcoin.LIGHTNING_BOLT11 && !PaykitBitcoin.isOnchain(endpoint)

// In the asset asked for, or in another at a rate the payee gives: Paykit never takes a market rate. Bitkit pays a
// price in USDT only in USDT.
private fun PaykitIncomingRequest.isPricedFor(endpoint: String): Boolean {
    val (asset, rail) = endpoint.split('-')
    if (isUsdt && asset != amount.asset) return false
    val isRated = when (val terms = conversion) {
        is RequestConversion.Fixed -> terms.rates.any { it.asset == asset || it.asset == "$asset-$rail" }
        // Each period then comes with its own rates.
        RequestConversion.PerPeriod -> true
        null -> false
    }
    // A fraction of a sat is shown rounded up, and no more than that is paid.
    return isRated || asset == amount.asset
}

/** Null for a one-time request. */
fun PaykitSentRequest.toSubscription(): PaykitSubscription? {
    val recurrence = recurrence ?: return null
    // Paykit has no record of one that never went out, also of one it gave a request hash and the server then refused.
    val isUnsent = status == PaykitSentRequest.Status.FAILED && record == null
    return PaykitSubscription(
        id = id,
        counterparty = payer,
        amount = amount,
        note = note.ifBlank { null },
        proposalExpiresAt = expiresAtMs?.let(Instant::fromEpochMilliseconds),
        recurrence = recurrence,
        metadata = PaykitSubscriptionMetadata(description = description, iconUri = iconUri),
        role = PaykitSubscriptionRole.Payee,
        state = when (status) {
            PaykitSentRequest.Status.SENDING, PaykitSentRequest.Status.REQUESTED -> PaykitSubscription.State.PROPOSED
            PaykitSentRequest.Status.ACCEPTED, PaykitSentRequest.Status.PROOF_RECEIVED, PaykitSentRequest.Status.PAID ->
                PaykitSubscription.State.ACTIVE

            PaykitSentRequest.Status.DECLINED -> PaykitSubscription.State.REJECTED
            // One that was never sent is over, but the payer may have one whose delivery failed.
            PaykitSentRequest.Status.FAILED ->
                if (isUnsent) PaykitSubscription.State.REJECTED else PaykitSubscription.State.PROPOSED
            PaykitSentRequest.Status.CANCELLED -> PaykitSubscription.State.CANCELED
        },
        isDelivered = status != PaykitSentRequest.Status.SENDING && status != PaykitSentRequest.Status.FAILED,
        wasNeverSent = isUnsent,
        hasFailed = status == PaykitSentRequest.Status.FAILED,
        isWithPaykit = isWithPaykit,
        mayBeBehind = isRecordUnloaded,
        acceptedEndpointIdentifiers = acceptedEndpointIdentifiers,
        paidPeriods = paidPeriods,
        submittedPeriods = submittedPeriods,
    )
}

/**
 * The subscription this identity asked for as Paykit's [PayeeRequest] has it, for a wallet that lost its own record of
 * it, as at a restore. Null for one Bitkit doesn't make: another recurrence, or a price it can't show.
 */
fun PayeeRequest.toSentSubscription(): PaykitSentRequest? {
    val hash = requestHash ?: return null
    val startsAtMs = recurrence?.startsAt?.toLong() ?: return null
    val frequency = SubscriptionFrequency.entries.firstOrNull { it.recurrence(startsAtMs) == recurrence } ?: return null
    val price = amount?.let(::paykitAmount)?.takeIf { it.asset != PaykitAsset.USDT } ?: return null
    val metadata = PaykitSubscriptionMetadata.parse(metadataJson?.decodeToString())
    return PaykitSentRequest(
        id = UUID.randomUUID().toString(),
        payer = PubkyPublicKeyFormat.fromBytes(payer) ?: return null,
        sats = price.atomic.takeIf { price.asset == PaykitAsset.BTC } ?: 0uL,
        note = payeeNote(metadataJson, label, paymentReference.orEmpty()),
        createdAtMs = startsAtMs,
        expiresAtMs = proposalExpiresAtMs?.toLong(),
        requestHash = hash.toHex(),
        status = PaykitSentRequest.Status.REQUESTED,
        usdCents = price.atomic.takeIf { price.asset == PaykitAsset.USD },
        frequency = frequency,
        description = metadata.description,
        iconUri = metadata.iconUri,
        acceptedEndpointIdentifiers = acceptedEndpointIdentifiers.orEmpty(),
    )
}

/** A requested amount as Bitkit shows it: bitcoin in whole sats, rounded up. Null for one it can't show. */
internal fun paykitAmount(amount: Amount): PaykitAmount? {
    val asset = PaykitAsset.entries.firstOrNull { it.code == amount.asset } ?: return null
    if (asset == PaykitAsset.BTC) return PaykitBitcoin.satsRoundedUp(amount)?.let { PaykitAmount(asset, it) }
    return runCatching { PaykitAmount.parse(asset, amount.value) }.getOrNull()
}

fun BillingPeriod.toPaykitBillingPeriod() = PaykitBillingPeriod(startsAt.toInstant(), endsAt.toInstant())

private fun ULong.toInstant(): Instant = Instant.fromEpochMilliseconds(coerceAtMost(Long.MAX_VALUE.toULong()).toLong())
