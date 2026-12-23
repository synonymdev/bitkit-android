package to.bitkit.models

import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PaykitWalletBackupTest {
    private val identity = ByteArray(32) { 0xAB.toByte() }
    private val other = ByteArray(32) { 0xCD.toByte() }
    private val identityHex = "ab".repeat(32)
    private val otherHex = "cd".repeat(32)

    @Test
    fun `parts another version wrote are written back unchanged`() {
        val stored = """{"signerIds":{"$identityHex":"00ff"},""" +
            """"receipts":[{"id":"r1","sats":18446744073709551615,"note":null}],"laterPart":1.5}"""

        val backup = Json.decodeFromString<PaykitWalletBackup>(stored)

        assertEquals(stored, Json.encodeToString(backup))
        assertContentEquals(byteArrayOf(0, 0xFF.toByte()), backup.signerId(identity))
        assertNull(backup.signerId(other), "Another identity's is never this one's")
    }

    @Test
    fun `a missing or unreadable signer id reads as none`() {
        listOf(
            "{}",
            """{"signerIds":null}""",
            """{"signerIds":{}}""",
            """{"signerIds":{"$identityHex":null}}""",
            """{"signerIds":{"$identityHex":"no hex"}}""",
            """{"receipts":[]}""",
        ).forEach { assertNull(Json.decodeFromString<PaykitWalletBackup>(it).signerId(identity), it) }
    }

    @Test
    fun `a new signer id replaces its identity's own and leaves the rest`() {
        val backup = Json.decodeFromString<PaykitWalletBackup>(
            """{"signerIds":{"$identityHex":"01","$otherHex":"02"},"laterPart":1}"""
        )

        val changed = backup.withSignerId(identity, byteArrayOf(3), nowMs = 5)

        assertEquals(
            """{"signerIds":{"$identityHex":{"id":"03","at":5},"$otherHex":"02"},"laterPart":1}""",
            Json.encodeToString(changed),
        )
        assertContentEquals(byteArrayOf(3), changed.signerId(identity))
        assertEquals(changed, changed.withSignerId(identity, byteArrayOf(3), nowMs = 9), "The same ID keeps its time")
    }

    @Test
    fun `a new signer id is later than the one it replaces, also with a clock behind`() {
        val replaced = Json.decodeFromString<PaykitWalletBackup>(
            """{"signerIds":{"$identityHex":{"id":"01","at":100}}}"""
        )

        val changed = replaced.withSignerId(identity, byteArrayOf(2), nowMs = 5)

        assertContentEquals(byteArrayOf(2), (changed + replaced).signerId(identity))
        assertContentEquals(byteArrayOf(2), (replaced + changed).signerId(identity))
    }

    @Test
    fun `another phone's parts are added, and of one identity's signer ids the later one stays`() {
        val third = "ef".repeat(32)
        val own = Json.decodeFromString<PaykitWalletBackup>(
            """{"signerIds":{"$identityHex":{"id":"01","at":2},"$third":"03"}}"""
        )
        val stored = Json.decodeFromString<PaykitWalletBackup>(
            """{"signerIds":{"$identityHex":{"id":"02","at":1},"$otherHex":"04","$third":{"id":"05","at":1}},""" +
                """"laterPart":[1]}"""
        )

        val merged = own + stored

        assertEquals(
            """{"signerIds":{"$identityHex":{"id":"01","at":2},"$third":{"id":"05","at":1},"$otherHex":"04"},""" +
                """"laterPart":[1]}""",
            Json.encodeToString(merged),
        )
        assertEquals(merged, merged + stored, "Nothing is missing once both phones' parts are here")
        assertEquals(merged, stored + own)
        assertEquals(stored, PaykitWalletBackup() + stored)
        assertEquals(own, own + PaykitWalletBackup())
    }

    @Test
    fun `another phone's records are added one by one and only when missing`() {
        val own = Json.decodeFromString<PaykitWalletBackup>(
            """{"usdtContacts":{"me":{"shared":"mine"}},"receipts":["a"],"sentRequests":{"me":{"1":{"note":"mine"}}}}"""
        )
        val stored = Json.decodeFromString<PaykitWalletBackup>(
            """{"usdtContacts":{"me":{"shared":"theirs","b":"2"},"other":{"c":"3"}},"receipts":["a","b"],""" +
                """"sentRequests":{"me":{"1":{"note":"theirs","paidAt":5},"2":{}}}}"""
        )

        val merged = own + stored

        assertEquals(
            """{"usdtContacts":{"me":{"shared":"mine","b":"2"},"other":{"c":"3"}},"receipts":["a","b"],""" +
                """"sentRequests":{"me":{"1":{"note":"mine","paidAt":5},"2":{}}}}""",
            Json.encodeToString(merged),
        )
        assertEquals(merged, merged + stored)
    }

    @Test
    fun `only a backup without parts is empty`() {
        assertTrue(PaykitWalletBackup().isEmpty)
        assertFalse(PaykitWalletBackup().withSignerId(identity, byteArrayOf(1)).isEmpty)
    }
}
