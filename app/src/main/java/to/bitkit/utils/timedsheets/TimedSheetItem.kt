package to.bitkit.utils.timedsheets

import to.bitkit.ui.components.TimedSheetType

interface TimedSheetItem {
    val type: TimedSheetType
    val priority: Int

    /** Whether it shows again each time [shouldShow] says so. The others show once until the app starts anew. */
    val canShowAgain: Boolean get() = false

    suspend fun shouldShow(): Boolean
    suspend fun onShown()
    suspend fun onDismissed()
}
