package to.bitkit.ui.screens.contacts

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import to.bitkit.ui.components.BottomSheet
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.CenteredProfileHeader
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.LinkRow
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SheetSize
import to.bitkit.ui.components.TagButton
import to.bitkit.ui.components.Text13Up
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.shared.util.shareText
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent

@Composable
fun ContactDetailScreen(
    viewModel: ContactDetailViewModel,
    onBackClick: () -> Unit,
    onActivityClick: (String) -> Unit,
    showDeleteAction: Boolean = false,
    onContactDeleted: () -> Unit = {},
    onEditContact: (String) -> Unit = {},
    onRequestPayment: (String) -> Unit = {},
    onPay: (String) -> Unit = {},
    isOpeningPayment: Boolean = false,
    onCancelPay: () -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // An activity recreation keeps a payment that is still opening; leaving the screen drops it.
    val activity = LocalActivity.current
    DisposableEffect(viewModel) {
        onDispose { if (activity?.isChangingConfigurations != true) viewModel.dismissRequestOrPaySheet() }
    }

    // The sheet shows the progress of the payment picked on it, and closes once that opened or failed.
    var wasOpeningPayment by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(isOpeningPayment) {
        if (wasOpeningPayment && !isOpeningPayment) viewModel.dismissRequestOrPaySheet()
        wasOpeningPayment = isOpeningPayment
    }

    LaunchedEffect(Unit) {
        viewModel.effects.collect {
            when (it) {
                ContactDetailEffect.ContactDeleted -> onContactDeleted()
                is ContactDetailEffect.OpenPayment -> onPay(it.publicKey)
            }
        }
    }

    Content(
        uiState = uiState.copy(isPayLoading = uiState.isPayLoading || isOpeningPayment),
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
        onClickPay = { viewModel.onClickPay() },
    )

    val contact = uiState.profile
    if (uiState.showRequestOrPaySheet && contact != null) {
        RequestOrPaySheet(
            contact = contact,
            isPayLoading = isOpeningPayment,
            onDismiss = {
                viewModel.dismissRequestOrPaySheet()
                onCancelPay()
            },
            onPay = { onPay(contact.publicKey) },
            onRequest = {
                viewModel.dismissRequestOrPaySheet()
                onRequestPayment(contact.publicKey)
            },
        )
    }
}

/** Smallest height the Request or Pay illustration is shown at; below it the illustration is hidden. */
private val MIN_ILLUSTRATION_HEIGHT = 72.dp

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun RequestOrPaySheet(
    contact: PubkyProfile,
    isPayLoading: Boolean,
    onDismiss: () -> Unit,
    onPay: () -> Unit,
    onRequest: () -> Unit,
) {
    BottomSheet(onDismissRequest = onDismiss) {
        RequestOrPaySheetContent(
            contact = contact,
            isPayLoading = isPayLoading,
            onPay = onPay,
            onRequest = onRequest,
            modifier = Modifier.sheetHeight(SheetSize.MEDIUM, isModal = true)
        )
    }
}

@Composable
internal fun RequestOrPaySheetContent(
    contact: PubkyProfile,
    isPayLoading: Boolean,
    onPay: () -> Unit,
    onRequest: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .gradientBackground()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("RequestOrPaySheet")
    ) {
        SheetTopBar(titleText = stringResource(R.string.wallet__payment_request_or_pay))
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
            ) {
                BoxWithConstraints(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                ) {
                    if (maxHeight >= MIN_ILLUSTRATION_HEIGHT) {
                        Image(
                            painter = painterResource(R.drawable.coin_stack),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .sizeIn(maxWidth = 256.dp, maxHeight = 256.dp)
                                .aspectRatio(1f)
                        )
                    }
                }
                Display(
                    text = stringResource(R.string.wallet__payment_request_or_pay_headline)
                        .withAccent(accentColor = Colors.Purple),
                )
                VerticalSpacer(12.dp)
                BodyM(
                    text = stringResource(R.string.wallet__payment_request_or_pay_description, contact.name),
                    color = Colors.White64,
                )
            }
        }
        VerticalSpacer(24.dp)
        val payLabel = stringResource(R.string.wallet__payment_request_pay)
        val requestLabel = stringResource(R.string.wallet__payment_request_request)
        val textMeasurer = rememberTextMeasurer()
        val buttonStyle = MaterialTheme.typography.labelLarge
        val iconWidth = 16.dp + ButtonSize.Large.primaryGap
        val minimumButtonWidth = with(LocalDensity.current) {
            maxOf(
                textMeasurer.measure(payLabel, buttonStyle, softWrap = false).size.width.toDp() +
                    iconWidth + ButtonSize.Large.secondaryHorizontalPadding * 2,
                textMeasurer.measure(requestLabel, buttonStyle, softWrap = false).size.width.toDp() +
                    iconWidth + ButtonSize.Large.primaryHorizontalPadding * 2,
            )
        }
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                maxItemsInEachRow = if (maxWidth >= minimumButtonWidth * 2 + 16.dp) 2 else 1,
                modifier = Modifier.fillMaxWidth()
            ) {
                SecondaryButton(
                    text = payLabel,
                    onClick = onPay,
                    isLoading = isPayLoading,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_sent),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    testTag = "RequestOrPayPay",
                    modifier = Modifier.weight(1f)
                )
                PrimaryButton(
                    text = requestLabel,
                    onClick = onRequest,
                    enabled = !isPayLoading,
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_received),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("RequestOrPayRequest")
                )
            }
        }
        VerticalSpacer(16.dp)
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
                isPayLoading = uiState.isPayLoading,
                isWalletReady = uiState.isWalletReady,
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
    isPayLoading: Boolean,
    isWalletReady: Boolean,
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
            if (isWalletReady && PaykitFeatureFlags.canPayWithoutRequest) {
                ActionButton(
                    onClick = onClickPay,
                    iconRes = R.drawable.ic_coins,
                    isLoading = isPayLoading,
                    modifier = Modifier.testTag("ContactPay")
                )
            } else if (isWalletReady) {
                val requestDescription = stringResource(R.string.wallet__payment_request_request)
                ActionButton(
                    onClick = onClickRequest,
                    iconRes = R.drawable.ic_coins,
                    modifier = Modifier
                        .semantics { contentDescription = requestDescription }
                        .testTag("ContactRequest")
                )
            }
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
internal fun ContactScanDialog(onCancel: () -> Unit) {
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        ScreenColumn(modifier = Modifier.testTag("ContactScanLoading")) {
            AppTopBar(
                titleText = stringResource(R.string.contacts__detail_title),
                onBackClick = onCancel,
            )
            LoadingState()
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
