package to.bitkit.utils

import to.bitkit.repositories.OnchainSendInput
import java.security.MessageDigest

/** Canonical Bitcoin txid of a consensus-encoded signed transaction, excluding witness data. */
internal object SignedTransactionId {
    fun fromHex(hex: String): String = decode(hex).txid

    fun decode(hex: String): SignedTransaction {
        require(hex.length in 20..2_000_000 && hex.length % 2 == 0)
        val bytes = hex.hexToByteArray()
        var offset = 4
        fun skip(length: Int) {
            require(length >= 0 && length <= bytes.size - offset)
            offset += length
        }
        fun compactSize(): Int {
            require(offset < bytes.size)
            val prefix = bytes[offset++].toInt() and 255
            if (prefix < 253) return prefix
            val length = when (prefix) {
                253 -> 2
                254 -> 4
                else -> 8
            }
            require(length <= bytes.size - offset)
            var value = 0uL
            repeat(length) { value = value or ((bytes[offset++].toInt() and 255).toULong() shl (8 * it)) }
            require(value <= Int.MAX_VALUE.toULong())
            return value.toInt()
        }
        val hasWitness = bytes[offset] == 0.toByte()
        if (hasWitness) {
            require(bytes[offset + 1] == 1.toByte())
            skip(2)
        }
        val baseStart = offset
        val inputCount = compactSize()
        require(inputCount > 0 && inputCount <= bytes.size / 41)
        val inputs = List(inputCount) {
            skip(36)
            val txid = bytes.copyOfRange(offset - 36, offset - 4).reversedArray().toHexString()
            val vout = (1..4).fold(0u) { value, back -> (value shl 8) or (bytes[offset - back].toUInt() and 255u) }
            skip(compactSize())
            skip(4)
            OnchainSendInput(txid, vout)
        }
        val outputCount = compactSize()
        require(outputCount > 0 && outputCount <= bytes.size / 9)
        val outputs = List(outputCount) {
            skip(8)
            val sats = (1..8).fold(0uL) { value, back -> (value shl 8) or (bytes[offset - back].toULong() and 255uL) }
            val length = compactSize()
            skip(length)
            SignedTransaction.Output(bytes.copyOfRange(offset - length, offset).toHexString(), sats)
        }
        val baseEnd = offset
        if (hasWitness) {
            repeat(inputCount) {
                val itemCount = compactSize()
                require(itemCount <= bytes.size - offset)
                repeat(itemCount) { skip(compactSize()) }
            }
        }
        val lockTimeStart = offset
        skip(4)
        require(offset == bytes.size)
        val canonical = bytes.copyOfRange(0, 4) + bytes.copyOfRange(baseStart, baseEnd) +
            bytes.copyOfRange(lockTimeStart, offset)
        val sha256 = MessageDigest.getInstance("SHA-256")
        val txid = sha256.digest(sha256.digest(canonical)).reversedArray().toHexString()
        return SignedTransaction(txid, inputs, outputs)
    }
}

internal data class SignedTransaction(
    val txid: String,
    val inputs: List<OnchainSendInput>,
    val outputs: List<Output>,
) {
    /** [script] is lowercase hex. */
    data class Output(val script: String, val sats: ULong)
}
