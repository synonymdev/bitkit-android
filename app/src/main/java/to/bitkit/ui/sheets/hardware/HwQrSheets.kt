package to.bitkit.ui.sheets.hardware

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.graphics.createBitmap
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.synonym.bitkitcore.UrDecoder
import com.synonym.bitkitcore.UrException
import com.synonym.bitkitcore.UrPayload
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import to.bitkit.R
import to.bitkit.repositories.HwQrRequest
import to.bitkit.repositories.HwQrSigner
import to.bitkit.ui.LocalIsAppLocked
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.QrCodeImage
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.TertiaryButton
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.screens.scanner.QrScanningScreen
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.Colors
import to.bitkit.utils.Logger
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "HwQrSheets"

/** How long each frame of an animated QR code shows; the Jade's camera reads one in well under that. */
private val FRAME_INTERVAL = 300.milliseconds

/** Quiet zone around the code, in modules. */
private const val QR_MARGIN_MODULES = 2

/** Largest edge of a QR code, so tablets show it at phone size. */
private val QR_MAX_SIZE = 400.dp

/**
 * Shows [frames] one after another in a loop, the animated QR code the Jade scans for a message too large for
 * one code. A single frame shows still.
 */
@Composable
fun AnimatedQrCode(
    frames: ImmutableList<String>,
    modifier: Modifier = Modifier,
) {
    val bitmaps by produceState<List<ImageBitmap>>(emptyList(), frames) {
        value = withContext(Dispatchers.Default) {
            frames.mapNotNull { frame ->
                runCatching { encodeQr(frame) }
                    .onFailure { Logger.warn("Could not draw a QR frame", it, context = TAG) }
                    .getOrNull()
            }
        }
    }
    var index by remember(frames) { mutableIntStateOf(0) }
    LaunchedEffect(bitmaps) {
        if (bitmaps.size < 2) return@LaunchedEffect
        while (true) {
            delay(FRAME_INTERVAL)
            index = (index + 1) % bitmaps.size
        }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .widthIn(max = QR_MAX_SIZE)
            .fillMaxWidth()
            .aspectRatio(1f)
            .background(Color.White)
            .testTag("HwQrCode")
    ) {
        bitmaps.getOrNull(index)?.let {
            Image(
                bitmap = it,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.None,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/** One pixel per module; the image scales it up without smoothing. */
private fun encodeQr(content: String): ImageBitmap {
    val matrix = QRCodeWriter().encode(
        content.uppercase(Locale.ROOT),
        BarcodeFormat.QR_CODE,
        0,
        0,
        mapOf(EncodeHintType.MARGIN to QR_MARGIN_MODULES),
    )
    val pixels = IntArray(matrix.width * matrix.height) { i ->
        if (matrix[i % matrix.width, i / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return createBitmap(matrix.width, matrix.height)
        .apply { setPixels(pixels, 0, matrix.width, 0, 0, matrix.width, matrix.height) }
        .asImageBitmap()
}

/**
 * Scrolls on short screens, so a QR code never pushes the buttons off. A scanner instead takes the room left
 * between the text and the buttons, which a scrolling column cannot give it.
 */
@Composable
private fun Modifier.scrollsUnlessScanning(isScanning: Boolean): Modifier =
    if (isScanning) this else verticalScroll(rememberScrollState())

/**
 * Camera that reads an animated UR QR code frame by frame and returns the whole message once. Several frames
 * pasted at once, separated by whitespace, are read in turn.
 */
@Composable
fun UrFrameScanner(
    onPayload: (UrPayload) -> Unit,
    modifier: Modifier = Modifier,
) {
    val decoder = remember { UrDecoder() }
    DisposableEffect(decoder) { onDispose { decoder.close() } }
    var progress by remember { mutableDoubleStateOf(0.0) }

    Column(modifier = modifier) {
        QrScanningScreen(
            onScanSuccess = { scanned ->
                val frames = scanned.text.orEmpty().split(Regex("\\s+")).filter { it.isNotBlank() }
                // A stray code that is no UR frame leaves the progress of the one being read.
                for (frame in frames.filter { it.startsWith("ur:", ignoreCase = true) }) {
                    // The decoder starts another code's frames afresh, and keeps its progress past one it refuses. It
                    // refuses a new code's frames as too large while it holds many frames of a longer one: that code
                    // starts afresh here instead.
                    val status = runCatching { decoder.receive(frame) }
                        .recoverCatching { error ->
                            if (error !is UrException.TooLarge) throw error
                            // Tried on a fresh decoder first: a stray frame leaves the scan in progress.
                            UrDecoder().use { it.receive(frame) }
                            decoder.reset()
                            decoder.receive(frame)
                        }
                        .onFailure { Logger.debug("Dropped a UR frame the decoder refused", context = TAG) }
                        .getOrNull() ?: continue
                    progress = status.progress
                    status.payload?.let {
                        decoder.reset()
                        progress = 0.0
                        onPayload(it)
                        return@QrScanningScreen
                    }
                }
            },
            isEmbedded = true,
            fillsEmbeddedHeight = true,
            showsGradientBackground = false,
            // Takes the room between the text above and the buttons below, as on iOS.
            modifier = Modifier.weight(1f),
        )
        if (progress > 0.0) {
            VerticalSpacer(8.dp)
            BodyM(
                text = stringResource(R.string.hardware__qr_progress)
                    .replace("{percent}", "${(progress * 100).toInt().coerceIn(0, 99)}"),
                color = Colors.White64,
                modifier = Modifier.testTag("HwQrProgress"),
            )
        }
        // Keeps the camera off the buttons below it.
        VerticalSpacer(16.dp)
    }
}

/** Adds a Jade in QR mode: scan its xpub QR code, answering its unlock QR code first when it asks. */
@Composable
fun HwQrScanSheet(
    uiState: HwConnectUiState,
    onScan: (UrPayload) -> Unit,
    onPinReplyDone: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .testTag("HardwareWalletQrScreen")
    ) {
        SheetTopBar(titleText = stringResource(R.string.hardware__connect_title))
        val pinReply = uiState.qrPinReply
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .scrollsUnlessScanning(isScanning = pinReply == null)
                .padding(horizontal = 16.dp)
        ) {
            BodyM(
                text = stringResource(
                    if (pinReply != null) R.string.hardware__qr_unlock_text else R.string.hardware__qr_pair_text
                ),
                color = Colors.White64,
            )
            VerticalSpacer(16.dp)
            if (pinReply != null) {
                AnimatedQrCode(frames = pinReply, modifier = Modifier.align(Alignment.CenterHorizontally))
            } else {
                UrFrameScanner(onPayload = onScan, modifier = Modifier.weight(1f))
            }
            uiState.errorMessage?.let {
                VerticalSpacer(8.dp)
                BodyM(text = it, color = Colors.Red, modifier = Modifier.testTag("HardwareWalletQrError"))
            }
        }
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            if (uiState.qrPinReply != null) {
                PrimaryButton(
                    text = stringResource(R.string.common__continue),
                    onClick = onPinReplyDone,
                    modifier = Modifier.testTag("HardwareWalletQrUnlockDone"),
                )
                VerticalSpacer(16.dp)
            }
            SecondaryButton(
                text = stringResource(R.string.common__cancel),
                onClick = onCancel,
                modifier = Modifier.testTag("HardwareWalletQrCancel"),
            )
        }
        VerticalSpacer(16.dp)
    }
}

/**
 * Full-screen device step for a wallet added by QR code, shown whenever [HwQrSigner] has a request: an address
 * for the Jade to check, or a PSBT for it to sign and show back. Sits above every sheet, so the send, transfer
 * and receive flows need no QR screens of their own.
 */
@Composable
fun HwQrOverlay(viewModel: HwQrViewModel = hiltViewModel()) {
    val signer = viewModel.signer
    val request by signer.request.collectAsStateWithLifecycle()
    val unlock by viewModel.unlock.collectAsStateWithLifecycle()
    // A dialog sits above the PIN lock, so the step waits behind it until the app is unlocked.
    if (LocalIsAppLocked.current) return
    val current = request ?: return
    Dialog(
        // Back from the unlock returns to its step; from a step it declines, like Cancel.
        onDismissRequest = {
            if (unlock?.request === current) viewModel.onUnlockDone() else signer.cancel(current)
        },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .gradientBackground()
                .statusBarsPadding()
                .navigationBarsPadding()
                // The dialog is its own window, outside the activity's semantics root.
                .semantics { testTagsAsResourceId = true }
                .testTag("HwQrOverlay")
        ) {
            val currentUnlock = unlock?.takeIf { it.request === current }
            if (currentUnlock != null) {
                UnlockContent(
                    state = currentUnlock,
                    onPinRequest = { viewModel.onPinRequestScanned(current, it) },
                    onDone = viewModel::onUnlockDone,
                )
            } else {
                when (current) {
                    is HwQrRequest.SignPsbt -> SignContent(
                        request = current,
                        onSign = { signer.complete(current, it) },
                        onPinRequest = { viewModel.onPinRequestScanned(current, it) },
                        onUnlock = { viewModel.onUnlockClick(current) },
                        onCancel = { signer.cancel(current) },
                    )
                    is HwQrRequest.VerifyAddress -> AddressContent(
                        address = current.address,
                        onDone = { signer.complete(current) },
                        onUnlock = { viewModel.onUnlockClick(current) },
                        onCancel = { signer.cancel(current) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.SignContent(
    request: HwQrRequest.SignPsbt,
    onSign: (String) -> Unit,
    onPinRequest: (ByteArray) -> Unit,
    onUnlock: () -> Unit,
    onCancel: () -> Unit,
) {
    var isScanning by remember(request) { mutableStateOf(false) }
    var showsError by remember(request) { mutableStateOf(false) }
    SheetTopBar(titleText = stringResource(R.string.hardware__send_sign_title))
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .scrollsUnlessScanning(isScanning)
            .padding(horizontal = 16.dp)
    ) {
        BodyM(
            text = stringResource(
                if (isScanning) R.string.hardware__qr_sign_scan_text else R.string.hardware__qr_sign_show_text
            ),
            color = Colors.White64,
        )
        VerticalSpacer(16.dp)
        if (isScanning) {
            UrFrameScanner(
                onPayload = { payload ->
                    when (payload) {
                        is UrPayload.CryptoPsbt -> onSign(payload.psbt)
                        // A Jade that powered off since asks to unlock before it signs.
                        is UrPayload.Cbor if payload.urType == HwQrSigner.UR_TYPE_JADE_PIN -> onPinRequest(payload.cbor)
                        else -> showsError = true
                    }
                },
                modifier = Modifier.weight(1f),
            )
            if (showsError) {
                VerticalSpacer(8.dp)
                BodyM(text = stringResource(R.string.hardware__qr_sign_error), color = Colors.Red)
            }
        } else {
            AnimatedQrCode(frames = request.frames, modifier = Modifier.align(Alignment.CenterHorizontally))
        }
    }
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        if (!isScanning) {
            PrimaryButton(
                text = stringResource(R.string.hardware__qr_sign_scan_button),
                onClick = { isScanning = true },
                modifier = Modifier.testTag("HwQrScanSigned"),
            )
            VerticalSpacer(16.dp)
            UnlockButton(onClick = onUnlock)
        } else {
            // Back to the PSBT QR code, for a Jade that has not read every frame yet; Cancel declines the send.
            SecondaryButton(
                text = stringResource(R.string.common__back),
                onClick = {
                    isScanning = false
                    showsError = false
                },
                modifier = Modifier.testTag("HwQrSignBack"),
            )
            VerticalSpacer(16.dp)
        }
        SecondaryButton(
            text = stringResource(R.string.common__cancel),
            onClick = onCancel,
            modifier = Modifier.testTag("HwQrCancel"),
        )
    }
    VerticalSpacer(16.dp)
    BackHandler(enabled = isScanning) {
        isScanning = false
        showsError = false
    }
}

@Composable
private fun ColumnScope.AddressContent(
    address: String,
    onDone: () -> Unit,
    onUnlock: () -> Unit,
    onCancel: () -> Unit,
) {
    SheetTopBar(titleText = stringResource(R.string.hardware__verify_address))
    // Scrolls on short screens, so the QR code never pushes the buttons off.
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
    ) {
        BodyM(text = stringResource(R.string.hardware__qr_address_text), color = Colors.White64)
        VerticalSpacer(16.dp)
        QrCodeImage(content = address, modifier = Modifier.align(Alignment.CenterHorizontally))
    }
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        PrimaryButton(
            text = stringResource(R.string.common__continue),
            onClick = onDone,
            modifier = Modifier.testTag("HwQrAddressDone"),
        )
        VerticalSpacer(16.dp)
        UnlockButton(onClick = onUnlock)
        SecondaryButton(
            text = stringResource(R.string.common__cancel),
            onClick = onCancel,
            modifier = Modifier.testTag("HwQrCancel"),
        )
    }
    VerticalSpacer(16.dp)
}

@Composable
private fun UnlockButton(onClick: () -> Unit) {
    TertiaryButton(
        text = stringResource(R.string.hardware__qr_unlock_button),
        onClick = onClick,
        modifier = Modifier.testTag("HwQrUnlock"),
    )
    VerticalSpacer(16.dp)
}

/** Unlocks a Jade that powered off: scan its unlock QR code, show the PIN server's reply, then go back. */
@Composable
private fun ColumnScope.UnlockContent(
    state: HwQrUnlockState,
    onPinRequest: (ByteArray) -> Unit,
    onDone: () -> Unit,
) {
    val reply = state.reply
    var showsWrongCode by remember { mutableStateOf(false) }
    SheetTopBar(titleText = stringResource(R.string.hardware__qr_unlock_button))
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .scrollsUnlessScanning(isScanning = reply == null)
            .padding(horizontal = 16.dp)
    ) {
        BodyM(
            text = stringResource(
                if (reply != null) R.string.hardware__qr_unlock_reply_text else R.string.hardware__qr_unlock_scan_text
            ),
            color = Colors.White64,
        )
        VerticalSpacer(16.dp)
        if (reply != null) {
            AnimatedQrCode(frames = reply, modifier = Modifier.align(Alignment.CenterHorizontally))
        } else {
            UrFrameScanner(
                onPayload = { payload ->
                    val isUnlockCode = payload is UrPayload.Cbor && payload.urType == HwQrSigner.UR_TYPE_JADE_PIN
                    showsWrongCode = !isUnlockCode
                    if (payload is UrPayload.Cbor && isUnlockCode) onPinRequest(payload.cbor)
                },
                modifier = Modifier.weight(1f),
            )
            if (showsWrongCode) {
                VerticalSpacer(8.dp)
                BodyM(text = stringResource(R.string.hardware__qr_unlock_wrong_code), color = Colors.Red)
            }
        }
        if (state.showsError) {
            VerticalSpacer(8.dp)
            BodyM(text = stringResource(R.string.hardware__qr_unlock_error), color = Colors.Red)
        }
    }
    Column(modifier = Modifier.padding(horizontal = 16.dp)) {
        if (reply != null) {
            PrimaryButton(
                text = stringResource(R.string.common__continue),
                onClick = onDone,
                modifier = Modifier.testTag("HwQrUnlockDone"),
            )
        } else {
            SecondaryButton(
                text = stringResource(R.string.common__back),
                onClick = onDone,
                modifier = Modifier.testTag("HwQrUnlockBack"),
            )
        }
    }
    VerticalSpacer(16.dp)
}
