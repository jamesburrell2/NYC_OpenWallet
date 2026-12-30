package com.openwallet.core.wallet.families.zcash;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.Value;
import com.openwallet.core.coins.ZcashAddress;
import com.openwallet.core.exceptions.AddressMalformedException;
import com.openwallet.core.exceptions.TransactionBroadcastException;
import com.openwallet.core.network.interfaces.BlockchainConnection;
import com.openwallet.core.network.interfaces.ConnectionEventListener;
import com.openwallet.core.wallet.AbstractAddress;
import com.openwallet.core.wallet.AbstractTransaction;
import com.openwallet.core.wallet.AbstractWallet;
import com.openwallet.core.wallet.SendRequest;
import com.openwallet.core.wallet.SignedMessage;
import com.openwallet.core.wallet.Wallet;
import com.openwallet.core.wallet.WalletAccountEventListener;
import com.openwallet.core.wallet.WalletConnectivityStatus;

import org.bitcoinj.core.ECKey;
import org.bitcoinj.core.Sha256Hash;
import org.bitcoinj.core.TransactionConfidence.ConfidenceType;
import org.bitcoinj.crypto.ChildNumber;
import org.bitcoinj.crypto.DeterministicKey;
import org.bitcoinj.crypto.HDKeyDerivation;
import org.bitcoinj.crypto.KeyCrypter;
import org.bitcoinj.crypto.KeyCrypterException;
import org.bitcoinj.wallet.RedeemData;

import javax.annotation.Nullable;

import java.io.Serializable;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.openwallet.core.wallet.WalletAccount.WalletAccountException;

import org.spongycastle.crypto.params.KeyParameter;

/**
 * Zcash wallet account backed by the zcash-android-sdk via {@link ZcashBackendDelegate}.
 *
 * Before the backend is injected (e.g. immediately after wallet load), the account
 * falls back to displaying the BIP-44 derived transparent t-address with a zero balance.
 * Once {@link #setBackend(ZcashBackendDelegate)} is called and {@link ZcashBackendDelegate#startSync()}
 * completes, Unified Addresses and live balances are available.
 */
