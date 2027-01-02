package to.bitkit.data

import android.content.Context
import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Buffer
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.backup.ensureSetupForUpload
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.BackupCategory
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

/**
 * The photos picked for contacts, which only an iPhone with the same wallet offers so far. Nobody else sees them: each
 * is a file here and an entry of its own in the encrypted backup, so however many there are, the backup with the
 * contacts' edits stays small. An edit keeps only its photo's reference, which is the entry's key too.
 */
@Singleton
class ContactPhotos @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val vssBackupClient: VssBackupClient,
    private val pubkyStore: PubkyStore,
) {
    private val directory get() = File(context.filesDir, "contact-photos")
    private val mutex = Mutex()

    /** The photo from this phone, else from the backup, such as after a restore. */
    suspend fun photo(reference: String): ByteArray = withContext(ioDispatcher) {
        file(reference)?.let { return@withContext it }
        vssBackupClient.setup().getOrThrow()
        val photo = vssBackupClient.getObject(reference).getOrThrow()?.value?.takeIf { it.isIntact(reference) }
            ?: throw ContactPhotoNotFound()
        mutex.withLock {
            // Its contact may have been deleted, or the wallet wiped, while it loaded.
            if (reference in usedReferences()) {
                runSuspendCatching { write(photo, reference) }
                    .onFailure { Logger.warn("Failed to keep a contact photo", it, context = TAG) }
            }
        }
        photo
    }

    /**
     * Uploads the photos the backup lacks and deletes those no edit uses any more, here and there. The backup of the
     * edits calls it once they are stored, on every phone. So a listed photo has its edit there already, and one that
     * neither the edits here nor those stored use is unused. Another phone can store an edit with such a photo just
     * before it goes, and then finds it still listed, so the stored edits are read again and it is put back.
     */
    suspend fun backUp() = withContext(ioDispatcher) {
        val used = mutex.withLock {
            usedReferences().also { used ->
                directory.listFiles().orEmpty().filter { it.name !in used }.forEach { it.delete() }
            }
        }
        if (used == pubkyStore.data.first().contactPhotosInBackup) return@withContext

        vssBackupClient.ensureSetupForUpload()
        // A backup that fails after this may have stored a photo already.
        pubkyStore.update { it.copy(contactPhotosInBackup = UNKNOWN) }
        val stored = vssBackupClient.listKeys().getOrThrow().map { it.key }.filter { it.startsWith(PREFIX) }.toSet()
        (used - stored).forEach { reference ->
            file(reference)?.let { vssBackupClient.putObject(reference, it).getOrThrow() }
        }
        val unused = stored - used
        if (unused.isNotEmpty()) {
            storedReferences()?.let { deleteUnused(unused - it) }
        }
        pubkyStore.update { it.copy(contactPhotosInBackup = used) }
    }

    private suspend fun deleteUnused(unused: Set<String>) {
        if (unused.isEmpty()) return
        val photos = unused.associateWith { vssBackupClient.getObject(it).getOrThrow()?.value }
        unused.forEach { vssBackupClient.deleteObject(it).getOrThrow() }
        val usedSince = storedReferences().orEmpty()
        photos.forEach { (reference, photo) ->
            if (reference in usedSince && photo?.isIntact(reference) == true) {
                vssBackupClient.putObject(reference, photo).getOrThrow()
            }
        }
    }

    /** The photos the stored edits use; null without stored edits. */
    private suspend fun storedReferences(): Set<String>? =
        vssBackupClient.getObject(BackupCategory.METADATA.name).getOrThrow()?.value
            ?.let { referencesIn(it.decodeToString()) }

    /**
     * Has the next backup look at the stored photos again, once the edits of the [stored] copy were restored or merged:
     * a photo of theirs may be unused here by then, and before it saw a later edit here, the other phone may have
     * deleted the photo the edit uses. Without a photo there and here, there is nothing to look for.
     */
    suspend fun checkAgain(stored: ByteArray) {
        val hasPhotos = referencesIn(stored.decodeToString()).isNotEmpty()
        pubkyStore.update {
            if (hasPhotos || it.contactPhotosInBackup.isNotEmpty()) it.copy(contactPhotosInBackup = UNKNOWN) else it
        }
    }

    /** For the wallet wipe, once the edits are gone. The backup keeps its photos with the rest of it, for a restore. */
    suspend fun clear() = withContext(ioDispatcher) {
        mutex.withLock { directory.deleteRecursively() }
        Unit
    }

    private suspend fun usedReferences(): Set<String> = pubkyStore.data.first().contactEdits.values
        .flatMap { it.values }
        .mapNotNull { it.profile.image }
        .filterTo(mutableSetOf(), ::isReference)

    private fun file(reference: String): ByteArray? = File(directory, reference)
        .takeIf { isReference(reference) && it.isFile }
        ?.readBytes()
        ?.takeIf { it.isIntact(reference) }

    private fun write(photo: ByteArray, reference: String) {
        directory.mkdirs()
        File(directory, reference).writeBytes(photo)
    }

    private fun ByteArray.isIntact(reference: String): Boolean = size <= MAX_BYTES &&
        reference == PREFIX + MessageDigest.getInstance("SHA-256").digest(this)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

    companion object {
        private const val TAG = "ContactPhotos"
        private const val PREFIX = "contact-photo:"
        private val REFERENCE = Regex("$PREFIX[0-9a-f]{64}")

        /** Equals no edits' photos, so the next backup looks at the stored ones. */
        private val UNKNOWN = setOf("")

        /** Well above the photos the iPhone app makes. */
        const val MAX_BYTES = 262_144

        fun isReference(uri: String): Boolean = REFERENCE.matches(uri)

        private fun referencesIn(edits: String): Set<String> = REFERENCE.findAll(edits).map { it.value }.toSet()
    }
}

class ContactPhotoNotFound : AppError("Contact photo is missing or broken")

/** Loads a contact's photo for Coil. Its disk cache gets no copy, so the photo goes with [ContactPhotos]. */
class ContactPhotoFetcher(
    private val reference: String,
    private val options: Options,
    private val contactPhotos: ContactPhotos,
    private val cacheEpoch: PubkyImageCacheEpoch,
    private val failures: PubkyImageFailureCache,
) : Fetcher {
    override suspend fun fetch(): FetchResult {
        failures.recentFailure(reference)?.let { throw PubkyImageRecentlyFailedError(it) }
        val epoch = cacheEpoch.current()
        val photo = runSuspendCatching { contactPhotos.photo(reference) }
            .onFailure { failures.remember(reference, it, epoch) }
            .getOrThrow()
        val source = ImageSource(Buffer().apply { write(photo) }, options.fileSystem)
        return SourceFetchResult(source, null, dataSource = DataSource.DISK)
    }

    class Factory(
        private val contactPhotos: ContactPhotos,
        private val cacheEpoch: PubkyImageCacheEpoch,
        clock: Clock,
    ) : Fetcher.Factory<Uri> {
        private val failures = PubkyImageFailureCache(cacheEpoch, clock)

        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            val reference = data.toString()
            if (!ContactPhotos.isReference(reference)) return null
            return ContactPhotoFetcher(reference, options, contactPhotos, cacheEpoch, failures)
        }
    }
}
