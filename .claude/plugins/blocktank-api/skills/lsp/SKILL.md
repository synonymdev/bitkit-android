---
name: lsp
description: >
  This skill should be used when the user asks to interact with the Blocktank LSP API on
  staging regtest, "mine blocks", "deposit sats", "pay invoice", "look up a Blocktank order" or
  "CJIT entry", or mentions "blocktank" or "LSP" during bitkit development.
version: 0.1.0
---

# Blocktank LSP API

Blocktank was Bitkit's Lightning Service Provider (LSP). It no longer opens channels: on staging, creating an order, opening a paid order, creating a CJIT entry and the gift routes return 404, and `POST /regtest/channel/close` fails (500 `Worker method closeChannelByFundingTx not found`). What staging still serves, and this skill covers, is service info, lookups of existing orders and CJIT entries, and the regtest chain and payment tools. Spending balances now come from Spark, which this skill does not cover.

All requests and responses use JSON. Staging's `/regtest/*` routes need basic auth: set `BLOCKTANK_REGTEST_AUTH=user:password` and the script sends it; without it they return `401`. Other routes need no authentication.

## Configuration

**Default base URL:** `https://api.stag0.blocktank.to/blocktank/api/v2` (staging)

Override with the `BLOCKTANK_API_URL` environment variable:
- Local instance: `http://localhost:9000/api`

## API Script

Call any endpoint using the `./lsp` wrapper at the repo root:

```bash
./lsp <GET|POST> <path> [json_body]
```

Examples:

```bash
# Get service info
./lsp GET /info

# Mine 6 blocks
./lsp POST /regtest/chain/mine '{"count":6}'

# Deposit to an address
./lsp POST /regtest/chain/deposit '{"address":"bcrt1q...","amountSat":500000}'
```

The script outputs raw JSON. Pipe to `jq` for formatting if needed.

On HTTP errors (4xx/5xx), the script prints the status code to stderr and the error response body to stdout, then exits with code 1.

## Endpoint Quick Reference

### Service Info

| Method | Path | Description |
|--------|------|-------------|
| GET | `/info` | Service info, LSP nodes, channel size limits, fee rates |

### Channel Orders (lookup only)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/channels/:id` | Get order by ID |
| GET | `/channels?ids[]=` | Get multiple orders (1-50 IDs) |

### CJIT Entries (lookup only)

| Method | Path | Description |
|--------|------|-------------|
| GET | `/cjit/:id` | Get CJIT entry status |

### Regtest Tools (regtest only)

| Method | Path | Description |
|--------|------|-------------|
| POST | `/regtest/chain/mine` | Mine blocks (default: 1) |
| POST | `/regtest/chain/deposit` | Deposit sats to address (default: 100,000) |
| POST | `/regtest/channel/pay` | Pay a Lightning invoice |
| GET | `/regtest/channel/pay/:id` | Get payment status |

## Common Workflows

### Create an Invoice in the App

Dev debug builds only, with Spark connected. The `DevToolsProvider` takes calls from the adb shell alone:

```bash
adb shell "content call --uri content://to.bitkit.dev.devtools \
  --method createInvoice --arg '{\"amount\":1000,\"description\":\"test\"}'"
```

The invoice is Spark's, and Blocktank staging cannot pay it: the two have no Lightning route to each other. See the
`spark-regtest` skill for what can.

## State Machines

These describe the orders and CJIT entries the lookup routes return.

### Order States (`state2`)

```
created → paid → executed
    ↘ expired
```

- `created` — waiting for payment
- `paid` — payment confirmed, ready to open channel
- `executed` — channel opened successfully
- `expired` — order timed out

### Payment States (`payment.state2`)

```
created → paid → refundAvailable → refunded
    ↘ canceled
```

### Channel States (`channel.state`)

```
opening → open → closed
```

### CJIT States (`state`)

```
created → completed
    ↘ expired
    ↘ failed
```

## Detailed API Reference

For full request/response schemas, field constraints, and error codes for every endpoint, consult:

- **`references/api-reference.md`** — Complete API reference with all fields, types, defaults, and validation rules
