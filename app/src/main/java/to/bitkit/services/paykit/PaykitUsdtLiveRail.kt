package to.bitkit.services.paykit

import com.synonym.bitkitcore.UsdtDestination
import com.synonym.bitkitcore.UsdtPaymentProof
import com.synonym.bitkitcore.UsdtPaymentProofBinding
import com.synonym.bitkitcore.UsdtTransferStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.UsdtRepo
import to.bitkit.services.UsdtService
import javax.inject.Inject
import javax.inject.Singleton

/** [PaykitUsdtRail] over the app's USDT wallet. */
@Singleton
class PaykitUsdtLiveRail @Inject constructor(
    private val usdtRepo: UsdtRepo,
    private val usdtService: UsdtService,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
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

    override suspend fun ownAddress(): String = withContext(ioDispatcher) { usdtService.wallet().receiveAddress() }

    override suspend fun quote(recipient: String, units: ULong): PaykitUsdtQuote = withContext(ioDispatcher) {
        val quote = usdtService.wallet().quoteTransfer(recipient, units, UsdtDestination.ARBITRUM)
        PaykitUsdtQuote(
            id = quote.id,
            units = quote.amount,
            maximumFee = quote.maximumFee,
            recipient = quote.recipient,
            isArbitrum = quote.destination == UsdtDestination.ARBITRUM,
            expiresAtSeconds = quote.expiresAt.toLong(),
        )
    }

    override suspend fun send(quoteId: String) = withContext(ioDispatcher) {
        runSuspendCatching { usdtService.send(quoteId) }.getOrElse { error ->
            // Core stores a transfer before it submits it, so none stored means nothing went out.
            val stored = runSuspendCatching { transfer(quoteId) }.getOrElse { throw error }
            if (stored == null) throw PaykitRailNotSent(PaykitWalletService.describe(error))
            throw error
        }
        Unit
    }

    override suspend fun transfer(id: String): PaykitUsdtTransfer? = withContext(ioDispatcher) {
        val wallet = usdtService.wallet()
        val transfer = wallet.checkRecentExecution(id) ?: wallet.history().firstOrNull { it.id == id }
            ?: return@withContext null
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

    override suspend fun proof(transferId: String, payee: String, attemptId: String) = withContext(ioDispatcher) {
        usdtService.paymentProof(transferId, binding(payee, attemptId))?.let {
            PaykitUsdtProfile.Proof(it.chainId, it.transactionHash.lowercase(), it.receiptLogIndex, it.signature)
        }
    }

    override suspend fun verify(payee: String, attemptId: String, proof: PaykitUsdtProfile.Proof) =
        withContext(ioDispatcher) {
            val core = UsdtPaymentProof(proof.chainId, proof.transactionHash, proof.receiptLogIndex, proof.signature)
            usdtService.wallet().verifyPaymentProof(binding(payee, attemptId), core)?.let {
                PaykitUsdtVerified(it.recipient, it.amount, it.timestamp.toLong())
            }
        }
}
