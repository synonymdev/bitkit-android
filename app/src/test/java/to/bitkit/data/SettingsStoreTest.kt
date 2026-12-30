package to.bitkit.data

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PrimaryDisplay
import to.bitkit.models.SettingsBackupV1
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

@Config(application = Application::class, sdk = [34])
@RunWith(RobolectricTestRunner::class)
class SettingsStoreTest : BaseUnitTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val sut = SettingsStore(context)

    @Before
    fun setUp() = runBlocking { sut.reset() }

    @After
    fun tearDown() = runBlocking { sut.reset() }

    @Test
    fun `balance unit switch reports only the first transition and persists its flag`() = test {
        sut.update { it.copy(selectedCurrency = "EUR") }

        val firstSwitch = sut.switchBalanceUnit()
        assertEquals(PrimaryDisplay.BITCOIN, firstSwitch?.previousDisplay)
        assertEquals(PrimaryDisplay.FIAT, firstSwitch?.newDisplay)
        assertEquals("EUR", firstSwitch?.selectedCurrency)
        assertTrue(sut.data.first().ignoresSwitchUnitToast)

        assertNull(SettingsStore(context).switchBalanceUnit())
        assertEquals(PrimaryDisplay.BITCOIN, sut.data.first().primaryDisplay)
    }

    @Test
    fun `the Paykit switch is on until turned off, and never hides the Pubky identity`() = test {
        assertTrue(sut.isPaykitSwitchOn.first())

        sut.setPaykitSwitchOn(false)

        assertFalse(SettingsStore(context).isPaykitSwitchOn.first())
        assertTrue(sut.isPaykitEnabled.first())
    }

    @Test
    fun `a profile stays unread until it is known whether it is to be set up`() = test {
        listOf(true, false).forEach { isPending ->
            sut.setPubkyProfileUnread()
            assertTrue(SettingsStore(context).isPubkyProfileUnread.first())

            sut.setPubkyProfileSetupPending(isPending)

            assertFalse(sut.isPubkyProfileUnread.first())
            assertEquals(isPending, sut.isPubkyProfileSetupPending.first())
        }
    }

    @Test
    fun `a ring sign-in stays undecided until it is decided, also after a restart`() = test {
        assertFalse(sut.isRingSignInUndecided.first())

        sut.setRingSignInUndecided(true)
        assertTrue(SettingsStore(context).isRingSignInUndecided.first())

        sut.setRingSignInUndecided(false)
        assertFalse(SettingsStore(context).isRingSignInUndecided.first())
    }

    @Test
    fun `a profile is missing while it is unread, to be set up or deleted`() = test {
        assertFalse(sut.isPubkyProfileMissing.first())

        sut.setPubkyProfileUnread()
        assertTrue(sut.isPubkyProfileMissing.first())
        sut.setPubkyProfileSetupPending(true)
        assertTrue(sut.isPubkyProfileMissing.first())
        sut.setPubkyProfileSetupPending(false)
        assertFalse(sut.isPubkyProfileMissing.first())

        sut.setDeletedPubkyProfile("pubky")
        assertTrue(sut.isPubkyProfileMissing.first())
        sut.setDeletedPubkyProfile(null)
        assertFalse(sut.isPubkyProfileMissing.first())
    }

    @Test
    fun `swipe reports only the first visible to hidden transition`() = test {
        sut.update { it.copy(hideBalance = true) }

        assertFalse(sut.toggleHideBalanceFromSwipe())
        assertFalse(sut.data.first().ignoresHideBalanceToast)

        assertTrue(sut.toggleHideBalanceFromSwipe())
        assertTrue(sut.data.first().hideBalance)
        assertTrue(sut.data.first().ignoresHideBalanceToast)

        assertFalse(SettingsStore(context).toggleHideBalanceFromSwipe())
        assertFalse(sut.data.first().hideBalance)
    }

    @Test
    fun `disabled swipe does not hide the balance or consume the first toast`() = test {
        sut.update { it.copy(enableSwipeToHideBalance = false) }

        assertFalse(sut.toggleHideBalanceFromSwipe())
        assertFalse(sut.data.first().hideBalance)
        assertFalse(sut.data.first().ignoresHideBalanceToast)
    }

    @Test
    fun `restoring settings allows first gesture guidance on this device`() = test {
        val backup = SettingsBackupV1(
            createdAt = 0L,
            settings = SettingsData(
                ignoresSwitchUnitToast = true,
                ignoresHideBalanceToast = true,
            ),
        )

        assertTrue(sut.restoreFromBackup(backup).isSuccess)
        assertFalse(sut.data.first().ignoresSwitchUnitToast)
        assertFalse(sut.data.first().ignoresHideBalanceToast)
    }

    @Test
    fun `restoring settings keeps the received sheet hold armed by the restore in flight`() = test {
        // Regression: the hold is armed before the backup is read, so a wholesale settings restore used
        // to wipe it and let the replayed history raise Received sheets over the wallet.
        val restoreStartedAt = 1_700_000_000L
        sut.update { it.copy(pendingRestoreActivitySeenSince = restoreStartedAt) }
        val backup = SettingsBackupV1(createdAt = 0L, settings = SettingsData())

        assertTrue(sut.restoreFromBackup(backup).isSuccess)

        assertEquals(restoreStartedAt, sut.data.first().pendingRestoreActivitySeenSince)
        assertTrue(sut.data.first().pendingRestoreActivitySeen)
    }

    @Test
    fun `allowances follow the dev settings switch only while dev mode is on`() = test {
        assertEquals(PaykitFeatureFlags.areAllowancesEnabledByDefault, sut.areAllowancesEnabled.first())

        sut.update { it.copy(isDevModeEnabled = true) }
        sut.setAreAllowancesEnabled(false)
        assertFalse(SettingsStore(context).areAllowancesEnabled.first())

        sut.update { it.copy(isDevModeEnabled = false) }
        assertEquals(PaykitFeatureFlags.areAllowancesEnabledByDefault, sut.areAllowancesEnabled.first())
    }

    @Test
    fun `whatever switches allowances on notes when, and what leaves them on doesn't`() = test {
        var nowMs = System.currentTimeMillis()
        val clock = object : Clock {
            override fun now() = Instant.fromEpochMilliseconds(nowMs)
        }
        val sut = SettingsStore(context, clock)
        val withoutDevMode = SettingsData(isDevModeEnabled = false)
        val switches = listOf<suspend () -> Unit>(
            { sut.setAreAllowancesEnabled(true) },
            {
                sut.noteAllowancesSwitch()
                sut.update { it.copy(isDevModeEnabled = false) }
            },
            { sut.restoreFromBackup(SettingsBackupV1(createdAt = 0L, settings = withoutDevMode)) },
            { sut.reset() },
        )
        switches.forEachIndexed { index, switchOn ->
            sut.update { it.copy(isDevModeEnabled = true) }
            sut.setAreAllowancesEnabled(false)
            nowMs++

            switchOn()

            assertTrue(sut.areAllowancesEnabled.first(), "Switch $index")
            assertEquals(nowMs, sut.allowancesEnabledAtMs.first(), "Switch $index")
            val enabledAtMs = nowMs++
            sut.noteAllowancesSwitch()
            assertEquals(enabledAtMs, sut.allowancesEnabledAtMs.first(), "Switch $index")
        }
    }

    @Test
    fun `allowances need dev mode and the flag to differ from the default`() {
        for (default in listOf(true, false)) {
            assertEquals(default, PaykitFeatureFlags.areAllowancesEnabled(false, null, default))
            assertEquals(default, PaykitFeatureFlags.areAllowancesEnabled(false, !default, default))
            assertEquals(default, PaykitFeatureFlags.areAllowancesEnabled(true, null, default))
            assertTrue(PaykitFeatureFlags.areAllowancesEnabled(true, true, default))
            assertFalse(PaykitFeatureFlags.areAllowancesEnabled(true, false, default))
        }
    }

    @Test
    fun `restoring settings keeps the restore tip recorded on this device`() = test {
        sut.update { it.copy(restoreSyncedBlockHeight = 900L) }
        val backup = SettingsBackupV1(createdAt = 0L, settings = SettingsData(restoreSyncedBlockHeight = 5L))

        assertTrue(sut.restoreFromBackup(backup).isSuccess)

        assertEquals(900L, sut.data.first().restoreSyncedBlockHeight)
    }

    @Test
    fun `restoring legacy or explicit public settings requires a new opt in and preserves private sharing`() = test {
        for ((independentSharing, wasShared) in listOf(false to true, true to true, true to false)) {
            val backup = SettingsBackupV1(
                createdAt = 0L,
                settings = SettingsData(
                    hasIndependentPaykitSharing = independentSharing,
                    hasConfirmedPublicPaykitEndpoints = wasShared,
                    sharesPublicPaykitEndpoints = wasShared,
                    publicPaykitCleanupPending = true,
                    sharesPrivatePaykitEndpoints = true,
                ),
            )
            sut.restoreFromBackup(backup).getOrThrow()
            val restored = sut.data.first()
            assertFalse(restored.sharesPublicPaykitEndpoints)
            assertFalse(restored.hasConfirmedPublicPaykitEndpoints)
            assertTrue(restored.sharesPrivatePaykitEndpoints)
            // Only once they were no longer shared had the user asked to remove them.
            assertEquals(!wasShared, restored.isPublicPaykitWithdrawalOwed)
            assertEquals(!independentSharing, restored.legacyPublicAddressQuarantinePending)
            assertTrue(restored.hasIndependentPaykitSharing)
        }
    }
}
