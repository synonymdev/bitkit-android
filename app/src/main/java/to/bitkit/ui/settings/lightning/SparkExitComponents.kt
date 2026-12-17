package to.bitkit.ui.settings.lightning

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import to.bitkit.R
import to.bitkit.ext.ellipsisMiddle
import to.bitkit.models.BITCOIN_SYMBOL
import to.bitkit.models.PrimaryDisplay
import to.bitkit.models.Toast
import to.bitkit.models.formatToModernDisplay
import to.bitkit.repositories.SparkExitMath
import to.bitkit.repositories.SparkExitPartialFunding
import to.bitkit.repositories.SparkExitQuote
import to.bitkit.repositories.SparkExitRecord
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.CaptionB
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.rememberMoneyText
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.screens.wallets.activity.Section
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.util.screen
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.theme.TopBarGradient
import to.bitkit.ui.utils.copyToClipboard
import to.bitkit.ui.utils.getBlockExplorerUrl
import to.bitkit.ui.utils.withAccent
import to.bitkit.ui.utils.withAccentBoldBright
import to.bitkit.viewmodels.AppViewModel

/**
 * Opens the progress of an exit that started, from whichever exit screen shows: the start runs on when the user goes
 * back from Confirm meanwhile.
 */
@Composable
internal fun SparkExitStartedEffect(viewModel: SparkExitViewModel, onStarted: () -> Unit) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isStarted = uiState.isStarted
    LaunchedEffect(isStarted) {
        if (!isStarted) return@LaunchedEffect
        viewModel.onStartShown()
        onStarted()
    }
}

/** An amount as plain text for copy that names it, in the user's primary unit. */
@Composable
internal fun sparkExitAmountText(sats: ULong): String =
    rememberMoneyText(sats.toLong(), showSymbol = true)?.replace(Regex("</?accent>"), "") ?: sats.toString()

/**
 * An amount the user sends from another wallet, always in bitcoin: the exit needs it exact, which a fiat figure
 * converted at another wallet's rate is not.
 */
@Composable
internal fun sparkExitSendAmountText(sats: ULong): String =
    rememberMoneyText(sats.toLong(), unit = PrimaryDisplay.BITCOIN, showSymbol = true)
        ?.replace(Regex("</?accent>"), "")
        ?: "$BITCOIN_SYMBOL ${sats.formatToModernDisplay()}"

/** [sparkExitSendAmountText] marked as an inline accent. */
@Composable
internal fun sparkExitSendAmountAccent(sats: ULong): String = "<accent>${sparkExitSendAmountText(sats)}</accent>"

/** The amount marked as an inline accent, for a line drawn with [withAccentBoldBright] or [withAccentBoldRed]. */
@Composable
internal fun sparkExitAmountAccent(sats: ULong): String = "<accent>${sparkExitAmountText(sats)}</accent>"

/** Bold red accents for a red line: its amounts stand out in the same red, the only red of the theme. */
internal fun String.withAccentBoldRed() =
    withAccent(accentStyle = SpanStyle(color = Colors.Red, fontWeight = FontWeight.Bold))

/** A force transfer headline: its accent is yellow, the force transfer's colour on every one of its screens. */
internal fun String.withExitAccent() = withAccent(accentColor = Colors.Yellow)

private enum class SparkExitSlot { Bar, Content, Footer }

/**
 * A force transfer screen: its [content] scrolls behind the translucent, blurred top bar and its [footer] stays pinned
 * below. The bar grows with a wrapped title, so [content] gets its measured height as `topPadding` to start below it,
 * and the footer never rises above it in a short window.
 */
@Composable
internal fun SparkExitScreen(
    title: String,
    onBackClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = { DrawerNavIcon() },
    footer: @Composable ColumnScope.() -> Unit,
    content: @Composable BoxScope.(topPadding: Dp) -> Unit,
) {
    val hazeState = rememberHazeState()
    SubcomposeLayout(
        modifier = modifier.screen(
            insets = WindowInsets.systemBars.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
        )
    ) { constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val bar = subcompose(SparkExitSlot.Bar) {
            AppTopBar(
                titleText = title,
                onBackClick = onBackClick,
                actions = actions,
                modifier = Modifier
                    .hazeEffect(state = hazeState) {
                        mask = TopBarGradient
                    }
                    .background(TopBarGradient)
                    .windowInsetsPadding(WindowInsets.statusBars.only(WindowInsetsSides.Vertical))
            )
        }.map { it.measure(loose) }
        val barHeight = bar.maxOfOrNull { it.height } ?: 0

        // Pinned to the bottom, but never above the bar: in a window too short for both, it scrolls below the bar.
        val footerPlaceables = subcompose(SparkExitSlot.Footer) {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), content = footer)
        }.map { it.measure(loose.copy(maxHeight = (constraints.maxHeight - barHeight).coerceAtLeast(0))) }
        val footerHeight = footerPlaceables.maxOfOrNull { it.height } ?: 0
        val footerY = constraints.maxHeight - footerHeight

        val topPadding = barHeight.toDp()
        // The content is the blur's source: a sibling of the bar's hazeEffect, never its parent.
        val contentPlaceables = subcompose(SparkExitSlot.Content) {
            Box(modifier = Modifier.fillMaxSize().hazeSource(hazeState)) { content(topPadding) }
        }.map { it.measure(Constraints.fixed(constraints.maxWidth, footerY)) }

        layout(constraints.maxWidth, constraints.maxHeight) {
            contentPlaceables.forEach { it.placeRelative(0, 0) }
            footerPlaceables.forEach { it.placeRelative(0, footerY) }
            bar.forEach { it.placeRelative(0, 0) }
        }
    }
}

