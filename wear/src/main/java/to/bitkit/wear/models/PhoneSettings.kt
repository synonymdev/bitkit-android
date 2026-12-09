package to.bitkit.wear.models

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import to.bitkit.wear.utils.AppError

/**
 * The phone's QuickPay settings: payments of up to [amountUsd] US dollars skip the confirmation, up to
 * [amountUsd] times [dailyMultiplier] dollars a day. [watch] is the watch's own QuickPay, set on the phone, or null
 * when the phone's settings hold none that can be read; the watch pays under QuickPay only when both are on.
 */
data class QuickPayLimits(
    val isEnabled: Boolean,
    val amountUsd: Int,
    val dailyMultiplier: Int,
    val watch: WatchQuickPayLimits? = null,
) {
    val thresholdCents: Long get() = amountUsd * CENTS_PER_USD
    val dailyCapCents: Long get() = thresholdCents * dailyMultiplier

    /** The watch's own limits when QuickPay is on for the watch: on the phone and on the watch both. */
    val watchLimits: WatchQuickPayLimits? get() = watch?.takeIf { isEnabled && it.isEnabled }

    companion object {
        const val CENTS_PER_USD = 100L

        /** The largest values the phone's QuickPay sliders offer; a backup with more is not the phone's. */
        const val MAX_AMOUNT_USD = 50
        const val MAX_DAILY_MULTIPLIER = 50
    }
}

/**
 * The watch's own QuickPay, set on the phone (`docs/wear.md`, QuickPay): off until the phone's user turns it on, and
 * then payments of up to [amountUsd] US dollars skip the hold on the watch, up to [amountUsd] times [dailyMultiplier]
 * dollars a day of the watch's own payments. The phone's daily limit still bounds the two devices together.
 */
data class WatchQuickPayLimits(
    val isEnabled: Boolean,
    val amountUsd: Int,
    val dailyMultiplier: Int,
) {
    val thresholdCents: Long get() = amountUsd * QuickPayLimits.CENTS_PER_USD
    val dailyCapCents: Long get() = thresholdCents * dailyMultiplier
}

/**
 * What the watch adopts from the phone's settings backup. A display value is null when the backup does not hold a
 * readable one, and the watch then keeps its own. [quickPay] is null when its values cannot all be read, which turns
 * QuickPay off on the watch; so is its [QuickPayLimits.watch] when the watch's own values cannot all be read, as in
 * a backup of a phone that predates them.
 */
data class PhoneSettings(
    val primaryDisplay: PrimaryDisplay?,
    val displayUnit: BitcoinDisplayUnit?,
    val selectedCurrency: String?,
    val quickPay: QuickPayLimits?,
)

/** A settings backup as read: its [settings], and when the phone wrote it, by its clock, when the backup says. */
data class PhoneSettingsBackup(
    val settings: PhoneSettings,
    val createdAtMs: Long?,
)

sealed class PhoneSettingsError(message: String, cause: Throwable? = null) : AppError(message, cause) {
    /** The backup is not the JSON envelope the phone writes. */
    class Unreadable(cause: Throwable? = null) : PhoneSettingsError("The settings backup cannot be read", cause)

    /** The backup was written in a layout newer than this app knows. */
    class NewerSchema(version: Int) : PhoneSettingsError("The settings backup has version '$version'")
}

/**
 * Reads the phone's `BackupCategory.SETTINGS` envelope (`SettingsBackupV1`: `version`, `createdAt`, `settings`), as
 * bitkit-android and bitkit-ios write it. Only the keys the watch adopts are read; every other key is ignored.
 */
object PhoneSettingsParser {
    /** The newest envelope version this reader knows. */
    const val SCHEMA_VERSION = 1

    /** A settings envelope is a few kilobytes; anything larger than this is not one. */
    const val MAX_BYTES = 256 * 1024

    private val json = Json { isLenient = true }

    /** Fails with a [PhoneSettingsError]. */
    fun parse(bytes: ByteArray): PhoneSettings = parseBackup(bytes).settings

