package to.bitkit.repositories

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.annotation.VisibleForTesting
import androidx.core.graphics.scale
import coil3.ImageLoader
import com.synonym.bitkitcore.PubkyProfileSnapshot
import com.synonym.bitkitcore.PubkyProfileUpdate
import com.synonym.paykit.AppRequestView
import dagger.Lazy
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.post
import kotlinx.collections.immutable.ImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import to.bitkit.async.appScope
import to.bitkit.data.ContactPhotos
import to.bitkit.data.PUBKY_IMAGE_MAX_BYTES
import to.bitkit.data.ProfileRemovalPending
import to.bitkit.data.ProfileRemovalStore
import to.bitkit.data.PubkyCachedProfile
import to.bitkit.data.PubkyImageCacheEpoch
import to.bitkit.data.PubkyStore
import to.bitkit.data.PubkyStoreData
import to.bitkit.data.RingContact
import to.bitkit.data.SettingsStore
import to.bitkit.data.backup.VssBackupClient
import to.bitkit.data.backup.ensureSetupForUpload
import to.bitkit.data.isPublicPaykitWithdrawalOwed
import to.bitkit.data.keychain.Keychain
import to.bitkit.data.sharedpubky.SharedPubkyClient
import to.bitkit.data.sharedpubky.SharedPubkyContract
import to.bitkit.di.IoDispatcher
import to.bitkit.di.json
import to.bitkit.env.Env
import to.bitkit.ext.awaitWipeDrain
import to.bitkit.ext.isPubkyConcurrentUpdate
import to.bitkit.ext.isPubkyConnectionFailure
import to.bitkit.ext.isPubkyIdentityError
import to.bitkit.ext.isPubkyProfileIdentityChanged
import to.bitkit.ext.isPubkySessionRefused
import to.bitkit.ext.isPubkySessionUnauthorized
import to.bitkit.ext.isPubkyTemporarilyUnavailable
import to.bitkit.ext.isPubkyWriteNotSent
import to.bitkit.ext.isTemporaryPubkyRestoreFailure
import to.bitkit.ext.nowMs
import to.bitkit.ext.runSuspendCatching
import to.bitkit.ext.withWipeLock
import to.bitkit.flags.PaykitFeatureFlags
import to.bitkit.models.BackupCategory
import to.bitkit.models.HomegateResponse
import to.bitkit.models.MetadataBackupV1
import to.bitkit.models.PUBKY_APP_LINK_TITLE_MAX_LENGTH
import to.bitkit.models.PUBKY_APP_LINK_URL_MAX_LENGTH
import to.bitkit.models.PubkyAuthRequest
import to.bitkit.models.PubkyAuthRequestError
import to.bitkit.models.PubkyContactEdit
import to.bitkit.models.PubkyContactEdits
import to.bitkit.models.PubkyModerationBot
import to.bitkit.models.PubkyProfile
import to.bitkit.models.PubkyProfileData
import to.bitkit.models.PubkyProfileLink
import to.bitkit.models.PubkyPublicKeyFormat
import to.bitkit.models.PubkySessionBackupKind
import to.bitkit.models.PubkySessionBackupV1
import to.bitkit.models.UNKNOWN_EDIT_IDENTITY
import to.bitkit.models.isSocialV1WebUri
import to.bitkit.models.mergedWith
import to.bitkit.models.singleLine
import to.bitkit.models.takeCodePoints
import to.bitkit.models.toPubkyAppLinkUrl
import to.bitkit.services.PubkyProfileIdentityChangedError
import to.bitkit.services.PubkyService
import to.bitkit.services.paykit.LegacyPaykitPayment
import to.bitkit.services.paykit.PaykitRequestsError
import to.bitkit.services.paykit.PaykitRingShopAnswer
import to.bitkit.services.paykit.PaykitRingShopApproval
import to.bitkit.services.paykit.PaykitWalletClosedError
import to.bitkit.services.paykit.PaykitWalletService
import to.bitkit.services.paykit.RingApproval
import to.bitkit.services.paykit.RingApprovalUnanswered
import to.bitkit.services.paykit.mayHaveApplied
import to.bitkit.utils.AppError
import to.bitkit.utils.Logger
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.min
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import com.synonym.bitkitcore.PubkyProfileLink as CorePubkyProfileLink

/**
 * One sign-in of a Pubky identity. Work the user starts in it, such as a profile edit, checks [PubkyRepo.isCurrent]
 * before it writes, so it stops once that identity signs out or the next sign-in starts. Every sign-in starts a new
 * one, even when it signs in the same identity again. A Ring identity is adopted only with no identity in the app, so
 * its sign-in follows none. Restoring or refreshing the session of the identity already signed in keeps it. It holds no
 * secret.
 */
class PubkySignIn internal constructor(val publicKey: String, internal val generation: Long) {
    override fun equals(other: Any?): Boolean =
        other is PubkySignIn && other.publicKey == publicKey && other.generation == generation

    override fun hashCode(): Int = 31 * publicKey.hashCode() + generation.hashCode()
}

enum class ProfileDeletion { COMPLETE, ADDRESSES_UNCONFIRMED }

/** The deleted contacts alone of a stored `MetadataBackupV1`. */
@Serializable
private data class StoredDeletedContacts(val pubkyDeletedContacts: Map<String, Set<String>>? = null)

sealed class PubkyContactError(message: String, cause: Throwable? = null) : AppError(message, cause) {
    data object AlreadyExists : PubkyContactError("Contact already exists")
    data object CannotAddSelf : PubkyContactError("Cannot add your own pubky as a contact")
    data object InvalidFormat : PubkyContactError("Invalid pubky key format")
    data object SignInChanged : PubkyContactError("Pubky sign-in changed while saving the contact")
    data object NotSaved : PubkyContactError("Contact is no longer saved")

    /** A subscription still runs; [endsAt] is when the last one ends, null unless each has an end date. */
    data class ActiveSubscription(val endsAt: Instant? = null) :
        PubkyContactError("An active subscription needs the contact")

    /** Subscriptions still run that deleting the profile would end, which the user wasn't told. */
    data object SubscriptionsToEnd : PubkyContactError("The profile has active subscriptions")

    /**
     * Paykit's server gave no answer so far, or nothing tells whether the wallet made the change. It goes on, Paykit
     * sends it later, or it is made already, so it may go through.
     */
    class Unconfirmed(cause: Throwable? = null) :
        PubkyContactError("Paykit hasn't confirmed the change of the contact", cause)
}

private fun Throwable.hasCause(error: AppError): Boolean =
    generateSequence(this) { it.cause }.any { it == error }

data object PubkyAlreadySignedInError : AppError("Already signed in")

data object PubkyIdentityUnavailableError : AppError("Pubky identity is not available yet")

/** Pubky Ring manages the identity and Bitkit has no session of it left, so only Ring can sign it in again. */
data object PubkySignInEndedError : AppError("Pubky Ring has to approve Bitkit again")

/**
 * The profile an edit starts from and the pubky.app revision it was read at; null when none exists yet. [tagsUnread] is
 * set when Bitkit's profile copy could not be read, so the profile's tags are not the stored ones and a save keeps
 * those. [signIn] is the sign-in it was read under, which its save belongs to; none when nobody was signed in.
 * [keepsDeletion] is set for a save that never creates a profile again whose deletion is still open, as for a tag.
 * [triedTags] are those the edit's failed saves added or removed, which can be stored all the same.
 * [deletionGeneration] is the one its save began at: a profile deletion sent since keeps it from writing anything.
 */
data class ProfileEditBase(
    val profile: PubkyProfile?,
    val revision: String?,
    val tagsUnread: Boolean = false,
    val signIn: PubkySignIn? = null,
    val keepsDeletion: Boolean = false,
    val triedTags: Set<String> = emptySet(),
    val deletionGeneration: Long = 0L,
)

/** The pubky.app profile changed since Bitkit loaded it, so the save was not applied. */
class PubkyProfileChangedError(cause: Throwable) : AppError("Profile changed in pubky.app", cause = cause)

/** The other fields were saved and [base] is where a retry starts from, but the tag change was not. */
class PubkyProfileTagsNotSavedError(val base: ProfileEditBase, cause: Throwable? = null) :
    AppError("Profile tags were not saved", cause = cause)

/** A tag was not saved, as it would create the profile again that the user wanted deleted. */
data object PubkyProfileDeletionOpenError : AppError("The profile's deletion is still open")

/** [stored], where the tags a form changed since it [opened], also with a save that failed, are as it has them now. */
internal fun mergedTags(
    stored: List<String>,
    opened: List<String>,
    tried: Set<String>,
    form: List<String>,
): List<String> {
    val changed = tried + changedTags(opened, form)
    return stored.filter { it !in changed } + form.filter { it in changed }
}

private fun changedTags(opened: List<String>, form: List<String>): Set<String> =
    (opened union form).filterTo(mutableSetOf()) { tag -> opened.count { it == tag } != form.count { it == tag } }

private class PubkyProfileNotFoundError : AppError("Profile not found")

private sealed interface DeletionMark {
    val signIn: PubkySignIn?

    /**
     * A delete can take effect even when the homeserver's reply never arrives, so it is recorded before its request.
     * One of an identity of Pubky Ring has no record.
     */
    data class Deleting(override val signIn: PubkySignIn, val deletion: DeletionProgress) : DeletionMark

    /** The profile of [signIn] is gone: its public endpoints stop. */
    data class Deleted(override val signIn: PubkySignIn) : DeletionMark

    /** A live profile read or written for [signIn] since [deletionAtStart]: what a deletion stopped is shared again. */
    data class Live(override val signIn: PubkySignIn, val deletionAtStart: Long) : DeletionMark

    /**
     * A profile created for [signIn]: its public endpoints resume, whether a deletion was recorded or not, unless one
     * went out since it was published, after [deletionsSent].
     */
    data class Created(override val signIn: PubkySignIn, val deletionsSent: Long) : DeletionMark

    /**
     * A [deletion] of [signIn] that failed. If it left the profile, its public endpoints resume, and a removal it noted
     * ends, as does the record it made. While another deletion of [signIn] goes on, that one takes this over.
     */
    data class Kept(override val signIn: PubkySignIn, val deletion: DeletionProgress) : DeletionMark

    /** A teardown: the identity after it starts with no record. */
    data object TornDown : DeletionMark {
        override val signIn: PubkySignIn? = null
    }
}

// How far a profile deletion got. One refused before it withdrew the public endpoints has none to publish again.
private class DeletionProgress {
    @Volatile
    var mayBeDeleted = false

    @Volatile
    var hasWithdrawn = false

    /** Whether the removal of the Paykit v0.1 endpoints is owed since this deletion only. */
    @Volatile
    var hasNotedRemoval = false

    @Volatile
    var isRings = false

    /** The deletion generation this deletion made the record at; none where an earlier one may have made it. */
    @Volatile
    var recordedAt: Long? = null

    val isOnlyWithdrawn: Boolean get() = (recordedAt != null || hasWithdrawn) && !mayBeDeleted

    fun takeOver(other: DeletionProgress) {
        if (other.hasWithdrawn) hasWithdrawn = true
        if (other.hasNotedRemoval) hasNotedRemoval = true
        recordedAt = recordedAt ?: other.recordedAt
    }
}

private class LoadedProfile(
    val profile: PubkyProfile,
    val revision: String?,
    val tagsUnread: Boolean,
    // No copy, also when looked for again after a profile this phone had not seen. Only an edit goes by it.
    val isCopyUnseen: Boolean = false,
)

private class SavedProfile(
    val profile: PubkyProfile,
    val revision: String,
    val isNew: Boolean,
    var tagsUnread: Boolean?,
    val tagsReadEpoch: Long?,
    val tagError: Throwable?,
    /** The deletions sent for its pubky before it was published. */
    val deletionsSent: Long,
    /** Bitkit's copy of a profile saved before its sign-in began, which is written once it did. */
    val owedCopy: PubkyProfileData? = null,
    /** The write of Bitkit's copy that the save didn't wait for. */
    val laterCopy: Deferred<CopyWrite>? = null,
)

/** A write of Bitkit's profile copy: the tags it writes, and whether it was sent, as a failed one can be stored. */
private class CopyWrite(
    val tags: List<String>,
    val error: Throwable? = null,
    val isSent: Boolean = false,
    /** The write itself, where the save doesn't wait for it. */
    val later: Deferred<CopyWrite>? = null,
)

/** An identity's creation once its sign-in has begun, for [PubkyRepo.createIdentity] to finish however it ended. */
private class IdentityCreation {
    var signIn: PubkySignIn? = null

    /** Bitkit's copy without the photo that is to follow, written only if that one doesn't. */
    var copyWithoutPhoto: PubkyProfileData? = null

    /** The note that this creation's copy is missing, if it is. */
    var missingCopy: MissingCopy? = null
}

/** A new [profile] as it was saved, until a copy of it was written, and the copy it was [restored] from, if any. */
private class MissingCopy(val profile: PubkyProfileData, val restored: PubkyProfileData?) {
    /** Whether the creation is done with writing it, so it only comes with a later load or save. */
    @Volatile
    var isTried = false

    fun isMissingIn(stored: PubkyProfileData?) = stored == null || stored == restored
}

private class StoredCopy(val tags: List<String>?, val image: String?)

private class FittedProfile(val name: String, val bio: String, val links: List<PubkyProfileLink>)

private class RestoreBase(
    val publicKey: String,
    val profile: PubkyProfile,
    val revision: String?,
    val tagsUnread: Boolean = false,
    /** Bitkit's copy, where the form was filled from that alone. */
    val copy: PubkyProfileData? = null,
)

/** Whether a Pubky identity is ready to use once restores already under way have finished. */
enum class PubkyIdentityReadiness {
    /** A session is active. */
    Ready,

    /** No identity is saved on this device. */
    Missing,

    /** An identity is saved, or could not be checked, but its session could not be restored yet. */
    Unavailable,
}

