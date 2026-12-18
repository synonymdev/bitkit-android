# Bitkit on Wear OS

> Publish the watch app to Play's Wear OS testing track only, to testers who know about #2152: two live Spark
> instances on one seed are unsafe until it is resolved. In development, the phone and the watch are opened on one
> seed together only for the journeys `journeys/wear/README.md` › Two apps on one wallet allows: the pairing
> journeys on a throwaway wallet with no funds, and the shared-guard journeys on the local `./spark` stack only.

The `:wear` module is a standalone Wear OS app (issue #2105, epic #2077). It runs its own Spark wallet through the
Breez SDK, with no LDK node, no Room database and no Firebase. It needs no phone nearby: it adopts the phone's
settings by reading the phone's backup (see Settings sync). A watch that is paired with the phone also gets them
pushed live, and can be set up, unpaired and erased from the phone (see Pairing).

## Module overview

- **Ids and signing.** The watch app uses the phone app's application id per flavor (`to.bitkit.dev`, `to.bitkit.tnet`,
  `to.bitkit`) and the same signing configs, which Play (WO-G7) and the Wear Data Layer require. Never install a dev
  watch build on a phone: it replaces the phone app.
- **Flavors.** `dev` runs on regtest. `tnet` builds, but Spark has no testnet, so it shows the Not supported screen
  ("No Spark on this network").
- **Mainnet is off by default.** The `mainnet` flavor builds, but shows the Not supported screen with the line
  "Not on mainnet yet" and opens no wallet, because two live Spark instances on one seed are not cleared for
  everyone until #2152 is resolved. `Env.IS_MAINNET_ENABLED` is the switch, set from the `WEAR_MAINNET` environment
  variable or Gradle property (off unless `true`): while it is off, `WatchSparkService.sparkNetwork` offers no network
  on mainnet, so the app can neither restore nor connect a wallet there, and the build leaves the Breez API key out
  of the watch app. With it on, the `mainnet` build puts the key in, and mainnet needs it; `dev`
  and `tnet` builds ignore the switch. Only `release-wear.yml` turns it on, for Play's Wear OS testing track, whose
  testers know about #2152.
- **No leaf optimization on the watch.** The phone stops Spark's automatic leaf swaps during an emergency exit, since a
  swap takes a leaf out of the exit. The watch cannot see that exit, so it never optimizes on its own
  (`WatchSparkService.configure`), on any network; the phone optimizes after its own payments and
  deposits. The watch still sends and receives during an exit (#2412): a payment without exact leaves swaps whole ones
  first, so a small one can take a large leaf out of the exit, and what the watch receives stays on Spark.
- **Version.** The watch app shares the phone app's application id, so Play would reject a watch build whose
  version code the phone has used or will use, and takes each version code once. The watch's version code is
  1 000 000 000 plus the phone's code times 100 plus `wearVersionPatch` (phone 201 gives watch 1 000 020 100), and
  its version name is the phone's, with `-wear.<patch>` once the patch is above 0. `wear/build.gradle.kts` reads the
  phone's code and name from `app/build.gradle.kts`, so a release bump there moves the watch too. For a watch release
  that keeps the phone's version code, raise `wearVersionPatch` (0 to 99); set it back to 0 when the phone's code
  moves. The phone and watch codes can never collide while the phone's code stays below 1 000 000 000, and the watch's
  code stays under Play's largest, 2 100 000 000, while the phone's stays below 11 000 000, which the build checks.
- **Release.** `release-wear.yml` builds the signed `mainnet` AAB and APKs with mainnet on, from a `v*` tag (a
  watch-only release takes its own, such as `v3.2.0-wear.1`), in the `release` environment with the phone's release
  key. The `-wear.N` of the tag must match `wearVersionPatch` (0 without it), or the workflow stops. Upload the AAB
  to the Wear OS testing track in the Play Console by hand.
- **NFC required.** The manifest requires `android.hardware.nfc` (`android:required="true"`), so Play offers the
  app only to watches with NFC. It is a store filter only: `pm install` ignores it, so `just wear-install` still
  installs on the NFC-less emulators. Host card emulation (`android.hardware.nfc.hce`) is declared but not required
  (`android:required="false"`), as on the phone: see NFC › Manifest.
- **SDK levels.** `minSdk` 34 (Wear OS 5), `targetSdk` 36, `compileSdk` 37. Wear OS 6+ keeps apps targeting 36
  always-on, so the home screen hides the balance and stops its animations in ambient mode.
- **ABIs.** Debug builds split `arm64-v8a`, `armeabi-v7a` and `x86_64` (emulator); release builds ship the two ARM
  ABIs. AGP 9.3 strips the native libraries with its default NDK, 28.2.13676358, or with the NDK that `NDK_VERSION`
  names (CI). Without an installed NDK the Breez library alone ships about 35 MB larger per ABI.
- **R8.** The release build is minified and resource-shrunk. bitkit-core ships its own consumer rules for JNA and
  uniffi; the Breez AAR ships none, so `wear/proguard-rules.pro` applies the same rules to `breez_sdk_spark`. CI
  runs R8 on the dev release code (`:wear:minifyDevReleaseWithR8`), a task that stops before packaging and so
  needs no release signing.
- **Build settings.** `gradle/bitkit-env.gradle.kts` holds the BuildConfig fields `:app` and `:wear` share
  (`BREEZ_API_KEY` with its length check, `NETWORK`, `E2E`, `E2E_BACKEND`, `E2E_LOCAL_HOST`,
  `SPARK_LOCAL_CONFIG_B64`, `SPARK_LOCAL_CHAIN_URL`), read from the same sources as the phone build.
  The watch app's `BREEZ_API_KEY` is empty except in a `mainnet` build with `WEAR_MAINNET` on: regtest needs no key,
  so the key stays out of every other watch APK (see Mainnet is off by default).
- **Locales.** The watch app ships the phone app's locales (`localeFilters`) and generates its locale config from
  them, with English as the default (`res/resources.properties`).
- **Play services components.** The Breez SDK's dependencies bring Play services' sign-in and credential
  components into the manifest: three activities and two services, one of them exported
  (`RevocationBoundService`). The watch app uses none of them, so its manifest removes them
  (`tools:node="remove"`), and the merged manifest lists only `MainActivity`, the balance tile's service, the NFC
  tag service, the phone link's listener service and the androidx startup and profile components. The libraries themselves stay on the classpath, since Breez's classes load them.
- **Main thread.** Nothing reads the disk, the network or a system service on the main thread at launch or while
  a screen composes. `NetworkMonitor`, `DeviceLock` and `NfcMonitor` are created empty and register with the system
  on the IO dispatcher; the HTTP client, the settings file and the seed directory are opened on first use there.
  Debug builds turn on `StrictMode` (disk reads, disk writes and network on the main thread, logged to logcat under
  `StrictMode`), so a regression shows while the journeys run. The receive tag's route (`CardEmulationTagRoute`:
  registering the application id and the preferred service) does run on the main thread, each time the receive QR
  resumes or its invoice changes: these are short calls to the NFC service that need the resumed activity, as on
  the phone, and no disk or network read.
- **Backups.** `allowBackup` is off and both backup rule files exclude every domain, so neither the seed nor the Spark
  state leaves the watch.
- **Copied code.** The currency formatting, the colour tokens and text styles, the balance swap animations and
  `clickableAlpha` are copies of the phone's, each naming its source file. So is the NFC code in the `nfc` package
  (see NFC). Keep them in sync until a shared module replaces them.

### Packages

- `security`: `SeedStore` with its Keystore-backed implementation, `SeedKey` (the AndroidKeyStore seam), `DeviceLock`
  (screen lock state) and `Bip39`, the one interface every BIP39 call goes through. `CoreBip39` backs it with
  bitkit-core, as on the phone.
