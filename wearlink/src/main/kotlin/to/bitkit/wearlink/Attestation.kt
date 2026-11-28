package to.bitkit.wearlink

import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1Set
import org.bouncycastle.asn1.ASN1TaggedObject
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.util.Date

/** Where an attested key lives. */
enum class KeyLevel { StrongBox, TrustedEnvironment }

/** Why a key attestation was not accepted. */
enum class AttestationFailure {
    /** The watch sent no certificate chain. */
    NoChain,
    Malformed,

    /** A certificate is expired, not signed by the next one, or not allowed to sign one. */
    BrokenChain,

    /** The chain does not end in one of Google's hardware attestation roots, as on an emulator. */
    UntrustedRoot,

    /** The attested key is not the key the watch offered for the key agreement. */
    KeyMismatch,
    NoAttestation,

    /** The attestation was made for another handshake. */
    WrongChallenge,

    /** The key, or the attestation itself, was made in software. */
    SoftwareKey,

    /** The key may do more than a key agreement on P-256, or was not generated inside the hardware. */
    WrongKeyUse,

    /** The watch's bootloader is unlocked or its system image is not verified. */
    UnverifiedBoot,

    /** The key belongs to another app, or to one signed by another key. */
    WrongApp,

    /** A certificate of the chain is on Google's status list: its key leaked or was withdrawn. */
    Revoked,

    /** Google's status list could not be read, so whether the chain is revoked is not known. */
    StatusUnknown,
}

sealed interface AttestationVerdict {
    data class Verified(val level: KeyLevel) : AttestationVerdict

    data class Unverified(val failure: AttestationFailure) : AttestationVerdict
}

/**
 * What an attested key must show. [packageName] and [signingDigests] (SHA-256, lowercase hex) name the watch app:
 * it has the phone app's application id and signing certificate. [trustedRoots] are the SHA-256 of the public keys
 * (SubjectPublicKeyInfo, lowercase hex) of the roots a chain may end in.
 */
class AttestationPolicy(
    val packageName: String,
    val signingDigests: Set<String>,
    val trustedRoots: Set<String> = GOOGLE_HARDWARE_ROOTS,
    val nowMs: () -> Long,
) {
    companion object {
        /**
         * Google's hardware attestation roots, from https://android.googleapis.com/attestation/root (read
         * 2026-11-28): the RSA root in use since 2016 and the P-384 "Key Attestation CA1" that replaces it. Pinned
         * by public key, since Google reissues the certificates of the same keys.
         */
        val GOOGLE_HARDWARE_ROOTS = setOf(
            "feb2ea7551ee316ed4bb443c8293b884dbfdea40b603ee3e4f4a897e4580fbae",
            "3ee44512a1af2beb39c889490c60ea3f82e43f5d5a5532f5ab9419f676cd07ec",
        )
    }
}

/**
 * Checks an Android Keystore key attestation: that the key the watch offers for the key agreement was generated
 * inside its secure hardware, by Bitkit, for this handshake, and can do nothing but a key agreement.
 *
 * The chain is walked by hand, as Google's own verifier does, since attestation chains do not pass the general PKIX
 * rules: each certificate must be valid now and signed by the next, every certificate but the first must be a CA that
 * may sign certificates and must not carry an attestation record (so a key attested for signing cannot issue a forged
 * record below itself), and the last one's public key must be a pinned Google root. Revocation is not checked here:
 * [PhonePairing] reads Google's [AttestationStatusList] for a chain this accepts.
 */
