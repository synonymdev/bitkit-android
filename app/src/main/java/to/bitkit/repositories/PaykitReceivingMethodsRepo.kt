package to.bitkit.repositories

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import to.bitkit.ext.calculateRemoteBalance
import to.bitkit.models.MethodId
import javax.inject.Inject
import javax.inject.Singleton

/** The ways this wallet can be paid now, as the endpoint identifiers a request or subscription accepts. */
@Singleton
class PaykitReceivingMethodsRepo @Inject constructor(
    private val lightningRepo: LightningRepo,
    usdtPreferencesRepo: UsdtPreferencesRepo,
    sparkRepo: SparkRepo,
) {
    // Spark receives without the node, so either of them can change whether Lightning can be received.
    val paykitReceivingMethods: Flow<List<String>> = combine(
        usdtPreferencesRepo.enabled,
        lightningRepo.lightningState,
        sparkRepo.state,
    ) { isUsdtEnabled, _, _ -> acceptedPaymentEndpointIdentifiers(isUsdtEnabled) }.distinctUntilChanged()

    /** The most the channels can take in over Lightning, as Receive holds an invoice to; null while Spark receives. */
    val lightningInboundSats: Flow<ULong?> = combine(lightningRepo.lightningState, sparkRepo.state) { state, _ ->
        if (lightningRepo.canReceiveWithSpark()) null else state.channels.calculateRemoteBalance()
    }.distinctUntilChanged()

    private fun acceptedPaymentEndpointIdentifiers(isUsdtEnabled: Boolean): List<String> = buildList {
        if (isUsdtEnabled) add(MethodId.UsdtArbitrum.rawValue)
        if (lightningRepo.canReceive()) add(MethodId.Bolt11.rawValue)
        addAll(MethodId.entries.filter { it.isOnchain }.map(MethodId::rawValue))
    }
}
