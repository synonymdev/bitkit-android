package to.bitkit.async

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import to.bitkit.data.WalletSession
import to.bitkit.data.WalletSessionEnded
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.AppError
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import kotlin.coroutines.CoroutineContext

enum class ServiceQueue {
    LDK, CORE, PUBKY, FOREX, LOG, MIGRATION;

    private val scope by lazy { CoroutineScope(newSingleThreadDispatcher(name) + SupervisorJob()) }

    val queueContext: CoroutineContext get() = scope.coroutineContext

    fun <T> blocking(
        coroutineContext: CoroutineContext = scope.coroutineContext,
        block: suspend CoroutineScope.() -> T,
    ): T = runBlocking(coroutineContext) {
        runSuspendCatching { block() }.getOrElse { throw AppError(it) }
    }

    /** Runs [block] on this queue, unless its caller's wallet was wiped while it waited for its turn. */
    suspend fun <T> background(
        coroutineContext: CoroutineContext = scope.coroutineContext,
        block: suspend CoroutineScope.() -> T,
    ): T = withContext(coroutineContext) {
        WalletSession.requireCallerActive()
        runSuspendCatching { block() }.getOrElse { throw it as? WalletSessionEnded ?: AppError(it) }
    }
}

fun newSingleThreadDispatcher(id: String): ExecutorCoroutineDispatcher {
    val name = "$id-queue".lowercase()
    val threadFactory = ThreadFactory { Thread(it, name).apply { priority = Thread.NORM_PRIORITY - 1 } }
    return Executors.newSingleThreadExecutor(threadFactory).asCoroutineDispatcher()
}
