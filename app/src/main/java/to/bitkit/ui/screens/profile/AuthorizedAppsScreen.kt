package to.bitkit.ui.screens.profile

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.ext.DatePattern
import to.bitkit.ext.formatted
import to.bitkit.models.PaykitAuthorizedApp
import to.bitkit.models.PaykitAuthorizedApp.Kind
import to.bitkit.models.PaykitAuthorizedApp.Status
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.AuthCheckView
import to.bitkit.ui.components.BiometricsView
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.BodySSB
import to.bitkit.ui.components.BottomSheet
import to.bitkit.ui.components.BottomSheetPreview
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.Text13Up
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.components.settings.SettingsButtonRow
import to.bitkit.ui.components.settings.SettingsButtonValue
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.DrawerNavIcon
import to.bitkit.ui.scaffold.ScreenColumn
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.settingsViewModel
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.rememberBiometricAuthSupported
import java.time.Instant

/** What the list calls this device's own app. */
private const val OWN_APP_NAME = "Bitkit"

/** Characters shown from each end of a short App ID. */
private const val APP_ID_EDGE_LENGTH = 4

@Composable
fun AuthorizedAppsScreen(
    viewModel: AuthorizedAppsViewModel,
    onBack: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LifecycleResumeEffect(Unit) {
        viewModel.onResume()
        onPauseOrDispose {}
    }

    Box {
        Content(
            uiState = uiState,
            onBack = onBack,
            onRetry = { viewModel.load() },
            onOpenRing = { viewModel.onClickOpenRing() },
            onManageHere = { viewModel.onClickManageHere() },
            onClickApp = { viewModel.showDetails(it) },
        )
        LocalAuth(
            isShown = uiState.isAuthShown,
            onSuccess = { viewModel.onAuthSuccess() },
            onCancel = { viewModel.onAuthCancel() },
        )
    }

    uiState.selectedApp?.let { app ->
        DetailsSheet(
            app = app,
            isDisconnecting = app.appId in uiState.disconnectingAppIds,
            canDisconnect = uiState.canDisconnect(app),
            onDisconnect = { viewModel.askToDisconnect() },
            onDismiss = { viewModel.hideDetails() },
        )
        if (uiState.isConfirmingDisconnect) {
            DisconnectDialog(
                app = app,
                onConfirm = { viewModel.disconnect() },
                onDismiss = { viewModel.cancelDisconnect() },
            )
        }
    }
}

/** The app's own check, where one is turned on, as before an app is approved. */
@Composable
private fun LocalAuth(isShown: Boolean, onSuccess: () -> Unit, onCancel: () -> Unit) {
    val app = appViewModel ?: return
    val settings = settingsViewModel ?: return
    val isPinEnabled by settings.isPinEnabled.collectAsStateWithLifecycle()
    val isBiometricEnabled by settings.isBiometricEnabled.collectAsStateWithLifecycle()
    val canUseBiometrics by app.canUseBiometrics.collectAsStateWithLifecycle()
    val isBiometrySupported = rememberBiometricAuthSupported()
    if (!isShown) return

    BackHandler(onBack = onCancel)
    when (
        resolvePubkyApprovalLocalAuthMode(
            isPinEnabled = isPinEnabled,
            isBiometricEnabled = isBiometricEnabled,
            isBiometrySupported = isBiometrySupported,
            canUseBiometrics = canUseBiometrics,
        )
    ) {
        PubkyApprovalLocalAuthMode.AuthCheck -> AuthCheckView(
            appViewModel = app,
            settingsViewModel = settings,
            onSuccess = onSuccess,
            onBack = onCancel,
        )

        PubkyApprovalLocalAuthMode.Biometrics -> BiometricsView(onSuccess = onSuccess, onFailure = onCancel)

        PubkyApprovalLocalAuthMode.None -> LaunchedEffect(Unit) { onSuccess() }
    }
}

