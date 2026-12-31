package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import to.bitkit.ext.runSuspendCatching
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.OnchainSendReviewInterruptedError
import to.bitkit.utils.AppError
import kotlin.time.Instant

enum class OnchainKeychain { RECEIVE, CHANGE }

data class OnchainAccount(val addressType: AddressType, val accountIndex: UInt = 0u)

data class OnchainBalance(val totalSats: ULong, val spendableSats: ULong)

data class OnchainAddress(val address: String, val index: UInt, val keychain: OnchainKeychain)

@Serializable
data class OnchainOutpoint(val txid: String, val vout: UInt)

data class OnchainUtxo(val outpoint: OnchainOutpoint, val valueSats: ULong, val isConfirmed: Boolean = false)

enum class OnchainCoinSelection { BRANCH_AND_BOUND, LARGEST_FIRST, OLDEST_FIRST, SINGLE_RANDOM_DRAW }

sealed interface OnchainSendOutcome {
    val txid: String

    data class Accepted(
        override val txid: String,
        val amountSats: ULong? = null,
        val feeSats: ULong? = null,
    ) : OnchainSendOutcome

    /** Refused by ldk-node while an earlier delivery stays possible. The core wallet never returns it. */
    data class Rejected(override val txid: String, val reason: String) : OnchainSendOutcome

    /**
     * [refusal] is the server's answer when it refused a transaction that went out before. An earlier copy can still
     * confirm, so that is no proof that nothing was sent.
     */
    data class Unknown(
        override val txid: String,
        val feeSats: ULong? = null,
        val refusal: String? = null,
    ) : OnchainSendOutcome
}

/**
 * A row of the wallet's broadcast records, [txid] and [replacesTxid] in lower case. It names no address, amount or
 * recipient.
 */
data class OnchainPendingBroadcastEntry(
    val txid: String,
    val state: State,
    val kind: Kind,
    val feeSats: ULong,
    val replacesTxid: String?,
    val createdAt: Instant,
) {
    /** `DROPPED`: two syncs did not find it. Its coins are spendable again, and another node can still hold it. */
    enum class State { UNKNOWN, ACCEPTED, DROPPED }
    enum class Kind { SEND, SEND_ALL, FEE_BUMP, CPFP }
}

/** The answer to a transaction that was sent again unchanged. No value says that no node has it. */
sealed interface OnchainRebroadcastOutcome {
    data object Accepted : OnchainRebroadcastOutcome
    data object Unknown : OnchainRebroadcastOutcome
    data class Refused(val reason: String) : OnchainRebroadcastOutcome
}

/** What the wallet tells of an attempt's transactions. No value says that nothing was sent. */
sealed interface OnchainBroadcastStatus {
    /** [txid] is the payment, in a block when [isConfirmed]; [feeSats] is null when the wallet cannot tell its fee. */
    data class Accepted(
        val txid: String,
        val feeSats: ULong?,
        val isConfirmed: Boolean = false,
    ) : OnchainBroadcastStatus

    /** A transaction was handed over and has no outcome yet. */
    data object Unknown : OnchainBroadcastStatus

    /** Every transaction left the network's view; each can still come back. */
    data object Dropped : OnchainBroadcastStatus

    /** The wallet has no record of at least one transaction and lists none. */
    data object Unlisted : OnchainBroadcastStatus
}

/** A confirmed transaction that spends a coin; [feeSats] is null when it cannot be told. */
data class OnchainSpender(val txid: String, val feeSats: ULong?, val outputs: List<Output>) {
    /** [vout] is its number in the transaction, null when that is not known. */
    data class Output(val address: String?, val sats: ULong, val vout: UInt? = null)

    /** What the transaction pays to [address] in all, or null when no output pays it. */
    fun paidSats(address: String): ULong? = outputs
        .filter { it.address != null && sameOnchainAddress(it.address, address) }
        .takeIf { it.isNotEmpty() }
        ?.sumOf { it.sats }
}

