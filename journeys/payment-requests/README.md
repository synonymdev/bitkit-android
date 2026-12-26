# Payment Request journeys

Cover Paykit v0.2 Payment Requests between two Bitkit instances: sending a request from a contact,
the payer's confirmation in Send, the Payment Requests list, and what follows a payment.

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
  Paid. Once Paykit has a request it can't deliver yet, the screen says it is queued and will send
  automatically; until then it says only that the request is being sent. Savings is offered only from 547 sats, above the dust limit; Spending only when Lightning can receive.
- A payable incoming request opens Send on its confirmation (`PaymentRequestConfirm`) by itself, once
  per request, after unlock, when the app comes to the foreground, when another sheet closes, and on
  every requests change once the Paykit wallet has read its feed, so one that arrives while the app is
  in use opens too; never over another sheet, a sheet still closing or an open drawer, and never before
  that first feed read. A request whose confirmation was shown, by itself or from the bell, never opens
  by itself again, across relaunches and identity switches, until the wallet is wiped.
- The confirmation is the one of an ordinary Send. It shows From and For ("Not specified" without a
  note), and under Show details the funding source, the contact, the fee and the whole note. The
  source that pays best is picked first and can be changed; the amount follows the request's price for
  that source and can't be edited. A USDT payment has its own review. A swipe pays, after the same
  warnings and PIN check as any payment, and Send shows how it ended: success, pending while the end
  isn't known, or a failure with Try Again. Closing the confirmation leaves the request pending.
- A request opened by hand that can't be paid says why. One whose payment details are still on their way
  keeps its confirmation loading (`PaymentRequestPreparing`) and asks again for up to half a minute. One
  that ends or expires while its confirmation is open closes it.
- A request the payee may have canceled since the backup this wallet was restored from says so on the
  confirmation (`PaymentRequestHeldAfterRestore`) and can be paid. One that may already have been paid
  is never paid again: the list shows "This payment may already have been paid." without Pay, and if
  that is found only while paying, Send shows it as pending. The open requests of a blocked payee are not
  listed.
- The Home bell (`PaymentRequestsBell`) shows while a request waits for the user, its state description
  counting them, and opens the Payment Requests sheet with the first three. Its See All opens the list,
  which is Subscriptions' Payments tab (`Tab-payments`; see `../subscriptions/payments-tab.xml`),
  with PAYMENT REQUESTS for active requests and TODAY, THIS WEEK, THIS MONTH, THIS YEAR and EARLIER for
  the others. A row opens the request's details, where tags for its payment can be added. A request that
  expires before the user opened it shows a toast once.
- A received payment of a sent request shows its receipt (`PaykitReceiptStatus`: Sending receipt,
  Receipt sent, Receipt failed) on the received sheet and on its Activity row. A request paid without a
  payment proof has no receipt.
- USDT that arrived for a sent request is shown under the request's amount in the list and as the status in
  its details, as Payment verified, Received · Underpaid, Received · After expiry or Received · Before
  request, with the exact amount.
- A request's details quote why the other side rejected or canceled it (`PaymentRequestStopReason`), once
  Paykit tells it.

