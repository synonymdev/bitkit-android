package to.bitkit.wear.di

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.StrictMode
import androidx.core.net.toUri
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import to.bitkit.wear.link.DataLayerTransport
import to.bitkit.wear.ui.MainActivity
import to.bitkit.wear.utils.Logger
import to.bitkit.wearlink.LinkTransport
import to.bitkit.wearlink.testing.SocketLinkTransport
import java.io.File
import javax.inject.Singleton

/**
 * A debug build reaches the phone over the Wear Data Layer too, unless the file `files/wearlink-socket` exists in the
 * app's data: then it listens on a loopback TCP port instead, which `adb forward` bridges to a phone emulator. That
 * is how two emulators, which cannot pair over the Data Layer without a Google account, run the pairing journeys;
 * `journeys/wear/README.md` has the setup. The socket carrier is not part of a release build.
 */
@Module
@InstallIn(SingletonComponent::class)
object LinkTransportModule {
    private const val TAG = "LinkTransportModule"
    private const val SOCKET_MARKER = "wearlink-socket"

    @Provides
    @Singleton
    fun provideLinkTransport(
        @ApplicationContext context: Context,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
        dataLayer: DataLayerTransport,
    ): LinkTransport {
        if (!hasSocketMarker(context)) return dataLayer
        Logger.warn("Using the debug socket link transport", context = TAG)
        return SocketLinkTransport(
            isServer = true,
            scope = CoroutineScope(SupervisorJob() + ioDispatcher),
            onOpen = { uri -> open(context, uri) },
        )
    }

    /**
     * Stands in for the phone's remote launch of the Pair screen. It starts from the application context, which
     * needs its own task flag; the activity is `singleTask`, so Recents still shows the app once.
     */
    @SuppressLint("WearRecents")
    private fun open(context: Context, uri: String) {
        val intent = Intent(Intent.ACTION_VIEW, uri.toUri(), context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { Logger.warn("Failed to open '$uri' for the debug socket", it, context = TAG) }
    }

    /** Looks for the marker file where it is asked, which may be the main thread at launch: one `stat`. */
    private fun hasSocketMarker(context: Context): Boolean {
        val policy = StrictMode.allowThreadDiskReads()
        return try {
            File(context.filesDir, SOCKET_MARKER).exists()
        } finally {
            StrictMode.setThreadPolicy(policy)
        }
    }
}
