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
}