@Singleton
class PubkyRepo @Inject constructor(
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    private val pubkyService: PubkyService,
    private val keychain: Keychain,
    private val sharedPubkyClient: SharedPubkyClient,
    private val imageLoader: ImageLoader,
    private val imageCacheEpoch: PubkyImageCacheEpoch,
    private val pubkyStore: PubkyStore,
    private val settingsStore: SettingsStore,
    private val httpClient: HttpClient,
    private val paykitWalletService: PaykitWalletService,
    private val clock: Clock,
    private val profileRemovalStore: ProfileRemovalStore,
    private val vssBackupClient: VssBackupClient,
    private val paykitLegacyImport: PaykitLegacyImport,
    private val backupRepo: Lazy<BackupRepo>,
) {
    companion object {
        private const val TAG = "PubkyRepo"
        private const val PUBKY_PREFIX = "pubky"
        private const val PUBKY_SCHEME = "pubky://"
        private const val AVATAR_MAX_SIZE = 400
        private const val AVATAR_QUALITY = 80

        /** The deletion generation each sign-in begins with. */
        private const val NO_DELETION_SENT = 0L

        /** How long a contact profile resolved in this session is shown without being looked up again. */
        internal val CONTACT_PROFILE_FRESHNESS = 10.minutes

        /** Longest one profile read may run when many are looked up, as for the import preview. */
        internal val BULK_PROFILE_LOOKUP_TIMEOUT = 10.seconds

        /** Most profiles read at once when many are looked up. */
        private const val BULK_PROFILE_LOOKUPS = 6

        /** Most contacts a background refresh looks up at once, which leaves room for what the user opens. */
        internal const val CONTACT_REFRESH_LOOKUPS = 4

        /** Longest a profile deletion waits for the wallet holding the identity's contacts to open, then for them. */
        internal val CONTACTS_WALLET_OPEN_TIMEOUT = 30.seconds

        /** Shortest time between two contact list updates of a background profile refresh. */
        internal val CONTACT_REFRESH_BATCH_WINDOW = 300.milliseconds

        /** Maximum automatic restore attempts during one foreground recovery window. */
        private const val DEFERRED_RESTORE_ATTEMPTS = 8

        /** Delay after a deferred restore before another attempt may begin. */
        private val DEFERRED_RESTORE_INTERVAL = 5.seconds

        /** Delay before the first of those attempts, as what defers a restore is often gone within a second. */
        private val DEFERRED_RESTORE_FIRST_DELAY = 1.seconds

        /** Longest a sign-out waits for the network, all in all, before it ends on this phone alone. */
        private val SIGN_OUT_NETWORK_TIMEOUT = 5.seconds

        /** Longest the wallet waits for a new profile's copy and the removal of its Paykit v0.1 endpoints. */
        private val NEW_PROFILE_COPY_TIMEOUT = 30.seconds

        /** Longest a sign-out waits for the last backup of the Paykit store. */
        private val LAST_STORE_BACKUP_TIMEOUT = 3.seconds

        /** How long a profile deletion waits for the Paykit app to leave and its store to go. */
        private val LEAVE_PAYKIT_TIMEOUT = 15.seconds

        /** The part of it that the end of the session on the homeserver has for itself. */
        private val SIGN_OUT_REVOKE_TIMEOUT = 2.seconds

        // pubky.app profile limits (pubky-app-specs), applied to a profile written without a base.
        private const val PUBKY_APP_NAME_MAX_LENGTH = 50
        private const val PUBKY_APP_BIO_MAX_LENGTH = 160
        private const val PUBKY_APP_LINKS_MAX_COUNT = 5
    }

    private val scope = appScope(ioDispatcher, TAG)
    private val serviceInitializeMutex = Mutex()
    private val initializeMutex = Mutex()

    // Every identity change is admitted here, so a wallet wipe waits for those under way and refuses new ones.
    private val identityOperations = PubkyIdentityOperations(
        beforeTransition = ::requireNoPendingWipe,
        afterInterruptedRestore = { scope.launch { resumeInterruptedRestore() } },
    )

    // Set through a Ring adoption, its rollback included, so nothing outside it acts on its sign-in meanwhile.
    private val isAdoptingRingIdentity = MutableStateFlow(false)
    private val deferredRestoreMutex = Mutex()
    private var deferredRestoreGeneration: Long? = null
    private val completedRestoreVersion = AtomicLong()
    private var completedRestoreSignInGeneration = -1L

    // Once per start of the app, sign-in and tap on "Try Again", see [PubkyService.isGrantOver].
    private val hasAskedForRevocation = AtomicBoolean()
    private val loadProfileMutex = Mutex()
    private val completedProfileLoadVersion = AtomicLong()
    private var completedProfileSignInGeneration = -1L
    private var completedProfileWriteGeneration = -1L
    private val completedProfileRetryVersion = AtomicLong()
    private var completedProfileRetrySignInGeneration = -1L
    private var completedProfileRetryWriteGeneration = -1L
    private val pendingProfileRetrySignIn = MutableStateFlow<PubkySignIn?>(null)
    private val loadContactsMutex = Mutex()
    private var contactRefresh: Pair<PubkySignIn, Deferred<Boolean>>? = null
    private var contactRefreshWaiters = 0
    private val contactsLock = Any()

    // An edit and a removal of contacts run one at a time, so an edit never writes back a removed contact's override.
    private val contactWriteMutex = Mutex()
    private val ringContactsMoveMutex = Mutex()
    private var contactsRevision = 0L
    private val sessionContactProfiles = mutableMapOf<String, SessionContactProfile>()
    private var sessionContactProfilesOwner: String? = null
    private var contactProfileRefresh: ContactProfileRefresh? = null
    private val contactScreenLookups = mutableMapOf<String, Pair<PubkySignIn, Job>>()
    private val adoptedSourceCheckMutex = Mutex()
    private val profileWriteGeneration = AtomicLong(0L)
    private val profileStateLock = Any()

    // By pubky, so a write that hangs holds up nothing of another one that signs in meanwhile.
    private val profileWrites = ConcurrentHashMap<String, ProfileWrites>()

    // Moved on per sign-in, so a deletion refuses only the loads and saves of the sign-in it deletes.
    private val profileDeletionGenerations = mutableMapOf<PubkySignIn?, Long>()

    // Held by each write of the profile deletion record; a teardown waits for it before it starts.
    private val deletionMarkMutex = Mutex()

    // Under that lock: the deletions that recorded theirs and haven't ended, which count on the record until then.
    private val recordedDeletions = mutableMapOf<DeletionProgress, PubkySignIn>()

    // Moved on when a save starts and when it ends. A load writes Bitkit's profile copy back only when no save runs and
    // none ran since it read the copy, so it never writes back tags a save replaced.
    private val profileSaveEpoch = AtomicLong(0L)
    private val profileSavesRunning = AtomicInteger(0)

    /** Revision of the loaded pubky.app profile, which a save must still match; null when none exists. */
    private val ownProfileRevision = MutableStateFlow<String?>(null)

    /** Whether the loaded profile is on pubky.app, rather than only Bitkit's copy of it. */
    val isProfileOnPubkyApp: Flow<Boolean> = ownProfileRevision.map { it != null }.distinctUntilChanged()

    /** Whether the shown tags may omit tags from Bitkit's profile copy. */
    @Volatile
    private var tagsUnavailable = false
    private var isCopyUnseen = false

    /** Whether the own profile is shown without all its tags, so it has to be loaded again. */
    val isMissingTags: Boolean get() = tagsUnavailable

    // Moved on each time a load sets tagsUnavailable, so a save clears it only if no load set it since the save began.
    private val tagsReadEpoch = AtomicLong(0L)

    @Volatile
    private var restoreBase: RestoreBase? = null
    private val signInGeneration = AtomicLong(0L)

    // Teardowns running, so a write failing during one reads as its end; one can run inside another.
    private val teardowns = AtomicInteger(0)

    /** Whether an identity signs out, from before its store's last backup on. Until it ends no wallet opens. */
    @Volatile
    var isSigningOut = false
        private set

    // Sign-ins whose profile deletion is under way: a contact written meanwhile would outlive the deleted profile.
    private val profileDeletions = MutableStateFlow<List<PubkySignIn?>>(emptyList())
    private val storedIdentityRevision = AtomicLong(0L)
    private val readOnlyProfileGeneration = AtomicLong(0L)
    private val readOnlyProfileLock = Any()
    private var isServiceInitialized = false

    private val _profile = MutableStateFlow<PubkyProfile?>(null)
    val profile: StateFlow<PubkyProfile?> = _profile.asStateFlow()

    private val _readOnlyProfile = MutableStateFlow<PubkyProfile?>(null)

    /** Public display data for the saved key, not an authenticated session or permission to edit. */
    val readOnlyProfile: StateFlow<PubkyProfile?> = _readOnlyProfile.asStateFlow()

    private val _publicKey = MutableStateFlow<String?>(null)
    val publicKey: StateFlow<String?> = _publicKey.asStateFlow()

    private val _signIn = MutableStateFlow<PubkySignIn?>(null)

    /** Each sign-in as it starts, a new value even for the same identity, or null once signed out. */
    val signIn: StateFlow<PubkySignIn?> = _signIn.asStateFlow()

    /**
     * Whether a deletion of the signed-in profile began and no live profile was read or saved since; also true while
     * that can't be read.
     */
    val isProfileDeletionOpen: Flow<Boolean>
        get() = combine(publicKey, settingsStore.deletedPubkyProfile) { key, deleted -> key != null && key == deleted }
            .catch {
                Logger.warn("Failed to read whether a profile deletion is open", it, context = TAG)
                emit(true)
            }
            .distinctUntilChanged()

    // The sign-in whose new profile lacks its photo or Bitkit's copy, or whose Paykit v0.1 endpoints nobody tried to
    // remove yet. Extending the session can replace the one these are written with, so that waits. It is here before
    // that sign-in shows, and goes with it.
    private val unfinishedCreation = MutableStateFlow<PubkySignIn?>(null)

    private val _awaitsSession = MutableStateFlow(true)

    /**
     * Whether the session saved here is still to be restored: from the launch until the homeserver answers, so for as
     * long as there is no connection. False once an identity is signed in, or none can be without the user.
     */
    val awaitsSession: StateFlow<Boolean> = _awaitsSession.asStateFlow()

    private val _contacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
    val contacts: StateFlow<List<PubkyProfile>> = _contacts.asStateFlow()

    private val _lastSeenContacts = MutableStateFlow<List<PubkyProfile>>(emptyList())

    // Counted up with each contact that comes to the list, so one removed and saved again gets another number.
    private var contactSaves = emptyMap<String, Long>()
    private var lastContactSave = 0L

    private val _contactsLoadVersion = MutableStateFlow(0L)
    val contactsLoadVersion: StateFlow<Long> = _contactsLoadVersion.asStateFlow()

    /**
     * The [contacts], and until they are loaded those last seen of the identity whose wallet is open, also before its
     * sign-in: for what only names them, as the payment requests do.
     */
    val namedContacts: StateFlow<List<PubkyProfile>> =
        combine(_contacts, _contactsLoadVersion, _lastSeenContacts) { contacts, version, lastSeen ->
            if (version == 0L && contacts.isEmpty()) lastSeen else contacts
        }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val _contactsLoadCompletionVersion = MutableStateFlow(0L)
    val contactsLoadCompletionVersion: StateFlow<Long> = _contactsLoadCompletionVersion.asStateFlow()

    private val _isLoadingContacts = MutableStateFlow(false)
    val isLoadingContacts: StateFlow<Boolean> = _isLoadingContacts.asStateFlow()

    private val _pendingImportProfile = MutableStateFlow<PubkyProfile?>(null)
    val pendingImportProfile: StateFlow<PubkyProfile?> = _pendingImportProfile.asStateFlow()

    private val _pendingImportContacts = MutableStateFlow<List<PubkyProfile>>(emptyList())
    val pendingImportContacts: StateFlow<List<PubkyProfile>> = _pendingImportContacts.asStateFlow()

    // The look-ups of the follows [prepareImport] found, for as long as these are pending. Used under [contactsLock].
    private var followLookups: Job? = null

    // What they found since the pending import last showed it, see [showFoundFollows].
    private val foundFollows = mutableMapOf<String, PubkyProfile>()

    private val activeContactImports = MutableStateFlow(0)
    val isImportingContacts: StateFlow<Boolean> = activeContactImports.map { it > 0 }
        .stateIn(scope, SharingStarted.Eagerly, false)

    private val _contactImportVersion = MutableStateFlow(0L)
    val contactImportVersion: StateFlow<Long> = _contactImportVersion.asStateFlow()

    private val _contactImportFailure = MutableStateFlow<Throwable?>(null)
    val contactImportFailure: StateFlow<Throwable?> = _contactImportFailure.asStateFlow()

    private val _isLoadingProfile = MutableStateFlow(false)
    val isLoadingProfile: StateFlow<Boolean> = _isLoadingProfile.asStateFlow()

    private val _isRestoringSession = MutableStateFlow(true)
    val isRestoringSession: StateFlow<Boolean> = _isRestoringSession.asStateFlow()

    private val _sessionRestorationFailed = MutableStateFlow(false)
    val sessionRestorationFailed: StateFlow<Boolean> = _sessionRestorationFailed.asStateFlow()

    private val _adoptedSourceLost = MutableStateFlow(false)
    val adoptedSourceLost: StateFlow<Boolean> = _adoptedSourceLost.asStateFlow()

    private val _ringReturns = MutableSharedFlow<Unit>()

    /** Emits each time Pubky Ring returned, once its sign-in took the link. */
    val ringReturns: SharedFlow<Unit> = _ringReturns.asSharedFlow()

    private val _backupStateVersion = MutableStateFlow(0L)
    val backupStateVersion: StateFlow<Long> = _backupStateVersion.asStateFlow()

    private val _identityRefreshVersion = MutableStateFlow(0L)
    val identityRefreshVersion: StateFlow<Long> = _identityRefreshVersion.asStateFlow()

    val isAuthenticated: StateFlow<Boolean> = _publicKey.map { it != null }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val identityExists: StateFlow<Boolean?> = combine(
        _publicKey,
        _backupStateVersion,
        _identityRefreshVersion,
    ) { _, _, _ ->
        runSuspendCatching { hasIdentity() }
            .onFailure { Logger.warn("Failed to check saved identity", it, context = TAG) }
            .getOrDefault(true)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    // A confirmed absence hides this sign-in's preview immediately while the store clear lands; a failed lookup without
    // a confirmed absence leaves the cached preview available while offline.
    private val missingProfile = MutableStateFlow<PubkySignIn?>(null)
    private val visibleProfileCache = combine(
        pubkyStore.data,
        signIn,
        missingProfile,
    ) { data, current, missing ->
        val cacheOwner = data.cachedProfileOwner ?: data.ownerPublicKey
        val confirmedMissing = missing != null &&
            missing == current &&
            (cacheOwner == null || PubkyPublicKeyFormat.matches(cacheOwner, missing.publicKey))
        data.takeUnless { confirmedMissing }
    }

    private val currentOwnerProfileCache = combine(visibleProfileCache, signIn) { data, current ->
        data?.takeIf {
            val activeOwner = current?.publicKey ?: it.ownerPublicKey
            val cacheOwner = it.cachedProfileOwner ?: it.ownerPublicKey
            activeOwner == null || cacheOwner == null || PubkyPublicKeyFormat.matches(cacheOwner, activeOwner)
        }
    }

    val displayName: StateFlow<String?> = combine(_profile, currentOwnerProfileCache) { profile, cached ->
        profile?.name ?: cached?.cachedName
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val displayImageUri: StateFlow<String?> = combine(_profile, currentOwnerProfileCache) { profile, cached ->
        if (profile != null) profile.imageUrl else cached?.cachedImageUri
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val cachedProfile: StateFlow<PubkyCachedProfile?> = visibleProfileCache.map { it?.cachedProfile() }
        .stateIn(scope, SharingStarted.Eagerly, null)

    private enum class RefusedSignIn { Ended, ApprovedSince, Unknown }

    private sealed interface InitResult {
        data object NoSession : InitResult
        data class Restored(val publicKey: String) : InitResult
        data object RestorationFailed : InitResult

        /** Pubky Ring ended Bitkit's sign-in, which this restore found. */
        data object Revoked : InitResult
        data object RestorationDeferred : InitResult
    }

    private data class SavedContact(
        val profile: PubkyProfile,
        val label: String?,
        val needsRefresh: Boolean,
        val showsLabelOnly: Boolean = false,
        /** The name the contact had on Bitkit 3.2, shown when its profile has none. */
        val legacyName: String? = null,
    )

    private class SessionContactProfile(val profile: PubkyProfile, private val resolvedAtMillis: Long) {
        fun isFresh(now: Long): Boolean =
            now - resolvedAtMillis in 0 until CONTACT_PROFILE_FRESHNESS.inWholeMilliseconds
    }

    private class RefreshedContact(val contact: SavedContact, val profile: PubkyProfile)

    private class ContactProfileRefresh(
        val owner: PubkySignIn,
        contacts: List<SavedContact>,
        scope: CoroutineScope,
        private val lookUp: suspend (ContactProfileRefresh, SavedContact) -> Unit,
        private val onFinished: (ContactProfileRefresh) -> Unit,
    ) {
        private val keys = contacts.mapTo(mutableSetOf()) { it.profile.publicKey }
        private val labelOnly =
            contacts.filter { it.showsLabelOnly }.associateByTo(mutableMapOf()) { it.profile.publicKey }

        val job = SupervisorJob(scope.coroutineContext.job)

        val refreshScope = CoroutineScope(scope.coroutineContext + job)
        val pendingResults = mutableMapOf<String, RefreshedContact>()
        var scheduledApply: Job? = null
        private val permits = Semaphore(CONTACT_REFRESH_LOOKUPS)
        private val bulkLookups = contacts.associateTo(mutableMapOf()) { it.profile.publicKey to bulkLookup(it) }

        // Taken at once, as [add] can come before the start.
        private val firstLookups = bulkLookups.values.toList()

        /** Whether a lookup is under way. Read under the lock [onFinished] takes, it stays open for [add] meanwhile. */
        val isRunning: Boolean get() = job.isActive && bulkLookups.values.any { !it.isCompleted }

        fun start() {
            start(firstLookups)
            job.complete()
        }

        /** Looks up [contacts] too, beside the ones under way. */
        fun add(contacts: List<SavedContact>) {
            val added = contacts.filter {
                val key = it.profile.publicKey
                keys.add(key) || bulkLookups[key]?.isCompleted != false
            }.map {
                val key = it.profile.publicKey
                if (it.showsLabelOnly) labelOnly[key] = it else labelOnly.remove(key)
                bulkLookup(it).also { lookup -> bulkLookups[key] = lookup }
            }
            if (added.isNotEmpty()) start(added)
        }

        private fun bulkLookup(contact: SavedContact): Job = refreshScope.launch(start = CoroutineStart.LAZY) {
            permits.withPermit {
                // One that never answers must not keep the others waiting for its turn.
                withTimeoutOrNull(BULK_PROFILE_LOOKUP_TIMEOUT) { lookUp(this@ContactProfileRefresh, contact) }
            }
        }

        private fun start(lookups: List<Job>) {
            // First, so the refresh can't end before what they found is applied.
            refreshScope.launch {
                lookups.joinAll()
                onFinished(this@ContactProfileRefresh)
            }
            lookups.forEach { it.start() }
        }

        fun covers(other: ContactProfileRefresh): Boolean =
            job.isActive && owner == other.owner && keys.containsAll(other.keys)

        /** Stops the lookup of a removed contact and drops its result. */
        fun drop(publicKey: String) {
            bulkLookups[publicKey]?.cancel()
            pendingResults.remove(publicKey)
            // No longer covered, so the next load looks the contact up again.
            keys.remove(publicKey)
        }

        fun takeOver(owner: PubkySignIn, publicKey: String, isShown: (SavedContact) -> Boolean): SavedContact? {
            if (this.owner != owner) return null
            val contact = labelOnly[publicKey]?.takeIf(isShown) ?: return null
            val bulkLookup = bulkLookups.getValue(publicKey).takeUnless { it.isCompleted || it.isCancelled }
                ?: return null
            bulkLookup.cancel()
            // No longer covered, so a load after a failed screen lookup looks the contact up again.
            keys.remove(publicKey)
            return contact
        }
    }

    private val initializationReady = CompletableDeferred<Unit>()
    private val restoreInitializationLock = Any()
    private var restoreInitialization: Pair<Long, Job>? = null

    // The wallet open whose Ring contacts moved and whose contacts were read, so a load waits for its own open.
    private val contactsReadOpen = MutableStateFlow(0L)

    init {
        scope.launch { initialize() }.invokeOnCompletion {
            // A wipe can cancel startup before the restore clears these itself.
            if (!initializationReady.isCompleted) {
                _isRestoringSession.update { false }
                _awaitsSession.update { false }
            }
            initializationReady.complete(Unit)
        }
        // Contacts live on the Paykit wallet's allow list, so they load, and those of Bitkit 3.2 and Shop sellers
        // import, once it opens. Those Bitkit kept for a Ring identity move onto it first.
        scope.launch {
            paykitWalletService.openToken.collectLatest { open ->
                if (open == 0L) return@collectLatest
                try {
                    showLastSeenContacts()
                    initializationReady.await()
                    // Without a connection the wallet is open long before the sign-in, so its start ends without them.
                    if (_awaitsSession.value) paykitWalletService.markContactsRead(open)
                    _awaitsSession.first { !it }
                    moveRingContactsToWallet()
                    loadContactRecords()
                } finally {
                    contactsReadOpen.update { open }
                    paykitWalletService.markContactsRead(open)
                }
                runLegacyImport()
                importShopContacts()
            }
        }
        scope.launch { combine(contacts, contactsLoadVersion, ::Pair).collectLatest { rememberContacts() } }
    }

    // region Admission

    // A wallet reset that did not finish leaves credentials, which must not sign in again before it completes.
    private suspend fun requireNoPendingWipe() {
        if (currentCoroutineContext()[WipeCleanup] != null) return
        runSuspendCatching { profileRemovalStore.requireWalletAvailable() }.onFailure {
            _isRestoringSession.update { false }
            _sessionRestorationFailed.update { false }
            throw it as? ProfileRemovalPending ?: ProfileRemovalPending(it)
        }
    }

    private suspend fun <T> identityChange(
        cancelOnWipe: Boolean = false,
        block: suspend () -> T,
    ): Result<T> = runSuspendCatching { identityOperations.transition(cancelOnWipe) { block() } }

    /** Runs a wallet wipe once the identity work under way has ended; until it returns, other identity work fails. */
    internal suspend fun <T> withWalletWipeAdmission(operation: suspend () -> T): T =
        identityOperations.wipe(operation)

    // endregion

    // region Initialization

    suspend fun awaitInitialization() = withContext(ioDispatcher) {
        initializationReady.await()
    }

    private suspend fun <T> withInitializedLock(block: suspend () -> T): T {
        // Startup restoring the saved session after an identity change would undo it, so the change waits for it.
        awaitInitialization()
        return initializeMutex.withLock { withContext(InitializeLockHeld()) { block() } }
    }

    // Marks work under the initialize lock, so a session refresh it reaches runs in place instead of waiting on itself.
    private class InitializeLockHeld : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<InitializeLockHeld>
    }

    // The wipe's own withdrawal, which a retry after a restart still needs the saved session for.
    private class WipeCleanup : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<WipeCleanup>
    }

    // A Ring adoption's own profile load: an identity error gets no refresh, and fails the adoption instead.
    private class NoSessionRefresh : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<NoSessionRefresh>

        @Volatile
        var isRefused = false
    }

    /**
     * Gives the signed-in identity's session the Paykit Dispatch paths, for Paykit self-enrollment. Signs in only while
     * [isCurrent] holds, checked under the lock every sign-out and reset clears the identity under.
     */
    suspend fun ensureDispatchSession(
        secretKeyHex: String,
        isCurrent: () -> Boolean,
    ): Result<Unit> = ensureDispatchSession(secretKeyHex, isUsersChoice = false, isCurrent)

    /**
     * As [ensureDispatchSession], on the user's tap to have Bitkit manage the identity. That tap is the consent to sign
     * in with its key, whatever Pubky Ring did before. It holds for this call only.
     */
    suspend fun ensureDispatchSessionToManage(
        secretKeyHex: String,
        isCurrent: () -> Boolean,
    ): Result<Unit> = ensureDispatchSession(secretKeyHex, isUsersChoice = true, isCurrent)

    private suspend fun ensureDispatchSession(
        secretKeyHex: String,
        isUsersChoice: Boolean,
        isCurrent: () -> Boolean,
    ): Result<Unit> {
        while (true) {
            // Neither under the lock nor as identity work, which a sign-out and a wallet reset wait for.
            unfinishedCreation.first { it == null }
            val result = extendSession(secretKeyHex, isUsersChoice, isCurrent)
            if (result.getOrNull() != false) return result.map {}
        }
    }

    // False while a profile just created still needs the session as it is, see [unfinishedCreation].
    private suspend fun extendSession(
        secretKeyHex: String,
        isUsersChoice: Boolean,
        isCurrent: () -> Boolean,
    ): Result<Boolean> = identityChange {
        withContext(ioDispatcher) {
            withInitializedLock {
                if (!isCurrent()) return@withInitializedLock true
                // Again, as the creation holds this lock until its sign-in shows.
                if (unfinishedCreation.value != null) return@withInitializedLock false
                // The session is in the backup, so a replaced one is backed up again.
                if (lacksOwnSession(asks = isUsersChoice)) {
                    signingInWithSavedKey(isUsersChoice = isUsersChoice) {
                        pubkyService.signInForDispatch(secretKeyHex)
                    }
                    notifyBackupStateChanged()
                    return@withInitializedLock true
                }
                val extend = suspend {
                    if (pubkyService.ensureDispatchSession(secretKeyHex)) notifyBackupStateChanged()
                }
                if (pubkyService.lacksDispatchAccess()) {
                    signingInWithSavedKey(isUsersChoice = isUsersChoice) { extend() }
                } else {
                    extend()
                }
                true
            }
        }
    }

    // Whether the identity was made in Bitkit and stays signed in without a session that the homeserver takes, see
    // [resolveSignedInSession]. While the restore of a saved session is put off it isn't signed in yet, and that
    // session is waited for. Only with [asks] it is asked about one that nobody found refused yet.
    private suspend fun lacksOwnSession(asks: Boolean): Boolean {
        if (paykitWalletService.ringPubky() != null) return false
        val isWithoutSession = _publicKey.value != null && pubkyService.currentPublicKey() == null
        if (isWithoutSession || paykitWalletService.isSessionRefused()) return true
        if (!asks) return false
        // Also once Ring is gone, as a session it ended stays saved here. The homeserver is only asked, so any other
        // answer, or none, leaves that one in use.
        val sessionSecret = keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
        if (sessionSecret.isNullOrEmpty()) return false
        return runSuspendCatching { pubkyService.importSession(sessionSecret) }
            .onSuccess { askAgainForRevocation() }
            .exceptionOrNull()?.isPubkySessionUnauthorized() == true
    }

    /**
     * Whether only Pubky Ring's approval brings the signed-in identity, which was made in Bitkit, a session. Asks the
     * homeserver, for the user's tap. False without an answer.
     */
    suspend fun needsRingForSession(): Boolean = identityChange {
        withContext(ioDispatcher) {
            withInitializedLock {
                _publicKey.value != null && paykitWalletService.ringPubky() == null &&
                    runSuspendCatching { requireStandingSignIn() }.exceptionOrNull() is PubkySignInEndedError
            }
        }
    }.getOrDefault(false)

    suspend fun republishIdentityIfNeeded(): Result<Unit> = withContext(ioDispatcher) {
        runSuspendCatching {
            profileRemovalStore.requireWalletAvailable()
            pubkyService.republishIdentityIfNeeded(publicKey.value)
        }
    }

    suspend fun initialize(): Result<Unit> = initializeForRevision()

    /** Restores the identity a finished wallet restore brought back, without making the restore wait for it. */
    fun scheduleInitializationAfterRestore() {
        val job = synchronized(restoreInitializationLock) {
            val revision = storedIdentityRevision.get()
            restoreInitialization?.takeIf { it.first == revision && !it.second.isCompleted }?.second
                ?: scope.launch(start = CoroutineStart.LAZY) {
                    initializeForRevision(revision)
                }.also { pending ->
                    restoreInitialization = revision to pending
                    pending.invokeOnCompletion {
                        synchronized(restoreInitializationLock) {
                            if (restoreInitialization?.second === pending) restoreInitialization = null
                        }
                    }
                }
        }
        job.start()
    }

    private suspend fun initializeForRevision(expectedRevision: Long? = null): Result<Unit> =
        identityChange(cancelOnWipe = true) { initializeForRevisionAdmitted(expectedRevision) }

    private suspend fun initializeForRevisionAdmitted(expectedRevision: Long?): Unit = withContext(ioDispatcher) {
        val (restored, revision) = initializeMutex.withLock {
            if (expectedRevision != null && expectedRevision != storedIdentityRevision.get()) return@withContext
            val restored = if (expectedRevision != null && _publicKey.value != null) true else initializeSession()
            restored to storedIdentityRevision.get()
        }
        if (revision != storedIdentityRevision.get()) return@withContext
        if (restored) {
            paykitWalletService.startIfInUse()
            loadIdentityData()
        }
        if (revision != storedIdentityRevision.get()) return@withContext
        checkAdoptedSource().getOrThrow()
    }

    suspend fun restoreSessionIfNeeded(): Boolean =
        restoreUnlessRefused { restoreSessionIfNeededAdmitted() }

    private suspend fun restoreSessionIfNeededAdmitted(): Boolean = withContext(ioDispatcher) {
        awaitInitialization()
        val restored = restoreSession()
        if (restored) {
            paykitWalletService.startIfInUse()
            loadIdentityData()
        } else {
            currentSignIn()?.takeIf { _profile.value == null }?.let { signIn ->
                scope.launch {
                    if (!settingsStore.isPubkyProfileSetupPending.first()) {
                        loadProfile(signIn, onlyIfMissing = true)
                    } else if (pendingProfileRetrySignIn.value == signIn) {
                        refreshRecreatedProfile(signIn)
                    }
                }
            }
        }
        restored
    }

    // A wipe cancels the restores under way, so one that then fails runs them again.
    private suspend fun resumeInterruptedRestore() {
        identityChange(cancelOnWipe = true) {
            if (!restoreSessionIfNeededAdmitted() && _publicKey.value != null) loadIdentityData()
            checkAdoptedSource().getOrThrow()
        }
    }

    // A restore that a wipe refuses or cancels, or an unfinished reset holds off, restored nothing.
    private suspend fun restoreUnlessRefused(restore: suspend () -> Boolean): Boolean = try {
        identityOperations.transition(cancelOnWipe = true, restore)
    } catch (_: PubkyIdentityBusy) {
        false
    } catch (_: ProfileRemovalPending) {
        false
    }

    /** Retries a temporarily unavailable saved session while the caller remains active. */
    suspend fun retryDeferredSessionRestoration() = withContext(ioDispatcher) {
        deferredRestoreMutex.withLock {
            awaitInitialization()
            repeat(DEFERRED_RESTORE_ATTEMPTS) { attempt ->
                val generation = initializeMutex.withLock {
                    deferredRestoreGeneration?.takeIf { it == signInGeneration.get() }
                } ?: return@withLock
                delay(if (attempt == 0) DEFERRED_RESTORE_FIRST_DELAY else DEFERRED_RESTORE_INTERVAL)
                if (restoreSession(expectedGeneration = generation)) {
                    paykitWalletService.startIfInUse()
                    loadIdentityData()
                    return@withLock
                }
            }
        }
    }

    /**
     * Waits for a usable saved identity, sharing any in-flight restore. Later calls can retry failures.
     * Restoration waits for active identity work and runs in the repository scope, so cancelling the caller does not
     * interrupt it. Profile and contact loading are not awaited.
     */
    suspend fun awaitIdentityReady(): PubkyIdentityReadiness = withContext(ioDispatcher) {
        awaitInitialization()
        if (_publicKey.value != null) return@withContext PubkyIdentityReadiness.Ready
        scope.async {
            if (restoreSession()) {
                paykitWalletService.startIfInUse()
                scope.launch { loadIdentityData() }
            }
        }.await()
        when {
            _publicKey.value != null -> PubkyIdentityReadiness.Ready
            runSuspendCatching { hasIdentity() }.getOrNull() == false -> PubkyIdentityReadiness.Missing
            else -> PubkyIdentityReadiness.Unavailable
        }
    }

    private suspend fun loadIdentityData() {
        val signIn = currentSignIn()
        coroutineScope {
            launch { loadProfile() }
            launch { loadContactRecords() }
        }
        signIn?.let { removeLegacyPaymentEndpointsIfPending(it) }
    }

    // Once per identity after the update from Paykit v0.1, for a wallet that is never signed out or wiped.
    // A store failure leaves the removal owed for the next launch, never failing the identity it runs for.
    private suspend fun removeLegacyPaymentEndpointsIfPending(signIn: PubkySignIn) {
        runSuspendCatching { removeLegacyPaymentEndpointsIfPendingOrThrow(signIn) }
            .onFailure { Logger.warn("Failed to record Paykit v0.1 payment endpoint removal", it, context = TAG) }
    }

    private suspend fun removeLegacyPaymentEndpointsIfPendingOrThrow(signIn: PubkySignIn) {
        val publicKey = signIn.publicKey
        if (pubkyStore.data.first().hasRemovedLegacyPaykitEndpoints(publicKey)) return
        // An ended sign-in, or a Ring adoption that may still roll back, leaves them for the next launch.
        if (!canRemoveLegacyEndpointsFor(signIn)) return
        // 3.2 kept a removal the user asked for without its identity, which is the one it left signed in.
        if (settingsStore.data.first().isPublicPaykitWithdrawalOwed) noteLegacyWithdrawal(publicKey, isOwed = true)
        // Without a wallet nothing takes their place, and contacts on Paykit v0.1 pay to them. So their removal stays
        // owed, unless the user already asked for it.
        val isAskedFor = pubkyStore.data.first().hasWithdrawnLegacyPaykitEndpoints(publicKey)
        if (!paykitWalletService.canOpenInThisBuild && !isAskedFor) return
        val removed = deleteLegacyPaymentEndpoints(publicKey).getOrDefault(false)
        if (!removed) return
        pubkyStore.update {
            if (!canRemoveLegacyEndpointsFor(signIn)) return@update it
            it.withLegacyPaykitWithdrawal(publicKey, isOwed = false)
                .copy(legacyPaykitEndpointsRemoved = it.legacyPaykitEndpointsRemoved + publicKey)
        }
    }

    /**
     * Removes the Paykit v0.1 payment endpoints of [publicKey] once, while it is the identity signed in, as a launch's
     * session restore does. True once they are gone.
     */
    suspend fun removeLegacyPaymentEndpointsFor(publicKey: String): Boolean {
        currentSignIn()?.takeIf { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
            ?.let { removeLegacyPaymentEndpointsIfPending(it) }
        return pubkyStore.data.first().hasRemovedLegacyPaykitEndpoints(publicKey)
    }

    // Keeps whether a removal the user asked for is still owed, so the next sign-in as this identity runs it. The mark
    // 3.2 left ends with it, as it was about this identity and no later one. True when it wasn't owed before.
    private suspend fun noteLegacyWithdrawal(publicKey: String, isOwed: Boolean): Boolean {
        var wasOwed = true
        runSuspendCatching {
            pubkyStore.update {
                wasOwed = it.hasWithdrawnLegacyPaykitEndpoints(publicKey)
                it.withLegacyPaykitWithdrawal(publicKey, isOwed)
            }
            settingsStore.update {
                wasOwed = wasOwed || it.isPublicPaykitWithdrawalOwed
                it.copy(publicPaykitCleanupPending = false)
            }
        }.onFailure { Logger.warn("Failed to record an owed Paykit v0.1 endpoint removal", it, context = TAG) }
        return !wasOwed
    }

    // Whose removal 3.2 left can't be told any more, and the next identity to sign in didn't ask for one.
    private suspend fun dropUnnamedLegacyWithdrawal() {
        runSuspendCatching { settingsStore.update { it.copy(publicPaykitCleanupPending = false) } }
            .onFailure { Logger.warn("Failed to drop a Paykit v0.1 endpoint removal", it, context = TAG) }
    }

    // The flag first: a rollback clears the sign-in before it lowers the flag, so a lowered flag means a cleared
    // sign-in is already visible.
    private fun canRemoveLegacyEndpointsFor(signIn: PubkySignIn) = !isAdoptingRingIdentity.value && isCurrent(signIn)

    /**
     * Deletes the signed-in identity's Paykit v0.1 payment endpoints for a wallet wipe, restoring a deferred session
     * first, also one an unfinished wipe holds off. True once they are gone, false when no identity is signed in or a
     * Ring adoption that may still roll back is under way, so nothing ran.
     */
    suspend fun removeLegacyPaymentEndpoints(): Result<Boolean> {
        awaitInitialization()
        // Only the session: a profile load would write to the homeserver, racing the wipe that called this.
        if (_publicKey.value == null) withContext(ioDispatcher + WipeCleanup()) { restoreSession() }
        val signIn = currentSignIn()?.takeIf { canRemoveLegacyEndpointsFor(it) } ?: return Result.success(false)
        return deleteLegacyPaymentEndpoints(signIn.publicKey)
    }

    // Not waiting for initialization, which runs it after restoring the session.
    private suspend fun deleteLegacyPaymentEndpoints(publicKey: String): Result<Boolean> = withContext(ioDispatcher) {
        runSuspendCatching {
            pubkyService.removeLegacyPaymentEndpoints(publicKey)
            true
        }.onFailure { Logger.warn("Failed to remove Paykit v0.1 payment endpoints", it, context = TAG) }
    }

    private suspend fun restoreSession(expectedGeneration: Long? = null): Boolean =
        restoreUnlessRefused { restoreSessionAdmitted(expectedGeneration) }

    private suspend fun restoreSessionAdmitted(expectedGeneration: Long?): Boolean {
        val version = completedRestoreVersion.get()
        return initializeMutex.withLock {
            if (expectedGeneration != null &&
                (expectedGeneration != signInGeneration.get() || expectedGeneration != deferredRestoreGeneration)
            ) {
                return@withLock false
            }
            if (completedRestoreVersion.get() != version &&
                completedRestoreSignInGeneration == signInGeneration.get()
            ) {
                return@withLock false
            }
            restoreSessionLocked().also {
                completedRestoreSignInGeneration = signInGeneration.get()
                completedRestoreVersion.incrementAndGet()
            }
        }
    }

    private suspend fun restoreSessionLocked(): Boolean {
        if (_publicKey.value != null) return false
        return runSuspendCatching {
            val hasIdentity = hasIdentity()
            if (!hasIdentity) {
                // A read that failed before had put the restore off, and there is nothing to restore.
                deferredRestoreGeneration = null
                _awaitsSession.update { false }
            }
            _identityRefreshVersion.update { it + 1 }
            hasIdentity && initializeSession(notifyFailure = false)
        }.onFailure { Logger.warn("Failed to retry Pubky session restoration", it, context = TAG) }
            .getOrDefault(false)
    }

    private suspend fun initializeSession(notifyFailure: Boolean = true): Boolean {
        _isRestoringSession.update { true }
        try {
            // The user chose to end it in Ring, so the key Ring shares doesn't sign it in again.
            val isRemoved = isRemovedByRing()
            val savedSession = runSuspendCatching { keychain.loadString(Keychain.Key.PAYKIT_SESSION.name) }
            val importedSession = runSuspendCatching {
                ensureServiceInitialized(savedSession.getOrNull().takeUnless { isRemoved })
            }.onFailure {
                Logger.error("Failed to initialize Pubky", it, context = TAG)
                val isDeferred = it.isTemporaryPubkyRestoreFailure()
                deferredRestoreGeneration = signInGeneration.get().takeIf { isDeferred }
                if (!isDeferred) _awaitsSession.update { false }
                if (notifyFailure && it.isPubkyIdentityError() && hasSavedSession()) {
                    _sessionRestorationFailed.update { true }
                }
            }.getOrElse { return false }

            if (notifyFailure) _sessionRestorationFailed.update { false }
            val result = runSuspendCatching {
                if (isRemoved) return@runSuspendCatching InitResult.RestorationFailed
                val savedSessionSecret = savedSession.getOrThrow()
                val storedSecretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)

                resolveSessionInitialization(
                    savedSessionSecret = savedSessionSecret,
                    storedSecretKeyHex = storedSecretKeyHex,
                    importedSession = importedSession,
                )
            }.onFailure {
                Logger.error("Failed to initialize Pubky session", it, context = TAG)
            }.getOrElse { it.toFailedInitResult() }

            when (result) {
                is InitResult.NoSession -> {
                    clearAuthenticatedState()
                    dropUnnamedLegacyWithdrawal()
                    Logger.debug("Found no saved Pubky session", context = TAG)
                }
                is InitResult.Restored -> {
                    _sessionRestorationFailed.update { false }
                    continueSignIn(result.publicKey)
                    Logger.info("Restored Pubky session for '${redacted(result.publicKey)}'", context = TAG)
                }
                InitResult.RestorationFailed, InitResult.RestorationDeferred, InitResult.Revoked -> {
                    clearAuthenticatedState(
                        clearCachedProfile = false,
                        clearRestorationFailure = notifyFailure,
                        preserveStoredIdentity = true,
                        awaitsSession = result == InitResult.RestorationDeferred,
                    )
                    // The user is told of a removal once, when Bitkit finds it.
                    if (result == InitResult.Revoked) {
                        _sessionRestorationFailed.update { true }
                    } else if (notifyFailure) {
                        _sessionRestorationFailed.update { result == InitResult.RestorationFailed && !isRemoved }
                    }
                }
            }
            deferredRestoreGeneration = signInGeneration.get().takeIf { result == InitResult.RestorationDeferred }
            initializationReady.complete(Unit)
            return result is InitResult.Restored
        } finally {
            _isRestoringSession.update { false }
        }
    }

    private fun isRemovedByRing(): Boolean = runCatching { paykitWalletService.isRemovedByRing() }
        .onFailure { Logger.warn("Failed to check whether Pubky Ring removed Bitkit", it, context = TAG) }
        .getOrDefault(false)

    // The pubky of the signed-in identity when Ring manages it: Bitkit doesn't use the key Ring shares for that by
    // itself. Fails when it can't be read, so nothing signs in then either.
    private fun managedRingPubky(): String? =
        paykitWalletService.ringPubky()?.takeIf { paykitWalletService.isManagedByRing(it) }

    /**
     * The one way Bitkit signs in with a key it keeps, or that Ring shares, for an identity that was signed in before.
     * [refusal] is what the homeserver just answered to its saved session, if anything. Only the user's tap to have
     * Bitkit manage the identity comes with [isUsersChoice].
     */
    private suspend fun <T> signingInWithSavedKey(
        refusal: Throwable? = null,
        isUsersChoice: Boolean = false,
        signIn: suspend () -> T,
    ): T {
        if (!isUsersChoice) requireStandingSignIn(refusal)
        return signIn().also { paykitWalletService.forgetSessionRefused() }
    }

    /**
     * Before Bitkit signs the identity in again by itself. When Pubky Ring manages it, the session Bitkit has must
     * still stand, or Ring have approved Bitkit since, so that a sign-in the user ended in Ring stays ended. Fails with
     * what refused it, and signs out when Ring ended it, unless the identity was made in Bitkit. For that one it fails
     * with [RingApprovalUnanswered] while Ring doesn't say whether it has the identity, or the homeserver whether an
     * approval stands.
     */
    private suspend fun requireStandingSignIn(refusal: Throwable? = null) {
        if (paykitWalletService.ringPubky() == null) return requireStandingOwnSignIn(refusal)
        // The restore that was refused looked into it already.
        if (refusal != null) return
        val pubky = managedRingPubky() ?: return
        val sessionSecret = keychain.loadString(Keychain.Key.PAYKIT_SESSION.name).takeUnless { isRemovedByRing() }
        if (sessionSecret.isNullOrEmpty()) throw PubkySignInEndedError
        runSuspendCatching { pubkyService.importSession(sessionSecret) }
            .onSuccess { askAgainForRevocation() }
            .onFailure {
                if (it.isPubkyTemporarilyUnavailable()) throw it
                if (checkRefusedSignIn(pubky, sessionSecret, it) != RefusedSignIn.ApprovedSince) throw it
            }
    }

    // For an identity made in Bitkit that Ring manages by now. Its key counts where Ring doesn't, but not while Ring
    // doesn't say whether it has the identity.
    private suspend fun requireStandingOwnSignIn(refusal: Throwable?) {
        val (pubky, wasRefused) = paykitWalletService.knownRingManagedPubky() ?: return
        val isRefused = wasRefused || isOwnSessionRefused(pubky, refusal)
        if (isRefused && !isApprovedSince(pubky)) throw PubkySignInEndedError
    }

    // Keeps that the homeserver refused the session only once it says that this one is over: the refusal can also come
    // from this phone's clock.
    private suspend fun isOwnSessionRefused(pubky: String, refusal: Throwable?): Boolean {
        val wipesBefore = paykitWalletService.wipes
        val sessionSecret = keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
        if (sessionSecret.isNullOrEmpty()) return false
        val error = refusal ?: runSuspendCatching { pubkyService.importSession(sessionSecret) }.exceptionOrNull()
        if (error == null) {
            askAgainForRevocation()
            return false
        }
        if (error.isTemporaryPubkyRestoreFailure()) throw error
        // Only this one comes with a removal: to wait for Ring after any other would leave the user no way back.
        if (!error.isPubkySessionUnauthorized()) return false
        if (!hasAskedForRevocation.getAndSet(true) && pubkyService.isGrantOver(sessionSecret)) {
            paykitWalletService.noteSessionRefused(pubky, wipesBefore)
            _identityRefreshVersion.update { it + 1 }
        }
        return true
    }

    private suspend fun isApprovedSince(pubky: String): Boolean = when (paykitWalletService.checkApproval(pubky)) {
        RingApproval.STANDING -> true
        RingApproval.ENDED -> false
        RingApproval.UNKNOWN -> throw RingApprovalUnanswered
        // The one the installed app came with ends with the session when Ring removes Bitkit.
        null -> paykitWalletService.ringGrant(pubky)?.let {
            pubkyService.isAppGrantStanding(it.sessionSecret, it.appId) ?: throw RingApprovalUnanswered
        } == true
    }

    /**
     * Has the next restore that is refused ask again whether Ring ended Bitkit's sign-in, as on the user's tap and
     * after each sign-in, which can end as the one before did.
     */
    fun askAgainForRevocation() = hasAskedForRevocation.set(false)

    /**
     * What became of Bitkit's sign-in with [pubky], which Pubky Ring manages, as the homeserver just answered with
     * [refusal] when [sessionSecret] was restored. If Ring ended it, Bitkit stays out until Ring approves it again.
     * Without that proof the session stays, and the next start of the app or [askAgainForRevocation] asks again.
     */
    private suspend fun checkRefusedSignIn(pubky: String, sessionSecret: String, refusal: Throwable): RefusedSignIn {
        // An approval Bitkit still keeps is newer than the session, whatever became of that one.
        when (paykitWalletService.checkApproval(pubky)) {
            RingApproval.STANDING -> {
                askAgainForRevocation()
                return RefusedSignIn.ApprovedSince
            }
            RingApproval.ENDED -> return RefusedSignIn.Ended
            RingApproval.UNKNOWN -> return RefusedSignIn.Unknown
            null -> Unit
        }
        if (!refusal.isPubkySessionUnauthorized() || hasAskedForRevocation.getAndSet(true)) return RefusedSignIn.Unknown
        if (!pubkyService.isGrantOver(sessionSecret)) return RefusedSignIn.Unknown
        // The session can be from before the user ended the sign-in and approved Bitkit again. A revoke also ends the
        // one Ring granted with the installed app, so that one decides.
        paykitWalletService.ringGrant(pubky)?.let {
            val isStanding =
                pubkyService.isAppGrantStanding(it.sessionSecret, it.appId) ?: return RefusedSignIn.Unknown
            if (isStanding) {
                // Answered: the sign-in that follows can end as this one did.
                askAgainForRevocation()
                return RefusedSignIn.ApprovedSince
            }
        }
        paykitWalletService.onSignInRevoked(pubky)
        return RefusedSignIn.Ended
    }

    /**
     * Pubky Ring removed Bitkit from [pubky]: its profile is disconnected as after a session that can't be restored,
     * and the user is told so. The identity stays saved, so its public profile still shows. Its session ends too, so
     * nothing here acts for it any more. This can come long after the removal, as once the wallet closed: an identity
     * Ring approved again meanwhile stays signed in.
     */
    suspend fun disconnectRemovedIdentity(pubky: String): Result<Unit> = withContext(ioDispatcher) {
        identityChange {
            withInitializedLock<Unit> {
                if (!PubkyPublicKeyFormat.matches(_publicKey.value, pubky)) return@withInitializedLock
                if (!paykitWalletService.isRemovedByRing(pubky)) return@withInitializedLock
                clearAuthenticatedState(clearCachedProfile = false, preserveStoredIdentity = true)
                _sessionRestorationFailed.update { true }
                withTimeoutOrNull(SIGN_OUT_NETWORK_TIMEOUT) {
                    runSuspendCatching { pubkyService.revokeSession() }
                        .onFailure { Logger.warn("Failed to revoke a removed session", it, context = TAG) }
                }
            }
        }
    }

    private suspend fun hasSavedSession(): Boolean = runSuspendCatching {
        keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
    }.getOrNull()?.isNotBlank() == true

    private suspend fun ensureServiceInitialized(savedSessionSecret: String? = null): Result<String>? =
        withContext(ioDispatcher) {
            serviceInitializeMutex.withLock {
                if (isServiceInitialized) return@withLock null
                // The native call is not interruptible, so record it even when a wipe cancels the restore.
                withContext(NonCancellable) {
                    val importedSession = if (savedSessionSecret.isNullOrEmpty()) {
                        pubkyService.initialize()
                        null
                    } else {
                        pubkyService.initializeAndImportSession(savedSessionSecret)
                    }
                    isServiceInitialized = true
                    importedSession
                }.also { currentCoroutineContext().ensureActive() }
            }
        }

    private suspend fun resolveSessionInitialization(
        savedSessionSecret: String?,
        storedSecretKeyHex: String?,
        importedSession: Result<String>?,
    ): InitResult = withContext(ioDispatcher) {
        if (!savedSessionSecret.isNullOrEmpty()) {
            runSuspendCatching {
                val publicKey = if (importedSession != null) {
                    importedSession.getOrThrow()
                } else {
                    pubkyService.importSession(savedSessionSecret)
                }
                // As after a sign-in that the app didn't live to note.
                paykitWalletService.forgetSessionRefused()
                InitResult.Restored(publicKey.ensurePubkyPrefix())
            }.getOrElse {
                if (it.isTemporaryPubkyRestoreFailure() && !paykitWalletService.isSessionRefused()) {
                    Logger.warn("Deferred session restoration, keeping saved session", it, context = TAG)
                    return@getOrElse InitResult.RestorationDeferred
                }
                managedRingPubky()?.let { pubky ->
                    Logger.warn("Failed to restore the session of a pubky Ring manages", it, context = TAG)
                    when (checkRefusedSignIn(pubky, savedSessionSecret, it)) {
                        RefusedSignIn.Ended -> return@getOrElse InitResult.Revoked
                        RefusedSignIn.Unknown -> return@getOrElse InitResult.RestorationFailed
                        RefusedSignIn.ApprovedSince -> Unit
                    }
                }
                Logger.warn("Failed to restore Pubky session, attempting re-sign-in", it, context = TAG)
                resolveSignedInSession(savedSessionSecret, storedSecretKeyHex ?: adoptedSecretKeyHex(), refusal = it)
            }
        } else {
            resolveSignedInSession(savedSessionSecret, storedSecretKeyHex)
        }
    }

    private suspend fun resolveSignedInSession(
        savedSessionSecret: String?,
        storedSecretKeyHex: String?,
        refusal: Throwable? = null,
    ): InitResult = withContext(ioDispatcher) {
        if (storedSecretKeyHex.isNullOrEmpty()) {
            if (!savedSessionSecret.isNullOrEmpty()) {
                Logger.warn("Skipped re-sign-in recovery, keeping saved session", context = TAG)
                InitResult.RestorationFailed
            } else {
                InitResult.NoSession
            }
        } else {
            runSuspendCatching {
                signingInWithSavedKey(refusal) { pubkyService.signIn(storedSecretKeyHex) }
                notifyBackupStateChanged()
                val publicKey = pubkyService.publicKeyFromSecret(storedSecretKeyHex).ensurePubkyPrefix()
                Logger.info("Re-signed in and restored session for '${redacted(publicKey)}'", context = TAG)
                InitResult.Restored(publicKey)
            }.getOrElse {
                val awaitsRing = it is PubkySignInEndedError || it is RingApprovalUnanswered
                if (awaitsRing || paykitWalletService.isSessionRefused()) {
                    // Made in Bitkit: it stays signed in with what Bitkit remembers until there is a new session, which
                    // the wallet's start or a save brings once Ring approved Bitkit. The user's tap asks Ring.
                    Logger.warn("Kept a pubky signed in without a session", it, context = TAG)
                    val publicKey = pubkyService.publicKeyFromSecret(storedSecretKeyHex).ensurePubkyPrefix()
                    return@getOrElse InitResult.Restored(publicKey)
                }
                Logger.error("Failed re-sign-in recovery", it, context = TAG)
                it.toFailedInitResult()
            }
        }
    }

    private fun Throwable.toFailedInitResult(): InitResult =
        if (isTemporaryPubkyRestoreFailure()) InitResult.RestorationDeferred else InitResult.RestorationFailed

    fun clearSessionRestorationFailed() {
        _sessionRestorationFailed.update { false }
    }

    // endregion

    // region Shared pubky

    suspend fun ringIdentities(): Result<ImmutableList<String>> = sharedPubkyClient.listRingIdentities()

    /**
     * The link to open Pubky Ring with, so it approves Bitkit for [pubky], or null once it has. A sign-in still open
     * for [pubky] keeps its link. [isOwn] says that it is the signed-in one and made in Bitkit: null then also once
     * it signed out.
     */
    suspend fun ringSignInLink(pubky: String, isOwn: Boolean = false): Result<String?> = identityChange {
        withContext(ioDispatcher) {
            val dispatchOrigin = checkNotNull(Env.paykitDispatchOrigin) { "No Paykit Dispatch" }
            paykitWalletService.beginRingSignIn(pubky, dispatchOrigin, isOwn)
        }
    }

    /** Keeps a shop's request that Pubky Ring has to approve, see [PaykitRingShopApproval.begin]. */
    suspend fun beginRingShop(
        link: String,
        pubky: String,
        accountName: String,
        accountId: String?,
        usdtAddress: String?,
    ): Result<Unit> = savingRingShop { begin(link, pubky, accountName, accountId, usdtAddress) }

    /** The link to open Pubky Ring with for a shop's request, see [PaykitRingShopApproval.ringLink]. */
    suspend fun ringShopLink(link: String): Result<String> = savingRingShop { ringLink(link) }

    // A wipe waits for it or refuses it, so no request is saved after the wipe.
    private suspend fun <T> savingRingShop(save: suspend PaykitRingShopApproval.() -> T): Result<T> =
        identityChange { withContext(ioDispatcher) { paykitWalletService.ringShop.save() } }

    /**
     * Hands the [link] Pubky Ring returned with to the sign-in that waits for it, or else to the shop's request, and
     * answers what became of that.
     */
    suspend fun onRingReturn(link: String): PaykitRingShopAnswer? = withContext(ioDispatcher) {
        // Refused during a wipe, so nothing is saved after it.
        identityChange { paykitWalletService.ringSignIn.onReturn(link) }
            .onFailure { Logger.warn("Failed to take a return from Ring", it, context = TAG) }
        _ringReturns.emit(Unit)
        savingRingShop { onReturn(link) }
            .onFailure { Logger.warn("Failed to take a shop's return from Ring", it, context = TAG) }
            .getOrNull()
    }

    /** What became of a shop's request that waited for Pubky Ring when Bitkit ended, or null with nothing to do. */
    suspend fun resumeRingShop(): PaykitRingShopAnswer? = withContext(ioDispatcher) {
        runSuspendCatching { paykitWalletService.ringShop.resume() }
            .onFailure { Logger.warn("Failed to go on with a shop's request", it, context = TAG) }
            .getOrNull()
    }

    fun clearAdoptedSourceLost() {
        _adoptedSourceLost.update { false }
    }

    suspend fun checkAdoptedSource(): Result<Unit> = withContext(ioDispatcher) {
        identityChange {
            if (initializationReady.isCompleted) checkAdoptedSourcePresent()
        }.onFailure { Logger.warn("Failed to check adopted ring identity", it, context = TAG) }
    }

    private suspend fun checkAdoptedSourcePresent() {
        if (!adoptedSourceCheckMutex.tryLock()) return
        try {
            val reference = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name) ?: return
            val ringPubkys = sharedPubkyClient.listRingIdentities().getOrElse {
                Logger.warn("Failed to list ring identities", it, context = TAG)
                return
            }
            if (ringPubkys.any { "${SharedPubkyContract.RING_SOURCE_PREFIX}$it" == reference }) return

            initializeMutex.withLock {
                val currentReference = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)
                if (currentReference != reference) return@withLock

                Logger.warn("Adopted ring identity '${redacted(reference)}' is gone, clearing session", context = TAG)
                // Whole: the backup ends the wallet's lists first, and a stop after that would leave an identity still
                // signed in without them.
                withContext(NonCancellable) {
                    signingOut {
                        stopPaykitWallet()
                        runSuspendCatching { pubkyService.clearSessionAccess() }
                            .onFailure { Logger.warn("Failed to clear adopted session access", it, context = TAG) }
                        endRingRequests()
                        clearLocalState(isPaykitWalletStopped = true)
                    }
                }
                _adoptedSourceLost.update { true }
            }
        } finally {
            adoptedSourceCheckMutex.unlock()
        }
    }

    /**
     * Adopts the Ring identity [pubky]. [knownProfile] is read once sign-in completes, and a profile it returns that
     * matches the signed-in key is used instead of resolving the profile again; it must return only a profile that was
     * found, never the result of a failed or empty lookup. Like iOS, it needs no identity in the app: one that is
     * signed in or saved signs out first. An adoption that fails or stops leaves the app signed out; one that stays
     * needs [completeRingAdoption].
     */
    suspend fun adoptRingIdentity(
        pubky: String,
        knownProfile: () -> PubkyProfile? = { null },
    ): Result<Boolean> = withContext(ioDispatcher) {
        identityChange {
            // One lock from the checks through the profile load, so nothing else runs between them, and a failure
            // clears what the adoption left before anything else reads it.
            withInitializedLock { adoptLocked(pubky, knownProfile) }
        }
    }

    /** Waits for an adoption under way, which knows only as it ends whether its pubky has a profile to share for. */
    suspend fun awaitRingAdoption() {
        isAdoptingRingIdentity.first { !it }
    }

    /** For an adoption Ring can't take back any more, see [abandonRingIdentity]: removes its Paykit v0.1 endpoints. */
    suspend fun completeRingAdoption(): Result<Unit> = withContext(ioDispatcher) {
        identityChange {
            val signIn = currentSignIn() ?: return@identityChange
            removeLegacyPaymentEndpointsIfPending(signIn)
        }
    }

    /** Whether the wallet's seed gives [pubky]. Throws where the seed can't be read, which doesn't say otherwise. */
    suspend fun isSeedPubky(pubky: String): Boolean = seedSecretKeyOf(pubky) != null

    // The seed's secret key where it is the one of [pubky].
    private suspend fun seedSecretKeyOf(pubky: String): String? = withContext(ioDispatcher) {
        deriveLocalSecretKeyFromWalletSeed()
            .takeIf { PubkyPublicKeyFormat.matches(pubkyService.publicKeyFromSecret(it), pubky) }
    }

    private suspend fun adoptLocked(pubky: String, knownProfile: () -> PubkyProfile?): Boolean {
        ensureServiceInitialized()
        check(!hasIdentity()) { "Sign out before adopting a Pubky Ring identity" }
        // The pubky the wallet's seed gives stays Bitkit's own, also when chosen from Ring's row: its own key signs in,
        // and it isn't linked from Ring.
        val seedSecretKey = seedSecretKeyOf(pubky)
        val secretKeyHex = seedSecretKey ?: sharedPubkyClient.ringCredential(pubky).getOrThrow()
        val rawPublicKey = pubkyService.publicKeyFromSecret(secretKeyHex)
        require(PubkyPublicKeyFormat.matches(rawPublicKey, pubky)) {
            "Ring credential does not match '${redacted(pubky)}'"
        }
        var completed = false
        isAdoptingRingIdentity.update { true }
        try {
            val publicKey = rawPublicKey.ensurePubkyPrefix()
            if (seedSecretKey == null) {
                keychain.upsertString(
                    Keychain.Key.SHARED_PUBKY_SOURCE.name,
                    "${SharedPubkyContract.RING_SOURCE_PREFIX}$pubky",
                )
            } else {
                // Without a source, the sign-in keeps the key as Bitkit's own.
                keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
            }
            storedIdentityRevision.incrementAndGet()
            // Before the session is saved: the app can end before it is known whether there is a profile to share for.
            settingsStore.setPubkyProfileUnread()
            signInOrSignUpAdoptedIdentity(secretKeyHex, rawPublicKey)

            clearProfileIfIdentityChanged(publicKey)
            // Held from before the sign-in starts through the profile it installs, so no other load runs before the
            // adoption's own, outside its no-refresh rule.
            val (signIn, handoffProfile) = loadProfileMutex.withLock {
                startSignIn(publicKey)
                notifyBackupStateChanged()
                Logger.info("Adopted ring identity for '${redacted(rawPublicKey)}'", context = TAG)
                val signIn = checkNotNull(currentSignIn())
                val handoffProfile = knownProfile()
                    ?.takeIf { PubkyPublicKeyFormat.matches(it.publicKey, publicKey) }
                    ?.copy(publicKey = publicKey)
                if (handoffProfile == null) {
                    val noRefresh = NoSessionRefresh()
                    withContext(noRefresh) { loadProfileLocked(signIn, completedProfileLoadVersion.get()) }
                    check(!noRefresh.isRefused) { "Adopted Pubky session was refused" }
                } else {
                    setProfile(handoffProfile)
                    runSuspendCatching { cacheMetadata(handoffProfile) { isCurrent(signIn) } }
                        .onFailure { Logger.warn("Failed to cache adopted profile", it, context = TAG) }
                }
                signIn to handoffProfile
            }
            loadContactRecords()
            check(isCurrent(signIn)) { "Adopted Pubky identity changed before setup completed" }
            val hasProfile = handoffProfile != null || _profile.value?.publicKey == publicKey
            runSuspendCatching { settingsStore.setPubkyProfileSetupPending(!hasProfile) }
                .onFailure { Logger.warn("Failed to save pending profile setup", it, context = TAG) }
            completed = true
            return hasProfile
        } finally {
            try {
                if (!completed) abandonAdoption()
            } finally {
                isAdoptingRingIdentity.update { false }
            }
        }
    }

    /**
     * Undoes the adoption [signIn] began, as when Ring has to approve Bitkit for that identity first. False when that
     * sign-in has ended, so nothing of it is left to undo.
     */
    suspend fun abandonRingIdentity(signIn: PubkySignIn): Result<Boolean> = identityChange {
        withInitializedLock { isCurrent(signIn).also { if (it) abandonAdoption() } }
    }

    private suspend fun abandonAdoption() = withContext(NonCancellable + ioDispatcher) {
        // Nothing was signed in before the adoption, so all it left is its own and goes, in one teardown from the
        // revocation through the local clear, so no write between them reads as a failure.
        tearingDown {
            stopPaykitWallet()
            if (hasSavedSession()) {
                discardAbandonedSession()
            } else {
                runSuspendCatching { pubkyService.clearSessionAccess() }
                    .onFailure { Logger.warn("Failed to forget abandoned Pubky session access", it, context = TAG) }
            }
            clearLocalState(isPaykitWalletStopped = true)
        }
    }

    private suspend fun signInOrSignUpAdoptedIdentity(secretKeyHex: String, publicKey: String) {
        val previousSession = keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
        var completed = false
        try {
            runSuspendCatching { pubkyService.signIn(secretKeyHex) }.getOrElse {
                val hasIdentityRecord = runSuspendCatching { pubkyService.hasIdentityRecord(publicKey) }
                    .onFailure { Logger.warn("Failed to check ring identity record", it, context = TAG) }
                    .getOrNull()
                if (hasIdentityRecord != false || hasNewSession(previousSession)) throw it
                Logger.warn("Signing up ring identity without a published record", it, context = TAG)
                val homegate = fetchHomegateSignupCode()
                pubkyService.signUp(secretKeyHex, homegate.homeserverPubky, homegate.signupCode)
            }
            completed = true
        } finally {
            if (!completed) {
                withContext(NonCancellable + ioDispatcher) {
                    if (hasNewSession(previousSession)) discardAbandonedSession()
                }
            }
        }
    }

    private suspend fun hasNewSession(previousSession: String?): Boolean = runSuspendCatching {
        val currentSession = keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)
        currentSession != null && currentSession != previousSession
    }.onFailure {
        Logger.warn("Failed to identify incomplete adopted Pubky session", it, context = TAG)
    }.getOrDefault(false)

    private suspend fun clearProfileIfIdentityChanged(publicKey: String) {
        if (_publicKey.value == publicKey) return
        clearPubkyImageDiskCache()
        setProfile(null)
        // The new identity's contacts load from its own wallet; the previous identity's never show for it.
        clearContactState()
    }

    // endregion

    // region Sign-in state

    suspend fun currentPublicKey(): Result<String?> = withContext(ioDispatcher) {
        runSuspendCatching {
            pubkyService.currentPublicKey()?.ensurePubkyPrefix()
        }
    }

    /** The current sign-in, for work that must stop once it ends, or null when no identity is signed in. */
    fun currentSignIn(): PubkySignIn? = _signIn.value

    /** Whether [signIn] has not ended: its identity has not signed out and no other sign-in has started since. */
    fun isCurrent(signIn: PubkySignIn): Boolean = _signIn.value == signIn

    /** Captures the stored identity across session restoration and expires when that identity is replaced. */
    internal fun storedIdentityGuard(): () -> Boolean {
        val revision = storedIdentityRevision.get()
        return { storedIdentityRevision.get() == revision }
    }

    internal suspend fun savedIdentityGuard(): (() -> Boolean)? {
        val isCurrent = storedIdentityGuard()
        return withContext(ioDispatcher) {
            if (!runSuspendCatching { hasIdentity() }.getOrDefault(false) || !isCurrent()) {
                return@withContext null
            }
            isCurrent
        }
    }

    // endregion

    // region Profile loading

    suspend fun loadProfile() {
        val signIn = currentSignIn() ?: return loadReadOnlyProfile()
        loadProfile(signIn)
    }

    private suspend fun loadProfile(signIn: PubkySignIn, onlyIfMissing: Boolean = false) {
        val version = completedProfileLoadVersion.get()
        loadProfileMutex.withLock {
            if (!onlyIfMissing || _profile.value == null) loadProfileLocked(signIn, version)
        }
    }

    private suspend fun loadProfileLocked(signIn: PubkySignIn, version: Long) {
        if (!isCurrent(signIn)) return
        val writeGeneration = profileWriteGeneration.get()
        if (completedProfileLoadVersion.get() != version && completedProfileSignInGeneration == signIn.generation &&
            completedProfileWriteGeneration == writeGeneration
        ) {
            return
        }
        val deletionAtStart = profileDeletionGeneration(signIn)
        val isCurrentLoad = {
            isCurrent(signIn) && profileWriteGeneration.get() == writeGeneration &&
                isUndeletedSince(signIn, deletionAtStart)
        }

        _isLoadingProfile.update { true }
        try {
            runSuspendCatching {
                withContext(ioDispatcher) {
                    loadOwnProfile(signIn, deletionAtStart) ?: throw PubkyProfileNotFoundError()
                }
            }.onSuccess { loaded ->
                val installed = synchronized(profileStateLock) {
                    if (!isCurrentLoad()) return@synchronized false
                    ownProfileRevision.value = loaded.revision
                    tagsReadEpoch.incrementAndGet()
                    tagsUnavailable = loaded.tagsUnread
                    isCopyUnseen = loaded.isCopyUnseen
                    _profile.value = loaded.profile
                    missingProfile.value = null
                    true
                }
                if (!installed) {
                    Logger.debug("Skipped stale profile load for '${redacted(signIn.publicKey)}'", context = TAG)
                    return@onSuccess
                }
                invalidateReadOnlyProfile()
                cacheMetadata(loaded.profile, isCurrentLoad)
                endProfileSetup(isOnPubkyApp = loaded.revision != null, isCurrentLoad)
                if (loaded.revision != null) markDeletion(DeletionMark.Live(signIn, deletionAtStart))
                pendingProfileRetrySignIn.compareAndSet(signIn, null)
            }.onFailure {
                Logger.error("Failed to load profile", it, context = TAG)
                // A profile deleted on pubky.app is set up again rather than left unreachable.
                if (it is PubkyProfileNotFoundError) {
                    val cleared = synchronized(profileStateLock) {
                        if (!isCurrentLoad()) return@synchronized false
                        ownProfileRevision.value = null
                        tagsUnavailable = false
                        isCopyUnseen = false
                        tagsReadEpoch.incrementAndGet()
                        missingProfile.value = signIn
                        _profile.value = null
                        true
                    }
                    if (cleared) {
                        if (isCurrentLoad()) invalidateReadOnlyProfile()
                        clearCachedProfileMetadata(signIn.publicKey, isCurrentLoad)
                        if (isCurrentLoad()) {
                            settingsStore.setPubkyProfileSetupPending(true)
                            // A sign-out or wipe that began meanwhile may have cleared it before this write landed.
                            if (currentSignIn() == null) settingsStore.setPubkyProfileSetupPending(false)
                        }
                    }
                }
                updatePendingProfileRetry(signIn, isCurrentLoad, isTransientError = it !is PubkyProfileNotFoundError)
            }
            completedProfileSignInGeneration = signIn.generation
            completedProfileWriteGeneration = writeGeneration
            completedProfileLoadVersion.incrementAndGet()
        } finally {
            _isLoadingProfile.update { false }
        }
    }

    /**
     * Shows what a failed deletion left of the profile of [signIn], and returns it as the base of an edit. It decides
     * nothing else: the public endpoints stay withdrawn, and no profile setup opens over the question whether to try
     * again. With nothing left, the profile stays shown without its revision and its picture, so a save creates it
     * again without bringing that back.
     */
    suspend fun reloadAfterFailedDeletion(signIn: PubkySignIn): Result<ProfileEditBase> = runSuspendCatching {
        withContext(ioDispatcher) {
            loadProfileMutex.withLock {
                requireCurrent(signIn)
                val writeGeneration = profileWriteGeneration.get()
                val deletionAtStart = profileDeletionGeneration(signIn)
                val loaded = loadOwnProfile(signIn, deletionAtStart)
                val base = synchronized(profileStateLock) {
                    requireCurrent(signIn)
                    val isLatest = profileWriteGeneration.get() == writeGeneration
                    if (!isLatest || !isUndeletedSince(signIn, deletionAtStart)) {
                        throw PubkyProfileChangedError(AppError("The profile changed while it was read"))
                    }
                    ownProfileRevision.value = loaded?.revision
                    tagsReadEpoch.incrementAndGet()
                    tagsUnavailable = loaded?.tagsUnread == true
                    isCopyUnseen = loaded?.isCopyUnseen == true
                    _profile.update { loaded?.profile ?: it?.copy(imageUrl = null) }
                    profileEditBase()
                }
                base.profile?.let { profile ->
                    cacheMetadata(profile) { isCurrent(signIn) && profileWriteGeneration.get() == writeGeneration }
                }
                base
            }
        }
    }.onFailure { Logger.warn("Failed to load what a failed deletion left of the profile", it, context = TAG) }

    // A profile still to be set up here was created on pubky.app meanwhile, so its owner isn't asked for one any more
    // and its public endpoints are shared. So are those of one that wasn't known before, wherever it is.
    private suspend fun endProfileSetup(isOnPubkyApp: Boolean, isCurrentLoad: () -> Boolean) {
        runSuspendCatching {
            val isEnded = settingsStore.isPubkyProfileUnread.first() ||
                isOnPubkyApp && settingsStore.isPubkyProfileSetupPending.first()
            if (isEnded && isCurrentLoad()) settingsStore.setPubkyProfileSetupPending(false)
        }.onFailure { Logger.warn("Failed to end the profile setup", it, context = TAG) }
    }

    private suspend fun updatePendingProfileRetry(
        signIn: PubkySignIn,
        isCurrentLoad: () -> Boolean,
        isTransientError: Boolean,
    ) {
        if (!isTransientError) {
            pendingProfileRetrySignIn.compareAndSet(signIn, null)
            return
        }
        val isPending = runSuspendCatching { settingsStore.isPubkyProfileSetupPending.first() }.getOrDefault(false)
        if (isPending && isCurrentLoad()) pendingProfileRetrySignIn.value = signIn
    }

    // Safe read-only discovery after an offline restart with setup pending: checks pubky.app without creating,
    // migrating, or republishing anything, and stops retrying once the server confirms no profile exists.
    private suspend fun refreshRecreatedProfile(signIn: PubkySignIn) {
        val loadVersion = completedProfileLoadVersion.get()
        val retryVersion = completedProfileRetryVersion.get()
        loadProfileMutex.withLock {
            if (_profile.value != null || pendingProfileRetrySignIn.value != signIn || !isCurrent(signIn)) {
                return@withLock
            }
            val writeGeneration = profileWriteGeneration.get()
            val deletionAtStart = profileDeletionGeneration(signIn)
            if (signIn in profileDeletions.value || deletionAtStart % 2 != 0L) return@withLock
            val fullLoadCompleted = completedProfileLoadVersion.get() != loadVersion &&
                completedProfileSignInGeneration == signIn.generation &&
                completedProfileWriteGeneration == writeGeneration
            val retryCompleted = completedProfileRetryVersion.get() != retryVersion &&
                completedProfileRetrySignInGeneration == signIn.generation &&
                completedProfileRetryWriteGeneration == writeGeneration
            if (fullLoadCompleted || retryCompleted) return@withLock
            val isCurrentLoad = {
                isCurrent(signIn) &&
                    signIn !in profileDeletions.value &&
                    profileWriteGeneration.get() == writeGeneration &&
                    isUndeletedSince(signIn, deletionAtStart)
            }
            _isLoadingProfile.update { true }
            try {
                runSuspendCatching {
                    withContext(ioDispatcher) {
                        val fetched = pubkyService.fetchPubkyProfileWithRevision(signIn.publicKey)
                            ?: return@withContext null
                        val stored = pubkyStore.data.first()
                        val pendingAvatar = if (signIn.publicKey in stored.pubkyAppAvatarPending) {
                            stored.avatarToMove(signIn.publicKey, readCopyForLoad(signIn.publicKey).getOrNull())
                        } else {
                            null
                        }
                        val profile = PubkyProfile.fromPubkyProfile(signIn.publicKey, fetched.profile).let {
                            it.copy(imageUrl = it.imageUrl ?: pendingAvatar)
                        }
                        // Bitkit's copy can still be a former profile's, so its tags wait for the ordinary load, and a
                        // save before that reads them itself.
                        LoadedProfile(profile, fetched.revision, tagsUnread = true)
                    }
                }.onSuccess { loaded ->
                    if (loaded == null) {
                        pendingProfileRetrySignIn.compareAndSet(signIn, null)
                        return@onSuccess
                    }
                    val installed = synchronized(profileStateLock) {
                        if (!isCurrentLoad()) return@synchronized false
                        ownProfileRevision.value = loaded.revision
                        tagsReadEpoch.incrementAndGet()
                        tagsUnavailable = loaded.tagsUnread
                        isCopyUnseen = loaded.isCopyUnseen
                        _profile.value = loaded.profile
                        missingProfile.value = null
                        true
                    }
                    if (!installed) {
                        Logger.debug(
                            "Skipped stale reconnect profile refresh for '${redacted(signIn.publicKey)}'",
                            context = TAG,
                        )
                        return@onSuccess
                    }
                    pendingProfileRetrySignIn.compareAndSet(signIn, null)
                    if (isCurrentLoad()) invalidateReadOnlyProfile()
                    runSuspendCatching {
                        updateStoreWhile(signIn) {
                            it.copy(pubkyAppProfileOwners = it.pubkyAppProfileOwners + signIn.publicKey)
                        }
                    }.onFailure { Logger.warn("Failed to record pubky.app profile owner", it, context = TAG) }
                    cacheMetadata(loaded.profile, isCurrentLoad)
                    // Keep any recorded deletion marker and public-endpoint hold intact during background discovery.
                    val hasDeletedRecord = runSuspendCatching { settingsStore.deletedPubkyProfile.first() }
                        .getOrDefault(signIn.publicKey) != null
                    if (!hasDeletedRecord) endProfileSetup(isOnPubkyApp = true, isCurrentLoad)
                }.onFailure {
                    Logger.warn("Failed to check recreated profile on reconnect", it, context = TAG)
                }
                completedProfileRetrySignInGeneration = signIn.generation
                completedProfileRetryWriteGeneration = writeGeneration
                completedProfileRetryVersion.incrementAndGet()
            } finally {
                _isLoadingProfile.update { false }
            }
        }
    }

    private suspend fun loadReadOnlyProfile() = withContext(ioDispatcher) {
        awaitInitialization()
        val generation = readOnlyProfileGeneration.get()
        loadProfileMutex.withLock {
            val isCurrentLoad = { readOnlyProfileGeneration.get() == generation && _publicKey.value == null }
            if (!isCurrentLoad()) return@withLock
            _isLoadingProfile.update { true }
            try {
                runSuspendCatching {
                    val secret = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
                        ?: adoptedSecretKeyHex() ?: return@runSuspendCatching null
                    val owner = pubkyService.publicKeyFromSecret(secret).ensurePubkyPrefix()
                    pubkyService.fetchPubkyProfileWithRevision(owner)
                        ?.let { PubkyProfile.fromPubkyProfile(owner, it.profile) }
                }.onSuccess { loaded ->
                    synchronized(readOnlyProfileLock) {
                        if (isCurrentLoad()) _readOnlyProfile.update { loaded }
                    }
                }.onFailure {
                    Logger.warn("Failed to load saved identity's public profile", it, context = TAG)
                }
            } finally {
                _isLoadingProfile.update { false }
            }
        }
    }

    suspend fun fetchRemoteProfile(publicKey: String): Result<PubkyProfile?> = runSuspendCatching {
        withContext(ioDispatcher) {
            val prefixedKey = publicKey.ensurePubkyPrefix()
            val copyRead = runSuspendCatching { readProfileCopy(prefixedKey) }
                .onFailure { Logger.warn("Failed to read Bitkit profile copy", it, context = TAG) }
            val copyData = copyRead.getOrNull()
            // Cleared before the read, so a failed lookup never leaves an earlier visit's base to save against.
            restoreBase = null
            val snapshot = readRetryingOnce(prefixedKey) { pubkyService.fetchPubkyProfileWithRevision(prefixedKey) }
            if (snapshot == null) {
                copyRead.getOrThrow()
                return@withContext copyData?.toPubkyProfile(prefixedKey)?.also {
                    restoreBase = RestoreBase(prefixedKey, it, revision = null, copy = copyData)
                }
            }
            val pendingAvatar = pubkyStore.data.first().avatarToMove(prefixedKey, copyData)
            PubkyProfile.fromPubkyProfile(prefixedKey, snapshot.profile).let {
                it.copy(tags = copyData?.tags.orEmpty(), imageUrl = it.imageUrl ?: pendingAvatar)
            }.also {
                restoreBase = RestoreBase(prefixedKey, it, snapshot.revision, tagsUnread = copyRead.isFailure)
            }
        }
    }

    /**
     * Resolves [publicKey]'s profile once, without retrying, for display only: the pubky.app one, or Bitkit's copy for
     * an identity that never published one there. A null or failed result is not proof that the profile does not exist.
     */
    suspend fun fetchDisplayProfile(publicKey: String): Result<PubkyProfile?> = runSuspendCatching {
        withContext(ioDispatcher) {
            val prefixedKey = publicKey.ensurePubkyPrefix()
            pubkyService.fetchPubkyProfileWithRevision(prefixedKey)
                ?.let { PubkyProfile.fromPubkyProfile(prefixedKey, it.profile) }
                ?: pubkyService.fetchBitkitProfileCopy(prefixedKey)?.toPubkyProfile(prefixedKey)
        }
    }.onFailure { Logger.warn("Failed to fetch display profile '${redacted(publicKey)}'", it, context = TAG) }

    // endregion

    // region Profile creation & editing

    /**
     * For a new pubky as its profile form opens. True when it has no homeserver record: there is no profile to read
     * then, and a sign-up within the next minute looks less.
     */
    suspend fun prepareSignUp(publicKey: String): Result<Boolean> = runSuspendCatching {
        withContext(ioDispatcher) {
            pubkyService.prepareSignUp(publicKey.ensurePubkyPrefix())
        }
    }.onFailure { Logger.warn("Failed to look up the new pubky's record", it, context = TAG) }

    /** Drops what an earlier read of a profile left to save against, for a form that reads none. */
    fun forgetRestoreBase() {
        restoreBase = null
    }

    fun discardPreparedSignUp() {
        runCatching { pubkyService.discardPreparedSignUp() }
            .onFailure { Logger.warn("Failed to discard the prepared sign-up", it, context = TAG) }
    }

    suspend fun deriveKeys(): Result<Pair<String, String>> = runSuspendCatching {
        withContext(ioDispatcher) {
            val secretKeyHex = deriveLocalSecretKeyFromWalletSeed()
            val rawKey = pubkyService.publicKeyFromSecret(secretKeyHex)
            val publicKeyZ32 = rawKey.ensurePubkyPrefix()
            Pair(publicKeyZ32, secretKeyHex)
        }
    }

    private suspend fun fetchHomegateSignupCode(): HomegateResponse =
        httpClient.post("${Env.homegateUrl}/ip_verification").body()

    /**
     * Creates the profile of [onlyFor], which has to be signed in, or with null of the wallet's own pubky, which signs
     * in for it. It writes nothing and fails with [PubkyProfileIdentityChangedError] while another one is signed in, or
     * where the key stored on this phone is another one's.
     */
    suspend fun createIdentity(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        avatarBytes: ByteArray?,
        onlyFor: String?,
    ): Result<Unit> = identityChange {
        val creation = IdentityCreation()
        var isComplete = false
        try {
            createIdentityAdmitted(name, bio, links, tags, avatarBytes, onlyFor, creation).getOrThrow()
            isComplete = true
        } finally {
            creation.signIn?.let {
                // The wallet waits for none that failed or was cancelled.
                if (!isComplete) unfinishedCreation.compareAndSet(it, null)
                finishIdentityCreation(it, creation.copyWithoutPhoto, creation.missingCopy)
            }
        }
    }

    // However the creation ended, once its sign-in has begun.
    private fun finishIdentityCreation(
        signIn: PubkySignIn,
        copyWithoutPhoto: PubkyProfileData?,
        missingCopy: MissingCopy?,
    ) {
        scope.launch {
            try {
                // The wallet waits for both, and only each single request ends by itself.
                withTimeoutOrNull(NEW_PROFILE_COPY_TIMEOUT) {
                    profileWrites(signIn.publicKey).run { copyOrder.withLock { pendingCopy } }?.join()
                    // An edit made meanwhile has a copy of its own.
                    copyWithoutPhoto?.let {
                        launchProfileCopy(it, signIn, onlyIfMissing = true, deletionAtStart = NO_DELETION_SENT)
                    }?.join()
                    // From here on a load or an edit reads the stored copy, also while the removal goes on. A newer
                    // creation of the same pubky has a missing copy of its own, which stays to come.
                    missingCopy?.isTried = true
                    // A later restore finds the identity signed in and loads nothing, so the removal runs here. It
                    // stays owed until it succeeds, and no public address goes out before.
                    removeLegacyPaymentEndpointsIfPending(signIn)
                }
            } finally {
                unfinishedCreation.compareAndSet(signIn, null)
            }
            // Neither the app nor the node opened a wallet for an identity that did not exist yet.
            if (isCurrent(signIn)) paykitWalletService.startIfInUse()
        }
    }

    // The wallet's own pubky is signed in already when an earlier try got as far as its sign-up.
    private suspend fun mayCreateProfile(onlyFor: String?): Boolean = withContext(ioDispatcher) {
        val signedIn = _publicKey.value
        if (onlyFor != null) return@withContext signedIn == onlyFor
        // With nobody signed in the stored key would sign in, and that can be another pubky's.
        val pubky = signedIn ?: keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)?.takeIf { it.isNotEmpty() }
            ?.let { pubkyService.publicKeyFromSecret(it) }
        pubky == null || isSeedPubky(pubky)
    }

    private suspend fun createIdentityAdmitted(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        avatarBytes: ByteArray?,
        onlyFor: String?,
        creation: IdentityCreation,
    ): Result<Unit> {
        val result = withInitializedLock {
            if (!mayCreateProfile(onlyFor)) {
                return@withInitializedLock Result.failure(PubkyProfileIdentityChangedError())
            }
            if (settingsStore.isPubkyProfileSetupPending.first() && _publicKey.value != null) {
                return@withInitializedLock runSuspendCatching {
                    withContext(ioDispatcher) {
                        val publicKey = requireNotNull(_publicKey.value) { "No active Pubky session" }
                        val saved = publishIdentityProfile(publicKey, name, bio, links, tags, avatarBytes)
                        signInCreatedIdentity(publicKey, saved, avatarBytes != null, creation) to saved
                    }
                }
            }

            var shouldRevokeSessionOnFailure = false
            try {
                val creationResult = runSuspendCatching {
                    withContext(ioDispatcher) {
                        settingsStore.setPubkyProfileSetupPending(false)
                        val publicKeyZ32 = _publicKey.value
                            ?: createLocalIdentitySession { shouldRevokeSessionOnFailure = true }

                        val saved = publishIdentityProfile(publicKeyZ32, name, bio, links, tags, avatarBytes)
                        shouldRevokeSessionOnFailure = false
                        signInCreatedIdentity(publicKeyZ32, saved, avatarBytes != null, creation) to saved
                    }
                }
                if (creationResult.isFailure) revokeIncompleteIdentitySessionIfNeeded(shouldRevokeSessionOnFailure)
                creationResult
            } catch (error: CancellationException) {
                revokeIncompleteIdentitySessionIfNeeded(shouldRevokeSessionOnFailure)
                throw error
            }
        }

        val (signIn, saved) = result.getOrElse { return Result.failure(it) }
        scope.launch {
            if (isCurrent(signIn)) loadContactRecords()
        }
        val tagError = if (saved.isNew && avatarBytes != null) {
            addAvatar(avatarBytes, saved, tags, signIn, creation)
        } else {
            saved.tagError
        }
        // Its sign-in can end meanwhile, as while the photo goes out, and nothing more is set up for it then.
        if (!isCurrent(signIn)) return Result.failure(PubkyContactError.SignInChanged)
        return tagError?.let { Result.failure(it) } ?: Result.success(Unit)
    }

    /**
     * Saves a profile [created] for [signIn] once more with its avatar, which pubky.app takes only for a profile it
     * has. Without the avatar the profile stays as it was created. Returns the error of [tags] that are still unsaved.
     */
    private suspend fun addAvatar(
        avatarBytes: ByteArray,
        created: SavedProfile,
        tags: List<String>,
        signIn: PubkySignIn,
        creation: IdentityCreation,
    ): Throwable? {
        val profile = created.profile
        // The profile can be deleted while the avatar goes out.
        val base = ProfileEditBase(
            profile,
            created.revision,
            tagsUnread = created.tagsUnread == true,
            signIn = signIn,
            deletionGeneration = NO_DELETION_SENT,
        )
        return runSuspendCatching {
            val imageUrl = uploadAvatar(avatarBytes, signIn = signIn).getOrThrow()
            saveProfile(profile.name, profile.bio, profile.links, tags, imageUrl, base).getOrThrow()
            creation.copyWithoutPhoto = null
            null
        }.getOrElse {
            if (it is PubkyProfileTagsNotSavedError) return it
            Logger.warn("Failed to add the avatar of a new profile", it, context = TAG)
            created.tagError
        }
    }

    private suspend fun createLocalIdentitySession(markSessionCreated: () -> Unit): String {
        keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        val storedSecretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
        if (!storedSecretKeyHex.isNullOrEmpty()) {
            signingInWithSavedKey { pubkyService.signIn(storedSecretKeyHex) }
            return pubkyService.publicKeyFromSecret(storedSecretKeyHex).ensurePubkyPrefix()
        }

        val (publicKey, secretKeyHex) = deriveKeys().getOrThrow()
        val signupDetails: Pair<String, String?> = Env.e2eHomeserverPubky?.let { it to null }
            ?: fetchHomegateSignupCode().let { it.homeserverPubky to it.signupCode }

        markSessionCreated()
        runSuspendCatching {
            pubkyService.signUp(secretKeyHex, signupDetails.first, signupDetails.second)
        }.getOrElse {
            // The sign-up was tried again already, and a sign-in needs the same connection.
            if (it.isPubkyConnectionFailure()) throw it
            Logger.warn("Retrying sign in after sign up failed", it, context = TAG)
            pubkyService.signIn(secretKeyHex)
        }
        return publicKey
    }

    private suspend fun publishIdentityProfile(
        publicKey: String,
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        avatarBytes: ByteArray?,
    ): SavedProfile {
        // A restore saves against the pubky.app profile its form was filled from; without one it creates the profile.
        val restore = restoreBase?.takeIf { it.publicKey == publicKey }
        val base = restore?.profile?.takeIf { restore.revision != null }
        // A new profile gets its avatar once it is there, see [addAvatar].
        val avatarUrl = avatarBytes?.takeIf { base != null }?.let { bytes ->
            uploadAvatar(bytes, publicKey)
                .onFailure { Logger.warn("Failed to upload the avatar of a restored profile", it, context = TAG) }
                .getOrNull()
        }
        val saved = runSuspendCatching {
            writeProfile(
                publicKey = publicKey,
                name = name,
                bio = bio,
                links = links,
                tags = tags,
                imageUrl = avatarUrl ?: restore?.profile?.imageUrl,
                base = base,
                expectedRevision = restore?.revision,
                tagsUnread = restore?.tagsUnread == true,
            )
        }.getOrElse {
            if (!it.isPubkyConcurrentUpdate()) throw it
            throw PubkyProfileChangedError(it)
        }
        restoreBase = null
        val writes = profileWrites(publicKey)
        // A profile made from Bitkit's copy has its tags there, also where they weren't saved again.
        val isInCopy = restore != null && writes.missingCopy == null
        val isCopyMissing = saved.owedCopy != null || saved.tagError != null && !isInCopy
        // The profile shows without the tags of a copy that is there, or that another phone saves, so an edit reads it.
        if (base == null && (isCopyMissing || saved.tagError != null && restore != null)) saved.tagsUnread = true
        // Before the sign-in shows, so none of its loads takes an earlier profile's copy for this one's.
        if (base == null) {
            val missing = MissingCopy(saved.profile.toProfileData(), restore?.copy)
            writes.missingCopy = missing.takeIf { isCopyMissing }
        }
        return saved
    }

    private suspend fun signInCreatedIdentity(
        publicKey: String,
        saved: SavedProfile,
        hasPhoto: Boolean,
        creation: IdentityCreation,
    ): PubkySignIn {
        val createdProfile = saved.profile
        startSignIn(publicKey, isCreated = true)
        creation.signIn = unfinishedCreation.value
        val writes = profileWrites(publicKey)
        // The sign-in before, which sends none any more, may have deleted the profile since it was published.
        val mayBeDeleted = writes.deletionsSent != saved.deletionsSent
        if (mayBeDeleted) writes.missingCopy = null
        val owedCopy = saved.owedCopy.takeUnless { mayBeDeleted }
        creation.missingCopy = writes.missingCopy
        val signIn = currentSignIn()
        if (saved.isNew && hasPhoto) {
            // The save of the photo writes the copy with it, and would wait for this one.
            creation.copyWithoutPhoto = owedCopy
        } else if (signIn != null && owedCopy != null) {
            // Before the profile shows, so an edit's copy always comes after this one.
            launchProfileCopy(owedCopy, signIn, deletionAtStart = NO_DELETION_SENT)
        }
        installSavedProfile(saved, mayBeDeleted = mayBeDeleted)
        cacheMetadata(createdProfile) { signIn?.let(::isCurrent) == true }
        settingsStore.setPubkyProfileSetupPending(false)
        signIn?.let { markDeletion(DeletionMark.Created(it, saved.deletionsSent)) }
        notifyBackupStateChanged()
        Logger.info("Created identity for '${redacted(publicKey)}'", context = TAG)
        return checkNotNull(currentSignIn())
    }

    private suspend fun revokeIncompleteIdentitySessionIfNeeded(shouldRevokeSession: Boolean) {
        if (!shouldRevokeSession) return
        discardAbandonedSession()
    }

    // Whole, inside NonCancellable: a cancelled sign-up discards its session all the same.
    private suspend fun discardAbandonedSession(): Boolean = withContext(NonCancellable + ioDispatcher) {
        tearingDown {
            val revocationError = runSuspendCatching { pubkyService.signOut() }.exceptionOrNull()
                ?: return@tearingDown false

            Logger.warn("Failed to revoke abandoned Pubky session", revocationError, context = TAG)
            runSuspendCatching { pubkyService.clearSessionAccess() }.onFailure {
                Logger.warn("Failed to forget abandoned Pubky session access", it, context = TAG)
                clearLocalState()
            }.isFailure
        }
    }

    /** Uploads an avatar for [publicKey] while signing up, else for [signIn]; fails once that sign-in has ended. */
    suspend fun uploadAvatar(
        imageBytes: ByteArray,
        publicKey: String? = null,
        signIn: PubkySignIn? = null,
    ): Result<String> = identityChange {
        withContext(ioDispatcher) {
            if (publicKey == null && signIn == null) throw PubkyContactError.SignInChanged
            val identity = publicKey ?: checkNotNull(signIn).publicKey
            runSuspendCatching {
                requireNotNull(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)) {
                    "No session available"
                }
                val compressed = compressAvatar(imageBytes)
                signIn?.let { requireCurrent(it) }
                withPubkyAppScope(signIn) { pubkyService.uploadPubkyAppAvatar(compressed, "image/jpeg", identity) }
            }.getOrElse {
                if (signIn != null) requireCurrentAfterFailure(signIn)
                throw it
            }
        }
    }

    /**
     * The profile and pubky.app revision an edit starts from, and the sign-in it belongs to; its save is checked
     * against that revision and fails once that sign-in has ended.
     */
    fun profileEditBase() = synchronized(profileStateLock) {
        val signIn = currentSignIn()
        ProfileEditBase(
            _profile.value,
            ownProfileRevision.value,
            tagsUnread = tagsUnavailable || isCopyUnseen,
            signIn = signIn,
            deletionGeneration = profileDeletionGeneration(signIn),
        )
    }

    suspend fun saveProfile(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        imageUrl: String?,
    ): Result<Unit> = saveProfile(name, bio, links, tags, imageUrl, profileEditBase())

    suspend fun saveProfile(
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        imageUrl: String?,
        editBase: ProfileEditBase,
    ): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            // Read signed out, or its sign-in ended before the save began: that is the sign-out's, as for a
            // contact write.
            val signIn = editBase.signIn ?: throw PubkyContactError.SignInChanged
            requireCurrent(signIn)
            // Any failure once the sign-in ended, or while a teardown runs, is the teardown's too.
            runSuspendCatching {
                requireNotNull(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)) {
                    "No session available"
                }
                val pk = signIn.publicKey
                val saveEpoch = profileSaveEpoch.get()
                val readEpoch = tagsReadEpoch.get()
                val saved = runSuspendCatching {
                    writeProfile(
                        pk,
                        name,
                        bio,
                        links,
                        tags,
                        imageUrl,
                        base = editBase.profile.takeIf { editBase.revision != null },
                        expectedRevision = editBase.revision,
                        // Another phone can have changed the tags of a copy left without its profile.
                        tagsUnread = editBase.tagsUnread || editBase.revision == null,
                        signIn = signIn,
                        keepsDeletion = editBase.keepsDeletion && editBase.revision == null,
                        openedTags = editBase.profile?.tags.orEmpty(),
                        triedTags = editBase.triedTags,
                        deletionAtStart = editBase.deletionGeneration,
                    )
                }.getOrElse {
                    if (!it.isPubkyConcurrentUpdate()) throw it
                    val isDeletionOpen = isProfileDeletionOpen.first()
                    // A session change while the save ran leaves the new session's revision alone.
                    synchronized(profileStateLock) {
                        if (isCurrent(signIn)) {
                            ownProfileRevision.value = null
                            // Nothing was saved, so what an open deletion withdrew stays withdrawn.
                            scope.launch { if (isDeletionOpen) reloadAfterFailedDeletion(signIn) else loadProfile() }
                        }
                    }
                    throw PubkyProfileChangedError(it)
                }
                // A session change while the save ran leaves the new session's profile alone, and the save reports it.
                if (!installSavedProfile(saved, signIn, editBase.deletionGeneration)) {
                    requireCurrent(signIn)
                    // A profile deletion was sent meanwhile, and what is left of the profile is for a load to show.
                    throw saved.tagError ?: PubkyProfileDeletionOpenError
                }
                val writeGeneration = profileWriteGeneration.get()
                saved.laterCopy?.let {
                    showCopyTags(it, signIn) {
                        // A save moves its epoch on twice, so no other one ran since.
                        profileSaveEpoch.get() == saveEpoch + 2 && tagsReadEpoch.get() == readEpoch &&
                            profileWriteGeneration.get() == writeGeneration &&
                            isUndeletedSince(signIn, editBase.deletionGeneration)
                    }
                }
                cacheMetadata(saved.profile) { isCurrent(signIn) }
                notifyBackupStateChanged()
                saved.tagError?.let { throw it }
            }.getOrElse {
                requireCurrentAfterFailure(signIn)
                throw it
            }
        }
    }

    /**
     * Deletes the profile as [deleteProfile] does, and once more with a fresh session where one can help. The deletion
     * is under way until both are over, so nothing is paid between them.
     */
    suspend fun deleteProfileWithSessionRetry(
        signIn: PubkySignIn? = currentSignIn(),
        endsSubscriptions: Boolean = false,
    ): Result<ProfileDeletion> = whileDeletingProfile(signIn) { deleteProfileRetrying(signIn, endsSubscriptions) }

    // One within another counts for itself.
    private suspend fun <T> whileDeletingProfile(signIn: PubkySignIn?, delete: suspend () -> T): T {
        val isFirst = profileDeletions.getAndUpdate { it.plusElement(signIn) }.isEmpty()
        if (isFirst) paykitWalletService.allowDeletionSend()
        return try {
            delete()
        } finally {
            profileDeletions.update { it.minusElement(signIn) }
        }
    }

    private suspend fun deleteProfileRetrying(
        signIn: PubkySignIn?,
        endsSubscriptions: Boolean,
    ): Result<ProfileDeletion> = withContext(ioDispatcher) {
        val initialResult = deleteProfileOnce(signIn, endsSubscriptions)
        if (initialResult.isSuccess) return@withContext initialResult
        // The deletion's own sign-out failed and ended the sign-in itself: its error is the result, never a retry.
        (initialResult.exceptionOrNull() as? SignOutFailure)?.let { return@withContext Result.failure(it.error) }
        // Another identity is signed in now: a retry would delete its profile.
        if (initialResult.exceptionOrNull()?.hasCause(PubkyContactError.SignInChanged) == true) {
            return@withContext initialResult
        }
        // A fresh session ends neither a subscription nor that another phone goes on with the wallet, and brings
        // nothing the wallet still waits for, as reading its feed or a payment takes none.
        val error = initialResult.exceptionOrNull()
        val isPaused = error != null && PaykitWalletService.isFromPause(error)
        val isSubscribed = error is PubkyContactError.ActiveSubscription ||
            error == PubkyContactError.SubscriptionsToEnd
        val isWalletWaiting = error is PaykitRequestsError.NotUpToDate ||
            error is PaykitRequestsError.DeletionTimeout || error is PaykitRequestsError.PaymentUnderWay
        if (isPaused || isSubscribed || isWalletWaiting) {
            return@withContext initialResult
        }

        // A refresh after the sign-in ended would sign it back in or refresh the next identity's session.
        if (!isStillOn(signIn)) return@withContext Result.failure(PubkyContactError.SignInChanged)
        // Begun signed out: a refresh would sign the stored identity in, which this deletion never started on.
        if (signIn == null) return@withContext initialResult
        val refreshed = refreshSessionIfPossible(signIn)
        // Ended, or a teardown ran, before or during the refresh: the deletion is the sign-out's.
        if (refreshed.exceptionOrNull() == PubkyContactError.SignInChanged) {
            return@withContext Result.failure(PubkyContactError.SignInChanged)
        }
        if (!refreshed.getOrDefault(false)) return@withContext initialResult

        // The retry keeps the starting sign-in: one made meanwhile is another identity's, not this deletion's.
        deleteProfile(signIn, endsSubscriptions)
    }

    /**
     * Deletes the profile of [signIn] and signs it out. Once that sign-in ends, each later step is skipped and it
     * fails with [PubkyContactError.SignInChanged], so the next identity keeps its profile and stays signed in.
     * Without a sign-in, as while a deferred restore waits, it changes nothing and fails with
     * [PubkyIdentityUnavailableError], so the profile and contacts are never left behind by a bare sign-out.
     * Each destructive step runs through [whileSignedIn], so none acts on an identity this deletion did not start on.
     * The subscriptions still running end first, once the user was told so, as [endsSubscriptions] says.
     */
    suspend fun deleteProfile(
        signIn: PubkySignIn? = currentSignIn(),
        endsSubscriptions: Boolean = false,
    ): Result<ProfileDeletion> =
        // A sign-out failure is its own error: SignInChanged when another sign-out overtook it, else what to report.
        deleteProfileOnce(signIn, endsSubscriptions).recoverCatching { throw (it as? SignOutFailure)?.error ?: it }

    private suspend fun deleteProfileOnce(signIn: PubkySignIn?, endsSubscriptions: Boolean): Result<ProfileDeletion> {
        var isSettled = false
        val progress = DeletionProgress()
        try {
            return deleteProfileSteps(signIn, endsSubscriptions, progress).also { isSettled = true }
        } finally {
            withContext(NonCancellable) {
                // A cancelled deletion that left the profile publishes its public endpoints again.
                if (!isSettled && signIn != null) markDeletion(DeletionMark.Kept(signIn, progress))
                deletionMarkMutex.withLock { recordedDeletions -= progress }
            }
        }
    }

    private suspend fun deleteProfileSteps(
        signIn: PubkySignIn?,
        endsSubscriptions: Boolean,
        progress: DeletionProgress,
    ): Result<ProfileDeletion> = identityChange {
        whileDeletingProfile(signIn) { deleteProfileAndSignOut(signIn, endsSubscriptions, progress) }
    }.fold(
        onSuccess = { Result.success(it) },
        onFailure = { error ->
            // The deletion's own sign-out ends the sign-in even when it fails: its error is kept for the caller.
            if (error is SignOutFailure) return@fold Result.failure(error)
            // Ended, or failed while a teardown cleared the session: that is the teardown's.
            if (!isStillOn(signIn) || teardowns.get() > 0) return@fold Result.failure(PubkyContactError.SignInChanged)
            // A profile that stays publishes its public endpoints again; a cancellation here still cancels.
            if (signIn != null) {
                runSuspendCatching { markDeletion(DeletionMark.Kept(signIn, progress)) }
                    .onFailure { Logger.warn("Failed to resume public endpoints of a kept profile", it, context = TAG) }
            }
            Result.failure(error)
        },
    )

    private class SignOutFailure(val error: Throwable) : AppError(error.message, error)

    private suspend fun deleteProfileAndSignOut(
        signIn: PubkySignIn?,
        endsSubscriptions: Boolean,
        progress: DeletionProgress,
    ): ProfileDeletion {
        if (signIn == null) throw PubkyIdentityUnavailableError
        val hadWallet = withContext(ioDispatcher) {
            requireNotNull(keychain.loadString(Keychain.Key.PAYKIT_SESSION.name)) {
                "No session available"
            }
            // Asked once, before anything goes.
            val isRings = whileSignedIn(signIn) { readsRingAdoptedIdentity() }
            progress.isRings = isRings
            // Before anything goes, as one that can't be looked up can't be deleted either.
            if (!isRings) whileSignedIn(signIn) { fetchProfileRevision(signIn) }
            // Opening the wallet here can restore an enrollment the screen never saw.
            val hasWallet = whileSignedIn(signIn) {
                // Known also while the wallet is closed, as while the user goes on with it here.
                requireNotPaused()
                // Before anything goes, so a phone that can't save it keeps all: the subscriptions once they may end,
                // else the contacts and the addresses, as a deletion not told to end any can still be refused.
                if (endsSubscriptions) recordDeletion(signIn, progress)
                requireDeletableWallet(signIn, endsSubscriptions)
            }
            whileSignedIn(signIn) { clearSessionContactProfiles() }
            whileSignedIn(signIn) {
                recordDeletion(signIn, progress)
                progress.hasWithdrawn = true
                // Before the profile goes, as the deletion can end before the sign-out that removes them.
                // Whole, or a cancellation between its writes would leave it noted without this deletion knowing.
                withContext(NonCancellable) {
                    if (noteLegacyWithdrawal(signIn.publicKey, isOwed = true)) progress.hasNotedRemoval = true
                }
                runSuspendCatching { paykitWalletService.withdrawPublicEndpoints() }.onFailure {
                    // Another phone took over since the check.
                    if (PaykitWalletService.isFromPause(it)) throw it
                    Logger.warn("Failed to withdraw public endpoints", it, context = TAG)
                }
            }
            // The wallet can also hear of the other phone without a refusal.
            requireNotPaused()
            // Whom the wallet has besides these is known only once it is asked.
            whileDeleting(_contacts.value.map { it.publicKey }) { deleteAllContacts(signIn) }
            profileWrites(signIn.publicKey).mutex.withLock {
                // First, so a deletion that fails or is cancelled before its request leaves nothing of it open.
                // Looked up again, as an outdated one is refused, which would leave the deletion open.
                val revision = if (isRings) null else whileSignedIn(signIn) { fetchProfileRevision(signIn) }
                currentCoroutineContext().ensureActive()
                whileSignedIn(signIn) { moveProfileDeletionGeneration(signIn) }
                try {
                    // An avatar still to be moved never goes to the next profile. Bitkit's copy has it where it stays.
                    withContext(NonCancellable) { forgetAvatarToMove(signIn) }
                    if (!isRings) {
                        progress.mayBeDeleted = true
                        // Before the sign-in is checked, so a creation that ends it sees this or stops it.
                        profileWrites(signIn.publicKey).deletionsSent++
                        whileSignedIn(signIn) { deletePubkyAppProfile(signIn, revision) }
                        // Only the request's success changes the sharing preference.
                        val isRecorded = withContext(NonCancellable) { markDeletion(DeletionMark.Deleted(signIn)) }
                        if (!isRecorded) throw PubkyContactError.SignInChanged
                    }
                    whileSignedIn(signIn) { pubkyService.deleteBitkitProfileCopy(signIn.publicKey) }
                    profileWrites(signIn.publicKey).missingCopy = null
                } finally {
                    moveProfileDeletionGeneration(signIn)
                    // Also when it failed: a load from before it is not taken for what is there now.
                    profileWriteGeneration.incrementAndGet()
                }
            }
            hasWallet
        }
        // Checked again under the sign-out's lock, so a sign-in made just before it is left alone.
        val withdrawn = whileSignedIn(signIn) {
            signOutWithWithdrawal(signIn, whileSignedOut = false, isProfileDeleted = true)
                .getOrElse { throw SignOutFailure(it) }
        }
        return if (progress.mayBeDeleted && hadWallet && !withdrawn) {
            ProfileDeletion.ADDRESSES_UNCONFIRMED
        } else {
            ProfileDeletion.COMPLETE
        }
    }

    private suspend fun recordDeletion(signIn: PubkySignIn, progress: DeletionProgress) {
        if (progress.recordedAt != null) return
        withContext(NonCancellable) {
            if (!markDeletion(DeletionMark.Deleting(signIn, progress))) throw PubkyContactError.SignInChanged
        }
    }

    private suspend fun makeDeletionRecord(mark: DeletionMark.Deleting) {
        val deletion = mark.deletion
        if (!deletion.isRings) {
            val earlier = runSuspendCatching { settingsStore.deletedPubkyProfile.first() }
            settingsStore.setDeletedPubkyProfile(mark.signIn.publicKey)
            // One that can't be read may be an earlier deletion's.
            if (earlier.isSuccess && earlier.getOrNull() != mark.signIn.publicKey) {
                deletion.recordedAt = profileDeletionGeneration(mark.signIn)
            }
        }
        recordedDeletions[deletion] = mark.signIn
    }

    /** Ends what a deletion that left the profile began. False when there is nothing to end, or not by this one. */
    private suspend fun endKeptDeletion(mark: DeletionMark.Kept): Boolean {
        val deletion = mark.deletion
        recordedDeletions -= deletion
        if (!deletion.isOnlyWithdrawn) return false
        val other = recordedDeletions.entries.firstOrNull { it.value == mark.signIn }?.key
        if (other != null) {
            other.takeOver(deletion)
            return false
        }
        if (!endDeletionRecord(mark)) return false
        if (deletion.hasNotedRemoval) noteLegacyWithdrawal(mark.signIn.publicKey, isOwed = false)
        paykitWalletService.resumePublicEndpoints()
        return true
    }

    /** Whether no record is left of a deletion that stopped before its request, which ends only the one it made. */
    private suspend fun endDeletionRecord(mark: DeletionMark.Kept): Boolean {
        if (mark.deletion.isRings) return true
        if (mark.deletion.recordedAt == null) {
            // A retry may have stopped before reaching the request that an earlier deletion sent.
            val deleted = runSuspendCatching { settingsStore.deletedPubkyProfile.first() }.getOrElse { return false }
            return deleted != mark.signIn.publicKey
        }
        // Another deletion may have sent its request since.
        if (profileDeletionGeneration(mark.signIn) != mark.deletion.recordedAt) return false
        forgetDeletionRecord()
        return true
    }

    private fun requireNotPaused() {
        if (paykitWalletService.isPaused.value) throw PaykitRequestsError.WalletPaused()
    }

    /**
     * Only the open wallet tells whether another phone goes on with it and which subscriptions still run. So the
     * profile goes without one only where this phone can't have any: another phone can be using it, also while this one
     * never opened its wallet.
     */
    private suspend fun requireDeletableWallet(signIn: PubkySignIn, endsSubscriptions: Boolean): Boolean {
        if (awaitWallet(signIn)) {
            paykitWalletService.requireDeletableProfile(endsSubscriptions)
            return true
        }
        if (paykitWalletService.mayHoldWallet(signIn.publicKey)) throw PaykitWalletClosedError()
        return false
    }

    /** Whether a profile deletion is under way, its sign-out included. */
    fun isDeletingProfile(): Boolean = profileDeletions.value.isNotEmpty()

    /** Waits for a profile deletion under way, its sign-out included. */
    suspend fun awaitProfileDeletion() {
        profileDeletions.first { it.isEmpty() }
    }

    /** Moves on as a request that deletes the profile goes out, and once more as it is over. */
    fun profileDeletionGeneration(signIn: PubkySignIn?): Long =
        synchronized(profileDeletionGenerations) { profileDeletionGenerations[signIn] ?: 0L }

    /** Whether no request that deletes the profile was under way at the generation [startedAt], or went out since. */
    private fun isUndeletedSince(signIn: PubkySignIn?, startedAt: Long): Boolean =
        startedAt % 2 == 0L && profileDeletionGeneration(signIn) == startedAt

    private fun moveProfileDeletionGeneration(signIn: PubkySignIn) = synchronized(profileDeletionGenerations) {
        profileDeletionGenerations[signIn] = profileDeletionGeneration(signIn) + 1
    }

    /**
     * Every write of the profile deletion record, and the public endpoint stop or resume tied to it. Runs under the
     * lock a teardown waits on, only for a sign-in still current with no teardown under way, so a teardown that began
     * first is seen here and one that begins after clears this. A live profile clears the record only while no
     * deletion began since it was read. False when it was skipped.
     */
    private suspend fun markDeletion(mark: DeletionMark): Boolean = deletionMarkMutex.withLock {
        val signIn = mark.signIn
        if (signIn != null && (!isStillOn(signIn) || teardowns.get() > 0)) return@withLock false
        when (mark) {
            is DeletionMark.Deleting -> makeDeletionRecord(mark)
            is DeletionMark.Deleted -> stopSharingPublicEndpoints()

            is DeletionMark.Live -> {
                val startedAt = mark.deletionAtStart
                if (!isUndeletedSince(signIn, startedAt)) return@withLock false
                // The record of a deletion under way is made before its request.
                if (isDeletingProfile()) return@withLock false
                val deleted = runSuspendCatching { settingsStore.deletedPubkyProfile.first() }.getOrNull()
                    ?: return@withLock true
                Logger.info("Found a live profile after deleting '${redacted(deleted)}'", context = TAG)
                forgetDeletionRecord()
                paykitWalletService.resumePublicEndpoints()
            }

            // A deletion that failed after withdrawing left the endpoints withdrawn, recorded or not.
            is DeletionMark.Created -> {
                // One begun under the sign-in before may have taken it, over or not: a later load tells what is left.
                if (profileWrites(mark.signIn.publicKey).deletionsSent != mark.deletionsSent) return@withLock false
                forgetDeletionRecord()
                paykitWalletService.resumePublicEndpoints()
            }

            is DeletionMark.Kept -> return@withLock endKeptDeletion(mark)
            DeletionMark.TornDown -> forgetDeletionRecord()
        }
        true
    }

    private suspend fun forgetDeletionRecord() {
        runSuspendCatching { settingsStore.setDeletedPubkyProfile(null) }
            .onFailure { Logger.warn("Failed to clear the profile deletion", it, context = TAG) }
    }

    private suspend fun stopSharingPublicEndpoints() {
        runSuspendCatching {
            settingsStore.update {
                it.copy(
                    sharesPublicPaykitEndpoints = false,
                    hasConfirmedPublicPaykitEndpoints = false,
                    // Named by now, or whose it was can't be told any more.
                    publicPaykitCleanupPending = false,
                )
            }
        }.onFailure { Logger.warn("Failed to clear public endpoint sharing", it, context = TAG) }
    }

    private fun isStillOn(signIn: PubkySignIn?): Boolean =
        // Without a sign-in, one made since is another identity's.
        if (signIn == null) currentSignIn() == null else isCurrent(signIn)

    private suspend fun <T> whileSignedIn(signIn: PubkySignIn?, step: suspend () -> T): T {
        if (!isStillOn(signIn)) throw PubkyContactError.SignInChanged
        return step()
    }

    /**
     * A wallet set up here holds the identity's contacts and subscriptions: a deletion waits for it, and fails rather
     * than leave them kept while it may still open, as without a connection. False for one that can't open here (Paykit
     * off, no Dispatch, a session-only key, never set up here, another signer), see [requireDeletableWallet].
     */
    private suspend fun awaitWallet(signIn: PubkySignIn): Boolean {
        if (!paykitWalletService.canOpen()) return false
        val isOpen = withTimeoutOrNull(CONTACTS_WALLET_OPEN_TIMEOUT) { awaitContactsAvailable() } == true
        if (!isOpen) {
            requireCurrentAfterFailure(signIn)
            if (paykitWalletService.mayOpenAgain(signIn.publicKey)) throw PaykitWalletClosedError()
            return false
        }
        requireCurrent(signIn)
        return true
    }

    private suspend fun deleteWalletContacts(signIn: PubkySignIn) {
        val canOpen = awaitWallet(signIn)
        runSuspendCatching {
            // Its allow list went with the account: what is left of the contacts is on this phone.
            if (paykitWalletService.isAccountLost()) {
                Logger.info("Skipped deleting contacts of a Paykit account its server lost", context = TAG)
            } else {
                deleteListedContacts(signIn)
            }
        }.getOrElse {
            if (it !is PaykitWalletClosedError) throw it
            // A teardown that closed the wallet ends this deletion, as for the other wallet writes.
            requireCurrentAfterFailure(signIn)
            if (teardowns.get() > 0) throw PubkyContactError.SignInChanged
            if (canOpen || paykitWalletService.mayHoldWallet(signIn.publicKey)) throw it
            Logger.debug("Skipped deleting contacts of a Paykit wallet that can't open", context = TAG)
        }
    }

    private suspend fun deleteListedContacts(signIn: PubkySignIn) {
        // The wallet's own list, as the one shown can still be loading.
        val contacts = whileSignedIn(signIn) {
            withTimeoutOrNull(CONTACTS_WALLET_OPEN_TIMEOUT) { paykitWalletService.contacts() }
                ?: throw PaykitRequestsError.DeletionTimeout()
        }
        whileDeleting(contacts) {
            notingDeletion(signIn) { note, noteStaying ->
                whileSignedIn(signIn) { paykitWalletService.deleteAllContacts(note, noteStaying) }
            }
        }
    }

    private suspend fun deleteAllContacts(signIn: PubkySignIn) = contactWriteMutex.withLock {
        whileSignedIn(signIn) { deleteWalletContacts(signIn) }
        // A sign-out or switch on the way ends the deletion: the contacts now are the next identity's.
        requireCurrent(signIn)
        val listed = _contacts.value.map { it.publicKey }
        val key = ringKey(signIn.publicKey)
        pubkyStore.update { data ->
            // Checked as the store applies the write, as for an upsert.
            if (!isCurrent(signIn)) return@update data
            // Also those not on the list yet, or the stored backup would bring them back, and those the wallet had when
            // it last told, as it can't any more once its server lost the account.
            val lastSeen = data.contactNames.keys.takeIf { data.ownerPublicKey == signIn.publicKey }.orEmpty()
            val unlisted = data.ringContacts[key].orEmpty().map { it.publicKey } +
                data.contactEdits[key].orEmpty().keys + lastSeen
            data.copy(
                contactEdits = data.withEdits(key, emptyMap()),
                contactNames = emptyMap(),
                contactImages = emptyMap(),
                contactsWithApp = data.contactsWithApp - key,
                ringContacts = data.ringContacts - key,
                deletedContacts = data.withDeleted(signIn, listed + unlisted),
            )
        }
        notifyBackupStateChanged()
        synchronized(contactsLock) {
            requireCurrent(signIn)
            // Lookups started while the wallet deleted must not bring a profile back once a contact is added again.
            clearSessionContactProfiles()
            updateContacts { emptyList() }
        }
        markContactsLoaded(signIn)
        Logger.info("Deleted all contacts", context = TAG)
    }

    private suspend fun fetchProfileRevision(signIn: PubkySignIn): String? =
        pubkyService.fetchPubkyProfileWithRevision(signIn.publicKey)?.revision

    /** Deletes the profile at [revision]; without one there is none. */
    private suspend fun deletePubkyAppProfile(signIn: PubkySignIn, revision: String?) {
        if (revision == null) return
        val publicKey = signIn.publicKey
        runSuspendCatching {
            withPubkyAppScope(signIn) { pubkyService.deletePubkyProfile(revision, publicKey) }
        }.getOrElse {
            if (!it.isPubkyConcurrentUpdate()) throw it
            val current = fetchProfileRevision(signIn)
            requireCurrent(signIn)
            if (current != null) withPubkyAppScope(signIn) { pubkyService.deletePubkyProfile(current, publicKey) }
        }
        synchronized(profileStateLock) { if (isCurrent(signIn)) ownProfileRevision.value = null }
    }

    private suspend fun writeProfile(
        publicKey: String,
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        imageUrl: String?,
        base: PubkyProfile?,
        expectedRevision: String?,
        tagsUnread: Boolean = false,
        signIn: PubkySignIn? = null,
        keepsDeletion: Boolean = false,
        openedTags: List<String> = base?.tags.orEmpty(),
        triedTags: Set<String> = emptySet(),
        deletionAtStart: Long = profileDeletionGeneration(signIn),
    ): SavedProfile {
        profileSaveEpoch.incrementAndGet()
        profileSavesRunning.incrementAndGet()
        try {
            val saved = writeProfileOnce(
                publicKey,
                name,
                bio,
                links,
                tags,
                imageUrl,
                base,
                expectedRevision,
                tagsUnread,
                signIn,
                deletionAtStart,
                keepsDeletion,
                openedTags,
                triedTags,
            )
            // Signing up has no sign-in yet: its identity creation clears the record as it finishes.
            signIn?.let { markDeletion(DeletionMark.Live(it, deletionAtStart)) }
            return saved
        } finally {
            profileSavesRunning.decrementAndGet()
            profileSaveEpoch.incrementAndGet()
        }
    }

    private suspend fun writeProfileOnce(
        publicKey: String,
        name: String,
        bio: String,
        links: List<PubkyProfileLink>,
        tags: List<String>,
        imageUrl: String?,
        base: PubkyProfile?,
        expectedRevision: String?,
        tagsUnread: Boolean,
        signIn: PubkySignIn?,
        generation: Long,
        keepsDeletion: Boolean,
        openedTags: List<String>,
        triedTags: Set<String>,
    ): SavedProfile {
        val readEpoch = tagsReadEpoch.get()
        // Unread when the edit began or now: either way the form's tags are not the stored ones.
        val copyUnread = tagsUnread || tagsUnavailable
        // A profile written without a base is fitted to pubky.app's limits, as a move is.
        val fitted = if (base == null) fitted(name, bio, links) else null
        val links = fitted?.links ?: links.map {
            PubkyProfileLink(
                label = it.label.singleLine(),
                url = it.url.toPubkyAppLinkUrl() ?: it.url
            )
        }
        val bio = fitted?.bio ?: bio.singleLine()
        val name = fitted?.name ?: name
        // A Bitkit avatar still on Paykit storage is moved by a later load rather than written to pubky.app as is.
        val paykitAvatar = imageUrl?.takeIf { it.isPaykitStorage() }
        val update = PubkyProfileUpdate(
            name = name.singleLine().takeIf { it != base?.name },
            bio = bio.takeIf { base == null || it != base.bio },
            image = when {
                paykitAvatar != null -> null
                base == null -> imageUrl
                imageUrl == base.imageUrl -> null
                else -> imageUrl.orEmpty()
            },
            links = links.takeIf { base == null || it != base.links }
                ?.map { CorePubkyProfileLink(title = it.label, url = it.url) },
        )
        // Recorded before the profile is saved without it, so an app stopped before it is moved still moves it.
        if (paykitAvatar != null) {
            updateStoreWhile(signIn) { it.withAvatarPending(publicKey) }
        }
        var deletionsSent = 0L
        val snapshot = profileWrite(publicKey, generation, signIn) {
            deletionsSent = profileWrites(publicKey).deletionsSent
            requireDeletionKept(keepsDeletion, publicKey)
            withPubkyAppScope(signIn) { pubkyService.publishPubkyProfile(update, expectedRevision, publicKey) }
        }
        // A save whose sign-in ended meanwhile writes nothing more: the store and revision are the next session's.
        signIn?.let { requireCurrent(it) }
        // Signing up has no sign-in yet: it installs the revision once signed in.
        signIn?.let { installSavedRevision(snapshot.revision, it, generation) }
        // After a save whose tags failed, the next one counts as changing them, as they can be stored all the same.
        val unchangedTags = openedTags.takeIf { triedTags.isEmpty() }
        val stored = storedCopy(publicKey, copyUnread, openedTags)
        val storedData = pubkyStore.data.first()
        val wasPending = publicKey in storedData.pubkyAppAvatarPending
        // Where the form could not show an avatar still to move, as the copy was unread, it stays pending.
        val hadShownAvatar = base?.imageUrl?.isPaykitStorage() == true
        val keepPending = snapshot.profile.image == null && copyUnread && wasPending && !hadShownAvatar
        val keptAvatar = (stored?.image ?: storedData.pubkyAppAvatarUris[publicKey]).takeIf { keepPending }
        val pendingAvatar = pendingAvatar(snapshot.profile.image, paykitAvatar, keptAvatar)
        val avatarPending = pendingAvatar != null || keepPending
        noteSavedProfile(publicKey, signIn, generation, pendingAvatar, avatarPending)
        val keptTags = stored?.let { copy -> copy.tags?.let { mergedTags(it, openedTags, triedTags, tags) } ?: tags }
        val profile = PubkyProfile.fromPubkyProfile(publicKey, snapshot.profile).let {
            it.copy(tags = keptTags ?: openedTags, imageUrl = pendingAvatar ?: it.imageUrl)
        }
        // Tags live only in Bitkit's profile copy, so a changed tag that it does not take is reported.
        val copyData = profile.toProfileData()
        // Signing up has no sign-in yet to check a copy against that isn't waited for, so that one follows once it has.
        val isCopyOwed = signIn == null && keptTags == openedTags
        val write = if (isCopyOwed) {
            CopyWrite(openedTags)
        } else {
            writeProfileCopy(keptTags, unchangedTags, publicKey) {
                val comparedTags = base?.tags.takeUnless { copyUnread }
                updateProfileCopy(copyData, comparedTags, triedTags, publicKey, generation, signIn, deletionsSent)
            }
        }
        val copySaved = keptTags != null && write.error == null
        val saved = profile.copy(tags = if (copySaved) write.tags else openedTags)
        val wroteTags = copySaved && keptTags != unchangedTags
        val isCopyMissing = signIn != null && profileWrites(publicKey).missingCopy != null
        val tagsUnreadAfterSave =
            unreadTagsAfterCopy(copyUnread, isCopyMissing, copySaved, stored?.tags != null, wroteTags)
        val triedNow = triedTags + changedTags(openedTags, tags).takeIf { write.isSent }.orEmpty()
        val tagError = PubkyProfileTagsNotSavedError(
            ProfileEditBase(
                saved,
                snapshot.revision,
                tagsUnread = copyUnread,
                signIn = signIn,
                triedTags = triedNow,
                deletionGeneration = generation,
            ),
            write.error
        ).takeIf { !copySaved && tags != unchangedTags }
        return SavedProfile(
            profile = saved,
            revision = snapshot.revision,
            isNew = expectedRevision == null,
            tagsUnread = tagsUnreadAfterSave,
            tagsReadEpoch = readEpoch.takeUnless { wroteTags },
            tagError = tagError,
            deletionsSent = deletionsSent,
            owedCopy = copyData.takeIf { isCopyOwed },
            laterCopy = write.later,
        )
    }

    private fun installSavedRevision(revision: String, signIn: PubkySignIn, generation: Long) =
        synchronized(profileStateLock) {
            if (isCurrent(signIn) && isUndeletedSince(signIn, generation)) ownProfileRevision.value = revision
        }

    private suspend fun noteSavedProfile(
        publicKey: String,
        signIn: PubkySignIn?,
        generation: Long,
        pendingAvatar: String?,
        isAvatarPending: Boolean,
    ) = updateStoreWhile(signIn) {
        val data = it.copy(pubkyAppProfileOwners = it.pubkyAppProfileOwners + publicKey)
        when {
            !isUndeletedSince(signIn, generation) -> data
            isAvatarPending -> data.withAvatarPending(publicKey, pendingAvatar)
            else -> data.withoutAvatarPending(publicKey)
        }
    }

    // Another phone can have changed the tags that a copy write left running stored.
    private fun showCopyTags(copy: Deferred<CopyWrite>, signIn: PubkySignIn, isAsSaved: () -> Boolean) = scope.launch {
        val write = copy.await()
        if (write.error != null) return@launch
        synchronized(profileStateLock) {
            if (isCurrent(signIn) && isAsSaved()) _profile.update { it?.copy(tags = write.tags) }
        }
    }

    // The Bitkit avatar of a profile saved with [image] that is still to be moved to pubky.app.
    private fun pendingAvatar(image: String?, paykitAvatar: String?, keptAvatar: String?): String? = when {
        image != null -> null
        paykitAvatar != null -> paykitAvatar
        else -> keptAvatar?.takeIf { it.isPaykitStorage() }
    }

    private suspend fun launchProfileCopy(
        copy: PubkyProfileData,
        signIn: PubkySignIn,
        deletionAtStart: Long,
        onlyIfMissing: Boolean = false,
    ): Job? {
        val writes = profileWrites(signIn.publicKey)
        return writes.copyOrder.withLock {
            writes.pendingCopy?.join()
            if (onlyIfMissing && !isStoredCopyMissing(signIn.publicKey)) return@withLock null
            scope.launch { publishProfileCopy(copy, signIn.publicKey, deletionAtStart, signIn) }
                .also { writes.pendingCopy = it }
        }
    }

    // Stores [copy] with the tags stored by now, changed only as its form changed [openedTags]: another phone can have
    // changed others since. Nothing is written while they can't be read. Without [openedTags] it is stored as it is.
    private suspend fun updateProfileCopy(
        copy: PubkyProfileData,
        openedTags: List<String>?,
        triedTags: Set<String>,
        publicKey: String,
        generation: Long,
        signIn: PubkySignIn?,
        deletionsSent: Long,
    ): CopyWrite {
        if (openedTags == null) return publishProfileCopy(copy, publicKey, generation, signIn, deletionsSent)
        val stored = runSuspendCatching { readStoredCopy(publicKey) }.getOrElse {
            Logger.warn("Failed to read Bitkit profile copy", it, context = TAG)
            return CopyWrite(copy.tags, it)
        }
        val tags = stored?.takeIf { it.tags != openedTags }
            ?.let { mergedTags(it.tags, openedTags, triedTags, copy.tags) }
            ?: copy.tags
        return publishProfileCopy(copy.copy(tags = tags), publicKey, generation, signIn, deletionsSent)
    }

    private suspend fun publishProfileCopy(
        copy: PubkyProfileData,
        publicKey: String,
        generation: Long,
        signIn: PubkySignIn?,
        deletionsSent: Long? = null,
    ): CopyWrite {
        var isSent = false
        val error = runSuspendCatching {
            profileWrite(publicKey, generation, signIn) {
                // Signing up has no generation of its own, and the sign-in before can have sent a deletion.
                val isUndeleted = deletionsSent == null || deletionsSent == profileWrites(publicKey).deletionsSent
                check(isUndeleted) { "The profile was deleted since it was saved" }
                isSent = true
                pubkyService.publishBitkitProfileCopy(copy, publicKey)
                profileWrites(publicKey).missingCopy = null
            }
        }.onFailure { Logger.warn("Failed to update Bitkit profile copy", it, context = TAG) }.exceptionOrNull()
        // Refused or never sent, nothing is stored.
        val isUnstored = error != null &&
            (error.isPubkyProfileIdentityChanged() || error.isPubkySessionRefused() || error.isPubkyWriteNotSent())
        return CopyWrite(copy.tags, error, isSent && !isUnstored)
    }

    private fun unreadTagsAfterCopy(
        copyUnread: Boolean,
        isCopyMissing: Boolean,
        copySaved: Boolean,
        readTags: Boolean,
        wroteTags: Boolean,
    ): Boolean? = when {
        // Another phone can save the copy of a new profile meanwhile, whose tags don't show.
        isCopyMissing -> true
        !copySaved -> true.takeIf { copyUnread }
        readTags || wroteTags -> false
        else -> null
    }

    private suspend fun writeProfileCopy(
        tags: List<String>?,
        baseTags: List<String>?,
        publicKey: String,
        writeCopy: suspend () -> CopyWrite,
    ): CopyWrite {
        if (tags == null) return CopyWrite(emptyList())
        val writes = profileWrites(publicKey)
        return writes.copyOrder.withLock {
            // A copy write left running by an earlier save lands first, so it never overwrites this one.
            writes.pendingCopy?.join()
            if (tags == baseTags) {
                // With no tag change to report, the save does not wait for the copy; a deletion refuses or waits
                // for it. Its outcome leaves the unread flag alone, which a load may have set since.
                val later = scope.async { writeCopy() }
                writes.pendingCopy = later
                CopyWrite(tags, later = later)
            } else {
                writeCopy()
            }
        }
    }

    /**
     * What a save keeps from the Paykit copy after the last load could not read it, as the form then lacked its tags
     * and the avatar still to move: empty when that load read it, null while it still cannot be read. Without a copy
     * it has the [openedTags].
     */
    private suspend fun storedCopy(publicKey: String, copyUnread: Boolean, openedTags: List<String>): StoredCopy? {
        if (!copyUnread) return StoredCopy(tags = null, image = null)
        val data = runSuspendCatching { readProfileCopy(publicKey) }.getOrElse { return null }
        return StoredCopy(tags = data?.tags ?: openedTags, image = data?.image)
    }

    /** [name], [bio] and [links] fitted to pubky.app's limits: one line, cut to length, at most five web links. */
    private fun fitted(name: String, bio: String, links: List<PubkyProfileLink>) = FittedProfile(
        name = name.singleLine().takeCodePoints(PUBKY_APP_NAME_MAX_LENGTH),
        bio = bio.singleLine().takeCodePoints(PUBKY_APP_BIO_MAX_LENGTH),
        links = links
            .mapNotNull { link ->
                val title = link.label.singleLine().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val url = link.url.toPubkyAppLinkUrl()?.takeIf { it.isSocialV1WebUri() } ?: return@mapNotNull null
                PubkyProfileLink(label = title.takeCodePoints(PUBKY_APP_LINK_TITLE_MAX_LENGTH), url = url)
            }
            .take(PUBKY_APP_LINKS_MAX_COUNT),
    )

    // While a new profile's copy is still to be written, the one there can be an earlier profile's, with its tags.
    private suspend fun readProfileCopy(publicKey: String): PubkyProfileData? =
        copyToCome(publicKey) ?: readStoredCopy(publicKey)

    private fun copyToCome(publicKey: String): PubkyProfileData? =
        profileWrites[publicKey]?.missingCopy?.profile?.takeIf { isCopyToCome(publicKey) }

    // Once a new profile's copy couldn't be written, another one can be another phone's, so it counts as the profile's.
    private suspend fun readStoredCopy(publicKey: String): PubkyProfileData? {
        val writes = profileWrites[publicKey]
        val missing = writes?.missingCopy ?: return pubkyService.fetchBitkitProfileCopy(publicKey)
        val stored = pubkyService.fetchBitkitProfileCopy(publicKey)
        if (missing.isMissingIn(stored)) return missing.profile
        if (writes.missingCopy === missing) writes.missingCopy = null
        return stored
    }

    // Looked at right before a new profile's copy is written late: another phone can have saved one by then. Where it
    // isn't written, it stays noted as missing, so a later load takes the other one, or writes it.
    private suspend fun isStoredCopyMissing(publicKey: String): Boolean {
        val writes = profileWrites(publicKey)
        val missing = writes.missingCopy ?: return false
        return runSuspendCatching { missing.isMissingIn(pubkyService.fetchBitkitProfileCopy(publicKey)) }
            .onFailure { Logger.warn("Failed to read Bitkit profile copy", it, context = TAG) }
            .getOrDefault(false) && writes.missingCopy === missing
    }

    // Whether the copy of a profile just created is still to be written.
    private fun isCopyToCome(publicKey: String): Boolean {
        val writes = profileWrites[publicKey]
        if (writes?.pendingCopy?.isActive == true) return true
        return unfinishedCreation.value?.publicKey == publicKey && writes?.missingCopy?.isTried != true
    }

    // Where a new profile's copy was [missing] as it was read: unless it was written since, or is still to come.
    private fun isCopyOutdated(
        publicKey: String,
        copy: PubkyProfileData?,
        profile: PubkyProfile,
        missing: MissingCopy?,
    ): Boolean = if (missing == null) {
        copy != null && copy != profile.toProfileData()
    } else {
        profileWrites(publicKey).missingCopy === missing && !isCopyToCome(publicKey)
    }

    private suspend fun loadOwnProfile(signIn: PubkySignIn, generation: Long): LoadedProfile? {
        val publicKey = signIn.publicKey
        val saveEpoch = profileSaveEpoch.get()
        val writes = profileWrites(publicKey)
        val missingCopy = writes.missingCopy
        val copyToCome = copyToCome(publicKey)
        val seenRevision = synchronized(profileStateLock) { ownProfileRevision.value }
        var paykitRead = readCopyForLoad(publicKey)
        val fetched = readRetryingOnce(publicKey) { pubkyService.fetchPubkyProfileWithRevision(publicKey) }
        // The copy that was still to come can have failed to be written meanwhile, and another phone's can be there.
        if (copyToCome != null && copyToCome(publicKey) == null && writes.missingCopy != null) {
            paykitRead = readCopyForLoad(publicKey)
        }
        val readAgain = readCopyAgain(publicKey, paykitRead, fetched?.revision, seenRevision)
        paykitRead = readAgain ?: paykitRead
        val paykitData = paykitRead.getOrNull()
        if (fetched == null) paykitRead.getOrThrow()
        val stored = pubkyStore.data.first()
        val hadPubkyAppProfile = publicKey in stored.pubkyAppProfileOwners
        if (fetched == null && publicKey in stored.pubkyAppAvatarUris) forgetAvatarToMove(signIn)
        // A surviving copy keeps deletion reachable after a restart. It cannot prove the public profile still exists.
        val deleting = fetched == null && settingsStore.deletedPubkyProfile.first() == publicKey
        val migrating = fetched == null && !hadPubkyAppProfile && !deleting
        var snapshot = fetched ?: paykitData?.takeIf { migrating }?.let { migrateToPubkyApp(signIn, it, generation) }
        // While the move cannot finish, the Bitkit profile is shown and the next save creates the pubky.app profile.
        snapshot ?: return paykitData?.takeIf { migrating || deleting }?.let {
            LoadedProfile(it.toPubkyProfile(publicKey), revision = null, tagsUnread = false)
        }
        val pendingAvatar = paykitData?.image?.takeIf { it.isPaykitStorage() }
            ?: stored.avatarToMove(publicKey, paykitData).takeIf { fetched != null }
        var retryingAvatar = fetched != null && publicKey in stored.pubkyAppAvatarPending
        val avatarMoveSettled = fetched?.profile?.image != null || (paykitRead.isSuccess && pendingAvatar == null)
        if (retryingAvatar && avatarMoveSettled) {
            // An avatar set on pubky.app meanwhile wins, and only an avatar on Paykit storage is moved. An unread copy
            // settles nothing, so the move is retried on a later load.
            updateStoreWhile(signIn) { it.withoutAvatarPending(publicKey) }
        }
        if (pendingAvatar == null || avatarMoveSettled) retryingAvatar = false
        if (retryingAvatar) {
            snapshot = moveAvatar(signIn, checkNotNull(pendingAvatar), snapshot, generation) ?: snapshot
        }
        if (!hadPubkyAppProfile) {
            updateStoreWhile(signIn) { it.copy(pubkyAppProfileOwners = it.pubkyAppProfileOwners + publicKey) }
        }
        val avatarPending = pendingAvatar != null && snapshot.profile.image == null && (migrating || retryingAvatar)
        val profile = PubkyProfile.fromPubkyProfile(publicKey, snapshot.profile).let {
            it.copy(tags = paykitData?.tags.orEmpty(), imageUrl = if (avatarPending) pendingAvatar else it.imageUrl)
        }
        val missing = missingCopy?.takeIf { it.profile === paykitData }
        // A copy only the second look found can be newer than the profile, so this load leaves it as it is.
        val isOutdated = !avatarPending &&
            isCopyOutdated(publicKey, paykitData.takeIf { readAgain == null }, profile, missing)
        val copy = if (isOutdated) {
            publishPaykitProfileCopy(signIn, profile, paykitData, generation, saveEpoch, missing)
        } else {
            paykitData
        }
        return loadedProfile(profile, snapshot.revision, paykitRead, copy, missing, readAgain != null)
    }

    // Another phone can have saved a newer profile, and its copy, after the read that found none.
    // Null where there is no need to look again, as for a revision this phone already loaded or wrote.
    private suspend fun readCopyAgain(
        publicKey: String,
        read: Result<PubkyProfileData?>,
        revision: String?,
        seenRevision: String?,
    ): Result<PubkyProfileData?>? {
        if (read.isFailure || read.getOrNull() != null || revision == null || revision == seenRevision) return null
        return readCopyForLoad(publicKey)
    }

    // Shown without a stored copy, the profile lacks the tags of one that another phone saves, unless it was found.
    private fun loadedProfile(
        profile: PubkyProfile,
        revision: String,
        read: Result<PubkyProfileData?>,
        copy: PubkyProfileData?,
        missing: MissingCopy?,
        isReadAgain: Boolean,
    ): LoadedProfile {
        val data = read.getOrNull()
        val isCopyUnread = if (missing != null) copy === data else copy == null && data != null
        return LoadedProfile(
            profile = profile.copy(tags = copy?.tags.orEmpty()),
            revision = revision,
            tagsUnread = !isReadAgain && (read.isFailure || isCopyUnread),
            isCopyUnseen = isReadAgain && data == null,
        )
    }

    private suspend fun readCopyForLoad(publicKey: String) = runSuspendCatching { readProfileCopy(publicKey) }
        .onFailure { Logger.warn("Failed to read Bitkit profile copy", it, context = TAG) }

    private suspend fun migrateToPubkyApp(
        signIn: PubkySignIn,
        data: PubkyProfileData,
        generation: Long,
    ): PubkyProfileSnapshot? =
        runSuspendCatching {
            val publicKey = signIn.publicKey
            val fitted = fitted(data.name, data.bio, data.links.map { PubkyProfileLink(it.label, it.url) })
            // An avatar already on pubky.app is kept as is; one on Paykit storage is moved below.
            val keptImage = data.image?.takeIf { it.isPubkyAppFile() }
            val update = PubkyProfileUpdate(
                name = fitted.name,
                bio = fitted.bio,
                image = keptImage,
                links = fitted.links.map { CorePubkyProfileLink(title = it.label, url = it.url) },
            )
            val image = data.image?.takeIf { it.isPaykitStorage() }
            // Recorded before the profile is created without it, so an app stopped before the move still retries it.
            // A failed create keeps it too: the create may have landed, and the next load or save handles either case.
            if (image != null) {
                updateStoreWhile(signIn) { it.withAvatarPending(publicKey) }
            }
            val snapshot = profileWrite(publicKey, generation, signIn) {
                withPubkyAppScope(signIn) { pubkyService.publishPubkyProfile(update, null, publicKey) }
            }
            Logger.info("Moved Bitkit profile to pubky.app", context = TAG)
            image ?: return@runSuspendCatching snapshot
            moveAvatar(signIn, image, snapshot, generation) ?: snapshot
        }.onFailure { Logger.warn("Failed to move Bitkit profile to pubky.app", it, context = TAG) }.getOrNull()

    private suspend fun moveAvatar(
        signIn: PubkySignIn,
        uri: String,
        snapshot: PubkyProfileSnapshot,
        generation: Long,
    ): PubkyProfileSnapshot? = runSuspendCatching {
        val publicKey = signIn.publicKey
        // Another phone can save Bitkit's copy without it before it is moved. A save can have removed it meanwhile.
        updateStoreWhile(signIn) {
            val isPending = publicKey in it.pubkyAppAvatarPending && isUndeletedSince(signIn, generation)
            if (isPending) it.withAvatarPending(publicKey, uri) else it
        }
        val bytes = pubkyService.fetchFile(uri, PUBKY_IMAGE_MAX_BYTES)
        val contentType = when (uri.substringAfterLast('.').lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/jpeg"
        }
        profileWrite(publicKey, generation, signIn) {
            val image = withPubkyAppScope(signIn) { pubkyService.uploadPubkyAppAvatar(bytes, contentType, publicKey) }
            requireCurrent(signIn)
            withPubkyAppScope(signIn) {
                pubkyService.publishPubkyProfile(
                    PubkyProfileUpdate(null, null, image, null),
                    snapshot.revision,
                    publicKey
                )
            }
        }
    }.onSuccess {
        updateStoreWhile(signIn) { it.withoutAvatarPending(signIn.publicKey) }
    }.onFailure { Logger.warn("Failed to move avatar to pubky.app", it, context = TAG) }.getOrNull()

    /** Forgets which avatar was still to be moved, as its profile is gone, so the next one only gets its copy's. */
    private suspend fun forgetAvatarToMove(signIn: PubkySignIn) =
        updateStoreWhile(signIn) { it.copy(pubkyAppAvatarUris = it.pubkyAppAvatarUris - signIn.publicKey) }

    /** The avatar still to be moved: the one in Bitkit's [copy], or the one noted where that one has none. */
    private fun PubkyStoreData.avatarToMove(publicKey: String, copy: PubkyProfileData?): String? {
        if (publicKey !in pubkyAppAvatarPending) return null
        return (copy?.image ?: pubkyAppAvatarUris[publicKey])?.takeIf { it.isPaykitStorage() }
    }

    private fun String.isPaykitStorage() = "/pub/paykit/" in this

    private fun String.isPubkyAppFile() =
        ("/pub/pubky.app/files/" in this || "/pub/social/v1/files/" in this) &&
            codePointCount(0, length) <= PUBKY_APP_LINK_URL_MAX_LENGTH

    /**
     * Writes nothing once the stored copy is no longer the one [read], and returns the one there is then. Null when it
     * can't be read again, as its tags can have changed.
     */
    private suspend fun publishPaykitProfileCopy(
        signIn: PubkySignIn,
        profile: PubkyProfile,
        read: PubkyProfileData?,
        generation: Long,
        saveEpoch: Long,
        missing: MissingCopy?,
    ): PubkyProfileData? {
        // After any copy write an earlier save left running, so that older write never lands over this one.
        val writes = profileWrites(signIn.publicKey)
        return writes.copyOrder.withLock {
            writes.pendingCopy?.join()
            // Another phone can have saved the copy since.
            val stored = runSuspendCatching { pubkyService.fetchBitkitProfileCopy(signIn.publicKey) }
                .onFailure { Logger.warn("Failed to read Bitkit profile copy", it, context = TAG) }
                .getOrElse { return@withLock read.takeIf { missing != null } }
            if (missing == null) {
                if (stored != read) return@withLock stored
            } else {
                // Written by a save of this phone meanwhile, which shows its own profile.
                if (writes.missingCopy !== missing) return@withLock read
                if (!missing.isMissingIn(stored)) {
                    writes.missingCopy = null
                    return@withLock stored
                }
            }
            runSuspendCatching {
                profileWrite(signIn.publicKey, generation, signIn) {
                    // Checked under the write lock, so a save that starts after it writes its copy after this one.
                    if (profileSavesRunning.get() != 0 || profileSaveEpoch.get() != saveEpoch) return@profileWrite
                    pubkyService.publishBitkitProfileCopy(profile.toProfileData(), signIn.publicKey)
                    writes.missingCopy = null
                }
            }.onFailure { Logger.warn("Failed to update Bitkit profile copy", it, context = TAG) }
            read
        }
    }

    /** What orders the writes to one pubky's profile. */
    private class ProfileWrites {
        // Held by each own-profile write and by profile deletion, so a deletion waits for the writes under way. The
        // deletion moves the generation on, so a load or save that started before or during it writes nothing after.
        val mutex = Mutex()

        // Written under that lock, right before each request that deletes the profile.
        @Volatile
        var deletionsSent = 0L

        // Orders each save's profile copy write after the one an earlier save left running.
        val copyOrder = Mutex()

        @Volatile
        var pendingCopy: Job? = null

        @Volatile
        var missingCopy: MissingCopy? = null
    }

    private fun profileWrites(publicKey: String) = profileWrites.getOrPut(publicKey) { ProfileWrites() }

    /** Runs a write of a load or save that started at [generation], refused once a profile deletion began since. */
    private suspend fun <T> profileWrite(
        publicKey: String,
        generation: Long,
        signIn: PubkySignIn?,
        block: suspend () -> T,
    ): T = profileWrites(publicKey).mutex.withLock {
        check(profileDeletionGeneration(signIn) == generation) { "The profile was deleted since this write began" }
        // Signing up has no sign-in yet; it runs, a copy write it waits for included, under the initialize lock, so no
        // teardown runs beside it.
        signIn?.let { requireCurrent(it) }
        block()
    }

    /** Run under [profileWrite]'s lock, which a deletion takes once it is recorded and holds until it ends. */
    private suspend fun requireDeletionKept(keepsDeletion: Boolean, publicKey: String) {
        if (!keepsDeletion) return
        if (settingsStore.deletedPubkyProfile.first() == publicKey) throw PubkyProfileDeletionOpenError
    }

    private suspend fun <T> withPubkyAppScope(
        signIn: PubkySignIn?,
        block: suspend () -> T,
    ): T = runSuspendCatching { block() }.getOrElse {
        // After a refusal the identity can be signed in without any session, see [resolveSignedInSession].
        val lacksSession = it.isPubkyProfileIdentityChanged() && paykitWalletService.isSessionRefused()
        if (!it.isPubkyIdentityError() && !lacksSession) throw it
        currentCoroutineContext()[NoSessionRefresh]?.let { noRefresh ->
            noRefresh.isRefused = true
            throw it
        }
        // The session is refreshed, and the write repeated, only for the sign-in it was made for. A sign-up has none:
        // it holds the initialize lock, and publishes its sign-in itself once it commits.
        val refreshed = if (signIn == null) refreshSigningUp() else refreshForWrite(signIn)
        if (!refreshed) throw it
        block()
    }

    // Only for an identity that exists: one still being created gets none, so its write fails and its cleanup runs.
    private suspend fun refreshSigningUp(): Boolean {
        if (currentCoroutineContext()[InitializeLockHeld] == null || _publicKey.value == null) return false
        return runSuspendCatching { refreshSession(continuesSignIn = false) }.getOrDefault(false)
    }

    private suspend fun refreshForWrite(signIn: PubkySignIn): Boolean {
        if (currentCoroutineContext()[InitializeLockHeld] != null) return refreshedOrChanged { refreshFor(signIn) }
        // A write holds profile locks that holders of the initialize lock take after it, so it never waits for that
        // lock: held means an identity change or another refresh is under way, and the write fails as without one.
        if (!initializationReady.isCompleted || !initializeMutex.tryLock()) {
            requireCurrentAfterFailure(signIn)
            return false
        }
        return try {
            refreshedOrChanged { withContext(InitializeLockHeld()) { refreshFor(signIn) } }
        } finally {
            initializeMutex.unlock()
        }
    }

    private suspend fun refreshedOrChanged(refresh: suspend () -> Boolean): Boolean =
        runSuspendCatching { refresh() }.getOrElse {
            if (it == PubkyContactError.SignInChanged) throw it
            false
        }

    private fun compressAvatar(imageBytes: ByteArray): ByteArray {
        val original = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) ?: return imageBytes
        val scale = min(AVATAR_MAX_SIZE.toFloat() / original.width, AVATAR_MAX_SIZE.toFloat() / original.height)
        val scaled = if (scale < 1f) {
            original.scale(
                (original.width * scale).toInt(),
                (original.height * scale).toInt(),
            )
        } else {
            original
        }
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, AVATAR_QUALITY, out)
            out.toByteArray()
        }
    }

    // endregion

    // region Contact management

    private val shopContactImporter = ShopContactImporter(pubkyService) { signIn, keys ->
        // One in the list needs no write, and another device may have deleted them since the list was read.
        val listed = contacts.value.mapTo(mutableSetOf()) { it.publicKey }
        // Before each seller is added, what the user deleted on another device must be known: without it none is added.
        withoutDeleted(signIn, keys).filterNot { it in listed }.flatMap {
            readStoredDeletedContacts(signIn)
            addSeller(signIn, it)
        }
    }

    private suspend fun addSeller(signIn: PubkySignIn, publicKey: String): List<String> =
        contactWriteMutex.withLock {
            requireContactWritable(signIn)
            val sellers = withoutDeleted(signIn, listOf(publicKey))
            when {
                sellers.isEmpty() -> emptyList()
                keepsRingContacts() -> addRingContacts(signIn, sellers)
                else -> paykitWalletService.importContacts(sellers)
            }
        }

    /**
     * Adds [publicKey], who paid for a locked post of [seller], as a contact, unless they have no profile or the user
     * deleted or blocked them, or they are handled already, as [isHandled] tells right before the save. False while the
     * import from Bitkit 3.2, which alone tells whom they deleted there, has yet to come, and fails when the rest can't
     * be told.
     */
    suspend fun importLocksReader(
        seller: String,
        publicKey: String,
        isHandled: () -> Boolean = { false },
    ): Boolean = withContext(ioDispatcher) {
        val signIn = currentSignIn()?.takeIf { PubkyPublicKeyFormat.matches(it.publicKey, seller) }
            ?: throw PubkyContactError.SignInChanged
        if (!paykitLegacyImport.areBlocksIn()) return@withContext false
        val keys = listOf(publicKey)
        val isWanted = withoutDeleted(signIn, keys).isNotEmpty()
        if (isWanted && resolveContactProfile(publicKey, retry = false).getOrThrow() != null) {
            // Right before the save: the user can delete them on another phone while the profile is looked up.
            readStoredDeletedContacts(signIn)
            val added = contactWriteMutex.withLock {
                requireContactWritable(signIn)
                if (isHandled()) return@withLock emptyList()
                runSuspendCatching { paykitWalletService.importContacts(withoutDeleted(signIn, keys)) }.getOrElse {
                    requireCurrentAfterFailure(signIn)
                    throw it
                }
            }
            if (added.isNotEmpty()) loadContactRecords()
        }
        true
    }

    // The purchase marker stays with the Shop, so a seller the user deleted would come back with each import.
    private suspend fun withoutDeleted(signIn: PubkySignIn, publicKeys: List<String>): List<String> {
        val deleted = pubkyStore.data.first().deletedContacts[ringKey(signIn.publicKey)].orEmpty()
        return publicKeys.filter { it !in deleted }
    }

    /** Adds the contacts another device on the same wallet deleted, as its stored metadata backup has them now. */
    private suspend fun readStoredDeletedContacts(signIn: PubkySignIn) {
        // Without its setup the client would wait for one, and the import with it.
        vssBackupClient.ensureSetupForUpload()
        val stored = vssBackupClient.getObject(BackupCategory.METADATA.name).getOrThrow() ?: return
        val deleted = json.decodeFromString<StoredDeletedContacts>(stored.value.decodeToString()).pubkyDeletedContacts
        updateStoreWhile(signIn) { it.withDeletedContacts(deleted.orEmpty()) }
    }

    private suspend fun addRingContacts(signIn: PubkySignIn, publicKeys: List<String>): List<String> {
        val known = pubkyStore.data.first().ringContacts[ringKey(signIn.publicKey)].orEmpty().map { it.publicKey }
        val added = publicKeys - known.toSet()
        if (added.isNotEmpty()) {
            updateRingContacts(signIn) { it + added.map { key -> RingContact(key, name = "", isFromShop = true) } }
        }
        return added
    }

    private inner class LegacyContactList(private val signIn: PubkySignIn) : PaykitLegacyImport.ContactList {
        override val publicKey = ringKey(signIn.publicKey)

        override fun requireCurrent(): Unit = this@PubkyRepo.requireCurrent(signIn)

        override suspend fun secretKey(): String? {
            val secretKey = managedSecretKeyFor(publicKey)
            requireCurrent(signIn)
            if (secretKey == null) checkRingSharesNoKey()
            return secretKey
        }

        // Ring also gives no key while it can't be reached or can't read its own, which passes.
        private suspend fun checkRingSharesNoKey() {
            val pubky = SharedPubkyContract.ringPubky(keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name))
            if (pubky != publicKey.removePrefix(PUBKY_PREFIX)) return
            check(pubky !in sharedPubkyClient.listRingIdentities().getOrThrow()) { "Ring credential unavailable" }
        }

        override suspend fun deleted(): Set<String> {
            readStoredDeletedContacts(signIn)
            return pubkyStore.data.first().deletedContacts[publicKey].orEmpty()
        }

        override suspend fun block(publicKeys: List<String>, takenOver: () -> Set<String>) =
            contactWriteMutex.withLock {
                requireContactWritable(signIn)
                // Those the user added that couldn't move onto the wallet yet were added back too.
                val kept = pubkyStore.data.first().ringContacts[publicKey].orEmpty().filterNot { it.isFromShop }
                    .map { it.publicKey }
                paykitWalletService.importBlocks(publicKeys - kept.toSet(), takenOver())
            }

        override suspend fun add(publicKeys: List<String>) = contactWriteMutex.withLock<Unit> {
            requireContactWritable(signIn)
            paykitWalletService.importContacts(withoutDeleted(signIn, publicKeys))
        }

        override suspend fun reload(): Boolean = loadContactRecords()
    }

    /**
     * Takes over the contacts of Bitkit 3.2 once the wallet is open; false when that has to be tried again. The Ring
     * contacts move onto the wallet first, so it blocks none the user added back since.
     */
    suspend fun importLegacyContacts(): Boolean {
        if (isWalletOpen()) moveRingContactsToWallet()
        return runLegacyImport()
    }

    private suspend fun runLegacyImport(): Boolean {
        val signIn = currentSignIn() ?: return false
        return runSuspendCatching {
            withContext(ioDispatcher) { paykitLegacyImport.run(LegacyContactList(signIn)) }
        }.onFailure {
            Logger.warn("Failed to import the contacts of 3.2: '${PaykitWalletService.describe(it)}'", context = TAG)
        }.getOrDefault(false)
    }

    /** Whom to tell that the update ended their subscriptions and allowances; null when nobody is left to tell. */
    val legacyEndedPlans: StateFlow<PaykitLegacyImport.EndedPlans?> get() = paykitLegacyImport.endedPlans

    /** Calls [show] once for [plans], and saves that the user was told when it returns. */
    suspend fun tellLegacyEndedPlans(plans: PaykitLegacyImport.EndedPlans, show: suspend () -> Unit) {
        runSuspendCatching { paykitLegacyImport.tellEndedPlans(plans, show) }.onFailure {
            val reason = PaykitWalletService.describe(it)
            Logger.warn("Failed to save that the user was told of ended plans: '$reason'", context = TAG)
        }
    }

    /** Whether nobody is signed in and no sign-in is to come, so the import from Bitkit 3.2 never runs. */
    val lacksSignIn: Boolean get() = currentSignIn() == null && !_awaitsSession.value

    /**
     * The payments of Bitkit 3.2 by their IDs, for the requests' history. Null while some can't be shown yet. Fails
     * when they can't be read, which doesn't say that there are none.
     */
    suspend fun legacyPayments(): Map<String, LegacyPaykitPayment>? {
        // A wallet that opened before the sign-in shows what it has.
        val publicKey = currentSignIn()?.publicKey ?: paykitWalletService.openIdentity() ?: return emptyMap()
        return withContext(ioDispatcher) { paykitLegacyImport.payments(ringKey(publicKey), isLeftOut = lacksSignIn) }
    }

    /** Whether [legacyPayments] waits for something that can't be reached. Also while it is tried again. */
    val areLegacyPaymentsUnreached: Flow<Boolean>
        get() = combine(
            paykitLegacyImport.isUnreached,
            paykitWalletService.openToken,
            _awaitsSession,
            _isRestoringSession,
        ) { isUnreached, open, isAwaited, isRestoring ->
            // Without a sign-in there is no import.
            isUnreached || open != 0L && isAwaited && !isRestoring && awaitsLegacyPayments()
        }

    private suspend fun awaitsLegacyPayments() = runSuspendCatching { legacyPayments() == null }.getOrDefault(false)

    suspend fun importShopContacts(): Result<Unit> = runSuspendCatching {
        withContext<Unit>(ioDispatcher) {
            val signIn = currentSignIn() ?: return@withContext
            // The Shop also names sellers the user deleted on Bitkit 3.2, whom only the import from there tells.
            if (!keepsRingContacts() && !paykitLegacyImport.areBlocksIn()) return@withContext
            shopContactImporter.importAll(signIn, refreshContacts = { loadContactRecords() }) { isCurrent(signIn) }
        }
    }.onFailure {
        Logger.warn("Failed to import Shop contacts", it, context = TAG)
    }

    /**
     * Moves the contacts Bitkit kept for the signed-in identity, while it was a Ring identity the wallet could not
     * enroll, onto the open wallet's allow list, then drops them from the store in one write checked against the
     * sign-in. One the user blocked stays blocked. A failure keeps them for the next load of the contacts, which skips
     * those already moved. A kept name becomes the contact's edit only where the contact has neither an edit, one of no
     * known identity included, nor a profile; where the lookup of the profile fails, it shows until one is found.
     */
    private suspend fun moveRingContactsToWallet() = ringContactsMoveMutex.withLock {
        val signIn = currentSignIn() ?: return@withLock
        val key = ringKey(signIn.publicKey)
        runSuspendCatching {
            withContext(ioDispatcher) {
                val contacts = pubkyStore.data.first().ringContacts[key].orEmpty()
                if (contacts.isEmpty()) return@withContext
                val named = contacts.filter { it.name.isNotBlank() }.associateBy { it.publicKey }
                val lookups = lookUpEach(named.keys.toList(), signIn) { it to hasNoProfile(it) }.toMap()
                val names = lookups.filterValues { it == true }.mapValues { (publicKey, _) ->
                    PubkyContactEdit(PubkyProfileData(name = named.getValue(publicKey).name, bio = ""))
                }
                val unresolved = lookups.filterValues { it == null }.mapValues { named.getValue(it.key).name }
                contactWriteMutex.withLock {
                    requireContactWritable(signIn)
                    // Read again, as the user can have deleted one while the profiles were looked up.
                    val stored = pubkyStore.data.first().ringContacts[key].orEmpty().associateBy { it.publicKey }
                    val moved = contacts.map { it.publicKey }.filterTo(mutableSetOf()) { it in stored }
                    // Who added them, which nothing tells an import from 3.2 any more once they are dropped here.
                    val (sellers, added) = moved.partition { stored.getValue(it).isFromShop }
                    if (added.isNotEmpty()) paykitLegacyImport.forget(key, added.toSet())
                    if (sellers.isNotEmpty()) paykitLegacyImport.noteSellers(key, sellers.toSet())
                    paykitWalletService.importContacts(moved.toList())
                    // A remembered name lists its contact, so the wallet must have kept it: one it blocks is left out.
                    val kept = if (unresolved.isEmpty()) {
                        emptySet()
                    } else {
                        paykitWalletService.contacts().map { it.ensurePubkyPrefix() }.toSet().intersect(moved)
                    }
                    updateStoreWhile(signIn) { data ->
                        // Contacts a restore kept for the identity meanwhile stay for the next load, and so does one
                        // it changed, as who added it was read before that.
                        val left = data.ringContacts[key].orEmpty()
                            .filterNot { it.publicKey in moved && it == stored[it.publicKey] }
                        // An edit of no known identity is claimed as the contact loads, unless it has one by then.
                        val unedited = names.filterKeys { it in moved } -
                            data.contactEdits[UNKNOWN_EDIT_IDENTITY].orEmpty().keys
                        data.copy(
                            ownerPublicKey = signIn.publicKey,
                            ringContacts = data.withRingContacts(key, left),
                            contactEdits = data.withEdits(key, unedited + data.contactEdits[key].orEmpty()),
                            contactNames = data.contactNames +
                                unresolved.filterKeys { it in kept && data.contactNames[it].isNullOrBlank() },
                        )
                    }
                    requireCurrent(signIn)
                    Logger.info("Moved '${moved.size}' Ring contacts to the Paykit wallet", context = TAG)
                }
                notifyBackupStateChanged()
            }
        }.onFailure {
            // A sign-out closes the wallet under the move: that is the sign-out's.
            if (it.hasCause(PubkyContactError.SignInChanged) || !isCurrent(signIn)) return@onFailure
            Logger.warn("Failed to move Ring contacts to the Paykit wallet", it, context = TAG)
        }
    }

    // Null when the lookup failed, as the contact may have a profile then.
    private suspend fun hasNoProfile(publicKey: String): Boolean? = withTimeoutOrNull(BULK_PROFILE_LOOKUP_TIMEOUT) {
        resolveContactProfile(publicKey, retry = false).fold(onSuccess = { it == null }, onFailure = { null })
    }

    /** See [PaykitWalletService.timesAppWasLeft]. */
    val timesAppWasLeft: Int get() = paykitWalletService.timesAppWasLeft

    /**
     * Readies the Paykit wallet, which holds the contacts: after initialization, it starts the wallet when closed and
     * waits while the start runs, in the service's scope, so a caller that stops leaves it running. False at once
     * while Bitkit keeps the contacts itself, see [keepsRingContacts]; false too when the start ends without opening
     * it, or the identity changes. A start before the wallet may be open ends at once: with [waitsForUseSince] it first
     * waits until it may, which the caller bounds, unless the app is left after it read that from [timesAppWasLeft].
     */
    suspend fun awaitContactsAvailable(waitsForUseSince: Int? = null): Boolean {
        awaitInitialization()
        val owner = _signIn.value ?: return false
        if (isWalletOpen()) return true
        if (keepsRingContacts()) return false
        if (waitsForUseSince != null) {
            val isUsed = merge(
                flow { emit(paykitWalletService.awaitInUseUnlessLeft(waitsForUseSince)) },
                _signIn.filter { it != owner }.map { false },
            ).first()
            if (!isUsed || _signIn.value != owner) return false
        }
        // A start of its own: one under way may be of an identity or generation that has ended. A start that finds the
        // wallet open, or opening, ends without opening another.
        paykitWalletService.launchStart().join()
        return isWalletOpen() && _signIn.value == owner
    }

    suspend fun refreshContacts(): Boolean {
        val signIn = currentSignIn() ?: return false
        val refresh = synchronized(contactsLock) {
            val pending = contactRefresh?.takeIf { isCurrent(it.first) && it.second.isActive }?.second
                ?: scope.async(start = CoroutineStart.LAZY) {
                    if (!isCurrent(signIn)) return@async false
                    val loaded = loadContactRecords()
                    loaded && isCurrent(signIn)
                }.also {
                    contactRefresh = signIn to it
                    contactRefreshWaiters = 0
                    it.start()
                }
            contactRefreshWaiters++
            pending
        }
        return try {
            // A sign-out or switch cancels the load; that ends it as not loaded, and only the caller's own cancellation
            // cancels the caller.
            refresh.join()
            !refresh.isCancelled && refresh.await()
        } finally {
            synchronized(contactsLock) {
                if (contactRefresh?.second === refresh && --contactRefreshWaiters == 0) {
                    refresh.cancel()
                    contactRefresh = null
                }
            }
        }
    }

    /**
     * Readies the wallet as [awaitContactsAvailable] does, then publishes the kept peers of the Paykit wallet's allow
     * list without waiting for any profile lookup. A contact
     * without a profile override shows the profile resolved earlier in this session, else a placeholder, and is then
     * refreshed in the background, its row updating once its lookup finishes, unless its profile was resolved less
     * than [CONTACT_PROFILE_FRESHNESS] ago.
     */
    suspend fun loadContacts() {
        awaitContactsRead()
        loadContactRecords()
    }

    /** Loads the contacts as [loadContacts] does, unless they were loaded already. */
    suspend fun loadContactsIfUnread() {
        if (_contactsLoadVersion.value != 0L) return
        awaitContactsRead()
        // The load as the wallet opened may have got them meanwhile.
        if (_contactsLoadVersion.value == 0L) loadContactRecords()
    }

    /**
     * Readies the wallet as [awaitContactsAvailable] does, then waits while the open wallet still moves Ring contacts
     * onto its allow list and reads its contacts, so [contacts] holds them once it returns. Ring contacts still left,
     * as after a failed move or a restore while the wallet was open, move here. Nothing is waited for while the session
     * still is, as without a connection.
     */
    suspend fun awaitContactsRead() {
        awaitContactsAvailable()
        combine(paykitWalletService.openToken, contactsReadOpen, _awaitsSession) { open, read, isAwaited ->
            open == 0L || open == read || isAwaited
        }.first { it }
        if (isWalletOpen()) moveRingContactsToWallet()
    }

    private suspend fun loadContactRecords(): Boolean {
        val signIn = currentSignIn() ?: return false
        val pk = signIn.publicKey
        loadContactsMutex.lock()
        if (!isCurrent(signIn)) {
            loadContactsMutex.unlock()
            return false
        }

        _isLoadingContacts.update { true }
        var shouldMarkLoadCompleted = false
        var loaded = false
        var contactsToRefresh = emptyList<SavedContact>()
        try {
            runSuspendCatching { showRememberedContacts(signIn) }
                .onFailure { Logger.warn("Failed to read the remembered contacts", it, context = TAG) }
            var reload: Boolean
            do {
                val revision = synchronized(contactsLock) { contactsRevision }
                reload = false
                runSuspendCatching {
                    withContext(ioDispatcher) {
                        if (keepsRingContacts()) {
                            val contacts = pubkyStore.data.first().ringContacts[ringKey(pk)].orEmpty()
                            val data = withKnownEdits(signIn, contacts.map { it.publicKey })
                            contacts.map { savedRingContact(it, data.editsOf(pk)) }
                        } else {
                            val legacyNames = paykitLegacyImport.names(pk)
                            val contacts = paykitWalletService.contacts().map { it.ensurePubkyPrefix() }
                            val data = withKnownEdits(signIn, contacts)
                            contacts.map {
                                savedContact(
                                    publicKey = it,
                                    edits = data.editsOf(pk),
                                    names = data.contactNames,
                                    legacyName = legacyNames[it],
                                    images = data.contactImages,
                                )
                            }
                        }
                    }
                }.onSuccess { savedContacts ->
                    if (!isCurrent(signIn)) {
                        Logger.debug("Skipped stale contacts load for '${redacted(pk)}'", context = TAG)
                        return@onSuccess
                    }
                    synchronized(contactsLock) {
                        // Again under the lock, so a sign-out between the check above and here publishes nothing.
                        if (!isCurrent(signIn)) return@onSuccess
                        if (contactsRevision != revision) {
                            reload = true
                            return@onSuccess
                        }
                        val now = clock.nowMs()
                        val loadedContacts = savedContacts.map { it.withSessionProfile(pk, now) }
                        showContacts { loadedContacts.map { it.profile }.sortedBy { it.name.lowercase() } }
                        contactsToRefresh = loadedContacts.filter { it.needsRefresh }
                    }
                    markContactsLoaded(signIn)
                    loaded = true
                    shouldMarkLoadCompleted = true
                }.onFailure {
                    shouldMarkLoadCompleted = isCurrent(signIn)
                    // Contacts live on the Paykit wallet's allow list: with the wallet closed there are none to show.
                    if (it !is PaykitWalletClosedError) Logger.error("Failed to load contacts", it, context = TAG)
                }
            } while (reload && isCurrent(signIn))
        } finally {
            _isLoadingContacts.update { false }
            loadContactsMutex.unlock()
            if (shouldMarkLoadCompleted && isCurrent(signIn)) markContactsLoadCompleted()
        }
        if (isCurrent(signIn)) refreshContactProfiles(signIn, contactsToRefresh)
        return loaded && isCurrent(signIn)
    }

    /**
     * Resolves a saved contact's profile at once while its row still shows only its label because the background
     * refresh of [loadContacts] has not finished looking it up, so a screen showing that contact does not wait for
     * its turn in the refresh and an edit made there keeps the contact's avatar, bio and links. The
     * lookup takes the contact over from the refresh, which stops its own lookup and never applies a result for it,
     * and a caller arriving meanwhile waits for the same lookup. Removing the contact, sign-out, profile deletion or an
     * identity change stops it and drops its result, as the contact can be added back with a newer profile before it
     * returns; a later refresh does not stop it. It returns at once for any other row; when the lookup fails, the row
     * keeps its label. A profile already found by the refresh but not yet applied to the contact list is applied at
     * once.
     */
    suspend fun resolvePendingContactProfile(publicKey: String) {
        val owner = currentSignIn() ?: return
        val key = PubkyPublicKeyFormat.canonicalized(publicKey) ?: return
        val lookup = synchronized(contactsLock) {
            contactProfileRefresh?.let { if (key in it.pendingResults) applyRefreshResults(it) }
            // A lookup of an ended sign-in drops its result, so only the current sign-in's own one is joined.
            contactScreenLookups[key]?.takeIf { it.first == owner }?.second?.takeUnless { it.isCompleted }
                ?: contactProfileRefresh?.takeOver(owner, key) { it.profile in _contacts.value }?.let { contact ->
                    scope.launch(start = CoroutineStart.LAZY) {
                        refreshContactProfile(owner, contact)
                    }.also { contactScreenLookups[key] = owner to it }
                }
        } ?: return
        lookup.join()
    }

    suspend fun fetchContactProfile(publicKey: String): Result<PubkyProfile> {
        val prefixedKey = runCatching { requireCanonicalAddableContactPublicKey(publicKey) }
            .getOrElse { return Result.failure(it) }
        return resolveContactProfile(prefixedKey, retry = true)
            .map { it ?: PubkyProfile.placeholder(prefixedKey) }
            .recover {
                if (it is CancellationException) throw it
                Logger.warn("Falling back to placeholder contact '${redacted(prefixedKey)}'", it, context = TAG)
                PubkyProfile.placeholder(prefixedKey)
            }
    }

    /**
     * Saves a contact for the sign-in current when it starts; once it ends, fails with `SignInChanged`. While Paykit's
     * server gives no answer, it fails with [PubkyContactError.Unconfirmed], and the save goes on, or Paykit sends it
     * later.
     */
    suspend fun addContact(publicKey: String, existingProfile: PubkyProfile? = null): Result<Unit> {
        val signIn = currentSignIn()
        return untilSilent(signIn) { addContactToItsEnd(publicKey, existingProfile, signIn) }
    }

    private suspend fun addContactToItsEnd(
        publicKey: String,
        existingProfile: PubkyProfile?,
        startedBy: PubkySignIn?,
    ): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            // Signed out before the add began: that is the sign-out's, as for a removal.
            val signIn = startedBy ?: throw PubkyContactError.SignInChanged
            val prefixedKey = requireCanonicalAddableContactPublicKey(
                publicKey = publicKey,
                allowExisting = existingProfile != null,
            )
            val profile = (
                existingProfile?.copy(publicKey = prefixedKey)
                    ?: resolveContactProfile(prefixedKey, retry = true)
                        .onFailure { requireCurrent(signIn) }
                        .getOrThrow()
                    ?: PubkyProfile.placeholder(prefixedKey)
                ).withNameFallback()
            contactWriteMutex.withLock {
                // The open wallet belongs to whoever is signed in now, so it must still be this sign-in.
                requireContactWritable(signIn)
                // Once the write starts, a cancelled caller still finishes it and its cleanup, as an import does.
                withContext(NonCancellable) {
                    // A look at the wallet before the save can leave a message too, but none with the contact.
                    var isSaving = false
                    runSuspendCatching { keepContacts(signIn, listOf(profile)) { isSaving = true } }.onFailure {
                        throw if (isSaving && it.mayHaveApplied()) PubkyContactError.Unconfirmed(it) else it
                    }
                    synchronized(contactsLock) {
                        requireCurrent(signIn)
                        cacheSessionContactProfiles(signIn, listOf(profile))
                        updateContacts { current ->
                            (current.filter { it.publicKey != prefixedKey } + profile)
                                .sortedBy { it.name.lowercase() }
                        }
                    }
                }
            }
            markContactsLoaded(signIn)
            Logger.info("Added contact '${redacted(prefixedKey)}'", context = TAG)
        }
    }.recoverCatching {
        throw if (it.hasCause(PubkyContactError.SignInChanged)) PubkyContactError.SignInChanged else it
    }

    /**
     * Saves a contact's edited profile as [signIn]'s edit of it. Once that identity signs out or the next sign-in
     * starts, it fails with [PubkyContactError.SignInChanged] and writes no edit or contact row, least of all for the
     * next identity, which may have saved a contact with the same key. While Paykit's server holds up another change of
     * the contacts, it fails with [PubkyContactError.Unconfirmed], and the edit follows that change.
     */
    suspend fun updateContact(
        signIn: PubkySignIn,
        publicKey: String,
        name: String,
        bio: String,
        imageUrl: String?,
        links: List<PubkyProfileLink>,
        tags: List<String>,
    ): Result<Unit> = untilSilent(signIn) {
        updateContactToItsEnd(signIn, publicKey, name, bio, imageUrl, links, tags)
    }

    private suspend fun updateContactToItsEnd(
        signIn: PubkySignIn,
        publicKey: String,
        name: String,
        bio: String,
        imageUrl: String?,
        links: List<PubkyProfileLink>,
        tags: List<String>,
    ): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            val prefixedKey = PubkyPublicKeyFormat.canonicalized(publicKey) ?: throw PubkyContactError.InvalidFormat
            val resolvedName = PubkyProfile.resolveDisplayName(prefixedKey, name)
            val updatedProfile = PubkyProfile(
                publicKey = prefixedKey,
                name = resolvedName,
                bio = bio,
                imageUrl = imageUrl,
                links = links,
                tags = tags,
                status = null,
            )
            contactWriteMutex.withLock {
                requireContactWritable(signIn)
                if (_contacts.value.none { it.publicKey == prefixedKey }) throw PubkyContactError.NotSaved
                if (keepsRingContacts()) {
                    updateRingContacts(signIn) { current ->
                        current.map { if (it.publicKey == prefixedKey) it.copy(name = name.trim()) else it }
                    }
                }
                saveContactEdit(updatedProfile, signIn)
                synchronized(contactsLock) {
                    requireCurrent(signIn)
                    updateContacts { current ->
                        current.map { if (it.publicKey == prefixedKey) updatedProfile else it }
                            .sortedBy { it.name.lowercase() }
                    }
                }
            }
            markContactsLoaded(signIn)
            Logger.info("Updated contact '${redacted(prefixedKey)}'", context = TAG)
        }
    }.recoverCatching {
        if (it.hasCause(PubkyContactError.SignInChanged)) throw PubkyContactError.SignInChanged
        throw it
    }

    /**
     * Whether the contact [publicKey] is being deleted, also while that still waits for its turn, or was while Paykit
     * may still keep the removal to send it later.
     */
    suspend fun isDeletingContact(publicKey: String): Boolean =
        PubkyPublicKeyFormat.canonicalized(publicKey)?.let { paykitWalletService.isLeaving(it) } == true

    /**
     * What [change] of a contact ends with, or [PubkyContactError.Unconfirmed] once Paykit's server gives no sign of an
     * answer. Only the caller stops waiting then: the change goes on to its end, or until [signIn] ends.
     */
    private suspend fun untilSilent(signIn: PubkySignIn?, change: suspend () -> Result<Unit>): Result<Unit> {
        val running = scope.async { change() }
        val result = try {
            paykitWalletService.untilSilent { running.await() }
        } catch (error: CancellationException) {
            withContext(NonCancellable) { running.cancelAndJoin() }
            throw error
        }
        return runSuspendCatching {
            // The next identity is told nothing of it, not even how a change ended just before the sign-in did.
            whileSignedIn(signIn) {
                if (result != null) return@whileSignedIn result.getOrThrow()
                Logger.warn("Got no answer yet to the change of a contact, which goes on", context = TAG)
                scope.launch {
                    running.await().onFailure { Logger.warn("Failed to change a contact late", it, context = TAG) }
                }
                throw PubkyContactError.Unconfirmed()
            }
        }
    }

    /** Deletes a contact for the sign-in current when it starts; once it ends, fails with `SignInChanged`. */
    suspend fun removeContact(publicKey: String): Result<Unit> = removeContact(publicKey, currentSignIn())

    /**
     * Deletes a contact for [signIn]; once it ends, or with none, fails with `SignInChanged`. Where the contact may
     * still go later, it fails with [PubkyContactError.Unconfirmed].
     */
    suspend fun removeContact(publicKey: String, signIn: PubkySignIn?): Result<Unit> =
        untilSilent(signIn) { removeContactToItsEnd(publicKey, signIn) }

    private suspend fun removeContactToItsEnd(publicKey: String, signIn: PubkySignIn?) = runSuspendCatching {
        withContext(ioDispatcher) {
            // Signed out before the removal began: that is the sign-out's, as one that stops it on the way.
            signIn ?: throw PubkyContactError.SignInChanged
            val prefixedKey = PubkyPublicKeyFormat.canonicalized(publicKey) ?: throw PubkyContactError.InvalidFormat
            // From before an import or another change has it wait for its turn.
            whileDeleting(listOf(prefixedKey)) { removeSavedContact(prefixedKey, signIn) }
            markContactsLoaded(signIn)
            Logger.info("Removed contact '${redacted(prefixedKey)}'", context = TAG)
        }
    }.recoverCatching {
        if (it.hasCause(PubkyContactError.SignInChanged)) throw PubkyContactError.SignInChanged
        throw it
    }

    private suspend fun removeSavedContact(prefixedKey: String, signIn: PubkySignIn) = contactWriteMutex.withLock {
        requireContactWritable(signIn)
        // Once the removal starts, a cancelled caller still finishes it and its cleanup, as for an add.
        withContext(NonCancellable) {
            // A Ring identity's contacts are in the store alone, which forgets this one below.
            if (!keepsRingContacts()) {
                // A sign-out closes the wallet under the removal, which then fails as closed: that is the sign-out's.
                var isBegun = false
                runSuspendCatching {
                    notingDeletion(signIn) { note, _ ->
                        // Again, as another identity's wallet can be open by now.
                        requireCurrent(signIn)
                        paykitWalletService.deleteContact(prefixedKey) {
                            note(listOf(it))
                            isBegun = true
                        }
                    }
                }.onFailure {
                    requireCurrentAfterFailure(signIn)
                    throw if (isBegun && it.mayHaveApplied()) PubkyContactError.Unconfirmed(it) else it
                }
            }
            requireCurrent(signIn)
            forgetContactProfile(prefixedKey)
            forgetDeletedContact(prefixedKey, signIn)
            synchronized(contactsLock) {
                requireCurrent(signIn)
                updateContacts { current -> current.filter { it.publicKey != prefixedKey } }
            }
        }
    }

    /**
     * Saves [profiles], the follows [prepareImport] found, without waiting for their look-ups: to the Paykit wallet's
     * allow list, or for a Ring identity to the contacts Bitkit keeps. Contacts already saved and duplicate selections
     * are skipped. A failed batch leaves them all pending for retry, and keeping a peer again is harmless, so the retry
     * saves the rest. The import runs in the repository scope, so it finishes even when the caller is cancelled,
     * rejects an ended sign-in, and clears the import once it succeeds. A success bumps [contactImportVersion] and a
     * failure sets [contactImportFailure], so both reach the app after the import screens are gone. An import stopped
     * by an identity change, such as a sign-out, reports nothing.
     */
    suspend fun importContacts(profiles: List<PubkyProfile>): Result<Unit> =
        scope.async(start = CoroutineStart.UNDISPATCHED) {
            val signIn = currentSignIn()
            activeContactImports.update { it + 1 }
            try {
                saveImportedContacts(profiles, signIn)
                    .onSuccess {
                        if (signIn != null && isCurrent(signIn)) _contactImportVersion.update { it + 1 }
                    }
                    .onFailure { error ->
                        if (error.hasCause(PubkyContactError.SignInChanged) || signIn != null && !isCurrent(signIn)) {
                            Logger.info("Stopped a contact import after the identity changed", context = TAG)
                            return@onFailure
                        }
                        Logger.error("Failed to import contacts", error, context = TAG)
                        _contactImportFailure.update { error }
                    }
            } finally {
                activeContactImports.update { it - 1 }
            }
        }.await()

    private suspend fun saveImportedContacts(
        profiles: List<PubkyProfile>,
        expectedSignIn: PubkySignIn?,
    ): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            // Signed out before the import began: that is the sign-out's, as for an add.
            val signIn = expectedSignIn ?: throw PubkyContactError.SignInChanged
            val imported = contactWriteMutex.withLock {
                requireContactWritable(signIn)
                val existing = _contacts.value.mapTo(mutableSetOf()) { it.publicKey }
                val imported = withFoundFollows(profiles.filter { existing.add(it.publicKey) })
                    .map { it.withNameFallback() }
                if (imported.isNotEmpty()) keepContacts(signIn, imported)
                synchronized(contactsLock) {
                    requireCurrent(signIn)
                    // Again, for those found while the wallet saved them.
                    val named = withFoundFollows(imported)
                    cacheSessionContactProfiles(signIn, named)
                    updateContacts { current ->
                        val currentKeys = current.map { it.publicKey }.toSet()
                        (current + named.filter { it.publicKey !in currentKeys }).sortedBy { it.name.lowercase() }
                    }
                    clearPendingImportState()
                }
                // Those not found yet are looked up as any contact is. Before a removal can begin, which ends that.
                synchronized(contactsLock) { lookUpUnresolved(signIn) }
                imported
            }
            markContactsLoaded(signIn)
            Logger.info("Imported '${imported.size}' contacts", context = TAG)
        }
    }

    // The profiles the pending import has by now, for those of [profiles] that are still without one.
    private fun withFoundFollows(profiles: List<PubkyProfile>): List<PubkyProfile> = synchronized(contactsLock) {
        showFoundFollows()
        val found = _pendingImportContacts.value.associateBy { it.publicKey }
        profiles.map { if (it.isPlaceholder()) found[it.publicKey] ?: it else it }
    }

    // Those shown without a profile, beside what a refresh under way looks up.
    private fun lookUpUnresolved(signIn: PubkySignIn) {
        // What it found shows first: it isn't looked up again, and would end with a refresh that is over.
        contactProfileRefresh?.let(::applyRefreshResults)
        val unresolved = _contacts.value.filter { it.isPlaceholder() }
            .map { SavedContact(it, label = null, needsRefresh = true, showsLabelOnly = true) }
        val running = contactProfileRefresh?.takeIf { it.owner == signIn && it.isRunning }
        if (running != null) return running.add(unresolved)
        refreshContactProfiles(signIn, unresolved)
    }

    private fun PubkyProfile.isPlaceholder(): Boolean = this == PubkyProfile.placeholder(publicKey)

    /**
     * Reads the signed-in identity's follows for the import overview, leaving out its own key and the pubky.app
     * moderation account. Each is there at once as a placeholder, and gets its profile as [resolveFollows] finds it.
     * Fails, leaving nothing pending, when there are follows but its own profile can't be read, and with
     * `SignInChanged` once the sign-in current when it starts ends, or with none.
     */
    suspend fun prepareImport(): Result<Unit> = runSuspendCatching {
        clearPendingImport()
        // Signed out before the preparation began: that is the sign-out's, as for a removal.
        val signIn = currentSignIn() ?: throw PubkyContactError.SignInChanged
        val pk = signIn.publicKey
        withContext(ioDispatcher) {
            val canonicalOwnKey = PubkyPublicKeyFormat.canonicalizedStored(pk)
            // Keys as the wallet returns them: one canonical row per follow, and a malformed one can't fail the batch.
            // A sign-out clears the session under the read, which then fails: that is the sign-out's.
            val contactKeys = runSuspendCatching { pubkyService.getContacts(pk) }
                .onFailure { requireCurrentAfterFailure(signIn) }
                .getOrThrow()
                .mapNotNull { PubkyPublicKeyFormat.canonicalizedStored(it) }
                .distinct()
                .filterNot { it == canonicalOwnKey || PubkyModerationBot.matches(it) }
            Logger.debug("Discovered '${contactKeys.size}' contacts for import", context = TAG)

            // A sign-in that ended during the follows read never resolves its own profile.
            requireCurrent(signIn)
            // The own profile, unlike a contact's, gets a second look after an empty answer too.
            val ownProfile = _profile.value?.takeIf { PubkyPublicKeyFormat.matches(it.publicKey, pk) }
                ?: runSuspendCatching { readRetryingOnce(pk) { resolveProfileOnce(pk) } }.getOrNull()
            // A sign-out, even back into the same identity, ends this preparation.
            val lookups = synchronized(contactsLock) {
                requireCurrent(signIn)
                // The overview shows the follows under the own profile and drops an import without it.
                check(ownProfile != null || contactKeys.isEmpty()) { "Failed to load your profile for the import" }
                // Another preparation can have ended meanwhile.
                endFollowLookups()
                _pendingImportProfile.update { ownProfile }
                _pendingImportContacts.update { contactKeys.sorted().map(PubkyProfile::placeholder) }
                scope.launch(start = CoroutineStart.LAZY) { resolveFollows(contactKeys, signIn) }
                    .also { followLookups = it }
            }
            lookups.start()
        }
    }

    /**
     * Looks up the profile of each of [keys] once and shows it in the pending import, a few together. Ends with that
     * import and with [signIn].
     */
    private suspend fun resolveFollows(keys: List<String>, signIn: PubkySignIn) {
        runSuspendCatching {
            coroutineScope {
                lookUpEach(keys, signIn) { key ->
                    val isFirst = resolveFollow(key)?.let { noteFollow(it, signIn) } == true
                    if (isFirst) {
                        launch {
                            delay(CONTACT_REFRESH_BATCH_WINDOW)
                            showFollows(signIn)
                        }
                    }
                }
                coroutineContext.cancelChildren()
            }
            showFollows(signIn)
        }.onFailure { Logger.info("Ended looking up follows with the Pubky sign-in", context = TAG) }
    }

    /** Returns whether [profile] is the first one found since the last ones were shown. */
    private suspend fun noteFollow(profile: PubkyProfile, signIn: PubkySignIn): Boolean {
        val lookup = currentCoroutineContext().job
        return synchronized(contactsLock) {
            if (!isCurrent(signIn) || !lookup.isActive) return@synchronized false
            cacheSessionContactProfiles(signIn, listOf(profile))
            foundFollows[profile.publicKey] = profile.withNameFallback()
            foundFollows.size == 1
        }
    }

    private suspend fun showFollows(signIn: PubkySignIn) {
        val lookup = currentCoroutineContext().job
        synchronized(contactsLock) { if (lookup.isActive && isCurrent(signIn)) showFoundFollows() }
    }

    // Under [contactsLock]. What is found always belongs to the pending import, as its look-ups end with it.
    private fun showFoundFollows() {
        if (foundFollows.isEmpty()) return
        _pendingImportContacts.update { pending ->
            pending.map { foundFollows[it.publicKey] ?: it }.sortedBy { it.name.lowercase() }
        }
        foundFollows.clear()
    }

    /**
     * Runs [lookUp] for each of [keys], a few at once. One that waits for its turn has not started yet, so a time limit
     * inside [lookUp] covers only its own read. Fails with `SignInChanged` once [signIn] ends.
     */
    private suspend fun <T> lookUpEach(
        keys: List<String>,
        signIn: PubkySignIn,
        lookUp: suspend (String) -> T,
    ): List<T> = coroutineScope {
        val permits = Semaphore(BULK_PROFILE_LOOKUPS)
        keys.map { key ->
            async {
                permits.withPermit {
                    requireCurrent(signIn)
                    lookUp(key)
                }
            }
        }.awaitAll()
    }

    private suspend fun resolveFollow(prefixedKey: String): PubkyProfile? = runCatching {
        withTimeout(BULK_PROFILE_LOOKUP_TIMEOUT) { resolveProfileOnce(prefixedKey) }
    }.onFailure {
        if (it is CancellationException && it !is TimeoutCancellationException) throw it
        if (it is TimeoutCancellationException) {
            Logger.warn(
                "Timed out resolving follow '${redacted(prefixedKey)}' after '$BULK_PROFILE_LOOKUP_TIMEOUT'",
                context = TAG,
            )
        } else {
            Logger.warn("Failed to resolve follow '${redacted(prefixedKey)}'", it, context = TAG)
        }
    }.getOrNull()

    suspend fun clearPendingImport() = withContext(ioDispatcher) { clearPendingImportState() }

    /**
     * Drops the pending import when the user leaves the import screens, unless an import is running: that import
     * clears it once it succeeds and keeps it when it fails, so the follows it could not save stay pending. Their
     * look-ups end in any case.
     */
    suspend fun discardPendingImport() = withContext(ioDispatcher) {
        if (activeContactImports.value > 0) return@withContext endFollowLookups()
        clearPendingImportState()
    }

    private fun endFollowLookups() = synchronized(contactsLock) {
        showFoundFollows()
        followLookups?.cancel()
        followLookups = null
    }

    fun clearContactImportFailure() {
        _contactImportFailure.update { null }
    }

    private fun clearPendingImportState() = synchronized(contactsLock) {
        endFollowLookups()
        _pendingImportProfile.update { null }
        _pendingImportContacts.update { emptyList() }
    }

    // endregion

    // region Auth approval

    suspend fun hasSecretKey(): Boolean = runSuspendCatching {
        val publicKey = _publicKey.value ?: return@runSuspendCatching false
        managedSecretKeyFor(publicKey) != null
    }.getOrDefault(false)

    suspend fun hasStoredSecretKey(): Boolean = withContext(ioDispatcher) {
        keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name)
    }

    /** Whether Bitkit stores its own key for the saved identity, read without restoring the session. */
    suspend fun hasLocalSecretKey(): Boolean = withContext(ioDispatcher) {
        keychain.exists(Keychain.Key.PUBKY_SECRET_KEY.name) && !keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)
    }

    /** Whether the saved pubky was adopted from Pubky Ring, so removing it from Bitkit only unlinks it. */
    suspend fun isRingAdoptedIdentity(): Boolean =
        runSuspendCatching { readsRingAdoptedIdentity() }.getOrDefault(false)

    // As [isRingAdoptedIdentity], but it fails where that can't be read.
    private suspend fun readsRingAdoptedIdentity(): Boolean = withContext(ioDispatcher) {
        val source = keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name)
        val adoptedPubky = SharedPubkyContract.ringPubky(source) ?: return@withContext false
        // A restoration deferred or failed offline shows no key: the stored source then names the saved identity.
        val publicKey = _publicKey.value ?: return@withContext hasSavedSession()
        PubkyPublicKeyFormat.matches(adoptedPubky, publicKey)
    }

    /**
     * The identity of the key Bitkit stores for the saved session, read without restoring the session.
     * Null for a Ring-sourced identity, or without both a saved session and a stored key.
     */
    suspend fun localIdentityPublicKey(): String? = runSuspendCatching {
        withContext(ioDispatcher) { if (hasSavedSession()) localSecretPublicKey() else null }
    }.getOrNull()

    private suspend fun localSecretPublicKey(): String? {
        if (!hasLocalSecretKey()) return null
        val secretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name) ?: return null
        return pubkyService.publicKeyFromSecret(secretKeyHex).ensurePubkyPrefix()
    }

    /** The stored identity's key, local or Ring-adopted, read while its session restore still waits. */
    suspend fun storedIdentityPublicKey(): String? = localIdentityPublicKey() ?: runSuspendCatching {
        withContext(ioDispatcher) {
            if (!hasSavedSession()) return@withContext null
            adoptedRingPubky()?.let(PubkyPublicKeyFormat::canonicalizedStored)
        }
    }.getOrNull()

    suspend fun hasIdentity(): Boolean = withContext(ioDispatcher) {
        _publicKey.value != null ||
            !keychain.loadString(Keychain.Key.PAYKIT_SESSION.name).isNullOrEmpty() ||
            !keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name).isNullOrEmpty()
    }

    suspend fun parseAuthUrl(authUrl: String): Result<PubkyAuthRequest> =
        parseAuthUrl(authUrl, PaykitFeatureFlags.arePaymentsAvailable)

    @VisibleForTesting
    internal suspend fun parseAuthUrl(
        authUrl: String,
        arePaymentsAvailable: Boolean,
    ): Result<PubkyAuthRequest> = runSuspendCatching {
        withContext(ioDispatcher) {
            validatedExpectedSigner(authUrl)
            val appRequest = appRequest(authUrl, arePaymentsAvailable)
            if (PubkyAuthRequest.isSignupUrl(authUrl) && !PubkyAuthRequest.isGrantSignupUrl(authUrl)) {
                val request = PubkyAuthRequest.parseSignup(authUrl).getOrThrow()
                pubkyService.validateSignupRequest(
                    authorizationUrl = request.authorizationUrl,
                    homeserverPublicKey = requireNotNull(request.homeserverPublicKey),
                )
                return@withContext request
            }

            val details = pubkyService.parseAuthUrl(authUrl)
            if (PubkyAuthRequest.isGrantSignupUrl(authUrl)) {
                return@withContext PubkyAuthRequest.parseGrantSignup(
                    rawUrl = authUrl,
                    clientId = details.clientId.orEmpty(),
                    relay = details.relay.orEmpty(),
                    capabilities = details.capabilities.orEmpty(),
                    homeserverPublicKey = details.homeserver,
                ).getOrThrow()
            }
            PubkyAuthRequest.parse(
                rawUrl = authUrl,
                clientId = details.clientId.orEmpty(),
                relay = details.relay.orEmpty(),
                capabilities = details.capabilities.orEmpty(),
                appRequest = appRequest,
            ).getOrThrow()
        }
    }

    /** The request of the app [authUrl] would let join the identity, or null for a link that carries none. */
    private suspend fun appRequest(authUrl: String, arePaymentsAvailable: Boolean): AppRequestView? {
        if (!PubkyAuthRequest.hasAppRequest(authUrl)) return null
        // The Paykit wallet that lets an app join never opens then.
        if (!arePaymentsAvailable || !settingsStore.isPaykitSwitchOn.first()) {
            throw PubkyAuthRequestError.InvalidUrl(IllegalArgumentException("Paykit payments are off"))
        }
        if (PubkyAuthRequest.isSignupUrl(authUrl)) {
            throw PubkyAuthRequestError.InvalidUrl(IllegalArgumentException("Pubky signup carries an app request"))
        }
        return runSuspendCatching { pubkyService.readAppRequest(authUrl) }
            .getOrElse { throw PubkyAuthRequestError.InvalidUrl(it) }
    }

    suspend fun approveSignupAuth(request: PubkyAuthRequest): Result<Unit> = identityChange {
        withInitializedLock {
            withContext(ioDispatcher) {
                require(request.isSignup) { "Not a Pubky signup request" }
                require(request.bitkitClaim == null) { "Pubky signup does not support Bitkit companion claims" }
                if (hasIdentity()) throw PubkyAlreadySignedInError

                val (publicKey, secretKeyHex) = deriveKeys().getOrThrow()
                if (hasIdentity()) throw PubkyAlreadySignedInError

                keychain.delete(Keychain.Key.SHARED_PUBKY_SOURCE.name)
                val registeredSession = pubkyService.registerIdentity(
                    secretKeyHex = secretKeyHex,
                    homeserverZ32 = requireNotNull(request.homeserverPublicKey),
                    signupCode = request.signupToken,
                )
                request.authorizationUrl?.let {
                    if (request.isGrantSignup) {
                        pubkyService.approveAuth(it, request.capabilities, request.clientId, secretKeyHex)
                    } else {
                        pubkyService.approveRingAuth(it, secretKeyHex)
                    }
                }
                var activated = false
                try {
                    pubkyService.activateRegisteredIdentity(registeredSession, secretKeyHex)
                    activated = true
                } finally {
                    if (!activated) {
                        withContext(NonCancellable) {
                            settingsStore.setPubkyProfileSetupPending(false)
                        }
                    }
                }

                var pendingSaved = false
                try {
                    // Before the sign-in shows: the wallet opens with it, and shares nothing while this is pending.
                    settingsStore.setPubkyProfileSetupPending(true)
                    pendingSaved = true
                } finally {
                    if (!pendingSaved) {
                        withContext(NonCancellable) {
                            tearingDown {
                                stopPaykitWallet()
                                runSuspendCatching { pubkyService.clearSessionAccess() }
                                    .onFailure {
                                        Logger.warn("Failed to roll back Pubky signup session", it, context = TAG)
                                    }
                                clearLocalState(isPaykitWalletStopped = true)
                            }
                        }
                    }
                }
                startSignIn(publicKey)
                paykitWalletService.startIfInUse()
                notifyBackupStateChanged()
            }
        }
    }

    suspend fun approveAuth(
        authUrl: String,
        expectedCapabilities: String,
        approvedClientId: String,
    ): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            // While Ring has to approve Bitkit again, only Ring signs, also for a pubky made in Bitkit.
            val secretKeyHex = activeSecretKeyHex().takeUnless { paykitWalletService.mayBeSessionRefused() }
            requireNotNull(secretKeyHex) { "No secret key available — use Ring to manage authorizations" }
            requireExpectedSigner(authUrl, secretKeyHex)
            pubkyService.approveAuth(authUrl, expectedCapabilities, approvedClientId, secretKeyHex)
        }
    }

    /**
     * The pubky that would sign [authUrl]. Fails when the link names another one, before anything is prepared.
     */
    suspend fun checkExpectedSigner(authUrl: String): Result<String> = runSuspendCatching {
        withContext(ioDispatcher) {
            val secretKeyHex = requireNotNull(activeSecretKeyHex()) {
                "No secret key available — use Ring to manage authorizations"
            }
            requireExpectedSigner(authUrl, secretKeyHex)
            pubkyService.publicKeyFromSecret(secretKeyHex)
        }
    }

    /**
     * The pubky [authUrl] must be approved with, or null when it names none or any part of the request is invalid,
     * so an unusable link is never reported as meant for another pubky.
     */
    suspend fun validExpectedSigner(authUrl: String): String? = parseAuthUrl(authUrl).getOrNull()?.expectedSigner

    private suspend fun validatedExpectedSigner(authUrl: String): String? {
        val expectedSigner = PubkyAuthRequest.parseExpectedSigner(authUrl).getOrThrow() ?: return null
        runSuspendCatching { pubkyService.validatePublicKey(expectedSigner) }
            .onFailure { throw PubkyAuthRequestError.InvalidUrl(it) }
        return expectedSigner
    }

    private suspend fun requireExpectedSigner(authUrl: String, secretKeyHex: String) {
        val expectedSigner = validatedExpectedSigner(authUrl) ?: return
        val signer = pubkyService.publicKeyFromSecret(secretKeyHex)
        if (!PubkyAuthRequest.isExpectedSigner(expectedSigner, signer)) {
            throw PubkyAuthRequestError.SignerMismatch(expectedSigner)
        }
    }

    // endregion

    // region Wake

    /**
     * The `pk:` identity a wake registration proves besides `ln:`, or null when it proves `ln:` alone: without a
     * profile, or with a session whose key Bitkit does not hold itself, as for a Ring identity. Fails while a saved
     * identity cannot be read yet, so the caller skips the registration rather than dropping `pk:` and the grants tied
     * to it.
     */
    suspend fun wakeIdentity(): Result<String?> = runSuspendCatching {
        withContext(ioDispatcher) {
            when (awaitIdentityReady()) {
                PubkyIdentityReadiness.Missing -> null
                PubkyIdentityReadiness.Unavailable -> throw PubkyIdentityUnavailableError
                PubkyIdentityReadiness.Ready -> {
                    val publicKey = _publicKey.value ?: throw PubkyIdentityUnavailableError
                    publicKey.takeIf { wakeSecretKeyFor(it) != null }?.let(::pubkyWakeIdentity)
                }
            }
        }
    }

    /** Signs a wake registration [message] for the `pk:` proof of [identity], with its key read just in time. */
    suspend fun signWakeRegistration(identity: String, message: String): Result<String> = runSuspendCatching {
        withContext(ioDispatcher) {
            val publicKey = checkNotNull(_publicKey.value) { "No active Pubky session" }
            check(pubkyWakeIdentity(publicKey) == identity) { "Pubky identity changed since the registration" }
            val secretKeyHex = checkNotNull(wakeSecretKeyFor(publicKey)) { "No key for the Pubky identity" }
            pubkyService.signWakeRegistration(secretKeyHex, message)
        }
    }

    // A wake registration is signed with Bitkit's own key only, never with one Pubky Ring shares, nor for a Ring
    // identity with a key of Bitkit's own that was left beside it.
    private suspend fun wakeSecretKeyFor(publicKey: String): String? {
        if (keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)) return null
        return keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
            ?.takeIf { it.isNotEmpty() && pubkyService.publicKeyFromSecret(it).ensurePubkyPrefix() == publicKey }
    }

    // endregion

    // region Backup state

    suspend fun snapshotSessionBackupState(): Result<PubkySessionBackupV1?> = runSuspendCatching {
        withContext(ioDispatcher) {
            if (keychain.exists(Keychain.Key.SHARED_PUBKY_SOURCE.name)) return@withContext null
            if (keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name).isNullOrEmpty()) return@withContext null

            PubkySessionBackupV1(kind = PubkySessionBackupKind.LocalSeed)
        }
    }

    /** [edits] as an older version reads them back: the signed-in identity's and those of none known. */
    fun contactProfileOverrides(edits: PubkyContactEdits?): Map<String, PubkyProfileData>? {
        val own = currentSignIn()?.let { edits?.get(ringKey(it.publicKey)) }.orEmpty()
        return (edits?.get(UNKNOWN_EDIT_IDENTITY).orEmpty() + own).mapValues { it.value.profile }
            .takeUnless { it.isEmpty() }
    }

    suspend fun snapshotContactEdits(): Result<PubkyContactEdits?> = runSuspendCatching {
        withContext(ioDispatcher) {
            pubkyStore.data.first().contactEdits.takeUnless { it.isEmpty() }
        }
    }

    suspend fun snapshotRingContacts(): Result<Map<String, List<RingContact>>?> = runSuspendCatching {
        withContext(ioDispatcher) {
            pubkyStore.data.first().ringContacts.filterValues { it.isNotEmpty() }.takeUnless { it.isEmpty() }
        }
    }

    suspend fun snapshotDeletedContacts(): Result<Map<String, Set<String>>?> = runSuspendCatching {
        withContext(ioDispatcher) {
            pubkyStore.data.first().deletedContacts.filterValues { it.isNotEmpty() }.takeUnless { it.isEmpty() }
        }
    }

    suspend fun restoreSessionBackupState(backup: PubkySessionBackupV1?): Result<Unit> = identityChange {
        withContext(ioDispatcher) {
            val signIn = withInitializedLock {
                val started = tearingDown {
                    // A service that can't start still has its session cleared below; only a sign-in needs it.
                    val started = runSuspendCatching { ensureServiceInitialized() }
                    stopPaykitWallet()
                    // The identity the backup brings never inherits a deletion of the one before.
                    markDeletion(DeletionMark.TornDown)
                    runSuspendCatching { pubkyService.clearSessionAccess() }
                        .onFailure {
                            Logger.warn(
                                "Failed to forget existing Pubky session before restore",
                                it,
                                context = TAG,
                            )
                        }
                    deleteIdentityKeys()
                    clearAuthenticatedState()
                    notifyBackupStateChanged()
                    started
                }

                if (backup?.kind != PubkySessionBackupKind.LocalSeed) return@withInitializedLock null
                try {
                    started.getOrThrow()
                    // A restore cancelled during its teardown signs nothing in.
                    currentCoroutineContext().ensureActive()
                    restoreLocalSeed()
                    // Nothing else opens the wallet this restore stopped, with the app on screen or the node running.
                    paykitWalletService.startIfInUse()
                    currentSignIn()
                } finally {
                    notifyBackupStateChanged()
                }
            }
            // A later restore finds the identity signed in and loads nothing, so the removal runs here.
            signIn?.let { removeLegacyPaymentEndpointsIfPending(it) }
        }
    }

    // Whole once started, and rolled back whole on any failure: the sign-in saves the key and session, so a failure
    // anywhere leaves neither, and the app signed out.
    private suspend fun restoreLocalSeed() = withContext(NonCancellable) {
        val secretKeyHex = deriveLocalSecretKeyFromWalletSeed()
        runSuspendCatching {
            pubkyService.signIn(secretKeyHex)
            startSignIn(pubkyService.publicKeyFromSecret(secretKeyHex).ensurePubkyPrefix())
        }.onFailure {
            moveSignIn(null, publishesKey = true)
            runSuspendCatching { pubkyService.clearSessionAccess() }
                .onFailure { Logger.warn("Failed to forget restored Pubky session", it, context = TAG) }
            deleteKeys(Keychain.Key.PAYKIT_SESSION, Keychain.Key.PUBKY_SECRET_KEY)
        }.getOrThrow()
    }

    /** Adds the backed-up edits to those kept here. They belong to no sign-in, so this writes whoever is signed in. */
    suspend fun restoreContactEdits(backup: MetadataBackupV1): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            val edits = contactEditsOf(backup)
            if (edits.isEmpty()) return@withContext
            pubkyStore.update { it.copy(contactEdits = it.contactEdits.mergedWith(edits)) }
            notifyBackupStateChanged()
            // The wallet can open, and its contacts load, before the edits are back: a load under way reads them
            // again, and one already done is redone.
            synchronized(contactsLock) { contactsRevision++ }
            if (isWalletOpen()) loadContactRecords()
        }
    }

    /**
     * Takes over the contacts of another device's stored metadata backup, for every identity: what the user deleted
     * there, and the Ring contacts and edits that this device lacks and nobody deleted. What it has itself stays, also
     * when deleted there: which came first isn't known, and the user may have added the contact back.
     */
    suspend fun mergeStoredContacts(stored: MetadataBackupV1): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            val edits = contactEditsOf(stored)
            // One of no known identity isn't the wallet's own, or it would be known.
            val ownIdentity = if (UNKNOWN_EDIT_IDENTITY in edits) ownEditIdentity() else null
            var isChanged = false
            pubkyStore.update { data ->
                val merged = data.withDeletedContacts(stored.pubkyDeletedContacts.orEmpty())
                val deleted = merged.deletedContacts
                val ringContacts = stored.pubkyRingContacts.orEmpty().mapValues { (identity, contacts) ->
                    val gone = deleted[ringKey(identity)].orEmpty()
                    contacts.filterNot { ringKey(it.publicKey) in gone }
                }
                merged.copy(
                    ringContacts = mergedRingContacts(data.ringContacts, ringContacts),
                    contactEdits = data.contactEdits.mergedWith(edits, deleted, ownIdentity),
                ).also { isChanged = it.ringContacts != data.ringContacts || it.contactEdits != data.contactEdits }
            }
            if (!isChanged) return@withContext
            synchronized(contactsLock) { contactsRevision++ }
            // Apart from the merge, which holds the backup and must not wait for the wallet.
            if (currentSignIn() != null) scope.launch { loadContactRecords() }
        }
    }

    /**
     * The edits [backup] holds, those from a version that kept no identity included. In a backup of the wallet's own
     * identity they are its edits, whether or not it can sign in now; of any other one they tell nothing.
     */
    private suspend fun contactEditsOf(backup: MetadataBackupV1): PubkyContactEdits {
        val edits = backup.pubkyContactEdits.orEmpty()
        val older = backup.pubkyContactProfileOverrides.orEmpty().filter { (contact, profile) ->
            edits.values.none { it[contact]?.profile == profile }
        }
        if (older.isEmpty()) return edits
        val identity = when (backup.pubkySession?.kind) {
            PubkySessionBackupKind.LocalSeed -> ownEditIdentity()
            else -> null
        } ?: UNKNOWN_EDIT_IDENTITY
        return edits.mergedWith(mapOf(identity to older.mapValues { PubkyContactEdit(it.value) }))
    }

    /** The identity of the wallet's own seed, whoever is signed in; null if it can't be derived. */
    private suspend fun ownEditIdentity(): String? = runSuspendCatching {
        ringKey(pubkyService.publicKeyFromSecret(deriveLocalSecretKeyFromWalletSeed()).ensurePubkyPrefix())
    }.onFailure { Logger.warn("Failed to derive the wallet's own identity", it, context = TAG) }.getOrNull()

    /**
     * Merges the backed-up Ring identities' contacts into the stored ones, per identity, leaving out those already
     * kept. They belong to no sign-in, so the merge writes whoever is signed in.
     */
    suspend fun restoreRingContacts(backup: Map<String, List<RingContact>>?): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            if (backup.isNullOrEmpty()) return@withContext
            pubkyStore.update { data -> data.copy(ringContacts = mergedRingContacts(data.ringContacts, backup)) }
            notifyBackupStateChanged()
            // A Ring identity signed in now shows the restored contacts: a load under way reads them again.
            synchronized(contactsLock) { contactsRevision++ }
            if (currentSignIn() != null) loadContactRecords()
        }
    }

    /**
     * Adds the contacts a backup or another device has as deleted, per identity. One the user added back since stays a
     * contact, whom Allowances pay as before: the list only keeps the Shop import from adding it.
     */
    suspend fun addDeletedContacts(backup: Map<String, Set<String>>?): Result<Unit> = runSuspendCatching {
        withContext(ioDispatcher) {
            if (backup.isNullOrEmpty()) return@withContext
            pubkyStore.update { it.withDeletedContacts(backup) }
        }
    }

    private fun PubkyStoreData.withDeletedContacts(others: Map<String, Set<String>>) = copy(
        deletedContacts = (deletedContacts.keys + others.keys).associateWith {
            deletedContacts[it].orEmpty() + others[it].orEmpty()
        },
    )

    /**
     * Signs [signIn] in again with its stored key; false without a key. Runs under the initialize lock, which every
     * sign-in change and teardown takes, so none runs beside it; work already holding the lock refreshes in place. Once
     * [signIn] ended it fails with [PubkyContactError.SignInChanged], so a sign-in made meanwhile is left alone.
     */
    suspend fun refreshSessionIfPossible(signIn: PubkySignIn): Result<Boolean> = withContext(ioDispatcher) {
        identityChange {
            if (currentCoroutineContext()[InitializeLockHeld] != null) {
                refreshFor(signIn)
            } else {
                withInitializedLock { refreshFor(signIn) }
            }
        }
    }

    private suspend fun refreshFor(signIn: PubkySignIn): Boolean {
        requireCurrentAfterFailure(signIn)
        val refreshed = runSuspendCatching { refreshSession(continuesSignIn = true) }
        requireCurrentAfterFailure(signIn)
        return refreshed.getOrThrow()
    }

    private suspend fun refreshSession(continuesSignIn: Boolean): Boolean {
        val storedSecretKeyHex = activeSecretKeyHex() ?: return false

        signingInWithSavedKey { pubkyService.signIn(storedSecretKeyHex) }
        val publicKey = pubkyService.publicKeyFromSecret(storedSecretKeyHex).ensurePubkyPrefix()

        notifyBackupStateChanged()
        if (continuesSignIn) continueSignIn(publicKey)
        return true
    }

    // endregion

    // region Sign out

    /**
     * Signs out [signIn], or whoever is signed in without one. With [whileSignedOut] it stops, checked under the lock,
     * once anyone signed in, as a profile deletion begun signed out must not sign out the identity signed in since.
     * It ends on this phone whatever the network does: what it doesn't take in time stays undone there. It fails only
     * when the key can't be deleted here: the identity then stays, and another call tries again.
     * With [isProfileDeleted] its Paykit app leaves the identity for good; after any other sign-out it opens again.
     */
    suspend fun signOut(
        signIn: PubkySignIn? = null,
        whileSignedOut: Boolean = false,
        isProfileDeleted: Boolean = false,
    ): Result<Unit> = signOutWithWithdrawal(signIn, whileSignedOut, isProfileDeleted).map { Unit }

    private suspend fun signOutWithWithdrawal(
        signIn: PubkySignIn?,
        whileSignedOut: Boolean,
        isProfileDeleted: Boolean,
    ): Result<Boolean> = withContext(NonCancellable + ioDispatcher) {
        identityChange { signOutAdmitted(signIn, whileSignedOut, isProfileDeleted).getOrThrow() }
    }

    private suspend fun signOutAdmitted(
        signIn: PubkySignIn?,
        whileSignedOut: Boolean,
        isProfileDeleted: Boolean,
    ): Result<Boolean> =
        withInitializedLock {
            if ((signIn != null && !isCurrent(signIn)) || (whileSignedOut && _publicKey.value != null)) {
                return@withInitializedLock Result.failure(PubkyContactError.SignInChanged)
            }
            val publicKey = _publicKey.value
            runSuspendCatching {
                // First, so that whatever ends the sign-out early leaves the removal to the next sign-in.
                if (publicKey != null) noteLegacyWithdrawal(publicKey, isOwed = true)
                // A deletion removes the backup.
                signingOut(hasLastBackup = publicKey != null && !isProfileDeleted) {
                    var isRemovalOwed = publicKey != null
                    // Leaving tries again on a shorter timeout. Nothing publishes during deletion, so a failed
                    // retry cannot undo a withdrawal the homeserver already confirmed.
                    val alreadyWithdrawn = isProfileDeleted && paykitWalletService.publicEndpointsWithdrawn
                    if (isProfileDeleted) leavePaykit(publicKey)
                    val withdrawn = alreadyWithdrawn ||
                        (isProfileDeleted && paykitWalletService.publicEndpointsWithdrawn)
                    // Both before the session they write through is revoked, and side by side, so that neither takes
                    // the other's time.
                    withTimeoutOrNull(SIGN_OUT_NETWORK_TIMEOUT - SIGN_OUT_REVOKE_TIMEOUT) {
                        // A slow stop finishes by itself.
                        if (!isProfileDeleted) launch { stopPaykitWallet() }
                        // A sign-out the user asked for removes the Paykit v0.1 endpoints while the session can; a
                        // rolled back adoption or creation never does, as the identity may still be live on another
                        // device.
                        if (publicKey != null) {
                            isRemovalOwed = !deleteLegacyPaymentEndpoints(publicKey).getOrDefault(false)
                        }
                    } ?: Logger.warn("Signed out before what the identity shares was withdrawn", context = TAG)
                    withTimeoutOrNull(SIGN_OUT_REVOKE_TIMEOUT) { signOutRemotely() }
                        ?: Logger.warn("Signed out before the homeserver ended the session", context = TAG)
                    endRingRequests()
                    if (publicKey != null) noteLegacyWithdrawal(publicKey, isRemovalOwed)
                    // Forgets a session the homeserver didn't revoke, too.
                    val forgotten = runSuspendCatching { pubkyService.clearSessionAccess() }
                    if (forgotten.isFailure && !deleteIdentityKeys()) {
                        clearAuthenticatedState(clearCachedProfile = false, preserveStoredIdentity = true)
                        forgotten.getOrThrow()
                    }
                    clearLocalState(isPaykitWalletStopped = true)
                    withdrawn
                }
            }
        }

    // As [tearingDown], after the store's last backup, as the wallet closes once the sign-in has ended. No other wallet
    // opens meanwhile: it would go on for the identity that leaves.
    private suspend fun <T> signingOut(hasLastBackup: Boolean = true, block: suspend () -> T): T {
        isSigningOut = true
        return try {
            if (hasLastBackup) finishPaykitStoreBackup()
            tearingDown(block)
        } finally {
            isSigningOut = false
        }
    }

    // The next identity to sign in deletes this one's store, which only the open wallet can back up. While the wallet
    // is paused, the backup is the other phone's.
    private suspend fun finishPaykitStoreBackup() {
        if (paykitWalletService.isPaused.value) return
        // The backup only needs the wallet, so the requests don't stay on screen for it.
        paykitWalletService.endLists()
        runSuspendCatching {
            withTimeoutOrNull(LAST_STORE_BACKUP_TIMEOUT) { backupRepo.get().finishPaykitStoreBackup().getOrThrow() }
                ?: Logger.warn("Gave up backing up the Paykit store before a sign-out", context = TAG)
        }.onFailure { Logger.warn("Failed to back up the Paykit store before a sign-out", it, context = TAG) }
    }

    // Left open or approved, it would sign the identity in again at a later start.
    private suspend fun endRingRequests() {
        runSuspendCatching { paykitWalletService.ringSignIn.cancel() }
            .onFailure { Logger.warn("Failed to end the Ring sign-in", it, context = TAG) }
        runSuspendCatching { paykitWalletService.ringShop.cancel() }
            .onFailure { Logger.warn("Failed to forget a shop's request", it, context = TAG) }
    }

    // Also of an identity whose key is saved without a session, which a restore signs in all the same.
    private suspend fun unrestoredIdentityPublicKey(): String? = runSuspendCatching {
        withContext(ioDispatcher) {
            localSecretPublicKey() ?: adoptedRingPubky()?.let(PubkyPublicKeyFormat::canonicalizedStored)
        }
    }.getOrNull()

    private suspend fun signOutRemotely() {
        runSuspendCatching { pubkyService.signOut() }
            .onFailure { Logger.error("Failed to revoke Pubky session during sign out", it, context = TAG) }
    }

    suspend fun forgetUnrestoredIdentity(): Result<Boolean> = withContext(NonCancellable + ioDispatcher) {
        identityChange {
            withInitializedLock {
                if (_publicKey.value != null) return@withInitializedLock false
                // Without the session nothing removes its Paykit v0.1 endpoints now: its next sign-in does.
                unrestoredIdentityPublicKey()?.let { noteLegacyWithdrawal(it, isOwed = true) }
                // The wallet can be open all the same, as at launch it doesn't wait for the session.
                signingOut {
                    stopPaykitWallet()
                    pubkyService.clearSessionAccess()
                    endRingRequests()
                    clearLocalState(isPaykitWalletStopped = true)
                }
                true
            }
        }.onFailure { Logger.error("Failed to forget unrestored Pubky identity", it, context = TAG) }
    }

    /** For the wallet wipe, which holds the admission. It fails rather than wait on for the lock of a native call. */
    suspend fun wipeLocalState() = identityOperations.transition {
        awaitWipeDrain { awaitInitialization() }
        initializeMutex.withWipeLock {
            tearingDown {
                runSuspendCatching {
                    withContext(ioDispatcher) { pubkyService.clearSessionAccess() }
                }.onFailure {
                    Logger.warn("Failed to forget local Pubky session access", it, context = TAG)
                }
                clearLocalState()
            }
        }
    }

    // endregion

    // region Private helpers

    private fun evictPubkyImages() {
        imageLoader.memoryCache?.let { cache ->
            cache.keys.filter { it.key.startsWith(PUBKY_SCHEME) || ContactPhotos.isReference(it.key) }
                .forEach { cache.remove(it) }
        }
        clearPubkyImageDiskCache()
    }

    private fun clearPubkyImageDiskCache() {
        imageCacheEpoch.advance()
        runCatching { imageLoader.diskCache?.clear() }
            .onFailure { Logger.warn("Failed to clear pubky image disk cache", it, context = TAG) }
    }

    /** A failed read is tried once more, and so is an empty answer unless [retryEmpty] is false. */
    private suspend fun <T : Any> readRetryingOnce(
        publicKey: String,
        retryEmpty: Boolean = true,
        read: suspend () -> T?,
    ): T? {
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            val result = runSuspendCatching { read() }
            if (result.isSuccess && (result.getOrNull() != null || !retryEmpty || attempt == 1)) {
                return result.getOrNull()
            }
            result.exceptionOrNull()?.let { lastError = it }
            if (attempt == 0) {
                Logger.warn("Retrying profile read for '${redacted(publicKey)}'", lastError, context = TAG)
                delay(250)
            }
        }
        lastError?.let { throw it }
        return null
    }

    private suspend fun cacheMetadata(profile: PubkyProfile, isCurrent: () -> Boolean) {
        pubkyStore.update {
            if (!isCurrent()) return@update it
            it.copy(
                ownerPublicKey = profile.publicKey,
                cachedProfileOwner = profile.publicKey,
                cachedName = profile.name,
                cachedImageUri = profile.imageUrl,
            )
        }
    }

    private suspend fun clearCachedProfileMetadata(publicKey: String, isCurrent: () -> Boolean) {
        runSuspendCatching {
            pubkyStore.update {
                if (!isCurrent()) return@update it
                val cacheOwner = it.cachedProfileOwner ?: it.ownerPublicKey
                if (cacheOwner != null && !PubkyPublicKeyFormat.matches(cacheOwner, publicKey)) return@update it
                it.copy(
                    cachedProfileOwner = null,
                    cachedName = null,
                    cachedImageUri = null,
                )
            }
        }.onFailure { Logger.warn("Failed to clear cached profile metadata", it, context = TAG) }
    }

    private suspend fun managedSecretKeyFor(publicKey: String): String? = withContext(ioDispatcher) {
        val bareKey = publicKey.removePrefix(PUBKY_PREFIX)
        val secretKeyHex = keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
            ?: return@withContext matchingRingSecretKey(bareKey)

        val derivedPublicKey = runSuspendCatching {
            pubkyService.publicKeyFromSecret(secretKeyHex).ensurePubkyPrefix()
        }.onFailure {
            Logger.warn("Ignoring invalid managed secret key for '${redacted(publicKey)}'", it, context = TAG)
        }.getOrNull()

        if (derivedPublicKey == publicKey) {
            return@withContext secretKeyHex
        }

        if (derivedPublicKey != null) {
            Logger.warn("Ignoring stale managed secret key for '${redacted(publicKey)}'", context = TAG)
        }
        // The stale key stays: a key check never deletes, as the key it read may be the next identity's.
        matchingRingSecretKey(bareKey)
    }

    private suspend fun matchingRingSecretKey(bareKey: String): String? = bareKey
        .takeIf {
            keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name) ==
                "${SharedPubkyContract.RING_SOURCE_PREFIX}$bareKey"
        }
        ?.let { sharedPubkyClient.ringCredential(it).getOrNull() }

    private suspend fun adoptedRingPubky(): String? =
        runSuspendCatching { keychain.loadString(Keychain.Key.SHARED_PUBKY_SOURCE.name) }.getOrNull()
            .let(SharedPubkyContract::ringPubky)

    private suspend fun adoptedSecretKeyHex(): String? {
        val pubky = adoptedRingPubky() ?: return null
        return sharedPubkyClient.ringCredential(pubky)
            .onFailure { Logger.warn("Failed to read adopted ring credential", it, context = TAG) }
            .getOrNull()
    }

    private suspend fun activeSecretKeyHex(): String? {
        val publicKey = _publicKey.value ?: return keychain.loadString(Keychain.Key.PUBKY_SECRET_KEY.name)
        return managedSecretKeyFor(publicKey)
    }

    private suspend fun deriveLocalSecretKeyFromWalletSeed(): String = withContext(ioDispatcher) {
        val mnemonic = requireNotNull(keychain.loadString(Keychain.Key.BIP39_MNEMONIC.name)) {
            "BIP39 mnemonic not found in keychain"
        }
        pubkyService.secretKeyFromMnemonic(mnemonic)
    }

    private fun notifyBackupStateChanged() {
        _backupStateVersion.update { it + 1 }
    }

    private fun setProfile(profile: PubkyProfile?) = synchronized(profileStateLock) {
        profileWriteGeneration.incrementAndGet()
        isCopyUnseen = false
        if (profile == null) {
            ownProfileRevision.value = null
            tagsUnavailable = false
        } else {
            pendingProfileRetrySignIn.value = null
        }
        _profile.value = profile
        missingProfile.value = null
    }

    private fun installSavedProfile(
        saved: SavedProfile,
        signIn: PubkySignIn? = null,
        deletionAtStart: Long = NO_DELETION_SENT,
        mayBeDeleted: Boolean = false,
    ): Boolean = synchronized(profileStateLock) {
        if (signIn != null && !(isCurrent(signIn) && isUndeletedSince(signIn, deletionAtStart))) {
            return@synchronized false
        }
        // Without it the next edit loads what is there first.
        ownProfileRevision.value = saved.revision.takeUnless { mayBeDeleted }
        saved.tagsUnread?.let { unread ->
            // A completed copy write has the installed tags. A read alone must respect any newer load.
            val currentRead = saved.tagsReadEpoch == null || tagsReadEpoch.get() == saved.tagsReadEpoch
            if (unread || currentRead) tagsUnavailable = unread
        }
        setProfile(saved.profile)
        true
    }

    private fun startSignIn(
        publicKey: String,
        restoringStoredIdentity: Boolean = false,
        isCreated: Boolean = false,
    ) {
        if (!restoringStoredIdentity) storedIdentityRevision.incrementAndGet()
        askAgainForRevocation()
        invalidateReadOnlyProfile(keepingPublicKey = publicKey)
        moveSignIn(publicKey, publishesKey = true, isCreated = isCreated)
    }

    // Every sign-in starts and ends here, so [signIn] shows each change of the generation.
    private fun moveSignIn(
        next: String?,
        publishesKey: Boolean,
        awaitsSession: Boolean = false,
        isCreated: Boolean = false,
    ) {
        // The sign-in first: [currentSignIn] and [isCurrent] read only it, so the one it replaces has ended before
        // anything of the next one shows, even for the same identity.
        val generation = signInGeneration.incrementAndGet()
        val signIn = next?.let { PubkySignIn(it, generation) }
        unfinishedCreation.update { signIn.takeIf { isCreated } }
        pendingProfileRetrySignIn.value = null
        _signIn.update { signIn }
        _awaitsSession.update { awaitsSession }
        // A lookup of the ended sign-in would drop its result, so the next one looks the contact up again.
        cancelContactScreenLookups()
        cancelContactProfileRefresh()
        if (publishesKey) _publicKey.update { next }
    }

    private fun continueSignIn(publicKey: String) {
        // Restoring or refreshing the session already signed in keeps its sign-in, so an edit under way still saves.
        if (_publicKey.value != publicKey) startSignIn(publicKey, restoringStoredIdentity = true)
    }

    private fun invalidateReadOnlyProfile(keepingPublicKey: String? = null) = synchronized(readOnlyProfileLock) {
        readOnlyProfileGeneration.incrementAndGet()
        _readOnlyProfile.update { profile -> profile?.takeIf { it.publicKey == keepingPublicKey } }
    }

    private suspend fun clearAuthenticatedState(
        clearCachedProfile: Boolean = true,
        clearRestorationFailure: Boolean = true,
        preserveStoredIdentity: Boolean = false,
        awaitsSession: Boolean = false,
    ) = withContext(ioDispatcher) {
        // First, so work of the ending sign-in stops before the store reset below, and cannot write after it.
        moveSignIn(null, publishesKey = false, awaitsSession = awaitsSession)
        if (!preserveStoredIdentity) storedIdentityRevision.incrementAndGet()
        if (clearCachedProfile) {
            invalidateReadOnlyProfile()
            evictPubkyImages()
            profileWriteGeneration.incrementAndGet()
            runSuspendCatching { pubkyStore.reset() }
        }
        _publicKey.update { null }
        setProfile(null)
        clearContactState(keepsLastSeen = awaitsSession)
        if (clearRestorationFailure) _sessionRestorationFailed.update { false }
    }

    private suspend fun clearContactState(keepsLastSeen: Boolean = false) {
        synchronized(contactsLock) {
            contactRefresh?.second?.cancel()
            contactRefresh = null
            updateContacts { emptyList() }
            if (!keepsLastSeen) _lastSeenContacts.update { emptyList() }
            clearSessionContactProfiles()
            _contactsLoadVersion.update { 0L }
            clearPendingImportState()
        }
        _contactsLoadCompletionVersion.update { 0L }
    }

    private fun updateContacts(transform: (List<PubkyProfile>) -> List<PubkyProfile>) {
        synchronized(contactsLock) {
            contactsRevision++
            showContacts(transform)
        }
    }

    private fun showContacts(transform: (List<PubkyProfile>) -> List<PubkyProfile>) {
        synchronized(contactsLock) {
            _contacts.update(transform)
            contactSaves = _contacts.value.associate {
                it.publicKey to (contactSaves[it.publicKey] ?: ++lastContactSave)
            }
        }
    }

    /**
     * Which save of a contact is on the list, null when [publicKey] isn't. What was learned about a contact under
     * another number is about one removed since.
     */
    fun contactSave(publicKey: String): Long? = synchronized(contactsLock) { contactSaves[publicKey] }

    // Under the lock a clear takes too, and only while [signIn] lasts: a load that ends after a sign-out or switch
    // never makes the next identity's contacts, not loaded yet, look known to be none.
    private fun markContactsLoaded(signIn: PubkySignIn) = synchronized(contactsLock) {
        if (isCurrent(signIn)) _contactsLoadVersion.update { it + 1 }
    }

    private fun markContactsLoadCompleted() {
        _contactsLoadCompletionVersion.update { it + 1 }
    }

    /**
     * The Paykit wallet runs on the identity's key and session, so it stops before they go or change: until then it can
     * take back the payment lists its contacts hold and the public endpoints it published.
     */
    private suspend fun stopPaykitWallet() {
        runSuspendCatching { paykitWalletService.signOut() }
            .onFailure { Logger.error("Failed to stop the Paykit wallet", it, context = TAG) }
    }

    // Each of its steps has a limit of its own, and it goes on by itself past this one.
    private suspend fun leavePaykit(publicKey: String?) {
        runSuspendCatching {
            withTimeoutOrNull(LEAVE_PAYKIT_TIMEOUT) { paykitWalletService.leave(publicKey) }
                ?: Logger.warn("Gave up waiting for Paykit to leave", context = TAG)
        }.onFailure {
            Logger.error("Failed to leave Paykit", it, context = TAG)
            withTimeoutOrNull(SIGN_OUT_NETWORK_TIMEOUT - SIGN_OUT_REVOKE_TIMEOUT) { stopPaykitWallet() }
                ?: Logger.warn("Gave up waiting for Paykit to stop", context = TAG)
        }
    }

    private suspend fun clearLocalState(isPaykitWalletStopped: Boolean = false) = withContext(ioDispatcher) {
        tearingDown {
            if (!isPaykitWalletStopped) stopPaykitWallet()
            deleteIdentityKeys()
            runSuspendCatching { settingsStore.setPubkyProfileSetupPending(false) }
                .onFailure { Logger.warn("Failed to clear pending profile setup", it, context = TAG) }
            // Whatever was left to decide about this sign-in isn't about the next one.
            runSuspendCatching { settingsStore.setRingSignInUndecided(false) }
                .onFailure { Logger.warn("Failed to clear an undecided Ring sign-in", it, context = TAG) }
            markDeletion(DeletionMark.TornDown)
            // The choice to share was this identity's: the next one makes its own.
            stopSharingPublicEndpoints()
            clearAuthenticatedState()
            askAgainForRevocation()
            notifyBackupStateChanged()
        }
    }

    // Run under the initialize lock, as every sign-in change and refresh is: ends the sign-in and its public key first,
    // so its work stops and no old key shows while anything goes, and runs whole once started, so a cancel never leaves
    // a live session without a sign-in.
    private suspend fun <T> tearingDown(block: suspend () -> T): T = withContext(NonCancellable) {
        teardowns.incrementAndGet()
        try {
            // A deletion record write under way finishes first; a later one sees the teardown and stops.
            deletionMarkMutex.withLock {}
            moveSignIn(null, publishesKey = true)
            block()
        } finally {
            teardowns.decrementAndGet()
        }
    }

    // A Ring source left after its session would bring the signed-out identity back as lost or read-only.
    private suspend fun deleteIdentityKeys(): Boolean =
        deleteKeys(Keychain.Key.PAYKIT_SESSION, Keychain.Key.PUBKY_SECRET_KEY, Keychain.Key.SHARED_PUBKY_SOURCE)

    private suspend fun deleteKeys(vararg keys: Keychain.Key): Boolean = keys.map { key ->
        runSuspendCatching { keychain.delete(key.name) }
            .onFailure { Logger.warn("Failed to delete '${key.name}'", it, context = TAG) }
            .isSuccess
    }.all { it }

    // The wallet keeps only a contact's key, so its last seen name and picture show until its profile is read, as when
    // offline.
    private fun savedContact(
        publicKey: String,
        edits: Map<String, PubkyContactEdit>,
        names: Map<String, String>,
        legacyName: String? = null,
        images: Map<String, String> = emptyMap(),
    ): SavedContact {
        edits[publicKey]?.let {
            val profile = it.profile.toPubkyProfile(publicKey).withNameFallback()
            return SavedContact(profile, label = null, needsRefresh = false)
        }
        val name = names[publicKey]?.takeIf { it.isNotBlank() } ?: legacyName
        return SavedContact(
            profile = PubkyProfile.forDisplay(publicKey = publicKey, name = name, imageUrl = images[publicKey]),
            label = null,
            needsRefresh = true,
            showsLabelOnly = true,
            legacyName = legacyName,
        )
    }

    // A Ring contact shows the name kept for it, which the user may have edited, over the one its profile has.
    private fun savedRingContact(contact: RingContact, edits: Map<String, PubkyContactEdit>): SavedContact {
        if (contact.publicKey in edits) return savedContact(contact.publicKey, edits, names = emptyMap())
        val label = contact.name.takeIf { it.isNotBlank() }
        val profile = PubkyProfile.forDisplay(publicKey = contact.publicKey, name = label, imageUrl = null)
        return SavedContact(profile, label = label, needsRefresh = true, showsLabelOnly = true)
    }

    private suspend fun rememberContacts() {
        val (signIn, listed) = synchronized(contactsLock) {
            if (_contactsLoadVersion.value == 0L) return
            (currentSignIn() ?: return) to _contacts.value
        }
        runSuspendCatching {
            // Bitkit keeps a Ring identity's contacts itself.
            if (keepsRingContacts()) return@runSuspendCatching
            updateStoreWhile(signIn) { data ->
                val names = listed.associate {
                    val isNamed = it.name != PubkyProfile.placeholder(it.publicKey).name
                    it.publicKey to if (isNamed) it.name else data.contactNames[it.publicKey].orEmpty()
                }
                val images = listed.mapNotNull { contact -> contact.imageUrl?.let { contact.publicKey to it } }.toMap()
                data.copy(ownerPublicKey = signIn.publicKey, contactNames = names, contactImages = images)
            }
        }.onFailure { Logger.warn("Failed to remember contacts", it, context = TAG) }
    }

    // The wallet opens, and answers, only after the app: until its first read the contacts it last had show.
    private suspend fun showRememberedContacts(signIn: PubkySignIn) {
        if (_contactsLoadVersion.value != 0L || keepsRingContacts()) return
        val data = pubkyStore.data.first()
        if (data.ownerPublicKey != signIn.publicKey) return
        val remembered = data.rememberedContacts(signIn.publicKey)
        synchronized(contactsLock) {
            if (!isCurrent(signIn) || _contactsLoadVersion.value != 0L) return
            showContacts { current -> current.ifEmpty { remembered } }
        }
    }

    // At launch the wallet can open before the sign-in. What it shows then names the contacts as last seen.
    private suspend fun showLastSeenContacts() {
        if (!_awaitsSession.value) return
        runSuspendCatching {
            val publicKey = storedIdentityPublicKey()
            val data = pubkyStore.data.first()
            if (publicKey == null || !PubkyPublicKeyFormat.matches(data.ownerPublicKey, publicKey)) {
                return@runSuspendCatching
            }
            val remembered = data.rememberedContacts(publicKey)
            synchronized(contactsLock) {
                // Checked under the lock a sign-out clears them under.
                val isStillHeld = _awaitsSession.value ||
                    PubkyPublicKeyFormat.matches(_signIn.value?.publicKey, publicKey)
                if (isStillHeld) _lastSeenContacts.update { remembered }
            }
        }.onFailure { Logger.warn("Failed to read the contacts last seen", it, context = TAG) }
    }

    private fun PubkyStoreData.rememberedContacts(owner: String): List<PubkyProfile> {
        val edits = editsOf(owner)
        return contactNames.keys.map { savedContact(it, edits, contactNames, images = contactImages).profile }
            .sortedBy { it.name.lowercase() }
    }

    private fun PubkyProfile.namedAs(contact: SavedContact): PubkyProfile =
        if (contact.label.isNullOrBlank()) withNameFallback(contact.legacyName) else copy(name = contact.label)

    private fun SavedContact.withSessionProfile(owner: String, now: Long): SavedContact {
        if (!needsRefresh) return this
        val cached = sessionContactProfile(owner, profile.publicKey) ?: return this
        return copy(
            profile = cached.profile.namedAs(this),
            needsRefresh = !cached.isFresh(now),
            showsLabelOnly = false,
        )
    }

    private fun refreshContactProfiles(owner: PubkySignIn, contacts: List<SavedContact>) {
        if (contacts.isEmpty()) return
        val refresh = ContactProfileRefresh(
            owner = owner,
            contacts = contacts,
            scope = scope,
            lookUp = { refresh, contact -> refreshContactProfile(owner, contact, refresh) },
            onFinished = { synchronized(contactsLock) { applyRefreshResults(it) } },
        )
        val replaced = synchronized(contactsLock) {
            val active = contactProfileRefresh
            if (!isCurrent(owner) || active?.covers(refresh) == true) {
                refresh.job.cancel()
                return
            }
            contactProfileRefresh = refresh
            active
        }
        replaced?.job?.cancel()
        refresh.start()
    }

    private suspend fun refreshContactProfile(
        owner: PubkySignIn,
        contact: SavedContact,
        refresh: ContactProfileRefresh? = null,
    ) {
        val lookup = currentCoroutineContext().job
        val publicKey = contact.profile.publicKey
        val resolved = resolveContactProfile(publicKey, retry = false)
            .onFailure { Logger.warn("Failed to resolve contact '${redacted(publicKey)}'", it, context = TAG) }
            .getOrNull() ?: return
        val refreshed = RefreshedContact(contact, resolved.namedAs(contact))
        synchronized(contactsLock) {
            if (!isCurrent(owner) || !lookup.isActive) return
            cacheSessionContactProfiles(owner, listOf(resolved))
            when (refresh) {
                null -> applyRefreshedContacts(listOf(refreshed))
                else -> queueRefreshedContact(refresh, refreshed)
            }
        }
    }

    private fun queueRefreshedContact(refresh: ContactProfileRefresh, refreshed: RefreshedContact) {
        refresh.pendingResults[refreshed.contact.profile.publicKey] = refreshed
        if (refresh.scheduledApply != null) return
        refresh.scheduledApply = refresh.refreshScope.launch {
            delay(CONTACT_REFRESH_BATCH_WINDOW)
            synchronized(contactsLock) { applyRefreshResults(refresh) }
        }
    }

    private fun applyRefreshResults(refresh: ContactProfileRefresh) {
        refresh.scheduledApply?.cancel()
        refresh.scheduledApply = null
        val results = refresh.pendingResults.values.toList()
        refresh.pendingResults.clear()
        if (results.isEmpty() || refresh.job.isCancelled || !isCurrent(refresh.owner)) return
        applyRefreshedContacts(results)
    }

    private fun applyRefreshedContacts(results: List<RefreshedContact>) {
        val replacements = results.associate { it.contact.profile to it.profile }
        if (_contacts.value.none { it in replacements }) return
        _contacts.update { current -> current.map { replacements[it] ?: it }.sortedBy { it.name.lowercase() } }
    }

    private fun sessionContactProfile(owner: String, publicKey: String): SessionContactProfile? =
        synchronized(contactsLock) {
            sessionContactProfiles[publicKey].takeIf { sessionContactProfilesOwner == owner }
        }

    private fun cacheSessionContactProfiles(signIn: PubkySignIn, profiles: Collection<PubkyProfile>) {
        val owner = signIn.publicKey
        synchronized(contactsLock) {
            if (!isCurrent(signIn)) return
            if (sessionContactProfilesOwner != owner) {
                sessionContactProfiles.clear()
                sessionContactProfilesOwner = owner
            }
            val now = clock.nowMs()
            profiles.filter { it != PubkyProfile.placeholder(it.publicKey) }
                .forEach { sessionContactProfiles[it.publicKey] = SessionContactProfile(it, now) }
        }
    }

    private fun clearSessionContactProfiles() {
        synchronized(contactsLock) {
            cancelContactProfileRefresh()
            cancelContactScreenLookups()
            sessionContactProfiles.clear()
            sessionContactProfilesOwner = null
        }
    }

    // A lookup under way for a removed contact must not bring its old profile back once it is added again.
    private fun forgetContactProfile(publicKey: String) = synchronized(contactsLock) {
        contactScreenLookups.remove(publicKey)?.second?.cancel()
        contactProfileRefresh?.drop(publicKey)
        sessionContactProfiles.remove(publicKey)
    }

    private fun cancelContactProfileRefresh() {
        synchronized(contactsLock) {
            contactProfileRefresh?.job?.cancel()
            contactProfileRefresh?.pendingResults?.clear()
            contactProfileRefresh = null
        }
    }

    private fun cancelContactScreenLookups() {
        synchronized(contactsLock) {
            contactScreenLookups.values.forEach { it.second.cancel() }
            contactScreenLookups.clear()
        }
    }

    private suspend fun resolveContactProfile(publicKey: String, retry: Boolean): Result<PubkyProfile?> =
        runSuspendCatching {
            withContext(ioDispatcher) {
                val prefixedKey = publicKey.ensurePubkyPrefix()
                if (!retry) return@withContext resolveProfileOnce(prefixedKey)
                // A contact without a profile is a final answer: only a failed read is tried again.
                readRetryingOnce(prefixedKey, retryEmpty = false) { resolveProfileOnce(prefixedKey) }
            }
        }

    // The pubky.app profile, else the Bitkit profile copy of a contact who has not moved to pubky.app yet.
    private suspend fun resolveProfileOnce(prefixedKey: String): PubkyProfile? =
        pubkyService.fetchPubkyProfileWithRevision(prefixedKey)
            ?.let { PubkyProfile.fromPubkyProfile(prefixedKey, it.profile) }
            ?: pubkyService.fetchBitkitProfileCopy(prefixedKey)?.toPubkyProfile(prefixedKey)

    private suspend fun saveContactEdit(profile: PubkyProfile, signIn: PubkySignIn) {
        val identity = ringKey(signIn.publicKey)
        pubkyStore.update { data ->
            // Checked as the store applies the write: sign-out ends the sign-in before it resets the store.
            if (!isCurrent(signIn)) return@update data
            val edits = data.contactEdits[identity].orEmpty()
            // After the edit it replaces, also with a clock set back, or that one would win on another device.
            val updatedAt = maxOf(clock.nowMs(), (edits[profile.publicKey]?.updatedAt ?: 0) + 1)
            val edit = PubkyContactEdit(profile.toProfileData(), updatedAt)
            data.copy(
                ownerPublicKey = signIn.publicKey,
                contactEdits = data.withEdits(identity, edits + (profile.publicKey to edit)),
            )
        }
        if (isCurrent(signIn)) notifyBackupStateChanged()
    }

    private fun PubkyStoreData.editsOf(publicKey: String) = contactEdits[ringKey(publicKey)].orEmpty()

    private fun PubkyStoreData.withEdits(identity: String, edits: Map<String, PubkyContactEdit>): PubkyContactEdits =
        if (edits.isEmpty()) contactEdits - identity else contactEdits + (identity to edits)

    // Edits from a version that kept no identity are those of the first one to sign in that has the contact.
    private suspend fun withKnownEdits(signIn: PubkySignIn, contacts: List<String>): PubkyStoreData {
        val data = pubkyStore.data.first()
        val claimed = data.contactEdits[UNKNOWN_EDIT_IDENTITY].orEmpty().keys.intersect(contacts.toSet())
        if (claimed.isEmpty()) return data
        updateStoreWhile(signIn) { current ->
            val unknown = current.contactEdits[UNKNOWN_EDIT_IDENTITY].orEmpty()
            val edits = unknown.filterKeys { it in claimed } + current.editsOf(signIn.publicKey)
            current.copy(contactEdits = current.withEdits(ringKey(signIn.publicKey), edits))
                .run { copy(contactEdits = withEdits(UNKNOWN_EDIT_IDENTITY, unknown - claimed)) }
        }
        notifyBackupStateChanged()
        return pubkyStore.data.first()
    }

    /**
     * Whether Bitkit keeps the signed-in identity's contacts itself, instead of its Paykit wallet's allow list: a Ring
     * identity's, until the wallet first opened here. An app that cannot be read counts as opened, so no contact shows
     * as gone.
     */
    suspend fun keepsRingContacts(): Boolean = isRingAdoptedIdentity() && !isWalletOpen() &&
        !runSuspendCatching { withContext(ioDispatcher) { paykitWalletService.canOpen() } }.getOrDefault(true)

    /** Whether a Ring identity's wallet has yet to open for the first time here, so no payment request can be sent. */
    fun isRingWalletPending(): Flow<Boolean> =
        combine(signIn, paykitWalletService.openToken) { _, _ -> keepsRingContacts() }.distinctUntilChanged()

    // The open token alone tells the wallet open, so no reader sees it open under a token not yet set.
    private fun isWalletOpen(): Boolean = paykitWalletService.openToken.value != 0L

    private fun ringKey(publicKey: String): String = PubkyPublicKeyFormat.canonicalizedStored(publicKey) ?: publicKey

    private fun PubkyStoreData.withDeleted(signIn: PubkySignIn, publicKeys: List<String>): Map<String, Set<String>> {
        val key = ringKey(signIn.publicKey)
        val deleted = deletedContacts[key].orEmpty() + publicKeys
        return if (deleted.isEmpty()) deletedContacts else deletedContacts + (key to deleted)
    }

    // Under contactWriteMutex, after requireContactWritable. Calls [onSaving] before the wallet saves them.
    private suspend fun keepContacts(
        signIn: PubkySignIn,
        profiles: List<PubkyProfile>,
        onSaving: () -> Unit = {},
    ) {
        val key = ringKey(signIn.publicKey)
        val chosen = profiles.mapTo(mutableSetOf()) { it.publicKey }
        if (keepsRingContacts()) {
            noteNotDeleted(signIn, chosen)
            val kept = profiles.map { RingContact(it.publicKey, it.ringName()) }
            val keys = kept.mapTo(mutableSetOf()) { it.publicKey }
            updateRingContacts(signIn) { current -> current.filter { it.publicKey !in keys } + kept }
            return
        }
        val added = chosen - _contacts.value.mapTo(mutableSetOf()) { it.publicKey }
        if (added.isNotEmpty()) paykitLegacyImport.forget(key, added)
        // Again, as another identity's wallet can be open by now.
        requireCurrent(signIn)
        var saving = emptySet<String>()
        var saved = emptySet<String>()
        runSuspendCatching {
            paykitWalletService.keepContacts(profiles.map { it.publicKey }) { maySave, kept ->
                saving = maySave
                saved = kept
                onSaving()
            }
        }.onFailure {
            // Whom the wallet surely doesn't have keeps the name from 3.2. A save that Paykit still sends can arrive
            // after any look at the wallet.
            val mayArrive = if (it.mayHaveApplied()) saving else emptySet()
            val unsaved = if (mayArrive.containsAll(added)) {
                emptySet()
            } else {
                runSuspendCatching { added - mayArrive - paykitWalletService.peers().contacts }
                    .getOrDefault(emptySet())
            }
            // Once the sign-in ended, the wallet asked can be the next identity's.
            if (unsaved.isNotEmpty() && isCurrent(signIn)) paykitLegacyImport.remember(key, unsaved)
            noteSaved(signIn, saved)
            // A sign-out closes the wallet under the write, which then fails as closed: that is the sign-out's.
            requireCurrentAfterFailure(signIn)
            throw it
        }
        noteSaved(signIn, chosen)
    }

    // Only once they are saved, as no Allowance may pay a deleted contact whom the wallet didn't keep. One still noted
    // is a contact all the same, so the save never fails for it.
    private suspend fun noteSaved(signIn: PubkySignIn, publicKeys: Set<String>) {
        runSuspendCatching { noteNotDeleted(signIn, publicKeys) }
            .onFailure { Logger.warn("Failed to note contacts added again", it, context = TAG) }
    }

    private suspend fun noteNotDeleted(signIn: PubkySignIn, publicKeys: Set<String>) {
        val key = ringKey(signIn.publicKey)
        if (pubkyStore.data.first().deletedContacts[key].orEmpty().none { it in publicKeys }) return
        updateStoreWhile(signIn) {
            it.copy(deletedContacts = it.deletedContacts + (key to it.deletedContacts[key].orEmpty() - publicKeys))
        }
        if (isCurrent(signIn)) notifyBackupStateChanged()
    }

    // A placeholder's name is its key, kept blank so the contact's profile name shows once it is found.
    private fun PubkyProfile.ringName(): String =
        name.takeUnless { it == PubkyPublicKeyFormat.display(publicKey) }.orEmpty()

    private suspend fun updateRingContacts(signIn: PubkySignIn, transform: (List<RingContact>) -> List<RingContact>) {
        val key = ringKey(signIn.publicKey)
        pubkyStore.update { data ->
            // Checked as the store applies the write, as for an override.
            if (!isCurrent(signIn)) return@update data
            data.copy(ringContacts = data.withRingContacts(key, transform(data.ringContacts[key].orEmpty())))
        }
        requireCurrent(signIn)
        notifyBackupStateChanged()
    }

    private fun PubkyStoreData.withRingContacts(identity: String, contacts: List<RingContact>) =
        if (contacts.isEmpty()) ringContacts - identity else ringContacts + (identity to contacts)

    private fun requireCurrent(signIn: PubkySignIn) {
        if (!isCurrent(signIn)) throw PubkyContactError.SignInChanged
    }

    // Under contactWriteMutex: a profile deletion ends in a sign-out, so a write during one is that sign-out's.
    private fun requireContactWritable(signIn: PubkySignIn) {
        requireCurrent(signIn)
        if (signIn in profileDeletions.value) throw PubkyContactError.SignInChanged
    }

    private suspend fun updateStoreWhile(signIn: PubkySignIn?, transform: (PubkyStoreData) -> PubkyStoreData) {
        // Checked as the store applies the write: a teardown ends the sign-in before it resets the store. Without a
        // sign-in, as when signing up under the initialize lock, there is none to end.
        pubkyStore.update { if (signIn != null && !isCurrent(signIn)) it else transform(it) }
    }

    private fun requireCurrentAfterFailure(signIn: PubkySignIn) {
        // A write that failed as a teardown closed the wallet or cleared the session, before the teardown ended the
        // sign-in, failed because of it: that is the teardown's. A sign-out whose revocation then fails leaves the user
        // signed in with that change dropped quietly, which is accepted: the wallet the sign-out shut opens again with
        // the next start, and the user can repeat the change.
        if (teardowns.get() > 0) throw PubkyContactError.SignInChanged
        requireCurrent(signIn)
    }

    // No Allowance pays [publicKeys] meanwhile, also while [delete] waits for its turn: the wallet still has them then.
    private suspend fun whileDeleting(publicKeys: List<String>, delete: suspend () -> Unit) {
        paykitWalletService.onDeletionBegins(publicKeys)
        try {
            delete()
        } finally {
            paykitWalletService.onDeletionEnded(publicKeys)
        }
    }

    /**
     * Runs [delete], which notes contacts as deleted right before the wallet's call that removes them, so a
     * deletion the app doesn't see end is known all the same. Nobody is deleted who can't be noted. Once [delete]
     * fails, whom the wallet still has is no longer noted, unless the removal may still arrive after any look at the
     * wallet's contacts: as Paykit sends it again later, its server gave no answer in time, or nothing tells how it
     * ended. Those it surely kept are told by the second function [delete] gets.
     */
    private suspend fun notingDeletion(
        signIn: PubkySignIn,
        delete: suspend (
            note: suspend (List<String>) -> Unit,
            noteStaying: suspend (Set<String>) -> Unit,
        ) -> Unit,
    ) {
        val identity = ringKey(signIn.publicKey)
        val noted = mutableSetOf<String>()
        val note: suspend (List<String>) -> Unit = { publicKeys ->
            var new = emptyList<String>()
            updateStoreWhile(signIn) {
                new = publicKeys - it.deletedContacts[identity].orEmpty().toSet()
                it.copy(deletedContacts = it.withDeleted(signIn, publicKeys))
            }
            // Once the sign-in ended nothing was noted.
            requireCurrent(signIn)
            noted += new
            // At once, as a deletion that fails can still arrive later: a restored phone has to know of it too. Also
            // one known as deleted here already: another phone that saved them again since made the last backup
            // without them.
            notifyBackupStateChanged()
        }
        val noteStaying: suspend (Set<String>) -> Unit = { publicKeys ->
            runSuspendCatching { noteNotDeleted(signIn, noted intersect publicKeys) }
                .onFailure { Logger.warn("Failed to note contacts that weren't deleted", it, context = TAG) }
            noted -= publicKeys
        }
        runSuspendCatching { delete(note, noteStaying) }.onFailure { error ->
            // Told by the error, as the wallet can't be asked any more.
            if (error is PaykitWalletClosedError) {
                noteStaying(error.staying)
                throw error
            }
            if (noted.isEmpty() || error.mayHaveApplied()) throw error
            val contacts = withTimeoutOrNull(CONTACTS_WALLET_OPEN_TIMEOUT) {
                runSuspendCatching { paykitWalletService.contacts() }.getOrDefault(emptyList())
            } ?: throw PaykitRequestsError.DeletionTimeout(error)
            noteStaying(contacts.toSet())
            throw error
        }
    }

    // In one write, or another device's copy merged in between would bring back what is gone already.
    private suspend fun forgetDeletedContact(publicKey: String, signIn: PubkySignIn) {
        val prefixedKey = publicKey.ensurePubkyPrefix()
        pubkyStore.update { data ->
            // Checked as the store applies the write, as for an upsert.
            if (!isCurrent(signIn)) return@update data
            val identity = ringKey(signIn.publicKey)
            val ringContacts = data.ringContacts[identity].orEmpty().filter { it.publicKey != prefixedKey }
            data.copy(
                ownerPublicKey = signIn.publicKey,
                ringContacts = data.withRingContacts(identity, ringContacts),
                contactEdits = data.withEdits(identity, data.contactEdits[identity].orEmpty() - prefixedKey),
                contactNames = data.contactNames - prefixedKey,
                contactImages = data.contactImages - prefixedKey,
                contactsWithApp = data.contactsWithApp.mapValues { it.value - prefixedKey },
                deletedContacts = data.withDeleted(signIn, listOf(prefixedKey)),
            )
        }
        notifyBackupStateChanged()
    }

    private fun requireCanonicalAddableContactPublicKey(
        publicKey: String,
        allowExisting: Boolean = false,
    ): String {
        val prefixedKey = PubkyPublicKeyFormat.canonicalized(publicKey)
        contactValidationError(prefixedKey, allowExisting)?.let { throw it }
        return checkNotNull(prefixedKey) { "Normalized pubky key is required" }
    }

    private fun contactValidationError(prefixedKey: String?, allowExisting: Boolean = false): PubkyContactError? {
        if (prefixedKey == null) return PubkyContactError.InvalidFormat
        if (PubkyPublicKeyFormat.matches(_publicKey.value, prefixedKey)) return PubkyContactError.CannotAddSelf
        if (!allowExisting && _contacts.value.any { PubkyPublicKeyFormat.matches(it.publicKey, prefixedKey) }) {
            return PubkyContactError.AlreadyExists
        }
        return null
    }

    private fun mergedRingContacts(
        stored: Map<String, List<RingContact>>,
        backup: Map<String, List<RingContact>>,
    ): Map<String, List<RingContact>> {
        val merged = stored.toMutableMap()
        backup.forEach { (identity, contacts) ->
            val key = PubkyPublicKeyFormat.canonicalizedStored(identity) ?: return@forEach
            // One the user added on another phone counts as added by the user here too.
            val own = contacts.filterNot { it.isFromShop }
                .mapNotNullTo(mutableSetOf()) { PubkyPublicKeyFormat.canonicalizedStored(it.publicKey) }
            val current = merged[key].orEmpty().map { if (it.publicKey in own) it.copy(isFromShop = false) else it }
            val known = current.mapTo(mutableSetOf()) { it.publicKey }
            val added = contacts.mapNotNull { contact ->
                val publicKey = PubkyPublicKeyFormat.canonicalizedStored(contact.publicKey)
                    ?.takeIf { it != key && known.add(it) }
                    ?: return@mapNotNull null
                contact.copy(publicKey = publicKey)
            }
            if (current.isNotEmpty() || added.isNotEmpty()) merged[key] = current + added
        }
        return merged
    }

    private fun String.ensurePubkyPrefix(): String =
        if (startsWith(PUBKY_PREFIX) && length != PubkyPublicKeyFormat.rawKeyLength) this else "$PUBKY_PREFIX$this"

    private fun redacted(publicKey: String): String = PubkyPublicKeyFormat.redacted(publicKey)

    // endregion
}
