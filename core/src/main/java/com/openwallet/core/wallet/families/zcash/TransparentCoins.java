package com.openwallet.core.wallet.families.zcash;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.ZcashAddress;

import org.bitcoinj.core.ECKey;
import org.bitcoinj.core.Sha256Hash;
import org.bitcoinj.core.Utils;
import org.bitcoinj.crypto.ChildNumber;
import org.bitcoinj.crypto.DeterministicKey;
import org.bitcoinj.crypto.HDKeyDerivation;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The transparent coins of a Zcash fork: derives keys, works out what each transaction did to the
 * wallet, and plans and signs payments. It does no networking and isn't thread safe.
 */
public class TransparentCoins {
    /** An address of this wallet. Its private key is derived again for each payment. */
    public static final class Key {
        public final String address;
        final int coin, account, chain, index;
        final byte[] script;

        private Key(String address, byte[] script, int coin, int account, int chain, int index) {
            this.address = address;
            this.script = script;
            this.coin = coin;
            this.account = account;
            this.chain = chain;
            this.index = index;
        }
    }

    /** A coin that can be spent. */
    public static final class Coin {
        /** Transaction id as on the wire, which is the reverse of how it's shown. */
        public final byte[] txid;
        public final int index;
        public final long value;
        final Key key;

        public Coin(byte[] txid, int index, long value, Key key) {
            this.txid = txid;
            this.index = index;
            this.value = value;
            this.key = key;
        }

        public String outpoint() { return TransparentCoins.outpoint(txid, index); }
    }

    /** What one transaction did to this wallet. */
    public static final class Entry {
        public final String txId;
        /** Coins received minus coins spent. */
        public final long net;
        /** The fee, or 0 if it isn't known. */
        public final long fee;
        /** The first address that was paid and isn't in this wallet, or null. */
        public final String recipient;

        Entry(String txId, long net, long fee, String recipient) {
            this.txId = txId;
            this.net = net;
            this.fee = fee;
            this.recipient = recipient;
        }
    }

    /** A payment that hasn't been signed. */
    public static final class Plan {
        public final long amount, fee, change;
        final List<Coin> inputs;
        final byte[] recipientScript;

        Plan(List<Coin> inputs, byte[] recipientScript, long amount, long fee, long change) {
            this.inputs = inputs;
            this.recipientScript = recipientScript;
            this.amount = amount;
            this.fee = fee;
            this.change = change;
        }

        /** The coins that this payment spends. */
        public List<String> outpoints() {
            List<String> result = new ArrayList<>();
            for (Coin c : inputs) result.add(c.outpoint());
            return result;
        }
    }

    /** Thrown when the coins don't cover a payment and its fee. */
    public static final class NotEnoughException extends Exception {
        NotEnoughException() { super("Not enough coins"); }
    }

    public static final int EXTERNAL = 0, CHANGE = 1;

    /** The usual fee of these networks, for each started 1,000 bytes. */
    private static final long FEE_PER_KB = 1000;
    private static final long DUST = 1000;
    private static final int INPUT_SIZE = 149, OUTPUT_SIZE = 34, OTHER_SIZE = 40;
    /** Keeps a transaction under the 100,000 bytes that nodes relay. */
    private static final int MAX_INPUTS = 600;

    private final CoinType type;
    private final int branchId;
    private final byte[] seed;
    private final Map<String, DeterministicKey> chains = new HashMap<>();
    private final Map<String, Key> keysByScript = new HashMap<>();

    public TransparentCoins(CoinType type, int branchId, byte[] seed) {
        this.type = type;
        this.branchId = branchId;
        this.seed = seed;
    }

    /** The address at m/44'/coin'/account'/chain/index, which this wallet then recognises. */
    public Key key(int coin, int account, int chain, int index) {
        String path = coin + "/" + account + "/" + chain;
        DeterministicKey parent = chains.get(path);
        if (parent == null) {
            parent = chainKey(coin, account, chain).getPubOnly();
            chains.put(path, parent);
        }
        byte[] hash = HDKeyDerivation.deriveChildKey(parent, new ChildNumber(index, false))
                .getPubKeyHash();
        byte[] script = payToKeyHash(hash);
        String id = Utils.HEX.encode(script);
        Key key = keysByScript.get(id);
        if (key == null) {
            key = new Key(ZcashAddress.fromHash160(type, hash).toString(), script,
                    coin, account, chain, index);
            keysByScript.put(id, key);
        }
        return key;
    }

