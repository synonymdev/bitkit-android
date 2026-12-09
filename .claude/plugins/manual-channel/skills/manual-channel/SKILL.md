---
name: manual-channel
description: >
  This skill should be used when a Bitkit dev build needs a Lightning channel on regtest: opening one to bitkit-docker's
  LND through Manual Setup, giving the wallet inbound capacity or a Spending balance from LND, or closing it
  cooperatively or by force. Blocktank no longer sells channels, so journeys that need a channel (Transfer to Savings
  with channels, close connection, force close, receive or send over a channel) get it this way. Triggers: "open a
  channel", "manual setup", "regtest channel", "local LND", "inbound capacity", "force close", "close connection".
version: 0.1.0
---

# Manual channel on regtest

Blocktank no longer sells channels, so a channel on regtest comes from Manual Setup to bitkit-docker's LND (container
`lnd`, P2P on host port `23735`). Run the stack from a sibling checkout, `../bitkit-docker` (from a worktree, the main
clone's sibling); every `./bitcoin-cli` and `docker compose` command below runs there.

Spark is separate: a dev build still connects Spark to Lightspark's hosted regtest, which shares no chain with this
stack. For a journey that needs both a channel and Spark, see the `spark-regtest` skill.

## 1. Start the stack

```sh
docker compose up -d   # bitcoind, Electrum, LND, LNURL server; wait 30 to 60 s
./bitcoin-cli fund     # first run only: mines 101 blocks for the chain wallet
```

`curl -s http://localhost:23000/health | jq .lnd` shows LND's pubkey, URI, a fresh address and its balance.

## 2. Build the app for the local stack

```sh
just run docker
```

This builds the dev debug app with `E2E=true` (Electrum `tcp://10.0.2.2:60001`, the emulator's host), installs it and
runs `adb reverse` for `23735` (LND) and `23000` (LNURL server).

- A phone: build with `E2E_LOCAL_HOST=127.0.0.1` and also `adb reverse tcp:60001 tcp:60001`.
- An existing dev install keeps its saved Electrum server: uninstall first, or in Settings › Advanced › Electrum Server
  tap Reset To Default, then Connect To Host.

## 3. Fund both sides

```sh
./bitcoin-cli send 0.2 "$(curl -s http://localhost:23000/health | jq -r '.lnd.address')" -m   # LND
./bitcoin-cli send 0.002 <the app's Receive address> -m                                       # app Savings
```

## 4. Open the channel from the app

Copy LND's URI to paste in the app: `curl -s http://localhost:23000/health | jq -r '.lnd.uris[0]'`
(`<pubkey>@127.0.0.1:23735`, reachable through the `adb reverse` above; on an emulator `10.0.2.2:23735` also works).

1. Settings › Advanced › Lightning Connections (`Channels`) › `+` (`NavigationAction`) › Manual Setup (`FundManual`).
   The Transfer Unavailable sheet also leads here.
2. Paste the URI, or fill `NodeIdInput`, `HostInput` and `PortInput`, then `ExternalContinue`. The app connects to the
   peer here.
3. Enter the amount (at most the spendable Savings balance minus the fee), `ExternalAmountContinue`, swipe to confirm.
   `ExternalSuccess` shows.
4. `./bitcoin-cli mine 6`. The channel is usable once its detail screen (Lightning Connections › `Channel`) shows
   `IsUsableYes` and the Spending balance shows it.

The app funds this channel, so the wallet gets a Spending balance and no inbound capacity.

## 5. Inbound capacity or Spending from LND

For a journey that receives over Lightning, let LND open the channel to the app:

1. Connect the app to LND first: do step 4.1 and 4.2, then leave the amount screen.
2. Read the app's node id in Settings › Advanced › Lightning Node (`LightningNodeInfo`, value `LDKNodeID`).
3. Open and confirm it:

```sh
docker compose exec -T lnd lncli --lnddir /home/lnd/.lnd --network regtest \
  openchannel --node_key <app node id> --local_amt 100000 --private
./bitcoin-cli mine 6
```

Add `--push_amt <sats>` to also give the wallet a Spending balance without spending its Savings.

## 6. Close the channel

- Cooperative: Transfer to Savings, or the channel's Close Connection (`CloseConnection`, then `CloseConnectionButton`),
  then `./bitcoin-cli mine 6`.
- Force close from the app: in App Status › Lightning Node, disconnect LND's peer (port `23735`), and stop LND
  (`docker compose stop lnd`) so the app cannot reconnect, then Transfer to Savings. Start LND again after the force
  close. Once the cooperative close gives up, the Force Transfer sheet shows (`ForceTransferButton`). The retry
  interval and give-up time are `TransferViewModel`'s constants (1 min and 30 min); shorten them locally to test
  faster. Then `./bitcoin-cli mine 144` for the timelock, and one more block for the sweep.
- From LND: `listchannels` gives the `channel_point` (`<funding txid>:<index>`), then `closechannel` closes it (add
  `--force` for a force close), and mine as above:

  ```sh
  docker compose exec -T lnd lncli --lnddir /home/lnd/.lnd --network regtest listchannels
  docker compose exec -T lnd lncli --lnddir /home/lnd/.lnd --network regtest \
    closechannel --funding_txid <txid> --output_index <index>
  ```

## Reset

`docker compose down -v && rm -rf ./lnd ./lnurl-server/data && docker compose up --build -d` starts the chain and LND
from scratch; uninstall the app too, since its wallet and channels belong to the old chain.
