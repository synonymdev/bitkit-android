package to.bitkit.ui.screens.profile

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.models.PubkyAuthClaim
import to.bitkit.models.PubkyAuthClaim.Item
import to.bitkit.models.PubkyAuthPermission
import to.bitkit.models.PubkyAuthShop
import to.bitkit.models.PubkyProfile
import to.bitkit.models.WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE
import to.bitkit.models.WatchOnlyAccountRecord
import to.bitkit.models.WatchOnlyAccountSetupState
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.AuthCheckView
import to.bitkit.ui.components.BiometricsView
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Caption13Up
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.FillHeight
import to.bitkit.ui.components.HorizontalSpacer
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.PubkyImage
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.SheetSize
import to.bitkit.ui.components.Text13Up
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.settings.SettingsButtonRow
import to.bitkit.ui.components.settings.SettingsButtonValue
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.shared.modifiers.sheetHeight
import to.bitkit.ui.theme.AppSwitchDefaults
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberBiometricAuthSupported
import to.bitkit.ui.utils.removeAccentTags
import to.bitkit.ui.utils.withAccent
import to.bitkit.ui.utils.withAccentBoldBright

@Composable
fun PubkyAuthApprovalSheet(
    authUrl: String,
    viewModel: PubkyAuthApprovalViewModel,
    onDismiss: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    DisposableEffect(viewModel, authUrl) {
        onDispose { viewModel.cancelLocalAuth(authUrl) }
    }

    LaunchedEffect(authUrl) { viewModel.load(authUrl) }

    Box {
        Content(
            uiState = uiState,
            isCurrentRequest = uiState.authUrl == authUrl,
            onAuthorize = {
                if (uiState.authUrl == authUrl) viewModel.requestAuthorize(authUrl)
            },
            onApproveWatchOnly = {
                if (uiState.authUrl == authUrl) viewModel.approveWatchOnlyConsent(authUrl)
            },
            onBack = {
                if (uiState.authUrl == authUrl) viewModel.returnToPreviousStep(authUrl)
            },
            onSelectAccount = { viewModel.selectAccount(authUrl, it) },
            onConfirmAccount = { viewModel.confirmAccountChoice(authUrl) },
            onRetryUsdt = { viewModel.loadUsdtAddress(authUrl) },
            onShareUsdt = viewModel::setShareUsdt,
            onCancel = { viewModel.dismiss() },
            onDismiss = { viewModel.dismiss() },
        )

        PubkyAuthorizationLocalAuth(viewModel = viewModel, onDismiss = onDismiss)
    }
}

