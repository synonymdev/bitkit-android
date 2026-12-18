// Copied from app/src/main/java/to/bitkit/nfc/NfcPaymentUri.kt; keep both in sync.
package to.bitkit.wear.nfc

private val URI_SCHEMES = listOf("bitcoin:", "lightning:", "ethereum:", "lnurlp:", "lnurlw:", "lnurlc:")
private val LIGHTNING_PREFIXES = listOf("lnbc", "lntb", "lntbs", "lnbcrt", "lnsb", "lno1", "lnurl")

/**
 * Turns a receive request into the URI written to an NFC tag.
 *
 * A tag needs a scheme for other wallets (and Android's tag dispatch) to recognise the request,
 * so a bare BOLT11 invoice, offer or LNURL gets `lightning:` and a bare address gets `bitcoin:`.
 * Requests that already carry a payment scheme are returned unchanged.
 */
fun nfcPaymentUri(request: String?): String? {
    val trimmed = request?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val lowercase = trimmed.lowercase()
    return when {
        URI_SCHEMES.any { lowercase.startsWith(it) } -> trimmed
        LIGHTNING_PREFIXES.any { lowercase.startsWith(it) } -> "lightning:$trimmed"
        else -> "bitcoin:$trimmed"
    }
}

private const val BITCOIN_WITHOUT_ADDRESS = "bitcoin:?"
private const val REQUIRED_PARAM_PREFIX = "req-"
private const val BITCOIN_SCHEME = "bitcoin:"
private const val DEEPLINK_SCHEME = "bitkit://"
private const val LIGHTNING_SCHEME = "lightning:"
private val DECODER_WRAPPERS = listOf("lightning:", "lnurl:", "lnurlw:", "lnurlc:", "lnurlp:")

/**
 * Whether [uri] is a `bitcoin:` URI with a required (`req-`) BIP 321 parameter. No Bitkit flow fulfils one, and
 * bitkit-core refuses it as well; a request read from a nearby device or a tag with one is refused before decoding, so
 * it is not offered or opened at all. Other schemes, such as an LNURL-pay URL, keep their own query untouched.
 */
fun hasRequiredParam(uri: String): Boolean {
    val decoded = decoderInput(uri)
    if (!decoded.startsWith(BITCOIN_SCHEME, ignoreCase = true)) return false
    return decoded.substringAfter('?', missingDelimiterValue = "")
        .split('&')
        .any { it.substringBefore('=').lowercase().startsWith(REQUIRED_PARAM_PREFIX) }
}

/**
 * Whether the scanner refuses [uri]: one bitkit-core reads as a `bitcoin:` URI only through its LNURL fallback
 * ([reachesLnurlFallback]). bitkit-core checks a `bitcoin:` URI without an address itself, its amount included.
 */
fun isRefusedScan(uri: String): Boolean = reachesLnurlFallback(uri)

/**
 * The text bitkit-core's decoder reads the request type from, given [text] as passed to it: it trims, drops one
 * `lightning:` without trimming again, and while the rest starts with `bitkit://` deletes every `bitkit://` and
 * starts over.
 */
internal fun decoderDispatchInput(text: String): String {
    var value = text.coreTrim()
    if (value.startsWith(LIGHTNING_SCHEME, ignoreCase = true)) value = value.substring(LIGHTNING_SCHEME.length)
    return if (value.startsWith(DEEPLINK_SCHEME)) decoderDispatchInput(value.replace(DEEPLINK_SCHEME, "")) else value
}

/**
 * Whether bitkit-core reads [text], as passed to its decoder, as a `bitcoin:` URI only through its LNURL fallback,
 * which resolves the URI's LNURL over the network and drops its other fields. A space after a wrapper does it, as in
 * `lightning: bitcoin:…?lightning=lnurl…`.
 */
fun reachesLnurlFallback(text: String): Boolean {
    val input = decoderDispatchInput(text)
    return !input.startsWith(BITCOIN_SCHEME, ignoreCase = true) &&
        input.coreTrim().startsWith(BITCOIN_SCHEME, ignoreCase = true)
}

/** Whether [uri], as the decoder receives it, is a `bitcoin:` URI without an address. */
fun isAddresslessRequest(uri: String): Boolean =
    decoderInput(uri).startsWith(BITCOIN_WITHOUT_ADDRESS, ignoreCase = true)

/** [uri] as the decoder receives it, with every wrapper it strips removed. */
internal fun decoderInput(uri: String): String {
    var decoded = uri.coreTrim()
    while (true) {
        val wrapper = DECODER_WRAPPERS.firstOrNull { decoded.startsWith(it, ignoreCase = true) }
        decoded = when {
            wrapper != null -> decoded.substring(wrapper.length).coreTrim()
            decoded.startsWith(DEEPLINK_SCHEME) -> decoded.replace(DEEPLINK_SCHEME, "").coreTrim()
            else -> break
        }
    }
    return decoded
}

/** Trims like the decoder's Rust `trim()`, which also removes U+0085 (NEL) that Kotlin's `trim()` keeps. */
private fun String.coreTrim() = trim { it.isWhitespace() || it == '\u0085' }

/** The request to hand to the scanner for [text] read from an NFC tag, or null when it is refused. */
fun nfcPaymentRequest(text: String): String? = text.trim().takeUnless(::hasRequiredParam)
