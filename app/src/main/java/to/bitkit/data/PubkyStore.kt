package to.bitkit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import to.bitkit.data.serializers.PubkyStoreSerializer
import to.bitkit.models.PubkyProfileData
import javax.inject.Inject
import javax.inject.Singleton

private val Context.pubkyDataStore: DataStore<PubkyStoreData> by dataStore(
    fileName = "pubky.json",
    serializer = PubkyStoreSerializer,
)

@Singleton
class PubkyStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val store = context.pubkyDataStore

    val data: Flow<PubkyStoreData> = store.data

    suspend fun update(transform: (PubkyStoreData) -> PubkyStoreData) {
        store.updateData(transform)
    }

    /** Clears the session's data but keeps the migration history, so a profile deleted on pubky.app stays deleted. */
    suspend fun reset() {
        store.updateData {
            PubkyStoreData(
                pubkyAppProfileOwners = it.pubkyAppProfileOwners,
                pubkyAppAvatarPending = it.pubkyAppAvatarPending,
                legacyPaykitEndpointsRemoved = it.legacyPaykitEndpointsRemoved,
            )
        }
    }
}

@Serializable
data class PubkyStoreData(
    val ownerPublicKey: String? = null,
    /** Public key whose profile [cachedName] and [cachedImageUri] were cached from. */
    val cachedProfileOwner: String? = null,
    val cachedName: String? = null,
    val cachedImageUri: String? = null,
    val contactProfileOverrides: Map<String, PubkyProfileData> = emptyMap(),
    /** Identities Bitkit has seen a pubky.app profile for, so a profile deleted there is not moved back from Bitkit. */
    val pubkyAppProfileOwners: Set<String> = emptySet(),
    /** Identities whose Bitkit avatar is still to be moved to pubky.app, retried on each profile load. */
    val pubkyAppAvatarPending: Set<String> = emptySet(),
    /** Identities whose Paykit v0.1 payment endpoints were removed after the update, so it runs once for each. */
    val legacyPaykitEndpointsRemoved: Set<String> = emptySet(),
) {
    fun cachedProfile(): PubkyCachedProfile? = cachedProfileOwner?.let {
        PubkyCachedProfile(publicKey = it, name = cachedName.orEmpty(), imageUri = cachedImageUri)
    }
}

data class PubkyCachedProfile(
    val publicKey: String,
    val name: String,
    val imageUri: String?,
)
