package to.bitkit.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import to.bitkit.ext.fromBase64
import to.bitkit.ext.fromHex
import to.bitkit.ext.toHex
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
        private val shared = """{"version":2,"createdAt":1700000000000,"stores":{"$identityHex":""" +
            """{"appId":"$appIdHex","generation":2,"sequence":18446744073709551615,"data":"{\"a\":\"/é\"}"}}}"""
        private val sharedData = """{"a":"/é"}""".encodeToByteArray()

        /** The same file in bitkit-ios: a stored backup, and beside it the bytes each identity's store has to give. */
        private val sample = requireNotNull(PaykitStoreBackupTest::class.java.getResource("/paykit-store-backup.json"))
            .readBytes()
        private val sampleData = Json.parseToJsonElement(sample.decodeToString()).jsonObject
            .getValue("expectedDataBase64").jsonObject
            .mapValues { it.value.jsonPrimitive.content.fromBase64() }
    }

    private fun decode(json: String) = PaykitStoreBackup.decode(json.encodeToByteArray())

    private fun copy(generation: ULong, sequence: ULong, appId: ByteArray = Companion.appId, data: Int = 1) =
        PaykitStoreCopy(appId, generation, sequence, byteArrayOf(data.toByte()))

    @Test
    fun `a store is written as both apps write it`() {
        val copy = PaykitStoreCopy(appId, 2uL, ULong.MAX_VALUE, sharedData)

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
        assertContentEquals(sharedData, copy.data)
        assertNull(backup.copyOf(other))
        assertFalse(backup.isFromLaterVersion)
    }

    @Test
    fun `any text of a store comes back byte for byte, also after another identity's was saved or removed`() {
        val (first, second) = sampleData.keys.map { it.fromHex() }
        val third = ByteArray(32) { 7 }
        assertNotNull(PaykitStoreBackup.decode(sample).copyOf(first))
        val again = sampleData.entries.fold(PaykitStoreBackup.decode(null)) { backup, (owner, data) ->
            backup.with(owner.fromHex(), PaykitStoreCopy(appId, 1uL, 1uL, data))
        }
        for (backup in listOf(PaykitStoreBackup.decode(sample), again)) {
            val saved = backup.with(third, copy(1uL, 1uL)).encode(1)
            for ((owner, data) in sampleData) {
                val copy = assertNotNull(PaykitStoreBackup.decode(saved).copyOf(owner.fromHex()))
                assertContentEquals(data, copy.data)
            }
            val app = assertNotNull(backup.copyOf(first)).appId
            val left = assertNotNull(PaykitStoreBackup.decode(saved).without(first, app, 9uL, 0uL)).encode(1)
            assertNull(PaykitStoreBackup.decode(left).copyOf(first))
            val kept = assertNotNull(PaykitStoreBackup.decode(left).copyOf(second))
            assertContentEquals(sampleData.getValue(second.toHex()), kept.data)
        }
    }

    @Test
    fun `a store that is no text isn't written, and one that isn't all text counts as none`() {
        val broken = listOf(byteArrayOf(-1, -17), byteArrayOf('a'.code.toByte(), 0xC3.toByte()))
        for (data in broken) {
            assertFailsWith<CharacterCodingException> {
                PaykitStoreBackup.decode(null).with(identity, PaykitStoreCopy(appId, 1uL, 1uL, data))
            }
        }

        val stored = shared.encodeToByteArray()
        assertNotNull(PaykitStoreBackup.decode(stored).copyOf(identity))
        stored[stored.indexOf(0xC3.toByte())] = 'a'.code.toByte()
        assertNull(PaykitStoreBackup.decode(stored).copyOf(identity))
        assertNull(decode(shared.replace("é", "\\ud800")).copyOf(identity), "Half of a character")
    }

    @Test
    fun `another identity's store that isn't all text is left out, and this one's is written`() {
        val backup = decode(shared.replace("é", "\\ud800")).with(other, copy(1uL, 1uL))

        val written = PaykitStoreBackup.decode(backup.encode(createdAtMs = 1))

        assertContentEquals(copy(1uL, 1uL).data, assertNotNull(written.copyOf(other)).data)
        assertNull(written.copyOf(identity))
    }

    @Test
    fun `another identity's store is left out too when only a part that isn't read here is no text`() {
        val half = "\\ud800"
        val parts = listOf(
            """"$identityHex":{"later":"$half"}""",
            """"$identityHex":{"later":[{"part":"$half"}]}""",
            """"$identityHex":{"$half":1}""",
            """"$identityHex":"$half"""",
            """"$half":{}""",
        )
        for (part in parts) {
            val backup = decode("""{"version":2,"createdAt":1,"stores":{$part}}""").with(other, copy(1uL, 1uL))

            val written = backup.encode(createdAtMs = 1).decodeToString()

            assertTrue(written.startsWith("""{"version":2,"createdAt":1,"stores":{"$otherHex":{"""), "$part: $written")
        }
    }

    @Test
    fun `another identity's store stays as it was stored`() {
        val theirs = """"$otherHex":{"appId":"x","generation":1.5,"laterPart":[null]}"""

        val written = decode("""{"version":2,"createdAt":1,"stores":{$theirs,"$identityHex":{}}}""")
            .with(identity, copy(1uL, 1uL)).encode(createdAtMs = 7).decodeToString()

        val start = """{"version":2,"createdAt":7,"stores":{$theirs,"$identityHex":{"appId":"""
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
    fun `a store of this identity that can't be read counts as none`() {
        val entry = """"appId":"$appIdHex","generation":1,"sequence":1,"data":"a""""
        val readable = """{"version":2,"createdAt":1,"stores":{"$identityHex":{$entry}}}"""
        assertNotNull(decode(readable).copyOf(identity))

        val broken = listOf(
            entry.replace(appIdHex, "0f"),
            entry.replace(appIdHex, "zz".repeat(16)),
            entry.replace(""""data":"a"""", """"data":{"a":1}"""),
            entry.replace(""""generation":1""", """"generation":-1"""),
            entry.replace(""","sequence":1""", ""),
        )
        for (stored in broken) {
            val backup = decode("""{"version":2,"createdAt":1,"stores":{"$identityHex":{$stored}}}""")
            assertNull(backup.copyOf(identity), stored)
            assertFalse(backup.isAheadOf(identity, copy(0uL, 0uL)), stored)
        }
    }

    @Test
    fun `a backup that can't be read counts as none and is replaced`() {
        val version = """"version":2"""
        val texts = listOf(
            "",
            "no json",
            "[]",
            "{}",
            "{$version}",
            """{$version,"stores":[]}""",
            shared.replace("$version,", ""),
            shared.replace(version, """"version":"x""""),
            shared.replace(version, """"version":0"""),
        )
        val notText = shared.encodeToByteArray().also { it[it.indexOf(0xC3.toByte())] = 'a'.code.toByte() }
        for (stored in texts.map { it.encodeToByteArray() } + notText) {
            val name = stored.decodeToString()
            val backup = PaykitStoreBackup.decode(stored)
            assertFalse(backup.isFromLaterVersion, name)
            assertNull(backup.copyOf(identity), name)
            val replaced = decode(backup.with(identity, copy(1uL, 1uL)).encode(1).decodeToString())
            assertNotNull(replaced.copyOf(identity), name)
        }
    }

    @Test
    fun `a later version's backup is told from one that can't be read, whatever its stores look like`() {
        val stored = listOf(
            shared.replace(""""version":2""", """"version":3"""),
            """{"version":3,"stores":"elsewhere"}""",
        )
        for (later in stored) {
            assertTrue(decode(later).isFromLaterVersion, later)
            assertNull(decode(later).copyOf(identity), later)
            assertNull(decode(later).without(identity, appId, ULong.MAX_VALUE, ULong.MAX_VALUE), later)
        }
    }
}
