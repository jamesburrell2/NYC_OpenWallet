package com.openwallet.core.wallet.families.zcash;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.YcashMain;
import com.openwallet.core.coins.ZcashAddress;
import com.openwallet.core.coins.ZcashMain;
import com.openwallet.core.exceptions.AddressMalformedException;
import com.openwallet.core.uri.CoinURI;
import com.openwallet.core.util.GenericUtils;
import com.openwallet.core.wallet.families.zcash.TransparentCoins.Coin;
import com.openwallet.core.wallet.families.zcash.TransparentCoins.Entry;
import com.openwallet.core.wallet.families.zcash.TransparentCoins.Key;
import com.openwallet.core.wallet.families.zcash.TransparentCoins.Plan;

import org.bitcoinj.core.ECKey;
import org.bitcoinj.core.Sha256Hash;
import org.bitcoinj.core.Utils;
import org.bitcoinj.crypto.MnemonicCode;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

public class TransparentCoinsTest {
    private static final CoinType YEC = YcashMain.get();
    private static final String OTHER =
            ZcashAddress.fromHash160(0x1C28, new byte[20]).toString();

    private TransparentCoins coins;
    private Key receive, change;

    @Before
    public void setUp() {
        // Public BIP39 test phrase
        byte[] seed = MnemonicCode.toSeed(Arrays.asList(("abandon abandon abandon abandon abandon "
                + "abandon abandon abandon abandon abandon abandon about").split(" ")), "");
        coins = new TransparentCoins(YEC, YcashMain.CONSENSUS_BRANCH_ID, seed);
        receive = coins.key(347, 0, TransparentCoins.EXTERNAL, 0);
        change = coins.key(347, 0, TransparentCoins.CHANGE, 0);
    }

    private Coin coin(int id, long value) {
        byte[] txid = new byte[32];
        txid[0] = (byte) id;
        return new Coin(txid, 0, value, receive);
    }

    @Test
    public void addressesAndTheirChecks() throws Exception {
        assertTrue(receive.address.startsWith("s1"));
        assertNotEquals(receive.address, change.address);
        assertSame(receive, coins.key(347, 0, 0, 0));
        assertEquals("s1MCkDhVejM4RqDyRR1rEJkudd26FVWipPD", OTHER);
        String script = ZcashAddress.fromHash160(0x1C2C, new byte[20]).toString();
        assertEquals(YEC.getP2SHHeader(), 0x1C2C); // makes addresses start with s2 or s3
        YEC.newAddress(OTHER);
        YEC.newAddress(script);
        assertEquals(Collections.singletonList(YEC), GenericUtils.getPossibleTypes(OTHER));
        assertEquals(OTHER, new CoinURI("ycash:" + OTHER).getAddress().toString());
        String zcash = ZcashAddress.fromHash160(0x1CB8, new byte[20]).toString();
        for (String bad : new String[] {null, "", zcash, OTHER.substring(0, 34) + "E", "ys1abc"}) {
            try {
                YEC.newAddress(bad);
                fail("Accepted " + bad);
            } catch (AddressMalformedException expected) { }
        }
        try {
            ZcashMain.get().newAddress(OTHER);
            fail("Zcash accepted a Ycash address");
        } catch (AddressMalformedException expected) { }
    }

    @Test
    public void shieldedAddresses() throws Exception {
        // Both from the Ycash build of the Zcash library, for a seed of 64 times 7
        byte[] seed = new byte[64];
        Arrays.fill(seed, (byte) 7);
        assertEquals("s1eodgSQxQnTvzDHqFLsYQamwpG9C45RsT8",
                new TransparentCoins(YEC, YcashMain.CONSENSUS_BRANCH_ID, seed).key(347, 0, 0, 0).address);
        String shielded =
                "ys1jgak43tydjel3ehn92hze8suyhmk7nxaexgve3ujs4npradm9w4y04dwtapchev7zxc7cktweke";
        assertEquals(shielded, YEC.newAddress(" " + shielded).toString());
        assertTrue(YcashMain.isShielded(shielded));
        assertFalse(YcashMain.isShielded(OTHER));
        assertEquals(Collections.singletonList(YEC), GenericUtils.getPossibleTypes(shielded));
        assertEquals(shielded, new CoinURI("ycash:" + shielded).getAddress().toString());
        String zcash =
                "zs13x79khp5z0ydgnfue8p88fjnrjxtnz0gwxyef525gd77p72nqh7zr447n6klgr5yexzp64nc7hf";
        for (String bad : new String[] {zcash, shielded.substring(0, 77) + "q", shielded + "q"}) {
            try {
                YEC.newAddress(bad);
                fail("Accepted " + bad);
            } catch (AddressMalformedException expected) { }
        }
        try {
            ZcashMain.get().newAddress(shielded);
            fail("Zcash accepted a Ycash address");
        } catch (AddressMalformedException expected) { }
    }

    @Test
    public void readsWhatATransactionSpends() throws Exception {
        List<Coin> available = Arrays.asList(coin(1, 50_000), coin(2, 200_000));
        Plan plan = coins.plan(available, OTHER, 220_000);
        byte[] raw = coins.sign(plan, change, 100);
        assertFalse(TransparentCoins.isShielded(raw));
        assertEquals(plan.outpoints(), TransparentCoins.spentBy(raw));
        try {
            TransparentCoins.spentBy(Arrays.copyOf(raw, raw.length - 1));
            fail("Read half a transaction");
        } catch (IllegalArgumentException expected) { }
    }

