package to.bitkit.onchain

import org.lightningdevkit.ldknode.BalanceDetails
import org.lightningdevkit.ldknode.ConfirmationStatus
import org.lightningdevkit.ldknode.NodeStatus
import org.lightningdevkit.ldknode.PaymentKind
import org.lightningdevkit.ldknode.TransactionDetails
import to.bitkit.models.WalletScope
import to.bitkit.services.LightningService
import javax.inject.Inject
import javax.inject.Singleton
import com.synonym.bitkitcore.TransactionDetails as BitkitCoreTransactionDetails
import com.synonym.bitkitcore.TxInput as BitkitCoreTxInput
import com.synonym.bitkitcore.TxOutput as BitkitCoreTxOutput

/** Reads the on-chain wallet of ldk-node. */
@Singleton
class LdkOnchainReader @Inject constructor(
    private val lightningService: LightningService,
) : OnchainReader {
    override fun lastSyncTime(nodeStatus: NodeStatus?): ULong? = nodeStatus?.latestOnchainWalletSyncTimestamp

    override suspend fun balanceReading(): OnchainBalanceReading =
        lightningService.balances?.toReading() ?: OnchainBalanceReading()

    override suspend fun walletTxids(): Set<String>? =
        onchainPayments()?.mapTo(mutableSetOf()) { it.txid.lowercase() }

    override suspend fun confirmationHeights(txids: Collection<String>): Map<String, UInt>? {
        val listed = onchainPayments() ?: return null
        return buildMap {
            txids.forEach { txid ->
                val payment = listed.firstOrNull { it.txid.equals(txid, ignoreCase = true) } ?: return@forEach
                put(txid, (payment.status as? ConfirmationStatus.Confirmed)?.height ?: 0u)
            }
        }
    }

    override suspend fun transactionDetails(txid: String, walletIndex: Int): BitkitCoreTransactionDetails? =
        lightningService.getTransactionDetails(txid, walletIndex)?.toCoreDetails(txid)

    private suspend fun onchainPayments(): List<PaymentKind.Onchain>? =
        lightningService.listPayments()?.map { it.kind }?.filterIsInstance<PaymentKind.Onchain>()
}

internal fun BalanceDetails.toReading() =
    OnchainBalanceReading(this, OnchainBalance(totalOnchainBalanceSats, spendableOnchainBalanceSats))

/** The same transaction in the form the default wallet's activities are stored with. */
internal fun TransactionDetails.toCoreDetails(txid: String) = BitkitCoreTransactionDetails(
    walletId = WalletScope.default,
    txId = txid,
    amountSats = amountSats,
    inputs = inputs.map {
        BitkitCoreTxInput(
            txid = it.txid,
            vout = it.vout,
            scriptsig = it.scriptsig,
            witness = it.witness,
            sequence = it.sequence,
        )
    },
    outputs = outputs.map {
        BitkitCoreTxOutput(
            scriptpubkey = it.scriptpubkey,
            scriptpubkeyType = it.scriptpubkeyType,
            scriptpubkeyAddress = it.scriptpubkeyAddress,
            value = it.value,
            n = it.n,
        )
    },
)
