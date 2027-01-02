package to.bitkit.data.backup

import kotlinx.serialization.SerializationException
import org.junit.Test
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.WalletBackupRestorePendingError
import to.bitkit.di.json
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PaykitLegacyBackupStoreTest : BaseUnitTest() {
    private val values = mutableMapOf<String, String>()
    private val sut = PaykitLegacyBackupStore(memoryKeychain(values), json)

    @Test
    fun `the usdt transfers of v0 1 are told, also once a restore cleared what was verified`() {
        keep(
            """{"attempts":[],"receipts":[${receipt("42161:0xAA:0")},${receipt("42161:0xbb:1", verified = false)},""" +
                """${receipt("42161:0xcc:2", """"beforeRequest":null,""")}]}""",
        )

        assertEquals(setOf("42161:0xaa:0", "42161:0xbb:1", "42161:0xcc:2"), sut.recordedUsdtTransfers())
    }

    @Test
    fun `a usdt transfer that came too late, too early or with too little is told too`() {
        keep(
            """{"receipts":[${receipt("short", underpaid = true)},${receipt("late", afterExpiry = true)},""" +
                """${receipt("early", """"beforeRequest":true,""")}]}""",
        )

        assertEquals(setOf("short", "late", "early"), sut.recordedUsdtTransfers())
    }

    @Test
    fun `a new wallet has none before its backup was ever read`() {
        assertEquals(emptySet(), sut.recordedUsdtTransfers())
    }

    @Test
    fun `an updated wallet knows its own v0 1 usdt payments before its backup was read`() {
        values[Keychain.Key.PAYKIT_USDT_PAYMENTS.name] =
            """{"attempts":[],"receipts":[${receipt("42161:0xaa:0")},{"paymentId":"42161:0xbb:1"}]}"""

        assertEquals(setOf("42161:0xaa:0", "42161:0xbb:1"), sut.recordedUsdtTransfers())
    }

    @Test
    fun `nobody knows the usdt transfers of v0 1 until the restore is finished`() {
        val pendingKeys = listOf(
            Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name,
            Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name,
        )
        for (key in pendingKeys) {
            values[key] = ""
            assertFailsWith<WalletBackupRestorePendingError>(key) { sut.recordedUsdtTransfers() }
            values -= key
        }

        keep("""{"receipts":[${receipt("42161:0xaa:0")}]}""")
        assertEquals(setOf("42161:0xaa:0"), sut.recordedUsdtTransfers())
    }

    @Test
    fun `a wallet without v0 1 usdt payments has none`() {
        values[Keychain.Key.PAYKIT_LEGACY_BACKUP.name] = "{}"
        assertEquals(emptySet(), sut.recordedUsdtTransfers())

        for (usdt in listOf("null", """{"attempts":[],"receipts":null}""")) {
            keep(usdt)
            assertEquals(emptySet(), sut.recordedUsdtTransfers(), usdt)
        }
    }

    @Test
    fun `a transfer only this phone recorded is told beside the kept ones, also if the capture couldn't read it`() {
        // Without its amount, which the capture needs, it leaves out the whole record.
        values[Keychain.Key.PAYKIT_USDT_PAYMENTS.name] = """{"receipts":[{"paymentId":"42161:0xAA:0"}]}"""

        keep("""{"attempts":[{"quoteId":"q"}],"receipts":[]}""")
        assertEquals(setOf("42161:0xaa:0"), sut.recordedUsdtTransfers())

        keep("""{"receipts":[${receipt("42161:0xbb:1")}]}""")
        assertEquals(setOf("42161:0xaa:0", "42161:0xbb:1"), sut.recordedUsdtTransfers())
    }

    @Test
    fun `damaged kept fields aren't replaced by this phone's record, which lacks another phone's payments`() {
        values[Keychain.Key.PAYKIT_USDT_PAYMENTS.name] = """{"receipts":[${receipt("42161:0xaa:0")}]}"""

        val oneDamaged = """{"receipts":[${receipt("42161:0xbb:1")},{"wallet":"w"}]}"""
        for (kept in listOf("not json", """{"paymentState":{"usdt":$oneDamaged}}""")) {
            values[Keychain.Key.PAYKIT_LEGACY_BACKUP.name] = kept
            assertFailsWith<SerializationException>(kept) { sut.recordedUsdtTransfers() }
        }
    }

    @Test
    fun `nobody knows the usdt transfers of v0 1 while the records are unreadable`() {
        for (local in listOf("not json", """{"receipts":[{"wallet":"w"}]}""")) {
            values[Keychain.Key.PAYKIT_USDT_PAYMENTS.name] = local
            assertFailsWith<SerializationException>(local) { sut.recordedUsdtTransfers() }
        }

        keep("""{"receipts":[{"wallet":"w"}]}""")
        assertFailsWith<SerializationException> { sut.recordedUsdtTransfers() }
    }

    @Test
    fun `an unreadable v0 1 usdt record isn't taken for none once the backup was read without one`() {
        values[Keychain.Key.PAYKIT_USDT_PAYMENTS.name] = """{"receipts":[{"wallet":"w"}]}"""

        for (kept in listOf("{}", """{"paymentState":{}}""", """{"paymentState":{"usdt":null}}""")) {
            values[Keychain.Key.PAYKIT_LEGACY_BACKUP.name] = kept
            assertFailsWith<SerializationException>(kept) { sut.recordedUsdtTransfers() }
        }
    }

    private fun keep(usdt: String) {
        values[Keychain.Key.PAYKIT_LEGACY_BACKUP.name] = """{"paymentState":{"usdt":$usdt}}"""
    }

    /** A receipt as the 3.2 wallet backup writes it. */
    private fun receipt(
        paymentId: String,
        beforeRequest: String = "",
        verified: Boolean = true,
        underpaid: Boolean = false,
        afterExpiry: Boolean = false,
    ) = """{"wallet":"w","identity":"i","requestId":{"paymentRequestId":"r","counterparty":"c"},""" +
        """"paymentId":"$paymentId","proofEventId":"e","verified":$verified,"transferId":"t","amountAtomic":42,""" +
        """"receivedAtMillis":1,$beforeRequest"underpaid":$underpaid,"afterExpiry":$afterExpiry}"""
}
