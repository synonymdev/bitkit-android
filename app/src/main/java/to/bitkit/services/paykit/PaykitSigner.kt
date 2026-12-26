package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.paykit.AppApprovalOutcome
import com.synonym.paykit.AppSummaryView
import com.synonym.paykit.GrantApprover
import com.synonym.paykit.GrantException
import com.synonym.paykit.ResumedAppApprovals
import com.synonym.paykit.ReviewedApp
import com.synonym.paykit.RevokedApp
import com.synonym.paykit.WalletException
import com.synonym.paykit.WalletHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.ext.runSuspendCatching
import to.bitkit.utils.Logger
import kotlin.time.Duration.Companion.seconds

/** The calls of Paykit's `WalletHost` that sign with the identity's key, so the approvals run against fakes. */
interface PaykitSigner {
    /** The identity's apps, as this device's own records show them. */
    suspend fun apps(): List<AppSummaryView>

    /** Checks that the app behind [link] can be approved here. It signs and sends nothing. */
    suspend fun reviewApp(link: String): ReviewedApp

    /** Approves [app] once the user said yes. Paykit takes that once for each review, unless the signer is busy. */
    suspend fun approveApp(app: ReviewedApp): AppApprovalOutcome
    suspend fun resumeAppApprovals(): ResumedAppApprovals
    suspend fun revokeApp(appId: ByteArray): RevokedApp

    /** Ends every homeserver grant of the identity whose rights name [path]. */
    suspend fun endGrants(path: String)
}

/**
 * The signer's calls on [host]. Each resume also tells [onPeriodicWork] why its periodic work failed, if it did, or
 * [onUnfinishedStart] that the signer does nothing before a start of the account is finished.
 */
class PaykitSdkSigner(
    private val host: WalletHost,
    private val identitySecret: ByteArray,
    private val grants: GrantApprover,
    private val onPeriodicWork: (WalletException?) -> Unit,
    private val onUnfinishedStart: () -> Unit,
    private val endGrantsFor: suspend (path: String) -> Unit,
) : PaykitSigner {
    override suspend fun apps() = host.apps(identitySecret)

    override suspend fun reviewApp(link: String) = host.reviewApp(identitySecret, link)

    override suspend fun approveApp(app: ReviewedApp) = app.approve(identitySecret, grants)

    override suspend fun resumeAppApprovals(): ResumedAppApprovals {
        val resumed = try {
            host.resumeAppApprovals(identitySecret, grants)
        } catch (error: WalletException.ApprovalRefused) {
            // The call names no app, so Paykit refuses all of it only for this. What it refuses of the periodic work is
            // in the result.
            onUnfinishedStart()
            throw error
        }
        onPeriodicWork(resumed.periodicWorkError)
        return resumed
    }

    override suspend fun revokeApp(appId: ByteArray) = host.revokeApp(identitySecret, appId)

    override suspend fun endGrants(path: String) = endGrantsFor(path)
}

/**
 * Makes the homeserver grant of an app the user approved, through [approve], once per call. Paykit never repeats a
 * grant that may have been made, so only a failure that surely left nothing behind answers `NotSent`. It waits less
 * than a minute for the grant, so one that takes longer than [GRANT_LIMIT] is given up here, as unknown.
 *
 * Each call runs in [scope], see [runPaykitCall]. It never calls Paykit's signer, which waits for it.
 */
class PaykitGrantApprover(
    private val scope: CoroutineScope,
    private val secretKeyHex: suspend () -> String?,
    private val approve: suspend (link: String, clientId: String, capabilities: String, secretKeyHex: String) -> Unit,
) : GrantApprover {
    companion object {
        private const val TAG = "PaykitGrantApprover"

        /** How long one grant may take. */
        val GRANT_LIMIT = 30.seconds

        fun grantError(error: Throwable): GrantException = when (error) {
            is PubkyException.InvalidInput,
            is PubkyException.Refused,
            is PubkyException.InvalidCapabilities,
            is PubkyException.AuthFailed,
            is PubkyException.KeyException,
            -> GrantException.NotSent()

            else -> GrantException.Unknown()
        }
    }

    override suspend fun approveGrant(link: String, clientId: String, capabilities: String) = runPaykitCall(scope) {
        val secretKeyHex = secretKeyHex() ?: throw GrantException.NotSent()
        runSuspendCatching {
            withTimeoutOrNull(GRANT_LIMIT) { approve(link, clientId, capabilities, secretKeyHex) }
        }.getOrElse {
            // The kind of failure alone: its text may quote the link, which holds the sign-in secret.
            Logger.warn("Failed to grant an app its access: '${it::class.simpleName}'", context = TAG)
            throw grantError(it)
        } ?: run {
            Logger.warn("Timed out granting an app its access", context = TAG)
            throw GrantException.Unknown()
        }
    }
}
