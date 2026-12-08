package to.bitkit.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import to.bitkit.watch.KeystoreLinkKeys
import to.bitkit.wearlink.LinkKeyStore
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class WatchLinkModule {
    @Binds
    @Singleton
    abstract fun bindLinkKeyStore(keys: KeystoreLinkKeys): LinkKeyStore
}
