package to.bitkit.wearlink

import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.util.Date

/**
 * Builds key attestation chains as a watch's Keystore would, signed by a test root, with every field a test may
 * want to get wrong.
 */
class TestAttestation(
    private val nowMs: Long = NOW_MS,
    val root: KeyPair = LinkCrypto.generateKeyPair(SecureRandom()),
) {
    companion object {
        const val NOW_MS = 1_800_000_000_000L
        const val PACKAGE = "to.bitkit.dev"
        val DIGEST = ByteArray(32) { 7 }
        private const val DAY_MS = 86_400_000L
        private const val PURPOSE_SIGN = 2
        const val PURPOSE_AGREE = 6
        val SIGNING_PURPOSES = setOf(PURPOSE_SIGN)
    }

    private val intermediate = LinkCrypto.generateKeyPair(SecureRandom())
    private var serial = 1L

    val policy = AttestationPolicy(
        packageName = PACKAGE,
        signingDigests = setOf(DIGEST.toHex()),
        trustedRoots = setOf(LinkCrypto.sha256(root.public.encoded).toHex()),
        nowMs = { nowMs },
    )

    @Suppress("LongParameterList")
    fun chain(
        key: PublicKey,
        challenge: ByteArray,
        level: Int = 1,
        purposes: Set<Int> = setOf(PURPOSE_AGREE),
        packageName: String = PACKAGE,
        digest: ByteArray = DIGEST,
        isLocked: Boolean = true,
        bootState: Int = 0,
        origin: Int = 0,
        hasRecord: Boolean = true,
        leafNotAfterMs: Long = nowMs + DAY_MS,
    ): List<ByteArray> {
        val record = description(challenge, level, purposes, packageName, digest, isLocked, bootState, origin)
        val leaf = certificate(
            "leaf",
            key,
            "intermediate",
            intermediate.private,
            isAuthority = false,
            record = record.takeIf { hasRecord },
            notAfterMs = leafNotAfterMs,
        )
        return listOf(leaf) + authorities()
    }

    /**
     * The intermediate and root certificates, as the end of every chain. [intermediateUsage] is the intermediate's
     * key usage, or null for a certificate that names none.
     */
    fun authorities(intermediateUsage: Int? = null): List<ByteArray> = listOf(
        certificate(
            "intermediate",
            intermediate.public,
            "root",
            root.private,
            isAuthority = true,
            keyUsage = intermediateUsage,
        ),
        certificate("root", root.public, "root", root.private, isAuthority = true),
    )

    /** A certificate for [key] signed by [signer], named as issued by [issuer]. */
    @Suppress("LongParameterList")
    fun certificate(
        subject: String,
        key: PublicKey,
        issuer: String,
        signer: PrivateKey,
        isAuthority: Boolean,
        record: ASN1Encodable? = null,
        notAfterMs: Long = nowMs + DAY_MS,
        keyUsage: Int? = null,
    ): ByteArray {
        val builder = JcaX509v3CertificateBuilder(
            X500Name("CN=$issuer"),
            BigInteger.valueOf(serial++),
            Date(nowMs - DAY_MS),
            Date(notAfterMs),
            X500Name("CN=$subject"),
            key,
        )
        if (isAuthority) builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        keyUsage?.let { builder.addExtension(Extension.keyUsage, true, KeyUsage(it)) }
        record?.let {
            builder.addExtension(ASN1ObjectIdentifier(AttestationVerifier.KEY_DESCRIPTION_OID), false, it)
        }
        return builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(signer)).encoded
    }

    @Suppress("LongParameterList", "MagicNumber")
    fun description(
        challenge: ByteArray,
        level: Int = 1,
        purposes: Set<Int> = setOf(PURPOSE_AGREE),
        packageName: String = PACKAGE,
        digest: ByteArray = DIGEST,
        isLocked: Boolean = true,
        bootState: Int = 0,
        origin: Int = 0,
    ): ASN1Encodable {
        val applicationId = DERSequence(
            arrayOf(
                DERSet(DERSequence(arrayOf(DEROctetString(packageName.encodeToByteArray()), ASN1Integer(1)))),
                DERSet(DEROctetString(digest)),
            ),
        )
        val software = DERSequence(arrayOf<ASN1Encodable>(tag(709, DEROctetString(applicationId.encoded))))
        val rootOfTrust = DERSequence(
            arrayOf(
                DEROctetString(ByteArray(32)),
                ASN1Boolean.getInstance(isLocked),
                ASN1Enumerated(bootState),
                DEROctetString(ByteArray(32)),
            ),
        )
        val hardware = DERSequence(
            arrayOf<ASN1Encodable>(
                tag(1, DERSet(purposes.map { ASN1Integer(it.toLong()) }.toTypedArray<ASN1Encodable>())),
                tag(2, ASN1Integer(3)),
                tag(10, ASN1Integer(1)),
                tag(702, ASN1Integer(origin.toLong())),
                tag(704, rootOfTrust),
            ),
        )
        return DERSequence(
            arrayOf(
                ASN1Integer(300),
                ASN1Enumerated(level),
                ASN1Integer(300),
                ASN1Enumerated(level),
                DEROctetString(challenge),
                DEROctetString(ByteArray(0)),
                software,
                hardware,
            ),
        )
    }

    private fun tag(number: Int, value: ASN1Encodable) = DERTaggedObject(true, number, value)
}
