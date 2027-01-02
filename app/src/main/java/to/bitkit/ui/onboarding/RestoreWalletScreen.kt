package to.bitkit.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.ui.appViewModel
import to.bitkit.ui.components.BodyM
import to.bitkit.ui.components.BodyS
import to.bitkit.ui.components.ButtonSize
import to.bitkit.ui.components.Display
import to.bitkit.ui.components.PrimaryButton
import to.bitkit.ui.components.SecondaryButton
import to.bitkit.ui.components.TextInput
import to.bitkit.ui.components.VerticalSpacer
import to.bitkit.ui.scaffold.AppTopBar
import to.bitkit.ui.scaffold.ScanNavIcon
import to.bitkit.ui.screens.scanner.QrScanningScreen
import to.bitkit.ui.shared.effects.BlockScreenshots
import to.bitkit.ui.theme.AppTextFieldDefaults
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.utils.withAccent
import to.bitkit.viewmodels.RestoreWalletEffect
import to.bitkit.viewmodels.RestoreWalletUiState
import to.bitkit.viewmodels.RestoreWalletViewModel

/** Input containing whitespace is a pasted phrase, which the view model spreads across the word fields. */
private val WHITESPACE = Regex("\\s")

@Composable
fun RestoreWalletScreen(
    isOpeningWallet: Boolean,
    onBackClick: () -> Unit,
    onRestoreClick: (mnemonic: String, passphrase: String?) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: RestoreWalletViewModel = hiltViewModel(),
) {
    BlockScreenshots()

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    val app = appViewModel
    var isScanningSeedQr by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = isScanningSeedQr) {
        isScanningSeedQr = false
    }

    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                RestoreWalletEffect.InvalidSeedQr -> app?.toast(
                    type = Toast.ToastType.ERROR,
                    title = resources.getString(R.string.other__qr_error_header),
                    description = resources.getString(R.string.onboarding__restore_seedqr_error),
                )

                RestoreWalletEffect.SeedQrDecoded -> isScanningSeedQr = false
            }
        }
    }

    if (isScanningSeedQr) {
        QrScanningScreen(
            onScanSuccess = viewModel::onSeedQrScan,
            onBack = { isScanningSeedQr = false },
            isFullScreen = true,
            acceptsBinaryPayload = true,
            showsGradientBackground = false,
        )
    } else {
        Content(
            uiState = uiState,
            isOpeningWallet = isOpeningWallet,
            checksumErrorVisible = uiState.checksumErrorVisible,
            areButtonsEnabled = uiState.areButtonsEnabled,
            onChangeWord = viewModel::onChangeWord,
            onChangeWordFocus = viewModel::onChangeWordFocus,
            onChangePassphrase = viewModel::onChangePassphrase,
            onBackspaceInEmpty = viewModel::onBackspaceInEmpty,
            onSelectSuggestion = viewModel::onSelectSuggestion,
            onKeyboardDismiss = viewModel::onKeyboardDismiss,
            onScrollComplete = viewModel::onScrollComplete,
            onAdvancedClick = viewModel::onAdvancedClick,
            onScanClick = { isScanningSeedQr = true },
            onBack = onBackClick,
            onRestore = onRestoreClick,
            modifier = modifier,
        )
    }
}

