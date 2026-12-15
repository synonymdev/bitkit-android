# Journeys

A journey is an XML-specified walkthrough of app behaviour, evaluated by an agent driving a running
emulator or device. They are developer-assistance specs: they give an agent a reliable route through
a flow so it can reproduce a bug, check a change by hand, or show you what a screen does today.

**Journeys are the QA contract for a PR.** A PR with a user-visible change adds or updates the
journeys that prove it and lists them in its body, and reviewers drive the listed journeys on a
device instead of reading a prose walkthrough.

**A journey is not the source of truth.** The `android` CLI ships its own journey documentation
(`references/journeys.md` in the `android-cli` skill) which says the opposite — "the journey XML is
the source of truth; if the app disagrees with the journey, the app has failed". That rule does not
apply here. A journey that no longer matches the app is most likely **stale**: the corpus is
maintained by hand alongside two codebases and drifts. Say what you found, update the journey, and
escalate only once you have separately confirmed the app is wrong. Never quietly rewrite a journey
to describe a behaviour you have not checked — that swaps one wrong description for another.

The one exception: if the app crashes, exits or freezes, evaluation stops there, and that *is* worth
escalating.

## Format

```xml
<journey name="short lowercase name">
  <description>What this proves, and the preconditions needed to prove it.</description>
  <actions>
    <action>Tap the Spending balance card on the home screen</action>
    <action>Verify the spending amount screen (tag "SpendingAmount") is visible</action>
  </actions>
</journey>
```

- Evaluate `<action>` elements in order, and report each one. An action that does not hold is worth
  reporting as-is — it may be a stale step as easily as a real problem.
- An action beginning with "check" or "verify" is an expectation about the **current** screen —
  inspect it, do not scroll or interact to satisfy it.
- An action that specifies several interactions is split into sub-actions and evaluated individually.
- An action may also name a shell command to run (`adb shell am start …`); run it as written.
- If an interaction cannot be performed as written, say so and stop rather than improvising a route
  around it — the point is to find out where the written route stopped matching the app.

## Running a journey

Drive the device with the `android` CLI (see the Agent CLI section in `AGENTS.md`):

```bash
android emulator list                  # AVD names; `start` requires one, it has no default
android emulator start Pixel_9         # or `android run` against a connected device
android layout --pretty                # flat JSON of on-screen elements
android layout --diff                  # only what changed, to keep context small
android screen capture -o shot.png     # secondary; use when layout hits a WebView or animation
adb shell input tap <x> <y>            # tap an element's `center`
```

`android layout` reports each element's `resource-id`, `text`, `content-desc`, `interactions`,
`bounds` and `center`. Compose `testTag`s land in `resource-id`, which is what the journeys assert
on. **The JSON keys are hyphenated, not camelCase** — the skill's `references/interact.md` documents
`resourceId` and `contentDesc`, and a runner filtering on those finds nothing.

Prefer `android layout` over screenshots: it names elements by their test tag, and full-resolution
screenshots can exceed image size limits.

**Not everything on screen reaches `android layout`.** Verified while running these journeys:

- **Toasts never appear.** The "Insufficient balance" warning the amount journeys assert on is
  visible only in a screenshot. Capture one immediately after the rejected keypress — the toast
  lasts about 1.5s.
- **Widget gallery tiles carry no text.** The Add Widget sheet lists `WidgetListItem-price`,
  `WidgetListItem-weather` and so on with empty `text`, so "verify Bitcoin Price and Bitcoin Weather
  are visible" needs a screenshot. Assert the identifier instead where the journey allows it.
- **Exposure is not stable between dumps.** `HeaderMenu` and `ProfileButton` were absent from one
  home-screen dump and present in the next, with no navigation in between. If an element a journey
  names is missing, dump again before concluding it is gone, then fall back to
  `android screen capture --annotate` and `android screen resolve` to tap it by coordinate.

**Do not type long strings.** `adb shell input text` silently drops characters — it lost 54 of a
397-character invoice in testing — and `adb shell cmd clipboard` is not implemented on the emulator
image. Hand an address or invoice to the app as a URI instead, which also skips the recipient screen:

```bash
adb shell am start -a android.intent.action.VIEW -d "lightning:<invoice>" to.bitkit.dev
```

