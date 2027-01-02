package to.bitkit.usecases

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import to.bitkit.data.SettingsData
import to.bitkit.data.SettingsStore
import to.bitkit.repositories.BackupRepo
import to.bitkit.repositories.PublicPaykitRepo
import to.bitkit.repositories.WalletRepo
import to.bitkit.test.BaseUnitTest
import kotlin.test.assertEquals

class KeepContactPaymentsOnUseCaseTest : BaseUnitTest() {
    private val settingsStore = mock<SettingsStore>()
    private val publicPaykitRepo = mock<PublicPaykitRepo>()
    private val walletRepo = mock<WalletRepo>()
    private val backupRepo = mock<BackupRepo>()
    private val settings = MutableStateFlow(SettingsData())
    private val isProfileSetupPending = MutableStateFlow(false)
    private val deletedProfile = MutableStateFlow<String?>(null)
    private val isProfileUnread = MutableStateFlow(false)

    private val readyState = ContactPaymentsState(
        walletExists = true,
        isWiping = false,
        isRestoring = false,
        isPaykitUiEnabled = true,
        isProfileSetupPending = false,
        isPublicOn = false,
    )

    private val sut = KeepContactPaymentsOnUseCase(
        ioDispatcher = testDispatcher,
        settingsStore = settingsStore,
        publicPaykitRepo = publicPaykitRepo,
        walletRepo = walletRepo,
        backupRepo = backupRepo,
    )

    @Before
    fun setUp() {
        whenever(settingsStore.data).thenReturn(settings)
        whenever(settingsStore.isPaykitSwitchOn).thenReturn(MutableStateFlow(true))
        whenever(settingsStore.isPubkyProfileMissing).thenReturn(
            combine(isProfileSetupPending, isProfileUnread, deletedProfile) { isSetupPending, isUnread, deleted ->
                isSetupPending || isUnread || deleted != null
            },
        )
        whenever(walletRepo.walletExists()).thenReturn(true)
        whenever(backupRepo.isWiping).thenReturn(MutableStateFlow(false))
        whenever { publicPaykitRepo.setPublicEnabled(any()) }.thenReturn(Result.success(Unit))
    }

    @Test
    fun `enables public payments when they are off`() {
        assertEquals(ContactPaymentsDecision(enablePublic = true), decideContactPayments(readyState))
    }

    @Test
    fun `leaves public payments that are on`() {
        assertEquals(
            ContactPaymentsDecision(enablePublic = false),
            decideContactPayments(readyState.copy(isPublicOn = true)),
        )
    }

    @Test
    fun `does nothing unless every guard passes`() {
        listOf(
            readyState.copy(walletExists = false),
            readyState.copy(isWiping = true),
            readyState.copy(isRestoring = true),
            readyState.copy(isPaykitUiEnabled = false),
            readyState.copy(isProfileSetupPending = true),
        ).forEach { assertEquals(ContactPaymentsDecision(enablePublic = false), decideContactPayments(it)) }
    }

    @Test
    fun `turns public payments on for the current profile`() = test {
        sut()

        verify(publicPaykitRepo).setPublicEnabled(true)
    }

    @Test
    fun `waits while the profile is being set up`() = test {
        isProfileSetupPending.value = true

        sut()

        verify(publicPaykitRepo, never()).setPublicEnabled(any())
    }

    @Test
    fun `waits until it is known whether there is a profile`() = test {
        isProfileUnread.value = true

        sut()

        verify(publicPaykitRepo, never()).setPublicEnabled(any())
    }

    @Test
    fun `waits when the profile is found missing between two reads`() = test {
        isProfileSetupPending.value = true
        // One edit changes both, so a read before it and one after it see neither.
        whenever(settingsStore.isPubkyProfileSetupPending).thenReturn(flowOf(false))
        whenever(settingsStore.isPubkyProfileUnread).thenReturn(flowOf(false))

        sut()

        verify(publicPaykitRepo, never()).setPublicEnabled(any())
    }

    @Test
    fun `waits while the profile this wallet deleted is not set up again`() = test {
        deletedProfile.value = "pubky"

        sut()

        verify(publicPaykitRepo, never()).setPublicEnabled(any())
    }

    @Test
    fun `changes nothing when public payments are on`() = test {
        settings.update { it.copy(sharesPublicPaykitEndpoints = true) }

        sut()

        verify(publicPaykitRepo, never()).setPublicEnabled(any())
    }
}
