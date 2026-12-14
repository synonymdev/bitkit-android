package to.bitkit.wearlink.testing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class SocketLinkTransportTest {
    @Test
    fun `the phone hears of the watch when the socket connects, and then lists it`() = runTest {
        val port = ServerSocket(0).use { it.localPort }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val watch = SocketLinkTransport(isServer = true, scope = scope, port = port)
            val phone = SocketLinkTransport(isServer = false, scope = scope, port = port)

            withContext(Dispatchers.Default) {
                withTimeout(10.seconds) {
                    val connected = async(start = CoroutineStart.UNDISPATCHED) { phone.nodeChanges.first() }
                    watch.attach {}
                    phone.attach {}
                    connected.await()
                }
            }

            assertEquals(listOf(SocketLinkTransport.NODE_ID), phone.nodes().map { it.id })
        } finally {
            scope.cancel()
        }
    }
}