    private DeterministicKey chainKey(int coin, int account, int chain) {
        DeterministicKey key = HDKeyDerivation.createMasterPrivateKey(seed);
        key = HDKeyDerivation.deriveChildKey(key, new ChildNumber(44, true));
        key = HDKeyDerivation.deriveChildKey(key, new ChildNumber(coin, true));
        key = HDKeyDerivation.deriveChildKey(key, new ChildNumber(account, true));
        return HDKeyDerivation.deriveChildKey(key, new ChildNumber(chain, false));
    }

    /** The wallet's key for an output script, or null. */
    public Key keyFor(byte[] script) {
        return keysByScript.get(Utils.HEX.encode(script));
    }

    // ---- History ------------------------------------------------------------

    /**
     * Whether a transaction moves coins into or out of a shielded pool.
     *
     * @throws IllegalArgumentException if it can't be read
     */
    public static boolean isShielded(byte[] raw) {
        return new ZcashTxReader(raw).shielded;
    }

    /**
     * What a transaction spends, in the form of {@link Coin#outpoint()}.
     *
     * @throws IllegalArgumentException if it can't be read
     */
    public static List<String> spentBy(byte[] raw) {
        return new ZcashTxReader(raw).inputs;
    }

    /**
     * Works out what each transaction did, in the order given.
     *
     * @throws IllegalArgumentException if a transaction can't be read
     */
    public List<Entry> history(Collection<byte[]> rawTransactions) {
        List<ZcashTxReader> txs = new ArrayList<>();
        Map<String, Long> mine = new HashMap<>();
        for (byte[] raw : rawTransactions) {
            ZcashTxReader tx = new ZcashTxReader(raw);
            txs.add(tx);
            for (int i = 0; i < tx.outputs.size(); i++) {
                ZcashV4Transaction.TxOut out = tx.outputs.get(i);
                if (keyFor(out.scriptPubKey) != null) {
                    mine.put(outpoint(tx.txid, i), out.valueZat);
                }
            }
        }
        List<Entry> result = new ArrayList<>();
        for (ZcashTxReader tx : txs) {
            long spent = 0, received = 0, paid = 0;
            boolean allMine = !tx.inputs.isEmpty();
            for (String in : tx.inputs) {
                Long value = mine.get(in);
                if (value == null) allMine = false;
                else spent = Math.addExact(spent, value);
            }
            String recipient = null;
            for (ZcashV4Transaction.TxOut out : tx.outputs) {
                paid = Math.addExact(paid, out.valueZat);
                if (keyFor(out.scriptPubKey) != null) {
                    received = Math.addExact(received, out.valueZat);
                } else if (recipient == null) {
                    recipient = addressOf(out.scriptPubKey);
                }
            }
            long fee = allMine && !tx.shielded ? Math.max(spent - paid, 0) : 0;
            result.add(new Entry(Utils.HEX.encode(Utils.reverseBytes(tx.txid)),
                    received - spent, fee, recipient));
        }
        return result;
    }

    // ---- Paying -------------------------------------------------------------

    /** The coins that one payment can use, largest first. */
    private static List<Coin> usable(Collection<Coin> coins) {
        List<Coin> sorted = new ArrayList<>(coins);
        Collections.sort(sorted, new Comparator<Coin>() {
            @Override public int compare(Coin a, Coin b) {
                int c = Long.compare(b.value, a.value);
                return c != 0 ? c : a.outpoint().compareTo(b.outpoint());
            }
        });
        return sorted.size() > MAX_INPUTS ? sorted.subList(0, MAX_INPUTS) : sorted;
    }

    static long feeFor(int inputs, int outputs) {
        long size = OTHER_SIZE + (long) inputs * INPUT_SIZE + (long) outputs * OUTPUT_SIZE;
        return FEE_PER_KB * ((size + 999) / 1000);
    }

    /** The most that one payment could send after its fee, or 0. */
    public static long maxSendable(Collection<Coin> coins) {
        List<Coin> usable = usable(coins);
        return Math.max(sum(usable) - feeFor(usable.size(), 1), 0);
    }

