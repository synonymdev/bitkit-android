package to.bitkit.data.serializers

import androidx.datastore.core.Serializer
import to.bitkit.data.WatchLinkData
import to.bitkit.di.json
import to.bitkit.utils.Logger
import java.io.InputStream
import java.io.OutputStream

object WatchLinkSerializer : Serializer<WatchLinkData> {
    private const val TAG = "WatchLinkSerializer"

    override val defaultValue: WatchLinkData = WatchLinkData()

    override suspend fun readFrom(input: InputStream): WatchLinkData {
        return runCatching {
            json.decodeFromString<WatchLinkData>(input.readBytes().decodeToString())
        }.getOrElse {
            Logger.error("Failed to deserialize WatchLinkData", it, context = TAG)
            defaultValue
        }
    }

    override suspend fun writeTo(t: WatchLinkData, output: OutputStream) {
        output.write(json.encodeToString(t).encodeToByteArray())
    }
}
