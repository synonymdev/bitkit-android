# Spark

Bitkit's Spending balance runs on Spark through the Breez SDK (`breez_sdk_spark`), next to any Lightning channels the
wallet still has from LDK. Blocktank no longer sells channels, so a new wallet's Spending balance is Spark only. This
document covers how the app sets up the SDK and when it uses Spark; the emergency exit has its own document,
[spark-exit.md](spark-exit.md). For running a dev build on Spark's regtest, see the `spark-regtest` plugin.

## Components

- `SparkService`: wraps the SDK. Connects and disconnects it, wipes its storage, creates invoices, sends, follows
  deposits and their claims, reads fee rates, and exports and imports the exit state.
- `SparkRepo`: Spark's state (`SparkState`: ready, balance, sendable amount, exiting), its lifecycle, sends and
  withdrawals, deposit claims, activity rows, and the exit data backup.
- `SparkSendKey`: derives each send's idempotency key from the seed, so a retried send is never paid twice. iOS derives
  the same keys.
- `LightningRepo`: decides per payment whether Spark or the node pays or receives, and starts Spark with the node.
- `DeriveBalanceStateUseCase`: adds Spark's balance to Spending and sets the Lightning send maximum.
- `SparkFundingViewModel`: Transfer to Spending. `TransferViewModel`: Transfer to Savings.
- The emergency exit components are listed in [spark-exit.md](spark-exit.md).

## SDK setup

`SparkService.connect` builds the SDK from the wallet's mnemonic and passphrase, with its default storage under
`{network}/wallet{n}/spark/` in the app's files directory. The Spark wallet derives its keys on its own path
(`m/8797555'`), so its funds never mix with the LDK node's.

`SparkService.configure` applies Bitkit's settings over the SDK defaults, on every network:

- Real-time sync server: off.
- LNURL server (`lnurlDomain`), so no Lightning address from Breez: off.
- Default external input parsers: off. Bitkit parses what the user scans itself and never sends it to third parties.
- Maximum deposit claim fee: the network's recommended rate plus 2 sat/vB, so a deposit is not claimed early on its
  own; Transfer to Spending sets each claim's fee itself (see below).
- Leaf optimization: on, except during an emergency exit.

Two live Spark instances on one seed are unsafe while real-time sync is off; see `docs/wear.md` for how the watch app
keeps its own Spark wallet.

Networks:

- Mainnet needs `BREEZ_API_KEY` (environment, Gradle property, `local.properties` or keychain; see `README.md`). The
  SDK reads the chain from Bitkit's Esplora, `https://api.bitkit.to/electrs`.
- Regtest uses Lightspark's hosted regtest with the SDK's default chain service, or bitkit-docker's local Spark stack
  when a debug build sets `SPARK_LOCAL_CONFIG_B64` and `SPARK_LOCAL_CHAIN_URL` with `E2E=true`.
- Testnet and signet have no Spark: Spending there is channels only.

`Env.sparkSharesNodeChain` says whether Spark, the LDK node and Savings read the same chain. It is always true off
regtest. On regtest it needs the local stack with matching Spark and Electrum hosts. On the hosted regtest it is always
false: Savings syncs over Electrum only, and `ESPLORA_URL` moves the node alone, so with it set it is false too.
Transfer to Spending, a Spark withdrawal to Savings and exit funding from Savings need it, since they move coins
between the two.

## Lifecycle

- `LightningRepo.start` starts Spark alongside the node unless the wallet is being wiped. Spark stays connected for the
  life of the process, so Lightning payments keep working while the node is stopped in background.
- `SparkRepo.start` restores interrupted sends and deposits, connects, imports any restored exit data, syncs, and
  records Spark payments as activity.
- The SDK's events flow through `SparkService` to `SparkRepo.onSdkEvent`: syncs and deposits refresh the state,
  payment events record activity and reach the node event handlers as if the node had sent them.
- Wiping the wallet disconnects the SDK and deletes its storage, the restored exit data and the exit record.

## Paying

