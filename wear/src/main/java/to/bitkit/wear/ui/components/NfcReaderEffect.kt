package to.bitkit.wear.ui.components

import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import to.bitkit.wear.nfc.NdefCodec
import to.bitkit.wear.nfc.NfcRepeatGuard
import to.bitkit.wear.nfc.READER_FLAGS
import to.bitkit.wear.nfc.ReaderModeOwner
import to.bitkit.wear.ui.LaunchRequest
import to.bitkit.wear.utils.Logger

private const val TAG = "NfcReaderEffect"

/**
 * Reads NDEF tags while the calling screen is resumed and [enabled], and hands over the texts of the records of a tag
 * whose first record is a payment link, as the manifest's filter takes in the background; any other tag, such as a bank
 * card or a website's sticker, is ignored. Reader mode makes the watch only look for tags: its own card emulation
 * pauses, so a phone touching it cannot read the watch first, which a phone's wallet that keeps polling on its receive
 * screen otherwise does. While [NfcRepeatGuard] holds reader mode after a tap, the reader waits for the guard to hand
 * it back.
 *
 * The phone's `NfcReaderEffect` (`ui/shared/effects/NfcEffects.kt`), with the reads numbered here instead of in a
 * dispatcher, because [to.bitkit.wear.ui.LaunchGate] already drops a repeated tap; keep the two in step.
 */
@Composable
fun NfcReaderEffect(
    onRead: (tagTexts: List<String>) -> Unit,
    enabled: Boolean = true,
) {
    val activity = LocalActivity.current ?: return
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnRead by rememberUpdatedState(onRead)

    DisposableEffect(activity, lifecycleOwner, enabled) {
        val adapter = NfcAdapter.getDefaultAdapter(activity)
        if (!enabled || adapter == null) return@DisposableEffect onDispose {}

        val mainHandler = Handler(Looper.getMainLooper())
        // Android may call a callback after reader mode is disabled, so each activation reads only while it is open.
        var activation = 0
        var isOpen = false

        fun callback(readActivation: Int) = NfcAdapter.ReaderCallback { tag ->
            val message = readMessage(tag)
            // Android's dispatch matches the first record as a URI, which a Text record never is.
            val firstUri = message?.records?.firstOrNull()?.toUri()?.toString()
            val texts = message?.let { NdefCodec.decodeTexts(it.toByteArray()) }
            mainHandler.post {
                if (texts == null || !LaunchRequest.isPaymentTag(firstUri)) return@post
                if (!isOpen || readActivation != activation) return@post
                // The tag stays in range after the read; hold reader mode so Android does not deliver it again.
                NfcRepeatGuard.engage(activity, tag)
                currentOnRead(texts)
            }
        }

        val owner = Any()

        fun enable() = runCatching {
            // The guard holds reader mode against a tap's repeats and hands it back through resumeScanner.
            if (ReaderModeOwner.current === NfcRepeatGuard) return@runCatching
            activation++
            isOpen = true
            adapter.enableReaderMode(activity, callback(activation), READER_FLAGS, null)
            ReaderModeOwner.current = owner
        }.onFailure { Logger.warn("Failed to enable NFC reader mode", it, context = TAG) }

        val resume: () -> Unit = { enable() }

        fun disable() {
            isOpen = false
            if (ReaderModeOwner.resumeScanner === resume) ReaderModeOwner.resumeScanner = null
            if (ReaderModeOwner.current !== owner) return
            ReaderModeOwner.current = null
            runCatching { adapter.disableReaderMode(activity) }
                .onFailure { Logger.warn("Failed to disable NFC reader mode", it, context = TAG) }
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    ReaderModeOwner.resumeScanner = resume
                    enable()
                }
                Lifecycle.Event.ON_PAUSE -> disable()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            ReaderModeOwner.resumeScanner = resume
            enable()
        }

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            disable()
            mainHandler.removeCallbacksAndMessages(null)
        }
    }
}

private fun readMessage(tag: Tag): NdefMessage? {
    val ndef = Ndef.get(tag) ?: return null
    return runCatching {
        ndef.cachedNdefMessage ?: ndef.use {
            it.connect()
            it.ndefMessage
        }
    }.onFailure {
        Logger.warn("Failed to read NFC tag", it, context = TAG)
    }.getOrNull()
}