private val BECH32_PREFIXES = listOf("bc1", "tb1", "bcrt1")

/** Bech32 addresses are the same in either case; every other address is compared as written. */
internal fun sameOnchainAddress(first: String, second: String): Boolean {
    val isBech32 = BECH32_PREFIXES.any { first.startsWith(it, ignoreCase = true) }
    return first.equals(second, ignoreCase = isBech32)
}

/** A send of everything as it would be built now. It holds no coins. */
data class OnchainSendAllQuote(
    val feeSats: ULong,
    val recipientAmountSats: ULong,
    val leftOutInputs: UInt,
    val leftOutSats: ULong,
)

data class OnchainPreparedReceipt(
    val txid: String,
    val inputs: List<OnchainOutpoint>,
    val address: String,
    val amountSats: ULong,
    val feeRateSatsPerVByte: ULong? = null,
    val miningFeeSats: ULong? = null,
    /** On a retry that pays another amount than the newest version of the payment: what that one pays. */
    val insteadOfSats: ULong? = null,
    /** On a retry of a payment whose newest version pays an amount nothing tells: this one has to be agreed to anew. */
    val isAmountUnchecked: Boolean = false,
)

/**
 * Nothing was sent. The one signal for it, thrown inside the dispatch block: the handle refused before the wallet's
 * broadcast was entered, or the core wallet answered that it refused the only copy, or its broadcast threw and a
 * read right after it on the same open wallet finds neither a broadcast record nor the transaction. For a dropped
 * transaction that is sent again it speaks of that call only: the earlier copy stays in the journal.
 */
internal class PreparedOnchainSendRefused(cause: Throwable) : AppError(cause)

/** The server refused the only copy of a transaction, and the wallet no longer holds it. */
class OnchainSendRefusedByServer(val reason: String) : AppError("The network refused the transaction: $reason")

/** One native prepared transaction; its direct submission is cached even if it fails. */
class PreparedOnchainSend(
    val receipt: OnchainPreparedReceipt,
    private val isCurrent: () -> Boolean = { true },
    private val discard: () -> Unit = {},
    private val awaitFreed: suspend () -> Unit = {},
    private val submit: suspend (beforeDispatch: suspend () -> Unit) -> OnchainSendOutcome,
) {
    private val mutex = Mutex()

    @Volatile
    private var result: Result<OnchainSendOutcome>? = null

    @Volatile
    private var isEntered = false

    @Volatile
    private var isReleased = false

    /** Whether the node and wallet that signed this transaction can still submit it. */
    val isUsable: Boolean get() = !isReleased && isCurrent()

    /**
     * Frees the coins of a send that was never submitted, while its wallet can still cancel it. A send whose
     * broadcast was entered is never released: its outcome may be unknown.
     */
    fun release() {
        val outcome = result
        val neverSent = if (outcome == null) !isEntered else outcome.exceptionOrNull() is PreparedOnchainSendRefused
        if (isReleased || !neverSent) return
        isReleased = true
        discard()
    }

    /** [release], and waits until the wallet has freed the coins, so that they can be prepared again. */
    suspend fun releaseAndWait() {
        release()
        if (isReleased) awaitFreed()
    }

    suspend fun broadcast(beforeDispatch: suspend () -> Unit = {}): OnchainSendOutcome = withContext(NonCancellable) {
        mutex.withLock {
            if (isReleased) throw PreparedOnchainSendRefused(OnchainSendReviewInterruptedError())
            isEntered = true
            val cached = result ?: runSuspendCatching { submit(beforeDispatch) }.also { result = it }
            cached.getOrThrow()
        }
    }
}

/** What the send journal needs of a wallet. Amounts are in sats and fee rates in whole sat/vB. */
interface OnchainSendWallet {
    /** Spends [utxos] exactly when given. [walletIndex] is the wallet the journal admitted the send on. */
    suspend fun prepareSend(
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ): PreparedOnchainSend

