package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import org.lightningdevkit.ldknode.CoinSelectionAlgorithm
import org.lightningdevkit.ldknode.OutPoint
import org.lightningdevkit.ldknode.SpendableUtxo
import to.bitkit.services.AddressDerivationInfo
import to.bitkit.services.LightningService
import to.bitkit.services.toBitkitAddressType
import to.bitkit.utils.AppError
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The on-chain wallet of ldk-node. Every call forwards to [LightningService], which keeps its queueing and its waits,
 * and every failure passes through as [LightningService] threw it.
 */
@Singleton
class LdkOnchainBackend @Inject constructor(
    private val lightningService: LightningService,
) : OnchainBackend {
    override suspend fun balance(): OnchainBalance {
        val balances = lightningService.balances ?: throw AppError("Balances not available")
        return OnchainBalance(balances.totalOnchainBalanceSats, balances.spendableOnchainBalanceSats)
    }

    override suspend fun balance(account: OnchainAccount): OnchainBalance {
        val balance = lightningService.getBalanceForAddressType(account.firstAccountType())
        return OnchainBalance(balance.totalSats, balance.spendableSats)
    }

    override suspend fun addressBalanceSats(address: String): ULong = lightningService.getAddressBalance(address)

    override suspend fun newAddress(account: OnchainAccount?): OnchainAddress {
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

    override suspend fun sendAllFee(address: String, satsPerVByte: ULong): ULong =
        lightningService.estimateSendAllFee(address, satsPerVByte)

    override suspend fun cpfpFeeRate(parentTxid: String, urgent: Boolean): ULong =
        lightningService.calculateCpfpFeeRate(parentTxid, urgent).toSatPerVbCeil()

    override suspend fun bumpFeeByRbf(txid: String, satsPerVByte: ULong): String =
        lightningService.bumpFeeByRbf(txid, satsPerVByte)

    override suspend fun accelerateByCpfp(txid: String, satsPerVByte: ULong?, destination: String?): String =
        lightningService.accelerateByCpfp(txid, satsPerVByte, destination)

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
