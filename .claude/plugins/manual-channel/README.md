# Manual Channel Plugin

A Claude Code plugin with the `manual-channel` skill: open a Lightning channel on regtest between a Bitkit dev build and
bitkit-docker's LND through Manual Setup, give the wallet inbound capacity or a Spending balance, and close the channel.
Blocktank no longer sells channels, so this is how a journey gets one.

## Setup

Run once from the repo root (re-run anytime to update):

```sh
./.claude/install-plugins.sh
```

Restart Claude Code once. The `manual-channel:manual-channel` skill is then available.

## Usage

The skill triggers on things like "open a channel", "manual setup", "regtest channel", "local LND" or "force close".
