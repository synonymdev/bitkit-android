package to.bitkit.ui.screens.contacts

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BottomSheet
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SheetSize
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent

/** Smallest height the Request or Pay illustration is shown at; below it the illustration is hidden. */
private val MIN_ILLUSTRATION_HEIGHT = 72.dp

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun RequestOrPaySheet(
    contact: PubkyProfile,
    isPayLoading: Boolean,
    canRequest: Boolean,
    onDismiss: () -> Unit,
    onPay: () -> Unit,
    onRequest: () -> Unit,
) {
    BottomSheet(onDismissRequest = onDismiss) {
        RequestOrPaySheetContent(
            contact = contact,
            isPayLoading = isPayLoading,
            canRequest = canRequest,
            onPay = onPay,
            onRequest = onRequest,
            modifier = Modifier.sheetHeight(SheetSize.MEDIUM, isModal = true)
        )
    }
}

@Composable
internal fun RequestOrPaySheetContent(
    contact: PubkyProfile,
    isPayLoading: Boolean,
    canRequest: Boolean,
    onPay: () -> Unit,
    onRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("RequestOrPaySheet")
    ) {
        SheetTopBar(titleText = stringResource(R.string.wallet__payment_request_or_pay))
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
            ) {
                BoxWithConstraints(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    if (maxHeight >= MIN_ILLUSTRATION_HEIGHT) {
                        Image(
                            painter = painterResource(R.drawable.coin_stack),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .sizeIn(maxWidth = 256.dp, maxHeight = 256.dp)
                                .aspectRatio(1f)
                        )
                    }
                }
                Display(
                    text = stringResource(R.string.wallet__payment_request_or_pay_headline)
                        .withAccent(accentColor = Colors.Purple),
                )
                VerticalSpacer(12.dp)
                BodyM(
                    text = stringResource(R.string.wallet__payment_request_or_pay_description, contact.name),
                    color = Colors.White64,
                )
            }
        }
        VerticalSpacer(24.dp)
        val payLabel = stringResource(R.string.wallet__payment_request_pay)
        val requestLabel = stringResource(R.string.wallet__payment_request_request)
        val textMeasurer = rememberTextMeasurer()
        val buttonStyle = MaterialTheme.typography.labelLarge
        val iconWidth = 16.dp + ButtonSize.Large.primaryGap
        val minimumButtonWidth = with(LocalDensity.current) {
            maxOf(
                textMeasurer.measure(payLabel, buttonStyle, softWrap = false).size.width.toDp() +
                    iconWidth + ButtonSize.Large.secondaryHorizontalPadding * 2,
                textMeasurer.measure(requestLabel, buttonStyle, softWrap = false).size.width.toDp() +
                    iconWidth + ButtonSize.Large.primaryHorizontalPadding * 2,
            )
        }
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                maxItemsInEachRow = if (maxWidth >= minimumButtonWidth * 2 + 16.dp) 2 else 1,
                modifier = Modifier.fillMaxWidth()
            ) {
                SecondaryButton(
                    text = payLabel,
                    onClick = onPay,
                    isLoading = isPayLoading,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_sent),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    testTag = "RequestOrPayPay",
                    modifier = Modifier.weight(1f)
                )
                PrimaryButton(
                    text = requestLabel,
                    onClick = onRequest,
                    enabled = canRequest && !isPayLoading,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_received),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("RequestOrPayRequest")
                )
            }
        }
        VerticalSpacer(16.dp)
    }
}
