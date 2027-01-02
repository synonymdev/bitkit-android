package to.bitkit.ui.shared.effects

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

/**
 * Keeps a list that is at its top there each time its [rows] change. A list with keys otherwise holds the first row on
 * screen in its place, so rows added above that one stay out of sight. Once the user has scrolled it does just that.
 */
@Composable
fun KeepListAtTop(listState: LazyListState, rows: Any?) {
    // Runs before the changed rows are laid out, which is when the list would move to its first row.
    DisposableEffect(listState, rows) {
        if (!listState.isScrollInProgress &&
            listState.firstVisibleItemIndex == 0 &&
            listState.firstVisibleItemScrollOffset == 0
        ) {
            listState.requestScrollToItem(0)
        }
        onDispose {}
    }
}
