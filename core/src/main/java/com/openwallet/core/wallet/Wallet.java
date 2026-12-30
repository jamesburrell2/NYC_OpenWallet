package com.openwallet.core.wallet;

import com.openwallet.core.CoreUtils;
import com.openwallet.core.coins.AddressType;
import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.Value;
import com.openwallet.core.coins.families.BitFamily;
import com.openwallet.core.coins.families.CardanoFamily;
import com.openwallet.core.coins.families.ChiaFamily;
import com.openwallet.core.coins.families.EvmFamily;
import com.openwallet.core.coins.families.NxtFamily;
import com.openwallet.core.coins.families.SolanaFamily;
import com.openwallet.core.coins.families.ZcashSdkFamily;
import com.openwallet.core.exceptions.UnsupportedCoinTypeException;
import com.openwallet.core.protos.Protos;
import com.openwallet.core.wallet.families.cardano.CardanoFamilyWallet;
import com.openwallet.core.wallet.families.chia.ChiaFamilyWallet;
import com.openwallet.core.wallet.families.evm.EvmFamilyWallet;
import com.openwallet.core.wallet.families.nxt.NxtFamilyWallet;
import com.openwallet.core.wallet.families.solana.SolanaFamilyWallet;
import com.openwallet.core.wallet.families.zcash.ZcashSdkWallet;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Lists;

import org.bitcoinj.crypto.ChildNumber;
import org.bitcoinj.crypto.DeterministicHierarchy;
import org.bitcoinj.crypto.DeterministicKey;
import org.bitcoinj.crypto.HDKeyDerivation;
import org.bitcoinj.crypto.KeyCrypter;
import org.bitcoinj.crypto.MnemonicCode;
import org.bitcoinj.crypto.MnemonicException;
import org.bitcoinj.store.UnreadableWalletException;
import org.bitcoinj.utils.Threading;
import org.bitcoinj.wallet.DeterministicSeed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongycastle.crypto.params.KeyParameter;
import org.spongycastle.util.encoders.Hex;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import javax.annotation.Nullable;
import javax.annotation.concurrent.GuardedBy;

import static com.openwallet.core.CoreUtils.bytesToMnemonic;
import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Preconditions.checkState;

/**
 * @author John L. Jegutanis
 */
final public class Wallet {
    private static final Logger log = LoggerFactory.getLogger(Wallet.class);
    public static int ENTROPY_SIZE_DEBUG = -1;

    private final ReentrantLock lock = Threading.lock("KeyChain");

    @GuardedBy("lock") private final LinkedHashMap<CoinType, ArrayList<WalletAccount>> accountsByType;
    @GuardedBy("lock") private final LinkedHashMap<String, WalletAccount> accounts;

    @Nullable private DeterministicSeed seed;
    private DeterministicKey masterKey;

    protected volatile WalletFiles vFileManager;

    // FIXME, make multi account capable
    private final static int ACCOUNT_ZERO = 0;

    private int version = 2;

    public Wallet(String mnemonic) throws MnemonicException {
        this(CoreUtils.parseMnemonic(mnemonic), null);
    }

    public Wallet(List<String> mnemonic) throws MnemonicException {
        this(mnemonic, null);
    }

    /**
     * Construct a wallet from a mnemonic supplied as a char array.
     * The array is zeroed after the seed bytes are derived to limit
     * the window during which the plaintext mnemonic lives in memory.
     */
    public Wallet(char[] mnemonic) throws MnemonicException {
        this(CoreUtils.parseMnemonic(new String(mnemonic)), null);
        java.util.Arrays.fill(mnemonic, '\0');
    }

    public Wallet(List<String> mnemonic, @Nullable String password) throws MnemonicException {
        MnemonicCode.INSTANCE.check(mnemonic);
        password = password == null ? "" : password;

        seed = new DeterministicSeed(mnemonic, null, password, 0);
        masterKey = HDKeyDerivation.createMasterPrivateKey(seed.getSeedBytes());
        accountsByType = new LinkedHashMap<CoinType, ArrayList<WalletAccount>>();
        accounts = new LinkedHashMap<String, WalletAccount>();
    }