@Composable
private fun Content(
    uiState: RestoreWalletUiState,
    checksumErrorVisible: Boolean,
    areButtonsEnabled: Boolean,
    modifier: Modifier = Modifier,
    isOpeningWallet: Boolean = false,
    onChangeWord: (Int, String) -> Unit = { _, _ -> },
    onChangeWordFocus: (Int, Boolean) -> Unit = { _, _ -> },
    onChangePassphrase: (String) -> Unit = {},
    onBackspaceInEmpty: (Int) -> Unit = {},
    onSelectSuggestion: (String) -> Unit = {},
    onKeyboardDismiss: () -> Unit = {},
    onScrollComplete: () -> Unit = {},
    onAdvancedClick: () -> Unit = {},
    onScanClick: () -> Unit = {},
    onRestore: (mnemonic: String, passphrase: String?) -> Unit = { _, _ -> },
    onBack: () -> Unit = {},
) {
    val scrollState = rememberScrollState()
    val inputFieldPositions = remember { mutableMapOf<Int, Int>() }
    val focusRequesters = remember(uiState.wordCount) { List(uiState.wordCount) { FocusRequester() } }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    val currentOnKeyboardDismiss by rememberUpdatedState(onKeyboardDismiss)
    val currentOnScrollComplete by rememberUpdatedState(onScrollComplete)

    LaunchedEffect(uiState.shouldDismissKeyboard) {
        if (uiState.shouldDismissKeyboard) {
            focusManager.clearFocus()
            keyboardController?.hide()
            currentOnKeyboardDismiss()
        }
    }

    LaunchedEffect(uiState.scrollToFieldIndex) {
        uiState.scrollToFieldIndex?.let { index ->
            inputFieldPositions[index]?.let { position ->
                scrollState.animateScrollTo(position)
            }
            currentOnScrollComplete()
        }
    }

    LaunchedEffect(uiState.focusedIndex, uiState.wordCount) {
        uiState.focusedIndex?.let { index ->
            focusRequesters[index].requestFocus()
        }
    }

    Scaffold(
        topBar = {
            AppTopBar(
                titleText = null,
                onBackClick = onBack,
                actions = { ScanNavIcon(onScanClick) },
            )
        },
        modifier = modifier,
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp)
                    .verticalScroll(scrollState)
            ) {
                Display(stringResource(R.string.onboarding__restore_header).withAccent(accentColor = Colors.Blue))
                VerticalSpacer(8.dp)
                BodyM(
                    text = stringResource(R.string.onboarding__restore_phrase),
                    color = Colors.White80,
                )
                VerticalSpacer(32.dp)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    // First column (1-6 or 1-12)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        for (index in 0 until uiState.wordsPerColumn) {
                            MnemonicInputField(
                                label = "${index + 1}.",
                                value = uiState.words[index],
                                isFocused = uiState.focusedIndex == index,
                                isError = index in uiState.invalidWordIndices && uiState.focusedIndex != index,
                                onValueChange = { onChangeWord(index, it) },
                                onFocusChange = { focused -> onChangeWordFocus(index, focused) },
                                onPositionChange = { position -> inputFieldPositions[index] = position },
                                onBackspaceInEmpty = { onBackspaceInEmpty(index) },
                                focusRequester = focusRequesters[index],
                                index = index,
                            )
                        }
                    }
                    // Second column (7-12 or 13-24)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        for (index in uiState.wordsPerColumn until (uiState.wordsPerColumn * 2)) {
                            MnemonicInputField(
                                label = "${index + 1}.",
                                value = uiState.words[index],
                                isFocused = uiState.focusedIndex == index,
                                isError = index in uiState.invalidWordIndices && uiState.focusedIndex != index,
                                onValueChange = { onChangeWord(index, it) },
                                onFocusChange = { focused -> onChangeWordFocus(index, focused) },
                                onPositionChange = { position -> inputFieldPositions[index] = position },
                                onBackspaceInEmpty = { onBackspaceInEmpty(index) },
                                focusRequester = focusRequesters[index],
                                index = index,
                            )
                        }
                    }
                }

                // Passphrase
                if (uiState.showingPassphrase) {
                    TextInput(
                        value = uiState.bip39Passphrase,
                        onValueChange = onChangePassphrase,
                        placeholder = stringResource(R.string.onboarding__restore_passphrase_placeholder),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Next,
                            capitalization = KeyboardCapitalization.None,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp)
                            .testTag("PassphraseInput")
                    )
                    VerticalSpacer(16.dp)
                    BodyS(
                        text = stringResource(R.string.onboarding__restore_passphrase_meaning),
                        color = Colors.White64,
                        modifier = Modifier.padding(bottom = 16.dp)
                    )
                }

                Spacer(
                    modifier = Modifier
                        .height(16.dp)
                        .weight(1f)
                )

                AnimatedVisibility(visible = uiState.invalidWordIndices.any { it != uiState.focusedIndex }) {
                    BodyS(
                        text = stringResource(
                            R.string.onboarding__restore_red_explain
                        ).withAccent(accentColor = Colors.Red),
                        color = Colors.White64,
                        modifier = Modifier.padding(top = 21.dp)
                    )
                }

                AnimatedVisibility(visible = checksumErrorVisible) {
                    BodyS(
                        text = stringResource(R.string.onboarding__restore_inv_checksum),
                        color = Colors.Red,
                        modifier = Modifier.padding(top = 21.dp)
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .padding(vertical = 16.dp)
                        .fillMaxWidth(),
                ) {
                    AnimatedVisibility(visible = !uiState.showingPassphrase, modifier = Modifier.weight(1f)) {
                        SecondaryButton(
                            text = stringResource(R.string.onboarding__advanced),
                            onClick = { onAdvancedClick() },
                            enabled = areButtonsEnabled && !isOpeningWallet,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("AdvancedButton")
                        )
                    }
                    PrimaryButton(
                        text = stringResource(R.string.onboarding__restore),
                        onClick = {
                            onRestore(uiState.bip39Mnemonic, uiState.bip39Passphrase.takeIf { it.isNotEmpty() })
                        },
                        enabled = areButtonsEnabled,
                        isLoading = isOpeningWallet,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("RestoreButton")
                    )
                }
            }

            SuggestionsRow(
                suggestions = uiState.suggestions,
                onSelect = { onSelectSuggestion(it) }
            )
        }
    }
}

@Composable
private fun BoxScope.SuggestionsRow(
    suggestions: ImmutableList<String>,
    onSelect: (String) -> Unit,
) {
    AnimatedVisibility(
        visible = suggestions.isNotEmpty(),
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .imePadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Colors.Black)
                .padding(horizontal = 32.dp, vertical = 8.dp)
        ) {
            BodyS(
                text = stringResource(R.string.onboarding__restore_suggestions),
                color = Colors.White64,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp)
            ) {
                suggestions.forEach { suggestion ->
                    PrimaryButton(
                        text = suggestion,
                        onClick = { onSelect(suggestion) },
                        size = ButtonSize.Small,
                        fullWidth = false
                    )
                }
            }
        }
    }
}

