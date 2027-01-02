# Spark emergency exit

The emergency exit (a unilateral exit; the UI calls it a force transfer) moves the Spark balance to Savings on chain
without the Spark operators' help. The SDK prepares and signs the exit transactions; the app funds their fees,
broadcasts them, follows them to confirmation, and sweeps what is left of the fee funding back to Savings. An exit can
take up to about 4 weeks because of the timelocks. For the Spark basics see [spark.md](spark.md); the `spark-exit`
skill shows how to read a running exit's state on a device.

## Components

- `SparkExitRepo`: starts, funds, cancels and fee-bumps an exit, ticks it in the foreground and background, and exposes
  `SparkExitState` to the UI.
- `SparkExitDriver`: one tick of the state machine: build, broadcast, check, rebuild and sweep.
- `SparkExitRecord` and `SparkExitStore`: the exit record, saved as JSON; also the lost-leaf store.
- `EsploraSparkExitChain` and `SparkExitHosts`: chain reads and broadcasts.
- `SparkExitFundingKey` and `SparkExitMath` (in `SparkExitFunding.kt`), `SparkExitFundingRelease`, `SparkExitSweep`, `SparkExitEarlierAddress`: the funding key and fee
  math, when funding is let go, the leftover sweep, and earlier funding addresses to keep watching.
- `SparkExitWork`, `SparkExitWorker`, `SparkExitReceiver`: the background tick, the deadline alarm and the exit's
  notifications.
- `BreezSparkExitRecovering` in `SparkService`: the SDK calls the driver uses.
- Screens: `SparkExitIntro`, `SparkExitQuote`, `SparkExitFunding`, `SparkExitPay`, `SparkExitConfirm`,
  `SparkExitProgress` and `SparkExitFeeBump` under `ui/settings/lightning/`, opened from the Spark row in Lightning
  Connections.

## Starting and funding

The quote prices every leaf of the balance at the fastest fee rate, to a fresh Savings address. Exit transactions pay
their fees through CPFP children funded from a dedicated address on its own key (BIP84 account 7797, one address per
exit). The user pays that address from Savings, which needs `Env.sparkSharesNodeChain`, or from any other wallet; the
funding screen polls every 15 s. Starting an exit creates a `SPARK_EXIT` transfer record, which `SparkExitRepo` settles
when the exit ends and the Savings wallet lists every transaction the exit paid it with (`noteSavings`). One it doesn't
list, and still doesn't once every on-chain wallet synced past that height and past the tip the exit's chain had then,
no longer counts (`noteSavingsSync`), which the record keeps.

An exit can be cancelled only while it waits for funding and nothing was paid or seen at the funding address. If
coins reached the address by the time of the cancel, they are swept back to Savings. Otherwise the record is deleted
and the address stays watched for 28 days; a later payment to it shows with its balance on the Spark detail, and is
not swept automatically.

## State machine

The record's phase is one of:

- `AwaitingFunding`: waiting for the fee funding.
- `Running`: transactions are built and being broadcast.
- `NeedsFunding`: the SDK needs more fee funding (after fees rose, or for a rebuild).
- `Done`: every step confirmed.
- `Failed`: cancelled, claimed by an older state, no leaf could be exited, or nothing left to recover.

Each tick, by phase:

- Waiting for funding: once the funding has confirmed and the SDK is connected, the driver builds the exit: the SDK
  prepares the chosen leaves and signs the transactions with their CPFP children. The record is saved before anything
  is broadcast. Leaves the SDK refuses are left behind: dropped from this exit and left on Spark. Waiting and failed
  leaves are retried later.
- Running: the driver asks the SDK to check the exit. Valid broadcasts the ready steps; Done ends the exit; Redo
  rebuilds it.
- Done or Failed: the driver watches for late payments and sweeps leftover funding back to Savings.

A step is broadcast once it is ready (its parent confirmed and its timelock passed), on every tick until a host accepts
it, and then again every 10 minutes until it confirms, in case a node dropped it. The timelocks come from the SDK; the app adds none.

## Broadcast and read hosts

- Mainnet reads only Bitkit's Esplora, `https://api.bitkit.to/electrs`. It broadcasts there first (packages on
  `/txs/package`), then through `https://mempool.space/api` and `https://blockstream.info/api`. The first host that
  accepts wins.
- Regtest reads and broadcasts on one host: Spark's hosted regtest mempool, or the local stack's chain URL.
- A transaction with a CPFP child goes out as a two-transaction package. A host's answer is read as accepted, retry
  later, not mature yet, inputs missing or rejected.

## Rebuild rules

The driver rebuilds the exit when:

- the SDK's check returns Redo;
- a CPFP child died, or a step was rejected 3 times or its fee chain failed 3 times;
- a step stays unverified, or the user asked for a fee bump (at most once per block);
- a leaf was left behind or lost.

A rebuild re-imports the SDK's exit state snapshot first, starts a new generation, and never rebroadcasts an older
generation's transactions. A refund whose input is spent in two rebuilds in a row is lost (claimed by an older state)
and dropped; if every leaf is lost, the exit fails. After 3 rebuilds that move nothing, the exit stops rebuilding and
tells the user it is not moving.

## Without the SDK

The tick reconnects Spark first if an earlier reconnect for the exit failed. Without it, the driver still broadcasts each step that is due, checking
dependencies and timelocks against the chain, and ends the exit once every step confirmed. Building and rebuilding wait
for the SDK, and fee rates come from the chain host. The background worker runs every 15 minutes with a network
connection; it ticks without the SDK first, then starts Spark (never the Lightning node) and ticks again. A deadline
alarm fires if the exit falls behind before the operators' window closes.

## What the UI blocks

Starting an exit waits up to 2 minutes for sends in flight (`SparkRepo.awaitSpendsIdle`) and refuses to start if one
is still sending. During an exit:

- Spark's sendable and Spending balances are zero and Spark is not usable.
- Sends, withdrawals and receives on Spark are refused.
- Transfer to Spending shows the Transfer Unavailable sheet, and the Spark detail disables Transfer to Savings.
- App Status shows Spark as pending; the Home banner and the exit's notifications open the progress screen.

The SDK reconnects with leaf optimization off for the exit, and the `SPARK_EXIT` backup skips uploads while it runs.

## Storage

Under `{network}/wallet{n}/` in the app's files directory:

- `spark-exit.json`: the exit record (version 1), written atomically. Its `recovery` field uses the SDK's JSON shape,
  so the same record works on iOS and with the Breez CLI. An unreadable record is copied aside as
  `spark-exit.unreadable-<time>.json`, then salvaged when it still holds enough: a running exit rebuilds from chain, an ended
  one keeps its phase. Otherwise the record is deleted and only the copy stays.
- `spark-exit-lost-leaves.json` and `spark-exit-earlier-addresses.json`.

The record is not in any backup category: a restored wallet rebuilds an exit from the `SPARK_EXIT` exit state. The
funding address indexes travel in the metadata backup.