public class ZcashSdkWallet extends AbstractWallet<ZcashSdkTransaction, ZcashSdkAddress>
        implements Serializable {
    private static final long serialVersionUID = 1L;

    /**
     * How long to wait for a payment to be created and sent. Creating the proof can take minutes
     * on a phone, and the first Sapling payment also downloads its proving parameters.
     */
    private static final long SEND_TIMEOUT_SECONDS = 600;

    /** Fallback t-address derived from the BIP-44 HD key — available before SDK init. */
    private final ZcashSdkAddress tAddress;

    /** Live SDK backend. Injected by CoinServiceImpl; null until the service starts. */
    @Nullable private transient ZcashBackendDelegate backend;

    @Nullable private transient Wallet wallet;

    /** Payments that were sent but that the backend doesn't list yet, by transaction id. */
    private final Map<Sha256Hash, ZcashSdkTransaction> txMap = new ConcurrentHashMap<>();
    private Value balance;

    private final CopyOnWriteArrayList<ListenerRegistration> listeners = new CopyOnWriteArrayList<>();

    /** Last balance sent to listeners; used to suppress redundant onNewBalance events. */
    @Nullable private transient Value lastNotifiedBalance;

    // ---- Constructors -------------------------------------------------------

    public ZcashSdkWallet(CoinType coinType, String id) {
        super(coinType, id);
        this.balance = coinType.value(0);
        this.tAddress = new ZcashSdkAddress(coinType, "");
    }

    /**
     * Preferred constructor.  Derives the t-address from the account's root HD key
     * so the address is available immediately (even before the SDK synchronizer starts).
     */
    public ZcashSdkWallet(CoinType coinType, String id, DeterministicKey rootKey) {
        super(coinType, id);
        this.balance = coinType.value(0);
        ZcashSdkAddress fallback;
        try {
            // rootKey is the account key at m/44'/133'/0'. Derive the first external address:
            // external chain = rootKey / 0 (non-hardened), first address = / 0 (non-hardened).
            DeterministicKey externalChain = HDKeyDerivation.deriveChildKey(
                    rootKey, new ChildNumber(0, false));
            DeterministicKey firstKey = HDKeyDerivation.deriveChildKey(
                    externalChain, new ChildNumber(0, false));
            ZcashAddress za = ZcashAddress.fromHash160(coinType, firstKey.getPubKeyHash());
            fallback = new ZcashSdkAddress(coinType, za.toString());
        } catch (Exception e) {
            fallback = new ZcashSdkAddress(coinType, "");
        }
        this.tAddress = fallback;
    }

    /**
     * Deserialization constructor. Restores an account from its persisted identity
     * and previously derived t-address (the root HD key is not persisted — it is
     * only ever used once, at creation time, to derive the fallback t-address).
     */
    public ZcashSdkWallet(CoinType coinType, String id, String tAddressStr) {
        super(coinType, id);
        this.balance = coinType.value(0);
        this.tAddress = new ZcashSdkAddress(coinType, tAddressStr == null ? "" : tAddressStr);
    }

    /** The persisted fallback t-address (may be empty); stable regardless of backend state. */
    public String getFallbackTAddressString() {
        return tAddress.toString();
    }

    // ---- Backend injection --------------------------------------------------

    /**
     * Called by CoinServiceImpl once it has constructed a ZcashSdkBackendImpl.
     * Immediately starts the background sync.
     */
    public void setBackend(ZcashBackendDelegate backend) {
        this.backend = backend;
        backend.setUpdateListener(new ZcashBackendDelegate.UpdateListener() {
            @Override
            public void onBackendUpdated() {
                notifyBackendUpdated();
            }
        });
        backend.startSync();
    }

    private void notifyBackendUpdated() {
        final Value newBalance = getBalance();
        final boolean balanceChanged =
                lastNotifiedBalance == null || newBalance.compareTo(lastNotifiedBalance) != 0;
        lastNotifiedBalance = newBalance;
        final WalletConnectivityStatus connectivity = getConnectivityStatus();
        for (final ListenerRegistration reg : listeners) {
            reg.executor.execute(new Runnable() {
                @Override
                public void run() {
                    // Screens ignore onWalletChanged() unless a more specific event came first
                    reg.listener.onConnectivityStatus(connectivity);
                    if (balanceChanged) {
                        reg.listener.onNewBalance(newBalance);
                    }
                    reg.listener.onWalletChanged(ZcashSdkWallet.this);
                }
            });
        }
        // Deliberately NO wallet.saveLater() here: nothing persistable changes on
        // backend updates (balance/txs live in the SDK's own database), and during the
        // initial scan a save per update kept the wallet lock busy serializing every
        // other account's tx history — starving the UI thread into ANRs.
    }

    @Nullable
    public ZcashBackendDelegate getBackend() {
        return backend;
    }

    // ---- Address methods ----------------------------------------------------

    /**
     * Best receive address: Unified Address when the SDK is running, t-address otherwise.
     */
    @Override
    public ZcashSdkAddress getReceiveAddress() {
        if (backend != null) {
            String ua = backend.getReceiveAddress();
            if (ua != null && !ua.isEmpty()) {
                return new ZcashSdkAddress(type, ua);
            }
        }
        return tAddress;
    }

    /** Unified Address (u1…), or null until the SDK backend has derived it. */
    @Nullable
    public ZcashSdkAddress getUnifiedAddress() {
        if (backend != null) {
            String ua = backend.getReceiveAddress();
            if (ua != null && !ua.isEmpty()) return new ZcashSdkAddress(type, ua);
        }
        return null;
    }

    /** Transparent t-address: SDK-derived when available, BIP-44 fallback otherwise. */
    @Nullable
    public ZcashSdkAddress getTransparentAddress() {
        if (backend != null) {
            String ta = backend.getTransparentAddress();
            if (ta != null && !ta.isEmpty()) return new ZcashSdkAddress(type, ta);
        }
        return tAddress.toString().isEmpty() ? null : tAddress;
    }

    /** Shielded Sapling address (zs1…), or null until the SDK backend has derived it. */
    @Nullable
    public ZcashSdkAddress getShieldedAddress() {
        if (backend != null) {
            String zs = backend.getSaplingAddress();
            if (zs != null && !zs.isEmpty()) return new ZcashSdkAddress(type, zs);
        }
        return null;
    }

    /** See {@link ZcashBackendDelegate#getViewingKey()}. */
    @Nullable
    public String getViewingKey() {
        return backend != null ? backend.getViewingKey() : null;
    }

    @Override
    public ZcashSdkAddress getChangeAddress() {
        return getReceiveAddress();
    }

    @Override
    public AbstractAddress getRefundAddress(boolean isManualAddressManagement) {
        return getReceiveAddress();
    }

    @Override
    public ZcashSdkAddress getReceiveAddress(boolean isManualAddressManagement) {
        return getReceiveAddress();
    }

    @Override
    public boolean hasUsedAddresses() {
        return !tAddress.toString().isEmpty();
    }

    @Override
    public boolean canCreateNewAddresses() {
        return false;
    }

    @Override
    public List<AbstractAddress> getActiveAddresses() {
        ZcashSdkAddress addr = getReceiveAddress();
        if (addr.toString().isEmpty()) return Collections.emptyList();
        return Collections.<AbstractAddress>singletonList(addr);
    }

    @Override
    public void markAddressAsUsed(AbstractAddress addr) { }

    @Override
    public boolean isAddressMine(AbstractAddress addr) {
        if (addr == null) return false;
        String addrStr = addr.toString();
        if (tAddress.toString().equals(addrStr)) return true;
        if (backend != null) {
            String ua = backend.getReceiveAddress();
            if (ua != null && ua.equals(addrStr)) return true;
            String ta = backend.getTransparentAddress();
            if (ta != null && ta.equals(addrStr)) return true;
            String zs = backend.getSaplingAddress();
            if (zs != null && zs.equals(addrStr)) return true;
        }
        return false;
    }

    /**
     * Returns the Sapling shielded address (zs1...) once the SDK has initialised,
     * or {@code null} if the backend is not yet running.
     */
    @Nullable
    public ZcashSdkAddress getSaplingAddress() {
        if (backend != null) {
            String zs = backend.getSaplingAddress();
            if (zs != null && !zs.isEmpty()) {
                return new ZcashSdkAddress(type, zs);
            }
        }
        return null;
    }

    // ---- Balance ------------------------------------------------------------

    @Override
    public Value getBalance() {
        if (backend != null) {
            return type.value(backend.getBalanceZatoshi());
        }
        return balance;
    }

    /** The most that one payment could use right now; never more than {@link #getBalance()}. */
    public Value getSpendableBalance() {
        return backend != null ? type.value(backend.getSpendableZatoshi()) : type.value(0);
    }

    /** Coins on transparent addresses, which must be shielded before they can be spent. */
    public Value getTransparentBalance() {
        return backend != null ? type.value(backend.getTransparentZatoshi()) : type.value(0);
    }

    /**
     * Moves transparent coins to the shielded balance. Blocking.
     *
     * @return the transaction id
     */
    public String shieldTransparentFunds() throws TransactionBroadcastException {
        final ZcashBackendDelegate b = requireBackend();
        return await(new BackendCall() {
            @Override public void start(ZcashBackendDelegate.SendCallback callback) {
                b.shieldTransparentFunds(callback);
            }
        });
    }

    // ---- Connection state ---------------------------------------------------

    @Override
    public boolean isConnected() {
        return backend != null && backend.isConnected();
    }

    @Override
    public boolean isLoading() {
        return backend != null && backend.isLoading();
    }

    /** SDK block-scan progress in tenths of a percent, 0..1000. -1 when no backend is attached. */
    public int getSyncProgressTenths() {
        return backend != null ? backend.getSyncProgressTenths() : -1;
    }

    /** See {@link ZcashBackendDelegate#getBlocksLeft()}. */
    public long getBlocksLeft() {
        return backend != null ? backend.getBlocksLeft() : -1;
    }

    /** See {@link ZcashBackendDelegate#isScanFailing()}. */
    public boolean isScanFailing() {
        return backend != null && backend.isScanFailing();
    }

    /** Why the wallet isn't connected, in words for the user, or null if nothing went wrong. */
    @Nullable
    public String getConnectionProblem() {
        return backend != null && !backend.isConnected() ? backend.getLastErrorMessage() : null;
    }

    /** Whether the wallet waits for its seed, which an encrypted wallet has only after unlocking. */
    public boolean isPaused() {
        return backend == null;
    }

    /** See {@link ZcashBackendDelegate#rescanFrom(long)}. */
    public void rescanFrom(long epochSeconds) {
        if (backend == null) throw new IllegalStateException("Zcash isn't running yet.");
        backend.rescanFrom(epochSeconds);
    }

    @Override
    public void disconnect() {
        if (backend != null) {
            backend.stopSync();
        }
    }

    @Override
    public void refresh() { }

    // ---- Transactions -------------------------------------------------------

    private interface BackendCall {
        void start(ZcashBackendDelegate.SendCallback callback);
    }

    private ZcashBackendDelegate requireBackend() throws TransactionBroadcastException {
        if (backend == null) {
            throw new TransactionBroadcastException(type.getName() + " isn't running yet. Wait for it to sync.");
        }
        return backend;
    }

    /** Runs a backend call and waits for its transaction id. */
    private static String await(BackendCall call) throws TransactionBroadcastException {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> txId = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        call.start(new ZcashBackendDelegate.SendCallback() {
            @Override
            public void onSuccess(String id) {
                txId.set(id);
                latch.countDown();
            }
            @Override
            public void onError(Exception e) {
                error.set(e);
                latch.countDown();
            }
        });
        try {
            if (!latch.await(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                // It may still go out, so never suggest a retry before checking
                throw new TransactionBroadcastException("The wallet is still working on this payment. "
                        + "Check the transaction list before you send it again.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TransactionBroadcastException("Interrupted while sending. "
                    + "Check the transaction list before you send it again.");
        }
        if (error.get() != null) {
            throw new TransactionBroadcastException(error.get().getMessage());
        }
        return txId.get();
    }

    private void startSend(ZcashBackendDelegate b, AbstractTransaction tx,
                           ZcashBackendDelegate.SendCallback callback)
            throws TransactionBroadcastException {
        if (!(tx instanceof ZcashSdkTransaction)) {
            throw new TransactionBroadcastException("Expected ZcashSdkTransaction");
        }
        ZcashSdkTransaction zecTx = (ZcashSdkTransaction) tx;
        String recipient = zecTx.getToAddressStr();
        if (recipient == null || recipient.isEmpty()) {
            throw new TransactionBroadcastException("No destination address in send request");
        }
        b.sendTo(recipient, zecTx.getValueZatoshi(), null, callback);
    }

    /** Lists a sent payment until the backend reports it. */
    private void onSent(ZcashSdkTransaction request, String txId) {
        ZcashSdkTransaction sent = new ZcashSdkTransaction(type, txId, request.getValueZatoshi(),
                request.getFeeZatoshi(), System.currentTimeMillis() / 1000L, -1, false,
                request.getToAddressStr());
        txMap.put(sent.getHash(), sent);
        notifyBackendUpdated();
    }

    @Override
    public boolean broadcastTxSync(final AbstractTransaction tx) throws TransactionBroadcastException {
        final ZcashBackendDelegate b = requireBackend();
        String txId = await(new BackendCall() {
            @Override public void start(ZcashBackendDelegate.SendCallback callback) {
                try {
                    startSend(b, tx, callback);
                } catch (TransactionBroadcastException e) {
                    callback.onError(e);
                }
            }
        });
        onSent((ZcashSdkTransaction) tx, txId);
        return true;
    }

    @Override
    public void broadcastTx(final AbstractTransaction tx) throws TransactionBroadcastException {
        startSend(requireBackend(), tx, new ZcashBackendDelegate.SendCallback() {
            @Override
            public void onSuccess(String txId) {
                onSent((ZcashSdkTransaction) tx, txId);
            }
            @Override
            public void onError(Exception e) {
                for (final ListenerRegistration reg : listeners) {
                    reg.executor.execute(new Runnable() {
                        @Override public void run() {
                            reg.listener.onTransactionBroadcastFailure(ZcashSdkWallet.this, tx);
                        }
                    });
                }
            }
        });
    }

    @Override
    @Nullable
    public ZcashSdkTransaction getTransaction(String txId) {
        for (ZcashSdkTransaction tx : getTransactions().values()) {
            if (tx.getHashAsString().equals(txId)) return tx;
        }
        return null;
    }

    @Override
    public Map<Sha256Hash, ZcashSdkTransaction> getPendingTransactions() {
        Map<Sha256Hash, ZcashSdkTransaction> pending = new HashMap<>();
        for (Map.Entry<Sha256Hash, ZcashSdkTransaction> e : getTransactions().entrySet()) {
            if (e.getValue().getConfidenceType() == ConfidenceType.PENDING) {
                pending.put(e.getKey(), e.getValue());
            }
        }
        return Collections.unmodifiableMap(pending);
    }

    @Override
    public Map<Sha256Hash, ZcashSdkTransaction> getTransactions() {
        if (backend != null) {
            List<ZcashSdkTransaction> backendTxs = backend.getTransactions();
            // LinkedHashMap preserves insertion order (newest-first from backend)
            Map<Sha256Hash, ZcashSdkTransaction> result = new LinkedHashMap<>();
            Set<Sha256Hash> known = new HashSet<>();
            for (ZcashSdkTransaction tx : backendTxs) known.add(tx.getHash());
            txMap.keySet().removeAll(known);
            result.putAll(txMap);
            for (ZcashSdkTransaction tx : backendTxs) result.put(tx.getHash(), tx);
            return Collections.unmodifiableMap(result);
        }
        return Collections.unmodifiableMap(txMap);
    }

    // ---- Wallet binding -----------------------------------------------------

    @Override
    public void setWallet(Wallet w) { this.wallet = w; }

    @Override
    public Wallet getWallet() { return wallet; }

    @Override
    public void walletSaveLater() { if (wallet != null) wallet.saveLater(); }

    @Override
    public void walletSaveNow() { if (wallet != null) wallet.saveNow(); }

    // ---- Encryption (delegated to SDK; not in HD layer) ---------------------

    @Override
    public boolean isEncryptable() { return false; }

    @Override
    public boolean isEncrypted() { return false; }

    @Override
    public KeyCrypter getKeyCrypter() { return null; }

    @Override
    public void encrypt(KeyCrypter keyCrypter, KeyParameter aesKey) {
        throw new UnsupportedOperationException("ZEC wallet encryption managed by zcash-android-sdk");
    }

    @Override
    public void decrypt(KeyParameter aesKey) {
        throw new UnsupportedOperationException("ZEC wallet decryption managed by zcash-android-sdk");
    }

    // ---- Events -------------------------------------------------------------

    @Override
    public void addEventListener(WalletAccountEventListener listener) {
        addEventListener(listener, Runnable::run);
    }

    @Override
    public void addEventListener(WalletAccountEventListener listener, Executor executor) {
        listeners.add(new ListenerRegistration(listener, executor));
    }

    @Override
    public boolean removeEventListener(WalletAccountEventListener listener) {
        return ListenerRegistration.removeFromList(listener, listeners);
    }

    // ---- Keys (derived by SDK) ----------------------------------------------

    @Override
    public boolean isNew() {
        if (backend != null && !backend.getTransactions().isEmpty()) return false;
        return txMap.isEmpty();
    }

    @Override
    public byte[] getPublicKey() { return null; }

    @Override
    public void maybeInitializeAllKeys() { }

    @Override
    public String getPublicKeyMnemonic() { return null; }

    @Override
    public String getPublicKeySerialized() {
        return tAddress.toString();
    }

    @Override
    @Nullable
    public ECKey findKeyFromPubHash(byte[] pubkeyHash) {
        throw new UnsupportedOperationException("ZEC keys managed by zcash-android-sdk");
    }

    @Override
    @Nullable
    public ECKey findKeyFromPubKey(byte[] pubkey) {
        throw new UnsupportedOperationException("ZEC keys managed by zcash-android-sdk");
    }

    @Override
    @Nullable
    public RedeemData findRedeemDataFromScriptHash(byte[] scriptHash) {
        throw new UnsupportedOperationException("ZEC keys managed by zcash-android-sdk");
    }

    // ---- BlockchainConnection event callbacks (not used — SDK manages its own) ----

    @Override
    public void onConnection(BlockchainConnection connection) { }

    @Override
    public void onDisconnect() { }

    // ---- Send/Sign ----------------------------------------------------------

    /**
     * "Send all": everything that can be spent now, less the exact fee. Blocking.
     * Coins that aren't confirmed or shielded yet stay in the wallet.
     */
    @Override
    public SendRequest getEmptyWalletRequest(AbstractAddress destination)
            throws WalletAccountException {
        checkCanSpend(1);
        long amount;
        try {
            amount = backend.estimateMaxSendable(destination.toString());
        } catch (Exception e) {
            throw new WalletAccountException(e.getMessage());
        }
        return getSendToRequest(destination, type.value(amount));
    }

    @Override
    public SendRequest getSendToRequest(AbstractAddress destination, Value amount)
            throws WalletAccountException {
        if (backend == null) {
            throw new WalletAccountException(
                    type.getName() + " isn't running yet. Wait for it to sync.");
        }
        if (amount == null || amount.getValue() <= 0) {
            throw new WalletAccountException("Send amount must be greater than zero");
        }
        // This only describes the payment. It gets a transaction id once it is sent.
        return new ZcashSendRequest(type, new ZcashSdkTransaction(
                type,
                null,
                amount.getValue(),
                0,
                System.currentTimeMillis() / 1000L, // getTimestamp() convention is epoch SECONDS
                -1,                              // not yet mined
                false,                           // outgoing
                destination.toString()));
    }

    /** Fails with a message that says why when {@code amount} can't be spent now. */
    private void checkCanSpend(long amount) throws WalletAccountException {
        if (backend == null) {
            throw new WalletAccountException(type.getName() + " isn't running yet. Wait for it to sync.");
        }
        long spendable = backend.getSpendableZatoshi();
        if (amount <= spendable) return;
        long transparent = backend.getTransparentZatoshi();
        StringBuilder message = new StringBuilder("You can spend ")
                .append(type.value(spendable).toFriendlyString()).append(" now.");
        if (transparent > 0) {
            message.append(" Another ").append(type.value(transparent).toFriendlyString())
                    .append(" is on your transparent address. Choose \"Shield transparent ")
                    .append(type.getSymbol()).append("\" in the menu to make it spendable.");
        } else if (backend.getBalanceZatoshi() > spendable) {
            message.append(" The rest is waiting for confirmations, or is in another account.");
        }
        throw new WalletAccountException(message.toString());
    }

    /** Works out the exact fee, and checks the password when the payment is about to be sent. */
    @Override
    public void completeTransaction(SendRequest request) throws WalletAccountException {
        if (!(request.tx instanceof ZcashSdkTransaction)) {
            throw new WalletAccountException("Expected ZcashSdkTransaction");
        }
        ZcashSdkTransaction zecTx = (ZcashSdkTransaction) request.tx;
        if (request.signTransaction) checkPassword(request.aesKey);
        checkCanSpend(zecTx.getValueZatoshi());
        try {
            zecTx.setFeeZatoshi(
                    backend.estimateFee(zecTx.getToAddressStr(), zecTx.getValueZatoshi()));
        } catch (Exception e) {
            throw new WalletAccountException(e.getMessage());
        }
    }

    /**
     * The backend signs with a seed that is already in memory, so an encrypted wallet has to
     * check the password itself before each payment.
     */
    public void checkPassword(@Nullable KeyParameter aesKey) throws WalletAccountException {
        if (wallet == null || !wallet.isEncrypted()) return;
        if (aesKey == null) throw new KeyCrypterException("A password is required to send");
        byte[] seed;
        try {
            seed = wallet.getSeedBytes(aesKey);
        } catch (IllegalStateException | IllegalArgumentException e) {
            // A wrong key can by chance decrypt to text that isn't a recovery phrase
            throw new KeyCrypterException("Wrong password", e);
        }
        if (seed == null) throw new WalletAccountException("This wallet has no recovery phrase");
        Arrays.fill(seed, (byte) 0);
    }

    @Override
    public void signTransaction(SendRequest request) {
        // Signing is performed internally by the SDK during sendTo(); intentional no-op here.
    }

    @Override
    public void signMessage(SignedMessage msg, @Nullable KeyParameter aesKey) {
        throw new UnsupportedOperationException("ZEC message signing not yet implemented");
    }

    @Override
    public void verifyMessage(SignedMessage msg) {
        throw new UnsupportedOperationException("ZEC message verification not yet implemented");
    }

    // ---- Helper -------------------------------------------------------------

    private static class ListenerRegistration {
        final WalletAccountEventListener listener;
        final Executor executor;

        ListenerRegistration(WalletAccountEventListener listener, Executor executor) {
            this.listener = listener;
            this.executor = executor;
        }

        static boolean removeFromList(WalletAccountEventListener listener,
                                      List<ListenerRegistration> list) {
            for (ListenerRegistration reg : list) {
                if (reg.listener == listener) {
                    list.remove(reg);
                    return true;
                }
            }
            return false;
        }
    }

    // ---- Helper: typed SendRequest subclass ---------------------------------

    /** Concrete SendRequest subclass for Zcash, allowing access to the protected constructor. */
    public static final class ZcashSendRequest extends SendRequest<ZcashSdkTransaction> {
        private ZcashSendRequest(CoinType type, ZcashSdkTransaction tx) {
            super(type);
            this.tx = tx;
        }
    }
}
