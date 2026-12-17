package to.bitkit.wearlink

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * The link's binary layout: fixed-size integers, and every variable field behind its 4-byte length, so two different
 * lists of fields never encode to the same bytes.
 */
internal class WireWriter {
    private val out = ByteArrayOutputStream()

    fun byte(value: Int) = apply { out.write(value) }

    fun int(value: Int) = apply { out.write(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(value).array()) }

    fun long(value: Long) = apply { out.write(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(value).array()) }

    fun bool(value: Boolean) = byte(if (value) 1 else 0)

    fun fixed(value: ByteArray) = apply { out.write(value) }

    fun bytes(value: ByteArray) = apply {
        int(value.size)
        out.write(value)
    }

    fun string(value: String) = bytes(value.encodeToByteArray())

    fun list(values: List<ByteArray>) = apply {
        int(values.size)
        values.forEach(::bytes)
    }

    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Reads what [WireWriter] wrote. Every read is bounded, and anything unexpected is a [LinkError.Malformed]. */
internal class WireReader(bytes: ByteArray) {
    companion object {
        const val MAX_FIELD = 64 * 1024
        const val MAX_TEXT = 256
    }

    private val buffer = ByteBuffer.wrap(bytes)

    fun byte(): Int = guarded { buffer.get().toInt() and BYTE_MASK }

    fun int(): Int = guarded { buffer.getInt() }

    fun long(): Long = guarded { buffer.getLong() }

    fun bool(): Boolean = when (byte()) {
        0 -> false
        1 -> true
        else -> throw LinkError.Malformed()
    }

    fun fixed(size: Int): ByteArray = guarded { ByteArray(size).also { buffer.get(it) } }

    fun bytes(max: Int = MAX_FIELD): ByteArray {
        val size = int()
        if (size !in 0..max || size > buffer.remaining()) throw LinkError.Malformed()
        return fixed(size)
    }

    fun string(max: Int = MAX_TEXT): String = bytes(max).decodeToString()

    fun list(maxItems: Int, maxItemSize: Int): List<ByteArray> {
        val count = int()
        if (count !in 0..maxItems) throw LinkError.Malformed()
        return List(count) { bytes(maxItemSize) }
    }

    fun end() {
        if (buffer.hasRemaining()) throw LinkError.Malformed()
    }

    private inline fun <T> guarded(block: () -> T): T =
        runCatching(block).getOrElse { throw it as? LinkError ?: LinkError.Malformed(it) }
}

private const val BYTE_MASK = 0xff

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun String.hexToBytes(): ByteArray {
    if (length % 2 != 0 || any { it !in "0123456789abcdef" }) throw LinkError.Malformed()
    return ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(HEX_RADIX).toByte() }
}

private const val HEX_RADIX = 16
