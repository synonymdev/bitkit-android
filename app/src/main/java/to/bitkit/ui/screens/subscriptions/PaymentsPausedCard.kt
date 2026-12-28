package to.bitkit.ui.screens.subscriptions

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

/** Says that payments are paused, with the [action] that lets them go on when there is one. */
@Composable
internal fun PaymentsPausedCard(
    title: String,
    descriptions: ImmutableList<String>,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Colors.Gray6)
            .padding(16.dp)
    ) {
        BodyMSB(text = title)
        descriptions.forEach {
            VerticalSpacer(4.dp)
            BodyS(text = it, color = Colors.White64)
        }
        action?.let {
            VerticalSpacer(16.dp)
            it()
        }
    }
}

/** The card above a list of payments while another phone goes on with them, or null. */
@Composable
internal fun walletPausedCard(viewModel: WalletPausedViewModel = hiltViewModel()): (@Composable () -> Unit)? {
    val isPaused by viewModel.isPaused.collectAsStateWithLifecycle()
    val isWorking by viewModel.isWorking.collectAsStateWithLifecycle()
    if (!isPaused) return null
    return { WalletPausedCard(isWorking = isWorking, onClickUseThisPhone = viewModel::onClickUseThisPhone) }
}

/** What takes the place of a list's spinner while the wallet couldn't open, or null. */
@Composable
internal fun walletUnreached(viewModel: WalletUnreachedViewModel = hiltViewModel()): (@Composable () -> Unit)? {
    val isUnreached by viewModel.isUnreached.collectAsStateWithLifecycle()
    val isWorking by viewModel.isWorking.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    DisposableEffect(viewModel) {
        onDispose { if (activity?.isChangingConfigurations != true) viewModel.stopWalletRetry() }
    }
    if (!isUnreached) return null
    return { WalletUnreached(isWorking = isWorking, onClickTryAgain = viewModel::onClickTryAgain) }
}

/** Whether an empty list shows [walletUnreached] too, as Ring ended the session of the open wallet. */
@Composable
internal fun isWalletCutOff(viewModel: WalletUnreachedViewModel = hiltViewModel()): Boolean {
    val isCutOff by viewModel.isCutOff.collectAsStateWithLifecycle()
    return isCutOff
}

/**
 * What a tab shows until its list is there: a spinner, or [walletUnreached] in its place, below the [walletPausedCard]
 * if there is one.
 */
@Composable
internal fun ListLoading(
    testTag: String,
    topPadding: Dp,
    modifier: Modifier = Modifier,
    walletPausedCard: (@Composable () -> Unit)? = null,
    walletUnreached: (@Composable () -> Unit)? = null,
) {
    Column(modifier = modifier.padding(start = 16.dp, top = topPadding, end = 16.dp)) {
        walletPausedCard?.invoke()
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            if (walletUnreached == null) {
                GradientCircularProgressIndicator(modifier = Modifier.size(24.dp).testTag(testTag))
            } else {
                walletUnreached()
            }
        }
    }
}

@Composable
internal fun WalletPausedCard(isWorking: Boolean, onClickUseThisPhone: () -> Unit) {
    PaymentsPausedCard(
        title = stringResource(R.string.subscriptions__phone_paused_title),
        descriptions = persistentListOf(stringResource(R.string.subscriptions__phone_paused_description)),
        modifier = Modifier.testTag("WalletPaused")
    ) {
        SecondaryButton(
            text = stringResource(R.string.subscriptions__phone_paused_use),
            onClick = onClickUseThisPhone,
            isLoading = isWorking,
            size = ButtonSize.Small,
            testTag = "WalletPausedUseThisPhone",
        )
    }
}

@Composable
internal fun WalletUnreached(isWorking: Boolean, onClickTryAgain: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .padding(horizontal = 16.dp)
            .testTag("WalletUnreached")
    ) {
        BodyM(
            text = stringResource(R.string.pubky_auth__identity_unavailable_desc),
            color = Colors.White64,
            textAlign = TextAlign.Center,
        )
        VerticalSpacer(16.dp)
        SecondaryButton(
            text = stringResource(R.string.common__try_again),
            onClick = onClickTryAgain,
            isLoading = isWorking,
            testTag = "WalletUnreachedTryAgain",
        )
    }
}

@Preview
@Composable
private fun Preview() {
    AppThemeSurface {
        WalletPausedCard(isWorking = false, onClickUseThisPhone = {})
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview2() {
    AppThemeSurface {
        ListLoading(
            testTag = "",
            topPadding = 0.dp,
            walletUnreached = { WalletUnreached(isWorking = false, onClickTryAgain = {}) },
        )
    }
}
