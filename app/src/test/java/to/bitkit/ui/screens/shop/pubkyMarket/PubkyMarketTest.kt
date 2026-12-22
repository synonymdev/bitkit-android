package to.bitkit.ui.screens.shop.pubkyMarket

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.env.Env
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class PubkyMarketTest : BaseUnitTest() {

    @Test
    fun `url opens the whole market without a category`() {
        assertEquals(Env.PUBKY_MARKET_URL, pubkyMarketUrl(null, Env.PUBKY_MARKET_URL))
        assertEquals(Env.PUBKY_MARKET_URL, pubkyMarketUrl(" ", Env.PUBKY_MARKET_URL))
    }

    @Test
    fun `url adds the category`() {
        assertEquals(
            "${Env.PUBKY_MARKET_STAGING_URL}?category=books-media",
            pubkyMarketUrl("books-media", Env.PUBKY_MARKET_STAGING_URL),
        )
    }

    @Test
    fun `opens the market in a browser tab`() {
        val context = mock<Context>()

        openPubkyMarket(context, "electronics")

        val intent = argumentCaptor<Intent>()
        verify(context).startActivity(intent.capture(), anyOrNull())
        assertEquals(Intent.ACTION_VIEW, intent.firstValue.action)
        assertEquals(pubkyMarketUrl("electronics"), intent.firstValue.dataString)
    }

    @Test
    fun `missing browser does not crash`() {
        val context = mock<Context>()
        whenever(context.startActivity(any(), anyOrNull())).doThrow(ActivityNotFoundException())

        openPubkyMarket(context, null)
    }
}
