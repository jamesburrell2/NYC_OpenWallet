package com.openwallet.core.wallet;

import com.openwallet.core.coins.AddressType;
import com.openwallet.core.coins.BitcoinMain;
import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.DigibyteMain;
import com.openwallet.core.coins.LitecoinMain;
import com.openwallet.core.util.Bech32;
import com.openwallet.core.wallet.families.bitcoin.BitSendRequest;
import com.openwallet.core.wallet.families.bitcoin.BitTransaction;
import com.google.common.collect.ImmutableList;

import org.bitcoinj.core.Coin;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.TransactionConfidence;
import org.bitcoinj.core.TransactionOutput;
import org.bitcoinj.core.Utils;
import org.bitcoinj.crypto.DeterministicHierarchy;
import org.bitcoinj.crypto.HDKeyDerivation;
import org.bitcoinj.script.Script;
import org.bitcoinj.wallet.DeterministicSeed;
import org.bitcoinj.wallet.KeyChain;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Paying bc1 / ltc1 addresses: P2WPKH, P2WSH and P2TR outputs. */
public class SendToSegwitTest {
    private static final CoinType BTC = BitcoinMain.get();
    private static final CoinType LTC = LitecoinMain.get();

    // Test vectors from BIP173 and BIP350: address -> scriptPubKey
    private static final String P2WPKH = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4";
    private static final String P2WPKH_SCRIPT = "0014751e76e8199196d454941c45d1b3a323f1433bd6";
    private static final String P2TR = "bc1p0xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqzk5jj0";
    private static final String P2TR_SCRIPT =
            "512079be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798";
    // BIP173's P2WSH example
    private static final String P2WSH = "bc1qrp33g0q5c5txsp9arysrx4k6zdkfs4nce4xj0gdcccefvpysxf3qccfmv3";
    private static final String P2WSH_SCRIPT =
            "00201863143c14c5166804bd19203356da136c985678cd4d27a1b8c6329604903262";

    private final DeterministicHierarchy hierarchy;

    public SendToSegwitTest() throws Exception {
        DeterministicSeed seed = new DeterministicSeed(ImmutableList.of("citizen", "fever", "scale",
                "nurse", "brief", "round", "ski", "fiction", "car", "fitness", "pluck", "act"),
                null, "", 0);
        hierarchy = new DeterministicHierarchy(
                HDKeyDerivation.createMasterPrivateKey(seed.getSeedBytes()));
    }

    /** A bundled account holding 1 coin on the branch of the given address type. */
    private WalletPocketHD funded(CoinType coin, AddressType branch) throws Exception {
        List<SimpleHDKeyChain> chains = new ArrayList<>();
        chains.add(new SimpleHDKeyChain(hierarchy.get(coin.getBip44Path(0), false, true)));
        chains.add(new SimpleHDKeyChain(hierarchy.get(coin.getBip49Path(0), false, true)));
        chains.add(new SimpleHDKeyChain(hierarchy.get(coin.getBip84Path(0), false, true)));
        List<AddressType> purposes = ImmutableList.of(
                AddressType.LEGACY, AddressType.COMPATIBLE, AddressType.NATIVE_SEGWIT);
        WalletPocketHD acct = new WalletPocketHD(chains, purposes, coin, null, null);
        for (SimpleHDKeyChain kc : acct.getKeychains()) kc.setLookaheadSize(5);
        acct.maybeInitializeAllKeys();

        byte[] hash = acct.getKeychains().get(purposes.indexOf(branch))
                .getCurrentUnusedKey(KeyChain.KeyPurpose.RECEIVE_FUNDS).getPubKeyHash();
        byte[] script;
        switch (branch) {
            case LEGACY:
                script = Utils.HEX.decode("76a914" + Utils.HEX.encode(hash) + "88ac");
                break;
            case COMPATIBLE:
                script = Utils.HEX.decode("a914" + Utils.HEX.encode(Utils.sha256hash160(
                        Utils.HEX.decode("0014" + Utils.HEX.encode(hash)))) + "87");
                break;
            default:
                script = Utils.HEX.decode("0014" + Utils.HEX.encode(hash));
        }
        Transaction funding = new Transaction(coin);
        funding.addOutput(new TransactionOutput(coin, funding, Coin.COIN, script));
        funding.getConfidence().setSource(TransactionConfidence.Source.SELF);
        acct.addNewTransactionIfNeeded(funding);
        assertEquals(coin.value("1"), acct.getBalance());
        return acct;
    }