@Composable
private fun Content(
    uiState: AuthorizedAppsUiState,
    onBack: () -> Unit = {},
    onRetry: () -> Unit = {},
    onOpenRing: () -> Unit = {},
    onManageHere: () -> Unit = {},
    onClickApp: (PaykitAuthorizedApp) -> Unit = {},
) {
    ScreenColumn(modifier = Modifier.testTag("AuthorizedAppsScreen")) {
        AppTopBar(
            titleText = stringResource(R.string.authorized_apps__title),
            onBackClick = onBack,
            actions = { DrawerNavIcon() },
        )
        when (uiState.loadState) {
            AuthorizedAppsLoadState.LOADING -> CenteredBox {
                GradientCircularProgressIndicator(modifier = Modifier.size(24.dp).testTag("AuthorizedAppsLoading"))
            }

            AuthorizedAppsLoadState.FAILED -> CenteredBox { LoadFailed(onRetry) }

            AuthorizedAppsLoadState.OTHER_SIGNER -> CenteredBox { OtherSigner(uiState, onOpenRing, onManageHere) }

            AuthorizedAppsLoadState.UPDATE_REQUIRED -> CenteredBox {
                Message(stringResource(R.string.profile__update_required), testTag = "AuthorizedAppsUpdateRequired")
            }

            AuthorizedAppsLoadState.LOADED if uiState.apps.isEmpty() -> CenteredBox {
                Message(stringResource(R.string.authorized_apps__empty), testTag = "AuthorizedAppsEmpty")
            }

            AuthorizedAppsLoadState.LOADED -> LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
            ) {
                items(uiState.apps, key = PaykitAuthorizedApp::appId) { app ->
                    AppRow(app = app, onClick = { onClickApp(app) })
                }
                item { VerticalSpacer(32.dp) }
            }
        }
    }
}

@Composable
private fun AppRow(app: PaykitAuthorizedApp, onClick: () -> Unit) {
    val status = when (app.status) {
        Status.THIS_DEVICE -> stringResource(R.string.authorized_apps__this_device)
        Status.CONNECTED -> null
        Status.EXPIRED -> stringResource(R.string.authorized_apps__expired)
        Status.DISCONNECTED -> stringResource(R.string.authorized_apps__disconnected)
    }
    SettingsButtonRow(
        title = app.displayName(),
        subtitle = app.name()?.let { stringResource(R.string.authorized_apps__app_id_short, shortAppId(app.appId)) },
        value = status?.let { SettingsButtonValue.StringValue(it) } ?: SettingsButtonValue.None,
        onClick = onClick,
        modifier = Modifier.testTag("AuthorizedApp_${app.appId}")
    )
}

@Composable
private fun CenteredBox(content: @Composable () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp)
    ) {
        content()
    }
}

@Composable
private fun Message(text: String, testTag: String) {
    BodyM(
        text = text,
        color = Colors.White64,
        textAlign = TextAlign.Center,
        modifier = Modifier.testTag(testTag)
    )
}

@Composable
private fun OtherSigner(uiState: AuthorizedAppsUiState, onOpenRing: () -> Unit, onManageHere: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Message(stringResource(R.string.authorized_apps__other_signer), testTag = "AuthorizedAppsOtherSigner")
        if (uiState.canOpenRing) {
            VerticalSpacer(16.dp)
            SecondaryButton(
                text = stringResource(R.string.other__contact_restart__open_ring),
                onClick = onOpenRing,
                modifier = Modifier.testTag("AuthorizedAppsOpenRing")
            )
        }
        if (uiState.canManageHere) {
            VerticalSpacer(16.dp)
            SecondaryButton(
                text = stringResource(R.string.authorized_apps__manage_here),
                onClick = onManageHere,
                isLoading = uiState.isManaging,
                modifier = Modifier.testTag("AuthorizedAppsManageHere")
            )
        }
    }
}

@Composable
private fun LoadFailed(onRetry: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.testTag("AuthorizedAppsFailed")
    ) {
        BodyMSB(text = stringResource(R.string.authorized_apps__load_error_title), textAlign = TextAlign.Center)
        VerticalSpacer(8.dp)
        BodyM(text = stringResource(R.string.authorized_apps__try_again), color = Colors.White64)
        VerticalSpacer(16.dp)
        SecondaryButton(
            text = stringResource(R.string.common__retry),
            onClick = onRetry,
            modifier = Modifier.testTag("AuthorizedAppsRetry")
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailsSheet(
    app: PaykitAuthorizedApp,
    isDisconnecting: Boolean,
    canDisconnect: Boolean,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    BottomSheet(onDismissRequest = onDismiss, containerColor = Colors.Black) {
        DetailsContent(
            app = app,
            isDisconnecting = isDisconnecting,
            canDisconnect = canDisconnect,
            onDisconnect = onDisconnect,
        )
    }
}

@Composable
private fun DetailsContent(
    app: PaykitAuthorizedApp,
    modifier: Modifier = Modifier,
    isDisconnecting: Boolean = false,
    canDisconnect: Boolean = true,
    onDisconnect: () -> Unit = {},
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(24.dp),
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
            .testTag("AuthorizedAppDetails")
    ) {
        SheetTopBar(titleText = stringResource(R.string.authorized_apps__details_title))
        app.shownClientId()?.let {
            Detail(label = stringResource(R.string.authorized_apps__calls_itself)) { BodySSB(text = it) }
        }
        Detail(label = stringResource(R.string.authorized_apps__app_id)) {
            BodySSB(text = app.appId, modifier = Modifier.testTag("AuthorizedAppId"))
        }
        Detail(label = stringResource(R.string.authorized_apps__permissions)) { Permissions(app.kind) }
        app.expiresAtMs?.let {
            Detail(label = stringResource(R.string.authorized_apps__expires)) {
                BodySSB(text = Instant.ofEpochMilli(it).formatted(DatePattern.DATE_FORMAT))
            }
        }
        when (app.status) {
            Status.THIS_DEVICE -> Unit

            Status.CONNECTED, Status.EXPIRED -> SecondaryButton(
                text = stringResource(R.string.authorized_apps__disconnect),
                onClick = onDisconnect,
                isLoading = isDisconnecting,
                enabled = canDisconnect,
                modifier = Modifier.testTag("AuthorizedAppDisconnect")
            )

            Status.DISCONNECTED -> BodyM(
                text = stringResource(R.string.authorized_apps__disconnect_pending),
                color = Colors.White64,
                modifier = Modifier.testTag("AuthorizedAppPending")
            )
        }
        VerticalSpacer(16.dp)
    }
}

@Composable
private fun Detail(label: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text13Up(text = label, color = Colors.White64)
        content()
    }
}

