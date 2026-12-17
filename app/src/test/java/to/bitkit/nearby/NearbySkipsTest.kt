package to.bitkit.nearby

import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NearbySkipsTest {
    @Test
    fun `skips a device until its deadline, across scanners`() {
        NearbySkips.skip("AA:BB", untilMillis = 10_000)

        assertTrue(NearbySkips.isSkipped("AA:BB", nowMillis = 9_999))
        assertFalse(NearbySkips.isSkipped("AA:BB", nowMillis = 10_000))
        assertFalse(NearbySkips.isSkipped("CC:DD", nowMillis = 0))
    }
}
