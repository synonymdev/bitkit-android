package to.bitkit.wear.link

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import to.bitkit.wearlink.Handshake
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.LinkRecordStore
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The watch's note of its paired phone and this install's random id, in the settings file, which a wallet wipe
 * clears: a wallet that is removed leaves no pairing behind. Nothing here is secret; the link keys are in the
 * Keystore.
 */
@Singleton
class WatchLinkStore @Inject constructor(
    private val dataStore: DataStore<Preferences>,
) : LinkRecordStore {
    companion object {
        /** The settings key of the pairing record; what the phone said for the guards is read only while it is set. */
        val RECORD_KEY = stringPreferencesKey("phone_link")
    }

    private val installIdKey = stringPreferencesKey("link_install_id")

    override val record: Flow<LinkRecord?> = dataStore.data.map { it.record() }.distinctUntilChanged()

    override suspend fun load(): LinkRecord? = dataStore.data.first().record()

    override suspend fun update(transform: (LinkRecord?) -> LinkRecord?): LinkRecord? =
        dataStore.edit { prefs ->
            val updated = transform(prefs.record())
            if (updated == null) prefs.remove(RECORD_KEY) else prefs[RECORD_KEY] = updated.encode()
        }.record()

    /** This install's id for pairings, made at first use. */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun installId(): ByteArray = dataStore.edit { prefs ->
        if (prefs[installIdKey] == null) {
            prefs[installIdKey] = ByteArray(Handshake.ID_BYTES).also(SecureRandom()::nextBytes).toHexString()
        }
    }[installIdKey].orEmpty().hexToByteArray()

    private fun Preferences.record(): LinkRecord? = this[RECORD_KEY]?.let(LinkRecord::decode)
}
