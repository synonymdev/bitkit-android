# Screens map

Every `*Screen.kt` under `app/src/main/java` and, in the [Wear OS](#wear-os) section, `wear/src/main/java`, grouped by feature package, with the frame that renders it on the `Bitkit - Handoff vNN` page of the Bitkit Figma file (`ltqvnKiejWj0JQiqtDf2JJ`, always the highest `vNN`).

Columns:

- Android: the Compose screen file. Every `*Screen.kt` has exactly one row per app: phone screens in the sections before [Wear OS](#wear-os), watch screens in that section, so a file name both apps use has a row in each. `ScreensMapTest` checks each app against its own sections and fails when a screen is added or removed without updating this file. A row is the only requirement, a design is not.
- Figma: `Flow › Frame`, where Flow is the `SectionTitle` above the frame on the handoff page and Frame is the top-level frame name. `todo` when the screen shipped ahead of its design; `n/a` when no design is intended (dev tools, debug screens).

Frame names are stable across handoff iterations; node ids are not, so the map lists names only. Sheets, dialogs, and composables without the `Screen` suffix are out of scope.

## appwidget/config

| Android | Figma |
| - | - |
| AppWidgetConfigScreen.kt | `n/a` |

## ui

| Android | Figma |
| - | - |
| NodeInfoScreen.kt | Settings > Advanced › Advanced > Node ID |

## ui/components

| Android | Figma |
| - | - |
| AuthCheckScreen.kt | Active user › Enter PIN |

## ui/onboarding

| Android | Figma |
| - | - |
| CreateWalletScreen.kt | New user › Wallet set up |
| CreateWalletWithPassphraseScreen.kt | New user › Wallet set up advanced |
| IntroScreen.kt | New user › Intro |
| OnboardingSlidesScreen.kt | New user › Onboarding Self-Custody / Onboarding Lightning / Onboarding Privacy |
| RestoreWalletScreen.kt | Restore wallet › Restore wallet |
| TermsOfUseScreen.kt | New user › Acknowledgements |
| WarningMultipleDevicesScreen.kt | Multiple Devices › Multiple Devices Warning |

## ui/screens

| Android | Figma |
| - | - |
| CriticalUpdateScreen.kt | Update › Forced update |
| MigrationLoadingScreen.kt | Update › Forced migration |
| SplashScreen.kt | New user › Splash and loading screen |

## ui/screens/common

| Android | Figma |
| - | - |
| ComingSoonScreen.kt | Soon › Coming Soon |

## ui/screens/contacts

| Android | Figma |
| - | - |
| AddContactScreen.kt | Contacts › Add new contact |
| ContactActivityScreen.kt | Contacts › Contact activity |
| ContactDetailScreen.kt | Contacts › Contact details |
| ContactImportOverviewScreen.kt | Profile › Profile Contacts Import |
| ContactImportSelectScreen.kt | Profile › Profile Contacts Import Select |
| ContactsIntroScreen.kt | Contacts › My contacts |
| ContactsScreen.kt | Contacts › My contacts list |
| EditContactScreen.kt | Contacts › Contact Edit |

## ui/screens/paymentrequests

| Android | Figma |
| - | - |
| CreatePaymentRequestScreen.kt | Payment Request (from Receive > Contacts OR Contact profile OR Payment Requests) › Request payment enter amount / Payment Request (from Edit invoice) › Request payment details |
| IncomingPaymentRequestDetailsScreen.kt | Subscriptions › Payment Request Details |
| PaymentRequestsScreen.kt | Payment Requests › Payment Requests |

## ui/screens/profile

| Android | Figma |
| - | - |
| CreateProfileScreen.kt | Profile › Profile Create |
| EditProfileScreen.kt | Profile › Profile Edit |
| PayContactsScreen.kt | Profile › Pay Contacts Setup |
| ProfileIntroScreen.kt | Profile › Profile Intro |
| ProfileScreen.kt | Profile › Profile active |
| PubkyChoiceScreen.kt | Profile › Profile Create or use existing |

## ui/screens/recovery

| Android | Figma |
| - | - |
| RecoveryMnemonicScreen.kt | `n/a` |
| RecoveryModeScreen.kt | `n/a` |

## ui/screens/scanner

| Android | Figma |
| - | - |
| QrScanningScreen.kt | Send (QuickPay) › Scan QR invoice Quickpay |

## ui/screens/settings

| Android | Figma |
| - | - |
| DevSettingsScreen.kt | `n/a` |
| FeeSettingsScreen.kt | `n/a` |
| LdkDebugScreen.kt | `n/a` |
| LegacyRnRecoveryScreen.kt | `n/a` |
| ProbingToolScreen.kt | `n/a` |
| VssDebugScreen.kt | `n/a` |

## ui/screens/shop

| Android | Figma |
| - | - |
| ShopIntroScreen.kt | Shop (Bitrefill & BTCMaps) › Shop Onboarding |
| shopDiscover/ShopDiscoverScreen.kt | Shop (Bitrefill & BTCMaps) › Shop Discover |
| shopWebView/ShopWebViewScreen.kt | Shop (Bitrefill & BTCMaps) › Shop Gift Cards |

## ui/screens/subscriptions

| Android | Figma |
| - | - |
| AllowancesScreen.kt | `todo` |
| CreateSubscriptionScreen.kt | Subscriptions › Create Subscription / Choose Subscription Recipient / Sent Subscription Proposal |
| SubscriptionsScreen.kt | Subscriptions › Subscriptions Intro / Subscriptions overview |

## ui/screens/transfer

| Android | Figma |
| - | - |
| FundingScreen.kt | Lightning Onboarding From Suggestion Card › Fund Spending Balance / No Bitkit Savings |
| SavingsAdvancedScreen.kt | Transfer to Savings (Channel Closure or Spark transfer) › Advanced |
| SavingsAvailabilityScreen.kt | Transfer to Savings (Channel Closure or Spark transfer) › Network Fee & Availability |
| SavingsConfirmScreen.kt | Transfer to Savings (Channel Closure or Spark transfer) › Review Transfer to Savings |
| SavingsIntroScreen.kt | Transfer to Savings (Channel Closure or Spark transfer) › Transfer to Savings Intro |
| SavingsProgressScreen.kt | Transfer to Savings (Channel Closure or Spark transfer) › Funds In Transfer |
| SettingUpScreen.kt | Funds In Transfer (spark) › Transfer - Processing Payment |
| SpendingAmountScreen.kt | Transfer to Spending Balance From Savings (Spark) › Transfer to Spending / Transfer to Spending Balance From HW Device (spark) › Transfer to Spending |
| SpendingConfirmScreen.kt | Transfer to Spending Balance From Savings (Spark) › Review |
| SpendingIntroScreen.kt | Transfer to Spending Balance From Savings (Spark) › Introduction |
| TransferIntroScreen.kt | Lightning Onboarding From Suggestion Card › Introduction |
| TransferLearnMoreScreen.kt | Transfer to Spending Balance From Savings (Spark) › Learn More |

## ui/screens/transfer/external

| Android | Figma |
| - | - |
| ExternalAmountScreen.kt | Manual Setup › Lightning Manual Setup Input |
| ExternalConfirmScreen.kt | Manual Setup › Lightning Manual Setup Confirm |
| ExternalConnectionScreen.kt | Manual Setup › Lightning Manual Setup |
| ExternalSuccessScreen.kt | Manual Setup › Lightning Manual Done |
| LnurlChannelScreen.kt | Third-party LSP › LSP LNBIG |

## ui/screens/transfer/hardware

| Android | Figma |
| - | - |
| SpendingHwSignScreen.kt | Transfer to Spending Balance From HW Device (spark) › Review & Sign |
| SpendingHwSignedScreen.kt | Transfer to Spending Balance From HW Device (spark) › Transfer Confirmed (TX  signed) |

## ui/screens/trezor

| Android | Figma |
| - | - |
| TrezorScreen.kt | Connect Hardware › Hardware Connect Device |

## ui/screens/wallets

| Android | Figma |
| - | - |
| HardwareWalletScreen.kt | Hardware › Wallet Hardware |
| HomeScreen.kt | Wallet On-chain › Wallet BTC |
| SavingsWalletScreen.kt | Savings, Spending, Hardware Balances › Savings Populated |
| SpendingWalletScreen.kt | Savings, Spending, Hardware Balances › Spending Ready |

## ui/screens/wallets/activity

| Android | Figma |
| - | - |
| ActivityAssignContactScreen.kt | Wallet Lightning - Transfer to Spending Balance › TX Lightning Assign Contact |
| ActivityDetailScreen.kt | Transaction Details › TX On-chain Confirmed / TX Lightning |
| ActivityExploreScreen.kt | Transaction Details › TX On-chain Technical |
| AllActivityScreen.kt | Activity › Activity |

## ui/screens/wallets/receive

| Android | Figma |
| - | - |
| EditInvoiceScreen.kt | Send (Contact) (Lightning) › Edit invoice populated |
| ReceiveQrScreen.kt | Receive Lightning Active › Receive Auto (Unified QR) |

## ui/screens/wallets/send

| Android | Figma |
| - | - |
| AddTagScreen.kt | Send (Paste) (On-chain) › Tag |
| HwSendSignScreen.kt | Send (Hardware Device) (On-chain) › Sign with Hardware Device |
| SendAddressScreen.kt | Send (Paste) (On-chain) › Address and Invoice |
| SendAmountScreen.kt | Send (Paste) (On-chain) › Set amount |
| SendCoinSelectionScreen.kt | Send (Paste) (On-chain) › Coin selection |
| SendConfirmScreen.kt | Send (Paste) (On-chain) › Confirm Send Onchain |
| SendContactSelectScreen.kt | Send (Contact) (Lightning) › Send to contact |
| SendErrorScreen.kt | Send (Paste) (On-chain) › Transaction failed |
| SendFeeCustomScreen.kt | Send (Paste) (On-chain) › Set custom fee |
| SendFeeRateScreen.kt | Send (Paste) (On-chain) › Speed |
| SendPendingScreen.kt | Send (Edge cases) › Transaction pending Lightning |
| SendPinCheckScreen.kt | Active user › Enter PIN |
| SendQuickPayScreen.kt | Send (QuickPay) › QuickPay Paying |
| SendRecipientScreen.kt | Send › Send Bitcoin |

## ui/screens/wallets/suggestion

| Android | Figma |
| - | - |
| BuyIntroScreen.kt | Buy Bitcoin › Buy Bitcoin |

## ui/screens/wallets/usdt

| Android | Figma |
| - | - |
| UsdtDepositReceiveScreen.kt | Receive USDT › HW QR / Recipient / Specify Amount (populated) / Fee To Add Liquidity |
| UsdtDepositsScreen.kt | Activity › Transaction Cross Network USDT / Transaction Receiving USDT Tech details |
| UsdtWalletScreen.kt | Savings, Spending, Hardware, USDT Balances › Wallet USDT (funds & activity) / Wallet USDT (empty) |

## ui/screens/wallets/withdraw

| Android | Figma |
| - | - |
| WithdrawConfirmScreen.kt | LNURL › LNURL Withdraw |
| WithdrawErrorScreen.kt | LNURL › LNURL Withdraw Failed |

## ui/screens/widgets

| Android | Figma |
| - | - |
| AddWidgetsScreen.kt | Widgets › Add Widgets |
| WidgetsIntroScreen.kt | Widgets › Widgets onboarding |
| blocks/BlocksEditScreen.kt | Widgets › Bitcoin Blocks Widget Settings |
| blocks/BlocksPreviewScreen.kt | Widgets › Bitcoin Blocks wide |
| calculator/CalculatorPreviewScreen.kt | Widgets › Bitcoin Calculator wide |
| facts/FactsPreviewScreen.kt | Widgets › Bitcoin Facts wide |
| headlines/HeadlinesEditScreen.kt | Widgets › Bitcoin Headlines Widget Settings |
| headlines/HeadlinesPreviewScreen.kt | Widgets › Bitcoin Headlines wide |
| price/PriceEditScreen.kt | Widgets › Bitcoin Price Widget Feed Default |
| price/PricePreviewScreen.kt | Widgets › Bitcoin Price wide |
| suggestions/SuggestionsPreviewScreen.kt | Widgets › Bitcoin Suggestions |
| weather/WeatherEditScreen.kt | Widgets › Bitcoin Weather Widget Settings |
| weather/WeatherPreviewScreen.kt | Widgets › Bitcoin Weather wide |

## ui/settings

| Android | Figma |
| - | - |
| BackupSettingsScreen.kt | Back up wallet › Data Backups |
| BlocktankRegtestScreen.kt | `n/a` |
| ChannelOrdersScreen.kt | `n/a` |
| LanguageSettingsScreen.kt | Settings > General › Settings Language |
| LogsScreen.kt | `n/a` |
| SettingsScreen.kt | Settings Categories › Settings General |
| SwapsScreen.kt | `n/a` |

## ui/settings/advanced

| Android | Figma |
| - | - |
| AddressTypePreferenceScreen.kt | Settings > Advanced › Advanced > Bitcoin address type |
| AddressViewerScreen.kt | Settings > Advanced › Advanced > Bitcoin UTXOs |
| CoinSelectPreferenceScreen.kt | Settings > Advanced › Advanced > Coin selection |
| ElectrumConfigScreen.kt | Settings > Advanced › Advanced > Electrum server |
| RgsServerScreen.kt | `n/a` |
| WatchOnlyAccountsScreen.kt | Settings > Advanced › Advanced > Payment Accounts |

## ui/settings/appStatus

| Android | Figma |
| - | - |
| AppStatusScreen.kt | Support & App Status › App Status OK |

## ui/settings/backgroundPayments

| Android | Figma |
| - | - |
| BackgroundPaymentsIntroScreen.kt | Settings > General › BackgroundPayments Intro |

## ui/settings/backups

| Android | Figma |
| - | - |
| BackupIntroScreen.kt | Back up wallet › Backup Intro |
| ConfirmMnemonicScreen.kt | Back up wallet › Backup Recovery Phrase Confirm |
| ConfirmPassphraseScreen.kt | Back up wallet › Backup Passphrase Confirm |
| MetadataScreen.kt | Back up wallet › Bitcoin wallet backup data |
| MultipleDevicesScreen.kt | Back up wallet › Bitcoin wallet back multidevice |
| ResetAndRestoreScreen.kt | Back up wallet › Reset wallet |
| ShowMnemonicScreen.kt | Back up wallet › Backup Recovery Phrase Displayed |
| ShowPassphraseScreen.kt | Back up wallet › Backup Passphrase |
| SuccessScreen.kt | Back up wallet › Backup Recovery Phrase Confirmed |
| WarningScreen.kt | Back up wallet › Backup Passphrase Keep Safe |

## ui/settings/general

| Android | Figma |
| - | - |
| DefaultUnitSettingsScreen.kt | Settings > General › Setting Default Unit |
| HardwareWalletsSettingsScreen.kt | Settings > General › Hardware Wallets |
| LocalCurrencySettingsScreen.kt | Settings > General › Settings Local Currency |
| TagsSettingsScreen.kt | Settings > General › Tags |
| WidgetsSettingsScreen.kt | Settings > General › Widgets |

## ui/settings/lightning

| Android | Figma |
| - | - |
| ChannelDetailScreen.kt | Settings > Advanced › Connection details |
| CloseConnectionScreen.kt | Settings > Advanced › Close connection |
| LightningConnectionsScreen.kt | Settings > Advanced › Lightning Connections overview |
| SparkDetailScreen.kt | Settings > Advanced › Connection details Spark |
| SparkExitConfirmScreen.kt | Force transfer to Savings (Spark emercency exit) › Force Transfer to Savings Confirm |
| SparkExitFeeBumpScreen.kt | `todo` |
| SparkExitFundingScreen.kt | Force transfer to Savings (Spark emercency exit) › Force Transfer to Savings Emercency fees / Force Transfer to Savings Emercency fees External |
| SparkExitIntroScreen.kt | Force transfer to Savings (Spark emercency exit) › Force Transfer to Savings |
| SparkExitPayScreen.kt | Force transfer to Savings (Spark emercency exit) › Force Transfer to Savings Confirm External |
| SparkExitProgressScreen.kt | Force transfer to Savings (Spark emercency exit) › Force Transfer to Savings Progress |
| SparkExitQuoteScreen.kt | Force transfer to Savings (Spark emercency exit) › Force Transfer to Savings Costs |

## ui/settings/pin

| Android | Figma |
| - | - |
| PinBiometricsScreen.kt | Security › Use Face ID |
| PinChooseScreen.kt | Security › Create passcode |
| PinConfirmScreen.kt | Security › Create passcode |
| PinManagementScreen.kt | Settings > Security › PIN Enabled |
| PinPromptScreen.kt | Settings > Security › PIN Change Enter Current |
| PinResultScreen.kt | Security › Create passcode |

## ui/settings/quickPay

| Android | Figma |
| - | - |
| QuickPayIntroScreen.kt | Settings > General › QuickPay Intro |
| QuickPaySettingsScreen.kt | Settings > General › QuickPay Settings |

## ui/settings/support

| Android | Figma |
| - | - |
| ReportIssueResultScreen.kt | Support & App Status › Support Report Success |
| ReportIssueScreen.kt | Support & App Status › Support Report |
| SupportScreen.kt | Support & App Status › Support |

## ui/settings/transactionSpeed

| Android | Figma |
| - | - |
| CustomFeeSettingsScreen.kt | Send (Paste) (On-chain) › Set custom fee |
| TransactionSpeedSettingsScreen.kt | Settings > General › Speed |

### USDT receive

[Figma](https://www.figma.com/design/ltqvnKiejWj0JQiqtDf2JJ/Bitkit-Wallet?node-id=49861-374947):
Receive Dollars, network selection, amount entry, estimated fees, QR and address details share the existing Receive sheet.
Amount entry stays in dollars with a BTC equivalent; QR and shared payment amounts preserve USDT precision. See `journeys/usdt-receive-amount-and-units.xml`.

### USDT opt-in and network selection

`UsdtIntroSheet.kt` implements [New: USDT](https://www.figma.com/design/ltqvnKiejWj0JQiqtDf2JJ/Bitkit-Wallet?node-id=50228-146387). `SettingsScreen.kt` includes the [USDT (Tether) switch](https://www.figma.com/design/ltqvnKiejWj0JQiqtDf2JJ/Bitkit-Wallet?node-id=48063-277709). Both are covered by `journeys/usdt-opt-in.xml`.

`UsdtNetworkPicker.kt` shares the receive network rows with the [send network sheet](https://www.figma.com/design/ltqvnKiejWj0JQiqtDf2JJ/Bitkit-Wallet?node-id=50231-146880); all available routes remain scrollable.

### Update spending balance

`MoveToSparkSheet.kt` implements [Modal Update Spending Balance](https://www.figma.com/design/ltqvnKiejWj0JQiqtDf2JJ/Bitkit-Wallet?node-id=52052-404808) and [Spending Balance Updated](https://www.figma.com/design/ltqvnKiejWj0JQiqtDf2JJ/Bitkit-Wallet?node-id=52052-409823) in Wallet Lightning - Transfer to Spending Balance. Its in-flight and failed states have no frame and keep their earlier copy in the same sheet. Covered by `journeys/transfer/move-to-spark.xml`; the update before a payment is covered by `journeys/send/update-spending-balance-payment.xml`.

### Watch pairing

`WatchSheet.kt` (Settings › General › Watch) pairs a Wear OS watch, shows the paired one and sets the watch's own QuickPay limits; see `docs/wear.md`, Pairing. `WatchInstallSheet.kt`, a timed sheet, offers to install Bitkit on a connected watch without it. `WatchPairSheet.kt`, another timed sheet, offers to pair a connected watch that has Bitkit and opens `WatchSheet.kt` on the pairing. `PayOnWatch.kt` adds Pay on Watch to the send review (`SendConfirmScreen.kt`). No design exists for any of them yet. Covered by `journeys/settings/watch-no-watch-connected.xml`, `journeys/settings/watch-quickpay-pin.xml`, `journeys/wear/pair-*.xml`, `journeys/wear/quickpay-watch-limit.xml` and `journeys/wear/pay-request-from-phone.xml`.

## Wear OS

The watch app's screens, under `wear/src/main/java/to/bitkit/wear`. None has a design yet. `HomeScreen.kt`, `SettingsScreen.kt`, `ActivityDetailScreen.kt` and `ReceiveQrScreen.kt` share their file names with phone screens and have their own rows here.

### ui/components

Layout scaffolds that other screens build on, not screens of their own.

| Android | Figma |
| - | - |
| CenteredScreen.kt | `n/a` |
| ListScreen.kt | `n/a` |
| MessageScreen.kt | `n/a` |

### ui/screens/activity

| Android | Figma |
| - | - |
| ActivityDetailScreen.kt | `todo` |
| ActivityScreen.kt | `todo` |

### ui/screens/home

| Android | Figma |
| - | - |
| HomeScreen.kt | `todo` |

### ui/screens/onboarding

| Android | Figma |
| - | - |
| OnboardingScreen.kt | `todo` |

### ui/screens/pair

| Android | Figma |
| - | - |
| PairScreen.kt | `todo` |

### ui/screens/receive

| Android | Figma |
| - | - |
| ReceiveQrScreen.kt | `todo` |
| ReceiveScreen.kt | `todo` |

### ui/screens/removed

| Android | Figma |
| - | - |
| WalletRemovedScreen.kt | `todo` |

### ui/screens/restore

| Android | Figma |
| - | - |
| RestoreChecksumScreen.kt | `todo` |
| RestorePassphraseScreen.kt | `todo` |
| RestoreStartScreen.kt | `todo` |
| RestoreWordScreen.kt | `todo` |

### ui/screens/send

| Android | Figma |
| - | - |
| SendScreen.kt | `todo` |

### ui/screens/settings

| Android | Figma |
| - | - |
| AboutScreen.kt | `todo` |
| SettingsScreen.kt | `todo` |

### ui/screens/start

| Android | Figma |
| - | - |
| StartErrorScreen.kt | `todo` |

### ui/screens/unsupported

| Android | Figma |
| - | - |
| UnsupportedScreen.kt | `todo` |
