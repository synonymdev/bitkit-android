package to.bitkit.data

import org.junit.Test
import to.bitkit.data.serializers.AppCacheSerializer
import to.bitkit.di.json
import to.bitkit.ext.scopedActivityId
import to.bitkit.models.BalanceState
import to.bitkit.models.WalletScope
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppCacheDataTest : BaseUnitTest() {
    companion object {
        private const val LEGACY_BOLT11 =
            "lnbc1pvjluezsp5zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zyg3zygs" +
                "pp5qqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqqqsyqcyq5rqwzqfqypq" +
                "dpl2pkx2ctnv5sxxmmwwd5kgetjypeh2ursdae8g6twvus8g6rfwvs8qun0dfjkxaq" +
                "9qrsgq357wnc5r2ueh7ck6q93dj32dlqnls087fxdwk8qakdyafkq3yap9us6v52" +
                "vjjsrvywa6rt52cm9r9zqt8r2t7mlcwspyetp5h2tztugp9lfyql"
    }

    @Test
    fun `cached USDT balance round trips exact values and rejects another wallet or network`() {
        for (balance in listOf(0uL, 1_234_567uL, ULong.MAX_VALUE)) {
            val original = AppCacheData(usdtDisplayBalance = CachedUsdtBalance("wallet-a", "network-a", balance))
            val restored = json.decodeFromString<AppCacheData>(json.encodeToString(original)).usdtDisplayBalance!!
            assertEquals(balance, restored.balanceFor("wallet-a", "network-a"))
            assertNull(restored.balanceFor("wallet-b", "network-a"))
            assertNull(restored.balanceFor("wallet-a", "network-b"))
        }
        assertNull(json.decodeFromString<AppCacheData>("{}").usdtDisplayBalance)
    }

    @Test
    fun `a backup has no trace of what is known of the node on this phone`() {
        val backedUp = AppCacheData(
            knownChannelCount = 0,
            ldkSendHashesCompleteAt = 1L,
            ldkFailedSends = setOf("h"),
            nodeId = "node",
        ).withoutDeviceOnlyFields()

        assertNull(backedUp.knownChannelCount)
        assertNull(backedUp.ldkSendHashesCompleteAt)
        assertEquals(emptySet(), backedUp.ldkFailedSends)
        assertNull(backedUp.nodeId)
        val stored = json.encodeToString(backedUp)
        assertFalse("nodeId" in stored)
        assertFalse("knownChannelCount" in stored)
        assertFalse("ldkSendHashesCompleteAt" in stored)
        assertFalse("ldkFailedSends" in stored)
    }

    @Test
    fun `a backup holds which of the node's sends may be out`() {
        val backedUp = AppCacheData(ldkSendHashes = listOf("h"), ldkUncertainSends = setOf("h"))
            .withoutDeviceOnlyFields()

        val restored = json.decodeFromString<AppCacheData>(json.encodeToString(backedUp)).withoutDeviceOnlyFields()

        assertEquals(listOf("h"), restored.ldkSendHashes)
        assertEquals(setOf("h"), restored.ldkUncertainSends)
        assertEquals(emptySet(), json.decodeFromString<AppCacheData>("{}").ldkUncertainSends)
    }

    @Test
    fun `the uncertain node sends of another phone's copy join this phone's once`() {
        val own = AppCacheData(
            ldkSendHashes = listOf("failed", "own"),
            ldkSendExpiries = mapOf("own" to 5L),
            ldkUncertainSends = setOf("own"),
            ldkFailedSends = setOf("failed"),
            ldkFailedBeforeUncertain = mapOf("own" to 1L),
            ldkUnlistedSinceHeights = mapOf("own" to 1L, "failed" to 1L),
        )
        val theirs = AppCacheData(
            ldkSendHashes = listOf("settled", "own", "failed", "new"),
            ldkSendExpiries = mapOf("settled" to 1L, "own" to 4L, "new" to 9L),
            ldkUncertainSends = setOf("own", "failed", "new"),
        )

        val joined = own.withUncertainSendsOf(theirs)

        val expected = own.copy(
            ldkSendHashes = listOf("failed", "own", "new"),
            ldkSendExpiries = mapOf("own" to 5L, "new" to 9L),
            ldkUncertainSends = setOf("own", "failed", "new"),
            ldkFailedSends = emptySet(),
            ldkUnlistedSinceHeights = mapOf("own" to 1L),
        )
        assertEquals(expected, joined)
        assertTrue(joined.isLdkSendUncertain("failed", Long.MAX_VALUE), "Its failure can be an earlier one's")
        // So that two phones that read each other's copy stop uploading.
        assertEquals(joined, joined.withUncertainSendsOf(theirs))
        assertEquals(joined, joined.withUncertainSendsOf(AppCacheData()))
        val later = theirs.copy(ldkSendExpiries = mapOf("own" to 6L))
        assertEquals(6L, joined.withUncertainSendsOf(later).ldkSendExpiries["own"])
    }

    @Test
    fun `a node's send kept as uncertain by an older version or a backup stays held whatever failure is shown`() {
        val older = """{"ldkSendHashes":["h"],"ldkUncertainSends":["h"]}"""
        val backedUp = AppCacheData(
            ldkSendHashes = listOf("h"),
            ldkUncertainSends = setOf("h"),
            ldkFailedBeforeUncertain = mapOf("h" to 1L),
            ldkUnlistedSinceHeights = mapOf("h" to 1L),
        )
        assertFalse(json.decodeFromString<AppCacheData>(json.encodeToString(backedUp)).isLdkSendUncertain("h", 2L))
        val kept = json.encodeToString(backedUp.withoutDeviceOnlyFields())
        assertFalse("ldkFailedBeforeUncertain" in kept)
        assertFalse("ldkUnlistedSinceHeights" in kept)

        for (stored in listOf(older, kept)) {
            val restored = json.decodeFromString<AppCacheData>(stored)
            for (failedAt in listOf(null, 0L, Long.MAX_VALUE)) {
                assertTrue(restored.isLdkSendUncertain("h", failedAt), "$stored, $failedAt")
            }
        }
    }

    @Test
    fun `which of the node's sends failed is kept on this phone`() {
        val stored = json.encodeToString(AppCacheData(ldkFailedSends = setOf("h")))

        assertEquals(setOf("h"), json.decodeFromString<AppCacheData>(stored).ldkFailedSends)
        assertEquals(emptySet(), json.decodeFromString<AppCacheData>("{}").ldkFailedSends)
    }

    @Test
    fun `when the node's sends were complete is kept on this phone`() {
        val stored = json.encodeToString(AppCacheData(ldkSendHashesCompleteAt = 1L))

        assertEquals(1L, json.decodeFromString<AppCacheData>(stored).ldkSendHashesCompleteAt)
        assertNull(json.decodeFromString<AppCacheData>("{}").ldkSendHashesCompleteAt)
    }

    @Test
    fun `the node id is kept on this phone`() {
        val stored = json.encodeToString(AppCacheData(nodeId = "node"))

        assertEquals("node", json.decodeFromString<AppCacheData>(stored).nodeId)
        assertNull(json.decodeFromString<AppCacheData>("{}").nodeId)
    }

    @Test
    fun `the known channel count is kept on this phone, zero too`() {
        for (count in listOf(null, 0, 2)) {
            val stored = json.encodeToString(AppCacheData(knownChannelCount = count))

            assertEquals(count, json.decodeFromString<AppCacheData>(stored).knownChannelCount)
        }
    }

    @Test
    fun `AppCacheSerializer reads a legacy receive invoice without a stored payment hash`() = test {
        val cachedReceive = AppCacheSerializer.readFrom(
            """{"bolt11":"$LEGACY_BOLT11","bip21":"bitcoin:bc1qtest?lightning=$LEGACY_BOLT11"}"""
                .byteInputStream(),
        )

        assertEquals(LEGACY_BOLT11, cachedReceive.bolt11)
        assertEquals("", cachedReceive.bolt11PaymentHash)
    }

    @Test
    fun `invalidateReceiveLightningInvoice clears the paid request and preserves other cache data`() {
        val cache = AppCacheData(
            onchainAddress = "bc1qtest",
            bolt11 = "paidInvoice",
            bolt11PaymentHash = "paymentHash",
            bip21 = "bitcoin:bc1qtest?lightning=paidInvoice",
            balance = BalanceState(totalOnchainSats = 42uL),
        )

        val invalidated = cache.invalidateReceiveLightningInvoice()

        assertEquals("", invalidated.bolt11)
        assertEquals("", invalidated.bolt11PaymentHash)
        assertEquals("", invalidated.bip21)
        assertEquals(cache.onchainAddress, invalidated.onchainAddress)
        assertEquals(cache.balance, invalidated.balance)
    }

    @Test
    fun `legacy deleted activity id applies only to the default wallet`() = test {
        val cache = AppCacheData(deletedActivities = listOf("shared-id"))

        assertTrue(cache.isActivityDeleted("shared-id", WalletScope.default))
        assertFalse(cache.isActivityDeleted("shared-id", "hardware-wallet"))
    }

    @Test
    fun `scoped deleted activity id applies only to its wallet`() = test {
        val cache = AppCacheData(
            deletedActivities = listOf(scopedActivityId("hardware-wallet", "shared-id"))
        )

        assertTrue(cache.isActivityDeleted("shared-id", "hardware-wallet"))
        assertFalse(cache.isActivityDeleted("shared-id", WalletScope.default))
    }
}