@Composable
private fun PubkyAuthorizationLocalAuth(
    viewModel: PubkyAuthApprovalViewModel,
    onDismiss: () -> Unit,
) {
    var showBiometrics by remember { mutableStateOf(false) }
    var showAuthCheck by remember { mutableStateOf(false) }
    var pendingAuthUrl by remember { mutableStateOf<String?>(null) }

    val app = appViewModel ?: return
    val settings = settingsViewModel ?: return
    val isPinEnabled by settings.isPinEnabled.collectAsStateWithLifecycle()
    val isBiometricEnabled by settings.isBiometricEnabled.collectAsStateWithLifecycle()
    val canUseBiometrics by app.canUseBiometrics.collectAsStateWithLifecycle()
    val isBiometrySupported = rememberBiometricAuthSupported()

    LaunchedEffect(Unit) {
        viewModel.effects.collect {
            when (it) {
                is PubkyAuthApprovalEffect.RequestLocalAuth -> {
                    pendingAuthUrl = it.authUrl
                    when (
                        resolvePubkyApprovalLocalAuthMode(
                            isPinEnabled = isPinEnabled,
                            isBiometricEnabled = isBiometricEnabled,
                            isBiometrySupported = isBiometrySupported,
                            canUseBiometrics = canUseBiometrics,
                        )
                    ) {
                        PubkyApprovalLocalAuthMode.AuthCheck -> {
                            showBiometrics = false
                            showAuthCheck = true
                        }

                        PubkyApprovalLocalAuthMode.Biometrics -> {
                            showAuthCheck = false
                            showBiometrics = true
                        }

                        PubkyApprovalLocalAuthMode.None -> {
                            pendingAuthUrl = null
                            viewModel.confirmAuthorize(it.authUrl)
                        }
                    }
                }
                PubkyAuthApprovalEffect.Dismiss -> onDismiss()
            }
        }
    }

    if (showAuthCheck) {
        AuthCheckView(
            appViewModel = app,
            settingsViewModel = settings,
            onSuccess = {
                showAuthCheck = false
                pendingAuthUrl?.let { viewModel.confirmAuthorize(it) }
                pendingAuthUrl = null
            },
            onBack = {
                showAuthCheck = false
                pendingAuthUrl?.let(viewModel::cancelLocalAuth)
                pendingAuthUrl = null
            },
        )
    }

    if (showBiometrics) {
        BiometricsView(
            onSuccess = {
                showBiometrics = false
                pendingAuthUrl?.let { viewModel.confirmAuthorize(it) }
                pendingAuthUrl = null
            },
            onFailure = {
                showBiometrics = false
                pendingAuthUrl?.let(viewModel::cancelLocalAuth)
                pendingAuthUrl = null
            },
        )
    }
}

internal enum class PubkyApprovalLocalAuthMode {
    None,
    Biometrics,
    AuthCheck,
}

internal fun resolvePubkyApprovalLocalAuthMode(
    isPinEnabled: Boolean,
    isBiometricEnabled: Boolean,
    isBiometrySupported: Boolean,
    canUseBiometrics: Boolean,
): PubkyApprovalLocalAuthMode = when {
    // A locked-out app must not approve on biometrics, nor without any check at all
    isPinEnabled || !canUseBiometrics -> PubkyApprovalLocalAuthMode.AuthCheck
    isBiometricEnabled && isBiometrySupported -> PubkyApprovalLocalAuthMode.Biometrics
    else -> PubkyApprovalLocalAuthMode.None
}

@Composable
private fun Content(
    uiState: PubkyAuthApprovalUiState,
    isCurrentRequest: Boolean,
    onAuthorize: () -> Unit,
    onApproveWatchOnly: () -> Unit,
    onBack: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onRetryUsdt: () -> Unit = {},
    onShareUsdt: (Boolean) -> Unit = {},
    onSelectAccount: (String?) -> Unit = {},
    onConfirmAccount: () -> Unit = {},
) {
    val approvalState = if (isCurrentRequest) uiState.state else ApprovalState.Loading
    val headerTitle = approvalHeaderTitle(approvalState)
    val onBackAction = approvalBackAction(
        approvalState = approvalState,
        showsReceivingDetails = uiState.showsReceivingDetails,
        onBack = onBack,
        onCancel = onCancel,
        onDismiss = onDismiss,
    )

    Column(
        modifier = Modifier
            .sheetHeight(SheetSize.LARGE)
            .background(Colors.Gray7)
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        SheetTopBar(
            titleText = headerTitle,
            onBack = onBackAction,
            titleStyle = if (approvalState == ApprovalState.WatchOnlyConsent) {
                AppTextStyles.Subtitle.copy(letterSpacing = 0.sp, lineHeight = 22.sp)
            } else {
                AppTextStyles.Subtitle
            },
        )

        when (approvalState) {
            ApprovalState.Loading -> LoadingContent()
            ApprovalState.WatchOnlyConsent -> WatchOnlyConsentContent(
                uiState = uiState,
                onRetryUsdt = onRetryUsdt,
                onShareUsdt = onShareUsdt,
                onApprove = onApproveWatchOnly,
                onCancel = onCancel,
            )
            ApprovalState.ChooseAccount -> ChooseAccountContent(
                uiState = uiState,
                onSelect = onSelectAccount,
                onContinue = onConfirmAccount,
                onCancel = onCancel,
            )
            ApprovalState.Authorize -> AuthorizeContent(
                uiState = uiState,
                onAuthorize = onAuthorize,
                onCancel = onCancel,
            )
            ApprovalState.Authenticating, ApprovalState.Authorizing -> AuthorizingContent(
                uiState = uiState,
            )
            ApprovalState.Success -> SuccessContent(
                uiState = uiState,
                onDismiss = onDismiss,
            )
        }
    }
}

