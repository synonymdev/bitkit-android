package to.bitkit.onchain

import com.synonym.bitkitcore.OnchainAddressType
import com.synonym.bitkitcore.OnchainBroadcastKind
import com.synonym.bitkitcore.OnchainBroadcastState
import com.synonym.bitkitcore.OnchainFeeRate
import com.synonym.bitkitcore.OnchainKeychainKind
import com.synonym.bitkitcore.OnchainOutPoint
import com.synonym.bitkitcore.OnchainPendingBroadcast
import com.synonym.bitkitcore.OnchainRebroadcastResult
import com.synonym.bitkitcore.OnchainSendResult
import com.synonym.bitkitcore.OnchainWalletAccount
import com.synonym.bitkitcore.OnchainWalletException
import com.synonym.bitkitcore.OnchainWalletInterface
import com.synonym.bitkitcore.OnchainWalletStatus
import com.synonym.bitkitcore.OnchainWalletTransaction
import com.synonym.bitkitcore.OnchainWalletUtxo
import kotlinx.coroutines.yield
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import com.synonym.bitkitcore.PreparedOnchainSend as CorePrepared

/** The lists and builders of a wallet. Every other call of the wallet is not expected. */
internal class FakeCoreWallet(
    unused: OnchainWalletInterface = mock(),
) : OnchainWalletInterface by unused {
    var rows = listOf<OnchainPendingBroadcast>()
    var listed = listOf<OnchainWalletTransaction>()
    var spendable = listOf<OnchainOutpoint>()

    /** The coins of [spendable] on the change keychain. */
    var change = setOf<OnchainOutpoint>()
    var rowsError: Throwable? = null
    var listError: Throwable? = null
    var listReads = 0

    /** Runs at the end of a read of [rows] or [listed], before its answer is given. */
    var onRead: (String) -> Unit = {}
    val built = mutableListOf<String>()
    var send: (ULong, ULong, List<OnchainOutPoint>?) -> CorePrepared = { _, _, _ -> error("no send") }
    var sendAll: (String, ULong, List<OnchainOutPoint>?) -> CorePrepared = { _, _, _ -> error("no send all") }
    var bump: (String, ULong) -> CorePrepared = { _, _ -> error("no bump") }

    val rebroadcasts = mutableListOf<String>()
    var rebroadcast: (String) -> OnchainRebroadcastResult = { error("no rebroadcast") }

    /** As bitkit-core: a prepared send holds its coins until it is cancelled, and no other is built from them. */
    var holdsCoins = false
    val held = mutableSetOf<OnchainOutPoint>()

    private fun holding(utxos: List<OnchainOutPoint>?, build: () -> CorePrepared): CorePrepared {
        if (!holdsCoins) return build()
        if (utxos.orEmpty().any { it in held }) throw OnchainWalletException.UtxoNotSpendable()
        val prepared = build()
        val coins = prepared.inputs().toSet()
        held += coins
        whenever { prepared.cancel() }.doSuspendableAnswer {
            yield()
            held -= coins
        }
        return prepared
    }

    var tipHeight = 100u
    var tipHash: () -> String = { "tip" }

    override suspend fun status() = OnchainWalletStatus(tipHeight, tipHash(), 1uL, "electrum")

    override suspend fun listPendingBroadcasts(): List<OnchainPendingBroadcast> {
        rowsError?.let { throw it }
        return rows.also { onRead("rows") }
    }

    override suspend fun listTransactions(): List<OnchainWalletTransaction> {
        listReads++
        listError?.let { throw it }
        return listed.also { onRead("listed") }
    }

    override suspend fun listSpendableOutputs(): List<OnchainWalletUtxo> = spendable.map { coin ->
        OnchainWalletUtxo(
            txid = coin.txid,
            vout = coin.vout,
            valueSats = 1_000uL,
            address = "address of ${coin.txid.take(2)}:${coin.vout}",
            account = OnchainWalletAccount(OnchainAddressType.NATIVE_SEGWIT, 0u),
            keychain = if (coin in change) OnchainKeychainKind.INTERNAL else OnchainKeychainKind.EXTERNAL,
            derivationIndex = 0u,
            isConfirmed = true,
            confirmationHeight = 1u,
        )
    }

    override suspend fun prepareSendToAddress(
        address: String,
        amountSats: ULong,
        feeRate: OnchainFeeRate,
        utxosToSpend: List<OnchainOutPoint>?,
    ): CorePrepared {
        built += "send $address $amountSats ${feeRate.satPerKwu} ${utxosToSpend?.size}"
        return holding(utxosToSpend) { send(amountSats, feeRate.satPerKwu, utxosToSpend) }
    }

    override suspend fun prepareSendAllToAddress(
        address: String,
        feeRate: OnchainFeeRate,
        utxosToSpend: List<OnchainOutPoint>?,
    ): CorePrepared {
        built += "all $address ${feeRate.satPerKwu} ${utxosToSpend?.size}"
        return holding(utxosToSpend) { sendAll(address, feeRate.satPerKwu, utxosToSpend) }
    }

    override suspend fun rebroadcastTransaction(txid: String): OnchainRebroadcastResult {
        rebroadcasts += txid
        return rebroadcast(txid)
    }

    override suspend fun prepareBumpFeeByRbf(txid: String, feeRate: OnchainFeeRate): CorePrepared {
        built += "bump $txid ${feeRate.satPerKwu}"
        return bump(txid, feeRate.satPerKwu)
    }
}

internal fun corePrepared(
    txid: String,
    inputs: List<OnchainOutpoint>,
    amountSats: ULong = 1_000uL,
    feeSats: ULong = 141uL,
    weight: ULong = 564uL,
    broadcast: suspend () -> OnchainSendResult = { OnchainSendResult.Accepted(txid, feeSats) },
): CorePrepared = mock<CorePrepared>().also {
    whenever(it.txid()).thenReturn(txid)
    whenever(it.inputs()).thenReturn(inputs.map { coin -> OnchainOutPoint(coin.txid, coin.vout) })
    whenever(it.recipientAmountSats()).thenReturn(amountSats)
    whenever(it.miningFeeSats()).thenReturn(feeSats)
    whenever(it.weightUnits()).thenReturn(weight)
    whenever { it.broadcast() }.doSuspendableAnswer { broadcast() }
}

internal fun coreRow(
    txid: String,
    state: OnchainBroadcastState,
    replaces: String? = null,
    kind: OnchainBroadcastKind = OnchainBroadcastKind.SEND,
    feeSats: ULong = 141uL,
) = OnchainPendingBroadcast(
    txid = txid,
    state = state,
    kind = kind,
    feeSats = feeSats,
    replacesTxid = replaces,
    createdAt = 0uL,
    lastAttemptAt = 0uL,
    attempts = 1u,
)

internal fun coreTx(txid: String, height: UInt? = null, feeSats: ULong? = null) = OnchainWalletTransaction(
    txid = txid,
    amountSats = -1_000,
    feeSats = feeSats,
    isConfirmed = height != null,
    confirmationHeight = height,
    confirmationBlockHash = null,
    confirmationTime = null,
    firstSeen = null,
    lastSeen = null,
)
