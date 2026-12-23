package to.bitkit.services.paykit

import kotlinx.serialization.json.Json
import to.bitkit.data.backup.PaykitWalletBackupStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.sharedpubky.SharedPubkyContract
import to.bitkit.ext.toHex
import to.bitkit.models.PubkyPublicKeyFormat
import javax.inject.Inject

/**
 * Bitkit's public signer ID for the signed-in identity of Pubky Ring. Ring compares it with the signer the identity's
 * record names, to tell whether this Bitkit manages the identity. It is read each time Ring asks, so none is left once
 * the identity signed out or was deleted, or when another signer manages it.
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

    fun load(): Signer? {
        val reference = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        val pubky = SharedPubkyContract.ringPubky(reference) ?: return null
        val enrollment = KeychainPaykitEnrollmentStateStore(keychain, json).load() ?: return null
        // An app Ring approved has another signer, and so may one that isn't installed yet.
        if (!enrollment.isFor(pubky) || enrollment.appId == null || enrollment.ringSession != null) return null
        val signerId = PubkyPublicKeyFormat.toBytes(pubky)
            ?.let { walletBackup.load().signerId(it) }
            ?.takeIf { it.size == SIGNER_ID_BYTES }
            ?: return null
        return Signer(pubky, signerId.toHex())
    }
}
