package to.bitkit.wear.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import to.bitkit.wear.link.DataLayerTransport
import to.bitkit.wearlink.LinkTransport
import javax.inject.Singleton

/** A release build reaches the phone over the Wear Data Layer and has no other carrier. */
@Module
@InstallIn(SingletonComponent::class)
abstract class LinkTransportModule {
    @Binds
    @Singleton
    abstract fun bindLinkTransport(transport: DataLayerTransport): LinkTransport
}