@Composable
private fun Permissions(kind: Kind) = when (kind) {
    Kind.SERVICE -> {
        ShopPermissionRows()
        BodyM(text = stringResource(R.string.authorized_apps__cannot_spend), color = Colors.White64)
    }

    Kind.WALLET -> BodySSB(text = stringResource(R.string.authorized_apps__wallet_permissions))

    Kind.UNKNOWN -> BodySSB(
        text = stringResource(R.string.authorized_apps__permissions_unavailable),
        color = Colors.White64,
    )
}

@Composable
private fun DisconnectDialog(
    app: PaykitAuthorizedApp,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AppAlertDialog(
        title = stringResource(R.string.authorized_apps__disconnect_title),
        text = when (app.kind) {
            Kind.SERVICE -> stringResource(R.string.authorized_apps__disconnect_service, app.displayName())
            Kind.WALLET, Kind.UNKNOWN -> stringResource(R.string.authorized_apps__disconnect_wallet)
        },
        confirmText = stringResource(R.string.authorized_apps__disconnect),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

// An app chose its name itself, so it is shown like the text of any request.
private fun PaykitAuthorizedApp.shownClientId() = clientId?.asLiteralRequestText()?.takeIf { it.isNotBlank() }

private fun PaykitAuthorizedApp.name() = if (status == Status.THIS_DEVICE) OWN_APP_NAME else shownClientId()

private fun shortAppId(appId: String) =
    "${appId.take(APP_ID_EDGE_LENGTH)}…${appId.takeLast(APP_ID_EDGE_LENGTH)}"

@Composable
private fun PaykitAuthorizedApp.displayName() = name() ?: unnamedAppTitle(appId)

@Composable
internal fun unnamedAppTitle(appId: String) = stringResource(R.string.authorized_apps__unnamed, shortAppId(appId))

private val previewShop = PaykitAuthorizedApp(
    appId = "3f2a0c5e7b9d1f3a5c7e9b0d2f4a9c1d",
    clientId = "shop.example",
    kind = Kind.SERVICE,
    expiresAtMs = 1_813_622_400_000,
    status = Status.CONNECTED,
)

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        Content(
            uiState = AuthorizedAppsUiState(
                apps = persistentListOf(
                    previewShop.copy(appId = "a1b2", clientId = "bitkit.to", status = Status.THIS_DEVICE),
                    previewShop,
                    previewShop.copy(appId = "4e5f6071", clientId = null, status = Status.EXPIRED),
                    previewShop.copy(appId = "5a6b7c8d", clientId = "old.example", status = Status.DISCONNECTED),
                ),
                loadState = AuthorizedAppsLoadState.LOADED,
            ),
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewFailed() {
    AppThemeSurface {
        Content(uiState = AuthorizedAppsUiState(loadState = AuthorizedAppsLoadState.FAILED))
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewInRing() {
    AppThemeSurface {
        Content(
            uiState = AuthorizedAppsUiState(
                loadState = AuthorizedAppsLoadState.OTHER_SIGNER,
                canOpenRing = true,
                canManageHere = true,
            ),
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewManaging() {
    AppThemeSurface {
        Content(
            uiState = AuthorizedAppsUiState(
                loadState = AuthorizedAppsLoadState.OTHER_SIGNER,
                canManageHere = true,
                isManaging = true,
            ),
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewDetails() {
    AppThemeSurface {
        BottomSheetPreview {
            DetailsContent(app = previewShop)
        }
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewDetailsPending() {
    AppThemeSurface {
        BottomSheetPreview {
            DetailsContent(app = previewShop.copy(status = Status.DISCONNECTED))
        }
    }
}