/** The caption heading a table of a force transfer screen. */
@Composable
internal fun SparkExitHeader(text: String, modifier: Modifier = Modifier) {
    Caption13Up(
        text = text,
        color = Colors.White64,
        modifier = modifier.padding(vertical = 16.dp)
    )
}

/** What the transfer moves, what the network takes and what reaches savings. */
@Composable
internal fun SparkExitQuoteRows(quote: SparkExitQuote) {
    Column {
        SparkExitHeader(stringResource(R.string.lightning__spark_exit__overview))
        SparkExitAmountRow(stringResource(R.string.lightning__spark_exit__amount), quote.exitSats)
        SparkExitAmountRow(stringResource(R.string.lightning__spark_exit__fees), quote.networkFeeSats)
        SparkExitAmountRow(stringResource(R.string.lightning__spark_exit__receive), quote.receiveSats)
    }
}

/** The emergency fees: one total, from savings or from another wallet. */
@Composable
internal fun SparkExitFeesRow(label: String, sats: ULong, modifier: Modifier = Modifier) {
    Column(modifier = modifier) {
        SparkExitHeader(stringResource(R.string.lightning__spark_exit__fees_header))
        SparkExitAmountRow(label, sats)
    }
}

@Composable
internal fun SparkExitAmountRow(label: String, sats: ULong, modifier: Modifier = Modifier) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .padding(vertical = 4.dp)
    ) {
        CaptionB(text = label, modifier = Modifier.weight(1f))
        // Always in bitcoin, with no exchange rate needed: the user may have to send exactly this amount.
        val amount = rememberMoneyText(sats.toLong(), unit = PrimaryDisplay.BITCOIN, showSymbol = true)
            ?: "<accent>$BITCOIN_SYMBOL</accent> ${sats.formatToModernDisplay()}"
        CaptionB(text = amount.withAccent(accentColor = Colors.White64))
    }
    HorizontalDivider()
}

/** The funding address to pay from another wallet, with its copy button and what arrived so far. */
@Composable
internal fun SparkExitFundingAddress(
    address: String,
    requiredSats: ULong,
    seenSats: ULong,
    modifier: Modifier = Modifier,
    partial: SparkExitPartialFunding? = SparkExitMath.partialFunding(seenSats, requiredSats),
) {
    val app = appViewModel
    val copied = stringResource(R.string.common__copied)
    Column(modifier = modifier.fillMaxWidth()) {
        SparkExitHeader(stringResource(R.string.lightning__spark_exit__send_to_address))
        VerticalSpacer(16.dp)
        CaptionB(
            text = address,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("SparkExitFundingAddress")
        )
        VerticalSpacer(16.dp)
        PrimaryButton(
            text = stringResource(R.string.lightning__spark_exit__copy_address),
            size = ButtonSize.Small,
            fullWidth = false,
            onClick = copyToClipboard(address) { app.toastCopied(copied, it) },
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_copy),
                    contentDescription = null,
                    tint = Colors.Yellow,
                    modifier = Modifier.size(16.dp)
                )
            },
            modifier = Modifier.testTag("SparkExitCopyAddress")
        )
        partial?.let {
            VerticalSpacer(16.dp)
            BodyS(
                text = stringResource(R.string.lightning__spark_exit__fund_partial)
                    .replace("{received}", sparkExitSendAmountAccent(it.receivedSats))
                    .replace("{required}", sparkExitSendAmountAccent(it.requiredSats))
                    .replace("{missing}", sparkExitSendAmountAccent(it.missingSats)).withAccentBoldBright(),
                color = Colors.White64,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("SparkExitFundingPartial")
            )
        }
    }
}

