// Copied from app/src/main/java/to/bitkit/ext/DateTime.kt (UiDateStyle, uiDateStyleFor, dateTimeFormatterOf) and the
// formatting of app/src/main/java/to/bitkit/ui/utils/DateText.kt; keep both in sync until a shared module exists.
package to.bitkit.wear.ext

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

fun dateTimeFormatterOf(
    pattern: String,
    locale: Locale = Locale.getDefault(),
    zone: ZoneId = ZoneId.systemDefault(),
): DateTimeFormatter = DateTimeFormatter.ofPattern(pattern, locale).withZone(zone)

/** How the phone's activity shows a time: the time alone today, with the day this year, with the year before. */
fun uiDateStyleFor(
    timestamp: ULong,
    today: LocalDate = LocalDate.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): UiDateStyle {
    val date = Instant.ofEpochSecond(timestamp.toLong()).atZone(zone).toLocalDate()
    return when {
        date == today -> UiDateStyle.TIME
        date.year == today.year -> UiDateStyle.DATE_TIME
        else -> UiDateStyle.DATE_TIME_YEAR
    }
}

/** [timestamp], in epoch seconds, in [style], as the phone's `uiDateText` writes it. */
fun uiDateText(
    timestamp: ULong,
    style: UiDateStyle,
    is24Hour: Boolean,
    locale: Locale = Locale.getDefault(),
    zone: ZoneId = ZoneId.systemDefault(),
): String = dateTimeFormatterOf(style.pattern(is24Hour), locale, zone).format(Instant.ofEpochSecond(timestamp.toLong()))

enum class UiDateStyle {
    TIME,
    DATE,
    DATE_TIME,
    DATE_TIME_YEAR,
    ;

    fun pattern(is24Hour: Boolean): String {
        val time = if (is24Hour) TIME_24H else TIME_12H
        return when (this) {
            TIME -> time
            DATE -> DAY
            DATE_TIME -> "$DAY, $time"
            DATE_TIME_YEAR -> "$DAY_WITH_YEAR, $time"
        }
    }

    private companion object {
        const val TIME_12H = "h:mm a"
        const val TIME_24H = "HH:mm"
        const val DAY = "MMMM d"
        const val DAY_WITH_YEAR = "MMMM d yyyy"
    }
}
