package to.bitkit.wearlink

import kotlinx.serialization.Serializable

/**
 * The guard documents of a pairing: what each device tells the other so the two do not pay the wallet itself, stay
 * within one QuickPay daily limit, and do not pay one invoice twice. Each device writes its own three, as full
 * snapshots, and reads the other's. `docs/wear.md`, Pairing › Shared guards, describes the rules.
 */
object LinkGuards {
    /** The document of the writer's own unexpired invoices ([InvoicesDoc]). */
    const val INVOICES = "invoices"

    /** The document of the writer's QuickPay count of its day ([QuickPayDoc]). */
    const val QUICKPAY = "quickpay"

    /** The document of the writer's open sends ([SendsDoc]). */
    const val SENDS = "sends"

    /** The kinds of guard document each device writes once. */
    val KINDS = listOf(INVOICES, QUICKPAY, SENDS)

    /**
     * The furthest ahead of the reader's clock a peer's invoice expiry is taken, in seconds: 7 days, well above the
     * day a phone invoice and the hour a watch invoice live. A later one, as from a peer whose clock runs ahead, is
     * cut to it when its document arrives, so nothing a peer says is kept for good.
     */
    const val MAX_EXPIRY_AHEAD_SECS = 604_800L

    /**
     * How long after its start a peer's open send holds the reader back, in seconds: 5 minutes. Spark lists a send
     * it took within moments, and the SDK settles a Lightning payment within about 3 minutes (the watch's
     * `SETTLE_HOLD`); the rest is for the document to cross and the two clocks to differ. An older one that Spark
     * does not list never reached it, as a send cut off inside the call, and no longer counts: the reader may send,
     * under the idempotency key both devices derive for the invoice, which Spark pays once.
     */
    const val OPEN_SEND_HOLD_SECS = 300L

    /** Above any day's QuickPay spend, so adding a peer's count to a device's own can never overflow. */
    const val MAX_CENTS = 1_000_000_000_000_000L

    /**
     * The day of the count a device publishes before it has spent anything under QuickPay: no reader's day, so it
     * counts for nothing and replaces whatever an earlier pairing's peer said.
     */
    const val NO_DAY = ""

    /** The cents the peer spent under QuickPay on [dayKey], the reader's own day, or 0 for any other day. */
    fun peerCents(peer: QuickPayDoc?, dayKey: String): Long =
        peer?.takeIf { it.dayKey == dayKey }?.spentCents?.coerceIn(0, MAX_CENTS) ?: 0

    /**
     * [peerCents] for a reader that [isPaired]: a paired peer whose count has not arrived yet, as right after the
     * pairing or when its document was lost, may already have spent the day's limit, so its count fills the day
     * ([MAX_CENTS]) and QuickPay asks for the confirmation until one arrives. Without a pairing there is no peer.
     */
    fun pairedPeerCents(isPaired: Boolean, peer: QuickPayDoc?, dayKey: String): Long =
        if (isPaired && peer == null) MAX_CENTS else peerCents(peer, dayKey)

    /**
     * The peer's open send of the invoice with [paymentHash] that still counts, or null. One counts until the peer
     * drops it, unless Spark's own list shows its attempt failed ([failedIds], the ids of failed payments, which are
     * the keys they went out under) or it [isStale]. The start bounds every open send, so its invoice's expiry
     * decides nothing here.
     */
    fun pendingSend(peer: List<OpenSend>, paymentHash: String, failedIds: Set<String>, nowSecs: Long): OpenSend? =
        peer.firstOrNull { send ->
            send.paymentHash.equals(paymentHash, ignoreCase = true) &&
                send.key !in failedIds &&
                !isStale(send, nowSecs)
        }

    /** The peer's open transfers to the Spark wallet with the identity key [sparkPayee], in either case. */
    fun transfers(peer: List<OpenSend>, sparkPayee: String): List<OpenSend> =
        peer.filter { it.sparkPayee.equals(sparkPayee, ignoreCase = true) }

    /**
     * Whether [send] holds only if Spark lists it: it started [OPEN_SEND_HOLD_SECS] or longer before [nowSecs], or
     * after it. Starts are cut to the reader's clock on arrival, so a later one means that clock went back since,
     * and the send then falls to the shared key, as an unreadable list does.
     */
    fun isStale(send: OpenSend, nowSecs: Long): Boolean =
        send.startedAtSecs <= nowSecs - OPEN_SEND_HOLD_SECS || send.startedAtSecs > nowSecs

    /**
     * The peer's [arrived] sends as the reader stores them over the [stored] ones: a send whose key is already known
     * keeps the earlier of its two starts, so a peer whose clock runs ahead, and whose every start is cut to the
     * reader's now on arrival, does not renew its sends each time its document arrives again.
     */
    fun keptStarts(arrived: List<OpenSend>, stored: List<OpenSend>): List<OpenSend> {
        val starts = stored.associate { it.key to it.startedAtSecs }
        return arrived.map { send ->
            starts[send.key]?.let { send.copy(startedAtSecs = minOf(it, send.startedAtSecs)) } ?: send
        }
    }

    /** [invoices] as the reader keeps them at [nowSecs]: no expiry further ahead than [MAX_EXPIRY_AHEAD_SECS]. */
    internal fun bounded(invoices: List<PeerInvoice>, nowSecs: Long): List<PeerInvoice> =
        invoices.map { it.copy(expiresAtSecs = it.expiresAtSecs.coerceAtMost(nowSecs + MAX_EXPIRY_AHEAD_SECS)) }

