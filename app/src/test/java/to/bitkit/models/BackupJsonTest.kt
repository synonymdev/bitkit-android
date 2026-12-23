package to.bitkit.models

import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.BitcoinNetworkEnum
import com.synonym.bitkitcore.BtOpenChannelState
import com.synonym.bitkitcore.BtOrderState
import com.synonym.bitkitcore.BtOrderState2
import com.synonym.bitkitcore.CJitStateEnum
import com.synonym.bitkitcore.PaymentState
import com.synonym.bitkitcore.PaymentType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import to.bitkit.data.PaykitGivenAddress
import to.bitkit.data.SettingsData
import to.bitkit.di.json
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertNull

/** Fixtures in `resources/ios-backup` are bitkit-ios `BackupService` output, encoded by Swift's `JSONEncoder`. */
class BackupJsonTest {

    @Test
    fun `decodes iOS metadata with omitted optionals`() {
        val backup = decodeBackup<MetadataBackupV1>(iosFixture("metadata"))

        assertEquals(2, backup.tagMetadata.size)
        assertNull(backup.tagMetadata[0].txId)
        assertNull(backup.tagMetadata[0].channelId)
        assertEquals(listOf("QA1164"), backup.tagMetadata[0].tags)
        assertEquals(PubkySessionBackupKind.LocalSeed, backup.pubkySession?.kind)
        assertEquals("Contact Wallet", backup.pubkyContactProfileOverrides?.values?.single()?.name)
    }

    /** The same text is a test of bitkit-ios, so each app reads what the other wrote. */
    @Test
    fun `the addresses contacts got read the same in both apps`() {
        val key = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        val text = """
        {"version":1,"createdAt":1,"transfers":[],"paykitGivenAddresses":{"$key":[
          {"addressType":"nativeSegwit","receiveIndex":41,"address":"bcrt1q41"},
          {"addressType":"taproot","receiveIndex":3,"address":null},
          {"addressType":"nativeSegwit","receiveIndex":42,"address":"bcrt1q42"},
          {"addressType":"nativeSegwit","receiveIndex":7}
        ]}}
        """

        val backup = json.decodeFromString<WalletBackupV1>(text)

        assertEquals(
            mapOf(
                key to listOf(
                    PaykitGivenAddress("nativeSegwit", 41, "bcrt1q41"),
                    PaykitGivenAddress("taproot", 3, null),
                    PaykitGivenAddress("nativeSegwit", 42, "bcrt1q42"),
                    PaykitGivenAddress("nativeSegwit", 7, null),
                ),
            ),
            backup.paykitGivenAddresses,
        )
        assertEquals(
            json.parseToJsonElement(
                """
                {"$key":[
                  {"addressType":"nativeSegwit","receiveIndex":41,"address":"bcrt1q41"},
                  {"addressType":"taproot","receiveIndex":3,"address":null},
                  {"addressType":"nativeSegwit","receiveIndex":42,"address":"bcrt1q42"},
                  {"addressType":"nativeSegwit","receiveIndex":7,"address":null}
                ]}
                """,
            ),
            json.parseToJsonElement(json.encodeToString(backup)).jsonObject["paykitGivenAddresses"],
        )
    }

    /** The same file is in bitkit-ios, whose test reads and writes it too. */
    @Test
    fun `reads and writes the contacts of a metadata backup as bitkit-ios does`() {
        val raw = requireNotNull(javaClass.getResourceAsStream("/contact-backup.json")).bufferedReader().readText()
        val alice = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        val bob = "pubky1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"
        val identity = "pubky5rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xy"

        val backup = decodeBackup<MetadataBackupV1>(raw)

        val edits = requireNotNull(backup.pubkyContactEdits)
        assertEquals(PubkyContactEdit(PubkyProfileData("Bob", ""), updatedAt = 0), edits[""]?.get(bob))
        val edit = requireNotNull(edits[identity]?.get(alice))
        assertEquals("Alice" to 1_793_351_854_000, edit.profile.name to edit.updatedAt)
        assertEquals(mapOf(alice to edit.profile), backup.pubkyContactProfileOverrides)
        assertEquals(mapOf("trezor:wallet:assigned" to alice), backup.cache.hwActivityContacts)
        val written = json.parseToJsonElement(json.encodeToString(backup)).jsonObject
        val expected = json.parseToJsonElement(raw).jsonObject
        listOf("pubkyContactProfileOverrides", "pubkyContactEdits", "pubkyRingContacts", "pubkyDeletedContacts")
            .forEach { assertEquals(expected[it], written[it]?.withoutNulls(), it) }
        val cache = requireNotNull(written["cache"]).jsonObject
        listOf("detachedActivityContacts", "hwActivityContacts")
            .forEach { assertEquals(expected["cache"]?.jsonObject?.get(it), cache[it], it) }
    }

