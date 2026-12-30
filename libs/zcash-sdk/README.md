# Zcash SDK 5.0.0 (Zec.rocks)

`maven/` holds the Zcash Android SDK that the wallet module uses, built from source. The authors
haven't published it yet. It is needed because the published SDKs can't make valid transactions
since the NU7 and NU8 network upgrades.

- Source: https://github.com/zecrocks/zcash-android-wallet-sdk (draft pull request 6)
- Commit: `98ffd9e5` (the full hash is in `SOURCE_COMMIT`)
- License: MIT, see `LICENSE`
- Changes: `openwallet.patch`. It builds only the arm64-v8a and x86_64 libraries that this app
  ships, makes Cargo use the lock file as it is, and updates Rust dependencies with known
  security problems.
  It also generates the protobuf code with version 3.25.8. Code from the original version (4.34)
  crashes with protobuf-java 3.x, which the wallet's own older messages need. The app must use
  protobuf-java 3.25.8 for the same reason.
  Last, it adds `Synchronizer.refreshTransparentHistory()`, because the SDK only looks for
  transparent coins that are still unspent and would leave older payments out of the history.

## Ycash

The patch also adds the network `ZcashNetwork.Ycash`, which uses a native library of its own. The
Zcash library is the same as without it. `ycash-lib/` holds what the Ycash library is made of:

- `patches/`: `zcash_protocol` 0.12.1 and `zcash_address` 0.15.1 with Ycash's upgrade heights,
  coin type and address prefixes in the place of Zcash's. Compare them
  with the published versions to see the changes. The tests inside these two packages still
  expect the Zcash values.
- `generate.py`: copies the Rust and Kotlin code of the Zcash library under other names, and sends
  change to Sapling, because Ycash has no Orchard.
- `tree_sizes.rs`: works out the size of the Sapling tree, which Ycash's servers don't report.
- `checkpoints/`: the Sapling tree after every 10,000th block, from a server's `GetTreeState`.
  Later ones aren't required, but make a new wallet's first scan shorter.
- `check/`: tests with real Ycash blocks and transactions. Run `cargo test` there after changes.

Ycash's servers don't report subtree roots either, so its blocks are scanned from the oldest to the
newest. Scanning the newest first, as for Zcash, fails at the end of a tree section.

When Ycash schedules a network upgrade, its height and branch id must be added to `patches/`, or
payments stop working.

## Building it again

You need JDK 17, the Android SDK with NDK 27.0.12077973, and Rust 1.92.0 with the
`aarch64-linux-android` and `x86_64-linux-android` targets.

```sh
git clone https://github.com/zecrocks/zcash-android-wallet-sdk && cd zcash-android-wallet-sdk
git checkout "$(cat <this folder>/SOURCE_COMMIT)"
git apply <this folder>/openwallet.patch
cp -r <this folder>/ycash-lib . && python3 ycash-lib/generate.py
RUSTUP_TOOLCHAIN=1.92.0 ./gradlew -I <this folder>/unsigned.init.gradle publishToMavenLocal \
  -PIS_SNAPSHOT=false -PLIBRARY_VERSION=5.0.0-openwallet.1 -Dmaven.repo.local=<this folder>/maven
```

Gradle downloads JDK 21 for part of the build. Afterwards, delete the `zcash-android-sdk-incubator`
folder and the `-sources` and `-javadoc` files, which the app doesn't use.

`SHA256SUMS` lists the files in `maven/`. Check them with `sha256sum -c SHA256SUMS`.

## Known problems in its dependencies (2026-12-30)

- `rsa` 0.9.10, RUSTSEC-2023-0071: used only by the Tor client, which this app turns off.
- `libsqlite3-sys` 0.35.0, RUSTSEC-2026-0459: needs a crafted database file. The app opens only
  databases that it made in its private storage.
- `crypto-bigint` 0.5.5, RUSTSEC-2026-0387: in the lock file, but not in the Android build.
- `bincode`, `chrono`, `humantime` and `paste` have open notices, mostly because they are no
  longer maintained.

Replace this folder with the published release when there is one.
