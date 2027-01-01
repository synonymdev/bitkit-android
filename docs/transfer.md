# Transfer System

## Domain Language

- **Transfer to Spending** = from Savings (on-chain) to Spending (Spark). Savings pays Spark's deposit address and the
  deposit is claimed into the Spark balance. It creates no transfer record; see
  [spark.md](spark.md#transfer-to-spending).
- **Transfer to Savings** = from Spending to Savings:
  - Spark withdrawals send the Spark balance to a Savings address. They create no transfer record; see
    [spark.md](spark.md#transfer-to-savings).
  - Spark emergency exits take the Spark balance on chain without the Spark operators; see
    [spark-exit.md](spark-exit.md).

## Transfer records

`TransferEntity` is a record of money on its way. The only kind the app still creates is `SPARK_EXIT`; `SparkExitRepo`
settles it when the exit ends. While it is active its amount shows as in transfer to Savings
([balance.md](balance.md)).

The other types come from versions that had Lightning channels: `TO_SPENDING` and `MANUAL_SETUP` for opening one,
`TO_SAVINGS`, `COOP_CLOSE` and `FORCE_CLOSE` for closing one. They stay readable, in the database and in backups:

- `TransferRepo.syncTransferStates` settles the active ones, as the app has no channels that could finish them.
- The payment that funded a channel keeps showing as a transfer in the activity list.
- Settled records are kept. They bring back the transfer label for a hardware wallet's funding transaction after the
  device was removed and paired again.

## Backup and restore

The transfer records are part of the wallet backup, in the same format as in earlier versions.
