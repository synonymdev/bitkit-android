# Payment Request journeys

Cover Paykit v0.2 Payment Requests between two Bitkit instances: sending a request from a contact,
the payer's Payment Request sheet, the Payment Requests list, and what follows a payment.

## Setup

Run Bitkit against regtest on two instances with separate Pubky identities created in Bitkit, saved
as each other's contacts. Build both with `PaykitFeatureFlags.arePaymentsAvailable` set to true;
with it off, Contacts and Payment Requests show Coming Soon. Give the payer enough balance for the
journey's request. Requests reach the payer through the Paykit feed, so keep both apps unlocked and
in the foreground unless a step says otherwise.

## How it works

- A request is sent from Contact Detail's Request (`ContactRequest`), or from the Payment Requests
  list's Request Payment, which opens the Receive sheet on the recipient picker. Amount, then details
  (note up to 256 characters, expiry, the accepted rails), then Send Request and the Sent screen,
  whose card follows the request's status: Queued for delivery, Waiting for payment, Proof submitted,
  Paid. Savings is offered only from the 546-sat dust limit; Spending only when Lightning can receive.
- A payable incoming request opens the Payment Request sheet (`PaymentRequestSheet`) by itself, once
  per request, after unlock, when the app comes to the foreground, when another sheet closes, and on
  every requests change once the Paykit wallet has read its feed, so one that arrives while the app is
  in use opens too; never over another sheet, a sheet still closing or an open drawer, and never before
  that first feed read. A request whose sheet was shown, by itself or from the bell, never opens by
  itself again, across relaunches and identity switches, until the wallet is wiped. The sheet shows From, For ("Not specified" without a
  note), the expiry, Pay from (Spending or Savings) and the fee. Pay pays, after the PIN check when
  payments ask for one, and the sheet closes; a toast says how it went. Dismiss declines the request;
  closing the sheet leaves it pending.
- When Paykit has a question (the request may already be paid, the contact is blocked, a restore held
  it), Pay first shows a confirmation dialog (`PaymentRequestConfirmDialog`). A blocked or held request
  shows "Action required" in the list with Pay, which leads to that dialog, and Dismiss.
- The Home bell (`PaymentRequestsBell`) shows while Paykit payments are on and opens the Payment Requests
  list, with PAYMENT REQUESTS for active requests and EARLIER for finished ones; its state description
  counts the requests that are payable, blocked or held. The same list is Subscriptions' Payments tab
  (`Tab-payments`), as in 3.2.0; see `../subscriptions/payments-tab.xml`.