    /** [parse] with the backup's own time, the envelope's `createdAt`. Fails with a [PhoneSettingsError]. */
    fun parseBackup(bytes: ByteArray): PhoneSettingsBackup {
        if (bytes.size > MAX_BYTES) throw PhoneSettingsError.Unreadable()
        val root = runCatching { json.parseToJsonElement(bytes.decodeToString()) as JsonObject }
            .getOrElse { throw PhoneSettingsError.Unreadable(it) }
        val version = when (val element = root["version"]) {
            null -> SCHEMA_VERSION
            else -> (element as? JsonPrimitive)?.intOrNull ?: throw PhoneSettingsError.Unreadable()
        }
        if (version > SCHEMA_VERSION) throw PhoneSettingsError.NewerSchema(version)
        if (version < 1) throw PhoneSettingsError.Unreadable()
        val settings = root["settings"] as? JsonObject ?: throw PhoneSettingsError.Unreadable()
        val adopted = PhoneSettings(
            primaryDisplay = settings["primaryDisplay"].enumOrNull<PrimaryDisplay>(),
            displayUnit = settings["displayUnit"].enumOrNull<BitcoinDisplayUnit>(),
            selectedCurrency = settings["selectedCurrency"].stringOrNull()?.takeIf { CURRENCY_CODE.matches(it) },
            quickPay = quickPay(settings),
        )
        val createdAtMs = (root["createdAt"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
        return PhoneSettingsBackup(adopted, createdAtMs)
    }

    /**
     * The same settings as the paired phone pushes them over the link, held to the same rules as a backup: a value
     * that is not one the phone can have is dropped, and QuickPay values outside the phone's sliders turn it off.
     */
    @Suppress("LongParameterList")
    fun fromPush(
        primaryDisplay: String?,
        displayUnit: String?,
        selectedCurrency: String?,
        isQuickPayEnabled: Boolean,
        quickPayAmount: Int,
        quickPayDailyLimitMultiplier: Int,
        isWatchQuickPayEnabled: Boolean,
        watchQuickPayAmount: Int,
        watchQuickPayDailyLimitMultiplier: Int,
    ): PhoneSettings = PhoneSettings(
        primaryDisplay = primaryDisplay?.let { JsonPrimitive(it).enumOrNull<PrimaryDisplay>() },
        displayUnit = displayUnit?.let { JsonPrimitive(it).enumOrNull<BitcoinDisplayUnit>() },
        selectedCurrency = selectedCurrency?.takeIf { CURRENCY_CODE.matches(it) },
        quickPay = quickPay(isQuickPayEnabled, quickPayAmount, quickPayDailyLimitMultiplier)?.copy(
            watch = watchQuickPay(isWatchQuickPayEnabled, watchQuickPayAmount, watchQuickPayDailyLimitMultiplier),
        ),
    )

    private fun quickPay(settings: JsonObject): QuickPayLimits? {
        val phone = quickPay(
            isEnabled = settings["isQuickPayEnabled"].boolOrNull(),
            amountUsd = settings["quickPayAmount"].intOrNull(),
            multiplier = settings["quickPayDailyLimitMultiplier"].intOrNull(),
        ) ?: return null
        val watch = watchQuickPay(
            isEnabled = settings["isWatchQuickPayEnabled"].boolOrNull(),
            amountUsd = settings["watchQuickPayAmount"].intOrNull(),
            multiplier = settings["watchQuickPayDailyLimitMultiplier"].intOrNull(),
        )
        return phone.copy(watch = watch)
    }

    private fun quickPay(isEnabled: Boolean?, amountUsd: Int?, multiplier: Int?): QuickPayLimits? {
        if (isEnabled == null || amountUsd == null || multiplier == null) return null
        if (!isInRange(amountUsd, multiplier)) return null
        return QuickPayLimits(isEnabled, amountUsd, multiplier)
    }

    /** The watch's own QuickPay, or null, which keeps it off, when any of its values is missing or out of range. */
    private fun watchQuickPay(isEnabled: Boolean?, amountUsd: Int?, multiplier: Int?): WatchQuickPayLimits? {
        if (isEnabled == null || amountUsd == null || multiplier == null) return null
        if (!isInRange(amountUsd, multiplier)) return null
        return WatchQuickPayLimits(isEnabled, amountUsd, multiplier)
    }

    private fun isInRange(amountUsd: Int, multiplier: Int): Boolean =
        amountUsd in 1..QuickPayLimits.MAX_AMOUNT_USD && multiplier in 1..QuickPayLimits.MAX_DAILY_MULTIPLIER

    private fun JsonElement?.boolOrNull(): Boolean? =
        (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    private fun JsonElement?.intOrNull(): Int? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull

    private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * An enum as kotlinx writes it, a string, or as Swift's `Codable` does, an object with the case as its one key.
     * Names match without their case and underscores, as in the phone's reader.
     */
    private inline fun <reified T : Enum<T>> JsonElement?.enumOrNull(): T? {
        val name = when (this) {
            is JsonPrimitive -> stringOrNull()
            is JsonObject -> keys.singleOrNull()
            else -> null
        } ?: return null
        return enumValues<T>().firstOrNull { it.name.normalized() == name.normalized() }
    }

    private fun String.normalized() = filter { it != '_' }.lowercase()

    private val CURRENCY_CODE = Regex("^[A-Z]{3}$")
}
