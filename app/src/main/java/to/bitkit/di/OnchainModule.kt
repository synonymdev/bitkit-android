package to.bitkit.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import to.bitkit.onchain.CoreOnchainEventActivities
import to.bitkit.onchain.LdkOnchainBackend
import to.bitkit.onchain.LdkOnchainReader
import to.bitkit.onchain.OnchainBackend
import to.bitkit.onchain.OnchainEventActivities
import to.bitkit.onchain.OnchainReader

@Module
@InstallIn(SingletonComponent::class)
abstract class OnchainModule {

    @Suppress("unused")
    @Binds
    abstract fun bindOnchainBackend(backend: LdkOnchainBackend): OnchainBackend

    @Suppress("unused")
    @Binds
    abstract fun bindOnchainReader(reader: LdkOnchainReader): OnchainReader

    @Suppress("unused")
    @Binds
    abstract fun bindOnchainEventActivities(activities: CoreOnchainEventActivities): OnchainEventActivities
}
