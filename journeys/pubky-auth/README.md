# Pubky authorization

## Sign-in from a link

- `signin-cold-start.xml` checks a `pubkyauth://signin_grant` link opened while Bitkit is not running:
  the loading toast while the saved session restores, then the authorization sheet, which opens with
  the stored key's identity when the restore is deferred while online. The iOS
  counterpart is `open-signin-link.xml`, which opens the same flow through `bitkit://pubky-auth/signin`;
  only Android has the raw `pubkyauth` scheme, the loading toast and Authorize through to
  `PubkyAuthOK`. A restore that fails while
  the device is offline needs the device network toggled, which the journey environment does not
  provide, so that case is a manual test.
- `signin-with-second-link.xml` checks that a payment link opened while a sign-in link is pending,
  on the PIN screen in either order or over the open authorization sheet, opens only after the
  authorization sheet closes, and never drops the sign-in.
- `signin-expected-pubky.xml` checks a `pubkyauth://signin_grant` link that names the pubky it must be
  approved with (`spk`): this wallet's pubky opens the authorization sheet, another pubky is refused
  with a message naming it, and a repeated or malformed `spk` is an invalid request. Nothing is
  authorized.
- `signin-unreadable-app-request.xml` checks a `pubkyauth://signin_grant` link that carries an app's request to
  join the identity, or a part of one, which Bitkit can't read: it is an invalid request, never an ordinary sign-in.
- `shop-approved-in-ring.xml` checks a Paykit Server's sign-in link for a pubky that Pubky Ring manages: Ring approves
  it, and Bitkit shares the account afterwards, also when Bitkit was closed meanwhile. It is the one journey here that
  needs Pubky Ring, and it completes the authorization.

## Authorized Apps

- `authorized-apps.xml` checks the list of the apps connected to this pubky, their details, and that a disconnected
  Paykit Server can't request payments anymore. It needs a server that was approved from this phone.

## Grant signup

- `grant-signup.xml` checks consent, cancellation, homeserver registration, and profile setup for a fresh identity.
- `grant-signup-existing-identity.xml` checks approval with an existing identity without opening profile setup.
- `grant-signup-rejected-code.xml` checks the message for a signup code the homeserver refuses, and that no identity is created.

The first two require a fresh `pubkyauth://signup_grant` URL from a controlled requesting app, a reachable
homeserver and authorization relay, and a valid invite when required. The new-identity fixture
uses ordinary app permissions without a Bitkit companion claim. The rejected-code journey instead
needs a URL whose signup token that homeserver refuses, such as the token of a link another wallet
already completed.

Deliver each grant signup request through the main wallet scanner: copy the complete URL to the
device clipboard, tap **Scan**, then **Paste**, and allow clipboard access if prompted. Camera
permission is not required for Paste. Use this route on both platforms; iOS does not register the
raw `pubkyauth` scheme for OS link delivery.
