package to.bitkit.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import to.bitkit.data.WatchGuardState
import to.bitkit.data.WatchLinkStore
import to.bitkit.watch.KeystoreLinkKeys
import to.bitkit.wearlink.LinkKeyStore
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class WatchLinkModule {
    @Binds
    @Singleton
    abstract fun bindLinkKeyStore(keys: KeystoreLinkKeys): LinkKeyStore

    @Binds
    @Singleton
    abstract fun bindWatchGuardState(store: WatchLinkStore): WatchGuardState
}
