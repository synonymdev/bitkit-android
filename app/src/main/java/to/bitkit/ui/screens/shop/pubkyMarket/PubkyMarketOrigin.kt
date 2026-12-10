package to.bitkit.ui.screens.shop.pubkyMarket

import to.bitkit.env.Env
import java.net.URI

/** Root host of the Pubky App, which serves Pubky Market. */
internal const val PUBKY_APP_ROOT_HOST = "pubky.app"

/** Query parameter that asks the Market to open on one category. */
internal const val PUBKY_MARKET_CATEGORY_PARAM = "category"

internal fun isPubkyMarketHost(host: String?): Boolean {
    val normalized = host?.lowercase()?.trim('.') ?: return false
    return normalized == PUBKY_APP_ROOT_HOST || normalized.endsWith(".$PUBKY_APP_ROOT_HOST")
}

internal fun pubkyMarketUrl(categoryId: String?, baseUrl: String = Env.pubkyMarketUrl): String =
    if (categoryId.isNullOrBlank()) baseUrl else "$baseUrl?$PUBKY_MARKET_CATEGORY_PARAM=$categoryId"

/** The host that answers [Env.pubkyStagingAuth], when [baseUrl] is the staging Market. */
internal fun pubkyMarketStagingHost(baseUrl: String = Env.pubkyMarketUrl): String? =
    baseUrl.takeIf { it == Env.PUBKY_MARKET_STAGING_URL }?.let { runCatching { URI(it).host }.getOrNull() }

internal data class BasicAuthCredentials(val username: String, val password: String)

internal fun parseBasicAuth(value: String?): BasicAuthCredentials? {
    val separator = value?.indexOf(':') ?: return null
    if (separator <= 0) return null
    return BasicAuthCredentials(value.substring(0, separator), value.substring(separator + 1))
}
