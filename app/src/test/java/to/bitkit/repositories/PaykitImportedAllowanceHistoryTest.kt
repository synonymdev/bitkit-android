package to.bitkit.repositories

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.PaykitAllowanceStateBackup
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PaykitImportedAllowanceHistoryTest : BaseUnitTest() {
    companion object {
        private const val IDENTITY = "pubky-identity"
        private const val PAYMENT_STATE = "paykitPaymentState"
        private val COUNTERPARTY = "pubky" + "y".repeat(52)
        private val KEY = PaykitAllowance.key(COUNTERPARTY, "allowance-1")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val keychain = mock<Keychain>()
    private val values = mutableMapOf<String, String>()
    private lateinit var sut: PaykitImportedAllowanceHistory

    @Before
    fun setUp() {
        whenever(keychain.loadString(any())).thenAnswer { values[it.getArgument<String>(0)] }
        whenever { keychain.upsertString(any(), any()) }.doSuspendableAnswer {
            values[it.getArgument(0)] = it.getArgument(1)
        }
        sut = PaykitImportedAllowanceHistory(keychain)
    }

    @Test
    fun `an iOS journal adds its payments to the totals an Android copy saved, once`() = test {
        val first = paid("r1", 12uL)
        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(first), totals = 12uL, ids = listOf(first)))

        // An iOS copy carries the journal with a newer payment and no totals.
        val ios = entry(journal = listOf(first, paid("r2", 7uL)))
        sut.refresh(own = emptyMap(), merged = ios)
        sut.refresh(own = emptyMap(), merged = ios)

        val saved = savedEntry()
        assertEquals(mapOf(KEY to 19uL), saved.read<Map<String, ULong>>("autoPaidSatsByAllowance"))
        assertEquals(setOf("r1", "r2"), saved.read<Set<PaykitPaymentRequestId>>("autoPaidRequestIds")?.ids())
    }

    @Test
    fun `totals kept without their request ids are not counted again`() = test {
        val merged = entry(journal = listOf(paid("r1", 12uL)), totals = 12uL, ids = emptyList())

        sut.refresh(own = emptyMap(), merged = merged)

        assertEquals(mapOf(KEY to 12uL), savedEntry().read<Map<String, ULong>>("autoPaidSatsByAllowance"))
    }

    @Test
    fun `a damaged saved history starts over instead of failing the merge`() = test {
        values[Keychain.Key.PAYKIT_IMPORTED_ALLOWANCE_HISTORY.name] = "{not json"

        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(paid("r1", 12uL))))

        val journal = savedEntry().read<List<PaykitAllowanceStateBackup.JournalEntry>>("journal")
        assertEquals(listOf("r1"), journal?.map { it.requestId.paymentRequestId })
    }

    @Test
    fun `an empty upload from an older app keeps the saved history`() = test {
        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(paid("r1", 12uL)), totals = 12uL))
        val before = values.toMap()

        sut.refresh(
            own = emptyMap(),
            merged = mapOf(IDENTITY to json.parseToJsonElement("""{"groups":[],"journal":[]}"""))
        )

        assertEquals(before, values)
    }

    @Test
    fun `a newer upload from the other device replaces the saved history`() = test {
        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(paid("r1", 12uL))))

        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(paid("r1", 12uL), paid("r2", 7uL))))

        assertEquals(
            listOf("r1", "r2"),
            savedEntry().read<List<PaykitAllowanceStateBackup.JournalEntry>>("journal")?.map {
                it.requestId.paymentRequestId
            }
        )
    }

    @Test
    fun `this device's own history is never saved as imported`() = test {
        val own = entry(journal = listOf(paid("mine", 3uL)), totals = 3uL)

        sut.refresh(own = own, merged = entry(journal = listOf(paid("mine", 3uL), paid("r2", 7uL)), totals = 10uL))

        assertEquals(emptyMap(), values)
    }

    @Test
    fun `a write fills only the fields this device has empty, adding its first group`() = test {
        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(paid("r1", 12uL)), totals = 12uL))
        val group = json.parseToJsonElement("""[{"id":"mine"}]""")
        val ownEntry = JsonObject(mapOf(IDENTITY to JsonObject(mapOf("groups" to group))))
        val wallet = JsonObject(mapOf(PAYMENT_STATE to JsonObject(mapOf("allowances" to ownEntry))))

        val bytes = wallet.toString().toByteArray()

        val filled = allowanceEntry(sut.fillGaps(bytes, bytes, PAYMENT_STATE))

        assertEquals(group, filled["groups"])
        assertEquals(
            listOf("r1"),
            filled.read<List<PaykitAllowanceStateBackup.JournalEntry>>("journal")?.map {
                it.requestId.paymentRequestId
            }
        )
        assertEquals(mapOf(KEY to 12uL), filled.read<Map<String, ULong>>("autoPaidSatsByAllowance"))
    }

    @Test
    fun `a write puts the reconciled totals over the stale ones the merged copy brought`() = test {
        val first = paid("r1", 12uL)
        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(first), totals = 12uL, ids = listOf(first)))
        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(first, paid("r2", 7uL))))
        // The merged copy keeps the totals an Android copy stored next to the journal an iOS copy brought.
        val built = JsonObject(
            mapOf(
                PAYMENT_STATE to JsonObject(
                    mapOf("allowances" to JsonObject(entry(listOf(first), totals = 12uL, ids = listOf(first)))),
                ),
            ),
        ).toString().toByteArray()
        val own = """{"$PAYMENT_STATE":{"allowances":{}}}""".toByteArray()

        val filled = allowanceEntry(sut.fillGaps(built, own, PAYMENT_STATE))

        assertEquals(mapOf(KEY to 19uL), filled.read<Map<String, ULong>>("autoPaidSatsByAllowance"))
    }

    @Test
    fun `newer totals arriving without their request ids replace the saved ids too`() = test {
        val first = paid("r1", 12uL)
        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(first), totals = 12uL, ids = listOf(first)))

        sut.refresh(
            own = emptyMap(),
            merged = entry(journal = listOf(first, paid("r2", 7uL)), totals = 19uL, ids = emptyList()),
        )

        val saved = savedEntry()
        assertEquals(mapOf(KEY to 19uL), saved.read<Map<String, ULong>>("autoPaidSatsByAllowance"))
        assertEquals(emptySet(), saved.read<Set<PaykitPaymentRequestId>>("autoPaidRequestIds").orEmpty())
    }

    @Test
    fun `a write never puts the other device's request ids next to this device's totals`() = test {
        sut.refresh(own = emptyMap(), merged = entry(journal = listOf(paid("r1", 12uL)), totals = 12uL))
        val own = """{"$PAYMENT_STATE":{"allowances":{"$IDENTITY":{"autoPaidSatsByAllowance":{"$KEY":3}}}}}"""
            .toByteArray()

        val filled = allowanceEntry(sut.fillGaps(own, own, PAYMENT_STATE))

        assertEquals(mapOf(KEY to 3uL), filled.read<Map<String, ULong>>("autoPaidSatsByAllowance"))
        assertEquals(null, filled["autoPaidRequestIds"])
    }

    @Test
    fun `unreadable totals stay as they are`() = test {
        val merged = mapOf(
            IDENTITY to json.parseToJsonElement(
                """{"journal":${json.encodeToJsonElement(listOf(paid("r1", 12uL)))},""" +
                    """"autoPaidSatsByAllowance":"bad","autoPaidRequestIds":[]}"""
            ),
        )

        sut.refresh(own = emptyMap(), merged = merged)

        assertEquals(json.parseToJsonElement("\"bad\""), savedEntry()["autoPaidSatsByAllowance"])
    }

    @Test
    fun `only successful automatic payments count, each once`() = test {
        val journal = listOf(
            paid("r1", 12uL),
            paid("r1", 12uL),
            paid("manual", 5uL).copy(isAutomatic = false),
            paid("failed", 4uL).copy(stage = "failed"),
        )

        sut.refresh(own = emptyMap(), merged = entry(journal = journal))

        assertEquals(mapOf(KEY to 12uL), savedEntry().read<Map<String, ULong>>("autoPaidSatsByAllowance"))
    }

    @Test
    fun `a write with nothing saved stays as built`() {
        val wallet = """{"paykitPaymentState":{"allowances":{}}}""".toByteArray()

        assertContentEquals(wallet, sut.fillGaps(wallet, wallet, PAYMENT_STATE))
    }

    private fun paid(request: String, sats: ULong) = PaykitAllowanceStateBackup.JournalEntry(
        attemptId = "attempt-$request",
        isAutomatic = true,
        requestId = PaykitPaymentRequestId(request, COUNTERPARTY),
        allowanceId = "allowance-1",
        amountSats = sats,
        paymentEndpointIdentifier = "btc-lightning-bolt11",
        stage = "succeeded",
        createdAt = "2026-10-27T01:00:00.000Z",
    )

    private fun entry(
        journal: List<PaykitAllowanceStateBackup.JournalEntry>,
        totals: ULong? = null,
        ids: List<PaykitAllowanceStateBackup.JournalEntry> = journal,
    ): Map<String, JsonElement> {
        val backup = PaykitAllowanceStateBackup(
            journal = journal,
            autoPaidSatsByAllowance = totals?.let { mapOf(KEY to it) }.orEmpty(),
            autoPaidRequestIds = if (totals == null) emptySet() else ids.mapTo(mutableSetOf()) { it.requestId },
        )
        return mapOf(IDENTITY to json.encodeToJsonElement(backup))
    }

    private fun allowanceEntry(wallet: ByteArray): JsonObject =
        json.parseToJsonElement(String(wallet)).jsonObject.getValue(PAYMENT_STATE).jsonObject.getValue("allowances")
            .jsonObject.getValue(IDENTITY).jsonObject

    private fun savedEntry(): JsonObject =
        json.parseToJsonElement(values.values.single()).jsonObject.getValue(IDENTITY).jsonObject

    private inline fun <reified T> JsonObject.read(field: String): T? =
        this[field]?.let { json.decodeFromJsonElement<T>(it) }

    private fun Set<PaykitPaymentRequestId>.ids(): Set<String> = mapTo(mutableSetOf()) { it.paymentRequestId }
}
