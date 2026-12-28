# Onchain receive journeys

These journeys cover the received sheet and notification for onchain deposits (issue #797).

Savings run on the on-chain wallet of bitkit-core. When a sync of that wallet finds a payment, in the
mempool or already in a block, the wallet decides once whether the user is told, stores that, and hands it
to `OnchainEffectsRouter`. With the app in front it shows the received sheet, otherwise a notification.

A payment first seen in a block is told only when that block is less than one hour old by the device
clock. What the full scan after a restore or an update finds stays silent, however new it is (#1342),
while a payment that arrives later is told again. A restored wallet whose last index the old Lightning node
stored shows an address after its first sync, 20 at most before that scan ended; any other restored wallet
shows one after the scan. The restore journey needs a throwaway emulator, since it
wipes the app and restores a public test seed.

The Lightning node still syncs a wallet of its own on the same seed. Its `LDK event fired` lines with
`OnchainTransactionReceived` and `OnchainTransactionConfirmed` say nothing about what Savings saw or
showed, so do not judge these journeys by them.

## Preconditions

- Onboarded regtest wallet that finished its first sync. Fund and mine with the `lsp` helper at the repo root.
- With the app in front, the next sync starts 10s after the last one ended. In the background the wallet
  syncs only while the "Bitkit is running in background" service runs, 120s after the last sync ended.
- For the confirmed-only journeys, run the deposit and the mine in one shell command. The app logs no line
  that tells a payment found in the mempool from one found in a block. When the sheet shows before the mine
  command returned, the run tested the other path; repeat with a new address.
- The background journey needs background payments enabled (Settings > Notifications).
- The app logs under the `APP` logcat tag, so `adb logcat -d -s APP:V` is enough to read `Opened on-chain
  wallet` and `Ran full scan`.
- The Receive sheet's tabs carry no test tag; select the Savings tab by its label.