`LightningRepo.shouldPayWithSpark` decides for each Lightning payment: Spark pays when the node cannot (it is not
running, starting or initializing, or the usable channels' outbound limit is below the amount) and Spark's sendable balance covers it. The node
pays otherwise. Each retry decides again; a failed Spark payment never falls back to the node in the same attempt. An
amountless invoice with no amount entered stays on the node. LNURL pay fetches an invoice first and follows the same
rule.

Normal on-chain sends always come from Savings. The only on-chain send from Spark is a Paykit contact payment's
withdrawal route (see Paykit below).

Fees:

- Spark adds a service fee of 0.25% (`SparkFees.SERVICE_FEE_PPM`), rounded up. The sendable balance is the largest
  amount whose amount plus service fee fits the balance.
- The fee shown before paying comes from the SDK's `prepareSend` quote, shown as the Instant fee like a channel's
  routing fee.
- A payment refuses to go out if its fee is above the caller's limit, or by default 1% plus 50 sats.
- The Lightning send maximum is the larger of the channels' outbound limit and Spark's sendable balance; one payment
  never splits across the two.

## Receiving

`LightningRepo.createInvoice` decides where an invoice is created:

- With the node stopped, Spark creates it whenever it can receive.
- With the node running, Spark creates it when the channels cannot take the amount (`ReceiveLiquidityDecision`): no
  ready channel, no inbound capacity, or a fixed amount above it. A Paykit contact invoice without an amount needs
  1,000,000 sats of inbound capacity to stay on the node.
- Otherwise the node creates it.

Spark invoices are BOLT11 only, and the wallet remembers them as its own so it never pays itself. Receive's behaviour is
in [receive-liquidity.md](receive-liquidity.md).

## Transfer to Spending

Transfer to Spending sends coins from Savings, or a hardware wallet, to Spark's static deposit address, then claims the
deposit into the Spark balance. It needs Spark usable and `Env.sparkSharesNodeChain`; otherwise the Transfer
Unavailable sheet shows. It creates no transfer record; the on-chain send is marked as a Spark funding.

The user picks the claim speed on the confirm screen (`SparkClaimSpeed`):

- Instant (shown as Fast): pays the SDK's provider to credit the deposit before it is mature, up to the fee ceiling the
  user accepted (the fastest rate plus 2 sat/vB for the claim transaction, plus 0.2% of the amount). `SparkRepo` polls
  for an offer for about 5 minutes. A higher offer asks the user again; no offer falls back to waiting.
- Later (shown as Normal): waits for the deposit to mature (3 confirmations) and pays the lower claim fee at the
  half-hour rate.

The on-chain send itself uses the fast rate and refuses if its fee rose since the quote. A sent deposit is kept for 14
days so its claim resumes after a relaunch. The Home banner and `SettingUpScreen` show its progress.

## Transfer to Savings

Transfer to Savings closes every open channel and withdraws the Spark balance in one flow. A wallet with only Spark
skips the availability screen.

- The Spark withdrawal sends the whole balance to a fresh Savings address with the fee taken from it, at the medium
  rate. The confirm screen shows the Spark fee, refuses a balance too small to cover fee and dust, and refuses if the
  fee or balance changed before the swipe. It runs first, before the channel closes, and needs
  `Env.sparkSharesNodeChain`.
- Channels close cooperatively and get a transfer record each; a close that keeps failing offers the Force Transfer
  sheet. See [transfer.md](transfer.md).
- When the fee cannot be quoted and channels are open, the transfer moves the channels alone: the amount shows only their
  funds, Spark keeps its balance, and Retry quotes again.

The withdrawal's arrival in Savings is marked as a transfer, so it shows no received sheet.

## Paykit

Contact payments go through bitkit-core's Paykit router (`PaykitRouteRepo`), from the source the user selected:

- From Savings, the router sees only the contact's on-chain endpoints and pays one directly or not at all.
- From Spending, the router sees the Lightning balance only, so it pays a Lightning endpoint directly and no on-chain
  endpoint. Spark's balance counts as Lightning balance, so a Lightning endpoint is paid from Spark or channels by the
  rule above.
- When Spending pays nothing directly and the contact published an on-chain endpoint, the app quotes a Spark
  withdrawal route (`SparkRepo.withdrawalRouteLeg`: the amount plus Spark's fee plus the on-chain broadcast fee) and asks
  the router again, even when Savings could have paid that endpoint directly. Paying it withdraws from Spark to the contact's address.
- Only one contact withdrawal can be pending at a time.

See [pubky.md](pubky.md) for the contact side.

## Activity

Spark Lightning payments are ordinary Lightning activity rows, keyed by payment hash; retries of one invoice collapse
into one row. Contact withdrawals are on-chain rows that confirm once the payout is mined, and Boost is disabled on
them.

## Backup and restore

The `SPARK_EXIT` backup category holds the SDK's unilateral exit state (`SparkExitBackupV1`), which can reach several
MB. It lets a restored wallet run an emergency exit without the Spark operators.

- It is uploaded once Spark has synced after each connection, and again when the SDK reports a changed exit state,
  debounced by 60 s. No upload happens while an exit runs.
- The first upload after a connection merges the stored copy into Spark before replacing it, so no stored exit data is
  lost.
- Restore runs after metadata, settings and widgets, and before the wallet, Blocktank and activity categories: it stages the data under `spark-restore/`, connects Spark and imports it.
  If Spark cannot connect yet, the data stays staged for the next start. Data from another network is skipped.
- A backup Spark cannot import is kept aside under `SPARK_EXIT_REJECTED_<hash>` (the same key as iOS) and never
  overwritten, and the next upload replaces the main copy.

The exit record itself is not backed up; see [spark-exit.md](spark-exit.md).