    @Test
    public void paysWithChangeAndValidSignatures() throws Exception {
        List<Coin> available = Arrays.asList(coin(1, 50_000), coin(2, 200_000), coin(3, 100_000));
        Plan plan = coins.plan(available, OTHER, 250_000);
        assertEquals(1000, plan.fee);
        assertEquals(2, plan.outpoints().size()); // the two largest
        byte[] raw = coins.sign(plan, change, 3_200_000);

        ZcashTxReader tx = new ZcashTxReader(raw);
        assertEquals(2, tx.outputs.size());
        assertEquals(250_000, tx.outputs.get(0).valueZat);
        assertEquals(49_000, tx.outputs.get(1).valueZat);
        assertSame(change, coins.keyFor(tx.outputs.get(1).scriptPubKey));
        // The network upgrade is part of what's signed
        assertTrue(signedFor(raw, 200_000, YcashMain.CONSENSUS_BRANCH_ID));
        assertFalse(signedFor(raw, 200_000, ZcashTxSigner.BRANCH_ID_ZEC_CURRENT));
        // and so is the amount, so a server can't hide a huge fee
        assertFalse(signedFor(raw, 300_000, YcashMain.CONSENSUS_BRANCH_ID));
    }

    /** Checks the first input's signature against the digest that the network would compute. */
    private boolean signedFor(byte[] raw, long value, int branchId) {
        int at = 4 + 4 + 1 + 36 + 1; // header, group, input count, outpoint, script length
        int sigLength = raw[at] - 1;
        byte[] der = Arrays.copyOfRange(raw, at + 1, at + 1 + sigLength);
        assertEquals(1, raw[at + 1 + sigLength]); // SIGHASH_ALL
        int keyAt = at + 2 + sigLength;
        byte[] pub = Arrays.copyOfRange(raw, keyAt + 1, keyAt + 1 + raw[keyAt]);
        assertArrayEquals(Arrays.copyOfRange(receive.script, 3, 23), Utils.sha256hash160(pub));
        byte[] digest = ZcashTxSigner.sighashRawTx(raw, 0, receive.script, value, 1, branchId);
        return ECKey.fromPublicOnly(pub).verify(new Sha256Hash(digest),
                ECKey.ECDSASignature.decodeFromDER(der));
    }

    @Test
    public void sendsEverythingAndGivesTinyChangeToTheFee() throws Exception {
        List<Coin> available = Arrays.asList(coin(1, 50_000), coin(2, 20_000));
        long max = TransparentCoins.maxSendable(available);
        assertEquals(69_000, max);
        Plan all = coins.plan(available, OTHER, max);
        assertEquals(1000, all.fee);
        assertEquals(0, all.change);
        Plan tiny = coins.plan(available, OTHER, max - 999);
        assertEquals(1999, tiny.fee);
        assertEquals(1, new ZcashTxReader(coins.sign(tiny, change, 1)).outputs.size());
        assertEquals(0, TransparentCoins.maxSendable(Collections.singletonList(coin(1, 900))));
        try {
            coins.plan(available, OTHER, max + 1);
            fail();
        } catch (TransparentCoins.NotEnoughException expected) { }
    }

    @Test
    public void feeGrowsWithSize() throws Exception {
        List<Coin> many = new ArrayList<>();
        for (int i = 1; i <= 20; i++) many.add(coin(i, 10_000));
        Plan plan = coins.plan(many, OTHER, TransparentCoins.maxSendable(many));
        assertEquals(4000, plan.fee);
        assertTrue(coins.sign(plan, change, 1).length <= 4000);
    }

    @Test
    public void refusesWrongRecipientsAndRepeatedCoins() throws Exception {
        List<Coin> available = Collections.singletonList(coin(1, 50_000));
        try {
            coins.plan(available, ZcashAddress.fromHash160(0x1CB8, new byte[20]).toString(), 1000);
            fail();
        } catch (IllegalArgumentException expected) { }
        try {
            coins.sign(coins.plan(Arrays.asList(coin(1, 50_000), coin(1, 50_000)), OTHER, 60_000),
                    change, 1);
            fail();
        } catch (IllegalStateException expected) { }
    }

    @Test
    public void historyShowsReceivedAndSent() throws Exception {
        ZcashV4Transaction in = new ZcashV4Transaction(0, 0);
        in.addInput(new ZcashV4Transaction.TxIn(new byte[32], 7, 0, new byte[0]));
        in.addOutput(new ZcashV4Transaction.TxOut(5, new byte[] {0x51}));
        in.addOutput(new ZcashV4Transaction.TxOut(100_000, receive.script));
        byte[] received = in.serialize();
        Coin coin = new Coin(Sha256Hash.createDouble(received).getBytes(), 1, 100_000, receive);
        byte[] sent = coins.sign(coins.plan(Collections.singletonList(coin), OTHER, 30_000),
                change, 1);

        List<Entry> history = coins.history(Arrays.asList(sent, received));
        assertEquals(-31_000, history.get(0).net);
        assertEquals(1000, history.get(0).fee);
        assertEquals(OTHER, history.get(0).recipient);
        assertEquals(TransparentCoins.txIdOf(sent), history.get(0).txId);
        assertEquals(100_000, history.get(1).net);
        assertEquals(0, history.get(1).fee);
    }

    @Test
    public void rejectsDamagedTransactions() {
        byte[] good = new byte[0];
        try {
            good = coins.sign(coins.plan(Collections.singletonList(coin(1, 50_000)), OTHER, 1000),
                    change, 1);
        } catch (TransparentCoins.NotEnoughException e) {
            fail();
        }
        for (int length = 0; length < good.length; length++) {
            try {
                new ZcashTxReader(Arrays.copyOf(good, length));
                fail("Accepted " + length + " bytes");
            } catch (IllegalArgumentException expected) { }
        }
        try {
            new ZcashTxReader(Arrays.copyOf(good, good.length + 1));
            fail();
        } catch (IllegalArgumentException expected) { }
    }
}
