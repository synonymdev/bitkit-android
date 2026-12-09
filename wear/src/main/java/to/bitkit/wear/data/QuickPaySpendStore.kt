package to.bitkit.wear.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** What the watch's QuickPay payments added up to today, in US cents, for the daily limit. */
interface QuickPaySpendStore {
    /**
     * Adds [cents] to the spend of [dayKey], an ISO date, unless that takes the day above [capCents] together with
     * [peerCents] of that day, what the paired phone spent on it, or the watch's own spend of the day above
     * [ownCapCents]. Returns the day it was added to, or null when it was not. A day earlier than the one last counted
     * does not start a new count: the payment is added to the day last counted, so setting the watch's date back
     * frees nothing.
     */
    suspend fun reserve(
        dayKey: String,
        cents: Long,
        capCents: Long,
        ownCapCents: Long = capCents,
        peerCents: suspend (String) -> Long = { 0 },
    ): String?

    /** Takes [cents] out of the spend of [dayKey] again, when that is still the day counted. */
    suspend fun release(dayKey: String, cents: Long)

    /** The watch's own count, as it changes: the day last counted and its cents, or null before the first. */
    val spent: Flow<QuickPaySpend?>
}

/** What the watch counted under QuickPay on [dayKey], in US cents. */
data class QuickPaySpend(val dayKey: String, val cents: Long)

/** [QuickPaySpendStore] in the watch's settings file, so the wallet's wipe clears it with the settings. */
@Singleton
class SettingsQuickPaySpendStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) : QuickPaySpendStore {
    private val dayKey = stringPreferencesKey("quickpay_spend_day")
    private val centsKey = longPreferencesKey("quickpay_spend_cents")

    override val spent: Flow<QuickPaySpend?> = dataStore.data.map { prefs ->
        prefs[dayKey]?.let { QuickPaySpend(it, prefs[centsKey] ?: 0L) }
    }.distinctUntilChanged()

    override suspend fun reserve(
        dayKey: String,
        cents: Long,
        capCents: Long,
        ownCapCents: Long,
        peerCents: suspend (String) -> Long,
    ): String? {
        if (cents <= 0 || capCents <= 0 || ownCapCents <= 0) return null
        var reservedDay: String? = null
        dataStore.edit { prefs ->
            val countedDay = prefs[this.dayKey]
            val day = if (countedDay == null || dayKey > countedDay) dayKey else countedDay
            val spent = if (day == countedDay) prefs[centsKey] ?: 0L else 0L
            val peer = peerCents(day)
            if (spent < 0 || peer < 0 || cents > capCents - spent - peer || cents > ownCapCents - spent) return@edit
            prefs[this.dayKey] = day
            prefs[centsKey] = spent + cents
            reservedDay = day
        }
        return reservedDay
    }

    override suspend fun release(dayKey: String, cents: Long) {
        if (cents <= 0) return
        dataStore.edit { prefs ->
            if (prefs[this.dayKey] != dayKey) return@edit
            prefs[centsKey] = ((prefs[centsKey] ?: 0L) - cents).coerceAtLeast(0L)
        }
    }
}