@Composable
private fun approvalHeaderTitle(approvalState: ApprovalState): String = when (approvalState) {
    ApprovalState.WatchOnlyConsent -> stringResource(R.string.profile__auth_approval_watch_only_intro_nav_title)
    ApprovalState.ChooseAccount -> stringResource(R.string.profile__auth_approval_account_nav_title)
    ApprovalState.Success -> stringResource(R.string.profile__auth_approval_success)
    else -> stringResource(R.string.profile__auth_approval_title)
}

private fun approvalBackAction(
    approvalState: ApprovalState,
    showsReceivingDetails: Boolean,
    onBack: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
): (() -> Unit)? = when (approvalState) {
    ApprovalState.ChooseAccount -> onBack
    ApprovalState.Authorize if showsReceivingDetails -> onBack
    ApprovalState.Authorize, ApprovalState.Authenticating, ApprovalState.Authorizing -> onCancel
    ApprovalState.Success -> onDismiss
    else -> null
}

@Composable
private fun ColumnScope.WatchOnlyConsentContent(
    uiState: PubkyAuthApprovalUiState,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
    onRetryUsdt: () -> Unit,
    onShareUsdt: (Boolean) -> Unit,
) {
    Column(modifier = Modifier.weight(1f).testTag("PubkyAuthWatchOnlyConsent")) {
        Box(contentAlignment = Alignment.BottomCenter, modifier = Modifier.weight(1f).fillMaxWidth()) {
            Image(
                painter = painterResource(R.drawable.coin_stack_4),
                contentDescription = null,
                modifier = Modifier
                    .size(256.dp)
                    .graphicsLayer {
                        scaleX = COIN_SCALE
                        scaleY = COIN_SCALE
                        translationY = COIN_OFFSET_Y.toPx()
                    },
            )
        }
        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            VerticalSpacer(32.dp)
            Display(
                text = stringResource(R.string.profile__auth_approval_watch_only_intro_title)
                    .withAccent(
                        accentColor = if (uiState.bitkitClaim?.sharesBitcoin == true) Colors.Blue else Colors.Usdt
                    ),
            )
            VerticalSpacer(8.dp)
            BodyM(
                text = stringResource(
                    when {
                        uiState.bitkitClaim?.sharesBitcoin == true -> {
                            R.string.profile__auth_approval_watch_only_intro_description
                        }
                        uiState.usdtRequired -> R.string.profile__auth_approval_usdt_intro_description
                        else -> R.string.profile__auth_approval_usdt_intro_optional
                    }
                ),
                color = Colors.White64,
                letterSpacing = 0.sp,
            )
        }
    }
    if (uiState.showsUsdtDetails && (!uiState.usdtRequired || uiState.usdtAddress == null)) {
        VerticalSpacer(32.dp)
        UsdtSharingChoice(uiState, onShareUsdt, onRetryUsdt)
    }
    VerticalSpacer(32.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SecondaryButton(
            text = stringResource(R.string.common__cancel),
            onClick = onCancel,
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            modifier = Modifier.weight(1f).testTag("PubkyAuthWatchOnlyCancel")
        )
        PrimaryButton(
            text = stringResource(R.string.profile__auth_approval_watch_only_intro_approve),
            onClick = onApprove,
            enabled = uiState.canAuthorize,
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            modifier = Modifier.weight(1f).testTag("PubkyAuthWatchOnlyApprove")
        )
    }
    VerticalSpacer(16.dp)
}

