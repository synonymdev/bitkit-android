package to.bitkit.repositories

import androidx.compose.runtime.Immutable
import com.synonym.bitkitcore.JadeException
import com.synonym.bitkitcore.urEncodeCryptoPsbt
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Device steps for a hardware wallet added by QR code. Nothing connects: the app shows a QR code for the
 * device to scan and, for signing, scans the device's answer back. [request] is what the screen shows,
 * and the screen ends it with [complete] or [cancel].
 */
@Singleton
class HwQrSigner @Inject constructor() {
    companion object {
        /** Small frames, which the Jade's camera reads quickly: about a version 6 QR code each. */
        const val PSBT_FRAGMENT_LENGTH = 80u

        /** The QR code a locked Jade shows to unlock in QR mode, answered through its PIN server. */
        const val UR_TYPE_JADE_PIN = "jade-pin"
    }

    private val _request = MutableStateFlow<HwQrRequest?>(null)
    val request = _request.asStateFlow()

    private val mutex = Mutex()

    /** The open request and what ends it, kept together so a late tap can't end the next request. */
    @Volatile
    private var pending: Pair<HwQrRequest, CompletableDeferred<String>>? = null

    /** Shows [psbt] as an animated QR code and returns the signed PSBT the device shows back. */
    suspend fun signPsbt(psbt: String): String {
        val frames = urEncodeCryptoPsbt(psbt, PSBT_FRAGMENT_LENGTH)
        return await(HwQrRequest.SignPsbt(frames.toImmutableList()))
    }

    /** Shows [address] for the device to check, and returns once the user is done. */
    suspend fun showAddress(address: String) {
        await(HwQrRequest.VerifyAddress(address))
    }

    /** Ends [request] with [result]; a tap on a screen that has already gone does nothing. */
    fun complete(request: HwQrRequest, result: String = "") {
        pending?.takeIf { it.first === request }?.second?.complete(result)
    }

    /** Ends [request] the way declining on the device does, so callers treat it as a decline. */
    fun cancel(request: HwQrRequest) {
        pending?.takeIf { it.first === request }?.second?.completeExceptionally(JadeException.UserCancelled())
    }

    private suspend fun await(request: HwQrRequest): String = mutex.withLock {
        val deferred = CompletableDeferred<String>()
        pending = request to deferred
        _request.update { request }
        try {
            deferred.await()
        } finally {
            pending = null
            _request.update { null }
        }
    }
}

@Immutable
sealed interface HwQrRequest {
    /** Show the unsigned PSBT as [frames], then scan the signed one. */
    data class SignPsbt(val frames: ImmutableList<String>) : HwQrRequest

    /** Show [address] for the device to scan and confirm on its own screen. */
    data class VerifyAddress(val address: String) : HwQrRequest
}
