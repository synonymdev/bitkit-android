package to.bitkit.wearlink

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.math.BigInteger
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * Google's attestation status list: the serial numbers of the attestation certificates Google has revoked or
 * suspended, most of them keys that leaked from a device and can attest anything. A chain that passes
 * [AttestationVerifier] with one of these in it proves nothing, so the phone reads the list before it sends a wallet.
 *
 * The list is public and the same for everyone: reading it sends nothing about the user, the wallet or the watch.
 */
class AttestationStatusList private constructor(private val entries: Map<String, Status>) {
    enum class Status {
        Revoked,
        Suspended,

        /** Listed with a status this version does not know; refused like the others. */
        Unknown,
    }

    companion object {
        /** Where Google publishes the list, as JSON. */
        const val URL = "https://android.googleapis.com/attestation/status"

        /** No list is read beyond this size; today's is a quarter of a megabyte. */
        const val MAX_BYTES = 8 * 1024 * 1024

        private const val HEX_RADIX = 16

        /**
         * Reads the list as Google publishes it, from the [body] of the response: `entries`, keyed by a
         * certificate's serial number in hexadecimal, each with a `status`. Fails with [LinkError.Malformed] for
         * anything else, or beyond [MAX_BYTES], so a response that is not the list is never taken for an empty one.
         */
        fun parse(body: ByteArray): AttestationStatusList {
            if (body.size > MAX_BYTES) throw LinkError.Malformed()
            val entries = runCatching {
                val json = body.decodeToString(throwOnInvalidSequence = true)
                val listed = linkJson.parseToJsonElement(json).jsonObject.getValue("entries").jsonObject
                listed.entries.associate { (serial, entry) -> key(serial) to status(entry as? JsonObject) }
            }.getOrElse { throw LinkError.Malformed(it) }
            return AttestationStatusList(entries)
        }

        private fun key(serial: String): String = serial.lowercase().trimStart('0')

        private fun status(entry: JsonObject?): Status = when ((entry?.get("status") as? JsonPrimitive)?.content) {
            "REVOKED" -> Status.Revoked
            "SUSPENDED" -> Status.Suspended
            else -> Status.Unknown
        }
    }

    /** The status of the certificate with [serial], or null when it is not listed. */
    fun status(serial: BigInteger): Status? = entries[serial.toString(HEX_RADIX)]

    /**
     * Whether any certificate of [chain] (DER certificates) is listed, whatever its status. A chain that cannot be
     * read counts as listed.
     */
    fun lists(chain: List<ByteArray>): Boolean = runCatching {
        val factory = CertificateFactory.getInstance("X.509")
        chain.any { status((factory.generateCertificate(it.inputStream()) as X509Certificate).serialNumber) != null }
    }.getOrDefault(true)
}
