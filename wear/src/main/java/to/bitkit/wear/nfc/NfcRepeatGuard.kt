package to.bitkit.wear.nfc

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import to.bitkit.wear.utils.Logger
import java.lang.ref.WeakReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal const val READER_FLAGS = NfcAdapter.FLAG_READER_NFC_A or
    NfcAdapter.FLAG_READER_NFC_B or
    NfcAdapter.FLAG_READER_NFC_F or
    NfcAdapter.FLAG_READER_NFC_V

/**
 * Reader mode is activity-wide, so only its latest owner may switch it off. The app's reader registers how to take
 * it back in [resumeScanner], so the repeat guard can hand reader mode back instead of switching it off.
 */
internal object ReaderModeOwner {
    var current: Any? = null
    var resumeScanner: (() -> Unit)? = null
}

/**
 * Stops Android from delivering a payment tag again while the watch stays on it after a tap.
 *
 * Android dispatches every activation of a tag as a new NDEF_DISCOVERED intent, and a phone emulating a tag activates
 * again whenever the field drops. The guard holds reader mode with a callback that reads nothing until the tag has
 * left the field, then hands reader mode back to the app's reader or switches it off. Reader mode pauses the watch's
 * own card emulation meanwhile.
 *
 * A copy of the phone's `to.bitkit.nfc.NfcRepeatGuard`, with its hand-over to a reader (the app's
 * [to.bitkit.wear.ui.components.NfcReaderEffect]) and with [isHeld], which the receive QR reads so it never shows a
 * tag no reader reaches; keep the two in sync.
 */
internal object NfcRepeatGuard {
    private const val TAG = "NfcRepeatGuard"

    /** How long the guard holds when no tag answers, e.g. after a launch from a tag already removed. */
    private val HOLD_WITHOUT_TAG: Duration = 3.seconds

    /** How long a tag must stay out of range before Android may deliver it again. */
    private val REMOVAL_DEBOUNCE: Duration = 1.seconds

    /** Covers the gap while an emulating phone re-activates its tag after a removal is reported. */
    private val RELEASE_AFTER_REMOVAL: Duration = 500.milliseconds

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val release = Runnable { release() }
    private var activity = WeakReference<Activity>(null)

    private val _isHeld = MutableStateFlow(false)

    /** Whether reader mode is held right now, which pauses the watch's own card emulation: no reader reaches it. */
    val isHeld: StateFlow<Boolean> = _isHeld.asStateFlow()

    /** Holds reader mode on [activity], which must be resumed. Pass the [tag] just read so its removal ends it. */
    fun engage(activity: Activity, tag: Tag? = null) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { engage(activity, tag) }
            return
        }
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return
        val enabled = runCatching {
            adapter.enableReaderMode(activity, { onTag(adapter, it) }, READER_FLAGS, null)
        }.onFailure { Logger.warn("Failed to hold NFC reader mode", it, context = TAG) }.isSuccess
        if (!enabled) return
        this.activity = WeakReference(activity)
        ReaderModeOwner.current = this
        _isHeld.value = true
        schedule(HOLD_WITHOUT_TAG)
        tag?.let { onTag(adapter, it) }
    }

    private fun onTag(adapter: NfcAdapter, tag: Tag) {
        handler.post { handler.removeCallbacks(release) }
        val ignored = runCatching {
            adapter.ignore(
                tag,
                REMOVAL_DEBOUNCE.inWholeMilliseconds.toInt(),
                { schedule(RELEASE_AFTER_REMOVAL) },
                handler,
            )
        }.getOrDefault(false)
        if (!ignored) schedule(HOLD_WITHOUT_TAG)
    }

    private fun schedule(delay: Duration) {
        handler.post {
            handler.removeCallbacks(release)
            handler.postDelayed(release, delay.inWholeMilliseconds)
        }
    }

    /** Ends the hold of [activity] as it goes away, so a hold never outlives the activity that reader mode ran on. */
    fun disengage(activity: Activity) {
        if (this.activity.get() !== activity) return
        handler.removeCallbacks(release)
        release()
    }

    private fun release() {
        _isHeld.value = false
        val activity = activity.get() ?: return
        this.activity = WeakReference(null)
        if (ReaderModeOwner.current !== this) return
        ReaderModeOwner.current = null
        ReaderModeOwner.resumeScanner?.let { return it() }
        runCatching { NfcAdapter.getDefaultAdapter(activity)?.disableReaderMode(activity) }
            .onFailure { Logger.warn("Failed to release NFC reader mode", it, context = TAG) }
    }
}
