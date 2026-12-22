package to.bitkit.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import to.bitkit.data.SettingsStore
import to.bitkit.di.IoDispatcher
import to.bitkit.ext.runSuspendCatching
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.PaykitPaymentRequestTarget
import to.bitkit.models.PaykitPaymentRequestTargetsStatus
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.services.PubkyFileNotFoundError
import to.bitkit.services.PubkyService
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
    settingsStore: SettingsStore,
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

        /** How long one contact's document may take before the contact is offered unchecked. */
        private val CHECK_TIMEOUT = 10.seconds

        /** How long all the checks of a list may take together before the rest are offered unchecked. */
        private val LIST_CHECK_TIMEOUT = 5.seconds

        /** How many contacts are checked at a time. */
        private const val CHECK_CONCURRENCY = 8
    }

    @Inject
    constructor(
        pubkyRepo: PubkyRepo,
        pubkyService: PubkyService,
        settingsStore: SettingsStore,
        @IoDispatcher ioDispatcher: CoroutineDispatcher,
    ) : this(pubkyRepo, pubkyService, settingsStore, ioDispatcher, PaykitFeatureFlags.arePaymentsAvailable)

    private val json = Json { ignoreUnknownKeys = true }

    // Contacts seen with an app connected, each under its save then; the others are read again with the targets.
    private val reachable = ConcurrentHashMap<String, Long>()

    /**
     * The contacts to offer, checked again on every collection. A contact is left out only when its pubky shows no app
     * that could receive a request; one that can't be checked is offered, as sending is what decides.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val targets: Flow<PaykitPaymentRequestTargets> = combine(
        settingsStore.isPaykitSwitchOn,
        pubkyRepo.publicKey,
        pubkyRepo.contacts,
        pubkyRepo.contactsLoadVersion,
        pubkyRepo.isLoadingContacts,
    ) { isSwitchOn, publicKey, contacts, loadVersion, isLoading ->
        Saved(
            isOffered = arePaymentsAvailable && PaykitFeatureFlags.isUiEnabled(isSwitchOn),
            isSignedIn = publicKey != null,
            publicKeys = contacts.map { it.publicKey },
            areLoaded = loadVersion > 0L,
            isLoading = isLoading,
        )
    }.distinctUntilChanged().transformLatest { saved ->
        val unchecked = unchecked(saved)
        if (unchecked != null) return@transformLatest emit(unchecked)
        val keys = saved.publicKeys
        val known = keys.filter { isKnown(it, pubkyRepo.contactSave(it)) }
        if (known.size < keys.size) emit(targets(known, PaykitPaymentRequestTargetsStatus.Loading))
        emit(targets(checked(keys), PaykitPaymentRequestTargetsStatus.Loaded))
    }.flowOn(ioDispatcher)

    /** Loads the saved contacts again when they were never loaded, which retries a failed load. */
    suspend fun loadContactsIfNeeded() = withContext(ioDispatcher) {
        val isNeeded = pubkyRepo.publicKey.value != null && pubkyRepo.contactsLoadVersion.value == 0L &&
            !pubkyRepo.isLoadingContacts.value
        if (isNeeded) pubkyRepo.loadContacts()
    }

    /** Whether to offer a request to [publicKey]: a saved contact that may have an app which could receive it. */
    suspend fun canRequest(publicKey: String): Boolean = withContext(ioDispatcher) {
        val contact = pubkyRepo.contacts.value.firstOrNull { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
        contact != null && canReceive(contact.publicKey)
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
            !saved.isSignedIn -> none.copy(status = PaykitPaymentRequestTargetsStatus.Failed)
            // An identity Pubky Ring keeps has no Paykit wallet to send from.
            pubkyRepo.isRingAdoptedIdentity() -> none
            !saved.areLoaded && saved.isLoading -> none.copy(status = PaykitPaymentRequestTargetsStatus.Loading)
            !saved.areLoaded -> none.copy(status = PaykitPaymentRequestTargetsStatus.Failed)
            else -> null
        }
    }

    private suspend fun checked(publicKeys: List<String>): List<String> {
        val unreachable = ConcurrentHashMap.newKeySet<String>()
        withTimeoutOrNull(LIST_CHECK_TIMEOUT) {
            val permits = Semaphore(CHECK_CONCURRENCY)
            publicKeys.forEach { key ->
                launch { permits.withPermit { if (!canReceive(key)) unreachable.add(key) } }
            }
        }
        return publicKeys.filterNot { it in unreachable }
    }

    private suspend fun canReceive(publicKey: String): Boolean {
        val save = pubkyRepo.contactSave(publicKey)
        if (isKnown(publicKey, save)) return true
        val hasApp = withTimeoutOrNull(CHECK_TIMEOUT) { runSuspendCatching { hasApp(publicKey) } }
            ?.onFailure {
                val contact = PubkyPublicKeyFormat.redacted(publicKey)
                Logger.warn("Failed to check whether '$contact' can receive a request", it, context = TAG)
            }?.getOrNull()
        if (hasApp == true && save != null) reachable[publicKey] = save
        return hasApp != false
    }

    private fun isKnown(publicKey: String, save: Long?): Boolean = save != null && reachable[publicKey] == save

    private suspend fun hasApp(publicKey: String): Boolean {
        val key = PubkyPublicKeyFormat.normalized(publicKey) ?: return false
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