class AttestationVerifier(private val policy: AttestationPolicy) {
    companion object {
        /** The OID of the key description extension. */
        const val KEY_DESCRIPTION_OID = "1.3.6.1.4.1.11129.2.1.17"
        private const val MAX_CHAIN = 10

        private const val LEVEL_TEE = 1
        private const val LEVEL_STRONGBOX = 2
        private const val INDEX_ATTESTATION_LEVEL = 1
        private const val INDEX_KEYMINT_LEVEL = 3
        private const val INDEX_CHALLENGE = 4
        private const val INDEX_SOFTWARE = 6
        private const val INDEX_HARDWARE = 7
        private const val DESCRIPTION_SIZE = 8

        private const val TAG_PURPOSE = 1
        private const val TAG_ALGORITHM = 2
        private const val TAG_EC_CURVE = 10
        private const val TAG_ORIGIN = 702
        private const val TAG_ROOT_OF_TRUST = 704
        private const val TAG_APPLICATION_ID = 709

        private const val PURPOSE_AGREE_KEY = 6
        private const val ALGORITHM_EC = 3
        private const val CURVE_P256 = 1
        private const val ORIGIN_GENERATED = 0
        private const val BOOT_VERIFIED = 0
        private const val ROOT_OF_TRUST_MIN_SIZE = 3

        /** The index of keyCertSign in a certificate's key usage. */
        private const val USAGE_CERT_SIGN = 5
    }

    /**
     * The verdict on [chain] (DER certificates, the key's own first) for a key that must be [publicKey] (X.509
     * encoded) and attested with [challenge]. It never throws: whatever cannot be read is unverified.
     */
    fun verify(chain: List<ByteArray>, challenge: ByteArray, publicKey: ByteArray): AttestationVerdict =
        runCatching { AttestationVerdict.Verified(check(chain, challenge, publicKey)) }.getOrElse {
            AttestationVerdict.Unverified((it as? Refusal)?.failure ?: AttestationFailure.Malformed)
        }

    private fun check(chain: List<ByteArray>, challenge: ByteArray, publicKey: ByteArray): KeyLevel {
        if (chain.isEmpty()) refuse(AttestationFailure.NoChain)
        if (chain.size > MAX_CHAIN) refuse(AttestationFailure.Malformed)
        val factory = CertificateFactory.getInstance("X.509")
        val certificates = chain.map { factory.generateCertificate(it.inputStream()) as X509Certificate }
        checkChain(certificates)
        val leaf = certificates.first()
        val attested = leaf.publicKey as? ECPublicKey ?: refuse(AttestationFailure.WrongKeyUse)
        val offered = LinkCrypto.decodePublicKey(publicKey)
        if (attested.w != offered.w || !LinkCrypto.isOnP256(attested)) refuse(AttestationFailure.KeyMismatch)
        val extension = leaf.getExtensionValue(KEY_DESCRIPTION_OID) ?: refuse(AttestationFailure.NoAttestation)
        val description = ASN1Sequence.getInstance(ASN1OctetString.getInstance(extension).octets)
        if (description.size() < DESCRIPTION_SIZE) refuse(AttestationFailure.Malformed)
        val attestedChallenge = ASN1OctetString.getInstance(description.getObjectAt(INDEX_CHALLENGE)).octets
        if (!LinkCrypto.isEqual(attestedChallenge, challenge)) refuse(AttestationFailure.WrongChallenge)
        val attestationLevel = level(description.getObjectAt(INDEX_ATTESTATION_LEVEL))
        val keyLevel = level(description.getObjectAt(INDEX_KEYMINT_LEVEL))
        if (attestationLevel == null || keyLevel == null) refuse(AttestationFailure.SoftwareKey)
        val hardware = authorizations(description.getObjectAt(INDEX_HARDWARE))
        checkKeyUse(hardware)
        checkBoot(hardware[TAG_ROOT_OF_TRUST])
        checkApp(authorizations(description.getObjectAt(INDEX_SOFTWARE))[TAG_APPLICATION_ID])
        return keyLevel
    }

