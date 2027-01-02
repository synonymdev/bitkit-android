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
     * Uploads the photos the backup lacks and deletes those no edit uses any more here. The backup of the edits calls it
     * once they are stored. The backup keeps every photo: a later edit from another phone may still use one, and nothing
     * here can tell.
     */
    suspend fun backUp() = withContext(ioDispatcher) {
        val used = mutex.withLock {
            usedReferences().also { used ->
                directory.listFiles().orEmpty().filter { it.name !in used }.forEach { it.delete() }
            }
        }
        // Once one goes unused, the others are looked for too: an older Bitkit on the other phone may have deleted one
        // since. A photo that isn't here can't be uploaded, so it alone asks for nothing.
        val known = pubkyStore.data.first().contactPhotosFoundInBackup
        if (used.containsAll(known) && (used - known).none { file(it) != null }) return@withContext

        vssBackupClient.ensureSetupForUpload()
        val stored = vssBackupClient.listKeys().getOrThrow().map { it.key }.toSet()
        // One another phone is still to upload stays unrecorded, so it isn't taken for backed up once it's here too.
        val uploaded = (used - stored).filter { reference ->
            file(reference)?.let { vssBackupClient.putObject(reference, it).getOrThrow() } != null
        }
        pubkyStore.update { it.copy(contactPhotosFoundInBackup = used.intersect(stored) + uploaded) }
    }

    /**
     * The photos here that an edit uses and the backup lacks. Unlike [backUp] it deletes none, as another phone's
     * edit that isn't here yet can still use one. The missing ones no longer count as backed up, so if one's upload
     * fails, the next metadata backup brings it.
     */
    suspend fun missingInBackup(): Set<String> = withContext(ioDispatcher) {
        val kept = usedReferences().filterTo(mutableSetOf()) { file(it) != null }
        if (kept.isEmpty()) return@withContext kept
        vssBackupClient.ensureSetupForUpload()
        val missing = kept - vssBackupClient.listKeys().getOrThrow().map { it.key }.toSet()
        if (missing.isNotEmpty()) {
            pubkyStore.update { it.copy(contactPhotosFoundInBackup = it.contactPhotosFoundInBackup - missing) }
        }
        missing
    }

    /** Uploads the photo [reference] if an edit still uses it. */
    suspend fun upload(reference: String) = withContext(ioDispatcher) {
        val photo = file(reference)?.takeIf { reference in usedReferences() } ?: return@withContext
        vssBackupClient.putObject(reference, photo).getOrThrow()
        Unit
    }

    /**
     * Has the next backup look at the stored photos again, once the edits of a stored copy were restored or merged: an
     * older Bitkit on the other phone may have deleted a photo that a later edit here still uses.
     */
    suspend fun checkAgain() = pubkyStore.update { it.copy(contactPhotosFoundInBackup = emptySet()) }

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

        /** Well above the photos the iPhone app makes. */
        const val MAX_BYTES = 262_144

        fun isReference(uri: String): Boolean = REFERENCE.matches(uri)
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
