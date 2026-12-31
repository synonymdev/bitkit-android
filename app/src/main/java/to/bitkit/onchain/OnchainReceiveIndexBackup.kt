package to.bitkit.onchain

import com.synonym.bitkitcore.AddressType
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import to.bitkit.models.toAddressType
import to.bitkit.models.toSettingsString
import to.bitkit.utils.Logger

private const val TAG = "OnchainReceiveIndexBackup"

/** The backup's field for these receive indexes, or null for none, which leaves the field out. */
fun Map<AddressType, UInt>.toBackupField(): JsonObject? {
    if (isEmpty()) return null
    return JsonObject(entries.associate { (type, index) -> type.toSettingsString() to JsonPrimitive(index.toLong()) })
}

/**
 * The highest receive index handed out per address type, as the backup [field] has it. What cannot be read counts as
 * absent, so it never fails a restore: a damaged field as a whole, and an entry that is not one by itself.
 */
fun receiveIndexesOfBackup(field: JsonElement?): Map<AddressType, UInt> {
    if (field == null || field is JsonNull) return emptyMap()
    if (field !is JsonObject) {
        Logger.warn("Skipped the receive indexes of the backup: not an object", context = TAG)
        return emptyMap()
    }
    return field.entries.mapNotNull { (key, value) ->
        val type = key.toAddressType()
        val index = (value as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toLongOrNull()
            ?.takeIf { it in 0..Int.MAX_VALUE.toLong() }
        if (type == null || index == null) {
            Logger.warn("Skipped a receive index of the backup that cannot be read", context = TAG)
            return@mapNotNull null
        }
        type to index.toUInt()
    }.toMap()
}