@Composable
private fun ColumnScope.ChooseAccountContent(
    uiState: PubkyAuthApprovalUiState,
    onSelect: (String?) -> Unit,
    onContinue: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .weight(1f)
            .verticalScroll(rememberScrollState())
            .testTag("PubkyAuthChooseAccount")
    ) {
        VerticalSpacer(8.dp)
        BodyM(
            text = stringResource(R.string.profile__auth_approval_account_description),
            color = Colors.White64,
            letterSpacing = 0.sp,
        )
        VerticalSpacer(16.dp)
        uiState.existingAccounts.forEach { account ->
            SettingsButtonRow(
                title = account.name,
                subtitle = account.derivationPath,
                value = SettingsButtonValue.BooleanValue(uiState.selectedAccountId == account.id),
                onClick = { onSelect(account.id) },
                modifier = Modifier
                    .semantics { selected = uiState.selectedAccountId == account.id }
                    .testTag("PubkyAuthAccount_${account.accountIndex}")
            )
        }
        SettingsButtonRow(
            title = stringResource(R.string.profile__auth_approval_account_new),
            value = SettingsButtonValue.BooleanValue(uiState.selectedAccountId == null),
            onClick = { onSelect(null) },
            modifier = Modifier
                .semantics { selected = uiState.selectedAccountId == null }
                .testTag("PubkyAuthAccountNew")
        )
    }
    VerticalSpacer(32.dp)
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SecondaryButton(
            text = stringResource(R.string.common__cancel),
            onClick = onCancel,
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            modifier = Modifier.weight(1f).testTag("PubkyAuthAccountCancel")
        )
        PrimaryButton(
            text = stringResource(R.string.common__continue),
            onClick = onContinue,
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            modifier = Modifier.weight(1f).testTag("PubkyAuthAccountContinue")
        )
    }
    VerticalSpacer(16.dp)
}

@Composable
private fun UsdtSharingChoice(
    uiState: PubkyAuthApprovalUiState,
    onShareUsdt: (Boolean) -> Unit,
    onRetryUsdt: () -> Unit,
) {
    Column(modifier = Modifier.testTag("PubkyAuthUsdtDetails")) {
        if (!uiState.usdtRequired) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .toggleable(value = uiState.shareUsdt, role = Role.Switch, onValueChange = onShareUsdt)
                    .testTag("PubkyAuthShareUsdt")
            ) {
                BodyM(
                    text = stringResource(
                        if (uiState.bitkitClaim?.sharesBitcoin == true) {
                            R.string.profile__auth_approval_share_usdt_optional
                        } else {
                            R.string.profile__auth_approval_share_usdt
                        }
                    ),
                    color = Colors.White64,
                    letterSpacing = 0.sp,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = uiState.shareUsdt,
                    onCheckedChange = null,
                    colors = AppSwitchDefaults.colors.copy(
                        checkedTrackColor = Colors.Blue,
                        checkedBorderColor = Colors.Blue,
                        checkedIconColor = Colors.Blue,
                    ),
                    modifier = Modifier.clearAndSetSemantics {}
                )
            }
        }
        if (uiState.usdtAddress == null) {
            VerticalSpacer(8.dp)
            BodyS(
                text = stringResource(
                    when {
                        uiState.usdtUnavailable && uiState.usdtRequired -> R.string.usdt__error_configuration
                        uiState.usdtUnavailable -> R.string.profile__auth_approval_usdt_unavailable
                        else -> R.string.profile__auth_approval_usdt_loading
                    }
                ),
                color = Colors.White64,
            )
            if (uiState.usdtUnavailable) {
                VerticalSpacer(8.dp)
                BodySSB(
                    text = stringResource(R.string.common__retry),
                    color = Colors.Blue,
                    modifier = Modifier.clickable(onClick = onRetryUsdt).testTag("PubkyAuthRetryUsdt")
                )
            }
        }
    }
}

