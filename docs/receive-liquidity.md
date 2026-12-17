# Receive Liquidity Behavior

This document describes how the receive flow decides whether to show a Lightning invoice, and whether Spark or the
LDK node creates it. Blocktank no longer sells Lightning channels, so the app never creates a CJIT: when the channels
cannot take a payment, Spark receives it, and without a usable Spark wallet Receive offers Savings only. See
[spark.md](spark.md#receiving) for Spark's side.

## Who creates the invoice

`LightningRepo.createInvoice` picks the node or Spark for each invoice:

- The node, when it runs and its ready channels can take the amount (`ReceiveLiquidityDecision`).
- Spark, when it can receive (ready and not in an emergency exit) and the node cannot: the node is stopped, there is no
  ready channel, ready inbound capacity is `0`, or a fixed amount is above it. A Paykit contact invoice without an
  amount stays on the node only with 1,000,000 sats of ready inbound capacity.

## Cases

- Opening Receive:
  - A new receive session starts from a fresh tab state.
  - If a Lightning invoice is available, the Auto and Spending tabs show and Auto is the default tab.
  - Otherwise only Savings shows (with the hardware and USDT tabs when those apply), and Savings is the default tab.
  - Temporary receive-session state, such as the selected tab and nested navigation, must not survive closing and
    reopening Receive.

- A usable Spark wallet:
  - A Lightning invoice is always available. Spark creates it whenever the channels cannot take the amount, so the
    unified QR includes Lightning for any amount.

- No usable Spark wallet, and no ready channel or ready inbound liquidity is `0`:
  - No Lightning invoice is created; the Auto and Spending tabs are hidden and the QR is Savings/onchain only.

- No usable Spark wallet, ready channel, inbound liquidity greater than `0`, zero/variable amount:
  - A Lightning invoice is allowed, even though the sender could later choose an amount above the available inbound
    capacity.

- No usable Spark wallet, ready channel, fixed amount less than or equal to inbound liquidity:
  - A normal BOLT11 invoice is created and the unified QR includes Lightning.

- No usable Spark wallet, ready channel, fixed amount greater than inbound liquidity:
  - No Lightning invoice is created; Receive falls back to the Savings tab and the onchain QR.

- Editing from Savings or Auto:
  - Editing sets the amount for the receive request.
  - If the edited amount can be received over Lightning, the regenerated invoice also includes that amount.
  - If it cannot, Auto falls back to the Savings tab and shows the onchain QR.

- Editing from a hardware receive tab:
  - Editing sets the amount for the hardware/onchain receive request.
  - Returning from the edit flow preserves the hardware receive tab when the edit originated there.
  - Editing from Savings or Auto while a hardware wallet is available still returns to the source tab, not the hardware tab.

## Invariants

- A Lightning invoice is available when Spark can receive, or the ready channels can take the current receive amount.
- Auto tab availability and default tab selection follow that availability.
- Ready channels alone do not imply Auto availability without Spark; fixed receive amounts must also fit within ready
  inbound liquidity.
- A cached invoice shows only while the node runs, or while Spark can receive and Spark created it.

## Platform Differences

No intentional platform differences are currently specified.