    private static String scriptHex(TransactionOutput out) {
        return Utils.HEX.encode(out.getScriptBytes());
    }

    private void assertPays(CoinType coin, AddressType from, String dest, String expectedScript)
            throws Exception {
        WalletPocketHD acct = funded(coin, from);
        AbstractAddress address = coin.newAddress(dest);
        assertEquals(dest, address.toString());

        SendRequest req = acct.getSendToRequest(address, coin.value("0.4"));
        req.feePerTxSize = coin.value("0.0001");
        acct.completeAndSignTx(req);

        BitTransaction tx = ((BitSendRequest) req).tx;
        int paid = 0;
        for (TransactionOutput out : tx.getOutputs()) {
            if (scriptHex(out).equals(expectedScript)) {
                paid++;
                assertEquals(coin.value("0.4").toCoin(), out.getValue());
            } else {
                assertTrue("everything else must be our change", acct.isOutputMine(out));
            }
        }
        assertEquals("exactly one output pays the recipient", 1, paid);
        assertEquals(2, tx.getOutputs().size());
        assertEquals(coin.value("0.0001"), tx.getFee());

        // The confirm and history screens show who is paid
        boolean shown = false;
        for (AbstractTransaction.AbstractOutput out : tx.getSentTo()) {
            if (out.getAddress().toString().equals(dest)) shown = true;
        }
        assertTrue("recipient must be shown", shown);

        // Every input is signed
        if (from == AddressType.LEGACY) {
            new Script(tx.getInputs().get(0).getScriptBytes()).correctlySpends(
                    tx.getRawTransaction(), 0,
                    tx.getInputs().get(0).getConnectedOutput().getScriptPubKey());
        } else {
            assertEquals(2, tx.getWitnessData().get(0).length);
            int scriptSigLength = tx.getInputs().get(0).getScriptBytes().length;
            assertEquals(from == AddressType.NATIVE_SEGWIT ? 0 : 23, scriptSigLength);
        }
        // The broadcast bytes read back as the same transaction
        assertEquals(tx.getHash(), new BitTransaction(coin, tx.bitcoinSerialize()).getHash());
    }

    @Test
    public void paysEveryBc1AddressKind() throws Exception {
        assertPays(BTC, AddressType.LEGACY, P2WPKH, P2WPKH_SCRIPT);
        assertPays(BTC, AddressType.LEGACY, P2WSH, P2WSH_SCRIPT);
        assertPays(BTC, AddressType.LEGACY, P2TR, P2TR_SCRIPT);
    }

    @Test
    public void paysEveryLtc1AddressKind() throws Exception {
        for (String script : new String[]{P2WPKH_SCRIPT, P2WSH_SCRIPT, P2TR_SCRIPT}) {
            int version = script.startsWith("51") ? 1 : 0;
            String dest = Bech32.encode("ltc", version, Utils.HEX.decode(script.substring(4)));
            assertPays(LTC, AddressType.LEGACY, dest, script);
        }
    }

    @Test
    public void paysBc1FromEverySourceKind() throws Exception {
        assertPays(BTC, AddressType.COMPATIBLE, P2WPKH, P2WPKH_SCRIPT);
        assertPays(BTC, AddressType.NATIVE_SEGWIT, P2WPKH, P2WPKH_SCRIPT);
        assertPays(LTC, AddressType.NATIVE_SEGWIT,
                Bech32.encode("ltc", 0, Utils.HEX.decode(P2WPKH_SCRIPT.substring(4))), P2WPKH_SCRIPT);
    }

