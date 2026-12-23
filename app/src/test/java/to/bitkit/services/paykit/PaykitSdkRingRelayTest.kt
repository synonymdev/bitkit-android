package to.bitkit.services.paykit

import org.junit.Test
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertFailsWith

class PaykitSdkRingRelayTest : BaseUnitTest() {
    private class ConfigureError : AppError()

    private val sut = PaykitSdkRingRelay { throw ConfigureError() }

    @Test
    fun `bitkit core is set up before it asks for or revokes a grant`() = test {
        assertFailsWith<ConfigureError> { sut.startGrant("/pub/app:rw", "bitkit.to", null, null) }
        assertFailsWith<ConfigureError> { sut.awaitGrant("request") }
        assertFailsWith<ConfigureError> { sut.revoke("session", "bitkit.to") }
    }
}
