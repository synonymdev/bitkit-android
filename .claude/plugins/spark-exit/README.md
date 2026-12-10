# Spark Exit Plugin

A Claude Code plugin with the `spark-exit` skill: read a Spark emergency exit's record, step states and broadcast
results from a device's storage and logs, so a stuck exit can be debugged without reading the state machine.

## Setup

Run once from the repo root (re-run anytime to update):

```sh
./.claude/install-plugins.sh
```

Restart Claude Code once. The `spark-exit:spark-exit` skill is then available.

## Usage

The skill triggers on things like "spark exit stuck", "emergency exit", "force transfer", "spark-exit.json" or
"exit not moving".
