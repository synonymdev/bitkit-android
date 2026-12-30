package to.bitkit.ui.shared.toast

import app.cash.turbine.test
import org.junit.Test
import to.bitkit.data.WalletSessionEnded
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals

class ToastEventBusTest : BaseUnitTest() {
    @Test
    fun `work that failed only because its wallet was wiped shows no error`() = test {
        ToastEventBus.events.test {
            ToastEventBus.send(WalletSessionEnded())
            ToastEventBus.send(AppError("other"))

            assertEquals("other", awaitItem().description)
        }
    }
}
