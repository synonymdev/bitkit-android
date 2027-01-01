package to.bitkit.repositories

import android.content.Context
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.env.Env
import to.bitkit.ext.fromBase64
import to.bitkit.models.FirstSparkReading
import to.bitkit.models.NodeChannels
import to.bitkit.models.NodeRecord
import to.bitkit.models.SavedSpending
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.onchain.OnchainReadinessState
import to.bitkit.utils.LogSource
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class LogsRepoTest {
    private companion object {
        const val SUPPORT_SNAPSHOT = """{"generatedAt":"test"}"""
    }

    private val onchainReadiness = mock<OnchainReadiness> {
        on { state } doReturn MutableStateFlow(OnchainReadinessState(lastSyncAt = Instant.fromEpochSeconds(1)))
    }

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `toLogFile parses display name source and part suffix`() {
        val file = tempFolder.newFile("bitkit_2026-05-22_12-15-00.part_002.log")

        val logFile = file.toLogFile()

        assertEquals("Bitkit Log: 2026-05-22 12-15-00 part 002", logFile.displayName)
        assertEquals(LogSource.Bitkit, logFile.source)
        assertEquals(file, logFile.file)
    }

    @Test
    fun `toLogFile falls back to unknown for unmatched file name`() {
        val file = tempFolder.newFile("notes.txt")

        val logFile = file.toLogFile()

        assertEquals("Unknown Log: notes.txt", logFile.displayName)
        assertEquals(LogSource.Unknown, logFile.source)
    }

    @Test
    fun `archive name exposes upload base name and local file name`() {
        val archiveName = createLogsArchiveName(
            prefix = "bitkit_logs",
            timestamp = "1779326719473",
        )

        assertEquals("bitkit_logs_1779326719473", archiveName.baseName)
        assertEquals("bitkit_logs_1779326719473.zip", archiveName.fileName)
    }

    @Test
    fun `archive name collapses repeated zip suffixes`() {
        val archiveName = LogsArchiveName("bitkit_logs_1779326719473.zip.zip".withoutZipExtension())

        assertEquals("bitkit_logs_1779326719473", archiveName.baseName)
        assertEquals("bitkit_logs_1779326719473.zip", archiveName.fileName)
    }

    @Test
    fun `archive name collapses mixed case zip suffixes`() {
        val archiveName = LogsArchiveName("bitkit_support_logs_2026-05-22_12-15-00.ZIP.zip".withoutZipExtension())

        assertEquals("bitkit_support_logs_2026-05-22_12-15-00", archiveName.baseName)
        assertEquals("bitkit_support_logs_2026-05-22_12-15-00.zip", archiveName.fileName)
    }

    @Test
    fun `createZipBase64 drops oldest logs first to fit limit`() {
        val newestFile = createLogFile("bitkit_2026-05-22_12-15-00.log", seed = 1)
        val middleFile = createLogFile("bitkit_2026-05-22_12-14-00.log", seed = 2)
        val oldestFile = createLogFile("bitkit_2026-05-22_12-13-00.log", seed = 3)
        val newestLog = newestFile.bitkitLogFile()
        val middleLog = middleFile.bitkitLogFile()
        val oldestLog = oldestFile.bitkitLogFile()
        val maxEncodedBytes = createZipBase64(listOf(newestLog), null) { SUPPORT_SNAPSHOT }.length

        val encoded = createZipBase64(
            logFiles = listOf(newestLog, middleLog, oldestLog),
            maxEncodedBytes = maxEncodedBytes,
            supportSnapshot = { SUPPORT_SNAPSHOT },
        )

        assertEquals(
            listOf(
                "support_snapshot.json",
                "bitkit/bitkit_2026-05-22_12-15-00.log",
            ),
            encoded.zipEntryNames(),
        )
    }

    @Test
    fun `createZipBase64 keeps snapshot when logs are empty and over limit`() {
        val encoded = createZipBase64(
            logFiles = emptyList(),
            maxEncodedBytes = 1,
            supportSnapshot = { SUPPORT_SNAPSHOT },
        )

        assertEquals(listOf("support_snapshot.json"), encoded.zipEntryNames())
    }

    @Test
    fun `the logs are zipped when the balance and the record cannot be read`() = runTest {
        val lightningRepo = mock<LightningRepo>()
        whenever { lightningRepo.getSupportBalance() }.doSuspendableAnswer { error("released") }
        val cacheStore = mock<CacheStore> { on { data } doReturn flow { error("store busy") } }
        val sut = newRepo(testScheduler, lightningRepo, cacheStore)

        val encoded = sut.zipLogs().getOrThrow()

        assertEquals(listOf("support_snapshot.json"), encoded.zipEntryNames())
    }

    @Test
    fun `the snapshot has what an earlier version's node may have left, as an estimate`() = runTest {
        val lightningRepo = mock<LightningRepo>()
        val record = NodeRecord(
            spending = SavedSpending(9_000uL, foundAt = 100L, 2_000uL, 200L, FirstSparkReading.BALANCE),
            channels = NodeChannels(entries = 3, open = 2, notBlocktank = 1, unknownOrigin = 0),
            paidOrdersWithoutChannel = listOf("order"),
        )
        val cacheStore = mock<CacheStore> { on { data } doReturn flowOf(AppCacheData(nodeRecord = record)) }

        val snapshot = newRepo(testScheduler, lightningRepo, cacheStore).zipLogs().getOrThrow().zipEntry()

        assertFalse("nodeId" in snapshot)
        assertTrue("\"lastSavingsSyncAt\"" in snapshot)
        val node = Json.parseToJsonElement(snapshot).jsonObject.getValue("earlierNode").jsonObject
        assertEquals("9000", node.getValue("savedSpendingSats").jsonPrimitive.content)
        assertEquals("100", node.getValue("savedSpendingFoundAt").jsonPrimitive.content)
        assertEquals("2000", node.getValue("firstSparkSats").jsonPrimitive.content)
        assertEquals("200", node.getValue("firstSparkReadAt").jsonPrimitive.content)
        assertEquals("BALANCE", node.getValue("firstSparkReading").jsonPrimitive.content)
        assertEquals("7000", node.getValue("estimatedNodeSats").jsonPrimitive.content)
        assertEquals("true", node.getValue("isEstimateAbove1000Sats").jsonPrimitive.content)
        assertEquals("1", node.getValue("channels").jsonObject.getValue("notBlocktank").jsonPrimitive.content)
        val orders = node.getValue("paidOrdersWithoutChannelByLastStoredState").jsonArray
        assertEquals(listOf("order"), orders.map { it.jsonPrimitive.content })
    }

    private fun newRepo(scheduler: TestCoroutineScheduler, lightningRepo: LightningRepo, cache: CacheStore): LogsRepo {
        Env.initAppStoragePath(tempFolder.root.path)
        val powerManager = mock<PowerManager>()
        val context = mock<Context> { on { getSystemService(Context.POWER_SERVICE) } doReturn powerManager }
        val dispatcher = StandardTestDispatcher(scheduler)
        return LogsRepo(context, dispatcher, dispatcher, mock(), lightningRepo, onchainReadiness, cache)
    }

    /** The text of the first entry. */
    private fun String.zipEntry(): String = ZipInputStream(ByteArrayInputStream(fromBase64())).use {
        it.nextEntry
        it.readBytes().decodeToString()
    }

    private fun createLogFile(name: String, seed: Int): File {
        return tempFolder.newFile(name).apply {
            writeBytes(Random(seed).nextBytes(16 * 1024))
        }
    }

    private fun File.bitkitLogFile() = LogFile(
        displayName = name,
        file = this,
        source = LogSource.Bitkit,
    )

    private fun String.zipEntryNames(): List<String> {
        val names = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(fromBase64())).use { zipIn ->
            var entry = zipIn.nextEntry
            while (entry != null) {
                names += entry.name
                zipIn.closeEntry()
                entry = zipIn.nextEntry
            }
        }
        return names
    }
}
