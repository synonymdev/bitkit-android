# Pubky Integration

Paykit issuers should follow the [Paykit issuer interoperability contract](paykit-issuer-interoperability.md) for payment request and endpoint shapes accepted by Bitkit.

## Overview

Bitkit integrates [Pubky](https://pubky.org) decentralized identity. A user either creates a pubky in Bitkit or adopts one that [Pubky Ring](https://pubky.org) already owns, read through the shared pubky content provider. Once an identity is active, the user's profile name and avatar appear on the home screen header, a full profile page shows their bio, links, and a shareable QR code, and the contacts screen shows followed Pubky users.

## Identity Flow

```
ProfileIntroScreen → PubkyChoiceScreen → CreateProfileScreen → ProfileScreen
```

1. **ProfileIntroScreen** — presents the Pubky feature and a "Continue" button
2. **PubkyChoiceScreen** — lists the pubkys Pubky Ring owns, or offers creating one in Bitkit when there are none
3. **CreateProfileScreen** — signs the identity up on a homeserver and publishes the profile
4. **ProfileScreen** — displays the active identity's profile (name, bio, links, QR code)

An adopted Ring identity keeps its secret in Pubky Ring: Bitkit stores only the reference and reads the
secret just-in-time for signing. Bitkit still acts as an authenticator for incoming `pubkyauth://`
requests, which are approved from the Pubky auth approval sheet.

Bitkit sets the identity's Paykit wallet up with that shared key. When Paykit answers that another
installation signs for the identity, Ring manages it: `RingSignInRepo` signs it out again, opens Ring
with a request to approve Bitkit, and signs in once Ring did. The request survives Back and a restart.
A return link from Ring only wakes the waiting sign-in; its content is never trusted. Bitkit never
takes signing over from Ring by itself.

Ring can also manage a pubky made in Bitkit, with the key Bitkit shares, once the user chooses so in Ring, or
after an import into Ring. Ring reads Bitkit's signer and app from `SharedPubkyProvider`, as for its own
pubkys. `PaykitWalletService.ringManagedPubky()` tells when to turn to Ring: Paykit answered that another
installation signs, and the Ring on this phone shares the pubky itself. Then Ring approves shops and, after
it removed Bitkit, Bitkit too. All else stays as before, with the key in Bitkit.

## Service Layer (`PubkyService`)

Delegates Pubky operations to `PaykitSdkService`, which uses:

- **paykit-ffi** (`com.synonym:paykit-android`) — session management, auth approval, profile/contact resolution, and bounded file fetching
  - `fetchPubkyProfile()`, `fetchPubkyFollows()`, `resolveContactProfile()`, `fetchPubkyFileBounded()`

Paykit derives the delegated Paykit key from the active Pubky identity secret and the App Registry's current key generation. Authorized apps share encrypted Pubky-hosted Paykit state; Bitkit retains wallet-owned address reservations and pending payment proofs locally.

Shared-state deployments require Homeserver 0.15 or newer on every serving instance.
The Paykit dependency does not upgrade the homeserver or verify its version.
Uncertain-write recovery still retains pending markers and the five-minute
cooldown; Homeserver 0.15 does not eliminate every uncertain-publication case.

The Android dependency is `com.synonym:paykit-android` from GitHub Packages, pinned in `gradle/libs.versions.toml`. Local Paykit builds require the explicit `-PuseMavenLocal=paykit` opt-in; see [dependency setup](../README.md#2-github-packages-setup). What Bitkit shares with a shop it approves is described in [Pubky Auth companion claims](pubky-auth-companion-claims.md).

Session, state, key and publishing calls are serialized by `PaykitSdkService`'s operation lock. The public reads — `fetchFile()` (`fetchPubkyFileBounded()`), `fetchPubkyProfile()`, `fetchPubkyFollows()`, `resolveContactProfile()`, and the receiver reads `discoverRelevantReceiverPaths()`, `privateReceiverPathSelection()` and `paymentRequestReceiverPaths()` (`paykitReceiverPaths()` and `paykitReceiverMarker()`) — run outside that lock, at most 6 at once, and are cancelled with their caller. Only unauthenticated public reads may use that path. Reading or saving a contact record stays under the lock, so a caller that discovers receiver paths and then saves them takes the lock only for the save. A wallet wipe still applies to the public reads: one that needs an SDK instance builds it under the lock, one that starts during the wipe fails the way a locked call does, and one that the wipe overtakes fails instead of returning its result, while the wipe's own cleanup can still read.

Each public read names a lane. An interactive read, for something the user is looking at or waiting on — the user's own profile, avatars and other files, Pubky Ring choice rows, a single contact opened from Add Contact or the contact screen, and the receiver reads for one contact the user pays or sends a payment request to — takes one of the 6 read slots. A bulk read — the contacts list's background profile refresh, private sync's receiver discovery and marker reads, and the payment request target refresh over all saved contacts — first takes one of 4 bulk slots and then a read slot, so bulk work never holds more than 4 read slots and at least 2 stay free for interactive reads. A freed read slot goes to the oldest waiting interactive read before any waiting bulk read, also one already queued for a read slot, so a lookup the user waits on never waits behind bulk reads that asked for a slot first. Within each lane reads are first come, first served, and a cancelled read gives back the slots it holds. A caller can give `resolveContactProfile()` a timeout, which counts only while the read holds its read slot; a read that runs out is cancelled, gives back its slots and fails with `PaykitReadTimeoutError`, an ordinary error rather than a cancellation.

### Received Payment Attribution

Shared Payment Requests can identify a received payment's payer even when another authorized app
created the request. Attribution uses the request's immutable, accepted Bitcoin destinations, not
current contact endpoints or unverified payment proofs. Bitkit validates the network, checks every
known transaction output or the received Lightning payment hash, and leaves ambiguous matches
unlabelled. A successful shared-state refresh backfills only incoming activity with no contact;
existing labels and notes remain unchanged. Snapshots are scoped to the active Pubky identity.

### Approving a Shop

A shop's `pubkyauth://signin_grant` link carries a Pubky Dispatch request: the shop's server asks to join the identity as an app. `PubkyRepo.parseAuthUrl()` hands every link with an `x-pubky-dispatch-` parameter to Paykit's `readAppRequest`, so a request Paykit can't read is an invalid link and never an ordinary sign-in. Without Paykit payments (`PaykitFeatureFlags.arePaymentsAvailable`: mainnet, which has no Dispatch, and a build with `PAYKIT_UI_DISABLED`) or with the Paykit switch off, every such link is an invalid one, as the Paykit wallet never opens. `PubkyAuthShop` accepts exactly the rights a shop needs: `paykit_request:<label>`, `paykit_settlements` and `paykit_contacts`, one of each.

A shop joins a pubky linked from Pubky Ring the same way. Everything signed as the identity uses the key the wallet opened with, Bitkit's own or the one Ring shares, which is read at each use and never stored. Without it nothing is approved or sent.

An approval belongs to the pubky the sheet showed and to one opening of the wallet, `PaykitSigningWallet`. If another pubky has signed in since, it is refused. Closing the wallet lets no signer call start and waits for the ones that run, for three seconds at most. A call that takes longer loses its `PaykitWalletStoreHandle`: it writes neither to a store the wipe deleted nor to the next wallet's, and Paykit signs nothing new for it, because it saves each step before it takes it. A sign-out waits for this close and for the network, for five seconds together at most, and a wallet that opens later waits for the rest.

`ConnectShopUseCase` connects the shop. `PaykitAppsRepo.open()` opens the Paykit wallet, checks with Paykit that the link can be approved here and republishes the homeserver record. A link whose relay isn't public HTTPS on port 443 is refused there and shown as an invalid link. A shop whose payment request label another connected app uses is refused too, because nothing would tell the requests of the two apart. If the link asks for [receiving details](pubky-auth-companion-claims.md), Bitkit sends them next. `PaykitAppsRepo.approve()` then keeps what the shop calls itself in `PubkyStore` for Authorized Apps and lets Paykit approve the link. It runs to its end also when the screen that started it goes away. One tap on Authorize is one approval on a review of its own, never repeated by Bitkit. Only if another call keeps the signer busy, Paykit has not started, and Bitkit makes the same call again each second. When the approval could not be saved, a resume tells whether Paykit kept it and how it ended. It counts as kept only if Paykit then names more approvals of the shop than were open before. Otherwise the sheet offers Authorize again. Opening the link of a running or pending approval again shows that approval. One link is authorized at a time: tapping Authorize for another one meanwhile only tells that the first still runs. `PaykitGrantApprover` makes the homeserver grant for Paykit. It reports `NotSent` only when nothing can have reached the homeserver, because Paykit repeats a grant only then, and gives a grant up after 30 seconds as unknown. The approval ends in one of four ways:

| Outcome | Meaning | Shown |
| --- | --- | --- |
| `COMPLETED` | The shop has joined | The success screen, or a toast once the sheet is closed |
| `PENDING` | Saved, and finished later without the user | The sheet says that Bitkit finishes it |
| `UNCONFIRMED` | The grant may have been made, or Paykit no longer names a pending approval | A toast asks to check the service |
| `DROPPED` | The link can't be used any more | A toast asks to sign in from the service again |

`PaykitWalletStarter` calls `PaykitAppsRepo.resume()` once the wallet is open. It finishes the approvals and the disconnects that were cut short. When the app returns to the front it does so at most once an hour, unless one is still open or the last attempt failed. While an approval is pending and the wallet is open, `followPendingApprovals()` goes on with it every minute, until Paykit ends it an hour after the user's yes. That includes an earlier link of a shop whose newer one has ended, and an approval that Paykit may have kept though neither it nor the resume after it could be saved. One resume runs at a time, and one asked for meanwhile is made after it. An approval, a resume of the approvals and the disconnect of an app each keep the signer until they recorded how it ended, so none overwrites what another found.

Paykit keeps an approval for each link, so two links of one shop can be open at once, and a resume names only the shop, the link accepted last at the end. Bitkit shows and tells how that one stands. The end of an earlier link changes nothing about it: if the shop joined by it, only the list of apps and the account shared for that link are brought up to date. A new approval that fails leaves an earlier one to go on, and an account set up for the new link isn't finished by the earlier one, also not while nobody can tell whether Paykit kept the new approval.

The user is told once how an approval ended. While its sheet follows it in `PaykitAppsRepo.following()`, that tells it: on the sheet while that is open, by a toast after. Every other end comes from `untoldOutcomes` as a toast, also one whose sheet went away before it told anything. A failed approval of a shop is told by a toast even when another link is open by then.

#### When Pubky Ring Manages the Pubky

Bitkit can't approve the shop then, so Ring does, and Bitkit shares the receiving details afterwards. The seller chooses them and taps Authorize as always; Paykit answers `NotSigner`, and `ConnectShopUseCase` turns to Ring:

1. `PaykitRingShopApproval` keeps the link and the choice in the keychain. The shop waits five minutes for its link, so the request is good for that long.
2. `RingSignInRepo.openPaykitWallet()` has Ring approve Bitkit first if it hasn't yet, because a shop takes the account only from an app of the seller. The wallet opens once the user is back in Bitkit or the node runs. Leaving the sheet stops either wait. Once the sheet was left Ring isn't asked at all. If it had said that Bitkit finishes the approval by itself, a toast asks to try again.
3. Ring opens with the shop's own link, the pubky and the links to return with. A link that already carries one of those (`x-source`, `x-success`, `x-cancel` or `x-error`) or a fragment is refused in step 1, because Ring wouldn't return to Bitkit. The sheet goes back to Authorize and nothing has been shared or set up.
4. Ring's return with an approval goes on in the open sheet, or opens the sheet and goes on there, without another tap. Bitkit waits for its wallet to open, sends the receiving details and finishes the account's setup. The shop accepts Ring's approval and Bitkit's message in either order.

With a PIN, the trip to Ring locks Bitkit. The sheet stays open behind the lock, and until the unlock Ring isn't opened with the shop's link and nothing is shared. Then the shop goes on with the choice made before.

| Ring returns with | Bitkit |
| --- | --- |
| Success | Shares and shows the success screen |
| `dispatch-pending/unconfirmed` | Shares and asks to check the service |
| Cancel | Forgets the request and says nothing |
| `dispatch-refused/…` | Forgets the request, closes the sheet and asks to sign in from the service again |
| Any other error | Asks to try again; the next tap opens Ring with the same request |

If sending the details fails, the next tap sends the same message again without Ring. A return after the five minutes or for another pubky shares nothing and asks to sign in from the service again. When Android ended Bitkit meanwhile, the return or the next start goes on from the kept request once Bitkit is unlocked. While Ring still has to approve Bitkit itself, the shop waits for that answer too (`PaykitRingShopApproval.onSignIn`): once Ring approved Bitkit, it gets the shop's link without another tap. If Ring didn't, or too late, the user is asked to sign in from the service again. A sign-out forgets the request, and so does Bitkit when Ring no longer has the pubky. When another device signs for a pubky that the Ring on this phone doesn't manage, the sheet says to approve the request there.

### Authorized Apps

`AuthorizedAppsScreen` opens from the profile and lists the identity's apps, this phone's own first. The profile offers it while payments are on and Bitkit has the identity's key or can read the one Pubky Ring shares (`PaykitAppsRepo.canListApps()`), also before the Paykit wallet was set up on this phone. It checks that again whenever the user comes back to the profile. Where another app or device signs for the pubky, the screen says so instead of listing anything. When that is the Ring on this phone, a button opens it, and the screen loads the list again on the way back. For a pubky made in Bitkit another button has Bitkit manage it again, after the app's own check. Nothing else takes signing over from Ring or another phone, and nothing repeats it after a failure (`PaykitWalletService.manageHere()`).

- An app's name is what its sign-in link called itself when it was approved on this phone for this pubky. An app approved elsewhere is shown by its App ID.
- An app with exactly a shop's rights is a service, and one that may pay, request payments and manage contacts is another wallet. For anything else the permissions are shown as unavailable.
- A list that can't be loaded is a failure with a retry, never an empty list.
- An open list is loaded again when a shop joined or an app was disconnected meanwhile (`PaykitAppsRepo.listChanges`). If that fails, it stays as it is.

`PaykitAppsRepo.disconnect()` revokes the app in Paykit and then ends every homeserver grant that names its app record. It fails only while the app is still connected. If Paykit kept the revocation but couldn't publish it, or the grants couldn't be ended, the app stays listed as disconnected and `resume()` finishes it. `PubkyStore` keeps which disconnects are finished for each identity, because Paykit lists a removed app for good. That and an app's name are kept only while the wallet is open, so nothing is left of a call that outlasts a sign-out or a wipe. An app Paykit still lists as connected is always shown. An expired app is never disconnected by itself: it can be renewed under its App ID and needs its grants for that.

All of this belongs to one sign-in, which `PaykitWalletService.signInId` numbers: a sign-out, a switch to another identity and a wipe start a new one, a wallet that closes and opens again with the node doesn't. The outcomes, the time of the last resume and the sheets of shops are gone with it, and an approval that outlasts it changes, tells and holds up nothing in the next one, even when the same pubky signs in again. If its approval is still open then, Paykit names it at the next resume.

## Repository Layer (`PubkyRepo`)

Manages session lifecycle, identity adoption, and profile data. Singleton scoped.

### Initialization

- `PubkyRepo` self-initializes via `init {}` block — no external trigger needed
- `AppViewModel` injects `PubkyRepo` to ensure Hilt creates it at app startup
- `initialize()` attempts to restore any saved session via `importSession()`
- If restoration fails, saved credentials and cached profile data remain available for retry
- Recovery retries on connectivity restoration and app resume, and an adopted Ring credential can re-sign in the same identity
- A `pubkyauth://` authorization deep link waits for `awaitIdentityReady()` as well as the first restore, so a link that cold-starts Bitkit after the first restore failed waits for the retry instead of reporting a missing identity. When no session is active, `awaitIdentityReady()` retries the restore once on the same lock as the resume retry, adoption, identity creation and backup restore, so it waits for one already running and never restores twice. It returns `Ready`, `Missing` (no saved identity, decided without a network call) or `Unavailable` (a saved identity whose session could not be restored yet; its credentials, cached profile and the session-expired flag are left alone). The retry runs in the repository scope, so a newer scan that supersedes the link cannot interrupt a half-done `importSession()`, and the profile and contacts it loads are not awaited
- An authorization request that finds no active session shows "Pubky Identity Required" only when no identity is saved. With a saved identity that could not be restored, the deep link and the scanner both show a retryable "Couldn't Load Your Pubky Profile" error instead

### Profile Loading

- `loadProfile()` fetches the profile for the authenticated public key
- Uses a `Mutex` to serialize loads, then re-checks the captured identity before fetching
- Re-checks `_publicKey` after the network call to guard against a concurrent `signOut()`
- Profile name and image URI are cached in `PubkyStore` (DataStore) for instant display on launch before the full profile loads
- The cache also records the public key it was taken from (`cachedProfileOwner`). Only the profile cache writes that field, and it is cleared together with the cached name and image URI
- `ProfileScreen` shows the cached name and avatar with an inline loading indicator while a load is in flight, but only when the cached owner matches the current public key. `ProfileViewModel` makes this decision and exposes the cached profile only under those conditions. While the session is still restoring there is no public key to match, so Profile shows a plain spinner (`ProfileLoading`) until it is back. Editing, tags and the other profile actions wait for the loaded profile, and a failed load still shows the retry state
- Opening `ProfileScreen` always starts a background refresh, so tag and profile edits build on the latest published profile once it completes. An already loaded profile stays on screen while it runs, and a result overtaken by a save, deletion or identity change is dropped. When a load is already in flight, such as the startup load, the screen waits for it instead of queueing a second load, then loads once more only if it ended without a profile for the current public key and the user is still signed in. Retry always reloads

### Exposed State

| StateFlow | Description |
|---|---|
| `profile` | Full `PubkyProfile` or null |
| `publicKey` | Authenticated user's public key |
| `isAuthenticated` | True while a public key is set |
| `displayName` | Profile name with cached fallback |
| `displayImageUri` | Profile image URI with cached fallback |
| `cachedProfile` | Cached profile name and image URI with the public key they belong to |
| `isLoadingProfile` | Loading indicator |
| `contacts` | List of followed `PubkyProfile` contacts |
| `isLoadingContacts` | Contacts loading indicator |
| `isImportingContacts` | True while a contact import runs |
| `contactImportVersion` | Bumped each time a contact import succeeds |
| `contactImportFailure` | The error of a failed contact import until `AppViewModel` shows it |

### Contacts

- `loadContacts()` reads the saved Paykit contact records and publishes them at once, without waiting for any profile lookup. Each row uses, in order, the user's profile override, the record's stored Paykit profile, a profile resolved earlier in this session, then the record's label. A record with neither an override nor a stored profile is then refreshed in the background on the bulk read lane via `resolveContactProfile()`, unless its profile was resolved in this session less than 10 minutes ago (`CONTACT_PROFILE_FRESHNESS`): coming back to Contacts from a contact's screen does not look every contact up again. The refresh applies the profiles it finds in batches, at most once every 300 ms (`CONTACT_REFRESH_BATCH_WINDOW`), sorting and publishing the list once per batch, so the rows do not jump once per contact; the last batch is applied as soon as every lookup of the refresh has finished. A batch is dropped when the refresh was stopped or the identity changed before it was applied. A record whose lookup failed or found no profile has no session profile, so every load looks it up again. A row the user edited or removed meanwhile is left alone, and repeated loads share one refresh while it covers the same contacts
- `isLoadingContacts`, `contactsLoadVersion` and `contactsLoadCompletionVersion` describe the saved records only: a load counts as finished once they are published. Background row updates change neither the version counters nor the set of contact keys, so the private Paykit sync observer in `AppViewModel`, which keys on the contact keys and whether contacts have loaded, does not run again for them
- The session profiles are kept in memory per identity, each with the time it was resolved. `prepareImport()`, `importContacts()`, `addContact()` and background refreshes add to them; sign-out, wipe, profile deletion, backup restore and a switch to another identity clear them, so the next load looks every contact up again, and stop a running refresh
- `prepareImport()` discovers followed keys via `fetchPubkyFollows()` and leaves out the identity's own key, also when it is spelled with other final z-base32 padding bits, and the pubky.app moderation accounts, then resolves each follow's profile once, since the Pubky Ring choice row waits on it. Each follow's lookup that still runs after 10 seconds (`IMPORT_FOLLOW_LOOKUP_TIMEOUT`) is cancelled and counts as failed, so one unreachable key cannot hold the preview for minutes. A follow it cannot resolve, such as a key that never published a profile or one whose lookup timed out, stays in the preview as a placeholder under its truncated public key. When there are follows but the identity's own profile can't be read, it fails and leaves nothing pending, so Contacts shows its import error and a Pubky Ring adoption toasts and opens Profile
- `importContacts()` saves the profiles `prepareImport()` resolved, labelled with the name the preview shows, without looking them up again: to the Paykit wallet's allow list, or for a Pubky Ring identity whose wallet hasn't opened yet to the contacts Bitkit keeps itself. A contact already in the contacts list and duplicate selections are skipped. A failed batch leaves them all pending, so the import screen stays open and a retry saves the rest. A failed import sets `contactImportFailure`, and `AppViewModel` shows its error toast, so the failure shows also after the user left the import screens. An import that stops because the identity changed, such as after a sign-out, reports nothing
- The import runs in `PubkyRepo`'s scope, so leaving the import screens does not stop it half way, and it rejects a sign-in that ended. `isImportingContacts` is true while an import runs, and the import screens disable Select, Import All and Continue meanwhile, and a second tap on Import All or Continue does not start a second import. A successful import clears the pending import itself and bumps `contactImportVersion`, so the import overview moves on to Profile when an import started from the selection screen succeeds after the user went back to it. The overview moves on only after a successful import, never because the pending import emptied, and never once the user tapped Back on it
- Leaving the import screens, by Back on the overview or through the drawer, calls `discardPendingImport()`. It drops the pending import only when no import runs, so a running import still clears it once it succeeds, and a failed one leaves the follows it could not save pending
- The import screens open while Paykit payments are off, as in 3.2.0: a Pubky Ring identity's contacts live in Bitkit's own store until its wallet enrolls. The other contacts screens show Coming soon then
- `ContactsScreen` shows its full-screen spinner only until the saved records first load for the current identity
- Contact keys from the FFI may lack the `pubky` prefix; `ensurePubkyPrefix()` normalizes them before profile resolution
- A contact without a resolved profile still appears in the list under its label, or its truncated public key when it has none
- `resolvePendingContactProfile()` looks up a saved contact on the interactive read lane while its row still shows only its label because the background refresh has not finished looking it up. That lookup takes the contact over from the refresh: the refresh cancels its own lookup of the contact, so one still queued behind the bulk read lane never runs, and never applies a result for it. A second caller waits for the same lookup, which a later refresh replacing the first leaves running; only a sign-out or an identity change stops it. When the lookup fails or finds no profile, the row keeps its label and the call returns at once rather than waiting for the refresh. When the refresh has already found the contact's profile but is holding it for its next batch, that batch is applied at once instead of a new lookup. The contact screen calls it when it opens and a tag change waits for it before saving; Edit Contact keeps its form loading until it returns. An edit therefore keeps the contact's avatar, which the edit form cannot set, and starts from its bio and links whenever the lookup finds them; when the lookup fails, the edit saves the row as it shows. Once the user changes a field, Edit Contact stops applying later updates of the contact to the form
- `updateContact()` belongs to a `PubkySignIn`, which the contact screen takes when a tag change is made and Edit Contact when Save is tapped. Clearing the signed-in state, as sign-out and a wipe do, ends it, and so does every sign-in, even one of the same identity. Adopting a Ring identity ends it before the adopted session is installed, so an adoption that fails at sign-in ends it too; restoring or refreshing the session of the identity already signed in keeps it. A tag change checks it before and after its lookup; `updateContact()` checks it before the save, has the SDK check its identity and that it has not ended under the save's lock, and checks it again as the override and the contact row are written. A change whose sign-in ended before the SDK ran its save writes nothing and shows no toast: the lookup it waited for can finish after a sign-out, and the next identity may have saved a contact with the same key. When the sign-in ends after the SDK save, the label stays saved for that identity, but no override or row is written and no toast shows
- `fetchContactProfile()` fetches a single contact's profile on demand (used by the detail screen)

## Contacts Flow

```
ContactsIntroScreen → (if authenticated) ContactsScreen → ContactDetailScreen
                     → (if not authenticated) PubkyChoiceScreen → ContactsScreen
```

1. **ContactsIntroScreen** — presents the contacts feature with a "Continue" button; marks `hasSeenContactsIntro` in settings
2. **ContactsScreen** — displays a searchable, alphabetically grouped list of followed Pubky users
3. **ContactDetailScreen** — shows a contact's profile details (name, bio, links) with copy and share actions

## Paying Contacts

`PaykitRouteRepo` asks bitkit-core's Paykit router how to pay a contact, from the source the user selected
(`AppViewModel.routePaykitPayment`). From Savings, the router sees only the contact's on-chain endpoints and the
on-chain balance, and pays directly or not at all. From Spending, it sees every endpoint (less an LNURL whose limits
refuse the amount) and the Lightning balance only, so it pays a Lightning endpoint directly, BOLT 11 before LNURL, and
no on-chain endpoint directly. Spark's balance counts as Lightning balance, so a Lightning endpoint is paid from Spark or
channels by the usual rule ([spark.md](spark.md#paying)). When Spending pays nothing directly and the contact published
an on-chain endpoint, the app quotes a Spark withdrawal route (the amount plus Spark's fee plus the on-chain broadcast
fee) and routes again, even when Savings could have paid that endpoint directly; paying it withdraws from Spark to the contact's address. Only one contact withdrawal can be pending at a time. Swap routes
through Pubky Swaps are limited to regtest debug builds with `PUBKY_SWAPS_ROUTES=true`
(`Env.isPubkySwapsRouteEnabled`).

## PubkyImage Component

Composable for loading and displaying images from `pubky://` URIs, backed by Coil 3.

### Architecture

- `PubkyImage` is a stateless composable wrapping Coil's `AsyncImage`
- `PubkyImageFetcher` is a Coil `Fetcher` that handles `pubky://` URIs via Paykit's bounded file fetch
- `ContactPhotoFetcher` is a Coil `Fetcher` that handles the `contact-photo:` references of `ContactPhotos`; see [Contact photos](#contact-photos)
- `ImageModule` provides a singleton `ImageLoader` with both fetchers' factories, memory cache, and disk cache

### Caching Strategy (Coil)

Avatars use a two-tier cache:

1. **Memory** — Coil's `MemoryCache` (15% of app memory), managed by Coil
2. **Disk** — Coil's `DiskCache` in `cacheDir/pubky-images/`, read and written by `PubkyImageFetcher`. Coil only fills the disk cache from its own network fetcher, so the Pubky fetcher manages this directory itself

Disk cache rules:

- Entries are keyed by the request's disk cache key, or by the original `pubky://` URI when none is set. For a file descriptor this is the descriptor URI, not the blob `src`
- Reads and writes follow the request's disk cache policy
- Only a fully successful fetch is written: a raw image, or a descriptor whose blob was fetched. A descriptor whose blob fetch failed, and JSON without a Pubky `src`, are never written
- A failed write discards the entry, and the fetched image is still displayed
- Sign-out and a switch to another identity clear the whole directory, because only this fetcher uses it. Sign-out also removes `pubky://` entries from the memory cache
- Each clear first advances `PubkyImageCacheEpoch`. The fetcher reads it before going to the network and commits its write only while it is unchanged, so a fetch in flight across a clear does not re-populate the cleared directory
- Avatars are public data, and the directory is app-private

Failed fetches are remembered by URI in `PubkyImageFailureCache`, owned by the fetcher factory, so an avatar that cannot load is not fetched again each time a row recomposes or reappears:

- A missing file or blob (`PubkyFileNotFoundError`, `PaykitException.NotFound`) and an invalid response, such as a file over the 5 MiB limit (`PaykitException.Protocol`), are remembered until the image cache is next cleared
- Any other failure, such as a transport error, is remembered for 60 seconds (`PUBKY_IMAGE_TRANSIENT_FAILURE_TTL`). The SDK reports a key it cannot resolve the same way as a network failure, so such a key is retried every minute
- A descriptor whose blob fetch failed counts as a failure of the descriptor URI, with the blob's failure deciding how long it is kept
- While a failure is remembered, the fetcher fails at once with `PubkyImageRecentlyFailedError` and the image shows its error state. A disk cache hit still wins
- Advancing `PubkyImageCacheEpoch`, as sign-out and a switch to another identity do, forgets every failure, and a failure of a fetch that a clear overtook or that was cancelled is not remembered

### Loading Flow

1. Coil checks memory cache → return if hit
2. `PubkyImageFetcher.fetch()` checks the disk cache → return if hit, without waiting for Paykit setup or using the network
3. A URI whose fetch failed recently fails at once, without using the network
4. Otherwise the fetcher limits the successful response body to 5 MiB, Pubky App's image upload limit
5. If the response is a JSON file descriptor with a Pubky `src`, follow the indirection with the same limit
6. The fetcher writes a fully successful result to the disk cache unless the directory was cleared during the fetch, then Coil decodes it and caches it in memory

The bound is enforced while successful response bodies are read, before the bytes cross the FFI boundary. HTTP error
bodies can still be buffered by the Pubky client before Paykit regains control.

### Contact Photos

A photo the user picks for a contact is private, unlike an avatar. Only the iPhone app offers to pick one so far; this app shows, keeps and backs up those of a shared wallet.

- `ContactPhotos` keeps each photo as a file in `filesDir/contact-photos` and as an encrypted entry of its own in the wallet backup, never on a homeserver
- The contact's edit holds only the reference `contact-photo:<SHA-256 of the JPEG>`, which names both the file and the entry, so photos don't make the metadata backup bigger
- Each metadata backup, once stored, uploads the photos the backup lacks and deletes the files no edit uses. The backup keeps every photo, as a later edit from another phone may still use it. After a restored or merged copy it looks at the stored photos again, as an older Bitkit on another phone deletes those it no longer uses. Each app start also uploads the used photos the backup lacks, without a metadata backup. It deletes none, as the stored copies may not have been merged. A failure leaves the metadata backup required, so its retry brings the photos too
- After a restore, a photo is loaded from its entry when it is first shown. One that is missing, over 256 KiB or doesn't match its hash shows the error state and is asked for again after 60 seconds
- `PubkyImageFetcher`'s disk cache gets no copy. Sign-out removes the photos from the memory cache, and the wallet wipe deletes the files

### Display States

- **Loading** — `CircularProgressIndicator`
- **Loaded** — circular-clipped image (handled by Coil's success state)
- **Error** — fallback user icon on gray background

## Domain Model (`PubkyProfile`)

- `publicKey`, `name`, `bio`, `imageUrl`, `links`, `status`
- `truncatedPublicKey` — uses `String.ellipsisMiddle()` extension
- `PubkyProfileLink` — `label` + `url` pair
- `fromPubkyProfile()` and `fromPaykitProfile()` — map Paykit SDK profile types
- `placeholder()` — creates a stub profile with the truncated public key as the name

## Home Screen Integration

- `HomeViewModel` observes `PubkyRepo.displayName` and `PubkyRepo.displayImageUri`
- The home screen header shows the profile name and avatar when authenticated
- The `PROFILE` suggestion card is auto-dismissed when the user is authenticated

## Key Files

| File | Purpose |
|---|---|
| `services/PubkyService.kt` | FFI wrapper |
| `repositories/PubkyRepo.kt` | Session management and identity adoption |
| `repositories/RingSignInRepo.kt` | Signs in with a pubky from Pubky Ring, with Ring's approval when Ring manages it |
| `services/paykit/PaykitRingShopApproval.kt` | Keeps a shop's request while Ring approves it |
| `data/sharedpubky/SharedPubkyClient.kt` | Reads Pubky Ring's shared pubky provider and opens Ring |
| `data/PubkyImageFetcher.kt` | Coil fetcher for pubky:// URIs, with its cache of failed fetches |
| `data/PubkyImageCacheEpoch.kt` | Clear counter that keeps in-flight fetches out of a cleared disk cache and resets the failed fetches |
| `di/ImageModule.kt` | Hilt module providing ImageLoader |
| `data/PubkyStore.kt` | DataStore for cached profile metadata |
| `models/PubkyProfile.kt` | Domain model |
| `ui/components/PubkyImage.kt` | Image composable |
| `ui/screens/profile/ProfileIntroScreen.kt` | Intro screen |
| `ui/screens/profile/PubkyChoiceScreen.kt` | Identity choice screen |
| `ui/screens/profile/PubkyChoiceViewModel.kt` | Identity choice ViewModel |
| `ui/screens/profile/ProfileScreen.kt` | Profile display |
| `ui/screens/profile/ProfileViewModel.kt` | Profile ViewModel |
| `ui/screens/contacts/ContactsIntroScreen.kt` | Contacts intro screen |
| `ui/screens/contacts/ContactsScreen.kt` | Contacts list |
| `ui/screens/contacts/ContactsViewModel.kt` | Contacts list ViewModel |
| `ui/screens/contacts/ContactDetailScreen.kt` | Contact detail display |
| `ui/screens/contacts/ContactDetailViewModel.kt` | Contact detail ViewModel |