    suspend fun prepareSendAll(
        address: String,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ): PreparedOnchainSend

    /**
     * The same payment again at [satsPerVByte]: it conflicts with every transaction the attempt holds. When the newest
     * one was dropped and [satsPerVByte] is its own rate, it is that transaction, sent again unchanged.
     */
    suspend fun prepareRetry(attempt: OnchainSendAttempt, satsPerVByte: ULong, deadline: Instant?): PreparedOnchainSend

    /** Spends the attempt's original coins back to the wallet, so none of its transactions can confirm. */
    suspend fun prepareCancel(attempt: OnchainSendAttempt): PreparedOnchainSend

    /** The same with the original coins that can still be spent, and no other. At most one of the two can confirm. */
    suspend fun prepareCancelWithRemainingCoins(attempt: OnchainSendAttempt): PreparedOnchainSend

    /**
     * The original coins that are missing, when the ones that are left can cancel the attempt, else null: the wallet
     * knows none of its transactions, knows what each of them spends, and each shares a coin with those that are left.
     * With [syncsFirst] it answers from a fresh view, and fails when it cannot sync.
     */
    suspend fun missingCoins(attempt: OnchainSendAttempt, syncsFirst: Boolean): Set<OnchainOutpoint>?

    suspend fun broadcastStatus(txids: List<String>): OnchainBroadcastStatus

    /** After a sync: the wallet lists none of the attempt's transactions and still knows its coins' parents. */
    suspend fun candidatesNeverReachedNetwork(attempt: OnchainSendAttempt): Boolean

    /**
     * A confirmed transaction outside [notIn] that spends one of [coins], or null when none can be named or its
     * outputs cannot be read. A coin that is only missing from the spendable coins names none.
     */
    suspend fun confirmedSpender(coins: List<OnchainOutpoint>, notIn: List<String>): OnchainSpender?

    /**
     * Whether a coin that every transaction of the attempt spends can never come back, because the transaction that
     * paid it lost its own coin to another one that is six blocks deep. Then none of the attempt's can confirm.
     */
    suspend fun isCoinGone(attempt: OnchainSendAttempt): Boolean
}

/**
 * A transaction in the wallet's list.
 *
 * @property height The height of its block, 0 while unconfirmed.
 * @property netSats What the loaded accounts received minus what they spent. A transaction this wallet made is below
 * 0, also one to itself, as it pays the fee. One that was built with other parties and brings the wallet more than it
 * takes is not: no version of Bitkit makes one.
 */
data class OnchainListing(val height: UInt, val netSats: Long)

/** What a main address type is needed for. [UNKNOWN] counts as needed. */
enum class OnchainTypeUse { NONE, COINS, OPEN_PAYMENT, UNKNOWN }

/**
 * The look at the address types that are off, once their scan is complete and its events are applied.
 *
 * @property types The types that were loaded for it.
 * @property listed See [OnchainBackend.listedTransactions].
 * @property startedAtMs When their loading began.
 */
data class OnchainTypeLook(val types: Set<AddressType>, val listed: Map<String, OnchainListing>, val startedAtMs: Long)

/** The app's on-chain wallet. Amounts are in sats and fee rates in sat/vB. Failures reach the caller as thrown. */
@Suppress("TooManyFunctions")
interface OnchainBackend : OnchainSendWallet {
    suspend fun balance(): OnchainBalance
    suspend fun balance(account: OnchainAccount): OnchainBalance

    /** Asks the Electrum server, so it also answers for addresses the wallet does not hold. */
    suspend fun addressBalanceSats(address: String): ULong

    /**
     * The highest receive index of each address type up to which the wallet's last sync asked for every address.
     * Empty when it owes a sync or a scan, so that what it knows may be incomplete.
     */
    suspend fun watchedReceiveIndexes(): Map<AddressType, UInt> = emptyMap()

