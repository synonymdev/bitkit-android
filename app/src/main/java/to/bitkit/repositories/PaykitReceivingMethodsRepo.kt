package to.bitkit.repositories

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import to.bitkit.models.MethodId
import javax.inject.Inject
import javax.inject.Singleton

/** The ways this wallet can be paid now, as the endpoint identifiers a request or subscription accepts. */
@Singleton
class PaykitReceivingMethodsRepo @Inject constructor(
    private val lightningRepo: LightningRepo,
    usdtPreferencesRepo: UsdtPreferencesRepo,
) {
    val paykitReceivingMethods: Flow<List<String>> = combine(
        usdtPreferencesRepo.enabled,
        lightningRepo.lightningState,
    ) { isUsdtEnabled, _ -> acceptedPaymentEndpointIdentifiers(isUsdtEnabled) }

    private fun acceptedPaymentEndpointIdentifiers(isUsdtEnabled: Boolean): List<String> = buildList {
        if (isUsdtEnabled) add(MethodId.UsdtArbitrum.rawValue)
        if (lightningRepo.canReceive()) add(MethodId.Bolt11.rawValue)
        addAll(MethodId.entries.filter { it.isOnchain }.map(MethodId::rawValue))
    }
}
