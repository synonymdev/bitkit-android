package to.bitkit.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableMap
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import to.bitkit.R
import to.bitkit.models.takeCodePoints
import to.bitkit.ui.theme.AppTextFieldDefaults
import to.bitkit.ui.theme.AppTextStyles
import to.bitkit.ui.theme.AppThemeSurface
import to.bitkit.ui.theme.Colors
import to.bitkit.ui.theme.TopBarGradient

private const val BIO_MAX_LENGTH = 160

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfileEditForm(
    name: String,
    onNameChange: (String) -> Unit,
    publicKey: String,
    bio: String,
    onBioChange: (String) -> Unit,
    links: ImmutableList<ProfileEditLink>,
    onLinkUrlChange: (Int, String) -> Unit,
    onRemoveLink: (Int) -> Unit,
    onAddLink: () -> Unit,
    tags: ImmutableList<String>,
    onRemoveTag: (Int) -> Unit,
    onAddTag: () -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    isSaveEnabled: Boolean,
    topBar: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    isSaving: Boolean = false,
    isDeleting: Boolean = false,
    isEditable: Boolean = true,
    maxLinks: Int? = null,
    linkErrors: ImmutableMap<Int, String> = persistentMapOf(),
    avatarContent: @Composable () -> Unit = {},
    publicKeyLabel: String? = null,
    bioPlaceholder: String? = null,
    footerNote: String? = null,
    showFooterNote: Boolean = true,
    onDelete: (() -> Unit)? = null,
    deleteLabel: String = "",
    deleteSectionLabel: String? = null,
    @DrawableRes deleteIcon: Int = R.drawable.ic_trash,
    additionalActions: @Composable () -> Unit = {},
) {
    val isBusy = isSaving || isDeleting
    val canEdit = isEditable && !isBusy
    val resolvedPublicKeyLabel = publicKeyLabel ?: stringResource(R.string.profile__your_pubky)
    val resolvedBioPlaceholder = bioPlaceholder ?: stringResource(R.string.profile__edit_bio_placeholder)
    val resolvedFooterNote = footerNote ?: stringResource(R.string.profile__edit_public_note)
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    val hazeState = rememberHazeState()
    val density = LocalDensity.current
    var footerHeight by remember { mutableStateOf(0.dp) }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .hazeSource(hazeState)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
        ) {
            TopBarSpacer()
            ProfileEditHeader(
                name = name,
                onNameChange = onNameChange,
                publicKey = publicKey,
                publicKeyLabel = resolvedPublicKeyLabel,
                avatarContent = avatarContent,
                nameTestTag = "ProfileEditName",
                enabled = canEdit,
            )
            VerticalSpacer(16.dp)

            Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                HorizontalDivider()
                FieldLabel(text = stringResource(R.string.profile__edit_bio)) {
                    TextInput(
                        enabled = canEdit,
                        colors = AppTextFieldDefaults.semiTransparent.disabledAsEnabled(),
                        value = bio,
                        onValueChange = { onBioChange(it.takeCodePoints(BIO_MAX_LENGTH)) },
                        placeholder = resolvedBioPlaceholder,
                        minLines = 3,
                        maxLines = 4,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ProfileEditBio")
                    )
                }
                HorizontalDivider()

                links.forEachIndexed { index, link ->
                    val linkError = linkErrors[index]
                    FieldLabel(text = link.label) {
                        TextInput(
                            enabled = canEdit,
                            colors = AppTextFieldDefaults.semiTransparent.disabledAsEnabled(linkError != null),
                            value = link.url,
                            onValueChange = { onLinkUrlChange(index, it) },
                            placeholder = stringResource(R.string.profile__add_link_url_placeholder),
                            singleLine = true,
                            isError = linkError != null,
                            supportingText = linkError?.let { message ->
                                {
                                    BodyS(
                                        text = message,
                                        color = Colors.Red,
                                        modifier = Modifier.testTag("ProfileEditLinkError_$index")
                                    )
                                }
                            },
                            trailingIcon = {
                                IconButton(
                                    onClick = { onRemoveLink(index) },
                                    enabled = canEdit,
                                    modifier = Modifier.testTag("ProfileEditLinkRemove_$index")
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_trash),
                                        contentDescription = null,
                                        tint = Colors.White64,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("ProfileEditLink_$index")
                        )
                    }
                }
                if (maxLinks == null || links.size < maxLinks) {
                    PrimaryButton(
                        text = stringResource(R.string.profile__add_link),
                        enabled = canEdit,
                        onClick = {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            onAddLink()
                        },
                        size = ButtonSize.Small,
                        fullWidth = false,
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_link),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        modifier = Modifier.testTag("ProfileEditAddLink")
                    )
                }
                HorizontalDivider()

                FieldLabel(text = stringResource(R.string.profile__edit_tags)) {
                    if (tags.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            tags.forEachIndexed { index, tag ->
                                TagButton(
                                    text = tag,
                                    onClick = if (canEdit) ({ onRemoveTag(index) }) else null,
                                    displayIconClose = true,
                                )
                            }
                        }
                    }
                    PrimaryButton(
                        text = stringResource(R.string.profile__add_tag),
                        enabled = canEdit,
                        onClick = {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            onAddTag()
                        },
                        size = ButtonSize.Small,
                        fullWidth = false,
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_tag),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        modifier = Modifier.testTag("ProfileEditAddTag")
                    )
                }

                if (showFooterNote) {
                    HorizontalDivider()
                    BodyS(
                        text = resolvedFooterNote,
                        color = Colors.White64,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (onDelete != null) {
                    HorizontalDivider()
                    FieldLabel(text = deleteSectionLabel ?: stringResource(R.string.profile__edit_delete_section)) {
                        PrimaryButton(
                            text = deleteLabel,
                            isLoading = isDeleting,
                            enabled = !isBusy,
                            onClick = onDelete,
                            size = ButtonSize.Small,
                            fullWidth = false,
                            contentColor = Colors.Brand,
                            icon = {
                                Icon(
                                    painter = painterResource(deleteIcon),
                                    contentDescription = null,
                                    tint = Colors.Brand,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            modifier = Modifier.testTag("ProfileEditDelete")
                        )
                    }
                }
            }

            additionalActions()
            VerticalSpacer(footerHeight + 16.dp)
        }

        topBar(
            Modifier
                .align(Alignment.TopCenter)
                .background(TopBarGradient)
        )

        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { footerHeight = with(density) { it.height.toDp() } }
                .background(FooterGradient)
                .padding(start = 16.dp, top = 32.dp, end = 16.dp, bottom = 16.dp)
        ) {
            SecondaryButton(
                text = stringResource(R.string.common__cancel),
                enabled = !isBusy,
                onClick = onCancel,
                hazeState = hazeState,
                modifier = Modifier
                    .weight(1f)
                    .testTag("ProfileEditCancel")
            )
            PrimaryButton(
                text = stringResource(R.string.common__save),
                onClick = onSave,
                enabled = isSaveEnabled && !isBusy,
                isLoading = isSaving,
                modifier = Modifier
                    .weight(1f)
                    .testTag("ProfileEditSave")
            )
        }
    }
}

