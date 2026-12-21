package to.bitkit.nearby

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import to.bitkit.ext.bluetoothManager
import to.bitkit.ext.connectGattDirect
import to.bitkit.ext.nowMillis
import to.bitkit.utils.Logger
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Finds the closest nearby Bitkit wallet that serves a payment request and reads that request.
 *
 * While started it scans for the nearby service. From the first advertiser seen it collects
 * readings for [CANDIDATE_WINDOW], connects to the one with the strongest median signal at or above
 * [NearbyProtocol.MIN_RSSI] ([NearbyProtocol.closest]) and reads the request. While no phone qualifies yet
 * and some phone has fewer than [NearbyProtocol.MIN_READINGS], the window goes on in [CANDIDATE_WINDOW]
 * steps, up to [MAX_CANDIDATE_WINDOW].
 * Only payment requests ([payableNearbyRequest]) reach [onRequest], on the main thread. A device is then
 * skipped for [RETRY_AFTER], so the scanner keeps listening for others, and reads the device again if the
 * screen stayed open after rejecting its request.
 */
class NearbyScanner(
    private val context: Context,
    private val checkRequest: suspend (String) -> String? = { payableNearbyRequest(it) },
    private val onRequest: (String) -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val devices = mutableMapOf<String, BluetoothDevice>()
    private val readings = mutableMapOf<String, MutableList<Int>>()
    private var isScanning = false
    private var windowStartedAt = 0L
    private var isStarted = false
    private var session: ReadSession? = null
    private val scope = MainScope()
    private var checkJob: Job? = null

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handler.post { onCandidate(result.device, result.rssi) }
        }

        override fun onScanFailed(errorCode: Int) {
            Logger.warn("Failed nearby scan with error '$errorCode'", context = TAG)
            handler.post {
                isScanning = false
                handler.postDelayed(::restartScan, SCAN_RETRY_DELAY.inWholeMilliseconds)
            }
        }
    }

    @RequiresPermission(allOf = [Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT])
    fun start() {
        isStarted = true
        startScan()
    }

    @SuppressLint("MissingPermission") // Only reachable after start(), which requires the scan permissions.
    fun stop() {
        isStarted = false
        stopScan()
        handler.removeCallbacksAndMessages(null)
        checkJob?.cancel()
        session?.close()
        session = null
        devices.clear()
        readings.clear()
    }

    @SuppressLint("MissingPermission") // Scheduled only by a started scanner.
    private fun restartScan() = startScan()

    @RequiresPermission(Manifest.permission.BLUETOOTH_SCAN)
    private fun startScan() {
        if (isScanning || session != null || !isStarted) return
        val scanner = context.bluetoothManager.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: return
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(NearbyProtocol.SERVICE_UUID)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        runCatching { scanner.startScan(listOf(filter), settings, scanCallback) }
            .onSuccess { isScanning = true }
            .onFailure { Logger.warn("Failed to start nearby scan", it, context = TAG) }
    }

    @SuppressLint("MissingPermission") // Stops a scan that start() began with the scan permissions.
    private fun stopScan() {
        if (!isScanning) return
        runCatching { context.bluetoothManager.adapter?.bluetoothLeScanner?.stopScan(scanCallback) }
        isScanning = false
    }

    private fun onCandidate(device: BluetoothDevice, rssi: Int) {
        if (!isStarted || session != null) return
        if (NearbySkips.isSkipped(device.address, nowMillis())) return
        val isFirst = readings.isEmpty()
        devices[device.address] = device
        readings.getOrPut(device.address) { mutableListOf() } += rssi
        if (isFirst) {
            windowStartedAt = nowMillis()
            handler.postDelayed(::connectToClosest, CANDIDATE_WINDOW.inWholeMilliseconds)
        }
    }

    @SuppressLint("MissingPermission") // Scheduled only by a started scanner.
    private fun connectToClosest() {
        val closest = NearbyProtocol.closest(readings)?.let(devices::get)
        val isWindowOpen = nowMillis() - windowStartedAt < MAX_CANDIDATE_WINDOW.inWholeMilliseconds
        if (closest == null && isStarted && isWindowOpen && NearbyProtocol.needsMoreReadings(readings)) {
            handler.postDelayed(::connectToClosest, CANDIDATE_WINDOW.inWholeMilliseconds)
            return
        }
        devices.clear()
        readings.clear()
        if (closest == null || !isStarted) return
        stopScan()
        session = ReadSession(closest).also { it.open() }
    }

    @SuppressLint("MissingPermission") // Called from a session that a started scanner opened.
    private fun finish(finished: ReadSession, device: BluetoothDevice, request: String?) {
        if (session !== finished) return
        finished.close()
        // The session stays set during the check, so no other device is read meanwhile. stop() cancels it.
        checkJob = scope.launch {
            val payment = request?.let { checkRequest(it) }
            // The decoder queue ignores stop()'s cancel, so a restarted scanner may own the session by now.
            if (session !== finished) return@launch
            if (request != null && payment == null) {
                Logger.warn("Ignored nearby request that is not a payment", context = TAG)
            }
            session = null
            NearbySkips.skip(device.address, nowMillis() + RETRY_AFTER.inWholeMilliseconds)
            if (payment != null) onRequest(payment)
            startScan()
        }
    }

    @SuppressLint("MissingPermission") // Opened only by a started scanner, which holds BLUETOOTH_CONNECT.
    private inner class ReadSession(private val device: BluetoothDevice) : BluetoothGattCallback() {
        private var gatt: BluetoothGatt? = null
        private var length = 0
        private val chunks = mutableListOf<ByteArray>()
        private var isDone = false
        private val timeout = Runnable { complete(null) }

        fun open() {
            handler.postDelayed(timeout, READ_TIMEOUT.inWholeMilliseconds)
            gatt = runCatching { device.connectGattDirect(context, this, BluetoothDevice.TRANSPORT_LE) }
                .onFailure { Logger.warn("Failed to connect to nearby device", it, context = TAG) }
                .getOrNull()
            if (gatt == null) complete(null)
        }

        fun close() {
            handler.removeCallbacks(timeout)
            runCatching {
                gatt?.disconnect()
                gatt?.close()
            }
            gatt = null
        }

        private fun complete(request: String?) {
            handler.post {
                if (isDone) return@post
                isDone = true
                finish(this, device, request)
            }
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when {
                status != BluetoothGatt.GATT_SUCCESS -> complete(null)
                newState == BluetoothProfile.STATE_CONNECTED -> {
                    if (!gatt.requestMtu(MTU)) gatt.discoverServices()
                }
                newState == BluetoothProfile.STATE_DISCONNECTED -> complete(null)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (!gatt.discoverServices()) complete(null)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS || !read(gatt, NearbyProtocol.META_UUID)) complete(null)
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            onRead(gatt, characteristic, value, status)
        }

        @Deprecated("Called instead of the variant with a value before API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            @Suppress("DEPRECATION")
            onRead(gatt, characteristic, characteristic.value ?: byteArrayOf(), status)
        }

        private fun onRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) return complete(null)
            if (characteristic.uuid == NearbyProtocol.META_UUID) {
                length = NearbyProtocol.requestLength(value) ?: return complete(null)
            } else {
                chunks += value
            }
            if (chunks.size < NearbyProtocol.chunksFor(length)) {
                if (!read(gatt, NearbyProtocol.DATA_UUIDS[chunks.size])) complete(null)
            } else {
                complete(NearbyProtocol.decode(chunks, length))
            }
        }

        private fun read(gatt: BluetoothGatt, uuid: UUID): Boolean {
            val characteristic = gatt.getService(NearbyProtocol.SERVICE_UUID)?.getCharacteristic(uuid) ?: return false
            return gatt.readCharacteristic(characteristic)
        }
    }

    private companion object {
        const val TAG = "NearbyScanner"
        const val MTU = 517
        val CANDIDATE_WINDOW: Duration = 500.milliseconds
        val MAX_CANDIDATE_WINDOW: Duration = 2.seconds
        val READ_TIMEOUT: Duration = 8.seconds
        val RETRY_AFTER: Duration = 10.seconds
        val SCAN_RETRY_DELAY: Duration = 5.seconds
    }
}

/**
 * When each device may be read again. It outlives a [NearbyScanner], since screens stop and recreate theirs when
 * they come back (Back from the send review), and would otherwise read the same phone again at once.
 */
internal object NearbySkips {
    private val skippedUntil = mutableMapOf<String, Long>()

    fun skip(address: String, untilMillis: Long) {
        skippedUntil[address] = untilMillis
    }

    fun isSkipped(address: String, nowMillis: Long): Boolean = (skippedUntil[address] ?: 0) > nowMillis
}
