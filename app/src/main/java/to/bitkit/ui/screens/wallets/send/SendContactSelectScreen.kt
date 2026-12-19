package to.bitkit.ui.screens.wallets.send

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import to.bitkit.R
import to.bitkit.models.PubkyProfile
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.GradientCircularProgressIndicator
import to.bitkit.ui.components.PubkyContactRow
import to.bitkit.ui.scaffold.AppAlertDialog
import to.bitkit.ui.scaffold.SheetTopBar
import to.bitkit.ui.shared.util.gradientBackground
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors

@Composable
fun SendContactSelectScreen(
    viewModel: SendContactSelectViewModel,
    onBack: () -> Unit,
    onContactClick: (String) -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    SendContactSelectContent(
        uiState = uiState,
        onBack = onBack,
        onContactClick = onContactClick,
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
internal fun SendContactSelectContent(
    uiState: SendContactSelectUiState,
    onBack: () -> Unit = {},
    onContactClick: (String) -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .gradientBackground()
            .navigationBarsPadding()
            .testTag("SendContactSelectScreen")
    ) {
        SheetTopBar(
            titleText = stringResource(R.string.wallet__recipient_contact),
            onBack = onBack,
        )

        when {
            uiState.isUnavailable -> BodyM(
                text = stringResource(R.string.contacts__ring_pay_unavailable),
                color = Colors.White64,
                modifier = Modifier
                    .padding(16.dp)
                    .testTag("SendContactUnavailable"),
            )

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
                        text = stringResource(R.string.wallet__send_contact_empty),
                        color = Colors.White64,
                    )
                }
            }

            else -> SendContactList(
                contacts = uiState.contacts,
                onContactClick = onContactClick,
            )
        }
    }
}

@Composable
private fun SendContactList(
    contacts: ImmutableList<PubkyProfile>,
    onContactClick: (String) -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        items(contacts, key = { it.publicKey }) { contact ->
            PubkyContactRow(
                profile = contact,
                onClick = { onContactClick(contact.publicKey) },
                modifier = Modifier.testTag("SendContact_${contact.publicKey}")
            )
            HorizontalDivider(color = Colors.White10)
        }
    }
}

@Preview
@Composable
private fun Preview() {
    AppThemeSurface {
        SendContactSelectContent(
            uiState = SendContactSelectUiState(
                contacts = persistentListOf(PubkyProfile.placeholder("pubky1")),
                isIdentityChecked = true,
            ),
        )
    }
}
