package to.bitkit.ui.screens.shop.pubkyMarket

import android.graphics.Bitmap
import android.net.Uri
import android.webkit.HttpAuthHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import to.bitkit.env.Env
import to.bitkit.utils.Logger

/**
 * Keeps Pubky Market inside the web view, hands app links (such as `pubkyauth://`) to Bitkit,
 * opens other sites in the browser and answers the staging Basic auth challenge.
 */
class PubkyMarketWebViewClient(
    private val onLoadingStateChanged: (Boolean) -> Unit,
    private val onError: () -> Unit,
    private val onOpenExternal: (Uri) -> Unit,
    private val onAppLink: (String) -> Unit,
    private val stagingHost: String? = pubkyMarketStagingHost(),
    private val stagingAuth: String? = Env.pubkyStagingAuth,
) : WebViewClient() {
    companion object {
        private const val TAG = "PubkyMarketWebViewClient"

        /** Challenges answered per page load before giving up on rejected credentials. */
        private const val MAX_AUTH_ATTEMPTS = 2

        private val WEB_SCHEMES = setOf("http", "https")
        private val INTERNAL_SCHEMES = setOf("about", "blob", "data", "javascript")
    }

    private var authAttempts = 0

    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
        super.onPageStarted(view, url, favicon)
        onLoadingStateChanged(true)
    }

    override fun onPageFinished(view: WebView?, url: String?) {
        super.onPageFinished(view, url)
        authAttempts = 0
        onLoadingStateChanged(false)
    }

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
        val uri = request?.url ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme in INTERNAL_SCHEMES) return false
        if (scheme !in WEB_SCHEMES) {
            onAppLink(uri.toString())
            return true
        }
        if (!request.isForMainFrame || isPubkyMarketHost(uri.host)) return false
        onOpenExternal(uri)
        return true
    }

    override fun onReceivedHttpAuthRequest(
        view: WebView?,
        handler: HttpAuthHandler?,
        host: String?,
        realm: String?,
    ) {
        val credentials = parseBasicAuth(stagingAuth)
        val isStaging = stagingHost != null && host.equals(stagingHost, ignoreCase = true)
        if (!isStaging || credentials == null || authAttempts >= MAX_AUTH_ATTEMPTS) {
            Logger.warn("Cancelled HTTP auth for '$host', credentials set: '${credentials != null}'", context = TAG)
            handler?.cancel()
            return
        }
        authAttempts++
        handler?.proceed(credentials.username, credentials.password)
    }

    override fun onReceivedError(
        view: WebView?,
        request: WebResourceRequest?,
        error: WebResourceError?,
    ) {
        super.onReceivedError(view, request, error)
        Logger.warn(
            "Received error '${error?.description}', code '${error?.errorCode}', url '${request?.url}'",
            context = TAG,
        )
        onLoadingStateChanged(false)

        if (request?.isForMainFrame != true) return
        when (error?.errorCode) {
            ERROR_HOST_LOOKUP, ERROR_CONNECT, ERROR_TIMEOUT -> onError()
        }
    }
}
