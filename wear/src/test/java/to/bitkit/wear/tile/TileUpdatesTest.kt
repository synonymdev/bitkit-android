package to.bitkit.wear.tile

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test
import to.bitkit.wear.data.WatchSettings
import to.bitkit.wear.models.BitcoinDisplayUnit
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TileUpdatesTest {
    @Test
    fun `a settings read that fails draws the tile in the default unit instead of failing`() = runTest {
        val errors = mutableListOf<Throwable>()
        val settings = flow<WatchSettings> {
            emit(WatchSettings(displayUnit = BitcoinDisplayUnit.CLASSIC))
            throw IOException("disk")
        }

        val units = settings.displayUnits { errors += it }.toList()

        assertEquals(listOf(BitcoinDisplayUnit.CLASSIC, BitcoinDisplayUnit.MODERN), units)
        assertIs<IOException>(errors.single())
    }

    @Test
    fun `each read's unit is followed once while the settings read fine`() = runTest {
        val settings = flowOf(
            WatchSettings(displayUnit = BitcoinDisplayUnit.MODERN),
            WatchSettings(displayUnit = BitcoinDisplayUnit.MODERN),
            WatchSettings(displayUnit = BitcoinDisplayUnit.CLASSIC),
        )

        val units = settings.displayUnits { error("no error expected") }.toList()

        assertEquals(listOf(BitcoinDisplayUnit.MODERN, BitcoinDisplayUnit.CLASSIC), units)
    }
}