    public Wallet(DeterministicKey masterKey, @Nullable DeterministicSeed seed) {
        this.seed = seed;
        this.masterKey = masterKey;
        accountsByType = new LinkedHashMap<CoinType, ArrayList<WalletAccount>>();
        accounts = new LinkedHashMap<String, WalletAccount>();
    }

    /**
     * Returns the raw 64-byte BIP-39 seed bytes, or null if the wallet was constructed
     * without a mnemonic (e.g. watch-only or imported from a master key only).
     * SECURITY: call only from a locked wallet context; zero the array when done.
     */
    @Nullable
    public byte[] getSeedBytes() {
        return seed != null ? seed.getSeedBytes() : null;
    }

    /**
     * Returns the raw 64-byte BIP-39 seed bytes of an ENCRYPTED wallet by decrypting
     * the stored mnemonic with the given AES key, without mutating wallet state.
     * Returns null if the wallet has no seed. Falls back to {@link #getSeedBytes()}
     * when the seed is not encrypted (the key is then ignored).
     *
     * SECURITY: the caller owns the returned array — keep it in memory only, never
     * persist or log it, and zero it when done.
     *
     * @throws org.bitcoinj.crypto.KeyCrypterException if the AES key is wrong
     * @throws IllegalStateException if the decrypted mnemonic fails BIP-39 validation
     */
    @Nullable
    public byte[] getSeedBytes(KeyParameter aesKey) {
        lock.lock();
        try {
            if (seed == null) return null;
            if (!seed.isEncrypted()) return seed.getSeedBytes();
            checkNotNull(aesKey, "AES key required to read an encrypted seed");
            // About 1 in 256 wrong keys decrypts the mnemonic to other text without an error. The
            // master key is compared with its public key, so this throws for every wrong key.
            masterKey.decrypt(getKeyCrypter(), aesKey);
            List<String> mnemonic;
            try {
                mnemonic = decodeMnemonicCode(getKeyCrypter().decrypt(seed.getEncryptedData(), aesKey));
            } catch (UnreadableWalletException e) {
                throw new IllegalStateException("Stored mnemonic failed BIP-39 validation", e);
            }
            return new DeterministicSeed(mnemonic, null, "", 0).getSeedBytes();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Unix-time (seconds) when the master key was created; 0 if unknown.
     * Used by the ZEC backend to estimate a restore birthday height.
     */
    public long getSeedCreationTimeSeconds() {
        if (masterKey == null) return 0L;
        return masterKey.getCreationTimeSeconds();
    }

    /**
     * Marks the seed as restored from a backup: creation time becomes 0 (unknown),
     * so chain scanners must assume full history. Note: creation time is not
     * round-tripped by the wallet protobuf; deserialized master keys read 0 anyway,
     * which matches the "unknown, scan everything" semantics.
     */
    public void markSeedAsRestored() {
        if (masterKey != null) masterKey.setCreationTimeSeconds(0);
    }

    public static List<String> generateMnemonic(int entropyBitsSize) {
        byte[] entropy;
        if (ENTROPY_SIZE_DEBUG > 0) {
            entropy = new byte[ENTROPY_SIZE_DEBUG];
        } else {
            entropy = new byte[entropyBitsSize / 8];
        }

        SecureRandom sr = new SecureRandom();
        sr.nextBytes(entropy);

        return bytesToMnemonic(entropy);
    }

    public static String generateMnemonicString(int entropyBitsSize) {
        List<String> mnemonicWords = Wallet.generateMnemonic(entropyBitsSize);
        return mnemonicToString(mnemonicWords);
    }

    public static String mnemonicToString(List<String> mnemonicWords) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < mnemonicWords.size(); i++) {
            if (i != 0) sb.append(' ');
            sb.append(mnemonicWords.get(i));
        }
        return sb.toString();
    }

    static String generateRandomId() {
        byte[] randomIdBytes = new byte[32];
        SecureRandom sr = new SecureRandom();
        sr.nextBytes(randomIdBytes);
        return Hex.toHexString(randomIdBytes);
    }

    public WalletAccount createAccount(CoinType coin, @Nullable KeyParameter key) {
        return createAccount(coin, false, key);
    }

