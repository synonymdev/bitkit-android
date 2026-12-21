package to.bitkit.nearby

import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import android.bluetooth.le.ScanResult
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import to.bitkit.async.ServiceQueue
import to.bitkit.ext.runSuspendCatching
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NearbyScannerTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val adapter = BluetoothAdapter.getDefaultAdapter()
    private val callbacks = mutableMapOf<String, BluetoothGattCallback>()
    private val gatt = mock<BluetoothGatt>()
    private val delivered = mutableListOf<String>()

    @Before
    fun setUp() {
        shadowOf(adapter).setEnabled(true)
        val service = mock<BluetoothGattService> {
            on { getCharacteristic(any()) } doAnswer { characteristic(it.getArgument(0)) }
        }
        whenever(gatt.getService(NearbyProtocol.SERVICE_UUID)).thenReturn(service)
        whenever(gatt.readCharacteristic(any())).thenReturn(true)
    }

    @Test
    fun `a refusal that ends after a restart does not drop the next request`() {
        val refused = "bitcoin:?lightning=lnbcrt1refused&label=a&label=b"
        val payment = "lightning:lnbcrt1accepted"
        val release = CompletableDeferred<Unit>()
        val scanner = NearbyScanner(
            context,
            checkRequest = { request ->
                // Decodes on the core queue as payableNearbyRequest does, refusing [refused] once released.
                request.takeIf {
                    runSuspendCatching {
                        ServiceQueue.CORE.background {
                            if (request == refused) {
                                release.await()
                                error("refused")
                            }
                        }
                    }.isSuccess
                }
            },
            onRequest = { delivered += it },
        )

        val first = address()
        val second = address()

        scanner.start()
        read(first, refused)
        scanner.stop()
        scanner.start()
        connect(second)
        release.complete(Unit)
        idleQueue()
        serve(second, payment)
        idleQueue()

        assertEquals(listOf(payment), delivered)
        scanner.stop()
    }

    @Test
    fun `a request the check refuses is not delivered`() {
        val request = "bitcoin:?lightning=lnbcrt1x&label=a&label=b"
        val checked = mutableListOf<String>()
        val scanner = NearbyScanner(
            context,
            checkRequest = {
                checked += it
                null
            },
            onRequest = { delivered += it },
        )

        scanner.start()
        read(address(), request)

        assertEquals(listOf(request), checked)
        assertEquals(emptyList(), delivered)
        scanner.stop()
    }

    private fun read(address: String, request: String) {
        connect(address)
        serve(address, request)
    }

    /** Reports [address] in range until the scanner connects to it. */
    private fun connect(address: String) {
        val device = mock<BluetoothDevice> {
            on { this.address } doReturn address
            on { connectGatt(any(), any(), any(), any<Int>()) } doAnswer {
                callbacks[address] = it.getArgument(2)
                gatt
            }
        }
        val scanCallback = shadowOf(adapter.bluetoothLeScanner).scanCallbacks.single()
        repeat(NearbyProtocol.MIN_READINGS) {
            @Suppress("DEPRECATION")
            scanCallback.onScanResult(0, ScanResult(device, null, NearbyProtocol.MIN_RSSI + 20, 0))
        }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
    }

    /** Answers the scanner's reads of [address] with [request]. */
    private fun serve(address: String, request: String) {
        val callback = callbacks.getValue(address)
        val bytes = requireNotNull(NearbyProtocol.encodeRequest(request))
        callback.onCharacteristicRead(
            gatt,
            characteristic(NearbyProtocol.META_UUID),
            NearbyProtocol.meta(bytes),
            BluetoothGatt.GATT_SUCCESS,
        )
        repeat(NearbyProtocol.chunksFor(bytes.size)) { index ->
            callback.onCharacteristicRead(
                gatt,
                characteristic(NearbyProtocol.DATA_UUIDS[index]),
                NearbyProtocol.chunk(bytes, index),
                BluetoothGatt.GATT_SUCCESS,
            )
        }
        idle()
    }

    private fun characteristic(uuid: UUID) = mock<BluetoothGattCharacteristic> { on { this.uuid } doReturn uuid }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Lets the core queue finish and its result reach the main looper. */
    private fun idleQueue() {
        runBlocking { ServiceQueue.CORE.background { } }
        idle()
    }

    /** A new address each time, since [NearbySkips] skips a read device across scanners and tests. */
    private fun address() = "AA:00:00:00:%02X:%02X".format(nextAddress / 256, nextAddress++ % 256)

    private companion object {
        var nextAddress = Random.nextInt(0, 60_000)
    }
}
