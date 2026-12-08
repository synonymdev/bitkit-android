package to.bitkit.repositories

import app.cash.turbine.test
import com.synonym.bitkitcore.IBtInfo
import com.synonym.bitkitcore.IBtOrder
import com.synonym.bitkitcore.IcJitEntry
import kotlinx.coroutines.CompletableDeferred
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.models.BlocktankBackupV1
import to.bitkit.services.BlocktankService
import to.bitkit.services.CoreService
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BlocktankRepoTest : BaseUnitTest() {

    private val coreService: CoreService = mock()
    private val blocktankService: BlocktankService = mock()

    private lateinit var sut: BlocktankRepo

    private val testOrder1 = mock<IBtOrder> { on { id } doReturn "order1" }

    @Before
    fun setUp() {
        whenever(coreService.blocktank).thenReturn(blocktankService)

        whenever { blocktankService.info(refresh = false) }.thenReturn(mock())
        whenever { blocktankService.info(refresh = true) }.thenReturn(mock())
        whenever { blocktankService.orders() }.thenReturn(emptyList())
        whenever { blocktankService.cjitEntries() }.thenReturn(emptyList())
    }

    private fun createSut(): BlocktankRepo {
        return BlocktankRepo(
            bgDispatcher = testDispatcher,
            coreService = coreService,
        )
    }

    @Test
    fun `refreshInfo updates state first from cache then server`() = test {
        sut = createSut()

        val cachedInfo = mock<IBtInfo>()
        val serverInfo = mock<IBtInfo>()
        whenever(coreService.blocktank.info(refresh = false)).thenReturn(cachedInfo)
        whenever(coreService.blocktank.info(refresh = true)).thenReturn(serverInfo)

        sut.blocktankState.test {
            awaitItem() // Skip initial state

            sut.refreshInfo()

            val cachedState = awaitItem()
            assertEquals(cachedInfo, cachedState.info)

            val serverState = awaitItem()
            assertEquals(serverInfo, serverState.info)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `init loads the saved orders and CJIT entries`() = test {
        val entry = mock<IcJitEntry>()
        whenever(blocktankService.orders()).thenReturn(listOf(testOrder1))
        whenever(blocktankService.cjitEntries()).thenReturn(listOf(entry))

        sut = createSut()

        assertEquals(listOf(testOrder1), sut.blocktankState.value.orders)
        assertEquals(listOf(entry), sut.blocktankState.value.cjitEntries)
        verify(blocktankService).orders()
        verify(blocktankService).cjitEntries()
    }

    @Test
    fun `getOrder returns a saved order`() = test {
        whenever(blocktankService.orders()).thenReturn(listOf(testOrder1))
        sut = createSut()

        val result = sut.getOrder("order1")

        assertEquals(testOrder1, result.getOrThrow())
    }

    @Test
    fun `getOrder reads a saved order missing from the loaded state`() = test {
        sut = createSut()
        whenever(blocktankService.orders(orderIds = listOf("order1"))).thenReturn(listOf(testOrder1))

        val result = sut.getOrder("order1")

        assertEquals(testOrder1, result.getOrThrow())
    }

    @Test
    fun `getOrder returns null for non-existent order`() = test {
        sut = createSut()
        whenever(blocktankService.orders(orderIds = listOf("nonExistentOrder"))).thenReturn(emptyList())

        val result = sut.getOrder("nonExistentOrder")

        assertNull(result.getOrThrow())
    }

    @Test
    fun `a restore during the startup load keeps the restored orders`() = test {
        val savedOrders = CompletableDeferred<List<IBtOrder>>()
        whenever(blocktankService.orders()).doSuspendableAnswer { savedOrders.await() }
        sut = createSut()

        sut.restoreFromBackup(BlocktankBackupV1(createdAt = 0L, orders = listOf(testOrder1), cjitEntries = emptyList()))
        savedOrders.complete(emptyList())

        assertEquals(listOf(testOrder1), sut.blocktankState.value.orders)
    }

    @Test
    fun `a reset during the startup load keeps the state empty`() = test {
        val savedOrders = CompletableDeferred<List<IBtOrder>>()
        whenever(blocktankService.orders()).doSuspendableAnswer { savedOrders.await() }
        sut = createSut()

        sut.resetState()
        savedOrders.complete(listOf(testOrder1))

        assertEquals(emptyList(), sut.blocktankState.value.orders)
    }

    @Test
    fun `resetState clears the orders but keeps the info`() = test {
        whenever(blocktankService.orders()).thenReturn(listOf(testOrder1))
        whenever(blocktankService.cjitEntries()).thenReturn(listOf(mock()))
        sut = createSut()
        val info = sut.blocktankState.value.info
        assertEquals(listOf(testOrder1), sut.blocktankState.value.orders)

        sut.resetState()

        assertEquals(emptyList(), sut.blocktankState.value.orders)
        assertEquals(emptyList(), sut.blocktankState.value.cjitEntries)
        assertEquals(info, sut.blocktankState.value.info)
    }

    @Test
    fun `restoreFromBackup saves and exposes the backed up orders but keeps the current info`() = test {
        sut = createSut()
        val currentInfo = sut.blocktankState.value.info
        val entry = mock<IcJitEntry>()
        val info = mock<IBtInfo>()

        val result = sut.restoreFromBackup(
            BlocktankBackupV1(createdAt = 0L, orders = listOf(testOrder1), cjitEntries = listOf(entry), info = info),
        )

        assertEquals(Unit, result.getOrThrow())
        verify(blocktankService).upsertOrderList(listOf(testOrder1))
        verify(blocktankService).upsertCjitList(listOf(entry))
        verify(blocktankService, never()).setInfo(any())
        assertEquals(listOf(testOrder1), sut.blocktankState.value.orders)
        assertEquals(currentInfo, sut.blocktankState.value.info)
    }

    @Test
    fun `restoreFromBackup still exposes the restored orders when the stored info cannot be read`() = test {
        sut = createSut()
        whenever(blocktankService.info(refresh = false)).thenThrow(IllegalStateException("db"))

        val result = sut.restoreFromBackup(
            BlocktankBackupV1(createdAt = 0L, orders = listOf(testOrder1), cjitEntries = emptyList(), info = null),
        )

        assertTrue(result.isSuccess)
        assertEquals(listOf(testOrder1), sut.blocktankState.value.orders)
    }

    @Test
    fun `restoreFromBackup fills an empty stored info with the newer info already loaded`() = test {
        sut = createSut()
        val loadedInfo = sut.blocktankState.value.info
        whenever(blocktankService.info(refresh = false)).thenReturn(null)

        sut.restoreFromBackup(
            BlocktankBackupV1(createdAt = 0L, orders = emptyList(), cjitEntries = emptyList(), info = mock()),
        )

        verify(blocktankService).setInfo(requireNotNull(loadedInfo))
        assertEquals(loadedInfo, sut.blocktankState.value.info)
    }

    @Test
    fun `restoreFromBackup prefers the stored info over the backup's`() = test {
        val storedInfo = mock<IBtInfo>()
        whenever(blocktankService.info(refresh = false)).thenReturn(null)
        whenever(blocktankService.info(refresh = true)).thenThrow(IllegalStateException("offline"))
        sut = createSut()
        whenever(blocktankService.info(refresh = false)).thenReturn(storedInfo)

        sut.restoreFromBackup(
            BlocktankBackupV1(createdAt = 0L, orders = emptyList(), cjitEntries = emptyList(), info = mock()),
        )

        verify(blocktankService, never()).setInfo(any())
        assertEquals(storedInfo, sut.blocktankState.value.info)
    }

    @Test
    fun `restoreFromBackup fills an empty info from the backup`() = test {
        whenever(blocktankService.info(refresh = false)).thenReturn(null)
        whenever(blocktankService.info(refresh = true)).thenThrow(IllegalStateException("offline"))
        sut = createSut()
        val info = mock<IBtInfo>()

        sut.restoreFromBackup(
            BlocktankBackupV1(createdAt = 0L, orders = emptyList(), cjitEntries = emptyList(), info = info)
        )

        verify(blocktankService).setInfo(info)
        assertEquals(info, sut.blocktankState.value.info)
    }
}
