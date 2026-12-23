package to.bitkit.ui.utils

import android.content.Context
import com.synonym.paykit.AppApprovalOutcome
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.ui.shared.toast.ToastEventBus

/** Tells the user how the approval of an app ended, or that Bitkit is still finishing it. */
suspend fun AppApprovalOutcome.showToast(context: Context) = when (this) {
    AppApprovalOutcome.COMPLETED -> ToastEventBus.send(
        type = Toast.ToastType.SUCCESS,
        title = context.getString(R.string.profile__auth_approval_success),
        waitsForUnlock = true,
    )

    AppApprovalOutcome.PENDING -> ToastEventBus.send(
        type = Toast.ToastType.INFO,
        title = context.getString(R.string.profile__auth_approval_authorizing),
        description = context.getString(R.string.profile__auth_approval_service_finishing),
        waitsForUnlock = true,
    )

    AppApprovalOutcome.UNCONFIRMED -> ToastEventBus.send(
        type = Toast.ToastType.WARNING,
        title = context.getString(R.string.profile__auth_approval_service_unconfirmed_title),
        description = context.getString(R.string.profile__auth_approval_service_unconfirmed),
        visibilityTime = Toast.VISIBILITY_TIME_LONG,
        waitsForUnlock = true,
    )

    AppApprovalOutcome.DROPPED -> ToastEventBus.send(
        type = Toast.ToastType.ERROR,
        title = context.getString(R.string.profile__auth_error_title),
        description = context.getString(R.string.profile__auth_approval_service_sign_in_again),
        waitsForUnlock = true,
    )
}
