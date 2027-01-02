package to.bitkit.ui.shared.effects

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Config(sdk = [34])
@RunWith(RobolectricTestRunner::class)
class KeepListAtTopTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `new rows do not interrupt a scroll starting at the top`() {
        val state = mock<LazyListState>()
        val rows = mutableStateOf(listOf("first"))
        composeRule.setContent { KeepListAtTop(state, rows.value) }
        composeRule.waitForIdle()
        verify(state).requestScrollToItem(0, 0)

        whenever(state.isScrollInProgress).thenReturn(true)
        rows.value = listOf("new", "first")
        composeRule.waitForIdle()

        verify(state).requestScrollToItem(0, 0)
    }
}