    /**
     * [sends] as the reader keeps them at [nowSecs]: no start later than now, so a send of a peer whose clock runs
     * ahead still goes stale.
     */
    internal fun boundedSends(sends: List<OpenSend>, nowSecs: Long): List<OpenSend> =
        sends.map { it.copy(startedAtSecs = it.startedAtSecs.coerceIn(0, nowSecs)) }
}

/** An unexpired invoice the writer created: its payment hash in lowercase hex and its expiry in epoch seconds. */
data class PeerInvoice(val paymentHash: String, val expiresAtSecs: Long)

/**
 * The writer's own unexpired invoices, which the reader refuses to pay. In binary: the [FORMAT] byte, the count, then
 * 40 bytes an invoice, so the [MAX_INVOICES] that expire last stay well under the carrier's 100 KB. A reader refuses
 * another format, and ignores whatever follows the invoices the count declares, which is where a later build adds to
 * this format.
 */
class InvoicesDoc(val invoices: List<PeerInvoice>) {
    companion object {
        /** The most invoices a document carries. */
        const val MAX_INVOICES = 1_000

        /** The layout this build writes and reads. */
        const val FORMAT = 1

        fun decode(body: ByteArray): InvoicesDoc {
            val reader = WireReader(body)
            if (reader.byte() != FORMAT) throw LinkError.Malformed()
            val count = reader.int()
            if (count !in 0..MAX_INVOICES) throw LinkError.Malformed()
            return InvoicesDoc(List(count) { PeerInvoice(reader.fixed(LinkCrypto.HASH_BYTES).toHex(), reader.long()) })
        }
    }

    /** The invoices that expire last, at most [MAX_INVOICES]; one whose hash is not 32 bytes of hex is left out. */
    fun encode(): ByteArray {
        val kept = invoices
            .mapNotNull { invoice -> hashBytes(invoice.paymentHash)?.let { it to invoice.expiresAtSecs } }
            .sortedByDescending { it.second }
            .take(MAX_INVOICES)
        val writer = WireWriter().byte(FORMAT).int(kept.size)
        kept.forEach { (hash, expiresAt) -> writer.fixed(hash).long(expiresAt) }
        return writer.toByteArray()
    }

    private fun hashBytes(hex: String): ByteArray? =
        runCatching { hex.lowercase().hexToBytes() }.getOrNull()?.takeIf { it.size == LinkCrypto.HASH_BYTES }
}

/**
 * What the writer spent under QuickPay on [dayKey], an ISO date by its own clock, in US cents. A writer that has
 * spent nothing yet publishes [LinkGuards.NO_DAY].
 */
@Serializable
data class QuickPayDoc(val dayKey: String, val spentCents: Long) {
    internal fun validated(): QuickPayDoc {
        if (dayKey.length > MAX_DAY_KEY || spentCents < 0) throw LinkError.Malformed()
        return this
    }
}

/** An ISO date's length. */
private const val MAX_DAY_KEY = 10

/**
 * A send the writer handed to Spark, or is about to, whose outcome it has not learned. [key] is the idempotency key
 * it goes out under, which Spark keeps as the payment's id. An invoice's send has its [paymentHash] and
 * [expiresAtSecs]; a transfer to a Spark address has the [sparkPayee] identity key it pays, in hex. [startedAtSecs]
 * alone bounds how long the reader holds back for it ([LinkGuards.isStale]); no reader uses [expiresAtSecs].
 *
 * A transfer's key is random per device, so unlike an invoice's it is not shared: before the phone publishes
 * transfers, the watch has to reuse a stale phone transfer's listed key, or hold transfers without the time limit.
 * The phone publishes none today.
 */
@Serializable
data class OpenSend(
    val key: String,
    val paymentHash: String? = null,
    val sparkPayee: String? = null,
    val expiresAtSecs: Long? = null,
    val startedAtSecs: Long = 0,
)

/** The writer's open sends, at most [MAX_SENDS]: the newest. */
@Serializable
data class SendsDoc(val sends: List<OpenSend>) {
    companion object {
        /** The most open sends a document carries. */
        const val MAX_SENDS = 200
    }

    internal fun validated(): SendsDoc {
        val isMalformed = sends.size > MAX_SENDS || sends.any { send ->
            listOfNotNull(send.key, send.paymentHash, send.sparkPayee).any { it.length > MAX_SEND_FIELD }
        }
        if (isMalformed) throw LinkError.Malformed()
        return this
    }

    internal fun newest(): SendsDoc = SendsDoc(sends.sortedByDescending { it.startedAtSecs }.take(MAX_SENDS))
}

/**
 * What a device does with the peer's guard documents. Each replaces what the last one of its kind said, and arrives
 * with its invoice expiries and send starts bounded by this device's clock ([LinkGuards.MAX_EXPIRY_AHEAD_SECS]). The
 * implementations store them where the device's own guards read them, apart from the device's own state, keep a
 * known send's earlier start ([LinkGuards.keptStarts]), and read them only while a pairing exists.
 */
interface PeerStateListener {
    /** The peer's unexpired invoices, which this device refuses to pay. */
    suspend fun applyInvoices(invoices: List<PeerInvoice>)

    suspend fun applyQuickPay(quickPay: QuickPayDoc)

    suspend fun applySends(sends: List<OpenSend>)

    /**
     * The pairing ended or a new one was made: the peer's invoices, count and open sends are dropped. A failure does
     * not stop the pairing's end, so the implementation logs it before it rethrows. After an unpair, what stays
     * behind is not read. After a re-pair, it holds until the new peer's documents replace it, which they do as the
     * pairing is noted, a count included.
     */
    suspend fun clearPeerState()
}

/** Longer than any key, hash or identity key an open send names. */
private const val MAX_SEND_FIELD = 200