/** A line of progress with the transaction it is about, in the activity explore cell whose id copies on tap. */
@Composable
internal fun SparkExitTxNote(text: String?, txid: String, testTag: String) {
    val app = appViewModel
    val copied = stringResource(R.string.common__copied)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        text?.let { BodyS(text = it.withAccentBoldBright(), color = Colors.White64) }
        Section(
            title = stringResource(R.string.wallet__activity_tx_id),
            value = txid,
            modifier = Modifier.clickableAlpha(
                onClick = copyToClipboard(txid) {
                    app.toastCopied(copied, it)
                }
            )
        )
    }
}

/** The force transfer's steps: the emergency fees, publishing, the timelock and the sweep to savings. */
@Composable
internal fun SparkExitSteps(record: SparkExitRecord, modifier: Modifier = Modifier) {
    val transactions = record.recovery?.transactions.orEmpty()
    val isFunded = record.phase !is SparkExitRecord.Phase.AwaitingFunding
    // Retrying leaves the operators moved on-chain, every step of the exit itself is done.
    val isDone = record.phase == SparkExitRecord.Phase.Done || record.isRetryingFailedLeaves
    val fundingTxid = record.funding.firstOrNull()?.txid ?: record.fundingPaymentTxid
    val context = LocalContext.current
    Column(modifier = modifier) {
        SparkExitHeader(stringResource(R.string.lightning__spark_exit__progress_overview))
        SparkExitStep(
            title = stringResource(R.string.lightning__spark_exit__step_funding),
            isDone = isFunded,
            onExplore = fundingTxid?.let {
                {
                    context.startActivity(Intent(Intent.ACTION_VIEW, getBlockExplorerUrl(it).toUri()))
                }
            },
        )
        SparkExitStep(stringResource(R.string.lightning__spark_exit__step_publish), isDone = isDone)
        SparkExitStep(
            title = stringResource(R.string.lightning__spark_exit__step_timelock),
            isDone = isDone || SparkExitMath.areTimelocksMatured(transactions),
        )
        SparkExitStep(stringResource(R.string.lightning__spark_exit__step_sweep), isDone = isDone)
    }
}

@Composable
internal fun SparkExitStep(title: String, isDone: Boolean, onExplore: (() -> Unit)? = null) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
            .padding(vertical = 4.dp)
    ) {
        Icon(
            painter = painterResource(if (isDone) R.drawable.ic_check else R.drawable.ic_clock),
            contentDescription = null,
            tint = if (isDone) Colors.Yellow else Colors.White64,
            modifier = Modifier.size(16.dp)
        )
        CaptionB(text = title, modifier = Modifier.weight(1f))
        onExplore?.let {
            PrimaryButton(
                text = null,
                size = ButtonSize.Small,
                fullWidth = false,
                onClick = it,
                icon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_git_branch),
                        contentDescription = stringResource(R.string.wallet__activity_explore),
                        tint = Colors.Yellow,
                        modifier = Modifier.size(16.dp)
                    )
                },
                modifier = Modifier.testTag("SparkExitFundingExplore")
            )
        }
    }
    HorizontalDivider()
}

/**
 * A large secondary and primary button side by side, or stacked full width when [secondaryLabel] or [primaryLabel]
 * needs more than half the width on one line, as with a large font size, so a short label never breaks mid-word.
 * The choice comes from the labels, not the buttons, so a loading spinner in place of a label never moves them.
 */
@Composable
internal fun SparkExitButtonPair(
    secondaryLabel: String,
    primaryLabel: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val textMeasurer = rememberTextMeasurer()
    // A large button's label style.
    val style = MaterialTheme.typography.labelLarge
    Layout(content = content, modifier = modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = 16.dp.roundToPx()
        val width = constraints.maxWidth
        val half = (width - gap) / 2
        fun fits(label: String, padding: Dp): Boolean {
            val labelWidth = textMeasurer.measure(label, style, softWrap = false, maxLines = 1).size.width
            return labelWidth + padding.roundToPx() * 2 <= half
        }
        val sideBySide = fits(secondaryLabel, ButtonSize.Large.secondaryHorizontalPadding) &&
            fits(primaryLabel, ButtonSize.Large.primaryHorizontalPadding)
        val placeables = measurables.map { it.measure(Constraints.fixedWidth(if (sideBySide) half else width)) }
        if (sideBySide) {
            val height = placeables.maxOf { it.height }
            layout(width, height) {
                placeables.forEachIndexed { index, placeable ->
                    placeable.placeRelative(index * (half + gap), (height - placeable.height) / 2)
                }
            }
        } else {
            val height = placeables.sumOf { it.height } + gap * (placeables.size - 1)
            layout(width, height) {
                var y = 0
                placeables.forEach {
                    it.placeRelative(0, y)
                    y += it.height + gap
                }
            }
        }
    }
}

private fun AppViewModel?.toastCopied(title: String, text: String) =
    this?.toast(type = Toast.ToastType.SUCCESS, title = title, description = text.ellipsisMiddle(40))