@Composable
private fun ColumnScope.LoadingContent() {
    FillHeight()
    PrimaryButton(
        text = stringResource(R.string.profile__auth_approval_authorizing),
        onClick = {},
        isLoading = true,
        enabled = false,
    )
    VerticalSpacer(16.dp)
}

@Composable
private fun ColumnScope.AuthorizeContent(
    uiState: PubkyAuthApprovalUiState,
    onAuthorize: () -> Unit,
    onCancel: () -> Unit,
) {
    ApprovalDetails(uiState = uiState)

    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SecondaryButton(
            text = stringResource(R.string.common__cancel),
            onClick = onCancel,
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            modifier = Modifier.weight(1f),
        )
        PrimaryButton(
            text = stringResource(R.string.profile__auth_approval_authorize),
            onClick = onAuthorize,
            enabled = uiState.canAuthorize,
            textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
            modifier = Modifier
                .weight(1f)
                .testTag("PubkyAuthAuthorize")
        )
    }
    VerticalSpacer(16.dp)
}

@Composable
private fun ColumnScope.AuthorizingContent(
    uiState: PubkyAuthApprovalUiState,
) {
    ApprovalDetails(uiState = uiState)

    Column(
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = ButtonSize.Large.height)
    ) {
        BodySSB(
            text = stringResource(R.string.profile__auth_approval_authorizing),
            color = Colors.White32,
        )
        if (uiState.isFinishing) {
            BodyS(
                text = stringResource(R.string.profile__auth_approval_service_finishing),
                color = Colors.White64,
                letterSpacing = 0.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("PubkyAuthFinishing")
            )
        }
    }
    VerticalSpacer(16.dp)
}

@Composable
private fun ColumnScope.ApprovalDetails(
    uiState: PubkyAuthApprovalUiState,
) {
    BoxWithConstraints(modifier = Modifier.weight(1f)) {
        Column(
            verticalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
        ) {
            Column {
                VerticalSpacer(8.dp)

                if (uiState.createsIdentity) {
                    BodyM(text = stringResource(R.string.pubky_auth__signup_description), color = Colors.White64)
                    VerticalSpacer(16.dp)
                }
                if (uiState.permissions.isNotEmpty()) {
                    DescriptionText(
                        clientId = uiState.clientId,
                        serviceName = uiState.serviceName,
                        isShop = uiState.isShop,
                    )
                    VerticalSpacer(32.dp)
                }
                if (uiState.usdtRequired && !uiState.isUsdtEnabled) {
                    BodyM(text = stringResource(R.string.profile__auth_approval_usdt_disabled), color = Colors.White64)
                    VerticalSpacer(24.dp)
                }
                if (uiState.permissions.isNotEmpty()) {
                    if (uiState.isShop) {
                        ShopPermissionsSection()
                    } else {
                        PermissionsSection(permissions = uiState.permissions)
                    }
                    if (uiState.relayUrl != null) SectionDivider()
                }
                uiState.relayUrl?.let { RelaySection(relayUrl = it) }
            }

            Column {
                TrustWarning()
                VerticalSpacer(16.dp)

                uiState.homeserverPublicKey?.takeIf { uiState.createsIdentity }?.let { homeserver ->
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Colors.Gray6, RoundedCornerShape(16.dp))
                            .padding(24.dp)
                            .testTag("PubkySignupHomeserver")
                    ) {
                        Text13Up(text = stringResource(R.string.pubky_auth__homeserver), color = Colors.White64)
                        BodyMSB(text = homeserver)
                    }
                } ?: uiState.profile?.let { ProfileCard(it) }
                VerticalSpacer(24.dp)
            }
        }
    }
}

