package to.bitkit.data

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.di.json
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.BackupCategory
import to.bitkit.models.BackupItemStatus
import to.bitkit.models.QuickPayLedger
import to.bitkit.models.QuickPayLedgerRecord
import to.bitkit.models.QuickPayRecordPhase
import to.bitkit.models.contactRowIds
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class CacheStoreTest : BaseUnitTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val sut = CacheStore(context)

    @Before
    fun setUp() = runBlocking { sut.reset() }

    @After
    fun tearDown() = runBlocking { sut.reset() }

    @Test
    fun `an own spark invoice is known in either case until it expires`() = test {
        sut.addSparkOwnInvoice("AB12", expiresAt = 2_000, now = 1_000)

        assertTrue(sut.hasSparkOwnInvoice("ab12", now = 1_999))
        assertTrue(sut.hasSparkOwnInvoice("AB12", now = 1_999))
        assertFalse(sut.hasSparkOwnInvoice("ab12", now = 2_000))
        assertFalse(sut.hasSparkOwnInvoice("cd34", now = 1_000))
    }

    @Test
    fun `adding an own spark invoice drops the expired ones and keeps those that expire last`() = test {
        sut.addSparkOwnInvoice("expired", expiresAt = 1_500, now = 1_000)
        sut.addSparkOwnInvoice("first", expiresAt = 3_000, now = 1_600)

        assertEquals(mapOf("first" to 3_000L), sut.data.first().sparkOwnInvoices)

        repeat(MAX_SPARK_OWN_INVOICES) { sut.addSparkOwnInvoice("hash$it", expiresAt = 3_001L + it, now = 1_600) }

        val kept = sut.data.first().sparkOwnInvoices
        assertEquals(MAX_SPARK_OWN_INVOICES, kept.size)
        assertFalse("first" in kept)
        assertTrue("hash0" in kept)
    }

    @Test
    fun `forgetting the node id also forgets one that is just being written`() = test {
        val data = InMemoryDataStore(AppCacheData())
        val isWritten = CompletableDeferred<Unit>()
        val slow = object : DataStore<AppCacheData> by data {
            override suspend fun updateData(transform: suspend (AppCacheData) -> AppCacheData): AppCacheData =
                data.updateData { before -> transform(before).also { if (it.nodeId != null) isWritten.await() } }
        }
        val store = CacheStore(slow)

        val keeping = async { store.setNodeId("node") }
        val forgetting = async { store.setNodeId(null) }
        isWritten.complete(Unit)
        awaitAll(keeping, forgetting)

        assertNull(data.data.first().nodeId)
    }

    @Test
    fun `a hardware payment's contact from another device never replaces this one's choice`() = test {
        val removed = scopedActivityId("trezor:wallet", "removed")
        val waiting = scopedActivityId("trezor:wallet", "waiting")
        sut.setActivityContact("removed", "trezor:wallet", contact = null)
        sut.keepHwActivityContacts(mapOf(waiting to "first"))

        sut.keepHwActivityContacts(mapOf(removed to "theirs", waiting to "theirs"))
        assertEquals(mapOf(waiting to "first"), sut.data.first().hwActivityContacts)

        sut.setActivityContact("waiting", "trezor:wallet", contact = null)
        assertEquals(emptyMap(), sut.data.first().hwActivityContacts)
    }

    @Test
    fun `a contact removed on another device is kept no longer`() = test {
        val (removed, replaced, other) = listOf("removed", "replaced", "other").map {
            scopedActivityId("trezor:wallet", it)
        }
        sut.keepHwActivityContacts(mapOf(removed to "alice", replaced to "alice", other to "alice"))

        sut.keepHwActivityContacts(mapOf(replaced to "bob"), removed = setOf(removed, replaced))
        assertEquals(mapOf(replaced to "bob", other to "alice"), sut.data.first().hwActivityContacts)

        sut.keepHwActivityContacts(emptyMap(), removed = setOf(other))
        assertEquals(mapOf(replaced to "bob"), sut.data.first().hwActivityContacts)
    }

    @Test
    fun `a kept contact follows the one the user sets on its payment`() = test {
        val kept = scopedActivityId("trezor:wallet", "kept")
        sut.keepHwActivityContacts(mapOf(kept to "theirs"))

        sut.setActivityContact("kept", "trezor:wallet", contact = "mine")
        sut.setActivityContact("other", "trezor:wallet", contact = "mine")

        assertEquals(mapOf(kept to "mine"), sut.data.first().hwActivityContacts)
    }

    @Test
    fun `the contacts kept for paykit payments stay until a first metadata backup told what is held`() = test {
        for (id in listOf("HASH", "txid")) sut.addPaykitPaymentContact(id, "contact")

        val neverBackedUp = sut.data.first()
        sut.removePaykitPaymentContacts(setOf("hash", "txid"))
        assertEquals(mapOf("hash" to "contact", "txid" to "contact"), neverBackedUp.paykitPaymentContacts)
        assertEquals(neverBackedUp, sut.data.first())

        sut.updateBackupStatus(BackupCategory.METADATA) { it.copy(required = 5) }
        val unknown = sut.data.first()
        sut.removePaykitPaymentContacts(setOf("hash", "txid"))
        assertEquals(unknown, sut.data.first())
    }

    @Test
    fun `dropping a kept contact holds it for the next metadata backup`() = test {
        sut.updateBackupStatus(BackupCategory.METADATA) { it.copy(synced = 5, heldRowIds = setOf("wallet0/tagged")) }
        for (id in listOf("HASH", "txid", "other")) sut.addPaykitPaymentContact(id, "contact")

        sut.removePaykitPaymentContacts(setOf("hash", "txid"))

        assertEquals(mapOf("other" to "contact"), sut.data.first().paykitPaymentContacts)
        val status = sut.data.first().backupStatuses.getValue(BackupCategory.METADATA)
        assertEquals(setOf("wallet0/tagged") + setOf("hash", "txid").contactRowIds(), status.heldRowIds)
        assertTrue(status.isRequired)
    }

    @Test
    fun `the held rows of an older version are read`() {
        val status = json.decodeFromString<BackupItemStatus>("""{"heldTagRowIds":["wallet0/tagged"]}""")

        assertEquals(setOf("wallet0/tagged"), status.heldRowIds)
    }

    @Test
    fun `the contacts kept under a jade's older id move in one write`() = test {
        val ids = listOf("waiting", "kept", "shown", "removed")
        val (waiting, kept, shown) = ids.map { scopedActivityId("jade:new", it) }
        val removed = scopedActivityId("jade:new", "removed")
        val other = scopedActivityId("jade:other", "waiting")
        sut.keepHwActivityContacts(ids.associate { scopedActivityId("jade:old", it) to "older" })
        sut.keepHwActivityContacts(mapOf(kept to "newer", removed to "newer", other to "other"))
        sut.setActivityContact("removed", "jade:new", contact = null)

        assertTrue(sut.moveHwActivityContacts("jade:old", "jade:new", shown = mapOf(shown to "own")))

        val moved = mapOf(waiting to "older", kept to "newer", shown to "own", other to "other")
        assertEquals(moved, sut.data.first().hwActivityContacts)
        assertFalse(sut.moveHwActivityContacts("jade:old", "jade:new", shown = emptyMap()))
    }

    @Test
    fun `a removed wallet's kept contacts are replaced in one write`() = test {
        val waiting = scopedActivityId("jade:old", "waiting")
        val (shown, removed) = listOf("shown", "removed").map { scopedActivityId("jade:new", it) }
        sut.keepHwActivityContacts(mapOf(waiting to "older", shown to "theirs"))
        sut.setActivityContact("removed", "jade:new", contact = null)

        sut.replaceHwActivityContacts("jade:old", mapOf(shown to "own", removed to "own"))
        assertEquals(mapOf(shown to "own"), sut.data.first().hwActivityContacts)

        sut.replaceHwActivityContacts("jade:new", emptyMap())
        assertEquals(emptyMap(), sut.data.first().hwActivityContacts)
    }

    @Test
    fun `a wallet reset forgets the own spark invoices`() = test {
        sut.addSparkOwnInvoice("ab12", expiresAt = 2_000, now = 1_000)

        sut.reset()

        assertFalse(sut.hasSparkOwnInvoice("ab12", now = 1_000))
    }

    @Test
    fun `a spark send attempt drops expired ones and restores the earlier one`() = test {
        sut.setSparkSendAttempt("OLD", attempt = 2, amountSats = 100uL, expiresAt = 1_500, now = 1_000)
        sut.setSparkSendAttempt("hash", attempt = 0, amountSats = 100uL, expiresAt = 3_000, now = 1_000)
        sut.setSparkSendAttempt("hash", attempt = 1, amountSats = 100uL, expiresAt = 3_000, now = 2_000)

        assertEquals(mapOf("hash" to SparkSendAttempt(1, 3_000, 100uL)), sut.data.first().sparkSendAttempts)

        sut.dropSparkUnsentSend("HASH", restoresAttempt = true, previous = SparkSendAttempt(0, 3_000))
        assertEquals(0, sut.data.first().sparkSendAttempts["hash"]?.attempt)

        sut.dropSparkUnsentSend("hash", restoresAttempt = true, previous = null)
        assertFalse("hash" in sut.data.first().sparkSendAttempts)
    }

    @Test
    fun `dropping an unsent spark send clears its hold and hash and keeps a reused attempt`() = test {
        sut.addSparkSendHash("hash", expiresAt = 3_000)
        sut.setSparkSendAttempt("hash", attempt = 1, amountSats = 100uL, expiresAt = 3_000, now = 1_000)
        sut.addSparkUncertainSend("hash", startedAt = 1_000, attemptId = "id")

        sut.dropSparkUnsentSend("HASH", restoresAttempt = false, previous = null)

        val data = sut.data.first()
        assertFalse("hash" in data.sparkSendHashes)
        assertFalse("hash" in data.sparkSendExpiries)
        assertFalse("hash" in data.sparkUncertainSends)
        assertFalse("hash" in data.sparkSendAttemptIds)
        assertEquals(1, data.sparkSendAttempts["hash"]?.attempt)
    }

    @Test
    fun `dropping an unsent spark send writes once and keeps the whole send when that write fails`() = test {
        val store = FailingDataStore(InMemoryDataStore(AppCacheData()))
        val cache = CacheStore(store)
        cache.addSparkSendHash("hash", expiresAt = 3_000)
        cache.setSparkSendAttempt("hash", attempt = 1, amountSats = 100uL, expiresAt = 3_000, now = 1_000)
        cache.addSparkUncertainSend("hash", startedAt = 1_000, attemptId = "id")
        val held = cache.data.first()

        store.fails = true
        assertFailsWith<IOException> { cache.dropSparkUnsentSend("hash", restoresAttempt = true, previous = null) }
        assertEquals(held, cache.data.first())

        store.fails = false
        store.writes = 0
        cache.dropSparkUnsentSend("hash", restoresAttempt = true, previous = null)
        assertEquals(1, store.writes)
        assertFalse("hash" in cache.data.first().sparkSendHashes)
    }

    private class FailingDataStore(private val delegate: DataStore<AppCacheData>) : DataStore<AppCacheData> {
        var fails = false
        var writes = 0
        override val data = delegate.data
        override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData {
            if (fails) throw IOException("disk full")
            writes++
            return delegate.updateData(transform)
        }
    }

    @Test
    fun `invalidateReceiveLightningInvoice preserves a replacement invoice`() = test {
        val replacement = AppCacheData(
            onchainAddress = "bc1qtest",
            bolt11 = "replacementInvoice",
            bolt11PaymentHash = "replacementHash",
            bip21 = "bitcoin:bc1qtest?lightning=replacementInvoice",
        )
        sut.update { replacement }

        val invalidated = sut.invalidateReceiveLightningInvoice(expectedBolt11 = "settledInvoice")

        assertFalse(invalidated)
        assertEquals(replacement, sut.data.first())
    }

    @Test
    fun `invalidateReceiveOnchainAddress clears the matching address`() = test {
        sut.update {
            AppCacheData(
                onchainAddress = "settledAddress",
                bolt11 = "activeInvoice",
                bolt11PaymentHash = "activeHash",
                bip21 = "bitcoin:settledAddress?lightning=activeInvoice",
            )
        }

        val invalidated = sut.invalidateReceiveOnchainAddress(expectedAddress = "settledAddress")
        val data = sut.data.first()

        assertTrue(invalidated)
        assertEquals("", data.onchainAddress)
        assertEquals("", data.bip21)
        assertEquals("activeInvoice", data.bolt11)
        assertEquals("activeHash", data.bolt11PaymentHash)
    }

    @Test
    fun `invalidateReceiveOnchainAddress preserves a replacement address`() = test {
        val replacement = AppCacheData(
            onchainAddress = "replacementAddress",
            bolt11 = "activeInvoice",
            bolt11PaymentHash = "activeHash",
            bip21 = "bitcoin:replacementAddress?lightning=activeInvoice",
        )
        sut.update { replacement }

        val invalidated = sut.invalidateReceiveOnchainAddress(expectedAddress = "settledAddress")

        assertFalse(invalidated)
        assertEquals(replacement, sut.data.first())
    }

    @Test
    fun `addActivityToDeletedList persists a wallet scoped id`() = test {
        sut.addActivityToDeletedList("shared-id", "hardware-wallet")

        assertEquals(
            listOf(scopedActivityId("hardware-wallet", "shared-id")),
            sut.data.first().deletedActivities,
        )
    }

    @Test
    fun `sends whose invoice's expiry isn't known stay kept, however many they are`() = test {
        val sends = manySends()
        val paid = sends.drop(sends.size / 2).toSet()
        sends.forEach {
            sut.addLdkSendHash(it)
            sut.addSparkSendHash(it)
        }

        // A listing shows the later half as paid, and the rest not at all.
        sut.trimLdkSendHashes(paid = paid, failed = emptySet(), listed = paid, live = emptySet())
        sut.trimSparkSendHashes(paid = paid, failed = emptySet(), listed = paid, live = emptySet())

        assertEquals(sends, sut.data.first().ldkSendHashes)
        assertEquals(sends, sut.data.first().sparkSendHashes)
    }

    @Test
    fun `a node's send is kept as failed until the next one of it or until it is dropped`() = test {
        val store = expiringStore()
        store.addLdkFailedSend("H")
        assertEquals(emptySet(), store.data.first().ldkFailedSends, "It isn't kept")
        store.addLdkSendHash("h")
        store.addLdkFailedSend("H") { false }
        assertEquals(emptySet(), store.data.first().ldkFailedSends, "It isn't the last one")
        store.addLdkFailedSend("H")
        assertEquals(setOf("h"), store.data.first().ldkFailedSends)

        store.addLdkSendHash("H")
        assertEquals(emptySet(), store.data.first().ldkFailedSends, "Sent again")

        store.addLdkFailedSend("h")
        store.trimLdkSendHashes(paid = emptySet(), failed = setOf("h"), listed = setOf("h"), live = emptySet())
        assertEquals(emptySet(), store.data.first().ldkFailedSends, "Listed")

        store.addLdkSendHash("h")
        store.addLdkFailedSend("h")
        store.trimLdkSendHashes(paid = emptySet(), failed = emptySet(), listed = setOf("h"), live = setOf("h"))
        assertEquals(setOf("h"), store.data.first().ldkFailedSends, "Under way as the listing began")
        store.trimOpenAgain(isLive = true)
        assertEquals(setOf("h"), store.data.first().ldkFailedSends, "Recorded since")
        store.trimOpenAgain()
        assertEquals(listOf("h"), store.data.first().ldkSendHashes)
        assertEquals(emptySet(), store.data.first().ldkFailedSends, "Open again")

        store.addLdkSendHash("h")
        store.addLdkFailedSend("h")
        store.removeLdkSendHash("h")
        assertEquals(emptySet(), store.data.first().ldkFailedSends, "Removed")
    }

    @Test
    fun `a node's send it lacks ends only once its invoice expired long ago and nothing can move it`() = test {
        val longAgo = NOW - UNLISTED_SEND_SETTLE_SECS
        val over = outlook(SENT_HEIGHT + LDK_SEND_SETTLE_BLOCKS + 1)
        val cases = listOf(
            Triple("over", longAgo, over) to true,
            Triple("expired later", longAgo + 1, over) to false,
            Triple("no expiry known", null, over) to false,
            Triple("node off or not synced", longAgo, null) to false,
            Triple("too few blocks", longAgo, over.copy(height = over.height - 1)) to false,
            Triple("HTLC open", longAgo, over.copy(openHashes = setOf("h"))) to false,
            Triple("another HTLC open", longAgo, over.copy(openHashes = setOf("other"))) to true,
            Triple("HTLC without a name", longAgo, over.copy(hasUnnamed = true)) to false,
        )
        // Listed as failed, which can be an earlier one's, and not listed at all
        for (listed in listOf(setOf("h"), emptySet())) {
            for ((case, isOver) in cases) {
                val (name, expiresAt, outlook) = case
                val store = expiringStore()
                store.addLdkUncertainSend("H", expiresAt, failedBefore = null)
                store.addLdkFailedSend("h")
                assertEquals(emptySet(), store.data.first().ldkFailedSends, "The failure can be an earlier one's")
                store.trimLacking(listed, outlook(SENT_HEIGHT))

                store.trimLacking(listed, outlook)

                val left = if (isOver) emptySet() else setOf("h")
                assertEquals(left.toList(), store.data.first().ldkSendHashes, "$name, listed: $listed")
                assertEquals(left, store.data.first().ldkUncertainSends, "$name, listed: $listed")
                if (isOver) assertEquals(emptyMap(), store.data.first().ldkUnlistedSinceHeights, name)
            }
        }
    }

    @Test
    fun `the blocks since a node's send count from the first listing after it ended`() = test {
        val longAgo = NOW - UNLISTED_SEND_SETTLE_SECS
        val later = SENT_HEIGHT + LDK_SEND_SETTLE_BLOCKS + 1
        // As one held since before the heights were kept
        val store = expiringStore(
            AppCacheData(
                ldkSendHashes = listOf("h"),
                ldkSendExpiries = mapOf("h" to longAgo),
                ldkUncertainSends = setOf("h"),
            ),
        )
        store.trimLacking(emptySet(), outlook = null)
        store.trimLacking(emptySet(), outlook(SENT_HEIGHT), isLive = true)
        assertEquals(emptyMap(), store.data.first().ldkUnlistedSinceHeights)
        store.trimLacking(emptySet(), outlook(SENT_HEIGHT))
        store.trimLacking(emptySet(), outlook(SENT_HEIGHT + 1))
        assertEquals(mapOf("h" to SENT_HEIGHT), store.data.first().ldkUnlistedSinceHeights)

        store.addLdkUncertainSend("h", longAgo, failedBefore = null)
        store.trimLacking(emptySet(), outlook(later))
        assertEquals(listOf("h"), store.data.first().ldkSendHashes, "It was sent again")

        store.trimLacking(emptySet(), outlook(later + LDK_SEND_SETTLE_BLOCKS + 1))
        assertEquals(emptyList(), store.data.first().ldkSendHashes)
    }

    @Test
    fun `another phone's uncertain send ends here too, and its copy doesn't bring it back`() = test {
        val longAgo = NOW - UNLISTED_SEND_SETTLE_SECS
        val theirs = AppCacheData(
            ldkSendHashes = listOf("h"),
            ldkSendExpiries = mapOf("h" to longAgo),
            ldkUncertainSends = setOf("h"),
        )
        val store = expiringStore()
        store.update { it.withUncertainSendsOf(theirs) }
        store.trimLacking(emptySet(), outlook(SENT_HEIGHT))
        assertEquals(setOf("h"), store.data.first().ldkUncertainSends)

        store.trimLacking(emptySet(), outlook(SENT_HEIGHT + LDK_SEND_SETTLE_BLOCKS + 1))
        assertEquals(emptyList(), store.data.first().ldkSendHashes)

        store.update { it.withUncertainSendsOf(theirs) }
        assertEquals(emptyList(), store.data.first().ldkSendHashes, "Two phones would hold it in turns for ever")
        assertEquals(emptySet(), store.data.first().ldkUncertainSends)

        store.update { it.withUncertainSendsOf(theirs.copy(ldkSendExpiries = mapOf("h" to NOW))) }
        assertEquals(setOf("h"), store.data.first().ldkUncertainSends, "A later invoice's send")
    }

    @Test
    fun `a node's send made again after the one before was over comes back from the backup`() = test {
        val longAgo = NOW - UNLISTED_SEND_SETTLE_SECS
        val store = expiringStore()
        store.addLdkUncertainSend("h", longAgo, failedBefore = null)
        store.trimLacking(emptySet(), outlook(SENT_HEIGHT))
        store.trimLacking(emptySet(), outlook(SENT_HEIGHT + LDK_SEND_SETTLE_BLOCKS + 1))
        assertEquals(mapOf("h" to longAgo), store.data.first().ldkOverSends)

        store.addLdkUncertainSend("H", longAgo, failedBefore = null)
        val backedUp = store.data.first().withoutDeviceOnlyFields()
        store.removeLdkSendHash("h")
        store.update { it.withUncertainSendsOf(backedUp) }

        assertEquals(setOf("h"), store.data.first().ldkUncertainSends)
    }

    private fun outlook(height: Long) = LdkSendOutlook(height, openHashes = emptySet(), hasUnnamed = false)

    /** A listing without the node's send "h", or with only an earlier one's failure where it is [listed]. */
    private suspend fun CacheStore.trimLacking(
        listed: Set<String>,
        outlook: LdkSendOutlook?,
        isLive: Boolean = false,
    ) = trimLdkSendHashes(
        paid = emptySet(),
        failed = listed,
        listed = listed,
        live = emptySet(),
        outlook = outlook,
    ) { isLive }

    @Test
    fun `a node's uncertain send ends by a failure only if its record changed since the one before`() = test {
        // When the record of the one before changed, when the failed one did, and whether that is the uncertain one's
        val cases = listOf(
            Triple(NOW, NOW, false),
            Triple(NOW, NOW - 1, false),
            Triple(NOW, NOW + 1, true),
            Triple(0L, NOW, true),
            Triple(null, NOW, false),
        )
        for ((before, failedAt, isOwn) in cases) {
            val name = "Before: $before, failed: $failedAt"
            val told = expiringStore()
            told.addLdkUncertainSend("H", expiresAt = null, before)
            told.addLdkFailedSend("h", failedAt)
            assertEquals(if (isOwn) setOf("h") else emptySet(), told.data.first().ldkFailedSends, name)
            assertEquals(if (isOwn) emptySet() else setOf("h"), told.data.first().ldkUncertainSends, name)

            val listed = expiringStore()
            listed.addLdkUncertainSend("H", expiresAt = null, before)
            listed.trimFailed(failedAt, isLive = true)
            assertEquals(setOf("h"), listed.data.first().ldkUncertainSends, "$name, sent since")
            listed.trimFailed(failedAt)
            assertEquals(if (isOwn) emptyList() else listOf("h"), listed.data.first().ldkSendHashes, name)
            assertEquals(if (isOwn) emptySet() else setOf("h"), listed.data.first().ldkUncertainSends, name)
        }
    }

    @Test
    fun `a node's send is uncertain until it is listed as open, settled or dropped`() = test {
        val store = expiringStore()
        val ends = mapOf<String, suspend () -> Unit>(
            "listed" to { store.trimOpenAgain() },
            "settled" to { store.removeLdkUncertainSend("H") },
            "dropped" to { store.removeLdkSendHash("h") },
        )
        for ((name, end) in ends) {
            store.addLdkUncertainSend("H", expiresAt = null, failedBefore = NOW)
            store.trimOpenAgain(isLive = true)
            assertEquals(setOf("h"), store.data.first().ldkUncertainSends, "$name, before")

            end()

            assertEquals(emptySet(), store.data.first().ldkUncertainSends, name)
            assertEquals(emptyMap(), store.data.first().ldkFailedBeforeUncertain, name)
        }
    }

    /** A listing that shows the node's send "h" as failed, by a record that last changed at [failedAt]. */
    private suspend fun CacheStore.trimFailed(failedAt: Long, isLive: Boolean = false) = trimLdkSendHashes(
        paid = emptySet(),
        failed = setOf("h"),
        listed = setOf("h"),
        live = emptySet(),
        sends = ListedLdkSends(emptyMap(), NOW, isWhole = true, failedAt = mapOf("h" to failedAt)),
    ) { isLive }

    /** A listing that shows the node's send "h" as pending. */
    private suspend fun CacheStore.trimOpenAgain(isLive: Boolean = false) = trimLdkSendHashes(
        paid = emptySet(),
        failed = emptySet(),
        listed = setOf("h"),
        live = setOf("h"),
        reopened = setOf("h"),
    ) { isLive }

    @Test
    fun `of two invoices with one payment hash the later expiry counts`() = test {
        val store = expiringStore()
        for (expiresAt in listOf(NOW - 1, NOW + 1, NOW - 1)) {
            store.addLdkSendHash("kept", expiresAt)
            store.addSparkSendHash("kept", expiresAt)
        }
        store.addLdkSendHash("listed", expiresAt = NOW - 1)

        store.trimListed(mapOf("kept" to NOW - 1, "listed" to NOW + 1))
        store.trimSparkSendHashes(paid = setOf("kept"), failed = emptySet(), listed = setOf("kept"), live = emptySet())

        val data = store.data.first()
        assertEquals(mapOf("kept" to NOW + 1, "listed" to NOW + 1), data.ldkSendExpiries)
        assertEquals(setOf("kept", "listed"), data.ldkSendHashes.toSet())
        assertEquals(listOf("kept"), data.sparkSendHashes)
    }

    @Test
    fun `of two invoices with one payment hash the later expiry counts after a restore too`() = test {
        val restored = AppCacheData(
            sparkHistoryUnseededSince = NOW,
            sparkSendHashes = listOf("kept", "listed"),
            sparkSendExpiries = mapOf("kept" to NOW + 1, "listed" to NOW - 1),
        )
        val store = expiringStore(restored)

        store.seedSparkSendHashes(listOf("kept", "listed"), mapOf("kept" to NOW - 1, "listed" to NOW + 1)) { true }

        assertEquals(mapOf("kept" to NOW + 1, "listed" to NOW + 1), store.data.first().sparkSendExpiries)
    }

    @Test
    fun `a node send listed failed stays kept when it is recorded again before the trim writes`() = test {
        sut.addLdkSendHash("h")

        sut.trimLdkSendHashes(paid = emptySet(), failed = setOf("h"), listed = setOf("h"), live = emptySet()) {
            it == "h"
        }

        assertEquals(listOf("h"), sut.data.first().ldkSendHashes)
    }

    @Test
    fun `node sends listed failed only are dropped, a pending one stays`() = test {
        sut.addLdkSendHash("pending")
        sut.addLdkSendHash("failed")

        sut.trimLdkSendHashes(
            paid = emptySet(),
            failed = setOf("failed"),
            listed = setOf("pending", "failed"),
            live = setOf("pending"),
        )

        assertEquals(listOf("pending"), sut.data.first().ldkSendHashes)
    }

    @Test
    fun `a paid send of an expired invoice is kept for as long as QuickPay has it open`() = test {
        val record = QuickPayLedgerRecord(
            id = "record",
            amountCents = 100,
            dayKey = "2027-01-15",
            invoicePaymentHash = "OPEN",
            phase = QuickPayRecordPhase.SUBMITTED,
        )
        val ledger = QuickPayLedger(version = 1, dayKey = "2027-01-15", spentCents = 100, records = listOf(record))
        val store = expiringStore(AppCacheData(quickPayLedger = ledger))
        val paid = setOf("open", "settled")
        paid.forEach {
            store.addLdkSendHash(it, expiresAt = NOW)
            store.addSparkSendHash(it, expiresAt = NOW)
        }

        for (kept in listOf(listOf("open"), emptyList())) {
            store.trimLdkSendHashes(paid = paid, failed = emptySet(), listed = paid, live = emptySet())
            store.trimSparkSendHashes(paid = paid, failed = emptySet(), listed = paid, live = emptySet())

            assertEquals(kept, store.data.first().ldkSendHashes)
            assertEquals(kept, store.data.first().sparkSendHashes)
            store.update { it.copy(quickPayLedger = ledger.copy(records = emptyList())) }
        }
    }

    @Test
    fun `a paid spark send whose invoice expired is dropped, an unexpired one stays`() = test {
        val store = expiringStore()
        store.addSparkSendHash("expired", expiresAt = NOW)
        store.addSparkSendHash("unexpired", expiresAt = NOW + 1)
        store.addSparkSendHash("unknown")

        val paid = setOf("expired", "unexpired", "unknown")
        store.trimSparkSendHashes(paid = paid, failed = emptySet(), listed = paid, live = emptySet())

        val data = store.data.first()
        assertEquals(listOf("unexpired", "unknown"), data.sparkSendHashes)
        assertEquals(mapOf("unexpired" to NOW + 1), data.sparkSendExpiries)
    }

    @Test
    fun `a paid node send whose invoice is unexpired stays as newer paid ones are dropped`() = test {
        val store = expiringStore()
        store.addLdkSendHash("unexpired", expiresAt = NOW + 3_600)
        val paid = manySends()
        paid.forEach { store.addLdkSendHash(it, expiresAt = NOW - 1) }

        val listed = paid.toSet() + "unexpired"
        store.trimLdkSendHashes(paid = listed, failed = emptySet(), listed = listed, live = emptySet())

        val data = store.data.first()
        assertEquals(listOf("unexpired"), data.ldkSendHashes, "The unexpired paid send was dropped")
        assertEquals(mapOf("unexpired" to NOW + 3_600), data.ldkSendExpiries)
    }

    @Test
    fun `a paid spark send whose invoice expired is dropped with its expiry, among many that aren't`() = test {
        val store = expiringStore()
        store.addSparkSendHash("expired", expiresAt = NOW - 1)
        val paid = manySends()
        paid.forEach { store.addSparkSendHash(it, expiresAt = NOW + 3_600) }

        val listed = paid.toSet() + "expired"
        store.trimSparkSendHashes(paid = listed, failed = emptySet(), listed = listed, live = emptySet())

        val data = store.data.first()
        assertFalse("expired" in data.sparkSendHashes, "The expired paid send stayed")
        assertFalse("expired" in data.sparkSendExpiries)
    }

    @Test
    fun `a send no listing shows is dropped once its invoice expired past the settle window`() = test {
        val store = expiringStore()
        store.addSparkSendHash("stale", expiresAt = NOW - UNLISTED_SEND_SETTLE_SECS)
        store.addSparkSendHash("settling", expiresAt = NOW - UNLISTED_SEND_SETTLE_SECS + 1)
        store.addSparkSendHash("unknown")
        store.addSparkSendHash("live", expiresAt = NOW - UNLISTED_SEND_SETTLE_SECS)

        store.trimSparkSendHashes(paid = emptySet(), failed = emptySet(), listed = emptySet(), live = setOf("live"))

        assertEquals(listOf("settling", "unknown", "live"), store.data.first().sparkSendHashes)
    }

    @Test
    fun `a send whose invoice never expires keeps its hold`() = test {
        val store = expiringStore()
        store.addSparkSendHash("forever", expiresAt = Long.MAX_VALUE)
        store.addLdkSendHash("forever", expiresAt = Long.MAX_VALUE)

        store.trimSparkSendHashes(paid = emptySet(), failed = emptySet(), listed = emptySet(), live = emptySet())
        store.trimLdkSendHashes(paid = emptySet(), failed = emptySet(), listed = emptySet(), live = emptySet())

        assertEquals(listOf("forever"), store.data.first().sparkSendHashes, "the settle window overflowed")
        assertEquals(listOf("forever"), store.data.first().ldkSendHashes, "the settle window overflowed")
    }

    @Test
    fun `a node's sends are complete once a listing keeps them all, however many`() = test {
        val store = expiringStore()
        val sends = manySends()

        store.trimListed(sends.associateWith { null })
        assertEquals(sends, store.data.first().ldkSendHashes)
        assertEquals(NOW, store.data.first().ldkSendHashesCompleteAt)
    }

    @Test
    fun `a listing keeps again what an older install dropped, with the expiry its invoice has`() = test {
        val kept = manySends()
        val store = expiringStore(AppCacheData(ldkSendHashesSeeded = true, ldkSendHashes = kept))
        val expiries = kept.associateWith { NOW - 1 }

        store.trimListed(mapOf("expired" to NOW, "unexpired" to NOW + 1, "unknown" to null) + expiries)

        val data = store.data.first()
        assertEquals(listOf("unexpired", "unknown"), data.ldkSendHashes)
        assertEquals(mapOf("unexpired" to NOW + 1), data.ldkSendExpiries)
        assertEquals(NOW, data.ldkSendHashesCompleteAt)
    }

    @Test
    fun `a node's sends stay complete as settled ones are dropped and many more are paid`() = test {
        val store = expiringStore()
        store.trimListed(mapOf("unknown" to null, "failed" to null))
        store.addLdkSendHash("expired", expiresAt = NOW)

        store.trimLdkSendHashes(
            paid = setOf("unknown", "expired"),
            failed = setOf("failed"),
            listed = setOf("unknown", "expired", "failed"),
            live = emptySet(),
        )
        assertEquals(listOf("unknown"), store.data.first().ldkSendHashes)
        assertEquals(NOW, store.data.first().ldkSendHashesCompleteAt)

        val paid = manySends()
        paid.forEach { store.addLdkSendHash(it) }
        val listed = paid.toSet() + "unknown"
        store.trimLdkSendHashes(paid = listed, failed = emptySet(), listed = listed, live = emptySet())
        assertEquals(listOf("unknown") + paid, store.data.first().ldkSendHashes)
        assertEquals(NOW, store.data.first().ldkSendHashesCompleteAt)
    }

    @Test
    fun `a listing of the later sends alone keeps a node's sends complete but never makes them so`() = test {
        val store = expiringStore()
        store.trimListed(mapOf("later" to null), isWhole = false)
        assertEquals(listOf("later"), store.data.first().ldkSendHashes)
        assertNull(store.data.first().ldkSendHashesCompleteAt)

        store.trimListed(mapOf("earlier" to null, "later" to null))
        store.trimListed(mapOf("latest" to null), listedAt = NOW + 60, isWhole = false)
        assertEquals(setOf("earlier", "later", "latest"), store.data.first().ldkSendHashes.toSet())
        assertEquals(NOW + 60, store.data.first().ldkSendHashesCompleteAt)
    }

    @Test
    fun `a send is dropped unless the cache inside the write says to keep it, and the others stay complete`() = test {
        for ((listedAt, left) in listOf(NOW to emptyList(), NOW + 1 to listOf("h"))) {
            val data = InMemoryDataStore(AppCacheData(ldkSendHashes = listOf("h"), ldkSendHashesCompleteAt = NOW))
            val listedBeforeWrite = object : DataStore<AppCacheData> by data {
                override suspend fun updateData(transform: suspend (t: AppCacheData) -> AppCacheData): AppCacheData {
                    data.updateData { it.copy(ldkSendHashesCompleteAt = listedAt) }
                    return data.updateData(transform)
                }
            }

            CacheStore(listedBeforeWrite).removeLdkSendHash("h") { it.ldkSendHashesCompleteAt != NOW }

            assertEquals(left, data.data.first().ldkSendHashes)
            assertEquals(listedAt, data.data.first().ldkSendHashesCompleteAt)
        }
    }

    @Test
    fun `a trim without the listed sends never makes a node's sends complete`() = test {
        sut.addLdkSendHash("paid")

        sut.trimLdkSendHashes(paid = setOf("paid"), failed = emptySet(), listed = setOf("paid"), live = emptySet())

        assertNull(sut.data.first().ldkSendHashesCompleteAt)
    }

    @Test
    fun `a number of channels already kept isn't written again`() = test {
        val data = InMemoryDataStore(AppCacheData())
        var writes = 0
        val store = CacheStore(
            object : DataStore<AppCacheData> by data {
                override suspend fun updateData(transform: suspend (AppCacheData) -> AppCacheData) =
                    data.updateData(transform).also { writes++ }
            },
        )

        for (count in listOf(1, 1, 0, 0)) store.setKnownChannelCount(count) { true }

        assertEquals(0, store.data.first().knownChannelCount)
        assertEquals(2, writes)
    }

    /** A listing that shows [sends] as paid, with their invoices' expiries. */
    private suspend fun CacheStore.trimListed(
        sends: Map<String, Long?>,
        listedAt: Long = NOW,
        isWhole: Boolean = true,
    ) = trimLdkSendHashes(
        paid = sends.keys,
        failed = emptySet(),
        listed = sends.keys,
        live = emptySet(),
        sends = ListedLdkSends(sends, listedAt, isWhole),
    )

    private fun expiringStore(data: AppCacheData = AppCacheData()) = CacheStore(
        InMemoryDataStore(data),
        object : Clock {
            override fun now() = Instant.fromEpochSeconds(NOW)
        },
    )

    private fun manySends() = List(200) { "paid$it" }

    private companion object {
        const val NOW = 1_800_000_000L
        const val SENT_HEIGHT = 900_000L
    }
}
