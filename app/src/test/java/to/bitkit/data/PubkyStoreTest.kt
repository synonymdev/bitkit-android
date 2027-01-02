package to.bitkit.data

import kotlinx.coroutines.test.runTest
import org.junit.Test
import to.bitkit.data.serializers.PubkyStoreSerializer
import to.bitkit.models.PubkyContactEdit
import to.bitkit.models.PubkyProfileData
import to.bitkit.models.UNKNOWN_EDIT_IDENTITY
import to.bitkit.test.forEachCase
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PubkyStoreTest {
    @Test
    fun `cachedProfile exposes the cached name and image only with their owner`() {
        val withOwner = PubkyStoreData(
            ownerPublicKey = "pubkybob",
            cachedProfileOwner = "pubkyalice",
            cachedName = "Alice",
            cachedImageUri = "pubky://avatar",
        )
        listOf(
            Triple("with owner", withOwner, PubkyCachedProfile("pubkyalice", "Alice", "pubky://avatar")),
            Triple("without owner", PubkyStoreData(ownerPublicKey = "pubkyalice", cachedName = "Alice"), null),
        ).forEachCase({ it.first }) { (case, data, expected) -> assertEquals(expected, data.cachedProfile(), case) }
    }

    @Test
    fun `stored data without a cached profile owner exposes no cached profile`() = runTest {
        val stored = """{"ownerPublicKey":"pubkyalice","cachedName":"Alice","cachedImageUri":"pubky://avatar"}"""

        val data = PubkyStoreSerializer.readFrom(stored.byteInputStream())

        assertEquals("Alice", data.cachedName)
        assertNull(data.cachedProfile())
    }

    @Test
    fun `ring contacts are stored under their json keys`() = runTest {
        val stored = """{"ringContacts":{"pubkyalice":[{"publicKey":"pubkybob","name":"Bob"}]}}"""

        val data = PubkyStoreSerializer.readFrom(stored.byteInputStream())

        assertEquals(mapOf("pubkyalice" to listOf(RingContact("pubkybob", "Bob"))), data.ringContacts)
    }

    @Test
    fun `deleted contacts are stored under their json keys`() = runTest {
        val stored = """{"deletedContacts":{"pubkyalice":["pubkybob"]}}"""

        val data = PubkyStoreSerializer.readFrom(stored.byteInputStream())

        assertEquals(mapOf("pubkyalice" to setOf("pubkybob")), data.deletedContacts)
    }

    @Test
    fun `the names and finished disconnects of apps are stored under their json keys`() = runTest {
        val stored = """{"authorizedAppNames":{"pubkyalice":{"07":"shop.example"}},"disconnectedApps":""" +
            """{"pubkyalice":["08"]}}"""

        val data = PubkyStoreSerializer.readFrom(stored.byteInputStream())

        assertEquals(mapOf("pubkyalice" to mapOf("07" to "shop.example")), data.authorizedAppNames)
        assertEquals(mapOf("pubkyalice" to setOf("08")), data.disconnectedApps)
    }

    @Test
    fun `edits of a version before 3-3 go to the identity they were kept for`() = runTest {
        val alice = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        val overrides = """"contactProfileOverrides":{"pubkybob":{"name":"Bob","bio":""}}"""
        val edits = mapOf("pubkybob" to PubkyContactEdit(PubkyProfileData("Bob", ""), updatedAt = 0))
        listOf("""{"ownerPublicKey":"$alice",$overrides}""" to alice, "{$overrides}" to UNKNOWN_EDIT_IDENTITY)
            .forEachCase({ it.second }) { (stored, identity) ->
                val data = PubkyStoreSerializer.readFrom(stored.byteInputStream())

                assertEquals(mapOf(identity to edits), data.contactEdits)
                val written = ByteArrayOutputStream().also { PubkyStoreSerializer.writeTo(data, it) }.toByteArray()
                assertEquals(data, PubkyStoreSerializer.readFrom(written.inputStream()))
            }
    }

    @Test
    fun `a sign-out keeps the edits, ring contacts and deleted contacts of every identity`() {
        val data = PubkyStoreData(
            ownerPublicKey = "pubkyalice",
            contactNames = mapOf("pubkybob" to "Bob"),
            contactEdits = mapOf("pubkyalice" to mapOf("pubkybob" to PubkyContactEdit(PubkyProfileData("Bob", "")))),
            ringContacts = mapOf("pubkyalice" to listOf(RingContact("pubkybob", "Bob"))),
            deletedContacts = mapOf("pubkyalice" to setOf("pubkycarol")),
            authorizedAppNames = mapOf("pubkyalice" to mapOf("07" to "shop.example")),
            disconnectedApps = mapOf("pubkyalice" to setOf("08")),
            contactPhotosFoundInBackup = setOf("contact-photo:1"),
            contactsWithApp = mapOf("pubkyalice" to setOf("pubkybob")),
        )

        val expected = data.copy(ownerPublicKey = null, contactNames = emptyMap(), contactsWithApp = emptyMap())
        assertEquals(expected, data.signedOut())
    }
}
