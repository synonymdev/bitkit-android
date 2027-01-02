package to.bitkit.services.paykit

import com.synonym.bitkitcore.PubkyException
import com.synonym.bitkitcore.fetchPubkyFileBounded
import com.synonym.bitkitcore.pubkyPublicKeyFromBytes
import com.synonym.bitkitcore.pubkySessionDelete
import com.synonym.bitkitcore.pubkySessionGet
import com.synonym.bitkitcore.pubkySessionIsCurrent
import com.synonym.bitkitcore.pubkySessionListFiles
import com.synonym.bitkitcore.pubkySessionPut
import com.synonym.paykit.HomeserverException
import com.synonym.paykit.WalletHomeserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import to.bitkit.ext.PUBKY_SERVER_ANSWER
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyPublicKeyFormat
import kotlin.time.TimeSource

/**
 * Paykit v0.2's `WalletHomeserver` on the app's one Pubky grant session, read at each call and never restored here.
 * The signed-in identity's files go through that session; other identities' `/pub/` files are read publicly by their
 * `pubky://` address, and so are its own once the homeserver refuses the session: Paykit learns from them that this
 * app was removed.
 *
 * Paykit reads `Unavailable` and `Refused` as "nothing was sent", so a write that may have applied answers `Timeout`.
 * After `Refused` it goes on without the file for good, so only a session that doesn't cover the path answers that. One
 * that has to be opened again, or isn't there, is `Unavailable`, for Paykit to ask again later.
 *
 * Each call runs in [scope], see [runPaykitCall]. A write must not return before its request is over, so it has no
 * time limit of its own: Paykit starts the next write on a path once this one has returned, and the older could land
 * last.
 */