- `services`: `WatchSparkService` (connect, disconnect, sync, info, storage wipe, invoices, sends and the payment
  list, with the phone's SDK settings but no leaf optimization, and the local regtest fixture),
  `SparkSendKey` (the idempotency keys of sends, a copy of the phone's), `InputDecoder` (bitkit-core's reader of payment inputs), `SelfSendGuard` and
  `PhoneBackupReader`, the read-only way to the phone's backups on VSS.
- `repositories`: `WalletRepo` (wallet state and balance, restore, start, lock, background and network handling,
  wipe and its recovery at launch), `PaymentsRepo` (receive, read an input, price, send, recent payments; see
  Payments), `CurrencyRepo` (Blocktank rates and the unit shown first), `SettingsSyncRepo` (the import of the
  phone's settings), `QuickPayRepo` (whether a send may skip the hold to pay) and `SendOutcomeRepo` (how a
  payment reported as pending or unknown ended; see Pending payments).
- `data`: `SettingsStore` (display settings, what was imported from the phone and the wipe's notes, with
  `WipeMarker` for the note itself), `OwnInvoiceStore` (the invoices this wallet created, in the settings file),
  `QuickPaySpendStore` (the day's QuickPay spend, in the settings file), the rates
  client, `NetworkMonitor` (`ConnectivityManager`'s default network, online once the system validated it),
  `NfcMonitor` (the NFC adapter's state and whether the watch has host card emulation), `ForegroundMonitor` (the process lifecycle: whether the app is on
  screen), `SendMonitor` (whether a send is under way anywhere in the process), `AmbientMonitor` (whether the activity is in ambient mode) and `ElapsedClock` (the time since boot,
  sleep included, for ages).
- `nfc`: the NDEF codec, the Type 4 tag emulator with its service (`NdefTagService`), `NfcTagOffer` (the tag's
  offer, from start to stop), the rewrite of a request read from a tag, `NfcTapFilter` and `NfcRepeatGuard` (one
  tap, one request; `ui/LaunchGate` asks the filter and `SendMonitor` for the whole process). See NFC below.
- `tile`: `BalanceTileService` (the balance tile), `TileState` (what it shows) and `TileUpdates` (asks the system
  to draw it again). See Tile below.
- `link`: the watch's adapters for the phone link, whose protocol is the shared `:wearlink` module:
  `DataLayerTransport` and `LinkListenerService` (the Wear Data Layer), `KeystoreAgreementKey` and `KeystoreLinkKeys`
  (AndroidKeyStore) and `WatchLinkStore` (the pairing's record, in the settings file). `PhoneLinkRepo` in
  `repositories` runs the pairing and takes what the paired phone sends; `PhoneStateSink` in `data` is where the
  phone's state lands, whichever way it travelled. See Pairing below.
- `models`: among others `PhoneSettingsParser`, the reader of the phone's settings backup.
- `ui`: one `MainActivity` with `testTagsAsResourceId`, a `SwipeDismissableNavHost` with the routes Onboarding,
  the Restore graph, Pair, Wallet removed, Home, About, Receive QR, Send, Activity detail and Not supported, and the M3
  Expressive theme (black background, Brand orange, Inter Tight). `LaunchRequest` reads what an intent asks for
  beyond opening the app: a payment link, a tapped NFC tag, the tile's Receive or the phone's pair link. The splash screen stays while the first screen is picked, for at most about a second;
  after that the loading ring shows until it is. When the wallet storage cannot be recovered at launch, the start
  error (`WatchStartError` with `WatchStartRetry`) shows instead of a first screen.

Test tags are PascalCase. Tags of screens the phone also has start with `Watch`, so they never clash with the
phone's; the restore screens use `Restore…` tags.

On-screen copy stays short: a title or one line of at most about six words per screen. Explanations live here.

## Screens and visual system

- **Home pager.** Home is a horizontal pager (`HorizontalPagerScaffold` with a page indicator) that opens on the
  Balance page; Receive, Activity and Settings follow, in that order. `HOME_PAGES` in `HomePage.kt` lists the pages in swipe order, so a page
  is added in one line. The pager leaves the left edge of the first page to swipe-to-dismiss, which leaves the app.
  There is no Send page or button: a send starts from outside the app (a tapped NFC tag or a payment link).
  The pager composes only the page on screen, so Home itself, above the pager, leaves for onboarding or the Wallet
  removed notice when the wallet's state says the wallet is gone. A removal therefore reaches the wearer on any
  page, also when the Settings page that asked for it was swiped away meanwhile.
- **Balance.** The phone's balance header: the other unit in a small row above, the amount large below, both
  left-aligned within a block that is centered on the screen,
  each with its currency symbol drawn apart in the phone's styles (`AppTextStyles.Display` and `CaptionM`, copied).
  The large row scales down only as far as a small round screen needs. The rows are about 4dp apart on a 227dp
  screen and 3dp on a 192dp one, tighter than the phone's 12dp to match the smaller type. A tap anywhere on it swaps
  the units (`WatchHomeBalanceToggle`) with the phone's spring swap animation and press fade (`BalanceAnimations` and
  `clickableAlpha`, copied). The large row scales from its top start as on the phone; the small row scales from its
  bottom start, so at the tight gap it grows upwards mid-swap instead of over the large row. Before the
  first balance a small dimmed Bitkit mark stands in for it (`WatchHomeBalancePending`); a reconnect keeps the last
  balance of the session on screen. A failed start shows a short error and a retry icon. See Offline below. In ambient mode the
  balance is replaced by the dimmed mark (`WatchHomeBalanceHidden`) and nothing animates. The last balance is kept
  in memory only, never written to disk.
- **NFC hint.** Shown at the bottom of the Balance page, above the page indicator, only while the wallet is ready
  to pay: connected and synced (`WalletStatus.Ready`) with its balance showing, so never under the loading ring,
  with the error or the offline icon, or while the watch is locked, and never in ambient mode. Its state follows
  NFC live: `NfcMonitor`, a singleton, reads the adapter on the IO dispatcher at start and on every
  `NfcAdapter.ACTION_ADAPTER_STATE_CHANGED` broadcast, through one receiver registered for the life of the process,
  and the page only collects its state. Until the first read the hint is hidden.
  - NFC on: the phone's broadcast icon (`ic_broadcast`, tinted white-64 as in the Send sheet's nearby pill) as
    `NfcHint`. Its dot stays on while the inner and then the outer arc pair brighten in a slow loop, to say that a
    tap pays. It is the still icon when animations are off; that setting is read on the IO dispatcher each time
    the hint appears, and the icon is still until then.
  - NFC off: the same icon, still, dimmed to white-32 and slashed like the phone's `ic_eye_slash`
    (`ic_broadcast_off`), as `NfcHintDisabled` ("NFC off"). A tap opens the NFC settings, or the settings home on
    a watch without an NFC settings screen; a screen reader names that action "Open NFC settings".
  - No NFC adapter: hidden. Only the emulators get here; a store install always has NFC (see NFC required).

  The emulators have no NFC, so the two visible states are checked on a physical watch, or in the `NfcHint` and
  `BalancePage` previews (`PreviewNfcOff`).
- **Offline.** `WalletRepo` counts a sync only when it reached Spark: offline, the SDK's `syncWallet` still returns
  at once, with a `Network` error as `lastSyncError` and no `lastSyncedAt`. Until a sync of this session reaches
  Spark, no balance shows, so an unsynced 0 (a wallet restored offline) never looks real: without a network the
  start ends in the error with its retry (`WatchHomeError`, `WatchHomeRetry`). Once a sync of this session has
  reached Spark, losing the network, or a later sync that does not reach Spark, keeps the last balance with a small
  no-network icon (`WatchHomeOffline`, no text). `NetworkMonitor` counts a network as online only once the system
  validated that it reaches the internet. A sync that reaches Spark while `NetworkMonitor` reports no network, as
  over the local stack's `adb reverse` ports, which airplane mode leaves up, ends offline too, with its balance:
  the wallet is ready only with a network, whatever it was when the network went (ready, paused, locked or
  starting). When it reports the network back and the app is on screen, the wallet
  syncs again under the loading ring. A wallet that stays offline although the watch has a network tries again by
  itself while the app is on screen: after 5 s, then 15 s, then every 60 s, starting over once a sync succeeds. A
  tap on the offline icon tries at once. The error does not retry by itself; the wearer taps retry.
  One exception keeps a start from ending on a stale result: when the network, an unlock or the app came back while
  a start was still running and that start then failed, it runs once more.
- **Exchange rates.** While Home is open, the Blocktank rates are fetched when the app comes on screen and every
  5 minutes from then, each time the wallet becomes ready, and when the network returns while there are no rates
  yet. Until rates arrive the balance shows in bitcoin only.
- **Background.** The wallet is connected only while the app is on screen. `ForegroundMonitor` follows the process
  lifecycle (`ProcessLifecycleOwner`), which counts the app as off screen about 0.7 s after its last activity
  stopped. From then, `WalletRepo` waits 10 s and disconnects Spark (`WalletStatus.Paused`), so a glance at another
  app keeps the connection and closing the watch app stops its Spark instance. Nothing starts the wallet in the
  background: not the network coming back, not an unlock, not a retry. A start asked for there is put off, and a
  start that the app left while it ran is disconnected and put off too. Returning to the app connects and syncs
  again under the loading ring, over the last balance. Returning within the 10 s only cancels the wait; a
  disconnect that already began always finishes, and the wallet then connects again. The wallet stops being ready
  before that disconnect starts (it reads as connecting until it is paused), so an app that returns while Spark is
  still disconnecting, as for a tapped tag, prices and sends nothing on it and shows the loading ring. When Spark cannot be
  disconnected, the app keeps hold of it so the next lock, pause or wipe tries again: each of them disconnects
  whatever the wallet's status says, as does a start that finds the watch locked. One thing puts the pause off: a
  payment sent from this watch that is still settling keeps Spark connected for up to 3 minutes after the send, and
  the 10 s count from when it settled or that time ran out (see Pending payments). A send still running
  when that count ends is waited for to its end, which its own time limits bound, since it can come back pending and
  start to settle; the count then runs again. The disconnect checks once more, after its own wait for a send: a send
  that is running or settling by then, as one a tag began meanwhile, keeps Spark connected and the count starts
  over. A lock never waits for it.
  Ambient mode is not the
  background: the app stays on screen and connected. `AmbientMonitor` carries it from the activity to what runs
  outside the screens: in ambient mode the phone's settings are not imported and no send goes out under QuickPay.
- **Receive.** The Receive page is one large round QR button (`WatchReceiveOpen`); it has no amount entry. It opens
  the receive QR (`WatchReceiveQr`): an amountless invoice, uppercased so the code uses QR's alphanumeric mode, black
  on white with the standard four-module quiet zone, error correction L, filling the largest square inside the round
  screen (1/√2 of its width). Each module is one bitmap pixel scaled up without smoothing (zxing, as on the phone).
  While the QR shows, the screen stays on at full brightness; both end when it leaves. After 2 min without a touch
  the QR rests: it hides behind the dimmed QR icon (`WatchReceiveHidden`, "Show QR") and the screen may turn off
  again, so a forgotten QR does not hold the screen at full brightness; a tap anywhere on that screen, or waking the watch from
  ambient mode, shows it for another 2 min. The invoice is made once the
  wallet is ready, under the loading ring with the purple Lightning logo the phone puts on its spending QR
  (`WatchReceiveLoading`); a failure shows one line and a retry (`WatchReceiveError`, `WatchReceiveRetry`). A wallet
  that could not start (`WalletStatus.Error`) shows that error at once, and its retry starts the wallet again before
  it makes the invoice. An invoice is replaced by a new one a minute before it expires, and it stays on screen until
  the new one exists; a replacement that fails is tried again every 5 s meanwhile, and when none exists by then, the
  loading ring, or the error, takes its place as it expires. A replaced invoice is still watched until it expires, so
  a payer who scanned the earlier QR gets the check too. An
  invoice shows for at least 30 s, also when the watch's clock runs ahead. Paid, the QR turns into a
  check with the amount (`WatchReceivePaid`, `WatchReceivePaidAmount`) and a firm click (the `LongPress` haptic), unlike
  the confirm pattern that ends a send. The check is a status and takes no tap: the `EdgeButton` below it, "New
  invoice" (`WatchReceiveNew`), shows a new invoice. In ambient mode the QR is replaced by
  a dimmed QR icon (`WatchReceiveHidden`), and an invoice paid meanwhile shows the check dimmed, without the
  amount and without the button, with the same haptic, so the always-on screen shows no amount; the amount shows once the watch wakes. Debug builds log each invoice shown (`Showing invoice`), which is how the
  journeys read it. While the QR shows, the watch also offers the invoice as an NFC tag, with the NFC hint below the
  QR (`WatchReceiveNfc`, or `WatchReceiveNfcOff` with NFC off): see NFC › Receive by tap.
- **Celebration.** A success shows the way the phone's new-payment sheet does, with no new library: the check of
  a sent result, of a paid receive and of a sent outcome pops in from small with a spring bounce (`PopIn`), and
  `Confetti` falls over the screen once, a native Compose canvas copy of the phone's Lottie `confetti_purple`
  (squares in the spending purple, swaying, turning and flipping as they fall), over 2 s, then draws nothing more.
  Both start on the frame the screen plays its success haptic (the confirm haptic of a send, the firm click of a
  receive), so the three come together. In ambient mode there is neither: the always-on screen stays still, and the
  haptic plays alone. Whether a success is celebrated is decided once, keyed on it (the payment's id, the outcome's
  id, a flow's one send), as it is first shown (`rememberCelebration`): only one first shown awake is, and only
  while it stays shown awake, so neither waking the watch on a Paid or Sent screen nor an outcome cut short and shown
  again plays it again. Its haptic plays once too, on the frame it is first shown, in ambient mode as well. Both
  decisions survive the screen being made again, so neither plays again then. With animations turned off both end
  at once. A celebration logs one debug line as it starts (`Showed the success celebration for '<key>'`), which the
  journeys read, since a screen dump waits for the confetti to end. `CelebrationTest` checks the decision; `SendResultTest`, `ReceiveQrContentTest` and
  `SendOutcomeOverlayTest` check where the confetti falls, that it is gone within 2 s, and that neither a wake, a
  new screen nor (for the overlay) an outcome cut short plays the confetti or the haptic again; how it looks on a
  device is not checked.
- **Tile.** The Bitkit tile (`BalanceTileService`) uses the tiles and ProtoLayout Material 3 libraries: a primary
  layout with the balance in the main slot and an edge button below. With a wallet it shows the balance in bitcoin, in
  the unit (Modern or Classic) imported from the phone, white, as on the Balance page, and a round edge button in the
  spending purple, as the receive screens, with the QR icon ("Receive" to accessibility services), which opens the app
  on the receive QR: the launch intent carries the extra `to.bitkit.wear.OPEN` with `receive`, which `LaunchRequest`
  reads as `Receive`, and the receive QR opens above Home, as a payment link's send does. Without a wallet it shows
  the Bitkit mark and a "Restore" edge button in Brand orange that opens the app. Tiles cannot use the app's fonts, so
  the balance is in the system font.
  - The tile only reads `WalletRepo`'s state in memory and never starts the wallet, so the balance shows only once
    the app loaded it in this process and a sync confirmed it, as on the Balance page; until then, and while the
    watch is locked, the dimmed mark stands in for it. A removed wallet shows the signed-out tile at once.
  - `TileUpdates`, started by `WearApp`, asks the system to draw the tile again whenever the balance shown, its
    unit or the wallet's status changes, and once when the process starts, so a tile drawn by an earlier process drops
    a balance the new one has not loaded. Each tile is fresh for 15 min, after which the system asks again; a tile
    drawn just before the process died can show the last balance until then.
  - Privacy: the tile shows the balance on the tile carousel, so it hides it while the wallet is disconnected
    because the watch locked (`WalletStatus.Locked`). Tiles have no ambient mode: in ambient the system shows the watch face, so the app's rule that the always-on screen
    shows no amount holds without code in the tile. The tile carries no secret: the receive invoice is made by the
    app after the tap, never by the tile.
  - The tile picker shows `tile_preview` (a drawing of the balance and the purple Receive button, no real amount).
    `tile_logo` and `tile_logo_dim` are the mark's letters and dot without its black outline, the dim one at 40%
    opacity baked into its colours, since a tile image cannot be drawn half transparent or tinted per path.
- **Send.** There is no Send page or button. A tapped NFC tag with a payment link opens the same flow as the link
  itself (see NFC › Pay by tap). A `bitcoin:`, `BITCOIN:`, `lightning:`, `LIGHTNING:`, `lnurl:`,
  `lnurlp:` or `spark:` link opens the app, as on the phone (Android matches schemes case-sensitively, and QR codes
  often use the uppercase ones). `lnurlw:` and `lnurlc:` (LNURL withdraw and channel) are not taken: the watch only
  pays. `PaymentsRepo.parse` drops `lightning:`, `lnurl:` and `lnurlp:` before decoding, as the phone's scanner
  does, reads a LUD-17 `lnurlp://host/path` as `https://host/path` (`http` for an onion host) and lowercases an
  all-uppercase payload. A link opens the send flow above Home (`MainActivity` is `singleTask`, as on the phone, so a
  link reaches the one running activity in Bitkit's own task through `onNewIntent`, also when its sender starts it
  without `FLAG_ACTIVITY_NEW_TASK`); without a wallet, during the restore, or while a send is under way anywhere in
  the process (`LaunchGate`, `SendMonitor`), the link is dropped. The flow waits
  for the wallet to be ready (the loading ring), reads the input and prices the send (see Payments), all before the
  hold. An input
  without an amount, an amountless invoice, a Spark address or an LNURL with a range, gets a minimal amount entry
  (the number keyboard, the LNURL range below it); Receive never has one.
  - Review: the amount in the balance's large style, fiat below in the small style, the fee only when it is at
    least 1 % of the amount, and one line naming the payee when the input names one. The fee line
    (`WatchSendFee`) may wrap to 2 lines and is never cut: under Classic a long translation, as the Italian
    "Commissione ₿ 0.00001234", does not fit one. The pay button is the edge
    button, "Hold to pay" (`WatchSendHold`).
  - Hold to pay: holding the button fills a ring around the bezel (`HoldToPayRing`, the geometry of `BezelLoading`)
    over 1.2 s, with a light tick (`SegmentTick`) at each quarter and the confirm haptic at the end, and only then
    the payment goes out. Releasing early empties the ring; a tap never pays. The 1.2 s is
    timed apart from the ring, so turning animations off on the watch does not shorten the hold. While the wallet connects, locks or
    pauses, the button is disabled under the loading ring.
  - Offline: the app pays only online. A wallet that is offline (`WalletStatus.Offline`) while a request is open and
    its send has not started (on arrival, while it is read or priced, on the amount entry or on review before the
    hold completes) ends the flow on its own refusal, `SendStep.Offline`: the crossed-out cloud, "Can't pay
    offline" (`WatchSendOfflineError`), the reject haptic and OK (`WatchSendClose`), which closes the flow. The
    request is dropped, never kept to pay when the network returns, so nothing (QuickPay included) pays it later.
    Once the hold completed and the send started, going offline changes nothing: the send keeps its pending or
    unknown outcome. A wallet that could not start (`WalletStatus.Error`) ends the flow the same way, since nothing
    retries a failed start by itself and the flow would otherwise wait for Ready forever.
    `PaymentsRepo.skipConfirmation` is asked once the send is priced, for a send the wearer is there for: under
    the phone's QuickPay the review and the hold are skipped and the send goes out at once (see QuickPay).
  - Screen readers: a screen reader's wearer cannot hold, and the button's click pays nothing, so the button
    offers "Pay" as a custom accessibility action, picked from the actions menu, and as its long click (a double
    tap and hold); both only while the hold is enabled. `SendReviewTest` checks the three; the actions menu of
    TalkBack on a watch has not been tried on a device. The Receive button reads "Receive".
  - Ambient: the amount entry, the review and a sent result are replaced by a dimmed bolt (`WatchSendHidden`), so
    the always-on screen shows no amount; the hold starts over when the watch wakes. A pending or unknown result
    stays readable there, its icon and word without the amount (`SendResultTest`).
  - Sending: the loading ring. "Waiting for network" (`WatchSendWaiting`) shows only for a wait that is the
    network's, from 3 s into the send: while the sync that comes before the send is still trying to reach Spark,
    and while the wallet is offline (`WalletStatus.Offline`), as when the network drops after that sync. With the
    wallet online and the payment handed to Spark the ring shows alone, also while a hold invoice settles. The
    screen stays on and the flow cannot be swiped away or left with Back while the send runs.
  - Result: sent shows a check, "Sent" and the amount with the confirm haptic, and closes after 2 s; the check pops in
    and the confetti falls (Receive › Celebration, above). A payment that did not settle within 10 s, as on the phone,
    or one that was already under way, from the watch or the phone, shows a clock, "Pending" and the amount
    (`WatchSendPending`, `WatchSendResultAmount`) with a soft click. One found already under way is watched for its
    outcome from then on (`SendOutcomeRepo.watch`), as nothing may have noted it yet: the phone made it, or the process
    that sent it ended first. An outcome Spark could not report shows "Check activity", never a failure; both stay for
    5 s. An outcome that arrives while they show replaces them at once: the check, "Sent" and the confirm haptic, closing
    2 s later, or the cross, "Payment failed", the reject haptic and OK. Only a result the wearer can read is switched:
    in ambient mode, with the app off screen or its activity paused, with the watch locked or with the flow's screen
    gone, the outcome is left to the outcome overlay, as a later one is (see Pending payments). The result and failure
    line is one element that is a polite live region, and the switch changes its text, so it is designed to be said by a
    screen reader; `SendResultTest` checks that the line stays the same element, and whether TalkBack on a watch says it
    is a manual test, not tried yet. A line that only appears with its screen is not announced by this. The amount is
    the one Spark paid. A request that was not sent because another send still holds the wallet shows "Wallet busy" as a
    failure, never "Pending"; the request whose own stalled call Spark still holds shows "Pending", since that call may
    still pay. A refusal or a failure shows a cross, one line of at most four words and an OK button (`WatchSendError`,
    `WatchSendClose`), with the reject haptic. Insufficient funds, an expired or unreadable invoice and an own invoice
    end there before any hold.
- **Activity.** The Activity page lists the newest 20 payments from Spark's local list: the phone's activity icon of a
  Lightning payment (`ActivityIcon`, copied from the phone's: the up or down arrow of its direction, an hourglass for
  pending, a cross for failed, in the spending purple on its 16 % circle), the amount with its sign and when it was made
  (`WatchActivityItem-0` onwards), as the phone's activity list writes it (`uiDateText` with `uiDateStyleFor`, copied to
  `ext/DateTime.kt`): the time alone for a payment of today ("9:05 AM", or "09:05" in 24 hours, as the watch is set),
  the day and time earlier this year ("March 3, 6:40 PM") and the year too before that. An amount too long for one line,
  as with eight decimals on a small screen, takes a second line. It is read when Spark connects and after every payment
  or sync, and the last list stays while Spark is disconnected; the clock its times are written by is read again every
  minute, so a payment of today reads as a day once midnight passed, and a list just read counts from its own time. The
  list and the detail write times in the watch's time zone and again in the new one when it changes
  (`rememberTimeZone`). A tap opens the detail: the amount, the fee of a send, the day and time as the phone's detail
  writes them ("March 3, 6:40 PM", no year) and the status (`WatchActivityDetailAmount`, `…Fee`, `…Time`, `…Status`),
  and the payment's note in up to two lines (`WatchActivityDetailMessage`) when it has one, in the middle of the screen
  while the lines fit, else in a list that scrolls, also with the rotary input, so the status stays reachable on the
  smallest round screen (`ListScreen`'s `isCentered`); the day and time also take up to two lines, ending in an
  ellipsis. The note is as the phone's detail shows it: an LNURL comment of the payer, or else the invoice's
  description, from Spark's payment details (`PaymentsRepo`, `Payment.message`); a blank one shows nothing, and ambient
  mode hides it. Spark's list carries no payee. With no payments it shows a dimmed icon and "No activity"
  (`WatchActivityEmpty`). A wallet that could not start before the first list was read shows "Couldn't load wallet" and
  a retry that starts it again (`WatchActivityError`, `WatchActivityRetry`). A detail whose payment the list does not
  hold, while it loads or after newer payments pushed it out, shows the dimmed icon (`WatchActivityDetailMissing`).
  Ambient mode hides the amounts.
- **Settings.** A short list of icon rows: About, Phone settings and Remove wallet. The watch has no settings of
  its own to edit: the units, the currency and QuickPay come from the phone (see Settings sync). The Phone settings
  row (`WatchSettingsSync`) shows how long ago they were last imported (`WatchSettingsSyncTime`, absent until a first
  import, or after the phone's backup was found missing or unreadable; it moves on every minute while the page is
  open), and a tap imports them now under the loading ring. An import from the tap that fails shows one line under
  the row (`WatchSettingsSyncFailed`). Tapping the balance still swaps which unit shows first, and the choice is kept across restarts until the
  phone's own setting changes. Remove wallet asks with a one-line title above one `EdgeButton` in the error colours
  that says "Remove" (`WatchSettingsRemoveConfirm`); swiping the dialog away cancels.
- **Loading.** Every wait shows `BezelLoading`: an indeterminate ring around the screen edge (test tag
  `BezelLoading`), with the screen's content readable inside it. It covers connecting and syncing on Balance, saving
  the restored wallet, removing the wallet, importing the phone's settings from the Settings page, making an
  invoice, the first activity list, and a send being read, priced and sent. It is hidden in ambient mode. Accessibility services report only
  content that no node above it covers, so the full-screen ring has no semantics; its one progress node
  (`BezelLoading`) is a stroke-sized spot at the top of the ring, and the content beneath stays reachable by TalkBack
  and `android layout`. `BezelPadding` and `BezelStrokeWidth` hold the ring's padding and stroke for other edge
  rings, such as hold-to-pay.
- **Style.** Black background; Brand orange only on the one primary action (an `EdgeButton`) and accents; Inter Tight;
  the send and receive screens (the Receive page, the receive QR, the send flow and the outcome overlay) in the
  phone's spending purple instead (`SpendingTheme`, `Colors.Purple`, the phone's `Colors.Purple`), on their buttons,
  rings and success icons, to say that the watch only spends and receives from the spending balance; content centered
  inside the round screen and clear of the time; icons rather than labels where the icon is clear; no stacked button
  lists. A check icon is a success status (Sent, Paid, Paired) and never a screen's button, anywhere on the watch: a
  confirm action is a short text `EdgeButton` named by what it does ("Match", "OK", "Remove", "Unpair", "New
  invoice"), and cancelling is the watch's swipe-to-dismiss. The two questions asked in a dialog (Remove wallet,
  Unpair phone) are the platform's alert dialog with that one button. Icon and text buttons morph their shape on press
  and the theme uses the expressive (spring) motion scheme. Icons are vector drawables in `res/drawable`, with no icon
  library.

## Payments

`PaymentsRepo` holds every payment rule; the screens only show what it returns. Everything that reaches Spark needs
the wallet connected and synced (`WalletStatus.Ready`): no invoice is made, nothing is priced and nothing is sent
in any other state.

- **Receive.** An amountless BOLT11 invoice from Spark, valid for one hour. The receive screen waits for its
  payment, which arrives as an SDK event; Spark's payment list is read at the start of the wait and after every
  sync, so a payment that landed while the wallet was disconnected is found too.
- **Inputs.** A BOLT11 invoice, an LNURL-pay link, a Lightning address and a BIP21 URI with a `lightning`
  parameter are read by bitkit-core, as on the phone. A Spark address is read by the Breez SDK's parser, since
  bitkit-core has no such type; only text with the shape of a Spark address is handed to it, because the SDK's
  parser may look other text up on the network. On-chain addresses and every other input are refused.
- **Pricing.** Before the hold to pay, a send is priced by Spark and checked: the amount (an amountless invoice
  and a Spark address need one, an LNURL amount has to be in the service's range), expiry, the self-send guard, and
  the balance against the amount plus its fee. The invoice an LNURL service returns has to be for exactly the
  amount asked, to the millisat as Spark reads it.
- **Sending.** A send runs in the repository's own scope, so the screen that started it cannot cancel it, also not
  by closing, and one send runs at a time. An invoice's send first syncs with Spark, for up to 20 s, and is
  refused when the sync does not reach Spark. The call returns when Spark has the payment; a call that stalls for
  a minute ends as an unknown outcome, and nothing else is sent until Spark returns that call: another request is
  refused as busy (`SendError.Busy`, "Wallet busy"), since nothing of it went out, and the same request (the same
  invoice, or a transfer to the same Spark wallet) is reported as under way (`SendError.InFlight`, "Pending"). The result then waits
  up to 10 s for the payment to settle (`PaymentsRepo.SETTLE_TIMEOUT`, the phone's time) and reports it as pending
  after that; the payment goes on settling (see Pending payments). A lock, a pause or a wipe waits up to 10 s for a send before it
  disconnects, from the moment the send is noted until Spark returns its call; a wallet that is disconnected before
  Spark got the call, or wiped before the note was written, sent nothing, and no note stays. A hold that finds
  the wallet not ready like this does not end on an error: the flow returns to the review with the hold off under
  the loading ring, the wallet is started again, and the hold comes back when it is ready (or the flow ends on
  "Can't pay offline" when it is offline). "Wallet not ready" (`WatchSendError`) is left for a request that cannot
  be read or priced. The send screen keeps the screen on, so the app stays on screen and connected while it waits.
- **Pending payments.** A payment can stay pending for long: a hold invoice settles when its receiver decides,
  after seconds or days, and a route can be slow. Spark takes the amount and the fee out of the balance while the
  payment is pending and puts them back when it fails.
  - Followed after the result. A payment the watch reported as pending or unknown is remembered by its id in
    `UncertainSendStore` (the settings file, so the wipe clears it; the newest 20, each for 30 days), with what
    QuickPay counted for it. `SendOutcomeRepo` learns how it ended when Spark shows it completed or failed: by
    the SDK's payment event while the app is open, or by Spark's list, which is compared after every sync and
    whenever the wallet becomes ready. The list is what covers a reopen: the SDK's first sync after a reconnect
    updates it without an event. With the outcome the wallet syncs once more and loads its balance
    (`WalletRepo.syncBalance`): Spark's stored balance gives a failed payment's amount back only with its next
    sync, after the event. The outcome is written beside the payment's id and stays there until the wearer
    was shown it; only then is the payment forgotten. So an outcome found while the app was off screen, in
    ambient mode or behind another screen is still told when Android stops the process first: the next run reads
    it from the file, with no wallet connected. Its QuickPay count is taken out when the outcome is found, once.
    A wallet that is being wiped or is gone has nothing remembered and nothing told. Only payments this watch
    sent or reported are followed. One exception: a send that timed out before it reached Spark is followed
    under its idempotency key, which the phone derives too for the same invoice, so when the phone then pays
    that invoice the watch tells it as sent. That is true of the invoice the wearer tried to pay.
  - A retry tells once. A send that goes out again under the id of a watched payment, as a retry of one whose
    outcome was unknown, and ends sent or failed within its own 10 s shows that on its own result. The watched
    payment is resolved with that outcome (`SendOutcomeRepo.settle`), which the send screen takes out once its
    wearer read it (the result shown, the activity resumed, not ambient, unlocked); a wearer who left during the
    retry is told by the overlay on return. QuickPay keeps one count for the one payment when both attempts were
    counted on the same day: the earlier attempt's, with the retry's taken out, or none when it failed. A retry on
    a later day keeps its own count, as that day's cap is the one that applies, and so does a pending one, whose
    watched entry then follows the later day.
  - Told once. The outcome shows for 2 s, with a haptic: a check in the spending purple for sent (`WatchOutcomeSent`)
    or a cross for failed (`WatchOutcomeFailed`), and the amount. It is an overlay in `MainActivity`
    (`SendOutcomeOverlay`), not a screen and not a button: touches and Back do nothing until it is gone (turning
    the crown only scrolls the list beneath, and pressing it leaves the app as always). It shows only with the app
    on screen, its activity resumed (`ScreenMonitor`, which follows a leave at once, where the app's foreground
    state stops about 0.7 s later), out of ambient mode and with the watch unlocked (the lock screen covers the app
    without stopping it): until then it waits, and one that was cut short shows again in full, without its haptic or
    confetti a second time. Only an outcome that showed for its 2 s is forgotten. Several show one after the other.
    The pending result itself
    takes the outcome in place of the overlay while it is on screen. There is no system notification and nothing
    runs in the background, so an outcome that arrives while the app is closed is told at the next open.
  - Never over a payment. The overlay does not cover a screen where it could be taken for something else
    (`SendMonitor.isOutcomeHeld`): a send flow with its amount entry, review and hold, send or result, and the
    receive QR with its paid check, which a payer may be scanning. It waits until that screen is left. A send
    flow in turn waits at its start, under the loading ring and before it reads its request, until the wearer
    was shown every outcome known by then (`SendOutcomeRepo.awaitTold`, which compares Spark's list first), and
    the overlay may show over that ring. So the end of an earlier payment always comes before the next one's
    review or result, also under QuickPay, which pays only after it: a cross for a payment known to have failed
    by then does not follow the check of the retry that paid. A wallet that stopped being ready during that wait
    is waited for again before the request is read. An outcome that arrives once the flow is past its start
    waits for the flow to close, so an earlier payment that ends in those seconds is told after the new result.
  - Screen readers. The overlay is one element whose description is the status and the amount, such as "Sent,
    ₿ 1 000" (`send__outcome_description`), and a pane with that title, which is designed to have TalkBack say
    it when it appears (a live region is announced only on an element that was already there); the haptic alone
    would tell a blind wearer nothing. While it shows, the screen beneath is taken out of the accessibility
    tree, so its buttons cannot be reached or run unseen. `SendOutcomeOverlayTest` checks the description and
    the pane title; that TalkBack on a watch says it, and says it once, is a manual test, not tried yet.
  - Connected while it settles. Spark stays connected for a payment it took from this watch until the payment
    settles, for 3 minutes after the send at most (`SendOutcomeRepo.SETTLE_HOLD`), also when the wearer leaves
    the app; the SDK itself checks a Lightning payment for about that long. After that the usual 10 s pause
    applies. It is held only for a payment sent from this watch in this run of the app, never for one the list
    merely shows pending. A lock of the watch still disconnects at once, for the wallet's safety, and the outcome
    is then found at the next unlock. Android may also stop the app's process in the background before the hold
    ends; the next open finds the outcome all the same, from Spark's list when the payment ended after the
    process did, and from the settings file when it ended before.
  - Asked before the review. Pricing reads Spark's list as it is on the watch for the invoice's payment hash: an
    invoice this wallet is paying ends on "Pending" with that payment's amount, and one it paid on "Already
    paid", with no review, no hold and no QuickPay count. The list is not synced for it, so a payment the phone
    started moments ago is still caught where it always was, by the sync before the send.
  - QuickPay. A QuickPay payment that was reported as pending or unknown stays in the day's count, and is taken
    out when Spark later shows it failed (see QuickPay).
  - **Known gap:** a payment whose outcome is unknown and that never reached Spark is never listed, so nothing is
    told about it; it is forgotten after 30 days, and its QuickPay count stays.
- **LNURL.** LNURL-pay and Lightning addresses are covered by unit tests only: the local stack's LNURL server serves
  only addresses its own wallets registered, so no journey pays one.
- **Paying once.** An invoice is sent under an idempotency key derived from the wallet seed, the payment hash and
  the attempt number (`SparkSendKey`, the same derivation as the phone and iOS). Spark makes one transfer per key,
  so the same invoice sent from the watch and the phone, or twice from the watch, is paid once. Before each send
  the wallet syncs and Spark's payment list is read: an invoice it shows paid or pending is not sent again, and
  each attempt it shows failed moves the send to the next key. A sync that does not reach Spark, or a list that
  cannot be read, refuses the send.
- **Spark addresses.** A Spark address has no payment hash to derive a key from, so its transfer goes out under a
  random key. `UncertainSendStore`, in the settings file the wipe clears, notes every send before it goes out and
  drops it once Spark shows its payment or refuses it unsent. A transfer is noted under the Spark identity public
  key its address encodes, which the `sp…` and the `spark…` spelling of one wallet's address share. A transfer whose
  outcome was never learned, also because the app was closed during it, keeps its key there: the next send to the
  same wallet syncs and asks Spark's list about every transfer noted for it. A transfer the list shows completed is not sent again ("Already paid", once), one it shows pending
  is "Pending", one it shows failed makes way for a new key, and one it does not show goes out again under the
  same key, which pays once. Without a sync that reaches Spark, nothing is sent to that address.
- **Reused key on a Spark address.** That a reused key pays once also for a transfer to a Spark address was read
  from the SDK's source at tag 0.28.3, not tried against the operators. `SendPaymentRequest.idempotency_key` is
  documented for "all Spark based transfers": a reused key returns the same payment, and the payment's id is the key.
  `orchestrate_send` first returns the payment its local storage holds under the key. Otherwise the key is the
  transfer id handed to the operators (`send/spark_address.rs`, `TransferService.send_transfer_inner`), and when
  they refuse the submission, as for an id they already hold ("a transfer id is single-use"),
  `recover_committed_transfer` asks them for that id and returns the earlier transfer. The one part the source
  cannot show is that the operators refuse a second submission of an id. The watch does not lean on it alone: a
  transfer goes out again under its key only after a sync that reached Spark shows no payment under it, and any
  error on that send is "unknown" with the note kept, never a new key.
- **Unknown outcome.** When the send call fails or stalls after Spark may have taken the payment and Spark's list
  does not show it, the result is "unknown", never "failed". The activity list tells once Spark lists it, and
  sending the same request again from the watch goes out under the same key, so it cannot pay twice. A refusal
  (expired, not enough funds) that follows an attempt of unknown outcome under the same key is "unknown" too, also
  after the app was closed: the earlier attempt may have paid. An invoice's note is kept until a day after the
  invoice expired.
- **Known gap: the phone's attempts.** The phone picks an invoice's attempt number from its own record of sends
  plus Spark's list; the watch has Spark's list alone and cannot read the phone's record until the two are paired
  (a later PR). The two agree whenever the watch's synced list shows the phone's sends, which is why a send needs a sync
  that reached Spark. Should Spark's operators not report an attempt of the phone, the watch can derive another
  attempt number than the phone: when the phone's attempt failed before it reached the operators and its next
  attempt is in flight, unseen by the watch's sync, the watch's send under the first key is a second payment of
  the invoice. The same holds the other way round for a send of unknown outcome on the watch that the phone's list
  does not show. A transfer to a Spark address has no shared key at all. A paired phone and watch share their open
  sends, and each refuses an invoice the other lists as open, for 5 minutes from its start (Pairing › Shared
  guards); an unpaired pair keeps this gap, and so does a paired one for a send started while the two were apart.
- **QuickPay.** `PaymentsRepo.skipConfirmation` is the one place that decides whether a send skips the review and
  the hold to pay. See QuickPay below.

### QuickPay

The watch has no QuickPay switch. It follows the phone's: QuickPay on or off, the amount per payment in US dollars
and the daily limit, which is that amount times a multiplier, all read from the phone's settings backup (see
Settings sync). The decision follows the rules of the phone's own `QuickPayRepo`, with two differences that the
watch needs, listed below. A send skips the review and the hold, and goes from pricing straight to sending and the
usual result screens, only when every one of these holds:

- The wallet is connected and synced (`WalletStatus.Ready`), and no wipe runs.
- The send was priced by `PaymentsRepo.prepare`, so the self-send guard, the expiry, the balance and every other
  check before the hold passed. A request those checks refuse never reaches QuickPay.
- The request fixes the amount, as on the phone: a BOLT11 invoice that carries its amount, also the one inside a
  `bitcoin:` URI, or an LNURL-pay link or a Lightning address whose smallest and largest amount are the same. The
  link's scheme and case change nothing, since the request is what `PaymentsRepo.decoderInput` leaves of it: an
  uppercase `BITCOIN:` URI with an amount counts like a lowercase one, and an `lnurlp://` link like any LNURL. An
  amount the wearer typed always gets the review and the hold, and so does a Spark address, which names no amount.
- QuickPay is on in the settings last imported from the phone. They count however long ago the import was, as the
  phone's own settings do on the phone.
- The amount, without the fee, is no more than the phone's QuickPay amount. As on the phone, the QuickPay amount is
  turned into sats at the dollar rate, rounded half up, and the invoice's sats are compared with that. The
  invoice's unrounded dollar value is compared with the QuickPay amount too, which is the phone's check when it
  pays: where the sats rounded up, the last sat is worth a fraction of a cent too much and is reviewed.
- Today's QuickPay payments from this watch, with this one, and those a paired phone last said it made today stay
  within the daily limit. The payment counts as its dollar value in cents, rounded half up and at least one cent, as
  on the phone.
- The wearer is there: the first of the two differences below.

The rate is the last one the watch fetched, whatever its age: the phone has no age limit on its rates either. The
phone keeps its rates across restarts and the watch does not, so when QuickPay is on and no dollar rate is in yet,
as for a link that started the app, the decision first fetches the rates, for 5 s at most under the loading ring
(`QuickPayRepo.awaitRate`). Without a rate the answer is no.

The two differences from the phone:

- **The wearer has to be there** (`SendViewModel`, `MainActivity`). The phone turns QuickPay off for a scan it put
  off across its lock, since whoever unlocks did not confirm it. The watch has the same case in more shapes, so:
  - The send is priced within 30 s of its link arriving (`QUICKPAY_WINDOW`), and from the link to the decision the
    app stayed on screen and out of ambient mode, the watch was never locked, and the wallet was not paused again
    once it ran. "On screen" is read from the activity itself (`ScreenMonitor`, through the application's activity
    callbacks): `MainActivity` stamps each payment link with the activity's pause count as it arrives
    (`Routes.SEND_PAUSES`), and QuickPay needs that count unchanged and the activity resumed when it decides. A
    leave of any length counts, also one before the send screen exists, as while a cold start loads the wallet. The
    app's foreground state (`ForegroundMonitor`) stops only about 700 ms after the activity, too late for a send
    priced in between, and never for a shorter leave. A link that waited longer for the wallet, as one opened on a wallet that takes minutes to
    connect, always ends on the review and the hold. The 30 s cover a wallet that connects and syncs as
    the link opens the app. The wait never runs across `WalletStatus.Offline` or `WalletStatus.Error`: an offline
    wallet, or one that could not start, ends the flow on the offline refusal (see Send), the request is dropped, and QuickPay is not asked for it, then or when the
    network returns.
  - The flow's screen is still shown (`SendViewModel.onShownChange`, from the screen's `LifecycleStartEffect`). A
    flow that a new link, tap or tile request took off the back stack is stopped at once, while its view model
    lives until the transition ends, and it must not pay unseen in that moment.
  - It is the link's first send flow. Android keeps the Send route and its link in the saved back stack, and
    builds the flow again when it restores the app, as after the process was killed in the background. The first
    flow leaves a mark in that saved state (`SendViewModel.KEY_STARTED`), and a flow that finds it never asks
    QuickPay, whenever it is built.
  - A link that Android sends again from Recents is no request at all. A task that a link created keeps that
    link as its intent, and opening the task from Recents starts the app with it again
    (`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`), minutes or hours after the wearer saw it. `MainActivity` takes such a
    launch as a plain one (`isReplayedLaunch`): the app opens on Home and nothing is priced or paid. The check is
    made where a task is started, `onCreate`, and again in `onNewIntent`, where a link reaches the running app.
- **QuickPay is off until the phone's settings were imported.** The phone has its settings at hand; the watch has
  none of its own. So QuickPay is off before the first import, and it is turned off by an import that finds no
  backup, a backup that cannot be decrypted or read, one with a newer layout, or QuickPay values outside what the
  phone's sliders offer (1 to 50 dollars, 1× to 50×). An import that fails, as without a network, changes nothing.

Anything that cannot be read answers no, and the wearer holds to pay as without QuickPay: no rate, a settings file
or a count that cannot be read.

- **Daily limit.** `QuickPaySpendStore` keeps one day and its spend in cents in the settings file, which the wipe
  clears. A payment is counted when QuickPay lets it out, before it is sent. As on the phone, it is taken out
  again when it did not go out, as when the wearer turned out to have looked away meanwhile, and when it failed
  (`PaymentsRepo.send`), and when the send flow was closed while QuickPay was decided. It stays counted when it
  was paid, when it is still pending, when its outcome is unknown and when the send ended in an error the watch
  does not know. As on the phone, a payment reported as pending or unknown that fails later is taken out then:
  its count is remembered with the payment (see Pending payments) and released when Spark shows it failed, also
  when that is found at the next open. A payment the app was closed during, before any result, stays counted. The count can only run ahead
  of what was paid, never behind. The day is the watch's local date; a date earlier than the one last counted
  starts no new count, so setting the watch's clock back frees nothing.
- **Known gap: a change on the phone takes an import to arrive.** QuickPay turned off or lowered on the phone
  applies on the watch from the first import after the phone uploaded its settings. A watch that cannot read the
  backup, as without a network, and a phone that could not upload it, leave the old settings in force. The Phone
  settings row shows when they were last imported.
- **Two counts, one limit when paired.** Each device keeps its own count of the day's QuickPay payments. A paired
  phone and watch tell each other theirs and stay together within the phone's daily limit (Pairing › Shared
  guards). **Known gap:** unpaired, each allows the daily limit, together up to twice it a day; paired but apart,
  the two can go over it by what the other spent since they last reached each other.
- **Known limit: a link sent from the phone.** Being there is measured as the watch unlocked, the app on screen
  and out of ambient mode. It is not measured as a look or a touch: the watch has no sensor it could ask. An app on
  the paired phone can open a `lightning:` link on the watch (`RemoteActivityHelper`) while the wearer looks at the
  phone. A tapped NFC tag is measured the same way: the tap itself is the wearer's act, and Android reads a tag
  only with the screen on and the watch unlocked. With the watch on the wrist and unlocked, and the screen lit by the launch, that send counts as attended
  and goes out under QuickPay with no touch on the watch, as a link from another app on the watch does. It is
  bounded by the phone's QuickPay amount per payment and by the daily limit, and by the two counts above. Whether
  a remote launch lights the screen was not tried on a device. Nothing in V1 tells such a launch from a tap on
  the watch; turning QuickPay off on the phone is the wearer's way to rule it out.
- **Known gap: the phone's payment PIN.** The phone can ask for its PIN before a QuickPay limit is raised; the
  watch has no PIN and adopts whatever the phone saved.

## NFC

The watch pays by a tap on a payment tag and is paid by a tap on its receive QR. Both follow the phone's NFC code
([nearby-payments.md](nearby-payments.md)), copied into `to.bitkit.wear.nfc` with a note naming each source file
rather than shared through a module. Bluetooth ("nearby") is not on the watch.

| Watch (`wear/src/main/java/to/bitkit/wear/…`) | Phone (`app/src/main/java/to/bitkit/…`) | |
| --- | --- | --- |
| `nfc/NdefCodec.kt` | `nfc/NdefCodec.kt` | copy |
| `nfc/Type4TagEmulator.kt` | `nfc/Type4TagEmulator.kt` | copy |
| `nfc/NfcTagEmitter.kt` | `nfc/NfcTagEmitter.kt` | copy, with `revoke` added (see Receive by tap › Stopping) |
| `nfc/NfcPaymentUri.kt` | `nfc/NfcPaymentUri.kt` | copy |
| `nfc/NdefTagService.kt` | `androidServices/NdefTagService.kt` | the same service |
| `nfc/NfcRepeatGuard.kt` | `nfc/NfcRepeatGuard.kt` | copy, handing reader mode back to the app's reader |
| `ui/components/NfcReaderEffect.kt` | `NfcReaderEffect` in `ui/shared/effects/NfcEffects.kt` | the same steps, the app's reader |
| `nfc/NfcTagOffer.kt`, `nfc/CardEmulationTagRoute.kt`, `ui/components/NfcTagEffect.kt` | `NfcEmitterEffect` in `ui/shared/effects/NfcEffects.kt` | the same steps, split so the offer is tested without a screen |
| `nfc/NfcTapFilter.kt` | the repeat window of `nfc/NfcReadDispatcher.kt` | adapted, see One tap, one request |
| `res/xml/ndef_tag_service.xml` | `res/xml/ndef_tag_service.xml` | the same |

The copied unit tests (`NdefCodecTest`, `Type4TagEmulatorTest`, `NfcTagEmitterTest`, `NfcPaymentUriTest`, with
`PosNfcFixtures`) run in the watch module too.

### Receive by tap

While the receive QR shows an invoice, the watch is an NFC Forum Type 4 tag that carries it, exactly as the phone's
Receive is, so the phone's Send by NFC and any wallet or terminal that reads Bitkit's tag pays it.

- **The tag.** The NDEF tag application `D2760000850101`, served by `NdefTagService` (a `HostApduService` that only
  the NFC stack may bind, `BIND_NFC_SERVICE`) through `Type4TagEmulator`: capability container `E103`, NDEF file
  `E104`, read-only. The message is one well-known URI record (`U`) without an abbreviation prefix, holding
  `lightning:` and the invoice in lowercase (`nfcPaymentUri`), the same bytes the phone writes for the same
  invoice. `ndef_tag_service.xml` declares no application id and asks for an unlocked device
  (`requireDeviceUnlock`), as on the phone: the id is registered at runtime while the tag is offered, and the
  service is made the preferred one meanwhile, so no other app with the same id answers in its place. Closing the
  route unsets the preference and removes the id, each by itself, so a failure of the first does not skip the
  second. Android keeps a runtime registration when the app is killed while it offers the tag: the id then stays
  routed to `NdefTagService` until the app runs again, and `NfcMonitor` removes it at its start, before it reports
  host card emulation and so before any screen can offer a tag. Meanwhile the service holds no request and reports
  the tag application as not found, so no invoice is served, but the watch may still take the id from another
  tag app.
- **When it is offered.** Only while all of these hold, and it stops at the first that ends:
  - the receive QR screen is the screen in front and the app is resumed (`NfcTagEffect` follows the screen's
    lifecycle, so leaving the screen, the app or the activity stops it);
  - the QR itself shows: not in ambient mode, not while it rests after 2 min, not once paid (`receiveTagUri`);
  - the wallet is connected and synced (`WalletStatus.Ready`);
  - the invoice is the one on screen and has not expired by the watch's clock (`ReceiveViewModel` keeps
    `ReceiveUiState.nfcUri` only meanwhile). A replaced invoice's tag ends before the new QR shows. An invoice that
    the QR still shows past its expiry, as when its replacement keeps failing or the watch's clock runs ahead, is
    not offered. A paid invoice is taken off the tag before the check shows;
  - Spark's list shows no payment of the invoice after the wallet was away: when the wallet is ready again, the
    request returns only once `PaymentsRepo.findPaid` read the list. A payment it finds turns the QR into the
    check; a list that cannot be read keeps the tag away until the wallet is ready anew;
  - NFC is on and the watch has host card emulation;
  - the repeat guard does not hold reader mode (`NfcRepeatGuard.isHeld`). After any tapped tag it holds reader
    mode until the tag left, at least 3 s without one, which pauses card emulation, so the tag is taken back and
    the hint hidden meanwhile and both return when the hold ends.
- **The wall clock.** The view model's timers count the time the watch is awake and stand still while it sleeps,
  so the expiry is also read from the wall clock, `nowSecs() < expiresAtSecs`: whenever `nfcUri` is published,
  each time `NfcTagEffect` starts the offer (`isTagCurrent`, also on every resume), and when the screen shows
  again after a resume, ambient mode or a tap on the resting QR (`onShow`). An invoice the watch slept past loses
  its request at once and is replaced: it leaves the screen for the loading ring when it has expired, and stays
  until its replacement exists when it is only within a minute of its expiry. One that is not due yet has its
  replacement and its tag's end set again to what the wall clock leaves of them (`awaitWallClock`), so a watch
  that woke and stays awake replaces it on time.
- **Stopping.** `NfcTagOffer.stop` first clears the request in `NfcTagEmitter`, then takes the application id
  away. With no request the emulator reports the tag application as not found, also to a reader in the middle of a
  tap, so nothing is served from the moment the offer stops, whatever the NFC stack still routes. A process that
  died holds no request at all. At the moment of a payment the view model takes whatever request `NfcTagEmitter`
  holds out of it itself (`revoke`), a frame before the screen stops the offer, so a paid invoice is not readable
  in between. Nor does a resume in that frame start it again: `isTagCurrent` also asks that the invoice on screen
  still has a request.
- **Failing closed.** A tag that cannot be registered, or made the preferred service, is not offered and the hint
  stays hidden. An invoice Spark could not remember as the wallet's own is never shown, so never offered either.
- **The hint.** Below the QR, centred in the strip between the QR's square, quiet zone included, and the bottom of
  the screen, so it never covers the quiet zone: the Balance page's `NfcHint` at 20dp. While the tag is offered it
  is the animated broadcast icon (`WatchReceiveNfc`, "Tap to receive" to accessibility services). With NFC off it
  is the dimmed, slashed, still icon (`WatchReceiveNfcOff`, "NFC off"), and a tap opens the NFC settings ("Open NFC
  settings" to accessibility services). Its touch area is 48dp wide and ends at the screen's edge below the icon;
  above it reaches 14dp past the icon, into the QR's square by about its quiet zone on a 192dp screen, where a
  touch does nothing else. It is hidden without NFC hardware or host card emulation, in ambient mode, while the QR
  rests, while the repeat guard holds reader mode, and whenever the tag is not offered. No text shows.
- **Paid.** The payer's wallet pays the invoice over Lightning; the watch learns it as for a scanned QR, and the QR
  turns into the check.

### Pay by tap

A tap on a tag whose first record is a payment link opens the send flow, also while Bitkit is not in front.

- **Dispatch: the manifest, as on the phone.** `MainActivity` has an `NDEF_DISCOVERED` intent filter for the schemes the
  watch pays: `bitcoin`, `lightning`, `lnurl`, `lnurlp` and `spark`. The filter also lists `BITCOIN` and `LIGHTNING`,
  which no tag reaches: Android lowercases a record's scheme before it matches, so they only match an intent another app
  or `adb` sends. Android's tag dispatch starts the activity for such a tag whatever app is in front, with the screen on
  and the watch unlocked. It does so from an activity of its own and without `FLAG_ACTIVITY_NEW_TASK` (AOSP's
  `NfcRootActivity`), so a `singleTop` activity would be created anew for every tap, next to or in place of the running
  one. `MainActivity` is therefore `singleTask`, as on the phone: the tap reaches the one running activity in
  `onNewIntent`. This is read from AOSP and from the phone's manifest and was not tried on a watch; what must hold
  either way does not depend on it (see One tap, one request). In the background this is the only way in, and it needs
  the phone to stop polling while it offers its tag: two devices that touch both poll by default, and a phone that keeps
  polling reads the watch, which then never reads the phone. Bitkit's phone stops polling on Android 15 and later (see
  [nearby-payments.md](nearby-payments.md)); a phone below 15, or another wallet app, does not.
- **Reading in the app: reader mode.** Paying comes first. While Bitkit is in front and the watch is awake, on every
  screen but the receive QR, `NfcReaderEffect` (in `WearNavHost`) holds reader mode, as the phone's scanner does. The
  watch then only looks for tags, with its own card emulation paused, so a phone that touches it cannot read it first,
  and the watch reads the phone's tag whatever wallet app offers it and whether or not that phone keeps polling. A tag
  whose first record is not a payment URI of a scheme the watch pays is ignored (`LaunchRequest.isPaymentTag`), as the
  manifest's filter would: the record is matched as Android's dispatch matches it (`NdefRecord.toUri`), so a Text record
  holding a link, or a link after a record of another kind, does not count. A tag without NDEF records, such as a bank
  card, is ignored too. A read goes through `LaunchRequest.fromTag` and `LaunchGate` as a dispatched tap does, with the
  same repeat filter, and engages `NfcRepeatGuard`, which hands reader mode back to the reader once the tag left the
  field. The receive QR, the one screen that offers the watch's tag, turns reader mode off; the always-on screen does
  too. The cost: while Bitkit is in front, a tap no longer reaches another app on the watch, and the watch polls for as
  long as Bitkit shows.
- **Reading.** `LaunchRequest` reads the tag as the phone's reader does. When the intent carries the tag's message
  (`EXTRA_NDEF_MESSAGES`), `NdefCodec` decodes its URI, Text and absolute-URI records and takes the one request they
  hold; a tag with several different requests asks for nothing. Without the message, as for an intent sent with
  `adb`, the intent's data is the request. Then the phone's `nfcPaymentRequest`: `bitcoin:?lightning=<invoice>`
  becomes `lightning:<invoice>`, and a `bitcoin:` request with a required (`req-`) parameter is refused. A tag
  the watch refuses, as that one, a tag with several different requests or one whose records it cannot read, ends
  on one line, "Not supported" (`WatchTagRefused`), with the reject haptic and OK (`WatchSendClose`), as the send
  flow's refusals: Android already brought Bitkit to the front for it. Without a wallet or during the restore it
  opens nothing. `lnurlw:` and `lnurlc:` tags are not taken: the filter does not match them, so Android does not
  start Bitkit for one, and the app's reader ignores them as it ignores every tag whose first record is not a payment
  link (`LaunchRequest.isPaymentTag`).
- **The send flow.** The request opens the same flow as a link: it waits for the wallet, runs the self-send guard,
  prices the send and ends on Review with the hold to pay. The offline refusal, the QuickPay rules and "the wearer
  has to be there" apply unchanged; the tap is the arrival from which QuickPay's 30 s count, so a tap on an
  unlocked watch whose wallet is ready in time is paid under QuickPay without the hold, within the phone's amount
  and daily limit. A tap during a send is dropped; one during the restore or without a wallet opens nothing.
- **A send under way.** `PaymentsRepo.send` runs in the repository's own scope and tells `SendMonitor` from its
  start to its end, also when the screen that started it is gone. `LaunchGate` drops every link, tap and tile
  request meanwhile, before it reaches a screen, so the send's outcome is not replaced and the same tag is not
  priced a second time while the first payment is out.
- **Own tag.** A tag that carries the watch's own receive invoice ends on "Can't pay own invoice": the invoice's
  payment hash is in `OwnInvoiceStore`. The phone's invoices are not, until pairing shares them (see Self-send
  guard).
