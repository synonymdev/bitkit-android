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

        assertEquals(
            """{"signerIds":{"$identityHex":"03","$otherHex":"02"},"laterPart":1}""",
            Json.encodeToString(backup.withSignerId(identity, byteArrayOf(3))),
        )
    }

    @Test
    fun `another phone's parts and signer ids are added and this phone's stay`() {
        val third = "ef".repeat(32)
        val own = Json.decodeFromString<PaykitWalletBackup>(
            """{"signerIds":{"$identityHex":"01","$third":"03"},"usdtContacts":{"a":"1"}}"""
        )
        val stored = Json.decodeFromString<PaykitWalletBackup>(
            """{"signerIds":{"$identityHex":"02","$otherHex":"04"},"usdtContacts":{"b":"2"},"receipts":[1]}"""
        )

        val merged = own + stored

        assertEquals(
            """{"signerIds":{"$identityHex":"01","$third":"03","$otherHex":"04"},""" +
                """"usdtContacts":{"a":"1"},"receipts":[1]}""",
            Json.encodeToString(merged),
        )
        assertEquals(merged, merged + stored, "Nothing is missing once both phones' parts are here")
        assertEquals(stored, PaykitWalletBackup() + stored)
        assertEquals(own, own + PaykitWalletBackup())
    }

    @Test
    fun `only a backup without parts is empty`() {
        assertTrue(PaykitWalletBackup().isEmpty)
        assertFalse(PaykitWalletBackup().withSignerId(identity, byteArrayOf(1)).isEmpty)
    }
}
