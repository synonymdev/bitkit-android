# Pubky marketplace server setup

This suite covers Bitkit approving a Paykit Server setup request that shares a watch-only Bitcoin
account. The two-wallet marketplace purchase and the Paykit-only consent and reconnect journeys drove
Paykit v0.1, whose `paykit-access-v1` claim Bitkit now refuses, so they were removed with it.

- `approval-while-node-restarts.xml` checks that a Bitcoin watch-only setup approved while the node is stopped or rebuilding completes on the first Authorize and is tracked once the node starts.
- `shop-contact-import.md` lists the manual cases for importing Shop sellers as contacts when the Paykit wallet opens.

With a live fixture, the server accepts the message for a watch-only request, with and without the USDT
address. Unknown, duplicate, mismatched or removed claims must fail closed.

## Required integration fixture runtime

The journey needs a controlled integration fixture runtime. It must provide:

- A fresh Pubky testnet or isolated staging namespace reachable by the wallet.
- A Paykit Server using the [companion-claim contract](../../docs/pubky-auth-companion-claims.md), with a
  `/setup` auth URL whose payload requests `x-bitkit-claim=watch-only-account-v1`.
- A regtest bitcoind and Electrum/Fulcrum endpoint on the same chain, configured in the wallet before
  its first launch.

Android emulators reach host services through `10.0.2.2`. When the Pubky testnet runtime advertises
its homeserver endpoints as localhost, map its TCP services into each emulator before creating a
profile:

```sh
adb -s <device> reverse tcp:6286 tcp:6286
adb -s <device> reverse tcp:6287 tcp:6287
adb -s <device> reverse tcp:6288 tcp:6288
adb -s <device> reverse tcp:15411 tcp:15411
adb -s <device> reverse tcp:15412 tcp:15412
```

Create a profile with **Create profile with Bitkit**, or use a Ring identity whose root secret is
available to Bitkit.

The [bitkit-docker](https://github.com/synonymdev/bitkit-docker) `marketplace` profile provides this runtime
([`docs/pubky-marketplace.md`](https://github.com/synonymdev/bitkit-docker/blob/main/docs/pubky-marketplace.md)):

- `./pubky-marketplace setup-url` prints the `/setup` auth URL; `setup-wait <flow>` waits for the setup to complete.
  Its Paykit Server still requests `paykit-access-v1.watch-only-account-v1`, which Bitkit refuses, so the
  journey needs a server that requests the watch-only account alone.
