package to.bitkit.wearlink

import kotlin.test.Test
import kotlin.test.assertEquals

class LinkDocsTest {
    @Test
    fun `a settings push with the watch's own quickpay keys of an earlier build reads as one without them`() {
        val raw = """{"primaryDisplay":"BITCOIN","displayUnit":"MODERN","selectedCurrency":"EUR",""" +
            """"isQuickPayEnabled":true,"quickPayAmount":5,"quickPayDailyLimitMultiplier":5,"changedAtMs":100,""" +
            """"isWatchQuickPayEnabled":true,"watchQuickPayAmount":20,"watchQuickPayDailyLimitMultiplier":2}"""

        val settings = linkJson.decodeFromString<SettingsDoc>(raw)

        assertEquals(SettingsDoc("BITCOIN", "MODERN", "EUR", true, 5, 5, changedAtMs = 100), settings)
    }

    @Test
    fun `a record with the unpair removal of an earlier build reads as one without a removal`() {
        val record = LinkRecord("pairing", "peer", "node", "Watch", pairedAtMs = 1, removal = Removal.Erase)
        val raw = linkJson.encodeToString(record).replace("\"Erase\"", "\"Unpair\"")

        assertEquals(record.copy(removal = null), linkJson.decodeFromString<LinkRecord>(raw))
    }

    @Test
    fun `a record keeps its erase removal and its lack of one`() {
        val record = LinkRecord("pairing", "peer", "node", "Watch", pairedAtMs = 1, removal = Removal.Erase)

        assertEquals(record, linkJson.decodeFromString<LinkRecord>(linkJson.encodeToString(record)))
        val none = record.copy(removal = null)
        assertEquals(none, linkJson.decodeFromString<LinkRecord>(linkJson.encodeToString(none)))
    }
}
