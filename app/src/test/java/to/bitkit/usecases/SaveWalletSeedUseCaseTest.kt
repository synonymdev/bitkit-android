package to.bitkit.usecases

import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import to.bitkit.data.AppCacheData
import to.bitkit.data.CacheStore
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.keychain.hasPendingWalletRestore
import to.bitkit.models.BalanceState
import to.bitkit.onchain.OnchainCreatedMark
import to.bitkit.onchain.OnchainToldReceipt
import to.bitkit.onchain.OnchainWalletService
import to.bitkit.repositories.HeldPaymentRequest
import to.bitkit.repositories.PaykitPaymentRequestId
import to.bitkit.repositories.ReplacedPaymentRequest
import to.bitkit.repositories.SparkSentDeposit
import to.bitkit.repositories.StoredOnchainOpenPayment
import to.bitkit.test.BaseUnitTest
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The order in which the seed of a wallet is stored, and what a death on the way leaves. */
class SaveWalletSeedUseCaseTest : BaseUnitTest() {
    private companion object {
        val SEED = Keychain.Key.BIP39_MNEMONIC.name
        val PASSPHRASE = Keychain.Key.BIP39_PASSPHRASE.name
        val OWED = Keychain.Key.PAYKIT_PENDING_BACKUP_RESTORE.name
        val FRESH = AppCacheData()
        val OF_ANOTHER_WALLET = AppCacheData(
            onchainAddress = "old",
            lastShownOnchainAddress = "old",
            toldOnchainReceipts = listOf(OnchainToldReceipt("old", 5uL)),
            openPayments = listOf(StoredOnchainOpenPayment(listOf("old"))),
            isOpenPaymentsRead = true,
            heldRequests = listOf(HeldPaymentRequest(PaykitPaymentRequestId("old", "payee"), "old")),
            replacedRequests = listOf(
                ReplacedPaymentRequest(PaykitPaymentRequestId("old", "payee"), listOf("old"), "new"),
            ),
            bip21 = "bitcoin:old",
            bolt11 = "lnold",
            balance = BalanceState(totalOnchainSats = 5uL),
            sparkSentDeposits = mapOf("old" to SparkSentDeposit(amountSats = 5uL, sentAt = 1L)),
        )
    }

    private class Died : IllegalStateException("died")

    private val keychain = mock<Keychain>()
    private val onchainWallet = mock<OnchainWalletService>()
    private val cacheStore = mock<CacheStore>()
    private val createdMark = mock<OnchainCreatedMark>()
    private var markError: Throwable? = null
    private val stored = mutableMapOf<String, String>()
    private val steps = mutableListOf<String>()
    private var cache = OF_ANOTHER_WALLET
    private var dieBefore: String? = null
    private var readError: Throwable? = null
    private val sut = SaveWalletSeedUseCase(keychain, onchainWallet, createdMark, testDispatcher, cacheStore)

    @Before
    fun setUp() {
        whenever(keychain.exists(any())).thenAnswer {
            readError?.let { error -> throw error }
            it.getArgument<String>(0) in stored
        }
        whenever { keychain.saveString(any(), any()) }.doSuspendableAnswer {
            val key = it.getArgument<String>(0)
            step("save $key")
            check(key !in stored) { "exists" }
            stored[key] = it.getArgument(1)
        }
        whenever { keychain.upsertString(any(), any()) }.doSuspendableAnswer {
            step("upsert ${it.getArgument<String>(0)}")
            stored[it.getArgument(0)] = it.getArgument(1)
            Unit
        }
        whenever { keychain.delete(any()) }.doSuspendableAnswer {
            step("delete ${it.getArgument<String>(0)}")
            stored.remove(it.getArgument<String>(0))
            Unit
        }
        whenever { onchainWallet.stopForSeed() }.doSuspendableAnswer { step("stop") }
        whenever(createdMark.write(any(), any(), anyOrNull())).thenAnswer {
            step("mark")
            markError?.let { error -> throw error }
            Unit
        }
        whenever { onchainWallet.wipeForSeed(eq(0), any()) }.doSuspendableAnswer { step("wipe") }
        whenever { cacheStore.update(any()) }.doSuspendableAnswer {
            step("cache")
            cache = it.getArgument<(AppCacheData) -> AppCacheData>(0)(cache)
        }
    }

    private fun step(name: String) {
        if (name == dieBefore) throw Died()
        steps += name
    }

    @Test
    fun `a created wallet is stored with its seed last`() = test {
        sut.saveCreated("words", "secret")

        assertEquals(
            listOf(
                "stop",
                "mark",
                "cache",
                "delete $PASSPHRASE",
                "save $PASSPHRASE",
                "delete $OWED",
                "save $SEED",
            ),
            steps,
        )
        verify(createdMark).write(0, "words", "secret")
        assertEquals(mapOf(SEED to "words", PASSPHRASE to "secret"), stored)
        assertEquals(FRESH, cache)
    }

