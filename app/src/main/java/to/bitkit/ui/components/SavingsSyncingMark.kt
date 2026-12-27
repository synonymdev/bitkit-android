package to.bitkit.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import to.bitkit.R

/** Beside the savings amount while it can still change, because the on-chain wallet looks for earlier payments. */
@Composable
fun SavingsSyncingMark(modifier: Modifier = Modifier) {
    val description = stringResource(R.string.wallet__balance_updating)
    GradientCircularProgressIndicator(
        modifier = modifier
            .size(16.dp)
            .semantics { contentDescription = description }
            .testTag("SavingsSyncing")
    )
}