`contact-request-or-pay.xml` uses the same two-instance setup and starts from the payer's Contact Detail screen, opened through the `bitkit://contact` deeplink. Request is always there; Pay and Send's contact picker need `PaykitFeatureFlags.canPayWithoutRequest` set to true on a Paykit release that carries pay-without-request (pubky/paykit-rs#956), and are hidden otherwise.

`contact-request-or-pay-compact.xml` uses the same setup on a 320 x 640 dp display (`adb shell wm size` and `wm density`) at font scale 1.0 and 2.0; it resets both at the end. iOS runs it on an iPhone SE simulator with accessibility Dynamic Type.

`confirmation-controls.xml` checks that Pay and Dismiss stay on screen on a compact screen with large text.

`request-note-too-long.xml` checks that a note is cut at 256 characters and the request then sends.

`minimum-onchain-amount.xml` checks that Savings is offered only from the 546-sat dust limit.

`public-node-lightning-endpoint.xml` requires a regtest Lightning node with announced channels
that reach Bitkit's graph through the regtest RGS server, and an issuer that can send that node's
bolt11 invoice without route hints as the request's only endpoint. Before running it, export the
graph's node list from the LDK debug screen and check the payee is listed; otherwise report the
journey as blocked.

`paid-request-receipt.xml` uses the same two-instance setup as `request-summary.xml`. Its failure step installs a bitkit-docker
`homeserver-proxy` rule that answers the requester's `PUT` requests with 503 while the payer pays, then releases it
(bitkit-docker README, "Homeserver proxy"). Paykit resends the receipt by itself; there is no Retry.

`success-dismissal.xml` matches iOS's journey: after paying a Lightning request the sheet closes
with no error toast or duplicate payment; closing a later unpaid request sends nothing.

`request-summary.xml` checks From and For on the sheet and the requester's Sent card following the
request's status.

`delete-and-readd-contact.xml` checks that deleting a contact blocks its requests, which then need a
confirmation to pay, and that adding it again restores them. It does not send funds.

## Retired on Paykit v0.2

These v0.1 journeys were removed, since Bitkit on Paykit v0.2 does not have what they test:

- `absolute-payment-deadline.xml`: Bitkit honours no payment deadlines.
- `accepted-device-ownership.xml`: no acceptance per install, failure screen or Retry.
- `definite-pre-broadcast-retry.xml`: no failure screen or Try Again; a failed payment shows a toast.
- `expiry-toast.xml`: no expiry toast; an expired request moves to EARLIER as Expired.
- `fixed-price-bitcoin.xml`, `fixed-quoted-confirmation.xml`: no fixed-conversion requests.
- `issuer-interoperability.xml`: the v0.1 issuer contract gate is gone.
- `requested-resolution-failure.xml`: no preparing confirmation or retry toast.
- `unpayable-endpoint.xml`: no pre-check; Paykit judges an already-paid address when paying.
- `payment-deadline-history.xml`: no payment deadlines or request details screen.
- `../paykit-quoted-usdt.xml`: no USD-quoted requests; a request is in BTC or USDT.
- `delete-contact-with-active-subscription.xml`: deleting a contact no longer checks for an active subscription.

## Identifiers used

- Pending-request bell: `PaymentRequestsBell`
- Payment Requests list: `PaymentRequestsScreen`, rows `PaymentRequestRow-<requestHash>` (incoming)
  and `PaymentRequestRow-<sentId>` (sent), `PaymentRequestPay-<requestHash>`,
  `PaymentRequestDismiss-<requestHash>`, `PaymentRequestCancel-<sentId>`, empty state
  `PaymentRequestsEmptyIllustration`, Request Payment `PaymentRequestRequestPayment`
- Payment Request sheet: `PaymentRequestSheet`, `PaymentRequestFrom`, `PaymentRequestFor`,
  `PaymentRequestExpiry`, `PaymentRequestPayFrom-spending` and `-savings`, `PaymentRequestFee` or
  `PaymentRequestSpendingOnchainFee`, Dismiss `PaymentRequestDecline`, Pay `PaymentRequestConfirmPay`
- Confirmation dialog: `PaymentRequestConfirmDialog`, `PaymentRequestConfirmYes`
- Outcome toasts: `PaymentRequestPaidToast`, `PaymentRequestFailedToast`, `PaymentRequestNeedsCheckToast`
- Request flow: `PaymentRequestRecipient`, `PaymentRequestContact<pubky>`, `PaymentRequestAmount`,
  `PaymentRequestAmountContinue`, `PaymentRequestDetails`, `PaymentRequestNote`,
  `PaymentRequestAccept-savings` and `-spending`, `PaymentRequestSend`, `PaymentRequestSent`,
  `PaymentRequestSentCard`, `PaymentRequestSentOk`
- Contact Detail: pay `ContactPay`, request `ContactRequest`
- Contact payment sheet: `ContactPaymentSheet`, its review amount `ContactPaymentReviewAmount`, sources `ContactPaymentPayFrom-spending` and `ContactPaymentPayFrom-savings`, Pay button `ContactPaymentPay`, public endpoint rows `ContactPaymentPublic-<identifier>`, and on review the picked public endpoint `ContactPaymentPublicEndpoint` in place of the sources
- Send contact picker: `SendContactSelectScreen`, rows `SendContact_<pubky>`

`android layout` can omit test tags applied to plain `Box` and `Column` containers. Use the raw UI Automator hierarchy when a documented container tag is not present in the formatted layout output.

## Automatic refresh during review

`automatic-presentation.xml` checks that each received request is presented once and waits for an
open sheet. `review-refresh.xml` sends a second request while the first sheet is open, then checks
that the open review stays usable and the second request is presented the next time the app
comes to the foreground. These steps set no arrival deadline.
