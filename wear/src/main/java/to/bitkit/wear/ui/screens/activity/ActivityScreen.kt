package to.bitkit.wear.ui.screens.activity

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.transformedHeight
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.delay
import to.bitkit.wear.R
import to.bitkit.wear.ext.is24HourTimeFormat
import to.bitkit.wear.ext.uiDateStyleFor
import to.bitkit.wear.ext.uiDateText
import to.bitkit.wear.models.BITCOIN_SYMBOL
import to.bitkit.wear.models.BitcoinDisplayUnit
import to.bitkit.wear.models.PaymentState
import to.bitkit.wear.models.WatchPayment
import to.bitkit.wear.models.formatMoney
import to.bitkit.wear.ui.components.BezelLoading
import to.bitkit.wear.ui.components.CenteredScreen
import to.bitkit.wear.ui.components.ListScreen
import to.bitkit.wear.ui.components.WearPreview
import to.bitkit.wear.ui.components.WearPreviewDevices
import to.bitkit.wear.ui.components.isAmbient
import to.bitkit.wear.ui.theme.Colors
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.time.Duration.Companion.minutes

/** The size of the empty state's icon. */
private val EMPTY_ICON_SIZE = 40.dp

/** The opacity of the icons that stand in for the list while it is empty, loading or hidden. */
private const val DIM_ALPHA = 0.4f

/** How often the clock the times are written by is read again, so a payment of today reads as a day once it passed. */
private val TIME_TICK = 1.minutes

/**
 * The activity page of the home pager: the newest payments, each with its direction, amount and when it was made,
 * as the phone's activity list writes it. A tap opens its detail ([onPaymentClick]). Ambient mode hides the amounts.
 */
@Composable
fun ActivityScreen(
    onPaymentClick: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: ActivityViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    Content(
        uiState = uiState.copy(nowSecs = rememberNowSecs(loadedSecs = uiState.nowSecs)),
        isAmbient = isAmbient(),
        onPaymentClick = onPaymentClick,
        onRetryClick = viewModel::onRetryClick,
        modifier = modifier
    )
}

/**
 * The time the times are written by, in epoch seconds: when the list was read ([loadedSecs]), moved on by a tick of
 * [clock] every minute, so the times also move on while the page stays open and Spark reports nothing new. A list
 * read after the last tick counts from its own time at once.
 */
@Composable
internal fun rememberNowSecs(
    loadedSecs: Long,
    clock: () -> Long = { Instant.now().epochSecond },
): Long {
    val tickSecs by produceState(initialValue = clock()) {
        while (true) {
            delay(TIME_TICK)
            value = clock()
        }
    }
    return maxOf(tickSecs, loadedSecs)
}

@Composable
private fun Content(
    uiState: ActivityUiState,
    isAmbient: Boolean,
    onPaymentClick: (String) -> Unit,
    onRetryClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when {
        isAmbient -> CenteredScreen(modifier = modifier) { DimIcon(modifier = Modifier.testTag("WatchActivityHidden")) }
        !uiState.isLoaded && uiState.isError -> CenteredScreen(modifier = modifier) {
            Text(
                text = stringResource(R.string.home__error),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("WatchActivityError")
            )
            FilledTonalIconButton(
                onClick = onRetryClick,
                shapes = IconButtonDefaults.animatedShapes(),
                modifier = Modifier.testTag("WatchActivityRetry")
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_refresh),
                    contentDescription = stringResource(R.string.common__retry),
                )
            }
        }
        !uiState.isLoaded -> CenteredScreen(overlay = { BezelLoading() }, modifier = modifier) { DimIcon() }
        uiState.payments.isEmpty() -> CenteredScreen(modifier = modifier) {
            DimIcon()
            Text(
                text = stringResource(R.string.activity__empty),
                style = MaterialTheme.typography.titleSmall,
                color = Colors.White64,
                modifier = Modifier.testTag("WatchActivityEmpty")
            )
        }
        else -> List(uiState = uiState, onPaymentClick = onPaymentClick, modifier = modifier)
    }
}

