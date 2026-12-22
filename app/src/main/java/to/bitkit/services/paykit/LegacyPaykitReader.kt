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
    val paymentAttempts: List<LegacyPaykitPaymentAttempt>,
    val receipts: List<LegacyPaykitReceipt>,
)

/** A payment this identity made or tried to make. Times are RFC 3339 texts, as in a receipt. */
class LegacyPaykitPaymentAttempt(
    val counterparty: String,
    val paymentRequestId: String,
    /** The period of a subscription it paid, null for a one-time request. */
    val periodStartsAt: String?,
    val periodEndsAt: String?,
    val attemptId: String,
    val amount: String,
    val asset: String,
    val admittedAt: String,
    val outcome: LegacyPaykitPaymentOutcome,
)

enum class LegacyPaykitPaymentOutcome { UNRESOLVED, SUCCEEDED, FAILED }

class LegacyPaykitReceipt(
    val counterparty: String,
    val appId: String,
    val receiptId: String,
    val paymentReference: String,
    val paymentRequestId: String?,
    val periodStartsAt: String?,
    val periodEndsAt: String?,
    val paymentEndpointIdentifier: String?,
    val amount: String?,
    val asset: String?,
    /** Whether this identity wrote it, for a payment it received; else the payee sent it. */
    val preparedLocally: Boolean,
    val recordedAt: String,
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
