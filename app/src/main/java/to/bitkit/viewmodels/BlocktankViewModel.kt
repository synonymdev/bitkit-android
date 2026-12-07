package to.bitkit.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.IBtInfo
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import to.bitkit.repositories.BlocktankRepo
import javax.inject.Inject

@HiltViewModel
class BlocktankViewModel @Inject constructor(
    blocktankRepo: BlocktankRepo,
) : ViewModel() {
    val info: StateFlow<IBtInfo?> = blocktankRepo.blocktankState
        .map { it.info }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
}
