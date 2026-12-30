package com.openwallet.core.wallet.families.zcash;

import java.util.List;

import javax.annotation.Nullable;

/**
 * Bridge interface between the Android-only zcash-android-sdk (wallet module)
 * and the pure-Java core module.
 *
 * Implementations live in the wallet module (ZcashSdkBackendImpl.kt) and are
 * injected into ZcashSdkWallet instances by CoinServiceImpl after the wallet loads.
 */
public interface ZcashBackendDelegate {

    // ---- Lifecycle ----------------------------------------------------------

    /**
     * Start the lightwalletd gRPC synchronizer in a background coroutine.
     * Must be called from a Context-owning component (Service or Activity).
     * Safe to call multiple times; a no-op if already running.
     */
    void startSync();

    /**
     * Stop the synchronizer and release resources. The instance may be restarted
     * via {@link #startSync()} after this call.
     */
    void stopSync();

    // ---- Addresses ----------------------------------------------------------

    /**
     * Returns the best receive address for this account:
     *  - Transparent address (s1...) for Ycash
     *  - Unified Address (u1...) if SDK is initialized and Orchard is supported
     *  - Transparent t-address (t1...) otherwise
     * May return null if not yet initialized.
     */
    String getReceiveAddress();

    /**
     * Returns the transparent t-address for this account.
     * May return null if not yet initialized.
     */
    String getTransparentAddress();

    /**
     * Returns the Sapling shielded address (zs1... or ys1...) for this account.
     * May return null if not yet initialized.
     */
    @Nullable String getSaplingAddress();

    /**
     * The first account's unified full viewing key, or null if it isn't known yet or the coin has
     * no standard format for it. It shows all payments, so never log it.
     */
    @Nullable default String getViewingKey() {
        return null;
    }

    // ---- Balance ------------------------------------------------------------

    /**
     * Total balance in zatoshi (1 ZEC = 1e8 zatoshi) over all pools and accounts, including
     * coins that can't be spent yet.
     */
    long getBalanceZatoshi();

    /**
     * The most that one payment could use right now, before its fee. A payment spends the
     * confirmed shielded coins of a single account.
     */
    long getSpendableZatoshi();

    /**
     * Coins on transparent addresses that can be shielded. Zcash must be shielded before it can be
     * spent; Ycash can also be spent as it is.
     */
    long getTransparentZatoshi();

    // ---- Status -------------------------------------------------------------

    /**
     * True once the synchronizer has completed at least one full scan and is connected.
     */
    boolean isConnected();

    /**
     * True while the synchronizer is still performing initial block download.
     */
    boolean isLoading();

    /**
     * Sync progress in tenths of a percent: 0 before sync starts, 1000 when fully synced.
     */
    int getSyncProgressTenths();

    /** How many blocks are still to be scanned, or -1 if that isn't known. */
    default long getBlocksLeft() {
        return -1;
    }

    /** Whether the scan keeps failing without getting any further. It is still tried again. */
    default boolean isScanFailing() {
        return false;
    }

    /**
     * Forgets what was scanned and scans again from {@code epochSeconds}. Coins received before
     * then won't be found until a scan starts earlier. Keys and funds aren't affected.
     *
     * @throws IllegalStateException if a payment is still on its way, with a message for the user
     */
    default void rescanFrom(long epochSeconds) {
        throw new UnsupportedOperationException();
    }

    /**
     * Human-readable description of the last fatal sync error, or null if healthy.
     * Cleared on the next successful connection.
     */
    @Nullable String getLastErrorMessage();

    // ---- Transactions -------------------------------------------------------

    /**
     * Returns the confirmed + pending transaction history for this account, newest first.
     * Returns an empty list if the synchronizer is not yet initialized.
     */
    List<ZcashSdkTransaction> getTransactions();

    // ---- Update notifications ------------------------------------------------

    /** Fired by the backend whenever balance, transactions, or connection state change. */
    interface UpdateListener {
        void onBackendUpdated();
    }

    /**
     * Registers the single listener notified on backend data changes.
     * Pass null to clear. Called by ZcashSdkWallet.setBackend().
     */
    void setUpdateListener(@Nullable UpdateListener listener);

    // ---- Sending ------------------------------------------------------------

    /**
     * Plans a payment and returns its exact fee in zatoshi. Blocking; nothing is sent.
     *
     * @throws Exception if the payment can't be made, with a message for the user
     */
    long estimateFee(String recipient, long zatoshi) throws Exception;

    /**
     * Returns the largest amount in zatoshi that can be paid to {@code recipient} after the fee.
     * Blocking; nothing is sent.
     *
     * @throws Exception if nothing can be sent, with a message for the user
     */
    long estimateMaxSendable(String recipient) throws Exception;

    /**
     * Moves the coins on this wallet's transparent addresses to its own shielded balance, where
     * they can be spent. This is an on-chain transaction and costs the network fee.
     */
    void shieldTransparentFunds(SendCallback callback);

    /**
     * Callback interface for async ZEC sends.
     */
    interface SendCallback {
        /**
         * Called on success. {@code txId} is the 64-char hex transaction ID.
         */
        void onSuccess(String txId);

        /**
         * Called if the send fails for any reason, with a message for the user.
         */
        void onError(Exception e);
    }

    /**
     * Asynchronously send ZEC to {@code recipient}.
     *
     * @param recipient  Destination address — t-addr, z-addr, or Unified Address.
     * @param zatoshi    Amount in zatoshi (1 ZEC = 100_000_000 zatoshi).
     * @param memo       Optional memo string (≤512 bytes, shielded sends only). Pass null to omit.
     * @param callback   Called on the IO thread when the send succeeds or fails.
     */
    void sendTo(String recipient, long zatoshi, @Nullable String memo, SendCallback callback);
}
