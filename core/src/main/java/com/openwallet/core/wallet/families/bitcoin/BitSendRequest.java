package com.openwallet.core.wallet.families.bitcoin;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.Value;
import com.openwallet.core.coins.families.BitFamily;
import com.openwallet.core.util.BitAddressUtils;
import com.openwallet.core.util.TypeUtils;
import com.openwallet.core.wallet.AbstractAddress;
import com.openwallet.core.wallet.SendRequest;

import org.bitcoinj.core.Coin;
import org.bitcoinj.core.Transaction;
import org.bitcoinj.core.TransactionOutput;

import static com.openwallet.core.Preconditions.checkState;
import static com.google.common.base.Preconditions.checkNotNull;

/**
 * @author John L. Jegutanis
 */
public class BitSendRequest extends SendRequest<BitTransaction> {
    public BitSendRequest(CoinType type) {
        super(type);
    }

    /**
     * <p>Creates a new SendRequest to the given address for the given value.</p>
     *
     * <p>Be very careful when value is smaller than {@link Transaction#MIN_NONDUST_OUTPUT} as the transaction will
     * likely be rejected by the network in this case.</p>
     */

    public static BitSendRequest to(AbstractAddress destination, Value amount) {
        checkNotNull(destination.getType(), "Address is for an unknown network");
        checkState(TypeUtils.is(destination.getType(), amount.type), "Incompatible sending amount type");
        checkTypeCompatibility(destination.getType());

        BitSendRequest req = new BitSendRequest(destination.getType());

        Transaction tx = new Transaction(req.type);
        addOutput(tx, amount.toCoin(), destination);
        req.tx = new BitTransaction(tx);

        return req;
    }

    public static BitSendRequest emptyWallet(AbstractAddress destination) {
        checkNotNull(destination.getType(), "Address is for an unknown network");
        checkTypeCompatibility(destination.getType());

        BitSendRequest req = new BitSendRequest(destination.getType());

        Transaction tx = new Transaction(req.type);
        addOutput(tx, Coin.ZERO, destination);
        req.tx = new BitTransaction(tx);
        req.emptyWallet = true;

        return req;
    }

    private static void addOutput(Transaction tx, Coin amount, AbstractAddress destination) {
        if (BitAddressUtils.isWitnessAddress(destination)) {
            tx.addOutput(new TransactionOutput(destination.getType(), tx, amount,
                    BitAddressUtils.witnessOutputScript(destination)));
        } else {
            tx.addOutput(amount, (BitAddress) destination);
        }
    }

    private static void checkTypeCompatibility(CoinType type) {
        // Only Bitcoin family coins are supported
        if (!(type instanceof BitFamily)) {
            throw new RuntimeException("Unsupported type: " + type);
        }
    }
}
