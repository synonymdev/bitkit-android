package to.bitkit.models

import android.net.Uri
import androidx.core.net.toUri
import java.util.Locale

object PubkyContactLink {
    private const val SCHEME_PREFIX = "bitkit:"

    fun matches(uri: Uri): Boolean =
        uri.scheme.equals("bitkit", ignoreCase = true) && uri.host.equals("contact", ignoreCase = true)

    fun publicKey(uri: Uri): String? {
        if (!matches(uri)) return null
        if (!uri.encodedAuthority.equals("contact", ignoreCase = true) ||
            !uri.path.isNullOrEmpty() || uri.fragment != null
        ) {
            return null
        }
        if (uri.queryParameterNames != setOf("pubky") || uri.encodedQuery.orEmpty().contains('&')) return null
        val key = uri.getQueryParameters("pubky").singleOrNull()
            ?.takeIf { it.length <= PubkyPublicKeyFormat.maximumInputLength } ?: return null

        return PubkyPublicKeyFormat.canonicalized(key)
    }

    /**
     * What a key field keeps of [input]: a link resolved to its key or kept whole, else the key input bounded. Input
     * longer than a key ends in "…", so that a key with extra text never turns into that key. Whitespace stays, so
     * that text typed after it never joins the key.
     */
    fun boundedKeyOrLink(input: String): String {
        val trimmed = input.trim()
        if (trimmed.startsWith(SCHEME_PREFIX, ignoreCase = true)) return publicKeyOrInput(input)
        if (trimmed.length <= PubkyPublicKeyFormat.maximumInputLength) return input.lowercase(Locale.US)
        return "${PubkyPublicKeyFormat.bounded(trimmed)}…"
    }

    /** The key a contact link names, else [input] as given, for flows that take a key or a link. */
    fun publicKeyOrInput(input: String): String {
        val uri = input.trim().toUri()
        return if (matches(uri)) publicKey(uri) ?: input else input
    }
}
