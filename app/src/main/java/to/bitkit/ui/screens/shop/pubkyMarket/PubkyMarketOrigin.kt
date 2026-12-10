package to.bitkit.ui.screens.shop.pubkyMarket

import android.content.Context
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.graphics.toArgb
import androidx.core.net.toUri
import to.bitkit.env.Env
import to.bitkit.ui.theme.Colors
import to.bitkit.utils.Logger

/** Query parameter that asks the Market to open on one category. */
internal const val PUBKY_MARKET_CATEGORY_PARAM = "category"

private const val TAG = "PubkyMarket"

internal fun pubkyMarketUrl(categoryId: String?, baseUrl: String = Env.pubkyMarketUrl): String =
    if (categoryId.isNullOrBlank()) baseUrl else "$baseUrl?$PUBKY_MARKET_CATEGORY_PARAM=$categoryId"

/**
 * Opens Pubky Market in an in-app browser tab (Custom Tab), or the default browser when none supports it.
 * The browser asks for the staging Pubky App's basic auth itself.
 */
internal fun openPubkyMarket(context: Context, categoryId: String?) {
    val toolbar = CustomTabColorSchemeParams.Builder().setToolbarColor(Colors.Black.toArgb()).build()
    val intent = CustomTabsIntent.Builder()
        .setShowTitle(true)
        .setColorScheme(CustomTabsIntent.COLOR_SCHEME_DARK)
        .setDefaultColorSchemeParams(toolbar)
        .build()
    runCatching { intent.launchUrl(context, pubkyMarketUrl(categoryId).toUri()) }
        .onFailure { Logger.warn("Failed to open Pubky Market", it, context = TAG) }
}