- **One tap, one request.** Android dispatches every activation of a tag again, and a phone emulating a tag
  activates again whenever the field drops. Two things keep one tap from opening the flow twice. `NfcRepeatGuard`,
  the phone's, holds reader mode from the next resume, or from the app's read, until the tag left the field, and then
  hands it back to the app's reader while Bitkit is in front; the reader waits for it meanwhile. `NfcTapFilter` drops a
  request equal to the last one until 3 s passed without it, so it also holds where reader mode does not. The filter
  and the send state are one each for the process (`LaunchGate`), not fields of the activity, so they hold whichever
  activity instance Android hands a tap to. A refused tag is filtered by its first record, so its refusal shows
  once. Should a repeat get through, the flow opens again and Spark's idempotency key pays the invoice once (see
  Paying once).
- **A launch from Recents** is no tap: `isReplayedLaunch` takes it as a plain launch, as for a link, in `onCreate`
  and in `onNewIntent`.

### Manifest

- `android.permission.NFC`, for reader mode in the app's reader and the repeat guard, and for registering the tag.
- `android.hardware.nfc` stays required (see Module overview).
- `android.hardware.nfc.hce` is `required="false"`, as on the phone. Requiring it would have Play hide the app from
  a watch with NFC and without host card emulation, which could still pay by tap, the app's purpose; the receive
  tag is an extra there, and the app checks the feature at runtime (`NfcMonitor.hasCardEmulation`) and hides the
  hint without it.

