package to.bitkit.data

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.dataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import to.bitkit.data.serializers.SettingsSerializer
import to.bitkit.env.Env
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.flags.WatchLinkFlags
import to.bitkit.models.BitcoinDisplayUnit
import to.bitkit.models.CoinSelectionPreference
import to.bitkit.models.DEFAULT_ADDRESS_TYPE_STRING
import to.bitkit.models.PrimaryDisplay
import to.bitkit.models.SettingsBackupV1
import to.bitkit.models.Suggestion
import to.bitkit.models.TransactionSpeed
import to.bitkit.utils.Logger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock

private val Context.settingsDataStore: DataStore<SettingsData> by dataStore(
    fileName = "settings.json",
    serializer = SettingsSerializer,
    produceMigrations = { listOf(PaykitSharingMigration) },
)

private val Context.localSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "local_settings",
    produceMigrations = { listOf(PaykitUiResetMigration) },
)

@Singleton
class SettingsStore @Inject constructor(
    @ApplicationContext private val context: Context,
    private val clock: Clock = Clock.System,
) {
    private val store = context.settingsDataStore
    private val localStore = context.localSettingsDataStore

    val data: Flow<SettingsData> = store.data

    /** Always on: the Dev Settings switch turns off Paykit payments, never the Pubky identity. */
    val isPaykitEnabled: Flow<Boolean> = localStore.data.map { true }

    /** The Dev Settings switch for payments, requests and contacts; see [PaykitFeatureFlags.arePaymentsOn]. */
    val isPaykitSwitchOn: Flow<Boolean> = localStore.data.map { it[PAYKIT_ENABLED_KEY] ?: true }

    /** Whether Allowances show and pay automatically, see [PaykitFeatureFlags.areAllowancesEnabled]. */
    val areAllowancesEnabled: Flow<Boolean> = combine(
        store.data.map { it.isDevModeEnabled },
        localStore.data.map { it[ALLOWANCES_ENABLED_KEY] },
    ) { isDevModeEnabled, override -> PaykitFeatureFlags.areAllowancesEnabled(isDevModeEnabled, override) }

    /** When Allowances were last switched on, in Unix milliseconds: none pays for what was asked for before. */
    val allowancesEnabledAtMs: Flow<Long> = localStore.data.map { it[ALLOWANCES_ENABLED_AT_KEY] ?: 0L }

    /** The Dev Settings switch that turns the watch link on on mainnet; see [WatchLinkFlags.isEnabled]. */
    val isWatchLinkMainnetOverride: Flow<Boolean> = localStore.data.map { it[WATCH_LINK_MAINNET_KEY] ?: false }

    /**
     * Whether the phone may pair with a Wear OS watch. A dev mode or Dev Settings change applies at once. A watch
     * already paired keeps its link while this is off; see [WatchLinkGate].
     */
    val isWatchLinkEnabled: Flow<Boolean> = combine(
        store.data.map { it.isDevModeEnabled },
        localStore.data.map { it[WATCH_LINK_MAINNET_KEY] },
    ) { isDevModeEnabled, override -> WatchLinkFlags.isEnabled(Env.network, isDevModeEnabled, override) }
        .distinctUntilChanged()

    val isPubkyProfileSetupPending: Flow<Boolean> = localStore.data.map {
        it[PUBKY_PROFILE_SETUP_PENDING_KEY] ?: false
    }

    /**
     * Whether an identity signed in whose profile look-up never ended, as when the app was closed during it: until it
     * is known whether there is a profile, it publishes nothing.
     */
    val isPubkyProfileUnread: Flow<Boolean> = localStore.data.map { it[PUBKY_PROFILE_UNREAD_KEY] ?: false }

    /**
     * Whether an identity signed in with the key Ring shares while it isn't known yet whether Ring has to approve
     * Bitkit for it first, which signs it out again. Kept, as the app can be closed before that is known.
     */
    val isRingSignInUndecided: Flow<Boolean> = localStore.data.map { it[RING_SIGN_IN_UNDECIDED_KEY] ?: false }

    /** The identity whose pubky.app profile this wallet deleted while it stayed signed in: it publishes nothing. */
    val deletedPubkyProfile: Flow<String?> = localStore.data.map { it[DELETED_PUBKY_PROFILE_KEY] }

    /**
     * Whether an identity publishes nothing as its profile is still to be set up, isn't known to be there yet, or was
     * deleted here. All of one snapshot: an edit can end one of these as it begins another, and reads one after the
     * other then see none.
     */
    val isPubkyProfileMissing: Flow<Boolean> = localStore.data.map {
        it[PUBKY_PROFILE_SETUP_PENDING_KEY] == true || it[PUBKY_PROFILE_UNREAD_KEY] == true ||
            it[DELETED_PUBKY_PROFILE_KEY] != null
    }

    @Volatile
    var restoredMonitoredTypesFromBackup: Boolean = false
        private set

    suspend fun restoreFromBackup(payload: SettingsBackupV1) =
        runSuspendCatching {
            val data = payload.settings.resetPin()
                .copy(ignoresSwitchUnitToast = false, ignoresHideBalanceToast = false)
                .withDefaultPaykitPaymentMethods()
                .withRequiredNativeSegwitMonitoring()
                .withPublicSharingDisabledForRestore()
                .withRetiredElectrumServerReplaced()
            noteAllowancesSwitch()
            store.updateData { current ->
                // The received-sheet hold is armed before the backup is read, so it has to survive the
                // settings the backup brings with it - otherwise the replayed history raises sheets.
                data.copy(
                    pendingRestoreActivitySeenSince = current.pendingRestoreActivitySeenSince,
                    restoreSyncedBlockHeight = current.restoreSyncedBlockHeight,
                )
            }

            val monitored = data.addressTypesToMonitor
            val selected = data.selectedAddressType
            restoredMonitoredTypesFromBackup = monitored.size > 1 ||
                (monitored.size == 1 && monitored.first() != selected)
        }.onSuccess {
            Logger.debug("Restored settings, monitoredFromBackup=$restoredMonitoredTypesFromBackup", context = TAG)
        }

    suspend fun update(transform: (SettingsData) -> SettingsData) {
        store.updateData { transform(it).withRequiredNativeSegwitMonitoring().withRetiredElectrumServerReplaced() }
    }

    suspend fun switchBalanceUnit(): BalanceUnitSwitch? {
        var firstSwitch: BalanceUnitSwitch? = null
        store.updateData { settings ->
            val nextDisplay = settings.primaryDisplay.not()
            if (!settings.ignoresSwitchUnitToast) {
                firstSwitch = BalanceUnitSwitch(settings.primaryDisplay, nextDisplay, settings.selectedCurrency)
            }
            settings.copy(primaryDisplay = nextDisplay, ignoresSwitchUnitToast = true)
        }
        return firstSwitch
    }

    suspend fun toggleHideBalanceFromSwipe(): Boolean {
        var firstHide = false
        store.updateData { settings ->
            if (!settings.enableSwipeToHideBalance) return@updateData settings
            val hideBalance = !settings.hideBalance
            firstHide = hideBalance && !settings.ignoresHideBalanceToast
            settings.copy(
                hideBalance = hideBalance,
                ignoresHideBalanceToast = settings.ignoresHideBalanceToast || firstHide,
            )
        }
        return firstHide
    }

    suspend fun setWatchLinkMainnetOverride(value: Boolean) {
        localStore.edit { it[WATCH_LINK_MAINNET_KEY] = value }
    }

    suspend fun setPaykitSwitchOn(value: Boolean) {
        localStore.edit { it[PAYKIT_ENABLED_KEY] = value }
    }

    internal suspend fun isPaykitUiResetDone() = localStore.data.first()[PaykitUiResetMigration.MIGRATED_KEY] == true

    /** Goes before every change that can switch Allowances on, as dev mode does: only with it their switch counts. */
    suspend fun noteAllowancesSwitch() {
        if (areAllowancesEnabled.first()) return
        localStore.edit { it[ALLOWANCES_ENABLED_AT_KEY] = clock.now().toEpochMilliseconds() }
    }

    suspend fun setAreAllowancesEnabled(value: Boolean) {
        noteAllowancesSwitch()
        localStore.edit { it[ALLOWANCES_ENABLED_KEY] = value }
    }

    /** Set once it is known whether there is a profile, so it ends [isPubkyProfileUnread]. */
    suspend fun setPubkyProfileSetupPending(value: Boolean) {
        localStore.edit {
            it[PUBKY_PROFILE_SETUP_PENDING_KEY] = value
            it.remove(PUBKY_PROFILE_UNREAD_KEY)
        }
    }

    suspend fun setPubkyProfileUnread() {
        localStore.edit { it[PUBKY_PROFILE_UNREAD_KEY] = true }
    }

    suspend fun setRingSignInUndecided(value: Boolean) {
        localStore.edit { it[RING_SIGN_IN_UNDECIDED_KEY] = value }
    }

    suspend fun setDeletedPubkyProfile(publicKey: String?) {
        localStore.edit {
            if (publicKey == null) it.remove(DELETED_PUBKY_PROFILE_KEY) else it[DELETED_PUBKY_PROFILE_KEY] = publicKey
        }
    }

    suspend fun addLastUsedTag(newTag: String) {
        store.updateData { currentSettings ->
            val combinedTags = (listOf(newTag) + currentSettings.lastUsedTags).distinct()
            val limitedTags = combinedTags.take(MAX_LAST_USED_TAGS)
            currentSettings.copy(lastUsedTags = limitedTags)
        }
    }

    suspend fun deleteLastUsedTag(tag: String) {
        store.updateData { currentSettings ->
            currentSettings.copy(lastUsedTags = currentSettings.lastUsedTags.filter { it != tag })
        }
    }

    suspend fun addDismissedSuggestion(suggestion: Suggestion) {
        store.updateData { currentSettings ->
            val updatedDismissedSuggestions = (currentSettings.dismissedSuggestions + suggestion.name).distinct()
            currentSettings.copy(dismissedSuggestions = updatedDismissedSuggestions)
        }
    }

    suspend fun reset() {
        noteAllowancesSwitch()
        store.updateData { SettingsData(hasIndependentPaykitSharing = true) }
        localStore.edit {
            val allowancesEnabledAtMs = it[ALLOWANCES_ENABLED_AT_KEY]
            it.clear()
            it[PaykitUiResetMigration.MIGRATED_KEY] = true
            if (allowancesEnabledAtMs != null) it[ALLOWANCES_ENABLED_AT_KEY] = allowancesEnabledAtMs
        }
        restoredMonitoredTypesFromBackup = false
        Logger.info("Deleted all user settings data.")
    }

    companion object {
        private const val TAG = "SettingsStore"
        private const val MAX_LAST_USED_TAGS = 10
        internal val PAYKIT_ENABLED_KEY = booleanPreferencesKey("paykit_enabled")
        private val ALLOWANCES_ENABLED_KEY = booleanPreferencesKey("allowances_enabled")
        private val ALLOWANCES_ENABLED_AT_KEY = longPreferencesKey("allowances_enabled_at_ms")
        private val WATCH_LINK_MAINNET_KEY = booleanPreferencesKey("watch_link_mainnet")
        private val PUBKY_PROFILE_SETUP_PENDING_KEY = booleanPreferencesKey("pubky_profile_setup_pending")
        private val PUBKY_PROFILE_UNREAD_KEY = booleanPreferencesKey("pubky_profile_unread")
        private val RING_SIGN_IN_UNDECIDED_KEY = booleanPreferencesKey("ring_sign_in_undecided")
        private val DELETED_PUBKY_PROFILE_KEY = stringPreferencesKey("pubky_profile_deleted")
    }
}

