package to.bitkit.ui.sheets

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.screens.scanner.QrScanningScreen
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.viewmodels.AppViewModel

@Composable
fun QrScanningSheet(
    sheet: Sheet.QrScanner,
    appViewModel: AppViewModel,
) {
    Content(
        isPubkyScan = sheet.isPubkyScan,
        readsNearby = sheet.readsNearby,
        onBack = if (sheet.showBackButton) {
            { appViewModel.hideScannerSheet() }
        } else {
            null
        },
        onScanSuccess = { data, isNearby ->
            if (appViewModel.currentSheet.value === sheet && appViewModel.contactScan.value == null) {
                appViewModel.onScannerSheetResult(data, suppressQuickPay = isNearby)
            }
        },
    )
}

@Composable
private fun Content(
    isPubkyScan: Boolean,
    readsNearby: Boolean,
    onBack: (() -> Unit)?,
    onScanSuccess: (String, Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .sheetHeight()
    ) {
        QrScanningScreen(
            isPubkyScan = isPubkyScan,
            readsNearby = readsNearby,
            onScanSuccess = { payload -> payload.text?.let { onScanSuccess(it, payload.isNearby) } },
            onBack = onBack,
        )
    }
}
