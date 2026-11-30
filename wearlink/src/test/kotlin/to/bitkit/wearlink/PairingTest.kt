package to.bitkit.wearlink

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import to.bitkit.wearlink.testing.FakeLinkNetwork
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PairingTest {
    private class Run(
        val harness: LinkHarness,
        val phoneSession: PhonePairing,
        val watchSession: WatchPairing,
        val phone: Deferred<Result<PairedLink>>,
        val watch: Deferred<Result<PairedLink>>,
    ) {
        suspend fun phoneCode() = phoneSession.state.first { it is PairingState.Code } as PairingState.Code

        suspend fun watchCode() = watchSession.state.first { it is PairingState.Code } as PairingState.Code

        suspend fun phoneError() = phone.await().exceptionOrNull()

        suspend fun watchError() = watch.await().exceptionOrNull()
    }

    private suspend fun TestScope.start(harness: LinkHarness = LinkHarness(backgroundScope)): Run {
        val watchSession = harness.watchPairing()
        val phoneSession = harness.phonePairing()
        val watch = async { runCatching { watchSession.run() } }
        val phone = async { runCatching { phoneSession.run() } }
        return Run(harness, phoneSession, watchSession, phone, watch)
    }

    private suspend fun Run.confirmBoth(isAuthenticated: Boolean = true) {
        phoneCode()
        watchCode()
        watchSession.confirmShown()
        phoneSession.confirmShown(isAuthenticated)
    }

    private fun LinkHarness.seedPackets() = network.sent.filter { it.path == LinkPaths.SEED }

    // region proof: the watch already holds the wallet

    @Test
    fun `two holders of one wallet pair without the seed being sent`() = runTest {
        val run = start()
        val harness = run.harness

        val phoneCode = run.phoneCode()
        val watchCode = run.watchCode()
        run.confirmBoth()
        val phone = run.phone.await().getOrThrow()
        val watch = run.watch.await().getOrThrow()

        assertEquals(phoneCode.code, watchCode.code)
        assertEquals(Handshake.CODE_DIGITS, phoneCode.code.length)
        assertEquals(PairingMode.Proof, phoneCode.mode)
        assertEquals("Pixel Watch", phoneCode.peerName)
        assertEquals("Pixel 9", watchCode.peerName)
        assertEquals(phone.pairingId, watch.pairingId)
        assertEquals(PairingMode.Proof, watch.mode)
        assertTrue(harness.seedPackets().isEmpty())
        assertEquals(0, harness.seedReads)
        assertTrue(harness.storedSeeds.isEmpty())
        assertEquals(listOf(LinkPaths.PAIR_URI), harness.network.opened)
    }

    @Test
    fun `both devices import the same two link keys and nothing else keeps them`() = runTest {
        val run = start()
        run.confirmBoth()
        val link = run.phone.await().getOrThrow()
        run.watch.await().getOrThrow()

        val aliases = LinkRole.entries.map { LinkKeyStore.alias(link.pairingId, it) }.toSet()
        assertEquals(aliases, run.harness.phoneKeys.keys.keys)
        assertEquals(aliases, run.harness.watchKeys.keys.keys)
        for (alias in aliases) assertContentEquals(run.harness.phoneKeys.keys[alias], run.harness.watchKeys.keys[alias])
        assertNotEquals(
            run.harness.phoneKeys.keys.getValue(aliases.first()).toHex(),
            run.harness.phoneKeys.keys.getValue(aliases.last()).toHex(),
        )
        assertEquals(1, run.harness.agreementKey.deletes)
        assertNull(run.harness.agreementKey.keyPair)
    }

    @Test
    fun `a watch with another wallet does not pair`() = runTest {
        val harness = LinkHarness(backgroundScope).apply { watchSeed = LinkHarness.OTHER_SEED }
        val run = start(harness)

        assertIs<LinkError.DifferentWallet>(run.watchError())
        val phoneError = assertIs<LinkError.PeerAborted>(run.phoneError())
        assertEquals(AbortReason.DifferentWallet, phoneError.reason)
        assertTrue(harness.phoneKeys.keys.isEmpty())
        assertTrue(harness.watchKeys.keys.isEmpty())
        assertTrue(harness.seedPackets().isEmpty())
    }

    @Test
    fun `a watch that claims the wallet and cannot prove it does not pair`() = runTest {
        val harness = LinkHarness(backgroundScope)
        // The watch's own confirm is replaced by one whose wallet proof is made up.
        harness.network.intercept = { packet ->
            if (packet.from === harness.network.watch && packet.path == LinkPaths.CONFIRM) {
                packet.payload.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
            } else {
                packet.payload
            }
        }
        val run = start(harness)

        assertIs<LinkError.DifferentWallet>(run.phoneError())
        assertTrue(harness.phoneKeys.keys.isEmpty())
    }

    @Test
    fun `the pairing waits for both confirmations`() = runTest {
        val run = start()
        run.phoneCode()
        run.watchCode()

        run.phoneSession.confirmShown(isAuthenticated = true)
        runCurrent()
        assertFalse(run.phone.isCompleted)
        assertFalse(run.watch.isCompleted)
        assertTrue((run.phoneSession.state.value as PairingState.Code).isConfirmed)

        run.watchSession.confirmShown()
        assertTrue(run.phone.await().isSuccess)
        assertTrue(run.watch.await().isSuccess)
    }

    @Test
    fun `a cancel on the watch ends both sides`() = runTest {
        val run = start()
        run.watchCode()
        run.phoneCode()

        run.watchSession.cancel()

        assertIs<LinkError.Cancelled>(run.watchError())
        assertEquals(AbortReason.Cancelled, assertIs<LinkError.PeerAborted>(run.phoneError()).reason)
        assertTrue(run.harness.phoneKeys.keys.isEmpty())
    }

    @Test
    fun `a cancel on the phone ends both sides`() = runTest {
        val run = start()
        run.watchCode()
        run.phoneCode()

        run.phoneSession.cancel()

        assertIs<LinkError.Cancelled>(run.phoneError())
        assertEquals(AbortReason.Cancelled, assertIs<LinkError.PeerAborted>(run.watchError()).reason)
    }

    @Test
    fun `a pairing cancelled before it started opens nothing on the watch and sends nothing`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val session = harness.phonePairing()

        session.cancel()
        val error = runCatching { session.run() }.exceptionOrNull()

        assertIs<LinkError.Cancelled>(error)
        assertTrue(harness.network.opened.isEmpty())
        assertTrue(harness.network.sent.isEmpty())
    }

    @Test
    fun `a cancel on the phone while it waits for the watch ends the pairing`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val session = harness.phonePairing()
        val phone = async { runCatching { session.run() } }
        runCurrent()

        session.cancel()

        assertIs<LinkError.Cancelled>(phone.await().exceptionOrNull())
        assertEquals(LinkPaths.ABORT, harness.sentPaths().last())
    }

    @Test
    fun `an unconfirmed pairing times out on both sides`() = runTest {
        val run = start()
        run.phoneCode()

        assertIs<LinkError.Timeout>(run.phoneError())
        assertIs<LinkError>(run.watchError())
        assertTrue(run.harness.phoneKeys.keys.isEmpty())
        assertTrue(run.harness.watchKeys.keys.isEmpty())
    }

    @Test
    fun `a watch that is not on its pair screen is never reached`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val session = harness.phonePairing()

        val error = runCatching { session.run() }.exceptionOrNull()

        assertIs<LinkError.Timeout>(error)
        assertTrue(harness.sentPaths().all { it == LinkPaths.HELLO || it == LinkPaths.ABORT })
    }

    @Test
    fun `an unreachable watch fails the pairing early`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val session = harness.phonePairing()
        harness.network.isConnected = false

        assertIs<LinkError.Unreachable>(runCatching { session.run() }.exceptionOrNull())
    }

    @Test
    fun `a repeated hello gets the same reply`() = runTest {
        val harness = LinkHarness(backgroundScope)
        var droppedReplies = 0
        harness.network.intercept = { packet ->
            if (packet.path == LinkPaths.REPLY && droppedReplies++ == 0) null else packet.payload
        }
        val run = start(harness)
        run.confirmBoth()

        assertTrue(run.phone.await().isSuccess)
        val replies = harness.network.sent.filter { it.path == LinkPaths.REPLY }
        assertEquals(2, replies.size)
        assertContentEquals(replies[0].payload, replies[1].payload)
    }

    @Test
    fun `a phone that speaks only a newer version is told to update`() = runTest {
        val harness = LinkHarness(backgroundScope)
        harness.network.intercept = { packet ->
            if (packet.path == LinkPaths.HELLO) {
                val hello = Hello.decode(packet.payload)
                Hello(2, 3, hello.appId, hello.phoneId, hello.nonce, hello.commitment, hello.name).encode()
            } else {
                packet.payload
            }
        }
        val run = start(harness)

        assertIs<LinkError.UpdateRequired>(run.watchError())
        assertEquals(AbortReason.UpdateRequired, assertIs<LinkError.PeerAborted>(run.phoneError()).reason)
    }

    // endregion

    // region tampering

    private fun alterLastByte(harness: LinkHarness, path: String, from: FakeLinkNetwork.Endpoint? = null) {
        harness.network.intercept = { packet ->
            if (packet.path == path && (from == null || packet.from === from)) {
                packet.payload.copyOf().also { it[it.lastIndex] = (it.last() + 1).toByte() }
            } else {
                packet.payload
            }
        }
    }

    private suspend fun TestScope.assertNoPairing(harness: LinkHarness) {
        val run = start(harness)
        // The sides that get as far as the code confirm it, so only the tampering can stop them.
        backgroundScope.launch { run.confirmBoth() }
        assertIs<LinkError>(run.phoneError())
        assertIs<LinkError>(run.watchError())
        assertTrue(harness.phoneKeys.keys.isEmpty())
        assertTrue(harness.watchKeys.keys.isEmpty())
        assertTrue(harness.storedSeeds.isEmpty())
        assertNull(harness.phoneStore.load())
    }

    @Test
    fun `an altered hello ends the pairing`() = runTest {
        // The watch attests and commits to the hello it saw, which is not the one the phone sent.
        val harness = LinkHarness(backgroundScope).apply { watchSeed = null }
        harness.network.intercept = { packet ->
            if (packet.path == LinkPaths.HELLO) {
                val hello = Hello.decode(packet.payload)
                Hello(1, 1, hello.appId, hello.phoneId, hello.nonce, hello.commitment, "Evil").encode()
            } else {
                packet.payload
            }
        }

        assertNoPairing(harness)
        assertTrue(harness.sentPaths().none { it == LinkPaths.REVEAL })
    }

    @Test
    fun `an altered reply ends the pairing`() = runTest {
        val harness = LinkHarness(backgroundScope)
        alterLastByte(harness, LinkPaths.REPLY)

        assertNoPairing(harness)
    }

    @Test
    fun `a reveal of another key than the committed one ends the pairing`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val other = LinkCrypto.generateKeyPair(SecureRandom()).public.encoded
        harness.network.intercept = { packet ->
            if (packet.path == LinkPaths.REVEAL) {
                Reveal(other, Reveal.decode(packet.payload).nonce).encode()
            } else {
                packet.payload
            }
        }
        val run = start(harness)

        assertIs<LinkError.KeyMismatch>(run.watchError())
        assertIs<LinkError.PeerAborted>(run.phoneError())
    }

    @Test
    fun `a relay that swaps in its own key for the watch's is found out`() = runTest {
        // Without the watch's private key the relay cannot go on, and the two ends never share keys.
        val harness = LinkHarness(backgroundScope).apply { isUnverifiedTransferAllowed = true }
        val relay = LinkCrypto.generateKeyPair(SecureRandom())
        harness.network.intercept = { packet ->
            if (packet.path == LinkPaths.REPLY) {
                val reply = Reply.decode(packet.payload)
                val key = relay.public.encoded
                Reply(1, reply.watchId, reply.nonce, reply.hasWallet, key, emptyList(), reply.name, true).encode()
            } else {
                packet.payload
            }
        }

        assertNoPairing(harness)
    }

    @Test
    fun `a relay that completes a handshake with each side leaves two different codes`() = runTest {
        // The relay answers the phone as the watch and the watch as the phone, each with its own key, and gets as
        // far as the code on both. It had to pick its key before it saw the phone's, so it cannot steer the codes.
        val harness = LinkHarness(backgroundScope).apply {
            watchSeed = null
            isUnverifiedTransferAllowed = true
        }
        val relay = Relay(harness)
        harness.network.intercept = relay::forward
        val run = start(harness)

        val phoneCode = run.phoneCode()
        val watchCode = run.watchCode()

        assertNotEquals(phoneCode.code, watchCode.code)
        assertEquals(relay.phoneSide().code, phoneCode.code)
        assertEquals(relay.watchSide().code, watchCode.code)
        // The wearer taps through; the phone's user sees another code and does not confirm.
        run.watchSession.confirmShown()
        runCurrent()
        assertEquals(0, harness.seedReads)
        assertTrue(harness.seedPackets().isEmpty())
        run.phoneSession.cancel()
        assertIs<LinkError.Cancelled>(run.phoneError())
        assertTrue(harness.storedSeeds.isEmpty())
        assertTrue(harness.phoneKeys.keys.isEmpty())
    }

    private class Relay(private val harness: LinkHarness) {
        private val key = LinkCrypto.generateKeyPair(SecureRandom())
        private val nonce = ByteArray(Handshake.NONCE_BYTES) { 9 }
        private val reveal = Reveal(key.public.encoded, nonce).encode()
        private var phoneHello = ByteArray(0)
        private var relayHello = ByteArray(0)
        private var watchReply = ByteArray(0)
        private var relayReply = ByteArray(0)
        private var phoneReveal = ByteArray(0)

        fun phoneSide(): SessionKeys = keys(Reveal.decode(phoneReveal).publicKey, phoneHello, relayReply, phoneReveal)

        fun watchSide(): SessionKeys = keys(Reply.decode(watchReply).publicKey, relayHello, watchReply, reveal)

        fun forward(packet: FakeLinkNetwork.Sent): ByteArray? {
            val isFromPhone = packet.from === harness.network.phone
            return when (packet.path) {
                LinkPaths.HELLO -> {
                    phoneHello = packet.payload
                    val hello = Hello.decode(packet.payload)
                    val commitment = Handshake.commitment(key.public.encoded, nonce)
                    Hello(1, 1, hello.appId, hello.phoneId, hello.nonce, commitment, hello.name).encode()
                        .also { relayHello = it }
                }
                LinkPaths.REPLY -> {
                    watchReply = packet.payload
                    val reply = Reply.decode(packet.payload)
                    Reply(1, reply.watchId, reply.nonce, false, key.public.encoded, emptyList(), reply.name, true)
                        .encode().also { relayReply = it }
                }
                LinkPaths.REVEAL -> {
                    phoneReveal = packet.payload
                    reveal
                }
                LinkPaths.CONFIRM if isFromPhone -> Confirm(watchSide().keyMac(LinkRole.Phone), null).encode()
                LinkPaths.CONFIRM -> Confirm(phoneSide().keyMac(LinkRole.Watch), null).encode()
                LinkPaths.ACCEPT if !isFromPhone -> {
                    val accept = watchSide().open(LinkRole.Watch, LinkPaths.ACCEPT, packet.payload)
                    phoneSide().seal(LinkRole.Watch, LinkPaths.ACCEPT, accept, SecureRandom())
                }
                else -> packet.payload
            }
        }

        private fun keys(peerKey: ByteArray, hello: ByteArray, reply: ByteArray, reveal: ByteArray): SessionKeys {
            val shared = LinkCrypto.agree(key.private, LinkCrypto.decodePublicKey(peerKey))
            return SessionKeys.derive(shared, Handshake.transcript(hello, reply, reveal))
        }
    }

    @Test
    fun `an altered confirm ends the pairing`() = runTest {
        val harness = LinkHarness(backgroundScope)
        harness.network.intercept = { packet ->
            if (packet.path == LinkPaths.CONFIRM && packet.from === harness.network.phone) {
                packet.payload.copyOf().also { it[0] = (it[0] + 1).toByte() }
            } else {
                packet.payload
            }
        }
        val run = start(harness)

        assertIs<LinkError.KeyMismatch>(run.watchError())
        assertIs<LinkError.PeerAborted>(run.phoneError())
    }

    @Test
    fun `an altered accept ends the pairing`() = runTest {
        val harness = LinkHarness(backgroundScope)
        alterLastByte(harness, LinkPaths.ACCEPT)

        assertNoPairing(harness)
    }

    @Test
    fun `an accept from an earlier pairing is not taken`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val first = start(harness)
        first.confirmBoth()
        first.phone.await().getOrThrow()
        first.watch.await().getOrThrow()
        val oldAccept = harness.network.sent.first { it.path == LinkPaths.ACCEPT && it.from === harness.network.watch }

        val second = start(harness)
        second.phoneCode()
        second.watchCode()
        harness.network.replay(oldAccept)
        second.phoneSession.confirmShown(isAuthenticated = true)

        assertIs<LinkError.Rejected>(second.phoneError())
    }

    @Test
    fun `messages from another device are ignored`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val run = start(harness)
        run.phoneCode()
        run.watchCode()

        harness.phoneLink.onPacket(LinkPacket("stranger", LinkPaths.ABORT, byteArrayOf(0)))
        harness.phoneLink.onPacket(LinkPacket("stranger", LinkPaths.ACCEPT, ByteArray(40)))
        run.confirmBoth()

        assertTrue(run.phone.await().isSuccess)
    }

    // endregion

    // region transfer: the watch holds no wallet

    private fun TestScope.transferHarness() = LinkHarness(backgroundScope).apply { watchSeed = null }

    @Test
    fun `a watch without a wallet receives the seed after both confirmations`() = runTest {
        val harness = transferHarness()
        val run = start(harness)

        val code = run.phoneCode()
        assertEquals(PairingMode.Transfer, code.mode)
        assertEquals(PairingMode.Transfer, run.watchCode().mode)
        assertEquals(AttestationVerdict.Verified(KeyLevel.TrustedEnvironment), code.attestation)
        run.confirmBoth()
        val link = run.phone.await().getOrThrow()
        run.watch.await().getOrThrow()

        val stored = harness.storedSeeds.single()
        assertEquals(LinkHarness.MNEMONIC, stored.mnemonic)
        assertEquals("passphrase", stored.passphrase)
        assertEquals(LinkHarness.NETWORK, stored.network)
        assertEquals(PairingMode.Transfer, link.mode)
        assertEquals(1, harness.seedReads)
        assertEquals(1, harness.seedPackets().size)
        assertEquals(0, harness.throttleStore.state.attempts)
    }

    @Test
    fun `the seed never crosses the carrier in clear, and never as a stored document`() = runTest {
        val harness = transferHarness()
        val run = start(harness)
        run.confirmBoth()
        run.phone.await().getOrThrow()

        val needles = listOf(LinkHarness.MNEMONIC, "abandon", "passphrase").map { it.encodeToByteArray().toHex() }
        for (packet in harness.network.sent) {
            val hex = packet.payload.toHex()
            assertTrue(needles.none { it in hex }, "Found seed material at '${packet.path}'")
        }
        assertTrue(harness.network.sent.filter { LinkPaths.isPairing(it.path) }.none { it.isState })
        assertFalse(harness.seedPackets().single().isState)
    }

    @Test
    fun `no seed is read or sent before the watch confirmed`() = runTest {
        val harness = transferHarness()
        val run = start(harness)
        run.phoneCode()
        run.watchCode()

        run.phoneSession.confirmShown(isAuthenticated = true)
        runCurrent()

        assertEquals(0, harness.seedReads)
        assertTrue(harness.seedPackets().isEmpty())
        run.watchSession.confirmShown()
        assertTrue(run.phone.await().isSuccess)
        assertEquals(1, harness.seedReads)
    }

    @Test
    fun `no seed is read or sent before the phone's user confirmed`() = runTest {
        val harness = transferHarness()
        val run = start(harness)
        run.phoneCode()
        run.watchCode()

        run.watchSession.confirmShown()
        runCurrent()

        assertEquals(0, harness.seedReads)
        assertTrue(harness.seedPackets().isEmpty())
    }

    @Test
    fun `a confirmation made before the code shows, or of another code, sends no seed`() = runTest {
        val harness = transferHarness()
        val run = start(harness)
        run.phoneSession.confirm("000000", isAuthenticated = true)
        val code = run.phoneCode().code
        run.watchCode()
        run.phoneSession.confirm(if (code == "000000") "000001" else "000000", isAuthenticated = true)

        run.watchSession.confirmShown()
        runCurrent()

        assertFalse((run.phoneSession.state.value as PairingState.Code).isConfirmed)
        assertFalse(run.phone.isCompleted)
        assertEquals(0, harness.seedReads)
        assertTrue(harness.seedPackets().isEmpty())
    }

    @Test
    fun `a confirmation without the phone's authentication sends no seed`() = runTest {
        val harness = transferHarness()
        val run = start(harness)
        run.confirmBoth(isAuthenticated = false)

        assertIs<LinkError.NotAuthorized>(run.phoneError())
        assertIs<LinkError.PeerAborted>(run.watchError())
        assertEquals(0, harness.seedReads)
        assertTrue(harness.seedPackets().isEmpty())
        assertTrue(harness.storedSeeds.isEmpty())
    }

    @Test
    fun `a pairing of two wallet holders needs no authentication`() = runTest {
        val run = start()
        run.confirmBoth(isAuthenticated = false)

        assertTrue(run.phone.await().isSuccess)
    }

    @Test
    fun `an unverified attestation refuses the transfer before the phone reveals its key`() = runTest {
        val harness = transferHarness().apply { attest = { _, _ -> emptyList() } }
        val run = start(harness)

        val error = assertIs<LinkError.AttestationFailed>(run.phoneError())
        assertEquals(AttestationFailure.NoChain, error.failure)
        assertEquals(AbortReason.Unverified, assertIs<LinkError.PeerAborted>(run.watchError()).reason)
        assertTrue(harness.sentPaths().none { it == LinkPaths.REVEAL || it == LinkPaths.SEED })
        assertEquals(0, harness.seedReads)
        assertEquals(0, harness.throttleStore.state.attempts)
    }

    @Test
    fun `a software key refuses the transfer`() = runTest {
        val harness = transferHarness()
        harness.attest = { pair, challenge -> harness.attestation.chain(pair.public, challenge, level = 0) }
        val run = start(harness)

        assertEquals(AttestationFailure.SoftwareKey, assertIs<LinkError.AttestationFailed>(run.phoneError()).failure)
        assertTrue(harness.seedPackets().isEmpty())
    }

    @Test
    fun `an attestation of another handshake refuses the transfer`() = runTest {
        val harness = transferHarness()
        harness.attest = { pair, _ -> harness.attestation.chain(pair.public, ByteArray(32) { 5 }) }
        val run = start(harness)

        assertEquals(AttestationFailure.WrongChallenge, assertIs<LinkError.AttestationFailed>(run.phoneError()).failure)
    }

    @Test
    fun `an attestation of another key than the offered one refuses the transfer`() = runTest {
        val harness = transferHarness()
        val other = LinkCrypto.generateKeyPair(SecureRandom())
        harness.attest = { _, challenge -> harness.attestation.chain(other.public, challenge) }
        val run = start(harness)

        assertEquals(AttestationFailure.KeyMismatch, assertIs<LinkError.AttestationFailed>(run.phoneError()).failure)
    }

    @Test
    fun `a debug build may transfer to an unattested watch, and says it is unverified`() = runTest {
        val harness = transferHarness().apply {
            attest = { _, _ -> emptyList() }
            isUnverifiedTransferAllowed = true
        }
        val run = start(harness)

        assertEquals(AttestationVerdict.Unverified(AttestationFailure.NoChain), run.phoneCode().attestation)
        run.confirmBoth()
        val link = run.phone.await().getOrThrow()

        assertIs<AttestationVerdict.Unverified>(link.attestation)
        assertEquals(1, harness.storedSeeds.size)
    }

    @Test
    fun `an unverified attestation does not stop two wallet holders from pairing`() = runTest {
        val harness = LinkHarness(backgroundScope).apply { attest = { _, _ -> emptyList() } }
        val run = start(harness)
        run.confirmBoth()

        assertIs<AttestationVerdict.Unverified>(run.phone.await().getOrThrow().attestation)
    }

    private fun serial(certificate: ByteArray): String {
        val parsed = CertificateFactory.getInstance("X.509").generateCertificate(certificate.inputStream())
        return (parsed as X509Certificate).serialNumber.toString(16)
    }

    /** Has the watch attest its key as a genuine hardware key, and lists the certificate at [index] of its chain. */
    private fun LinkHarness.listCertificate(index: Int, status: String) {
        var chain = emptyList<ByteArray>()
        attest = { pair, challenge -> attestation.chain(pair.public, challenge).also { chain = it } }
        attestationStatus = {
            statusList("""{"entries":{"${serial(chain[index])}":{"status":"$status"}}}""")
        }
    }

    private suspend fun assertStatusRefuses(run: Run, expected: AttestationFailure, toldWatch: AbortReason) {
        val harness = run.harness
        assertEquals(expected, assertIs<LinkError.AttestationFailed>(run.phoneError()).failure)
        assertEquals(toldWatch, assertIs<LinkError.PeerAborted>(run.watchError()).reason)
        assertTrue(harness.sentPaths().none { it == LinkPaths.REVEAL || it == LinkPaths.SEED })
        assertEquals(0, harness.seedReads)
        assertTrue(harness.storedSeeds.isEmpty())
        assertEquals(0, harness.throttleStore.state.attempts)
    }

    @Test
    fun `a revoked attestation certificate refuses the transfer before the phone reveals its key`() = runTest {
        val harness = transferHarness().apply { listCertificate(index = 1, status = "REVOKED") }

        assertStatusRefuses(start(harness), AttestationFailure.Revoked, AbortReason.Unverified)
    }

    @Test
    fun `a suspended attestation certificate refuses the transfer`() = runTest {
        val harness = transferHarness().apply { listCertificate(index = 0, status = "SUSPENDED") }

        assertStatusRefuses(start(harness), AttestationFailure.Revoked, AbortReason.Unverified)
    }

    @Test
    fun `a certificate listed with a status this version does not know refuses the transfer`() = runTest {
        val harness = transferHarness().apply { listCertificate(index = 2, status = "SOMETHING_NEW") }

        assertStatusRefuses(start(harness), AttestationFailure.Revoked, AbortReason.Unverified)
    }

    @Test
    fun `a status list that cannot be read refuses the transfer`() = runTest {
        val harness = transferHarness().apply { attestationStatus = { null } }

        assertStatusRefuses(start(harness), AttestationFailure.StatusUnknown, AbortReason.Failed)
    }

    @Test
    fun `a chain that the status list does not name transfers`() = runTest {
        val harness = transferHarness().apply {
            attestationStatus = { statusList("""{"entries":{"ffffffff":{"status":"REVOKED"}}}""") }
        }
        val run = start(harness)

        assertEquals(AttestationVerdict.Verified(KeyLevel.TrustedEnvironment), run.phoneCode().attestation)
        run.confirmBoth()

        assertTrue(run.phone.await().isSuccess)
        assertEquals(1, harness.statusReads)
        assertEquals(1, harness.storedSeeds.size)
    }

    @Test
    fun `a debug build goes on without the status list, and says the watch is unverified`() = runTest {
        val harness = transferHarness().apply {
            attestationStatus = { null }
            isUnverifiedTransferAllowed = true
        }
        val run = start(harness)

        assertEquals(AttestationVerdict.Unverified(AttestationFailure.StatusUnknown), run.phoneCode().attestation)
        run.confirmBoth()

        assertIs<AttestationVerdict.Unverified>(run.phone.await().getOrThrow().attestation)
    }

    @Test
    fun `the status list is not read for a chain that was not verified`() = runTest {
        val harness = transferHarness().apply { attest = { _, _ -> emptyList() } }
        val run = start(harness)

        assertIs<LinkError.AttestationFailed>(run.phoneError())
        assertEquals(0, harness.statusReads)
    }

    @Test
    fun `two wallet holders pair with a revoked or unread status, and the watch counts as unverified`() = runTest {
        val revoked = LinkHarness(backgroundScope).apply { listCertificate(index = 1, status = "REVOKED") }
        val unread = LinkHarness(backgroundScope).apply { attestationStatus = { null } }

        val cases = listOf(revoked to AttestationFailure.Revoked, unread to AttestationFailure.StatusUnknown)
        for ((harness, failure) in cases) {
            val run = start(harness)
            run.confirmBoth()

            assertEquals(AttestationVerdict.Unverified(failure), run.phone.await().getOrThrow().attestation)
            assertTrue(harness.seedPackets().isEmpty())
        }
    }

    @Test
    fun `a cancel on the phone while the status list is read ends the pairing`() = runTest {
        val harness = transferHarness().apply { attestationStatus = { awaitCancellation() } }
        val run = start(harness)
        runCurrent()
        assertEquals(1, harness.statusReads)

        run.phoneSession.cancel()

        assertIs<LinkError.Cancelled>(run.phoneError())
        assertEquals(AbortReason.Cancelled, assertIs<LinkError.PeerAborted>(run.watchError()).reason)
        assertTrue(harness.sentPaths().none { it == LinkPaths.REVEAL })
    }

    @Test
    fun `a phone without a PIN sends no seed, and ends before it reveals its key`() = runTest {
        val harness = transferHarness().apply { isPinSet = false }
        val run = start(harness)

        assertIs<LinkError.PinRequired>(run.phoneError())
        assertEquals(AbortReason.Failed, assertIs<LinkError.PeerAborted>(run.watchError()).reason)
        assertTrue(harness.sentPaths().none { it == LinkPaths.REVEAL || it == LinkPaths.SEED })
        assertEquals(0, harness.seedReads)
        assertEquals(0, harness.statusReads)
        assertEquals(0, harness.throttleStore.state.attempts)
    }

    @Test
    fun `a phone without a PIN pairs with a watch that already holds its wallet`() = runTest {
        val run = start(LinkHarness(backgroundScope).apply { isPinSet = false })
        run.confirmBoth(isAuthenticated = false)

        assertEquals(PairingMode.Proof, run.phone.await().getOrThrow().mode)
        assertTrue(run.harness.seedPackets().isEmpty())
    }

    @Test
    fun `an altered seed message stores nothing`() = runTest {
        val harness = transferHarness()
        alterLastByte(harness, LinkPaths.SEED)

        assertNoPairing(harness)
    }

    @Test
    fun `a seed message of an earlier transfer is not taken by a later one`() = runTest {
        val harness = transferHarness()
        val first = start(harness)
        first.confirmBoth()
        first.phone.await().getOrThrow()
        first.watch.await().getOrThrow()
        val oldSeed = harness.seedPackets().single()
        harness.storedSeeds.clear()

        // The second transfer's own seed message is replaced by the first one's.
        harness.network.intercept = { if (it.path == LinkPaths.SEED) oldSeed.payload else it.payload }
        val second = start(harness)
        second.confirmBoth()

        assertIs<LinkError.Rejected>(second.watchError())
        assertTrue(harness.storedSeeds.isEmpty())
    }

    @Test
    fun `a seed sent to a watch that holds a wallet is never stored`() = runTest {
        val harness = LinkHarness(backgroundScope)
        val run = start(harness)
        run.confirmBoth()
        run.phone.await().getOrThrow()
        run.watch.await().getOrThrow()

        assertTrue(harness.storedSeeds.isEmpty())
    }

    @Test
    fun `a watch that refuses to store the seed fails the transfer on both sides`() = runTest {
        val harness = transferHarness().apply {
            storeSeed = { SeedStoreResult.Refused(StoreFailure.InsecureKey) }
        }
        val run = start(harness)
        run.confirmBoth()

        assertEquals(StoreFailure.InsecureKey, assertIs<LinkError.TransferFailed>(run.phoneError()).reason)
        assertIs<LinkError.TransferFailed>(run.watchError())
        assertTrue(harness.phoneKeys.keys.isEmpty())
        assertTrue(harness.watchKeys.keys.isEmpty())
        assertEquals(1, harness.throttleStore.state.attempts)
    }

    @Test
    fun `a watch that stored another wallet than the one sent fails the transfer`() = runTest {
        val harness = transferHarness().apply {
            storeSeed = { SeedStoreResult.Stored(WalletLink.secret(LinkHarness.OTHER_SEED, LinkHarness.NETWORK)) }
        }
        val run = start(harness)
        run.confirmBoth()

        assertEquals(StoreFailure.Failed, assertIs<LinkError.TransferFailed>(run.phoneError()).reason)
        assertTrue(harness.phoneKeys.keys.isEmpty())
    }

    @Test
    fun `three unfinished transfers lock the next one out`() = runTest {
        val harness = transferHarness()
        repeat(PairingThrottle.MAX_ATTEMPTS) {
            val run = start(harness)
            run.phoneCode()
            run.watchCode()
            run.phoneSession.cancel()
            run.phone.await()
            run.watch.await()
        }

        val run = start(harness)

        assertIs<LinkError.Throttled>(run.phoneError())
        assertEquals(PairingThrottle.MAX_ATTEMPTS, harness.network.sent.count { it.path == LinkPaths.REVEAL })
        assertTrue(harness.seedPackets().isEmpty())
    }

    @Test
    fun `the handshake messages carry no confirmation code`() = runTest {
        val run = start(transferHarness())
        val code = run.phoneCode().code.encodeToByteArray().toHex()
        run.confirmBoth()
        run.phone.await().getOrThrow()

        assertTrue(run.harness.network.sent.none { code in it.payload.toHex() })
    }

    // endregion
}
