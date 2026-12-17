package to.bitkit.services.paykit

import android.content.Context
import com.synonym.paykit.PaymentEntry
import com.synonym.paykit.PaymentOutcome
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.R
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.Toast
import to.bitkit.repositories.ActivityRepo
import to.bitkit.ui.shared.toast.ToastEventBus
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What a payment outcome does in the app: a paid one puts the payee on the payment's activity, and the user hears how
 * a payment ended.
 */
@Singleton
class PaykitAppOutcomeEffects @Inject constructor(
    @ApplicationContext private val context: Context,
    private val activityRepo: ActivityRepo,
) : PaykitOutcomeEffects {
    companion object {
        /** The activity a paid attempt made: the payment hash of a Lightning payment, the txid of an on-chain one. */
        fun activityId(attempt: PaykitMethodAttempt): String? = when (attempt.rail) {
            PaykitMethodAttempt.Rail.LIGHTNING -> attempt.paymentHash
            PaykitMethodAttempt.Rail.ONCHAIN -> attempt.txid
            PaykitMethodAttempt.Rail.USDT -> attempt.usdtTransferId
        }
    }

    override suspend fun apply(outcome: PaymentOutcome, payment: PaymentEntry?, attempt: PaykitMethodAttempt?) {
        when (PaykitOutcomeRank.of(outcome)) {
            PaykitOutcomeRank.PAID -> {
                link(payment, attempt)
                notify(Toast.ToastType.SUCCESS, R.string.wallet__payment_request_paid, "PaymentRequestPaidToast")
            }

            PaykitOutcomeRank.FAILED ->
                notify(Toast.ToastType.ERROR, R.string.wallet__payment_request_failed, "PaymentRequestFailedToast")

            PaykitOutcomeRank.OPEN -> Unit
        }
    }

    // A missing activity must not hold back the outcome: it is acknowledged either way, and only the link is lost.
    private suspend fun link(payment: PaymentEntry?, attempt: PaykitMethodAttempt?) {
        val activityId = attempt?.let(::activityId) ?: return
        val publicKey = payment?.payee?.let(PubkyPublicKeyFormat::fromBytes) ?: return
        activityRepo.setContact(publicKey, forPaymentId = activityId)
    }

    private suspend fun notify(type: Toast.ToastType, description: Int, testTag: String) = ToastEventBus.send(
        type = type,
        title = context.getString(R.string.wallet__payment_request),
        description = context.getString(description),
        testTag = testTag,
    )
}
