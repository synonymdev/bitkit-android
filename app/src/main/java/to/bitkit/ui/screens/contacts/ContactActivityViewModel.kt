package to.bitkit.ui.screens.contacts

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.synonym.bitkitcore.Activity
import com.synonym.bitkitcore.UsdtTransfer
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.ext.contactForUsdtTransfer
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.repositories.ActivityRepo
import to.bitkit.repositories.PubkyRepo
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class ContactActivityViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val activityRepo: ActivityRepo,
    private val pubkyRepo: PubkyRepo,
    savedStateHandle: SavedStateHandle,
) : ViewModel() {
    companion object {
        private const val TAG = "ContactActivityViewModel"
    }

    private val publicKey: String = checkNotNull(
        savedStateHandle["publicKey"],
    ) { "publicKey not found in SavedStateHandle" }

    private val _uiState = MutableStateFlow(ContactActivityUiState())
    val uiState: StateFlow<ContactActivityUiState> = _uiState.asStateFlow()

    // Above init, whose first load sets it.
    private var loadJob: Job? = null

    init {
        loadContact()
        loadActivities()
        observeContactUpdates()
        observeActivityUpdates()
    }

    /** A newer load replaces one still running, so a stale result never overwrites newer activity. */
    fun loadActivities() {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            activityRepo.contactActivities(publicKey)
                .onSuccess { activities ->
                    _uiState.update {
                        it.copy(
                            activities = activities.toImmutableList(),
                            isLoading = false,
                            error = null,
                        )
                    }
                }
                .onFailure {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = context.getString(R.string.wallet__activity_error_load_failed),
                        )
                    }
                }
        }
    }

    internal fun usdtActivities(
        transfers: List<UsdtTransfer>,
        contactsByTransfer: Map<String, String>,
    ): ImmutableList<UsdtTransfer> = transfers.filter {
        PubkyPublicKeyFormat.matches(contactsByTransfer.contactForUsdtTransfer(it.id), publicKey)
    }.toImmutableList()

    private fun loadContact() {
        viewModelScope.launch {
            // A saved contact is read from the wallet, which a relaunch onto this screen may not have opened yet.
            if (pubkyRepo.contacts.value.matchingContact() == null) pubkyRepo.loadContacts()
            pubkyRepo.contacts.value.matchingContact()?.let { cached ->
                _uiState.update { it.copy(profile = cached) }
                // A contact on its placeholder name gets its profile now, not behind bulk refreshes.
                pubkyRepo.resolvePendingContactProfile(publicKey)
                return@launch
            }
            pubkyRepo.fetchContactProfile(publicKey)
                // The saved contact may have arrived meanwhile; it wins over this lookup.
                .onSuccess { profile -> _uiState.update { it.copy(profile = it.profile ?: profile) } }
                .onFailure {
                    Logger.warn(
                        "Failed to load contact profile for '${PubkyPublicKeyFormat.redacted(publicKey)}'",
                        it,
                        context = TAG,
                    )
                    _uiState.update { it.copy(profile = it.profile ?: PubkyProfile.placeholder(publicKey)) }
                }
        }
    }

    private fun observeContactUpdates() {
        viewModelScope.launch {
            pubkyRepo.contacts.collect { contacts ->
                contacts.matchingContact()?.let { profile ->
                    _uiState.update { it.copy(profile = profile) }
                }
            }
        }
    }

    private fun observeActivityUpdates() {
        viewModelScope.launch {
            activityRepo.activitiesChanged.drop(1).collect {
                loadActivities()
            }
        }
    }

    private fun List<PubkyProfile>.matchingContact(): PubkyProfile? {
        val normalizedKey = PubkyPublicKeyFormat.normalizedStored(publicKey) ?: publicKey
        return firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, normalizedKey) }
    }
}

@Stable
data class ContactActivityUiState(
    val profile: PubkyProfile? = null,
    val activities: ImmutableList<Activity>? = null,
    val isLoading: Boolean = false,
    val error: String? = null,
)