### Checked where

The emulators have no NFC adapter, so no tag is read or offered there and the hint is hidden.

- **Emulator.** `nfc-pay-background.xml`: an `NDEF_DISCOVERED` intent sent with `adb`, carrying the request as its
  data and no tag, reaches the manifest filter with the app in the background and opens Review. It checks the
  filter, `onNewIntent`, the repeat filter and the send flow. It does not check what a real tap differs in: `adb`
  always adds `FLAG_ACTIVITY_NEW_TASK` and names the package, so it shows neither the NFC stack's start without
  that flag nor the chooser; and a real intent always carries the tag's message, which production reads and only
  `LaunchRequestTest` covers, while the journey takes the data fallback.
- **Unit tests.** The tag's bytes and the read sequence (`Type4TagEmulatorTest`, `NdefCodecTest`,
  `NfcTagOfferTest`), the offer's lifecycle (`NfcTagEffectTest`, `ReceiveTagTest`, `ReceiveViewModelTest`), the
  hint's place and the disabled hint's touch area on the 227dp and 192dp screens (`ReceiveQrContentTest`), the
  reading of a tag, which tags the app's reader takes, and the repeat filter (`LaunchRequestTest`, `NfcTapFilterTest`),
  what a tap or a link may open, also during a send (`LaunchGateTest`, `SendMonitorTest`), the wall clock, the
  revoke and the check of Spark's list (`ReceiveViewModelTest`, `NfcTagEmitterTest`), the tap's send flow with
  QuickPay and the own tag (`SendViewModelTest`, `PaymentsRepoTest`).
- **Previews.** `ReceiveQrScreen`'s `PreviewNfc` and `PreviewNfcOff`, `SendScreen`'s `PreviewTagRefused`
  (`TagRefusedTest` checks its line and its close).
