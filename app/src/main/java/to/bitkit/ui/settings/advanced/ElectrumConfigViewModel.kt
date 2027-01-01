package to.bitkit.ui.settings.advanced

import android.content.Context
import androidx.annotation.StringRes
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import to.bitkit.R
import to.bitkit.data.SettingsStore
import to.bitkit.data.WalletConnectionRecovery
import to.bitkit.di.BgDispatcher
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.models.ElectrumProtocol
import to.bitkit.models.ElectrumServer
import to.bitkit.models.ElectrumServerPeer
import to.bitkit.models.MAX_VALID_PORT
import to.bitkit.models.Network
import to.bitkit.models.Toast
import to.bitkit.models.getDefaultPort
import to.bitkit.onchain.OnchainReadiness
import to.bitkit.repositories.LightningRepo
import to.bitkit.services.ElectrumProbeError
import to.bitkit.ui.shared.toast.ToastEventBus
import to.bitkit.utils.Logger
import javax.inject.Inject

@HiltViewModel
class ElectrumConfigViewModel @Inject constructor(
    @BgDispatcher private val bgDispatcher: CoroutineDispatcher,
    @ApplicationContext private val context: Context,
    private val settingsStore: SettingsStore,
    private val lightningRepo: LightningRepo,
    private val onchainReadiness: OnchainReadiness,
    private val connectionRecovery: WalletConnectionRecovery,
) : ViewModel() {

    companion object {
        private const val TAG = "ElectrumConfigViewModel"

        /** One or more dot-separated DNS labels, e.g. `sub.example.` — no nested quantifiers (ReDoS-safe). */
        private const val LABEL = "([a-z\\d](?:[a-z\\d-]*[a-z\\d])?\\.)+"

        /** A dotted IPv4 address, e.g. `192.168.1.1`. */
        private const val IPV4 = "(\\d{1,3}\\.){3}\\d{1,3}"

        /** Accepts domains, custom TLDs, and IPv4, e.g. `example.com`, `foo.local`, `192.168.1.1`. */
        private val HOSTNAME_PATTERN = Regex(
            "^$LABEL[a-z\\d-]+$|^$IPV4$",
            RegexOption.IGNORE_CASE,
        )
    }

    private val _uiState = MutableStateFlow(ElectrumConfigUiState())
    val uiState: StateFlow<ElectrumConfigUiState> = _uiState.asStateFlow()

    val defaultElectrumPorts = listOf("51002", "50002", "51001", "50001")

    init {
        observeState()
    }

    private fun observeState() {
        viewModelScope.launch(bgDispatcher) {
            onchainReadiness.state.collect { onchain ->
                _uiState.update {
                    it.copy(isConnected = onchain.lastSyncAt != null && !onchain.isLastSyncFailed)
                }
            }
        }

        viewModelScope.launch(bgDispatcher) {
            settingsStore.data.map { it.electrumServer }.distinctUntilChanged()
                .collect { electrumServerUrl ->
                    val electrumServer = ElectrumServer.parse(electrumServerUrl)
                    val connectedPeer = ElectrumServerPeer(
                        host = electrumServer.host,
                        port = electrumServer.getPort().toString(),
                        protocol = electrumServer.protocol,
                    )

                    _uiState.update {
                        val newState = it.copy(
                            connectedPeer = connectedPeer,
                            host = connectedPeer.host,
                            port = connectedPeer.port,
                            protocol = connectedPeer.protocol,
                        )
                        newState.copy(hasEdited = computeHasEdited(newState))
                    }
                }
        }
    }

    fun setHost(host: String) {
        _uiState.update {
            val newState = it.copy(host = host.trim())
            newState.copy(hasEdited = computeHasEdited(newState))
        }
    }

    fun setPort(port: String) {
        _uiState.update {
            val newState = it.copy(port = port.trim())
            newState.copy(hasEdited = computeHasEdited(newState))
        }
    }

    fun setProtocol(protocol: ElectrumProtocol) {
        _uiState.update {
            // Toggle the port if the protocol changes and the default ports are still used
            val newPort = if (it.port.isEmpty() || it.port in defaultElectrumPorts) {
                protocol.getDefaultPort().toString()
            } else {
                it.port
            }

            val newState = it.copy(
                protocol = protocol,
                port = newPort,
            )
            newState.copy(hasEdited = computeHasEdited(newState))
        }
    }

    fun resetToDefault() {
        val defaultServer = ElectrumServer.parse(Env.electrumServerUrl)
        _uiState.update {
            val newState = it.copy(
                host = defaultServer.host,
                port = defaultServer.getPort().toString(),
                protocol = defaultServer.protocol,
            )
            newState.copy(hasEdited = computeHasEdited(newState))
        }
    }

    fun connectToServer() {
        val currentState = _uiState.value
        val port = currentState.port.toIntOrNull()
        val protocol = currentState.protocol

        if (currentState.host.isBlank() || port == null || port <= 0 || protocol == null) return

        _uiState.update { it.copy(isLoading = true) }

        viewModelScope.launch(bgDispatcher) {
            val serverUrl = ElectrumServer.fromUserInput(
                host = currentState.host,
                port = port,
                protocol = protocol,
            ).toString()

            lightningRepo.changeElectrumServer(serverUrl)
                .onSuccess {
                    forgetRecoveryChoice()
                    _uiState.update { it.copy(isLoading = false, hasEdited = false) }
                    ToastEventBus.send(
                        type = Toast.ToastType.SUCCESS,
                        title = context.getString(R.string.settings__es__server_updated_title),
                        description = context.getString(R.string.settings__es__server_updated_message)
                            .replace("{host}", currentState.host)
                            .replace("{port}", currentState.port),
                        testTag = "ElectrumUpdatedToast",
                    )
                }
                .onFailure { error ->
                    _uiState.update { it.copy(isLoading = false) }
                    ToastEventBus.send(
                        type = Toast.ToastType.WARNING,
                        title = context.getString(R.string.settings__es__server_error),
                        description = context.getString(error.toServerErrorDescriptionRes()),
                        testTag = "ElectrumErrorToast",
                    )
                }
        }
    }

    /** The server saved here is newer than one saved while a restore or a start failed: that one must not come back. */
    private suspend fun forgetRecoveryChoice() {
        runSuspendCatching {
            connectionRecovery.withOperation(connectionRecovery.captureRuntimeOwner()) { it.forget() }
        }.onFailure { Logger.warn("Failed to forget the server saved for recovery", it, context = TAG) }
    }

    fun validateInput(
        host: String = _uiState.value.host,
        port: String = _uiState.value.port,
    ): String? {
        var error: String? = null

        if (host.isBlank() && port.isBlank()) {
            error = context.getString(R.string.settings__es__error_host_port)
        } else if (host.isBlank()) {
            error = context.getString(R.string.settings__es__error_host)
        } else if (port.isBlank()) {
            error = context.getString(R.string.settings__es__error_port)
        } else {
            val portNumber = port.toIntOrNull()
            if (portNumber == null || portNumber <= 0 || portNumber > MAX_VALID_PORT) {
                error = context.getString(R.string.settings__es__error_port_invalid)
            }
        }

        val url = "$host:$port"
        if (!isValidURL(url)) {
            error = context.getString(R.string.settings__es__error_invalid_http)
        }

        return error
    }

    private fun isValidURL(data: String): Boolean {
        // Add 'http://' if the protocol is missing to enable URL parsing
        val normalizedData = if (!data.startsWith("http://") && !data.startsWith("https://")) {
            "http://$data"
        } else {
            data
        }

        return try {
            val url = normalizedData.toUri()
            val hostname = url.host ?: return false

            val isValidDomainOrIP = HOSTNAME_PATTERN.matches(hostname)

            // Always allow .local domains
            if (hostname.endsWith(".local")) {
                return true
            }

            // Allow localhost in development mode
            if (Env.isDebug && data.contains("localhost")) {
                return true
            }

            isValidDomainOrIP
        } catch (_: Throwable) {
            // If URL constructor fails, it's not a valid URL
            false
        }
    }

    private fun computeHasEdited(state: ElectrumConfigUiState): Boolean {
        val protocol = state.protocol ?: return false
        val uiPeer = ElectrumServerPeer(
            host = state.host,
            port = state.port,
            protocol = protocol,
        )
        return uiPeer != state.connectedPeer
    }

    fun onClickConnect() {
        viewModelScope.launch(bgDispatcher) {
            val validationError = validateInput()
            if (validationError != null) {
                ToastEventBus.send(
                    type = Toast.ToastType.WARNING,
                    title = context.getString(R.string.settings__es__error_peer),
                    description = validationError,
                )
            } else {
                connectToServer()
            }
        }
    }

    fun onScan(data: String) {
        viewModelScope.launch(bgDispatcher) {
            val parseResult = parseElectrumScanData(data)
            val serverPeer = parseResult.getOrDefault(ElectrumServerPeer("", "", ElectrumProtocol.TCP))

            val host = serverPeer.host
            val port = serverPeer.port
            val protocol = serverPeer.protocol

            val validationError = validateInput(host, port)
            if (validationError != null) {
                ToastEventBus.send(
                    type = Toast.ToastType.WARNING,
                    title = context.getString(R.string.settings__es__error_peer),
                    description = validationError,
                )
                return@launch
            }

            setHost(host)
            setPort(port)
            setProtocol(protocol)

            connectToServer()
        }
    }

    private fun parseElectrumScanData(data: String): Result<ElectrumServerPeer> {
        return when {
            // Handle plain format: host:port or host:port:s (Umbrel format)
            !data.startsWith("http://") && !data.startsWith("https://") -> {
                runCatching {
                    val parts = data.split(":")
                    val host = parts.getOrNull(0) ?: ""
                    val port = parts.getOrNull(1) ?: ""
                    val shortProtocol = parts.getOrNull(2)

                    val protocol = if (shortProtocol != null) {
                        // Support Umbrel connection URL format
                        if (shortProtocol == "s") ElectrumProtocol.SSL else ElectrumProtocol.TCP
                    } else {
                        // Prefix protocol for common ports if missing
                        getProtocolForPort(port)
                    }

                    return@runCatching ElectrumServerPeer(host, port, protocol)
                }
            }
            // Handle URLs with http:// or https:// prefix
            else -> {
                runCatching {
                    val uri = data.toUri()
                    val host = uri.host ?: ""
                    val port = if (uri.port > 0) {
                        uri.port.toString()
                    } else {
                        if (uri.scheme == "https") "443" else "80"
                    }
                    val protocol = if (uri.scheme == "https") ElectrumProtocol.SSL else ElectrumProtocol.TCP

                    return@runCatching ElectrumServerPeer(host, port, protocol)
                }
            }
        }
    }

    private fun getProtocolForPort(port: String): ElectrumProtocol {
        if (port == "443") return ElectrumProtocol.SSL

        // Network-specific logic for testnet
        if (Env.network == Network.TESTNET) {
            return if (port == "51002") ElectrumProtocol.SSL else ElectrumProtocol.TCP
        }

        // Default logic for mainnet and other networks
        return when (port) {
            "50002", "51002" -> ElectrumProtocol.SSL
            "50001", "51001" -> ElectrumProtocol.TCP
            else -> ElectrumProtocol.TCP // Default to TCP
        }
    }
}

data class ElectrumConfigUiState(
    val isConnected: Boolean = false,
    val connectedPeer: ElectrumServerPeer? = null,
    val host: String = "",
    val port: String = "",
    val protocol: ElectrumProtocol? = null,
    val isLoading: Boolean = false,
    val hasEdited: Boolean = false,
)

@StringRes
private fun Throwable.toServerErrorDescriptionRes(): Int = when (this) {
    is ElectrumProbeError.NetworkMismatch -> R.string.settings__es__server_error_network
    is ElectrumProbeError.ProtocolMismatch -> R.string.settings__es__server_error_protocol
    is ElectrumProbeError.UntrustedCertificate -> R.string.settings__es__server_error_certificate
    else -> R.string.settings__es__server_error_description
}