@Composable
private fun ColumnScope.SuccessContent(
    uiState: PubkyAuthApprovalUiState,
    onDismiss: () -> Unit,
) {
    BoxWithConstraints(modifier = Modifier.weight(1f)) {
        Column(
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
        ) {
            val sharedDetails = uiState.bitkitClaim?.takeIf {
                it.sharesBitcoin || (it.sharesUsdt && uiState.shareUsdt)
            }?.let { claim ->
                stringResource(
                    when {
                        !claim.sharesBitcoin -> R.string.profile__auth_approval_shared_usdt
                        claim.sharesUsdt && uiState.shareUsdt -> R.string.profile__auth_approval_shared_both
                        else -> R.string.profile__auth_approval_shared_bitcoin
                    }
                )
            }
            SuccessDescriptionText(
                clientId = uiState.clientId,
                serviceName = uiState.serviceName,
                truncatedKey = uiState.profile?.authDisplayPublicKey.orEmpty(),
                isShop = uiState.isShop,
                sharedDetails = sharedDetails,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp)
                    .then(if (sharedDetails != null) Modifier.testTag("PubkyAuthSharedDetails") else Modifier)
            )
            Image(
                painter = painterResource(R.drawable.check),
                contentDescription = null,
                modifier = Modifier
                    .size(256.dp)
                    .graphicsLayer {
                        scaleX = CHECK_SCALE
                        scaleY = CHECK_SCALE
                    },
            )

            VerticalSpacer(16.dp)
        }
    }

    PrimaryButton(
        text = stringResource(R.string.profile__auth_approval_ok),
        onClick = onDismiss,
        textStyle = AppTextStyles.BodySSB.copy(letterSpacing = 0.sp),
        modifier = Modifier.testTag("PubkyAuthOK")
    )
    VerticalSpacer(16.dp)
}

@Composable
private fun DescriptionText(clientId: String, serviceName: String, isShop: Boolean) {
    val requester = clientId.asLiteralRequestText()
    val service = serviceName.asLiteralRequestText()
    val text = when {
        isShop -> stringResource(R.string.profile__auth_approval_service_description, requester)
        requester.isNotBlank() -> stringResource(R.string.profile__auth_approval_service_named, requester, service)
        else -> stringResource(R.string.profile__auth_approval_service, service)
    }
    BodyM(text = text.withAccentBoldBright(), color = Colors.White64, letterSpacing = 0.sp)
}

@Composable
private fun SuccessDescriptionText(
    clientId: String,
    serviceName: String,
    truncatedKey: String,
    isShop: Boolean,
    modifier: Modifier = Modifier,
    sharedDetails: String? = null,
) {
    val requester = clientId.asLiteralRequestText()
    val service = serviceName.asLiteralRequestText()
    val text = when {
        isShop -> stringResource(R.string.profile__auth_approval_service_success, truncatedKey, requester)

        requester.isNotBlank() ->
            stringResource(R.string.profile__auth_approval_success_detail_named, truncatedKey, requester, service)

        else -> stringResource(R.string.profile__auth_approval_success_detail, truncatedKey, service)
    }
    BodyM(
        text = (text + sharedDetails?.let { "\n\n$it" }.orEmpty()).withAccentBoldBright(),
        color = Colors.White64,
        letterSpacing = 0.sp,
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
private fun Section(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        Text13Up(text = title, color = Colors.White64)
        content()
    }
}

@Composable
private fun PermissionsSection(permissions: ImmutableList<PubkyAuthPermission>) {
    Section(title = stringResource(R.string.profile__auth_approval_permissions)) {
        permissions.forEach { PermissionRow(it) }
    }
}

@Composable
private fun ShopPermissionsSection() {
    Section(
        title = stringResource(R.string.profile__auth_approval_permissions),
        modifier = Modifier.testTag("PubkyAuthShopPermissions")
    ) {
        ShopPermissionRow(R.string.profile__auth_approval_service_permission_request)
        ShopPermissionRow(R.string.profile__auth_approval_service_permission_contacts)
        ShopPermissionRow(R.string.profile__auth_approval_service_permission_received)
    }
}

@Composable
private fun ShopPermissionRow(@StringRes text: Int) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_check),
            contentDescription = null,
            tint = Colors.White,
            modifier = Modifier.size(16.dp)
        )
        HorizontalSpacer(4.dp)
        BodySSB(text = stringResource(text), modifier = Modifier.weight(1f))
    }
}

