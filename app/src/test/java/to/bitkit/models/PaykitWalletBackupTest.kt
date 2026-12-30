package to.bitkit.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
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
            """{"usdtContacts":{"me":{"shared":"mine"}},"receipts":["a"],""" +
                """"sentRequests":{"me":{"1":{"note":"mine"}}},"locksReaders":{"me":{"r1":true}}}"""
        )
        val stored = Json.decodeFromString<PaykitWalletBackup>(
            """{"usdtContacts":{"me":{"shared":"theirs","b":"2"},"other":{"c":"3"}},"receipts":["a","b"],""" +
                """"sentRequests":{"me":{"1":{"note":"theirs","paidAt":5},"2":{}}},""" +
                """"locksReaders":{"me":{"r2":true},"you":{"r1":true}}}"""
        )

        val merged = own + stored

        assertEquals(
            """{"usdtContacts":{"me":{"shared":"mine","b":"2"},"other":{"c":"3"}},"receipts":["a","b"],""" +
                """"sentRequests":{"me":{"1":{"note":"mine","paidAt":5},"2":{}}},""" +
                """"locksReaders":{"me":{"r1":true,"r2":true},"you":{"r1":true}}}""",
            Json.encodeToString(merged),
        )
        assertEquals(merged, merged + stored)
    }

    @Test
    fun `what the user chose on either phone stays chosen`() {
        val own = """{"allowances":{"me":{"1":{"limits":{"perPaymentUsd":5,"monthlyUsd":50}}}},""" +
            """"subscriptions":{"me":{"a":{"dismissed":{"10":true}},"b":{"presented":true}}}}"""
        val stored = """{"allowances":{"me":{"1":{"presented":true,"later":1},"2":{"presented":true}},""" +
            """"other":{"3":{"presented":true}}},""" +
            """"subscriptions":{"me":{"a":{"presented":true,"dismissed":{"20":true}},"b":{}}}}"""
        val both = """{"allowances":{"me":{"1":{"limits":{"perPaymentUsd":5,"monthlyUsd":50},"presented":true,""" +
            """"later":1},"2":{"presented":true}},"other":{"3":{"presented":true}}},""" +
            """"subscriptions":{"me":{"a":{"presented":true,"dismissed":{"10":true,"20":true}},""" +
            """"b":{"presented":true}}}}"""
        fun backup(json: String) = Json.decodeFromString<PaykitWalletBackup>(json)

        for ((here, there) in listOf(own to stored, stored to own, both to own, both to stored)) {
            assertEquals(backup(both), backup(here) + backup(there))
        }
    }

    @Test
    fun `a name taken over from 3_2 replaces only a missing one and blocked people go`() {
        val saved = Json.decodeFromString<PaykitWalletBackup>(
            """{"legacyImport":{"$identityHex":{"names":{"a":"Alice","b":"","c":"Carol"},"later":1},""" +
                """"$otherHex":{"done":true}},"laterPart":1}"""
        )

        val names = mapOf("a" to "Alina", "b" to "Bob", "d" to "")
        val changed = saved.withLegacyNames(identity, names, blocked = setOf("c", "e"))

        assertEquals(mapOf("a" to "Alice", "b" to "Bob", "d" to ""), changed.legacyNames(identity))
        assertEquals(
            Json.parseToJsonElement(
                """{"legacyImport":{"$identityHex":{"names":{"a":"Alice","b":"Bob","d":""},"later":1},""" +
                    """"$otherHex":{"done":true}},"laterPart":1}"""
            ),
            Json.encodeToJsonElement(changed),
        )
    }

    @Test
    fun `an import with nothing to say leaves no entry and a finished one only that`() {
        val named = PaykitWalletBackup().withLegacyNames(identity, mapOf("a" to "Alice"), blocked = emptySet())

        assertTrue(PaykitWalletBackup().withLegacyNames(identity, emptyMap(), blocked = setOf("a")).isEmpty)
        assertTrue(named.withLegacyNames(identity, emptyMap(), blocked = setOf("a")).isEmpty)
        assertFalse(named.isLegacyImportDone(identity))

        val done = PaykitWalletBackup().withLegacyImportDone(identity)

        assertEquals("""{"legacyImport":{"$identityHex":{"done":true}}}""", Json.encodeToString(done))
        assertTrue(done.isLegacyImportDone(identity))
        assertFalse(done.isLegacyImportDone(other), "Another identity's is never this one's")
    }

    @Test
    fun `an import finished on either phone stays finished and both phones' names are kept`() {
        val own = PaykitWalletBackup().withLegacyNames(identity, mapOf("a" to "Alice"), blocked = emptySet())
        val stored = PaykitWalletBackup()
            .withLegacyNames(identity, mapOf("a" to "Alina", "b" to "Bob"), blocked = emptySet())
            .withLegacyImportDone(identity)

        val merged = own + stored

        assertTrue(merged.isLegacyImportDone(identity))
        assertTrue((stored + own).isLegacyImportDone(identity))
        assertEquals(mapOf("a" to "Alice", "b" to "Bob"), merged.legacyNames(identity))
    }

    @Test
    fun `a name from 3_2 is never lost to another phone that has none`() {
        fun named(vararg names: Pair<String, String>) =
            PaykitWalletBackup().withLegacyNames(identity, names.toMap(), blocked = emptySet())
        val own = named("a" to "", "b" to "Bob", "c" to "")
        val stored = named("a" to "Alice", "b" to "", "c" to "")

        val names = mapOf("a" to "Alice", "b" to "Bob", "c" to "")
        assertEquals(names, (own + stored).legacyNames(identity))
        assertEquals(names, (stored + own).legacyNames(identity))
    }

    @Test
    fun `one phone knowing a receipt as sent is enough, whichever it is`() {
        fun backup(receipt: String) = Json.decodeFromString<PaykitWalletBackup>(
            """{"sentRequests":{"me":{"request":{"status":"paid","receipt":$receipt}}}}""",
        )
        val sent = """{"msgId":"m","payments":["a"]}"""
        val unknown = """{"msgId":"m","payments":["a"],"deliveryUnknown":true}"""
        val other = """{"msgId":"other","payments":["b"],"deliveryUnknown":true}"""
        val explicit = """{"msgId":"m","payments":["a"],"deliveryUnknown":false}"""

        assertEquals(backup(sent), backup(unknown) + backup(sent))
        assertEquals(backup(sent), backup(sent) + backup(unknown))
        assertEquals(backup(unknown), backup(unknown) + backup(unknown))
        assertEquals(backup(sent), backup(sent) + backup(other))
        assertEquals(backup(sent), backup(unknown) + backup(explicit))
    }

    @Test
    fun `of two usdt transfers the one that the receipt names stays, whichever copy has it`() {
        fun backup(transfer: String) = Json.decodeFromString<PaykitWalletBackup>(
            """{"sentRequests":{"me":{"request":{"status":"paid",""" +
                """"receipt":{"msgId":"m","payments":["named"]},"usdtReceived":{"transfer":"$transfer"}}}}}""",
        )

        assertEquals(backup("named"), backup("other") + backup("named"))
        assertEquals(backup("named"), backup("named") + backup("other"))
    }

    @Test
    fun `a transfer that a receipt names is not replaced by one it doesn't name, whichever copy comes first`() {
        fun backup(request: String) =
            Json.decodeFromString<PaykitWalletBackup>("""{"sentRequests":{"me":{"request":$request}}}""")
        val receipt = """"receipt":{"msgId":"m","payments":["named"]}"""
        val merged = backup("""{"status":"paid",$receipt,"usdtReceived":{"transfer":"named"}}""")
        for (status in listOf("paid", "proofReceived")) {
            val named = backup("""{"status":"$status","usdtReceived":{"transfer":"named"}}""")
            val other = backup("""{"status":"paid",$receipt,"usdtReceived":{"transfer":"other"}}""")

            assertEquals(merged, named + other, status)
            assertEquals(merged, other + named, status)
        }
    }

    @Test
    fun `whom the user added since is no contact of 3_2, whichever phone says so`() {
        val named = PaykitWalletBackup().withLegacyNames(identity, mapOf("a" to "Alice"), blocked = emptySet())
        val added = named.withLegacyAdded(identity, setOf("a", "b"))

        assertEquals(
            """{"legacyImport":{"$identityHex":{"names":{"a":"Alice"},"added":{"a":true,"b":true}}}}""",
            Json.encodeToString(added),
        )
        assertEquals(emptyMap(), added.legacyNames(identity))
        assertEquals(emptyMap(), (added + named).legacyNames(identity))
        assertEquals(emptyMap(), (named + added).legacyNames(identity))
        assertEquals(named, added.withoutLegacyAdded(identity, setOf("a", "b")))
    }

    @Test
    fun `the first try of an import that has to wait is what counts`() {
        val waiting = PaykitWalletBackup().withLegacyImportWaiting(identity, 5)

        assertEquals("""{"legacyImport":{"$identityHex":{"waitingSince":5}}}""", Json.encodeToString(waiting))
        assertEquals(waiting, waiting.withLegacyImportWaiting(identity, 7))
        assertEquals(5, waiting.legacyImportWaitingSince(identity))
        assertNull(waiting.legacyImportWaitingSince(other))
    }

    @Test
    fun `receipts of 3_2 are added to those there, and the first look for them is what counts until none is left`() {
        val saved = PaykitWalletBackup().withLegacyReceipts(identity, mapOf("a" to "payer|r1|", "b" to "payer|r2|"))
        val looked = saved.withLegacyReceiptsLookedFor(identity, setOf("a"), 5)
        val again = looked.withLegacyReceipts(identity, mapOf("c" to "payer|r3|"))
            .withLegacyReceiptsLookedFor(identity, emptySet(), 7)

        assertNull(saved.legacyReceiptsSince(identity))
        assertEquals(mapOf("b" to "payer|r2|", "c" to "payer|r3|"), again.legacyReceipts(identity))
        assertEquals(5, again.legacyReceiptsSince(identity))
        assertEquals(emptyMap(), again.legacyReceipts(other))
        assertEquals(again.legacyReceipts(identity), again.withLegacyImportDone(identity).legacyReceipts(identity))
        assertTrue(again.withLegacyReceiptsLookedFor(identity, setOf("b", "c"), 9).isEmpty)
        assertTrue(PaykitWalletBackup().withLegacyReceipts(identity, emptyMap()).isEmpty)
    }

    @Test
    fun `a payment of 3_2 read again replaces its row, and two phones' rows are joined`() {
        fun row(kind: String) = Json.parseToJsonElement("""{"kind":"$kind"}""")
        val older = PaykitWalletBackup().withLegacyRows(identity, mapOf("a" to row("pending"), "b" to row("later")))

        val newer = older.withLegacyRows(identity, mapOf("a" to row("paid")))

        assertEquals(mapOf("a" to row("paid"), "b" to row("later")), newer.legacyRows(identity))
        assertEquals(emptyMap(), newer.legacyRows(other))
        assertTrue(PaykitWalletBackup().withLegacyRows(identity, emptyMap()).isEmpty)

        val stored = PaykitWalletBackup().withLegacyRows(identity, mapOf("a" to row("pending"), "c" to row("paid")))
        assertEquals(newer.legacyRows(identity) + ("c" to row("paid")), (newer + stored).legacyRows(identity))
    }

    @Test
    fun `a payment of 3_2 known to have gone through or failed is never pending again, whoever still says so`() {
        fun rows(vararg kinds: String) = kinds.withIndex()
            .associate { (index, kind) -> "$index" to Json.parseToJsonElement("""{"kind":"$kind"}""") }
        val settled = PaykitWalletBackup().withLegacyRows(identity, rows("paid", "received", "failed", "later"))
        val pending = PaykitWalletBackup().withLegacyRows(identity, rows("pending", "pending", "pending", "pending"))
        val finished = settled.withLegacyImportDone(identity)

        val all = listOf(
            pending + finished,
            finished + pending,
            settled.withLegacyRows(identity, pending.legacyRows(identity)),
            pending.withLegacyRows(identity, settled.legacyRows(identity)),
        )

        all.forEach { assertEquals(settled.legacyRows(identity), it.legacyRows(identity)) }
        assertTrue((pending + finished).isLegacyImportDone(identity))
    }

    @Test
    fun `a payment of 3_2 that went through never counts as failed`() {
        fun row(kind: String) = mapOf("a" to Json.parseToJsonElement("""{"kind":"$kind"}"""))
        val failed = PaykitWalletBackup().withLegacyRows(identity, row("failed"))

        listOf("paid", "received", "later").forEach { kind ->
            val ended = PaykitWalletBackup().withLegacyRows(identity, row(kind))

            val all = listOf(
                failed + ended,
                ended + failed,
                ended.withLegacyRows(identity, row("failed")),
                failed.withLegacyRows(identity, row(kind)),
            )

            all.forEach { assertEquals(row(kind), it.legacyRows(identity)) }
        }
    }

    @Test
    fun `a notice shown on either phone stays shown`() {
        val told = PaykitWalletBackup().withLegacyNoticeShown(identity)
        val finished = PaykitWalletBackup().withLegacyImportDone(identity)

        assertEquals("""{"legacyImport":{"$identityHex":{"notice":true}}}""", Json.encodeToString(told))
        assertTrue(told.isLegacyNoticeShown(identity))
        assertFalse(told.isLegacyNoticeShown(other))
        assertFalse(finished.isLegacyNoticeShown(identity))
        assertTrue((finished + told).isLegacyNoticeShown(identity))
        assertTrue((told + finished).isLegacyNoticeShown(identity))
    }

    @Test
    fun `a handled Locks reader is kept once per seller`() {
        val one = PaykitWalletBackup().withLocksReader(identity, byteArrayOf(1))
        val both = one.withLocksReader(identity, byteArrayOf(2))

        assertEquals(setOf("01", "02"), both.locksReaders(identity))
        assertEquals(emptySet(), both.locksReaders(other))
        assertEquals(both, both.withLocksReader(identity, byteArrayOf(1)))
        assertEquals("""{"locksReaders":{"$identityHex":{"01":true,"02":true}}}""", Json.encodeToString(both))
    }

    @Test
    fun `only a backup without parts is empty`() {
        assertTrue(PaykitWalletBackup().isEmpty)
        assertFalse(PaykitWalletBackup().withSignerId(identity, byteArrayOf(1)).isEmpty)
    }
}
