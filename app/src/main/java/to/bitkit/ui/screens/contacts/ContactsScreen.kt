package to.bitkit.ui.screens.contacts

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.ui.components.ActionButton
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.HorizontalSpacer
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyContactAvatar
import to.bitkit.ui.components.SearchInput
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.Text13Up
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.shared.modifiers.clickableAlpha
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

@Composable
fun ContactsScreen(
    viewModel: ContactsViewModel,
    onBackClick: () -> Unit,
    onClickMyProfile: () -> Unit,
    onClickContact: (String) -> Unit,
    onAddContact: (String) -> Unit = {},
    onScanQr: () -> Unit = {},
    onOpenImport: () -> Unit = {},
    openAddContactSheet: Boolean = false,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { viewModel.refresh() }

    val activity = LocalActivity.current
    DisposableEffect(viewModel) {
        onDispose { if (activity?.isChangingConfigurations != true) viewModel.stopWalletRetry() }
    }

    LaunchedEffect(Unit) {
        viewModel.effects.collect {
            when (it) {
                ContactsEffect.OpenImport -> onOpenImport()
            }
        }
    }

    ContactsContent(
        uiState = uiState,
        onBackClick = onBackClick,
        onClickMyProfile = onClickMyProfile,
        onClickContact = onClickContact,
        onSearchTextChange = { viewModel.onSearchTextChange(it) },
        onAddContact = onAddContact,
        onScanQr = onScanQr,
        onImportFromPubky = viewModel::importFromPubky,
        onRetryWallet = viewModel::retryWallet,
        openAddContactSheet = openAddContactSheet,
    )
}

@Composable
internal fun ContactsContent(
    uiState: ContactsUiState,
    onBackClick: () -> Unit,
    onClickMyProfile: () -> Unit,
    onClickContact: (String) -> Unit,
    onSearchTextChange: (String) -> Unit,
    onAddContact: (String) -> Unit,
    onScanQr: () -> Unit,
    onImportFromPubky: () -> Unit,
    onRetryWallet: () -> Unit,
    openAddContactSheet: Boolean,
) {
    var showAddContactSheet by rememberSaveable { mutableStateOf(openAddContactSheet) }

    ScreenColumn {
        AppTopBar(
            titleText = stringResource(R.string.contacts__nav_title),
            onBackClick = onBackClick,
            actions = { DrawerNavIcon() },
        )

        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            VerticalSpacer(16.dp)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                SearchInput(
                    value = uiState.searchText,
                    onValueChange = onSearchTextChange,
                    modifier = Modifier.weight(1f)
                )
                HorizontalSpacer(8.dp)
                ActionButton(
                    onClick = { showAddContactSheet = true },
                    enabled = uiState.canAddContact,
                    iconRes = R.drawable.ic_plus,
                    modifier = Modifier.testTag("ContactsAddButton")
                )
            }
            VerticalSpacer(16.dp)
        }

        when {
            !uiState.isIdentityChecked -> LoadingState()
            uiState.isLoading && uiState.contacts.isEmpty() -> LoadingState()
            uiState.isEmpty && uiState.searchText.isBlank() -> EmptyState(
                myProfile = uiState.myProfile,
                canImportFromPubky = uiState.canImportFromPubky,
                isPreparingImport = uiState.isPreparingImport,
                isUnread = uiState.isUnread,
                canRetryWallet = uiState.canRetryWallet,
                isWalletOpening = uiState.isWalletOpening,
                onClickMyProfile = onClickMyProfile,
                onAddContact = { showAddContactSheet = true },
                onImportFromPubky = onImportFromPubky,
                onRetryWallet = onRetryWallet,
            )
            else -> ContactsList(
                contacts = uiState.contacts,
                myProfile = uiState.myProfile,
                showMyProfile = uiState.searchText.isBlank(),
                needsApproval = uiState.needsApproval && uiState.searchText.isBlank(),
                isWalletOpening = uiState.isWalletOpening,
                onClickMyProfile = onClickMyProfile,
                onClickContact = onClickContact,
                onRetryWallet = onRetryWallet,
            )
        }
    }

    // Even when the intro asked to open the sheet, it waits until a contact can be added.
    if (showAddContactSheet && uiState.canAddContact) {
        AddContactSheet(
            currentPublicKey = uiState.myProfile?.publicKey,
            contacts = uiState.allContacts,
            onDismiss = { showAddContactSheet = false },
            onSubmit = { publicKey ->
                showAddContactSheet = false
                onAddContact(publicKey)
            },
            onScanQr = {
                showAddContactSheet = false
                onScanQr()
            },
        )
    }
}

