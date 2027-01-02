package to.bitkit.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import to.bitkit.data.serializers.PubkyStoreSerializer
import to.bitkit.models.PubkyContactEdits
import to.bitkit.models.PubkyPublicKeyFormat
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

    /**
     * Clears the session's data but keeps the migration history, so a profile deleted on pubky.app stays deleted, the
     * Ring identities' contacts and every identity's edits, so signing in again shows them, which contacts the user
     * deleted, so no import brings them back, and what is known of the identities' apps.
     */
    suspend fun reset() {
        store.updateData { it.signedOut() }
    }

    /** Empties the whole store, for the wallet wipe only. */
    suspend fun clear() {
        store.updateData { PubkyStoreData() }
    }
}

@Serializable
data class PubkyStoreData(
    val ownerPublicKey: String? = null,
    /** Public key whose profile [cachedName] and [cachedImageUri] were cached from. */
    val cachedProfileOwner: String? = null,
    val cachedName: String? = null,
    val cachedImageUri: String? = null,
    /** The contacts' profiles as each identity edited them. */
    val contactEdits: PubkyContactEdits = emptyMap(),
    /** The contacts last read from the Paykit wallet with the last name seen, shown until it is read again. */
    val contactNames: Map<String, String> = emptyMap(),
    /** The pictures of those contacts as last seen, where they had one. */
    val contactImages: Map<String, String> = emptyMap(),
    /**
     * The contacts whose pubky showed a connected app at its last look-up, keyed by the identity's canonical pubky. A
     * payment request to them is offered before the next one.
     */
    val contactsWithApp: Map<String, Set<String>> = emptyMap(),
    /** Identities Bitkit has seen a pubky.app profile for, so a profile deleted there is not moved back from Bitkit. */
    val pubkyAppProfileOwners: Set<String> = emptySet(),
    /** Identities whose Bitkit avatar is still to be moved to pubky.app, retried on each profile load. */
    val pubkyAppAvatarPending: Set<String> = emptySet(),
    /**
     * The avatars of those, as another phone can save Bitkit's copy of the profile without them. An earlier version
     * noted none.
     */
    val pubkyAppAvatarUris: Map<String, String> = emptyMap(),
    /** Identities whose Paykit v0.1 payment endpoints were removed after the update, so it runs once for each. */
    val legacyPaykitEndpointsRemoved: Set<String> = emptySet(),
    /** Identities whose removal the user asked for, as by a sign-out, until it is done: it waits for nothing. */
    val legacyPaykitEndpointsWithdrawn: Set<String> = emptySet(),
    /**
     * Contacts of Pubky Ring identities, kept by Bitkit until the identity enrolls in Paykit. Keyed by the identity's
     * canonical pubky.
     */
    val ringContacts: Map<String, List<RingContact>> = emptyMap(),
    /**
     * Contacts the user deleted, keyed by the identity's canonical pubky, until they add them again. The Shop import
     * skips them, and no Allowance pays them. Those of the backup and of other devices are added, so one the wallet
     * keeps as a contact was added again since.
     */
    val deletedContacts: Map<String, Set<String>> = emptyMap(),
    /**
     * What each app the user approved on this phone calls itself, by its App ID and keyed by the identity's canonical
     * pubky: one app can be connected to several identities, each through a link of its own.
     */
    val authorizedAppNames: Map<String, Map<String, String>> = emptyMap(),
    /**
     * App IDs of the disconnected apps with nothing left to end, keyed by the identity's canonical pubky: one app can
     * be disconnected from one identity and connected to another. Paykit lists a removed app for good, so without this
     * its access would be ended again at every start.
     */
    val disconnectedApps: Map<String, Set<String>> = emptyMap(),
    /**
     * The photos of the contacts' edits that [ContactPhotos] last found in the backup or uploaded. Not
     * `contactPhotosInBackup`, in which an earlier build also kept photos it never uploaded.
     */
    val contactPhotosFoundInBackup: Set<String> = emptySet(),
) {
    /** What stays once the identity signed out, as [PubkyStore.reset] tells. */
    fun signedOut() = PubkyStoreData(
        pubkyAppProfileOwners = pubkyAppProfileOwners,
        pubkyAppAvatarPending = pubkyAppAvatarPending,
        pubkyAppAvatarUris = pubkyAppAvatarUris,
        contactEdits = contactEdits,
        ringContacts = ringContacts,
        deletedContacts = deletedContacts,
        legacyPaykitEndpointsRemoved = legacyPaykitEndpointsRemoved,
        legacyPaykitEndpointsWithdrawn = legacyPaykitEndpointsWithdrawn,
        authorizedAppNames = authorizedAppNames,
        disconnectedApps = disconnectedApps,
        contactPhotosFoundInBackup = contactPhotosFoundInBackup,
    )

    fun cachedProfile(): PubkyCachedProfile? = cachedProfileOwner?.let {
        PubkyCachedProfile(publicKey = it, name = cachedName.orEmpty(), imageUri = cachedImageUri)
    }

    /** With the avatar of [publicKey] still to be moved, and its [uri] once the profile was saved without it. */
    fun withAvatarPending(publicKey: String, uri: String? = null) = copy(
        pubkyAppAvatarPending = pubkyAppAvatarPending + publicKey,
        pubkyAppAvatarUris = if (uri == null) pubkyAppAvatarUris else pubkyAppAvatarUris + (publicKey to uri),
    )

    fun withoutAvatarPending(publicKey: String) = copy(
        pubkyAppAvatarPending = pubkyAppAvatarPending - publicKey,
        pubkyAppAvatarUris = pubkyAppAvatarUris - publicKey,
    )

    /** Whether they were removed once and the user didn't ask for it again since. */
    fun hasRemovedLegacyPaykitEndpoints(publicKey: String): Boolean =
        !hasWithdrawnLegacyPaykitEndpoints(publicKey) &&
            legacyPaykitEndpointsRemoved.any { PubkyPublicKeyFormat.matches(it, publicKey) }

    fun hasWithdrawnLegacyPaykitEndpoints(publicKey: String): Boolean =
        legacyPaykitEndpointsWithdrawn.any { PubkyPublicKeyFormat.matches(it, publicKey) }

    /** With the removal the user asked for [publicKey] owed, or not any more. */
    fun withLegacyPaykitWithdrawal(publicKey: String, isOwed: Boolean): PubkyStoreData {
        val others = legacyPaykitEndpointsWithdrawn.filterNot { PubkyPublicKeyFormat.matches(it, publicKey) }.toSet()
        return copy(legacyPaykitEndpointsWithdrawn = if (isOwed) others + publicKey else others)
    }
}

/** A Ring identity's contact: its canonical pubky and the name the import saw or the user gave it. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RingContact(
    val publicKey: String,
    val name: String,
    /**
     * Whether the Shop import added it, not the user, who can have deleted it on Bitkit 3.2. Written only if so, as
     * bitkit-ios, which shares the backup, doesn't know it.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val isFromShop: Boolean = false,
)

data class PubkyCachedProfile(
    val publicKey: String,
    val name: String,
    val imageUri: String?,
)