    @Test
    fun `decodes iOS settings written in iOS forms`() {
        val settings = decodeSettingsBackup(iosFixture("settings")).settings

        assertEquals(listOf("nativeSegwit", "taproot"), settings.addressTypesToMonitor)
        assertEquals(PrimaryDisplay.FIAT, settings.primaryDisplay)
        assertEquals(BitcoinDisplayUnit.CLASSIC, settings.displayUnit)
        assertEquals(TransactionSpeed.Fast, settings.defaultTransactionSpeed)
        assertEquals(CoinSelectionPreference.LargestFirst, settings.coinSelectPreference)
        assertEquals(false, settings.coinSelectAuto)
        assertEquals("tcp://192.168.1.10:60001", settings.electrumServer)
        assertEquals(true, settings.backupVerified)
    }

    @Test
    fun `keeps the default for a setting it cannot read`() {
        val raw = """{"version":1,"createdAt":1,"settings":{"primaryDisplay":"Fiat","quickPayAmount":"lots"}}"""

        val settings = decodeSettingsBackup(raw).settings

        assertEquals(PrimaryDisplay.FIAT, settings.primaryDisplay)
        assertEquals(SettingsData().quickPayAmount, settings.quickPayAmount)
    }

    @Test
    fun `a backup with the watch's own quickpay keys of an earlier build decodes and keeps the phone's quickpay`() {
        val raw = """{"version":1,"createdAt":1,"settings":{"isQuickPayEnabled":true,"quickPayAmount":10,""" +
            """"isWatchQuickPayEnabled":true,"watchQuickPayAmount":20,"watchQuickPayDailyLimitMultiplier":2}}"""

        val settings = decodeSettingsBackup(raw).settings

        assertEquals(true, settings.isQuickPayEnabled)
        assertEquals(10, settings.quickPayAmount)
    }

    @Test
    fun `a backup without the watch install prompt key, as from an older build or bitkit-ios, gives its default`() {
        val settings = decodeSettingsBackup(iosFixture("settings")).settings

        assertEquals(false, settings.watchInstallPromptSeen)
    }

    @Test
    fun `rejects a settings envelope without settings`() {
        assertFails { decodeSettingsBackup("""{"version":1,"createdAt":1}""") }
    }

    @Test
    fun `decodes iOS blocktank enums`() {
        val backup = decodeBackup<BlocktankBackupV1>(iosFixture("blocktank"))

        assertEquals(BitcoinNetworkEnum.REGTEST, backup.info?.onchain?.network)
        assertEquals(BtOrderState.OPEN, backup.orders.single().state)
        assertEquals(BtOrderState2.EXECUTED, backup.orders.single().state2)
        assertEquals(BtOpenChannelState.OPEN, backup.orders.single().channel?.state)
        assertEquals(CJitStateEnum.CREATED, backup.cjitEntries.single().state)
    }

    @Test
    fun `decodes iOS activity enum wrappers`() {
        val backup = decodeBackup<ActivityBackupV1>(iosFixture("activity"))

        val lightning = assertIs<Activity.Lightning>(backup.activities[0]).v1
        assertEquals(PaymentType.SENT, lightning.txType)
        assertEquals(PaymentState.SUCCEEDED, lightning.status)
        assertEquals("pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw374y", lightning.contact)
        val onchain = assertIs<Activity.Onchain>(backup.activities[1]).v1
        assertEquals(PaymentType.RECEIVED, onchain.txType)
        assertNull(onchain.channelId)
        assertEquals(listOf("QA1164"), backup.activityTags.single().tags)
    }

    @Test
    fun `decodes Android envelopes unchanged`() {
        val metadata = decodeBackup<MetadataBackupV1>(iosFixture("metadata"))
        val settings = decodeSettingsBackup(iosFixture("settings"))
        val blocktank = decodeBackup<BlocktankBackupV1>(iosFixture("blocktank"))
        val activity = decodeBackup<ActivityBackupV1>(iosFixture("activity"))

        assertEquals(metadata, decodeBackup(json.encodeToString(metadata)))
        assertEquals(settings, decodeSettingsBackup(json.encodeToString(settings)))
        assertEquals(blocktank, decodeBackup(json.encodeToString(blocktank)))
        assertEquals(activity, decodeBackup(json.encodeToString(activity)))
    }

    private fun JsonElement.withoutNulls(): JsonElement = when (this) {
        is JsonObject -> JsonObject(filterValues { it !is JsonNull }.mapValues { it.value.withoutNulls() })
        is JsonArray -> JsonArray(map { it.withoutNulls() })
        else -> this
    }

    private fun iosFixture(name: String) =
        requireNotNull(javaClass.getResourceAsStream("/ios-backup/$name.json")).bufferedReader().readText()
}
