# Bitkit Pubky Auth companion claims

With the approval of a shop, Bitkit can share what the shop needs to receive payments: a watch-only Bitcoin account, and the USDT address if the seller agrees. The link says which of them the shop asks for; the shop's permissions alone never share either. How the shop itself is approved is described in [Pubky](pubky.md#approving-a-shop).

## Request

- The shop's `pubkyauth://signin_grant` link includes one `x-bitkit-claim` query parameter with one of two values:

  | Value | Asks for |
  | --- | --- |
  | `watch-only-account-v1` | A separate native SegWit Bitcoin account |
  | `watch-only-account-v1.usdt-address-v1` | The same, and the USDT address on Arbitrum One |

- Every other value is refused, and so are a repeated parameter and a claim without an app request that Paykit reads. A link without the parameter shares nothing.
- A shop that comes back is recognized by its App ID and the seller's pubky, which Bitkit saves with the account. Bitkit preselects that account; for any other shop it preselects a new one. An account from before Paykit v0.2 has no shop saved and is picked by hand once.
- A new account is a fresh native SegWit account. Account indexes begin at `1`, increase monotonically, and are never recycled. An unfinished account goes on with the next approval of the same link, or of the same shop if that may have it. It never goes to another seller, not even one who opens the same link.
- Bitkit names the account from the requesting service. The user can rename it later. The local name is not shared.
- Sharing the USDT address is optional. It is the wallet's existing address: sharing it creates no account and grants no spending authority, but the shop sees its public balance and history. Bitkit reads the address again before sending and stops if it isn't the one the seller saw.

## Message

Bitkit signs what it shares with its own app key, so it can do so whichever app holds the identity's key. Only the Paykit wallet the seller approves the service in signs it, while that is open. The message is:

| Size | Value |
| ---: | --- |
| 1 | Message version, `0x02` |
| 84 | Account |
| 64 | Ed25519 signature of the account statement |
| variable | Bitkit's app certificate, as Paykit returns it with the signature |
| 20 | USDT address, only if shared |
| 64 | Ed25519 signature of the USDT statement, only if shared |

The account is:

| Offset | Size | Value |
| --- | ---: | --- |
| 0 | 1 | Account version, `0x01` |
| 1 | 4 | BIP account index, unsigned big-endian |
| 5 | 1 | Address type, `0x00` for native SegWit |
| 6 | 78 | Base58Check-decoded extended public key, including its 4-byte version |

Both statements are signed with Paykit's `signStatement`. The signed bytes are the label and then each field, each with its length before it as an unsigned 32-bit big-endian integer:

| Label | Fields |
| --- | --- |
| `paykit-server/v1/watch-only-account` | Request hash (32), seller's public key (32), account (84) |
| `paykit-server/v1/usdt-address` | Request hash (32), seller's public key (32), USDT address (20) |

The request hash comes from Paykit's `readAppRequest`. With it and the seller's key in the statement, a message can't be moved to another link or another seller. The certificate shows the server that the seller's identity let this Bitkit in.

A message holds at most 2,008 bytes, what fits the relay's limit once encrypted.

## Delivery and lifecycle

- bitkit-core's `pubkyDeliverCompanionMessage` encrypts the message with the link's secret and sends it over a relay channel derived from the claim and that secret. It approves nothing.
- Bitkit sends the message first and approves the shop once it is sent. If sending fails, nothing is approved and the seller can try again.
- When a message may have arrived although sending failed, a retry sends the same bytes again. The account and the USDT choice can't be changed for that link then. It is made again without the address only if USDT was switched off meanwhile.
- What Bitkit keeps for a retry belongs to the link's request and what the link asks for. It is in memory only and goes with the open Paykit wallet, so also with a sign-out or a wipe. Once it is gone, nothing is shared in its place before the seller has chosen what: a sheet that opened with it goes back to the consent, with the USDT address switched off.
- Once the wallet of the approval closed, nothing is set up, signed or sent any more, not even a message made before.
- Bitkit saves a new account, marks it as authorizing and loads it before the message is sent, because the shop can use the account as soon as it has it. An account that was never sent goes back to pending and is unloaded. One the shop may have stays loaded, whatever happens to the approval.
- The shop is saved with its account right before the message is sent, and any other account it had loses it. If sending fails or is canceled, the accounts get their earlier shops back; only a new account the shop may have stays with it.
- The account becomes active when the shop has joined, right away or when an approval that was cut short finishes later. That counts only for an account whose message arrived for sure, and only in the wallet it belongs to: an earlier approval of the shop can end while another account is still being sent. One that is new in a newer setup waits for that setup's own approval, also once it has arrived.
- Account registration and address revelation finish before the message is sent. LDK's periodic sync fetches transaction history; a full wallet sync isn't needed.
- Disabling tracking unloads the account from LDK Node at runtime. It does not delete persisted wallet state, the xpub, or the shop's permissions.
- LDK Node starts without the accounts; after each start a WorkManager worker loads enabled active or authorizing accounts into the running node, and keeps loading when the app closes. Electrum full scans use a batch size of `100` and stop gap of `1000`.
- Bitkit pre-reveals external receive indexes `0...999` for each tracked account. LDK then maintains a rolling stop-gap window: the first address with transaction history must be at or below index `999`, and after activity at index `n`, the next active index must be at or below `n + 1000` so there are never `1000` consecutive inactive addresses.
- After each node start, the worker reconciles persisted account state with LDK and restores the pre-revealed range. Accounts removed by a backup remain scheduled for unload until reconciliation succeeds, allowing transient failures to retry safely.
- Account metadata, including the shop, and monotonic allocation state are included in the existing encrypted wallet backup and use the same JSON field names on iOS and Android.

## Consent

The shared UI identifier `PubkyAuthWatchOnlyConsent` marks the original wallet introduction, and `PubkyAuthShareUsdt` its USDT switch. Journey specifications cover visible consent and cancellation.
