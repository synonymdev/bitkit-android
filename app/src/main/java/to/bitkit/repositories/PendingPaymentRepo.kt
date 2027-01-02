package to.bitkit.repositories

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import org.lightningdevkit.ldknode.PaymentFailureReason
import to.bitkit.R
import to.bitkit.models.NotificationDetails
import to.bitkit.models.Toast
import to.bitkit.utils.AppError
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PendingPaymentRepo @Inject constructor() {

    private val _state = MutableStateFlow(PendingPaymentsState())
    val state = _state.asStateFlow()

    private val _resolution = MutableSharedFlow<PendingPaymentResolution>()
    val resolution = _resolution.asSharedFlow()
    private val lastResolutions = MutableStateFlow<Map<String, PendingPaymentResolution>>(emptyMap())

    /** The Paykit attempts followed since launch, by ID. */
    private val attempts = MutableStateFlow<Map<String, FollowedAttempt>>(emptyMap())
    private val _endedByPaykit = MutableSharedFlow<Pair<PendingPaymentResolution, Toast.EarlierPayment?>>()

    /** The ends of followed payments that Paykit reported before the payment's own event did. */
    val endedByPaykit = _endedByPaykit.asSharedFlow()

    fun track(paymentHash: String) = track(paymentHash, attemptId = null)

    /** Follows a payment to its end, for the Paykit attempt [attemptId] when it is one. */
    fun track(paymentHash: String, attemptId: String?, contact: Toast.EarlierPayment? = null) {
        lastResolutions.update { it - paymentHash }
        attempts.update { all ->
            // One that ended keeps how, for a notice of it that comes later.
            val others = all.filterValues { it.paymentHash != paymentHash || it.isPaid != null }
            if (attemptId == null) return@update others
            val attempt = FollowedAttempt(paymentHash, unseenEnd = all[attemptId]?.unseenEnd, contact = contact)
            others + (attemptId to attempt)
        }
        _state.update { it.copy(pendingPayments = it.pendingPayments + paymentHash) }
    }

    /** Follows the Paykit attempt [attemptId], whose own screen shows how it ends, for as long as that is open. */
    fun follow(attemptId: String) =
        attempts.update { if (attemptId in it) it else it + (attemptId to FollowedAttempt(paymentHash = null)) }

    /**
     * Follows it before its screen does, if [isScreenOpen]. A screen that closes meanwhile may have left already, and
     * an attempt still followed then would end without a word.
     */
    fun follow(attemptId: String, isScreenOpen: () -> Boolean) {
        if (!isScreenOpen()) return
        follow(attemptId)
        if (isScreenOpen()) return
        attempts.update { if (it[attemptId] == FollowedAttempt(paymentHash = null)) it - attemptId else it }
    }

    /** The screen of the Paykit attempt [attemptId] showed that it ended as [isPaid] says. */
    fun showedEnd(attemptId: String, isPaid: Boolean) =
        attempts.update { it + (attemptId to FollowedAttempt(paymentHash = null, isPaid = isPaid)) }

    /**
     * Send closed, so an end that a screen of its own hasn't shown is told otherwise. Returns whether each payment
     * whose end was left to such a screen paid: the caller tells those, and they count as told from then on.
     */
    fun leaveScreen(): List<Boolean> = attempts
        .getAndUpdate { all ->
            all.mapValues { (_, it) -> if (it.paymentHash == null) it.copy(isPaid = it.isPaid ?: it.unseenEnd) else it }
                .filterValues { it.paymentHash != null || it.isPaid != null }
        }
        .values.filter { it.paymentHash == null && it.isPaid == null }
        .mapNotNull { it.unseenEnd }

    /** Hands the end of the Paykit attempt [attemptId] to the pending screen that opens for it, if it came before. */
    suspend fun resolveUnseenEnd(attemptId: String) {
        val attempt = attempts.value[attemptId] ?: return
        resolve(resolution(attempt.paymentHash ?: return, isPaid = attempt.unseenEnd ?: return))
    }

    fun isPending(hash: String): Boolean = _state.value.pendingPayments.contains(hash)

    /** Hands the contact details to the notifier once, without retaining them in the payment history. */
    suspend fun resolve(resolution: PendingPaymentResolution): Toast.EarlierPayment? {
        _state.update { it.copy(pendingPayments = it.pendingPayments - resolution.paymentHash) }
        lastResolutions.update { it + (resolution.paymentHash to resolution) }
        val isPaid = resolution is PendingPaymentResolution.Success
        val before = attempts.getAndUpdate { all ->
            all.mapValues { (_, it) ->
                if (it.paymentHash == resolution.paymentHash && it.isPaid == null) {
                    it.copy(isPaid = isPaid, contact = null)
                } else {
                    it
                }
            }
        }
        _resolution.emit(resolution)
        return before.values.firstNotNullOfOrNull { if (it.paymentHash == resolution.paymentHash) it.contact else null }
    }

    /**
     * Whether the app itself tells the user that the Paykit attempt [attemptId] ended as [isPaid] says, so Paykit's
     * notice would tell it twice. An attempt still pending here ends with this. [isScreenOpen] says that the screen
     * that made the payment is still there, also before it follows the attempt. When nothing here follows it, the
     * caller tells it, and only once: that counts as told from then on.
     */
    suspend fun tellsEnd(attemptId: String, isPaid: Boolean, isScreenOpen: Boolean = false): Boolean {
        var isFollowed = false
        val attempt = attempts.updateAndGet { all ->
            isFollowed = isScreenOpen || attemptId in all
            val followed = all[attemptId] ?: FollowedAttempt(paymentHash = null)
            all + (attemptId to if (isFollowed) followed.copy(unseenEnd = isPaid) else followed.copy(isPaid = isPaid))
        }.getValue(attemptId)
        if (!isFollowed) return false
        if (attempt.isPaid != null) return attempt.isPaid == isPaid
        val resolution = resolution(attempt.paymentHash ?: return true, isPaid)
        val contact = resolve(resolution)
        _endedByPaykit.emit(resolution to contact)
        return true
    }

    private fun resolution(paymentHash: String, isPaid: Boolean) =
        if (isPaid) PendingPaymentResolution.Success(paymentHash) else PendingPaymentResolution.Failure(paymentHash)

    /** Whether the user was told that the Paykit attempt [attemptId] was paid. Changes nothing, unlike [tellsEnd]. */
    fun isToldPaid(attemptId: String): Boolean = attempts.value[attemptId]?.isPaid == true

    /** Whether the user was told that a followed Paykit payment ended as [isPaid] says. */
    fun isEndTold(paymentHash: String, isPaid: Boolean): Boolean =
        attempts.value.values.any { it.paymentHash == paymentHash && it.isPaid == isPaid }

    fun consumeResolution(paymentHash: String): PendingPaymentResolution? {
        val taken = lastResolutions.value[paymentHash] ?: return null
        lastResolutions.update { it - paymentHash }
        return taken
    }

    fun setActiveHash(hash: String?) = _state.update { it.copy(activeHash = hash) }

    fun isActive(hash: String): Boolean = _state.value.activeHash == hash
}