    /**
     * A new receive address of [account], or of the primary address type when it is null. One that [isForContact] is
     * refused while it is the last one the wallet has to give before a scan.
     */
    suspend fun newAddress(account: OnchainAccount? = null, isForContact: Boolean = false): OnchainAddress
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

    /**
     * The transactions the wallet lists, by txid in lower case. Null while the activities do not have all of them, as
     * during a sync.
     */
    suspend fun listedTransactions(): Map<String, OnchainListing>? = null

    /** See [OnchainWalletFloors.isTypeLookOwed]. While it is, the net amounts of the list can miss a type. */
    suspend fun isTypeLookOwed(): Boolean = false

    /** The look at the address types that are off, when it can be ended. See [OnchainWalletFloors.isTypeLookOwed]. */
    suspend fun typeLook(): OnchainTypeLook? = null

    /** Takes the types [unused] away and writes that the look was taken. False when one of them has coins by now. */
    suspend fun endTypeLook(unused: Set<AddressType>): Boolean = false

    /** Remembers that the user has to be told of [types]. To be called before the look turns them on. */
    suspend fun addTypesToTell(types: Set<AddressType>) = Unit

    /** The types a look that has ended turned on and the user was not told of. */
    suspend fun typesToTell(): Set<AddressType> = emptySet()
    suspend fun toldTypes(types: Set<AddressType>) = Unit

    suspend fun spendableOutputs(): List<OnchainUtxo>

    /** Selects among [from], or among every spendable output when it is null. */
    suspend fun selectUtxos(
        targetSats: ULong,
        satsPerVByte: ULong,
        algorithm: OnchainCoinSelection,
        from: List<OnchainOutpoint>?,
    ): List<OnchainUtxo>

    suspend fun totalFee(address: String, amountSats: ULong, satsPerVByte: ULong, utxos: List<OnchainOutpoint>?): ULong

    /** What a send of everything, of [utxos] when given, would pay and cost now. */
    suspend fun quoteSendAll(address: String, satsPerVByte: ULong, utxos: List<OnchainOutpoint>?): OnchainSendAllQuote

    /** The fee rate in sat/vB, rounded up, that a child of [parentTxid] must pay for both to confirm soon. */
    suspend fun cpfpFeeRate(parentTxid: String): ULong

    /** [cpfpFeeRate] for both to pay [targetSatsPerVByte] together, without a question to the server. */
    suspend fun cpfpFeeRateForTarget(parentTxid: String, targetSatsPerVByte: ULong): ULong

    /** The wallet's broadcast records, oldest first. */
    suspend fun pendingBroadcasts(): List<OnchainPendingBroadcastEntry>

    /**
     * Sends the transaction [txid] again unchanged, only ever after a tap. From then on its entry is `UNKNOWN` unless
     * the server accepts it, and its coins count as spent. Throws when it was not handed over.
     */
    suspend fun rebroadcast(txid: String): OnchainRebroadcastOutcome

    /** A transaction that replaces [txid] at [satsPerVByte]. Its fee is the whole fee, not what it adds. */
    suspend fun prepareBumpFeeByRbf(txid: String, satsPerVByte: ULong): PreparedOnchainSend

    /** A child that spends what [txid] pays the wallet to a change address of the wallet, at [satsPerVByte]. */
    suspend fun prepareAccelerateByCpfp(txid: String, satsPerVByte: ULong): PreparedOnchainSend

    /** Sends [prepared] once [handOn] has saved its id. Throws when nothing was sent. */
    suspend fun sendBoost(
        prepared: PreparedOnchainSend,
        handOn: suspend (txid: String) -> OnchainHandedOn,
    ): OnchainSendOutcome

    /** What the wallet's transaction [txid] pays in fees, null when the wallet cannot tell. */
    suspend fun feePaidBy(txid: String): ULong?
}
