package to.bitkit.ui.screens.wallets.activity

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.di.BgDispatcher
import to.bitkit.models.PubkyProfile
import to.bitkit.models.Toast
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class ActivityAssignContactViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    private val activityRepo: ActivityRepo,
    private val pubkyRepo: PubkyRepo,
    private val paykitWalletService: PaykitWalletService,
) : ViewModel() {
    private companion object {
        const val TAG = "ActivityAssignContactViewModel"
    }

    private val _uiState = MutableStateFlow(ActivityAssignContactUiState())
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<ActivityAssignContactEffect>(extraBufferCapacity = 1)
    val effects = _effects.asSharedFlow()

    // Refreshes under way, which load contacts from before the identity check until the load ends.
    private val refreshes = MutableStateFlow(0)

    init {
        viewModelScope.launch {
            pubkyRepo.contacts.collect { contacts ->
                _uiState.update {
                    it.copy(
                        contacts = contacts.sortedBy { contact -> contact.name.lowercase() }.toImmutableList(),
                        isLoading = pubkyRepo.isLoadingContacts.value ||
                            paykitWalletService.startsInProgress.value > 0 ||
                            refreshes.value > 0,
                    )
                }
            }
        }
        viewModelScope.launch {
            // A wallet still opening has no contacts to read yet, as on the contacts list.
            combine(
                pubkyRepo.isLoadingContacts,
                paykitWalletService.startsInProgress,
                refreshes,
            ) { isLoading, starts, refreshing ->
                isLoading || starts > 0 || refreshing > 0
            }.collect { isLoading ->
                _uiState.update { it.copy(isLoading = isLoading) }
            }
        }
        viewModelScope.launch {
            paykitWalletService.signerTakeoverNeeded.collect { isNeeded ->
                _uiState.update { it.copy(showSignerTakeover = isNeeded && !it.isRing) }
            }
        }
        refresh()
    }

    /**
     * Reloads the contacts, which opens the wallet again if a start was declined, cancelled or failed. As on the
     * contacts list, a Pubky Ring identity shows the contacts Bitkit keeps for it.
     */
    fun refresh() {
        viewModelScope.launch {
            // Loading already when the identity check ends, so no empty state shows before the contacts load.
            refreshes.update { it + 1 }
            try {
                // The identity is known only once the repository has initialized; before, none reads as Ring's.
                pubkyRepo.awaitInitialization()
                val isRing = pubkyRepo.isRingAdoptedIdentity()
                _uiState.update {
                    it.copy(
                        isRing = isRing,
                        isIdentityChecked = true,
                        showSignerTakeover = it.showSignerTakeover && !isRing,
                    )
                }
                pubkyRepo.loadContacts()
            } finally {
                refreshes.update { it - 1 }
            }
        }
    }

    /** Another device signs for this identity: only the user's yes moves signing, and so contacts, to this one. */
    fun answerSignerTakeover(takeOver: Boolean) = paykitWalletService.answerSignerTakeover(takeOver)

    fun assignContact(activityId: String, publicKey: String) {
        // Claimed before launching, so a second tap on another contact finds it taken.
        var claimed = false
        _uiState.update {
            claimed = it.selectedContactKey == null
            if (claimed) it.copy(selectedContactKey = publicKey) else it
        }
        if (!claimed) return

        viewModelScope.launch(bgDispatcher) {
            activityRepo.setContact(
                contactPublicKey = publicKey,
                forPaymentId = activityId,
                syncLdkPayments = false,
            ).onSuccess {
                _effects.emit(ActivityAssignContactEffect.Close)
            }.onFailure {
                Logger.error("Failed to assign contact for activity '$activityId'", it, context = TAG)
                _uiState.update { state -> state.copy(selectedContactKey = null) }
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.common__error),
                    description = context.getString(R.string.common__error_body),
                )
            }
        }
    }
}