/**
 * The payment of a Paykit attempt, null when no event of its own reports its end, and how the user was told that it
 * ended, null until then. [unseenEnd] is how Paykit says it ended, which its screen may still have to show.
 */
private data class FollowedAttempt(
    val paymentHash: String?,
    val isPaid: Boolean? = null,
    val unseenEnd: Boolean? = null,
    val contact: Toast.EarlierPayment? = null,
)

data class PendingPaymentsState(
    val pendingPayments: Set<String> = emptySet(),
    val activeHash: String? = null,
)

class PaymentPendingException(
    val paymentHash: String,
    /** The node's refusal to pay it again, when that is how the pending one was found. */
    cause: Throwable? = null,
    /** Whether another send of the invoice is the pending one, which stopped this one before anything of it left. */
    val isUnsent: Boolean = false,
    /** What the pending one sends, without the fee, when that is known from the look that found it. */
    val sentSats: ULong? = null,
) : AppError("Payment pending", cause)

sealed interface PendingPaymentResolution {
    val paymentHash: String

    /** The variant's name for logs, which R8 would rename if read from the class. */
    val logName: String
        get() = when (this) {
            is Success -> "Success"
            is Failure -> "Failure"
        }

    data class Success(
        override val paymentHash: String,
        val amountWithFeeSats: Long? = null,
    ) : PendingPaymentResolution

    data class Failure(
        override val paymentHash: String,
        val reason: PaymentFailureReason? = null,
    ) : PendingPaymentResolution
}

object PendingPaymentNotification {
    fun success(context: Context) = NotificationDetails(
        title = context.getString(R.string.wallet__toast_payment_sent_title),
        body = context.getString(R.string.wallet__toast_payment_sent_description),
    )

    fun error(context: Context) = NotificationDetails(
        title = context.getString(R.string.wallet__toast_payment_failed_title),
        body = context.getString(R.string.wallet__toast_payment_failed_description),
    )
}
