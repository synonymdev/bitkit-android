package to.bitkit.domain.commands

import to.bitkit.models.NodeEvent
import to.bitkit.models.NotificationDetails
import to.bitkit.models.PaymentEvent

sealed interface NotifyPendingPaymentResolved {

    sealed interface Command : NotifyPendingPaymentResolved {
        val paymentHash: String

        data class Success(override val paymentHash: String) : Command
        data class Failure(override val paymentHash: String) : Command

        companion object {
            fun from(event: NodeEvent): Command? = when (event) {
                is PaymentEvent.Successful -> Success(event.paymentHash)
                is PaymentEvent.Failed -> event.paymentHash?.let { Failure(it) }
                else -> null
            }
        }
    }

    sealed interface Result : NotifyPendingPaymentResolved {
        data class ShowNotification(val notification: NotificationDetails) : Result
        data object Skip : Result
    }
}
