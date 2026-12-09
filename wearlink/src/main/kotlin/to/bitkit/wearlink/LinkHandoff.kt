package to.bitkit.wearlink

/**
 * A payment request handed from the phone to the watch. The phone sends it authenticated over the link
 * ([PayRequestDoc]), and then opens [LinkPaths.payUri] on the watch, since only an activity may bring the watch app
 * to the front. The link carries the id alone, so whoever sends it opens nothing: the watch app takes the request
 * from [HandoffInbox] by that id, once, and only within [HandoffInbox.WINDOW_MS] of its arrival. A handed-off
 * request always ends on the review and the hold to pay, never under QuickPay. `docs/wear.md`, Pairing › Payment
 * handoff.
 */
object LinkHandoff {
    /** The characters of a request id: 16 random bytes in lowercase hex. */
    const val ID_CHARS = 32

    /** Above any payment request the phone hands over; a longer input is refused. */
    const val MAX_INPUT_CHARS = 8 * 1024

    private val ID = Regex("^[0-9a-f]{$ID_CHARS}$")

    fun isId(id: String): Boolean = ID.matches(id)
}

/** Whether the request has an id the phone makes and an input of a size a payment request has. */
fun PayRequestDoc.isWellFormed(): Boolean =
    LinkHandoff.isId(id) && input.isNotBlank() && input.length <= LinkHandoff.MAX_INPUT_CHARS

/**
 * The handed-off requests the watch received and has not opened yet, in memory only. Each is taken once, by its id,
 * and only within [WINDOW_MS] of when it arrived, by the watch's clock; no rule compares the two devices' clocks. The
 * last [MAX_IDS] ids stay known after they were taken or dropped, so a request that arrives again under one of them
 * is refused.
 */
class HandoffInbox(private val nowMs: () -> Long) {
    companion object {
        /** How long after it arrived a handed-off request can still be opened on the watch. */
        const val WINDOW_MS = 60_000L

        /** How many request ids the watch remembers. */
        const val MAX_IDS = 20
    }

    private class Entry(val input: String, val arrivedAtMs: Long)

    private val lock = Any()
    private val pending = LinkedHashMap<String, Entry>()
    private val seen = ArrayDeque<String>()

    /** Keeps [request] for the link that opens it. False when its id was seen already, so it is not kept again. */
    fun put(request: PayRequestDoc): Boolean = synchronized(lock) {
        if (request.id in seen) return false
        seen.addLast(request.id)
        while (seen.size > MAX_IDS) pending.remove(seen.removeFirst())
        pending[request.id] = Entry(request.input, nowMs())
        true
    }

    /** The input of the request [id], once, while it is within [WINDOW_MS] of its arrival; null otherwise. */
    fun take(id: String): String? = synchronized(lock) {
        val entry = pending.remove(id) ?: return null
        entry.input.takeIf { nowMs() - entry.arrivedAtMs in 0..WINDOW_MS }
    }
}
