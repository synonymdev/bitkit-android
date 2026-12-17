package to.bitkit.watch

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the watch link's safety rests on in the phone app's structure, pinned so a later change cannot loosen it
 * unnoticed: where the Wear Data Layer is named, how the seed may travel, and that nothing logs it.
 */
class WatchLinkSourcesTest {
    private companion object {
        const val DATA_LAYER_PACKAGE = "com.google.android.gms.wearable"
    }

    private val root: File by lazy {
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "wearlink/src/main").isDirectory }
    }

    private fun sources(path: String): List<File> =
        File(root, path).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun `only the transport and its listener service name the wear data layer`() {
        val naming = (sources("app/src/main") + sources("app/src/release"))
            .filter { DATA_LAYER_PACKAGE in it.readText() }
            .map { it.name }

        assertEquals(setOf("WatchDataLayerTransport.kt", "WatchLinkListenerService.kt"), naming.toSet())
    }

    @Test
    fun `one-shot messages, which carry the handshake and the seed, never go through the data client`() {
        val transport = sources("app/src/main").single { it.name == "WatchDataLayerTransport.kt" }.readText()
        val send = transport.substringAfter("override suspend fun send(")
            .substringBefore("override suspend fun putState(")

        assertTrue("messageClient.sendMessage" in send)
        assertTrue("dataClient" !in send)
    }

    @Test
    fun `the protocol sends the seed only as a one-shot message`() {
        val protocol = sources("wearlink/src/main")
        val sendingSeed = protocol.filter { "LinkPaths.SEED" in it.readText() }.map { it.name }.toSet()
        val phone = protocol.single { it.name == "PhonePairing.kt" }.readText()

        assertEquals(setOf("PhonePairing.kt", "WatchPairing.kt"), sendingSeed)
        assertTrue("send(LinkPaths.SEED, sealed)" in phone)
        // The pairing sessions have no way to store a document: only the endpoints after pairing do.
        val storing = protocol.filter { "putState(" in it.readText() }.map { it.name }.toSet()
        assertEquals(setOf("LinkEndpoints.kt", "LinkTransport.kt"), storing)
    }

    @Test
    fun `the protocol module logs nothing and prints no secret`() {
        val protocol = sources("wearlink/src/main")

        val logging = Regex("\\b(println|Logger\\.|System\\.out)")
        assertEquals(emptyList(), protocol.filter { logging.containsMatchIn(it.readText()) })
        val handshake = protocol.single { it.name == "Handshake.kt" }.readText()
        assertTrue("override fun toString(): String = \"SeedPayload(***)\"" in handshake)
    }

    @Test
    fun `no main or release source names the debug socket carrier or the test fixtures`() {
        val naming = (sources("app/src/main") + sources("app/src/release") + sources("wearlink/src/main"))
            .filter { "wearlink.testing" in it.readText() }
            .map { it.name }

        assertEquals(emptyList(), naming)
    }

    @Test
    fun `the capability the watch finds the phone by is kept through the release build's resource shrinking`() {
        val wear = File(root, "app/src/main/res/values/wear.xml").readText()
        val keep = File(root, "app/src/main/res/raw/keep.xml").readText()

        assertTrue("android_wear_capabilities" in wear)
        assertTrue("@array/android_wear_capabilities" in keep)
    }

    @Test
    fun `the link's log lines never include the recovery phrase, a key or a code`() {
        val logging = listOf(
            "app/src/main/java/to/bitkit/repositories/WatchLinkRepo.kt",
            "wear/src/main/java/to/bitkit/wear/repositories/PhoneLinkRepo.kt",
            "wear/src/main/java/to/bitkit/wear/link/KeystoreAgreementKey.kt",
        ).map { File(root, it).readText() }
        val call = Regex("Logger\\.\\w+\\(\\s*\"([^\"]*)\"")
        val logged = logging.flatMap { source -> call.findAll(source).map { it.groupValues[1] } }

        assertTrue(logged.isNotEmpty())
        val secrets = Regex("mnemonic|passphrase|seed\\.|secret|\\.code|payload", RegexOption.IGNORE_CASE)
        assertEquals(emptyList(), logged.filter { secrets.containsMatchIn(it) })
    }
}
