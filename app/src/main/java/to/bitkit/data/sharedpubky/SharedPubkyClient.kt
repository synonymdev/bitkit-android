package to.bitkit.data.sharedpubky

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import to.bitkit.data.sharedpubky.SharedPubkyContract.COLUMN_PUBKY
import to.bitkit.data.sharedpubky.SharedPubkyContract.COLUMN_SECRET_KEY
import to.bitkit.data.sharedpubky.SharedPubkyContract.PATH_CREDENTIAL
import to.bitkit.data.sharedpubky.SharedPubkyContract.PATH_IDENTITIES
import to.bitkit.data.sharedpubky.SharedPubkyContract.RING_AUTHORITY
import to.bitkit.data.sharedpubky.SharedPubkyContract.RING_PACKAGE
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SharedPubkyClient @Inject constructor(
    @ApplicationContext private val context: Context,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    companion object {
        private const val TAG = "SharedPubkyClient"
    }

    /** The pubkys in Pubky Ring. Fails with [RingUnavailableError] only where Ring is gone, not while it is updated. */
    suspend fun listRingIdentities(): Result<ImmutableList<String>> = withContext(ioDispatcher) {
        runSuspendCatching {
            if (!isRingProviderTrusted()) throw RingUnavailableError()

            val uri = "content://$RING_AUTHORITY/$PATH_IDENTITIES".toUri()
            val cursor = requireNotNull(context.contentResolver.query(uri, null, null, null, null)) {
                "Ring identities query returned no cursor"
            }
            cursor.use {
                buildList {
                    val column = it.getColumnIndexOrThrow(COLUMN_PUBKY)
                    while (it.moveToNext()) {
                        it.getString(column)?.let(::add)
                    }
                }
            }.toImmutableList()
        }
    }

    suspend fun ringCredential(pubky: String): Result<String> = withContext(ioDispatcher) {
        runSuspendCatching {
            requireNotNull(readCredential(pubky)) { "Ring credential unavailable" }
        }
    }

    /** Opens the sign-in [link] in Pubky Ring, and in no other app: the link carries the sign-in's secret. */
    fun openRing(link: String): Result<Unit> = runCatching {
        if (!isRingProviderTrusted()) throw RingUnavailableError()
        val intent = Intent(Intent.ACTION_VIEW, link.toUri())
            .setPackage(RING_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            // The system's error quotes the link, so it goes nowhere.
            Logger.warn("Failed to open Pubky Ring: '${it::class.simpleName}'", context = TAG)
            throw AppError()
        }
    }

    /** Opens Pubky Ring as its icon does. */
    fun openRingApp(): Result<Unit> = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(RING_PACKAGE) ?: throw RingUnavailableError()
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    internal fun readCredential(pubky: String): String? {
        if (!isRingProviderTrusted()) return null

        val uri = "content://$RING_AUTHORITY/$PATH_IDENTITIES/$pubky/$PATH_CREDENTIAL".toUri()
        val cursor = requireNotNull(context.contentResolver.query(uri, null, null, null, null)) {
            "Ring credential query returned no cursor"
        }
        return cursor.use {
            if (it.count != 1 || !it.moveToFirst()) return null
            val rowPubky = it.getString(it.getColumnIndexOrThrow(COLUMN_PUBKY))
            val secretKeyHex = it.getString(it.getColumnIndexOrThrow(COLUMN_SECRET_KEY)).orEmpty()

            if (!PubkyPublicKeyFormat.matches(rowPubky, pubky)) return null
            secretKeyHex.takeIf { hex -> SharedPubkyContract.isValidSecret(hex, pubky) }
        }
    }

    private fun isRingProviderTrusted(): Boolean {
        val packageManager = context.packageManager
        return packageManager.resolveContentProvider(RING_AUTHORITY, 0)?.packageName == RING_PACKAGE &&
            packageManager.checkSignatures(context.packageName, RING_PACKAGE) == PackageManager.SIGNATURE_MATCH
    }
}

/** Pubky Ring isn't installed, or what is installed isn't Ring. */
class RingUnavailableError : AppError("Ring provider unavailable")