class PaykitHomeserver(
    private val scope: CoroutineScope,
    private val sessionSecret: (publicKey: String) -> String?,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /** As [sessionSecret], for what only a session can do: it may wait for one that is being restored. */
    private val restoredSessionSecret: suspend (publicKey: String) -> String? = { sessionSecret(it) },
) : WalletHomeserver {
    companion object {
        /** Largest file Paykit reads from a homeserver. */
        const val MAX_READ_BYTES: ULong = 5_242_880uL

        /** Limit of a lookup, after which it is asked for later: Paykit waits 10 seconds for a call. */
        const val LOOKUP_TIMEOUT_MS: ULong = 8_000uL

        /** How bitkit-core words a read that ended at its own limit, which it reports as any other lost connection. */
        private const val OVER_TIME_LIMIT = " exceeded its time limit of "

        /** How bitkit-core words the homeserver's answer 403 (`pubky/session.rs`). */
        private const val FORBIDDEN_REASON = "Pubky session rejected (HTTP 403)"

        fun readError(error: Throwable): HomeserverException = when {
            error is HomeserverException -> error
            isForbidden(error) -> HomeserverException.Refused()
            // bitkit-core reports a body over the read limit as invalid input that "exceeds ... bytes".
            error is PubkyException.InvalidInput && error.isOverReadLimit() ->
                HomeserverException.TooLarge(MAX_READ_BYTES)

            error is PubkyException.Transport && OVER_TIME_LIMIT in error.reason -> HomeserverException.Timeout()
            else -> HomeserverException.Unavailable()
        }

        /** Only a refusal proves the write did not take effect; anything else may have applied. */
        fun writeError(error: Throwable): HomeserverException = when (error) {
            is HomeserverException -> error
            is PubkyException -> when (error) {
                is PubkyException.Identity if isForbidden(error) -> HomeserverException.Refused()
                is PubkyException.Identity, is PubkyException.AuthFailed, is PubkyException.Refused ->
                    HomeserverException.Unavailable()

                is PubkyException.ConcurrentUpdate, is PubkyException.FetchFailed,
                is PubkyException.InvalidCapabilities, is PubkyException.InvalidInput,
                is PubkyException.KeyException, is PubkyException.NoActiveFlow,
                is PubkyException.ProfileNotFound, is PubkyException.ProfileParseFailed,
                is PubkyException.ResolutionFailed, is PubkyException.SignupCodeRejected,
                is PubkyException.Transport, is PubkyException.WriteFailed,
                -> HomeserverException.Timeout()
            }

            else -> HomeserverException.Timeout()
        }

        /** A delete the homeserver answered 404: the file is already gone, which is what the delete asked for. */
        fun isMissingFile(error: Throwable): Boolean =
            error is PubkyException.WriteFailed && "${PUBKY_SERVER_ANSWER}404 " in error.reason

        private fun isForbidden(error: Throwable): Boolean =
            error is PubkyException.Identity && error.reason == FORBIDDEN_REASON

        /** bitkit-core answers `Identity` for a refused call and `AuthFailed` once restoring the session is refused. */
        private fun isRefusedSession(error: Throwable): Boolean =
            error is PubkyException.Identity || error is PubkyException.AuthFailed

        private fun PubkyException.InvalidInput.isOverReadLimit() = " exceeds " in reason && reason.endsWith(" bytes")

        private fun isPublic(path: String) = path.startsWith("/pub/")

        private fun publicKey(identity: ByteArray): String =
            runCatching { pubkyPublicKeyFromBytes(identity) }.getOrElse { throw HomeserverException.Unavailable() }
    }

    // Paykit gives the call up after [limitMs], so the wait for the session and all its reads together take no longer.
    override suspend fun get(identity: ByteArray, path: String, limitMs: ULong): ByteArray? = runPaykitCall(scope) {
        val started = timeSource.markNow()

        // No read begins once none is left.
        fun left() = (limitMs.toLong() - started.elapsedNow().inWholeMilliseconds).takeIf { it > 0 }?.toULong()
            ?: throw HomeserverException.Timeout()

        val publicKey = publicKey(identity)
        runSuspendCatching {
            val secret = if (isPublic(path)) {
                sessionSecret(publicKey)
            } else {
                withTimeoutOrNull(left().toLong()) { restoredSessionSecret(publicKey) }
            } ?: return@runSuspendCatching getPublic(publicKey, path, left())
            runSuspendCatching { pubkySessionGet(secret, path, MAX_READ_BYTES, left()) }.getOrElse {
                if (isPublic(path) && isRefusedSession(it)) getPublic(publicKey, path, left()) else throw it
            }
        }.getOrElse { throw readError(it) }
    }

    override suspend fun put(identity: ByteArray, path: String, bytes: ByteArray) = runPaykitCall(scope) {
        val secret = ownSessionSecret(identity)
        runSuspendCatching { pubkySessionPut(secret, path, bytes) }.getOrElse { throw writeError(it) }
    }

    override suspend fun delete(identity: ByteArray, path: String) = runPaykitCall(scope) {
        val secret = ownSessionSecret(identity)
        runSuspendCatching { pubkySessionDelete(secret, path) }.getOrElse {
            if (!isMissingFile(it)) throw writeError(it)
        }
    }

    // Every name in the folder or an error, as a shorter list would say that nothing more was moved there.
    override suspend fun list(identity: ByteArray, folder: String): List<String> = runPaykitCall(scope) {
        runSuspendCatching {
            lookUp(identity) { secret, limitMs -> pubkySessionListFiles(secret, folder, limitMs) }
        }.getOrElse {
            // A page over the read limit says nothing of the size of a file, so it isn't too large but unavailable.
            throw if (isForbidden(it)) HomeserverException.Refused() else HomeserverException.Unavailable()
        }
    }

    // Looked up past every cache. Without an answer it is asked for later, as Paykit wants no guess.
    override suspend fun sessionIsCurrent(identity: ByteArray): Boolean = runPaykitCall(scope) {
        runSuspendCatching {
            lookUp(identity) { secret, limitMs -> pubkySessionIsCurrent(secret, limitMs) }
        }.getOrElse { throw HomeserverException.Unavailable() }
    }

    // The wait for the session and the lookup together take no longer than [LOOKUP_TIMEOUT_MS].
    private suspend fun <T> lookUp(identity: ByteArray, ask: suspend (secret: String, limitMs: ULong) -> T): T {
        val started = timeSource.markNow()
        val secret = withTimeoutOrNull(LOOKUP_TIMEOUT_MS.toLong()) { ownSessionSecret(identity) }
        val leftMs = LOOKUP_TIMEOUT_MS.toLong() - started.elapsedNow().inWholeMilliseconds
        if (secret == null || leftMs <= 0) throw HomeserverException.Unavailable()
        return ask(secret, leftMs.toULong())
    }

    private suspend fun getPublic(publicKey: String, path: String, limitMs: ULong): ByteArray? {
        if (!isPublic(path)) throw HomeserverException.Unavailable()
        val rawKey = PubkyPublicKeyFormat.normalizedStored(publicKey)?.removePrefix("pubky")
            ?: throw HomeserverException.Unavailable()
        return fetchPubkyFileBounded("pubky://$rawKey$path", MAX_READ_BYTES, limitMs)
    }

    private suspend fun ownSessionSecret(identity: ByteArray): String =
        restoredSessionSecret(publicKey(identity)) ?: throw HomeserverException.Unavailable()
}