- **Physical watch.** The manual tests in [journeys/wear/README.md](../journeys/wear/README.md#nfc). Not run yet:
  no physical watch was at hand.

### Open questions

- **Where does a tap arrive?** `singleTask` should deliver it to the running activity (`onNewIntent`), as on the
  phone; manual tests 1e to 1h check it on a watch.
- **Does the watch read tags at all?** Wear OS watches ship NFC for card emulation; whether a given watch polls for
  tags and dispatches `NDEF_DISCOVERED` with the screen on is the vendor's choice and was not tried. On a watch that
  does not, Pay by tap works only from the app's reader, while Bitkit is in front.
- **`requireDeviceUnlock` on a watch.** A watch counts as unlocked while it stays on the wrist. Whether the NFC
  stack of a watch without a screen lock, or one just put on, serves the tag was not tried.
- **Observe mode and the wallet app.** Whether a watch's default wallet app answers a reader before the preferred
  service of the app in front was not tried; the phone relies on the same preference.

## Settings sync

The watch holds the same seed as the phone, so it can read what the phone backed up. It imports the phone's settings
from VSS and never writes there.

- **What the phone stores.** The phone uploads its whole settings file as the backup category `SETTINGS`: one JSON
  envelope (`SettingsBackupV1`) with `version` 1, `createdAt` and `settings` (`BackupRepo.getBackupDataBytes`,
  `SettingsData` in the phone's `SettingsStore.kt`), stored on VSS under the key `SETTINGS`. The phone uploads it
  about 5 s after a setting changes. The phone reads a bitkit-ios backup under the same keys, with enums in
  Swift's form (`BackupJson.kt`), and the watch reads those the same way; no bitkit-ios backup was tried.
- **What the watch adopts.** Six of those keys, and nothing else:
  - `primaryDisplay` (bitcoin or fiat first) and `displayUnit` (`MODERN` for sats, `CLASSIC` for bitcoin with
    eight decimals). The balance, the send review and result, the paid receive and the activity list and detail
    are written in that unit; the amount entry of a send stays in sats.
  - `selectedCurrency`, the fiat currency.
  - `isQuickPayEnabled`, `quickPayAmount` (US dollars) and `quickPayDailyLimitMultiplier`.

  The phone stores no other QuickPay value and no watch-specific limit; none is invented here. A backup or a pushed
  settings document from an earlier build can still carry that build's watch QuickPay keys
  (`isWatchQuickPayEnabled` and `watchQuickPay*`); both apps ignore unknown keys, so they are read as if absent, and
  the watch's own earlier `watch_quickpay_*` values stay unread in its settings file until the wallet is wiped.
- **Access.** `VssPhoneBackupReader` sets vss-client up exactly as the phone's `VssBackupClient` and
  `VssStoreIdProvider` do: the server (`Env.vssServerUrl`), the store id derived from the recovery phrase and
  passphrase with the prefix `bitkit_v1_` plus the network name, and the LNURL-auth sign-in
  (`Env.lnurlAuthServerUrl`) whose key the library derives from the same seed, for the domain
  `Env.lnurlAuthKeyDomain` names when it differs from the server's (mainnet signs in at `api.bitkit.to` with the
  key of `bitkit.to`, as the phone does). The library decrypts the object with
  a key from the seed too. Dev and tnet builds use Blocktank's staging servers, as the phone does; the phone's
  `E2E_VSS_SERVER_URL` override for local backup tests has no counterpart on the watch.
- **Kept equal to the phone.** `wear/src/test/resources/phone-backup-contract.json` holds what the watch relies on:
  the backup's key, the six settings in the phone's encoding, and each network's store id prefix and two servers.
  The phone's `WatchBackupContractTest` compares it with what the phone app's own serializer writes and with the
  phone's `Env` for the network it is built for; the watch's `PhoneBackupContractTest` reads the same file with the
  watch's parser and compares the watch's `Env` for every network. A renamed setting or a moved server fails one of
  them. The phone's values for mainnet and testnet are compared only when its tests run in a build for that network.
- **Read-only, by structure.** `PhoneBackupReader` is the watch's only way to VSS and has one call, a read of one
  key. Its implementation is the only source file that names the VSS library, and it imports four of its
  functions, derive the store id, sign in, get one object, shut the client down, and its error type.
  `PhoneBackupReaderTest` fails the
  build when the interface gains a call, when another file names the library, or when any source names one of the
  library's store, delete, put, list or LDK calls. The sign-in itself asks the LNURL-auth server for a token and
  changes nothing on VSS; in the library's source the client's constructor and its get make no put or delete
  request (read at the head of synonymdev/vss-rust-client-ffi on 2026-11-28, and unchanged through the shipped 0.5.28).
- **No client kept.** The library keeps one client for the process, with keys derived from the seed. Each import
  builds it, reads and shuts it down, so nothing of the wallet stays in it once the read is over. The library runs
  each of its calls to the end on the calling thread (`block_on`), so a read cannot be interrupted: one that was
  given up is abandoned, ends with the HTTP call it is in and only then shuts its client down. Until then, a
  moment after a lock or a pause, the client is still alive.
- **The library's timeouts** (read in synonymdev/vss-rust-client-ffi at `v0.5.26-rc12` and its `vss-client-ng`
  0.4.0). Each request to the VSS server ends after 10 s, for the connection, for a read and in all, and a failed
  one is tried again up to 10 times with at most 15 s of pauses in total, so a read of the backup ends by itself.
  The sign-in before it is bounded too: each attempt, both LNURL-auth requests and their bodies, ends after 10 s,
  and the read retries a failed sign-in like any other request. A sign-in server that accepts the connection and
  never answers therefore fails the read after about 105 s (10 attempts and their pauses) instead of holding it
  forever. The import stops waiting after 30 s, so imports started in that window time out behind the abandoned
  read until it ends. The watch then goes on with the settings last imported, and a tap on the Phone settings row
  shows the failure.
- **Who waits.** `SettingsSyncRepo` runs each import in a scope of its own, and the read apart from the import.
  A caller only waits: one that is cancelled returns at once, and the import goes on and lands. The import stops waiting for its read after 30 s or when the wallet stops being
  ready, at once in both cases, and then writes nothing.
- **When.** While Home is open, each time the wallet is ready with the app on screen and out of ambient mode, so at
  every start, every return to the app and every wake from ambient mode, and every 5 minutes from then; and on a tap on the Phone settings row. An import
  within a minute of the last read of this wallet's backup is skipped (`MIN_READ_GAP`), so a wallet that keeps
  losing and finding its network does not sign in each time; the tap is never skipped. None is started in the
  background or in ambient mode, and none for a wallet that is not connected and synced: a read under way is given
  up the moment the wallet stops being ready, as on a lock or a pause, whoever started it, and its client is shut
  down when its HTTP call returns. An import under way when the watch goes ambient or its caller leaves still
  lands. Reading takes about 2 s; it is given up after 30 s.
- **Outcomes.** A backup that was read replaces the six values. The phone's `primaryDisplay` is adopted when it
  differs from the one last imported, so the wearer's own swap on the balance lasts until the phone's setting
  changes. A display value the backup lacks, or holds in a form the watch cannot read, keeps the watch's. A backup
  that is missing, cannot be decrypted or decoded, is not the envelope, or has a `version` above 1 keeps the display
  values and turns QuickPay off at once. The library reports an object it fetched and cannot decrypt or decode as
  its get error and every failure to reach the server or sign in as another error (read in
  synonymdev/vss-rust-client-ffi), so `VssPhoneBackupReader` takes a get error for an unreadable backup. QuickPay
  values that are missing, mistyped or out of the phone's range turn QuickPay off. A read that fails, as without a
  network, changes nothing, and QuickPay goes on with the settings last imported. Failures are
  logged and never thrown. Only the wearer's own tap shows one, as one line under the row
  (`WatchSettingsSyncFailed`, "Couldn't import"), until the next tap.
- **Parsing.** `PhoneSettingsParser` reads the JSON tree key by key rather than into the phone's settings class, so
  unknown keys, new settings and other types never fail it. An envelope above 256 KB is refused.
- **Wipe.** Everything imported lives in the settings file, which the wallet's wipe clears: the units, the
  currency, QuickPay, the import time and the day's QuickPay spend. An import that a wipe overtook is taken out
  again, so a removed wallet's settings never reach the next wallet.
- **Logging.** The import logs its outcome only. The seed, the store id and the backup's content are never logged.
- **Size.** vss-client adds `libvss_rust_client_ffi.so` to the watch app: 2.9 MB for `arm64-v8a`, 2.1 MB for
  `armeabi-v7a` and 3.3 MB for `x86_64`, about 1.6 MB gzipped for arm64 (0.5.28), plus about 0.2 MB of bindings in the
  debug dex. It ships its own R8 rules, and `:wear:minifyDevReleaseWithR8` passes with it.
- **Checked on the emulator.** On the API 37 emulator a dev build signed in to the staging VSS and imported the
  settings backup of its restored wallet 1.8 s after the wallet synced (2026-11-28).
- **Known gap: a stale backup.** An unpaired watch sees a change only once the phone uploaded it. A phone that is
  offline, or whose backup fails, leaves the old settings on VSS, and the watch keeps following them. A paired watch
  does not depend on the backup: the phone pushes each change to it (see Pairing › Settings push), and a backup
  older than the last push is not applied.
- **One sink.** The import does not write the settings itself: it hands what it read to `PhoneStateSink`, as the
  paired phone's push does. The sink decides which version holds, and whatever reads the settings afterwards never
  learns where they came from.

### Self-send guard

The phone and the watch share one Spark wallet, so neither may pay a request the other, or itself, created. Both
refuse with "Cannot Pay Own Invoice". Two checks recognise such a request:

- **Spark identity.** Both devices have the wallet's Spark identity public key (`getInfo().identityPubkey`). A
  Spark address encodes it, and a BOLT11 invoice carries it as the node of a route hint hop with the short
  channel id 17592187092992000001 (`16000000x16000000x1`) when the wallet that made it had the SDK's
  `preferSparkOverLightning` on.
- **Payment hash.** Each device remembers the payment hashes of the invoices it created on Spark until they
  expire, at most 200 on the watch and 2 000 on the phone, whose invoices live a day, and refuses to pay them. An
  invoice that cannot be remembered is not handed out, and the phone refuses an invoice while it cannot read the
  ones it remembers. The watch keeps them in its settings file, which the wallet's wipe
  clears (`OwnInvoiceStore`); the phone keeps them in its cache store (`sparkOwnInvoices`).

The second check exists because Bitkit creates its invoices with `preferSparkOverLightning` off: such an invoice
names Spark's provider node as its payee and one of that node's channels as its only route hint, which every Spark
wallet's invoices share, and nothing in it tells whose it is. This was read from invoices made with SDK 0.28.3 on
the local regtest stack on 2026-11-27: with the setting off the invoice had the provider's hint alone, and with it
on it gained the hint above, whose node equalled the identity key. The SDK itself prices a payment of the wallet's
own invoice without complaint.

**Paired devices share their invoices** (Pairing › Shared guards): each keeps the other's hashes apart from its
own. **Known gap:** an unpaired watch has no way to learn the phone's
invoices, and a paired one learns of an invoice made while the two were apart only once they reconnect. The watch runs the guard when an input is read, if the
wallet is ready then, and always before a send is priced, also on the invoice an LNURL service returns; a guard
that cannot tell refuses the send.

## Pairing

The phone app and the watch app can be linked. Pairing does three things: it lets the phone set a watch up by
sending it the wallet, it gives the phone a live, authenticated way to push its settings to the watch, and it lets
the phone unpair the watch, which erases its wallet. The watch still works without it, by the backup import above.

Part 2 of the pairing work adds the shared guards: the self-send guard's invoice hashes, the QuickPay counts and
the open sends travel both ways (Shared guards, below). Part 3 adds the prompt to install the watch app (Install
prompt) and the prompt to pair a watch that has it (Pair prompt).

- **Off on mainnet, unless turned on in Dev Settings.** `SettingsStore.isWatchLinkEnabled` (`WatchLinkFlags`) says
  whether the phone may pair. It is always on off mainnet. On mainnet it is off until #2152 is resolved, unless dev
  mode is on and Dev Settings › Watch › Enable Watch on Mainnet is on, for testers of the watch app's testing track.
  The switch is kept on the device only (not backed up) and takes effect at once. While it is off there is no prompt
  and no new pairing.
- **A paired watch outlives the switch.** `WatchLinkGate.isActive` says whether the link runs: while pairing is
  allowed, and while a watch is paired or being removed. A paired watch holds the wallet, so turning the switch or
  dev mode off keeps its Watch row with Unpair, its shared guards and its settings push, until it is unpaired,
  which then also closes the Watch sheet. A pairing that runs when they go off finishes, since the watch may have the
  wallet already. If that pairing breaks off after the watch stored the wallet and before the phone recorded it, the
  phone shows no Watch row: turn the switch back on and pair again, or remove the wallet on the watch. While the link
  does not run, the phone's Watch row is not shown, the link repository is not created at startup or by Settings, and
  the listener service, which is in every flavor's manifest, drops every packet it is handed.
- **No unverified watch on mainnet.** A debug build on mainnet sends no wallet to an unverified watch, with the
  switch on as well (`WatchLinkFlags.isUnverifiedTransferAllowed`). The watch's own switch is
  `Env.IS_MAINNET_ENABLED`.
- **One watch.** The phone keeps one paired watch and the watch one paired phone. Pairing again replaces the
  earlier pairing and deletes its keys.

### Where the code is

- **`:wearlink`** is a plain JVM module with no Android, no UI and no Play services, used by both apps. It holds
  the whole protocol: the handshake of both roles (`PhonePairing`, `WatchPairing`), the key schedule, the key
  attestation check (`AttestationVerifier`), the envelope every later message travels in (`LinkChannel`), the
  documents, and both ends after pairing (`PhoneLink`, `WatchLink`). One copy means a phone and a watch can never
  disagree about a byte, and its tests run the phone's side against the watch's in one process.
