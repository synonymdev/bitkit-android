package to.bitkit.domain.commands

import to.bitkit.models.LdkNodeEvent
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.models.NodeEvent
import to.bitkit.models.NotificationDetails
import to.bitkit.models.PaymentEvent

sealed interface NotifyPaymentReceived {

    sealed interface Command : NotifyPaymentReceived {
        val includeNotification: Boolean

        data class Lightning(
            val event: PaymentEvent.Received,
            override val includeNotification: Boolean = false,
        ) : Command

        /**
         * An incoming payment the on-chain wallet announces. The wallet has decided that the user is told, stored it
         * and written the activity, so nothing of that is asked again.
         */
        data class OnchainReceived(
            val txid: String,
            val sats: ULong,
            override val includeNotification: Boolean = false,
        ) : Command

        companion object {
            fun from(event: NodeEvent, includeNotification: Boolean = false): Command? =
                when (event) {
                    is PaymentEvent.Received -> Lightning(
                        event = event,
                        includeNotification = includeNotification,
                    )

                    // An on-chain payment is announced by the on-chain wallet alone, see OnchainReceived
                    is LdkNodeEvent, is PaymentEvent.Successful, is PaymentEvent.Failed -> null
                }
        }
    }

    sealed interface Result : NotifyPaymentReceived {
        data class ShowSheet(
            val sheet: NewTransactionSheetDetails,
        ) : Result

        data class ShowNotification(
            val sheet: NewTransactionSheetDetails,
            val notification: NotificationDetails,
        ) : Result

        data object Skip : Result
    }
}
