# Wear OS

Journeys for the standalone Wear OS app in `:wear` ([docs/wear.md](../../docs/wear.md)). They run on a Wear OS
emulator, and every one of them also runs on a physical watch over Wi-Fi debugging unless its `<description>` says
"physical-only". Android only: bitkit-ios has no watch app yet.

Every target is a test tag, the `resource-id` in `android layout`. Where `android layout` cannot see something, the
journey says to take a screenshot instead (`android screen capture -o shot.png`).

What `android layout` misses on the watch, verified on the API 37 emulator:

- **The loading ring.** `android layout` leaves out `BezelLoading`, a node with no text or action, though
  `adb shell uiautomator dump` lists it as a `ProgressBar`. Check the ring from a screenshot. What is under it stays
  listed (the balance, for one), but wait for the ring to stop before asserting on a balance that is still loading.
- **The pending and hidden marks.** `WatchHomeBalancePending` has no text either, so `android layout` leaves it out;
  `uiautomator dump` lists it. The same goes for `RestoreHidden`, the empty screen the restore shows in ambient mode.
- **The receive QR.** `WatchReceiveQr` is an image with no text or action, so `android layout` leaves it out;
  `adb shell uiautomator dump` lists it. Check it there or from a screenshot. `WatchReceiveHidden`, the screen with the
  dimmed icon that replaces it in ambient mode and once it rests, has a content-desc and is listed.
- **Suggestion chips.** A chip's tag (`RestoreSuggestion-0`, counted from 0) is on the button and its word is a
  text node at the same `center`. A chip below the screen edge is not listed until the screen scrolls.
- **The keyboard.** The Wear OS keyboard is a full-screen window that `android layout` does not show. It lists the
  app's screen underneath, so a tap you aim at a tag lands on a key instead. See [Typing](#typing).
- **Screens with `FLAG_SECURE`.** The word, passphrase and Pair screens block screenshots and screen recordings in
  release builds only, as on the phone; debug builds capture them. Never capture the word or passphrase screens with
  a recovery phrase on them.
- **The confetti.** `WatchConfetti`, the canvas the confetti of a success falls on for 2 s, has no text or action,
  and no screen dump catches it: `uiautomator dump`, and `android layout` with it, waits for the screen to go idle,
  and the falling confetti keeps it busy, so the dump lands once the confetti has ended, and on the Sent screen,
  which closes 2 s after it shows, often once the screen has closed too (seen on the API 37 emulator). Check the log
  instead: the watch logs one debug line as a celebration starts, `[Confetti] Showed the success celebration for
  '<key>'`, the key being the paid payment's id on Receive, `sent` on a send's flow and the outcome's id on a send result shown
  outside it. A journey clears the log with
  `adb logcat -c` before the payment, then checks `adb logcat -d -s BitkitWear | grep "Showed the success
  celebration"`: one line where the confetti plays, none in ambient mode or after a wake. A send's Sent screen is
  checked from the log too, by "Finished send with outcome 'Sent'". The one screenshot of the confetti, for the
  colours, comes from one `adb shell` loop that runs on the watch, polls the log for that line and runs `screencap`
  the moment it appears. A dump taken after the 2 s shows that the confetti is gone.

## Emulators

| AVD | Screen | System image |
| --- | --- | --- |
| `Wear_Large_Round_API37` | 454×454 px, 227 dp, round | `system-images;android-37.0;android-wear-signed;x86_64` (Wear OS 7) |
| `Wear_Small_Round_API34` | 384×384 px, 192 dp, round | `system-images;android-34;android-wear;x86_64` (Wear OS 5) |

The journeys are written against `Wear_Large_Round_API37`. The small one is for checking that a screen fits.

Create them with:

```bash
sdkmanager "system-images;android-37.0;android-wear-signed;x86_64" "system-images;android-34;android-wear;x86_64"
avdmanager create avd -n Wear_Large_Round_API37 -k "system-images;android-37.0;android-wear-signed;x86_64" -d wearos_large_round
avdmanager create avd -n Wear_Small_Round_API34 -k "system-images;android-34;android-wear;x86_64" -d wearos_small_round
```

