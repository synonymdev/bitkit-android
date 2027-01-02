package to.bitkit.models

import com.synonym.paykit.AppScope
import com.synonym.paykit.AppStandingView
import com.synonym.paykit.AppSummaryView
import org.junit.Test
import to.bitkit.models.PaykitAuthorizedApp.Kind
import to.bitkit.models.PaykitAuthorizedApp.Status
import kotlin.test.assertEquals

class PaykitAuthorizedAppTest {
    companion object {
        private const val NOW_MS = 1_000L
        private val SHOP_RIGHTS = listOf(AppScope.RequestLabel("shop-1"), AppScope.Settlements, AppScope.Contacts)
        private val WALLET_RIGHTS =
            listOf(AppScope.Pay, AppScope.Request, AppScope.ManageContacts, AppScope.Contacts, AppScope.Recovery)
    }

    @Test
    fun `an app is a service or a wallet only with exactly the rights that make it one`() {
        val cases = listOf(
            SHOP_RIGHTS to Kind.SERVICE,
            WALLET_RIGHTS to Kind.WALLET,
            SHOP_RIGHTS + AppScope.Pay to Kind.UNKNOWN,
            SHOP_RIGHTS + AppScope.Other("later") to Kind.UNKNOWN,
            WALLET_RIGHTS - AppScope.ManageContacts to Kind.UNKNOWN,
            emptyList<AppScope>() to Kind.UNKNOWN,
            null to Kind.UNKNOWN,
        )

        cases.forEach { (scopes, kind) -> assertEquals(kind, from(app(scopes = scopes)).kind, "$scopes") }
    }

    @Test
    fun `an app expires at its time, and one whose standing isn't known is still connected`() {
        val cases = listOf(
            app() to Status.CONNECTED,
            app(expiresAtMs = 1_001uL) to Status.CONNECTED,
            app(expiresAtMs = 1_000uL) to Status.EXPIRED,
            app(AppStandingView.Unknown) to Status.CONNECTED,
            app(AppStandingView.Revoking(atDispatch = false), expiresAtMs = 1uL) to Status.DISCONNECTED,
            app(AppStandingView.Removed) to Status.DISCONNECTED,
        )

        cases.forEach { (app, status) -> assertEquals(status, from(app).status, "$app") }
        assertEquals(Status.THIS_DEVICE, from(app(expiresAtMs = 1uL), isThisDevice = true).status)
    }

    private fun from(app: AppSummaryView, isThisDevice: Boolean = false) =
        PaykitAuthorizedApp.from(app, clientId = null, isThisDevice = isThisDevice, nowMs = NOW_MS)

    private fun app(
        standing: AppStandingView = AppStandingView.Listed,
        scopes: List<AppScope>? = SHOP_RIGHTS,
        expiresAtMs: ULong? = null,
    ) = AppSummaryView(byteArrayOf(7), standing, scopes, expiresAtMs, "/pub/paykit/v0/apps/07")
}
