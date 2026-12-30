package to.bitkit.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.navigation.navigation
import androidx.navigation.toRoute
import androidx.test.core.app.ApplicationProvider
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ext.createChannelDetails
import to.bitkit.models.HwWalletBalance
import to.bitkit.models.NodeLifecycleState
import to.bitkit.repositories.LightningState
import to.bitkit.ui.components.AllowanceRoute
import to.bitkit.ui.components.Sheet
import to.bitkit.ui.components.SubscriptionRoute
import to.bitkit.ui.components.navigateIfNotCurrent
import to.bitkit.ui.screens.wallets.receive.ReceiveRoute
import to.bitkit.utils.AppError
import to.bitkit.viewmodels.ConnectionStartupFailure
import to.bitkit.viewmodels.RestoreState
import to.bitkit.viewmodels.TransferViewModel
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ContentViewTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `a saved contact replaces add contact opened with another key form`() {
        val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = Routes.Home) {
                composable<Routes.Home> {}
                composable<Routes.AddContact> {}
                composable<Routes.ContactDetail> {}
            }
        }
        navController.navigateTo(Routes.AddContact("PUBKY-AS-TYPED"))

        navController.navigateToSavedContact("pubky-canonical")

        val shown = navController.currentBackStackEntry?.toRoute<Routes.ContactDetail>()
        assertEquals("pubky-canonical", shown?.publicKey)
        navController.popBackStack()
        assertTrue(navController.currentDestination?.hasRoute<Routes.Home>() == true)
    }

    @Test
    fun `only the contact import routes open without paykit payments`() {
        assertTrue(Routes.ContactImportOverview.opensWithoutPaykitPayments())
        assertTrue(Routes.ContactImportSelect.opensWithoutPaykitPayments())
        assertFalse(Routes.Contacts().opensWithoutPaykitPayments())
        assertFalse(Routes.ContactDetail("pubky-key").opensWithoutPaykitPayments())
        assertFalse(Routes.Profile.opensWithoutPaykitPayments())
    }

    @Test
    fun `profile navigation waits for identity lookup and preserves disconnected identities`() = runTest {
        val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = Routes.Home) {
                composable<Routes.Home> {}
                composable<Routes.Profile> {}
                composable<Routes.ProfileIntro> {}
                composable<Routes.PubkyChoice> {}
            }
        }
        for (hasSeenIntro in listOf(false, true)) {
            assertNull(profileDestination(identityExists = null, hasSeenIntro))
        }
        val cases = listOf(
            Triple(false, false, Routes.ProfileIntro),
            Triple(false, true, Routes.PubkyChoice),
            Triple(true, false, Routes.Profile),
            Triple(true, true, Routes.Profile),
        )
        for ((identityExists, hasSeenIntro, expected) in cases) {
            navController.popBackStack(Routes.Home, inclusive = false)
            val destination = requireNotNull(profileDestination(identityExists, hasSeenIntro))
            assertEquals(expected, destination)
            val identity = MutableStateFlow<Boolean?>(null)
            repeat(2) { launch { navController.navigateToProfile(identity, hasSeenIntro) } }
            runCurrent()
            assertTrue(navController.currentDestination?.hasRoute<Routes.Home>() == true)
            identity.value = identityExists
            runCurrent()
            assertTrue(navController.currentDestination?.hasRoute(expected::class) == true)
            val entry = navController.currentBackStackEntry
            navController.navigateIfNotCurrent(destination)
            assertEquals(entry, navController.currentBackStackEntry)
        }
        navController.popBackStack(Routes.Home, inclusive = false)
        val identity = MutableStateFlow<Boolean?>(null)
        launch { navController.navigateToProfile(identity, hasSeenIntro = true) }
        runCurrent()
        navController.navigateTo(Routes.ProfileIntro)
        identity.value = true
        runCurrent()
        assertTrue(navController.currentDestination?.hasRoute<Routes.ProfileIntro>() == true)
    }

    @Test
    fun `contacts intro fallback awaits identity and removes intro only when still current`() = runTest {
        val navController = NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = Routes.Home) {
                composable<Routes.Home> {}
                composable<Routes.ContactsIntro> {}
                composable<Routes.Profile> {}
                composable<Routes.ProfileIntro> {}
                composable<Routes.PubkyChoice> {}
            }
        }
        for ((savedIdentity, hasSeenIntro, expected) in listOf(
            Triple(true, false, Routes.Profile),
            Triple(true, true, Routes.Profile),
            Triple(false, false, Routes.ProfileIntro),
            Triple(false, true, Routes.PubkyChoice),
        )) {
            navController.navigateTo(Routes.ContactsIntro)
            val identity = MutableStateFlow<Boolean?>(null)
            repeat(2) {
                launch { navController.navigateToProfile(identity, hasSeenIntro) { popUpTo(Routes.Home) } }
            }
            runCurrent()
            assertTrue(navController.currentDestination?.hasRoute<Routes.ContactsIntro>() == true)
            identity.value = savedIdentity
            runCurrent()
            assertTrue(navController.currentDestination?.hasRoute(expected::class) == true)
            navController.popBackStack()
            assertTrue(navController.currentDestination?.hasRoute<Routes.Home>() == true)
        }
        navController.navigateTo(Routes.ContactsIntro)
        val identity = MutableStateFlow<Boolean?>(null)
        launch { navController.navigateToProfile(identity, true) { popUpTo(Routes.Home) } }
        runCurrent()
        navController.popBackStack()
        identity.value = true
        runCurrent()
        assertTrue(navController.currentDestination?.hasRoute<Routes.Home>() == true)
    }

    @Test
    fun `wallet initialization waits for successful startup after each failure`() {
        val states = listOf(
            NodeLifecycleState.Initializing,
            NodeLifecycleState.ErrorStarting(AppError("offline")),
            NodeLifecycleState.Initializing,
            NodeLifecycleState.Starting,
            NodeLifecycleState.Running,
            NodeLifecycleState.ErrorStarting(AppError("offline")),
            NodeLifecycleState.Initializing,
            NodeLifecycleState.Running,
        )
        val completion = states.map {
            shouldFinishWalletInitialization(it, RestoreState.Retry(1), false)
        }

        assertEquals(listOf(false, false, false, false, true, false, false, true), completion)
    }

    @Test
    fun `ordinary foreground errors preserve navigation while initialization and required recovery stay restricted`() {
        val ordinary = ConnectionStartupFailure("offline", requiresRecovery = false)
        val required = ConnectionStartupFailure("restore incomplete")
        assertFalse(shouldPresentWalletRecovery(false, RestoreState.Initial, ordinary))
        assertFalse(shouldPresentWalletRecovery(false, RestoreState.Settled, ordinary))
        assertTrue(shouldPresentWalletRecovery(true, RestoreState.Initial, ordinary))
        assertTrue(shouldPresentWalletRecovery(false, RestoreState.BackupFailed(1), ordinary))
        assertTrue(shouldPresentWalletRecovery(false, RestoreState.Initial, required))
    }

    @Test
    fun `running wallet waits for backup and metadata restoration`() {
        val pendingRestores = listOf(
            RestoreState.InProgress.Wallet,
            RestoreState.InProgress.Metadata,
            RestoreState.BackupFailed(1),
        )
        for (restore in pendingRestores) {
            assertTrue(shouldPresentWalletRecovery(false, restore, null))
            assertFalse(shouldFinishWalletInitialization(NodeLifecycleState.Running, restore, false))
        }
        assertFalse(shouldFinishWalletInitialization(NodeLifecycleState.Running, RestoreState.Completed(), true))
        assertTrue(shouldFinishWalletInitialization(NodeLifecycleState.Running, RestoreState.Completed(), false))
    }

    @Test
    fun `pending profile opens once and rearms after completion or cold start`() {
        val navigation = PubkyProfileSetupNavigation()

        assertTrue(navigation.shouldNavigate(true, true, "a", true, openPageId = null))
        assertFalse(navigation.shouldNavigate(true, true, "a", true, openPageId = "1"))
        assertFalse(navigation.shouldNavigate(true, true, "a", true, openPageId = null))
        assertFalse(navigation.shouldNavigate(true, false, "a", true, openPageId = null))
        assertTrue(navigation.shouldNavigate(true, true, "a", true, openPageId = null))
        assertTrue(PubkyProfileSetupNavigation().shouldNavigate(true, true, "a", true, openPageId = null))
    }

    @Test
    fun `pending profile doesn't open again after leaving a page something else opened`() {
        val navigation = PubkyProfileSetupNavigation()

        assertFalse(navigation.shouldNavigate(true, true, "a", true, openPageId = "1"))
        assertFalse(navigation.shouldNavigate(true, true, "a", true, openPageId = null))
    }

    @Test
    fun `pending profile opens for the next pubky though the page of the one before is still there`() {
        val navigation = PubkyProfileSetupNavigation()

        assertFalse(navigation.shouldNavigate(true, true, "a", true, openPageId = "1"))
        // Signed out over it, then back on it.
        assertFalse(navigation.shouldNavigate(true, false, null, true, openPageId = null))
        assertFalse(navigation.shouldNavigate(true, false, null, true, openPageId = "1"))
        assertTrue(navigation.shouldNavigate(true, true, "b", true, openPageId = "1"))
        assertFalse(navigation.shouldNavigate(true, true, "b", true, openPageId = "2"))
        assertFalse(navigation.shouldNavigate(true, true, "b", true, openPageId = null))
    }

    @Test
    fun `a profile page that was open stays as it was once android restores the screens`() {
        val tester = StateRestorationTester(composeRule)
        var isPending: Boolean? by mutableStateOf(true)
        var publicKey: String? by mutableStateOf("a")
        var openPageId: String? by mutableStateOf("1")
        var opened = 0
        tester.setContent {
            PubkyProfileSetupEffect(true, isPending, publicKey, canNavigate = true, openPageId) { opened++ }
        }
        composeRule.waitForIdle()

        // Another page is open over it, as from the menu.
        openPageId = null
        composeRule.waitForIdle()
        // Neither the stored value nor the session is there at first once Android ended the app.
        isPending = null
        publicKey = null
        tester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        isPending = true
        composeRule.waitForIdle()
        publicKey = "a"
        composeRule.waitForIdle()
        assertEquals(0, opened)

        // Back on it, it is still the first pubky's.
        openPageId = "1"
        publicKey = "b"
        composeRule.waitForIdle()
        assertEquals(1, opened)
    }

    @Test
    fun `a profile page that takes the place of another is known for its own pubky`() {
        var publicKey: String? by mutableStateOf("a")
        var openPageId: String? by mutableStateOf("1")
        var opened = 0
        composeRule.setContent {
            PubkyProfileSetupEffect(true, isPending = true, publicKey, canNavigate = true, openPageId) { opened++ }
        }
        composeRule.waitForIdle()
        publicKey = "b"
        composeRule.waitForIdle()
        assertEquals(1, opened)

        openPageId = "2"
        composeRule.waitForIdle()
        publicKey = "c"
        composeRule.waitForIdle()
        assertEquals(2, opened)
    }

    @Test
    fun `pending profile takes the place of the wallet's own page, also of a restored one`() {
        val navigation = PubkyProfileSetupNavigation()
        assertFalse(navigation.shouldNavigate(true, false, null, true, openPageId = "1"))
        assertTrue(navigation.shouldNavigate(true, true, "a", true, openPageId = "1"))
        assertFalse(navigation.shouldNavigate(true, true, "a", true, openPageId = "2"))

        val restored = PubkyProfileSetupNavigation(openPage = "1" to null)
        assertTrue(restored.shouldNavigate(true, true, "a", true, openPageId = "1"))
    }

    @Test
    fun `pending profile keeps a page restored before its session`() {
        val navigation = PubkyProfileSetupNavigation(openPage = "1" to "a")

        assertFalse(navigation.shouldNavigate(true, true, null, true, openPageId = "1"))
        assertFalse(navigation.shouldNavigate(true, true, "a", true, openPageId = "1"))
        assertFalse(navigation.shouldNavigate(true, true, "a", true, openPageId = null))
    }

    @Test
    fun `pending profile waits for auth feature and sheet gates`() {
        val navigation = PubkyProfileSetupNavigation()

        assertFalse(navigation.shouldNavigate(false, true, "a", true, openPageId = null))
        assertFalse(navigation.shouldNavigate(true, true, null, true, openPageId = null))
        assertFalse(navigation.shouldNavigate(true, true, "a", false, openPageId = null))
        assertTrue(navigation.shouldNavigate(true, true, "a", true, openPageId = null))
    }

    @Test
    fun `a handled root screen link dismisses the open sheet`() {
        val result = shouldDismissSheetForScreenLink(handled = true, currentSheet = Sheet.Receive())

        assertTrue(result)
    }

    @Test
    fun `a rejected screen link leaves the open sheet alone`() {
        val result = shouldDismissSheetForScreenLink(handled = false, currentSheet = Sheet.Receive())

        assertFalse(result)
    }

    @Test
    fun `a handled root screen link with no sheet open dismisses nothing`() {
        val result = shouldDismissSheetForScreenLink(handled = true, currentSheet = null)

        assertFalse(result)
    }

    @Test
    fun `receive presentation key changes only between sheet presentations`() {
        val sheet = Sheet.Receive()
        val samePresentation = sheet.copy(route = ReceiveRoute.EditInvoice)
        val nextPresentation = Sheet.Receive()

        assertEquals(receiveSheetPresentationKey(sheet), receiveSheetPresentationKey(samePresentation))
        assertFalse(receiveSheetPresentationKey(sheet) == receiveSheetPresentationKey(nextPresentation))
    }

    @Test
    fun `savings transfer with only spark skips availability`() {
        val navController = transferNavController()
        val transferViewModel = mock<TransferViewModel>()

        navController.navigateToTransferSavings(isSparkOnly = true, transferViewModel = transferViewModel)

        verify(transferViewModel).beginSavingsTransfer()
        assertTrue(navController.currentDestination?.hasRoute<Routes.SavingsConfirm>() == true)
        assertFalse(navController.currentBackStack.value.any { it.destination.hasRoute<Routes.SavingsAvailability>() })
    }

    @Test
    fun `savings transfer with a channel opens availability`() {
        val navController = transferNavController()
        val transferViewModel = mock<TransferViewModel>()

        navController.navigateToTransferSavings(isSparkOnly = false, transferViewModel = transferViewModel)

        verify(transferViewModel, never()).beginSavingsTransfer()
        assertTrue(navController.currentDestination?.hasRoute<Routes.SavingsAvailability>() == true)
    }

    @Test
    fun `spark only needs a running node with no open channel and a spark balance`() {
        val running = LightningState(nodeLifecycleState = NodeLifecycleState.Running)
        val pending = createChannelDetails().copy(channelId = "pending", isChannelReady = false)
        val open = createChannelDetails().copy(channelId = "open", isChannelReady = true)

        assertTrue(isSparkOnly(running, 1_000uL))
        assertTrue(isSparkOnly(running.copy(channels = persistentListOf(pending)), 1_000uL))
        assertFalse(isSparkOnly(running.copy(channels = persistentListOf(open)), 1_000uL))
        assertFalse(isSparkOnly(running, 0uL))
        assertFalse(isSparkOnly(LightningState(), 1_000uL), "channels are unknown until the node runs")
    }

    @Test
    fun `savings transfer completion returns home and drops spending from back stack`() {
        val navController = transferNavController()
        navController.navigateTo(Routes.Spending)
        navController.navigateTo(Routes.SavingsAvailability)
        navController.navigateTo(Routes.SavingsProgress)

        navController.navigateOnSavingsTransferExit()

        assertTrue(navController.currentDestination?.hasRoute<Routes.Home>() == true)
        assertNull(navController.previousBackStackEntry)
    }

    @Test
    fun `savings transfer exit leaves a screen opened on top of the flow alone`() {
        val navController = transferNavController()
        navController.navigateTo(Routes.SavingsAvailability)
        navController.navigateTo(Routes.SavingsProgress)
        navController.navigateTo(Routes.Settings)

        navController.navigateOnSavingsTransferExit()

        assertTrue(navController.currentDestination?.hasRoute<Routes.Settings>() == true)
    }

    @Test
    fun `savings transfer exit does nothing once the transfer flow is gone`() {
        val navController = transferNavController()
        navController.navigateTo(Routes.Spending)
        navController.navigateTo(Routes.SavingsAvailability)
        navController.navigateTo(Routes.SavingsProgress)
        navController.navigateOnSavingsTransferExit()
        navController.navigateTo(Routes.Settings)

        navController.navigateOnSavingsTransferExit()

        assertTrue(navController.currentDestination?.hasRoute<Routes.Settings>() == true)
    }

    @Test
    fun `savings transfer exit leaves a later transfer screen alone`() {
        val navController = transferNavController()
        navController.navigateTo(Routes.SavingsAvailability)
        navController.navigateTo(Routes.SavingsProgress)
        navController.navigateOnSavingsTransferExit()
        navController.navigateTo(Routes.Spending)
        navController.navigateTo(Routes.Funding)

        navController.navigateOnSavingsTransferExit()

        assertTrue(navController.currentDestination?.hasRoute<Routes.Funding>() == true)
    }

    @Test
    fun `spending start route uses intro until seen`() {
        assertEquals(Routes.SpendingIntro, transferSpendingStartRoute(hasSeenSpendingIntro = false))
        assertEquals(Routes.SparkFundingNav, transferSpendingStartRoute(hasSeenSpendingIntro = true))
    }

    @Test
    fun `hardware spending start route keeps the wallet id after intro`() {
        val walletId = "trezor-1"

        assertEquals(Routes.SpendingIntroHw(walletId), transferSpendingStartRoute(false, walletId))
        assertEquals(Routes.SpendingAmountHw(walletId), transferSpendingStartRoute(true, walletId))
    }

    @Test
    fun `funding hardware row opens the funded wallet transfer or pairing without a wallet`() {
        assertNull(fundingHardwareRoute(emptyList(), hasSeenSpendingIntro = true))
        val wallets = listOf(HwWalletBalance("empty", 0uL), HwWalletBalance("funded", 5_000uL))

        assertEquals(Routes.SpendingAmountHw("funded"), fundingHardwareRoute(wallets, hasSeenSpendingIntro = true))
        assertEquals(Routes.SpendingIntroHw("funded"), fundingHardwareRoute(wallets, hasSeenSpendingIntro = false))
        val unfunded = wallets.take(1)
        assertEquals(Routes.SpendingAmountHw("empty"), fundingHardwareRoute(unfunded, hasSeenSpendingIntro = true))
    }

    @Test
    fun `setting up removes spending confirmation from the back stack`() {
        val navController = transferNavController()
        navController.navigateTo(Routes.SparkFundingNav)
        navController.navigateTo(Routes.SpendingConfirm)

        navController.navigateToSettingUp()
        assertTrue(navController.currentDestination?.hasRoute<Routes.SettingUp>() == true)

        navController.popBackStack()
        assertTrue(navController.currentDestination?.hasRoute<Routes.SpendingAmount>() == true)
    }

    @Test
    fun `transfer banner opens the deposit's progress and back returns home`() {
        val navController = transferNavController()

        navController.navigateToTransferProgress("txid")
        val entry = navController.currentBackStackEntry!!
        assertTrue(entry.destination.hasRoute<Routes.SettingUp>())
        assertEquals("txid", entry.toRoute<Routes.SettingUp>().txid)

        navController.popBackStack()
        assertTrue(navController.currentDestination?.hasRoute<Routes.Home>() == true)
    }

    @Test
    fun `an allowance to answer counts as seen only while the lock doesn't cover it, as a subscription does`() {
        assertTrue(isSeenOnceVisible(Sheet.Allowance(AllowanceRoute.Review("offer"))))
        assertFalse(isSeenOnceVisible(Sheet.Allowance(AllowanceRoute.Details("offer"))))
        assertFalse(isSeenOnceVisible(Sheet.Allowance(AllowanceRoute.Set(emptyList()))))

        assertTrue(isSeenOnceVisible(Sheet.Subscription(SubscriptionRoute.Review("proposal"))))
        assertFalse(isSeenOnceVisible(Sheet.Subscription(SubscriptionRoute.Details("proposal"))))
        assertTrue(isSeenOnceVisible(Sheet.Send(request = mock())))
        assertFalse(isSeenOnceVisible(Sheet.Send()))
        assertFalse(isSeenOnceVisible(null))
    }

    private fun transferNavController(): NavHostController =
        NavHostController(ApplicationProvider.getApplicationContext<Context>()).apply {
            navigatorProvider.addNavigator(ComposeNavigator())
            graph = createGraph(startDestination = Routes.Home) {
                composable<Routes.Home> {}
                composable<Routes.Spending> {}
                composable<Routes.Settings> {}
                navigation<Routes.TransferRoot>(startDestination = Routes.SavingsAvailability) {
                    composable<Routes.SavingsAvailability> {}
                    composable<Routes.SavingsConfirm> {}
                    composable<Routes.SavingsProgress> {}
                    composable<Routes.Funding> {}
                }
                navigation<Routes.SparkFundingNav>(startDestination = Routes.SpendingAmount) {
                    composable<Routes.SpendingAmount> {}
                    composable<Routes.SpendingConfirm> {}
                    composable<Routes.SettingUp> {}
                }
            }
        }
}
