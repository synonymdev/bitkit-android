package to.bitkit.test

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.FeeRate
import org.lightningdevkit.ldknode.Node
import org.lightningdevkit.ldknode.PaymentKind
import to.bitkit.onchain.OnchainOutpoint
import to.bitkit.onchain.OnchainPreparedReceipt
import to.bitkit.services.LightningService
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

// How release 3.2.1 used ldk-node's on-chain wallet. The fixtures write what that release left on a phone, so this
// stays as it was while the app no longer calls it.

fun LightningService.releasedNewAddress(): String = releasedNode().onchainPayment().newAddress()

fun LightningService.releasedPrepareSend(
    address: String,
    sats: ULong,
    satsPerVByte: ULong,
    isMaxAmount: Boolean,
): OnchainPreparedReceipt {
    val feeRate = FeeRate.fromSatPerVbUnchecked(satsPerVByte)
    val payment = releasedNode().onchainPayment()
    val prepared = when (isMaxAmount) {
        true -> payment.prepareSendAllToAddress(address, true, feeRate)
        else -> payment.prepareSendToAddress(address, sats, feeRate, null)
    }
    return OnchainPreparedReceipt(
        prepared.txid(),
        prepared.inputs().map { OnchainOutpoint(it.txid, it.vout) },
        address,
        prepared.recipientAmountSats(),
        miningFeeSats = prepared.miningFeeSats(),
    )
}

suspend fun LightningService.awaitReleasedDeposits(
    deposits: Map<String, ULong>,
    timeout: Duration = 2.minutes,
) {
    require(deposits.isNotEmpty() && deposits.all { it.key.isNotBlank() && it.value > 0uL })
    var observation = "No wallet sync completed"
    val ready = withTimeoutOrNull(timeout) {
        var spendable: Boolean
        do {
            sync()
            val outputs = releasedNode().onchainPayment().listSpendableOutputs()
            val received = deposits.mapValues { (txid, _) ->
                outputs.filter { it.outpoint.txid == txid }.sumOf { it.valueSats }
            }
            val confirmed = releasedNode().listPayments().mapNotNull {
                (it.kind as? PaymentKind.Onchain)?.takeIf { payment ->
                    payment.status is ConfirmationStatus.Confirmed
                }?.txid
            }.toSet()
            observation = "walletTip=${status?.currentBestBlock}, balances=$balances, " +
                "spendableDeposits=$received, confirmedDeposits=${confirmed.intersect(deposits.keys)}, " +
                "spendableOutpoints=${outputs.map { it.outpoint }}"
            spendable = received == deposits && confirmed.containsAll(deposits.keys)
            if (!spendable) delay(2.seconds)
        } while (!spendable)
        true
    }
    check(ready == true) { "Timed out after $timeout waiting for spendable deposits $deposits; $observation" }
}

private fun LightningService.releasedNode(): Node = checkNotNull(node) { "The node is not set up" }
