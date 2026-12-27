package to.bitkit.services

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import to.bitkit.test.BaseUnitTest
import to.bitkit.test.InMemoryDataStore
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RNKeychainTest : BaseUnitTest() {
    private companion object {
        val KEY = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        const val SERVICE = "wallet0passphrase"
        const val CIPHER = "KeystoreAESGCM_NoAuth"
    }

    @get:Rule(order = 1)
    val folder = TemporaryFolder()

    private var hasKey = true
    private val keyStore = mock<KeyStore>().also {
        whenever(it.containsAlias(any())).thenAnswer { hasKey }
        whenever(it.getKey(any(), anyOrNull())).thenReturn(KEY)
    }

    private fun keychain(preferences: Preferences, hasFile: Boolean = true) = RNKeychain(
        file = File(folder.root, "keychain").apply { if (hasFile) writeText("x") else delete() },
        androidKeyStore = { keyStore },
        dataStore = { InMemoryDataStore(preferences) },
    )

    private fun encrypted(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, KEY) }
        return Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(value.encodeToByteArray()))
    }

    private fun entry(value: String, cipher: String? = null): Preferences {
        val password = stringPreferencesKey("$SERVICE:p") to value
        val cipherEntry = cipher?.let { stringPreferencesKey("$SERVICE:c") to it }
        return if (cipherEntry == null) preferencesOf(password) else preferencesOf(password, cipherEntry)
    }

    @Test
    fun `a value is read in each form the old app stored it`() = test {
        val value = encrypted("se crét")
        listOf(entry(value), entry("$CIPHER:$value"), entry(value, CIPHER), entry("$CIPHER:$value", CIPHER)).forEach {
            assertEquals("se crét", keychain(it).load(RNKeychainKey.PASSPHRASE))
        }
        assertEquals("", keychain(entry(encrypted(""))).load(RNKeychainKey.PASSPHRASE))
    }

    @Test
    fun `no file and no entry are no value`() = test {
        assertNull(keychain(entry(encrypted("a")), hasFile = false).load(RNKeychainKey.PASSPHRASE))
        assertNull(keychain(entry(encrypted("a"))).load(RNKeychainKey.PIN))
    }

    @Test
    fun `a value that is there and cannot be read is an error and not none`() = test {
        val whole = encrypted("secret")
        listOf(
            entry("KeystoreRSAECB:$whole"),
            entry("$CIPHER:AAAA"),
            entry(encrypted("other").replaceRange(18, 20, "AA").let { "$CIPHER:$it" }),
        ).forEach { assertFailsWith<Exception> { keychain(it).load(RNKeychainKey.PASSPHRASE) } }

        hasKey = false
        assertFailsWith<Exception> { keychain(entry(whole)).load(RNKeychainKey.PASSPHRASE) }
    }
}