    @Test
    fun `a created wallet is stored although its mark cannot be written`() = test {
        markError = IOException("disk full")

        sut.saveCreated("words", null)

        assertEquals(mapOf(SEED to "words"), stored)
    }

    @Test
    fun `a creation that is cancelled at its mark stores no seed`() = test {
        markError = CancellationException("left")

        assertFailsWith<CancellationException> { sut.saveCreated("words", null) }

        assertEquals(emptyMap(), stored)
    }

    @Test
    fun `an existing wallet is stored after the on-chain wallet that was here is wiped`() = test {
        sut.saveExisting("words", "secret")

        assertEquals(listOf("wipe", "cache", "delete $PASSPHRASE", "save $PASSPHRASE", "save $SEED"), steps)
        assertEquals(FRESH, cache)
        // Waits for its turn without a limit
        verify(onchainWallet).wipeForSeed(0, isRestored = false)
    }

    @Test
    fun `words the user entered are told from imported ones`() = test {
        sut.saveExisting("words", null, isRestored = true)
        verify(onchainWallet).wipeForSeed(0, isRestored = true)
    }

    @Test
    fun `a restore is marked as owed right before its seed, over whatever was left there`() = test {
        stored[OWED] = "the backup of another wallet"

        sut.saveExisting("words", null, isRestored = true)

        assertEquals(listOf("upsert $OWED", "save $SEED"), steps.takeLast(2))
        assertEquals(mapOf(SEED to "words", OWED to ""), stored)
        assertTrue(keychain.hasPendingWalletRestore())
    }

    @Test
    fun `a restore whose marker cannot be written stores no seed`() = test {
        dieBefore = "upsert $OWED"

        assertFailsWith<Died> { sut.saveExisting("words", "secret", isRestored = true) }

        assertNull(stored[SEED])
        assertNull(stored[OWED])
    }

    @Test
    fun `a restore that died before its seed blocks no wallet after it`() = test {
        dieBefore = "save $SEED"
        assertFailsWith<Died> { sut.saveExisting("words", null, isRestored = true) }
        assertEquals(mapOf(OWED to ""), stored)
        sut.requireNoSeed()

        dieBefore = null
        sut.saveCreated("new words", null)

        assertEquals(mapOf(SEED to "new words"), stored)
        assertFalse(keychain.hasPendingWalletRestore())
    }

    @Test
    fun `an import from the old app neither sets nor clears the marker`() = test {
        sut.saveExisting("words", null)
        assertEquals(mapOf(SEED to "words"), stored)

        stored.clear()
        stored[OWED] = ""
        sut.saveExisting("words", null)
        assertEquals(mapOf(SEED to "words", OWED to ""), stored)
    }

    @Test
    fun `a passphrase left without a seed never becomes part of the next wallet`() = test {
        listOf<suspend (String?) -> Unit>({ sut.saveCreated("words", it) }, { sut.saveExisting("words", it) })
            .forEach { save ->
                listOf(null, "").forEach { none ->
                    stored.clear()
                    stored[PASSPHRASE] = "of somebody else"
                    save(none)
                    assertEquals(mapOf(SEED to "words"), stored)
                }
                stored.clear()
                stored[PASSPHRASE] = "of somebody else"
                save("mine")
                assertEquals("mine", stored[PASSPHRASE])
            }
    }

    @Test
    fun `nothing is touched when a seed is stored or cannot be read`() = test {
        stored[SEED] = "first"
        stored[PASSPHRASE] = "of the first"
        assertFailsWith<WalletAlreadyExists> { sut.saveCreated("second", null) }
        assertFailsWith<WalletAlreadyExists> { sut.saveExisting("second", "other") }

        readError = IllegalStateException("keychain unreadable")
        assertFailsWith<IllegalStateException> { sut.saveCreated("second", null) }
        assertFailsWith<IllegalStateException> { sut.saveExisting("second", null) }

        assertEquals(emptyList(), steps)
        assertEquals(mapOf(SEED to "first", PASSPHRASE to "of the first"), stored)
        verifyNoInteractions(onchainWallet, cacheStore, createdMark)
    }

    @Test
    fun `a death at any step leaves no seed, and the next try stores the wallet whole`() = test {
        val all = listOf("stop", "wipe", "cache", "delete $PASSPHRASE", "save $PASSPHRASE", "save $SEED")
        all.forEach { at ->
            stored.clear()
            stored[PASSPHRASE] = "of somebody else"
            val save: suspend () -> Unit =
                { if (at == "stop") sut.saveCreated("words", "secret") else sut.saveExisting("words", "secret") }
            dieBefore = at
            assertFailsWith<Died>(at) { save() }
            assertNull(stored[SEED], at)

            dieBefore = null
            save()
            assertEquals(mapOf(SEED to "words", PASSPHRASE to "secret"), stored, at)
        }
    }
}
