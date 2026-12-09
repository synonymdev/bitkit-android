package to.bitkit.wearlink

import org.bouncycastle.asn1.x509.KeyUsage
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AttestationVerifierTest {
    private val attestation = TestAttestation()
    private val verifier = AttestationVerifier(attestation.policy)
    private val key = LinkCrypto.generateKeyPair(SecureRandom())
    private val challenge = ByteArray(32) { 3 }

    private fun verify(chain: List<ByteArray>, offered: ByteArray = key.public.encoded) =
        verifier.verify(chain, challenge, offered)

    private fun assertRefused(expected: AttestationFailure, chain: List<ByteArray>) =
        assertEquals(AttestationVerdict.Unverified(expected), verify(chain))

    @Test
    fun `a key attested in the trusted environment is verified`() {
        val verdict = verify(attestation.chain(key.public, challenge))

        assertEquals(AttestationVerdict.Verified(KeyLevel.TrustedEnvironment), verdict)
    }

    @Test
    fun `a key attested in StrongBox is verified`() {
        val verdict = verify(attestation.chain(key.public, challenge, level = 2))

        assertEquals(AttestationVerdict.Verified(KeyLevel.StrongBox), verdict)
    }

    @Test
    fun `no chain is unverified`() = assertRefused(AttestationFailure.NoChain, emptyList())

    @Test
    fun `bytes that are no certificates are unverified`() =
        assertRefused(AttestationFailure.Malformed, listOf(ByteArray(40) { 1 }))

    @Test
    fun `a chain that ends in another root is unverified`() {
        val other = TestAttestation()

        assertRefused(AttestationFailure.UntrustedRoot, other.chain(key.public, challenge))
    }

    @Test
    fun `a chain with a certificate swapped in from another root is broken`() {
        val other = TestAttestation()
        val chain = listOf(other.chain(key.public, challenge).first()) + attestation.authorities()

        assertRefused(AttestationFailure.BrokenChain, chain)
    }

    @Test
    fun `an expired certificate breaks the chain`() {
        val chain = attestation.chain(key.public, challenge, leafNotAfterMs = TestAttestation.NOW_MS - 1_000)

        assertRefused(AttestationFailure.BrokenChain, chain)
    }

    @Test
    fun `an attestation for another key is refused`() {
        val other = LinkCrypto.generateKeyPair(SecureRandom())

        assertRefused(AttestationFailure.KeyMismatch, attestation.chain(other.public, challenge))
    }

    @Test
    fun `a certificate without an attestation record is refused`() =
        assertRefused(AttestationFailure.NoAttestation, attestation.chain(key.public, challenge, hasRecord = false))

    @Test
    fun `an attestation made for another handshake is refused`() =
        assertRefused(AttestationFailure.WrongChallenge, attestation.chain(key.public, ByteArray(32) { 4 }))

    @Test
    fun `a software key is refused`() =
        assertRefused(AttestationFailure.SoftwareKey, attestation.chain(key.public, challenge, level = 0))

    @Test
    fun `a key that may also sign is refused`() {
        val purposes = setOf(TestAttestation.PURPOSE_AGREE) + TestAttestation.SIGNING_PURPOSES

        assertRefused(AttestationFailure.WrongKeyUse, attestation.chain(key.public, challenge, purposes = purposes))
    }

    @Test
    fun `an imported key is refused`() =
        assertRefused(AttestationFailure.WrongKeyUse, attestation.chain(key.public, challenge, origin = 2))

    @Test
    fun `an unlocked bootloader is refused`() =
        assertRefused(AttestationFailure.UnverifiedBoot, attestation.chain(key.public, challenge, isLocked = false))

    @Test
    fun `a self-signed boot image is refused`() =
        assertRefused(AttestationFailure.UnverifiedBoot, attestation.chain(key.public, challenge, bootState = 1))

    @Test
    fun `another app's key is refused`() =
        assertRefused(AttestationFailure.WrongApp, attestation.chain(key.public, challenge, packageName = "evil.app"))

    @Test
    fun `a key of an app signed by another certificate is refused`() =
        assertRefused(
            AttestationFailure.WrongApp,
            attestation.chain(key.public, challenge, digest = ByteArray(32) { 9 }),
        )

    @Test
    fun `a record forged below a genuinely attested signing key is refused`() {
        // The attacker holds a hardware key attested for signing, and signs a certificate for a software key with
        // a record that claims everything the phone wants.
        val signingKey = LinkCrypto.generateKeyPair(SecureRandom())
        val genuine = attestation.chain(signingKey.public, challenge, purposes = TestAttestation.SIGNING_PURPOSES)
        val forged = attestation.certificate(
            subject = "forged",
            key = key.public,
            issuer = "leaf",
            signer = signingKey.private,
            isAuthority = false,
            record = attestation.description(challenge),
        )

        assertRefused(AttestationFailure.BrokenChain, listOf(forged) + genuine)
    }

    @Test
    fun `an issuer that may not sign certificates breaks the chain`() {
        val leaf = attestation.chain(key.public, challenge).first()
        val issuers = attestation.authorities(intermediateUsage = KeyUsage.digitalSignature)

        assertRefused(AttestationFailure.BrokenChain, listOf(leaf) + issuers)
    }

    @Test
    fun `an issuer that names certificate signing as its use is accepted`() {
        val leaf = attestation.chain(key.public, challenge).first()
        val issuers = attestation.authorities(intermediateUsage = KeyUsage.keyCertSign or KeyUsage.cRLSign)

        assertEquals(AttestationVerdict.Verified(KeyLevel.TrustedEnvironment), verify(listOf(leaf) + issuers))
    }

    @Test
    fun `a key on another curve is refused`() {
        val p384 = KeyPairGenerator.getInstance("EC").run {
            initialize(ECGenParameterSpec("secp384r1"))
            generateKeyPair()
        }
        val verdict = verifier.verify(attestation.chain(p384.public, challenge), challenge, p384.public.encoded)

        assertTrue(verdict is AttestationVerdict.Unverified)
    }

    @Test
    fun `the pinned roots are the public keys of Google's published root certificates`() {
        val factory = CertificateFactory.getInstance("X.509")
        val published = listOf("google-attestation-root-rsa.pem", "google-attestation-root-ec.pem").map { name ->
            val stream = requireNotNull(javaClass.classLoader.getResourceAsStream(name))
            LinkCrypto.sha256(stream.use(factory::generateCertificate).publicKey.encoded).toHex()
        }

        assertEquals(AttestationPolicy.GOOGLE_HARDWARE_ROOTS, published.toSet())
    }

    @Test
    fun `a chain to a test root is not trusted by the default policy`() {
        val policy = AttestationPolicy(
            packageName = TestAttestation.PACKAGE,
            signingDigests = setOf(TestAttestation.DIGEST.toHex()),
            nowMs = { TestAttestation.NOW_MS },
        )
        val verdict = AttestationVerifier(policy)
            .verify(attestation.chain(key.public, challenge), challenge, key.public.encoded)

        assertEquals(AttestationVerdict.Unverified(AttestationFailure.UntrustedRoot), verdict)
    }
}
