package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyGrantAuthRequest
import com.synonym.bitkitcore.PubkyGrantSession
import com.synonym.bitkitcore.pubkyAwaitGrantAuth
import com.synonym.bitkitcore.pubkyCancelGrantAuth
import com.synonym.bitkitcore.pubkyRevokeGrantSession
import com.synonym.bitkitcore.pubkyStartGrantAuth
import com.synonym.paykit.DispatchAcknowledgment
import com.synonym.paykit.DispatchApproval
import com.synonym.paykit.DispatchApprovalReceipt
import com.synonym.paykit.dispatchAckApproval
import com.synonym.paykit.dispatchAuthUrl
import com.synonym.paykit.dispatchAwaitApproval

/**
 * The two answers Pubky Ring sends over the relay for one sign-in link: the grant of a homeserver session, which Bitkit
 * Core receives, and the signed approval of Bitkit's Paykit app, which Paykit receives.
 */
interface PaykitRingRelay {
    /** Starts a request, or the one [clientSecretKey] and [authSecret] name again. It listens for the grant at once. */
    suspend fun startGrant(
        capabilities: String,
        clientId: String,
        clientSecretKey: String?,
        authSecret: ByteArray?,
    ): PubkyGrantAuthRequest

    suspend fun awaitGrant(requestId: String): PubkyGrantSession
    suspend fun cancelGrant(requestId: String)
    suspend fun revoke(sessionSecret: String, clientId: String)

    /** The link for one request of both. */
    fun approvalLink(grantUrl: String, signedRequest: ByteArray, dispatchOrigin: String): String

    /** Reads the signed approval, or null when it isn't there yet. The relay keeps it. */
    suspend fun awaitApproval(approvalLink: String): DispatchApproval?
    suspend fun acknowledge(approvalLink: String, receipt: DispatchApprovalReceipt): DispatchAcknowledgment
}

/** [configure] sets Bitkit Core's Pubky client up, once, before a call that uses it. */
class PaykitSdkRingRelay(private val configure: suspend () -> Unit) : PaykitRingRelay {
    companion object {
        /** How long one call waits on the relay before it is made again. */
        private const val WAIT_SECONDS = 25u
    }

    override suspend fun startGrant(
        capabilities: String,
        clientId: String,
        clientSecretKey: String?,
        authSecret: ByteArray?,
    ): PubkyGrantAuthRequest {
        configure()
        return pubkyStartGrantAuth(capabilities, clientId, clientSecretKey, authSecret)
    }

    override suspend fun awaitGrant(requestId: String): PubkyGrantSession {
        configure()
        return pubkyAwaitGrantAuth(requestId, WAIT_SECONDS.toULong())
    }

    override suspend fun cancelGrant(requestId: String) {
        pubkyCancelGrantAuth(requestId)
    }

    override suspend fun revoke(sessionSecret: String, clientId: String) {
        configure()
        pubkyRevokeGrantSession(sessionSecret, clientId)
    }

    override fun approvalLink(grantUrl: String, signedRequest: ByteArray, dispatchOrigin: String) =
        dispatchAuthUrl(grantUrl, signedRequest, dispatchOrigin)

    override suspend fun awaitApproval(approvalLink: String) = dispatchAwaitApproval(approvalLink, WAIT_SECONDS)

    override suspend fun acknowledge(approvalLink: String, receipt: DispatchApprovalReceipt) =
        dispatchAckApproval(approvalLink, receipt)
}
