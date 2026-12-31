package to.bitkit.data.serializers

import kotlinx.serialization.encodeToString
import org.junit.Test
import to.bitkit.data.SettingsData
import to.bitkit.di.json
import to.bitkit.env.Env
import to.bitkit.models.SettingsBackupV1
import to.bitkit.test.BaseUnitTest
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SettingsSerializerTest : BaseUnitTest() {
    @Test
    fun `read resets hidden Paykit payment methods`() = test {
        val stored = SettingsData(
            publicPaykitLightningEnabled = false,
            publicPaykitOnchainEnabled = false,
        )

        val result = SettingsSerializer.readFrom(
            ByteArrayInputStream(json.encodeToString(stored).encodeToByteArray())
        )

        assertTrue(result.publicPaykitLightningEnabled)
        assertTrue(result.publicPaykitOnchainEnabled)
    }

    @Test
    fun `read replaces a stored retired default Electrum server`() = test {
        val stored = SettingsData(electrumServer = "ssl://fulcrum.bitkit.blocktank.to:8900")

        val result = SettingsSerializer.readFrom(
            ByteArrayInputStream(json.encodeToString(stored).encodeToByteArray())
        )

        assertEquals(Env.electrumServerUrl, result.electrumServer)
    }

    @Test
    fun `a file and a backup with the restore fields of a released version are read`() = test {
        val stored = json.encodeToString(SettingsData(selectedCurrency = "EUR"))
            .replaceFirst("{", "{\"pendingRestoreActivitySeenSince\":1700000000,\"restoreSyncedBlockHeight\":900,")

        val file = SettingsSerializer.readFrom(ByteArrayInputStream(stored.encodeToByteArray()))
        val backup = json.decodeFromString<SettingsBackupV1>("{\"createdAt\":1,\"settings\":$stored}")

        assertEquals("EUR", file.selectedCurrency)
        assertEquals("EUR", backup.settings.selectedCurrency)
    }

    @Test
    fun `a file and a backup with the removed background setting keep the notification choice`() = test {
        for (isGranted in listOf(true, false)) {
            val stored = json.encodeToString(
                SettingsData(
                    notificationsGranted = isGranted,
                    notificationsIgnoredMillis = 7,
                    selectedCurrency = "EUR",
                ),
            ).replaceFirst("{", "{\"keepBitkitActiveInBackground\":true,")

            val file = SettingsSerializer.readFrom(ByteArrayInputStream(stored.encodeToByteArray()))
            val backup = json.decodeFromString<SettingsBackupV1>("{\"createdAt\":1,\"settings\":$stored}").settings

            for (settings in listOf(file, backup)) {
                assertEquals(isGranted, settings.notificationsGranted)
                assertEquals(7, settings.notificationsIgnoredMillis)
                assertEquals("EUR", settings.selectedCurrency)
            }
        }
    }
}
