package com.openwallet.core.coins;

import com.openwallet.core.coins.families.BitFamily;

import org.junit.Test;
import java.util.EnumSet;
import static org.junit.Assert.*;

public class SegwitActivationHeightTest {

    /** A coin with a known future activation height. */
    private static final CoinType SCHEDULED = new BitFamily() {
        {
            supportedAddressTypes = NewYorkCoinMain.get().getSupportedAddressTypes();
            segwitActivationHeight = 1000;
        }
    };

    @Test
    public void nycIsLegacyOnlyAtEveryHeight() {
        CoinType nyc = NewYorkCoinMain.get();
        assertEquals(CoinType.SEGWIT_NOT_SCHEDULED, nyc.getSegwitActivationHeight());
        // 13,500,000 is where v1.9.1 and earlier reveal SegWit addresses.
        for (int height : new int[] {-1, 0, 13_499_999, 13_500_000, 20_000_000, Integer.MAX_VALUE}) {
            assertFalse("height " + height, nyc.isSegwitActivatedAt(height));
            assertEquals("height " + height,
                    EnumSet.of(AddressType.LEGACY), nyc.effectiveAddressTypes(height));
        }
    }

    @Test
    public void scheduledCoinRevealsSegwitAtItsHeight() {
        assertFalse("unsynced (-1) must be legacy-only", SCHEDULED.isSegwitActivatedAt(-1));
        assertFalse(SCHEDULED.isSegwitActivatedAt(999));
        assertTrue(SCHEDULED.isSegwitActivatedAt(1000));
        assertEquals(EnumSet.of(AddressType.LEGACY), SCHEDULED.effectiveAddressTypes(999));
        assertEquals(SCHEDULED.getSupportedAddressTypes(), SCHEDULED.effectiveAddressTypes(1000));
    }

    @Test
    public void nycStaticFlagFalseForAddCoinGate() {
        assertFalse(NewYorkCoinMain.get().isSegwitActivated());
    }

    @Test
    public void bitcoinAlwaysActivated() {
        CoinType btc = BitcoinMain.get();
        assertEquals(0, btc.getSegwitActivationHeight());
        assertTrue(btc.isSegwitActivatedAt(-1));
        assertTrue(btc.isSegwitActivatedAt(0));
        assertTrue(btc.isSegwitActivated());
        assertEquals(btc.getSupportedAddressTypes(), btc.effectiveAddressTypes(-1));
    }
}