@Composable
fun ProfileEditHeader(
    name: String,
    onNameChange: (String) -> Unit,
    publicKey: String,
    nameTestTag: String,
    modifier: Modifier = Modifier,
    publicKeyLabel: String = stringResource(R.string.profile__your_pubky),
    enabled: Boolean = true,
    autoFocusName: Boolean = false,
    avatarContent: @Composable () -> Unit = {},
) {
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(autoFocusName) {
        if (autoFocusName) focusRequester.requestFocus()
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp)
    ) {
        VerticalSpacer(16.dp)
        avatarContent()
        VerticalSpacer(16.dp)
        TextInput(
            enabled = enabled,
            value = name,
            onValueChange = onNameChange,
            placeholder = stringResource(R.string.profile__edit_name_placeholder),
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Words,
                autoCorrectEnabled = false,
            ),
            visualTransformation = UppercaseTransformation,
            textStyle = AppTextStyles.Display.copy(textAlign = TextAlign.Center),
            colors = AppTextFieldDefaults.transparent.disabledAsEnabled(),
            placeholderColor = Colors.White32,
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .testTag(nameTestTag)
        )
        VerticalSpacer(16.dp)
        HorizontalDivider()
        VerticalSpacer(32.dp)
        Text13Up(
            text = publicKeyLabel,
            color = Colors.White64,
        )
        VerticalSpacer(8.dp)
        BodyMSB(
            text = publicKey,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun FieldLabel(
    text: String,
    content: @Composable () -> Unit,
) {
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Text13Up(text = text, color = Colors.White64)
        content()
    }
}

private fun TextFieldColors.disabledAsEnabled(isError: Boolean = false) = copy(
    disabledTextColor = if (isError) errorTextColor else unfocusedTextColor,
    disabledContainerColor = unfocusedContainerColor,
    disabledIndicatorColor = unfocusedIndicatorColor,
    disabledLeadingIconColor = unfocusedLeadingIconColor,
    disabledTrailingIconColor = unfocusedTrailingIconColor,
    disabledPlaceholderColor = unfocusedPlaceholderColor,
    disabledSupportingTextColor = unfocusedSupportingTextColor,
    disabledPrefixColor = unfocusedPrefixColor,
    disabledSuffixColor = unfocusedSuffixColor,
)

private val UppercaseTransformation = VisualTransformation {
    TransformedText(AnnotatedString(it.text.map(Char::uppercaseChar).joinToString("")), OffsetMapping.Identity)
}

private val FooterGradient = Brush.verticalGradient(listOf(Color.Transparent, Color.Black))

data class ProfileEditLink(val label: String, val url: String)

@Preview(showSystemUi = true)
@Composable
private fun Preview() {
    AppThemeSurface {
        var name by remember { mutableStateOf("Satoshi") }
        var bio by remember { mutableStateOf("Authored the Bitcoin white paper") }
        ProfileEditForm(
            name = name,
            onNameChange = { name = it },
            publicKey = "pubky3rsduhcxpw74snwyct86m38c63j3pq8x4ycqikxg64roik8yw5xg",
            bio = bio,
            onBioChange = { bio = it },
            links = persistentListOf(ProfileEditLink("X", "https://x.com/satoshinakamoto")),
            onLinkUrlChange = { _, _ -> },
            onRemoveLink = {},
            onAddLink = {},
            tags = persistentListOf("Founder"),
            onRemoveTag = {},
            onAddTag = {},
            onSave = {},
            onCancel = {},
            isSaveEnabled = true,
            topBar = {},
            onDelete = {},
            deleteLabel = "Delete Profile",
        )
    }
}
