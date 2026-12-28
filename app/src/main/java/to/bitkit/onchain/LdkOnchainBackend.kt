package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.CoinSelectionAlgorithm
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.SpendableUtxo
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.safe
import to.bitkit.repositories.OnchainSendAbandonSyncError
import to.bitkit.repositories.OnchainSendAttempt
import to.bitkit.repositories.isOnchainSyncAfter
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.LightningService
import to.bitkit.services.toBitkitAddressType
import to.bitkit.utils.AppError
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

/**
 * The on-chain wallet of ldk-node. Every call forwards to [LightningService], which keeps its queueing and its waits,
 * and every failure passes through as [LightningService] threw it.
 */
@OptIn(ExperimentalTime::class)
@Singleton
@Suppress("TooManyFunctions")
class LdkOnchainBackend @Inject constructor(
    private val lightningService: LightningService,
) : OnchainBackend {
    // For the sync a cancel asks for, which ignores cancellation and must not hold the caller past its limit.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ldk-node's events do not say what a transaction replaced: the app records it.
    override val linksReplacements = false

    override suspend fun balance(): OnchainBalance {
        val balances = lightningService.balances ?: throw AppError("Balances not available")
        return OnchainBalance(balances.totalOnchainBalanceSats, balances.spendableOnchainBalanceSats)
    }

    override suspend fun balance(account: OnchainAccount): OnchainBalance {
        val balance = lightningService.getBalanceForAddressType(account.firstAccountType())
        return OnchainBalance(balance.totalSats, balance.spendableSats)
    }

    override suspend fun addressBalanceSats(address: String): ULong = lightningService.getAddressBalance(address)

    override suspend fun newAddress(account: OnchainAccount?, isForContact: Boolean): OnchainAddress {
        val info = when (account) {
            null -> lightningService.newAddressInfo()
            else -> lightningService.newAddressInfoForType(account.firstAccountType())
        }
        return info.toOnchainAddress(OnchainKeychain.RECEIVE)
    }

    override suspend fun addressAt(account: OnchainAccount, keychain: OnchainKeychain, index: UInt): OnchainAddress {
        require(keychain == OnchainKeychain.RECEIVE) { "Only receive addresses are looked up by index" }
        return lightningService.addressInfoForType(account.firstAccountType(), index.toInt()).toOnchainAddress(keychain)
    }

    override suspend fun addresses(
        account: OnchainAccount,
        keychain: OnchainKeychain,
        start: UInt,
        count: UInt,
    ): List<OnchainAddress> = lightningService.addressInfosForType(
        addressType = account.addressType,
        isChange = keychain == OnchainKeychain.CHANGE,
        startIndex = start.toInt(),
        count = count.toInt(),
        accountIndex = account.accountIndex,
    ).map { it.toOnchainAddress(keychain) }

    override suspend fun revealReceiveAddresses(account: OnchainAccount, toIndex: UInt) =
        lightningService.revealReceiveAddresses(toIndex.toInt(), account.firstAccountType())

    override suspend fun monitoredAddressTypes(): List<AddressType> = lightningService.listMonitoredAddressTypes()

    override suspend fun setPrimaryAddressType(type: AddressType) = lightningService.setPrimaryAddressType(type)

    override suspend fun addMonitoredAddressType(type: AddressType) = lightningService.addAddressTypeToMonitor(type)

    override suspend fun removeMonitoredAddressType(type: AddressType) =
        lightningService.removeAddressTypeFromMonitor(type)

    override suspend fun accounts(): List<OnchainAccount> = lightningService.listOnchainWalletAccounts()
        .map { OnchainAccount(it.addressType.toBitkitAddressType(), it.accountIndex) }

    override suspend fun spendableOutputs(): List<OnchainUtxo> =
        lightningService.listSpendableOutputs().getOrThrow().map { it.toOnchainUtxo() }

    override suspend fun selectUtxos(
        targetSats: ULong,
        satsPerVByte: ULong,
        algorithm: OnchainCoinSelection,
        from: List<OnchainOutpoint>?,
    ): List<OnchainUtxo> = lightningService.selectUtxosWithAlgorithm(
        targetAmountSats = targetSats,
        satsPerVByte = satsPerVByte,
        algorithm = algorithm.toLdkAlgorithm(),
        utxos = from?.map { it.toLdkUtxo() },
    ).getOrThrow().map { it.toOnchainUtxo() }

    override suspend fun totalFee(
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
    ): ULong = lightningService.calculateTotalFee(
        address = address,
        amountSats = amountSats,
        satsPerVByte = satsPerVByte,
        utxosToSpend = utxos?.map { it.toLdkUtxo() },
    )

    /** ldk-node leaves no coin out of a send of everything, and estimates it only for the whole wallet. */
    override suspend fun quoteSendAll(
        address: String,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
    ): OnchainSendAllQuote {
        require(utxos == null) { "ldk-node sends everything from the whole wallet" }
        val fee = lightningService.estimateSendAllFee(address, satsPerVByte)
        val spendable = lightningService.balances?.spendableOnchainBalanceSats ?: 0uL
        return OnchainSendAllQuote(
            feeSats = fee,
            recipientAmountSats = spendable.safe() - fee.safe(),
            leftOutInputs = 0u,
            leftOutSats = 0uL,
        )
    }

    override suspend fun cpfpFeeRate(parentTxid: String): ULong =
        lightningService.calculateCpfpFeeRate(parentTxid, urgent = true).toSatPerVbCeil()

    // The node has rates of its own for a server without an estimate
    override suspend fun cpfpFeeRateForTarget(parentTxid: String, targetSatsPerVByte: ULong): ULong =
        cpfpFeeRate(parentTxid)

    override suspend fun prepareSend(
        address: String,
        amountSats: ULong,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ): PreparedOnchainSend =
        lightningService.prepareOnchainSend(address, amountSats, satsPerVByte, utxos, false, walletIndex, deadline)

    /** [utxos] must be null: ldk-node sends everything from the whole wallet and keeps its reserve. */
    override suspend fun prepareSendAll(
        address: String,
        satsPerVByte: ULong,
        utxos: List<OnchainOutpoint>?,
        walletIndex: Int,
        deadline: Instant?,
    ): PreparedOnchainSend {
        require(utxos == null) { "ldk-node sends everything from the whole wallet" }
        return lightningService.prepareOnchainSend(address, 0uL, satsPerVByte, null, true, walletIndex, deadline)
    }

    /** The same amount from exactly the original coins. The saved coins are never replaced from a fresh list. */
    override suspend fun prepareRetry(
        attempt: OnchainSendAttempt,
        satsPerVByte: ULong,
        deadline: Instant?,
    ): PreparedOnchainSend = lightningService.prepareOnchainSend(
        attempt.address,
        attempt.amountSats,
        satsPerVByte,
        requireNotNull(attempt.originalInputs),
        false,
        attempt.walletIndex,
        deadline,
    )

    override suspend fun prepareCancel(attempt: OnchainSendAttempt): PreparedOnchainSend =
        lightningService.prepareRelease(attempt)

    override suspend fun bumpFeeByRbf(txid: String, satsPerVByte: ULong): OnchainSendOutcome =
        OnchainSendOutcome.Accepted(lightningService.bumpFeeByRbf(txid, satsPerVByte))

    override suspend fun accelerateByCpfp(txid: String, satsPerVByte: ULong, destination: String?): OnchainSendOutcome =
        OnchainSendOutcome.Accepted(lightningService.accelerateByCpfp(txid, satsPerVByte, destination))

    /** Accepted when the node knows the only transaction or a confirmed one, with its fee when it can be told. */
    override suspend fun broadcastStatus(txids: List<String>): OnchainBroadcastStatus =
        lightningService.onchainBroadcastStatus(txids)

    /** Syncs the on-chain wallet, then checks that none of the attempt's candidates reached the mempool or chain. */
    override suspend fun candidatesNeverReachedNetwork(attempt: OnchainSendAttempt): Boolean =
        candidatesNeverReachedNetwork(attempt, ABANDON_SYNC_TIMEOUT)

    suspend fun candidatesNeverReachedNetwork(attempt: OnchainSendAttempt, timeout: Duration): Boolean {
        // The requested sync runs after any sync already in flight, one at a time, so its success proves a
        // fresh view. Failing that, an on-chain sync that finishes later than the one read here also counts.
        val previousSync = lightningService.status?.latestOnchainWalletSyncTimestamp ?: 0uL
        // The sync blocks and ignores cancellation, so it runs apart and the wait keeps its limit.
        val requestedSyncSucceeded = AtomicBoolean(false)
        scope.launch { if (runSuspendCatching { lightningService.sync() }.isSuccess) requestedSyncSucceeded.set(true) }
        withTimeoutOrNull(timeout) {
            while (true) {
                val latestSync = lightningService.status?.latestOnchainWalletSyncTimestamp
                if (isOnchainSyncAfter(latestSync, previousSync, requestedSyncSucceeded.get())) break
                delay(500.milliseconds)
            }
        } ?: throw OnchainSendAbandonSyncError()
        return lightningService.walletKnowsNoCandidate(attempt)
    }

    override suspend fun confirmedSpender(coins: List<OnchainOutpoint>, notIn: List<String>): OnchainSpender? =
        lightningService.confirmedOnchainSpender(coins, notIn)

    private fun OnchainAccount.firstAccountType(): AddressType {
        require(accountIndex == 0u) { "Only the first account of an address type is served here" }
        return addressType
    }
}

/** ldk-node reads only the outpoint of a coin it is handed and looks its value up in the wallet. */
internal fun OnchainOutpoint.toLdkUtxo() = SpendableUtxo(OutPoint(txid, vout), 0uL)

internal fun SpendableUtxo.toOnchainUtxo() = OnchainUtxo(OnchainOutpoint(outpoint.txid, outpoint.vout), valueSats)

internal fun OnchainCoinSelection.toLdkAlgorithm(): CoinSelectionAlgorithm = when (this) {
    OnchainCoinSelection.BRANCH_AND_BOUND -> CoinSelectionAlgorithm.BRANCH_AND_BOUND
    OnchainCoinSelection.LARGEST_FIRST -> CoinSelectionAlgorithm.LARGEST_FIRST
    OnchainCoinSelection.OLDEST_FIRST -> CoinSelectionAlgorithm.OLDEST_FIRST
    OnchainCoinSelection.SINGLE_RANDOM_DRAW -> CoinSelectionAlgorithm.SINGLE_RANDOM_DRAW
}

private fun AddressDerivationInfo.toOnchainAddress(keychain: OnchainKeychain) =
    OnchainAddress(address, index.toUInt(), keychain)

private val ABANDON_SYNC_TIMEOUT = 30.seconds
