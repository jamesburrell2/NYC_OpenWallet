# NewYorkCoin Wallet for iPhone

A NewYorkCoin-only wallet, written in Swift. It keeps its keys on the phone and talks to an Electrum
server (`electrum.paywith.nyc:50002` unless you change it). It works with the network as NewYorkCoin
Core v2.1.1 and older nodes run it today.

This is new code and shares none with the Android app, whose wallet module has a non-commercial
license. Everything in this folder is MIT licensed.

## What it does

- Creates a wallet with a 24-word recovery phrase, or restores one from 12 to 24 words, with or
  without a BIP39 password.
- Uses the same account as OpenWallet for Android (`m/44'/179'/0'`, legacy addresses that start with
  R), so a phrase opens the same NYC balance in both.
- Sends with no fee, receives with QR codes and `newyorkcoin:` links, and shows history.

## Safety choices

- **SegWit stays off.** The wallet never shows a `nyc1` address and refuses to pay one, because the
  network doesn't enforce SegWit yet and anyone could take those coins. When the node reports
  `csv_segwit` as active, change `NewYorkCoin.segwitIsEnforced` and add the address type.
- The phrase is in the keychain, on this iPhone only. Reading it (to send, or to show it) takes
  Face ID, Touch ID or the passcode.
- The server's certificate is always checked, and there is no way to turn that off.
- Every transaction is checked against its id, so a server can't lie about the amounts being spent.
- The wallet does **not** check blocks itself. A dishonest server could hide a payment, or show an
  incoming one that isn't real. It can't take coins.

Known limits: mining rewards paid straight to a public key don't show, the same as in the Android
wallet. Coins on a SegWit address made by an older Android version don't show here either.

**This wallet has not had an outside security review.** Get one before the public trusts it with
real money.

## Layout

| Folder | What it is |
| --- | --- |
| `NYCWalletKit/` | The engine: keys, addresses, signing, syncing. No UI. Includes libsecp256k1 0.7.1 |
| `NYCWallet/` | The app's screens, keychain storage and connection handling |
| `NYCWalletUITests/` | Walks through the app in the simulator and takes screenshots |
| `tools/regtest.py` | Pays real nodes on a private test chain |

## Building and testing

Open `NYCWallet.xcodeproj` in Xcode 26 or later and run it. There is nothing to install first.
GitHub Actions (`.github/workflows/ios.yml`) builds and tests every change on a Mac, so no Mac is
needed for that.

The engine's tests also run on Linux: `cd NYCWalletKit && swift test`. For the test against a real
node and ElectrumX, see the top of `tools/regtest.py`.

## Releasing

1. Apple only accepts wallets from developers **enrolled as an organization**
   ([guideline 3.1.5(i)](https://developer.apple.com/app-store/review/guidelines/)), which needs a legal
   entity and a D-U-N-S number. An individual account isn't enough for the App Store.
2. Set `DEVELOPMENT_TEAM` and, if needed, the bundle ID (`nyc.paywith.wallet`).
3. Answer Apple's export compliance question about encryption. This is a legal statement, so the
   project doesn't answer it for you.
4. Archive in Xcode and upload to TestFlight first.
