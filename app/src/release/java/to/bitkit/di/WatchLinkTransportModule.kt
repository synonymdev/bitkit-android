package to.bitkit.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import to.bitkit.watch.WatchDataLayerTransport
import to.bitkit.wearlink.LinkTransport
import javax.inject.Singleton

/** A release build reaches the watch over the Wear Data Layer and has no other carrier. */
@Module
@InstallIn(SingletonComponent::class)
abstract class WatchLinkTransportModule {
    @Binds
    @Singleton
    abstract fun bindLinkTransport(transport: WatchDataLayerTransport): LinkTransport
}
