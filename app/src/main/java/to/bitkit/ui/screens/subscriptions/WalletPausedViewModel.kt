package to.bitkit.ui.screens.subscriptions

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.models.Toast
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.usecases.UseThisPhoneUseCase
import to.bitkit.utils.Logger
import javax.inject.Inject

/** Whether another phone goes on with the payments, and the way to go on with them here. */
@HiltViewModel
class WalletPausedViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    walletService: PaykitWalletService,
    private val useThisPhone: UseThisPhoneUseCase,
) : ViewModel() {
    companion object {
        private const val TAG = "WalletPausedViewModel"
    }

    val isPaused: StateFlow<Boolean> = walletService.isPaused

    private val _isWorking = MutableStateFlow(false)
    val isWorking: StateFlow<Boolean> = _isWorking.asStateFlow()

    fun onClickUseThisPhone() {
        if (!_isWorking.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            useThisPhone().onFailure {
                Logger.warn(
                    "Failed to go on with Paykit here: '${PaykitWalletService.describe(it)}'",
                    context = TAG,
                )
                ToastEventBus.send(
                    type = Toast.ToastType.ERROR,
                    title = context.getString(R.string.common__error),
                    description = context.getString(R.string.other__try_again),
                )
            }
            _isWorking.update { false }
        }
    }
}
