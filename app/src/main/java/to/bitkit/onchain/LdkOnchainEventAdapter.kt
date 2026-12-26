package to.bitkit.onchain

import com.synonym.bitkitcore.PaymentType
import org.lightningdevkit.ldknode.Event
import org.lightningdevkit.ldknode.TransactionDetails
import to.bitkit.domain.commands.NotifyPaymentReceived
import to.bitkit.domain.commands.NotifyPaymentReceivedHandler
import to.bitkit.models.NewTransactionSheetDetails
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PrivatePaykitRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.utils.Logger

/**
 * Turns ldk-node's on-chain events into the calls of [OnchainEventEffects].
 *
 * It keeps what the core wallet's pump does by itself and ldk-node's events leave to the app: it writes the activity,
 * checks whether the user is told, and claims and marks a received payment, since these events do not set `seenAt`.
 *
 * It calls an effect after what has to end before it. So `listed` comes last, after the notice, and what follows a
 * replaced, evicted or reorged transaction runs here, not through `unlisted`: it differs per event and the notice is
 * decided after it.
 *
 * @property receivedSheet The checks for telling a received payment. Null when the user is not told.
 */
class LdkOnchainEventAdapter(
    private val activityRepo: ActivityRepo,
    private val walletRepo: WalletRepo,
    private val privatePaykitRepo: PrivatePaykitRepo,
    private val notifyPaymentReceivedHandler: NotifyPaymentReceivedHandler,
    private val receivedSheet: suspend (NotifyPaymentReceived.Command.Onchain) -> NewTransactionSheetDetails?,
) {
    private companion object {
        const val TAG = "LdkOnchainEventAdapter"
    }

    /** Does nothing for an event that is not an on-chain one. */
    suspend fun handle(event: Event, effects: OnchainEventEffects) {
        when (event) {
            is Event.OnchainTransactionReceived -> tellListed(event, effects)
            is Event.OnchainTransactionConfirmed -> {
                activityRepo.handleOnchainTransactionConfirmed(event.txid, event.details)
                tellListed(event, effects)
            }
            is Event.OnchainTransactionReplaced -> handleReplaced(event, effects)
            is Event.OnchainTransactionReorged -> handleReorged(event, effects)
            is Event.OnchainTransactionEvicted -> handleEvicted(event, effects)
            else -> Unit
        }
    }

    private suspend fun tellListed(event: Event, effects: OnchainEventEffects) {
        val command = NotifyPaymentReceived.Command.fromOnchain(event)
        val sheet = command?.let { receivedSheet(it) }
        if (sheet != null) {
            notifyPaymentReceivedHandler.present(command) {
                effects.notice(OnchainEventNotice.Received(command.txid, sheet.sats.toULong()))
            }
            // Also when another part of the app told it: the payment is new either way
            effects.activitiesChanged(false)
        }
        event.toListedTransaction()?.let { effects.listed(listOf(it)) }
    }

    private suspend fun handleReplaced(event: Event.OnchainTransactionReplaced, effects: OnchainEventEffects) {
        // If the replaced transaction was just boosted via RBF from within the app, we already show a
        // dedicated boost success toast; suppress the generic "transaction replaced" toast to avoid
        // flakiness/noise (notably in E2E flows).
        val isBoostedHere = activityRepo.getOnchainActivityByTxId(event.txid)
            ?.let { it.isBoosted && it.txType == PaymentType.SENT } == true

        activityRepo.handleOnchainTransactionReplaced(event.txid, event.conflicts)
        walletRepo.syncBalances()
        refreshPrivatePaykit("replacement")
        if (isBoostedHere) return

        val isReceived = activityRepo.isReceivedTransaction(event.txid)
        if (activityRepo.isLocalRbfBoost(event.txid)) return
        effects.notice(
            when (isReceived) {
                true -> OnchainEventNotice.ReceivedReplaced(event.txid)
                else -> OnchainEventNotice.SentReplaced(event.txid)
            },
        )
    }

    private suspend fun handleReorged(event: Event.OnchainTransactionReorged, effects: OnchainEventEffects) {
        activityRepo.handleOnchainTransactionReorged(event.txid)
        refreshPrivatePaykit("reorg")
        effects.notice(OnchainEventNotice.Unconfirmed(event.txid))
    }

    private suspend fun handleEvicted(event: Event.OnchainTransactionEvicted, effects: OnchainEventEffects) {
        activityRepo.handleOnchainTransactionEvicted(event.txid)
        // A balance derived before the receipt left the mempool would keep a replaced close out of In Transfer.
        walletRepo.syncBalances()
        if (activityRepo.wasTransactionReplaced(event.txid)) return
        effects.notice(OnchainEventNotice.Removed(event.txid))
    }

    private suspend fun refreshPrivatePaykit(reason: String) {
        privatePaykitRepo.handleOnchainActivity()
            .onFailure { Logger.warn("Failed to refresh private Paykit after $reason", it, context = TAG) }
    }
}

/** The transaction that arrived or confirmed. Null for every other event of the node. */
internal fun Event.toListedTransaction(): OnchainListedTransaction? = when (this) {
    is Event.OnchainTransactionReceived -> details.toListedTransaction(txid, isConfirmed = false)
    is Event.OnchainTransactionConfirmed -> details.toListedTransaction(txid, isConfirmed = true)
    else -> null
}

private fun TransactionDetails.toListedTransaction(txid: String, isConfirmed: Boolean) = OnchainListedTransaction(
    txid = txid,
    isConfirmed = isConfirmed,
    isHistory = false, // ldk-node does not say it
    outputAddresses = outputs.mapNotNull { it.scriptpubkeyAddress },
)
