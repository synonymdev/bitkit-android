package to.bitkit.services

import com.synonym.bitkitcore.PubkyAuthDetails
import com.synonym.bitkitcore.PubkyGrantSession
import com.synonym.bitkitcore.PubkyProfileSnapshot
import com.synonym.bitkitcore.PubkyProfileUpdate
import com.synonym.bitkitcore.approvePubkyAuth
import com.synonym.bitkitcore.defaultPubkyClientConfig
import com.synonym.bitkitcore.fetchPubkyFileBounded
import com.synonym.bitkitcore.fetchPubkyFollows
import com.synonym.bitkitcore.fetchPubkyProfileWithRevision
import com.synonym.bitkitcore.listPubkyDirectoryPage
import com.synonym.bitkitcore.normalizePubkyPublicKey
import com.synonym.bitkitcore.parsePubkyAuthUrl
import com.synonym.bitkitcore.pubkyAppProfileSessionCapabilities
import com.synonym.bitkitcore.pubkyApproveGrantAuth
import com.synonym.bitkitcore.pubkyConfigureClient
import com.synonym.bitkitcore.pubkyDeliverCompanionMessage
import com.synonym.bitkitcore.pubkyDiscardPreparedGrantSignUp
import com.synonym.bitkitcore.pubkyGrantSignIn
import com.synonym.bitkitcore.pubkyGrantSignUp
import com.synonym.bitkitcore.pubkyImportGrantSession
import com.synonym.bitkitcore.pubkyPrepareGrantSignUp
import com.synonym.bitkitcore.pubkyPublicKeyFromSecret
import com.synonym.bitkitcore.pubkyRepublishIdentity
import com.synonym.bitkitcore.pubkyRevokeGrantSession
import com.synonym.bitkitcore.pubkyRevokeGrantsForPath
import com.synonym.bitkitcore.pubkySecretKeyFromMnemonic
import com.synonym.bitkitcore.pubkySessionDelete
import com.synonym.bitkitcore.pubkySessionGet
import com.synonym.bitkitcore.pubkySessionPut
import com.synonym.bitkitcore.publishPubkyProfile
import com.synonym.bitkitcore.uploadPubkyAppAvatar
import com.synonym.bitkitcore.wakeSignPubkyProof
import com.synonym.paykit.AppRequestView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.lightningdevkit.ldknode.Network
import to.bitkit.async.ServiceQueue
import to.bitkit.data.PubkyStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.env.Env
import to.bitkit.ext.fromHex
import to.bitkit.ext.isPubkyConnectionFailure
import to.bitkit.ext.isPubkySessionUnauthorized
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyProfileData
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.paykit.PaykitHomeserver
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import com.synonym.bitkitcore.deletePubkyProfile as coreDeletePubkyProfile
import com.synonym.paykit.readAppRequest as paykitReadAppRequest

/**
 * Pubky identity on bitkit-core: the grant session, sign-in and sign-up, auth approval, profile and public reads.
 * bitkit-core holds one live session; this service keeps its secret in the keychain and restores it once per process.
 */
