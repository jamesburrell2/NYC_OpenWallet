package com.openwallet.core.wallet.families.zcash;

import com.openwallet.core.wallet.families.zcash.ZcashServerSelector.Report;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;

public class ZcashServerSelectorTest {
    @Test
    public void keepsOrderAndSkipsStuckAndTestnetServers() {
        assertEquals(Arrays.asList("a", "d"), ZcashServerSelector.usable(Arrays.asList(
                new Report<>("a", true, 3_730_855),
                new Report<>("stuck before NU8", true, 3_684_999),
                new Report<>("testnet", false, 4_900_000),
                new Report<>("d", true, 3_730_860))));
    }

    @Test
    public void noServerIsUsable() {
        assertEquals(Collections.emptyList(),
                ZcashServerSelector.usable(Collections.<Report<String>>emptyList()));
        assertEquals(Collections.emptyList(), ZcashServerSelector.usable(
                Collections.singletonList(new Report<>("empty", true, 0))));
    }
}
