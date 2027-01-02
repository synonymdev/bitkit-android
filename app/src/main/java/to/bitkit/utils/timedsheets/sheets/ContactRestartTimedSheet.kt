package to.bitkit.utils.timedsheets.sheets

import kotlinx.coroutines.flow.StateFlow
import to.bitkit.services.paykit.PaykitAccountLoss
import to.bitkit.ui.components.TimedSheetType
import to.bitkit.utils.timedsheets.TimedSheetItem
import javax.inject.Inject

/** Offers, once for each loss, to start contact payments again after their server lost the account. */
class ContactRestartTimedSheet @Inject constructor(
    private val accountLoss: PaykitAccountLoss,
) : TimedSheetItem {
    override val type = TimedSheetType.CONTACT_RESTART
    override val priority = type.priority

    // The server can lose the account a second time.
    override val canShowAgain = true

    /** For the sheet to be shown as soon as there is something to start again, and closed once nothing is. */
    val loss: StateFlow<PaykitAccountLoss.State> get() = accountLoss.offered

    override suspend fun shouldShow() = accountLoss.asksUser()

    override suspend fun onShown() = accountLoss.onUserAsked()

    override suspend fun onDismissed() = Unit
}
