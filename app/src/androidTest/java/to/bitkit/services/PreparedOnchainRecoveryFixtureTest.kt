package to.bitkit.services

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import to.bitkit.env.Env
import to.bitkit.repositories.OnchainSendAttemptStore
import to.bitkit.test.annotations.CoreServiceIntegration
import to.bitkit.test.annotations.DeviceIntegration
import java.io.File
import javax.inject.Inject

/** Disposable-device fixture: real signed receipt, deliberately seeded Pending, never a native fault claim. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
@DeviceIntegration
@CoreServiceIntegration
class PreparedOnchainRecoveryFixtureTest {
    @get:Rule
    val hiltRule = HiltAndroidRule(this)

    @Inject
    lateinit var store: OnchainSendAttemptStore

    @Test
    fun verifySharedVssBindingVectors() {
        val mnemonic = List(11) { "abandon" }.plus("about").joinToString(" ")
        val vectors = mapOf(
            "bitcoin" to "28f258542d91310274942356e7777d8978bac6dbd3fadbfbfe5d663b19f1f6c5",
            "testnet" to "0ce1e7952991cf5ce84bfa135dbc194b3d55a7f2fc69807091c4ca1d6eaac809",
            "signet" to "966319adba79fb70afbf6eb1c7bde0cf93433e08d6f2f832c30467b812005fbe",
            "regtest" to "fe843546f607f38ba7b1e8fe479c3103139ebea5b83628cbaa465e41cf6cb6c0",
        )
        vectors.forEach { (network, expected) ->
            val storeId = com.synonym.vssclient.vssDeriveStoreId("bitkit_v1_$network", mnemonic, null)
            val binding = java.security.MessageDigest.getInstance("SHA-256")
                .digest(storeId.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            org.junit.Assert.assertEquals(expected, binding)
        }
    }

    @Test
    fun verifyPersistedOriginalWinnerAfterUi() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("expectedWinnerTxid") != null)
        val context = ApplicationProvider.getApplicationContext<Context>()
        Env.initAppStoragePath(context.filesDir.absolutePath)
        hiltRule.inject()
        val attempt = requireNotNull(store.current())
        val expectedTxid = requireNotNull(InstrumentationRegistry.getArguments().getString("expectedWinnerTxid"))
        org.junit.Assert.assertEquals(expectedTxid, attempt.txid)
        org.junit.Assert.assertTrue(attempt.hasPositiveEvidence)
        org.junit.Assert.assertTrue(attempt.localFollowupComplete)
        org.junit.Assert.assertTrue(attempt.candidateTxids.contains(expectedTxid))
        org.junit.Assert.assertFalse(attempt.originalInputs.isNullOrEmpty())
        File(context.getExternalFilesDir(null), "recovery-final-native-receipt.json")
            .writeText(Json.encodeToString(attempt))
    }
}
