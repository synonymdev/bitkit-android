package to.bitkit.domain.commands

import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.TransactionDetails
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
         * An incoming onchain transaction. [confirmationTime] is the block timestamp in seconds since the
         * UNIX epoch and [blockHeight] the confirming block, both set when the wallet first saw the
         * transaction already confirmed without a prior mempool event.
         */
        data class Onchain(
            val txid: String,
            val details: TransactionDetails,
            val confirmationTime: ULong? = null,
            val blockHeight: UInt? = null,
            override val includeNotification: Boolean = false,
        ) : Command {
            val isConfirmedOnly: Boolean get() = confirmationTime != null
        }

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

            fun fromOnchain(event: Event, includeNotification: Boolean = false): Onchain? =
                when (event) {
                    is Event.OnchainTransactionReceived -> Onchain(
                        txid = event.txid,
                        details = event.details,
                        includeNotification = includeNotification,
                    )

                    is Event.OnchainTransactionConfirmed -> Onchain(
                        txid = event.txid,
                        details = event.details,
                        confirmationTime = event.confirmationTime,
                        blockHeight = event.blockHeight,
                        includeNotification = includeNotification,
                    )

                    else -> null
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
