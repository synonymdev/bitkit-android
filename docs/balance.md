# Balance Management in Bitkit

## Domain Language

- **Spending** = Lightning balance, held on Spark
- **Savings** = On-chain balance, held by bitkit-core's wallet

## Core UX Requirement

Money in transfer between the two is not shown as available in either:

- A deposit to Spending that is not claimed yet shows as in transfer to Spending.
- What a Spark emergency exit still brings to Savings shows as in transfer to Savings.

## Where the numbers come from

`DeriveBalanceStateUseCase` builds `BalanceState`. It waits for no sync, so each number has a stand-in for while it
cannot be read:

- **Savings**: what the on-chain wallet reports (`LightningRepo.getSavingsReading`). The saved number shows until the
  wallet has its own; a restored wallet has no saved number and shows what it found.
- **Spending**: what Spark told in this run of the app, plus what an exit has outside of it. Before that, the saved
  number. Earlier versions saved one number for Spark and their Lightning node together. That one shows until Spark was
  read, and is 0 once Spark was asked online and gave no answer.
- **In transfer to Spending**: the Spark deposits that are not claimed yet.
- **In transfer to Savings**: the Spark emergency exits that are not settled.
- **Largest Lightning send**: what Spark can send after its service fee. A maximum an earlier version saved can be a
  channel's and is not used.
- **Largest on-chain send**: a quote for a send of everything. Without one in time, a share of the balance is held back
  for the fee.

Money that the Lightning node of an earlier version had is in none of these numbers. `NodeRecordRepo` keeps a record of
it on the device for support.

See [spark.md](spark.md), [spark-exit.md](spark-exit.md) and [transfer.md](transfer.md).
