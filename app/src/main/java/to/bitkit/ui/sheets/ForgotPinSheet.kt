package to.bitkit.ui.sheets

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import to.bitkit.R
import to.bitkit.ui.components.BottomSheet
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.ResetWalletDescription
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForgotPinSheet(
    isChannelMigrationPending: suspend () -> Boolean,
    onDismiss: () -> Unit,
    onResetClick: () -> Unit,
) {
    val pending by produceState<Boolean?>(null) { value = isChannelMigrationPending() }
    BottomSheet(onDismissRequest = onDismiss) {
        Content(
            isChannelMigrationPending = pending,
            onBackClick = onDismiss,
            onResetClick = {
                onDismiss()
                onResetClick()
            },
        )
    }
}

@Composable
private fun Content(
    isChannelMigrationPending: Boolean?,
    modifier: Modifier = Modifier,
    onBackClick: (() -> Unit)? = null,
    onResetClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .fillMaxWidth()
            .sheetHeight(isModal = true)
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        SheetTopBar(
            titleText = stringResource(R.string.security__pin_forgot_title),
            onBack = onBackClick,
        )
        VerticalSpacer(16.dp)

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.weight(1f)
        ) {
            ResetWalletDescription(
                description = stringResource(R.string.security__pin_forgot_text),
                isChannelMigrationPending = isChannelMigrationPending == true,
                modifier = Modifier.testTag("ForgotPIN")
            )

            Image(
                painter = painterResource(R.drawable.restore),
                contentDescription = null,
                modifier = Modifier
                    .width(256.dp)
                    .weight(1f)
            )
        }

        PrimaryButton(
            text = stringResource(R.string.security__pin_forgot_reset),
            enabled = isChannelMigrationPending != null,
            onClick = onResetClick,
        )

        VerticalSpacer(16.dp)
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                isChannelMigrationPending = false,
                onBackClick = {},
                onResetClick = {},
            )
        }
    }
}