**Gotcha:** `avdmanager` does not copy the device profile's round screen or rotary input into the AVD, so the emulator
starts square and ignores the crown. Add these two lines to `~/.android/avd/<name>.avd/config.ini` of each AVD
(Android Studio's Device Manager sets them for you):

```ini
hw.lcd.circular=true
hw.rotaryInput=yes
```

Start and stop one:

```bash
android emulator start Wear_Large_Round_API37    # prints its serial, e.g. emulator-5554
android emulator stop emulator-5554
```

Pick the watch for every `adb` and `android` command with `ANDROID_SERIAL`, so a phone connected at the same time is
never touched:

```bash
export ANDROID_SERIAL=emulator-5554              # or the watch's ip:port, see On a physical watch
```

## Build and install

```bash
just wear-install                                # dev debug build, onto ANDROID_SERIAL or the first watch
adb shell am start -n to.bitkit.dev/to.bitkit.wear.ui.MainActivity
```

**Never install the watch app on a phone.** It uses the phone app's application id (`to.bitkit.dev`), so it would
replace the phone app and its wallet. `just wear-install` refuses a device that is not a watch; a plain
`./gradlew :wear:installDevDebug` does not check.

## Backend

A dev watch build runs Spark on regtest. Two regtest networks exist, as for the phone
([spark-regtest](../../.claude/plugins/spark-regtest/skills/spark-regtest/SKILL.md)):

| | Lightspark hosted regtest | Local `./spark` stack (bitkit-docker) |
| --- | --- | --- |
| Setup | None: `just wear-install` connects to it | `./spark up` (the first run builds the images from source), a special build and five `adb reverse` ports |
| First sync of a funded wallet | About 3.5 minutes; later starts sync in under 10 s | Seconds |
| Empty wallet | Syncs in a few seconds | Seconds |
| Funding | Faucet | `./spark send`, `./spark pay` |
| Physical watch | Works over Wi-Fi or LTE | Needs `adb reverse` over the Wi-Fi debugging connection, or the stack on a LAN IP |

**Recommendation: hosted regtest for every journey that makes no payment**, where the only cost is the first sync of
the test wallet, which the [Restored wallet](#restored-wallet) precondition pays once. **The payment journeys run on
the [local `./spark` stack](#local-spark-stack)**, whose funds are ours alone and which pays and makes invoices from
the command line. Run `receive-paid.xml` first: it funds the wallet the send journeys spend from.

| Journey | Backend | Needs funds |
| --- | --- | --- |
| `restore-12-words.xml` | hosted | yes, any balance above 0 |
| `restore-word-entry.xml` | none (stops before the wallet connects) | no |
| `restore-ambient-hides-word.xml` | none (stops before the wallet connects) | no |
| `restore-background-drops-words.xml` | none (stops before the wallet connects) | no |
| `restore-invalid-checksum.xml` | none (stops before the wallet connects) | no |
| `restore-passphrase.xml` | hosted | no, a new passphrase per run is an empty wallet |
| `balance-unit-swap.xml` | hosted | yes |
| `pager-settings-about.xml` | hosted | no |
| `remove-wallet-cancel.xml` | hosted | yes |
| `remove-wallet.xml` | hosted | no |
| `ambient-hides-balance.xml` | hosted | yes |
| `no-backup.xml` | none | no |
| `nfc-required.xml` | none | no |
| `connect-error-retry.xml` | hosted | yes |
| `offline-keeps-last-balance.xml` | hosted | yes |
| `background-disconnects-spark.xml` | hosted | yes |
| `nfc-hint-states.xml` | hosted, physical watch only | yes |
| `nfc-pay-background.xml` | local | yes, 2 000 sats |
| `receive-qr.xml` | local | no |
| `receive-qr-rests.xml` | local | no |
| `receive-paid.xml` | local | no, it funds the wallet with 50 000 sats |
| `send-deeplink-bolt11.xml` | local | yes, 2 000 sats |
| `send-hold-cancel.xml` | local | yes, 2 000 sats |
| `send-hold-animations-off.xml` | local | yes, 2 000 sats |
| `send-ambient-hides-amount.xml` | local | yes, 2 000 sats |
| `send-insufficient.xml` | local | yes, less than 10 000 000 sats |
| `send-own-invoice-guard.xml` | local | yes, any balance above 0 |
| `send-offline-error.xml` | local | yes, any balance above 0 |
| `send-hold-invoice-pending.xml` | local | yes, 2 000 sats |
| `send-hold-invoice-settle.xml` | local, right after `send-hold-invoice-pending.xml` | yes, with that journey's pending payment |
| `send-hold-invoice-cancel.xml` | local, right after `send-hold-invoice-pending.xml` | yes, with that journey's pending payment |
| `send-pending-reopen.xml` | local, right after `send-hold-invoice-pending.xml` | yes, with that journey's pending payment |
| `send-paid-reopen.xml` | local, right after `send-hold-invoice-pending.xml` or `send-pending-reopen.xml` | yes, with that journey's pending payment |
| `send-outcome-after-restart.xml` | local, within 2 minutes of `send-hold-invoice-pending.xml` | yes, with that journey's pending payment |
| `send-outcome-before-next-send.xml` | local, within 2 minutes of `send-hold-invoice-pending.xml` | yes, with that journey's pending payment and 2 000 sats |
| `activity-list.xml` | local | yes, after `receive-paid.xml` and `send-deeplink-bolt11.xml` |
| `receive-paid-ambient.xml` | local | no, it funds the wallet with 1 000 sats |
| `tile-balance.xml` | hosted or local | no |
| `settings-import-units.xml` | local, the private settings wallet, and a phone that wrote its settings | yes, any balance above 0 |
| `settings-swap-survives-import.xml` | as `settings-import-units.xml`, after it | yes, any balance above 0 |
| `quickpay-skips-hold.xml` | local, the private settings wallet, and a phone that wrote its settings | yes, 2 000 sats |
| `quickpay-on-app-start.xml` | as `quickpay-skips-hold.xml`, after it | yes, 2 000 sats |
| `quickpay-over-limit-holds.xml` | local, the private settings wallet, and a phone that wrote its settings | yes, 12 000 sats |
| `quickpay-off-holds.xml` | as `quickpay-skips-hold.xml`, after it | yes, 2 000 sats |
| `send-phone-invoice-guard.xml` | local only, phone and watch paired over the debug socket ([Two apps on one wallet](#two-apps-on-one-wallet)) | no |
| `quickpay-shared-daily-limit.xml` | local only, phone and watch paired over the debug socket ([Two apps on one wallet](#two-apps-on-one-wallet)) | yes, 20 000 sats |

The six settings journeys read the phone's settings backup from Blocktank's hosted staging VSS, which every dev
build uses whatever its Spark network is: a watch on the local `./spark` stack reads the same backup as one on hosted
regtest. Nothing extra runs locally, no VSS and no LNURL-auth server. They need a phone app that wrote the backup
first: see [Phone settings on VSS](#phone-settings-on-vss). They never run on the public test phrase, whose backup
every other journey reads too: see [Private settings wallet](#private-settings-wallet).

The daily QuickPay limit, a failed QuickPay payment that is taken out of the day's count, an amount the wearer
typed, and a missing, unreadable or newer backup have no journey: they depend on the exchange rate of the day, a
payment that fails on demand, an amountless invoice the local stack does not make, or a backup only a broken phone
would write. `QuickPayRepoTest.kt`, `QuickPaySpendStoreTest.kt`, `PaymentsRepoTest.kt`, `SettingsSyncRepoTest.kt`
and `PhoneSettingsParserTest.kt` cover them.

A payment link opened again from Recents, which the watch takes as a plain launch, has no journey either: it was
not tried on a device, and `ReplayedLaunchTest.kt` covers the check. To try it by hand: with the app not running,
open a link as in `send-deeplink-bolt11.xml`, leave the review and Home with Back, open Bitkit from the watch's
Recents and check that Home shows and `WatchSendHold` does not.

Paying an LNURL-pay link or a Lightning address has no journey, under QuickPay or with the hold: the local stack's
LNURL server serves only the Lightning addresses its Spark wallets registered, over plain HTTP, and nothing in it
registers one. It is covered by `PaymentsRepoTest.kt` and `SendViewModelTest.kt`, which check the range, the amount
entry, the invoice the service returns and that only a link with one amount goes out under QuickPay.

### Local `./spark` stack

Use it when a journey needs payments you control, or when hosted regtest is down. From the bitkit-docker checkout next
to this repo (`../bitkit-docker`):

```bash
../bitkit-docker/spark up && \
CFG="$(../bitkit-docker/spark config --base64)" && \
E2E=true SPARK_LOCAL_CONFIG_B64="$CFG" SPARK_LOCAL_CHAIN_URL=http://127.0.0.1:23090/api just wear-install && \
for port in 23535 23536 23537 23049 23090; do adb reverse tcp:$port tcp:$port; done
```

The watch runs no LDK node, so it needs no Electrum port. Without `E2E=true` the build silently stays on hosted
regtest. A local wallet is new to that chain, so it starts at 0.

### Funding the test wallet

On the local stack, `receive-paid.xml` funds the watch through its own receive QR. Otherwise, or for an on-chain
deposit, take the deposit address or invoice from the phone app with the same recovery phrase: restore [the test wallet](#the-test-wallet) in a phone dev build on the same Spark network (and change none of its settings there, see [Private settings wallet](#private-settings-wallet)), read the
Spark deposit address at Settings › Advanced › Lightning Connections › Spark (`SparkDepositAddress`), fund it, then
close the phone app before you start the watch again. Two live Spark instances on one seed are unsafe (#2152), so never
keep both open on a wallet you keep; [Two apps on one wallet](#two-apps-on-one-wallet) has the exceptions.

- **Hosted regtest:** send to the deposit address from https://app.lightspark.com/regtest-faucet (up to 50,000 sats per
  deposit). Lightspark mines about once a minute and Spark claims it after 3 confirmations.
- **Local stack:** `../bitkit-docker/spark send <deposit address> <sats>` (it mines a block), or create a Spending
  invoice in the phone app and pay it with `../bitkit-docker/spark pay <invoice>`.

Anyone can move the public test wallet's coins, so the journeys only expect a balance above 0; fund the wallet
again when it is empty.

## The test wallet

The journeys restore the BIP39 test vector phrase, eleven times `abandon` followed by `about`, with no passphrase:

```text
abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about
```

It is a public test phrase: anyone can spend what it holds, so fund it only with regtest coins, and its balance on
hosted regtest changes without notice. The journeys therefore never expect a fixed amount, only a balance above 0.

With a passphrase it is a different wallet. A fixed passphrase would be as public as the phrase, so
`restore-passphrase.xml` makes one up for each run, which gives a wallet nobody has seen and so an empty one:

```bash
PASS="watch$(tr -dc a-z </dev/urandom | head -c 6)"; echo "$PASS"
```

**Recommendation:** for a balance nobody else can move, restore a private 12-word phrase of your own instead and
fund it once (see [Funding the test wallet](#funding-the-test-wallet)), or run the journeys on the
[local `./spark` stack](#local-spark-stack), where the public phrase is yours alone. The journeys work with any
funded 12-word wallet: type your words where they type the test phrase. Never use a phrase that holds real funds.

## Preconditions

Each journey names one of these in its `<description>`.

### Fresh app

No wallet on the watch, on the onboarding screen.

```bash
adb shell pm clear to.bitkit.dev
adb shell am start -n to.bitkit.dev/to.bitkit.wear.ui.MainActivity
```

`android layout` lists `WatchOnboardingLogo` and `WatchOnboardingRestore`, and nothing else.

### Restored wallet

The test wallet restored with no passphrase, its balance loaded, Bitcoin as the large unit.

1. [Fresh app](#fresh-app).
2. Tap `WatchOnboardingRestore`, then `RestoreWords12`.
3. Type the whole phrase with [Typing several words](#typing-several-words).
4. Tap `RestorePassphraseSkip`.
5. Dump `android layout` every 15 s until it lists `WatchHomeBalance`, for up to 5 minutes (see [Backend](#backend)).
6. If `WatchHomeBalanceSymbol` reads `$`, tap `WatchHomeBalanceToggle` once, so it reads `₿`.

A wallet restored by an earlier journey can stay: only [Fresh app](#fresh-app) and `remove-wallet.xml` remove it.

The watch imports the settings backup of whatever phrase it holds, so these journeys count on the public phrase's
backup holding the phone's defaults (Bitcoin first, sats, USD, QuickPay off) or not existing. If the balance shows
another currency or eight decimals, a phone app changed that backup: run the journeys with a private 12-word phrase
of your own instead, which they support (see [The test wallet](#the-test-wallet)). That phrase's phone settings must
be at their defaults too, so not the [Private settings wallet](#private-settings-wallet), whose backup holds
whatever the last settings journey set.

### Private settings wallet

Every journey that changes the phone's settings (`settings-*.xml`, `quickpay-*.xml`) runs on a wallet of its own,
never on the public test phrase. That phrase's settings backup is one object on the hosted staging VSS, shared by
hosted regtest and the local `./spark` stack and by everyone who restores the phrase: fiat first, euros or QuickPay
written there would reach every other watch on that phrase and break the journeys that expect the defaults.

The private wallet is the public test phrase with a passphrase made on this machine. With a passphrase the phrase
is another wallet, with a settings backup of its own, so each machine's settings journeys stay apart from everyone
else's.

The passphrase is not a secret. The phrase it is added to is public and the wallet holds regtest coins of no value;
the passphrase only keeps one machine's settings backup apart from another's. It may show in a layout dump or a
screenshot on your own machine. It still must not leave the machine, since anyone who has it can write to the same
backup: never commit it, never put it in a journey file, a pull request's text or media, and never paste it into an
issue. A screenshot or a recording of the phone's restore screen, or of the watch's passphrase screen, is not PR
media.

1. Make the passphrase, once per machine, in a file outside the repository:

   ```bash
   F=~/.config/bitkit-journeys/settings-passphrase
   mkdir -p "${F%/*}"
   [ -s "$F" ] || LC_ALL=C tr -dc a-z0-9 </dev/urandom | head -c 12 >"$F"
   ```

   It keeps a passphrase that is already there. Twelve lowercase letters and digits are short and plain enough for
   `adb shell input text`, which drops characters from long or dotted strings.
2. Restore it in the phone app, a plain dev build (see [Phone settings on VSS](#phone-settings-on-vss), step 1). From
   a fresh install go through the onboarding to the Restore wallet screen (`RestoreWallet`, then
   `MultipleDevices-button`). For each word, tap its field (`Word-0` to `Word-11`) and run
   `adb shell input text <word>`: eleven times `abandon`, then `about`. Tap `AdvancedButton`, tap `PassphraseInput`
   and type the passphrase:

   ```bash
   adb shell input text "$(cat ~/.config/bitkit-journeys/settings-passphrase)"
   ```

   [Check it](#checking-the-passphrase), then tap `RestoreButton`.
3. Set the phone's settings to where the journeys start: Default Unit Bitcoin, Denomination Modern, Local Currency
   USD and QuickPay off. A new wallet has them already. On a rerun the restore brings back whatever the last run
   left, as the currency first, Classic and EUR after a run that stopped at `settings-import-units.xml`: set them
   back and keep the app open for 20 s, so it uploads them
   ([Phone settings on VSS](#phone-settings-on-vss), steps 3 and 4). Then close the phone app
   (`adb shell am force-stop to.bitkit.dev`).
4. Restore it on the watch: [Restored wallet](#restored-wallet) steps 1 to 3, then tap `RestorePassphraseAdd`
   instead of `RestorePassphraseSkip`, tap `RestorePassphraseInput`, close the keyboard with Back
   ([Typing](#typing)) and run the same `adb shell input text "$(cat …)"` command. [Check it](#checking-the-passphrase),
   tap `RestorePassphraseConfirm` and wait for `WatchHomeBalance`. It reads `0` for a wallet that was never funded;
   on a rerun against a local stack that kept its data it reads what the last run left.
5. Fund it before the phone's settings change: on the local `./spark` stack run `receive-paid.xml` on this wallet
   while the phone's settings are still the ones of step 3. That journey expects "50 000", which is what a watch
   on Bitcoin and Modern shows for a wallet that held nothing; after `settings-import-units.xml` set Classic, the
   same payment reads "0.00050000". On a rerun with at least 12 000 sats left, skip this step.
6. Only now set what a journey asks for on the phone: [Phone settings on VSS](#phone-settings-on-vss).

One private wallet serves all six journeys, in the order of the table: the settings journeys first, then the
QuickPay ones, whose preconditions set the units and the currency back. Remove it from the watch
(`remove-wallet.xml` or [Fresh app](#fresh-app)) before the journeys on the public phrase run again.

To start over with an empty backup, delete `~/.config/bitkit-journeys/settings-passphrase` and begin at step 1: a
new passphrase is a new wallet with no backup and no balance.

#### Checking the passphrase

`adb shell input text` can drop a character, and a passphrase that differs by one names another wallet with no
backup. Check the field before you confirm: the layout dump has to hold the passphrase as typed, so this prints `1`
or more.

```bash
android layout | grep -c -F "$(cat ~/.config/bitkit-journeys/settings-passphrase)"
```

On `0`, select all in the field, delete and type again, with the key events of
[Replacing a word](#replacing-a-word), then check again. The proof that phone and watch hold the same wallet comes
with the first import after step 6: the watch logs `Imported the phone's settings` once the phone wrote its backup.
It logs `Found no settings backup of the phone` when the two differ, and also before the phone ever changed a
setting.

### Phone settings on VSS

The watch never writes settings; it imports the ones a phone app backed up for the same recovery phrase
(Settings sync in [docs/wear.md](../../docs/wear.md)). So a phone has to write them first, once per journey that
names this precondition:

1. Stop the watch emulator if this machine runs one emulator at a time, and start a phone emulator or connect a phone
   ([journeys/README.md](../README.md) has the phone setup). Install a plain dev build of the phone app there with
   `just install`: not an E2E build with `E2E_VSS_SERVER_URL` set, which would back up to a local server the watch
   never reads.
2. Use the [Private settings wallet](#private-settings-wallet) in the phone app, restored there with its
   passphrase. Never restore the public test phrase without that passphrase in a phone app to change its settings.
   The recovery phrase and passphrase must be the same on phone and watch, since they name the backup.
3. Set what the journey asks for in the phone's Settings (`HeaderMenu`, `DrawerSettings`, `Tab-general`):
   - Default Unit (`UnitSettings`): Bitcoin or the currency first, and the denomination (`DenominationModern`,
     `DenominationClassic`).
   - Local Currency (`CurrenciesSettings`).
   - The QuickPay journeys read sats and dollars, so each of them asks for Default Unit Bitcoin, Denomination Modern
     and Local Currency USD besides its QuickPay values: `settings-import-units.xml` leaves the wallet on the
     currency, Classic and EUR.
   - QuickPay (`QuickpaySettings`, past `QuickpayIntro-button` the first time): the switch (`QuickpayToggle`), the
     amount (`QuickpayAmountSlider`, stops $1 to $50) and the daily limit (`QuickpayDailyLimitSlider`, 1× to 50×).
     Tap the slider track above a stop's label, as in `settings/quickpay-payment-pin.xml`.
4. Keep the phone app open and online for 20 s: it uploads the settings about 5 s after the last change. Settings ›
   Security › Data Backups (`BackupSettings`) lists Settings with the time of its last backup.
5. Close the phone app (`adb shell am force-stop to.bitkit.dev` on the phone). The phone and the watch must never be
   open on the same Spark network with this recovery phrase at the same time (#2152); the exceptions, which are
   never this wallet, are in [Two apps on one wallet](#two-apps-on-one-wallet).
6. Start the watch again. It imports the settings when its wallet is ready, at every start and every 5 minutes, but
   not within a minute of the last import and not in ambient mode; a tap on `WatchSettingsSync` on the Settings page
   imports at once, and shows `WatchSettingsSyncFailed` when it could not. Debug builds log
   `Imported the phone's settings`:

   ```bash
   adb logcat -d -s BitkitWear | grep "SettingsSyncRepo"
   ```

**Gotcha:** the public test phrase's backup belongs to everyone who restores it on a dev build, so its settings can
change without notice. That is why no settings journey reads or writes it, and why a phone app that holds the public
phrase without a passphrase, as for [Funding the test wallet](#funding-the-test-wallet), must leave its units, currency and QuickPay at
their defaults.

**Gotcha:** QuickPay pays only a link that the wearer is there for: the send has to be priced within 30 s of the
link, with the watch unlocked, the app on screen and out of ambient mode all that time. A journey that sends its link
to a watch that is asleep, locked or still connecting for longer gets the review and the hold instead. A watch that
is offline gets neither: the flow ends on "Can't pay offline" and the link is dropped (`send-offline-error.xml`).

**Gotcha:** the daily limit is counted per watch and per day on the watch's date, and every run of a paying QuickPay
journey adds to it. After about a dozen runs on one day the next one gets the review and the hold, and
`WatchSendSent` never shows. `remove-wallet.xml` or clearing the watch app's data clears the count; so does the next
day.

**Never install the phone app on the watch or the watch app on the phone:** they share one application id.
`just install` and `just wear-install` each pick a device by `ANDROID_SERIAL`; set it before every install.

### Phone and watch over the debug socket

The `pair-*.xml` journeys run the phone app and the watch app against each other. Two emulators cannot pair over
the Wear Data Layer without a Google account, so debug builds can carry the same protocol over one TCP connection
instead (Pairing › The carrier in [docs/wear.md](../../docs/wear.md)). The watch listens on port 47115 and the
phone connects to it through the host.

1. Build both apps first, one Gradle build at a time and with no emulator running if memory is short:
   `./gradlew :app:assembleDevDebug`, then `./gradlew :wear:assembleDevDebug`.
2. Start the phone emulator (`Bitkit_Phone_API36`) and the watch emulator (`Wear_Large_Round_API37`), and note
   their serials as `PHONE` and `WATCH`. Never install one app on the other device: the two share an application
   id, so `adb install` would replace the app that is there.
3. Install each app on its own device, open each once so its files directory exists, then turn the socket on and
   bridge the port:

```bash
adb -s $PHONE install -r app/build/outputs/bitkit/devDebug/<the universal phone apk>
adb -s $WATCH install -r wear/build/outputs/apk/dev/debug/wear-dev-x86_64-debug.apk
adb -s $PHONE shell run-as to.bitkit.dev touch files/wearlink-socket
adb -s $WATCH shell run-as to.bitkit.dev touch files/wearlink-socket
adb -s $WATCH forward tcp:47115 tcp:47115     # host port -> the watch's listener
adb -s $PHONE reverse tcp:47115 tcp:47115     # the phone's loopback -> host port
adb -s $PHONE shell am force-stop to.bitkit.dev
adb -s $WATCH shell am force-stop to.bitkit.dev
```

4. Start the watch app, then the phone app. Both log `Using the debug socket link transport` (the watch under
   `BitkitWear`, the phone in its app log). The sheet behind the phone's Settings › General › Watch then names the watch
   "Debug socket" as ready to pair.

Notes:

- `adb forward` and `adb reverse` are lost when an emulator restarts; run those two lines again. `pm clear` deletes
  the `wearlink-socket` file with the rest of the app's data, so [Fresh app](#fresh-app) needs the `touch` again
  after the app was opened once.
- The phone needs a wallet: create one in the app's onboarding. It needs no funds for the pairing journeys.
- The phone needs a PIN to send its wallet to a watch (Settings › Security › PIN Code; the journeys use 1111, with
  biometrics off). Without one that pairing ends on "Set a PIN in Bitkit first, then pair your watch."
  (`pair-receive-wallet-no-pin.xml`). Pairing with a watch that already holds the wallet needs none.
- **The phone starts every pairing.** The watch has no button that opens its Pair screen: neither onboarding nor
  its Settings page offers one. On the socket the phone's Pair Watch (`PairedWatchPair`), or the Pair prompt's Pair
  (`PairedWatchPromptPair`), sends the `bitkitwear://pair` link as one frame, and the watch's debug build starts its
  activity with it, standing in for the remote launch. So a journey taps Pair on the phone and waits for
  `WatchPairScreen` on the watch, which must have its app open (step 4) so its socket listens. The link opens the
  Pair screen above Home or onboarding only, never during the restore.
- **The Pair prompt.** A phone with a wallet and no paired watch shows "Pair Your Watch" (`PairedWatchPrompt`) on
  Home about 2 s after Home shows with the socket connected, or after the socket connects while Home shows; if it
  does not show, leave Home and come back. It shows at most once per app start and once per watch: Later notes the
  watch, and so does a pairing that succeeds, while a Pair that fails (no PIN, a timeout, a cancel) lets it return
  on the next app start. The socket's watch has one node id, so on one phone install it shows once. The pair
  journeys that start on Home wait 3 s and tap Later (`PairedWatchPromptLater`) when it shows; run `pair-prompt.xml`
  first, as Later rules it out. To see it again (`pair-prompt.xml`,
  `pair-prompt-later.xml`), with no watch paired, delete the phone's link store and restart the app:
  `adb -s $PHONE shell run-as to.bitkit.dev rm -f files/datastore/watch_link.json`, then
  `adb -s $PHONE shell am force-stop to.bitkit.dev`. Never delete it while paired: it holds the pairing's record.
  [Fresh app](#fresh-app) on the phone deletes it too.
- The watch's code screen has one button, Match (`WatchPairConfirm`). It has no cancel button: swipe the screen
  away (Watch gestures, swipe-to-dismiss).
- An emulator's Keystore cannot be attested against Google's roots, so the phone's Watch sheet shows
  `PairedWatchUnverified` when it is about to send the wallet. A release build refuses there. Google's list of
  revoked attestation certificates is only read for a watch whose attestation was verified, so never here.
- The socket stands in for the carrier only. Everything above it is the real protocol, with the real Keystore
  keys of each emulator.
- To go back to the Data Layer, delete the file on both devices and restart both apps.

#### Two apps on one wallet

Two live Spark instances on one seed are unsafe until #2152 is resolved, so everywhere else in this file the phone
app is closed before the watch app opens on the same wallet. The journeys of this section cannot keep that rule:
after a pairing both apps are open on one wallet. They are allowed under these conditions only, and never with
[the test wallet](#the-test-wallet), the [private settings wallet](#private-settings-wallet) or any wallet you
keep:

- **The `pair-*.xml` journeys** use a wallet created in the phone's onboarding for the run, with no funds, and make
  no payment. Wipe both apps when the run is over ([Fresh app](#fresh-app)).
- **The two shared-guard journeys** (`send-phone-invoice-guard.xml`, `quickpay-shared-daily-limit.xml`) receive and
  pay on both devices, so they run **only on the local `./spark` stack, with throwaway funds**: the watch as in
  [Local ./spark stack](#local-spark-stack), the phone as in the `spark-regtest` skill
  (`.claude/plugins/spark-regtest`), with the same `SPARK_LOCAL_CONFIG_B64`. Never run them on hosted regtest or
  any other Spark network. Build both apps for the local stack before the first pairing journey of the chain, so
  the wallet never exists on a hosted network. The two share one Spark balance; fund it once. Run each `adb
  reverse` of the stack's ports on both devices, with `-s`.
- **Afterwards**, compare the Spark balance on the two devices once both have synced. If they differ, or a send
  ends in an error no step expects, note it against #2152 with the journey and step, and start over from a new
  wallet: `../bitkit-docker/spark down`, then `up`, and [Fresh app](#fresh-app) on both devices.

The pairing these journeys need is one wallet on both devices, paired: `pair-receive-wallet.xml` alone leaves
that, and so does `pair-same-wallet.xml` after it. `pair-unpair-from-watch.xml` leaves the same wallet on both
devices but unpaired: pair again with `pair-same-wallet.xml` before these journeys.

### Restart

The journeys restart the app with:

```bash
adb shell am force-stop to.bitkit.dev
adb shell am start -n to.bitkit.dev/to.bitkit.wear.ui.MainActivity
```

The balance comes back within about 10 s, once the loading ring stops.

## Typing

The Wear OS keyboard swallows `adb shell input text` while it is open, and it fills the whole screen. Check whether it
is open with:

```bash
adb shell dumpsys input_method | grep -m1 mInputShown     # mInputShown=true: the keyboard is open
```

To type `<word>` into a field:

1. Make the keyboard open on that field. A new word screen opens it by itself. Otherwise tap the field's tag
   (`RestoreWordInput`, `RestorePassphraseInput`), which focuses the field and opens it.
2. Close it with `adb shell input keyevent KEYCODE_BACK`. The field keeps its focus. Press Back only while the keyboard
   is open: with it closed, Back leaves the screen.
3. `adb shell input text <word>`
4. On a word screen, `adb shell input keyevent KEYCODE_ENTER` accepts the word and moves on. On the passphrase screen
   Enter only closes the keyboard, so tap `RestorePassphraseConfirm` instead.

A word screen with an empty field opens the keyboard; a word screen with text in place (on Review, or after swiping
back) does not.

### Typing several words

On a new word screen, this types each word and moves on, and leaves the next empty word screen with its keyboard open:

```bash
for w in abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about; do
  adb shell input keyevent KEYCODE_BACK; sleep 1
  adb shell input text "$w"
  adb shell input keyevent KEYCODE_ENTER; sleep 1.5
done
```

Drop words from the front of the list to start later in the phrase. Check `RestoreProgress` afterwards: a word that
did not land leaves it short.

### Replacing a word

To replace the text of a word that is already filled in (keyboard closed): tap `RestoreWordInput` (the keyboard
opens), press Back, then select all and delete, then type:

```bash
adb shell input keycombination KEYCODE_CTRL_LEFT KEYCODE_A
adb shell input keyevent KEYCODE_DEL
adb shell input text about
adb shell input keyevent KEYCODE_ENTER
```

Tapping a filled field puts the cursor where you tapped, so deleting with `KEYCODE_DEL` alone leaves part of the word.

## Payments

### Reading the receive invoice

`android layout` cannot read a QR code. Debug builds log the invoice the receive QR shows, in lowercase:

```bash
adb logcat -d -s BitkitWear | grep -o "Showing invoice '[^']*'" | tail -n 1 | cut -d "'" -f 2
```

Each new invoice logs a new line (debug builds only; verified on the API 37 emulator), so the last line is the invoice on screen.

### Holding to pay

The review's pay button (`WatchSendHold`) pays only when held for about 1.2 s; a tap does nothing. Hold it with a
swipe that does not move, for as long as its last argument says, at the `center` that `android layout` gives for the
button:

```bash
adb shell input swipe <x> <y> <x> <y> 2000     # held 2 s: the ring fills and the payment goes out
adb shell input swipe <x> <y> <x> <y> 500      # released after 0.5 s: the ring empties and nothing is paid
```

### Local invoices

From the bitkit-docker checkout, `./spark invoice <sats>` prints a BOLT11 invoice of Alice's node, which the watch
pays out of Spark, and `./spark pay <invoice> <sats>` pays a watch invoice from Alice (the amount is needed, the
watch's invoices are amountless). Hand an invoice to the watch as a link, never by typing it:

```bash
adb shell am start -a android.intent.action.VIEW -d "lightning:<invoice>" to.bitkit.dev
```

### Hold invoices

A hold invoice stays unpaid until its receiver claims or cancels it, which is how a journey makes a payment stay
pending for as long as it needs. Alice's node makes one for a payment hash whose preimage you keep. From the
bitkit-docker checkout that runs the local stack, the one with the `spark` script and `spark-regtest/compose.yml`
(the same directory `./spark up` ran in, so `docker compose` finds the project):

```bash
ALICE="docker compose --profile spark exec -T spark-ldk-alice ldk-server-cli --config /local/ldk-alice.toml --base-url localhost:3536"
PREIMAGE="$(openssl rand -hex 32)"
HASH="$(printf %s "$PREIMAGE" | xxd -r -p | sha256sum | cut -d ' ' -f 1)"
$ALICE bolt11-receive-for-hash "$HASH" 1000sat | jq -r .invoice     # the hold invoice of 1 000 sats
$ALICE bolt11-claim-for-hash "$PREIMAGE" -p "$HASH"                 # claim: the payment settles
$ALICE bolt11-fail-for-hash "$HASH"                                 # cancel: the payment fails
```

The three subcommands and their arguments are those of the `ldk-server-cli` in the stack's Alice container
(image `bitkit-spark-ldk-server:7b61242`), checked against its help: `bolt11-receive-for-hash <PAYMENT_HASH>
[AMOUNT]`, `bolt11-claim-for-hash <PREIMAGE> [-p <PAYMENT_HASH>]` and `bolt11-fail-for-hash <PAYMENT_HASH>`. A
stack on another image may differ; `$ALICE --help` lists what it has.

Claim or cancel only after the watch paid: before that there is nothing to claim. Each invoice takes one of the
two, once. Keep the three values until the journey is over: a payment that is neither claimed nor cancelled stays
pending on the watch, with its amount out of the balance, until the invoice's hold runs out.

`send-hold-invoice-pending.xml` makes the pending payment, and each of the other hold invoice journeys starts from
the payment it leaves, so run it again before each of them and hand its values on. The one chain is
`send-pending-reopen.xml`, which leaves the payment pending: `send-paid-reopen.xml` can follow it directly.

The watch reports such a payment as "Pending" (`WatchSendPending`) about 10 s after the hold to pay and shows it
for 5 s. How it ended shows for 2 s as one element, `WatchOutcomeSent` or `WatchOutcomeFailed`, whose content-desc
is the status and the amount, such as "Sent, ₿ 1 000"; the screen beneath is not listed meanwhile. It shows over
whatever screen is up, except a send flow past its loading ring and the receive QR, which it waits for the wearer
to leave. A pending result that is still on screen takes the outcome itself (`WatchSendSent`, or
`WatchSendError`). Both are short, so read the layout at least once a second while waiting for them; the log line
`Resolved watched payment '<id>' as 'COMPLETED'` (or `'FAILED'`) under the `BitkitWear` tag stays as evidence.
The watch stays connected for a pending payment for up to 3 minutes after the send, also off screen; an outcome
that arrives after the app paused shows when the app is next opened and synced, and one that was found off screen
shows at the next open also when Android stopped the app's process in between.

## Tiles

The system draws a tile, so `android layout` does not list what it shows; check it from a screenshot. Add, show and
remove the Bitkit tile with the Wear OS debug broadcasts:

```bash
adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation add-tile \
  --ecn component to.bitkit.dev/to.bitkit.wear.tile.BalanceTileService
adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SYSUI --es operation show-tile --ei index 0
adb shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation remove-tile \
  --ecn component to.bitkit.dev/to.bitkit.wear.tile.BalanceTileService
```

`add-tile` prints the index the tile took; pass that one to `show-tile` when other tiles are added.
Wait about 5 s after `show-tile` before a screenshot: an earlier one can catch the watch face mid-transition. The
Receive edge button is at about (227, 400) on the large screen. Adding the tile again (remove, then add) makes the
system ask the app for it at once; the app also asks the system to redraw it whenever the balance or the wallet's
status changes.

## Watch gestures

Coordinates are pixels. The 227 dp screen is 454 px square (centre 227), the 192 dp screen 384 px (centre 192).

| Gesture | 227 dp (`Wear_Large_Round_API37`) | 192 dp (`Wear_Small_Round_API34`) |
| --- | --- | --- |
| Pager to the next page (swipe left) | `adb shell input swipe 400 227 60 227 300` | `adb shell input swipe 340 192 50 192 300` |
| Pager to the previous page (swipe right) | `adb shell input swipe 100 227 420 227 300` | `adb shell input swipe 85 192 355 192 300` |
| Swipe-to-dismiss (back) | `adb shell input swipe 20 227 400 227 300` | `adb shell input swipe 15 192 340 192 300` |
| Rotary crown, scroll down | `adb shell input rotaryencoder scroll --axis SCROLL,-3` | same |
| Rotary crown, scroll up | `adb shell input rotaryencoder scroll --axis SCROLL,3` | same |
| Ambient on | `adb shell input keyevent KEYCODE_SLEEP` | same |
| Ambient off | `adb shell input keyevent KEYCODE_WAKEUP` | same |
| Leave the app | `adb shell input keyevent KEYCODE_HOME` | same |
| Return to the app | `adb shell am start -n to.bitkit.dev/to.bitkit.wear.ui.MainActivity` | same |

- A pager swipe must start away from the left edge: a swipe from the edge is swipe-to-dismiss, which goes back, and
  on the Balance page leaves the app.
- A negative rotary value scrolls the content up, revealing what is below.
- `KEYCODE_SLEEP` puts the watch in ambient mode only when the always-on screen is on (Settings › Display ›
  Always-on screen; on by default on the emulators). With it off, the screen goes dark and the app stops instead.
- Ambient mode keeps the app on screen. Leaving the app is different: a restore under way drops its words within
  about a second, and the wallet disconnects from Spark 10 s later and reconnects on return (Background in
  [docs/wear.md](../../docs/wear.md)).

## Media

Screenshots, for a step the journey marks as a screenshot check:

```bash
android screen capture -o shot.png
```

Screen recordings, up to 170 s (the recorder stops at 180 s). The recording takes the screen's own size: 454 px
square on the large emulator, 384 px on the small one. Start the recorder in the background, run the steps, then
stop it and wait for it to finish writing before pulling the file: a file pulled while `screenrecord` still writes
has no `moov` atom and does not play.

```bash
adb shell 'screenrecord --time-limit 170 /sdcard/<name>.mp4' &
REC=$!
# ... run the journey's steps ...
adb shell pkill -INT screenrecord
wait "$REC"
sleep 2
adb pull /sdcard/<name>.mp4
adb shell rm /sdcard/<name>.mp4
grep -q moov <name>.mp4 || echo "<name>.mp4 has no moov atom: record it again"
```

Debug builds record every screen. Release builds record the word, passphrase and Pair screens as black frames
(`FLAG_SECURE`); manual test 8 under [Manual tests on a physical watch](#manual-tests-on-a-physical-watch) checks it.

## On a physical watch

Every journey here runs on a real watch; none needs an emulator-only command.

### Connecting

1. On the watch: Settings › System › About › Versions, tap Build number seven times. Then Settings › Developer options:
   turn on ADB debugging and Wireless debugging, and keep the watch on the same Wi-Fi as the computer.
2. Wireless debugging › Pair new device shows a pairing code and an `ip:port`:

   ```bash
   adb pair <ip>:<pairing port>          # enter the six-digit code
   adb connect <ip>:<port>               # the port on the Wireless debugging screen, not the pairing port
   export ANDROID_SERIAL=<ip>:<port>
   just wear-install
   ```

3. Keep the watch on its charger or on the wrist, awake: Wi-Fi debugging drops when the watch turns Wi-Fi off to save
   power, and `adb connect` has to be run again.

### What differs

- **Rotary input.** A real crown (Pixel Watch) or a rotating bezel (Galaxy Watch) sends rotary events with its own
  step size; turn it instead of running `rotaryencoder`. One bezel click is not one `SCROLL` unit, so check the result,
  not the amount.
- **Screen size.** Read the size with `adb shell wm size` and scale the gesture coordinates: start the pager swipe at
  about 88% of the width, end it at about 13%, and keep the swipe-to-dismiss start within 5% of the left edge.
- **Ambient.** Lowering the wrist or covering the screen with a palm enters ambient mode as `KEYCODE_SLEEP` does;
  either works.
- **Wrist detection and screen lock.** With a screen lock, taking the watch off locks it, and the app disconnects
  Spark (see Locking in [docs/wear.md](../../docs/wear.md)). Keep the watch on the wrist, or run the journeys without a
  screen lock.
- **Network.** An LTE watch reaches hosted regtest without Wi-Fi or the phone; one without LTE goes through Wi-Fi or
  the phone's Bluetooth proxy, which makes the first sync slower.
- **Screenshots and screen recordings** work over adb as on the emulator. In a release build the secure screens
  come out black.

## Offline

Airplane mode takes the watch offline: `adb shell cmd connectivity airplane-mode enable`, and `disable` to come back.
On the API 37 emulator, `adb shell svc wifi disable` is not enough: the emulator's cellular network stays the default
network. Spark's sync still returns at once offline, with a network error, and the app reads that error (see Offline
in [docs/wear.md](../../docs/wear.md)). Turn airplane mode off again after a journey that turns it on.

## NFC

The emulators have no NFC, so the NFC hint is hidden there in every state (no adapter). On a physical watch it shows
only on a ready wallet: `NfcHint` with NFC on, `NfcHintDisabled` with NFC off (`adb shell svc nfc disable` and
`enable`). `nfc-hint-states.xml` checks both and is physical-only. The manifest requires `android.hardware.nfc`, a
Play filter that `pm install` ignores, so `just wear-install` works on the emulators. `dumpsys package` does not list
required features, so `nfc-required.xml` reads them from the installed APK with `aapt2`, taken from the newest SDK
build tools installed:

```bash
AAPT2="$(ls -d "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"/build-tools/*/ | sort -V | tail -n 1)aapt2"
```

### Tags and taps

The emulators read no tag and offer none, so two things stand in for a tap there:

- **A tapped tag.** `nfc-pay-background.xml` sends the intent Android's tag dispatch would send, with the request as
  its data. The real intent always carries the tag (`EXTRA_TAG`) and its message (`EXTRA_NDEF_MESSAGES`), which `adb`
  cannot build; the app reads the message when it is there and the data otherwise, so the journey takes a path no
  real tap takes, and only unit tests cover the message (`LaunchRequestTest`). `adb` also adds
  `FLAG_ACTIVITY_NEW_TASK` and names the package; the NFC stack starts the activity without that flag and by the
  filter alone, so the journey shows neither where a real tap arrives (`MainActivity` is `singleTask` for that,
  manual tests 1e to 1h) nor Android's chooser. The filter's uppercase `BITCOIN` and `LIGHTNING` entries match
  only such an `adb` or app intent: Android lowercases a tag record's scheme. The journey passed on the API 37
  emulator while `MainActivity` was `singleTop`. The activity is `singleTask` now, which changes how every wear
  journey that starts it arrives (`onNewIntent`), so the journeys must be re-run under `singleTask`.
  Re-run under `singleTask` at `7ac718aad` on the local stack: passed, along with send-deeplink-bolt11, send-own-invoice-guard, send-offline-error, receive-qr, receive-paid, tile-balance, nfc-required and restore-background-drops-words.

  ```bash
  adb shell am start -a android.nfc.action.NDEF_DISCOVERED -d "lightning:<invoice>" to.bitkit.dev
  ```

- **The receive tag and its hint.** Without an NFC adapter the receive QR never offers its tag and shows no hint
  (`WatchReceiveNfc` and `WatchReceiveNfcOff` are not listed). The offer's lifecycle and the hint are covered by unit
  tests and by the `PreviewNfc` and `PreviewNfcOff` previews of `ReceiveQrScreen`; see docs/wear.md › NFC › Checked
  where.

### Manual tests on a physical watch

These need a capability the journey environment lacks: an NFC radio on the watch, and a second NFC device to tap.
Run them on a physical watch with NFC on, unlocked and on the wrist, with a dev build
([On a physical watch](#on-a-physical-watch)) and a funded wallet on hosted regtest, and a phone with a dev build of
the phone app on **another** wallet: the two apps do not know each other's invoices before pairing, and with the
same wallet the phone's invoice would be the watch's own. Debug builds log the tag's offer under `BitkitWear`
(`Started the NFC tag`, `Stopped the NFC tag`).

1. **Tap pays from the background.** On a phone on Android 15 or later, open Receive with an amount of 1 000 sats,
   so that it offers its NFC tag and stops polling for tags (below 15 it keeps polling and reads the watch first).
   On the watch leave Bitkit (press the crown) and keep the screen on. Hold the watch to the back of the phone.
   - Expected: Bitkit opens on the watch on the review with "1 000" and the hold to pay; nothing is paid before the
     hold. Holding pays, and the phone shows the payment as received.
   - 1a. Keep the watch on the phone for 10 s after the review shows: the review stays, and no second review or
     chooser opens.
   - 1b. With Bitkit open on the Balance page instead of in the background: the same review opens.
   - 1c. With the watch's screen off, hold it to the phone for 5 s: nothing opens, as Android reads no tag with
     the screen off. Wake the screen with the watch still on the phone: the review opens once, without lifting the
     watch and tapping again.
   - 1d. A printed or written NFC tag with one URI record `lightning:<invoice>` gives the same result as 1.
   - 1e. One activity, one task: after 1 and again after 1b, run
     `adb shell dumpsys activity activities | grep -c 'Hist.*to.bitkit.wear.ui.MainActivity'`. Expected: it prints
     1, and the watch's Recents show Bitkit once: the tap reached the running activity and made no second one.
   - 1f. Tap again during Sending: start a payment as in 1 with a second tag at hand (another invoice). Lift the
     watch off the phone when the review shows and wait 3 s, so the watch reads tags again, then hold to pay and
     tap the second tag while the bolt and ring show. Expected: the sending screen stays and ends on "Sent", and
     no second review opens; the log lists "Dropped launch request 'Send' during a send", unless the tap came
     while the watch still held off repeats of the first tag, when Android sends nothing and nothing is logged.
     If "Sent" shows before the second tap, run it again. Lifting and tapping the second tag after the flow
     closed opens its review.
   - 1g. Tap with Bitkit open from the launcher: open Bitkit from the launcher, open a payment link from the
     phone or `adb` so a review shows, then tap a tag with another invoice. Expected: the tag's review replaces
     the first in the same activity; Recents shows Bitkit once, and nothing of the first link is paid.
   - 1h. A link from another app's task, where the watch has an app that opens a `lightning:` link without a new
     task, as a notes or browser app that shows links; skip it otherwise, since `adb` always adds a new task.
     With Bitkit running, open the link from that app. Expected: the review opens in Bitkit's own task, and
     Recents shows Bitkit once.
   - 1i. A tag the watch refuses: write `bitcoin:<address>?req-foo=1` as one URI record to a tag and tap it.
     Expected: "Not supported" with OK (`WatchTagRefused`), once, however long the watch stays on the tag; OK
     returns to Home.
   - 1j. Another wallet's tag, read in the app: on the phone open the Receive of another wallet app that offers an NFC
     tag (Wallet of Satoshi, or Bitkit on a phone below Android 15), with Bitkit open on the watch's Balance page.
     Expected: the same review opens.
   - 1k. The same with Bitkit in the background on the watch. Expected: nothing opens, as that phone keeps polling
     and reads the watch; open Bitkit and tap again, as in 1j.
   - 1l. A tag that is no payment link, read in the app: with Bitkit on the Balance page, tap a tag holding a website
     link. Expected: nothing opens and no "Not supported" shows.
   - 1m. Reading on another screen: repeat 1j with Bitkit open on the Activity page, then on a payment's detail.
     Expected: the same review opens. On the receive QR instead, the watch reads nothing and the phone, in its Send
     scanner, reads the watch's invoice (case 4).
   - 1n. Two record layouts, with Bitkit open and again in the background: a tag whose one record is a Text record
     holding `lightning:<invoice>`, and a tag whose first record is of another kind (a MIME record) followed by a
     URI record `lightning:<invoice>`. Expected: nothing opens for either, in both states.
2. **QuickPay on a tap.** With QuickPay on in the phone settings the watch imported and an amount within its limit
   (the private settings wallet, see [Phone settings on VSS](#phone-settings-on-vss)), repeat 1 with a tag of
   another wallet.
   - Expected: the send goes out without the review and ends on "Sent"; the log lists "Skipped the hold to pay
     under QuickPay".
3. **Offline tap.** Turn the watch's Wi-Fi and Bluetooth off, wait for the offline icon on the Balance page, then
   tap as in 1.
   - Expected: "Can't pay offline" with OK; nothing is paid when the network returns.
4. **The phone pays the watch's receive QR.** On the watch open Receive and the QR. On the phone open Send and its
   NFC scanner, and hold the phone to the watch.
   - Expected: below the QR the NFC hint animates (`WatchReceiveNfc`); the phone reads the watch's invoice and
     opens its amount entry (the invoice is amountless); after the phone pays, the watch shows the check with the
     amount.
   - 4a. The hint is clear of the QR's white square, and the phone's camera still scans the QR.
   - 4b. `adb shell svc nfc disable`: the hint turns dimmed and slashed (`WatchReceiveNfcOff`), the phone reads
     nothing, and a tap on the hint opens the NFC settings. Run `adb shell svc nfc enable` and swipe back from the
     NFC settings to the QR: the hint animates again and the phone reads the invoice.
   - 4c. Leave the QR showing until the watch's screen is off, and wait until the invoice expired (1 h; the log's
     "Showing invoice" line dates it). Wake the watch, and open Bitkit if the watch face shows: it returns on the
     receive screen. Expected: the loading ring, then a new QR, or the QR-hidden icon that shows the new QR on a
     tap (a screen that went off without ambient mode keeps the QR resting); the log lists a second "Showing
     invoice" with another invoice; the phone's scanner never reads the old one.
5. **The tag stops with the QR.** With the QR showing, check with the phone's scanner that each of these ends the
   tag (the phone reads nothing, and the log lists "Stopped the NFC tag"): swiping back to the Receive page;
   pressing the crown; covering the watch until it goes ambient; waiting 2 min until the QR rests; after a payment,
   while the check shows.
   - Expected: nothing is read in any of them, and tapping the resting screen, waking the watch or tapping the
     check for a new invoice brings the tag back with the QR.
   - 5a. A tag tapped on the QR: with the QR showing, tap the watch on a payment tag as in 1. Expected: the review
     opens above Home in place of the QR, and the log lists "Stopped the NFC tag"; the phone's scanner reads
     nothing from the watch while the review shows.
   - 5b. Recreation: with the QR showing, change the watch's font size or language in its settings and return.
     Expected: the same QR shows, the log lists "Stopped the NFC tag" and then "Started the NFC tag" once each,
     and the phone reads the invoice again.
6. **The watch's own tag.** Read the invoice of the watch's receive QR from the log
   ([Reading the receive invoice](#reading-the-receive-invoice)), write `lightning:<invoice>` as one URI record to a
   blank NFC tag with any tag-writing app on the phone, and tap the watch on that tag.
   - Expected: "Can't pay own invoice" with OK, and no hold to pay.
7. **TalkBack says how a pending payment ended.** Its setup is not this section's: it needs the local `./spark`
   stack, for Alice's hold invoice ([Hold invoices](#hold-invoices)), with the watch's wallet funded on it, and no
   phone and no NFC, so the emulator works too. It is a manual test only because the journey environment cannot
   hear TalkBack: turn TalkBack on and run `send-hold-invoice-pending.xml` by hand twice. The first time claim the
   payment while "Pending" still shows, the second time after it closed, from the Balance page.
   - Expected: the first time TalkBack says "Sent" as the line changes; the second time it says "Sent, ₿ 1 000"
     once as the check appears, and nothing of the screen beneath can be focused meanwhile. Cancelling in place of
     claiming gives "Payment failed" and "Payment failed, ₿ 1 000". Not run yet.
8. **Release builds block screenshots.** It needs a release build, which is built for ARM only, so a physical watch:
   install a release-signed build, tap Restore, then 12, and take a screenshot of the word entry screen. Swipe back
   and take another.
   - Expected: the first is entirely black, and `android layout` still lists `RestoreWordInput`; the second shows
     "How many words?". The Pair screen's code is black the same way. A debug build captures all three.

## Manual tests for pairing

These need capabilities the journey environment lacks: a watch paired with the phone over the Wear Data Layer,
which needs the companion app and a Google account, and a watch with a hardware Keystore. Run them with a phone
and a physical Wear OS watch that are paired in the system, both with builds of the same flavor signed with the
same key. Tests 1 to 8 and 10 to 14 use dev builds without the `wearlink-socket` file; tests 3a and 9 need release-signed
builds (`assembleDevRelease` of both apps with a local keystore).

1. **Discovery.** With the watch connected and Bitkit installed on it, open Settings › General › Watch on the phone.
   - Expected: the line names the watch as ready to pair and Pair is enabled.
   - 1a. With Bitkit not installed on the watch: the line asks to install Bitkit on it and Pair is disabled.
   - 1b. With the watch out of Bluetooth range but online over Wi-Fi: the line says the watch is not reachable and
     to keep it nearby with Bluetooth on, never to install Bitkit, and Pair is disabled. Note whether the Data
     Layer reports the node at all.
   - 1c. Open the sheet with the watch disconnected, then connect it: within a few seconds the line names it as
     ready, without reopening the sheet.
2. **Pair two holders of one wallet.** Restore the phone's wallet on the watch by typing the phrase. Tap Pair on
   the phone.
   - Expected: the watch app comes to the front on its Pair screen by itself; both screens show the same six
     digits; after Match on the watch and Pair on the phone both say paired; the phone shows the watch's name, "holds
     your full wallet" and its key's verdict.
   - 2a. Note the verdict (StrongBox, secure hardware or not verified) per watch model.
   - 2b. With the watch app closed before tapping Pair: it opens on the Pair screen.
3. **Set a watch up from the phone.** Remove the wallet from the watch, which then shows onboarding with no button
   to pair. Tap Pair on the phone. Set a PIN on the phone first.
   - Expected: the phone warns that pairing sends the recovery phrase; Pair asks for the PIN; the watch opens Home
     with the phone's balance after its first sync.
   - 3a. Release-signed builds on a watch with a locked bootloader: the same, and the phone's Watch screen shows
     the key verified in StrongBox or secure hardware. This is the only check of the attestation on real hardware.
   - 3b. Dev builds on a watch emulator connected to a physical phone, or any watch with an unlocked bootloader,
     with a release-signed phone build: the phone says the watch's secure hardware could not be verified and that
     the wallet was not sent, and the watch stays without a wallet.
   - 3c. Cancel the PIN: nothing is sent and the watch keeps waiting.
   - 3d. Release-signed builds, the phone in airplane mode with Bluetooth back on: the phone says it could not
     check the watch's secure hardware and to connect to the internet, and the watch stays without a wallet.
     Online again, the same pairing sends the wallet.
   - 3e. Without a PIN on the phone: the phone says to set a PIN in Bitkit first, and nothing is sent.
   - 3f. Tap Pair on the phone and Cancel at once, three times in a row: the watch's Pair screen does not open by
     itself with a code nobody confirms, and a fourth try is not refused with "Too many attempts".
   - 3g. With the watch app closed and the watch on onboarding before tapping Pair: the watch app opens on its Pair
     screen above onboarding.
4. **Different wallet.** Restore another wallet on the watch and pair: both say "different wallet".
5. **Unpair a watch that is away.** Paired, close the watch app and lock the watch. On the phone tap Unpair, which
   also erases the watch's wallet.
   - Expected: within seconds the watch's wallet is gone; opening the app shows Wallet removed; the phone's row
     reads Not paired.
   - 5a. With the watch switched off: the phone shows the pending removal; switch the watch on and it erases
     itself once it reconnects, without the app being opened.
   - 5b. Tap Stop Waiting before switching the watch on: the phone forgets the watch, and the watch still erases
     itself when it reconnects.
   - 5c. Force-stop the watch app the moment the phone's erase is confirmed (`adb shell am force-stop`): at its
     next launch the watch shows Wallet removed. The phone never reads "Not paired" while the watch still holds
     its wallet; it may keep showing the erase as waiting, which Stop Waiting ends.
6. **Settings push.** Paired, turn QuickPay off on the phone with the watch connected.
   - Expected: a small invoice on the watch asks for the hold within seconds; the phone shows the watch's settings
     as up to date.
   - 6a. With the watch out of range: the phone shows "Settings not on watch yet"; back in range the watch follows
     without either app being opened.
7. **Unpair from each side**, and removing the wallet on the watch: the other side shows not paired each time.
8. **Wipe the phone's wallet** (Settings › Reset): the watch shows not paired and keeps its wallet.
9. **Release build has no socket.** With the `wearlink-socket` file created by hand in a release-signed build's
   data (rooted device or emulator): the app still uses the Data Layer, and nothing listens on port 47115.
10. **Shared guards over the Data Layer.** Paired over the system's Data Layer as in test 2, with both builds on
    the local `./spark` stack and throwaway funds, never on hosted regtest
    ([Two apps on one wallet](#two-apps-on-one-wallet)); both devices reach the stack through `adb reverse`.
    - 10a. Make an invoice on the phone's Receive and open it on the watch (an NFC tag or the phone's share sheet):
      "Can't pay own invoice". The same the other way round: the phone's toast "Cannot Pay Own Invoice".
    - 10b. With QuickPay at $5 and 1×, pay $3 by QuickPay on the phone, then a $3 invoice on the watch: the watch
      asks for the hold.
    - 10c. With the watch out of range, make an invoice on the watch and open it on the phone: the phone pays it
      while the two are apart (known gap); back in range and after a few seconds, a second watch invoice is refused.
    - Not run yet.
11. Retired: Pay on Watch was removed from the phone.
12. **Install prompt.** A phone with a wallet and a connected watch without Bitkit, whose listing has a watch build
    (internal testing at least; none exists until #2152 is resolved). Open the phone app on Home.
    - Expected: within a few seconds "Bitkit on Your Watch" (`WatchInstallSheet`); Install opens Bitkit's Play
      listing on the watch and the phone toasts "Continue on your watch." (with the watch out of reach it toasts
      that the watch is not reachable and the sheet stays); the sheet never shows again, also after Later. The Watch sheet then offers Install on
      Watch (`PairedWatchInstall`), which opens the same listing.
    - 12a. A watch with Bitkit, or no watch: no install sheet (a watch with Bitkit gets the pair prompt, test 14).
      A mainnet build with Dev Settings › Watch › Enable Watch on Mainnet off: no sheet.
    - Not run yet.
13. Retired: the watch has no QuickPay limits of its own any more.
14. **Pair prompt over the Data Layer.** A phone with a wallet and a PIN, no paired watch, and a connected watch with
    Bitkit, whose prompt was never shown (a phone app on a fresh install). Open the phone app on Home.
    - Expected: within a few seconds "Pair Your Watch" (`PairedWatchPrompt`); Pair opens the Watch sheet on the
      pairing and the watch app comes to the front on its Pair screen by itself, also with the app closed; the codes
      match, and a watch without a wallet is sent one only after Match, Pair and the PIN.
    - 14a. Later, then restart the phone app: no prompt. Unpair a watch paired from the prompt, restart: no prompt.
    - 14b. A watch without Bitkit, a watch reached only through the cloud, a paired watch, or a mainnet build with
      Dev Settings › Watch › Enable Watch on Mainnet off: no pair prompt.
    - 14c. On a phone without a PIN, Pair ends on "Set a PIN in Bitkit first, then pair your watch."; set the PIN
      and restart the phone app: the prompt shows again. With two watches with Bitkit, Pair pairs the one offered.
    - 14d. With the phone on Home and no prompt shown since the app started, connect the watch (Bluetooth on, or
      install Bitkit on it): the prompt shows within a few seconds, without leaving Home. After Later, wipe the
      phone's wallet, create one and restart the phone app: the prompt shows again.
    - Not run yet.
15. **Switch off with a watch paired (mainnet).** Mainnet builds, the watch's with `WEAR_MAINNET=true`, dev mode on and
    Dev Settings › Watch › Enable Watch on Mainnet on, paired as in test 2 or 3 with a throwaway wallet without funds.
    Turn the switch off, then restart the phone app.
    - Expected: Settings › General › Watch still names the watch, and a settings change such as QuickPay still
      reaches it. Unpair erases the watch's wallet; then the sheet closes by itself, the row is gone, and no pair
      prompt shows.
    - 15a. The same with dev mode turned off instead of the switch.
    - 15b. Unpair with the watch out of reach, then Stop Waiting: the sheet closes and the row is gone.
    - Not run yet over the Data Layer.
