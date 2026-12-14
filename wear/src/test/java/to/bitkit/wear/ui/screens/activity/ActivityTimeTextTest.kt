package to.bitkit.wear.ui.screens.activity

import org.junit.Test
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.test.assertEquals

/** The activity list writes its times as the phone's does: the time today, the day this year, the year before. */
class ActivityTimeTextTest {
    private fun text(timestamp: ZonedDateTime, is24Hour: Boolean = false) =
        activityTimeText(timestamp.toEpochSecond(), NOW.toEpochSecond(), is24Hour, Locale.US, ZoneOffset.UTC)

    @Test
    fun `a payment of today shows its time alone, in 12 or 24 hours`() {
        val payment = NOW.withHour(9).withMinute(5)

        assertEquals("9:05 AM", text(payment))
        assertEquals("09:05", text(payment, is24Hour = true))
    }

    @Test
    fun `a payment earlier this year shows its day and time`() {
        assertEquals("March 3, 6:40 PM", text(ZonedDateTime.of(2026, 3, 3, 18, 40, 0, 0, ZoneOffset.UTC)))
        assertEquals("November 28, 23:59", text(NOW.minusDays(1).withHour(23).withMinute(59), is24Hour = true))
    }

    @Test
    fun `a payment of an earlier year shows the year too`() {
        assertEquals("December 31 2025, 11:00 PM", text(ZonedDateTime.of(2025, 12, 31, 23, 0, 0, 0, ZoneOffset.UTC)))
    }

    private companion object {
        val NOW: ZonedDateTime = ZonedDateTime.of(2026, 11, 29, 14, 30, 0, 0, ZoneOffset.UTC)
    }
}
