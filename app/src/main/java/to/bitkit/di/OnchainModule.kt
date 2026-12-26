package to.bitkit.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import to.bitkit.onchain.CoreOnchainEventActivities
import to.bitkit.onchain.LdkOnchainBackend
import to.bitkit.onchain.OnchainBackend
import to.bitkit.onchain.OnchainEventActivities

@Module
@InstallIn(SingletonComponent::class)
abstract class OnchainModule {

    @Suppress("unused")
    @Binds
    abstract fun bindOnchainBackend(backend: LdkOnchainBackend): OnchainBackend

    @Suppress("unused")
    @Binds
    abstract fun bindOnchainEventActivities(activities: CoreOnchainEventActivities): OnchainEventActivities
}
