package to.bitkit.ext

import android.icu.text.MessageFormat
import to.bitkit.env.Defaults
import to.bitkit.models.linkUrlParts
import to.bitkit.utils.Logger

private const val TAG = "StringExt"

private val LINE_BREAK_REGEX = Regex("\\r\\n|[\\n\\u000B\\u000C\\r\\u0085\\u2028\\u2029]")

fun String.ellipsisMiddle(totalLength: Int): String {
    return when {
        this.length > totalLength -> {
            val halfLength = (totalLength - 1) / 2
            "${this.take(halfLength)}…${this.takeLast(halfLength)}"
        }
        else -> this
    }
}

fun String.truncate(length: Int): String {
    return if (this.length > length) {
        "${this.substring(0, length - 3)}..."
    } else {
        this
    }.trim()
}

fun String.removeSpaces() = this.filterNot { it.isWhitespace() }

fun String.spaceToNewline() = replace(" ", "\n")

fun String.sanitizeTag(): String = replace(LINE_BREAK_REGEX, " ")
    .take(Defaults.TAG_MAX_LENGTH)
    .dropDanglingSurrogate()

private fun String.dropDanglingSurrogate(): String =
    if (isNotEmpty() && last().isHighSurrogate()) dropLast(1) else this

private const val ZERO_WIDTH_JOINER = 0x200D
private const val EMOJI_VARIATION = 0xFE0F
private val SKIN_TONES = 0x1F3FB..0x1F3FF
private val EMOJI_TAGS = 0xE0020..0xE007F
private val REGIONAL_INDICATORS = 0x1F1E6..0x1F1FF
private val EMOJI_SYMBOLS =
    setOf(Character.OTHER_SYMBOL.toInt(), Character.MATH_SYMBOL.toInt(), Character.MODIFIER_SYMBOL.toInt())
private val EMOJI_MARKS = setOf(Character.NON_SPACING_MARK.toInt(), Character.ENCLOSING_MARK.toInt())

/**
 * One line of at most [maxLength] UTF-16 units: line breaks and other control characters become spaces, and the cut
 * never leaves part of an emoji.
 */
fun String.sanitizeNote(maxLength: Int): String {
    val line = replace(LINE_BREAK_REGEX, " ").map { if (it.isISOControl()) ' ' else it }.joinToString("")
    return line.takeWhole(maxLength)
}

/** The start of the text in at most [maxLength] UTF-16 units, cut so that it never leaves part of an emoji. */
fun String.takeWhole(maxLength: Int): String {
    if (length <= maxLength) return this
    var end = maxLength
    while (end > 0 && splitsEmoji(end)) end--
    return substring(0, end)
}

/** A payment request's note as the text of its invoice: Spark refuses one that holds an unprintable character. */
fun String.toInvoiceText(): String = buildString {
    this@toInvoiceText.codePoints().forEach {
        when (Character.getType(it).toByte()) {
            Character.CONTROL,
            Character.SPACE_SEPARATOR,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            -> append(' ')

            Character.FORMAT,
            Character.PRIVATE_USE,
            Character.SURROGATE,
            Character.UNASSIGNED,
            -> Unit

            else -> appendCodePoint(it)
        }
    }
}

private fun String.splitsEmoji(index: Int): Boolean {
    if (this[index].isLowSurrogate() && this[index - 1].isHighSurrogate()) return true
    val next = codePointAt(index)
    if (next == ZERO_WIDTH_JOINER || isEmojiJoiner(index - 1)) return true
    if (next in SKIN_TONES || next in EMOJI_TAGS || Character.getType(next) in EMOJI_MARKS) return true
    if (next !in REGIONAL_INDICATORS) return false
    // A flag is a pair of regional indicators, so an odd number of them before the cut is half a flag.
    val before = substring(0, index).codePoints().toArray()
    return before.reversed().takeWhile { it in REGIONAL_INDICATORS }.size % 2 == 1
}

// A letter of some scripts ends in a joiner too, as in Malayalam, and is whole there.
private fun String.isEmojiJoiner(index: Int): Boolean {
    if (index < 1 || codePointAt(index) != ZERO_WIDTH_JOINER) return false
    val joined = codePointBefore(index)
    return joined == EMOJI_VARIATION || Character.getType(joined) in EMOJI_SYMBOLS
}

fun String.toLongOrDefault(defaultValue: Long = 0): Long = toLongOrNull() ?: defaultValue

/**
 * Pluralizes this string using the ICU MessageFormat with the provided arguments map.
 *
 * @param argMap A map of arguments to be formatted into the string for pluralization.
 */
fun String.formatPlural(argMap: Map<Any, Any>): String =
    runCatching { MessageFormat(this).format(argMap) }
        .getOrElse {
            Logger.warn("Failed to format plural pattern '$this'", it, context = TAG)
            this
        }

private val WEB_LINK_SCHEMES = setOf("http", "https")

/** A URI scheme and its colon at the start of a value. */
internal val URI_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

/**
 * Whether this is an http(s) link, with or without its scheme: the only links a social v1 profile accepts.
 * A value with any other scheme, including a bare `host:port`, is refused, as the profile write keeps it unchanged.
 * Paykit needs the literal `http://` or `https://`, so a scheme without `//`, or a `\` in the authority, is refused.
 */
fun String.isWebLink(): Boolean {
    val value = trim()
    if (value.isEmpty() || value.any { it.isWhitespace() }) return false
    val hasScheme = URI_SCHEME.containsMatchIn(value)
    if (!hasScheme && '@' in value.substringBefore('/')) return false
    val url = if (hasScheme) value else "https://$value"
    val afterScheme = url.substringAfter(':')
    if (!afterScheme.startsWith("//")) return false
    val authority = afterScheme.drop(2).takeWhile { it !in "/?#" }
    val hostAndPort = authority.substringAfterLast('@')
    val rawHost = if (hostAndPort.startsWith('[')) hostAndPort else hostAndPort.substringBefore(':')
    if ('\\' in authority || rawHost.isEmpty()) return false
    val parts = url.linkUrlParts() ?: return false
    val host = parts.host.removeSuffix(".")
    return parts.scheme in WEB_LINK_SCHEMES &&
        '.' in host &&
        !host.substringAfterLast('.').all { it.isDigit() }
}
