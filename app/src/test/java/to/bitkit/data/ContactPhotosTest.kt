package to.bitkit.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.size.Size
import coil3.toUri
import com.synonym.vssclient.KeyVersion
import com.synonym.vssclient.VssItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.serializers.PubkyStoreSerializer
import to.bitkit.models.BackupCategory
import to.bitkit.models.PubkyContactEdit
import to.bitkit.models.PubkyProfileData
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** The photos are picked on an iPhone with the same wallet: what it writes is written here by hand. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class ContactPhotosTest : BaseUnitTest() {
    private companion object {
        const val ALICE = "pubkyalice"
        const val BOB = "pubkybob"
        const val ME = "pubkyme"
        const val RING = "pubkyring"
        val PHOTO = "photo".toByteArray()
    }

    @get:Rule(order = 1)
    val folder = TemporaryFolder()

    private val context = mock<Context>()
    private val client = mock<VssBackupClient>()
    private val store = mock<PubkyStore>()
    private val storeData = MutableStateFlow(PubkyStoreData())
    private val entries = mutableMapOf<String, ByteArray>()
    private val requests = mutableListOf<String>()
    private var isDown = false
    private val sut by lazy { ContactPhotos(context, testDispatcher, client, store) }

    @Before
    fun setUp() {
        whenever(context.filesDir).thenReturn(folder.root)
        whenever(store.data).thenReturn(storeData)
        whenever { store.update(any()) }.doSuspendableAnswer {
            storeData.update(it.getArgument<(PubkyStoreData) -> PubkyStoreData>(0))
        }
        whenever { client.setup(any()) }.thenReturn(Result.success(Unit))
        whenever { client.listKeys() }.doSuspendableAnswer {
            request("list") { entries.keys.map { KeyVersion(it, 1) } }
        }
        whenever { client.getObject(any()) }.doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            // The stored edits use no photo, so nothing else keeps one in the backup.
            val value = if (key == BackupCategory.METADATA.name) "{}".toByteArray() else entries[key]
            request("get $key") { value?.let { bytes -> VssItem(key, bytes, 1) } }
        }
        whenever { client.putObject(any(), any()) }.doSuspendableAnswer {
            val (key, value) = it.getArgument<String>(0) to it.getArgument<ByteArray>(1)
            request("put $key") { VssItem(key, value, 1).also { entries[key] = value } }
        }
        whenever { client.deleteObject(any()) }.doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            request("delete $key") { entries.remove(key) != null }
        }
    }

    @Test
    fun `a photo is restored from its own entry and then stays on the phone`() = test {
        val reference = pick(PHOTO)

        assertContentEquals(PHOTO, sut.photo(reference))
        isDown = true
        assertContentEquals(PHOTO, sut.photo(reference))
    }

    @Test
    fun `a photo goes from the phone once no identity's edit uses it, and stays in the backup`() = test {
        val first = pick("first".toByteArray())
        edit(RING, BOB, first)
        val second = pick("second".toByteArray())
        listOf(first, second).forEach { sut.photo(it) }

        sut.backUp()
        assertEquals(setOf(first, second), files().toSet(), "the other identity's edit still needs the first photo")

        edit(RING, BOB, null)
        sut.backUp()
        assertEquals(listOf(second), files())

        edit(ME, ALICE, null)
        sut.backUp()
        assertTrue(files().isEmpty())
        assertEquals(setOf(first, second), entries.keys)
    }

    @Test
    fun `a photo another phone uses in a later edit still shows after it was replaced here`() = test {
        val first = pick("first".toByteArray())
        sut.photo(first)
        sut.backUp()
        pick("second".toByteArray())
        sut.backUp()

        // The other phone never loaded the photo, so only the backup has it.
        edit(ME, ALICE, first)
        sut.backUp()

        assertContentEquals("first".toByteArray(), sut.photo(first))
    }

    @Test
    fun `a photo the backup lacks is uploaded, also after a failure`() = test {
        val reference = pick(PHOTO)
        sut.photo(reference)
        entries.clear()

        isDown = true
        assertFailsWith<AppError> { sut.backUp() }
        isDown = false
        sut.backUp()

        assertContentEquals(PHOTO, entries[reference])
    }

    @Test
    fun `a photo the other phone deleted is uploaded again when the later edit uses it`() = test {
        val reference = pick(PHOTO)
        sut.photo(reference)
        sut.backUp()
        entries.clear()

        sut.checkAgain()
        sut.backUp()

        assertContentEquals(PHOTO, entries[reference])
    }

    @Test
    fun `a photo deleted after it was found is uploaded again once another goes unused`() = test {
        val reference = pick(PHOTO)
        val other = add("other".toByteArray())
        edit(ME, BOB, other)
        listOf(reference, other).forEach { sut.photo(it) }
        sut.backUp()
        // The older Bitkit on the other phone deletes it only after this phone merged its edits and found the photo.
        entries -= reference

        edit(ME, BOB, null)
        sut.backUp()
        assertContentEquals(PHOTO, entries[reference])

        requests.clear()
        sut.backUp()
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `a start uploads the used photos the backup lacks and deletes none`() = test {
        val reference = pick(PHOTO)
        val other = add("other".toByteArray())
        edit(ME, BOB, other)
        listOf(reference, other).forEach { sut.photo(it) }
        sut.backUp()
        entries.clear()
        // Another phone's edit that isn't here yet can still use it.
        edit(ME, BOB, null)

        assertEquals(setOf(reference), sut.missingInBackup())
        sut.upload(reference)

        assertEquals(setOf(reference), entries.keys)
        assertEquals(setOf(reference, other), files().toSet())
    }

    @Test
    fun `a photo whose upload at a start failed is uploaded by the next backup`() = test {
        val reference = pick(PHOTO)
        val other = add("other".toByteArray())
        edit(ME, BOB, other)
        listOf(reference, other).forEach { sut.photo(it) }
        sut.backUp()
        entries -= reference
        assertEquals(setOf(reference), sut.missingInBackup())
        isDown = true
        assertFailsWith<AppError> { sut.upload(reference) }

        isDown = false
        edit(ME, BOB, other)
        sut.backUp()

        assertContentEquals(PHOTO, entries[reference])
    }

    @Test
    fun `a photo that went unused since a start looked isn't uploaded`() = test {
        val reference = pick(PHOTO)
        sut.photo(reference)
        entries.clear()
        assertEquals(setOf(reference), sut.missingInBackup())

        edit(ME, ALICE, null)
        sut.upload(reference)

        assertTrue(entries.isEmpty())
    }

    @Test
    fun `a photo an earlier build only took for backed up is uploaded once it's here`() = test {
        val reference = add(PHOTO)
        val stored = """{"contactPhotosInBackup":["$reference"]}"""
        storeData.value = PubkyStoreSerializer.readFrom(stored.byteInputStream())
        edit(ME, ALICE, reference)
        sut.backUp()
        assertEquals(emptyList(), requests, "there is nothing here to upload")

        sut.photo(reference)
        entries.clear()
        sut.backUp()

        assertContentEquals(PHOTO, entries[reference])
    }

    @Test
    fun `a photo missing here and in the backup isn't taken for backed up once it's here`() = test {
        val reference = pick(PHOTO)
        entries.clear()
        sut.backUp()
        assertTrue(entries.isEmpty())

        // The other phone uploads it late, and its older Bitkit deletes it again once it was shown here.
        entries[reference] = PHOTO
        sut.photo(reference)
        entries.clear()
        sut.backUp()

        assertContentEquals(PHOTO, entries[reference])
    }

    @Test
    fun `only a change of the photos asks the server`() = test {
        sut.backUp()
        assertEquals(emptyList(), requests, "without a photo there is nothing to ask for")

        sut.photo(pick(PHOTO))
        requests.clear()
        sut.backUp()
        assertEquals(listOf("list"), requests)
        requests.clear()
        sut.backUp()
        assertEquals(emptyList(), requests)
    }

    @Test
    fun `a broken, oversized or missing photo is refused`() = test {
        val large = ByteArray(ContactPhotos.MAX_BYTES + 1)
        val broken = reference(PHOTO)
        entries += mapOf(reference(large) to large, broken to "other".toByteArray())

        listOf(reference(large), broken, reference("missing".toByteArray())).forEach {
            edit(ME, ALICE, it)
            assertFailsWith<ContactPhotoNotFound> { sut.photo(it) }
        }

        assertTrue(files().isEmpty())
        listOf("pubky://alice/pub/1", "contact-photo:../../secret", "contact-photo:", "${broken}0", broken.uppercase())
            .forEach { assertFalse(ContactPhotos.isReference(it), it) }
    }

    @Test
    fun `a wipe removes the photos, and a load that ends after it brings none back`() = test {
        val reference = pick(PHOTO)
        sut.photo(reference)

        storeData.value = PubkyStoreData()
        sut.clear()
        assertTrue(files().isEmpty())
        sut.photo(reference)

        assertTrue(files().isEmpty())
        assertEquals(setOf(reference), entries.keys, "the backup stays for a restore, as the rest of it does")
    }

    @Test
    fun `a contact's photo is loaded from here, and a failed one is asked for again only later`() = test {
        var now = 0L
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(now)
        }
        val factory = ContactPhotoFetcher.Factory(sut, PubkyImageCacheEpoch(), clock)
        val options = Options(ApplicationProvider.getApplicationContext(), size = Size.ORIGINAL)
        val reference = reference(PHOTO)
        val load = suspend { assertNotNull(factory.create(reference.toUri(), options, mock())).fetch() }

        repeat(2) { assertFailsWith<AppError> { load() } }
        assertEquals(listOf("get $reference"), requests)
        entries[reference] = PHOTO
        now += PUBKY_IMAGE_TRANSIENT_FAILURE_TTL.inWholeMilliseconds
        val image = load() as SourceFetchResult

        assertContentEquals(PHOTO, image.source.source().readByteArray())
        assertNull(factory.create("pubky://alice/pub/1".toUri(), options, mock()), "a public photo loads as before")
    }

    private fun <T> request(name: String, answer: () -> T): Result<T> {
        requests += name
        return if (isDown) Result.failure(AppError("offline")) else Result.success(answer())
    }

    /** Another phone's edit of the contact with a photo it picked, merged here. */
    private fun pick(photo: ByteArray): String = add(photo).also { edit(ME, ALICE, it) }

    private fun add(photo: ByteArray): String = reference(photo).also { entries[it] = photo }

    private fun edit(owner: String, contact: String, image: String?) = storeData.update {
        val edits = it.contactEdits[owner].orEmpty() - contact
        val edit = image?.let { contact to PubkyContactEdit(PubkyProfileData("Al", "", image)) }
        it.copy(contactEdits = it.contactEdits + (owner to edits + listOfNotNull(edit)))
    }

    private fun files() = File(folder.root, "contact-photos").list().orEmpty().toList()

    private fun reference(photo: ByteArray) = "contact-photo:" +
        MessageDigest.getInstance("SHA-256").digest(photo).joinToString("") { "%02x".format(it) }
}
