package to.bitkit.wearlink

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LinkEndpointsTest {
    private val quickPayOn = SettingsDoc("BITCOIN", "MODERN", "EUR", true, 5, 5, changedAtMs = 100)
    private val quickPayOff = quickPayOn.copy(isQuickPayEnabled = false, changedAtMs = 200)

    /** Runs a whole pairing and notes it on both sides, as the two apps do. */
    private suspend fun TestScope.paired(harness: LinkHarness = LinkHarness(backgroundScope)): LinkHarness {
        val watchSession = harness.watchPairing()
        val phoneSession = harness.phonePairing()
        val watch = async { watchSession.run() }
        val phone = async { phoneSession.run() }
        phoneSession.state.first { it is PairingState.Code }
        watchSession.state.first { it is PairingState.Code }
        watchSession.confirmShown()
        phoneSession.confirmShown(isAuthenticated = true)
        val phoneLink = phone.await()
        val watchLink = watch.await()
        harness.phoneLink.onPaired(phoneLink)
        harness.watchLink.onPaired(watchLink)
        runCurrent()
        return harness
    }

    private fun LinkHarness.statePackets(name: String) = network.sent.filter { it.path.endsWith(name) }

    @Test
    fun `pairing leaves a record on both sides and tells each the other stands`() = runTest {
        val harness = paired()

        val phone = assertNotNull(harness.phoneStore.load())
        val watch = assertNotNull(harness.watchStore.load())
        assertEquals(phone.pairingId, watch.pairingId)
        assertEquals("Pixel Watch", phone.peerName)
        assertEquals("Pixel 9", watch.peerName)
        assertEquals(KeyLevel.TrustedEnvironment, phone.keyLevel)
        assertFalse(phone.isSeedTransferred)
        assertTrue(phone.isPeerLockSet)
    }

    @Test
    fun `a seed transfer is noted in the record`() = runTest {
        val harness = paired(LinkHarness(backgroundScope).apply { watchSeed = null })

        assertTrue(assertNotNull(harness.phoneStore.load()).isSeedTransferred)
    }

    @Test
    fun `the phone's settings reach the watch and are acknowledged`() = runTest {
        val harness = paired()

        harness.phoneLink.publishSettings(quickPayOn)
        assertFalse(assertNotNull(harness.phoneStore.load()).isSettingsUpToDate)
        runCurrent()

        assertEquals(listOf(quickPayOn), harness.appliedSettings)
        assertTrue(assertNotNull(harness.phoneStore.load()).isSettingsUpToDate)
        assertEquals(100, assertNotNull(harness.watchStore.load()).settingsChangedAtMs)
    }

    @Test
    fun `settings published before the watch noted the pairing are asked for again, once`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val watchSession = harness.watchPairing()
        val phoneSession = harness.phonePairing()
        val watch = async { watchSession.run() }
        val phone = async { phoneSession.run() }
        phoneSession.state.first { it is PairingState.Code }
        watchSession.state.first { it is PairingState.Code }
        watchSession.confirmShown()
        phoneSession.confirmShown()
        val watchLink = watch.await()
        harness.phoneLink.onPaired(phone.await())
        harness.phoneLink.publishSettings(quickPayOn)
        runCurrent()
        assertTrue(harness.appliedSettings.isEmpty())

        harness.watchLink.onPaired(watchLink)
        runCurrent()
        assertEquals(1, harness.missedSettings)

        harness.phoneLink.publishSettings(quickPayOn)
        runCurrent()

        assertEquals(1, harness.appliedSettings.size)
        assertEquals(1, harness.missedSettings)
        assertTrue(assertNotNull(harness.phoneStore.load()).isSettingsUpToDate)
    }

    @Test
    fun `settings are encrypted on the carrier`() = runTest {
        val harness = paired()

        harness.phoneLink.publishSettings(quickPayOn)
        runCurrent()

        val needle = "isQuickPayEnabled".encodeToByteArray().toHex()
        assertTrue(harness.statePackets(LinkPaths.SETTINGS).none { needle in it.payload.toHex() })
    }

    @Test
    fun `settings changed while apart arrive on reconnect, the latest only once`() = runTest {
        val harness = paired()
        harness.network.isConnected = false

        harness.phoneLink.publishSettings(quickPayOn)
        harness.phoneLink.publishSettings(quickPayOff)
        runCurrent()
        assertTrue(harness.appliedSettings.isEmpty())
        assertFalse(assertNotNull(harness.phoneStore.load()).isSettingsUpToDate)

        harness.network.reconnect()
        runCurrent()

        assertEquals(listOf(quickPayOff), harness.appliedSettings)
        assertTrue(assertNotNull(harness.phoneStore.load()).isSettingsUpToDate)
    }

    @Test
    fun `a replayed older QuickPay on never replaces a newer off`() = runTest {
        val harness = paired()
        harness.phoneLink.publishSettings(quickPayOn)
        runCurrent()
        harness.phoneLink.publishSettings(quickPayOff)
        runCurrent()
        val old = harness.statePackets(LinkPaths.SETTINGS).first()

        harness.network.replay(old)
        runCurrent()

        assertEquals(listOf(quickPayOn, quickPayOff), harness.appliedSettings)
        assertIs<LinkError.Rejected>(harness.watchErrors.last())
    }

    @Test
    fun `settings delivered both ways are applied once`() = runTest {
        val harness = paired()

        harness.phoneLink.publishSettings(quickPayOn)
        runCurrent()

        assertEquals(2, harness.statePackets(LinkPaths.SETTINGS).size)
        assertEquals(1, harness.appliedSettings.size)
    }

    @Test
    fun `settings that failed to apply are taken again when delivered again`() = runTest {
        val harness = paired()
        harness.phoneLink.publishSettings(quickPayOn)
        runCurrent()
        // Roll the watch back to before the document was committed, as after a crash while applying it.
        harness.watchStore.update { it?.copy(received = emptyMap()) }

        harness.network.replay(harness.statePackets(LinkPaths.SETTINGS).first())
        runCurrent()

        assertEquals(2, harness.appliedSettings.size)
    }

    @Test
    fun `each settings push carries a later time than the last, whatever the clock did`() = runTest {
        val harness = paired()

        harness.phoneLink.publishSettings(quickPayOn.copy(changedAtMs = 500))
        harness.phoneLink.publishSettings(quickPayOff.copy(changedAtMs = 400))
        runCurrent()

        assertEquals(listOf(500L, 501L), harness.appliedSettings.map { it.changedAtMs })
    }

    @Test
    fun `erase from the phone is acknowledged before the wallet goes, then the keys`() = runTest {
        val harness = paired()

        harness.phoneLink.remove()
        runCurrent()

        assertEquals(1, harness.erases)
        val acknowledged = harness.sentAtErase.any {
            it.from === harness.network.watch && it.path.endsWith(LinkPaths.STATUS) && it.isState
        }
        assertTrue(acknowledged)
        assertTrue(harness.watchKeys.keys.isEmpty())
        assertNull(harness.watchStore.load())
        assertNull(harness.phoneStore.load())
        assertTrue(harness.phoneKeys.keys.isEmpty())
    }

    @Test
    fun `an erase that cannot be stored for the watch fails and leaves the watch paired and unmarked`() = runTest {
        val harness = paired()
        harness.network.isStateWriteFailing = true

        assertFailsWith<LinkError.Unreachable> { harness.phoneLink.remove() }
        runCurrent()

        assertNull(assertNotNull(harness.phoneStore.load()).removal)
        assertNotNull(harness.watchStore.load())
        assertEquals(0, harness.erases)
    }

    @Test
    fun `an erase whose caller is cancelled during the write stays marked and still reaches the watch`() = runTest {
        val harness = paired()
        val gate = CompletableDeferred<Unit>()
        harness.network.stateWriteGate = gate

        val removal = launch { harness.phoneLink.remove() }
        runCurrent()
        removal.cancel()
        runCurrent()
        assertEquals(Removal.Erase, assertNotNull(harness.phoneStore.load()).removal)

        gate.complete(Unit)
        removal.join()
        runCurrent()

        assertEquals(1, harness.erases)
        assertNull(harness.phoneStore.load())
    }

    @Test
    fun `an erase whose caller is cancelled and whose write then fails is unmarked`() = runTest {
        val harness = paired()
        val gate = CompletableDeferred<Unit>()
        harness.network.stateWriteGate = gate

        val removal = launch { runCatching { harness.phoneLink.remove() } }
        runCurrent()
        removal.cancel()
        runCurrent()
        harness.network.isStateWriteFailing = true
        gate.complete(Unit)
        removal.join()
        runCurrent()

        assertNull(assertNotNull(harness.phoneStore.load()).removal)
        assertNotNull(harness.watchStore.load())
        assertEquals(0, harness.erases)
    }

    @Test
    fun `an erase reaches a watch that was away, after the phone stopped waiting`() = runTest {
        val harness = paired()
        harness.network.isConnected = false

        harness.phoneLink.remove()
        runCurrent()
        assertEquals(Removal.Erase, assertNotNull(harness.phoneStore.load()).removal)
        harness.phoneLink.forget()
        assertNull(harness.phoneStore.load())
        assertEquals(0, harness.erases)

        harness.network.reconnect()
        runCurrent()

        assertEquals(1, harness.erases)
        assertNull(harness.watchStore.load())
    }

    @Test
    fun `an erase that failed is run again when the command is delivered again`() = runTest {
        val harness = paired()
        harness.eraseFailure = IllegalStateException("disk")
        harness.phoneLink.remove()
        runCurrent()
        assertEquals(0, harness.erases)
        assertNotNull(harness.watchStore.load())

        harness.eraseFailure = null
        harness.network.replay(harness.statePackets(LinkPaths.CONTROL).last())
        runCurrent()

        assertEquals(1, harness.erases)
        assertNull(harness.watchStore.load())
    }

    @Test
    fun `an erase is noted on the watch before it is acknowledged, and acknowledged before it runs`() = runTest {
        val harness = paired()
        val statuses = harness.statePackets(LinkPaths.STATUS).size

        harness.phoneLink.remove()
        runCurrent()

        assertEquals(1, harness.eraseNotes)
        assertEquals(statuses, harness.sentAtNote.count { it.path.endsWith(LinkPaths.STATUS) })
        assertTrue(harness.sentAtErase.count { it.path.endsWith(LinkPaths.STATUS) } > statuses)
        assertEquals(1, harness.erases)
        assertNull(harness.phoneStore.load())
    }

    @Test
    fun `an erase whose note was cut short is not acknowledged, and the carrier delivers it again`() = runTest {
        // The watch dies, or its disk fails, before the wipe is noted: nothing says it will ever run.
        val harness = paired()
        val statuses = harness.statePackets(LinkPaths.STATUS).size
        harness.noteFailure = IllegalStateException("crash")
        harness.phoneLink.remove()
        runCurrent()

        assertEquals(0, harness.erases)
        assertEquals(statuses, harness.statePackets(LinkPaths.STATUS).size)
        assertEquals(Removal.Erase, assertNotNull(harness.phoneStore.load()).removal)
        assertNotNull(harness.watchStore.load())

        // The watch app is back. The phone never withdrew the command, so the carrier still holds it.
        harness.noteFailure = null
        harness.network.reconnect()
        runCurrent()

        assertEquals(1, harness.eraseNotes)
        assertEquals(1, harness.erases)
        assertNull(harness.watchStore.load())
        assertNull(harness.phoneStore.load())
    }

    @Test
    fun `an erase that the watch finished after a crash leaves the phone waiting, never told it is done`() = runTest {
        // The watch dies right after the note. Its next launch finishes the wipe, which takes the pairing with it.
        val harness = paired()
        val statuses = harness.statePackets(LinkPaths.STATUS).size
        harness.crashAfterNote = IllegalStateException("crash")
        harness.phoneLink.remove()
        runCurrent()
        assertTrue(harness.eraseNotes > 0)
        assertEquals(statuses, harness.statePackets(LinkPaths.STATUS).size)
        harness.crashAfterNote = null
        harness.watchStore.update { null }
        harness.watchKeys.clear()

        harness.network.reconnect()
        runCurrent()

        assertEquals(0, harness.erases)
        assertIs<LinkError.NotPaired>(harness.watchErrors.last())
        assertEquals(Removal.Erase, assertNotNull(harness.phoneStore.load()).removal)
    }

    @Test
    fun `an erase command of an earlier pairing does nothing`() = runTest {
        val harness = paired()
        harness.phoneLink.remove()
        runCurrent()
        val oldErase = harness.statePackets(LinkPaths.CONTROL).last()
        assertEquals(1, harness.erases)

        paired(harness)
        harness.network.replay(oldErase)
        runCurrent()

        assertEquals(1, harness.erases)
        assertNotNull(harness.watchStore.load())
        assertIs<LinkError.Rejected>(harness.watchErrors.last())
    }

    @Test
    fun `a forged erase command does nothing`() = runTest {
        val harness = paired()
        val record = assertNotNull(harness.watchStore.load())
        val path = LinkPaths.state(record.pairingId, LinkPaths.CONTROL)

        harness.watchLink.runCatching { onPacket(LinkPacket("phone-node", path, ByteArray(80) { 1 })) }
        val genuine = harness.statePackets(LinkPaths.CONTROL).first().payload
        val altered = genuine.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
        val result = runCatching { harness.watchLink.onPacket(LinkPacket("phone-node", path, altered)) }

        assertIs<LinkError.Rejected>(result.exceptionOrNull())
        assertEquals(0, harness.erases)
        assertNotNull(harness.watchStore.load())
    }

    @Test
    fun `the watch's own status cannot be turned into a command for it`() = runTest {
        val harness = paired()
        val record = assertNotNull(harness.watchStore.load())
        val status = harness.statePackets(LinkPaths.STATUS).first().payload

        val path = LinkPaths.state(record.pairingId, LinkPaths.CONTROL)
        val result = runCatching { harness.watchLink.onPacket(LinkPacket("phone-node", path, status)) }

        assertIs<LinkError.Rejected>(result.exceptionOrNull())
    }

    @Test
    fun `unpair from the watch ends the pairing on both sides`() = runTest {
        val harness = paired()

        harness.watchLink.unpair()
        runCurrent()

        assertNull(harness.watchStore.load())
        assertNull(harness.phoneStore.load())
        assertTrue(harness.phoneKeys.keys.isEmpty())
        assertEquals(1, harness.unpairs)
    }

    @Test
    fun `a phone whose wallet is wiped unpairs the watch and does not erase it`() = runTest {
        val harness = paired()

        harness.phoneLink.forget()
        runCurrent()

        assertNull(harness.phoneStore.load())
        assertNull(harness.watchStore.load())
        assertEquals(0, harness.erases)
        assertEquals(1, harness.unpairs)
    }

    @Test
    fun `nothing is published once a removal waits`() = runTest {
        val harness = paired()
        harness.network.isConnected = false
        harness.phoneLink.remove()
        val sent = harness.network.sent.size

        harness.phoneLink.publishSettings(quickPayOn)

        assertEquals(sent, harness.network.sent.size)
    }

    @Test
    fun `pairing again replaces the earlier pairing and its keys`() = runTest {
        val harness = paired()
        val first = assertNotNull(harness.phoneStore.load()).pairingId

        paired(harness)

        val second = assertNotNull(harness.phoneStore.load()).pairingId
        assertTrue(first != second)
        assertTrue(harness.phoneKeys.keys.keys.all { second in it })
        assertTrue(harness.watchKeys.keys.keys.all { second in it })
        assertEquals(0, assertNotNull(harness.phoneStore.load()).settingsSent)
    }

    @Test
    fun `a document for no pairing is refused`() = runTest {
        val harness = LinkHarness(backgroundScope)

        val path = LinkPaths.state("00", LinkPaths.CONTROL)
        val result = runCatching { harness.watchLink.onPacket(LinkPacket("phone-node", path, ByteArray(40))) }

        assertIs<LinkError.NotPaired>(result.exceptionOrNull())
    }
}
