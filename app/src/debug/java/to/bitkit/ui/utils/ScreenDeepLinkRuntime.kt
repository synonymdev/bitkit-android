package to.bitkit.ui.utils

import android.net.Uri
import androidx.navigation.NavDeepLink
import androidx.navigation.navDeepLink
import kotlinx.serialization.serializerOrNull
import to.bitkit.ui.Routes
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.screens.wallets.receive.ReceiveRoute
import to.bitkit.ui.sheets.BackupRoute
import to.bitkit.ui.sheets.SendRoute
import to.bitkit.ui.sheets.WidgetsRoute
import to.bitkit.ui.sheets.hardware.HardwareRoute
import kotlin.reflect.KClass

internal object ScreenDeepLinkRuntime {
    val isEnabled = true

    val sheetIds: Set<String> get() = FAMILIES.keys + STANDALONE.keys

    // Navigation serializers retain the original route name even when R8 renames the class.
    fun routeName(route: KClass<*>): String? =
        serializerOrNull(route.java)?.descriptor?.serialName?.substringAfterLast('.')

    fun <T : Routes.DeepLinkable> linksFor(route: KClass<T>): List<NavDeepLink> {
        val basePath = ScreenDeepLinks.basePath(route) ?: return emptyList()
        return listOf(navDeepLink(route = route, basePath = basePath) {})
    }

    fun sheetFor(uri: Uri): Sheet? {
        if (!ScreenDeepLinks.isScreenDeepLink(uri)) return null

        val segments = uri.pathSegments.orEmpty()
        if (segments.isEmpty() || segments.size > 2) return null

        val id = segments.first().lowercase()
        val child = segments.getOrElse(1) { "" }

        FAMILIES[id]?.let { return it(child) }
        return if (child.isEmpty()) STANDALONE[id] else null
    }
}

// Sheets themselves are not serializable navigation routes. Keep their public paths explicit.
private val FAMILIES: Map<String, (String) -> Sheet?> = mapOf(
    "send" to { path -> SendRoute.fromDeepLink(path)?.let { Sheet.Send(it) } },
    "receive" to { path -> ReceiveRoute.fromDeepLink(path)?.let { Sheet.Receive(it) } },
    "backup" to { path -> BackupRoute.fromDeepLink(path)?.let { Sheet.Backup(it) } },
    "widgets" to { path -> WidgetsRoute.fromDeepLink(path)?.let { Sheet.Widgets(it) } },
    "hardware" to { path -> HardwareRoute.fromDeepLink(path)?.let { Sheet.Hardware(it) } },
)

private val STANDALONE: Map<String, Sheet> = mapOf(
    "activity-date-range-selector" to Sheet.ActivityDateRangeSelector,
    "activity-tag-selector" to Sheet.ActivityTagSelector,
    "qr-scanner" to Sheet.QrScanner(readsNearby = true),
)
