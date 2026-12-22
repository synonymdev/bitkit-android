package to.bitkit.services.paykit

import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtException
import com.synonym.bitkitcore.UsdtPaymentProof
import com.synonym.bitkitcore.UsdtPaymentProofBinding
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransferStatus
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.UsdtRepo
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Instant

/** [PaykitUsdtRail] over the app's USDT wallet. */
@Singleton
class PaykitUsdtLiveRail @Inject constructor(
    private val usdtRepo: UsdtRepo,
) : PaykitUsdtRail {
    companion object {
        /** What the payer signs and the payee checks: the attempt ties it to one payment, the address to one payee. */
        fun binding(payee: String, attemptId: String) = UsdtPaymentProofBinding(
            payer = PaykitUsdtProfile.BINDING_PAYER,
            payee = payee.lowercase(),
            paymentAppId = PaykitUsdtProfile.BINDING_APP_ID,
            paymentRequestId = attemptId,
            paymentReference = PaykitUsdtProfile.BINDING_REFERENCE,
            paymentEndpointIdentifier = PaykitUsdtProfile.IDENTIFIER,
            periodStartsAt = "",
            periodEndsAt = "",
            conversionQuoteId = "",
        )
    }

    override fun spendableUnits(): ULong? = usdtRepo.state.value.balance

    // Every call holds the USDT wallet's lock, so a wipe or a restore can't close the wallet under it.
    override suspend fun ownAddress(): String = usdtRepo.operation { wallet().receiveAddress() }.getOrThrow()

    override suspend fun quote(recipient: String, units: ULong): PaykitUsdtQuote = usdtRepo.paymentOperation {
        wallet().quoteTransfer(recipient, units, UsdtDestination.ARBITRUM).also(usdtRepo::keep)
    }.getOrThrow().toPaykit()

    override suspend fun quoted(quoteId: String): PaykitUsdtQuote? = usdtRepo.quoted(quoteId)?.toPaykit()

    private fun UsdtQuote.toPaykit() = PaykitUsdtQuote(
        id = id,
        units = amount,
        maximumFee = maximumFee,
        recipient = recipient,
        isArbitrum = destination == UsdtDestination.ARBITRUM,
        expiresAtSeconds = expiresAt.toLong(),
    )

    override suspend fun send(quoteId: String, deadline: Instant, beforeSubmit: () -> Unit) {
        usdtRepo.sendQuoted(quoteId, deadline, beforeSend = beforeSubmit).getOrElse { error ->
            if (error is PaykitRailNotSent) throw error
            // Core stores a transfer before it submits it, so none stored means nothing went out.
            val stored = runSuspendCatching { transfer(quoteId) }.getOrElse { throw error }
            if (stored == null) {
                throw PaykitRailNotSent(PaykitWalletService.describe(error), PaykitPaymentFailure.of(error))
            }
            throw error
        }
    }

    override suspend fun transfer(id: String): PaykitUsdtTransfer? = usdtRepo.operation {
        val wallet = wallet()
        wallet.checkRecentExecution(id) ?: wallet.history().firstOrNull { it.id == id }
    }.getOrThrow()?.let { transfer ->
        val status = when (transfer.status) {
            UsdtTransferStatus.CONFIRMED -> PaykitUsdtTransfer.Status.CONFIRMED
            UsdtTransferStatus.FAILED, UsdtTransferStatus.REPLACED, UsdtTransferStatus.BRIDGE_REFUNDED ->
                PaykitUsdtTransfer.Status.FAILED

            UsdtTransferStatus.PENDING, UsdtTransferStatus.BRIDGING, UsdtTransferStatus.BRIDGE_NEEDS_ATTENTION,
            UsdtTransferStatus.BRIDGE_FAILED,
            -> PaykitUsdtTransfer.Status.PENDING
        }
        PaykitUsdtTransfer(status, transfer.timestamp.toLong())
    }

    override suspend fun proof(transferId: String, payee: String, attemptId: String) = usdtRepo.operation {
        paymentProof(transferId, binding(payee, attemptId))
    }.getOrThrow()?.let {
        PaykitUsdtProfile.Proof(it.chainId, it.transactionHash.lowercase(), it.receiptLogIndex, it.signature)
    }

    override suspend fun verify(payee: String, attemptId: String, proof: PaykitUsdtProfile.Proof) =
        usdtRepo.operation {
            val core = UsdtPaymentProof(proof.chainId, proof.transactionHash, proof.receiptLogIndex, proof.signature)
            wallet().verifyPaymentProof(binding(payee, attemptId), core)
        }.getOrElse {
            if (it is UsdtException.InvalidPaymentProof) null else throw it
        }?.let { PaykitUsdtVerified(it.transferId, it.recipient, it.amount, it.timestamp.toLong()) }
}
