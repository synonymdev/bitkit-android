# Timed Sheets

Timed sheets are opportunistic prompts shown from the wallet surface when a feature-specific condition is met. They are separate from the full-screen settings intro routes, even when both presentations reuse the same visual content.

The manager checks sheets two seconds after the home screen resumes and cancels a pending check when the home screen pauses. A Wear OS watch with Bitkit that connects while Home shows starts the same check (Watch Pair below). It shows at most one eligible sheet per check, using this priority order:

1. App update
2. USDT
3. Backup
4. Notifications
5. QuickPay
6. High balance
7. Watch pair
8. Watch install

A busy sheet host leaves prompts queued for a later Home visit. While an unseen, undecided USDT intro has not yet been presented in this app session, becoming idle on Home also retries the queue after the same two-second delay. Once the intro is presented, closing sheets does not advance other timed prompts. Eligibility checks that finish after leaving Home or opening another flow cannot open a sheet.

The selected sheet is removed from the queue when it is presented. It is registered again when the app creates a new manager instance. Dismissal releases the active sheet before calling its `onDismissed()` handler.

## USDT

The USDT intro requires a USDT-capable build, an undecided USDT preference, and no recorded intro appearance. The visible intro records `hasSeenUsdtIntro`; selection by the queue does not. Dismissing an intro that appeared does not repeat it on relaunch. Enable and No Thanks choices also prevent the automatic prompt from returning.

Older settings without a seen flag remain eligible when undecided, including after an in-place upgrade. An undecided user who dismissed an older intro may see it once more because older builds did not record appearance. USDT can still be enabled later from Settings → General → Payments → USDT (Tether). Release regtest builds intentionally omit both the intro and setting.

## App Update

The App Update sheet is eligible when the installed build is at least `platforms.android.minimumSupportedBuild` and below `platforms.android.buildNumber` in the shared v2 manifest. A build below the minimum gets the blocking update screen at startup.

- `Cancel` dismisses the sheet. No persisted dismissal state is written.
- `Update` opens the app's Play Store page.

After dismissal, the sheet can be considered again after the app creates a new timed-sheet manager and the release remains newer than the installed build.

## QuickPay

QuickPay has two intro presentations:

- Full-screen settings intro: opened from navigation routes such as the QuickPay suggestion. It shows a single `Continue` button. Pressing it marks `quickPayIntroSeen = true` and navigates to QuickPay settings.
- Timed sheet intro: opened by `QuickPayTimedSheet` when the intro has not been seen, QuickPay is not enabled, and the wallet has Lightning balance. It shows `Later` and `Learn More`.

For the timed sheet:

- `Later` marks `quickPayIntroSeen = true` and dismisses the timed sheet. The timed sheet dismissal path also writes the same value, so the sheet will not be shown again through normal app flow.
- `Learn More` marks `quickPayIntroSeen = true`, dismisses the timed sheet, and navigates to QuickPay settings. The dismissal path also writes the same value.

Once `quickPayIntroSeen = true`, `QuickPayTimedSheet.shouldShow()` returns false. The intro can appear again only if persisted settings are reset or restored with `quickPayIntroSeen = false`.

## Backup

Backup uses a snooze model instead of a permanent seen flag:

- The timed sheet is eligible when the backup is not verified, the wallet has a balance, and the last ignored timestamp is older than one day.
- `Later` dismisses the timed sheet. The timed sheet dismissal path records `backupWarningIgnoredMillis`.
- A generic timed sheet dismissal also records `backupWarningIgnoredMillis`.
- `Continue` starts the backup flow and does not immediately mark the prompt as ignored. Closing the timed backup flow through its dismissal callback records `backupWarningIgnoredMillis`.

After the one-day ask interval passes, the Backup timed sheet can appear again if the backup is still unverified and the wallet still has a balance.

## Notifications

The Notifications timed sheet is eligible when notification permission has not been granted, the wallet has at least one Paykit subscription, and `notificationsIgnoredMillis` is older than one week.

- `Later` marks the notifications intro as seen and dismisses the sheet. Dismissal records `notificationsIgnoredMillis`.
- `Enable` marks the intro as seen, dismisses the sheet, records `notificationsIgnoredMillis`, and requests notification permission.
- A generic timed sheet dismissal records `notificationsIgnoredMillis` without marking the intro as seen.

After the one-week ask interval passes, the timed sheet can appear again if notification permission is still not granted and the wallet still has a Paykit subscription. The full-screen settings intro is a separate route with only an enable action.

## High Balance

The High Balance sheet is eligible when the wallet balance converts to more than USD 500, fewer than three warnings have been dismissed while above the threshold, and `balanceWarningIgnoredMillis` is older than one day.

- `Understood` dismisses the sheet.
- `Learn More` opens the configured bitcoin-storage information URL and dismisses the sheet.
- Any dismissal increments `balanceWarningTimes` and records `balanceWarningIgnoredMillis`.

The sheet can appear at most three times while the balance remains above the threshold, with at least one day between appearances. A balance at or below the threshold resets `balanceWarningTimes` to zero.

## Watch Pair

The Watch Pair sheet (`WatchPairSheet`, tag `PairedWatchPrompt`) is eligible while the watch link is enabled (`SettingsStore.isWatchLinkEnabled`, off on mainnet unless Dev Settings turns it on), the phone holds a wallet, no watch is paired or being removed, and a Wear OS watch connected to the phone has Bitkit, is reached directly and was neither offered before nor paired with this phone (`WatchLinkRepo.watchToOfferPairing`).

- `Pair` (`PairedWatchPromptPair`) opens the Watch sheet (`Sheet.Watch(pairNodeId)`) on a pairing with the watch the sheet offered, as Pair Watch there does: the watch's Pair screen opens, both devices show the code, and a watch without a wallet is sent one only after both confirmations and the phone's PIN.
- `Later` (`PairedWatchPromptLater`) dismisses the sheet.
- `Later` or any other dismissal notes the watch's node id in the phone's link store, so the sheet shows once per watch. `Pair` does not: only a successful pairing notes the watch, so a pairing that fails (no PIN, a timeout, a cancel) lets the sheet return on the next app start, and unpairing a paired watch does not bring it back. Wiping the phone's wallet forgets the noted watches. Another watch can still get its own sheet. While new pairings are allowed, the Watch sheet in Settings › General › Watch always offers Pair Watch.

See `docs/wear.md`, Pairing › Pair prompt.

## Watch Install

The Watch Install sheet (`WatchInstallSheet`) is eligible while the watch link is enabled (`SettingsStore.isWatchLinkEnabled`, off on mainnet unless Dev Settings turns it on), the phone holds a wallet, `watchInstallPromptSeen` is false, and a Wear OS watch connected to the phone has no Bitkit (`WatchLinkRepo.watchWithoutApp`).

- `Install` opens Bitkit's Play listing on that watch (`market://details?id=<application id>` through `RemoteActivityHelper`), shows the toast "Continue on your watch." and dismisses the sheet. When the watch is gone or the listing cannot be opened, it shows the "not reachable" error toast and the sheet stays, not marked seen.
- `Later` dismisses the sheet.
- Any dismissal records `watchInstallPromptSeen = true`, so the sheet shows once. The Watch sheet in Settings › General › Watch still offers Install on Watch for such a watch.

See `docs/wear.md`, Pairing › Install prompt.
