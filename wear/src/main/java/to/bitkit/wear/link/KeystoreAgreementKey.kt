package to.bitkit.wear.link

import android.content.Context
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dagger.hilt.android.qualifiers.ApplicationContext
import to.bitkit.wear.utils.Logger
import to.bitkit.wearlink.LinkError
import to.bitkit.wearlink.WatchAgreementKey
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The pairing's key agreement key in AndroidKeyStore: a P-256 key generated inside StrongBox when the watch has one
 * that makes it, else inside the trusted execution environment, whose only purpose is a key agreement. Its private
 * half cannot leave the secure hardware. It is attested with the handshake's challenge, so the phone can check all
 * of that before it encrypts a seed to the agreed secret. A Keystore that cannot attest, as on some emulators, still
 * makes the key, without a certificate chain: the phone then never sends a seed from a release build.
 */
@Singleton
class KeystoreAgreementKey @Inject constructor(
    @ApplicationContext private val context: Context,
) : WatchAgreementKey {
    private companion object {
        const val TAG = "KeystoreAgreementKey"
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "wearlink_agreement"
        const val CURVE = "secp256r1"
    }

    private val keyStore: KeyStore by lazy { KeyStore.getInstance(KEYSTORE).apply { load(null) } }

    override fun create(challenge: ByteArray): WatchAgreementKey.Attested = guarded {
        val hasStrongBox = context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        val attempts = listOfNotNull(
            Attempt(isStrongBox = true, challenge).takeIf { hasStrongBox },
            Attempt(isStrongBox = false, challenge),
            Attempt(isStrongBox = false, challenge = null),
        )
        val made = attempts.firstOrNull { attempt ->
            keyStore.deleteEntry(ALIAS)
            runCatching { generate(attempt) }
                .onFailure { Logger.warn("Failed to make the agreement key in '$attempt'", it, context = TAG) }
                .isSuccess
        } ?: throw LinkError.KeyFailure()
        val publicKey = keyStore.getCertificate(ALIAS).publicKey.encoded
        val chain = if (made.challenge == null) emptyList() else keyStore.getCertificateChain(ALIAS).map { it.encoded }
        WatchAgreementKey.Attested(publicKey, chain)
    }

    override fun agree(peerPublicKey: ByteArray): ByteArray = guarded {
        val privateKey = keyStore.getKey(ALIAS, null) as? PrivateKey ?: throw LinkError.KeyFailure()
        val peer = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC)
            .generatePublic(X509EncodedKeySpec(peerPublicKey))
        KeyAgreement.getInstance("ECDH", KEYSTORE).run {
            init(privateKey)
            doPhase(peer, true)
            generateSecret()
        }
    }

    override fun delete() = guarded { keyStore.deleteEntry(ALIAS) }

    private fun generate(attempt: Attempt) {
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_AGREE_KEY)
            .setAlgorithmParameterSpec(ECGenParameterSpec(CURVE))
            .setIsStrongBoxBacked(attempt.isStrongBox)
            .apply { attempt.challenge?.let(::setAttestationChallenge) }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, KEYSTORE).run {
            initialize(spec)
            generateKeyPair()
        }
    }

    private inline fun <T> guarded(block: () -> T): T =
        runCatching(block).getOrElse { throw it as? LinkError ?: LinkError.KeyFailure(it) }

    private class Attempt(val isStrongBox: Boolean, val challenge: ByteArray?) {
        override fun toString(): String = "strongBox=$isStrongBox attested=${challenge != null}"
    }
}
