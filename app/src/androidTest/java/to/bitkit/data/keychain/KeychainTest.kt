package to.bitkit.data.keychain

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.data.AppDb
import to.bitkit.data.entities.ConfigEntity
import to.bitkit.ext.fromBase64
import to.bitkit.ext.toBase64
import to.bitkit.test.BaseAndroidTest
import to.bitkit.test.annotations.DeviceIntegration
import to.bitkit.test.annotations.DeviceStorageIntegration
import javax.crypto.KeyGenerator
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@DeviceStorageIntegration
class KeychainTest : BaseAndroidTest() {

    private val appContext by lazy { ApplicationProvider.getApplicationContext<Context>() }
    private lateinit var db: AppDb

    private lateinit var sut: Keychain

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(appContext, AppDb::class.java).build().also {
            // seed db
            runBlocking {
                it.configDao().upsert(
                    ConfigEntity(
                        walletIndex = 0L,
                    ),
                )
            }
        }

        sut = Keychain(
            db,
            appContext,
            testDispatcher,
        )
    }

    @Test
    fun dbSeed() = test {
        val walletIndex = db.configDao().getAll().first().first().walletIndex

        assertEquals(0L, walletIndex)
    }

    @Test
    fun saveString_loadString() = test {
        val (key, value) = "key" to "value"

        sut.saveString(key, value)

        assertEquals(value, sut.loadString(key))
    }

    @Test
    fun saveString_existingKey_shouldThrow() = test {
        val key = "key"
        sut.saveString(key, "value1")

        assertFailsWith<KeychainError.FailedToSaveAlreadyExists> { sut.saveString(key, "value2") }
    }

    @Test
    fun delete() = test {
        val (key, value) = "keyToDelete" to "value"
        sut.saveString(key, value)

        sut.delete(key)

        assertNull(sut.loadString(key))
    }

    @Test
    fun exists() = test {
        val (key, value) = "keyToExist" to "value"
        sut.saveString(key, value)

        assertTrue { sut.exists(key) }
    }

    @Test
    fun wipe() = test {
        List(3) { sut.saveString("keyToWipe$it", "value$it") }

        sut.wipe()

        assertTrue { sut.snapshot.asMap().isEmpty() }
    }

    @Test
    fun wipeRetaining_keepsListedKeysAndRemovesOthers() = test {
        sut.upsertString(Keychain.Key.PIN.name, "1234")
        sut.upsertString(Keychain.Key.PIN_ATTEMPTS_REMAINING.name, "0")
        sut.upsertString(Keychain.Key.BIP39_MNEMONIC.name, "mnemonic")
        sut.upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, "sensitive")
        assertTrue(AndroidKeyStore.containsAlias(Keychain.LARGE_VALUE_ALIAS))
        sut.saveWipePending("intent")

        sut.wipe(retaining = setOf(Keychain.Key.PIN, Keychain.Key.PIN_ATTEMPTS_REMAINING))

        assertFalse(AndroidKeyStore.containsAlias(Keychain.LARGE_VALUE_ALIAS))
        assertEquals("1234", sut.loadString(Keychain.Key.PIN.name))
        assertEquals("0", sut.loadString(Keychain.Key.PIN_ATTEMPTS_REMAINING.name))
        assertNull(sut.loadString(Keychain.Key.BIP39_MNEMONIC.name))
        assertEquals("intent", sut.loadWipePending())
    }

    @Test
    fun wipePendingFlag_isPresenceOnly_andSurvivesEncryptionKeyReset() = test {
        sut.saveWipePending("not json")

        sut.resetEncryptionKey()

        assertEquals("not json", sut.loadWipePending())
        sut.deleteWipePending()
        assertNull(sut.loadWipePending())
    }

    @Test
    fun wipePendingFlag_keyIsIndependentOfWalletIndex() = test {
        sut.saveWipePending("intent")

        db.clearAllTables()
        db.configDao().upsert(ConfigEntity(walletIndex = 1L))

        assertEquals("intent", sut.loadWipePending())
    }

    @Test
    fun pinAttemptsRemaining_shouldReturnDecryptedValue() = test {
        val attemptsRemaining = "3"
        sut.saveString(Keychain.Key.PIN_ATTEMPTS_REMAINING.name, attemptsRemaining)

        val result = sut.pinAttemptsRemaining().first()

        assertEquals(attemptsRemaining, result.toString())
    }

    @Test
    fun upsertString_largeValueKey_loadString() = test {
        val key = Keychain.Key.PAYKIT_RECOVERY_BACKUP.name
        val value = "a".repeat(1_000_000)

        try {
            sut.upsertString(key, value)

            assertEquals(value, sut.loadString(key))
            val stored = requireNotNull(appContext.keychainDataStore.data.first()[stringPreferencesKey("${key}_0")])
            assertTrue(stored.startsWith(Keychain.LARGE_VALUE_PREFIX))
            val decrypted = largeValueKeyStore()
                .decrypt(stored.removePrefix(Keychain.LARGE_VALUE_PREFIX).fromBase64())
            assertEquals(value, decrypted.decodeToString())
        } finally {
            sut.delete(key)
        }
    }

    @Test
    fun loadString_largeValueKeyWrittenWithMainKey_shouldDecrypt() = test {
        val key = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name
        val value = "retained backup"
        try {
            val encrypted = AndroidKeyStore(alias = "keychain").encrypt(value.toByteArray())
            appContext.keychainDataStore.edit { it[stringPreferencesKey("${key}_0")] = encrypted.toBase64() }

            assertEquals(value, sut.loadString(key))
        } finally {
            sut.delete(key)
        }
    }

    @Test
    fun wipe_shouldResetLargeValueKey() = test {
        val key = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name
        val storedKey = stringPreferencesKey("${key}_0")
        try {
            sut.upsertString(key, "before")
            val before = requireNotNull(appContext.keychainDataStore.data.first()[storedKey])
            assertTrue(before.startsWith(Keychain.LARGE_VALUE_PREFIX))

            sut.wipe()

            assertFalse(AndroidKeyStore.containsAlias(Keychain.LARGE_VALUE_ALIAS))
            sut.upsertString(key, "after")
            assertEquals("after", sut.loadString(key))
            val after = requireNotNull(appContext.keychainDataStore.data.first()[storedKey])
            assertTrue(after.startsWith(Keychain.LARGE_VALUE_PREFIX))
            assertFailsWith<Exception> {
                largeValueKeyStore()
                    .decrypt(before.removePrefix(Keychain.LARGE_VALUE_PREFIX).fromBase64())
            }
        } finally {
            sut.delete(key)
        }
    }

    @Test
    fun upsertString_largeValueKeyUnusable_shouldUseMainKey() = test {
        assumeTrue(largeValueKeys.none(sut::exists))
        val key = Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name
        val value = "backup"
        try {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(Keychain.LARGE_VALUE_ALIAS, KeyProperties.PURPOSE_SIGN).build())
            }.generateKey()

            sut.upsertString(key, value)

            val stored = requireNotNull(appContext.keychainDataStore.data.first()[stringPreferencesKey("${key}_0")])
            assertFalse(stored.startsWith(Keychain.LARGE_VALUE_PREFIX))
            assertEquals(value, sut.loadString(key))
        } finally {
            deleteLargeValueEntries()
            largeValueKeyStore().deleteKey()
        }
    }

    @Test
    fun loadString_largeValueKeyMissing_shouldFailWithoutCreatingKey() = test {
        assumeTrue(largeValueKeys.none(sut::exists))
        val key = Keychain.Key.PAYKIT_RECOVERY_BACKUP.name
        try {
            sut.upsertString(key, "backup")
            largeValueKeyStore().deleteKey()

            assertFailsWith<KeychainError.FailedToLoad> { sut.loadString(key) }
            assertFalse(AndroidKeyStore.containsAlias(Keychain.LARGE_VALUE_ALIAS))
        } finally {
            deleteLargeValueEntries()
        }
    }

    @Test
    fun upsertString_largeValueKeyMissingWithTaggedEntries_shouldUseMainKeyWithoutCreatingKey() = test {
        assumeTrue(largeValueKeys.none(sut::exists))
        val key = Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name
        try {
            sut.upsertString(Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name, "tagged")
            largeValueKeyStore().deleteKey()

            sut.upsertString(key, "backup")

            val stored = requireNotNull(appContext.keychainDataStore.data.first()[stringPreferencesKey("${key}_0")])
            assertFalse(stored.startsWith(Keychain.LARGE_VALUE_PREFIX))
            assertEquals("backup", sut.loadString(key))
            assertFalse(AndroidKeyStore.containsAlias(Keychain.LARGE_VALUE_ALIAS))
        } finally {
            deleteLargeValueEntries()
        }
    }

    @Test
    fun loadString_largeValueEntryInOtherSlot_shouldFail() = test {
        val key = "keyTaggedElsewhere"
        val encrypted = largeValueKeyStore().apply { createKeyIfMissing() }.encrypt("".toByteArray())
        try {
            appContext.keychainDataStore.edit {
                it[stringPreferencesKey("${key}_0")] = Keychain.LARGE_VALUE_PREFIX + encrypted.toBase64()
            }

            assertFailsWith<KeychainError.FailedToLoad> { sut.loadString(key) }
        } finally {
            sut.delete(key)
        }
    }

    private val largeValueKeys = listOf(
        Keychain.Key.PAYKIT_RECOVERY_BACKUP.name,
        Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name,
        Keychain.Key.USDT_PENDING_BACKUP_RESTORE.name,
    )

    private fun largeValueKeyStore() =
        AndroidKeyStore(alias = Keychain.LARGE_VALUE_ALIAS, isStrongBoxPreferred = false, createsKeyOnInit = false)

    private suspend fun deleteLargeValueEntries() {
        largeValueKeys.filter(sut::exists).forEach { sut.delete(it) }
    }

    @After
    fun tearDown() {
        runBlocking { sut.deleteWipePending() }
        db.close()
        sut.cancel()
    }
}