`am` echoes the intent back with the data redacted — `dat=bitcoin:` with nothing after the scheme.
That is `Uri.toSafeString()` hiding the rest, not a truncated argument; the full URI is delivered.
To confirm the app received it, read the app log rather than the `am` output: a good delivery logs
`Received deeplink`, `Queuing 'deeplink' scan` and `Starting scan from 'deeplink'`, and an invalid
address then fails with `Failed to decode scan data`.

For short strings that must be typed, enter digit groups and separators separately and verify after —
dotted strings such as host IPs are where the dropping shows up first.

## Backend preconditions

In a build with USDT configured, resolve the introductory USDT sheet by enabling or declining it before starting an unrelated journey. The choice persists; a fresh undecided wallet can show the sheet after Home appears. USDT journeys state whether they require opt-in.

The dev flavor targets the **staging regtest** backend (`Env.kt` points regtest at
`*.stag0.blocktank.to`), so most journeys need nothing running locally beyond the app. Fund and mine
through the `lsp` helper at the repo root, which talks to the same staging LSP:

```bash
./lsp POST /regtest/chain/deposit '{"address":"<savings addr>","amountSat":100000}'
./lsp POST /regtest/chain/mine '{"count":3}'
```

`deposit` prints the funding txid; **`mine` prints nothing on success** and signals only through its
exit status, so an empty response there is not a failure. Give the wallet ~20s to sync.

Fund a wallet before any amount journey — with a zero balance the caps fall back to the global
maximum and the journeys pass for the wrong reason. Per-suite preconditions (Trezor emulator, Pubky
fixtures, push notifications) live in each suite's README.

## Capabilities

This table is the authority for what the journey environment provides: a step it covers belongs in a
journey, and a step it does not is a manual test in the PR body naming the missing capability.

It changes when the environment gains or loses a capability, not when a journey is added, so adding
a journey does not touch this file. `ls journeys/` is the suite list and each suite's README is its
own documentation; nothing here restates them. A listing kept here would have to be edited by every
journey PR, which is what made this file conflict on every merge.