/**
 * Shows Paykit to every wallet once, now that it is public. A stored off came from the Dev Settings switch
 * on 2.x or 3.0.x and hid the profile and contacts. Like the Dev Settings "Enable", this only clears the flag;
 * later Dev Settings changes stay.
 */
internal object PaykitUiResetMigration : DataMigration<Preferences> {
    val MIGRATED_KEY = booleanPreferencesKey("paykit_ui_reset_v1")

    override suspend fun shouldMigrate(currentData: Preferences) = currentData[MIGRATED_KEY] != true

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        remove(SettingsStore.PAYKIT_ENABLED_KEY)
        this[MIGRATED_KEY] = true
    }.toPreferences()

    override suspend fun cleanUp() = Unit
}

internal object PaykitSharingMigration : DataMigration<SettingsData> {
    override suspend fun shouldMigrate(currentData: SettingsData) = !currentData.hasIndependentPaykitSharing

    override suspend fun migrate(currentData: SettingsData) = currentData.withIndependentPaykitSharing()

    override suspend fun cleanUp() = Unit
}

@Serializable
data class SettingsData(
    val primaryDisplay: PrimaryDisplay = PrimaryDisplay.BITCOIN,
    val displayUnit: BitcoinDisplayUnit = BitcoinDisplayUnit.MODERN,
    val selectedCurrency: String = "USD",
    val defaultTransactionSpeed: TransactionSpeed = TransactionSpeed.default(),
    val showEmptyBalanceView: Boolean = true,
    val hasSeenSpendingIntro: Boolean = false,
    val hasSeenWidgetsIntro: Boolean = false,
    val hasSeenTransferIntro: Boolean = false,
    val hasSeenSavingsIntro: Boolean = false,
    val hasSeenShopIntro: Boolean = false,
    val hasSeenProfileIntro: Boolean = false,
    val hasSeenContactsIntro: Boolean = false,
    val hasConfirmedPublicPaykitEndpoints: Boolean = false,
    val hasIndependentPaykitSharing: Boolean = false,
    val legacyPublicAddressQuarantinePending: Boolean = false,
    val sharesPublicPaykitEndpoints: Boolean = false,
    val sharesPrivatePaykitEndpoints: Boolean = false,
    val publicPaykitCleanupPending: Boolean = false,
    val publicPaykitLightningEnabled: Boolean = true,
    val publicPaykitOnchainEnabled: Boolean = true,
    val publicPaykitUsdtEnabled: Boolean = true,
    val usdtPreference: UsdtPreference = UsdtPreference.UNDECIDED,
    val hasSeenUsdtIntro: Boolean = false,
    val publicPaykitBolt11: String = "",
    val publicPaykitBolt11PaymentHash: String = "",
    val publicPaykitBolt11ExpiresAtMillis: Long = 0,
    val quickPayIntroSeen: Boolean = false,
    val nfcIntroSeen: Boolean = false,
    val isNearbyPaymentsEnabled: Boolean = true,
    val bgPaymentsIntroSeen: Boolean = false,
    val isQuickPayEnabled: Boolean = false,
    val quickPayAmount: Int = 5,
    val quickPayDailyLimitMultiplier: Int = 5,
    /** Whether the prompt to install Bitkit on a connected watch was shown; it shows once. */
    val watchInstallPromptSeen: Boolean = false,
    val isPinEnabled: Boolean = false,
    val isBiometricEnabled: Boolean = false,
    val isPinForPaymentsEnabled: Boolean = false,
    val isDevModeEnabled: Boolean = Env.isDebug,
    val disableAllToasts: Boolean = false,
    val showWidgets: Boolean = true,
    val lastUsedTags: List<String> = emptyList(),
    val enableSwipeToHideBalance: Boolean = true,
    val hideBalance: Boolean = false,
    val hideBalanceOnOpen: Boolean = false,
    val ignoresSwitchUnitToast: Boolean = false,
    val ignoresHideBalanceToast: Boolean = false,
    val enableAutoReadClipboard: Boolean = false,
    val enableSendAmountWarning: Boolean = false,
    val backupVerified: Boolean = false,
    val notificationsGranted: Boolean = false,
    val keepBitkitActiveInBackground: Boolean = false,
    val dismissedSuggestions: List<String> = emptyList(),
    val balanceWarningIgnoredMillis: Long = 0,
    val backupWarningIgnoredMillis: Long = 0,
    val notificationsIgnoredMillis: Long = 0,
    val balanceWarningTimes: Int = 0,
    val widgetsOnboardingHintDismissed: Boolean = false,
    val coinSelectAuto: Boolean = true,
    val coinSelectPreference: CoinSelectionPreference = CoinSelectionPreference.BranchAndBound,
    val electrumServer: String = Env.electrumServerUrl,
    val rgsServerUrl: String? = Env.ldkRgsServerUrl,
    val selectedAddressType: String = DEFAULT_ADDRESS_TYPE_STRING,
    val addressTypesToMonitor: List<String> = listOf(DEFAULT_ADDRESS_TYPE_STRING),
    val pendingRestoreAddressTypePrune: Boolean = false,
    /**
     * When a seed restore began, as epoch seconds, or 0 when no restore is being suppressed.
     *
     * Suppresses the on-chain received sheet for the historical transactions the post-restore sync replays. Set as
     * the restore starts, before the node is started, because the node syncs long before the backup is read - setting
     * it on the Get Started tap left a window where replayed transactions could still raise a sheet. Doubles as the
     * cutoff for the sweep that marks those transactions seen, so a payment arriving mid-restore is not swept up with
     * them. Cleared by the first on-chain sync completion whose sweep succeeds.
     */
    val pendingRestoreActivitySeenSince: Long = 0,
    /**
     * Chain tip of the first on-chain sync after the latest seed restore, or 0 when none completed.
     *
     * Everything confirmed at or below it was already on chain when the restore scanned the wallet, so it outlives
     * [pendingRestoreActivitySeenSince]: LDK events are handled concurrently, and a later rescan replays those
     * confirmations too, so their received sheets must stay silent however late they are handled.
     */
    val restoreSyncedBlockHeight: Long = 0,
) {
    val pendingRestoreActivitySeen: Boolean get() = pendingRestoreActivitySeenSince > 0
}

