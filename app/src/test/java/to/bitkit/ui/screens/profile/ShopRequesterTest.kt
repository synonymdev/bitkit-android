package to.bitkit.ui.screens.profile

import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.models.PubkyAuthShop
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShopRequesterTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a shop whose name shows nothing asks as its app id, and a request that names nobody stays without`() {
        val shop = PubkyAuthShop(appId = "3f2a0c5e7b9d1f3a5c7e9b0d2f4a9c1d", label = "shop-1", requestHash = "0a")
        val requesters = mutableListOf<String>()

        composeRule.setContent {
            requesters += PubkyAuthApprovalUiState(clientId = "shop.example", shop = shop).requester()
            requesters += PubkyAuthApprovalUiState(clientId = " \u200B\u202E", shop = shop).requester()
            requesters += PubkyAuthApprovalUiState(clientId = "").requester()
        }

        composeRule.runOnIdle { assertEquals(listOf("shop.example", "App 3f2a…9c1d", ""), requesters.take(3)) }
    }
}
