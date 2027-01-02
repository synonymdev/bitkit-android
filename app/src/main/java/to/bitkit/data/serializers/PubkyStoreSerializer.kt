package to.bitkit.data.serializers

import androidx.datastore.core.Serializer
import kotlinx.serialization.Serializable
import to.bitkit.data.PubkyStoreData
import to.bitkit.di.json
import to.bitkit.models.PubkyContactEdit
import to.bitkit.models.PubkyProfileData
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.UNKNOWN_EDIT_IDENTITY
import to.bitkit.models.mergedWith
import to.bitkit.utils.Logger
import java.io.InputStream
import java.io.OutputStream

object PubkyStoreSerializer : Serializer<PubkyStoreData> {
    private const val TAG = "PubkyStoreSerializer"

    override val defaultValue: PubkyStoreData = PubkyStoreData()

    override suspend fun readFrom(input: InputStream): PubkyStoreData {
        return runCatching {
            val stored = input.readBytes().decodeToString()
            json.decodeFromString<PubkyStoreData>(stored).withOlderEdits(json.decodeFromString(stored))
        }.getOrElse {
            Logger.error("Failed to deserialize PubkyStoreData", it, context = TAG)
            defaultValue
        }
    }

    // Up to 3.2 the edits were the signed-in identity's alone, kept without it; the next write drops the old field.
    private fun PubkyStoreData.withOlderEdits(older: OlderContactEdits): PubkyStoreData {
        if (older.contactProfileOverrides.isEmpty()) return this
        val owner = ownerPublicKey?.let { PubkyPublicKeyFormat.canonicalizedStored(it) } ?: UNKNOWN_EDIT_IDENTITY
        val edits = older.contactProfileOverrides.mapValues { PubkyContactEdit(it.value) }
        return copy(contactEdits = contactEdits.mergedWith(mapOf(owner to edits)))
    }

    @Serializable
    private data class OlderContactEdits(val contactProfileOverrides: Map<String, PubkyProfileData> = emptyMap())

    override suspend fun writeTo(t: PubkyStoreData, output: OutputStream) {
        output.write(json.encodeToString(t).encodeToByteArray())
    }
}
