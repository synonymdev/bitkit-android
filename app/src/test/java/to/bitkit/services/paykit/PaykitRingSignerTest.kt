package to.bitkit.services.paykit

import kotlinx.serialization.json.Json
import org.junit.Test
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.memoryKeychain
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PaykitRingSignerTest : BaseUnitTest() {
    companion object {
        private val ALICE_BYTES = ByteArray(32) { 1 }
        private val ALICE = checkNotNull(PubkyPublicKeyFormat.fromBytes(ALICE_BYTES))
        private val BOB = checkNotNull(PubkyPublicKeyFormat.fromBytes(ByteArray(32) { 2 }))
    }

    private val asked = PaykitEnrollmentState.fresh(ALICE)
    private val installed = asked.installed(byteArrayOf(1, 2))
    private val keychain = memoryKeychain()
    private val walletBackup = PaykitWalletBackupStore(keychain, Json)
    private val enrollments = KeychainPaykitEnrollmentStateStore(keychain, Json)
    private val sut = PaykitRingSigner(keychain, Json, walletBackup)

    @Test
    fun `the signer is there from the wallet's setup until the sign-out`() = test {
        val pubky = ALICE.removePrefix("pubky")
        keychain.upsertString(Keychain.Key.SHARED_PUBKY_SOURCE.name, "to.pubky.ring:$pubky")
        assertNull(sut.load(), "Not set up yet")

        walletBackup.update { it.withSignerId(ALICE_BYTES, ByteArray(16) { 10 }) }
        assertNull(sut.load(), "Set up before on this wallet only")

        enrollments.save(installed)
        assertEquals(pubky, sut.load()?.pubky)
        assertEquals("0a".repeat(16), sut.load()?.signerId)

        walletBackup.update { it.withSignerId(ALICE_BYTES, ByteArray(16) { 11 }) }
        assertEquals("0b".repeat(16), sut.load()?.signerId, "Changed signer")

        walletBackup.update { it.withSignerId(ALICE_BYTES, ByteArray(15) { 11 }) }
        assertNull(sut.load(), "Not a signer ID")

        walletBackup.update { it.withSignerId(ALICE_BYTES, ByteArray(16) { 11 }) }
        keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        assertNull(sut.load(), "Signed out")
    }

    @Test
    fun `the app is there while the pubky is, whoever manages it`() = test {
        val pubky = ALICE.removePrefix("pubky")
        enrollments.save(installed)
        assertNull(sut.loadApp(), "Made in Bitkit")

        keychain.upsertString(Keychain.Key.SHARED_PUBKY_SOURCE.name, "to.pubky.ring:$pubky")
        enrollments.save(asked)
        assertNull(sut.loadApp(), "Not set up yet")

        enrollments.save(installed)
        assertEquals(pubky, sut.loadApp()?.pubky)
        assertEquals("0102", sut.loadApp()?.appId, "Without a signer ID, as after Ring took over")

        enrollments.save(PaykitEnrollmentState.fresh(ALICE).installed(byteArrayOf(3, 4)).withRingSession("session"))
        assertEquals("0304", sut.loadApp()?.appId, "Approved by Ring")

        enrollments.save(PaykitEnrollmentState.fresh(BOB).installed(byteArrayOf(1, 2)))
        assertNull(sut.loadApp(), "Set up for another pubky")

        enrollments.save(installed)
        keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        assertNull(sut.loadApp(), "Signed out")
    }

    @Test
    fun `no signer is there for a pubky bitkit doesn't manage or made itself`() = test {
        walletBackup.update { it.withSignerId(ALICE_BYTES, ByteArray(16) { 10 }) }
        enrollments.save(installed)
        assertNull(sut.load(), "Made in Bitkit")

        keychain.upsertString(Keychain.Key.SHARED_PUBKY_SOURCE.name, "to.pubky.ring:${ALICE.removePrefix("pubky")}")
        // Paykit answered that another signer manages it, so its app was never installed.
        enrollments.save(asked)
        assertNull(sut.load(), "Refused")

        enrollments.save(installed.withRingSession("session"))
        assertNull(sut.load(), "Approved by Ring")

        enrollments.save(installed.withRingSession("session").withoutRingSession())
        assertNull(sut.load(), "Approved by Ring before the last sign-out")

        enrollments.save(PaykitEnrollmentState.fresh(BOB).installed(byteArrayOf(1, 2)))
        assertNull(sut.load(), "Set up for another pubky")
    }
}