    public WalletAccount createAccount(CoinType coin, boolean generateAllKeys,
                                  @Nullable KeyParameter key) {
        return createAccounts(Lists.newArrayList(coin), generateAllKeys, key).get(0);
    }

    /**
     * Create an account for the given coin using a user-supplied BIP32 account-level path
     * (e.g. [44H, 0H, 0H]) instead of the auto-derived index-based path.
     * Falls through to the standard path if customPath is null or empty.
     */
    /**
     * Create one Bitcoin account that bundles the three Coinomi derivation branches under a
     * single account index: {@code m/44'/coin'/N'} (legacy), {@code m/49'/coin'/N'}
     * (P2SH-segwit) and {@code m/84'/coin'/N'} (native-segwit). The resulting account watches,
     * receives on and can spend from all three branches, matching Coinomi's "account N".
     */
    public WalletAccount createBundledBitcoinAccount(CoinType coinType, int accountIndex,
                                                     @Nullable KeyParameter key) {
        checkNotNull(coinType, "Attempting to create a pocket for a null coin");
        checkArgument(coinType instanceof BitFamily,
                "Bundled accounts are only supported for Bitcoin-family coins");
        lock.lock();
        try {
            DeterministicHierarchy hierarchy;
            if (isEncrypted()) {
                hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
            } else {
                hierarchy = new DeterministicHierarchy(masterKey);
            }
            List<SimpleHDKeyChain> keychains = new ArrayList<>(3);
            keychains.add(new SimpleHDKeyChain(
                    hierarchy.get(coinType.getBip44Path(accountIndex), false, true)));
            keychains.add(new SimpleHDKeyChain(
                    hierarchy.get(coinType.getBip49Path(accountIndex), false, true)));
            keychains.add(new SimpleHDKeyChain(
                    hierarchy.get(coinType.getBip84Path(accountIndex), false, true)));
            List<AddressType> purposes = ImmutableList.of(
                    AddressType.LEGACY, AddressType.COMPATIBLE, AddressType.NATIVE_SEGWIT);

            WalletPocketHD pocket =
                    new WalletPocketHD(keychains, purposes, coinType, getKeyCrypter(), key);
            if (isEncrypted() && pocket.isEncryptable() && !pocket.isEncrypted()) {
                pocket.encrypt(getKeyCrypter(), key);
            }
            addAccount(pocket);
            return pocket;
        } finally {
            lock.unlock();
        }
    }

    public WalletAccount createAccountAtCustomPath(CoinType coin, List<ChildNumber> customPath,
                                                   boolean generateAllKeys,
                                                   @Nullable KeyParameter key) {
        lock.lock();
        try {
            WalletAccount newAccount = createAndAddAccountAtPath(coin, customPath, key);
            if (generateAllKeys) newAccount.maybeInitializeAllKeys();
            return newAccount;
        } finally {
            lock.unlock();
        }
    }

