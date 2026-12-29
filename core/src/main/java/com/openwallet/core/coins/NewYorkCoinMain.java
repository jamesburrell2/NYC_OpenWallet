package com.openwallet.core.coins;

import com.openwallet.core.coins.AddressType;
import com.openwallet.core.coins.families.BitFamily;

import java.util.Collections;
import java.util.EnumSet;

public class NewYorkCoinMain extends BitFamily {
    private NewYorkCoinMain() {
        id = "newyorkcoin.main";

        addressHeader = 60;           // 0x3C → R... prefix
        p2shHeader = 22;              // 0x16
        acceptableAddressCodes = new int[] { addressHeader, p2shHeader };
        spendableCoinbaseDepth = 100;
        dumpedPrivateKeyHeader = 188; // 0xBC

        addressPrefix = "";
        name = "NewYorkCoin";
        symbol = "NYC";
        uriScheme = "newyorkcoin";
        bip44Index = 179;             // SLIP-0044 confirmed
        unitExponent = 8;
        feeValue = value(0);          // NYC is fee-free
        feePolicy = FeePolicy.FLAT_FEE;
        minNonDust = value(0);
        softDustLimit = value(0);
        softDustPolicy = SoftDustPolicy.NO_POLICY;
        signedMessageHeader = toBytes("NewYorkCoin Signed Message:\n");
        // SegWit address types are shown in the UI but spending requires network activation
        bech32Hrp = "nyc";
        supportedAddressTypes = Collections.unmodifiableSet(EnumSet.of(
                AddressType.LEGACY,
                AddressType.COMPATIBLE,
                AddressType.NATIVE_SEGWIT));
        // NYC Core v2.1.2 replaced the fixed SegWit height (13,500,000) with activation by miner
        // readiness, so the height is unknown until 95% of blocks signal. Until miners enforce
        // SegWit, anyone can spend coins sent to a SegWit address, so stay legacy-only. Once the
        // node reports softforks.csv_segwit as "locked_in", set the height it activates at here.
        segwitActivationHeight = SEGWIT_NOT_SCHEDULED;
    }

    private static NewYorkCoinMain instance = new NewYorkCoinMain();
    public static synchronized CoinType get() {
        return instance;
    }
}
