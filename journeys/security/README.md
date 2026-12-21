# Security journeys

`wallet-wipe-new-profile.xml` shares its action text with iOS. Android titles the Profile Error
toast "Failed to create profile". Capture a screenshot as profile creation completes to check
that this toast is absent, because `android layout` does not expose toasts.

`pin-attempts-wipe-gate.xml` differs from iOS in steps 4 and 5. Android accepts onboarding
in step 4 if the wipe has already finished. In either case the PIN pad must be absent.
Step 5 force-stops and starts the app with `adb`.

`wallet-reset-recovery-pin.xml` covers Android's restricted reset-recovery route using an already
prepared, unfunded wallet with a PIN and unreadable reset marker. It does not reset the wallet or
display its seed. Forgot PIN returns to the recovery overview and revokes the pending read-only
authorization; it must not queue the ordinary wallet's Forgot PIN sheet. A previous queued sheet
is cleared when recovery opens. Preparing the marker and checking the shared sheet state require
an isolated fixture beyond the standard journey capabilities. This route is Android-specific;
iOS profile-removal recovery is a separate flow.

For an explicitly authorized reset in a separate disposable fixture, an unreadable marker must
attempt private and public endpoint cleanup before erasing credentials. A known interrupted
wallet wipe resumes local cleanup without automatically replaying remote operations. Capture the
marker scope and redacted operation order; component tests do not establish this network journey.

React Native migration after cleanup-state recovery needs a prepared, unfunded RN-only
installation with no native mnemonic and no completed migration marker. Hold the initial
cleanup-state read unavailable, then release it and use Retry. Recovery must precede onboarding;
automatic Clear or a reconnect must resume the same migration check without a second importer.
Keep a local migration suspended while retrying and verify no new-wallet or restore action can
run. A still-unavailable cleanup read must retain recovery. These storage and migration holds
require a controlled fixture; ViewModel and installed root-routing tests cover the admission
boundaries but do not establish a complete RN data migration or authenticated app journey.

An unreadable migration-status store must show Wallet Migration with Retry, including for an
existing native wallet. Hold either the migration-status read or its completion write; Retry
must remain reachable without changing connectivity, while onboarding and wallet replacement
stay blocked. After releasing the fault, Retry must complete classification once and open the
existing wallet. Cleanup recovery takes precedence if its state also becomes unavailable.
