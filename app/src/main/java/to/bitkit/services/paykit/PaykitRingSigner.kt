package to.bitkit.services.paykit

import kotlinx.serialization.json.Json
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.sharedpubky.SharedPubkyContract
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import javax.inject.Inject

/**
 * What Bitkit tells Pubky Ring about the signed-in identity of Ring. It is read each time Ring asks, so nothing is left
 * once the identity signed out or was deleted.
 */
class PaykitRingSigner @Inject constructor(
    private val keychain: Keychain,
    private val json: Json,
    private val walletBackup: PaykitWalletBackupStore,
) {
    companion object {
        private const val SIGNER_ID_BYTES = 16
    }

    class Signer(val pubky: String, val signerId: String)

    class App(val pubky: String, val appId: String)

    /**
     * Bitkit's public signer ID, none when another signer manages the identity. Ring compares it with the signer the
     * identity's record names, to tell whether this Bitkit manages the identity.
     */
    fun load(): Signer? {
        val (pubky, enrollment) = loadEnrollment() ?: return null
        // An app Ring approved has another signer, and so may one that isn't installed yet.
        if (enrollment.appId == null || enrollment.ringSession != null) return null
        val signerId = PubkyPublicKeyFormat.toBytes(pubky)
            ?.let { walletBackup.load().signerId(it) }
            ?.takeIf { it.size == SIGNER_ID_BYTES }
            ?: return null
        return Signer(pubky, signerId.toHex())
    }

    /**
     * Bitkit's App ID, whoever manages the identity. Nothing public tells whose it is, so once Ring manages the
     * identity it can name Bitkit in its list of apps only by this.
     */
    fun loadApp(): App? {
        val (pubky, enrollment) = loadEnrollment() ?: return null
        return enrollment.appId?.let { App(pubky, it) }
    }

    private fun loadEnrollment(): Pair<String, PaykitEnrollmentState>? {
        val reference = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        val pubky = SharedPubkyContract.ringPubky(reference) ?: return null
        val enrollment = KeychainPaykitEnrollmentStateStore(keychain, json).load() ?: return null
        return (pubky to enrollment).takeIf { enrollment.isFor(pubky) }
    }
}