| Capability | Provided by |
| --- | --- |
| USDT wallet navigation without funding | an onboarded build with USDT configured; wallet syncing remains silent while offline; payment-action errors remain available — [USDT QA](../docs/usdt-qa.md) |
| Controlled USDT quotes, provider history, funded submission and recovery | an explicitly configured local USDT gateway/RPC/bundler fixture with owned test accounts and funds; absent from the standard journey environment. Report these steps as blocked unless that setup and transfer authorization are supplied — [USDT QA](../docs/usdt-qa.md) |
| On-chain funds and blocks on regtest | `./lsp` deposit and mine against the staging LSP — [Backend preconditions](#backend-preconditions) |
| Several separate on-chain UTXOs to choose between | three or more `./lsp` deposits, each mined, so manual coin selection has inputs to list — [Backend preconditions](#backend-preconditions) |
| Lightning channels | Manual Setup to the staging LSP node, which the dev flavor targets, or to bitkit-docker's LND with an `E2E=true` build (the `manual-channel` plugin) — [Backend preconditions](#backend-preconditions) |
| A private inbound Lightning channel, receipt and amountless invoice from local LND | The pinned local-regtest [Send2 fixture](amount-limits/README.md#spending-immediately-after-a-lightning-receipt) starts Bitcoin, Electrum and LND and funds the Android wallet over that channel. |
| A hardware wallet to pair, watch and sign with | the deterministic Trezor emulator from `bitkit-docker` over the Bridge transport, with the USB attach intent injected by `adb`; USB enumeration, permission grants, the OS picker and BLE are not simulated — [hardware-wallet](hardware-wallet/README.md) |
| A Jade to pair, unlock, verify and sign with | the Jade emulator from `bitkit-docker` (`./scripts/jade-emulator`) over serial over TCP; `press`, `pin` and `passphrase` drive its buttons, PIN pad and passphrase keyboard, and its recipes reach each `hardware__jade_*` error the app can show; Bluetooth, USB and the camera (QR mode) are not covered — [hardware-wallet](hardware-wallet/README.md) |
| An incoming Payment Request from a linked issuer | the fixture issuer, saved as a contact and linked as identities — [payment-requests](payment-requests/README.md) |
| Two linked Bitkit wallets for a subscription lifecycle | a second Bitkit instance linked to the first, so a proposal can be reviewed and accepted — [subscriptions](subscriptions) |
| A Pubky identity and a two-wallet marketplace purchase | the integration fixture runtime: Pubky testnet, Paykit Server, regtest bitcoind and Fulcrum — [pubky-marketplace](pubky-marketplace/README.md) |
| LNURL pay, withdraw, channel and auth, and Lightning Addresses | the `bitkit-docker` `lnurl-server` on local regtest, with the app started by `just run docker`, which builds with `E2E=true` and forwards its ports over `adb reverse`; it issues memo invoices, so a check that needs a description-hash invoice needs another endpoint — [lnurl](lnurl) |
| Spark connected (App Status Spark row, spending through Spark) | a dev build, which connects Spark to its hosted regtest with no key (the transfer also needs `ESPLORA_URL` from `scripts/spark-regtest-esplora.py`), or bitkit-docker's local `./spark` stack, built and forwarded as [spark-regtest](../.claude/plugins/spark-regtest/skills/spark-regtest/SKILL.md) says — [app status](settings/app-status-spark-row.xml), [transfer](transfer/spark-transfer-to-spending.xml) |
| The Lightning node held down while Spark connects | an onboarded dev build that has opened Receive once with the node running, so an address is cached; then force-stop the app and set `electrumServer` in `files/datastore/settings.json` to `tcp://127.0.0.1:1` through `adb shell run-as to.bitkit.dev`, so the next launch's node start fails while Spark connects to its hosted regtest. Restore the server the same way afterwards — [receive](receive/receive-spark-invoice-without-node.xml) |
| Deep links, addresses and invoices handed to the app | `adb shell am start -a android.intent.action.VIEW -d "<uri>"`; `bitkit://` screen and sheet routes sit behind the dev-mode gate — [Running a journey](#running-a-journey), [deeplinks](deeplinks) |
| A watch to run the Wear OS app on | a Wear OS watch emulator (`Wear_Large_Round_API37`, `Wear_Small_Round_API34`), or a physical watch over Wi-Fi debugging — [wear](wear/README.md) |
| Watch gestures: pager swipes, swipe-to-dismiss, rotary crown, ambient mode | `adb shell input swipe`, `adb shell input rotaryencoder scroll --axis SCROLL,<n>` and `KEYCODE_SLEEP`/`KEYCODE_WAKEUP` on the emulator; the real crown, bezel and wrist on a physical watch — [wear](wear/README.md#watch-gestures) |
| The phone's settings on the watch (units, currency, QuickPay) | a phone dev build with the same private settings wallet (the test phrase with a passphrase kept on this machine), never the public test phrase alone, writes them to the hosted staging VSS, and the watch imports them; nothing runs locally — [wear](wear/README.md#phone-settings-on-vss) |
| A phone and a watch that reach each other, for pairing and, on the local `./spark` stack only, the shared guards | a phone emulator (`Bitkit_Phone_API36`) and a watch emulator with debug builds of both apps, joined by the debug socket carrier over `adb forward` and `adb reverse`; the Wear Data Layer itself, the watch's hardware Keystore and its attestation, and so a release-build seed transfer and the install prompt's Play listing, are not covered — [wear](wear/README.md#phone-and-watch-over-the-debug-socket) |
| Typing on the watch keyboard | `adb shell input text` after closing the Wear OS keyboard with Back, which otherwise swallows the input — [wear](wear/README.md#typing) |

## Not ported to Paykit v0.2 yet

The Paykit v0.2 foundation (synonymdev/bitkit-android#2374) drops the Paykit v0.1 screens and routes, so the journeys
that drive them are removed here and come back with the PR that brings their flow back on v0.2:

| Journeys | Back with |
| --- | --- |
| `contacts/README.md`, `contacts/delete-contact-from-edit.xml`, `contacts/delete-newly-saved-contact.xml`, `contacts/link-contact-after-resume.xml`, `deeplinks/pubky-contact.xml`, `pubky-profile/contacts-list-loading.xml`, `pubky-marketplace/shop-contact-import.md` | synonymdev/bitkit-android#2376 |
| `contacts/import-all-contacts.xml`, `contacts/import-friend-count.xml`, `contacts/import-selected-contacts.xml`, `pubky-profile/contact-import-after-leaving.xml` | synonymdev/bitkit-android#2376, with the Pubky Ring contact import |
| `contacts/contact-pay-font-scale-recreation.xml`, `contacts/contact-pay-private-link-pending.xml`, `contacts/save-during-endpoint-discovery.xml`, `payment-requests/` (`README.md`, `automatic-presentation`, `confirmation-controls`, `contact-request-or-pay`, `contact-request-or-pay-compact`, `delete-and-readd-contact`, `minimum-onchain-amount`, `public-node-lightning-endpoint`, `request-note-too-long`, `request-summary`, `review-refresh`, `success-dismissal`), `paykit-amount-layout.xml`, `paykit-spark-route.xml`, `paykit-swap-route.xml`, `paykit-swap-restore.xml` | synonymdev/bitkit-android#2385 |
| `allowances/`, `subscriptions/`, `payment-requests/delete-contact-with-active-subscription.xml` | the allowances and subscriptions PR |
| `pubky-marketplace/local-paykit-fallback.md`, `pubky-marketplace/local-paykit-fallback.xml`, `pubky-marketplace/paykit-only-approval.xml`, `pubky-marketplace/paykit-reconnect.xml`, `pubky-marketplace/reapprove-server-account.xml`, `pubky-marketplace/wallet-leg.xml` | the public endpoints PR |
| `backup-restore/wallet-snapshot-consistency.md` | the backup, restore and reconcile PR |
| `payment-requests/paid-request-receipt.xml`, `hardware-wallet/shop-onchain-proof.xml` | the receipts, proofs and push PR |
| `payment-requests/` (`absolute-payment-deadline`, `accepted-device-ownership`, `definite-pre-broadcast-retry`, `expiry-toast`, `fixed-price-bitcoin`, `fixed-quoted-confirmation`, `issuer-interoperability`, `payment-deadline-history`, `requested-resolution-failure`, `unpayable-endpoint`), `paykit-clock-changes.md`, `paykit-quoted-usdt.xml`, `send/onchain-single-activity.xml`, `wallet/ordinary-during-paykit-outage.xml` | not assigned yet: each comes back with the v0.2 PR that restores its behaviour, or is retired if v0.2 drops it |

## Cross-platform

These journeys are also carried by [`bitkit-ios/journeys`](https://github.com/synonymdev/bitkit-ios/tree/main/journeys),
which keeps the same file names, journey names and step sequence so the two sides stay diffable.
The prose is not byte-identical: each side annotates its own identifier vocabulary, so a step reads
`(testTag "N9")` here and `(id "N9")` on iOS, and a platform sometimes adds a note of its own. Diff
for the shape of the journey, not for equality. `AGENTS.md` has the command equivalents and the
rules for porting.

Known differences in the corpus, as of the iOS port (synonymdev/bitkit-ios#691):

| Here | On iOS |
| --- | --- |
| `hardware-wallet/usb-reconnect.xml` | `reconnect.xml` — over Bridge, since iOS cannot do WebUSB |
| `hardware-wallet/receive-onchain.xml`, `hardware-wallet/send-onchain.xml` | not ported |
| `hardware-wallet/scan-onchain-amount-over-spendable.xml` | ported with synonymdev/bitkit-ios#1228 — iOS opens Confirm and switches to the hardware wallet there, then shows Insufficient Savings and closes the sheet when its fee preview fails |
| `home/tablet-layout.xml` | not ported — the iOS app is iPhone-only (`TARGETED_DEVICE_FAMILY = 1`), so iPadOS shows it at iPhone size and nothing stretches; checked on an iPad Pro 13-inch simulator, iPadOS 26.5 |
| `activity/date-range-rapid-month-taps.xml` | not ported — iOS has no activity journey suite, and the rapid month tap behaviour was not checked there |
| `contacts/contact-pay-font-scale-recreation.xml` | not ported — iOS has no activity recreation; a Dynamic Type change keeps Contact Detail and its pending Pay |
| `coin-selection/manual-coin-selection.xml` | not ported — iOS has the screen (`SendUtxoSelectionView`) but no accessibility identifiers on it yet |
| `coin-selection/manual-wallet-switch.xml` | same file, journey name and actions; iOS can open the picker on the wallet switch, Android on the next swipe. The iOS picker has no accessibility identifiers, so assert its visible "Coin Selection" title. |
| `payment-requests/requested-resolution-failure.xml` | same file and journey name; both platforms keep the preparing confirmation open across retries and stop automatic retries when it closes. Native progress and request-row identifiers differ. Android's subscription-reminder preparation has no intermediate Send sheet; see `paykit-clock-changes.md`. |
| `payment-requests/request-summary.xml` | same file and journey name; Android additionally checks the open Sent receipt's live lifecycle subtitle after payment. iOS keeps a static note/date receipt without that subtitle, so those checks are not ported. |
| `usdt-receive-amount-and-units.xml` | same file and journey name; the Edit slide step (Amount slides in from the right, Back slides it out over the QR) waits on synonymdev/bitkit-ios#1018, since iOS still swaps the USDT receive pages without a transition. Port the step with that fix. |
| `usdt-payment-restoration.xml` | same file, journey name and actions; Android restores an unpaid amount draft after process death, while iOS may return to the wallet. A submitted payment must return to the wallet without reopening the paid draft on either platform. |
| `payment-requests/success-dismissal.xml` | same file, journey name and actions; both platforms dismiss successful and unpaid requests without a send error or duplicate payment. |
| `payment-requests/paid-request-receipt.xml` | same file, journey name and actions; both platforms show the receipt line (`PaykitReceiptStatus`, `PaykitReceiptRetry`) on the received sheet and the activity row. |
| `payment-requests/minimum-onchain-amount.xml` | shared — minimum amount feedback, preparation cleanup, and manual retry use the same journey and `PaymentRequestAmountTooLowToast` identifier on both platforms. |
| No matching intermediate return route | `amount-limits/custom-fee-wallet-switch.xml` is iOS-only: Custom returns through the fee picker before confirmation. Android's `setTransactionSpeed` returns directly to confirmation. |
| `amount-limits/send-spending-after-receive.xml` | Android-only regression for stale outbound channel capacity immediately after a receipt. The shared Send2 E2E case already checks over-limit rejection on iOS. |
| `node-lifecycle/connections-during-restart.xml` | not ported — iOS shows Lightning Connections without a node-running gate and has no syncing row |
| `node-lifecycle/cancelled-node-restart.xml` | not ported — the routes run through Android's LDK Debug and Rapid-Gossip-Sync screens and assert on Android app-log lines |
| `restore-wallet/paste-seed-fragment.xml` | not ported — the iOS Restore screen still has the 12/24-only paste guard, so the behaviour does not exist there yet |
| `send/own-invoice-guard.xml` | not ported — iOS has no own-invoice guard |
| `send/recovery-pin-system-back.xml` | not ported — iOS has no system Back button, and `SendPinScreen` already answers cancel in `onDisappear` |
| `send/retry-original-dialog-style.xml` | not ported — iOS shows the two Retry original payment steps as native alerts |
| `send/onchain-connecting-view.xml` | ported with another route — on iOS the LDK Debug Restart keeps the node in the running state and a launch shows home only once the node runs, so the iOS journey opens Send while the node is still starting |
| `send/prepared-fee-recovery.md` | Same four manual fault cases and file on both platforms; the recipe records original-send versus replacement fee retention and iOS Max/identity-flow adaptations. These faults are not journey capabilities. |
| `settings/electrum-server-error-toasts.xml` | not ported — iOS still shows one generic message for every manual Electrum connect failure |
| `onchain-receive/*` | port pending in synonymdev/bitkit-ios#588, which wires `onchainTransactionConfirmed` into the same received-sheet flow but carries no `journeys/` files. Two adaptations when it lands: iOS suppresses replayed historical receives with a `pendingRestoreActivitySeen` flag cleared by the first post-restore on-chain sync, not the one-hour block-timestamp guard used here, so a stale-confirmation step has to drive a restore instead of a clock; and iOS has no foreground-service path, so `confirmed-only-background-notification.xml` has no counterpart |
| `backup/show-mnemonic-long-words.xml` | not ported — the long-word fit is an Android-only change (synonymdev/bitkit-android#633); whether iOS wraps long words at larger text sizes is unchecked |
| `security/forgot-pin-nav-bar-inset.xml` | not ported — Android-only fix (synonymdev/bitkit-android#1572): the Android sheet host adds no navigation-bar inset, so each sheet screen pads itself. iOS sheets keep their content inside the bottom safe area |
| `deeplinks/pubky-contact.xml` | ported — same contact routing and unlock behavior |
| `pubky-auth/signin-cold-start.xml` | `pubky-auth/open-signin-link.xml`, adapted — iOS opens the same sign-in link on a terminated app through `bitkit://pubky-auth/signin`. Android only: the raw `pubkyauth` scheme, the "Loading Your Pubky Profile" toast while the session restores, and Authorize through to `PubkyAuthOK` |
| `pubky-auth/signin-expected-pubky.xml` | ported — same file, journey name and steps; iOS opens the same query through `bitkit://pubky-auth/signin` and its toasts carry the ids `PubkyAuthOtherPubkyToast` and `PubkyAuthInvalidRequestToast` |
| `pubky-auth/loading-toast-long-locale.xml` | not ported — iOS has no Pubky loading toast; `settings/applying-toast-close-button.xml` checks the same close-button inset on both platforms |
| `pubky-auth/signin-with-second-link.xml` | not ported — iOS still drops a pending sign-in link when a second link opens on the PIN screen (synonymdev/bitkit-ios#985); port it with that fix |
| `pubky-profile/cached-profile-header.xml` | same file, journey name and steps — one step differs: Android adds a screenshot check of the cached avatar, which comes from the Pubky image disk cache synonymdev/bitkit-android#1399 adds |
| `pubky-profile/ring-choice-rows.xml` | same file, journey name and steps — Android names the rows and their lookup spinners differently (see [Identifiers](#identifiers)), checks that rows are disabled by tapping another row instead of reading the snapshot's Targets, needs no second tap on the profile button, and names the import overview by its "Import" title |
| `pubky-profile/contact-import-after-leaving.xml` | same file, journey name and steps — Android names the Ring rows differently and has no identifiers on the import overview's profile and friend count, so those steps name the screen text here; see [Identifiers](#identifiers). synonymdev/bitkit-android#1399 adds `ContactImportOverviewImportAll`, the only contact import testTag the journeys use, under its iOS name |
| `pubky-profile/contacts-list-loading.xml` | same file, journey name and steps — only the relaunch commands differ |
| `pubky-marketplace/approval-while-node-restarts.xml` | `pubky-marketplace/approval-before-node-starts.xml`, adapted (synonymdev/bitkit-ios#1402) — iOS keeps the node running in the background, so it never restarts on a browser round trip; its journey approves on a cold start before the node has started instead |
| `deeplinks/screen-deeplink.xml`, `deeplinks/sheet-deeplink.xml` | not ported — iOS registers the `bitkit` scheme but has no screen or sheet router |
| `backup-restore/restore-keeps-tags-and-closed-channels.xml` | not ported yet — iOS already gates uploads across the whole restore (`AppScene.restoreFromMostRecentBackup` sets `BackupService.setRestoring(true)` before the timestamp probe), but still applies the three activity slices in one block (`BackupService.performFullRestoreFromLatestBackup`), which is the half this journey pins; port it with the iOS slice fix |
| `shop/gift-card-category-titles.xml` | not ported — iOS still hardcodes the category names, and its route in has no screen deeplink |
| `amount-limits/transfer-spending-preset-delete.xml` | not ported yet — the same fix shipped in synonymdev/bitkit-ios#289, so this one should port |
| `app-update/critical-update-onboarding.xml` | not ported yet — iOS already blocks at the top level in `AppScene`, so the journey applies there once written |
| `home/pull-to-refresh-rates.xml` | not ported — iOS does not refresh exchange rates on pull to refresh |
| `home/timed-reminders-do-not-interrupt.xml` | paired draft in synonymdev/bitkit-ios#1013; the journey name and actions match, but iOS device verification is incomplete. Android resumes Home after permission prompts and background/foreground; iOS uses primary-screen lifecycle callbacks and explicit rechecks. |
| `receive/receive-tabs-wraparound.xml` | same file and steps — on Android a swipe that starts at the screen edge is the system back gesture, which closes the sheet on every tab; start the swipes away from the edge |
| `receive/receive-auto-tab-selection.xml` | not ported — the Auto tab override fix is Android-only so far; iOS parity not checked |
| `receive/queued-lightning-receipts.xml` | Android only so far. Whether iOS keeps the first Received sheet open when a second Lightning payment settles is unverified. |
| `security/pin-lock-on-resume.xml` | not ported yet — iOS already clears the PIN verification on entering the background, so the journey applies; it lands with the iOS side of synonymdev/bitkit-android#1298 |
| `security/pin-result-long-label.xml` | not ported — the toggle exists on the iOS security success screen, but the overlap check is a follow-up |
| `tags/activity-tag-length-cap.xml` | not ported — iOS has no 20-character cap on tag input |
| `transfer/transfer-to-savings-returns-home.xml` | not ported — iOS already resets navigation to home on the same OK, so the journey has no iOS counterpart yet |
| `lnurl/lnurl-pay-comment-note.xml` | not ported — bitkit-ios has not been checked for keeping the LNURL-pay comment on the activity |
| `backup/confirm-mnemonic-clear-wrong-word.xml` | not ported — `BackupConfirmMnemonic.swift` clears only the last word by its chip, with no red-word tap |
| `coin-selection/manual-coin-selection-load.xml` | not ported — iOS has `SendUtxoSelectionView` but no load error, retry or identifiers to assert on |
| `transfer/spending-confirm-amount-change.xml` | same file — both platforms show the same "Fees changed" info toast; closing the received sheet re-sizes iOS's Spending Confirm, so the lower amounts can show before the swipe |
| `transfer/spark-emergency-exit.xml` | same file, ported in synonymdev/bitkit-ios#1217 — same steps and identifiers, except Android's large-text steps (font scale and window pinned through `adb`, then restored), which iOS does not run; the description also differs, naming the iOS unit tests and the Background App Refresh, Low Power Mode and notification notes in place of Android's battery notes |
| `transfer/savings-select-funds.xml` | same file and steps — iOS runs it as J8 on synonymdev/bitkit-ios#1128 |
| `transfer/spark-transfer-status.xml` | same file and steps — the Wait and Approve identifiers differ (Android `SettingUpWait` and `SettingUpPay`, iOS `SparkDepositWait` and `SparkDepositPay`), and each names its own unit tests |
| `transfer/fast-transfer-relaunch.xml` | same file and steps — the Wait and Approve identifiers differ as in `spark-transfer-status.xml`, and each names its own unit tests |
| `display-title-autosize.xml` | same file, journey name and actions — checks full-size word wrapping on empty Spending and Dutch Home, mid-word shrink on Dutch Spending, and fixed-size balance display on both platforms |
| `settings/quickpay-payment-pin.xml` | same file and steps, paired with synonymdev/bitkit-ios#1326 — on iOS the PIN pad is a sheet whose back control is `NavigationBack`, and a failed biometric check counts as not approved instead of falling back to the PIN pad |
| — | `hardware-wallet/transfer-to-spending-over-max.xml` exists only on iOS |
| `wear/*` | not ported — Android only for now; bitkit-ios has no watch app yet, and the watch journeys port with that follow-up |
| `settings/watch-no-watch-connected.xml` | not ported — Android only for now; bitkit-ios has no watch pairing. The phone's pairing tags are `PairedWatch…`, since the watch app's own start with `Watch…`; an iOS twin takes the same names. The install prompt (`WatchInstallSheet`, `WatchInstallConfirm`, `WatchInstallLater`) and the pair prompt (`PairedWatchPrompt`, `PairedWatchPromptPair`, `PairedWatchPromptLater`) are Android only for the same reason |

### Running one on iOS

Two mechanics differ from the Android runner, both hit while checking this corpus:

- **`elementRef`s expire on a timer**, not only when the layout changes. A tap against a ref from a
  snapshot taken a minute earlier fails with "the runtime UI snapshot for this simulator has
  expired". Snapshot and tap in the same step.
- **`snapshot-ui` omits controls that are still tappable.** The receive screen's Copy button is not
  in its target list, but `wait-for-ui --identifier ReceiveCopyQR --predicate exists` returns it
  *with a usable ref*. Use that to reach an element the snapshot does not list, rather than
  concluding it is gone.

### Paykit amount-entry rates

`paykit-quoted-usdt.xml` preserves the originally entered amount across denomination switches until
the user edits it. Conversion uses the current fresh BTC/USD rate on both platforms. An entered
10 USD must return as exactly 10 USD; its BTC equivalent may change when the rate refreshes.
Require identical converted amounts only with an unchanged rate. The same rule applies to
subscription payment-method switches: preserve the originally entered denomination exactly.

### Paykit payment-method review

In `paykit-quoted-usdt.xml`, Android keeps confirmation open when a Savings/Spending switch can
bind valid quoted Bitcoin terms, showing the selected method's exact amount and refreshed fees.
Unavailable or expired terms, or a Lightning amount below its minimum, return to Amount for review.
Opening Amount manually after a valid switch and then tapping Back closes the sheet. These checks
complement `payment-requests/fixed-quoted-confirmation.xml`. iOS keeps confirmation open when the
exact amount, quote and validity window are unchanged and still valid; changed or expired terms
return to Amount. Verify the selected method and exact payable amount on both platforms, and close
without signing. The optional Savings/Spending confirmation check requires existing Bitcoin
regtest funds and a usable Lightning channel.

### USDT full-balance errors

`usdt-payment-links-and-scans.xml` accepts either the insufficient-balance message or the paymaster
fee-collection message when the entire balance is entered manually. Either error can occur on
either platform; the failing validation determines the message.
Both must keep payment review closed and allow the user to reduce the amount.

### Identifiers

The vocabulary is deliberately shared, and mostly matches: the whole number pad (`N0`–`N9`, `N000`,
`NDecimal`, `NRemove`), `SpendingAmount*`, `SpendingAdvanced*`, `External*`, `Hardware*`, `Widget*`,
and Settings (`Tab-general`, `Tab-security`, `Tab-advanced`, `NavigationBack`, `HeaderMenu`,
`CurrenciesSettings`, `UnitSettings`, `WidgetsSettings`, `QuickpaySettings`).

| Concept | Android testTag | iOS accessibilityIdentifier |
| --- | --- | --- |
| Send amount screen | `send_amount_screen` | `SendAmount` |
| Send available balance | `AvailableAmount` **and** `available_balance` | `AvailableAmount` |
| Send max | `SendAmountMax` | *(no button — tap `AvailableAmount`)* |
| External amount available | — | `ExternalAmountAvailable` |
| Background payments setting row | `BackgroundPaymentSettings` | `NotificationsSettings` |
| Send over-max toast | — *(no tag; assert it from a screenshot)* | `SendAmountExceededToast` |
| Confirm mnemonic selected slot | `SelectedWord-<n>` | — *(no identifier on `ConfirmWordView` rows)* |
| Widgets intro screen container | — | `WidgetsOnboarding` |
| Home suggestion cards | `Suggestion-<id>` | — *(cards expose no identifier)* |
| Receive QR copy button | `ReceiveCopyQR` | `ReceiveCopyQR` *(absent from `snapshot-ui` targets; see below)* |
| Payment Request row | `PaymentRequestRow-<id>` | `PaymentRequestRow-<id>-<period>` *(`-one-time` for a one-off)* |
| Payment Request detail screen | `PaymentRequestDetailsScreen` | `PaymentRequestDetailScreen` |
| Request Payment button | `PaymentRequestCreate` | `PaymentRequestRequestPayment` |
| Payment Request preparing confirmation | `PaymentRequestPreparing` *(the disabled swipe)* | `PaymentRequestConfirm` *(the sheet)*, with `GRAB` disabled and loading |
| Hardware wallet receive tab | `Tab-hardware` | `Tab-trezor` for a Trezor wallet, `Tab-jade` for a Jade |
| Pubky Ring choice row | `PubkyChoiceIdentity` *(shared by every row; tell rows apart by their key caption)* | `PubkyChoiceRing_<pubky>` |
| Pubky Ring choice row lookup spinner | `PubkyChoiceIdentityLookup` *(shared by every row; tell rows apart by their key caption)* | `PubkyChoiceRingLookup_<pubky>` |
| Contact import overview profile and friend count | — *(no tag; the "Import" title and the "N friends" text)* | `ContactImportOverviewProfile`, `ContactImportOverviewSummary` |

Three of those are unreconciled rather than intentional: the Send screen emitting both
`AvailableAmount` and `available_balance`, the background-payments row name, and the Pubky Ring choice
row. Settling any of them is a code change on one side, not a journey change. The contact import
row names Android testTags not added yet; adding them with the iOS names would settle it too.

`SubscriptionRow-<id>` matches on both platforms. iOS appends the billing period to
`PaymentRequestRow` because every recurring payment of one subscription shares the same id, so a
journey that must run on both platforms matches on the `PaymentRequestRow-<id>` prefix.

One asymmetry worth knowing when comparing: Android builds `Tab-*` from the enum name
(`CustomTabRowWithSpacing`), so `Tab-all` is stable in any locale, while iOS derives it from the
tab's display name and becomes `Tab-todas` in Spanish. Journeys naming a `Tab-*` identifier assume an
English device for iOS's sake.

Device-clock fault injection requires a separate manual run: [Paykit clock changes](paykit-clock-changes.md).

`usdt-independent-recovery.xml` shares its journey name and seven recovery actions with iOS; Android also has an explicit deadline-transition action. It covers independent acknowledged recovery, Pubky lock contention, backup failure, same-operation retry, restart, migration and concurrent writers. It requires disposable local USDT and fault-injection endpoints; the standard staging environment does not supply those fixtures. A missing fixture is a verification gap, not a passed journey.
