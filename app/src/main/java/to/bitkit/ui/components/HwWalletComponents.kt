package to.bitkit.ui.components

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import to.bitkit.R
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.TransportType
import to.bitkit.ui.theme.Colors

/**
 * HwWalletComponents - Reusable components and utilities for the Hardware Wallet UI.
 * */

/** Illustration width as a fraction of the sheet width — the 256-wide Visual in the 375-wide Figma frame. */
internal const val HW_ILLUSTRATION_SIZE_RATIO = 256f / 375f

/** The device illustration shown for a vendor across the hardware wallet flow. */
@DrawableRes
fun HwWalletVendor.illustrationRes(): Int = when (this) {
    HwWalletVendor.TREZOR -> R.drawable.trezor_angled
    HwWalletVendor.BLOCKSTREAM -> R.drawable.jade
}

/** Tilt of the device illustration; Figma's Jade illustration lies at -45° on every screen. */
fun HwWalletVendor.illustrationRotation(): Float = when (this) {
    HwWalletVendor.TREZOR -> 0f
    HwWalletVendor.BLOCKSTREAM -> -45f
}

@StringRes
fun HwWalletVendor.modelNameRes(): Int = when (this) {
    HwWalletVendor.TREZOR -> R.string.hardware__device_model_trezor
    HwWalletVendor.BLOCKSTREAM -> R.string.hardware__device_model_jade
}

@StringRes
fun HwWalletVendor.foundHeaderRes(): Int = when (this) {
    HwWalletVendor.TREZOR -> R.string.hardware__found_header
    HwWalletVendor.BLOCKSTREAM -> R.string.hardware__found_header_jade
}

@StringRes
fun HwWalletVendor.pairedHeaderRes(): Int = when (this) {
    HwWalletVendor.TREZOR -> R.string.hardware__paired_header
    HwWalletVendor.BLOCKSTREAM -> R.string.hardware__paired_header_jade
}

@StringRes
fun HwWalletVendor.sendOpenConnectRes(): Int = when (this) {
    HwWalletVendor.TREZOR -> R.string.hardware__send_open_connect
    HwWalletVendor.BLOCKSTREAM -> R.string.hardware__send_open_connect_jade
}

@Composable
fun HwWalletConnectionIcon(
    transportType: TransportType,
    isConnected: Boolean,
    modifier: Modifier = Modifier,
) {
    val contentDescription = stringResource(
        id = when (transportType) {
            TransportType.BLUETOOTH -> if (isConnected) {
                R.string.hardware__connection_badge_connected_bluetooth
            } else {
                R.string.hardware__connection_badge_disconnected_bluetooth
            }
            TransportType.USB -> if (isConnected) {
                R.string.hardware__connection_badge_connected_usb
            } else {
                R.string.hardware__connection_badge_disconnected_usb
            }
            TransportType.QR -> R.string.hardware__connection_badge_qr
        }
    )

    Icon(
        painter = painterResource(
            id = when (transportType) {
                TransportType.BLUETOOTH -> R.drawable.ic_bluetooth_connected
                TransportType.USB -> R.drawable.ic_usb_connected
                TransportType.QR -> R.drawable.ic_scan
            }
        ),
        contentDescription = contentDescription,
        // A QR wallet has no link to show; it is always ready to sign by QR codes.
        tint = if (isConnected || transportType == TransportType.QR) Colors.Green else Colors.Gray1,
        modifier = modifier
    )
}

@Composable
internal fun BoxScope.HardwareTransferIllustration(
    modifier: Modifier = Modifier,
    @DrawableRes drawableRes: Int,
    topRatio: Float,
    rotation: Float = 0f,
) {
    BoxWithConstraints(modifier = Modifier.matchParentSize()) {
        val visualSize = maxWidth * HW_ILLUSTRATION_SIZE_RATIO
        val topOffset = maxHeight * topRatio

        Image(
            painter = painterResource(id = drawableRes),
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .offset(y = topOffset)
                .size(visualSize)
                .rotate(rotation)
                .then(modifier)
        )
    }
}
