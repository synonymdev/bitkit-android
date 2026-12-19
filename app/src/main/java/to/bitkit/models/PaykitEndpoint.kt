package to.bitkit.models

import org.lightningdevkit.ldknode.Network
import to.bitkit.env.Env

data class Endpoint(
    val methodId: MethodId,
    val value: String,
    val min: String? = null,
    val max: String? = null,
    val rawPayload: String,
    val appId: String? = null,
) {
    val paymentRequest: String
        get() = if (methodId == MethodId.UsdtArbitrum) PaykitUsdt.paymentUri(value) else value
}

enum class MethodId(
    private val fixedRawValue: String? = null,
    private val onchainEndpoint: String? = null,
    val isOnchain: Boolean = false,
    val isBitkitManaged: Boolean = false,
) {
    UsdtArbitrum(fixedRawValue = "usdt-arbitrum-address", isBitkitManaged = true),
    Bolt11(fixedRawValue = "btc-lightning-bolt11", isBitkitManaged = true),
    Lnurl(fixedRawValue = "btc-lightning-lnurl"),
    P2tr(onchainEndpoint = "p2tr", isOnchain = true, isBitkitManaged = true),
    P2wpkh(onchainEndpoint = "p2wpkh", isOnchain = true, isBitkitManaged = true),
    P2sh(onchainEndpoint = "p2sh", isOnchain = true, isBitkitManaged = true),
    P2pkh(onchainEndpoint = "p2pkh", isOnchain = true, isBitkitManaged = true),
    ;

    val rawValue: String
        get() = rawValueForNetwork(Env.network)

    fun rawValueForNetwork(network: Network): String {
        fixedRawValue?.let { return it }
        val endpoint = checkNotNull(onchainEndpoint)
        val rail = when (network) {
            Network.BITCOIN -> "bitcoin"
            Network.REGTEST -> "regtest"
            Network.TESTNET -> "testnet"
            Network.SIGNET -> "signet"
        }
        return "btc-$rail-$endpoint"
    }

    companion object {
        fun fromRawValue(
            value: String,
            network: Network = Env.network,
        ): MethodId? = entries.firstOrNull { it.rawValueForNetwork(network) == value }
    }
}
