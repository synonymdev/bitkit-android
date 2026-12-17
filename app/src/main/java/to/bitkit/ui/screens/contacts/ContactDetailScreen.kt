package to.bitkit.ui.screens.contacts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileLink
import to.bitkit.ui.components.ActionButton
import to.bitkit.ui.components.AddTagSheet
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.CenteredProfileHeader
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.LinkRow
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.TagButton
import to.bitkit.ui.components.Text13Up
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.shared.util.shareText
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

@Composable
fun ContactDetailScreen(
    viewModel: ContactDetailViewModel,
    onBackClick: () -> Unit,
    onActivityClick: (String) -> Unit,
    showDeleteAction: Boolean = false,
    onContactDeleted: () -> Unit = {},
    onEditContact: (String) -> Unit = {},
    onRequestPayment: (String) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        viewModel.effects.collect {
            if (it is ContactDetailEffect.ContactDeleted) onContactDeleted()
        }
    }

    Content(
        uiState = uiState,
        onBackClick = onBackClick,
        onClickEdit = { uiState.profile?.publicKey?.let(onEditContact) },
        showDeleteAction = showDeleteAction,
        onClickDelete = { viewModel.showDeleteConfirmation() },
        onClickCopy = { viewModel.copyPublicKey() },
        onClickActivity = { uiState.profile?.publicKey?.let(onActivityClick) },
        onClickShare = { uiState.profile?.publicKey?.let { shareText(context, it) } },
        onClickRetry = { viewModel.loadContact() },
        onAddTag = { viewModel.showAddTagSheet() },
        onRemoveTag = { viewModel.removeTag(it) },
        onDismissAddTagSheet = { viewModel.dismissAddTagSheet() },
        onSaveTag = { viewModel.addTag(it) },
        onDismissDeleteDialog = { viewModel.dismissDeleteConfirmation() },
        onConfirmDelete = { viewModel.deleteContact() },
        onClickRequest = { uiState.profile?.publicKey?.let(onRequestPayment) },
        onClickPay = { viewModel.showRequestOrPaySheet() },
    )

    val requestOrPayContact = uiState.profile
    if (uiState.showRequestOrPaySheet && requestOrPayContact != null) {
        RequestOrPaySheet(
            contact = requestOrPayContact,
            isPayLoading = uiState.isPayLoading,
            canRequest = true,
            onDismiss = { viewModel.dismissRequestOrPaySheet() },
            onPay = { viewModel.payWithoutRequest() },
            onRequest = {
                viewModel.dismissRequestOrPaySheet()
                onRequestPayment(requestOrPayContact.publicKey)
            },
        )
    }
}

