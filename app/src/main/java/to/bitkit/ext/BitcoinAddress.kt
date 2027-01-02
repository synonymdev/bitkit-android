package to.bitkit.ext

private val BECH32_PREFIXES = listOf("bc1", "tb1", "bcrt1")

/** This address as it can be compared: the case says nothing in a SegWit or Taproot address. */
fun String.comparableAddress(): String =
    lowercase().takeIf { lower -> BECH32_PREFIXES.any { lower.startsWith(it) } } ?: this

/** Whether both are there and stand for the same address. */
fun String?.isSameAddress(other: String?): Boolean =
    this != null && comparableAddress() == other?.comparableAddress()