@Composable
private fun RelaySection(relayUrl: String) {
    Section(title = stringResource(R.string.profile__auth_approval_relay)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Icon(
                painter = painterResource(R.drawable.ic_globe),
                contentDescription = null,
                tint = Colors.White,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(16.dp)
            )
            HorizontalSpacer(4.dp)
            SelectionContainer(modifier = Modifier.weight(1f)) {
                BodySSB(text = relayUrl.asLiteralRequestText(), modifier = Modifier.testTag("PubkyAuthRelayOrigin"))
            }
        }
    }
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(color = Colors.White10, modifier = Modifier.padding(vertical = 12.dp))
}

@Composable
private fun PermissionRow(permission: PubkyAuthPermission) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_folder),
            contentDescription = null,
            tint = Colors.White,
            modifier = Modifier.size(16.dp)
        )
        HorizontalSpacer(4.dp)
        BodySSB(
            text = permission.displayPath,
            modifier = Modifier.weight(1f)
        )
        Text13Up(
            text = permission.displayAccess,
            color = Colors.Gray1,
        )
    }
}

@Composable
private fun TrustWarning() {
    Section(title = stringResource(R.string.profile__auth_approval_before_continue)) {
        BodyS(
            text = stringResource(R.string.profile__auth_approval_trust_warning),
            color = Colors.White64,
            letterSpacing = 0.sp,
        )
    }
}

@Composable
private fun ProfileCard(profile: PubkyProfile) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .background(Colors.Gray6, RoundedCornerShape(16.dp))
            .padding(24.dp)
            .testTag("PubkyAuthProfile")
    ) {
        if (profile.imageUrl != null) {
            PubkyImage(uri = profile.imageUrl, size = 48.dp)
        } else {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Colors.Gray5)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_user_square),
                    contentDescription = null,
                    tint = Colors.White32,
                    modifier = Modifier.size(24.dp)
                )
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Caption13Up(
                text = profile.authDisplayPublicKey,
                color = Colors.White64,
                maxLines = 1,
                style = AppTextStyles.CaptionM.copy(letterSpacing = 1.sp),
            )
            BodyMSB(
                text = profile.name,
                letterSpacing = 0.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Figma draws the coin illustration at 329dp inside its 256dp slot, shifted 7dp down. */
private const val COIN_SCALE = 329f / 256f
private val COIN_OFFSET_Y = 7.dp

/** Figma draws the check illustration at 274dp inside its 256dp slot. */
private const val CHECK_SCALE = 274f / 256f

private val PubkyProfile.authDisplayPublicKey: String
    get() = pubkyAuthDisplayPublicKey(publicKey)

/** Unicode categories that are dropped from request data: line breaks, bidi and other invisible controls. */
private val HIDDEN_CHARACTER_TYPES = setOf(
    Character.CONTROL,
    Character.FORMAT,
    Character.LINE_SEPARATOR,
    Character.PARAGRAPH_SEPARATOR,
)

/**
 * Request data is shown literally: control and bidi characters are dropped so it cannot add lines or reorder the
 * sentence, and accent tags inside it must not be read as markup by [withAccentBoldBright].
 */
internal fun String.asLiteralRequestText(): String {
    val visible = buildString {
        this@asLiteralRequestText.codePoints()
            .filter { Character.getType(it).toByte() !in HIDDEN_CHARACTER_TYPES }
            .forEach { appendCodePoint(it) }
    }
    return generateSequence(visible) { current -> current.removeAccentTags().takeIf { it != current } }.last()
}

internal fun pubkyAuthDisplayPublicKey(publicKey: String): String {
    val rawKey = publicKey.removePrefix("pubky")
    return if (rawKey.length > 8) "${rawKey.take(4)}...${rawKey.takeLast(4)}" else rawKey
}

@Preview(showSystemUi = true)
@Composable
private fun WatchOnlyConsentPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = PubkyAuthApprovalUiState(
                    state = ApprovalState.WatchOnlyConsent,
                    serviceName = "paykit",
                    bitkitClaim = PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
                ),
                isCurrentRequest = true,
                onAuthorize = {},
                onApproveWatchOnly = {},
                onBack = {},
                onCancel = {},
                onDismiss = {},
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun ChooseAccountPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = PubkyAuthApprovalUiState(
                    state = ApprovalState.ChooseAccount,
                    serviceName = "paykit",
                    bitkitClaim = PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
                    existingAccounts = persistentListOf(
                        previewAccount(id = "1", accountIndex = 1, name = "paykit server"),
                        previewAccount(id = "2", accountIndex = 2, name = "shop server"),
                    ),
                    selectedAccountId = "1",
                ),
                isCurrentRequest = true,
                onAuthorize = {},
                onApproveWatchOnly = {},
                onBack = {},
                onCancel = {},
                onDismiss = {},
            )
        }
    }
}

