package to.bitkit.services.paykit

import com.synonym.paykit.NativeWallet
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.whenever

/** The seconds from now on at which the app has [wallet] stop waiting for its server, which does what [onStop] says. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun TestScope.stopsOf(wallet: NativeWallet, onStop: () -> Unit = {}): List<Long> {
    val stops = mutableListOf<Long>()
    val startedAtMs = currentTime
    doAnswer {
        stops += (currentTime - startedAtMs) / 1_000
        onStop()
    }.whenever(wallet).stopWaitingForDispatch()
    return stops
}
