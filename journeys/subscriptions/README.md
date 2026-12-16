# Subscriptions journeys

Cover the Paykit v0.2 subscription lifecycle between two Bitkit instances: a creator proposes a
subscription, the payer pays its first period to subscribe, and either side cancels it. On Paykit v0.2
a subscription is a recurring Payment Request in bitcoin, sent through the same request flow; every
period is paid by hand from the subscription's detail.

## Setup

Run Bitkit against regtest on two instances built with `PaykitFeatureFlags.arePaymentsAvailable` set
to true, each with the other saved as a contact. One instance plays the creator, the other the payer.
Fund the payer with enough on-chain or spending balance to cover the subscription amount. The
transport prerequisites in [`../payment-requests/README.md`](../payment-requests/README.md) apply
unchanged.

The journeys use a subscription named `Journey Sub` at 5,000 sats with Monthly frequency, because a
monthly cadence keeps the renewal date a full period away and avoids a renewal firing mid-run.

## Retired on Paykit v0.2

These v0.1 journeys were removed, since Bitkit on Paykit v0.2 does not have what they test:

- `cancellation-during-confirmation.xml`: no Review and Subscribe swipe or automatic first payment.
- `fixed-onchain-destination.xml`: Paykit picks the endpoint when paying.
- `foreground-due-no-banner.xml`: due periods are paid from the subscription detail.
- `payments-tab.xml`: Subscriptions has Overview and Allowances only; Payment Requests is its own screen.
- `request-payment-without-contacts.xml`: requests start from a contact or the Payment Requests screen.

## Identifiers used

- Drawer entry: `DrawerSubscriptions`
- Screen root: `SubscriptionsScreen`, metrics `SubscriptionMetrics`
- Tabs: `Tab-overview`, `Tab-allowances`
- Subscription row: `SubscriptionRow-<requestKey>` for an incoming one, `SubscriptionRow-<sentId>` for
  a created one
- Create entry point: `SubscriptionCreate`, which opens the request flow: `PaymentRequestRecipient`,
  `PaymentRequestContact<pubky>`, `PaymentRequestAmount`, `PaymentRequestDetails` with frequency
  `SubscriptionFrequency<NAME>` (for example `SubscriptionFrequencyMONTHLY`), note
  `PaymentRequestNote`, Propose Subscription `PaymentRequestSend`, then `PaymentRequestSent`
- Detail: `SubscriptionDetail`, `SubscriptionStatus`, Cancel `SubscriptionCancel`, Pay
  `SubscriptionPay`
- Cancel sheet: `CancelSubscriptionSheet`, swipe `SubscriptionCancelSwipe`, `SubscriptionCancelClose`
- Paying a period: `PaymentRequestSheet`, `PaymentRequestFrequency`, `PaymentRequestConfirmPay`

`android layout` can omit test tags applied to plain `Box` and `Column` containers. Use the raw UI
Automator hierarchy when a documented container tag is not present in the formatted layout output.

## Pinned chrome

The Subscriptions screen layers its top bar, tabs and footer button over the scrolling list with a
blur, so list rows pass underneath them rather than stopping short. A row that is partially covered by
the tab bar or the Create button is expected, not a layout fault; assert on row presence rather than
on a row being fully visible.
