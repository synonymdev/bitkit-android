package to.bitkit.data.backup

import kotlinx.serialization.SerializationException
import org.junit.Test
import to.bitkit.data.keychain.Keychain
import to.bitkit.di.json
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PaykitLegacyBackupStoreTest : BaseUnitTest() {
    private val values = mutableMapOf<String, String>()
    private val sut = PaykitLegacyBackupStore(memoryKeychain(values), json)

    @Test
    fun `the usdt transfers that paid a v0 1 request are told, also once a restore cleared what was verified`() {
        keep(
            """{"attempts":[],"receipts":[${receipt("42161:0xAA:0")},${receipt("42161:0xbb:1", verified = false)},""" +
                """${receipt("42161:0xcc:2", """"beforeRequest":null,""")}]}""",
        )

        assertEquals(setOf("42161:0xaa:0", "42161:0xbb:1", "42161:0xcc:2"), sut.paidUsdtTransfers())
    }

    @Test
    fun `a usdt transfer that came too late, too early or with too little paid no v0 1 request`() {
        keep(
            """{"receipts":[${receipt("short", underpaid = true)},${receipt("late", afterExpiry = true)},""" +
                """${receipt("early", """"beforeRequest":true,""")}]}""",
        )

        assertEquals(emptySet(), sut.paidUsdtTransfers())
    }

    @Test
    fun `a wallet without v0 1 usdt payments has none`() {
        values[Keychain.Key.PAYKIT_LEGACY_BACKUP.name] = "{}"
        assertEquals(emptySet(), sut.paidUsdtTransfers())

        keep("null")
        assertEquals(emptySet(), sut.paidUsdtTransfers())
    }

    @Test
    fun `nobody knows which usdt transfers paid while the records are missing or unreadable`() {
        assertFailsWith<IllegalStateException> { sut.paidUsdtTransfers() }

        keep("""{"receipts":[{"paymentId":"42161:0xaa:0"}]}""")
        assertFailsWith<SerializationException> { sut.paidUsdtTransfers() }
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
