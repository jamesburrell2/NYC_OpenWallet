# libsecp256k1 0.7.1

Unmodified copy of the core library from https://github.com/bitcoin-core/secp256k1
(MIT, see COPYING), taken from Ubuntu's source package `libsecp256k1_0.7.1.orig.tar.gz`,
sha256 `420e5339a461986737641cea6303d0f37d2042438bfbe4ed0d2bfa72be78d158`.

Only the files needed for ECDSA are here: tests, benchmarks, build files and the
optional modules (Schnorr, ECDH, MuSig and so on) are left out. `include/module.modulemap`
is ours.
