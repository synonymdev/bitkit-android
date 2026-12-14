package to.bitkit.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import to.bitkit.utils.Logger
import to.bitkit.watch.WatchDataLayerTransport
import to.bitkit.wearlink.LinkTransport
import to.bitkit.wearlink.testing.SocketLinkTransport
import java.io.File
import javax.inject.Singleton

/**
 * A debug build reaches the watch over the Wear Data Layer too, unless the file `files/wearlink-socket` exists in the
 * app's data: then it connects to a loopback TCP port instead, which `adb reverse` and `adb forward` bridge to a
 * watch emulator. That is how two emulators, which cannot pair over the Data Layer without a Google account, run the
 * pairing journeys; `journeys/wear/README.md` has the setup. The socket carrier is not part of a release build.
 */
@Module
@InstallIn(SingletonComponent::class)
object WatchLinkTransportModule {
    private const val TAG = "WatchLinkTransportModule"
    private const val SOCKET_MARKER = "wearlink-socket"

    @Provides
    @Singleton
    fun provideLinkTransport(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        dataLayer: WatchDataLayerTransport,
    ): LinkTransport {
        if (!File(context.filesDir, SOCKET_MARKER).exists()) return dataLayer
        Logger.warn("Using the debug socket link transport", context = TAG)
        return SocketLinkTransport(isServer = false, scope = CoroutineScope(SupervisorJob() + ioDispatcher))
    }
}