@Composable
private fun List(
    uiState: ActivityUiState,
    onPaymentClick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val is24Hour = rememberIs24HourFormat()
    val zone = rememberTimeZone()
    // A row's time depends on the day only, so each is written again when the day, the zone or the format changes.
    val today = remember(uiState.nowSecs, zone) { Instant.ofEpochSecond(uiState.nowSecs).atZone(zone).toLocalDate() }
    Box(modifier = modifier.fillMaxSize()) {
        ListScreen { spec ->
            item {
                ListHeader(
                    transformation = SurfaceTransformation(spec),
                    modifier = Modifier.transformedHeight(this, spec)
                ) {
                    Text(stringResource(R.string.activity__title))
                }
            }
            uiState.payments.forEachIndexed { index, payment ->
                item(key = payment.id) {
                    val time = remember(payment.timestampSecs, today, is24Hour, zone) {
                        activityTimeText(payment.timestampSecs.toLong(), uiState.nowSecs, is24Hour, zone = zone)
                    }
                    FilledTonalButton(
                        onClick = { onPaymentClick(payment.id) },
                        icon = { ActivityIcon(payment = payment) },
                        label = { Text(text = payment.amountText(uiState.unit), maxLines = 2) },
                        secondaryLabel = {
                            Text(text = time, maxLines = 2)
                        },
                        transformation = SurfaceTransformation(spec),
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, spec)
                            .testTag("WatchActivityItem-$index")
                    )
                }
            }
        }
    }
}

/** The payment's amount in bitcoin, with the phone's sign for its direction. */
internal fun WatchPayment.amountText(unit: BitcoinDisplayUnit = BitcoinDisplayUnit.MODERN): String {
    val sign = if (isSent) "-" else "+"
    return "$sign $BITCOIN_SYMBOL ${amountSats.toLong().formatMoney(unit)}"
}

/**
 * When the payment at [timestampSecs] was made, as the phone's activity list writes it (`uiDateText` with
 * `uiDateStyleFor`): the time alone on the day of [nowSecs], with the day earlier that year, and with the year
 * before it.
 */
internal fun activityTimeText(
    timestampSecs: Long,
    nowSecs: Long,
    is24Hour: Boolean,
    locale: Locale = Locale.getDefault(),
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val timestamp = timestampSecs.toULong()
    val today = Instant.ofEpochSecond(nowSecs).atZone(zone).toLocalDate()
    return uiDateText(timestamp, uiDateStyleFor(timestamp, today, zone), is24Hour, locale, zone)
}

/**
 * Whether the watch writes times in 24 hours, as the phone's activity reads its own setting, and again whenever the
 * time format or the clock changes. Copied from app/src/main/java/to/bitkit/ui/utils/DateText.kt; keep both in sync.
 */
@Composable
internal fun rememberIs24HourFormat(context: Context = LocalContext.current): Boolean {
    var is24Hour by remember(context) { mutableStateOf(context.is24HourTimeFormat) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) = run {
                is24Hour = context.is24HourTimeFormat
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_TIME_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        onDispose { context.unregisterReceiver(receiver) }
    }

    return is24Hour
}

@Composable
internal fun DimIcon(modifier: Modifier = Modifier) {
    Icon(
        painter = painterResource(R.drawable.ic_history),
        contentDescription = null,
        tint = Colors.White.copy(alpha = DIM_ALPHA),
        modifier = modifier.size(EMPTY_ICON_SIZE)
    )
}

@WearPreviewDevices
@Composable
private fun Preview() {
    WearPreview {
        Content(
            uiState = ActivityUiState(
                payments = persistentListOf(
                    PreviewPayment,
                    PreviewPayment.copy(id = "2", isSent = false, amountSats = 50_000uL, timestampSecs = 1_000uL),
                    PreviewPayment.copy(id = "3", state = PaymentState.Pending),
                ),
                isLoaded = true,
                nowSecs = 4_000,
            ),
            isAmbient = false,
            onPaymentClick = {},
            onRetryClick = {},
        )
    }
}

@WearPreviewDevices
@Composable
private fun PreviewEmpty() {
    WearPreview {
        Content(uiState = ActivityUiState(isLoaded = true), isAmbient = false, onPaymentClick = {}, onRetryClick = {})
    }
}

@WearPreviewDevices
@Composable
private fun PreviewError() {
    WearPreview {
        Content(uiState = ActivityUiState(isError = true), isAmbient = false, onPaymentClick = {}, onRetryClick = {})
    }
}

internal val PreviewPayment = WatchPayment(
    id = "1",
    isSent = true,
    amountSats = 21_000uL,
    feeSats = 3uL,
    timestampSecs = 3_400uL,
    state = PaymentState.Completed,
)

/**
 * The watch's time zone, read again whenever it changes, so the times are written in the zone the wearer is in now and
 * not the one the screen opened in.
 */
@Composable
internal fun rememberTimeZone(context: Context = LocalContext.current): ZoneId {
    var zone by remember(context) { mutableStateOf(ZoneId.systemDefault()) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) = run {
                zone = intent?.getStringExtra(Intent.EXTRA_TIMEZONE)
                    ?.let { runCatching { ZoneId.of(it) }.getOrNull() }
                    ?: ZoneId.systemDefault()
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )

        onDispose { context.unregisterReceiver(receiver) }
    }

    return zone
}
