package to.bitkit.data.sharedpubky

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ContentProvider
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.database.MatrixCursor
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SharedPubkyClientTest : BaseUnitTest() {
    companion object {
        private const val PUBKY = "3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg"
        private const val TRUSTED_SIGNATURE = "beef"
        private const val SIGN_IN_LINK = "pubkyauth://signin_grant?secret=abc"
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val ringProvider = mock<ContentProvider>()
    private lateinit var sut: SharedPubkyClient

    @Before
    fun setUp() {
        Shadows.shadowOf(context.packageManager)
            .getInternalMutablePackageInfo(context.packageName).signingInfo = signingInfo(TRUSTED_SIGNATURE)
        ShadowContentResolver.registerProviderInternal(SharedPubkyContract.RING_AUTHORITY, ringProvider)
        whenever(ringProvider.query(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())).thenAnswer {
            MatrixCursor(arrayOf(SharedPubkyContract.COLUMN_PUBKY)).apply {
                addRow(arrayOf(PUBKY))
                addRow(arrayOf(null))
            }
        }
        sut = SharedPubkyClient(context, testDispatcher)
    }

    @Test
    fun `listRingIdentities reads pubkys from a trusted ring provider`() = test {
        installRing(TRUSTED_SIGNATURE)

        assertEquals(listOf(PUBKY), sut.listRingIdentities().getOrThrow())
    }

    @Test
    fun `ring provider with another signature is never queried`() = test {
        installRing("dead")

        assertTrue(sut.listRingIdentities().isFailure)
        assertTrue(sut.ringCredential(PUBKY).isFailure)
        verify(ringProvider, never()).query(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `listRingIdentities fails without pubky ring`() = test {
        assertIs<RingUnavailableError>(sut.listRingIdentities().exceptionOrNull())
        verify(ringProvider, never()).query(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull())
    }

    @Test
    fun `a ring that doesn't answer isn't told as one that is gone`() = test {
        installRing(TRUSTED_SIGNATURE)
        for (query in listOf({ null }, { error("Ring is updated") })) {
            whenever(ringProvider.query(any(), anyOrNull(), anyOrNull(), anyOrNull(), anyOrNull()))
                .thenAnswer { query() }

            val error = assertNotNull(sut.listRingIdentities().exceptionOrNull())

            assertFalse(error is RingUnavailableError)
        }
    }

    @Test
    fun `openRing hands the link to the trusted ring app alone`() = test {
        installRing(TRUSTED_SIGNATURE)

        assertTrue(sut.openRing(SIGN_IN_LINK).isSuccess)

        val intent = Shadows.shadowOf(context as Application).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(SIGN_IN_LINK, intent.dataString)
        assertEquals(SharedPubkyContract.RING_PACKAGE, intent.`package`)
    }

    @Test
    fun `openRing gives the link to no app without the trusted ring`() = test {
        assertIs<RingUnavailableError>(sut.openRing(SIGN_IN_LINK).exceptionOrNull())
        installRing("dead")

        assertTrue(sut.openRing(SIGN_IN_LINK).isFailure)

        assertNull(Shadows.shadowOf(context as Application).nextStartedActivity)
    }

    @Test
    fun `an openRing that fails doesn't tell the link`() = test {
        installRing(TRUSTED_SIGNATURE)
        val failing = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) =
                throw ActivityNotFoundException("No Activity found to handle ${intent.dataString}")
        }

        val error = assertNotNull(SharedPubkyClient(failing, testDispatcher).openRing(SIGN_IN_LINK).exceptionOrNull())

        assertFalse("signin_grant" in error.stackTraceToString())
    }

    private fun installRing(signature: String) {
        Shadows.shadowOf(context.packageManager).installPackage(
            PackageInfo().apply {
                packageName = SharedPubkyContract.RING_PACKAGE
                signingInfo = signingInfo(signature)
                providers = arrayOf(
                    ProviderInfo().apply {
                        name = "to.pubkyring.SharedPubkyProvider"
                        packageName = SharedPubkyContract.RING_PACKAGE
                        authority = SharedPubkyContract.RING_AUTHORITY
                    },
                )
            },
        )
    }

    private fun signingInfo(signature: String) = SigningInfo().also {
        Shadows.shadowOf(it).setSignatures(arrayOf(Signature(signature)))
    }
}
