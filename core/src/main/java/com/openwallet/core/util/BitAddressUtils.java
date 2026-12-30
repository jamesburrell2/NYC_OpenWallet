package com.openwallet.core.util;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.exceptions.AddressMalformedException;
import com.openwallet.core.wallet.AbstractAddress;
import com.openwallet.core.wallet.families.bitcoin.BitAddress;
import com.openwallet.core.wallet.families.bitcoin.SegwitAddress;
import com.openwallet.core.wallet.families.bitcoin.SegwitScriptAddress;
import com.openwallet.core.wallet.families.bitcoin.TaprootAddress;

import org.bitcoinj.core.Address;
import org.bitcoinj.core.AddressFormatException;
import org.bitcoinj.core.ECKey;
import org.bitcoinj.core.ScriptException;
import org.bitcoinj.core.WrongNetworkException;
import org.bitcoinj.script.Script;

import java.util.Arrays;

import javax.annotation.Nullable;

import static com.openwallet.core.Preconditions.checkArgument;

/**
 * @author John L. Jegutanis
 */
public class BitAddressUtils {
    public static boolean isP2SHAddress(AbstractAddress address) {
        checkArgument(address instanceof BitAddress, "This address cannot be a P2SH address");
        return ((BitAddress) address).isP2SHAddress();
    }

    public static byte[] getHash160(AbstractAddress address) {
        checkArgument(address instanceof BitAddress, "Cannot get hash160 from this address");
        return ((BitAddress) address).getHash160();
    }

    /** True for bech32 and bech32m addresses, which the bundled bitcoinj doesn't know about. */
    public static boolean isWitnessAddress(AbstractAddress address) {
        return address instanceof SegwitAddress || address instanceof SegwitScriptAddress
                || address instanceof TaprootAddress;
    }

    /** The output script that pays the given bech32 or bech32m address. */
    public static byte[] witnessOutputScript(AbstractAddress address) {
        int version = 0;
        byte[] program;
        if (address instanceof SegwitAddress) {
            program = ((SegwitAddress) address).getHash160();
        } else if (address instanceof SegwitScriptAddress) {
            program = ((SegwitScriptAddress) address).getScriptHash();
        } else if (address instanceof TaprootAddress) {
            version = 1;
            program = ((TaprootAddress) address).getOutputKey();
        } else {
            throw new IllegalArgumentException("Not a SegWit address: " + address.getClass());
        }
        byte[] script = new byte[2 + program.length];
        script[0] = (byte) (version == 0 ? 0x00 : 0x50 + version); // OP_0, OP_1..OP_16
        script[1] = (byte) program.length;
        System.arraycopy(program, 0, script, 2, program.length);
        return script;
    }

    /** The bech32 or bech32m address an output script pays, or null if it isn't one we know. */
    @Nullable
    public static AbstractAddress witnessAddressFromScript(CoinType type, byte[] script) {
        if (type.getBech32Hrp() == null || script.length < 2 || script[1] != script.length - 2) {
            return null;
        }
        byte[] program = Arrays.copyOfRange(script, 2, script.length);
        if (script[0] == 0x00 && program.length == 20) return SegwitAddress.fromHash160(type, program);
        if (script[0] == 0x00 && program.length == 32) return SegwitScriptAddress.fromScriptHash(type, program);
        if (script[0] == 0x51 && program.length == 32) return TaprootAddress.fromOutputKey(type, program);
        return null;
    }

    public static boolean producesAddress(Script script, AbstractAddress address) {
        try {
            if (isWitnessAddress(address)) {
                return Arrays.equals(script.getProgram(), witnessOutputScript(address));
            }
            return BitAddress.from(address.getType(), script).equals(address);
        } catch (AddressMalformedException | ScriptException e) {
            return false;
        }
    }
}
