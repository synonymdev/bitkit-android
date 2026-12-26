package to.bitkit.repositories

import android.content.Context
import com.synonym.bitkitcore.AccountType
import com.synonym.bitkitcore.CompletedTransaction
import com.synonym.bitkitcore.JadeAccount
import com.synonym.bitkitcore.JadeAccountExport
import com.synonym.bitkitcore.JadeAddressVariant
import com.synonym.bitkitcore.JadeDeviceInfo
import com.synonym.bitkitcore.JadeException
import com.synonym.bitkitcore.JadeNetwork
import com.synonym.bitkitcore.JadeState
import com.synonym.bitkitcore.JadeTransportKind
import com.synonym.bitkitcore.JadeVersionInfo
import com.synonym.bitkitcore.PreActivityMetadata
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoMoreInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.HwWalletStore
import to.bitkit.env.Env
import to.bitkit.models.HwFundingAddressType
import to.bitkit.models.HwWalletVendor
import to.bitkit.models.KnownDevice
import to.bitkit.models.Network
import to.bitkit.models.TransportType
import to.bitkit.services.JadeService
import to.bitkit.services.JadeTransport
import to.bitkit.test.BaseUnitTest
import to.bitkit.utils.AppError
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class JadeRepoTest : BaseUnitTest() {

    private val context = mock<Context>()
    private val jadeService = mock<JadeService>()
    private val jadeTransport = mock<JadeTransport>()
    private val hwWalletStore = mock<HwWalletStore>()
    private val preActivityMetadataRepo = mock<PreActivityMetadataRepo>()
    private val activityRepo = mock<ActivityRepo>()
    private val paykitPaymentProofRepo = mock<PaykitPaymentProofRepo>()
    private val externalDisconnect = MutableSharedFlow<String>(extraBufferCapacity = 1)
    private val transportRestored = MutableSharedFlow<TransportType>(extraBufferCapacity = 1)

    private val usbDevice = JadeDeviceInfo(
        path = USB_PATH,
        transport = JadeTransportKind.SERIAL,
        name = "Jade",
        serialNumber = null,
    )

    /** The same Jade as [knownUsb], seen after a reboot gave it a fresh Bluetooth address. */
    private val readvertisedBle = JadeDeviceInfo(
        path = "ble:56:C4:BF:B3:9E:75",
        transport = JadeTransportKind.BLUETOOTH,
        name = "Jade 8F6B64",
        serialNumber = null,
    )

    private val knownUsb = KnownDevice(
        id = "jade:serial:$EFUSE_MAC",
        name = "Jade",
        path = "/dev/bus/usb/001/002",
        transportType = TransportType.USB,
        label = null,
        model = "Jade",
        lastConnectedAt = 0L,
        xpubs = mapOf(HwFundingAddressType.NATIVE_SEGWIT.settingsKey to "zpubNS"),
        walletId = WALLET_ID,
        vendor = HwWalletVendor.BLOCKSTREAM,
        jadeDeviceId = EFUSE_MAC,
    )

    /** A passphrase wallet on the same Jade as [knownUsb]: same entry id, its own keys and wallet. */
    private val passphraseUsb = knownUsb.copy(
        xpubs = mapOf(HwFundingAddressType.NATIVE_SEGWIT.settingsKey to "zpubPass"),
        walletId = PASSPHRASE_WALLET_ID,
    )

    @Before
    fun setUp() {
        whenever(jadeTransport.externalDisconnect).thenReturn(externalDisconnect)
        whenever(jadeTransport.transportRestored).thenReturn(transportRestored)
        whenever(jadeTransport.hasUsbPermission(any())).thenReturn(true)
        whenever(jadeTransport.disconnectDevice(any())).thenReturn(mock())
        whenever(context.getString(any())).thenReturn("message")
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(emptyList())
        whenever { hwWalletStore.loadPendingNames() }.thenReturn(emptyMap())
        whenever { hwWalletStore.loadDroppedJadeWalletIds() }.thenReturn(emptySet())
        whenever { hwWalletStore.loadKnownDevices() }.thenReturn(emptyList())
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }.thenReturn(Result.success(emptyList()))
        whenever { jadeService.isConnected() }.thenReturn(false)
        whenever { jadeService.listDevices() }.thenReturn(emptyList())
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(accountExport())
        whenever { jadeService.refreshVersionInfo() }.thenReturn(versionInfo(JadeState.READY))
    }

    @Test
    fun `scan reuses the last device list while a session is open`() = test {
        whenever { jadeService.isConnected() }.thenReturn(true)
        whenever { jadeService.listDevices() }.thenReturn(listOf(usbDevice))
        val sut = createRepo()

        val result = sut.scan()

        assertEquals(listOf(usbDevice), result.getOrThrow())
        verify(jadeService, never()).scan(any(), any())
        assertEquals(listOf(usbDevice), sut.state.value.nearbyDevices)
    }

    @Test
    fun `connect unlocks a locked jade then reads its accounts and stores the entry`() = test {
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.LOCKED))
        val sut = createRepo()
        sut.scan()

        val result = sut.connect(USB_PATH)

        val connected = result.getOrThrow()
        verify(jadeService).unlock(JadeNetwork.REGTEST)
        verify(jadeService).getAccountExport(eq(JadeNetwork.REGTEST), eq(ALL_ACCOUNT_TYPES), any())
        val captor = argumentCaptor<List<KnownDevice>>()
        verify(hwWalletStore).saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        val stored = captor.firstValue.single()
        assertEquals("jade:serial:$EFUSE_MAC", stored.id)
        assertEquals(HwWalletVendor.BLOCKSTREAM, stored.vendor)
        assertEquals(EFUSE_MAC, stored.jadeDeviceId)
        assertEquals(USB_PATH, stored.path)
        assertEquals("zpubNS", stored.xpubs[HwFundingAddressType.NATIVE_SEGWIT.settingsKey])
        assertEquals("Jade", stored.model)
        assertEquals(stored.id, connected.id)
        assertFalse(connected.isLocked)
        assertTrue(sut.state.value.nearbyDevices.isEmpty())
    }

    @Test
    fun `connect refuses a jade that has no wallet yet`() = test {
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.UNINIT))
        val sut = createRepo()
        sut.scan()

        val result = sut.connect(USB_PATH)

        assertTrue(result.exceptionOrNull() is JadeException.DeviceUninitialized)
        verify(jadeService).disconnect()
        verify(jadeService, never()).unlock(any())
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `failed account export closes native transport and core session`() = test {
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenThrow(IllegalStateException("export failed"))
        val sut = createRepo()
        sut.scan()

        val result = sut.connect(USB_PATH)

        assertTrue(result.isFailure)
        verify(jadeTransport).disconnectDevice(USB_PATH)
        verify(jadeService).disconnect()
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `connect reads the accounts again without taproot on old firmware`() = test {
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        whenever { jadeService.getAccountExport(eq(JadeNetwork.REGTEST), eq(ALL_ACCOUNT_TYPES), any()) }
            .thenAnswer { throw JadeException.UnsupportedFirmware(installed = "1.0.30", required = "1.0.34") }
        whenever { jadeService.getAccountExport(eq(JadeNetwork.REGTEST), eq(WITHOUT_TAPROOT), any()) }
            .thenReturn(accountExport())
        val sut = createRepo()
        sut.scan()

        val result = sut.connect(USB_PATH)

        assertTrue(result.isSuccess, "err=${result.exceptionOrNull()}")
        verify(
            jadeService
        ).getAccountExport(eq(JadeNetwork.REGTEST), eq(ALL_ACCOUNT_TYPES - AccountType.TAPROOT), any())
    }

    @Test
    fun `a replugged jade refreshes its stored entry instead of adding one`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()

        val captor = argumentCaptor<List<KnownDevice>>()
        verify(hwWalletStore).saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        val stored = captor.firstValue.single()
        assertEquals(knownUsb.id, stored.id)
        assertEquals(USB_PATH, stored.path)
        assertEquals(WALLET_ID, stored.walletId)
    }

    @Test
    fun `scan offers a usb jade plugged in away from the paired entry's path`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        val sut = createRepo()

        sut.scan().getOrThrow()

        assertEquals(listOf(usbDevice), sut.state.value.nearbyDevices)
    }

    @Test
    fun `scan does not offer a usb jade at the paired entry's path`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice.copy(path = knownUsb.path)))
        val sut = createRepo()

        sut.scan().getOrThrow()

        assertTrue(sut.state.value.nearbyDevices.isEmpty())
    }

    @Test
    fun `a usb attach at a new path counts as known while a usb jade is paired`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        val sut = createRepo()

        assertTrue(sut.hasKnownUsbDevice(USB_PATH))
    }

    @Test
    fun `pairing a second usb jade keeps the paired one`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }
            .thenReturn(versionInfo(JadeState.READY, efuseMac = OTHER_EFUSE_MAC))
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(accountExport(xpub = "zpubOther"))
        val sut = createRepo()
        sut.scan()

        val connected = sut.connect(USB_PATH).getOrThrow()

        val captor = argumentCaptor<List<KnownDevice>>()
        verify(hwWalletStore).saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        assertEquals(setOf(knownUsb.id, "jade:serial:$OTHER_EFUSE_MAC"), captor.firstValue.map { it.id }.toSet())
        assertEquals("jade:serial:$OTHER_EFUSE_MAC", connected.id)
    }

    @Test
    fun `pairing another passphrase wallet on a paired jade keeps the first wallet`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(accountExport(xpub = "zpubOther"))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()

        val captor = argumentCaptor<List<KnownDevice>>()
        verify(hwWalletStore).saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        assertEquals(setOf("zpubNS", "zpubOther"), captor.firstValue.flatMap { it.xpubs.values }.toSet())
    }

    @Test
    fun `reconnecting a known jade rejects a different device`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }
            .thenReturn(versionInfo(JadeState.READY, efuseMac = "other"))
        val sut = createRepo()

        val result = sut.connectKnownDevice(knownUsb.id)

        assertTrue(result.isFailure)
        verify(jadeService, atLeastOnce()).disconnect()
        verify(jadeService, never()).getAccountExport(any(), any(), any())
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `reconnecting a known jade rejects a device reporting no efuse mac`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }
            .thenReturn(versionInfo(JadeState.READY, efuseMac = null))
        val sut = createRepo()

        val result = sut.connectKnownDevice(knownUsb.id)

        assertTrue(result.isFailure)
        verify(jadeService, atLeastOnce()).disconnect()
        verify(jadeService, never()).getAccountExport(any(), any(), any())
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `reconnecting a jade restored with another seed adds no wallet`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(accountExport(xpub = "zpubOther"))
        val sut = createRepo()

        val result = sut.autoReconnect(preferredTransport = TransportType.USB)

        assertIs<HwWalletMismatchError>(result.exceptionOrNull())
        verify(hwWalletStore, never()).saveKnownDevices(any(), anyOrNull(), any())
        verify(jadeService, atLeastOnce()).disconnect()
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `known usb reconnect skips another jade and connects the expected device`() = test {
        val otherUsb = usbDevice.copy(path = USB_PATH)
        val expectedUsb = usbDevice.copy(path = USB_PATH_2)
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(otherUsb, expectedUsb))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(
            versionInfo(JadeState.LOCKED, efuseMac = "other"),
            versionInfo(JadeState.READY),
        )
        val sut = createRepo()

        val connected = sut.connectKnownDevice(knownUsb.id).getOrThrow()

        assertEquals(USB_PATH_2, connected.path)
        verify(jadeService, times(2)).connect(eq(JadeTransportKind.SERIAL), any(), any())
        verify(jadeTransport).disconnectDevice(USB_PATH)
        verify(jadeService, never()).unlock(any())
    }

    @Test
    fun `known usb reconnect stops after the expected jade fails`() = test {
        val expectedUsb = usbDevice.copy(path = USB_PATH)
        val otherUsb = usbDevice.copy(path = USB_PATH_2)
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(expectedUsb, otherUsb))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.LOCKED))
        whenever { jadeService.unlock(any()) }.thenThrow(IllegalStateException("unlock failed"))
        val sut = createRepo()

        val result = sut.connectKnownDevice(knownUsb.id)

        assertTrue(result.isFailure)
        verify(jadeService).connect(eq(JadeTransportKind.SERIAL), eq(USB_PATH), any())
        verify(jadeService, times(1)).connect(any(), any(), any())
        verify(jadeTransport).disconnectDevice(USB_PATH)
    }

    @Test(timeout = 30_000)
    fun `disconnect ends with the device disconnected although the core disconnect hangs`() = test {
        val sut = connectedReadyRepo()
        whenever { jadeService.disconnect() }.doSuspendableAnswer { awaitCancellation() }

        val disconnect = async { sut.disconnect() }
        advanceTimeBy(10_001)
        runCurrent()

        assertTrue(disconnect.isCompleted)
        assertEquals("Reconnect Hardware Device", disconnect.await().exceptionOrNull()?.message)
        assertNull(sut.state.value.connected)
        verify(jadeTransport).disconnectDevice(USB_PATH)
    }

    @Test(timeout = 30_000)
    fun `a connect waits until a disconnect that hangs has reached its limit`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        whenever { jadeService.disconnect() }.doSuspendableAnswer { awaitCancellation() }
        val sut = createRepo()
        val disconnect = launch { sut.disconnect() }

        val connect = async { sut.autoReconnect(preferredTransport = TransportType.USB) }
        advanceTimeBy(9_000)
        runCurrent()
        verify(jadeService, never()).connect(any(), any(), any())

        assertTrue(connect.await().isSuccess)
        assertTrue(disconnect.isCompleted)
        verify(jadeService).connect(any(), any(), any())
    }

    @Test(timeout = 30_000)
    fun `an auto-reconnect fails when the disconnect before it hangs`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.isConnected() }.thenReturn(true)
        whenever { jadeService.disconnect() }.doSuspendableAnswer { awaitCancellation() }
        val sut = createRepo()

        val result = sut.autoReconnect(preferredTransport = TransportType.USB)

        assertEquals("Reconnect Hardware Device", result.exceptionOrNull()?.message)
        verify(jadeService, never()).connect(any(), any(), any())
        assertFalse(sut.state.value.isAutoReconnecting)
    }

    @Test(timeout = 30_000)
    fun `cancelling a pending connection ends although the core cancel hangs, and a connect goes ahead`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        whenever { jadeService.cancel() }.doSuspendableAnswer { awaitCancellation() }
        val sut = createRepo()

        val cancel = async { sut.cancelPendingConnection(knownUsb.id) }
        val connect = async { sut.autoReconnect(preferredTransport = TransportType.USB) }
        advanceTimeBy(9_000)
        runCurrent()
        assertFalse(cancel.isCompleted)
        verify(jadeService, never()).connect(any(), any(), any())

        assertTrue(cancel.await().isSuccess)
        assertTrue(connect.await().isSuccess)
        verify(jadeService).disconnect()
    }

    @Test(timeout = 30_000)
    fun `a forced reconnect fails when its own disconnect hangs`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.disconnect() }.doSuspendableAnswer { awaitCancellation() }
        val sut = createRepo()

        val result = sut.connectKnownDevice(knownUsb.id, forceSession = true)

        assertEquals("Reconnect Hardware Device", result.exceptionOrNull()?.message)
        verify(jadeService, never()).connect(any(), any(), any())
        verify(jadeService, times(1)).disconnect()
        assertFalse(sut.state.value.isConnecting)
    }

    @Test(timeout = 30_000)
    fun `a stale session disconnect ends although the core disconnect hangs`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.disconnect() }.doSuspendableAnswer { awaitCancellation() }
        val sut = createRepo()

        val disconnect = async { sut.disconnectStaleSession(knownUsb.id) }
        advanceTimeBy(10_001)
        runCurrent()

        assertTrue(disconnect.isCompleted)
        assertTrue(disconnect.await().isFailure)
        assertNull(sut.state.value.connected)
        verify(jadeTransport).disconnectDevice(knownUsb.path)
    }

    @Test
    fun `cancelling a pending connection closes transport and core session`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        val sut = createRepo()

        val result = sut.cancelPendingConnection(knownUsb.id)

        assertTrue(result.isSuccess)
        verify(jadeTransport).disconnectDevice(knownUsb.path)
        verify(jadeService).cancel()
        verify(jadeService).disconnect()
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `closing a stale session releases the link before core`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.connectKnownDevice(knownUsb.id).getOrThrow()

        val result = sut.disconnectStaleSession(knownUsb.id)

        assertTrue(result.isSuccess)
        inOrder(jadeTransport, jadeService) {
            verify(jadeTransport).disconnectDevice(USB_PATH)
            verify(jadeService).disconnect()
        }
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `a known bluetooth jade is recognised by name after its address changed`() = test {
        val knownBle = knownUsb.copy(
            id = "jade:bluetooth:$EFUSE_MAC",
            path = "ble:6B:7A:9B:16:C8:1C",
            transportType = TransportType.BLUETOOTH,
        )
        val readvertised = JadeDeviceInfo(
            path = "ble:56:C4:BF:B3:9E:75",
            transport = JadeTransportKind.BLUETOOTH,
            name = "Jade 8F6B64",
            serialNumber = null,
        )
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownBle))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(readvertised))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()

        val connected = sut.connectKnownDevice(knownBle.id).getOrThrow()

        assertEquals(readvertised.path, connected.path)
        verify(jadeService).connect(eq(JadeTransportKind.BLUETOOTH), eq(readvertised.path), any())
        val nearby = sut.scan().getOrThrow()
        assertEquals(listOf(readvertised), nearby)
        assertTrue(sut.state.value.nearbyDevices.isEmpty(), "a paired jade is not offered as new")
    }

    @Test
    fun `connect dials the address a re-advertised jade is scanned under`() = test {
        val knownBle = knownUsb.copy(
            id = "jade:bluetooth:$EFUSE_MAC",
            path = STALE_BLE_PATH,
            transportType = TransportType.BLUETOOTH,
        )
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownBle))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(readvertisedBle))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()

        val connected = sut.connect(STALE_BLE_PATH).getOrThrow()

        assertEquals(readvertisedBle.path, connected.path)
        verify(jadeService).connect(eq(JadeTransportKind.BLUETOOTH), eq(readvertisedBle.path), any())
        verify(jadeService, never()).connect(any(), eq(STALE_BLE_PATH), any())
    }

    @Test
    fun `connect keeps the requested address when no scanned jade advertises as it`() = test {
        val knownBle = knownUsb.copy(
            id = "jade:bluetooth:$EFUSE_MAC",
            path = STALE_BLE_PATH,
            transportType = TransportType.BLUETOOTH,
        )
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownBle))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(readvertisedBle.copy(name = "Jade AAAAAA")))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()

        sut.connect(STALE_BLE_PATH).getOrThrow()

        verify(jadeService).connect(eq(JadeTransportKind.BLUETOOTH), eq(STALE_BLE_PATH), any())
    }

    @Test
    fun `a rebooted bluetooth jade is still known under its new address`() = test {
        val knownBle = knownUsb.copy(
            id = "jade:bluetooth:$EFUSE_MAC",
            path = STALE_BLE_PATH,
            transportType = TransportType.BLUETOOTH,
        )
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownBle))
        val sut = createRepo()

        assertTrue(sut.hasKnownDevice(readvertisedBle.path, advertisedName = readvertisedBle.name))
        assertFalse(sut.hasKnownDevice(readvertisedBle.path))
        assertFalse(sut.hasKnownDevice(readvertisedBle.path, advertisedName = "Jade AAAAAA"))
    }

    @Test
    fun `silent auto reconnect never asks for the pin`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.LOCKED))
        val sut = createRepo()

        val result = sut.autoReconnect(preferredTransport = TransportType.USB)

        val connected = result.getOrThrow()
        assertTrue(connected.isLocked)
        assertEquals(WALLET_ID, connected.walletId)
        verify(jadeService, never()).unlock(any())
        verify(jadeService, never()).getAccountExport(any(), any(), any())
    }

    @Test
    fun `ensureConnected unlocks a locked session`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.LOCKED))
        val sut = createRepo()
        sut.autoReconnect(preferredTransport = TransportType.USB).getOrThrow()
        whenever { jadeService.isConnected() }.thenReturn(true)

        val result = sut.ensureConnected(knownUsb.id)

        assertFalse(result.getOrThrow().isLocked)
        verify(jadeService).unlock(JadeNetwork.REGTEST)
        // The live session is reused: no second connect.
        verify(jadeService).connect(any(), any(), any())
    }

    @Test
    fun `ensureConnected rejects a locked session that unlocks into another seed`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.LOCKED))
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(accountExport(xpub = "zpubOther"))
        val sut = createRepo()
        sut.autoReconnect(preferredTransport = TransportType.USB).getOrThrow()
        whenever { jadeService.isConnected() }.thenReturn(true)

        val result = sut.ensureConnected(knownUsb.id)

        assertIs<HwWalletMismatchError>(result.exceptionOrNull())
        verify(jadeTransport).disconnectDevice(USB_PATH)
        verify(jadeService).disconnect()
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `ensureConnected follows a locked session into another paired wallet on the same jade`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }
            .thenReturn(listOf(knownUsb, passphraseUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.LOCKED))
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(accountExport(xpub = "zpubPass"))
        val sut = createRepo()
        assertEquals(WALLET_ID, sut.autoReconnect(preferredTransport = TransportType.USB).getOrThrow().walletId)
        whenever { jadeService.isConnected() }.thenReturn(true)

        val result = sut.ensureConnected(knownUsb.id, PASSPHRASE_WALLET_ID)

        assertEquals(PASSPHRASE_WALLET_ID, result.getOrThrow().walletId)
        assertEquals(PASSPHRASE_WALLET_ID, sut.state.value.connectedWalletId())
        verify(jadeService, never()).disconnect()
    }

    @Test
    fun `reconnecting opens each paired wallet sharing one jade`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }
            .thenReturn(listOf(knownUsb, passphraseUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()

        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(accountExport(xpub = "zpubPass"))
        val passphrase = sut.connectKnownDevice(knownUsb.id, PASSPHRASE_WALLET_ID).getOrThrow()
        sut.disconnectStaleSession(knownUsb.id).getOrThrow()
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(accountExport())
        val standard = sut.connectKnownDevice(knownUsb.id, WALLET_ID).getOrThrow()

        assertEquals(PASSPHRASE_WALLET_ID, passphrase.walletId)
        assertEquals(WALLET_ID, standard.walletId)
    }

    @Test
    fun `a bluetooth link is released after the app stays in the background`() = test {
        val knownBle = knownUsb.copy(
            id = "jade:bluetooth:$EFUSE_MAC",
            path = "ble:56:C4:BF:B3:9E:75",
            transportType = TransportType.BLUETOOTH,
        )
        val bleDevice = JadeDeviceInfo(knownBle.path, JadeTransportKind.BLUETOOTH, "Jade 8F6B64", null)
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownBle))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(bleDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.connectKnownDevice(knownBle.id).getOrThrow()

        sut.onAppBackgrounded()
        advanceTimeBy(10.seconds)
        sut.onAppForegrounded()
        advanceTimeBy(60.seconds)
        verify(jadeService, never()).disconnect()

        sut.onAppBackgrounded()
        advanceTimeBy(31.seconds)

        verify(jadeService).disconnect()
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `a usb link is kept while the app is in the background`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.connectKnownDevice(knownUsb.id).getOrThrow()

        sut.onAppBackgrounded()
        advanceTimeBy(60.seconds)

        verify(jadeService, never()).disconnect()
    }

    @Test
    fun `releasing all connections closes transport and core session and clears the cached link`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.connectKnownDevice(knownUsb.id).getOrThrow()

        sut.releaseAllConnections()
        advanceUntilIdle()

        inOrder(jadeTransport, jadeService) {
            verify(jadeTransport).closeAllConnections()
            verify(jadeService).disconnect()
        }
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `foreground reconnect runs again after the connections were released`() = test {
        val knownBle = knownUsb.copy(
            id = "jade:bluetooth:$EFUSE_MAC",
            path = "ble:56:C4:BF:B3:9E:75",
            transportType = TransportType.BLUETOOTH,
        )
        val bleDevice = JadeDeviceInfo(knownBle.path, JadeTransportKind.BLUETOOTH, "Jade 8F6B64", null)
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownBle))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(bleDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.connectKnownDevice(knownBle.id).getOrThrow()
        sut.releaseAllConnections()
        advanceUntilIdle()

        sut.onAppForegrounded()
        advanceUntilIdle()

        verify(jadeService, times(2)).connect(any(), any(), any())
        assertEquals(knownBle.id, sut.state.value.connected?.id)
    }

    @Test
    fun `an external disconnect clears the session and tells core`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.connectKnownDevice(knownUsb.id).getOrThrow()

        externalDisconnect.emit(USB_PATH)
        advanceUntilIdle()

        assertNull(sut.state.value.connected)
        verify(jadeService).notifyDisconnected(USB_PATH)
    }

    @Test
    fun `a reconnect waits for the disconnect notice to reach core`() = test {
        // bitkit-core matches a pending jade_notify_disconnected against the connected path, so a
        // notice still in flight when a reconnect completes tears the new session down instead of
        // the old one. The repo has to let the notice finish before it connects again.
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.connectKnownDevice(knownUsb.id).getOrThrow()
        val notice = CompletableDeferred<Unit>()
        whenever { jadeService.notifyDisconnected(USB_PATH) }.doSuspendableAnswer { notice.await() }

        externalDisconnect.emit(USB_PATH)
        advanceUntilIdle()
        val reconnect = launch { sut.connectKnownDevice(knownUsb.id) }
        advanceUntilIdle()

        verify(jadeService, times(1)).connect(any(), any(), any())

        notice.complete(Unit)
        advanceUntilIdle()
        reconnect.join()

        verify(jadeService, times(2)).connect(any(), any(), any())
    }

    @Test
    fun `forgetting the connected jade closes its session and drops the entry`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        sut.connectKnownDevice(knownUsb.id).getOrThrow()

        val result = sut.forgetDevice(knownUsb.id)

        assertTrue(result.isSuccess, "err=${result.exceptionOrNull()}")
        verify(jadeService).disconnect()
        val captor = argumentCaptor<List<KnownDevice>>()
        verify(hwWalletStore, atLeastOnce())
            .saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        assertTrue(captor.lastValue.isEmpty())
        assertNull(sut.state.value.connected)
    }

    @Test
    fun `forgetting a jade whose dropped mark cannot be stored fails`() = test {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever {
            hwWalletStore.saveKnownDevicesMarkingDropped(any(), anyOrNull(), anyOrNull(), eq(WALLET_ID), any())
        }.doSuspendableAnswer { throw IllegalStateException("store unavailable") }
        val sut = createRepo()

        val result = sut.forgetDevice(knownUsb.id, droppedJadeWalletId = WALLET_ID)

        assertTrue(result.isFailure)
    }

    @Test
    fun `signPsbt completes the signed psbt into a transaction`() = test {
        val completed = CompletedTransaction(serializedTx = "rawtx", txid = "txid")
        whenever { jadeService.signPsbt(JadeNetwork.REGTEST, "psbt") }.thenReturn("signed")
        whenever { jadeService.finalizePsbt("psbt", "signed") }.thenReturn(completed)
        val sut = createRepo()

        val result = sut.signPsbt("psbt")

        assertEquals(completed, result.getOrThrow())
    }

    @Test
    fun `verifyAddress asks the device for the native segwit variant`() = test {
        val sut = createRepo()

        val result = sut.verifyAddress(HwFundingAddressType.NATIVE_SEGWIT, "m/84'/1'/0'/0/0", "bcrt1q")

        assertTrue(result.isSuccess)
        verify(jadeService).verifyAddress(JadeNetwork.REGTEST, JadeAddressVariant.WPKH, "m/84'/1'/0'/0/0", "bcrt1q")
    }

    @Test
    fun `a jade logged out on the device marks the session locked so ensureConnected unlocks it`() = test {
        val sut = connectedReadyRepo()
        whenever(jadeService.verifyAddress(any(), any(), any(), any()))
            .doSuspendableAnswer { throw AppError(JadeException.DeviceLocked()) }

        val verified = sut.verifyAddress(HwFundingAddressType.NATIVE_SEGWIT, "m/84'/1'/0'/0/0", "bcrt1q")

        assertTrue(verified.isFailure)
        assertTrue(sut.state.value.connected?.isLocked == true)
        val unlocked = sut.ensureConnected(knownUsb.id, WALLET_ID).getOrThrow()
        assertFalse(unlocked.isLocked)
        assertEquals(WALLET_ID, unlocked.walletId)
        verify(jadeService).unlock(JadeNetwork.REGTEST)
    }

    private suspend fun connectedReadyRepo(): JadeRepo {
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(knownUsb))
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        val sut = createRepo()
        val connected = sut.autoReconnect(preferredTransport = TransportType.USB).getOrThrow()
        assertEquals(WALLET_ID, connected.walletId)
        whenever { jadeService.isConnected() }.thenReturn(true)
        return sut
    }

    @Test
    fun `a wired connect of a wallet removed without its data drops what was kept under the older id`() = test {
        // Nothing stored any more: the removal forgot every entry, and the older id's kept data would win on its own.
        stubWiredConnectAfterQrAdd(
            pendingNames = mapOf(LEGACY_WALLET_ID to "Savings"),
            taggedWalletId = LEGACY_WALLET_ID,
            stored = false,
        )
        whenever { hwWalletStore.loadDroppedJadeWalletIds() }.thenReturn(setOf(WALLET_ID))
        whenever { activityRepo.deleteForWallet(any()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        val captor = argumentCaptor<List<KnownDevice>>()
        verify(hwWalletStore).saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        val wired = captor.firstValue.single { it.transportType == TransportType.USB }
        assertEquals(WALLET_ID, wired.walletId)
        assertEquals(null, wired.customLabel)
        verify(hwWalletStore, atLeastOnce()).setPendingName(LEGACY_WALLET_ID, null)
        verify(activityRepo).deleteForWallet(LEGACY_WALLET_ID)
        verify(preActivityMetadataRepo, never()).moveWalletMetadata(any(), any())
        verify(hwWalletStore).clearDroppedJadeWalletId(WALLET_ID)
    }

    @Test
    fun `a wired connect keeps the dropped mark while the older data cannot be deleted`() = test {
        stubWiredConnectAfterQrAdd(
            pendingNames = mapOf(LEGACY_WALLET_ID to "Savings"),
            taggedWalletId = LEGACY_WALLET_ID,
            stored = false,
        )
        whenever { hwWalletStore.loadDroppedJadeWalletIds() }.thenReturn(setOf(WALLET_ID))
        whenever { activityRepo.deleteForWallet(any()) }.thenReturn(Result.failure(AppError("core unavailable")))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        verify(activityRepo, times(3)).deleteForWallet(LEGACY_WALLET_ID)
        verify(hwWalletStore, never()).clearDroppedJadeWalletId(any())
    }

    @Test
    fun `a wired connect without taproot keeps the dropped mark after dropping what it reaches`() = test {
        stubWiredConnectAfterQrAdd(
            pendingNames = mapOf(LEGACY_WALLET_ID to "Savings"),
            taggedWalletId = LEGACY_WALLET_ID,
            stored = false,
        )
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(
            JadeAccountExport(
                masterFingerprint = "deadbeef",
                accountIndex = 0u,
                accounts = listOf(
                    JadeAccount(variant = JadeAddressVariant.WPKH, xpub = "tpubNS", derivationPath = "m/84'/1'/0'"),
                    JadeAccount(variant = JadeAddressVariant.SH_WPKH, xpub = "upubSH", derivationPath = "m/49'/1'/0'"),
                ),
            ),
        )
        whenever { hwWalletStore.loadDroppedJadeWalletIds() }.thenReturn(setOf(WALLET_ID))
        whenever { activityRepo.deleteForWallet(any()) }.thenReturn(Result.success(Unit))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        verify(activityRepo).deleteForWallet(LEGACY_WALLET_ID)
        verify(hwWalletStore, never()).clearDroppedJadeWalletId(any())
    }

    @Test
    fun `a wired connect keeps the dropped mark when the tags cannot be read`() = test {
        stubWiredConnectAfterQrAdd(
            pendingNames = mapOf(LEGACY_WALLET_ID to "Savings"),
            taggedWalletId = LEGACY_WALLET_ID,
            stored = false,
        )
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }
            .thenReturn(Result.failure(AppError("core unavailable")))
        whenever { hwWalletStore.loadDroppedJadeWalletIds() }.thenReturn(setOf(WALLET_ID))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        verify(activityRepo, never()).deleteForWallet(any())
        verify(hwWalletStore, never()).clearDroppedJadeWalletId(any())
    }

    @Test
    fun `a wired connect clears the dropped mark once a retried delete succeeds`() = test {
        stubWiredConnectAfterQrAdd(
            pendingNames = mapOf(LEGACY_WALLET_ID to "Savings"),
            taggedWalletId = LEGACY_WALLET_ID,
            stored = false,
        )
        whenever { hwWalletStore.loadDroppedJadeWalletIds() }.thenReturn(setOf(WALLET_ID))
        whenever { activityRepo.deleteForWallet(any()) }
            .thenReturn(Result.failure(AppError("core unavailable")), Result.success(Unit))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        verify(activityRepo, times(2)).deleteForWallet(LEGACY_WALLET_ID)
        verify(hwWalletStore).clearDroppedJadeWalletId(WALLET_ID)
    }

    @Test
    fun `a dropped mark from another device never drops the data of a jade still paired here`() = test {
        // Paired here under its older all-accounts id; another device removed it without keeping its data.
        stubWiredConnectAfterQrAdd(taggedWalletId = LEGACY_WALLET_ID, storedWalletId = LEGACY_WALLET_ID)
        whenever { hwWalletStore.loadDroppedJadeWalletIds() }.thenReturn(setOf(WALLET_ID))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        val captor = argumentCaptor<List<KnownDevice>>()
        verify(hwWalletStore).saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        assertEquals(LEGACY_WALLET_ID, captor.firstValue.single { it.transportType == TransportType.USB }.walletId)
        verify(activityRepo, never()).deleteForWallet(any())
    }

    @Test
    fun `a wired connect after a qr add adopts the name kept under the older id once the entry is saved`() = test {
        stubWiredConnectAfterQrAdd(pendingNames = mapOf(LEGACY_WALLET_ID to "Savings"))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        val captor = argumentCaptor<List<KnownDevice>>()
        inOrder(hwWalletStore) {
            verify(hwWalletStore).saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
            verify(hwWalletStore).setPendingName(LEGACY_WALLET_ID, null)
        }
        val wired = captor.firstValue.single { it.transportType == TransportType.USB }
        assertEquals(WALLET_ID, wired.walletId)
        assertEquals("Savings", wired.customLabel)
    }

    @Test
    fun `a failed save keeps the name under the older id and moves no tags`() = test {
        stubWiredConnectAfterQrAdd(
            pendingNames = mapOf(LEGACY_WALLET_ID to "Savings"),
            taggedWalletId = LEGACY_WALLET_ID,
        )
        whenever { hwWalletStore.saveKnownDevices(any(), anyOrNull(), any()) }
            .thenThrow(IllegalStateException("disk full"))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH)
        advanceUntilIdle()

        verify(hwWalletStore).saveKnownDevices(any(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        verify(hwWalletStore, never()).setPendingName(eq(LEGACY_WALLET_ID), anyOrNull())
        verify(preActivityMetadataRepo, never()).moveWalletMetadata(any(), any())
    }

    @Test
    fun `a wired connect after a qr add moves the older id's tags to the wallet id`() = test {
        stubWiredConnectAfterQrAdd(taggedWalletId = LEGACY_WALLET_ID)
        whenever { preActivityMetadataRepo.moveWalletMetadata(LEGACY_WALLET_ID, WALLET_ID) }
            .thenReturn(Result.success(true))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        inOrder(hwWalletStore, preActivityMetadataRepo, activityRepo) {
            verify(hwWalletStore).saveKnownDevices(any(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
            verify(preActivityMetadataRepo).moveWalletMetadata(LEGACY_WALLET_ID, WALLET_ID)
            verify(activityRepo).notifyPaymentActivityChanged()
        }
    }

    @Test
    fun `a wired connect moves a pending payment off the older id to the wallet id`() = test {
        stubWiredConnectAfterQrAdd()
        whenever { paykitPaymentProofRepo.hardwareWalletIds() }.thenReturn(setOf(LEGACY_WALLET_ID, "trezor:other"))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        verify(paykitPaymentProofRepo).moveHardwareProofs(fromWalletId = LEGACY_WALLET_ID, toWalletId = WALLET_ID)
        verify(paykitPaymentProofRepo, never()).moveHardwareProofs(eq("trezor:other"), any())
    }

    @Test
    fun `a wired connect leaves the name of an older id another pairing still holds`() = test {
        stubWiredConnectAfterQrAdd(pendingNames = mapOf(LEGACY_WALLET_ID to "Other Jade"))
        val holder = knownUsb.copy(
            id = "jade:other",
            path = "usb:other",
            xpubs = mapOf(HwFundingAddressType.NATIVE_SEGWIT.settingsKey to "tpubOther"),
            walletId = LEGACY_WALLET_ID,
            jadeDeviceId = "other",
        )
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(holder))
        whenever { hwWalletStore.loadKnownDevices() }.thenReturn(listOf(holder))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        val captor = argumentCaptor<List<KnownDevice>>()
        verify(hwWalletStore).saveKnownDevices(captor.capture(), anyOrNull(), eq(HwWalletVendor.BLOCKSTREAM))
        assertNull(captor.firstValue.single { it.id != holder.id }.customLabel)
        verify(hwWalletStore, never()).setPendingName(eq(LEGACY_WALLET_ID), anyOrNull())
    }

    @Test
    fun `a wired connect leaves the tags and payments of an older id another pairing still holds`() = test {
        stubWiredConnectAfterQrAdd(taggedWalletId = LEGACY_WALLET_ID)
        whenever { paykitPaymentProofRepo.hardwareWalletIds() }.thenReturn(setOf(LEGACY_WALLET_ID))
        whenever { hwWalletStore.loadKnownDevices() }.thenReturn(listOf(knownUsb.copy(walletId = LEGACY_WALLET_ID)))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        verify(paykitPaymentProofRepo, never()).moveHardwareProofs(any(), any())
        verify(preActivityMetadataRepo, never()).moveWalletMetadata(eq(LEGACY_WALLET_ID), any())
    }

    @Test
    fun `a wired connect queues the tag move where removing the wallet waits for it`() = test {
        stubWiredConnectAfterQrAdd(taggedWalletId = LEGACY_WALLET_ID)
        val moveGate = CompletableDeferred<Unit>()
        whenever { preActivityMetadataRepo.moveWalletMetadata(LEGACY_WALLET_ID, WALLET_ID) }.doSuspendableAnswer {
            moveGate.await()
            Result.success(false)
        }
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        val waiting = async { sut.awaitTagMoves(WALLET_ID) }
        runCurrent()

        assertEquals(1, sut.queuedTagMoves(WALLET_ID))
        assertFalse(waiting.isCompleted, "a removal waits while the move runs")
        moveGate.complete(Unit)
        waiting.await()
        verify(preActivityMetadataRepo).moveWalletMetadata(LEGACY_WALLET_ID, WALLET_ID)
    }

    @Test
    fun `tag moves of one wallet run in order and a removal waits for every one queued`() = test {
        stubWiredConnectAfterQrAdd(taggedWalletId = LEGACY_WALLET_ID)
        val firstGate = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        var calls = 0
        whenever { preActivityMetadataRepo.moveWalletMetadata(LEGACY_WALLET_ID, WALLET_ID) }.doSuspendableAnswer {
            val call = ++calls
            if (call == 1) firstGate.await()
            order += "move$call"
            Result.success(false)
        }
        val sut = createRepo()
        sut.scan()
        sut.connect(USB_PATH).getOrThrow()
        sut.disconnect().getOrThrow()
        sut.scan()
        sut.connect(USB_PATH).getOrThrow()

        val waiting = async { sut.awaitTagMoves(WALLET_ID) }
        runCurrent()

        assertEquals(2, sut.queuedTagMoves(WALLET_ID))
        assertTrue(order.isEmpty(), "the second move waits for the first")
        assertFalse(waiting.isCompleted)
        firstGate.complete(Unit)
        waiting.await()
        assertEquals(listOf("move1", "move2"), order)
    }

    @Test
    fun `a failed tag move leaves the older id's rows alone and runs again on the next wired connect`() = test {
        stubWiredConnectAfterQrAdd(taggedWalletId = LEGACY_WALLET_ID)
        whenever { preActivityMetadataRepo.moveWalletMetadata(LEGACY_WALLET_ID, WALLET_ID) }
            .thenReturn(Result.failure(IllegalStateException("core busy")))
        val sut = createRepo()
        sut.scan()

        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        verify(preActivityMetadataRepo, atLeastOnce()).getAllPreActivityMetadata()
        verify(preActivityMetadataRepo).moveWalletMetadata(LEGACY_WALLET_ID, WALLET_ID)
        verifyNoMoreInteractions(preActivityMetadataRepo)
        verify(activityRepo, never()).notifyPaymentActivityChanged()

        sut.disconnect().getOrThrow()
        sut.scan()
        sut.connect(USB_PATH).getOrThrow()
        advanceUntilIdle()

        verify(preActivityMetadataRepo, times(2)).moveWalletMetadata(LEGACY_WALLET_ID, WALLET_ID)
    }

    /**
     * A Jade added by QR code under its native segwit id [WALLET_ID], now plugged in by USB. Its all-accounts id
     * [LEGACY_WALLET_ID] is the one an older version kept its name and tags under.
     */
    private suspend fun stubWiredConnectAfterQrAdd(
        pendingNames: Map<String, String> = emptyMap(),
        taggedWalletId: String? = null,
        stored: Boolean = true,
        storedWalletId: String = WALLET_ID,
    ) {
        val qrAdded = knownUsb.copy(
            id = "jade:qr:deadbeef",
            path = "",
            transportType = TransportType.QR,
            xpubs = mapOf(HwFundingAddressType.NATIVE_SEGWIT.settingsKey to "tpubNS"),
            jadeDeviceId = null,
            walletId = storedWalletId,
        )
        val storedDevices = listOfNotNull(qrAdded.takeIf { stored })
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(storedDevices)
        whenever { hwWalletStore.loadPendingNames() }.thenReturn(pendingNames)
        val rows = listOfNotNull(
            taggedWalletId?.let { id -> mock<PreActivityMetadata> { on { walletId } doReturn id } },
        )
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }.thenReturn(Result.success(rows))
        whenever(jadeService.deriveWalletId(any())).thenAnswer { call ->
            if (call.getArgument<Map<String, String>>(0).size == 1) WALLET_ID else LEGACY_WALLET_ID
        }
        whenever { jadeService.scan(any(), any()) }.thenReturn(listOf(usbDevice))
        whenever { jadeService.connect(any(), any(), any()) }.thenReturn(versionInfo(JadeState.READY))
        whenever { jadeService.getAccountExport(any(), any(), any()) }.thenReturn(
            JadeAccountExport(
                masterFingerprint = "deadbeef",
                accountIndex = 0u,
                accounts = listOf(
                    JadeAccount(variant = JadeAddressVariant.WPKH, xpub = "tpubNS", derivationPath = "m/84'/1'/0'"),
                    JadeAccount(variant = JadeAddressVariant.TR, xpub = "xpubTR", derivationPath = "m/86'/1'/0'"),
                ),
            ),
        )
    }

    private fun createRepo() = JadeRepo(
        context = context,
        jadeService = jadeService,
        jadeTransport = jadeTransport,
        hwWalletStore = hwWalletStore,
        preActivityMetadataRepo = preActivityMetadataRepo,
        activityRepo = { activityRepo },
        paykitPaymentProofRepo = { paykitPaymentProofRepo },
        clock = Clock.System,
        ioDispatcher = testDispatcher,
    )

    private fun versionInfo(state: JadeState, efuseMac: String? = EFUSE_MAC) = JadeVersionInfo(
        jadeVersion = "1.0.41",
        jadeState = state,
        jadeNetworks = "ALL",
        jadeHasPin = true,
        boardType = "JADE_V1_1",
        jadeConfig = null,
        jadeFeatures = null,
        idfVersion = null,
        chipFeatures = null,
        efuseMac = efuseMac,
        batteryStatus = null,
        jadeOtaMaxChunk = null,
    )

    @Test
    fun `a qr export of another network's keys is refused`() = test {
        val otherNetworkXpub = if (Env.network == Network.BITCOIN) "tpubNS" else "xpubNS"
        whenever { jadeService.parseAccountExport(any()) }.thenReturn(accountExport(xpub = otherNetworkXpub))
        val sut = createRepo()

        val result = sut.addQrDevice(byteArrayOf())

        assertIs<JadeException.NetworkMismatch>(result.exceptionOrNull())
        verify(hwWalletStore, never()).saveKnownDevices(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a qr export of an account other than the first is refused`() = test {
        val xpub = if (Env.network == Network.BITCOIN) "xpubNS" else "tpubNS"
        whenever { jadeService.parseAccountExport(any()) }.thenReturn(accountExport(xpub = xpub, accountIndex = 1u))
        val sut = createRepo()

        val result = sut.addQrDevice(byteArrayOf())

        assertIs<IllegalArgumentException>(result.exceptionOrNull())
        verify(hwWalletStore, never()).saveKnownDevices(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a qr export moving a paired jade's keys to other address types is refused`() = test {
        val prefix = if (Env.network == Network.BITCOIN) "xpub" else "tpub"
        val paired = knownUsb.copy(xpubs = mapOf(NATIVE_SEGWIT_KEY to "${prefix}NS", TAPROOT_KEY to "${prefix}TR"))
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(paired))
        whenever { jadeService.parseAccountExport(any()) }.thenReturn(
            qrExport(wpkh = "${prefix}TR", tr = "${prefix}NS"),
        )
        val sut = createRepo()

        val result = sut.addQrDevice(byteArrayOf())

        assertIs<IllegalArgumentException>(result.exceptionOrNull())
        verify(hwWalletStore, never()).saveKnownDevices(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a qr export pairing a jade's account with another key is refused`() = test {
        val prefix = if (Env.network == Network.BITCOIN) "xpub" else "tpub"
        val paired = knownUsb.copy(xpubs = mapOf(NATIVE_SEGWIT_KEY to "${prefix}NS", TAPROOT_KEY to "${prefix}TR"))
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(paired))
        whenever { jadeService.parseAccountExport(any()) }.thenReturn(
            qrExport(wpkh = "${prefix}NS", tr = "${prefix}Other"),
        )
        val sut = createRepo()

        val result = sut.addQrDevice(byteArrayOf())

        assertIs<IllegalArgumentException>(result.exceptionOrNull())
        verify(hwWalletStore, never()).saveKnownDevices(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a qr export of a wallet removed without its data keeps its native segwit id`() = test {
        val prefix = if (Env.network == Network.BITCOIN) "xpub" else "tpub"
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(emptyList())
        whenever { hwWalletStore.loadPendingNames() }.thenReturn(mapOf(LEGACY_WALLET_ID to "Savings"))
        whenever { hwWalletStore.loadDroppedJadeWalletIds() }.thenReturn(setOf(WALLET_ID))
        whenever(jadeService.deriveWalletId(any())).thenAnswer { call ->
            if (call.getArgument<Map<String, String>>(0).size == 1) WALLET_ID else LEGACY_WALLET_ID
        }
        val export = qrExport(wpkh = "${prefix}NS", tr = "${prefix}TR")
        whenever { jadeService.parseAccountExport(any()) }.thenReturn(export)
        val sut = createRepo()

        val added = sut.addQrDevice(byteArrayOf()).getOrThrow()

        assertEquals(WALLET_ID, added.walletId)
        assertEquals(null, added.customLabel)
    }

    @Test
    fun `a second qr export of a paired key from another seed is refused`() = test {
        val prefix = if (Env.network == Network.BITCOIN) "xpub" else "tpub"
        val scanned = knownUsb.copy(
            id = "jade:qr:deadbeef",
            transportType = TransportType.QR,
            xpubs = mapOf(NATIVE_SEGWIT_KEY to "${prefix}NS"),
            masterFingerprint = "deadbeef",
        )
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(scanned))
        whenever { jadeService.parseAccountExport(any()) }.thenReturn(
            accountExport(xpub = "${prefix}NS").copy(masterFingerprint = "0badf00d"),
        )
        val sut = createRepo()

        val result = sut.addQrDevice(byteArrayOf())

        assertIs<IllegalArgumentException>(result.exceptionOrNull())
        verify(hwWalletStore, never()).saveKnownDevices(any(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a qr export without taproot from a paired jade joins its wallet`() = test {
        val prefix = if (Env.network == Network.BITCOIN) "xpub" else "tpub"
        val paired = knownUsb.copy(xpubs = mapOf(NATIVE_SEGWIT_KEY to "${prefix}NS", TAPROOT_KEY to "${prefix}TR"))
        whenever { hwWalletStore.loadKnownDevices(HwWalletVendor.BLOCKSTREAM) }.thenReturn(listOf(paired))
        whenever { hwWalletStore.loadPendingNames() }.thenReturn(emptyMap())
        whenever { preActivityMetadataRepo.getAllPreActivityMetadata() }.thenReturn(Result.success(emptyList()))
        whenever { jadeService.parseAccountExport(any()) }.thenReturn(accountExport(xpub = "${prefix}NS"))
        val sut = createRepo()

        val added = sut.addQrDevice(byteArrayOf()).getOrThrow()

        assertEquals(WALLET_ID, added.walletId)
    }

    private fun qrExport(wpkh: String, tr: String) = JadeAccountExport(
        masterFingerprint = "deadbeef",
        accountIndex = 0u,
        accounts = listOf(
            JadeAccount(variant = JadeAddressVariant.WPKH, xpub = wpkh, derivationPath = "m/84'/1'/0'"),
            JadeAccount(variant = JadeAddressVariant.TR, xpub = tr, derivationPath = "m/86'/1'/0'"),
        ),
    )

    @Test
    fun `a qr export that fails to save is not reported as added`() = test {
        val xpub = if (Env.network == Network.BITCOIN) "xpubNS" else "tpubNS"
        whenever { jadeService.parseAccountExport(any()) }.thenReturn(accountExport(xpub = xpub))
        whenever { hwWalletStore.saveKnownDevices(any(), anyOrNull(), anyOrNull()) }
            .thenThrow(IllegalStateException("disk full"))
        val sut = createRepo()

        val result = sut.addQrDevice(byteArrayOf())

        assertIs<HwWalletSaveException>(result.exceptionOrNull())
        assertTrue(sut.state.value.knownDevices.isEmpty())
    }

    private fun accountExport(xpub: String = "zpubNS", accountIndex: UInt = 0u) = JadeAccountExport(
        masterFingerprint = "deadbeef",
        accountIndex = accountIndex,
        accounts = listOf(
            JadeAccount(variant = JadeAddressVariant.WPKH, xpub = xpub, derivationPath = "m/84'/1'/0'"),
        ),
    )

    private companion object {
        const val USB_PATH = "/dev/bus/usb/001/007"
        const val USB_PATH_2 = "/dev/bus/usb/001/008"
        const val STALE_BLE_PATH = "ble:6B:7A:9B:16:C8:1C"
        const val EFUSE_MAC = "246F288F6B64"
        const val OTHER_EFUSE_MAC = "246F28A1B2C3"
        const val WALLET_ID = "jade:wallet"
        val NATIVE_SEGWIT_KEY = HwFundingAddressType.NATIVE_SEGWIT.settingsKey
        val TAPROOT_KEY = HwFundingAddressType.TAPROOT.settingsKey
        const val LEGACY_WALLET_ID = "jade:all-accounts-wallet"
        const val PASSPHRASE_WALLET_ID = "jade:passphrase-wallet"
        val ALL_ACCOUNT_TYPES = listOf(
            AccountType.LEGACY,
            AccountType.WRAPPED_SEGWIT,
            AccountType.NATIVE_SEGWIT,
            AccountType.TAPROOT,
        )
        val WITHOUT_TAPROOT = ALL_ACCOUNT_TYPES - AccountType.TAPROOT
    }
}
