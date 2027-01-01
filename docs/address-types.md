# Multi-Address Types

Users can select and monitor different Bitcoin address formats (Legacy/P2PKH, Nested SegWit/P2SH-P2WPKH, Native SegWit/P2WPKH, Taproot/P2TR). The implementation affects receive addresses and balance aggregation.

## Features

- **Primary address type**: The address format used when generating new receive addresses (Legacy, Nested SegWit, Native SegWit, Taproot).
- **Monitoring**: Which address types to include in the balance.

## Settings

Stored in `SettingsStore`:

- `selectedAddressType`: Primary receive address type (`"legacy"`, `"nestedSegwit"`, `"nativeSegwit"`, `"taproot"`).
- `addressTypesToMonitor`: List of address types to include in balance aggregation.

## Balance

- **Total onchain balance**: what bitkit-core's wallet reports over all monitored types.

## Address Type Preference Screen

- **Primary selection**: Radio list of address types. Receive gives addresses of the new type from then on.
- **Monitoring toggles**: Enable/disable monitoring per type. Disabling requires the wallet's history to be complete, a
  balance of zero and no unconfirmed payment that uses coins of the type.

## Changes and failures

- A change adds the type to the open wallet and then saves the setting; nothing restarts.
- If the change or the save fails, the settings stay as they were. A type that stayed loaded costs sync time only, and
  the next open loads what the settings name.
- Only one address type change runs at a time.

## Testing Matrix

| Flow          | Legacy | Nested SegWit | Native SegWit | Taproot                     |
| ------------- | ------ | ------------- | ------------- | --------------------------- |
| Receive       | ✓      | ✓             | ✓             | ✓                           |
| Send          | ✓      | ✓             | ✓             | ✓                           |
| CPFP/RBF      | ✓      | ✓             | ✓             | ✓                           |

Manual verification recommended for each address type and combinations.