- **Seams.** The module reaches the outside through four interfaces: `LinkTransport` (the carrier),
  `LinkKeyStore` (the two long-term keys), `WatchAgreementKey` (the watch's key agreement key) and
  `LinkRecordStore` (the pairing's record). Each app supplies the Android side: the Wear Data Layer, AndroidKeyStore
  and a DataStore. The module's test fixtures supply in-memory ones, and the debug socket carrier.
- **Phone:** `WatchLinkRepo`, `WatchLinkStore`, the `watch` package (`WatchDataLayerTransport`,
  `WatchLinkListenerService`, `KeystoreLinkKeys`) and `ui/sheets/watch`.
- **Watch:** `PhoneLinkRepo`, the `link` package and `ui/screens/pair`.
- **Crypto.** Everything is the platform's or BouncyCastle's: P-256 key agreement (`KeyAgreement`), AES-256-GCM
  (`Cipher`), HMAC-SHA256 and SHA-256 from the platform; HKDF-SHA256 and the ASN.1 reader of the attestation record
  from BouncyCastle (`bcprov-jdk18on`, which the phone already shipped and the watch now ships too). Nothing
  implements an algorithm. `LinkCryptoTest` holds RFC 5869's HKDF vectors and one vector of the key schedule that
  was computed independently of the module.

### The carrier

- **Wear Data Layer.** Each app declares one capability in `res/values/wear.xml`: the phone `bitkit_phone_v1`,
  the watch `bitkit_watch_v1`. The phone lists the connected nodes and those with the watch's capability; a node
  without it is a watch without Bitkit. Only a node the Data Layer reports as nearby, so not one reached through
  the cloud, is offered for pairing. The Data Layer itself only connects apps with the same application id and
  signing certificate.
- **Untrusted.** The link treats the carrier as a relay that can read, drop, delay, repeat, reorder and alter
  everything. Nothing the listener services receive is trusted until the link has authenticated it.
- **Two kinds of delivery, one rule.** One-shot messages (`MessageClient`) are never stored and only arrive while
  the two are connected. State documents (`DataClient`) are stored and replicated by Play services, and delivered
  after a reconnect. The handshake and the wallet seed only ever travel as one-shot messages. `DataClient` only
  carries documents the link has encrypted, and never a seed. In the code the pairing sessions can only call the
  transport's send; `WatchLinkSourcesTest` and `LinkSourcesTest` pin that, and that only two files in each app
  name the Data Layer's classes.
- **Listener services.** Each app has one `WearableListenerService`, exported because Play services binds it,
  filtered to the `wear` scheme and the `/bitkit/v1` path prefix. It handles each event to its end on its own
  thread, so a command also lands while the app is closed. The phone's only writes the link's store and starts
  neither the Lightning node nor Spark.
- **Release build.** Both apps' release builds shrink resources, and nothing in the code refers to the
  capability array, so each app's `res/raw/keep.xml` keeps it; without that rule the capability would vanish from
  release builds only.
- **Opening the watch app.** The phone opens the watch's Pair screen with a `bitkitwear://pair` link through
  `RemoteActivityHelper`, since a listener service may not start an activity on Wear OS. This is the only way to the
  watch's Pair screen: the watch has no button that starts a pairing, the phone always starts it. The link opens the
  screen above Home, or above onboarding for a watch without a wallet, which is how that watch receives one; anywhere
  else, as during the restore or on Wallet removed, it is dropped. The link only shows a screen, so any app may send
  it.
- **Debug socket.** Two emulators cannot pair over the Data Layer without a Google account. A debug build
  therefore swaps the carrier for one TCP connection on the loopback interface when the file `wearlink-socket`
  exists in its files directory: the watch listens, the phone connects, and `adb forward` with `adb reverse`
  bridge the two on the host (`journeys/wear/README.md` has the commands). The class lives in `:wearlink`'s test
  fixtures, which only the debug variants and the tests depend on, and the transport binding lives in each app's
  `debug` and `release` source sets, so no release build contains it. The protocol above the carrier is unchanged
  and trusts the socket no more than the Data Layer.

### The ceremony

Both ways of pairing run the same handshake. Which one follows is decided by one bit in the watch's reply: whether
it holds a wallet.

1. **Hello** (phone to watch, in clear). The phone makes a fresh P-256 key pair and sends its install id, a nonce,
   its name and a commitment: the hash of its public key and a nonce. It repeats the hello every 2 s until a reply
   arrives. The watch answers only while its Pair screen is up.
2. **Reply** (watch to phone, in clear). The watch's Keystore generates a P-256 key for this handshake whose only
   purpose is a key agreement, attested with a challenge that is the hash of the hello. The watch sends its
   install id, a nonce, its model name, whether it holds a wallet, the key and the attestation's certificate chain.
3. **Attestation check.** The phone verifies the chain and, for a chain that passes, reads Google's list of
   revoked attestation certificates (see Key attestation). For a watch without a wallet, which is to receive the
   seed, a failed check, a listed certificate or a list that cannot be read ends the pairing here: before the
   phone has revealed its key, and long before any seed is read. A debug build alone goes on, and says so in the
   sheet. A phone whose app has no PIN ends here too, for such a watch: see The phone's check.
4. **Reveal** (phone to watch, in clear). The phone sends the public key it committed to. The watch checks the
   commitment, so a relay cannot have picked the phone's key after seeing the watch's.
5. **Keys.** Both run the key agreement and derive, with HKDF-SHA256 over the shared secret, salted with the hash
   of the three messages above exactly as sent: two handshake keys (one per direction), a confirmation key, the
   two long-term link keys, the pairing id and a 6-digit code.
6. **Proofs.** Each side proves it derived the same keys. A watch that holds a wallet must also prove it is the
   phone's, and the phone proves the same to it first: an HMAC keyed from the wallet's link secret over the
   transcript and the role. The link secret is an HMAC-SHA256 of a label and the network name, keyed with the
   BIP39 seed, as `SparkSendKey.secret` is under another label. A watch with another wallet ends here with
   "Different wallet" on both screens.
7. **The code on both screens.** Each user confirms that the two codes match, and each confirmation sends an
   encrypted accept. Nothing more happens until both arrived.
8. **Only for a watch without a wallet: the seed.** The phone's Pair button first runs the app's PIN or
   biometric check. Then the phone reads the recovery phrase and passphrase from its keychain, encrypts them with
   AES-256-GCM under its handshake key with the transcript as associated data, and sends that one message. The
   watch decrypts it, checks the network and the BIP39 checksum, stores it through `WalletRepo.restore`, which is
   the door a typed phrase goes through (`KeystoreSeedStore`), and answers with a proof made from the stored
   wallet's link secret. The phone checks that proof: the wallet that landed is the one it sent.
9. **Stored.** Both import the two link keys into their Keystore and write their record. The phone pushes its
   settings at once.

A ceremony lasts at most 90 s. Either side can cancel at any step, which tells the other; the other shows one line.
On the phone a cancel also ends a pairing that is still looking for the watch, before anything was opened or sent
on it, and one that waits for Google's list. A pairing started while the cancelled one is still ending (its abort
is on its way) starts as soon as that has ended, and the cancelled one's end is never shown; `WatchLinkRepo` and
`PhoneLinkRepo` both keep this under one lock.

**What the code is for.** Between two holders of one wallet (step 6) the code is not what keeps a stranger out:
without the seed nobody passes the proof. It tells each user which device answered. For a watch without a wallet
the code is what tells the watch from a relay in the middle: a relay that runs its own key agreement with each
side makes the two screens show different codes, except by a chance of one in a million per try.

**Tries are counted.** `PairingThrottle` counts every seed transfer when it starts, before the reveal, and only a
finished transfer clears the count. After three unfinished ones nothing starts for 10 minutes; the sheet says to
try again later. The count is in
the phone's link store, so a restart does not clear it.

### Seed transfer: the controls

Sending the seed is the one step whose failure costs the wallet, so each control is enforced in the code and has a
test.

| Control | Where | Test |
|---|---|---|
| Both users confirm one code before anything is sent | `PairingSession.exchangeAccepts`; the phone reads the seed only after both accepts | `PairingTest`: "no seed is read or sent before the watch confirmed", "…before the phone's user confirmed" |
| The watch's key is attested before any seed leaves | `PhonePairing`, before the reveal | `PairingTest`: "an unverified attestation refuses the transfer before the phone reveals its key", and one test per reason; `AttestationVerifierTest` |
| No certificate of the chain is revoked | `PhonePairing.checkStatus`, before the reveal, against `AttestationStatusList` read by `WatchLinkRepo` | `PairingTest`: revoked, suspended, a status this version does not know, and a list that cannot be read each refuse the transfer; `AttestationStatusListTest` |
| A release build never sends to an unverified watch | `WatchLinkFlags.isUnverifiedTransferAllowed`: a debug build off mainnet is the only exception | `WatchLinkRepoTest`: "a build that requires attestation refuses…"; `WatchLinkFlagsTest` |
| The seed is encrypted to a key that exists only in the watch's Keystore | The watch's half of the key agreement is `KeystoreAgreementKey`: generated in StrongBox or the TEE, agreement-only, not extractable, deleted when the ceremony ends | The attestation check requires exactly that key; on-device behaviour is a manual test |
| Never in the Data Layer's storage | The sessions can only send one-shot messages | `PairingTest`: "the seed never crosses the carrier in clear, and never as a stored document"; `WatchLinkSourcesTest` |
| The app's PIN or biometric check first | `WatchSheetViewModel` decides to ask and only `onAuthSuccess` reports a pass; `WatchLinkRepo.confirmPairing` counts it only while a PIN is set; without it the session ends | `WatchSheetViewModelTest`: the check is asked before a wallet is sent, never for a watch that holds it, and a pass nothing asked for confirms nothing; `PairingTest` and `WatchLinkRepoTest`: "a confirmation without the phone's authentication sends no seed", "a check claimed on a phone whose PIN is gone sends no phrase" |
| A confirmation counts only for the code the user saw | `PairingSession.confirm` takes the code and does nothing unless the session shows that code; `WatchLinkRepo.confirmPairing` and `PhoneLinkRepo.confirmPairing` pass the code their screen showed | `PairingTest`: "a confirmation made before the code shows, or of another code, sends no seed"; `WatchLinkRepoTest`: "a confirmation of another code than the one that shows confirms nothing" |
| A phone without a PIN sends no seed | `PhonePairing`, before the reveal (`PhonePairingEnv.isPinSet`) | `PairingTest`: "a phone without a PIN sends no seed, and ends before it reveals its key"; `WatchLinkRepoTest`: "a phone without a PIN sends no phrase, and says a PIN is needed" |
| Not in logs | `:wearlink` logs nothing; `SeedPayload.toString` prints nothing; the apps log event names | `WatchLinkSourcesTest` |
| Stored through the seed store | `PhoneLinkRepo.storeSeed` calls `WalletRepo.restore` | `PhoneLinkRepoTest`: stored through the restore; invalid checksum, other network and insecure key refused |
| One use | Keys are per handshake; a seed message of another handshake does not open | `PairingTest`: "a seed message of an earlier transfer is not taken by a later one" |
| A watch with a wallet is never sent one | The watch's reply decides, and the transcript binds it | `PairingTest`: "two holders of one wallet pair without the seed being sent" |

Everything fails closed: a message that is malformed, altered, early, repeated or from another device ends the
ceremony or is dropped, and no partial pairing is kept.

**The phone's check.** Sending the wallet needs the app's PIN to be set. The sheet's view model asks for the check
the app's other protected actions use (`AuthCheckView`: biometrics when they are on and available, else the PIN
pad) and tells the repository the check was passed only from its success. A phone without a PIN has no check to
run, so it sends no wallet: the pairing with a watch that holds none ends before the reveal with "Set a PIN in
Bitkit first, then pair your watch." Such a phone still pairs with a watch that already holds its wallet, and
pushes it the settings, since neither sends anything secret: the wallet proof shows the watch has the seed
already, and the settings are display values and the QuickPay limits.

**Zeroing.** The shared secret, the session keys, the link secret and the encoded seed are byte arrays and are
zeroed after use. The recovery phrase itself is a `String` on both sides, as in the rest of both apps (#2179).

### Key attestation

The phone accepts the watch's key agreement key as hardware-held only when all of this holds
(`AttestationVerifier`):

- each certificate of the chain is valid now and signed by the next, every certificate but the first is a CA whose
  key usage, when it names one, allows signing certificates, and none but the first carries an attestation
  record, so a key attested for signing cannot issue a forged record below itself;
- the last certificate's public key is one of Google's two hardware attestation roots, pinned by key hash (the RSA
  root and the P-384 root that replaces it; read from Google's published list on 2026-11-28, and kept equal to it
  by a test over the two published certificates);
- the attested key is the key the watch offered, on P-256;
- the record's challenge is the hash of this handshake's hello;
- both the attestation and the key are in the TEE or StrongBox, the key was generated there, and its only purpose
  is a key agreement;
- the device is locked with a verified boot state;
- the app is Bitkit's package, signed with the certificate that signed the phone app.

**Revocation.** Attestation keys leak from devices, and a leaked one attests anything. Google lists the serial
numbers of the certificates it has revoked or suspended at `https://android.googleapis.com/attestation/status`.
For a chain that passed the checks above, the phone reads that list (`WatchLinkRepo`, with the app's own HTTP
client, at most 10 s; `AttestationStatusList` in `:wearlink` parses it) and looks up every certificate of the
chain. A listed certificate, whatever its status, makes the watch unverified. So does a list that cannot be
fetched or read, since a response that is not the list is never taken for an empty one: a release build then
sends no wallet and says "Could not check the watch's secure hardware. Connect to the internet and try again.",
and a debug build goes on, logs it and shows the watch as unverified. The request is one GET of a public file that
is the same for everyone and names no user, wallet or watch. The list is read once per pairing and not kept; no
snapshot is bundled, as it would be out of date by the first release.

**Limits.** An emulator's Keystore attests with a software root, so a release build never sends a seed to one, and
the list is not read for it. Between two wallet holders the verdict is shown and stored, and refuses nothing: a
seed holder is trusted already. A watch whose list could not be read then shows as "secure hardware not
verified".

### Keys and records

| What | Phone | Watch |
|---|---|---|
| Two AES-256-GCM link keys | AndroidKeyStore, imported, not extractable; StrongBox when it takes them (Android 12 and later), else the TEE | AndroidKeyStore, imported, not extractable; StrongBox when it takes them, else the TEE |
| Pairing record | `watch_link.json`, device-local, in no backup: a restored phone pairs again | The settings file, which the wallet's wipe clears |
| Install id | The same file | The settings file |
| Count of unfinished transfers | The same file | — |
| Seed | Unchanged | Unchanged (`KeystoreSeedStore`) |

The link keys are not bound to an unlocked device, unlike the seed key, so an erase command can be read on a
locked, lost watch. They protect settings and commands, never funds. Link keys that no record owns, as after a
wipe took the record with the settings, are deleted when the watch app starts.

### After pairing: envelopes and documents

Everything after the handshake travels in an envelope: a header in clear (magic, version, the writer's role, the
pairing id, a counter) and the body under the writer's link key, with the header and the Data Layer path as
associated data. One key per direction, so a message cannot be sent back to its writer.

- **Order and replay.** The writer stores its counter before it uses it. At each path the reader takes only a
  counter higher than the last one it applied, so an old "QuickPay on" never replaces a newer "QuickPay off",
  whatever the carrier does. The reader records a counter after it applied the body, so a document whose effect a
  crash cut short is applied again when it is delivered again.
- **Documents**, each a full snapshot with one writer: `p2w/control` (paired, revoked, erase), `p2w/settings`
  (the nine settings the watch adopts and the phone's time of the change) and `w2p/status` (the settings counter the watch applied,
  whether it still holds the pairing). Each is stored for delivery after a reconnect and also sent at once.
- **A new pairing** has new keys and a new id, so nothing of an earlier one opens.

### Settings push

- The phone publishes the nine settings the watch adopts when the pairing is made, at each app start and whenever
  one of them changes, with the phone's time of the change, made strictly later than the last one sent.
- The phone finishes a pairing a moment before the watch has noted it, so the watch may drop that first push. Its
  first status then says it has applied none, and the phone publishes again; this happens at most once per pairing.
- The watch applies a push through the same rules as a backup (`PhoneSettingsParser.fromPush`: a value the phone
  cannot have is dropped, QuickPay values outside the phone's sliders turn QuickPay off), also while its app is
  closed, and reports the counter it applied.
- The phone's Watch sheet shows "Settings not on watch yet" until that report covers the last push.
- **Push against import.** Both feed `PhoneStateSink`. A push always holds: the link has put pushes in order. A
  backup holds only when the phone wrote it after the last push the watch applied, by the phone's own clock on
  both, so an older backup never undoes a change that already arrived live. The push's time the watch keeps is
  never more than 5 minutes ahead of the watch's own clock: a push from a phone whose clock ran ahead is still
  adopted, and does not shadow the backups that phone writes later, as it would once the phone lost the pairing.
  The limit of that cap: the watch cannot tell a phone that runs ahead from its own clock running behind. On a
  watch whose clock is more than 5 minutes behind the phone's, a push is kept as older than it is, so a backup
  the phone wrote in between, before the push, can pass as newer and bring the older settings back until the
  next push or the phone's next backup. Watches take their time from the phone, so this needs a watch whose
  clock is off. A backup that is missing or unreadable
  does not turn QuickPay off while a push holds. Each of these checks and its write are one settings edit, so a
  push that lands while an import runs is never undone by it. When the pairing ends, the import holds again.
- **A seam for another source.** The Data Layer is how the phone's state reaches the watch today. The watch may one
  day read it from VSS instead, which is not possible yet. The sink is the seam for that: the settings, the invoice
  hashes, the QuickPay count and the open sends land in the watch's stores through it, and the guards read the
  stores. A source can be added or replaced without touching a guard. On the phone,
  `WatchLinkRepo` is the one place that publishes them. The watch stays read-only on VSS.

### Shared guards

The phone and the watch spend from one Spark wallet. Three guards would each work on one device alone; paired, each
device tells the other what it needs, as three more documents per direction (`:wearlink` `LinkGuards`). Each is a
full snapshot with one writer, the device it describes, encrypted in the envelope above and stored by the carrier
for delivery after a reconnect. Each device publishes its three when the pairing is made and whenever one changes.

| Document | Writer's content | Reader's rule |
|---|---|---|
| `p2w/invoices`, `w2p/invoices` | the payment hashes and expiries of its own unexpired invoices, the 1 000 that expire last: a format byte, the count, then 40 bytes each | refuses to pay them: the phone's toast "Cannot Pay Own Invoice", the watch's "Can't pay own invoice" |
| `p2w/quickpay`, `w2p/quickpay` | the day it last counted, as an ISO date of its own clock, and the US cents it spent under QuickPay that day; before it counted anything, an empty day and 0 | adds the cents to its own count when the day equals its own, and ignores them otherwise |
| `p2w/sends`, `w2p/sends` | its open sends: noted before they go out and kept until it learned their outcome, each with the idempotency key it went out under, the invoice's payment hash and expiry (which no reader uses), or the Spark payee of a transfer, and its start time; the newest 200 | refuses to send an invoice the other lists as open, for 5 minutes from its start: "Pending" |

- **Invoices.** Each device keeps the other's hashes apart from its own, and each document replaces the last: the
  watch in `PeerGuardStore` (in the settings file), never in `OwnInvoiceStore`, whose 200 entries the phone's could
  push out; the phone in `WatchLinkStore`, never in `CacheStore.sparkOwnInvoices`, which is in the phone's backup
  and whose entries a document full of far expiries could push out for good. `WalletSelfSendGuard` on the watch
  and `SparkRepo.isOwnInvoice` on the phone ask both sets. Each publishes only its own, so no hash is sent back to
  the device that made it. A peer's set that never arrived, or cannot be read, refuses nothing: the guard then
  works as for an unpaired device. The own store's rule, a guard that cannot tell refuses, is unchanged. An invoice
  made while the two are apart is unknown to the other until they reconnect.
- **Bounded by the reader's clock.** What a peer says is cut to the reader's clock when it arrives
  (`LinkGuards`): no invoice expiry is taken further ahead than 7 days (`MAX_EXPIRY_AHEAD_SECS`, above the day a
  phone invoice and the hour a watch invoice live), and no send's start later than now. A send the next document
  lists again keeps the start it was stored with (`LinkGuards.keptStarts`), so a writer whose clock runs ahead does
  not renew it each time its document arrives. A stored start later than the reader's now means the reader's clock
  went back since, and the send is then stale (`LinkGuards.isStale`). So a peer whose clock runs ahead, or a
  document forged with the link key, cannot leave anything that holds for good: an invoice is refused for a week at
  most, an open send holds for minutes, a count for its day.
- **Versions.** The invoices document is binary and starts with a format byte. A reader refuses another format and
  ignores whatever follows the invoices the count declares, which is where a later build adds to the format. The
  other two are JSON, read with unknown fields ignored.
- **QuickPay count: one daily limit for the wallet.** The phone's daily limit (the QuickPay amount times the
  multiplier) is the wallet's: phone and watch together stay within it. The watch's `QuickPayRepo` passes the
  phone's cents of the day to `QuickPaySpendStore.reserve`, and the phone's `QuickPaySpendStore` adds the watch's to
  the spend its reserve and `canApply` check, but never writes them into its own count, which is what it publishes.
  Each count has one writer, so a release on one side just publishes a lower number. A device that has counted
  nothing publishes an empty day and 0, so a new pairing replaces any count an earlier one left. While paired, a
  count that has not arrived yet, as right after the pairing or when its document was lost, fills the day
  (`LinkGuards.pairedPeerCents`): the other may already have spent the limit. A count that cannot be read
  answers no, as the rest of QuickPay does: the payment asks for the hold or the swipe. Apart, each side uses the
  other's last count, so the two can together go over the limit by what the other spent since, at most one day's
  limit. A send the watch made under QuickPay and still watches, cut off inside the call, that the phone then pays
  under QuickPay after the 5 minutes below, is one payment both count, so the day's shared limit is used twice for
  it. That only refuses more, and ends with the day.
- **Open sends: the pending rule.** Before an invoice is sent, the watch (`PaymentsRepo`, before the review and
  again at the send) and the phone (`SparkRepo.payInvoice`, after its checks of Spark's list and before anything is
  noted, and `SparkRepo.earlierLightningSend` for a payment over its channels, where Spark's shared key does not
  apply) look up the other's open sends of that payment hash. One that counts refuses the send as pending: the
  watch shows "Pending", the phone its pending screen, as for a send Spark lists as under way. It stops counting
  when the other drops it, when Spark's own list shows that attempt failed (the key is the payment's id), or 5
  minutes after its start (below); the start bounds every open send, so the invoice's expiry decides nothing. A
  list that cannot be read refuses nothing: the two
  derive the same idempotency key for an invoice's attempt (`SparkSendKey`), so Spark pays it once anyway; the rule
  closes the window in which the other's send is out and not yet listed, and spares the second device a send of
  unknown outcome.