    public Plan plan(Collection<Coin> coins, String recipient, long amount)
            throws NotEnoughException {
        if (amount <= 0) throw new IllegalArgumentException("Amount must be positive");
        byte[] script = scriptFor(recipient);
        List<Coin> picked = new ArrayList<>();
        long total = 0;
        for (Coin coin : usable(coins)) {
            picked.add(coin);
            total = Math.addExact(total, coin.value);
            long fee = feeFor(picked.size(), 1);
            if (total < Math.addExact(amount, fee)) continue;
            long withChange = feeFor(picked.size(), 2);
            long change = total - amount - withChange;
            // Too little change to be worth its own coin goes to the fee
            return change >= DUST ? new Plan(picked, script, amount, withChange, change)
                    : new Plan(picked, script, amount, total - amount, 0);
        }
        throw new NotEnoughException();
    }

    /** Signs a plan. The result is a whole transaction, ready to send. */
    public byte[] sign(Plan plan, Key changeKey, long expiryHeight) {
        ZcashV4Transaction tx = new ZcashV4Transaction(branchId, expiryHeight);
        Map<String, DeterministicKey> privateChains = new HashMap<>();
        List<ECKey> keys = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        long in = 0;
        for (Coin c : plan.inputs) {
            if (!seen.add(c.outpoint())) throw new IllegalStateException("Coin used twice");
            tx.addInput(new ZcashV4Transaction.TxIn(c.txid, c.index, c.value, c.key.script));
            String path = c.key.coin + "/" + c.key.account + "/" + c.key.chain;
            DeterministicKey chain = privateChains.get(path);
            if (chain == null) {
                chain = chainKey(c.key.coin, c.key.account, c.key.chain);
                privateChains.put(path, chain);
            }
            keys.add(HDKeyDerivation.deriveChildKey(chain, new ChildNumber(c.key.index, false)));
            in = Math.addExact(in, c.value);
        }
        tx.addOutput(new ZcashV4Transaction.TxOut(plan.amount, plan.recipientScript));
        if (plan.change > 0) {
            tx.addOutput(new ZcashV4Transaction.TxOut(plan.change, changeKey.script));
        }
        // Whatever isn't paid out is lost to the fee, so check before signing
        if (in - plan.amount - plan.change != plan.fee || plan.fee < 0
                || plan.fee >= feeFor(plan.inputs.size(), 2) + DUST) {
            throw new IllegalStateException("Fee doesn't add up");
        }
        return ZcashTxSigner.signAll(tx, keys, branchId);
    }

    /** The transaction id of a raw transaction, as it's shown. */
    public static String txIdOf(byte[] raw) {
        return Utils.HEX.encode(Utils.reverseBytes(Sha256Hash.createDouble(raw).getBytes()));
    }

    // ---- Scripts ------------------------------------------------------------

    private byte[] scriptFor(String address) {
        ZcashAddress a = ZcashAddress.fromString(address);
        if (a.getVersion() == type.getAddressHeader()) return payToKeyHash(a.getHash160());
        if (a.getVersion() == type.getP2SHHeader()) return payToScriptHash(a.getHash160());
        throw new IllegalArgumentException("Address of another coin");
    }

    /** The address that a standard script pays, or null. */
    private String addressOf(byte[] s) {
        if (s.length == 25 && s[0] == 0x76) {
            byte[] hash = java.util.Arrays.copyOfRange(s, 3, 23);
            if (java.util.Arrays.equals(s, payToKeyHash(hash))) {
                return ZcashAddress.fromHash160(type.getAddressHeader(), hash).toString();
            }
        } else if (s.length == 23 && s[0] == (byte) 0xa9) {
            byte[] hash = java.util.Arrays.copyOfRange(s, 2, 22);
            if (java.util.Arrays.equals(s, payToScriptHash(hash))) {
                return ZcashAddress.fromHash160(type.getP2SHHeader(), hash).toString();
            }
        }
        return null;
    }

    private static byte[] payToKeyHash(byte[] hash) {
        return Utils.HEX.decode("76a914" + Utils.HEX.encode(hash) + "88ac");
    }

    private static byte[] payToScriptHash(byte[] hash) {
        return Utils.HEX.decode("a914" + Utils.HEX.encode(hash) + "87");
    }

    private static long sum(Collection<Coin> coins) {
        long total = 0;
        for (Coin c : coins) total = Math.addExact(total, c.value);
        return total;
    }

    static String outpoint(byte[] txid, int index) {
        return Utils.HEX.encode(txid) + ":" + (index & 0xFFFFFFFFL);
    }
}
