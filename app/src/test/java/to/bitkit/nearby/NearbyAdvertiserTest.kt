package to.bitkit.nearby

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Looper
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import to.bitkit.utils.Logger
import kotlin.test.assertEquals

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class NearbyAdvertiserTest {
    private val advertiser = mock<BluetoothLeAdvertiser>()
    private val adapter = mock<BluetoothAdapter> { on { bluetoothLeAdvertiser }.thenReturn(advertiser) }
    private val server = mock<BluetoothGattServer>()
    private val device = mock<BluetoothDevice>()
    private val manager = mock<BluetoothManager> { on { adapter }.thenReturn(adapter) }
    private val context = mock<Context> { on { getSystemService(Context.BLUETOOTH_SERVICE) }.thenReturn(manager) }
    private var failures = 0
    private lateinit var sut: NearbyAdvertiser

    @Before
    fun setUp() {
        Logger.reset()
        ShadowLog.clear()
        whenever(manager.openGattServer(any(), any())).thenReturn(server)
        whenever(server.addService(any())).thenReturn(true)
        whenever(server.sendResponse(any(), any(), any(), any(), anyOrNull())).thenReturn(true)
        sut = NearbyAdvertiser(context) { failures++ }
    }

    private fun serverCallback(): BluetoothGattServerCallback {
        val captor = argumentCaptor<BluetoothGattServerCallback>()
        verify(manager).openGattServer(any(), captor.capture())
        return captor.lastValue
    }

    private fun unansweredReads() = ShadowLog.getLogsForTag("APP").count { it.msg.contains("Sent no answer") }

    private fun reportServiceAdded(status: Int) {
        serverCallback().onServiceAdded(status, null)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `advertises only after the service is registered`() {
        sut.start(URI)
        verify(advertiser, never()).startAdvertising(any(), any(), any())

        reportServiceAdded(BluetoothGatt.GATT_SUCCESS)

        val settings = argumentCaptor<AdvertiseSettings>()
        verify(advertiser).startAdvertising(settings.capture(), any(), any())
        assertEquals(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH, settings.lastValue.txPowerLevel)
        assertEquals(0, failures)
    }

    @Test
    fun `does not advertise when the service is refused`() {
        whenever(server.addService(any())).thenReturn(false)

        sut.start(URI)

        verify(advertiser, never()).startAdvertising(any(), any(), any())
        verify(server).close()
        assertEquals(1, failures)
    }

    @Test
    fun `does not advertise when the service registration fails`() {
        sut.start(URI)

        reportServiceAdded(BluetoothGatt.GATT_FAILURE)

        verify(advertiser, never()).startAdvertising(any(), any(), any())
        verify(server).close()
        assertEquals(1, failures)
    }

    private fun readMeta(callback: BluetoothGattServerCallback) = callback.onCharacteristicReadRequest(
        device,
        REQUEST_ID,
        0,
        BluetoothGattCharacteristic(NearbyProtocol.META_UUID, 0, 0),
    )

    @Test
    fun `serves a new request from the open server`() {
        sut.start(URI)
        reportServiceAdded(BluetoothGatt.GATT_SUCCESS)

        sut.start(OTHER_URI)
        readMeta(serverCallback())

        verify(manager, times(1)).openGattServer(any(), any())
        val expected = NearbyProtocol.meta(OTHER_URI.toByteArray())
        verify(server).sendResponse(eq(device), eq(REQUEST_ID), eq(BluetoothGatt.GATT_SUCCESS), eq(0), eq(expected))
        assertEquals(0, unansweredReads())
    }

    @Test
    fun `serves a payer the chunks of the request it read the meta of`() {
        val first = "bitcoin:" + "a".repeat(NearbyProtocol.CHUNK_SIZE + 100)
        sut.start(first)
        reportServiceAdded(BluetoothGatt.GATT_SUCCESS)
        val callback = serverCallback()
        readMeta(callback)

        sut.start("bitcoin:" + "b".repeat(NearbyProtocol.CHUNK_SIZE + 100))
        callback.onCharacteristicReadRequest(
            device,
            REQUEST_ID,
            0,
            BluetoothGattCharacteristic(NearbyProtocol.DATA_UUIDS[1], 0, 0),
        )

        val expected = NearbyProtocol.chunk(first.toByteArray(), 1)
        verify(server).sendResponse(eq(device), eq(REQUEST_ID), eq(BluetoothGatt.GATT_SUCCESS), eq(0), eq(expected))
    }

    @Test
    fun `serves the current request after the payer disconnects`() {
        sut.start(URI)
        reportServiceAdded(BluetoothGatt.GATT_SUCCESS)
        val callback = serverCallback()
        readMeta(callback)

        callback.onConnectionStateChange(device, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_DISCONNECTED)
        sut.start(OTHER_URI)
        callback.onCharacteristicReadRequest(
            device,
            REQUEST_ID,
            0,
            BluetoothGattCharacteristic(NearbyProtocol.DATA_UUIDS[0], 0, 0),
        )

        val expected = NearbyProtocol.chunk(OTHER_URI.toByteArray(), 0)
        verify(server).sendResponse(eq(device), eq(REQUEST_ID), eq(BluetoothGatt.GATT_SUCCESS), eq(0), eq(expected))
    }

    @Test
    fun `fails a read that arrives after stop on its own server`() {
        sut.start(URI)
        reportServiceAdded(BluetoothGatt.GATT_SUCCESS)
        val callback = serverCallback()

        sut.stop()
        whenever(server.sendResponse(any(), any(), any(), any(), anyOrNull())).thenReturn(false)
        readMeta(callback)

        verify(server).sendResponse(eq(device), eq(REQUEST_ID), eq(BluetoothGatt.GATT_FAILURE), eq(0), anyOrNull())
        assertEquals(1, unansweredReads())
    }

    @Test
    fun `never answers a closed server's read on the new server`() {
        sut.start(URI)
        reportServiceAdded(BluetoothGatt.GATT_SUCCESS)
        val staleCallback = serverCallback()
        val newServer = mock<BluetoothGattServer>()
        whenever(newServer.addService(any())).thenReturn(true)
        whenever(manager.openGattServer(any(), any())).thenReturn(newServer)

        sut.stop()
        whenever(server.sendResponse(any(), any(), any(), any(), anyOrNull())).thenReturn(false)
        sut.start(OTHER_URI)
        readMeta(staleCallback)

        verify(server).sendResponse(eq(device), eq(REQUEST_ID), eq(BluetoothGatt.GATT_FAILURE), eq(0), anyOrNull())
        verify(newServer, never()).sendResponse(any(), any(), any(), any(), anyOrNull())
    }

    @Test
    fun `withdraw stops advertising and keeps the server open`() {
        sut.start(URI)
        reportServiceAdded(BluetoothGatt.GATT_SUCCESS)

        sut.withdraw()
        readMeta(serverCallback())

        verify(advertiser).stopAdvertising(any())
        verify(server, never()).close()
        verify(server).sendResponse(eq(device), eq(REQUEST_ID), eq(BluetoothGatt.GATT_FAILURE), eq(0), anyOrNull())
    }

    @Test
    fun `serves the next request from the server kept by withdraw`() {
        sut.start(URI)
        reportServiceAdded(BluetoothGatt.GATT_SUCCESS)

        sut.withdraw()
        sut.start(OTHER_URI)
        readMeta(serverCallback())

        verify(manager, times(1)).openGattServer(any(), any())
        verify(advertiser, times(2)).startAdvertising(any(), any(), any())
        val expected = NearbyProtocol.meta(OTHER_URI.toByteArray())
        verify(server).sendResponse(eq(device), eq(REQUEST_ID), eq(BluetoothGatt.GATT_SUCCESS), eq(0), eq(expected))
    }

    @Test
    fun `clears the service before closing the server`() {
        sut.start(URI)

        sut.stop()

        inOrder(server) {
            verify(server).clearServices()
            verify(server).close()
        }
    }

    private companion object {
        const val URI = "bitcoin:bcrt1qs04g2ka4pr9s3mv73nu32tvfy7r3cxd27wkyu8"
        const val OTHER_URI = "bitcoin:bcrt1qs04g2ka4pr9s3mv73nu32tvfy7r3cxd27wkyu8?amount=0.0001"
        const val REQUEST_ID = 7
    }
}
