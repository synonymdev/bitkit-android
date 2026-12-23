package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import to.bitkit.BuildConfig
import to.bitkit.data.dto.AppUpdate
import to.bitkit.di.BgDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.AppUpdaterService
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.utils.Logger
import to.bitkit.utils.timedsheets.TimedSheetItem
import javax.inject.Inject

class AppUpdateTimedSheet @Inject constructor(
    private val appUpdaterService: AppUpdaterService,
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
) : TimedSheetItem {
    override val type = TimedSheetType.APP_UPDATE
    override val priority = 5

    override suspend fun shouldShow(): Boolean = withContext(bgDispatcher) {
        runSuspendCatching {
            val policy = appUpdaterService.getReleaseInfo().platforms.android
            policy.updateFor(BuildConfig.VERSION_CODE) == AppUpdate.OPTIONAL
        }.onFailure {
            Logger.warn("Failure fetching new releases", e = it, context = TAG)
        }.getOrDefault(false)
    }

    override suspend fun onShown() {
        Logger.debug("App update sheet shown", context = TAG)
    }

    override suspend fun onDismissed() {
        Logger.debug("App update sheet dismissed", context = TAG)
    }

    companion object {
        private const val TAG = "AppUpdateTimedSheet"
    }
}
