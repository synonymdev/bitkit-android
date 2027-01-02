package to.bitkit.data.sharedpubky

import android.content.Context
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import dagger.hilt.android.testing.HiltTestApplication
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.KeychainError
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitRingSigner
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

@HiltAndroidTest
@Config(application = HiltTestApplication::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SharedPubkyProviderTest : BaseUnitTest() {
    companion object {
        private const val TRUSTED_UID = 10001
        private const val UNTRUSTED_UID = 10002
        private const val SECRET_KEY_HEX = "8f1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f8"
        private const val PUBKY = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val SIGNER_ID = "0102030405060708090a0b0c0d0e0f10"
        private const val APP_ID = "100f0e0d0c0b0a090807060504030201"
        private const val OTHER_PUBKY = "1rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
    }

    @get:Rule(order = 1)
    val hiltRule = HiltAndroidRule(this)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val keychain = mock<Keychain>()
    private val provider = Robolectric.buildContentProvider(SharedPubkyProvider::class.java).create().get()

    @Before
    fun setUp() {
        hiltRule.inject()
        provider.keychainProvider = { keychain }
        provider.derivePublicKey = { "pubky$PUBKY" }

        val packageManager = Shadows.shadowOf(context.packageManager)
        packageManager.getInternalMutablePackageInfo(context.packageName).signingInfo = SigningInfo().also {
            Shadows.shadowOf(it).setSignatures(arrayOf(Signature("beef")))
        }
        packageManager.setPackagesForUid(TRUSTED_UID, context.packageName)
        ShadowBinder.setCallingUid(TRUSTED_UID)
    }

    @Test
    fun `untrusted caller is rejected`() {
        ShadowBinder.setCallingUid(UNTRUSTED_UID)

        assertFalse(provider.isCallerTrusted(UNTRUSTED_UID))
        assertFailsWith<SecurityException> { provider.query(identitiesUri()) }
        assertFailsWith<SecurityException> { provider.query(uriOf(SharedPubkyContract.PATH_SIGNERS)) }
        assertFailsWith<SecurityException> { provider.query(uriOf(SharedPubkyContract.PATH_APPS)) }
    }

    @Test
    fun `identities are empty without a stored secret`() {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(null)

        val cursor = requireNotNull(provider.query(identitiesUri()))

        assertEquals(0, cursor.count)
    }

    @Test
    fun `identities and credential expose the stored secret`() {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY_HEX)

        val identities = requireNotNull(provider.query(identitiesUri()))
        val credential = requireNotNull(provider.query(credentialUri(PUBKY)))
        identities.moveToFirst()
        credential.moveToFirst()

        assertEquals(1, identities.count)
        assertEquals(PUBKY, identities.getString(identities.getColumnIndexOrThrow(SharedPubkyContract.COLUMN_PUBKY)))
        assertEquals(1, credential.count)
        assertEquals(
            SECRET_KEY_HEX,
            credential.getString(credential.getColumnIndexOrThrow(SharedPubkyContract.COLUMN_SECRET_KEY)),
        )
    }

    @Test
    fun `credential is served for a pubky that starts with the letters of the prefix`() {
        val pubky = "pubky" + "b".repeat(46) + "y"
        provider.derivePublicKey = { pubky }
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY_HEX)

        val credential = requireNotNull(provider.query(credentialUri(pubky)))

        assertEquals(1, credential.count)
        credential.moveToFirst()
        assertEquals(pubky, credential.getString(credential.getColumnIndexOrThrow(SharedPubkyContract.COLUMN_PUBKY)))
    }

    @Test
    fun `credential is empty for another pubky`() {
        whenever(keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)).thenReturn(SECRET_KEY_HEX)

        val cursor = requireNotNull(provider.query(credentialUri(OTHER_PUBKY)))

        assertEquals(0, cursor.count)
    }

    @Test
    fun `signers expose bitkit's signer for the pubky it adopted from ring, and nothing without one`() {
        val ringSigner = mock<PaykitRingSigner>()
        provider.ringSignerProvider = { ringSigner }

        assertEquals(0, requireNotNull(provider.query(uriOf(SharedPubkyContract.PATH_SIGNERS))).count)

        whenever(ringSigner.load()).thenReturn(PaykitRingSigner.Signer(OTHER_PUBKY, SIGNER_ID))
        val signers = requireNotNull(provider.query(uriOf(SharedPubkyContract.PATH_SIGNERS)))
        signers.moveToFirst()

        assertEquals(listOf("pubky", "signer_id"), signers.columnNames.toList())
        assertEquals(1, signers.count)
        assertEquals(listOf(OTHER_PUBKY, SIGNER_ID), listOf(signers.getString(0), signers.getString(1)))

        whenever(ringSigner.load()).thenAnswer { throw KeychainError.FailedToLoad("unreadable") }
        assertNull(provider.query(uriOf(SharedPubkyContract.PATH_SIGNERS)))
    }

    @Test
    fun `apps expose bitkit's app for the pubky it adopted from ring, and nothing without one`() {
        val ringSigner = mock<PaykitRingSigner>()
        provider.ringSignerProvider = { ringSigner }

        assertEquals(0, requireNotNull(provider.query(uriOf(SharedPubkyContract.PATH_APPS))).count)

        whenever(ringSigner.loadApp()).thenReturn(PaykitRingSigner.App(OTHER_PUBKY, APP_ID))
        val apps = requireNotNull(provider.query(uriOf(SharedPubkyContract.PATH_APPS)))
        apps.moveToFirst()

        assertEquals(listOf("pubky", "app_id", "client_id"), apps.columnNames.toList())
        assertEquals(1, apps.count)
        assertEquals(listOf(OTHER_PUBKY, APP_ID, PubkyService.clientId), (0..2).map(apps::getString))

        whenever(ringSigner.loadApp()).thenAnswer { throw KeychainError.FailedToLoad("unreadable") }
        assertNull(provider.query(uriOf(SharedPubkyContract.PATH_APPS)))
    }

    private fun identitiesUri(): Uri = uriOf(SharedPubkyContract.PATH_IDENTITIES)

    private fun credentialUri(pubky: String): Uri =
        uriOf("${SharedPubkyContract.PATH_IDENTITIES}/$pubky/${SharedPubkyContract.PATH_CREDENTIAL}")

    private fun uriOf(path: String): Uri =
        Uri.parse("content://${context.packageName}${SharedPubkyContract.AUTHORITY_SUFFIX}/$path")

    private fun SharedPubkyProvider.query(uri: Uri) = query(uri, null, null, null, null)
}
