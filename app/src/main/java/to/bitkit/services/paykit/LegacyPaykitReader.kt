package to.bitkit.services.paykit

import com.synonym.bitkitcore.LegacyPaykitBackup
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import com.synonym.bitkitcore.fetchLegacyPaykitState as fetchFromCore
import com.synonym.bitkitcore.readLegacyPaykitBackup as readWithCore

/** Reads what Bitkit 3.2 kept with Paykit v0.1. What goes in and comes out is secret: neither is ever logged. */
interface LegacyPaykitReader {
    /** What the homeserver holds now for the identity, null when it holds nothing. */
    suspend fun fetchLegacyPaykitState(
        expectedPublicKey: String,
        secretKeyHex: String,
        minimumGeneration: ULong,
    ): LegacyPaykitBackup?

    /** What the identity's exported SDK state holds, which is as old as the wallet backup it was in. */
    fun readLegacyPaykitBackup(sdkStateHex: String, expectedPublicKey: String): LegacyPaykitBackup
}

class CoreLegacyPaykitReader @Inject constructor() : LegacyPaykitReader {
    override suspend fun fetchLegacyPaykitState(
        expectedPublicKey: String,
        secretKeyHex: String,
        minimumGeneration: ULong,
    ): LegacyPaykitBackup? = fetchFromCore(expectedPublicKey, secretKeyHex, minimumGeneration)

    override fun readLegacyPaykitBackup(sdkStateHex: String, expectedPublicKey: String): LegacyPaykitBackup =
        readWithCore(sdkStateHex, expectedPublicKey)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class LegacyPaykitReaderModule {
    @Binds
    abstract fun bindLegacyPaykitReader(reader: CoreLegacyPaykitReader): LegacyPaykitReader
}
