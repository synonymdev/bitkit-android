package to.bitkit.services.paykit

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import to.bitkit.utils.AppError
import javax.inject.Inject

// bitkit-core's calls that read what Bitkit 3.2 kept with Paykit v0.1, with the names and types of the release that
// adds them. Until this app uses that release they only throw. The types and the stand-in go with it.

class LegacyPaykitContact(
    /** Without the `pubky` prefix, as are all keys here. */
    val publicKey: String,
    /** The name the user gave the contact. */
    val label: String?,
    /** The name the contact's public profile had. */
    val displayName: String?,
)

class LegacyPaykitBackup(
    /** The saved contacts, none of them blocked. */
    val contacts: List<LegacyPaykitContact>,
    val blockedPublicKeys: List<String>,
)

sealed class LegacyPaykitBackupException : AppError() {
    class InvalidBackup : LegacyPaykitBackupException()
    class UnsupportedVersion : LegacyPaykitBackupException()
    class IdentityMismatch : LegacyPaykitBackupException()

    /** Offline, or the homeserver is down or still holds an unfinished write. */
    class StateUnavailable : LegacyPaykitBackupException()
}

/** What goes in and comes out is secret: neither is ever logged. */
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

class UnavailableLegacyPaykitReader @Inject constructor() : LegacyPaykitReader {
    override suspend fun fetchLegacyPaykitState(
        expectedPublicKey: String,
        secretKeyHex: String,
        minimumGeneration: ULong,
    ): LegacyPaykitBackup? = throw LegacyPaykitBackupException.StateUnavailable()

    override fun readLegacyPaykitBackup(sdkStateHex: String, expectedPublicKey: String): LegacyPaykitBackup =
        throw LegacyPaykitBackupException.UnsupportedVersion()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class LegacyPaykitReaderModule {
    @Binds
    abstract fun bindLegacyPaykitReader(reader: UnavailableLegacyPaykitReader): LegacyPaykitReader
}