@Singleton
class PubkyService @Inject constructor(
    private val keychain: Keychain,
    private val pubkyStore: PubkyStore,
) {
    companion object {
        private const val TAG = "PubkyService"

        /** Maximum wait for a Pubky authorization network response. */
        internal val AUTHORIZATION_TIMEOUT = 30.seconds

        /** Most follows read for one identity. */
        private const val FOLLOWS_MAX_ENTRIES = 10_000u

        /** Grant client id; the same one Paykit v0.1 used, so its stored sessions restore. */
        val clientId: String
            get() = if (Env.network == Network.BITCOIN) "bitkit.to" else "staging.bitkit.to"

        /** Bitkit's profile copy, which Paykit v0.1 wrote: it holds the tags, and a profile from before pubky.app. */
        private const val BITKIT_PROFILE_COPY_PATH = "/pub/paykit/profile.json"

        /** Largest Bitkit profile copy read. */
        private const val BITKIT_PROFILE_COPY_MAX_BYTES = 262_144uL

        /** Where Paykit v0.1 kept Bitkit's profile copy; every v0.1 session holds it. */
        private const val BITKIT_PROFILE_COPY_CAPABILITY = "/pub/paykit/:rw"

        /** Where Paykit v0.1 published payment endpoints, one file per method, beside its own state files. */
        private const val LEGACY_PAYKIT_PATH = "/pub/paykit/v0/"
        private val LEGACY_PAYKIT_STATE_FILES = setOf("app-registry.json", "shared-state.bin")

        /** Where Bitkit 2.6.0 to 3.2.0 published its Paykit v0.1 payment endpoints. */
        private const val LEGACY_BITKIT_ENDPOINTS_PATH = "/pub/paykit/v0/apps/bitkit/endpoints/"
        private const val LEGACY_LIST_PAGE_SIZE: UShort = 100u

        /** How often and how long a new identity's sign-up is tried again while the connection fails. */
        private const val SIGN_UP_ATTEMPTS = 3
        private val SIGN_UP_RETRY_DELAY = 1.seconds
        private val SIGN_UP_RETRY_WINDOW = 10.seconds

        /**
         * Capabilities Bitkit's own session asks for: the pubky.app profile and Bitkit's profile copy. A session from
         * before 3.2.0 holds only the copy's, so a restore asks for that alone, and a pubky.app write signs in again.
         */
        fun sessionCapabilities(): String = "${pubkyAppProfileSessionCapabilities()},$BITKIT_PROFILE_COPY_CAPABILITY"

        fun deriveSecretKey(mnemonic: String): String = pubkySecretKeyFromMnemonic(mnemonicPhrase = mnemonic)

        /**
         * What the Paykit wallet needs of the identity's own session: the Dispatch paths (Dispatch spec 3.4), and the
         * folders of Bitkit's roles in Paykit (Paykit spec 3.4), which Pubky Ring grants with the app.
         */
        private val DISPATCH_CAPABILITIES = listOf(
            "/pub/pubky-dispatch/v1/:rw",
            "/priv/pubky-dispatch/v1/signer-backup.json:rw",
            "/priv/paykit/v1/payer/:rw",
            "/priv/paykit/v1/payee/:rw",
            "/priv/paykit/v1/settlements/:rw",
        )

        // The record of the app [appId] (Dispatch spec 4.1), the one path the user can't decline when approving it.
        private fun appRecordCapability(appId: String) =
            "/pub/pubky-dispatch/v1/apps/${PubkyPublicKeyFormat.zBase32(appId.fromHex())}.json:rw"
    }

    private val configureMutex = Mutex()
    private var isConfigured = false
    private val identityRepublisher = PubkyIdentityRepublisher(CoroutineScope(ServiceQueue.PUBKY.queueContext)) {
        initialize()
        pubkyRepublishIdentity(it)
    }

    @Volatile
    private var session: PubkyGrantSession? = null

    /** While a sign-up from a link runs, [prepareSignUp] looks up nothing. */
    @Volatile
    private var isLinkSignUpRunning = false

    /** The live session secret of [publicKey], for the Paykit host's homeserver. Null when it is not signed in. */
    fun sessionSecret(publicKey: String): String? = ownSessionSecret(publicKey)

    /** As [sessionSecret], but null too while that session lacks some of the wallet's paths. */
    fun dispatchSessionSecret(publicKey: String): String? =
        ownSession(publicKey)?.takeIf { it.hasDispatchAccess() }?.sessionSecret

    /**
     * The Paykit wallet writes its paths through the identity's own session. A session restored with an older scope
     * lacks some of them, so it is replaced by a fresh sign-in, never kept beside a second one. Only the signed-in
     * identity's session is extended. Returns whether it was replaced.
     */
    suspend fun ensureDispatchSession(secretKeyHex: String): Boolean = pubkyCall {
        val current = checkNotNull(session) { "No Pubky session to extend" }
        if (!PubkyPublicKeyFormat.matches(current.publicKey, pubkyPublicKeyFromSecret(secretKeyHex))) {
            throw PubkySessionIdentityError()
        }
        if (!lacksDispatchAccess()) return@pubkyCall false
        signIn(secretKeyHex, dispatchSessionCapabilities())
        true
    }

    /** Whether [ensureDispatchSession] would have to replace the session. */
    fun lacksDispatchAccess(): Boolean = session?.hasDispatchAccess() == false

    suspend fun initialize() = configureMutex.withLock {
        if (isConfigured) return@withLock
        val config = defaultPubkyClientConfig().let {
            if (Env.isLocalE2eBackend) it.copy(localTestnetHost = Env.e2eLocalHost) else it
        }
        pubkyConfigureClient(config)
        isConfigured = true
    }

    suspend fun initializeAndImportSession(secret: String): Result<String> = pubkyCall {
        runSuspendCatching { importSession(secret) }
    }

    // region Session management

    suspend fun importSession(secret: String): String = pubkyCall {
        val imported = pubkyImportGrantSession(
            sessionSecret = secret,
            clientId = clientId,
            capabilities = BITKIT_PROFILE_COPY_CAPABILITY,
            secretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)?.takeIf { it.isNotBlank() },
        )
        activate(imported, secretKeyHex = null)
        imported.publicKey
    }

    fun currentPublicKey(): String? = session?.publicKey

    /** Revokes the session, then forgets it. A failed or cancelled revocation keeps it, so a retry revokes it. */
    suspend fun signOut(): Unit = cancellableCall {
        session?.let { pubkyRevokeGrantSession(it.sessionSecret, clientId) }
        clearSessionAccess()
    }

    /** Ends the session at the homeserver and here. What is saved stays, so the identity can sign in again. */
    suspend fun revokeSession(): Unit = cancellableCall {
        val ended = session ?: return@cancellableCall
        session = null
        pubkyRevokeGrantSession(ended.sessionSecret, clientId)
    }

    /**
     * Whether the homeserver says that the grant of [sessionSecret] is over. Only asked right after it refused that
     * session: one that it takes again by then would end with this.
     */
    suspend fun isGrantOver(sessionSecret: String): Boolean = runSuspendCatching {
        pubkyCall { pubkyRevokeGrantSession(sessionSecret, clientId) }
    }.onFailure { Logger.warn("Failed to learn why a session was refused", it, context = TAG) }.isSuccess

    /**
     * Whether the homeserver still takes [sessionSecret], which Pubky Ring granted with Bitkit's app [appId], or says
     * that its grant is over. Null when it says neither.
     */
    suspend fun isAppGrantStanding(sessionSecret: String, appId: String): Boolean? = runSuspendCatching {
        pubkyCall { pubkyImportGrantSession(sessionSecret, clientId, appRecordCapability(appId), secretKeyHex = null) }
    }.fold(
        onSuccess = { true },
        onFailure = { if (it.isPubkySessionUnauthorized() && isGrantOver(sessionSecret)) false else null },
    )

    /**
     * Deletes the payment endpoints Paykit v0.1 published for [expectedIdentity]. Contacts still on that version would
     * keep paying them, and no Bitkit since reads or removes them.
     */
    suspend fun removeLegacyPaymentEndpoints(expectedIdentity: String): Unit = cancellableCall {
        deleteLegacyPaymentEndpoints(expectedIdentity, requireSessionFor(expectedIdentity))
    }

    suspend fun clearSessionAccess(): Unit = ServiceQueue.PUBKY.background {
        session = null
        keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        keychain.delete(Keychain.Key.PAYKIT_SESSION.name)
        keychain.delete(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    // endregion

    // region Key derivation

    suspend fun secretKeyFromMnemonic(mnemonic: String): String = pubkyCall {
        deriveSecretKey(mnemonic)
    }

    suspend fun publicKeyFromSecret(secretKeyHex: String): String = pubkyCall {
        pubkyPublicKeyFromSecret(secretKeyHex)
    }

    // endregion

    // region Wake

    /** Signs a wake gateway registration message for its `pk:` proof. */
    suspend fun signWakeRegistration(secretKeyHex: String, message: String): String = ServiceQueue.CORE.background {
        wakeSignPubkyProof(secretKeyHex = secretKeyHex, message = message)
    }

    // endregion

    // region Homeserver auth

    /**
     * Looks up, ahead of its sign-up, whether [publicKey] has a homeserver record. True when it has none, so it has no
     * profile to read, and a sign-up within the next minute looks less. Nothing is published. It fails while
     * [registerIdentity] runs, as that sign-up would take the answer.
     */
    suspend fun prepareSignUp(publicKey: String): Boolean = cancellableCall {
        check(!isLinkSignUpRunning) { "A sign-up from a link is running" }
        pubkyPrepareGrantSignUp(publicKey)
    }

    /** Forgets what [prepareSignUp] found, when its page is left without a sign-up. */
    fun discardPreparedSignUp() = pubkyDiscardPreparedGrantSignUp()

    suspend fun signUp(secretKeyHex: String, homeserverZ32: String, signupCode: String?) {
        val registered = register(secretKeyHex, homeserverZ32, signupCode)
        pubkyCall { activate(registered, secretKeyHex) }
    }

    /**
     * Signs up for a link without activating the session, so the caller can authorize the app first. None of its tries
     * takes an answer of [prepareSignUp], which an open profile form asked for its own sign-up.
     */
    suspend fun registerIdentity(
        secretKeyHex: String,
        homeserverZ32: String,
        signupCode: String?,
    ): PubkyGrantSession = try {
        // On the queue the looks begin on, so none begins between the two.
        pubkyCall {
            isLinkSignUpRunning = true
            discardPreparedSignUp()
        }
        register(secretKeyHex, homeserverZ32, signupCode)
    } finally {
        isLinkSignUpRunning = false
    }

    /**
     * The lookup of a new identity's record often fails at first, so a failed connection is tried again with the same
     * [signupCode].
     */
    private suspend fun register(
        secretKeyHex: String,
        homeserverZ32: String,
        signupCode: String?,
    ): PubkyGrantSession {
        val startedAt = TimeSource.Monotonic.markNow()
        repeat(SIGN_UP_ATTEMPTS - 1) { attempt ->
            runSuspendCatching { grantSignUp(secretKeyHex, homeserverZ32, signupCode) }
                .onSuccess { return it }
                .onFailure {
                    if (!it.isPubkyConnectionFailure() || startedAt.elapsedNow() >= SIGN_UP_RETRY_WINDOW) throw it
                    Logger.warn("Retrying Pubky sign-up after a failed connection", it, context = TAG)
                }
            delay(SIGN_UP_RETRY_DELAY * (attempt + 1))
        }
        return grantSignUp(secretKeyHex, homeserverZ32, signupCode)
    }

    private suspend fun grantSignUp(secretKeyHex: String, homeserverZ32: String, signupCode: String?) = pubkyCall {
        pubkyGrantSignUp(
            secretKeyHex = secretKeyHex,
            homeserverPublicKey = homeserverZ32,
            signupCode = signupCode,
            clientId = clientId,
            capabilities = sessionCapabilities(),
        )
    }

    suspend fun activateRegisteredIdentity(registered: PubkyGrantSession, secretKeyHex: String) =
        ServiceQueue.PUBKY.background {
            runSuspendCatching { activate(registered, secretKeyHex) }.onFailure { clearSessionAccess() }.getOrThrow()
        }

    /** Signs in again, keeping the Dispatch paths when the identity's current session already holds them. */
    suspend fun signIn(secretKeyHex: String): Unit = pubkyCall {
        val current = session
        val keepsDispatch = current != null &&
            current.capabilities.split(',').containsAll(DISPATCH_CAPABILITIES) &&
            PubkyPublicKeyFormat.matches(current.publicKey, pubkyPublicKeyFromSecret(secretKeyHex))
        signIn(secretKeyHex, if (keepsDispatch) dispatchSessionCapabilities() else sessionCapabilities())
    }

    /** Signs in with the Dispatch paths, whether or not the identity still has a session to extend. */
    suspend fun signInForDispatch(secretKeyHex: String): Unit = pubkyCall {
        signIn(secretKeyHex, dispatchSessionCapabilities())
    }

    private suspend fun signIn(secretKeyHex: String, capabilities: String) {
        val signedIn = pubkyGrantSignIn(secretKeyHex, clientId = clientId, capabilities = capabilities)
        replaceSession(signedIn, secretKeyHex)
    }

    private fun dispatchSessionCapabilities(): String =
        (sessionCapabilities().split(',') + DISPATCH_CAPABILITIES).distinct().joinToString(",")

    /** Rebroadcasts the identity record when one exists. Returns false only when the network reports none. */
    suspend fun hasIdentityRecord(publicKey: String): Boolean = pubkyCall {
        pubkyRepublishIdentity(publicKey)
    }

    /** Rebroadcasts the identity record once it is due, waiting a few seconds at most. */
    suspend fun republishIdentityIfNeeded(publicKey: String? = null) {
        identityRepublisher.republishIfNeeded(publicKey ?: currentPublicKey() ?: return)
    }

    // endregion

    // region Auth approval

    suspend fun parseAuthUrl(url: String): PubkyAuthDetails = pubkyCall {
        parsePubkyAuthUrl(url)
    }

    /** Reads the request of an app that wants to join the identity, or fails unless [url] carries a complete one. */
    suspend fun readAppRequest(url: String): AppRequestView = pubkyCall { paykitReadAppRequest(url) }

    suspend fun validateSignupRequest(authorizationUrl: String?, homeserverPublicKey: String): Unit =
        pubkyCall {
            authorizationUrl?.let { parsePubkyAuthUrl(it) }
            normalizePubkyPublicKey(homeserverPublicKey)
            Unit
        }

    /** Throws unless [publicKey] decodes to an Ed25519 point. */
    suspend fun validatePublicKey(publicKey: String): Unit = pubkyCall {
        normalizePubkyPublicKey(publicKey)
        Unit
    }

    suspend fun approveAuth(
        authUrl: String,
        expectedCapabilities: String,
        approvedClientId: String,
        secretKeyHex: String,
    ) = pubkyCall {
        republishIdentityIfNeeded(publicKeyFromSecret(secretKeyHex))
        withTimeoutOrNull(AUTHORIZATION_TIMEOUT) {
            pubkyApproveGrantAuth(
                authUrl = authUrl,
                expectedCapabilities = expectedCapabilities,
                clientId = validatedApprovalClientId(authUrl, approvedClientId),
                secretKeyHex = secretKeyHex,
            )
        } ?: throw PubkyRingAuthTimeoutError()
    }

    /**
     * Makes the homeserver grant of an app that joins the identity. It isn't put in the queue behind other Pubky calls,
     * because Paykit waits less than a minute for it. Its errors keep their type, and none is logged here: their text
     * may quote [link], which holds the sign-in secret.
     */
    suspend fun approveAppGrant(link: String, clientId: String, capabilities: String, secretKeyHex: String) =
        pubkyApproveGrantAuth(
            authUrl = link,
            expectedCapabilities = capabilities,
            clientId = clientId,
            secretKeyHex = secretKeyHex,
        )

    /** Approves a legacy Pubky Ring signup's cookie authorization, which has no grant client to check. */
    suspend fun approveRingAuth(authUrl: String, secretKeyHex: String) = pubkyCall {
        republishIdentityIfNeeded(publicKeyFromSecret(secretKeyHex))
        withTimeoutOrNull(AUTHORIZATION_TIMEOUT) {
            approvePubkyAuth(authUrl, secretKeyHex)
        } ?: throw PubkyRingAuthTimeoutError()
    }

    /**
     * Sends [message], which this app signed, to the app whose sign-in link is [link]. Approves nothing. Its errors
     * keep their type, because they tell whether the message may have arrived.
     */
    suspend fun deliverCompanionMessage(link: String, claimType: String, message: ByteArray) =
        pubkyDeliverCompanionMessage(
            authUrl = link,
            queryParameter = PubkyAuthClaim.QUERY_PARAMETER,
            claimType = claimType,
            message = message,
        )

    /** Ends every homeserver grant of the identity whose rights name [path]: those of the app it is the record of. */
    suspend fun endAppGrants(path: String, secretKeyHex: String): Unit = pubkyCall {
        val ended = pubkyRevokeGrantsForPath(secretKeyHex = secretKeyHex, path = path)
        Logger.info("Ended '$ended' grants of a disconnected app", context = TAG)
    }

    internal fun validatedApprovalClientId(authUrl: String, approvedClientId: String): String {
        val details = parsePubkyAuthUrl(authUrl)
        if (PubkyAuthRequest.displayRelay(details.relay) == null) {
            throw PubkyAuthRequestError.InvalidUrl(IllegalArgumentException("Relay is not an http(s) URL"))
        }
        val requestClientId = details.clientId.orEmpty()
        if (approvedClientId.isBlank() || approvedClientId != requestClientId) {
            throw PubkyAuthRequestError.RequesterChanged
        }
        return requestClientId
    }

    // endregion

    // region File operations

    suspend fun fetchFile(uri: String, maxBytes: ULong): ByteArray = cancellableCall {
        fetchPubkyFileBounded(uri, maxBytes, timeoutMs = null) ?: throw PubkyFileNotFoundError()
    }

    suspend fun listPublicDirectoryPage(uri: String, cursor: String?, limit: UShort): List<String> =
        cancellableCall { listPubkyDirectoryPage(uri, cursor, limit) }

    // endregion

    // region Profile

    suspend fun fetchPubkyProfileWithRevision(publicKey: String): PubkyProfileSnapshot? = cancellableCall {
        fetchPubkyProfileWithRevision(publicKey, ownSessionSecret(publicKey))
    }

    suspend fun publishPubkyProfile(
        update: PubkyProfileUpdate,
        expectedRevision: String?,
        expectedIdentity: String,
    ): PubkyProfileSnapshot = pubkyCall {
        publishPubkyProfile(requireSessionFor(expectedIdentity), update, expectedRevision)
    }

    suspend fun deletePubkyProfile(expectedRevision: String, expectedIdentity: String) = pubkyCall {
        coreDeletePubkyProfile(requireSessionFor(expectedIdentity), expectedRevision)
    }

    suspend fun uploadPubkyAppAvatar(bytes: ByteArray, contentType: String, expectedIdentity: String): String =
        pubkyCall { uploadPubkyAppAvatar(requireSessionFor(expectedIdentity), bytes, contentType) }

    /** Bitkit's profile copy of [publicKey], through its session when signed in, or null when it has none. */
    suspend fun fetchBitkitProfileCopy(publicKey: String): PubkyProfileData? = cancellableCall {
        val bytes = when (val secret = ownSessionSecret(publicKey)) {
            null -> fetchPubkyFileBounded(publicFileUri(publicKey), BITKIT_PROFILE_COPY_MAX_BYTES, timeoutMs = null)
            else -> pubkySessionGet(secret, BITKIT_PROFILE_COPY_PATH, BITKIT_PROFILE_COPY_MAX_BYTES, timeoutMs = null)
        }
        bytes?.let { PubkyProfileData.fromBitkitProfileCopy(it) }
    }

    /** Writes Bitkit's profile copy, only while [expectedIdentity] is signed in. */
    suspend fun publishBitkitProfileCopy(data: PubkyProfileData, expectedIdentity: String) =
        pubkyCall {
            pubkySessionPut(requireSessionFor(expectedIdentity), BITKIT_PROFILE_COPY_PATH, data.toBitkitProfileCopy())
        }

    /** Deletes Bitkit's profile copy, if any, only while [expectedIdentity] is signed in. */
    suspend fun deleteBitkitProfileCopy(expectedIdentity: String) = pubkyCall {
        val secret = requireSessionFor(expectedIdentity)
        pubkySessionGet(secret, BITKIT_PROFILE_COPY_PATH, BITKIT_PROFILE_COPY_MAX_BYTES, timeoutMs = null)
            ?: return@pubkyCall
        // Another device may delete it between the two calls; gone is what the delete asked for.
        runSuspendCatching { pubkySessionDelete(secret, BITKIT_PROFILE_COPY_PATH) }.onFailure {
            if (!PaykitHomeserver.isMissingFile(it)) throw it
        }
    }

    suspend fun getContacts(publicKey: String): List<String> = cancellableCall {
        fetchPubkyFollows(publicKey, FOLLOWS_MAX_ENTRIES, ownSessionSecret(publicKey))
    }

    // endregion

    // A fresh sign-in of the same identity revokes the grant it replaces, so none is left live on the homeserver.
    private suspend fun replaceSession(granted: PubkyGrantSession, secretKeyHex: String) {
        val replaced = session?.takeIf {
            it.sessionSecret != granted.sessionSecret && PubkyPublicKeyFormat.matches(it.publicKey, granted.publicKey)
        }
        activate(granted, secretKeyHex)
        replaced?.let {
            runSuspendCatching { pubkyRevokeGrantSession(it.sessionSecret, clientId) }.onFailure { error ->
                Logger.warn("Failed to revoke the replaced Pubky session", error, context = TAG)
            }
        }
    }

    private suspend fun activate(granted: PubkyGrantSession, secretKeyHex: String?) {
        keychain.upsertString(Keychain.Key.PAYKIT_SESSION.name, granted.sessionSecret)
        when {
            secretKeyHex == null -> Unit
            keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name) ->
                keychain.delete(Keychain.Key.PUBKY_SECRET_KEY.name)

            else -> keychain.upsertString(Keychain.Key.PUBKY_SECRET_KEY.name, secretKeyHex)
        }
        session = granted
        val previousOwner = pubkyStore.data.first().ownerPublicKey
        if (previousOwner != null && !PubkyPublicKeyFormat.matches(previousOwner, granted.publicKey)) {
            pubkyStore.reset()
        }
    }

    // The flat files under /pub/paykit/v0/ but its state files, and every file of Bitkit's endpoints folder. Each file
    // is tried, and the first failure is thrown once all were.
    private suspend fun deleteLegacyPaymentEndpoints(publicKey: String, secret: String) {
        val flat = listLegacyPaths(publicKey, LEGACY_PAYKIT_PATH).filter {
            val name = it.removePrefix(LEGACY_PAYKIT_PATH)
            name.isNotEmpty() && '/' !in name && name !in LEGACY_PAYKIT_STATE_FILES
        }
        val bitkit = listLegacyPaths(publicKey, LEGACY_BITKIT_ENDPOINTS_PATH).filterNot { it.endsWith('/') }
        var failure: Throwable? = null
        (flat + bitkit).forEach { path ->
            runSuspendCatching { pubkySessionDelete(secret, path) }.onFailure {
                if (PaykitHomeserver.isMissingFile(it)) return@onFailure
                failure?.addSuppressed(it) ?: run { failure = it }
            }
        }
        failure?.let { throw it }
    }

    // A missing directory lists as an empty page; a page ending at the cursor is a repeat and ends the listing.
    private suspend fun listLegacyPaths(publicKey: String, directory: String): List<String> {
        val rawKey = requireNotNull(PubkyPublicKeyFormat.normalizedStored(publicKey)) { "Invalid Pubky public key" }
        val uri = "pubky://${rawKey.removePrefix("pubky")}$directory"
        val paths = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = listPubkyDirectoryPage(uri, cursor, LEGACY_LIST_PAGE_SIZE)
            val repeated = page.lastOrNull() == cursor
            if (!repeated) page.mapTo(paths) { "/" + it.removePrefix("pubky://").substringAfter('/') }
            cursor = page.lastOrNull()
        } while (!repeated && page.size >= LEGACY_LIST_PAGE_SIZE.toInt())
        return paths.filter { it.startsWith(directory) }
    }

    private fun ownSessionSecret(publicKey: String): String? = ownSession(publicKey)?.sessionSecret

    private fun ownSession(publicKey: String): PubkyGrantSession? =
        session?.takeIf { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }

    private fun PubkyGrantSession.hasDispatchAccess(): Boolean =
        capabilities.split(',').containsAll(DISPATCH_CAPABILITIES)

    private fun publicFileUri(publicKey: String): String {
        val rawKey = requireNotNull(PubkyPublicKeyFormat.normalizedStored(publicKey)) { "Invalid Pubky public key" }
        return "pubky://${rawKey.removePrefix("pubky")}$BITKIT_PROFILE_COPY_PATH"
    }

    private fun requireSessionFor(expectedIdentity: String): String =
        ownSessionSecret(expectedIdentity) ?: throw PubkyProfileIdentityChangedError()

    /** Ends with its caller, where [pubkyCall] runs on: for reads, and for writes a caller may give up on. */
    private suspend fun <T> cancellableCall(block: suspend CoroutineScope.() -> T): T =
        pubkyCall(ServiceQueue.PUBKY.queueContext.minusKey(Job), block)

    private suspend fun <T> pubkyCall(
        context: CoroutineContext = ServiceQueue.PUBKY.queueContext,
        block: suspend CoroutineScope.() -> T,
    ): T = ServiceQueue.PUBKY.background(context) {
        initialize()
        block()
    }
}

class PubkyRingAuthTimeoutError : AppError("Ring authorization timed out")

class PubkyFileNotFoundError : AppError("Pubky file not found")

/** The session isn't one of the identity whose key asks for it. */
class PubkySessionIdentityError : AppError("The Pubky session belongs to another identity")

/** The signed-in identity changed before a profile write, so it wrote nothing. */
class PubkyProfileIdentityChangedError : AppError("Pubky identity changed before the profile write")