@Stable
data class ActivityAssignContactUiState(
    val contacts: ImmutableList<PubkyProfile> = persistentListOf(),
    val isLoading: Boolean = false,
    val selectedContactKey: String? = null,
    val showSignerTakeover: Boolean = false,
    /** A Pubky Ring identity's wallet never asks for the signer takeover. */
    val isRing: Boolean = false,
    /** Whether the identity is known yet: the check runs after the screen opens. */
    val isIdentityChecked: Boolean = false,
)

sealed interface ActivityAssignContactEffect {
    data object Close : ActivityAssignContactEffect
}

@Composable
fun ActivityAssignContactScreen(
    activityId: String,
    onBackClick: () -> Unit,
    viewModel: ActivityAssignContactViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(activityId) {
        viewModel.effects.collect {
            when (it) {
                ActivityAssignContactEffect.Close -> onBackClick()
            }
        }
    }

    ActivityAssignContactContent(
        uiState = uiState,
        onBackClick = onBackClick,
        onContactClick = { viewModel.assignContact(activityId, it.publicKey) },
    )

    if (uiState.showSignerTakeover) {
        AppAlertDialog(
            title = stringResource(R.string.contacts__signer_takeover_title),
            text = stringResource(R.string.contacts__signer_takeover_text),
            confirmText = stringResource(R.string.contacts__signer_takeover_confirm),
            onConfirm = { viewModel.answerSignerTakeover(true) },
            onDismiss = { viewModel.answerSignerTakeover(false) },
        )
    }
}

@Composable
private fun ActivityAssignContactContent(
    uiState: ActivityAssignContactUiState,
    onBackClick: () -> Unit = {},
    onContactClick: (PubkyProfile) -> Unit = {},
) {
    ScreenColumn(modifier = Modifier.testTag("AssignActivityContactScreen")) {
        AppTopBar(
            titleText = stringResource(R.string.wallet__activity_assign_contact_title),
            onBackClick = onBackClick,
            actions = { DrawerNavIcon() },
        )

        when {
            !uiState.isIdentityChecked || uiState.isLoading && uiState.contacts.isEmpty() -> {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.fillMaxSize()
                ) {
                    GradientCircularProgressIndicator()
                }
            }

            uiState.contacts.isEmpty() -> {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp)
                ) {
                    BodyM(
                        text = stringResource(R.string.wallet__activity_assign_contact_empty),
                        color = Colors.White64,
                    )
                }
            }

            else -> AssignContactList(
                contacts = uiState.contacts,
                selectedContactKey = uiState.selectedContactKey,
                onContactClick = onContactClick,
            )
        }
    }
}

@Composable
private fun AssignContactList(
    contacts: ImmutableList<PubkyProfile>,
    selectedContactKey: String?,
    onContactClick: (PubkyProfile) -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        item {
            Caption13Up(
                text = stringResource(R.string.contacts__nav_title),
                color = Colors.White64,
                modifier = Modifier.padding(top = 16.dp, bottom = 16.dp)
            )
            HorizontalDivider(color = Colors.White10)
        }

        items(contacts, key = { it.publicKey }) { contact ->
            AssignActivityContactRow(
                contact = contact,
                enabled = selectedContactKey == null,
                onClickContact = { onContactClick(contact) },
                modifier = Modifier.testTag("AssignActivityContact_${contact.publicKey}")
            )
            HorizontalDivider(color = Colors.White10)
        }
    }
}

@Composable
private fun AssignActivityContactRow(
    contact: PubkyProfile,
    enabled: Boolean,
    onClickContact: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .clickableAlpha(enabled = enabled) { onClickContact() }
            .padding(vertical = 24.dp)
    ) {
        PubkyContactAvatar(profile = contact)
        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.weight(1f)
        ) {
            BodyS(
                text = contact.truncatedPublicKey,
                color = Colors.White64,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BodySSB(
                text = contact.name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        ActivityAssignContactContent(
            uiState = ActivityAssignContactUiState(
                contacts = persistentListOf(PubkyProfile.placeholder("pubky1")),
                isIdentityChecked = true,
            ),
        )
    }
}