data class BalanceUnitSwitch(
    val previousDisplay: PrimaryDisplay,
    val newDisplay: PrimaryDisplay,
    val selectedCurrency: String,
)

fun SettingsData.resetPin() = this.copy(
    isPinEnabled = false,
    isPinForPaymentsEnabled = false,
    isBiometricEnabled = false,
)

/** Whether payments must pass the PIN or biometric check before they are sent. */
val SettingsData.requiresPaymentAuth: Boolean
    get() = isPinEnabled && isPinForPaymentsEnabled

fun SettingsData.withIndependentPaykitSharing(): SettingsData {
    if (hasIndependentPaykitSharing) return this
    val hadPublicState = hasPublicPaykitPublicationState()
    return copy(
        hasIndependentPaykitSharing = true,
        hasConfirmedPublicPaykitEndpoints = false,
        sharesPublicPaykitEndpoints = false,
        publicPaykitCleanupPending = isPublicPaykitWithdrawalOwed,
        legacyPublicAddressQuarantinePending = legacyPublicAddressQuarantinePending || hadPublicState,
    )
}

fun SettingsData.withPublicSharingDisabledForRestore(): SettingsData {
    val migrated = withIndependentPaykitSharing()
    return migrated.copy(
        hasConfirmedPublicPaykitEndpoints = false,
        sharesPublicPaykitEndpoints = false,
        // It doesn't say whose, and another identity can sign in first.
        publicPaykitCleanupPending = false,
    )
}

