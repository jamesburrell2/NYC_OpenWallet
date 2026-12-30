package com.openwallet.core.wallet.families.bitcoin;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.util.Bech32;
import com.openwallet.core.wallet.AbstractAddress;

import java.io.Serializable;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Native SegWit P2WSH address: bech32 encoded, witness version 0, 32-byte script hash.
 * The wallet can pay these (multisig wallets use them) but never creates its own.
 */
public final class SegwitScriptAddress implements AbstractAddress, Serializable {
    private static final long serialVersionUID = 1L;

    private final CoinType coinType;
    private final byte[] scriptHash;

    private SegwitScriptAddress(CoinType coinType, byte[] scriptHash) {
        this.coinType = coinType;
        this.scriptHash = Arrays.copyOf(scriptHash, 32);
    }

    public static SegwitScriptAddress fromScriptHash(CoinType type, byte[] scriptHash) {
        if (scriptHash.length != 32)
            throw new IllegalArgumentException("script hash must be 32 bytes, got: " + scriptHash.length);
        return new SegwitScriptAddress(type, scriptHash);
    }

    public byte[] getScriptHash() { return Arrays.copyOf(scriptHash, 32); }

    @Override
    public String toString() {
        String hrp = coinType.getBech32Hrp();
        if (hrp == null) throw new IllegalStateException("Coin has no bech32 HRP: " + coinType.getName());
        return Bech32.encode(hrp, 0, scriptHash);
    }

    @Override
    public CoinType getType() { return coinType; }

    @Override
    public long getId() { return ByteBuffer.wrap(scriptHash).getLong(); }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        SegwitScriptAddress other = (SegwitScriptAddress) o;
        return coinType.equals(other.coinType) && Arrays.equals(scriptHash, other.scriptHash);
    }

    @Override
    public int hashCode() { return Arrays.hashCode(scriptHash); }
}
