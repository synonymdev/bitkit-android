package to.bitkit.models

import com.synonym.bitkitcore.JadeNetwork
import com.synonym.bitkitcore.NetworkType
import com.synonym.bitkitcore.TrezorCoinType
import to.bitkit.utils.AppError
import com.synonym.bitkitcore.Network as BitkitCoreNetwork

/**
 * The bitcoin network the app runs on. Its names are part of storage paths, backup keys and saved records, so they
 * must not change.
 */
enum class Network { BITCOIN, TESTNET, SIGNET, REGTEST }

fun Network.networkUiText(): String = when (this) {
    Network.BITCOIN -> "Mainnet"
    Network.TESTNET -> "Testnet"
    Network.SIGNET -> "Signet"
    Network.REGTEST -> "Regtest"
}

fun Network.toTrezorCoinType(): TrezorCoinType = when (this) {
    Network.BITCOIN -> TrezorCoinType.BITCOIN
    Network.TESTNET -> TrezorCoinType.TESTNET
    Network.SIGNET -> TrezorCoinType.SIGNET
    Network.REGTEST -> TrezorCoinType.REGTEST
}

/** Jade has no signet; its regtest is named "localtest" on the wire and is mapped by bitkit-core. */
fun Network.toJadeNetwork(): JadeNetwork = when (this) {
    Network.BITCOIN -> JadeNetwork.MAINNET
    Network.TESTNET -> JadeNetwork.TESTNET
    Network.REGTEST -> JadeNetwork.REGTEST
    Network.SIGNET -> throw AppError("Signet is not supported by Jade")
}

fun Network.toCoreNetwork(): BitkitCoreNetwork = when (this) {
    Network.BITCOIN -> BitkitCoreNetwork.BITCOIN
    Network.TESTNET -> BitkitCoreNetwork.TESTNET
    Network.SIGNET -> BitkitCoreNetwork.SIGNET
    Network.REGTEST -> BitkitCoreNetwork.REGTEST
}

fun Network.toCoreNetworkType(): NetworkType = when (this) {
    Network.BITCOIN -> NetworkType.BITCOIN
    Network.TESTNET -> NetworkType.TESTNET
    Network.SIGNET -> NetworkType.SIGNET
    Network.REGTEST -> NetworkType.REGTEST
}

fun NetworkType.toNetwork(): Network = when (this) {
    NetworkType.BITCOIN -> Network.BITCOIN
    NetworkType.TESTNET -> Network.TESTNET
    NetworkType.SIGNET -> Network.SIGNET
    NetworkType.REGTEST -> Network.REGTEST
}

fun BitkitCoreNetwork.toTrezorCoinType(): TrezorCoinType = when (this) {
    BitkitCoreNetwork.BITCOIN -> TrezorCoinType.BITCOIN
    BitkitCoreNetwork.TESTNET -> TrezorCoinType.TESTNET
    BitkitCoreNetwork.TESTNET4 -> TrezorCoinType.TESTNET
    BitkitCoreNetwork.SIGNET -> TrezorCoinType.SIGNET
    BitkitCoreNetwork.REGTEST -> TrezorCoinType.REGTEST
}
