package to.bitkit.wear.ui.components

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import to.bitkit.wear.nfc.CardEmulationTagRoute
import to.bitkit.wear.nfc.NfcTagOffer
import to.bitkit.wear.nfc.TagRoute
import to.bitkit.wear.utils.Logger

private const val TAG = "NfcTagEffect"

/**
 * Offers [uri] to NFC readers as a tag while the calling screen is resumed, so only while it is the screen in front
 * of an app in the foreground, and stops when it pauses, leaves or [uri] changes or turns null. [onOfferChange]
 * tells whether a reader can read the tag right now. The watch's counterpart of the phone's `NfcEmitterEffect`.
 */
@Composable
fun NfcTagEffect(
    uri: String?,
    onOfferChange: (Boolean) -> Unit,
) {
    val activity = LocalActivity.current ?: return
    val route = remember(activity) { CardEmulationTagRoute(activity) }
    NfcTagEffect(uri = uri, route = route, onOfferChange = onOfferChange)
}

@Composable
internal fun NfcTagEffect(
    uri: String?,
    route: TagRoute,
    onOfferChange: (Boolean) -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnOfferChange by rememberUpdatedState(onOfferChange)

    DisposableEffect(route, lifecycleOwner, uri) {
        if (uri.isNullOrBlank()) return@DisposableEffect onDispose {}
        val offer = NfcTagOffer(route)

        fun start() {
            val isOffered = offer.start(uri)
            Logger.debug("Started the NFC tag, offered '$isOffered'", context = TAG)
            currentOnOfferChange(isOffered)
        }

        fun stop() {
            if (offer.isOffered) Logger.debug("Stopped the NFC tag", context = TAG)
            offer.stop()
            currentOnOfferChange(false)
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> start()
                Lifecycle.Event.ON_PAUSE -> stop()
                else -> Unit
            }
        }
        // A new observer is sent the events up to the current state, so a resumed screen starts here.
        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            stop()
        }
    }
}