    @Test
    public void emptiesWalletToBc1() throws Exception {
        for (AddressType from : new AddressType[]{AddressType.LEGACY, AddressType.NATIVE_SEGWIT}) {
            WalletPocketHD acct = funded(BTC, from);
            SendRequest req = acct.getEmptyWalletRequest(BTC.newAddress(P2WPKH));
            req.feePerTxSize = BTC.value("0.0001");
            acct.completeAndSignTx(req);
            List<TransactionOutput> outs = ((BitSendRequest) req).tx.getOutputs();
            assertEquals(1, outs.size());
            assertEquals(P2WPKH_SCRIPT, scriptHex(outs.get(0)));
            assertEquals(BTC.value("0.9999").toCoin(), outs.get(0).getValue());
        }
    }

    @Test
    public void refusesAnotherCoinsAddress() throws Exception {
        try {
            LTC.newAddress(P2WPKH);
            fail("a bc1 address is not a Litecoin address");
        } catch (com.openwallet.core.exceptions.AddressMalformedException expected) { }
        WalletPocketHD ltc = funded(LTC, AddressType.LEGACY);
        try {
            ltc.getSendToRequest(BTC.newAddress(P2WPKH), LTC.value("0.4"));
            fail("must not pay a Bitcoin address from a Litecoin account");
        } catch (WalletAccount.WalletAccountException expected) { }
    }

    @Test
    public void taprootOnlyWhereItIsActive() throws Exception {
        AbstractAddress dgb = DigibyteMain.get().newAddress(
                Bech32.encode("dgb", 1, Utils.HEX.decode(P2TR_SCRIPT.substring(4))));
        assertFalse(DigibyteMain.get().isDestinationSafeAt(dgb, 1));
        assertTrue(BTC.isDestinationSafeAt(BTC.newAddress(P2TR), -1));
        assertTrue(LTC.isDestinationSafeAt(LTC.newAddress(Bech32.encode("ltc", 1,
                Utils.HEX.decode(P2TR_SCRIPT.substring(4)))), -1));
    }

    @Test
    public void foreignSegwitAddressesAreNotMine() throws Exception {
        WalletPocketHD acct = funded(BTC, AddressType.LEGACY);
        for (String a : new String[]{P2WPKH, P2WSH, P2TR}) {
            assertFalse(acct.isAddressMine(BTC.newAddress(a)));
            assertEquals(BTC.newAddress(a), BTC.newAddress(a));
            assertEquals(BTC.newAddress(a).hashCode(), BTC.newAddress(a).hashCode());
            assertNotNull(com.openwallet.core.util.GenericUtils.addressSplitToGroupsMultiline(
                    BTC.newAddress(a)));
            assertNotNull(com.openwallet.core.util.GenericUtils.addressSplitToGroups(
                    BTC.newAddress(a)));
        }
    }

    @Test
    public void everyOfferedReceiveAddressIsWatched() throws Exception {
        AddressType[] types = {AddressType.LEGACY, AddressType.COMPATIBLE, AddressType.NATIVE_SEGWIT};
        for (CoinType coin : new CoinType[]{BTC, LTC}) {
            WalletPocketHD bundled = funded(coin, AddressType.LEGACY);
            WalletPocketHD single = new WalletPocketHD(
                    hierarchy.get(coin.getBip44Path(0), false, true), coin, null, null);
            single.maybeInitializeAllKeys();
            for (WalletPocketHD acct : new WalletPocketHD[]{bundled, single}) {
                for (AddressType type : types) {
                    AbstractAddress address = acct.getReceiveAddress(type);
                    assertTrue(type + " " + address, acct.getActiveAddresses().contains(address));
                    acct.markAddressAsUsed(address);
                    assertFalse("a used address must be replaced",
                            address.equals(acct.getReceiveAddress(type)));
                }
                assertEquals(null, acct.getReceiveAddress(AddressType.TAPROOT));
            }
        }
    }
}
