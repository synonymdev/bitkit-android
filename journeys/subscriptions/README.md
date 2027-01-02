# Subscriptions journeys

Cover the Paykit subscription lifecycle between two Bitkit instances: a creator proposes a
subscription, the payer reviews and subscribes, and either side later cancels or deletes it. The
Payments tab inside Subscriptions is covered here too, because it shares the screen's pinned chrome.
Every period, the first one included, is paid by hand on its confirmation in Send.

## Setup

Run Bitkit against regtest with Paykit UI enabled on two instances that have each other saved as
contacts. One instance plays the creator, the other the payer. Fund the payer with enough on-chain or
spending balance to cover the subscription amount when the proposal is accepted with payment due on
acceptance.

Both instances must be signed in to Pubky; a subscription proposal is delivered like a Payment
Request, so the transport prerequisites in
[`../payment-requests/README.md`](../payment-requests/README.md) apply unchanged.

The journeys use a subscription named `Journey Sub` at 5,000 sats with Monthly frequency, because a
monthly cadence keeps the renewal date a full period away and avoids a renewal firing mid-run.

## Retired on Paykit v0.2

These v0.1 journeys were removed:

- `cancellation-during-confirmation.xml`, `fixed-onchain-destination.xml` and
  `foreground-due-no-banner.xml` moved the subscription clock in Dev Settings, which Paykit v0.2 has no
  setting for.
- `request-payment-without-contacts.xml`: requests start from a contact or the Payment Requests screen.

## Identifiers used

- Screen root: `SubscriptionsScreen`
- Tabs: `Tab-overview`, `Tab-allowances`, `Tab-payments`
- Subscription row: `SubscriptionRow-<requestKey>` for an incoming one, `SubscriptionRow-<sentId>` for
  a created one
- Sheets: `SubscriptionSheet`, subscribe `SubscriptionSubscribeSwipe`, cancel or delete
  `SubscriptionCancelSwipe`
- Detail: `SubscriptionDetail`, `SubscriptionStatus`, `SubscriptionMoreInfo`, `SubscriptionCancel`
- Create entry point: `SubscriptionCreate`
- Create form: `CreateSubscription`, `SubscriptionName`, `SubscriptionDescription`,
  `SubscriptionIconPicker`, `SubscriptionExpiration`
- Recipient step: `SubscriptionChooseRecipient`, `SubscriptionPropose`
- Confirmation: `SubscriptionProposalSent`, `SubscriptionConfirmationBody`
- Payments tab: `PaymentRequestsScreen`; paying a period: `PaymentRequestConfirm`, `GRAB`

`android layout` can omit test tags applied to plain `Box` and `Column` containers. Use the raw UI
Automator hierarchy when a documented container tag is not present in the formatted layout output.

## Pinned chrome

The Subscriptions screen layers its top bar, tabs and footer button over the scrolling list with a
blur, so list rows pass underneath them rather than stopping short. A row that is partially covered by
the tab bar or the Create button is expected, not a layout fault; assert on row presence rather than
on a row being fully visible.

`offer-during-shutdown.xml` checks a notification during Android background shutdown. It needs a controlled delivery fixture and staging notifications. No funds or subscription acceptance are needed.
