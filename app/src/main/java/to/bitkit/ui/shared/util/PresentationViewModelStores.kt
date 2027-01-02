package to.bitkit.ui.shared.util

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.CreationExtras
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * The ViewModel stores of the sheets on screen, one per presentation key. They live in the Activity's ViewModel, so an
 * Activity recreation keeps them; each is cleared once [retain] no longer keeps its key, or with the Activity.
 */
class PresentationViewModelStores : ViewModel() {
    private val stores = mutableMapOf<String, ViewModelStore>()

    fun storeFor(key: String): ViewModelStore = stores.getOrPut(key) { ViewModelStore() }

    /** Clears every store whose key [keep] rejects. */
    fun retain(keep: (String) -> Boolean) {
        val ended = stores.keys.filterNot(keep)
        ended.forEach { stores.remove(it)?.clear() }
    }

    override fun onCleared() {
        stores.values.forEach { it.clear() }
        stores.clear()
    }
}

/** The Activity's [PresentationViewModelStores]. */
@Composable
fun presentationViewModelStores(): PresentationViewModelStores {
    val activity = checkNotNull(LocalActivity.current as? ComponentActivity) {
        "Presentation ViewModel stores need a ComponentActivity"
    }
    return viewModel(viewModelStoreOwner = activity)
}

/**
 * The ViewModel store of the presentation [key], created through the Activity's factory. It outlives the composition,
 * as across an Activity recreation, until [PresentationViewModelStores.retain] drops [key].
 */
@Composable
fun rememberViewModelStoreOwner(key: String): ViewModelStoreOwner {
    val activity = checkNotNull(LocalActivity.current as? ComponentActivity) {
        "Presentation ViewModel stores need a ComponentActivity"
    }
    val stores = presentationViewModelStores()
    return remember(key, stores, activity) { ChildViewModelStoreOwner(stores.storeFor(key), activity) }
}

private class ChildViewModelStoreOwner(
    override val viewModelStore: ViewModelStore,
    private val factoryOwner: HasDefaultViewModelProviderFactory,
) : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
    override val defaultViewModelProviderFactory: ViewModelProvider.Factory
        get() = factoryOwner.defaultViewModelProviderFactory
    override val defaultViewModelCreationExtras: CreationExtras
        get() = factoryOwner.defaultViewModelCreationExtras
}
