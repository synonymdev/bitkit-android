package to.bitkit.models

import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitStoreBackupTest {
    companion object {
        private val identity = ByteArray(32) { 0xAB.toByte() }
        private val other = ByteArray(32) { 0xCD.toByte() }
        private val identityHex = "ab".repeat(32)
        private val otherHex = "cd".repeat(32)
        private val appId = ByteArray(16) { 0x0F }
        private val appIdHex = "0f".repeat(16)

        // What bitkit-ios writes for the same store.
        private val shared = """{"version":1,"createdAt":1700000000000,"stores":{"$identityHex":""" +
            """{"appId":"$appIdHex","generation":2,"sequence":18446744073709551615,"data":"/+8="}}}"""
    }

    private fun decode(json: String) = PaykitStoreBackup.decode(json.encodeToByteArray())

    private fun copy(generation: ULong, sequence: ULong, appId: ByteArray = Companion.appId, data: Int = 1) =
        PaykitStoreCopy(appId, generation, sequence, byteArrayOf(data.toByte()))

    @Test
    fun `a store is written as both apps write it`() {
        val copy = PaykitStoreCopy(appId, 2uL, ULong.MAX_VALUE, byteArrayOf(-1, -17))

        val written = PaykitStoreBackup.decode(null).with(identity, copy).encode(createdAtMs = 1_700_000_000_000)

        assertEquals(shared, written.decodeToString())
    }

    @Test
    fun `a store both apps write is read, for its own identity only`() {
        val backup = decode(shared)

        val copy = assertNotNull(backup.copyOf(identity))
        assertContentEquals(appId, copy.appId)
        assertEquals(2uL, copy.generation)
        assertEquals(ULong.MAX_VALUE, copy.sequence)
        assertContentEquals(byteArrayOf(-1, -17), copy.data)
        assertNull(backup.copyOf(other))
        assertFalse(backup.isFromLaterVersion)
    }

    @Test
    fun `another identity's store stays as it was stored`() {
        val theirs = """"$otherHex":{"appId":"x","generation":1.5,"laterPart":[null]}"""

        val written = decode("""{"version":1,"createdAt":1,"stores":{$theirs,"$identityHex":{}}}""")
            .with(identity, copy(1uL, 1uL)).encode(createdAtMs = 7).decodeToString()

        val start = """{"version":1,"createdAt":7,"stores":{$theirs,"$identityHex":{"appId":"""
        assertTrue(written.startsWith(start), written)
    }

    @Test
    fun `only the same app's store from later in its feed is ahead of a copy`() {
        val backup = PaykitStoreBackup.decode(null).with(identity, copy(3uL, 5uL))

        val ahead = listOf(copy(3uL, 4uL), copy(2uL, 9uL))
        val notAhead = listOf(
            copy(3uL, 5uL),
            copy(3uL, 6uL),
            copy(4uL, 0uL),
            copy(0uL, 0uL, appId = ByteArray(16)),
        )
        ahead.forEach { assertTrue(backup.isAheadOf(identity, it), "${it.generation}/${it.sequence}") }
        notAhead.forEach { assertFalse(backup.isAheadOf(identity, it), "${it.generation}/${it.sequence}") }
        assertFalse(backup.isAheadOf(other, copy(0uL, 0uL)), "Another identity's is never this one's")
    }

    @Test
    fun `only the app that ended loses its store`() {
        val backup = PaykitStoreBackup.decode(null).with(identity, copy(1uL, 1uL)).with(other, copy(2uL, 2uL))

        val left = assertNotNull(backup.without(identity, appId, 1uL, 1uL))
        assertNull(left.copyOf(identity))
        assertNotNull(left.copyOf(other))
        assertNull(backup.without(identity, ByteArray(16), 1uL, 1uL), "Another phone's app")
        assertNull(left.without(identity, appId, 1uL, 1uL), "Nothing is stored")
        val later = decode(shared.replace(""""version":1""", """"version":2"""))
        assertNull(later.without(identity, appId, ULong.MAX_VALUE, ULong.MAX_VALUE))
    }

    @Test
    fun `an app that ended loses no store from later in its feed`() {
        val backup = PaykitStoreBackup.decode(null).with(identity, copy(3uL, 5uL))

        for ((generation, sequence) in listOf(3uL to 4uL, 2uL to 9uL)) {
            assertNull(backup.without(identity, appId, generation, sequence), "$generation/$sequence")
        }
        for ((generation, sequence) in listOf(3uL to 5uL, 3uL to 6uL, 4uL to 0uL)) {
            assertNotNull(backup.without(identity, appId, generation, sequence), "$generation/$sequence")
        }
    }

    @Test
    fun `a backup that can't be read counts as none and is replaced`() {
        val unreadable = listOf("", "no json", "[]", "{}", """{"version":"x","stores":{}}""", """{"version":1}""")
        for (stored in unreadable) {
            val backup = decode(stored)
            assertFalse(backup.isFromLaterVersion, stored)
            assertNull(backup.copyOf(identity), stored)
            assertNotNull(decode(backup.with(identity, copy(1uL, 1uL)).encode(1).decodeToString()).copyOf(identity))
        }
    }

    @Test
    fun `a store of this identity that can't be read counts as none`() {
        val entry = """"appId":"$appIdHex","generation":1,"sequence":1,"data":"AQ==""""
        val readable = """{"version":1,"createdAt":1,"stores":{"$identityHex":{$entry}}}"""
        assertNotNull(decode(readable).copyOf(identity))

        val broken = listOf(
            entry.replace(appIdHex, "0f"),
            entry.replace(appIdHex, "zz".repeat(16)),
            entry.replace("AQ==", "?"),
            entry.replace(""""generation":1""", """"generation":-1"""),
            entry.replace(""","sequence":1""", ""),
        )
        for (stored in broken) {
            val backup = decode("""{"version":1,"createdAt":1,"stores":{"$identityHex":{$stored}}}""")
            assertNull(backup.copyOf(identity), stored)
            assertFalse(backup.isAheadOf(identity, copy(0uL, 0uL)), stored)
        }
    }

    @Test
    fun `a later version's backup is told from one that can't be read, whatever its stores look like`() {
        val stored = listOf(
            shared.replace(""""version":1""", """"version":2"""),
            """{"version":2,"stores":"elsewhere"}""",
        )
        for (later in stored) {
            assertTrue(decode(later).isFromLaterVersion, later)
            assertNull(decode(later).copyOf(identity), later)
        }
    }
}
