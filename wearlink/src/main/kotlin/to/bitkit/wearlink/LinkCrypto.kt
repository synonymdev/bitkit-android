package to.bitkit.wearlink

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The link's primitives, each one a call into the platform's providers or BouncyCastle: SHA-256, HMAC-SHA256,
 * HKDF-SHA256 (BouncyCastle), AES-256-GCM, and P-256 key agreement. Nothing here implements an algorithm.
 */
object LinkCrypto {
    const val KEY_BYTES = 32
    const val IV_BYTES = 12
    const val HASH_BYTES = 32
    private const val TAG_BITS = 128
    private const val HMAC = "HmacSHA256"
    private const val AES_GCM = "AES/GCM/NoPadding"
    private const val CURVE = "secp256r1"
    private const val FIELD_BITS = 256

    private val p256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec(CURVE))
            getParameterSpec(ECParameterSpec::class.java)
        }
    }

    fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run {
        parts.forEach(::update)
        digest()
    }

    fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray = Mac.getInstance(HMAC).run {
        init(SecretKeySpec(key, HMAC))
        parts.forEach(::update)
        doFinal()
    }

    /** HKDF-SHA256 (RFC 5869), extract and expand, by BouncyCastle. */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val generator = HKDFBytesGenerator(SHA256Digest())
        generator.init(HKDFParameters(ikm, salt, info))
        return ByteArray(length).also { generator.generateBytes(it, 0, length) }
    }

    fun isEqual(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    /** The IV followed by the ciphertext and tag of [plaintext] under [key], bound to [aad]. */
    fun seal(key: ByteArray, plaintext: ByteArray, aad: ByteArray, random: SecureRandom): ByteArray {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad)
        return iv + cipher.doFinal(plaintext)
    }

    /** Reverses [seal]; fails with [LinkError.Rejected] when the key, the bytes or [aad] differ. */
    fun open(key: ByteArray, blob: ByteArray, aad: ByteArray): ByteArray {
        if (blob.size <= IV_BYTES) throw LinkError.Rejected("too short")
        return runCatching {
            val cipher = Cipher.getInstance(AES_GCM)
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, blob, 0, IV_BYTES))
            cipher.updateAAD(aad)
            cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
        }.getOrElse { throw LinkError.Rejected("not authentic") }
    }

    fun generateKeyPair(random: SecureRandom): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec(CURVE), random)
        generateKeyPair()
    }

    /**
     * Reads an X.509 encoded public key and accepts it only as a point of P-256, so a peer cannot move the key
     * agreement to another curve or to a point outside it.
     */
    fun decodePublicKey(encoded: ByteArray): ECPublicKey {
        val key = runCatching {
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)) as ECPublicKey
        }.getOrElse { throw LinkError.Malformed(it) }
        if (!isOnP256(key)) throw LinkError.Malformed()
        return key
    }

    fun isOnP256(key: ECPublicKey): Boolean {
        val params = key.params
        val curve = p256.curve
        val prime = (curve.field as ECFieldFp).p
        val isP256 = params.curve == curve && params.generator == p256.generator && params.order == p256.order &&
            params.cofactor == 1 && curve.field.fieldSize == FIELD_BITS
        val point = key.w
        if (!isP256 || point == ECPoint.POINT_INFINITY) return false
        val x = point.affineX
        val y = point.affineY
        if (x.signum() < 0 || x >= prime || y.signum() < 0 || y >= prime) return false
        val right = x.pow(CUBE).add(curve.a.multiply(x)).add(curve.b).mod(prime)
        return y.multiply(y).mod(prime) == right
    }

    /** The raw ECDH shared secret of [privateKey] and [peer]. */
    fun agree(privateKey: PrivateKey, peer: PublicKey): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(privateKey)
        doPhase(peer, true)
        generateSecret()
    }

    private const val CUBE = 3
}
