package to.bitkit.ui.screens.shop.pubkyMarket

import android.net.Uri
import android.webkit.HttpAuthHandler
import android.webkit.WebResourceRequest
import androidx.core.net.toUri
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.env.Env
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PubkyMarketWebViewClientTest : BaseUnitTest() {

    private val opened = mutableListOf<Uri>()
    private val appLinks = mutableListOf<String>()

    private fun client(
        stagingHost: String? = STAGING_HOST,
        stagingAuth: String? = "user:pa:ss",
    ) = PubkyMarketWebViewClient(
        onLoadingStateChanged = {},
        onError = {},
        onOpenExternal = { opened += it },
        onAppLink = { appLinks += it },
        stagingHost = stagingHost,
        stagingAuth = stagingAuth,
    )

    @Test
    fun `main-frame Pubky App navigation stays in the web view`() {
        val sut = client()

        assertFalse(sut.shouldOverrideUrlLoading(null, request("https://staging.pubky.app/shop/cart")))
        assertFalse(sut.shouldOverrideUrlLoading(null, request("https://pubky.app/shop")))
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `main-frame navigation off the Pubky App opens in the browser`() {
        val sut = client()

        assertTrue(sut.shouldOverrideUrlLoading(null, request("https://example.com/listing")))
        assertEquals(listOf("https://example.com/listing".toUri()), opened)
    }

    @Test
    fun `lookalike host is not treated as the Pubky App`() {
        val sut = client()

        assertTrue(sut.shouldOverrideUrlLoading(null, request("https://pubky.app.evil.example/shop")))
        assertEquals(1, opened.size)
    }

    @Test
    fun `subframe navigation off the Pubky App is left to the page`() {
        val sut = client()

        assertFalse(sut.shouldOverrideUrlLoading(null, request("https://example.com/frame", isForMainFrame = false)))
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `app links from any frame are handed to Bitkit`() {
        val sut = client()
        val auth = "pubkyauth:///?relay=https://relay.example&secret=abc"

        assertTrue(sut.shouldOverrideUrlLoading(null, request(auth, isForMainFrame = false)))
        assertEquals(listOf(auth), appLinks)
    }

    @Test
    fun `staging challenge is answered with the configured credentials`() {
        val handler = mock<HttpAuthHandler>()

        client().onReceivedHttpAuthRequest(null, handler, STAGING_HOST, "pubky-stag")

        verify(handler).proceed("user", "pa:ss")
    }

    @Test
    fun `staging challenge is cancelled without credentials`() {
        val handler = mock<HttpAuthHandler>()

        client(stagingAuth = null).onReceivedHttpAuthRequest(null, handler, STAGING_HOST, "pubky-stag")

        verify(handler).cancel()
        verify(handler, never()).proceed(any(), any())
    }

    @Test
    fun `challenge from another host is cancelled`() {
        val handler = mock<HttpAuthHandler>()

        client().onReceivedHttpAuthRequest(null, handler, "evil.example", "pubky-stag")

        verify(handler).cancel()
        verify(handler, never()).proceed(any(), any())
    }

    @Test
    fun `challenge is cancelled on production`() {
        val handler = mock<HttpAuthHandler>()

        client(stagingHost = null).onReceivedHttpAuthRequest(null, handler, STAGING_HOST, "pubky-stag")

        verify(handler).cancel()
    }

    @Test
    fun `rejected credentials stop being sent`() {
        val sut = client()
        val handler = mock<HttpAuthHandler>()

        repeat(3) { sut.onReceivedHttpAuthRequest(null, handler, STAGING_HOST, "pubky-stag") }

        verify(handler, times(2)).proceed("user", "pa:ss")
        verify(handler).cancel()
    }

    @Test
    fun `market url adds the category`() {
        assertEquals("https://pubky.app/shop", pubkyMarketUrl(null, baseUrl = Env.PUBKY_MARKET_URL))
        assertEquals(
            "https://pubky.app/shop?category=books-media",
            pubkyMarketUrl("books-media", baseUrl = Env.PUBKY_MARKET_URL),
        )
    }

    @Test
    fun `staging host is only set for the staging market`() {
        assertEquals(STAGING_HOST, pubkyMarketStagingHost(Env.PUBKY_MARKET_STAGING_URL))
        assertNull(pubkyMarketStagingHost(Env.PUBKY_MARKET_URL))
    }

    @Test
    fun `basic auth splits on the first colon`() {
        assertEquals(BasicAuthCredentials("user", "pa:ss"), parseBasicAuth("user:pa:ss"))
        assertNull(parseBasicAuth(":secret"))
        assertNull(parseBasicAuth("nocolon"))
        assertNull(parseBasicAuth(null))
    }

    private fun request(url: String, isForMainFrame: Boolean = true): WebResourceRequest {
        val request = mock<WebResourceRequest>()
        whenever(request.isForMainFrame).thenReturn(isForMainFrame)
        whenever(request.url).thenReturn(url.toUri())
        return request
    }

    private companion object {
        const val STAGING_HOST = "staging.pubky.app"
    }
}
