package to.bitkit.services.paykit

import com.synonym.paykit.WalletReceiveReport
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.minutes

/**
 * The passes over all that waits to be sent from one open wallet, beside its feed and what the user does, so neither
 * ever waits for one. Looking up a contact who can't be reached takes seconds each time, so a pass starts only when
 * something can have changed what goes out, and else after growing pauses.
 */
class PaykitSendPasses {
    companion object {
        private val FIRST_PAUSE = 1.minutes
        private val LONGEST_PAUSE = 5.minutes
    }

    // One asked for during a pass follows it, as a pass doesn't always try what is queued meanwhile.
    private val asked = Channel<Unit>(Channel.CONFLATED)

    // Where the last read of the feed ended, null when the next one asks for a pass in any case.
    @Volatile
    private var lastRead: Pair<ULong, ULong>? = null

    /**
     * Runs one pass after the other, each once what comes [before] it is done. The first follows the first read, and
     * what one leaves the next tries again.
     */
    suspend fun run(before: suspend () -> Unit = {}, flush: suspend () -> Unit) {
        asked.receive()
        var pause = FIRST_PAUSE
        while (true) {
            before()
            // What was asked for until now goes out with it.
            asked.tryReceive()
            flush()
            val isAsked = withTimeoutOrNull(pause) { asked.receive() } != null
            pause = if (isAsked) FIRST_PAUSE else (pause * 2).coerceAtMost(LONGEST_PAUSE)
        }
    }

    /**
     * The feed was read. What that brought can let a message go out, or left one to send, and so can payments that were
     * settled with it.
     */
    fun onRead(report: WalletReceiveReport, mayHaveSettled: Boolean = false) {
        val read = report.generation to report.sequence
        if (mayHaveSettled || read != lastRead) ask()
        lastRead = read
    }

    /** The next read that goes through asks for a pass, whatever it brings. */
    fun askAfterRead() {
        lastRead = null
    }

    fun ask() {
        asked.trySend(Unit)
    }
}
