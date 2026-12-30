package com.openwallet.core.coins.families;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.ZcashAddress;
import com.openwallet.core.exceptions.AddressMalformedException;
import com.openwallet.core.util.Bech32;
import com.openwallet.core.wallet.AbstractAddress;
import com.openwallet.core.wallet.families.zcash.ZcashSdkAddress;

/**
 * Marker class for Zcash coins that use the zcash-android-sdk (lightwalletd gRPC).
 * Unlike ZcashFamily (which extends BitFamily / Stratum), this family manages its own
 * connection lifecycle via ZcashBackendDelegate, bypassing ServerClients entirely.
 *
 * Transparent (t-addr), shielded (z-addr), and Unified Addresses (u-addr) are all
 * handled by the underlying SDK synchronizer.
 */
public abstract class ZcashSdkFamily extends CoinType {
    { family = Families.ZCASH_SDK; }

    /** Generous bound on untrusted input; today's addresses are at most a few hundred characters. */
    private static final int MAX_UNIFIED_LENGTH = 2048;

    protected final boolean isTransparent(String addr) {
        if (addr.length() != 35) return false;
        try {
            int version = ZcashAddress.fromString(addr).getVersion();
            return version == addressHeader || version == p2shHeader;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @Override
    public AbstractAddress newAddress(String addressStr) throws AddressMalformedException {
        if (addressStr == null) {
            throw new AddressMalformedException("ZEC address must not be empty");
        }
        String addr = addressStr.trim();
        if (addr.isEmpty()) {
            throw new AddressMalformedException("ZEC address must not be empty");
        }
        if (addr.startsWith("t1") || addr.startsWith("t3")) {
            if (!isTransparent(addr)) {
                throw new AddressMalformedException("Invalid Zcash transparent address");
            }
        } else if (addr.startsWith("zs1")) {
            if (addr.length() != 78 || !Bech32.hasValidChecksum(addr, "zs", Bech32.Variant.BECH32)) {
                throw new AddressMalformedException("Invalid Zcash Sapling address");
            }
        } else if (addr.startsWith("u1")) {
            if (addr.length() > MAX_UNIFIED_LENGTH
                    || !Bech32.hasValidChecksum(addr, "u", Bech32.Variant.BECH32M)) {
                throw new AddressMalformedException("Invalid Zcash Unified Address");
            }
        } else if (addr.startsWith("tex1")) {
            if (addr.length() != 42
                    || !Bech32.hasValidChecksum(addr, "tex", Bech32.Variant.BECH32M)) {
                throw new AddressMalformedException("Invalid Zcash TEX address");
            }
        } else {
            throw new AddressMalformedException(
                    "Unrecognized Zcash address: must start with t1, t3, zs1, u1 or tex1");
        }
        return new ZcashSdkAddress(this, addr);
    }
}
