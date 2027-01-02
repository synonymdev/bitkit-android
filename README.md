# Bitkit Android (Native)

## About

This repository contains the **native Android app** for Bitkit.

## Development

### Prerequisites

#### 1. Firebase Configuration

Dev and testnet debug builds use a checked-in placeholder at `app/google-services.json` so a fresh clone can compile without private Firebase files.

Download `google-services.json` from the Firebase Console when you need real Firebase integration for push notifications testing:
- Debug builds: Place in `app/src/debug/google-services.json`
- mainnetRelease: Place in `app/src/mainnetRelease/google-services.json`

The debug file above is ignored by Git and takes precedence over the checked-in placeholder. To use real Firebase integration across debug variants, make sure it includes each application ID you build.

> **Note**: Placeholder config is only for local dev and testnet debug builds. FCM token registration and push notifications require real Firebase configuration. The mainnet release flavor should always use the real `mainnetRelease/google-services.json` file.

#### 2. GitHub Packages setup

Some internal libraries are distributed via GitHub Packages. Configure credentials so Gradle can resolve them.

1) Create a GitHub token with `read:packages` scope.

2) Provide credentials for Gradle (choose one):

   - Environment variables
     - `GITHUB_ACTOR` (your username)
     - `GITHUB_TOKEN` (token with `read:packages`)

   - `PROJECT_ROOT/local.properties` or `~/.gradle/gradle.properties`
     - `gpr.user=YOUR_GITHUB_USERNAME`
     - `gpr.key=YOUR_GITHUB_TOKEN`

Gradle ignores `~/.m2` by default. To test dependencies you published with `publishToMavenLocal`, select them with `-PuseMavenLocal=ldk-node,vss` (comma-separated). Available names are `ldk-node`, `vss`, `bitkit-core` and `paykit`, mapping to `com.synonym:ldk-node-android`, `com.synonym:vss-client-android`, `com.synonym:bitkit-core-android` and `com.synonym:paykit-android`. Only the selected modules can resolve from local Maven; all others use the configured remote repositories.

`-PuseMavenLocal=true` selects LDK and VSS; `false` or omitting the property disables local Maven. Unknown names fail the build. Never ship a build with local dependencies or symbolicate it with published debug symbols, because its native libraries may differ from the published AARs. For a local Bitkit Core AAR without publishing to Maven local, use [`bitkitCoreAar`](docs/usdt.md).

Gradle verifies every downloaded dependency against `gradle/verification-metadata.xml`; see [dependency verification](docs/dependency-verification.md). Builds with `useMavenLocal` or `bitkitCoreAar` fail that check by design: local Maven artifacts do not match the recorded checksums, and `bitkitCoreAar` adds `atomicfu`, which has none. Pass `--dependency-verification lenient` for those local experiments only. It reports problems instead of failing for every dependency in the build, so never use it in CI or for a release build.

