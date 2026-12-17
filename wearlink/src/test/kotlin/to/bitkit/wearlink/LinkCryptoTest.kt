package to.bitkit.wearlink

import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class LinkCryptoTest {
    private val random = SecureRandom()

    @Test
    fun `hkdf gives the RFC 5869 test case 1 output`() {
        val okm = LinkCrypto.hkdf(
            ikm = "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b".hexToBytes(),
            salt = "000102030405060708090a0b0c".hexToBytes(),
            info = "f0f1f2f3f4f5f6f7f8f9".hexToBytes(),
            length = 42,
        )

        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.toHex(),
        )
    }

    @Test
    fun `hkdf gives the RFC 5869 test case 3 output without salt and info`() {
        val okm = LinkCrypto.hkdf(
            ikm = "0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b".hexToBytes(),
            salt = ByteArray(0),
            info = ByteArray(0),
            length = 42,
        )

        assertEquals(
            "8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8",
            okm.toHex(),
        )
    }

    @Test
    fun `a sealed message opens with its key and associated data only`() {
        val key = ByteArray(32) { 1 }
        val sealed = LinkCrypto.seal(key, "hello".encodeToByteArray(), "aad".encodeToByteArray(), random)

        assertContentEquals("hello".encodeToByteArray(), LinkCrypto.open(key, sealed, "aad".encodeToByteArray()))
        assertFailsWith<LinkError.Rejected> { LinkCrypto.open(ByteArray(32) { 2 }, sealed, "aad".encodeToByteArray()) }
        assertFailsWith<LinkError.Rejected> { LinkCrypto.open(key, sealed, "other".encodeToByteArray()) }
        sealed[sealed.lastIndex] = (sealed.last() + 1).toByte()
        assertFailsWith<LinkError.Rejected> { LinkCrypto.open(key, sealed, "aad".encodeToByteArray()) }
    }

    @Test
    fun `two seals of one message differ`() {
        val key = ByteArray(32) { 1 }
        val first = LinkCrypto.seal(key, ByteArray(8), ByteArray(0), random)
        val second = LinkCrypto.seal(key, ByteArray(8), ByteArray(0), random)

        assertNotEquals(first.toHex(), second.toHex())
    }

    @Test
    fun `both sides of a key agreement get one secret`() {
        val a = LinkCrypto.generateKeyPair(random)
        val b = LinkCrypto.generateKeyPair(random)

        assertContentEquals(
            LinkCrypto.agree(a.private, LinkCrypto.decodePublicKey(b.public.encoded)),
            LinkCrypto.agree(b.private, LinkCrypto.decodePublicKey(a.public.encoded)),
        )
    }

    @Test
    fun `a public key on another curve is refused`() {
        val p384 = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp384r1"))
            generateKeyPair()
        }

        assertFailsWith<LinkError.Malformed> { LinkCrypto.decodePublicKey(p384.public.encoded) }
    }

    @Test
    fun `a point outside the curve is refused`() {
        val encoded = LinkCrypto.generateKeyPair(random).public.encoded
        encoded[encoded.lastIndex] = (encoded.last() + 1).toByte()

        val isAccepted = runCatching { LinkCrypto.decodePublicKey(encoded) }.isSuccess

        assertFalse(isAccepted)
    }

    @Test
    fun `bytes that are no key are refused`() {
        assertFailsWith<LinkError.Malformed> { LinkCrypto.decodePublicKey(ByteArray(10)) }
    }

    @Test
    fun `the link secret depends on the seed and the network`() {
        val seed = ByteArray(64) { 5 }
        val secret = WalletLink.secret(seed, "REGTEST")

        assertContentEquals(secret, WalletLink.secret(seed, "regtest"))
        assertNotEquals(secret.toHex(), WalletLink.secret(seed, "bitcoin").toHex())
        assertNotEquals(secret.toHex(), WalletLink.secret(ByteArray(64) { 6 }, "regtest").toHex())
    }

    @Test
    fun `a wallet proof is bound to its role and its handshake`() {
        val secret = ByteArray(32) { 5 }
        val transcript = ByteArray(32) { 1 }
        val proof = WalletLink.proof(secret, LinkRole.Phone, transcript)

        assertNotEquals(proof.toHex(), WalletLink.proof(secret, LinkRole.Watch, transcript).toHex())
        assertNotEquals(proof.toHex(), WalletLink.proof(secret, LinkRole.Phone, ByteArray(32) { 2 }).toHex())
        assertNotEquals(proof.toHex(), WalletLink.proof(ByteArray(32) { 6 }, LinkRole.Phone, transcript).toHex())
    }

    @Test
    fun `the session keys and code are fixed by the shared secret and the transcript`() {
        val keys = SessionKeys.derive(ByteArray(32) { 1 }, ByteArray(32) { 2 })

        assertEquals("b33fd4b3fdd8cf72", keys.pairingId.toHex())
        assertEquals("576738", keys.code)
        assertNotEquals(keys.linkPhone.toHex(), keys.linkWatch.toHex())
        assertNotEquals(keys.code, SessionKeys.derive(ByteArray(32) { 1 }, ByteArray(32) { 3 }).code)
    }
}
