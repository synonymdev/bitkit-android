package to.bitkit.data.serializers

import kotlinx.serialization.encodeToString
import org.junit.Test
import to.bitkit.data.WatchLinkData
import to.bitkit.di.json
import to.bitkit.test.BaseUnitTest
import to.bitkit.wearlink.LinkRecord
import to.bitkit.wearlink.Removal
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals

class WatchLinkSerializerTest : BaseUnitTest() {
    @Test
    fun `read keeps the store of a record with the unpair removal of an earlier build, without the removal`() = test {
        val record = LinkRecord("pairing", "peer", "node", "Watch", pairedAtMs = 1, removal = Removal.Erase)
        val stored = WatchLinkData(
            record = record,
            transferAttempts = 2,
            transferLockedUntilMs = 100,
            pairPromptNodeIds = listOf("node"),
        )
        val raw = json.encodeToString(stored).replace("\"Erase\"", "\"Unpair\"")

        val result = WatchLinkSerializer.readFrom(ByteArrayInputStream(raw.encodeToByteArray()))

        assertEquals(stored.copy(record = record.copy(removal = null)), result)
    }
}
