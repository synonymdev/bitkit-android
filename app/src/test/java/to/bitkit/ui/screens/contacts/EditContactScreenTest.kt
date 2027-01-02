package to.bitkit.ui.screens.contacts

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import to.bitkit.ui.theme.AppThemeSurface

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class EditContactScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `edit contact shows no note about public data`() {
        composeRule.setContent {
            AppThemeSurface {
                EditContactContent(
                    uiState = EditContactUiState(publicKey = "pubkyalice", name = "Alice", isLoading = false),
                    onBackClick = {},
                    onRetryClick = {},
                    onNameChange = {},
                    onBioChange = {},
                    onLinkUrlChange = { _, _ -> },
                    onRemoveLink = {},
                    onAddLink = {},
                    onRemoveTag = {},
                    onAddTag = {},
                    onSave = {},
                    onDelete = {},
                    onDismissDeleteDialog = {},
                    onConfirmDelete = {},
                    onDismissAddLinkSheet = {},
                    onSaveLink = { _, _ -> },
                    onDismissAddTagSheet = {},
                    onSaveTag = {},
                )
            }
        }

        composeRule.onNodeWithText("Delete Contact").assertExists()
        composeRule.onAllNodesWithText("public", substring = true).assertCountEquals(0)
    }
}