- **An open send holds the other device for 5 minutes** (`LinkGuards.OPEN_SEND_HOLD_SECS`). A send that is cut off
  inside the SDK call, the usual way a watch send fails, leaves its note on the device and nothing on Spark, so
  nothing would ever release it on the other device, and "it did not work on the watch, pay with the phone" would
  show Pending until the invoice expired. Spark lists a send it took within moments, and both devices read the
  same list, which then decides: pending holds, completed is paid, failed frees it. So the peer's note is needed
  only until Spark could have listed the send. The SDK itself settles a Lightning payment within about 3 minutes
  (the watch's `SETTLE_HOLD`); 5 minutes adds time for the document to cross and for the two clocks to differ.
  After that the other device may send: it does so under the idempotency key both derive for the invoice, which
  Spark pays once. The age is counted from the send's start by the writer's clock, cut to the reader's on arrival;
  a writer whose clock runs behind by minutes holds the reader for that much less.
- **Spark-address transfers.** The watch adds the phone's open transfers to the same payee to the lookup it makes
  before such a send: completed is "Already paid", failed is over, pending is "Pending", and one Spark does not
  list is "Pending" for the same 5 minutes from its start and nothing after. The phone sends no transfers to Spark
  addresses today, so it publishes none, and reads the watch's only for invoices. A transfer's key is random per
  device, not shared as an invoice's is, so before the phone publishes transfers the watch has to reuse a stale
  phone transfer's listed key, or hold transfers without the time limit; otherwise both could pay.
- **The phone's open sends** are its Spark sends held as of unknown outcome (`sparkUncertainSends`, with
  `sparkSendAttemptIds` and the attempt's expiry). A hold an older build left without its key goes out with an
  empty key, which no failed payment matches, so it holds for its 5 minutes. **The watch's** are
  `UncertainSendStore`'s notes, which now keep the invoice's payment hash; a note written before that is read as
  before and published without one.
- **One publisher for each document.** Each app has one coroutine per document, which publishes it when the pairing
  is made, when its content changes, and when it is asked to publish again; so a newer document is never followed
  by an older snapshot. A publish that fails is logged and made again at the next change or request, or when the
  app starts: no retry runs in between, so a new invoice whose publish failed stays unknown to the other until
  then, and a "settled" that did not go out holds the other for its 5 minutes at most.
- **Arriving before the other noted the pairing.** A document sent before the other side noted the pairing is
  dropped there, and the carrier does not replay it. So each side publishes its three again once it knows the
  other has noted the pairing: the phone at the watch's first status of the pairing (`PhoneLink`'s
  `onWatchPaired`), whatever that status says of the settings, and the watch when the phone's `p2w/control` says
  paired (`onPhonePaired`). Separately, the phone publishes its settings again when a status shows none applied.
- **Unpair, re-pair, wipe.** The end of a pairing, either side's, clears the other's invoice hashes, count and open
  sends on both devices, and withdraws the documents from the carrier; a new pairing clears them again before its
  first document. A clear that fails is logged and does not stop the pairing's end: the record, the published
  documents and the keys still go, and the watch still lets the backup import hold again. Each device reads what
  the other said only while it has a pairing. After an unpair, what a failed clear left is not read. After a
  re-pair, it holds until the new peer's documents replace it, which they do as the pairing is noted, a count
  included, and until then it only refuses more. Once unpaired, a device that still holds the wallet can pay the
  other's invoices again, at a fee, as for any unpaired pair (Self-send guard). The watch's wipe clears all of it with the settings file;
  the phone's reset forgets the watch, which clears the link store's.
- **Size on the watch.** The phone's up to 1 000 invoices are one string set of about 75 KB in the watch's
  settings file, which every settings write rewrites. They stay there, so the one wipe note covers them; a file of
  their own is the change to make if the writes ever show.
- **One writer, one seam.** On the phone `WatchLinkRepo` publishes the phone's documents and stores the watch's
  (`WatchLinkStore` as `WatchGuardState`, read by `QuickPayRepo` and `SparkRepo`); on the watch `PhoneLinkRepo` does
  the same through `PhoneStateSink`. A later source of the same state, such as VSS, would feed the same stores.
- **Not logged:** invoices, hashes and keys. The apps log the number of invoices or sends that arrived.
- **Tests.** `LinkGuardsTest` (both roles over the in-process carrier: delivery, replay, reflection, encryption,
  malformed counts and sends, the bounds on arrival, the first status, a clear that fails, the rules and the
  invoices encoding), `PhoneLinkRepoTest` and `WatchLinkRepoTest` (each app's repository against the other role,
  with the publishing again and a full forged invoices document), `SelfSendGuardTest`, `PaymentsRepoTest`,
  `QuickPayRepoTest` and the store tests on the watch (the spend store reading the phone's count from the same
  settings file), and `QuickPayRepoTest` and `SparkRepoTest` on the phone. Journeys:
  `send-phone-invoice-guard.xml` and `quickpay-shared-daily-limit.xml` over the debug socket, on the local
  `./spark` stack only (see the note on #2152 in `journeys/wear/README.md`).

### Install prompt

A timed sheet (`docs/timed-sheets.md`), `WatchInstallTimedSheet`, shown once from Home when a connected watch has
no Bitkit and the phone has a wallet: "Bitkit on Your Watch" (`WatchInstallSheet`), Install (`WatchInstallConfirm`)
and Later (`WatchInstallLater`). Install opens `market://details?id=<application id>` on that watch
(`RemoteActivityHelper`), the Play listing of the watch build, which shares the phone's application id. It waits for
the look for the watch, and closes the prompt only once the listing opened, with the toast "Continue on your
watch."; a watch that is gone or a listing that cannot be opened shows the error toast "Your watch is not reachable.
Keep it nearby with Bluetooth on." and leaves the prompt up. Closing it, by Install that opened the listing, by Later
or by any other dismissal, marks it seen (`watchInstallPromptSeen`). The Watch sheet offers the same install for a
watch without Bitkit (`PairedWatchInstall`), with the same two toasts. Behind `SettingsStore.isWatchLinkEnabled`, so not on mainnet
unless Dev Settings turns the watch link on there, and the listing has no public watch build until #2152 is resolved.

### Pair prompt

A timed sheet (`docs/timed-sheets.md`), `WatchPairTimedSheet`, shown from Home when a connected watch has Bitkit and
is reached directly, no watch is paired or being removed, and the phone has a wallet: "Pair Your Watch"
(`PairedWatchPrompt`), Pair (`PairedWatchPromptPair`) and Later (`PairedWatchPromptLater`). It is checked 2 s after
Home shows, and again 2 s after a watch with Bitkit connects or gets Bitkit while Home shows (the capability
listener in `WatchDataLayerTransport`, or the debug socket connecting), so a watch connected meanwhile gets its
prompt without a new Home visit. Pair opens the Watch sheet on a pairing with the watch the prompt offered
(`Sheet.Watch(pairNodeId)`), as its own Pair Watch does: the phone opens the watch's Pair screen, both show the
code, and a watch without a wallet is sent one only after both confirmations and the phone's PIN, as in The
ceremony. Nothing about the pairing is decided by the prompt, so it is never silent. Behind `SettingsStore.isWatchLinkEnabled`,
so not on mainnet unless Dev Settings turns the watch link on there.

When it shows again:

- **Once per watch.** Later or any other dismissal notes that watch's node id in the phone's link store
  (`WatchLinkStore`, in no backup); a watch noted there is never offered again. The last 10 watches are
  remembered. Pair does not note it: only a pairing that succeeds does, so one that fails, as on a phone without a
  PIN ("Set a PIN in Bitkit first, then pair your watch."), a timeout or a cancel, lets the prompt return on the
  next app start.
- **Once per request.** The sheet takes the prompt's request once: composed again, as after the activity was
  recreated, it starts no other pairing, and none while a watch is paired.
- **Not after a pairing.** A watch paired with this phone, from the prompt or from Settings, is noted too, so
  unpairing it does not bring the prompt back. Settings › General › Watch pairs it again.
- **Another watch** connected later gets its own prompt, once there is no paired watch.
- **After a wipe.** Wiping the phone's wallet (`WipeWalletUseCase`) forgets the watches noted, so the next wallet is
  offered to pair them again from the next app start (the queue dropped the sheet once it was presented). A watch
  that kept the earlier wallet then ends on "The watch holds a different wallet."
- **Once per app start at most**, as every timed sheet: the queue drops a sheet once it was presented.

### Unpair, erase and wipe

- **Unpair from the phone** unpairs the watch and erases its wallet: the phone's Watch sheet offers no unpair that
  leaves the wallet on the watch, so a watch handed on or lost does not keep a wallet the phone forgot. It asks first
  (`PairedWatchUnpair`, then the dialog's Unpair). The phone publishes "erase" and keeps that command stored until
  the watch acknowledges. A command that cannot be stored (a Data Layer write that fails) leaves the watch paired
  as before, with an error toast, so the Unpair can be tried again. The watch first writes the wipe's note to disk (`WalletRepo.noteEraseByPhone`), then acknowledges
  while its keys still exist, then runs the wallet's own wipe (`WalletRepo.eraseByPhone`), which leaves the Wallet
  removed notice and takes the pairing's record with the settings. From the note on, the wipe is finished when the
  app's process next starts at the latest, whatever starts it (`PhoneLinkRepo` runs `WalletRepo.recover` at its
  start when the note exists, so a message from the phone, the tile or a tap on the app all do), so the phone is
  never told "erased" about a wallet that stays. A note that cannot be
  written, or a watch that dies before it, acknowledges nothing: the command is still stored and is delivered
  again. A watch that dies between the note and the acknowledgement finishes the wipe at its next process start, which
  takes the link keys with it, so the phone is not told and keeps showing the erase as waiting until the user
  stops waiting. The command is authenticated by the link key and its counter: one from an earlier pairing does
  nothing. It is best effort, and the phone says so: a watch that never reconnects keeps its wallet. A pairing that an
  earlier build was unpairing without erasing is read without that pending command (`LinkDocs.kt`'s lenient
  removal), so the phone shows the watch as paired again, and its Unpair then erases it.
- **Stop waiting.** A removal the watch never acknowledged stays listed with "Stop Waiting", which drops the
  record and keys on the phone. The stored command stays, so a watch that returns later still reads it.
- **Unpair from the watch**, from the Phone row in its settings: it tells the phone and forgets it.
- **Removing the wallet on the watch** tells the phone first; the wipe then clears the record.
- **Wiping or replacing the wallet on the phone** (`WipeWalletUseCase`) tells the watch to unpair and forgets it.
  The watch is never erased by this: it holds its wallet in its own right.

### Screens

Phone: Settings › General has one row, Watch (`PairedWatchSettings`), after Hardware Wallets, with the paired
watch's name or "Not paired". It opens one bottom sheet (`WatchSheet`; its container's tag `PairedWatchSheet` has no
text, so `android layout` does not list it), in the app's sheet host
like Send and Receive, that holds the whole flow. The Pair prompt's Pair opens the same sheet already on a pairing
with the watch it offered, as if Pair Watch had been tapped:

- **Watch found.** One line about the connected watch (`PairedWatchStatus`): ready to pair, Bitkit missing on it,
  has Bitkit but is not reached directly ("Keep it nearby with Bluetooth on"), or none connected; and Pair Watch
  (`PairedWatchPair`), disabled unless a watch with Bitkit is nearby. Of several watches the one that can pair is
  named, then one that has Bitkit. Each opening looks from scratch, and while the sheet shows this state and the
  app is on screen it looks again every 3 s, so a watch that connects later shows up. One look runs at a time,
  and closing the sheet drops the one under way.
- **Code.** The six digits (`PairedWatchCode`), the warning that confirming sends the wallet
  (`PairedWatchSendsWallet`), Cancel and Pair (`PairedWatchCodeCancel`, `PairedWatchCodeConfirm`), and "Confirm
  the code on your watch" once the phone confirmed (`PairedWatchPairWaiting`).
- **Authenticate.** When confirming sends the wallet, the app's PIN pad or biometric prompt covers the sheet
  first. Leaving it, by its back arrow or the system Back, returns to the code with nothing sent and the pairing
  still running. It goes away by itself when the pairing ends under it.
- **Transfer and end.** "Sending your wallet…" (`PairedWatchPairSending`), then `PairedWatchPairDone` or one line
  (`PairedWatchPairError`), each with OK (`PairedWatchPairClose`), which returns to the watch's state, or
  closes the sheet when no watch is paired and new pairings are off. A phone without a PIN gets its line here: "Set a
  PIN in Bitkit first, then pair your watch."
- **Install.** A watch without Bitkit gets Install on Watch (`PairedWatchInstall`) instead of Pair.
- **Paired watch.** Its name (`PairedWatchName`), "holds your full wallet" (`PairedWatchFullWallet`), its key's
  verdict (`PairedWatchKeyLevel`), the settings state (`PairedWatchSettingsState`) and one button, Unpair
  (`PairedWatchUnpair`), which unpairs the watch and erases its wallet, behind a dialog that says so
  (`DialogConfirm`, `DialogCancel`); or a pending removal (`PairedWatchRemovePending`, `PairedWatchStopWaiting`).
  It shows the watch icon, as the unpaired sheet does; the key's verdict line says whether the watch's secure
  hardware was verified. A dialog stays open while the watch's reports rewrite its record, and closes when that
  watch is gone.

Closing the sheet cancels a pairing under way, at any step, except while the wallet is on its way to the watch:
that transfer is left to finish, so the two devices agree on how it ended, and the sheet shows it again when
reopened: still sending, the line that says why it failed, or the paired watch.

The phone's tags start with `PairedWatch` because the watch app's own start with `Watch`.

Where the sheet, the Pair prompt and the install prompt would show the 3D phone illustration, and on the paired
watch's sheet, they show the watch icon (`ic_watch`) instead, enlarged and centred in the illustration's place, in
Brand orange, all through `SheetIntroIcon`: no 3D watch illustration exists. The other steps keep their
illustrations (hourglass, keyring, transfer, check, cross).

Watch:

- **Onboarding** (`OnboardingScreen`): the Bitkit mark (`WatchOnboardingLogo`) and Restore
  (`WatchOnboardingRestore`), nothing else: pairing starts on the phone.
- **Pair** (`PairScreen`, `WatchPairScreen`): "Connecting…" (`WatchPairWaiting`) while it waits for the phone's
  hello, then the phone's name
  (`WatchPairPhone`), the code (`WatchPairCode`) and one `EdgeButton` that says "Match" (`WatchPairConfirm`), then
  the ring, then a check with "Paired" (`WatchPairDone`) or one line (`WatchPairError`). There is no cancel
  button: swiping the screen away cancels, at every step. The code and the button are hidden in ambient mode, and
  the code from screenshots in release builds. The pairing is cancelled when the screen closes or the app leaves
  the screen. A Pair screen opened while a cancelled pairing is still ending waits anew and never shows that one's code. The end of
  a failed pairing shows for 3 s; when the phone starts another pairing meanwhile, the screen stays and waits
  anew, so the phone's retry is answered. A request that comes while a pairing runs past the phone's hello never
  interrupts it; it is kept, and when that pairing fails or the phone aborts it the screen waits anew. It is
  dropped when the wearer swipes the pairing away or it pairs.
- **Pair is opened by the phone only.** Neither onboarding nor Settings has a button that starts a pairing: the Pair
  screen comes up when the phone's pair request arrives (The carrier, Opening the watch app), above onboarding or
  Home.
- **Settings** has a row only while paired: "Phone" with the phone's name (`WatchSettingsPaired`,
  `WatchSettingsPairedName`), whose tap asks "Unpair phone?" above one `EdgeButton` that
  says "Unpair" (`WatchPhoneUnpairConfirm`); swiping the dialog away cancels. An unpair that fails shows one line
  under the row (`WatchPhoneUnpairFailed`) while the phone stays paired; the line goes when the pairing changes.

### Checked where

- **Unit tests**, both roles in one process over an in-process carrier that drops, alters and replays
  (`:wearlink`): every step of the ceremony, every refusal, the attestation check against test certificate chains,
  replay and rollback of documents, unpair, erase and the settings push. `WatchLinkRepoTest` (phone) and
  `PhoneLinkRepoTest` (watch) run each app's repository against the other role.
- **Two emulators** over the debug socket: the journeys named in `journeys/wear/README.md`.
- **Driven on the two emulators** (API 36 phone, API 37 watch, debug socket, 2026-11-28): pairing by proof with the
  same code on both screens, the settings push arriving on the watch, erase from the phone ending on Wallet removed
  with the seed file gone, a watch without a wallet receiving the phone's through the watch's real Keystore
  agreement key (unattested there, so the debug-only path) and opening Home, cancel on the watch, unpair from the
  phone and from the watch, and the phone's sheet through each of those. PlayStore-less emulators make no Google
  attestation, so the verified path and the release-build refusal were not run.
- **Not checked without physical devices:** the Data Layer carrier itself, discovery by capability and `isNearby`,
  the remote launch of the Pair screen, delivery to a closed app and a locked watch, the Keystore's agreement key
  and its attestation on real hardware, and so the whole release-build seed transfer. These are manual tests.

### Known gaps

- Key attestation revocation needs the internet on the phone: without it a release build sends no wallet. The
  list is Google's alone; a leaked key Google has not listed yet still passes.
- A watch that dies between noting an erase and acknowledging it erases at its next launch without telling the
  phone, which shows the erase as waiting until the user stops waiting.
- An abort tells the other side why in clear, and nothing authenticates it: a relay can end a ceremony or change
  the line shown, and nothing else.
- When the watch stored the seed and its answer is lost, the phone reports a failure while the watch holds the
  wallet. Pairing again then succeeds by proof.
- The phone publishes its settings to the watch; the wearer's own unit swap still lasts only until the phone's
  setting changes, as for the import.
- The shared guards hold only while the two reach each other: what one device did while apart reaches the other on
  reconnect (Shared guards). A send started on both within the moment it takes a document to cross is refused by
  neither, and neither is one started more than 5 minutes after the other's that Spark never listed; Spark's shared
  idempotency key for an invoice still pays it once.