    private fun checkChain(certificates: List<X509Certificate>) {
        val now = Date(policy.nowMs())
        certificates.forEachIndexed { index, certificate ->
            val issuer = certificates.getOrElse(index + 1) { certificate }
            runCatching {
                certificate.checkValidity(now)
                certificate.verify(issuer.publicKey)
            }.getOrElse { refuse(AttestationFailure.BrokenChain) }
            if (index == 0) return@forEachIndexed
            val isAuthority = certificate.basicConstraints >= 0
            val maySign = certificate.keyUsage?.getOrNull(USAGE_CERT_SIGN) != false
            val hasRecord = certificate.getExtensionValue(KEY_DESCRIPTION_OID) != null
            if (!isAuthority || !maySign || hasRecord) refuse(AttestationFailure.BrokenChain)
        }
        val root = LinkCrypto.sha256(certificates.last().publicKey.encoded).toHex()
        if (root !in policy.trustedRoots) refuse(AttestationFailure.UntrustedRoot)
    }

    private fun checkKeyUse(hardware: Map<Int, ASN1Primitive>) {
        val purposes = hardware[TAG_PURPOSE]?.let { set -> ASN1Set.getInstance(set).map { it.int() }.toSet() }
        val isAgreementOnly = purposes == setOf(PURPOSE_AGREE_KEY)
        val isP256 = hardware[TAG_ALGORITHM]?.int() == ALGORITHM_EC && hardware[TAG_EC_CURVE]?.int() == CURVE_P256
        val isGenerated = hardware[TAG_ORIGIN]?.int() == ORIGIN_GENERATED
        if (!isAgreementOnly || !isP256 || !isGenerated) refuse(AttestationFailure.WrongKeyUse)
    }

    private fun checkBoot(rootOfTrust: ASN1Primitive?) {
        val fields = rootOfTrust?.let(ASN1Sequence::getInstance) ?: refuse(AttestationFailure.UnverifiedBoot)
        if (fields.size() < ROOT_OF_TRUST_MIN_SIZE) refuse(AttestationFailure.UnverifiedBoot)
        val isLocked = ASN1Boolean.getInstance(fields.getObjectAt(1)).isTrue
        val state = ASN1Enumerated.getInstance(fields.getObjectAt(2)).intValueExact()
        if (!isLocked || state != BOOT_VERIFIED) refuse(AttestationFailure.UnverifiedBoot)
    }

    private fun checkApp(applicationId: ASN1Primitive?) {
        val encoded = applicationId?.let { ASN1OctetString.getInstance(it).octets }
            ?: refuse(AttestationFailure.WrongApp)
        val fields = ASN1Sequence.getInstance(encoded)
        val packages = ASN1Set.getInstance(fields.getObjectAt(0)).map {
            ASN1OctetString.getInstance(ASN1Sequence.getInstance(it).getObjectAt(0)).octets.decodeToString()
        }
        val digests = ASN1Set.getInstance(fields.getObjectAt(1)).map { ASN1OctetString.getInstance(it).octets.toHex() }
        val isApp = packages == listOf(policy.packageName)
        val isSigner = digests.isNotEmpty() && digests.all { it in policy.signingDigests }
        if (!isApp || !isSigner) refuse(AttestationFailure.WrongApp)
    }

    private fun level(value: ASN1Encodable): KeyLevel? = when (ASN1Enumerated.getInstance(value).intValueExact()) {
        LEVEL_TEE -> KeyLevel.TrustedEnvironment
        LEVEL_STRONGBOX -> KeyLevel.StrongBox
        else -> null
    }

    private fun authorizations(list: ASN1Encodable): Map<Int, ASN1Primitive> =
        ASN1Sequence.getInstance(list).associate {
            val tagged = ASN1TaggedObject.getInstance(it)
            tagged.tagNo to tagged.explicitBaseObject.toASN1Primitive()
        }

    private fun ASN1Encodable.int(): Int = ASN1Integer.getInstance(this).intValueExact()

    private fun refuse(failure: AttestationFailure): Nothing = throw Refusal(failure)

    private class Refusal(val failure: AttestationFailure) : Exception()
}
