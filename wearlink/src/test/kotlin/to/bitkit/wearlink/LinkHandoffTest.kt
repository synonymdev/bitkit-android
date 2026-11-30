package to.bitkit.wearlink

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LinkHandoffTest {
    private companion object {
        val ID = "ab".repeat(16)
        val OTHER_ID = "cd".repeat(16)
        const val INVOICE = "lnbcrt10u1pexample"

        fun idOf(index: Int) = index.toString(16).padStart(LinkHandoff.ID_CHARS, '0')
    }

    private suspend fun TestScope.paired(harness: LinkHarness = LinkHarness(backgroundScope)): LinkHarness {
        val watchSession = harness.watchPairing()
        val phoneSession = harness.phonePairing()
        val watch = async { watchSession.run() }
        val phone = async { phoneSession.run() }
        phoneSession.state.first { it is PairingState.Code }
        watchSession.state.first { it is PairingState.Code }
        watchSession.confirmShown()
        phoneSession.confirmShown(isAuthenticated = true)
        harness.phoneLink.onPaired(phone.await())
        harness.watchLink.onPaired(watch.await())
        runCurrent()
        return harness
    }

    private fun TestScope.results(harness: LinkHarness): MutableList<PayResultDoc> {
        val results = mutableListOf<PayResultDoc>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            harness.phoneLink.payResults.collect { results += it }
        }
        return results
    }

    // region watch limits in the settings

    @Test
    fun `the watch limits reach the watch with the settings`() = runTest {
        val harness = paired()
        val settings = SettingsDoc(
            isQuickPayEnabled = true,
            quickPayAmount = 5,
            quickPayDailyLimitMultiplier = 5,
            isWatchQuickPayEnabled = true,
            watchQuickPayAmount = 1,
            watchQuickPayDailyLimitMultiplier = 3,
        )

        harness.phoneLink.publishSettings(settings)
        runCurrent()

        val applied = harness.appliedSettings.single()
        assertTrue(applied.isWatchQuickPayEnabled)
        assertEquals(1, applied.watchQuickPayAmount)
        assertEquals(3, applied.watchQuickPayDailyLimitMultiplier)
    }

    @Test
    fun `settings from a phone that predates the watch limits leave watch quickpay off`() {
        val older = """{"isQuickPayEnabled":true,"quickPayAmount":5,"quickPayDailyLimitMultiplier":5,"changedAtMs":1}"""

        val settings = linkJson.decodeFromString(SettingsDoc.serializer(), older)

        assertFalse(settings.isWatchQuickPayEnabled)
        assertEquals(0, settings.watchQuickPayAmount)
        assertEquals(0, settings.watchQuickPayDailyLimitMultiplier)
    }

    // endregion

    // region the request over the link

    @Test
    fun `a handed-off request reaches the watch and its answer the phone`() = runTest {
        val harness = paired()
        val results = results(harness)

        harness.phoneLink.requestPay(ID, INVOICE)
        runCurrent()

        assertEquals(listOf(PayRequestDoc(ID, INVOICE)), harness.payRequests)
        assertEquals(listOf(PayResultDoc(ID, PayResult.Received)), results)
    }

    @Test
    fun `the request and its answer are one-shot messages, encrypted, never stored by the carrier`() = runTest {
        val harness = paired()
        val before = harness.network.sent.size

        harness.phoneLink.requestPay(ID, INVOICE)
        runCurrent()

        val handoff = harness.network.sent.drop(before)
        assertEquals(2, handoff.size)
        assertTrue(handoff.none { it.isState })
        assertTrue(handoff.none { it.payload.decodeToString().contains(INVOICE) })
        assertTrue(handoff[0].path.endsWith(LinkPaths.PAY_REQUEST))
        assertTrue(handoff[1].path.endsWith(LinkPaths.PAY_RESULT))
    }

    @Test
    fun `a watch that is busy answers busy`() = runTest {
        val harness = paired()
        harness.payAnswer = { PayResult.Busy }
        val results = results(harness)

        harness.phoneLink.requestPay(ID, INVOICE)
        runCurrent()

        assertEquals(listOf(PayResultDoc(ID, PayResult.Busy)), results)
    }

    @Test
    fun `a request with a malformed id or input is refused without reaching the app`() = runTest {
        val harness = paired()
        val results = results(harness)

        harness.phoneLink.requestPay("not-an-id", INVOICE)
        harness.phoneLink.requestPay(ID, " ")
        runCurrent()

        assertTrue(harness.payRequests.isEmpty())
        assertEquals(listOf(PayResult.Refused, PayResult.Refused), results.map { it.result })
    }

    @Test
    fun `a replayed request is not taken again`() = runTest {
        val harness = paired()
        harness.phoneLink.requestPay(ID, INVOICE)
        runCurrent()
        val request = harness.network.sent.last { it.path.endsWith(LinkPaths.PAY_REQUEST) }

        harness.network.replay(request)
        runCurrent()

        assertEquals(1, harness.payRequests.size)
        assertTrue(harness.watchErrors.any { it is LinkError.Rejected })
    }

    @Test
    fun `an unreachable watch fails the request at once and nothing waits for later`() = runTest {
        val harness = paired()
        harness.network.isConnected = false

        assertFailsWith<LinkError.Unreachable> { harness.phoneLink.requestPay(ID, INVOICE) }
        harness.network.reconnect()
        runCurrent()

        assertTrue(harness.payRequests.isEmpty())
    }

    @Test
    fun `no request is sent without a pairing or while a removal waits`() = runTest {
        val harness = paired()
        harness.phoneLink.remove(isErase = false)

        assertFailsWith<LinkError.NotPaired> { harness.phoneLink.requestPay(ID, INVOICE) }
        assertFailsWith<LinkError.NotPaired> { LinkHarness(backgroundScope).phoneLink.requestPay(ID, INVOICE) }
    }

    @Test
    fun `the watch tells the phone later that it dropped a request it had taken`() = runTest {
        val harness = paired()
        val results = results(harness)
        harness.phoneLink.requestPay(ID, INVOICE)
        runCurrent()

        harness.watchLink.answerPay(ID, PayResult.Busy)
        runCurrent()

        assertEquals(listOf(PayResult.Received, PayResult.Busy), results.map { it.result })
    }

    @Test
    fun `the phone opens the request's link on the paired watch`() = runTest {
        val harness = paired()

        harness.phoneLink.openOnWatch(LinkPaths.payUri(ID))

        assertEquals("bitkitwear://pay?id=$ID", harness.network.opened.last())
    }

    @Test
    fun `a request prints no input`() {
        assertFalse(PayRequestDoc(ID, INVOICE).toString().contains(INVOICE))
    }

    // endregion

    // region the watch's inbox

    @Test
    fun `a request is taken once`() {
        val inbox = HandoffInbox { 0 }
        inbox.put(PayRequestDoc(ID, INVOICE))

        assertEquals(INVOICE, inbox.take(ID))
        assertNull(inbox.take(ID))
    }

    @Test
    fun `a request is not taken after its window`() {
        var now = 0L
        val inbox = HandoffInbox { now }
        inbox.put(PayRequestDoc(ID, INVOICE))

        now = HandoffInbox.WINDOW_MS + 1

        assertNull(inbox.take(ID))
    }

    @Test
    fun `a request is taken at the end of its window`() {
        var now = 0L
        val inbox = HandoffInbox { now }
        inbox.put(PayRequestDoc(ID, INVOICE))

        now = HandoffInbox.WINDOW_MS

        assertEquals(INVOICE, inbox.take(ID))
    }

    @Test
    fun `an id seen before is not kept again, also after it was taken`() {
        val inbox = HandoffInbox { 0 }
        assertTrue(inbox.put(PayRequestDoc(ID, INVOICE)))
        inbox.take(ID)

        assertFalse(inbox.put(PayRequestDoc(ID, "lnbcrt1other")))
        assertNull(inbox.take(ID))
    }

    @Test
    fun `only the last ids are kept, and an old one opens nothing`() {
        val inbox = HandoffInbox { 0 }
        inbox.put(PayRequestDoc(OTHER_ID, INVOICE))
        repeat(HandoffInbox.MAX_IDS) { inbox.put(PayRequestDoc(idOf(it), INVOICE)) }

        assertNull(inbox.take(OTHER_ID))
        assertEquals(INVOICE, inbox.take(idOf(1)))
    }

    @Test
    fun `an unknown id opens nothing`() {
        assertNull(HandoffInbox { 0 }.take(ID))
    }

    // endregion
}