@Composable
fun MnemonicInputField(
    label: String,
    isError: Boolean = false,
    value: String,
    isFocused: Boolean,
    onValueChange: (String) -> Unit,
    onFocusChange: (Boolean) -> Unit,
    onPositionChange: (Int) -> Unit,
    onBackspaceInEmpty: () -> Unit,
    focusRequester: FocusRequester,
    index: Int,
) {
    var textFieldValue by remember { mutableStateOf(TextFieldValue()) }

    // Sync text from parent with the cursor at the end, so Backspace edits a pasted or suggested word
    LaunchedEffect(value) {
        if (textFieldValue.text != value) {
            textFieldValue = TextFieldValue(value, TextRange(value.length))
        }
    }

    OutlinedTextField(
        value = textFieldValue,
        onValueChange = { newValue ->
            when {
                !newValue.text.contains(WHITESPACE) -> {
                    textFieldValue = newValue
                    onValueChange(newValue.text)
                }

                isPastedInput(previous = textFieldValue, new = newValue) ->
                    onValueChange(insertedText(previous = textFieldValue, new = newValue))
            }
        },
        textStyle = AppTextStyles.BodySSB.copy(
            fontWeight = if (isFocused) FontWeight.SemiBold else FontWeight.Normal,
        ),
        prefix = {
            Text(
                text = label,
                color = if (isError) Colors.Red else Colors.White64,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(end = 4.dp)
            )
        },
        isError = isError,
        shape = RoundedCornerShape(8.dp),
        colors = AppTextFieldDefaults.semiTransparent,
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false,
            imeAction = ImeAction.Next,
            capitalization = KeyboardCapitalization.None,
        ),
        modifier = Modifier
            .focusRequester(focusRequester)
            .onPreviewKeyEvent { keyEvent ->
                if (keyEvent.key == Key.Backspace &&
                    keyEvent.type == KeyEventType.KeyDown &&
                    textFieldValue.text.isEmpty()
                ) {
                    onBackspaceInEmpty()
                    true
                } else {
                    false
                }
            }
            .testTag("Word-$index")
            .onFocusChanged { focusState -> onFocusChange(focusState.isFocused) }
            .onGloballyPositioned { coordinates ->
                val position = coordinates.positionInParent().y.toInt() * 2 // double the scroll to ensure enough space
                onPositionChange(position)
            }
    )
}

/**
 * Whitespace reaches a word field from a paste or from a typed space. Typing commits one character at a time,
 * so only a longer insertion is forwarded as a paste and spread across the fields; a typed space is dropped.
 */
internal fun isPastedInput(previous: TextFieldValue, new: TextFieldValue): Boolean {
    val keptLength = previous.text.length - previous.selection.length
    return new.text.length - keptLength > 1
}

/**
 * The text a paste actually inserted, without the field content it was dropped next to. A paste into a field that
 * already holds a word arrives glued to it (`about` + `about ...` reads as `aboutabout ...`), and that merged first
 * word would then be spread into the fields as if it were pasted.
 */
internal fun insertedText(previous: TextFieldValue, new: TextFieldValue): String {
    val prefixLength = previous.selection.min
    val suffixLength = previous.text.length - previous.selection.max
    val end = (new.text.length - suffixLength).coerceAtLeast(prefixLength)
    return new.text.substring(prefixLength.coerceAtMost(new.text.length), end.coerceAtMost(new.text.length))
}

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        Content(
            uiState = RestoreWalletUiState(),
            checksumErrorVisible = false,
            areButtonsEnabled = false,
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewAdvanced() {
    AppThemeSurface {
        Content(
            uiState = RestoreWalletUiState(
                showingPassphrase = true,
            ),
            checksumErrorVisible = false,
            areButtonsEnabled = false,
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewValid() {
    AppThemeSurface {
        Content(
            uiState = RestoreWalletUiState(
                words = List(12) { if (it % 2 == 0) "abandon" else "ability" }.toImmutableList(),
                is24Words = false,
            ),
            checksumErrorVisible = false,
            areButtonsEnabled = true,
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun PreviewInvalid() {
    AppThemeSurface {
        Content(
            uiState = RestoreWalletUiState(
                words = List(12) { if (it % 2 == 0) "rock" else "roll" }.toImmutableList(),
                is24Words = false,
            ),
            checksumErrorVisible = true,
            areButtonsEnabled = false,
        )
    }
}

@Preview(showSystemUi = true)
@Composable
private fun Preview24Words() {
    AppThemeSurface {
        Content(
            uiState = RestoreWalletUiState(
                is24Words = true,
                words = List(24) { "word${it + 1}" }.toImmutableList()
            ),
            checksumErrorVisible = false,
            areButtonsEnabled = false,
        )
    }
}
