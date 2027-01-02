package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.OnchainSendReviewInterruptedError
import to.bitkit.utils.AppError

enum class OnchainKeychain { RECEIVE, CHANGE }

data class OnchainAccount(val addressType: AddressType, val accountIndex: UInt = 0u)

data class OnchainBalance(val totalSats: ULong, val spendableSats: ULong)

data class OnchainAddress(val address: String, val index: UInt, val keychain: OnchainKeychain)

@Serializable
data class OnchainOutpoint(val txid: String, val vout: UInt)

data class OnchainUtxo(val outpoint: OnchainOutpoint, val valueSats: ULong)

enum class OnchainCoinSelection { BRANCH_AND_BOUND, LARGEST_FIRST, OLDEST_FIRST, SINGLE_RANDOM_DRAW }

sealed interface OnchainSendOutcome {
    val txid: String

    data class Accepted(override val txid: String, val amountSats: ULong? = null) : OnchainSendOutcome
    data class Rejected(override val txid: String, val reason: String) : OnchainSendOutcome
    data class Unknown(override val txid: String) : OnchainSendOutcome
}

data class OnchainPreparedReceipt(
    val txid: String,
    val inputs: List<OnchainOutpoint>,
    val address: String,
    val amountSats: ULong,
    val feeRateSatsPerVByte: ULong? = null,
    val miningFeeSats: ULong? = null,
)

/** The prepared native handle refused this invocation before calling native broadcast. */
internal class PreparedOnchainSendRefused(cause: Throwable) : AppError(cause)

/** One native prepared transaction; its direct submission is cached even if it fails. */
class PreparedOnchainSend(
    val receipt: OnchainPreparedReceipt,
    private val isCurrent: () -> Boolean = { true },
    private val discard: () -> Unit = {},
    private val submit: suspend (beforeDispatch: suspend () -> Unit) -> OnchainSendOutcome,
) {
    private val mutex = Mutex()
    private var result: Result<OnchainSendOutcome>? = null

    @Volatile
    private var isReleased = false

    /** Whether the node and wallet that signed this transaction can still submit it. */
    val isUsable: Boolean get() = !isReleased && isCurrent()

    /** Drops the native transaction of a send that was never submitted, while its node can still cancel it. */
    fun release() {
        isReleased = true
        discard()
    }

    suspend fun broadcast(beforeDispatch: suspend () -> Unit = {}): OnchainSendOutcome = withContext(NonCancellable) {
        mutex.withLock {
            if (isReleased) throw PreparedOnchainSendRefused(OnchainSendReviewInterruptedError())
            val cached = result ?: runSuspendCatching { submit(beforeDispatch) }.also { result = it }
            cached.getOrThrow()
        }
    }
}

/** The app's on-chain wallet. Amounts are in sats and fee rates in sat/vB. Failures reach the caller as thrown. */
@Suppress("TooManyFunctions")
interface OnchainBackend {
    suspend fun balance(): OnchainBalance
    suspend fun balance(account: OnchainAccount): OnchainBalance

    /** Asks the Electrum server, so it also answers for addresses the wallet does not hold. */
    suspend fun addressBalanceSats(address: String): ULong

    /** A new receive address of [account], or of the primary address type when it is null. */
    suspend fun newAddress(account: OnchainAccount? = null): OnchainAddress
    suspend fun addressAt(account: OnchainAccount, keychain: OnchainKeychain, index: UInt): OnchainAddress
    suspend fun addresses(
        account: OnchainAccount,
        keychain: OnchainKeychain,
        start: UInt,
        count: UInt,
    ): List<OnchainAddress>

    suspend fun revealReceiveAddresses(account: OnchainAccount, toIndex: UInt)

    suspend fun monitoredAddressTypes(): List<AddressType>
    suspend fun setPrimaryAddressType(type: AddressType)
    suspend fun addMonitoredAddressType(type: AddressType)
    suspend fun removeMonitoredAddressType(type: AddressType)
    suspend fun accounts(): List<OnchainAccount>

    suspend fun spendableOutputs(): List<OnchainUtxo>

    /** Selects among [from], or among every spendable output when it is null. */
    suspend fun selectUtxos(
        targetSats: ULong,
        satsPerVByte: ULong,
        algorithm: OnchainCoinSelection,
        from: List<OnchainOutpoint>?,
    ): List<OnchainUtxo>

    suspend fun totalFee(address: String, amountSats: ULong, satsPerVByte: ULong, utxos: List<OnchainOutpoint>?): ULong
    suspend fun sendAllFee(address: String, satsPerVByte: ULong): ULong

    /** The fee rate in sat/vB, rounded up, that a child of [parentTxid] must pay for both to confirm. */
    suspend fun cpfpFeeRate(parentTxid: String, urgent: Boolean): ULong

    /** Returns the txid of the replacement. */
    suspend fun bumpFeeByRbf(txid: String, satsPerVByte: ULong): String

    /** Returns the txid of the child. */
    suspend fun accelerateByCpfp(txid: String, satsPerVByte: ULong?, destination: String?): String
}
