# Security journeys

`wallet-wipe-new-profile.xml` shares its action text with iOS. Android titles the Profile Error
toast "Failed to create profile". Capture a screenshot as profile creation completes to check
that this toast is absent, because `android layout` does not expose toasts.

`pin-attempts-wipe-gate.xml` differs from iOS in steps 4 and 5. Android accepts onboarding
in step 4 if the wipe has already finished. In either case the PIN pad must be absent.
Step 5 force-stops and starts the app with `adb`.
