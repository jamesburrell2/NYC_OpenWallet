package com.openwallet.core.coins;

import com.openwallet.core.exceptions.AddressMalformedException;
import com.openwallet.core.uri.CoinURI;
import com.openwallet.core.util.GenericUtils;
import com.openwallet.core.wallet.AbstractAddress;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class ZcashSdkAddressValidationTest {
    private static final String SAPLING =
            "zs13x79khp5z0ydgnfue8p88fjnrjxtnz0gwxyef525gd77p72nqh7zr447n6klgr5yexzp64nc7hf";
    private static final String UNIFIED = "u1l9f0l4348negsncgr9pxd9d3qaxagmqv3lnexcplmufpq7muffvfaue6ksevfvd7wrz7"
            + "xrvn95rc5zjtn7ugkmgh5rnxswmcj30y0pw52pn0zjvy38rn2esfgve64rj5pcmazxgpyuj";

    private final CoinType type = ZcashMain.get();

    @Test
    public void acceptsTexAddress() throws Exception { // ZIP 320 example
        String tex = "tex1s2rt77ggv6q989lr49rkgzmh5slsksa9khdgte";
        assertEquals(tex, type.newAddress(tex).toString());
    }

    /** A typing mistake must not reach the confirmation screen. */
    @Test
    public void rejectsOneWrongCharacter() {
        for (String good : new String[] {
                "t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi", SAPLING, UNIFIED }) {
            char last = good.charAt(good.length() - 2);
            String bad = good.substring(0, good.length() - 2) + (last == '9' ? '8' : '9')
                    + good.charAt(good.length() - 1);
            try {
                type.newAddress(bad);
                fail("Accepted " + bad);
            } catch (AddressMalformedException expected) { }
        }
    }

    @Test
    public void sendScreenRecognisesZcashAddresses() throws Exception {
        for (String a : new String[] {
                "t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi", SAPLING, UNIFIED }) {
            assertEquals(Collections.singletonList(type), GenericUtils.getPossibleTypes(a));
            assertEquals(a, GenericUtils.addressSplitToGroups(type.newAddress(a)));
            CoinURI uri = new CoinURI(CoinURI.convertToCoinURI(type.newAddress(a), null, null, null));
            assertEquals(type, uri.getAddress().getType());
            assertEquals(a, uri.getAddress().toString());
        }
    }

    @Test
    public void acceptsTransparentP2PKH() throws Exception {
        AbstractAddress a = type.newAddress("t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi");
        assertEquals("t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi", a.toString());
    }

    @Test
    public void acceptsSaplingAddress() throws Exception {
        String zs = SAPLING;
        assertEquals(zs, type.newAddress(zs).toString());
    }

    @Test
    public void acceptsUnifiedAddress() throws Exception {
        String ua = UNIFIED;
        assertEquals(ua, type.newAddress(ua).toString());
    }

    @Test
    public void trimsWhitespace() throws Exception {
        assertEquals("t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi",
                type.newAddress("  t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi\n").toString());
    }

    @Test(expected = AddressMalformedException.class)
    public void rejectsEmpty() throws Exception { type.newAddress("   "); }

    @Test(expected = AddressMalformedException.class)
    public void rejectsBitcoinAddress() throws Exception {
        type.newAddress("1A1zP1eP5QGefi2DMPTfTL5SLmv7DivfNa");
    }

    @Test(expected = AddressMalformedException.class)
    public void rejectsShortTransparent() throws Exception { type.newAddress("t1abc"); }

    @Test(expected = AddressMalformedException.class)
    public void rejectsBadBase58InTransparent() throws Exception {
        // 'O' is not in the Base58 alphabet; length stays a valid 35
        type.newAddress("t1duiEGg7b39nfQee3XaTY4f5McqfyJKhOi");
    }

    @Test(expected = AddressMalformedException.class)
    public void rejectsUppercaseInBech32() throws Exception {
        type.newAddress("zs1" + repeat("Q", 75));
    }

    private static String repeat(String s, int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append(s);
        return b.toString();
    }
}
