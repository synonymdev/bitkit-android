package to.bitkit.models

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import to.bitkit.R

@Serializable
enum class BackupCategory(
    @DrawableRes val icon: Int,
    @StringRes val title: Int,
) {
    LIGHTNING_CONNECTIONS(
        icon = R.drawable.ic_lightning,
        title = R.string.settings__backup__category_connections,
    ),
    BLOCKTANK(
        icon = R.drawable.ic_note,
        title = R.string.settings__backup__category_connection_receipts,
    ),
    ACTIVITY(
        icon = R.drawable.ic_transfer,
        title = R.string.settings__backup__category_transaction_log,
    ),
    WALLET(
        icon = R.drawable.ic_timer_alt,
        title = R.string.settings__backup__category_wallet,
    ),
    USDT_RECOVERY(
        icon = R.drawable.ic_timer_alt,
        title = R.string.usdt__settings_title,
    ),
    SETTINGS(
        icon = R.drawable.ic_settings,
        title = R.string.settings__backup__category_settings,
    ),
    WIDGETS(
        icon = R.drawable.ic_rectangles_two,
        title = R.string.settings__backup__category_widgets,
    ),
    METADATA(
        icon = R.drawable.ic_tag,
        title = R.string.settings__backup__category_tags,
    ),
    SPARK_EXIT(
        icon = R.drawable.ic_lightning,
        title = R.string.settings__backup__category_spark_exit,
    ),
    PAYKIT_STORE(
        icon = R.drawable.ic_timer_alt,
        title = R.string.settings__backup__category_wallet,
    ),
    // Descoped in v1, will return in v2:
    // PROFILE(
    //     icon = R.drawable.ic_user,
    //     title = R.string.settings__backup__category_profile,
    // ),
    // CONTACTS(
    //     icon = R.drawable.ic_users,
    //     title = R.string.settings__backup__category_contacts,
    // ),
    ;

    /** Whether Bitkit still uploads this category; [BLOCKTANK] is only restored from older backups. */
    val isUploaded: Boolean get() = this != BLOCKTANK

    /** Whether the backup settings list it and date its last backup; [PAYKIT_STORE] shows only as part of [WALLET]. */
    val isListed: Boolean get() = isUploaded && this != PAYKIT_STORE
}

/**
 * @property running Backup is currently in progress
 * @property synced Timestamp in millis of last time this backup succeeded
 * @property required Timestamp in millis of last time the data changed
 * @property mergedVersion VSS version of the stored copy this device last wrote or merged, for the categories that
 * merge copies another device on the same wallet stored
 * @property mergedDigest SHA-256 of that copy's bytes in hex, which tells it from another device's copy at the same
 * version; null when unknown
 * @property heldRowIds For [BackupCategory.METADATA], the tag rows a stored copy may still hold, as [tagRowIds] lists
 * them, and the kept payment contacts dropped here, as [contactRowIds] does, that no activity backup started since
 * covers; null when unknown
 */
@Serializable
data class BackupItemStatus(
    val running: Boolean = false,
    val synced: Long = 0,
    val required: Long = 0,
    val mergedVersion: Long = 0,
    val mergedDigest: String? = null,
    @SerialName("heldTagRowIds")
    val heldRowIds: Set<String>? = null,
) {
    val isRequired: Boolean get() = synced < required
}