fun SettingsData.withDefaultPaykitPaymentMethods() = copy(
    publicPaykitLightningEnabled = true,
    publicPaykitOnchainEnabled = true,
)

fun SettingsData.withRequiredNativeSegwitMonitoring() = copy(
    addressTypesToMonitor = (addressTypesToMonitor + DEFAULT_ADDRESS_TYPE_STRING).distinct(),
)

/**
 * Mainnet servers Bitkit used to ship as its default. Both fail TLS now (expired and self-signed certificates), so the
 * node never starts on them. A wallet carries one only because an older build or a backup stored the default of its
 * time, so they are replaced with the current default. Any other server, including a custom one, is kept.
 */
internal val RETIRED_DEFAULT_ELECTRUM_SERVERS = setOf(
    "ssl://fulcrum.bitkit.blocktank.to:8900",
    "ssl://35.187.18.233:8900",
)

/** Returns the current default for a retired default server URL, and [url] unchanged otherwise. */
fun replaceRetiredElectrumServer(url: String): String {
    if (url.trim().lowercase() !in RETIRED_DEFAULT_ELECTRUM_SERVERS) return url
    Logger.info("Replacing retired default Electrum server '$url' with the current default", context = "SettingsStore")
    return Env.electrumServerUrl
}

fun SettingsData.withRetiredElectrumServerReplaced(): SettingsData {
    val replaced = replaceRetiredElectrumServer(electrumServer)
    return if (replaced == electrumServer) this else copy(electrumServer = replaced)
}

