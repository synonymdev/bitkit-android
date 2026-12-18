package to.bitkit.ui.components

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import to.bitkit.R
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.theme.Colors

@Composable
internal fun ResetWalletDialog(
    isChannelMigrationPending: suspend () -> Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pending by produceState<Boolean?>(null) { value = isChannelMigrationPending() }
    AppAlertDialog(
        confirmEnabled = pending != null,
        title = stringResource(R.string.security__reset_dialog_title),
        confirmText = stringResource(R.string.security__reset_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        modifier = modifier
    ) {
        ResetWalletDescription(
            description = stringResource(R.string.security__reset_dialog_desc),
            isChannelMigrationPending = pending == true,
        )
    }
}

@Composable
internal fun ResetWalletDescription(
    description: String,
    isChannelMigrationPending: Boolean,
    modifier: Modifier = Modifier,
) {
    val text = if (isChannelMigrationPending) {
        val warning = stringResource(R.string.security__reset_dialog_channel_migration)
        "$description\n\n$warning"
    } else {
        description
    }
    BodyM(
        text = text,
        color = Colors.White64,
        modifier = modifier.verticalScroll(rememberScrollState())
    )
}
