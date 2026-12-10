---
name: spark-exit
description: >
  This skill should be used when debugging a Spark emergency exit (force transfer) on an Android device or emulator:
  reading the exit record, its phase and step states, broadcast results, fee funding and background work from storage
  and logs, without reading the state machine. Triggers: "spark exit stuck", "emergency exit", "force transfer",
  "spark-exit.json", "exit not moving", "exit needs funding".
version: 0.1.0
---

# Inspect a Spark emergency exit

How the exit works is in `docs/spark-exit.md`. This skill reads what a running or finished exit did. The commands need
a debug build (`run-as`). Set `<package>` to the build you debug: `to.bitkit.dev` on regtest, `to.bitkit` on mainnet
(testnet has no Spark); `{network}` is `regtest` or `bitcoin`, and `wallet<n>` is the wallet index
(`wallet0` for most wallets).

## 1. The record

```sh
adb shell "run-as <package> cat files/{network}/wallet<n>/spark-exit.json" \
  | jq 'del(.exitStateSnapshot, (.. | objects | .tx_hex, .cpfp_tx_hex, .txHex))'
```

The record holds the exit's signed transactions and the SDK's exit data; the `jq` filter drops those fields. Error text
a chain host returned (`broadcastLog[].lastOutcome`, `leftoverSweep.rejection`) stays and can quote a submitted
transaction, so read it before sharing the output. Print the raw record only when a step's transaction itself is needed.

Read in this order:

- `phase`, tagged by its name: `{"awaitingFunding":{"requiredSats":…}}`, `needsFunding` (same shape), `running`,
  `done`, or `failed` with its `reason`. Optional fields are left out when unset.
- `funding`: the funding address and the confirmed coins adopted from it; `fundingPaymentTxid` and `savingsSendStarted` for a payment from
  Savings, `savingsRefusal` when its fee rose and the user must pay again.
- `generation` and `recovery`: the current build. `recovery` holds the SDK's signed transactions per leaf in the SDK's
  JSON shape; the Breez CLI's `check-recover-funds` reads the same record.
- `broadcastLog`: one entry per transaction of the current generation, with `attempts`, `rejections`,
  `lastOutcome`, `isAccepted`, `isInputSpent`, `feeChainFailures` and `acceptedAtHeight`.
- Rebuild state: `isRebuilding`, `isRedoRebuild`, `isRebuiltFromChain`, `stallRebuilds` (3 means it stopped
  rebuilding and shows "not moving"), `isFeeBumpPending`.
- Leaves: `leafIds`, `leftBehindLeaves` (the SDK refused them: dropped from this exit, left on Spark), `waitingLeafIds`, `failedLeaves`, `lostLeaves`.
- After the end: `leftover` and `leftoverSweep`, the sweep of unused fee funding back to Savings.

Next to it, `spark-exit-lost-leaves.json` and `spark-exit-earlier-addresses.json`. A `spark-exit.unreadable-*.json`
copy means only that the record could not be decoded. When the copy still held enough, the app salvaged a new record from it: an
exit that was still running rebuilds from chain (`isRebuiltFromChain` until a rebuilt step confirms), and one that had
ended keeps its phase. When it held too little, the app deleted the record and kept only the copy.

## 2. The chain

Check a `broadcastLog` txid on the exit's read host: `https://api.bitkit.to/electrs` on mainnet, Spark's hosted regtest
mempool (`https://regtest-mempool.us-west-2.sparkinfra.net/api`) or the local stack's chain URL on regtest.

```sh
curl -s https://api.bitkit.to/electrs/tx/<txid>/status
curl -s https://api.bitkit.to/electrs/blocks/tip/height
```

A step waiting for its timelock answers "not mature" until its parent has enough confirmations; that is normal for
days to weeks. On regtest, mine the blocks: `./spark mine` on the local stack (see the `spark-regtest` skill).

## 3. The logs

```sh
adb shell "run-as <package> ls files/logs/"
adb shell "run-as <package> cat files/logs/<newest>.log" | grep -E 'SparkExit|SparkService'
```

Tags: `SparkExitRepo`, `SparkExitDriver`, `SparkExitWork`, `SparkExitWorker`, `SparkExitReceiver`, `SparkService`. The
lines that tell the story:

- `Driving Spark exit in phase '…'`: a tick ran, in the foreground or from the background worker.
- `Needs '<n>' sats of fee funding in total for the Spark exit`: waiting for funding.
- `Built Spark exit generation '<n>' of '<k>' transactions`: a build or rebuild.
- `Broadcast Spark exit '<kind>' '<txid>': '<outcome>'`: `accepted`, `retry: …`, `not mature: …`,
  `inputs missing: …` or `rejected: …`.
- `Checked Spark exit generation '<n>': '<verdict>'`: the SDK's Valid, Done or Redo.
- `Rebuilding Spark exit …` with its reason, `Leaving behind Spark exit leaf …`, `Dropping Spark exit leaves … claimed
  by an older state`.
- `Failed to check the Spark exit, sending without the SDK` and `Every Spark exit step confirmed; ending the exit
  without the SDK`: the SDK was not connected.
- `Connected Spark wallet on '<network>' with chain '<url>' and exit 'true'`: Spark reconnected for the exit.

## 4. Background work

```sh
adb shell dumpsys jobscheduler | grep -A3 <package>
adb shell "run-as <package> cat shared_prefs/spark-exit-work.xml"
```

The periodic work `spark-exit-tick` runs every 15 minutes with a network connection, and `spark-exit-catch-up` once
when the deadline alarm fires. Boot and app updates schedule the periodic work again. `spark-exit-work` holds the alarm times (`warn-at`, `deadline-at`) and the last alert posted. Power
Save Mode shows as the exit's Battery alert and background restrictions as its Restricted alert; battery optimization
alone raises no alert.

## Common states

- Stuck in `AwaitingFunding`: nothing reached the funding address, or the Savings payment was refused
  (`savingsRefusal`).
- `Running` with `not mature` outcomes: waiting for timelocks; mine on regtest, wait on mainnet.
- Repeated `rejected` for one txid: after 3 the driver rebuilds; after 3 rebuilds that move nothing, it stops.
- `Failed` with "Claimed by an older state": every leaf's refund input was spent by an older state.
