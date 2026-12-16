# Allowances journeys

Cover the Paykit v0.2 allowance lifecycle between two Bitkit instances: the payer sets an allowance
for a contact, the payee accepts or declines it, and either side ends it. On Paykit v0.2 Bitkit pays
nothing automatically under an allowance: it can't yet check every payment made from the wallet, so
the Allowances tab always shows "Automatic payments paused" and every request is paid by hand. PAID
AUTOMATICALLY on the detail sheet reads "Unknown" for the same reason.

`set-and-accept.xml` sets and accepts an allowance; the other journeys start from its Active state.
`end-stops-auto-pay.xml` ends it from either side and withdraws an unanswered one.
`pin-gates-allowance-changes.xml` checks which actions ask for the payment PIN.
`restore-keeps-history.xml` checks that a payer restored from its recovery phrase gets its allowance
back from the Paykit wallet backup, and `allowance-paused-after-restore.xml` that a restored
allowance that must be confirmed again offers Resume. Both answer "Restore Payments" with "It Was
Wiped", since Reset And Restore wiped the device the backup came from.

## Setup

Run Bitkit against regtest on two instances built with `PaykitFeatureFlags.arePaymentsAvailable` set
to true, each with the other saved as a contact, exactly as for
[`../subscriptions/README.md`](../subscriptions/README.md). One instance plays the payer (the one
that sets the allowance), the other the payee. No journey sends a payment under an allowance, so no
channel or balance is needed beyond what a journey's own steps pay by hand.

The Set Allowance sheet opens at $5 a payment and $100 a month. Its stops are $1, $5, $10, $20 and $50
a payment, and $10, $50, $100, $200 and $500 a month; a payment limit above the monthly one drops to
the highest stop under it. The journeys set $5 a payment and $50 a month, the second stop on each
slider. Limits are converted to sats at the current rate when saved, so the sats on the review sheet
differ between runs.

Saving, accepting and resuming an allowance ask for the payment PIN (or biometrics) when the wallet
requires one for payments; declining, withdrawing and ending never ask.

## Retired on Paykit v0.2

These v0.1 journeys were removed, since Bitkit on Paykit v0.2 does not pay automatically under an
allowance and has no "Enable Allowances" toggle:

- `above-limit-asks.xml`
- `allowances-turned-off.xml`
- `auto-pay-under-limit.xml`
- `monthly-cap-reached.xml`
- `restart-never-pays-twice.xml`
- `restore-counts-stopped-payment.xml`

## Identifiers used

- Drawer entry: `DrawerSubscriptions`
- Tab: `Tab-allowances`; paused notice `AllowancesPaused`; footer button `AllowanceAdd`
- Contact picker: `AllowanceContact-<displayName>`
- Set sheet: `SetAllowance`, sliders `AllowancePerPayment` and `AllowanceMonthly` with stops
  `AllowancePerPaymentStop-<index>` and `AllowanceMonthlyStop-<index>`, `AllowanceSave`
- List row: `SubscriptionRow-<allowanceKey>`, the contact's name over its status: "Waiting for an
  answer", "Waiting for your answer", "Active", "Declined", "Ended" or "Needs attention"
- Review sheet (the payee, for an allowance waiting for its answer): `AllowanceReview`,
  `AllowanceCounterparty`, `AllowancePerPaymentValue`, `AllowanceMonthlyValue`,
  `AllowanceReviewExplanation`, `AllowanceAccept`, `AllowanceDecline`
- Detail sheet: `AllowanceDetail`, `AllowancePaidSoFar`, `AllowanceDetailStatus`, Resume
  `AllowanceConfirm` when the allowance needs a confirmation, and the swipe `AllowanceEnd` ("Swipe To
  End Allowance", or "Swipe To Withdraw" before an answer)

`android layout` can omit test tags applied to plain `Box` and `Column` containers; use the raw UI
Automator hierarchy when a documented container tag is missing.
