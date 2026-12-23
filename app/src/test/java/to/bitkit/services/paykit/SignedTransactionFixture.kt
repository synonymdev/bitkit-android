package to.bitkit.services.paykit

import to.bitkit.utils.SignedTransactionId

/** A signed transaction with one input that pays [outputs], each a script in hex and its sats. */
internal fun signedTransaction(vararg outputs: Pair<String, ULong>): PaykitSignedTransaction {
    val paid = outputs.joinToString("") { (script, sats) ->
        sats.toLittleEndianHex() + (script.length / 2).toByte().toHexString() + script
    }
    val input = "11".repeat(32) + "00000000" + "00" + "ffffffff"
    val bytes = "02000000" + "01" + input + outputs.size.toByte().toHexString() + paid + "00000000"
    return PaykitSignedTransaction(SignedTransactionId.fromHex(bytes), bytes, feeSats = 200uL)
}

private fun ULong.toLittleEndianHex(): String =
    ByteArray(8) { (this shr (8 * it)).toByte() }.toHexString()