/**
 * Whether the user stopped sharing the Paykit v0.1 payment endpoints, as 3.2 kept it, and they couldn't be removed yet.
 * While they are shared, a pending cleanup only means that they were about to change.
 */
val SettingsData.isPublicPaykitWithdrawalOwed: Boolean
    get() = publicPaykitCleanupPending && !sharesPublicPaykitEndpoints

fun SettingsData.hasPublicPaykitPublicationState(): Boolean =
    hasConfirmedPublicPaykitEndpoints ||
        sharesPublicPaykitEndpoints ||
        publicPaykitCleanupPending ||
        publicPaykitBolt11.isNotBlank() ||
        publicPaykitBolt11PaymentHash.isNotBlank() ||
        publicPaykitBolt11ExpiresAtMillis > 0L

fun SettingsData.paykitDisabled(markPublicCleanupPending: Boolean = false) = copy(
    hasConfirmedPublicPaykitEndpoints = false,
    sharesPublicPaykitEndpoints = false,
    sharesPrivatePaykitEndpoints = false,
    publicPaykitCleanupPending = publicPaykitCleanupPending || markPublicCleanupPending,
    publicPaykitBolt11 = "",
    publicPaykitBolt11PaymentHash = "",
    publicPaykitBolt11ExpiresAtMillis = 0,
)

@Serializable
enum class UsdtPreference {
    @SerialName("undecided")
    UNDECIDED,

    @SerialName("disabled")
    DISABLED,

    @SerialName("enabled")
    ENABLED,
}

val SettingsData.isUsdtEnabled: Boolean
    get() = Env.isUsdtEnabled && usdtPreference == UsdtPreference.ENABLED