@Composable
private fun Content(
    uiState: ContactDetailUiState,
    onBackClick: () -> Unit,
    onClickEdit: () -> Unit,
    showDeleteAction: Boolean,
    onClickDelete: () -> Unit,
    onClickCopy: () -> Unit,
    onClickActivity: () -> Unit,
    onClickShare: () -> Unit,
    onClickRetry: () -> Unit,
    onAddTag: () -> Unit,
    onRemoveTag: (String) -> Unit,
    onDismissAddTagSheet: () -> Unit,
    onSaveTag: (String) -> Unit,
    onDismissDeleteDialog: () -> Unit,
    onConfirmDelete: () -> Unit,
    onClickRequest: () -> Unit,
    onClickPay: () -> Unit,
) {
    val currentProfile = uiState.profile

    ScreenColumn {
        AppTopBar(
            titleText = stringResource(R.string.contacts__detail_title),
            onBackClick = onBackClick,
            actions = { DrawerNavIcon() },
        )

        when {
            uiState.isLoading -> LoadingState()
            currentProfile != null -> ContactBody(
                profile = currentProfile,
                tags = uiState.tags,
                showDeleteAction = showDeleteAction,
                onClickEdit = onClickEdit,
                onClickDelete = onClickDelete,
                onClickCopy = onClickCopy,
                onClickActivity = onClickActivity,
                onClickShare = onClickShare,
                onAddTag = onAddTag,
                onRemoveTag = onRemoveTag,
                onClickRequest = onClickRequest,
                onClickPay = onClickPay,
            )
            else -> EmptyState(onClickRetry = onClickRetry)
        }
    }

    if (uiState.showAddTagSheet) {
        AddTagSheet(
            onDismiss = onDismissAddTagSheet,
            onSave = onSaveTag,
        )
    }

    if (uiState.showDeleteDialog && currentProfile != null) {
        AppAlertDialog(
            title = stringResource(R.string.contacts__delete_confirm_title, currentProfile.name),
            text = stringResource(R.string.contacts__delete_confirm_text, currentProfile.name),
            confirmText = stringResource(R.string.common__delete_yes),
            onConfirm = onConfirmDelete,
            onDismiss = onDismissDeleteDialog,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContactBody(
    profile: PubkyProfile,
    tags: ImmutableList<String>,
    showDeleteAction: Boolean,
    onClickEdit: () -> Unit,
    onClickDelete: () -> Unit,
    onClickCopy: () -> Unit,
    onClickActivity: () -> Unit,
    onClickShare: () -> Unit,
    onAddTag: () -> Unit,
    onRemoveTag: (String) -> Unit,
    onClickRequest: () -> Unit,
    onClickPay: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
    ) {
        VerticalSpacer(24.dp)

        CenteredProfileHeader(
            publicKey = profile.publicKey,
            name = profile.name,
            bio = profile.bio,
            imageUrl = profile.imageUrl,
            nameTestTag = "ContactViewName",
            notesTestTag = "ContactViewNotes",
        )

        if (showDeleteAction) {
            VerticalSpacer(16.dp)
            HorizontalDivider(color = Colors.White10)
            VerticalSpacer(16.dp)
        } else {
            VerticalSpacer(24.dp)
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            if (PaykitFeatureFlags.canPayWithoutRequest) {
                ActionButton(
                    onClick = onClickPay,
                    iconRes = R.drawable.ic_sent,
                    modifier = Modifier.testTag("ContactPay")
                )
            }
            val requestDescription = stringResource(R.string.wallet__payment_request_request)
            ActionButton(
                onClick = onClickRequest,
                iconRes = R.drawable.ic_coins,
                modifier = Modifier
                    .semantics { contentDescription = requestDescription }
                    .testTag("ContactRequest")
            )
            ActionButton(
                onClick = onClickActivity,
                iconRes = R.drawable.ic_activity,
                modifier = Modifier.testTag("ContactActivity")
            )
            ActionButton(
                onClick = onClickCopy,
                iconRes = R.drawable.ic_copy_simple,
                modifier = Modifier.testTag("ContactCopy")
            )
            ActionButton(
                onClick = onClickShare,
                iconRes = R.drawable.ic_share,
                modifier = Modifier.testTag("ContactShare")
            )
            if (showDeleteAction) {
                ActionButton(
                    onClick = onClickDelete,
                    iconRes = R.drawable.ic_trash,
                    modifier = Modifier.testTag("ContactDelete")
                )
            } else {
                ActionButton(
                    onClick = onClickEdit,
                    iconRes = R.drawable.ic_pencil,
                    modifier = Modifier.testTag("ContactEdit")
                )
            }
        }

        VerticalSpacer(16.dp)
        HorizontalDivider(color = Colors.White10)
        VerticalSpacer(16.dp)

        profile.links.forEachIndexed { index, link ->
            LinkRow(label = link.label, value = link.url, linkIndex = index)
        }

        VerticalSpacer(16.dp)
        Text13Up(
            text = stringResource(R.string.profile__edit_tags),
            color = Colors.White64,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("ContactViewTagsHeader")
        )
        VerticalSpacer(8.dp)
        if (tags.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                tags.forEach { tag ->
                    TagButton(
                        text = tag,
                        onClick = { onRemoveTag(tag) },
                        accessibilityLabel = stringResource(R.string.common__remove_tag, tag),
                        displayIconClose = true,
                    )
                }
            }
            VerticalSpacer(8.dp)
        }
        Row(modifier = Modifier.fillMaxWidth()) {
            PrimaryButton(
                text = stringResource(R.string.profile__add_tag),
                onClick = onAddTag,
                size = ButtonSize.Small,
                fullWidth = false,
                icon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_tag),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                },
                modifier = Modifier.testTag("ContactAddTag")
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
private fun EmptyState(onClickRetry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp)
    ) {
        BodyM(text = stringResource(R.string.contacts__detail_empty_state), color = Colors.White64)
        VerticalSpacer(16.dp)
        SecondaryButton(
            text = stringResource(R.string.profile__retry_load),
            onClick = onClickRetry,
            modifier = Modifier.testTag("ContactRetry")
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        Content(
            uiState = ContactDetailUiState(
                profile = PubkyProfile(
                    publicKey = "pk8e3qm5...gxag",
                    name = "John Carvalho",
                    bio = "CEO at @synonym_to\n// Host of @thebizbtc",
                    imageUrl = null,
                    links = listOf(
                        PubkyProfileLink("Email", "john@synonym.to"),
                        PubkyProfileLink("Website", "https://bitcoinerrorlog.substack.com"),
                    ),
                    tags = listOf("CEO", "Bitcoin"),
                    status = null,
                ),
                tags = persistentListOf("CEO", "Bitcoin"),
            ),
            onBackClick = {},
            onClickEdit = {},
            showDeleteAction = true,
            onClickDelete = {},
            onClickCopy = {},
            onClickActivity = {},
            onClickShare = {},
            onClickRetry = {},
            onAddTag = {},
            onRemoveTag = {},
            onDismissAddTagSheet = {},
            onSaveTag = {},
            onDismissDeleteDialog = {},
            onConfirmDelete = {},
            onClickRequest = {},
            onClickPay = {},
        )
    }
}
