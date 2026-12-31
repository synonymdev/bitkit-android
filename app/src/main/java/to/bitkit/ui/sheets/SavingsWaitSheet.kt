package to.bitkit.ui.sheets

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import to.bitkit.R
import to.bitkit.onchain.OnchainWait
import to.bitkit.onchain.refusalText
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SyncNodeVariant
import to.bitkit.ui.components.SyncNodeView
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface

/** A payment waits for savings that catch up. [isLong] says why. */
@Composable
fun SavingsWaitSheet(
    isLong: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val variant = SyncNodeVariant.BITCOIN
    Column(
        modifier = modifier
            .fillMaxWidth()
            .sheetHeight()
            .gradientBackground()
            .navigationBarsPadding()
            .testTag("SavingsWait")
    ) {
        SheetTopBar(titleText = stringResource(R.string.wallet__send_bitcoin))
        SyncNodeView(
            variant = variant,
            text = if (isLong) {
                LocalContext.current.refusalText("", OnchainWait.CATCHING_UP)
            } else {
                stringResource(variant.textRes)
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        )
        VerticalSpacer(16.dp)
        SecondaryButton(
            text = stringResource(R.string.common__close),
            onClick = onClose,
            modifier = Modifier
                .padding(horizontal = 16.dp)
                .testTag("SavingsWaitClose")
        )
        VerticalSpacer(16.dp)
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        BottomSheetPreview {
            SavingsWaitSheet(isLong = true, onClose = {})
        }
    }
}
