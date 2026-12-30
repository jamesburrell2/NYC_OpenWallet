package com.openwallet.core.coins;

import com.openwallet.core.coins.families.ZcashSdkFamily;
import com.openwallet.core.exceptions.AddressMalformedException;
import com.openwallet.core.util.Bech32;
import com.openwallet.core.wallet.AbstractAddress;
import com.openwallet.core.wallet.families.zcash.ZcashSdkAddress;

/**
 * Ycash (YEC), a 2019 fork of Zcash. Transparent s1 and s3 addresses and
 * shielded ys1 (Sapling) addresses are supported. Ycash has no newer shielded pool.
 *
 * It shares the account type of Zcash. Its backend keeps transparent coins itself, and leaves
 * shielded coins to a Ycash build of the Zcash SDK. Parameters are from chainparams.cpp of github.com/ycashfoundation/ycash.
 */
public class YcashMain extends ZcashSdkFamily {
    /**
     * Network upgrade that transactions must be signed for: Canopy, active since block 1,100,006.
     * No later upgrade has a mainnet height (checked on 2026-12-30).
     */
    public static final int CONSENSUS_BRANCH_ID = 0x19BD2D2F;

    private YcashMain() {
        id = "ycash.main";

        addressHeader = 0x1C28;       // s1 (P2PKH)
        p2shHeader = 0x1C2C;          // s3 (P2SH)
        acceptableAddressCodes = new int[] { addressHeader, p2shHeader };
        spendableCoinbaseDepth = 100;
        dumpedPrivateKeyHeader = 128;

        addressPrefix = "";
        name = "Ycash";
        symbol = "YEC";
        uriScheme = "ycash";
        bip44Index = 347;
        unitExponent = 8;
        feeValue = value(1000);
        minNonDust = value(1000);
        softDustLimit = value(1000);
        softDustPolicy = SoftDustPolicy.BASE_FEE_FOR_EACH_SOFT_DUST_TXO;
        signedMessageHeader = toBytes("Ycash Signed Message:\n");
    }

    private static YcashMain instance = new YcashMain();
    public static synchronized CoinType get() {
        return instance;
    }

    /** Whether this is a shielded Sapling address. */
    public static boolean isShielded(String addr) {
        return addr.length() == 78 && addr.startsWith("ys1")
                && Bech32.hasValidChecksum(addr, "ys", Bech32.Variant.BECH32);
    }

    @Override
    public AbstractAddress newAddress(String addressStr) throws AddressMalformedException {
        String addr = addressStr == null ? "" : addressStr.trim();
        if (addr.startsWith("ys1")) {
            if (!isShielded(addr)) {
                throw new AddressMalformedException("Invalid shielded Ycash address");
            }
        } else if (!isTransparent(addr)) {
            throw new AddressMalformedException(
                    "Invalid Ycash address: must start with s1, s3 or ys1");
        }
        return new ZcashSdkAddress(this, addr);
    }
}
