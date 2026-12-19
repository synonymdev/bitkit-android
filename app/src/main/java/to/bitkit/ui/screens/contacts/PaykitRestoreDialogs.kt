package to.bitkit.ui.screens.contacts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.synonym.paykit.BackupDevice
import com.synonym.paykit.HeldList
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ext.runSuspendCatching
import to.bitkit.services.paykit.PaykitWalletRestore
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.LocalIsAppLocked
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyMSB
import to.bitkit.ui.components.Title
import to.bitkit.ui.shared.modifiers.rememberDebouncedClick
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.ui.theme.Colors
import to.bitkit.utils.Logger
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

/**
 * What a restored Paykit wallet asks, one question at a time: who has the device the backup came from, a backup the
 * Dispatch can't verify, registrations made since the backup, the reconciliation report, held payment lists and a
 * conflict between two of this app's records.
 */
@Composable
fun PaykitRestoreDialogs(viewModel: PaykitRestoreViewModel = hiltViewModel()) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    // Each time the dialogs mount, at an app start or once Paykit is on, asks again what Later put off; a rotation
    // doesn't.
    var isCleared by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (isCleared) return@LaunchedEffect
        viewModel.clearDismissals()
        isCleared = true
    }
    when (val question = uiState.question) {
        PaykitRestoreQuestion.Device -> QuestionDialog(
            title = stringResource(R.string.paykit__restore_device_title),
            text = stringResource(R.string.paykit__restore_device_text),
            testTag = "PaykitRestoreDevice",
            buttons = persistentListOf(
                stringResource(R.string.paykit__restore_device_in_possession) to {
                    viewModel.answerDevice(BackupDevice.IN_POSSESSION)
                },
                stringResource(R.string.paykit__restore_device_wiped) to {
                    viewModel.answerDevice(BackupDevice.KNOWN_WIPED)
                },
                stringResource(R.string.paykit__restore_device_unaccounted) to {
                    viewModel.answerDevice(BackupDevice.UNACCOUNTED_FOR)
                },
            ),
        )

        PaykitRestoreQuestion.NamingKey -> QuestionDialog(
            title = stringResource(R.string.paykit__restore_naming_key_title),
            text = stringResource(R.string.paykit__restore_naming_key_text),
            testTag = "PaykitRestoreNamingKey",
            buttons = persistentListOf(
                stringResource(R.string.paykit__restore_naming_key_confirm) to {
                    viewModel.answerDevice(BackupDevice.UNACCOUNTED_FOR)
                },
                stringResource(R.string.common__later) to viewModel::dismissNamingKey,
            ),
        )

        is PaykitRestoreQuestion.Registrations -> QuestionDialog(
            title = stringResource(R.string.paykit__restore_registrations_title),
            text = stringResource(R.string.paykit__restore_registrations_text),
            testTag = "PaykitRestoreRegistrations",
            buttons = persistentListOf(
                stringResource(R.string.common__yes) to { viewModel.confirmRegistrations(question.shown) },
                stringResource(R.string.common__no) to { viewModel.refuseRegistrations(question.shown) },
            ),
        )

        is PaykitRestoreQuestion.Reconciled -> QuestionDialog(
            title = stringResource(R.string.paykit__reconcile_title),
            text = listOfNotNull(
                stringResource(R.string.paykit__reconcile_text),
                stringResource(R.string.paykit__reconcile_doubtful).takeIf { question.hasDoubtful },
                stringResource(R.string.paykit__reconcile_payer_skipped).takeIf { question.isPayerSkipped },
            ).joinToString("\n\n"),
            testTag = "PaykitRestoreReconciled",
            buttons = persistentListOf(stringResource(R.string.common__ok) to viewModel::endReconciliation),
        )

        is PaykitRestoreQuestion.Held -> QuestionDialog(
            title = stringResource(R.string.paykit__held_list_title),
            text = stringResource(R.string.paykit__held_list_text),
            testTag = "PaykitHeldList",
            buttons = persistentListOf(
                stringResource(R.string.paykit__held_list_confirm) to { viewModel.confirmHeldList(question.list) },
                stringResource(R.string.common__later) to { viewModel.dismissHeldList(question.list) },
            ),
        )

        PaykitRestoreQuestion.OwnRecordConflict -> QuestionDialog(
            title = stringResource(R.string.paykit__own_record_conflict_title),
            text = stringResource(R.string.paykit__own_record_conflict_text),
            testTag = "PaykitOwnRecordConflict",
            buttons = persistentListOf(stringResource(R.string.common__ok) to viewModel::dismissOwnRecordConflict),
        )

        null -> Unit
    }
}

