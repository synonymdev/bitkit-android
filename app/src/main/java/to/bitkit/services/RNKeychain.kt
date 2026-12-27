package to.bitkit.services

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import to.bitkit.utils.AppError
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.rnKeychainDataStore: DataStore<Preferences> by preferencesDataStore("RN_KEYCHAIN")

enum class RNKeychainKey(val service: String) {
    MNEMONIC("wallet0"),
    PASSPHRASE("wallet0passphrase"),
    PIN("pin"),
}

/** Reads what the React Native app stored in its keychain. It writes and deletes nothing. */
class RNKeychain(
    private val file: File,
    private val androidKeyStore: () -> KeyStore,
    private val dataStore: () -> DataStore<Preferences>,
) {
    constructor(context: Context, androidKeyStore: () -> KeyStore) : this(
        file = File(context.filesDir, "datastore/RN_KEYCHAIN.preferences_pb"),
        androidKeyStore = androidKeyStore,
        dataStore = { context.rnKeychainDataStore },
    )

    companion object {
        private const val CIPHER_NAME = "KeystoreAESGCM"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_LENGTH = 12
        private const val GCM_TAG_LENGTH = 128
    }

    /** The value of [key], or null when the old app stored none. Throws when there is one that cannot be read. */
    suspend fun load(key: RNKeychainKey): String? {
        if (!file.exists()) return null
        val preferences = dataStore().data.first()
        val value = preferences[stringPreferencesKey("${key.service}:p")] ?: return null
        val cipher = preferences[stringPreferencesKey("${key.service}:c")]
        return decrypt(if (cipher != null && ":" !in value) "$cipher:$value" else value, key.service)
    }

    private fun decrypt(value: String, alias: String): String {
        val cipherName = value.substringBefore(":", missingDelimiterValue = CIPHER_NAME)
        if (CIPHER_NAME !in cipherName) throw AppError("Unsupported cipher '$cipherName' in the old keychain")
        val encrypted = Base64.getMimeDecoder().decode(value.substringAfter(":"))
        if (encrypted.size < GCM_IV_LENGTH) throw AppError("Value in the old keychain is too short")

        val keyStore = androidKeyStore()
        if (!keyStore.containsAlias(alias)) throw AppError("No key for '$alias' of the old keychain")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val parameters = GCMParameterSpec(GCM_TAG_LENGTH, encrypted, 0, GCM_IV_LENGTH)
        cipher.init(Cipher.DECRYPT_MODE, keyStore.getKey(alias, null) as SecretKey, parameters)
        return cipher.doFinal(encrypted, GCM_IV_LENGTH, encrypted.size - GCM_IV_LENGTH)
            .decodeToString(throwOnInvalidSequence = true)
    }
}