`contact-request-or-pay.xml` uses the same two-instance setup and starts from the payer's Contact Detail screen, opened through the `bitkit://contact` deeplink. Pay asks whether to request or pay; it and Send's contact picker need `PaykitFeatureFlags.canPayWithoutRequest` set to true on a Paykit release that carries pay-without-request (pubky/paykit-rs#956). Otherwise the picker is hidden and Contact Detail shows Request in Pay's place.

`contact-request-or-pay-compact.xml` uses the same setup on a 320 x 640 dp display (`adb shell wm size` and `wm density`) at font scale 1.0 and 2.0; it resets both at the end. iOS runs it on an iPhone SE simulator with accessibility Dynamic Type.

`confirmation-controls.xml` checks that the amount and Swipe To Pay stay on screen on a compact screen
with large text.

`request-note-too-long.xml` checks that a note is cut at 256 characters and the request then sends.

`minimum-onchain-amount.xml` checks that Savings is offered only from 547 sats, the least a payer can send
on-chain.

`public-node-lightning-endpoint.xml` requires a regtest Lightning node with announced channels
that reach Bitkit's graph through the regtest RGS server, and an issuer that can send that node's
bolt11 invoice without route hints as the request's only endpoint. Before running it, export the
graph's node list from the LDK debug screen and check the payee is listed; otherwise report the
journey as blocked.

`success-dismissal.xml` matches iOS's journey: after paying a Lightning request, closing the success
screen shows no error toast and sends nothing again; closing a later unpaid request sends nothing.

`definite-pre-broadcast-retry.xml` checks that a request whose payment failed before it was sent can be
paid with Try Again. `requested-resolution-failure.xml` checks a request opened by hand whose payment
details never arrive, and `unpayable-endpoint.xml` one bound to an address that was already paid. All
three need a Paykit v0.2 client as the issuer.

`fixed-quoted-confirmation.xml` checks that a dollar request is confirmed at the rate it carries on each
funding source, and paid at the amount confirmed.

`../hardware-wallet/payment-request-onchain.xml` pays a request from a hardware wallet.

`request-summary.xml` checks From and For on the confirmation and the requester's Sent card following the
request's status.

`../paykit-quoted-usdt.xml` checks creating a dollar request and how both sides show it.

`request-list-and-details.xml` checks the bell's sheet, the list's sections and a request's details.

`paid-request-receipt.xml` checks the receipt line, also for a payment that arrived while the
requester's app was closed.

`usdt-request-status.xml` checks how the list names USDT that arrived for a dollar request.

`paid-outside-paykit.xml` checks that a request paid without a payment proof reads paid and is closed at the payer.

`expiry-toast.xml` checks that a request that expires unopened shows the expired toast once.

`delete-and-readd-contact.xml` checks that a request received before its contact was deleted can still
be paid or dismissed, that a deleted contact can't send a new one, and that adding it again lets it.
It does not send funds.

`delete-contact-with-active-subscription.xml` checks that a contact with an active subscription can't be
deleted until the subscription ends.

## Retired on Paykit v0.2

These v0.1 journeys were removed, since Bitkit on Paykit v0.2 does not have what they test:

- `absolute-payment-deadline.xml`: Bitkit honours no payment deadlines.
- `accepted-device-ownership.xml`: no acceptance per install, failure screen or Retry.
- `fixed-price-bitcoin.xml`: a v0.1 issuer's own conversion terms; `fixed-quoted-confirmation.xml` covers a request's rate.
- `issuer-interoperability.xml`: the v0.1 issuer contract gate is gone.
- `payment-deadline-history.xml`: no payment deadlines.

## Identifiers used

- Pending-request bell: `PaymentRequestsBell`; its sheet `PaymentRequestsSheet`, See All `PaymentRequestsSeeAll`
- Payment Requests list: `PaymentRequestsScreen`, rows `PaymentRequestRow-<requestHash>` (incoming)
  and `PaymentRequestRow-<sentId>` (sent), `PaymentRequestPay-<requestHash>`,
  `PaymentRequestDismiss-<requestHash>`, empty state `PaymentRequestsEmptyIllustration`, Request Payment `PaymentRequestCreate`
- Request details: `PaymentRequestDetailsScreen`, `PaymentRequestDetailsStatus`, `PaymentRequestAddTag`,
  `PaymentRequestDetailsDismiss`, `PaymentRequestDetailsPay`, the other side's reason `PaymentRequestStopReason`
- Confirmation: `PaymentRequestConfirm`, `PaymentRequestPreparing`, `PaymentRequestFrom`,
  `PaymentRequestFor`, `PaymentRequestHeldAfterRestore`, `ReviewAmount`, `SendConfirmToggleDetails`,
  `SendConfirmAssetButton` with `SendFundingSources`, `ReviewContactRecipient`, `ReviewSwapRoute`,
  `PaymentRequestInvoiceNote`, `GRAB`
- Outcome: `SendSuccess`, `SendFailure` with `Retry`
- Toasts of a request that can't be paid: `PaymentRequestUnavailableToast`, `PaymentRequestExpiredToast`,
  `PaymentRequestAmountTooLowToast`, `PaymentRequestWaitingForDetailsToast`, `PaymentRequestContactToast`,
  `PaymentRequestPendingToast`, `PaymentRequestRefusedToast`, `AllowanceRequestPaidToast` when it is paid already
- A payment that ended after its sheet was closed: `PaymentRequestPaidToast`, `PaymentRequestFailedToast`,
  `PaymentRequestNeedsCheckToast`
- Receipt line of a received payment: `PaykitReceiptStatus`
- Request flow: `PaymentRequestRecipient`, `PaymentRequestContact<pubky>`, `PaymentRequestAmount`,
  `PaymentRequestAmountContinue`, `PaymentRequestDetails`, `PaymentRequestNote`,
  `PaymentRequestAccept-savings` and `-spending`, `PaymentRequestSend`, `PaymentRequestSent`,
  `PaymentRequestSentCard`, `PaymentRequestSentOk`
- Contact Detail: pay `ContactPay`, request `ContactRequest`; Request or Pay `RequestOrPaySheet`,
  `RequestOrPayPay`, `RequestOrPayRequest`
- Paying a contact: `send_amount_screen`, `ContinueAmount`, `SendConfirm`; `ContactPaymentUnavailableToast` when it can't be paid
- Send contact picker: `SendContactSelectScreen`, rows `SendContact_<pubky>`

`android layout` can omit test tags applied to plain `Box` and `Column` containers. Use the raw UI Automator hierarchy when a documented container tag is not present in the formatted layout output.

## Automatic refresh during review

`automatic-presentation.xml` checks that each received request is presented once and waits for an
open sheet. `review-refresh.xml` sends a second request while the first is being reviewed, then checks
that the open confirmation stays usable and the second request opens once the first has closed. These
steps set no arrival deadline.