See also:
- [bitkit-core android bindings](https://github.com/synonymdev/bitkit-core/tree/master/bindings/android#installation)
- [vss-rust-client-ffi android bindings](https://github.com/synonymdev/vss-rust-client-ffi/tree/master/bindings/android#installation)

#### 3. Breez API key

Spark (Lightning without channels) needs a Breez API key on mainnet builds; regtest needs none. Gradle reads `BREEZ_API_KEY` from the environment, a Gradle property or `local.properties`, in that order. On macOS it falls back to the keychain item `BREEZ_API_KEY`, so the key needs no plain copy on disk:

```bash
printf 'add-generic-password -U -a %s -s BREEZ_API_KEY -w %s\n' "$USER" "$(pbpaste)" | security -i && pbcopy </dev/null
```

Copy the key first. The command passes the key on stdin, so it never shows in a process list. It then clears the clipboard. The bare `-w` prompt keeps only 128 characters, which cuts the key short. The build stops when a set key is not a complete certificate, and its error names the source to fix.

Without the key the app builds and Spark stays off on mainnet.

### References

- For LNURL dev testing see [bitkit-docker](https://github.com/synonymdev/bitkit-docker)

### Command Launcher

This repo includes a Justfile for common Gradle and script commands.

Install `just` ([more options](https://github.com/casey/just#packages)):
- macOS: `brew install just`
- Linux: `mkdir -p ~/.local/bin && curl --proto '=https' --tlsv1.2 -sSf https://just.systems/install.sh | bash -s -- --to ~/.local/bin`
- Windows: `winget install --id Casey.Just --exact`
- Windows shell: install Git for Windows or another `sh` provider for Bash-backed recipes.

Set up local env:
- `just init`
- Uncomment only the values you need in the fresh `.env` file, such as `GITHUB_ACTOR`, `GITHUB_TOKEN`, and E2E build settings.

Run `just list` to see available commands. The common ones are `just init`, `just compile`, `just run`, `just build`, `just release`, `just test`, and `just lint`. `just run` prefers a physical device and falls back to an emulator.

### Trezor Bridge In Android Studio

When testing the Trezor Bridge emulator from bitkit-docker through Android Studio, add these gitignored local values to `local.properties`:

```properties
TREZOR_BRIDGE=true
TREZOR_BRIDGE_URL=http://10.0.2.2:21325
```

CLI builds can still pass the same values as environment variables.

### Lint

This project uses detekt with default ktlint and compose-rules for android code linting.

### IDE Plugins
The following IDE plugins are recommended for development with Android Studio or IntelliJ IDEA:
- [Compose Color Preview](https://plugins.jetbrains.com/plugin/21298-compose-color-preview)
- [Compose Stability Analyzer](https://plugins.jetbrains.com/plugin/28767-compose-stability-analyzer)
- [detekt](https://plugins.jetbrains.com/plugin/10761-detekt)
  <details>
  <summary>See screenshot on how to setup the Detekt plugin after installation.</summary>
  
  ![Detekt plugin setup][img_detekt]
  </details>

**Commands** 
```sh
just lint # run analysis + formatting check
just format # auto-fix formatting issues
```
Reports are generated in: `app/build/reports/detekt/`.

### AI tooling

The repo ships Claude Code plugins under `.claude/plugins/` to give Claude domain-specific skills for local development:

- [**blocktank-api**](.claude/plugins/blocktank-api/README.md) — `/lsp` skill for Blocktank staging's regtest tools (mine, deposit, pay invoice) and lookups of existing orders.
- [**spark-regtest**](.claude/plugins/spark-regtest/README.md) — build, fund and pay on Spark's regtest, hosted by Lightspark or local through bitkit-docker's `./spark`.
- [**manual-channel**](.claude/plugins/manual-channel/README.md) — open, fund and close a regtest Lightning channel to bitkit-docker's LND through Manual Setup.
- [**spark-exit**](.claude/plugins/spark-exit/README.md) — read a Spark emergency exit's record, step states, broadcasts and logs on a device.

Install or update all bundled plugins with:

```sh
./.claude/install-plugins.sh
```

## Test

**Commands**
```sh
just test # run unit tests

# run android tests:
just install # install
just test android # run
```

On an Apple Silicon Mac, [apksim](docs/apksim.md) is an optional, lighter way to open a dev build for UI work. It does not replace the emulator for journeys, QA or release checks.

## Localization

Translations live in this repository, in `app/src/main/res/values-*/strings.xml`. A PR that adds or changes an English string in `app/src/main/res/values/strings.xml` updates every shipped locale in the same PR.

## Build

### Bitcoin Networks

The build config supports building 3 different apps for the 3 bitcoin networks (mainnet, testnet, regtest) via the 3 build flavors:
- `dev` flavour = regtest
- `mainnet` flavour = mainnet
- `tnet` flavour = testnet

### Build for Internal Testing

**Prerequisites**  
Setup the signing config:
- Add the keystore file to root dir (i.e. `internal.keystore`)
- Setup `keystore.properties` file in root dir (`cp keystore.properties.template keystore.properties`)

**Routine**

Increment `versionCode` and `versionName` in `app/build.gradle.kts`, then run:
```sh
just build :app:assembleDevRelease
# just build :app:assembleRelease # for all flavors
```

AGP writes its own APKs to `app/build/outputs/apk/_flavor_/release`, and the build publishes deterministically named copies to `app/build/outputs/bitkit/_variant_`. (`_flavor_` can be any of 'dev', 'mainnet', 'tnet'; `_variant_` is the flavor and build type, e.g. `devRelease`).
Example for dev: `app/build/outputs/bitkit/devRelease/bitkit-dev-release-{versionCode}-universal.apk`

### Build for Release

For a store release, follow [the release command](.agents/commands/release.md) and manually run the [Release workflow](.github/workflows/release.yml) on the candidate tag. The workflow publishes a signed AAB, APKs, native symbols and the R8 mapping file as one artifact.

To build the mainnet flavor locally, run:

```sh
just release
```

`just release` builds the mainnet APK, Play Store AAB, resolves upstream native debug symbol artifacts, and validates the native debug symbols archive.

Release artifacts:

- APK: `app/build/outputs/bitkit/mainnetRelease/bitkit-mainnet-release-{versionCode}-{abi}.apk`
- AAB: `app/build/outputs/bitkit/mainnetRelease/bitkit-mainnet-release-{versionCode}.aab`
- Native debug symbols: `app/build/outputs/native-debug-symbols/mainnetRelease/native-debug-symbols-{versionCode}.zip`
- R8 mapping: `app/build/outputs/mapping/mainnetRelease/mapping.txt`, packaged by the release workflows as `mapping-{versionCode}.txt`

For a store or GitHub release, use the native debug symbols archive that the Release workflow packaged with that exact APK and AAB. Keep the build-numbered filename, e.g. `native-debug-symbols-182.zip`, so it matches the APK/AAB build number. Native Rust dependencies publish stripped release AARs for app size and separate `native-debug-symbols` classifier artifacts for crash symbolication; `just release` merges those upstream symbol artifacts into the final archive and refuses placeholder symbols from stripped packaged `.so` files.

For Play Store releases, upload the AAB as usual, then upload `native-debug-symbols-{versionCode}.zip` for that exact version/build in Play Console: App bundle explorer → Downloads → Assets. Verify Play lists the native debug symbols after upload.

Keep the release-built `native-debug-symbols-{versionCode}.zip` in GitHub releases or internal release storage. Play Console may only show delete/replace controls after upload, which is enough for release verification.

For GitHub releases, attach `native-debug-symbols-{versionCode}.zip` alongside the APK so native crashes from GitHub-distributed builds can be symbolicated later.

Release builds are minified with R8, so Java and Kotlin stack traces from them are obfuscated. Play takes the mapping from the AAB. For GitHub releases and internal builds, attach `mapping-{versionCode}.txt` from the same workflow artifact, and retrace a stack trace with it: `retrace mapping-{versionCode}.txt stacktrace.txt` (R8 Retrace, in the Android SDK's `cmdline-tools`).

#### Android App Bundle (AAB)

`just release` builds both the mainnet APK and Play Store AAB. AGP writes the AAB to `app/build/outputs/bundle/mainnetRelease/`, and the release-named copy lands in `app/build/outputs/bitkit/mainnetRelease/`.

### Build for E2E Testing

The Appium workflows, `just e2e` and the shared APK helper set `E2E=true E2E_MINIFY=true` by default.
This applies release R8 optimization, obfuscation, keep rules and resource shrinking to the phone debug build.
It retains the debug sources, fixtures, signing key, x86_64 support and debuggable manifest for `adb run-as`.
Use only on test devices. Ordinary debug builds omit R8. For troubleshooting, use `E2E_MINIFY=false just e2e`
or choose `debug_apk` on a manual workflow run. Save `app/build/outputs/mapping/devDebug/mapping.txt`
with its APK before rebuilding. CI uploads it separately. Migration only rebuilds the destination app.

The separate Android instrumentation suite runs in-process and calls app internals through Hilt.
It keeps the normal debug build. Setting `E2E=true` alone selects the test backend without shrinking.
By default, E2E uses a local Electrum override.

```sh
just e2e
```

Local E2E builds use `10.0.2.2` for Electrum, Homegate, and Pubky when running in an emulator. Set `E2E_LOCAL_HOST` to the development
machine's LAN address when running on a physical device.

#### Use Network Electrum (Staging/Mainnet)

Set `E2E_BACKEND=network` to use the network Electrum based on the build flavor:

```sh
# regtest (dev flavor)
just e2e network :app:assembleDevDebug
# testnet (tnet flavor)
just e2e network :app:assembleTnetDebug
# mainnet
just e2e network :app:assembleMainnetDebug
```

## Contributing

### AI Code Review with Claude

This repository has Claude Code integrated for on-demand AI assistance on issues and pull requests.

#### How to Use

Mention `@claude` in any PR comment, issue, or review to trigger Claude:

| Command | Description |
|---------|-------------|
| `@claude review` | Request a code review of the PR |
| `@claude /review` | Same as above (slash command) |
| `@claude review focus on security` | Review with specific focus |
| `@claude explain this change` | Ask questions about the code |
| `@claude fix the null pointer issue` | Request Claude to implement a fix |
| `@claude /help` | Show available commands |

#### Notes

- Claude follows the project guidelines defined in `CLAUDE.md`
- **Automatic reviews** run on every PR open and push (updates same comment)
- **On-demand assistance** via `@claude` mentions in comments/issues
- Claude can read CI results to provide context-aware feedback
- For implementation requests, Claude will create commits on your branch

#### Example

```
@claude review

Please focus on:
- Kotlin idioms and best practices
- Potential memory leaks
- Thread safety in coroutines
```

### Local Development Setup (YOLO Mode)

To enable auto-approved permissions for Claude Code during local development:

```sh
cp .claude/settings.local.template.json .claude/settings.local.json
```

This reduces confirmation prompts for common operations (Bash, Read, Edit, Write, etc.).
Destructive operations like `rm -rf`, `git commit`, and `git push` still require confirmation.

### AI Dev Plugins

Claude Code plugins provide specialized skills for development workflows. See [`.claude/plugins/`](.claude/plugins/) for available plugins.

- [blocktank-api](.claude/plugins/blocktank-api/README.md) — Blocktank staging regtest tools and order lookups
- [spark-regtest](.claude/plugins/spark-regtest/README.md) — Spark regtest builds and funding
- [manual-channel](.claude/plugins/manual-channel/README.md) — regtest Lightning channels to bitkit-docker's LND
- [spark-exit](.claude/plugins/spark-exit/README.md) — Spark emergency exit inspection

## License

This project is licensed under the MIT License.
See the [LICENSE](./LICENSE) file for more details.

[img_detekt]: .github/img/detekt.png
