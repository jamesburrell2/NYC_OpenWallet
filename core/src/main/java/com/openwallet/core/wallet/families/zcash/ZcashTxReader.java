package com.openwallet.core.wallet.families.zcash;

import org.bitcoinj.core.Sha256Hash;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads the transparent parts of a Zcash-family transaction, versions 1 to 4. The bytes come from
 * a server, so anything unexpected is an {@link IllegalArgumentException}.
 */
final class ZcashTxReader {
    private static final long MAX_MONEY = 21_000_000L * 100_000_000L;

    /** Transaction id as on the wire. */
    final byte[] txid;
    /** What each input spends, in the form of {@link TransparentCoins#outpoint}. */
    final List<String> inputs = new ArrayList<>();
    final List<ZcashV4Transaction.TxOut> outputs = new ArrayList<>();
    /** Whether coins also move in or out of a shielded pool. */
    final boolean shielded;

    private final byte[] raw;
    private int at = 0;

    ZcashTxReader(byte[] raw) {
        this.raw = raw;
        long header = number(4);
        boolean overwintered = (header & 0x80000000L) != 0;
        int version = (int) (header & 0x7FFFFFFF);
        if (version < 1 || version > 4 || overwintered != (version >= 3)) {
            throw new IllegalArgumentException("Unsupported transaction version");
        }
        if (overwintered) skip(4); // version group
        for (long n = count(); n > 0; n--) {
            byte[] prev = bytes(32);
            inputs.add(TransparentCoins.outpoint(prev, (int) number(4)));
            skip(count()); // signature script
            skip(4);       // sequence
        }
        for (long n = count(); n > 0; n--) {
            long value = number(8);
            if (value < 0 || value > MAX_MONEY) throw new IllegalArgumentException("Bad amount");
            outputs.add(new ZcashV4Transaction.TxOut(value, bytes((int) count())));
        }
        skip(4); // lock time
        if (overwintered) skip(4); // expiry height
        boolean other = false;
        if (version == 4) {
            skip(8); // value balance
            long spends = count();
            skip(Math.multiplyExact(spends, 384L));
            long outs = count();
            skip(Math.multiplyExact(outs, 948L));
            other = spends > 0 || outs > 0;
        }
        if (version >= 2) other |= count() > 0; // join splits
        shielded = other;
        if (!other && at != raw.length) throw new IllegalArgumentException("Extra bytes");
        txid = Sha256Hash.createDouble(raw).getBytes();
    }

    /** A length or count, which can't be more than the bytes that are left. */
    private long count() {
        long n = number(1);
        if (n == 0xfd) n = number(2);
        else if (n == 0xfe) n = number(4);
        else if (n == 0xff) n = number(8);
        if (n < 0 || n > raw.length - at) throw new IllegalArgumentException("Truncated transaction");
        return n;
    }

    private long number(int size) {
        long n = 0;
        byte[] b = bytes(size);
        for (int i = 0; i < size; i++) n |= (b[i] & 0xFFL) << (8 * i);
        return n;
    }

    private byte[] bytes(int n) {
        int from = at;
        skip(n);
        return java.util.Arrays.copyOfRange(raw, from, at);
    }

    private void skip(long n) {
        if (n < 0 || n > raw.length - at) throw new IllegalArgumentException("Truncated transaction");
        at += (int) n;
    }
}
