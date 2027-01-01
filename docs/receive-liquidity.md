# Receive Liquidity Behavior

This document describes when the receive flow shows a Lightning invoice. Spark creates every one of them, so it depends
on Spark alone. See [spark.md](spark.md#receiving) for Spark's side.

## Cases

- Opening Receive:
  - A new receive session starts from a fresh tab state.
  - If a Lightning invoice is available, the Auto and Spending tabs show and Auto is the default tab.
  - Otherwise only Savings shows (with the hardware and USDT tabs when those apply), and Savings is the default tab.
  - Temporary receive-session state, such as the selected tab and nested navigation, must not survive closing and
    reopening Receive.

- A usable Spark wallet:
  - A Lightning invoice is available for any amount, or without one, so the unified QR includes Lightning.

- No usable Spark wallet (not connected, not supported on the network, or in an emergency exit):
  - No Lightning invoice is created; the Auto and Spending tabs are hidden and the QR is Savings/onchain only.

- Editing from Savings or Auto:
  - Editing sets the amount for the receive request.
  - With a usable Spark wallet, the regenerated invoice also includes that amount.
  - Without one, Auto falls back to the Savings tab and shows the onchain QR.

- Editing from a hardware receive tab:
  - Editing sets the amount for the hardware/onchain receive request.
  - Returning from the edit flow preserves the hardware receive tab when the edit originated there.
  - Editing from Savings or Auto while a hardware wallet is available still returns to the source tab, not the hardware tab.

## Invariants

- A Lightning invoice is available when Spark can receive.
- Auto tab availability and default tab selection follow that availability.
- A cached invoice shows only while Spark can receive and Spark created it. One that the node of an earlier version made
  is replaced.
