package to.bitkit.onchain

import to.bitkit.repositories.OnchainSendAttempt
import kotlin.time.Instant

/** A wallet behind the send journal whose answers a test sets. It knows nothing until it is told. */
open class FakeOnchainSendWallet : OnchainSendWallet {
    var status: suspend (List<String>) -> OnchainBroadcastStatus = { OnchainBroadcastStatus.Unlisted }
    var spender: suspend (List<OnchainOutpoint>, List<String>) -> OnchainSpender? = { _, _ -> null }
    var coinGone: suspend (OnchainSendAttempt) -> Boolean = { false }
    var neverReachedNetwork: suspend (OnchainSendAttempt) -> Boolean = { true }
    var send: suspend (String, ULong, ULong, List<OnchainOutpoint>?) -> PreparedOnchainSend = { _, _, _, _ ->
        error("no send prepared")
    }
    var sendAll: suspend (String, ULong) -> PreparedOnchainSend = { _, _ -> error("no send of everything prepared") }
    var retry: suspend (OnchainSendAttempt, ULong, Instant?) -> PreparedOnchainSend = { _, _, _ ->
        error("no retry prepared")
    }
    var missing: suspend (OnchainSendAttempt) -> Set<OnchainOutpoint>? = { null }
    var cancelRemaining: suspend (OnchainSendAttempt) -> PreparedOnchainSend = { error("no cancel prepared") }
    var cancel: suspend (OnchainSendAttempt) -> PreparedOnchainSend = { error("no cancel prepared") }
    val statusReads = mutableListOf<List<String>>()

    override suspend fun prepareSend(
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ): PreparedOnchainSend = send(address, amountSats, satsPerVByte, utxos)

    override suspend fun prepareSendAll(
        address: String,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ): PreparedOnchainSend = sendAll(address, satsPerVByte)

    override suspend fun prepareRetry(
        attempt: OnchainSendAttempt,
        satsPerVByte: ULong,
        deadline: Instant?,
    ): PreparedOnchainSend = retry(attempt, satsPerVByte, deadline)

    override suspend fun prepareCancel(attempt: OnchainSendAttempt): PreparedOnchainSend = cancel(attempt)

    override suspend fun prepareCancelWithRemainingCoins(attempt: OnchainSendAttempt): PreparedOnchainSend =
        cancelRemaining(attempt)

    override suspend fun missingCoins(attempt: OnchainSendAttempt, syncsFirst: Boolean): Set<OnchainOutpoint>? =
        missing(attempt)

    override suspend fun broadcastStatus(txids: List<String>): OnchainBroadcastStatus {
        statusReads += txids
        return status(txids)
    }

    override suspend fun candidatesNeverReachedNetwork(attempt: OnchainSendAttempt): Boolean =
        neverReachedNetwork(attempt)

    override suspend fun confirmedSpender(coins: List<OnchainOutpoint>, notIn: List<String>): OnchainSpender? =
        spender(coins, notIn)

    override suspend fun isCoinGone(attempt: OnchainSendAttempt): Boolean = coinGone(attempt)
}
