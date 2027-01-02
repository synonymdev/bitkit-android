package to.bitkit.ext

import org.junit.Test
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BitcoinAddressTest : BaseUnitTest() {

    @Test
    fun `the case of an address counts except in a segwit or taproot one`() {
        listOf("bc1q", "bc1p", "tb1q", "bcrt1p").forEach {
            assertTrue("${it}address".isSameAddress("${it}address".uppercase()), it)
        }
        listOf("1", "3", "m", "2").forEach { assertFalse("${it}Address".isSameAddress("${it}address"), it) }
        assertFalse("bc1qaddress".isSameAddress("bc1qother"))
        assertFalse(null.isSameAddress("bc1qaddress"))
        assertFalse("bc1qaddress".isSameAddress(null))
        assertFalse(null.isSameAddress(null))
    }
}
