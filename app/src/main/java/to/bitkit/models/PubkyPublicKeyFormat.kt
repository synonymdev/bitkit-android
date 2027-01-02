package to.bitkit.models

import to.bitkit.ext.ellipsisMiddle
import java.util.Locale

object PubkyPublicKeyFormat {
    /** Z-base-32 characters ordered by their five-bit values. */
    private const val zBase32Alphabet = "ybndrfg8ejkmcpqxot1uwisza345h769"

    /** Mask for the only data bit in the final symbol of a 32-byte key. */
    private const val zBase32FinalSymbolDataMask = 0b10000

    /** Z-base-32 characters in a raw 32-byte key. */
    private const val rawKeyLength = 52

    private const val pubkyPrefix = "pubky"
    private const val KEY_BYTES = 32
    private const val SYMBOL_BITS = 5
    private const val SYMBOL_MASK = 0b11111
    private const val BYTE_MASK = 0xff
    private const val displayEdgeLength = 4
    private const val redactedLength = 16
    const val maximumInputLength = 57

    fun bounded(input: String): String {
        return input
            .trim()
            .lowercase(Locale.US)
            .take(maximumInputLength)
    }

    fun normalized(input: String): String? {
        // Longer input is no key, never a key with extra text cut off.
        if (input.trim().length > maximumInputLength) return null
        val trimmed = bounded(input)
        // At any length, or a prefixed key cut to the length of a bare one reads as another key. This also refuses the
        // rare bare key that starts with the same letters, which still works with the prefix.
        val rawKey = trimmed.removePrefix(pubkyPrefix)
        if (rawKey.length != rawKeyLength || rawKey.any { it !in zBase32Alphabet }) return null
        return pubkyPrefix + rawKey
    }

    fun canonicalized(input: String): String? {
        val publicKey = normalized(input) ?: return null
        val lastCharacterValue = zBase32Alphabet.indexOf(publicKey.last())
        val canonicalLastCharacter = zBase32Alphabet[lastCharacterValue and zBase32FinalSymbolDataMask]
        return publicKey.dropLast(1) + canonicalLastCharacter
    }

    /** The 32 key bytes of [publicKey], as Paykit takes an identity; null when it is no Pubky key. */
    fun toBytes(publicKey: String): ByteArray? {
        val rawKey = canonicalized(publicKey)?.removePrefix(pubkyPrefix) ?: return null
        val bytes = ByteArray(KEY_BYTES)
        var buffer = 0
        var bits = 0
        var index = 0
        for (character in rawKey) {
            buffer = (buffer shl SYMBOL_BITS) or zBase32Alphabet.indexOf(character)
            bits += SYMBOL_BITS
            if (bits >= Byte.SIZE_BITS) {
                bits -= Byte.SIZE_BITS
                if (index < KEY_BYTES) bytes[index++] = (buffer shr bits).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        return bytes
    }

    /** The Pubky key of the 32 identity bytes Paykit returns; null for any other length. */
    fun fromBytes(bytes: ByteArray): String? {
        return if (bytes.size == KEY_BYTES) pubkyPrefix + zBase32(bytes) else null
    }

    /** [bytes] in z-base-32, as Pubky writes a key and Paykit the ID of an app. */
    fun zBase32(bytes: ByteArray): String {
        val encoded = StringBuilder(rawKeyLength)
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl Byte.SIZE_BITS) or (byte.toInt() and BYTE_MASK)
            bits += Byte.SIZE_BITS
            while (bits >= SYMBOL_BITS) {
                bits -= SYMBOL_BITS
                encoded.append(zBase32Alphabet[(buffer shr bits) and SYMBOL_MASK])
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        if (bits > 0) encoded.append(zBase32Alphabet[(buffer shl (SYMBOL_BITS - bits)) and SYMBOL_MASK])
        return encoded.toString()
    }

    /** Whether both name the same key, whatever case, prefix or unused final-symbol bits each was written with. */
    fun matches(lhs: String?, rhs: String?): Boolean {
        val canonicalLhs = lhs?.let(::canonicalized) ?: return false
        val canonicalRhs = rhs?.let(::canonicalized) ?: return false
        return canonicalLhs == canonicalRhs
    }

    fun display(input: String): String {
        val rawKey = bounded(input).removePrefix(pubkyPrefix)
        return if (rawKey.length > displayEdgeLength * 2) {
            "${rawKey.take(displayEdgeLength)}...${rawKey.takeLast(displayEdgeLength)}"
        } else {
            rawKey
        }
    }

    fun redacted(input: String): String {
        val normalizedInput = normalized(input) ?: input.trim()
        return normalizedInput.ellipsisMiddle(redactedLength)
    }
}