private fun previewAccount(id: String, accountIndex: Int, name: String) = WatchOnlyAccountRecord(
    id = id,
    walletIndex = 0,
    accountIndex = accountIndex,
    addressType = WATCH_ONLY_ACCOUNT_NATIVE_SEGWIT_ADDRESS_TYPE,
    xpub = "",
    requestFingerprint = "",
    createdAt = 0,
    name = name,
    isTrackingEnabled = true,
    setupState = WatchOnlyAccountSetupState.Active,
)

@Preview(showSystemUi = true)
@Composable
private fun AuthorizePreview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = PubkyAuthApprovalUiState(
                    state = ApprovalState.Authorize,
                    clientId = "app.paykit.server",
                    serviceName = "paykit",
                    permissions = persistentListOf(
                        PubkyAuthPermission(path = "/pub/paykit/", accessLevel = "rw"),
                    ),
                    relayUrl = "https://httprelay.pubky.app/inbox/",
                    bitkitClaim = PubkyAuthClaim(Item.WATCH_ONLY_ACCOUNT_V1),
                    profile = PubkyProfile(
                        publicKey = "pk8e3qm5f4kgczagxhertyuiop1gxag",
                        name = "Satoshi Nakamoto",
                        bio = "",
                        imageUrl = null,
                        links = emptyList(),
                        status = null,
                    ),
                ),
                isCurrentRequest = true,
                onAuthorize = {},
                onApproveWatchOnly = {},
                onBack = {},
                onCancel = {},
                onDismiss = {},
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun ShopFinishingPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = PubkyAuthApprovalUiState(
                    state = ApprovalState.Authorizing,
                    clientId = "shop.example",
                    serviceName = "paykit",
                    permissions = persistentListOf(
                        PubkyAuthPermission(path = "/pub/pubky-dispatch/v1/apps/1.json", accessLevel = "rw"),
                    ),
                    relayUrl = "https://httprelay.pubky.app/inbox/",
                    shop = PubkyAuthShop(appId = "1", label = "shop"),
                    isFinishing = true,
                ),
                isCurrentRequest = true,
                onAuthorize = {},
                onApproveWatchOnly = {},
                onBack = {},
                onCancel = {},
                onDismiss = {},
            )
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun SuccessPreview() {
    AppThemeSurface {
        BottomSheetPreview {
            Content(
                uiState = PubkyAuthApprovalUiState(
                    state = ApprovalState.Success,
                    clientId = "app.paykit.server",
                    serviceName = "paykit",
                ),
                isCurrentRequest = true,
                onAuthorize = {},
                onApproveWatchOnly = {},
                onBack = {},
                onCancel = {},
                onDismiss = {},
            )
        }
    }
}
