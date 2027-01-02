# apksim

[apksim](https://apksim.dev/latest/) runs an unmodified APK as one macOS process, without an emulator. It is an
optional local tool for Apple Silicon Macs: a fast way to look at a screen, iterate on UI, or let an agent drive the
app. The emulator or a device stays the reference for journeys, QA evidence and the required CI lanes.

Checked with apksim 0.112.0 and Bitkit 3.2.1 (202) at `b88e80698`. apksim is a young community project that releases
every few days, so pin the version and recheck this page when bumping it.

## Use it for

- Opening a dev build quickly to check a layout, copy, theme, locale or font scale.
- Agent loops that read the screen after every action. Compose `testTag`s are exposed, and `adb`, `android layout`
  and `adb shell am start` deep links work against it.
- Several Bitkit instances at once on a machine that cannot hold several emulators.
- A quick local pass over the `ComposeUi` tests, with the local edit shown in [ComposeUi tests](#composeui-tests).
- Regtest smoke checks. Creating a wallet, starting and syncing the node, receiving a staging deposit, relaunching with
  the same wallet, opening a `bitcoin:` link and sending on-chain all worked.

## Do not use it for

- **Real funds or a real recovery phrase.** The Keystore is simulated and the app's data, including the keychain, is
  stored in ordinary files on the Mac. Use the dev flavor on regtest with throwaway wallets only.
- **APKs you do not trust.** Its authors describe the sandbox as a guardrail, not a security boundary.
- **QA evidence, journey sign-off or release checks.** Report those from an emulator or a device.
- **Keystore, biometric or PIN security.** Biometrics answer from a command, not from a sensor or a secure element.
- **Anything needing Google Play services**: FCM delivery and wake-to-receive, and the Wear Data Layer.
- **Hardware**: BLE and USB hardware wallets, NFC, and the real camera (it shows a test image).
- **Background behaviour**: Doze, process limits and foreground service restrictions. Android system services are
  stand-ins running in the app's process.
- **Android version differences.** It runs API 37 only, and Bitkit supports API 28 and up.
- **Performance numbers.** App code runs on a desktop JVM, not on ART.

Not checked: Lightning payments, Spark, USDT, Pubky, WebView screens, widgets on a launcher, and the `integration` lane.

## Setup

Needs an Apple Silicon Mac. Android Studio and an AVD are not needed.

```sh
brew install aglose/apksim/apksim
apksim use 0.112.0      # pin the version this page was checked with
```

When Homebrew already supplies that version, `apksim use` stores no pin, and a later `brew upgrade` changes what runs.
Run `apksim --version` after an upgrade, and `apksim use 0.112.0` again if it changed.

The first launch builds a startup cache in the background and downloads a 22 MB test app. App data, caches and wallets
live in `~/Library/Application Support/apksim`, and pinned releases in `~/.apksim-versions`. `brew uninstall --zap apksim`
removes all of it, wallets included.

## Run Bitkit

```sh
just build
apksim --jvm -Djdk.tls.namedGroups=secp256r1,secp384r1 \
  app/build/outputs/bitkit/devDebug/bitkit-dev-debug-*-arm64-v8a.apk
```

**The `--jvm` option is required.** Without it every HTTPS call made from Kotlin fails with
`BCXDHPublicKey cannot be cast to XECPublicKey`, so exchange rates, widgets and the update check stay empty. The Rust
libraries are not affected, so the node still syncs and the app looks half working.
Reported as [apksim#1976](https://github.com/aglose/apksim/issues/1976).

| Option | Effect |
| --- | --- |
| `--headless` | no window, for agents and scripts |
| `--fresh` | erase the app's data first; without it the wallet persists between launches |
| `--data-slots wallet2` | separate app data, for a second wallet; 1 to 16 lowercase letters or digits, starting with a letter, and not `instance` |
| `--permissions grant` | start with runtime permissions granted |
| `--biometrics enrolled` | simulate an enrolled fingerprint |
| `--adb 5601` | expose the instance to `adb` on that port |

## Drive it from an agent

With `--adb`, the commands in the Agent CLI section of `AGENTS.md` work unchanged:

```sh
apk="$(ls app/build/outputs/bitkit/devDebug/bitkit-dev-debug-*-arm64-v8a.apk)"
apksim --headless --adb 5601 --permissions grant --jvm -Djdk.tls.namedGroups=secp256r1,secp384r1 "$apk" &
apksim_pid=$!
export ANDROID_SERIAL=127.0.0.1:5601
for _ in $(seq 60); do
  adb connect "$ANDROID_SERIAL" >/dev/null 2>&1
  [ "$(adb get-state 2>/dev/null)" = device ] && break
  sleep 1
done
if [ "$(adb get-state 2>/dev/null)" = device ]; then
  android layout --pretty
  adb shell am start -a android.intent.action.VIEW -d "bitcoin:<address>?amount=0.0001" to.bitkit.dev
else
  echo "apksim did not come online on port 5601" >&2
fi
```

Any local process can use that `adb` port to read the screen and drive the wallet. Stop the instance with
`kill "$apksim_pid"` when you are done.

apksim also ships an MCP server (`apksim mcp --apps DIR`). Prefer `--adb` for Bitkit: the server refuses the `--jvm`
option, so HTTPS calls fail in every instance it launches. It is still fine for offline layout checks.

## ComposeUi tests

```sh
./gradlew :app:assembleDevDebug :app:assembleDevDebugAndroidTest
apksim instrument \
  app/build/outputs/apk/dev/debug/app-dev-arm64-v8a-debug.apk \
  app/build/outputs/apk/androidTest/dev/debug/app-dev-debug-androidTest.apk \
  --shards 4 --grant-permissions -e annotation to.bitkit.test.annotations.ComposeUi
```

**A failure here is not a regression until the emulator shows it too.** On unmodified `master`, 82 of the 297 tests fail
with four shards and 84 with one, while the same lane passes in CI. Almost all have one cause: `ClickDebouncer` in
`ClickableAlpha.kt` starts with `lastClickTime = 0` and apksim's test clock also starts near 0, so the first click is
dropped as a repeat. To get a useful run, change that line locally and do not commit it:

```kotlin
private var lastClickTime = -10_000L
```

Reported as [apksim#1977](https://github.com/aglose/apksim/issues/1977). With the edit, 3 tests fail with four shards and
4 with one:

- `QrCodeImageTest#displayedPaymentCodesDecodeWithLogoAtCompactAndRegularSizes`
- `UsdtPaymentContentTest#returningToConfirmedPaymentDoesNotReopenReview`
- `WalletResetRecoveryTest#resetRequiresFreshConfirmationAndCancelDoesNothing`
- `InitializingWalletViewTest#slowRetryCompletesOnlyAfterNodeRuns` (one shard only)

## Report problems upstream

At the end of each session that used apksim, draft an issue for [aglose/apksim](https://github.com/aglose/apksim/issues)
for every apksim failure or useful improvement found. Skip this when the session found nothing worth reporting.

Agents search and draft without being asked, but post nothing until the developer approves: issues and comments are
public and appear under the developer's GitHub account.

1. Confirm it is apksim: the same APK and steps work on an emulator or device. If Bitkit is at fault, file it in this
   repository instead.
2. Check the [known limits](https://apksim.dev/latest/limitations/), then search open and closed issues with
   `gh issue list -R aglose/apksim --state all --search "<error or option>"`. For a match, draft
   a comment only if there are new facts to add. If a newer release may have fixed it, ask the user before trying that
   release, and return to the pin afterwards with `apksim use 0.112.0`.
3. Draft one issue per problem, following its
   [bug or feature template](https://github.com/aglose/apksim/issues/new/choose). Include the apksim, macOS and Mac
   chip versions, the exact command, the steps, expected and actual results, the shortest log extract that shows it,
   and any workaround. Link the public Bitkit commit, or attach a minimal APK if it can be reproduced without Bitkit.
4. For an improvement, describe the task it blocks or slows and how it is done today.
5. Show the full text of each draft in the session's final report and ask whether to post it. Once approved, post it
   with `gh issue create -R aglose/apksim --title "<title>" --body-file <draft>`, or
   `gh issue comment <number> -R aglose/apksim --body-file <draft>` for an existing issue, and give the link. If it
   changes the guidance here, update this page with the link.

The repository is public. Never include recovery phrases, keys, wallet data folders, full app logs, tokens, private
URLs, addresses or user details, and check screenshots for them. Do not draft an issue for a
security problem: apksim lists no private contact, so tell the user instead.

## Benchmark

Measured locally on one Mac (M4, 16 GB), one runtime at a time, with the same arm64 debug APK, which had the
`ClickDebouncer` edit above. The emulator was headless and cold booted: Pixel 4, AOSP API 30 arm64, 4 cores, 4 GB RAM,
host GPU, animations off. apksim ran headless with the options from [Run Bitkit](#run-bitkit).

| | Emulator | apksim |
| --- | --- | --- |
| Memory, Bitkit open on its first screen | 1505 MB | 185 MB |
| Memory, each further instance | another emulator (not measured) | 185 MB |
| Memory, `ComposeUi` lane | not measured | 1.1 GB with one process, 2.9 GB with four shards |
| Idle CPU, one core = 100% | 10% | 0.8% |
| Boot before the app can start | 14 s | none |
| Cold app launch to first frame, median of 6 | 1.31 s | 0.85 s |
| `android layout` screen read | 2.2 s | 0.7 s |
| Disk | 4.2 GB (emulator and image) | 0.5 GB, plus 1.2 GB of caches after this evaluation |
| `ComposeUi` lane, one process, 3 runs | 152 s, 297 pass | 10.5 s, 293 pass |
| `ComposeUi` lane, four shards, 3 runs | not run | 6.5 s, 294 pass |

- Memory is the physical footprint reported by macOS `footprint`, except the lane row, which is apksim's own total.
- The emulator holds a whole Android system, and its figure varies: 1.5 to 2.4 GB across three boots.
- With a synced wallet open, apksim used 225 to 308 MB.
- Without the `--jvm` option apksim also keeps a standby process for faster launches. These figures have none.
- With animations left on, the emulator lane took 362 s (one run).
