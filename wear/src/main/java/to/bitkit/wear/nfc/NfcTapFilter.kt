package to.bitkit.wear.nfc

import android.os.SystemClock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Drops the repeats of one tap. Android dispatches every activation of a tag as a new intent, and a phone emulating
 * a tag activates again whenever the field drops, so a watch held on it gets the same request again and again.
 * [NfcRepeatGuard] stops that where the watch supports reader mode; this filter holds either way: a request equal to
 * the last one is dropped until [REPEAT_WINDOW] passed without it. Modelled on the phone's
 * `to.bitkit.nfc.NfcReadDispatcher`, whose window counts from the first read; here every repeat extends it, since no
 * reader mode callback tells the watch that the tag left.
 *
 * One filter serves the whole process, so it holds whichever activity instance Android hands a repeat to.
 */
@Singleton
class NfcTapFilter internal constructor(private val nowMs: () -> Long) {
    @Inject
    constructor() : this(SystemClock::elapsedRealtime)

    private var last: Pair<String, Long>? = null

    /** Whether [request], just read from a tag, is a new tap and not a repeat of the last one. */
    @Synchronized
    fun isNew(request: String): Boolean {
        val time = nowMs()
        val previous = last
        last = request to time
        if (previous == null || previous.first != request) return true
        return time - previous.second >= REPEAT_WINDOW.inWholeMilliseconds
    }

    companion object {
        val REPEAT_WINDOW: Duration = 3.seconds
    }
}