@Composable
private fun QuestionDialog(
    title: String,
    text: String,
    testTag: String,
    buttons: ImmutableList<Pair<String, () -> Unit>>,
) {
    if (LocalIsAppLocked.current) return
    AlertDialog(
        onDismissRequest = {},
        confirmButton = {
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                buttons.forEachIndexed { index, (label, onClick) ->
                    TextButton(
                        onClick = rememberDebouncedClick(onClick = onClick),
                        modifier = Modifier.testTag("${testTag}Button$index")
                    ) {
                        BodyMSB(text = label, color = if (index == 0) Colors.Brand else Colors.White64)
                    }
                }
            }
        },
        title = { Title(text = title) },
        text = { BodyM(text = text, color = Colors.White64) },
        shape = MaterialTheme.shapes.medium,
        properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = false),
        containerColor = Colors.Gray5,
        modifier = Modifier
            .semantics { testTagsAsResourceId = true }
            .testTag(testTag)
    )
}

@HiltViewModel
class PaykitRestoreViewModel @Inject constructor(
    private val walletService: PaykitWalletService,
    private val restore: PaykitWalletRestore,
) : ViewModel() {
    companion object {
        private const val TAG = "PaykitRestoreViewModel"
    }

    private val isNamingKeyDismissed = MutableStateFlow(false)

    // One action at a time: a tap while one runs, a second Yes or a No beside it, does nothing.
    private val isActing = AtomicBoolean(false)

    // Held lists the user put off, by message ID: asked again on the next visit.
    private val dismissedLists = MutableStateFlow(emptySet<String>())

    private val restoreQuestion = combine(
        walletService.restoreDeviceNeeded,
        walletService.isBackupNamingKeyRefused,
        isNamingKeyDismissed,
        restore.registrations,
        restore.reconciliation,
    ) { isDeviceNeeded, isNamingKeyRefused, isNamingKeyDismissed, registrations, reconciliation ->
        when {
            isDeviceNeeded -> PaykitRestoreQuestion.Device
            isNamingKeyRefused && !isNamingKeyDismissed -> PaykitRestoreQuestion.NamingKey
            registrations.isNotEmpty() -> PaykitRestoreQuestion.Registrations(registrations.toImmutableList())
            reconciliation != null -> PaykitRestoreQuestion.Reconciled(
                hasDoubtful = reconciliation.doubtful.isNotEmpty(),
                isPayerSkipped = reconciliation.payerSkipped,
            )

            else -> null
        }
    }

    val uiState: StateFlow<PaykitRestoreUiState> = combine(
        restoreQuestion,
        restore.heldLists,
        dismissedLists,
        walletService.hasOwnRecordConflict,
    ) { question, heldLists, dismissed, hasConflict ->
        PaykitRestoreUiState(
            question ?: heldLists.firstOrNull { it.msgId !in dismissed }?.let { PaykitRestoreQuestion.Held(it) }
                ?: PaykitRestoreQuestion.OwnRecordConflict.takeIf { hasConflict }
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PaykitRestoreUiState())

    fun answerDevice(device: BackupDevice) {
        isNamingKeyDismissed.update { false }
        walletService.answerRestoreDevice(device)
    }

    fun dismissNamingKey() = isNamingKeyDismissed.update { true }

    fun clearDismissals() {
        isNamingKeyDismissed.update { false }
        dismissedLists.update { emptySet() }
    }

    fun confirmRegistrations(shown: List<ULong>) = act("confirm registrations") { restore.confirmRegistrations(shown) }

    fun refuseRegistrations(shown: List<ULong>) = act("refuse registrations") { restore.refuseRegistrations(shown) }

    fun endReconciliation() = act("end reconciliation") { restore.endReconciliation() }

    fun confirmHeldList(list: HeldList) = act("confirm held list") { restore.confirmHeldList(list) }

    fun dismissHeldList(list: HeldList) = dismissedLists.update { it + list.msgId }

    fun dismissOwnRecordConflict() = walletService.dismissOwnRecordConflict()

    private fun act(name: String, action: suspend () -> Unit) {
        if (!isActing.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                runSuspendCatching { action() }.onFailure {
                    Logger.error("Failed to $name", it, context = TAG)
                    ToastEventBus.send(it)
                }
            } finally {
                isActing.set(false)
            }
        }
    }
}

@Stable
data class PaykitRestoreUiState(val question: PaykitRestoreQuestion? = null)

/** The one question shown at a time, in the order the restore needs the answers. */
sealed interface PaykitRestoreQuestion {
    data object Device : PaykitRestoreQuestion
    data object NamingKey : PaykitRestoreQuestion
    data class Registrations(val shown: ImmutableList<ULong> = persistentListOf()) : PaykitRestoreQuestion
    data class Reconciled(val hasDoubtful: Boolean, val isPayerSkipped: Boolean) : PaykitRestoreQuestion
    data class Held(val list: HeldList) : PaykitRestoreQuestion
    data object OwnRecordConflict : PaykitRestoreQuestion
}
