package to.bitkit.models

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** The wallet backup as the released version 3.2.1 reads it. It never changes: a backup it cannot read is a fault. */
@Serializable
internal data class ReleasedWalletBackup(
    val version: Int = 1,
    val createdAt: Long,
    val transfers: List<Transfer>,
    val privatePaykitHighestReservedReceiveIndexByAddressType: Map<String, Int>? = null,
    val publicPaykitLegacyAddresses: List<String>? = null,
    val paykitSdkBackupState: String? = null,
    val watchOnlyAccounts: List<WatchOnlyAccount>? = null,
    val watchOnlyAccountAllocationState: AllocationState? = null,
    val usdtWallet: String? = null,
    val paykitPaymentState: PaymentState? = null,
) {
    @Suppress("unused")
    enum class TransferType { TO_SPENDING, TO_SAVINGS, MANUAL_SETUP, FORCE_CLOSE, COOP_CLOSE, SPARK_EXIT }

    @Serializable
    data class Transfer(
        val id: String,
        val type: TransferType,
        val amountSats: Long,
        val channelId: String? = null,
        val fundingTxId: String? = null,
        val lspOrderId: String? = null,
        val isSettled: Boolean = false,
        val createdAt: Long,
        val settledAt: Long? = null,
        val claimableAtHeight: Int? = null,
        val txTotalSats: Long? = null,
        val preTransferOnchainSats: Long? = null,
    )

    @Suppress("unused")
    @Serializable
    enum class SetupState {
        @SerialName("pendingDelivery")
        PendingDelivery,

        @SerialName("authorizing")
        Authorizing,

        @SerialName("active")
        Active,
    }

    @Serializable
    data class WatchOnlyAccount(
        val id: String,
        val walletIndex: Int,
        val accountIndex: Int,
        val addressType: String,
        val xpub: String,
        val requestFingerprint: String,
        val createdAt: Long,
        val name: String,
        val isTrackingEnabled: Boolean,
        val setupState: SetupState,
    )

    @Serializable
    data class AllocationState(
        val highestAccountIndexByWallet: Map<String, Int> = emptyMap(),
        val pendingAccountIndexByRequest: Map<String, Int> = emptyMap(),
    )

    @Serializable
    data class RequestId(
        val paymentRequestId: String,
        val counterparty: String,
        val billingPeriodStartsAt: String? = null,
    )

    @Serializable
    data class BillingPeriod(val startsAt: String, val endsAt: String)

    @Serializable
    data class SubscriptionId(val paymentRequestId: String, val counterparty: String)

    @Serializable
    data class Acceptance(val id: SubscriptionId, val acceptedAt: String)

    @Serializable
    data class Subscription(val acceptances: List<Acceptance>, val presentedProposalIds: Set<SubscriptionId>)

    @Serializable
    data class PaymentState(
        val subscriptions: Map<String, Subscription>,
        val pendingProofs: List<Proof>,
        val activeOnchainAttempt: OnchainAttempt? = null,
        val usdt: Usdt? = null,
        val acceptedOneTimeRequests: Map<String, Set<RequestId>>? = null,
        val allowances: Map<String, Allowances>? = null,
        val sentReceipts: Map<String, Set<String>>? = null,
    )

    @Serializable
    data class Proof(
        val identity: String,
        val requestId: RequestId,
        val paymentEndpointIdentifier: String,
        val paymentAppId: String = "",
        val kind: String,
        val paymentStarted: Boolean,
        val paymentIdentifier: String? = null,
        val proofData: String? = null,
        val conversionQuoteId: String? = null,
        val billingPeriod: BillingPeriod? = null,
        val onchainAddress: String? = null,
        val onchainAmountSats: ULong? = null,
        val onchainWalletId: String? = null,
        val onchainMatchingTransactionIdsBeforeAttempt: Set<String>,
        val onchainAcceptanceVerified: Boolean = false,
        val hardwareSignedTransaction: String? = null,
        val hardwareMiningFeeSats: ULong? = null,
        val hardwareFeeRate: ULong? = null,
        val hardwareTotalSpent: ULong? = null,
        val hardwareDispatchAttempted: Boolean? = null,
        val privatePaymentListVersion: ULong? = null,
        val previousPrivatePaymentListVersion: ULong? = null,
        val allowanceId: String? = null,
        val sparkWithdrawal: Boolean = false,
    )

    @Serializable
    data class OnchainAttempt(
        val version: Int = 1,
        val wallet: Wallet,
        val attemptId: String,
        val requestId: RequestId? = null,
        val orderId: String? = null,
        val payerIdentity: String? = null,
        val address: String,
        val amountSats: String,
        val isMaxAmount: Boolean,
        val status: String,
        val txid: String? = null,
        val rejectionReason: String? = null,
        val originalInputs: List<Input>? = null,
        val candidateTxids: List<String> = emptyList(),
        val feeRateSatsPerVByte: String,
        val candidateFeeRates: Map<String, String>? = null,
        val candidateMiningFees: Map<String, String>? = null,
        val followup: Followup? = null,
        val transfer: OrderTransfer? = null,
        val sparkFunding: Boolean? = null,
    )

    @Serializable
    data class Wallet(val kind: String = "software", val network: String, val binding: String, val sourceIndex: String)

    @Serializable
    data class Input(val txid: String, val vout: String)

    @Serializable
    data class Followup(
        val feeSats: String,
        val tags: List<String>,
        val contact: JsonElement? = null,
        val createdAtMillis: String,
        val channelId: String? = null,
    )

    @Serializable
    data class OrderTransfer(
        val txTotalSats: String,
        val preTransferOnchainSats: String,
        val originalOrderClientBalanceSats: String,
        val originalOrderFeeSats: String,
    )

    @Serializable
    data class Usdt(val attempts: List<UsdtAttempt>, val receipts: List<UsdtReceipt>)

    @Serializable
    data class UsdtAttempt(
        val quoteId: String,
        val wallet: String,
        val identity: String,
        val contact: String,
        val requestId: RequestId? = null,
        val binding: JsonElement? = null,
        val billingPeriod: BillingPeriod? = null,
        val proof: UsdtProof? = null,
        val proofQueued: Boolean = false,
        val paymentStarted: Boolean = false,
    )

    @Serializable
    data class UsdtProof(
        val type: String,
        @SerialName("chain_id") val chainId: String,
        @SerialName("transaction_hash") val transactionHash: String,
        @SerialName("receipt_log_index") val receiptLogIndex: String,
        val signature: String,
    )

    @Serializable
    data class UsdtReceipt(
        val wallet: String,
        val identity: String,
        val requestId: RequestId,
        val paymentId: String,
        val proofEventId: String,
        val verified: Boolean,
        val transferId: String,
        val amountAtomic: ULong,
        val receivedAtMillis: Long,
        val underpaid: Boolean,
        val afterExpiry: Boolean,
        val beforeRequest: Boolean = false,
    )

    @Serializable
    data class Allowances(
        val groups: List<Group> = emptyList(),
        val journal: List<JournalEntry> = emptyList(),
        val autoPaidSatsByAllowance: Map<String, ULong> = emptyMap(),
        val autoPaidRequestIds: Set<RequestId> = emptySet(),
        val presentedProposalIds: Set<String> = emptySet(),
        val unannouncedOfferIds: Set<String> = emptySet(),
        val notifiedRequestIds: Set<String> = emptySet(),
        val lastTrustedTime: String? = null,
        val ledgerRevisionFloor: ULong? = null,
        val automaticSpends: List<AutomaticSpend> = emptyList(),
        val endedAllowanceIds: Set<String> = emptySet(),
    )

    @Serializable
    data class AutomaticSpend(
        val attemptId: String,
        val counterparty: String,
        val allowanceId: String,
        val amountSats: ULong,
        val admittedAt: String,
    )

    @Serializable
    data class Group(
        val id: String,
        val counterparty: String,
        val limits: Limits,
        val allowanceIds: List<String>,
        val createdAt: String,
    )

    @Serializable
    data class Limits(
        val perPaymentUsd: String,
        val monthlyUsd: String,
        val perPaymentSats: ULong,
        val monthlySats: ULong,
    )

    @Serializable
    data class JournalEntry(
        val attemptId: String,
        val isAutomatic: Boolean,
        val requestId: RequestId,
        val allowanceId: String? = null,
        val amountSats: ULong,
        val paymentEndpointIdentifier: String,
        val paymentHash: String? = null,
        val onchainAddress: String? = null,
        val transactionId: String? = null,
        val stage: String,
        val createdAt: String,
        val paymentListVersion: ULong? = null,
        val previousPaymentListVersion: ULong? = null,
    )
}