@Composable
private fun ContactsList(
    contacts: ImmutableList<PubkyProfile>,
    myProfile: PubkyProfile?,
    showMyProfile: Boolean,
    needsApproval: Boolean,
    isWalletOpening: Boolean,
    onClickMyProfile: () -> Unit,
    onClickContact: (String) -> Unit,
    onRetryWallet: () -> Unit,
) {
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        if (showMyProfile && myProfile != null) {
            item {
                Text13Up(
                    text = stringResource(R.string.contacts__my_profile),
                    color = Colors.White64,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp)
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                ContactRow(
                    profile = myProfile,
                    onClick = onClickMyProfile,
                    modifier = Modifier.testTag("ContactsMyProfile")
                )
            }
        }

        if (contacts.isNotEmpty()) {
            item {
                Text13Up(
                    text = stringResource(R.string.contacts__contacts_header),
                    color = Colors.White64,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp)
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            }

            items(contacts, key = { it.publicKey }) { contact ->
                ContactRow(
                    profile = contact,
                    onClick = { onClickContact(contact.publicKey) },
                    modifier = Modifier.testTag("Contact_${contact.publicKey}")
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            }
        }

        if (needsApproval) {
            item {
                RetryWalletButton(
                    isWalletOpening = isWalletOpening,
                    onRetryWallet = onRetryWallet,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }
    }
}

@Composable
private fun ContactRow(
    profile: PubkyProfile,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = modifier
            .fillMaxWidth()
            .clickableAlpha(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 24.dp)
    ) {
        PubkyContactAvatar(profile = profile)

        Column(
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.weight(1f)
        ) {
            Text13Up(
                text = profile.truncatedPublicKey,
                color = Colors.White64,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            BodyMSB(
                text = profile.name,
                color = Colors.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun LoadingState() {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.fillMaxSize()
    ) {
        GradientCircularProgressIndicator(modifier = Modifier.size(24.dp))
    }
}

@Composable
private fun EmptyState(
    myProfile: PubkyProfile?,
    canImportFromPubky: Boolean,
    isPreparingImport: Boolean,
    isUnread: Boolean,
    canRetryWallet: Boolean,
    isWalletOpening: Boolean,
    onClickMyProfile: () -> Unit,
    onAddContact: () -> Unit,
    onImportFromPubky: () -> Unit,
    onRetryWallet: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize()
    ) {
        myProfile?.let {
            Text13Up(
                text = stringResource(R.string.contacts__my_profile),
                color = Colors.White64,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp)
            )
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            ContactRow(
                profile = it,
                onClick = onClickMyProfile,
                modifier = Modifier.testTag("ContactsMyProfile")
            )
        }

        Text13Up(
            text = stringResource(R.string.contacts__contacts_header),
            color = Colors.White64,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 16.dp)
        )
        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
        Column(
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp)
        ) {
            BodyM(
                text = stringResource(
                    if (isUnread) R.string.contacts__detail_empty_state else R.string.contacts__intro_description
                ),
                color = Colors.White64,
            )
            PrimaryButton(
                text = stringResource(R.string.contacts__intro_add_contact),
                onClick = onAddContact,
                modifier = Modifier.testTag("ContactsEmptyAddButton")
            )
            if (canImportFromPubky) {
                SecondaryButton(
                    text = stringResource(R.string.contacts__import_from_pubky),
                    onClick = onImportFromPubky,
                    isLoading = isPreparingImport,
                    modifier = Modifier.testTag("ContactsImportFromPubky")
                )
            }
            if (canRetryWallet) {
                RetryWalletButton(isWalletOpening = isWalletOpening, onRetryWallet = onRetryWallet)
            }
        }
    }
}

@Composable
private fun RetryWalletButton(
    isWalletOpening: Boolean,
    onRetryWallet: () -> Unit,
    modifier: Modifier = Modifier,
) {
    SecondaryButton(
        text = stringResource(R.string.profile__retry_load),
        onClick = onRetryWallet,
        isLoading = isWalletOpening,
        modifier = modifier.testTag("ContactsRetry")
    )
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        ContactsContent(
            uiState = ContactsUiState(
                contacts = persistentListOf(
                    PubkyProfile("pk1", "Alex Stronghand", "", null, emptyList(), status = null),
                    PubkyProfile("pk2", "Anna Pleb", "", null, emptyList(), status = null),
                    PubkyProfile("pk3", "Areem Holden", "", null, emptyList(), status = null),
                    PubkyProfile("pk4", "Craig Wrong", "", null, emptyList(), status = null),
                ),
                myProfile = PubkyProfile("pk0", "Satoshi Nakamoto", "", null, emptyList(), status = null),
                isIdentityChecked = true,
            ),
            onBackClick = {},
            onClickMyProfile = {},
            onClickContact = {},
            onSearchTextChange = {},
            onAddContact = {},
            onScanQr = {},
            onImportFromPubky = {},
            onRetryWallet = {},
            openAddContactSheet = false,
        )
    }
}