    public List<WalletAccount> createAccounts(List<CoinType> coins, boolean generateAllKeys,
                                  @Nullable KeyParameter key) {
        lock.lock();
        try {
            ImmutableList.Builder<WalletAccount> newAccounts = ImmutableList.builder();
            for (CoinType coin : coins) {
                log.info("Creating coin pocket for {}", coin);
                WalletAccount newAccount = createAndAddAccount(coin, key);
                if (generateAllKeys) {
                    newAccount.maybeInitializeAllKeys();
                }
                newAccounts.add(newAccount);
            }
            return newAccounts.build();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Check if at least one account exists for a specific coin
     */
    public boolean isAccountExists(CoinType coinType) {
        lock.lock();
        try {
            return accountsByType.containsKey(coinType);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Check if account exists
     */
    public boolean isAccountExists(@Nullable String accountId) {
        if (accountId == null) return false;
        lock.lock();
        try {
            return accounts.containsKey(accountId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Get a specific account, null if does not exist
     */
    @Nullable
    public WalletAccount getAccount(@Nullable String accountId) {
        if (accountId == null) return null;
        lock.lock();
        try {
            return accounts.get(accountId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Get accounts for a specific coin type. Returns empty list if no account exists
     */
    public List<WalletAccount> getAccounts(CoinType coinType) {
        return getAccounts(Lists.newArrayList(coinType));
    }

    /**
     * Get accounts for a specific coin type. Returns empty list if no account exists
     */
    public List<WalletAccount> getAccounts(List<CoinType> types) {
        lock.lock();
        try {
            ImmutableList.Builder<WalletAccount> builder = ImmutableList.builder();
            for (CoinType type : types) {
                if (isAccountExists(type)) {
                    builder.addAll(accountsByType.get(type));
                }
            }
            return builder.build();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Get accounts that watch a specific address. Returns empty list if no account exists
     */
    public List<WalletAccount> getAccounts(final AbstractAddress address) {
        lock.lock();
        try {
            ImmutableList.Builder<WalletAccount> builder = ImmutableList.builder();
            CoinType type = address.getType();
            if (isAccountExists(type)) {
                for (WalletAccount account : accountsByType.get(type)) {
                    if (account.isAddressMine(address)) {
                        builder.add(account);
                    }
                }
            }
            return builder.build();
        } finally {
            lock.unlock();
        }
    }

    public List<WalletAccount> getAllAccounts() {
        lock.lock();
        try {
            return ImmutableList.copyOf(accounts.values());
        } finally {
            lock.unlock();
        }
    }


    public List getAccountIds() {
        lock.lock();
        try {
            return ImmutableList.copyOf(accounts.keySet());
        } finally {
            lock.unlock();
        }
    }

    /**
     * Generate and add a new BIP44 account for a specific coin type
     */
    private WalletAccount createAndAddAccountAtPath(CoinType coinType,
                                                     List<ChildNumber> customPath,
                                                     @Nullable KeyParameter key) {
        checkNotNull(coinType, "Attempting to create a pocket for a null coin");

        DeterministicHierarchy hierarchy;
        if (isEncrypted()) {
            hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
        } else {
            hierarchy = new DeterministicHierarchy(masterKey);
        }
        DeterministicKey rootKey = hierarchy.get(customPath, false, true);
        WalletAccount newPocket;
        if (coinType instanceof ZcashSdkFamily) {
            int idIndex = customPath.isEmpty() ? 0 : customPath.get(customPath.size() - 1).num();
            newPocket = new ZcashSdkWallet(coinType, coinType.getId() + ":" + idIndex, rootKey);
        } else if (coinType instanceof BitFamily) {
            newPocket = new WalletPocketHD(rootKey, coinType, getKeyCrypter(), key);
        } else if (coinType instanceof NxtFamily) {
            newPocket = new NxtFamilyWallet(rootKey, coinType, getKeyCrypter(), key);
        } else {
            int idIndex = customPath.isEmpty() ? 0 : customPath.get(customPath.size() - 1).num();
            if (coinType instanceof EvmFamily) {
                newPocket = new EvmFamilyWallet(coinType, coinType.getId() + ":" + idIndex, rootKey);
            } else if (coinType instanceof SolanaFamily) {
                newPocket = new SolanaFamilyWallet(coinType, coinType.getId() + ":" + idIndex, rootKey);
            } else if (coinType instanceof CardanoFamily) {
                newPocket = new CardanoFamilyWallet(coinType, coinType.getId() + ":" + idIndex, rootKey);
            } else if (coinType instanceof ChiaFamily) {
                newPocket = new ChiaFamilyWallet(coinType, coinType.getId() + ":" + idIndex, rootKey);
            } else {
                throw new UnsupportedCoinTypeException(coinType);
            }
        }
        if (isEncrypted() && newPocket.isEncryptable() && !newPocket.isEncrypted()) {
            newPocket.encrypt(getKeyCrypter(), key);
        }
        addAccount(newPocket);
        return newPocket;
    }

    private WalletAccount createAndAddAccount(CoinType coinType, @Nullable KeyParameter key) {
        checkNotNull(coinType, "Attempting to create a pocket for a null coin");

        WalletAccount newPocket;

        if (coinType instanceof ZcashSdkFamily) {
            DeterministicHierarchy hierarchy;
            if (isEncrypted()) {
                hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
            } else {
                hierarchy = new DeterministicHierarchy(masterKey);
            }
            int newIndex = getLastAccountIndex(coinType) + 1;
            DeterministicKey rootKey = hierarchy.get(coinType.getBip44Path(newIndex), false, true);
            newPocket = new ZcashSdkWallet(coinType, coinType.getId() + ":" + newIndex, rootKey);
        } else if (coinType instanceof BitFamily) {
            DeterministicHierarchy hierarchy;
            if (isEncrypted()) {
                hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
            } else {
                hierarchy = new DeterministicHierarchy(masterKey);
            }
            int newIndex = getLastAccountIndex(coinType) + 1;
            DeterministicKey rootKey = hierarchy.get(coinType.getBip44Path(newIndex), false, true);
            newPocket = new WalletPocketHD(rootKey, coinType, getKeyCrypter(), key);
        } else if (coinType instanceof NxtFamily) {
            DeterministicHierarchy hierarchy;
            if (isEncrypted()) {
                hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
            } else {
                hierarchy = new DeterministicHierarchy(masterKey);
            }
            int newIndex = getLastAccountIndex(coinType) + 1;
            DeterministicKey rootKey = hierarchy.get(coinType.getBip44Path(newIndex), false, true);
            newPocket = new NxtFamilyWallet(rootKey, coinType, getKeyCrypter(), key);
        } else if (coinType instanceof EvmFamily) {
            DeterministicHierarchy hierarchy;
            if (isEncrypted()) {
                hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
            } else {
                hierarchy = new DeterministicHierarchy(masterKey);
            }
            int newIndex = getLastAccountIndex(coinType) + 1;
            DeterministicKey rootKey = hierarchy.get(coinType.getBip44Path(newIndex), false, true);
            newPocket = new EvmFamilyWallet(coinType, coinType.getId() + ":" + newIndex, rootKey);
        } else if (coinType instanceof SolanaFamily) {
            DeterministicHierarchy hierarchy;
            if (isEncrypted()) {
                hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
            } else {
                hierarchy = new DeterministicHierarchy(masterKey);
            }
            int newIndex = getLastAccountIndex(coinType) + 1;
            DeterministicKey rootKey = hierarchy.get(coinType.getBip44Path(newIndex), false, true);
            newPocket = new SolanaFamilyWallet(coinType, coinType.getId() + ":" + newIndex, rootKey);
        } else if (coinType instanceof CardanoFamily) {
            DeterministicHierarchy hierarchy;
            if (isEncrypted()) {
                hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
            } else {
                hierarchy = new DeterministicHierarchy(masterKey);
            }
            int newIndex = getLastAccountIndex(coinType) + 1;
            DeterministicKey rootKey = hierarchy.get(coinType.getBip44Path(newIndex), false, true);
            newPocket = new CardanoFamilyWallet(coinType, coinType.getId() + ":" + newIndex, rootKey);
        } else if (coinType instanceof ChiaFamily) {
            DeterministicHierarchy hierarchy;
            if (isEncrypted()) {
                hierarchy = new DeterministicHierarchy(masterKey.decrypt(getKeyCrypter(), key));
            } else {
                hierarchy = new DeterministicHierarchy(masterKey);
            }
            int newIndex = getLastAccountIndex(coinType) + 1;
            DeterministicKey rootKey = hierarchy.get(coinType.getBip44Path(newIndex), false, true);
            newPocket = new ChiaFamilyWallet(coinType, coinType.getId() + ":" + newIndex, rootKey);
        } else {
            throw new UnsupportedCoinTypeException(coinType);
        }

        if (isEncrypted() && newPocket.isEncryptable() && !newPocket.isEncrypted()) {
            newPocket.encrypt(getKeyCrypter(), key);
        }
        addAccount(newPocket);
        return newPocket;
    }

    /**
     * Derive the key at an arbitrary full BIP32 path from the master key.
     * Only works for non-encrypted wallets; returns null for encrypted wallets or on error.
     */
    @Nullable
    public DeterministicKey deriveKeyAtFullPath(List<ChildNumber> fullPath) {
        lock.lock();
        try {
            if (isEncrypted()) return null;
            DeterministicHierarchy hierarchy = new DeterministicHierarchy(masterKey);
            return hierarchy.get(fullPath, false, true);
        } catch (Exception e) {
            return null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Get the last BIP44 account index of an account in this wallet. If no accounts found return -1
     */
    private int getLastAccountIndex(CoinType coinType) {
        if (!isAccountExists(coinType)) {
            return -1;
        }
        int lastIndex = -1;
        for (WalletAccount account : accountsByType.get(coinType)) {
            if (account instanceof WalletPocketHD) {
                int index = ((WalletPocketHD) account).getAccountIndex();
                if (index > lastIndex) {
                    lastIndex = index;
                }
            }
        }
        return lastIndex;
    }

    public void addAccount(WalletAccount pocket) {
        lock.lock();
        try {
            String id = pocket.getId();
            CoinType type = pocket.getCoinType();

            checkState(!accounts.containsKey(id), "Cannot replace an existing wallet pocket");

            if (!accountsByType.containsKey(type)) {
                accountsByType.put(type, new ArrayList<WalletAccount>());
            }
            accountsByType.get(type).add(pocket);
            accounts.put(pocket.getId(), pocket);
            pocket.setWallet(this);
        } finally {
            lock.unlock();
        }
    }

    public WalletAccount deleteAccount(String id) {
        lock.lock();
        try {
            if (!accounts.containsKey(id)) {
                return null;
            }

            WalletAccount deletedAccount = accounts.remove(id);
            CoinType type = deletedAccount.getCoinType();
            ArrayList<WalletAccount> sameTypeAccounts = accountsByType.get(type);
            if (sameTypeAccounts != null) {
                if (!sameTypeAccounts.remove(deletedAccount)) {
                    log.warn("Could not find account in accounts by type index");
                }
                if (sameTypeAccounts.size() == 0) {
                    accountsByType.remove(type);
                }
            }
            deletedAccount.setWallet(null);
            deletedAccount.disconnect();
            saveNow();
            return deletedAccount;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Make the wallet generate all the needed lookahead keys if needed
     */
    public void maybeInitializeAllPockets() {
        lock.lock();
        try {
            for (WalletAccount account : accounts.values()) {
                if (account instanceof WalletPocketHD) {
                    account.maybeInitializeAllKeys();
                }
            }
        } finally {
            lock.unlock();
        }
    }

    //TODO remove public and implement seed password protection check
    public DeterministicKey getMasterKey() {
        lock.lock();
        try {
            return masterKey;
        } finally {
            lock.unlock();
        }
    }

    /** Returns a list of words that represent the seed or null if this chain is a watching chain. */
    @Nullable
    public List<String> getMnemonicCode() {
        if (seed == null) return null;

        lock.lock();
        try {
            return seed.getMnemonicCode();
        } finally {
            lock.unlock();
        }
    }

    @Nullable
    public DeterministicSeed getSeed() {
        lock.lock();
        try {
            return seed;
        } finally {
            lock.unlock();
        }
    }

    /** Returns the {@link KeyCrypter} in use or null if the key chain is not encrypted. */
    @Nullable
    public KeyCrypter getKeyCrypter() {
        lock.lock();
        try {
            return masterKey.getKeyCrypter();
        } finally {
            lock.unlock();
        }
    }

    public void setVersion(int version) {
        this.version = version;
    }

    public int getVersion() {
        return version;
    }

    public WalletAccount refresh(String accountIdToReset) {
        lock.lock();
        try {
            WalletAccount account = getAccount(accountIdToReset);
            if (account != null) {
                account.refresh();
                saveLater();
            }
            return account;
        } finally {
            lock.unlock();
        }
    }

    //////////////////////////////////////////////////////////////////////////////////////////////////////////////////
    //
    // Serialization support
    //
    //////////////////////////////////////////////////////////////////////////////////////////////////////////////////

    @VisibleForTesting
    Protos.Wallet toProtobuf() {
        lock.lock();
        try {
            return WalletProtobufSerializer.toProtobuf(this);
        } finally {
            lock.unlock();
        }
    }
    /**
     * Returns a wallet deserialized from the given file.
     */
    public static Wallet loadFromFile(File f) throws UnreadableWalletException {
        try {
            FileInputStream stream = null;
            try {
                stream = new FileInputStream(f);
                return loadFromFileStream(stream);
            } finally {
                if (stream != null) stream.close();
            }
        } catch (IOException e) {
            throw new UnreadableWalletException("Could not open file", e);
        }
    }

    /**
     * Returns a wallet deserialized from the given input stream.
     */
    public static Wallet loadFromFileStream(InputStream stream) throws UnreadableWalletException {
        return WalletProtobufSerializer.readWallet(stream);
    }

    /**
     * Uses protobuf serialization to save the wallet to the given file stream. To learn more about this file format, see
     * {@link WalletProtobufSerializer}.
     */
    public void saveToFileStream(OutputStream f) throws IOException {
        lock.lock();
        try {
            WalletProtobufSerializer.writeWallet(this, f);
        } finally {
            lock.unlock();
        }
    }

    /** Saves the wallet first to the given temp file, then renames to the dest file. */
    public void saveToFile(File temp, File destFile) throws IOException {
        FileOutputStream stream = null;
        lock.lock();
        try {
            stream = new FileOutputStream(temp);
            saveToFileStream(stream);
            // Attempt to force the bits to hit the disk. In reality the OS or hard disk itself may still decide
            // to not write through to physical media for at least a few seconds, but this is the best we can do.
            stream.flush();
            stream.getFD().sync();
            stream.close();
            stream = null;
            if (!temp.renameTo(destFile)) {
                throw new IOException("Failed to rename " + temp + " to " + destFile);
            }
        } catch (RuntimeException e) {
            log.error("Failed whilst saving wallet", e);
            throw e;
        } finally {
            lock.unlock();
            if (stream != null) {
                stream.close();
            }
            if (temp.exists()) {
                log.warn("Temp file still exists after failed save.");
            }
        }
    }

    /**
     * <p>Sets up the wallet to auto-save itself to the given file, using temp files with atomic renames to ensure
     * consistency. After connecting to a file, you no longer need to save the wallet manually, it will do it
     * whenever necessary. Protocol buffer serialization will be used.</p>
     *
     * <p>If delayTime is set, a background thread will be created and the wallet will only be saved to
     * disk every so many time units. If no changes have occurred for the given time period, nothing will be written.
     * In this way disk IO can be rate limited. It's a good idea to set this as otherwise the wallet can change very
     * frequently, eg if there are a lot of transactions in it or during block sync, and there will be a lot of redundant
     * writes. Note that when a new key is added, that always results in an immediate save regardless of
     * delayTime. <b>You should still save the wallet manually when your program is about to shut down as the JVM
     * will not wait for the background thread.</b></p>
     *
     * <p>An event listener can be provided. If a delay >0 was specified, it will be called on a background thread
     * with the wallet locked when an auto-save occurs. If delay is zero or you do something that always triggers
     * an immediate save, like adding a key, the event listener will be invoked on the calling threads.</p>
     *
     * @param f The destination file to save to.
     * @param delayTime How many time units to wait until saving the wallet on a background thread.
     * @param timeUnit the unit of measurement for delayTime.
     * @param eventListener callback to be informed when the auto-save thread does things, or null
     */
    public WalletFiles autosaveToFile(File f, long delayTime, TimeUnit timeUnit,
                                      @Nullable WalletFiles.Listener eventListener) {
        lock.lock();
        try {
            checkState(vFileManager == null, "Already auto saving this wallet.");
            WalletFiles manager = new WalletFiles(this, f, delayTime, timeUnit);
            if (eventListener != null) {
                manager.setListener(eventListener);
            }
            vFileManager = manager;
            return manager;
        } finally {
            lock.unlock();
        }
    }

    /**
     * <p>
     * Disables auto-saving, after it had been enabled with
     * {@link Wallet#autosaveToFile(java.io.File, long, java.util.concurrent.TimeUnit, com.openwallet.core.wallet.WalletFiles.Listener)}
     * before. This method blocks until finished.
     * </p>
     */
    public void shutdownAutosaveAndWait() {
        lock.lock();
        try {
            WalletFiles files = vFileManager;
            vFileManager = null;
            if (files != null) {
                files.shutdownAndWait();
            }
        } finally {
            lock.unlock();
        }
    }

    /** Requests an asynchronous save on a background thread */
    public void saveLater() {
        lock.lock();
        try {
            WalletFiles files = vFileManager;
            if (files != null) {
                files.saveLater();
            }
        } finally {
            lock.unlock();
        }
    }

    /** If auto saving is enabled, do an immediate sync write to disk ignoring any delays. */
    public void saveNow() {
        lock.lock();
        try {
            WalletFiles files = vFileManager;
            if (files != null) {
                try {
                    files.saveNow();  // This calls back into saveToFile().
                } catch (IOException e) {
                    // Can't really do much at this point, just let the API user know.
                    log.error("Failed to save wallet to disk!", e);
                    Thread.UncaughtExceptionHandler handler = Threading.uncaughtExceptionHandler;
                    if (handler != null)
                        handler.uncaughtException(Thread.currentThread(), e);
                }
            }
        } finally {
            lock.unlock();
        }
    }


    ///////////////////////////////////////////////////////////////////////////////////////////////////////////////////
    //
    // Encryption support
    //
    ///////////////////////////////////////////////////////////////////////////////////////////////////////////////////

    public boolean isEncrypted() {
        lock.lock();
        try {
            return masterKey.isEncrypted();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Encrypt the keys in the group using the KeyCrypter and the AES key. A good default KeyCrypter to use is
     * {@link org.bitcoinj.crypto.KeyCrypterScrypt}.
     *
     * @throws org.bitcoinj.crypto.KeyCrypterException Thrown if the wallet encryption fails for some reason,
     *         leaving the group unchanged.
     */
    public void encrypt(KeyCrypter keyCrypter, KeyParameter aesKey) {
        checkNotNull(keyCrypter, "Attempting to encrypt with a null KeyCrypter");
        checkNotNull(aesKey, "Attempting to encrypt with a null KeyParameter");

        lock.lock();
        try {
            if (seed != null) seed = seed.encrypt(keyCrypter, aesKey);
            masterKey = masterKey.encrypt(keyCrypter, aesKey, null);

            for (WalletAccount account : accounts.values()) {
                if (account.isEncryptable()) {
                    account.encrypt(keyCrypter, aesKey);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /* package */ void decrypt(KeyParameter aesKey) {
        checkNotNull(aesKey, "Attemting to decrypt with a null KeyParameter");

        lock.lock();
        try {
            checkState(isEncrypted(), "Wallet is already decrypted");

            if (seed != null) {
                checkState(seed.isEncrypted(), "Seed is already decrypted");
                List<String> mnemonic = null;
                try {
                    mnemonic = decodeMnemonicCode(getKeyCrypter().decrypt(seed.getEncryptedData(), aesKey));
                } catch (UnreadableWalletException e) {
                    throw new RuntimeException(e);
                }
                // Re-derive the true BIP-39 seed so getSeedBytes() stays usable after
                // unlock (the Zcash SDK backend needs the real 64-byte seed).
                seed = new DeterministicSeed(mnemonic, null, "", 0);
            }

            masterKey = masterKey.decrypt(getKeyCrypter(), aesKey);

            for (WalletAccount account : accounts.values()) {
                if (account.isEncryptable()) {
                    account.decrypt(aesKey);
                }
            }
        } finally {
            lock.unlock();
        }
    }

    private static List<String> decodeMnemonicCode(byte[] mnemonicCode) throws UnreadableWalletException {
        try {
            return Splitter.on(" ").splitToList(new String(mnemonicCode, "UTF-8"));
        } catch (UnsupportedEncodingException e) {
            throw new UnreadableWalletException(e.toString());
        }
    }

    public List<Value> getBalances() {
        ImmutableList.Builder<Value> builder = ImmutableList.builder();
        lock.lock();
        try {
            for (WalletAccount account : accounts.values()) {
                builder.add(account.getBalance());
            }
            return builder.build();
        } finally {
            lock.unlock();
        }
    }

    public boolean isLoading() {
        for (WalletAccount account : accounts.values()) {
            if (account.isLoading()) {
                return true;
            }
        }
        return false;
    }

    // TODO
//    public void broadcastTx(SendRequest request) throws IOException {
//        getPocket(request.type).broadcastTx(request.tx);
//    }
}
