package to.bitkit.wear.data

import to.bitkit.wear.models.PhoneSettings
import to.bitkit.wearlink.OpenSend
import to.bitkit.wearlink.PeerInvoice
import to.bitkit.wearlink.QuickPayDoc
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.minutes

/** How a piece of the phone's state reached the watch. */
sealed interface PhoneStateSource {
    /**
     * The phone's backup on VSS, which the watch only reads; [createdAtMs] is when the phone wrote it, by the
     * phone's clock, or null when the backup does not say.
     */
    data class Backup(val createdAtMs: Long?) : PhoneStateSource

    /** The paired phone's live push over the link; [changedAtMs] is the phone's time of the change. */
    data class Push(val changedAtMs: Long) : PhoneStateSource
}

/**
 * Where the phone's state lands on the watch, whichever way it travelled. Every source of it, the backup import and
 * the paired phone's push today, feeds this one sink, and the sink alone decides which of two versions holds. What
 * reads the state afterwards, such as the QuickPay check, reads the stores and never learns where a value came from,
 * so another source can be added, or one replaced, without touching a reader.
 */
interface PhoneStateSink {
    /**
     * Adopts [settings] unless something newer from the phone already holds; returns whether it did. [syncedAtMs] is
     * the watch's own time of this read.
     */
    suspend fun applySettings(settings: PhoneSettings, source: PhoneStateSource, syncedAtMs: Long): Boolean

    /** [source] holds no readable settings: QuickPay goes off, unless a pushed version holds. */
    suspend fun onSettingsMissing(source: PhoneStateSource)

    /** The pairing ended: the next backup import holds again, whatever its age. */
    suspend fun onPushSourceGone()

    /** The phone's own unexpired invoices, which the watch refuses to pay; they replace the ones it said before. */
    suspend fun applyPeerInvoices(invoices: List<PeerInvoice>)

    /** What the phone spent under QuickPay on its day, which counts against the watch's daily limit on that day. */
    suspend fun applyPeerQuickPay(quickPay: QuickPayDoc)

    /** The phone's open sends, whose invoices the watch does not pay while they are open. */
    suspend fun applyPeerSends(sends: List<OpenSend>)

    /** The phone's count and open sends no longer hold, as when the pairing ended. */
    suspend fun clearPeerState()
}

/**
 * [PhoneStateSink] over [SettingsStore]. A push always holds: the link has already put the pushes in order and
 * refused replays, so the newest push is the phone's current state. A backup holds only when the phone wrote it
 * after the last push the watch applied, by the phone's own clock on both, so an older backup never undoes a
 * QuickPay change that already arrived live. A watch that was never pushed anything imports as before.
 *
 * A push's time is the phone's, and a phone whose clock ran ahead would leave a time that no later backup passes.
 * So the time kept is never later than the watch's own clock plus [MAX_PUSH_AHEAD]: the settings of such a push are
 * still adopted, and a backup the phone writes afterwards holds again.
 *
 * The cap cannot tell a phone that runs ahead from a watch that runs behind: on a watch whose clock is more than
 * [MAX_PUSH_AHEAD] behind the phone's, a push is kept as older than it is, and a backup the phone wrote in between
 * can bring the older settings back until the next push or backup. `docs/wear.md`, Push against import, states it.
 */
@Singleton
class SettingsPhoneStateSink @Inject constructor(
    private val settingsStore: SettingsStore,
    private val peerGuardStore: PeerGuardStore,
) : PhoneStateSink {
    companion object {
        /** How far ahead of the watch's clock the phone's time of a push is still taken as it is. */
        val MAX_PUSH_AHEAD = 5.minutes
    }

    override suspend fun applySettings(settings: PhoneSettings, source: PhoneStateSource, syncedAtMs: Long): Boolean {
        when (source) {
            is PhoneStateSource.Push -> {
                val latestMs = syncedAtMs + MAX_PUSH_AHEAD.inWholeMilliseconds
                settingsStore.applyPushedSettings(settings, syncedAtMs, source.changedAtMs.coerceAtMost(latestMs))
            }
            is PhoneStateSource.Backup -> {
                val pushedAtMs = settingsStore.pushedSettingsAtMs()
                if (pushedAtMs != null && (source.createdAtMs ?: 0) <= pushedAtMs) return false
                settingsStore.applyPhoneSettings(settings, syncedAtMs)
            }
        }
        return true
    }

    override suspend fun onSettingsMissing(source: PhoneStateSource) {
        if (settingsStore.pushedSettingsAtMs() != null) return
        settingsStore.clearQuickPay()
    }

    override suspend fun onPushSourceGone() = settingsStore.clearPushedSettingsAt()

    override suspend fun applyPeerInvoices(invoices: List<PeerInvoice>) = peerGuardStore.setInvoices(invoices)

    override suspend fun applyPeerQuickPay(quickPay: QuickPayDoc) = peerGuardStore.setQuickPay(quickPay)

    override suspend fun applyPeerSends(sends: List<OpenSend>) = peerGuardStore.setSends(sends)

    override suspend fun clearPeerState() = peerGuardStore.clear()
}
