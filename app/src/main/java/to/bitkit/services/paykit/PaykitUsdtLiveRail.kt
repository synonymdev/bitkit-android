package to.bitkit.services.paykit

import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtException
import com.synonym.bitkitcore.UsdtPaymentProof
import com.synonym.bitkitcore.UsdtPaymentProofBinding
import com.synonym.bitkitcore.UsdtQuote
import com.synonym.bitkitcore.UsdtTransferStatus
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
        /**
         * What the payer signs and the payee checks: who paid whom, by their Pubky IDs. The request or attempt is left
         * out, as the message that carries the proof names it, signed by the payer too.
         */
        fun binding(payer: String, payee: String) = UsdtPaymentProofBinding(
            payer = payer,
            payee = payee,
            paymentAppId = PaykitUsdtProfile.BINDING_VERSION,
            paymentRequestId = PaykitUsdtProfile.BINDING_VERSION,
            paymentReference = PaykitUsdtProfile.BINDING_VERSION,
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
            // Core stores a transfer before it submits it, so none stored means nothing went out. No server is asked.
            val stored = usdtRepo.operation { wallet().history().firstOrNull { it.id == quoteId } }
                .getOrElse { throw error }
            if (stored == null) {
                throw PaykitRailNotSent(PaykitWalletService.describe(error), PaykitPaymentFailure.of(error))
            }
            throw error
        }
    }

    override suspend fun transfer(id: String): PaykitUsdtTransfer? = usdtRepo.transfer(id)?.let { transfer ->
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

    override suspend fun proof(transferId: String, payer: String, payee: String) = usdtRepo.paymentOperation {
        paymentProof(transferId, binding(payer, payee))
    }.getOrThrow()?.let {
        PaykitUsdtProfile.Proof(it.chainId, it.transactionHash, it.receiptLogIndex, it.signature)
    }

    override suspend fun verify(payer: String, payee: String, proof: PaykitUsdtProfile.Proof) =
        usdtRepo.operation {
            val core = UsdtPaymentProof(proof.chainId, proof.transactionHash, proof.receiptLogIndex, proof.signature)
            wallet().verifyPaymentProof(binding(payer, payee), core)?.also {
                usdtRepo.readBalanceAfterPayment(it.transferId)
            }
        }.getOrElse {
            if (it is UsdtException.InvalidPaymentProof) null else throw it
        }?.let {
            PaykitUsdtVerified(it.transferId, it.recipient, it.amount, it.timestamp.toLong())
        }
}
