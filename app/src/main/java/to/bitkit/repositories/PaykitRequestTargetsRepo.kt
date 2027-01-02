package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.runningReduce
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import to.bitkit.async.appScope
import to.bitkit.data.PubkyStore
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.PubkyFileNotFoundError
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.utils.Logger
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.io.encoding.Base64
import kotlin.time.Duration.Companion.seconds

/** The saved contacts a payment request or subscription can be sent to. */
@Singleton
class PaykitRequestTargetsRepo internal constructor(
    private val pubkyRepo: PubkyRepo,
    private val pubkyService: PubkyService,
    private val pubkyStore: PubkyStore,
    settingsStore: SettingsStore,
    walletService: PaykitWalletService,
    private val ioDispatcher: CoroutineDispatcher,
    private val arePaymentsAvailable: Boolean,
) {
    companion object {
        private const val TAG = "PaykitRequestTargetsRepo"

        /** The public document that lists the apps connected to a pubky. */
        const val APPS_PATH = "/pub/pubky-dispatch/v1/identity.json"

        /** Maximum accepted size of that document. */
        const val APPS_MAX_BYTES: ULong = 65_536u

        /** How the document carries its signed body. */
        private val BODY_ENCODING = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

        /** How long the look-ups of a list may take together before the contacts left are offered unchecked. */
        private val CHECK_TIMEOUT = 5.seconds

        /** How many contacts of a list are looked up at a time. */
        private const val CHECK_CONCURRENCY = 8
    }

    @Inject
    constructor(
        pubkyRepo: PubkyRepo,
        pubkyService: PubkyService,
        pubkyStore: PubkyStore,
        settingsStore: SettingsStore,
        walletService: PaykitWalletService,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(
        pubkyRepo,
        pubkyService,
        pubkyStore,
        settingsStore,
        walletService,
        ioDispatcher,
        PaykitFeatureFlags.arePaymentsAvailable,
    )

    private val scope = appScope(ioDispatcher, TAG)

    private val json = Json { ignoreUnknownKeys = true }

    // The contacts looked up since the app started, each under its save then.
    private val lookedUp = ConcurrentHashMap<String, Long>()

    // Also while the wallet, which holds them, opens for the first time. That one couldn't be opened stands while it is
    // tried again.
    private val isReadingContacts = combine(
        pubkyRepo.isLoadingContacts,
        walletService.startsInProgress,
        walletService.mayOpenLater,
    ) { isLoading, starts, isUnreached -> isLoading || starts > 0 && !isUnreached }

    /**
     * The contacts to offer. Those that had an app at their last look-up come at once and are looked up again once per
     * start of the app, the others on every collection. A contact is left out only when its pubky shows no app that
     * could receive a request; one that can't be checked is offered, as sending is what decides. The contacts already
     * offered keep their place when others follow.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val targets: Flow<PaykitPaymentRequestTargets> = combine(
        settingsStore.isPaykitSwitchOn,
        pubkyRepo.publicKey,
        pubkyRepo.contacts,
        pubkyRepo.contactsLoadVersion,
        isReadingContacts,
    ) { isSwitchOn, publicKey, contacts, loadVersion, isLoading ->
        Saved(
            isOffered = arePaymentsAvailable && PaykitFeatureFlags.isUiEnabled(isSwitchOn),
            isSignedIn = publicKey != null,
            publicKeys = contacts.map { it.publicKey },
            areLoaded = loadVersion > 0L,
            isLoading = isLoading && loadVersion == 0L,
        )
    }.distinctUntilChanged().transformLatest { saved ->
        val unchecked = unchecked(saved)
        if (unchecked != null) return@transformLatest emit(unchecked)
        val keys = saved.publicKeys
        val known = withKnownApp(keys)
        if (known.size < keys.size) emit(targets(known, PaykitPaymentRequestTargetsStatus.Loading))
        coroutineScope {
            val outdated = async { withoutApp(known.filterNot(::isLookedUp)) }
            val offered = keys - withoutApp(keys - known)
            emit(targets(offered, PaykitPaymentRequestTargetsStatus.Loaded))
            val left = offered - outdated.await()
            if (left != offered) emit(targets(left, PaykitPaymentRequestTargetsStatus.Loaded))
        }
    }.runningReduce { shown, next -> next.inPlacesOf(shown) }.flowOn(ioDispatcher)

    /** Loads the saved contacts again when they were never loaded, which retries a failed load. */
    suspend fun loadContactsIfNeeded() = withContext(ioDispatcher) {
        val isNeeded = pubkyRepo.publicKey.value != null && pubkyRepo.contactsLoadVersion.value == 0L &&
            !pubkyRepo.isLoadingContacts.value
        if (isNeeded) pubkyRepo.loadContacts()
    }

    /** Whether to offer a request to [publicKey]: a saved contact that may have an app which could receive it. */
    suspend fun canRequest(publicKey: String): Boolean = withContext(ioDispatcher) {
        val contact = pubkyRepo.contacts.value.firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
        if (contact == null) return@withContext false
        val key = listOf(contact.publicKey)
        if (withKnownApp(key).isEmpty()) return@withContext withoutApp(key).isEmpty()
        // Offered at once, what the look-up shows counts from the next time on.
        if (!isLookedUp(contact.publicKey)) scope.launch { withoutApp(key) }
        true
    }

    private fun targets(publicKeys: List<String>, status: PaykitPaymentRequestTargetsStatus) =
        PaykitPaymentRequestTargets(publicKeys.map(::PaykitPaymentRequestTarget), status)

    // What is known without checking a contact, null when there are contacts to check.
    private suspend fun unchecked(saved: Saved): PaykitPaymentRequestTargets? {
        val none = PaykitPaymentRequestTargets(emptyList(), PaykitPaymentRequestTargetsStatus.Loaded)
        return when {
            !saved.isOffered -> none
            // A stored profile whose session isn't restored has contacts that can't be checked yet.
            !saved.isSignedIn && !pubkyRepo.hasIdentity() -> none
            !saved.areLoaded && saved.isLoading -> none.copy(status = PaykitPaymentRequestTargetsStatus.Loading)
            !saved.isSignedIn || !saved.areLoaded -> none.copy(status = PaykitPaymentRequestTargetsStatus.Failed)
            else -> null
        }
    }

    private fun PaykitPaymentRequestTargets.inPlacesOf(shown: PaykitPaymentRequestTargets) =
        copy(targets = shown.targets.intersect(targets.toSet()).union(targets).toList())

    // Those of [publicKeys] that had an app at their last look-up. One looked up since the app started counts only as
    // the same save, which a contact removed and saved again isn't.
    private suspend fun withKnownApp(publicKeys: List<String>): List<String> {
        val signIn = pubkyRepo.currentSignIn() ?: return emptyList()
        val known = runSuspendCatching { pubkyStore.data.first().contactsWithApp[signIn.identity()] }
            .onFailure { Logger.warn("Failed to read which contacts have an app", it, context = TAG) }
            .getOrNull().orEmpty()
        return publicKeys.filter { it in known && (lookedUp[it] == null || isLookedUp(it)) }
    }

    private fun isLookedUp(publicKey: String): Boolean =
        lookedUp[publicKey].let { it != null && it == pubkyRepo.contactSave(publicKey) }

    // Looks [publicKeys] up and returns those that show no app. What they show is remembered, also when this is
    // cancelled on the way. A look-up without an answer changes nothing.
    private suspend fun withoutApp(publicKeys: List<String>): Set<String> {
        val signIn = pubkyRepo.currentSignIn()
        if (signIn == null || publicKeys.isEmpty()) return emptySet()
        val saves = publicKeys.associateWith { pubkyRepo.contactSave(it) }
        val begun = ConcurrentHashMap.newKeySet<String>()
        val hasApp = ConcurrentHashMap<String, Boolean>()
        try {
            withTimeoutOrNull(CHECK_TIMEOUT) {
                val permits = Semaphore(CHECK_CONCURRENCY)
                publicKeys.forEach { key ->
                    launch {
                        permits.withPermit {
                            begun.add(key)
                            hasAppOrNull(key)?.let { hasApp[key] = it }
                        }
                    }
                }
            }
            // Not after a sign-out, or of a contact removed meanwhile: saved again, it may have been looked up since.
            val current = begun.filter { pubkyRepo.isCurrent(signIn) && pubkyRepo.contactSave(it) == saves[it] }
            current.forEach { key -> saves[key]?.let { lookedUp[key] = it } }
        } finally {
            withContext(NonCancellable) { remember(signIn, saves, hasApp) }
        }
        return hasApp.filterValues { !it }.keys
    }

    private suspend fun remember(signIn: PubkySignIn, saves: Map<String, Long?>, hasApp: Map<String, Boolean>) {
        if (hasApp.isEmpty()) return
        runSuspendCatching {
            pubkyStore.update { data ->
                // Checked as the store applies the write: a sign-out ends the sign-in before it resets the store.
                if (!pubkyRepo.isCurrent(signIn)) return@update data
                val (with, without) = hasApp.keys.filter { pubkyRepo.contactSave(it) == saves[it] }
                    .partition { hasApp[it] == true }
                val identity = signIn.identity()
                val contacts = data.contactsWithApp[identity].orEmpty() + with - without.toSet()
                val saved = contacts.filterTo(mutableSetOf()) { pubkyRepo.contactSave(it) != null }
                data.copy(contactsWithApp = data.contactsWithApp + (identity to saved))
            }
        }.onFailure { Logger.warn("Failed to remember which contacts have an app", it, context = TAG) }
    }

    private fun PubkySignIn.identity() = PubkyPublicKeyFormat.canonicalizedStored(publicKey) ?: publicKey

    private suspend fun hasAppOrNull(publicKey: String): Boolean? = runSuspendCatching { hasApp(publicKey) }
        .onFailure {
            val contact = PubkyPublicKeyFormat.redacted(publicKey)
            Logger.warn("Failed to check whether '$contact' can receive a request", it, context = TAG)
        }.getOrNull()

    private suspend fun hasApp(publicKey: String): Boolean {
        val key = PubkyPublicKeyFormat.normalizedStored(publicKey) ?: return false
        val bytes = runSuspendCatching {
            pubkyService.fetchFile("pubky://${key.removePrefix("pubky")}$APPS_PATH", APPS_MAX_BYTES)
        }.getOrElse { if (it is PubkyFileNotFoundError) return false else throw it }
        val body = json.decodeFromString<SignedDocument>(bytes.decodeToString()).body
        return json.decodeFromString<ConnectedApps>(BODY_ENCODING.decode(body).decodeToString()).apps.isNotEmpty()
    }

    private data class Saved(
        val isOffered: Boolean,
        val isSignedIn: Boolean,
        val publicKeys: List<String>,
        val areLoaded: Boolean,
        val isLoading: Boolean,
    )

    /** The signature isn't checked: this only decides whom to offer, and sending checks it. */
    @Serializable
    private data class SignedDocument(val body: String)

    @Serializable
    private data class ConnectedApps(val apps: List<JsonElement>)
}

/** The contacts a request can be sent to, and whether that is known yet. */
data class PaykitPaymentRequestTargets(
    val targets: List<PaykitPaymentRequestTarget>,
    val status: PaykitPaymentRequestTargetsStatus,
)
