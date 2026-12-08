package to.bitkit.wear.link

import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the pairing's safety rests on in the watch app's structure, pinned so a later change cannot loosen it
 * unnoticed: where the Wear Data Layer is named, and the resources Play services reads by name.
 */
class LinkSourcesTest {
    private companion object {
        const val DATA_LAYER_PACKAGE = "com.google.android.gms.wearable"
        const val CAPABILITY = "bitkit_watch_v1"
    }

    private val module: File by lazy {
        generateSequence(File("").absoluteFile) { it.parentFile }
            .map { if (it.name == "wear") it else File(it, "wear") }
            .first { File(it, "src/main/java").isDirectory }
    }

    private fun sources(sourceSet: String): List<File> =
        File(module, "src/$sourceSet").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun `only the transport and its listener service name the wear data layer`() {
        val naming = (sources("main") + sources("release"))
            .filter { DATA_LAYER_PACKAGE in it.readText() }
            .map { it.name }

        assertEquals(setOf("DataLayerTransport.kt", "LinkListenerService.kt"), naming.toSet())
    }

    @Test
    fun `the transport never stores a handshake or seed message as a data item`() {
        val transport = sources("main").single { it.name == "DataLayerTransport.kt" }.readText()
        val send = transport.substringAfter("override suspend fun send(")
            .substringBefore("override suspend fun putState(")

        assertTrue("messageClient.sendMessage" in send)
        assertTrue("dataClient" !in send)
    }

    @Test
    fun `no main or release source names the debug socket carrier or the test fixtures`() {
        val naming = (sources("main") + sources("release"))
            .filter { "wearlink.testing" in it.readText() }
            .map { it.name }

        assertEquals(emptyList(), naming)
    }

    @Test
    fun `the capability is declared and kept through the release build's resource shrinking`() {
        val wear = File(module, "src/main/res/values/wear.xml").readText()
        val keep = File(module, "src/main/res/raw/keep.xml").readText()

        assertTrue("android_wear_capabilities" in wear && CAPABILITY in wear)
        assertTrue("tools:keep=\"@array/android_wear_capabilities\"" in keep)
    }

    @Test
    fun `the phone finds the watch app by the capability the watch declares`() {
        val phone = File(module.parentFile, "app/src/main/java/to/bitkit/watch/WatchDataLayerTransport.kt").readText()
        val phoneWear = File(module.parentFile, "app/src/main/res/values/wear.xml").readText()
        val watch = sources("main").single { it.name == "DataLayerTransport.kt" }.readText()

        assertTrue("\"$CAPABILITY\"" in phone)
        assertTrue("bitkit_phone_v1" in phoneWear && "\"bitkit_phone_v1\"" in watch)
    }
}