- The install prompt opens a Play listing that has no watch build until #2152 is resolved.
- A watch that never receives the phone's `bitkitwear://pair` link, as when Wear OS ignores the remote launch,
  cannot be paired: it has no button of its own to open the Pair screen any more. The phone's pairing then ends
  with a timeout, and Pair Watch tries again. Manual test 2b checks the remote launch on a closed app.

## Seed storage

The watch holds the full recovery phrase and passphrase, because Breez needs them to open the wallet.

- **Key.** An AES-256-GCM key in AndroidKeyStore wraps the seed. It is created in StrongBox when the watch has one
  and in the trusted execution environment otherwise, and the log names which. When StrongBox fails to make the key
  for any reason, the app deletes what it left and makes the key in the trusted execution environment. A new key is
  created for every restore.
- **No software keys.** A release build stores a seed only under a key that the Keystore reports as StrongBox or
  trusted execution environment. Any other key is deleted, nothing is stored and the restore ends with the one
  line "No secure hardware" (`RestoreError`). Debug builds are exempt, because the emulators report software; a
  release build therefore cannot restore a wallet on an emulator.
- **One seed at a time.** Saving refuses while a seed is stored, so a restore can never destroy the key of a seed
  that is still there. The wallet is removed first, which is the only way to a second restore.
- **Screen lock trade-off.** Without a screen lock, anyone holding the watch can spend. With one, the key only works
  while the watch is unlocked.
- **How that is applied.** Wear OS does not require a screen lock from third-party apps, so the watch app does not
  either. When the watch has a screen lock at the moment of the restore, the key is created with the
  unlocked-device requirement; without one it is created without it. The key is not bound to user authentication:
  watches have no biometric prompt and the wearer unlocks once when putting the watch on. A wearer who adds a screen
  lock after restoring keeps the old key without the requirement until they remove and restore the wallet.
- **Ciphertext.** One file in the app's no-backup directory: a format version, the IV and the ciphertext with its tag,
  bound to its purpose by associated data. It is written to a temporary file, synced, renamed over the seed file,
  and the directory is synced, so a power cut leaves either no seed or the whole one. Backups and device transfer
  are off for the whole app as well.
- **Key loss.** When the key is certainly gone, the seed can never be read again. The app then wipes the wallet
  (see Wipe) and shows Wallet removed once. See Key loss or a passing error below for what counts.
- **Removing the screen lock.** Before Android 15, removing the screen lock deletes every key that requires an
  unlocked device, so on Wear OS 5 (API 34) a wallet restored with a screen lock set is lost when the wearer removes
  the lock: the next launch finds the key gone, wipes the wallet and shows Wallet removed. This is expected key
  loss, not a fault; the wearer restores again from the recovery phrase. From Android 15 the key survives, as on
  the API 37 emulator, where removing the screen lock leaves the wallet usable.
- **Locking.** On a watch with a screen lock the app disconnects Spark when the watch locks and reconnects after the
  unlock while the app is on screen. The system does not announce every lock, so the app reads the lock state when the
  screen turns off, a few seconds later, whenever the app comes on screen and whenever its window regains focus. A
  lock that happens while the screen is already off is noticed at the next of these moments. A lock that lands while
  the wallet is starting wins: the start ends locked and disconnected, never ready. The wallet reads locked from
  before that disconnect starts, as a pause stops it being ready before its own, so nothing is priced or sent on a
  wallet that is going away while Spark takes its seconds to disconnect, and it is marked locked again once the
  disconnect is over: a start that an unlock began meanwhile, which found Spark still connected, is not left
  ready on a disconnected wallet, and the unlock then starts the wallet fresh.
- **Plaintext in memory.** The store encodes and decrypts through byte arrays that it zeroes after use. The phrase
  and passphrase themselves are JVM strings, which Compose text input, bitkit-core and Breez all require; they cannot
  be zeroed and live until garbage collection. The restore screens keep the words only in their view model, never in
  saved instance state, and drop them when the wallet is saved, the flow is left or the app leaves the screen.
- **Logging.** The app logs to logcat under the tag `BitkitWear`; debug builds also write each process's log to
  `files/logs/` (the newest five files), as the phone does. Nothing logs the phrase or passphrase; the seed,
  restore state and word entry types print as redacted. A release build logs only the class of an error, never its
  message: the Keystore, Breez and bitkit-core write those messages, and the app cannot vouch for what they hold.
- **Wipe.** Remove wallet, and a lost key, run one wipe that the screen which asked for it cannot cancel. It writes
  a note that a wipe is under way, deletes the seed (key, then ciphertext), deletes the Spark storage, and last
  clears the settings and then the note. The seed goes first, so whatever happens next the wallet can no
  longer be opened. Every step after the note runs even when an earlier one fails. When a step fails or the process
  dies, the note stays, and the next launch finishes the wipe before it picks the first screen; a wallet start
  finishes it too, and connects nothing while it cannot. When the launch cannot finish it, the start error shows
  with a retry and no wallet opens. A launch, and every restore, also deletes what no stored seed owns: Spark
  storage, a seed key and a half-written seed file.
  - The note is an empty file, `wipe.pending`, beside the seed in the no-backup directory; the file existing is the
    note. It and its directory are synced to disk, and a new note that cannot be synced is deleted again when
    possible, so a note that failed to be written does not start a wipe. It is not in the settings file, which is
    reset when it cannot be read: a reset neither loses a wipe under way nor starts one.
  - The wallet counts as wiped once the seed file and the Spark storage are gone. A seed key that cannot be
    deleted, after a second try, does not fail the wipe: without its ciphertext it protects nothing, and each launch
    without a wallet tries the delete again. A Spark instance that cannot be disconnected, after a second try, fails
    the wipe before its storage is deleted: the storage is never deleted under a live instance, the note stays, and
    the wipe is finished later as after any failed step.
  - The note is written twice at most. When it still cannot be written, Remove wallet fails and deletes nothing, so
    a removal the wearer asked for can never be left half done without a note to finish it. A lost-key wipe goes on
    without the note: its seed is unreadable either way.
  - A settings file that cannot be read is replaced by an empty one, so it never blocks a launch or a removal. The
    removed notice of a lost-key wipe lives there and can be lost that way; the wipe itself cannot.
  - While a wipe runs nothing connects to Spark. A wallet start takes a token before it reads the seed; no token is
    handed out during a wipe, and a token stops being valid when a wipe begins and again when it ends. So a start
    begun before or during a wipe is refused, and a balance that arrives is dropped. The token is checked again once
    Spark is built: an instance built while a wipe began is disconnected and never used. When it cannot be
    disconnected, the app keeps hold of it, so the wipe fails before its storage is deleted.

### Key loss or a passing error

Deleting the wallet for a Keystore error that would have passed loses the wearer's access until they restore, so the
app only treats the key as lost in the cases the platform reports for a key that is gone. They were read from the
AOSP sources of `android.security.keystore2` and `android.security.KeyStoreException` for Android 14
(`android14-release`, API 34), 15 (the API 35 SDK sources), 16 (`android16-release`, API 36) and `main` on
2026-11-27; the code quoted here is the same in all four.

- `AndroidKeyStoreSpi.engineContainsAlias` returns false for every Keystore error, not only for a missing key
  (`getKeyMetadata` logs any other error and returns null). The app therefore never asks whether the key exists.
- `AndroidKeyStoreSpi.engineGetKey` returns null only for the response code `KEY_NOT_FOUND`. Every other error is an
  `UnrecoverableKeyException` whose cause is the `KeyStoreException`
  (`AndroidKeyStoreProvider.loadAndroidKeyStoreKeyFromKeystore`, "Failed to obtain information about key").
- Starting a cipher operation maps `KEY_NOT_FOUND` and `KEY_PERMANENTLY_INVALIDATED` to
  `KeyPermanentlyInvalidatedException`, a locked or uninitialized Keystore to `UserNotAuthenticatedException`, and
  every other error to a plain `InvalidKeyException` (`KeyStoreCryptoOperationUtils.getInvalidKeyException`).
- `KeyStoreException.getNumericErrorCode` gives `ERROR_KEY_DOES_NOT_EXIST` for `KEY_NOT_FOUND` and
  `KEY_PERMANENTLY_INVALIDATED` only, and `isTransientFailure` is false for both.

So the key counts as lost when reading it returns null, when an operation throws
`KeyPermanentlyInvalidatedException`, or when an `UnrecoverableKeyException` is caused by a `KeyStoreException`
with `ERROR_KEY_DOES_NOT_EXIST` that is not transient. An `UnrecoverableKeyException` with any other cause or with
none, a transient failure, a system or KeyMint error and a corrupted key blob all show the error with its retry and
delete nothing. A lock always wins: an error that names the lock, or a lost-looking key while the watch is locked,
is the locked state. Before reporting a lost key the store waits half a second and reads the key a second time, and
only two matching verdicts wipe the wallet. One case is left to the retry on purpose: `engineGetKey` turns a permanently invalidated
key into an `UnrecoverableKeyException` without a cause, which cannot be told from other errors. The seed key is not
bound to user authentication, so the platform has no reason to invalidate it that way; Remove wallet in Settings
still works if it ever happens.

## Restoring with a recovery phrase

Onboarding's Restore leads to the length choice (12 or 24 words), then one screen per word, the checksum check, the
optional passphrase and Home. A watch on onboarding can also receive the wallet from the phone instead: the phone
starts the pairing and opens the watch's Pair screen above onboarding (see Pairing).

- The length is one control: tapping 12 or 24 starts typing.
- Each word screen shows the progress, such as 3/12, and a text field. After two letters up to six wordlist words
  that start with them appear below as chips; a tap accepts one, and the rotary input scrolls the screen. Next, or Done on the keyboard, accepts a typed
  word that is in the wordlist. Each word is its own back stack entry, so swiping back returns to the previous word
  with its text in place.
- The phrase is never on screen as a whole, only the word being typed.
- In ambient mode the word and passphrase screens show an empty screen (`RestoreHidden`) instead of the field and
  the chips, so nothing typed stays on a dimmed watch. Waking the watch brings the screen back as it was.
- The words live only in memory. When the system recreates the app's process during the restore, they are gone, and
  the word and passphrase screens return to the length choice instead of showing an empty screen.
- After the last word the checksum is checked. A failure shows an error icon, Invalid phrase and Review, which walks
  through the words again from the first.
- The passphrase step continues without one by default; a small key button adds one. A typed passphrase is used
  exactly as typed. It holds at most 256 characters: typing past that is refused with Too long
  (`RestorePassphraseTooLong`), never cut short without a word.
- Leaving the app during the restore drops the words and the passphrase and returns to the length choice, so
  nothing typed lingers in memory behind another app. The drop follows the process lifecycle
  (`ProcessLifecycleOwner`), which reports the app off screen about 0.7 s after its last activity stopped. Only a
  save already under way finishes; when it fails behind another app, the words are dropped then. Ambient mode keeps
  the app on screen and the words with it.
- While the wallet is saved, the passphrase screen cannot be left by a swipe or the back button, so the wearer
  never lands on an earlier screen with a wallet stored behind it. Onboarding checks for a stored wallet each time
  it comes on screen and opens Home when there is one, as after a save that finished while the wearer was away.
- The word and passphrase screens set `FLAG_SECURE` while shown, in release builds only, as the phone's
  `BlockScreenshots` does. Screenshots and screen recordings of them come out black there; debug builds capture
  them, so journeys can screenshot them, and never with a recovery phrase on screen.
- The text fields ask the keyboard for plain text without suggestions, personalized learning or dictation. A keyboard
  may ignore these hints: the Wear OS keyboard on the API 37 emulator still shows its own dictionary strip and
  microphone key. A password input type would silence it, but Wear OS apps must not show password fields (lint
  `WearPasswordInput`, rule WO-P6).

Play review: Wear quality rule WO-P6 bans username and password entry on the watch. A recovery phrase is not an account
credential, but the word and passphrase screens need a Play pre-review before the watch app is published.

### Driving the restore over adb

The Wear OS keyboard swallows hardware key events while it is open, so close it before typing.

1. Tap `WatchOnboardingRestore`, then `RestoreWords12` or `RestoreWords24`. The first word opens with the keyboard up.
2. For each word: send the Back key to close the keyboard, type the word with adb's text input, then send the Enter
   key. A full wordlist word moves on; a prefix leaves the suggestions to tap, tagged by position from `RestoreSuggestion-0` so that no tag
   names a word.
3. `RestoreProgress` shows the position, such as 3/12. `RestoreChecksumError` with `RestoreChecksumReview` appears
   when the checksum fails; on review, `RestoreNext` keeps a word.
4. Tap `RestorePassphraseSkip`, or `RestorePassphraseAdd`, type into `RestorePassphraseInput` the same way and tap
   `RestorePassphraseConfirm`. `RestoreSaving` (holding `BezelLoading`) shows while the wallet is saved,
   `RestoreError` when saving failed ("Couldn't save wallet", or "No secure hardware" in a release build on a
   watch without a hardware Keystore).
5. Home shows `BezelLoading` with `WatchHomeBalancePending` until the first sync, then `WatchHomeBalance`. Swipe
   left (`adb shell input swipe 400 227 60 227`) for Settings.

## Build and install

- `just wear-install` builds the dev debug app and installs it on `ANDROID_SERIAL`, or on the first connected watch.
  It refuses a device that is not a watch.
- `just wear-run` installs and launches it; `just wear-run logs` then streams its logcat.
- `./gradlew :wear:assembleDevDebug` writes the split APKs to `wear/build/outputs/apk/dev/debug/`.
- A bad local `BREEZ_API_KEY` stops only the `:app` build: the key is checked when a build reads it, and `:wear`
  never does.
- `just compile`, `just test` and `just lint` run on both modules. `just build`, `just install` and `just run` stay
  on the phone app. An unqualified Gradle install task, such as `./gradlew installDevDebug`, would install both apps on
  one device, where the watch app replaces the phone app: always name the module (`:app:` or `:wear:`).

## Local Spark on the watch

The watch reads the local fixture under the same conditions as the phone: a debug, regtest, local-E2E build
(`E2E=true`, `E2E_BACKEND` left at `local`).

1. Run `./spark up` in a bitkit-docker checkout on `main`.
2. Build the watch app with `E2E=true`, `SPARK_LOCAL_CONFIG_B64` set to the output of `../bitkit-docker/spark config
   --base64`, and `SPARK_LOCAL_CHAIN_URL=http://127.0.0.1:23090/api`, then install it with `just wear-install`.
3. Forward the Spark operator and chain ports to the watch with `adb reverse` for ports 23535, 23536, 23537, 23049 and
   23090, using the watch's serial. The watch needs no Electrum port: it runs no LDK node.

The [spark-regtest](../.claude/plugins/spark-regtest/skills/spark-regtest/SKILL.md) skill has the details of the
stack and of funding it. Without these settings, a dev build connects to Lightspark's hosted regtest.

## Spike results

Measured on the emulator (Wear OS 7, API 37, 454×454 round, x86_64) unless noted, on 2026-11-27.

| Measure | Result | How |
|---|---|---|
| Debug APK size, `arm64-v8a` split | 116.8 MB: `libbitkitcore.so` 47.5 MB, `libbreez_sdk_spark_bindings.so` 11.3 MB (both stripped; Breez is 46.0 MB unstripped), `libjnidispatch.so` 0.2 MB, unminified dex about 54 MB | `:wear:assembleDevDebug`, AGP 9.3 with its default NDK 28.2.13676358 |
| Release APK size, `arm64-v8a` split | 64.6 MB with R8 (dex 4.2 MB, `resources.arsc` 0.2 MB, the same native libraries); about 31.8 MB gzipped | `:wear:assembleDevRelease`, signed locally with the debug key |
| Release AAB | The bundle file is 77.6 MB with both ARM ABIs and their debug symbols. Its arm64 payload is 63.5 MB before Play compresses it: the native libraries 59.0 MB, dex 4.3 MB, resources 0.3 MB. The download size Play reports is not measured | `:wear:bundleTnetRelease`; the download size needs Play Console or `bundletool get-size total` |
| Memory after Spark sync (PSS) | 130 MB (RSS 272 MB), debug build | `dumpsys meminfo to.bitkit.dev` on Home after the first sync |
| First sync time after restore | 214 s (3 min 34 s) against Lightspark's hosted regtest; an earlier run took 204 s. Later syncs take 7–10 s. Connecting takes under 1 s. `WalletRepo` gives up after 30 s connecting or 5 minutes syncing and shows the retry | `Synced wallet in` in logcat. Not measured over a phone's Bluetooth proxy, which needs a physical watch |
| Cold start to Home | 1.37 s release (API 37), 1.77 s debug (API 34) | `am start -W` |

## Open questions

- Typing a recovery phrase on the watch and Play's WO-P6 rule: confirm with a Play pre-review.
- StrongBox and wrist-detection lock behaviour on real watches, and whether they announce a lock that happens with
  the screen off.
- Re-wrapping the seed under an unlocked-device key when the wearer adds a screen lock after restoring.
- bitkit-core costs the watch 47.5 MB per ABI for BIP39 alone; `Bip39` keeps a later swap to one file.
- Whether the watch's count of the day's QuickPay payments should be shared with the phone's before pairing
  exists.
- Whether Wear OS watches read NFC tags and dispatch them with the screen on, which Pay by tap counts on: see NFC ›
  Open questions.
- Pairing on physical devices: whether `isNearby` excludes a cloud-routed node, whether a Wear OS Keystore makes an
  attested key-agreement key in StrongBox or only in the TEE, how long a Data Layer state document waits for a watch
  that is away, and whether the listener service is started on a locked watch.
- Whether the phone should keep more than one paired watch.
- Whether bitkit-ios writes all three QuickPay keys into its settings backup: the watch needs all three and leaves
  QuickPay off when one is missing.
