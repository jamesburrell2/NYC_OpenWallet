package com.openwallet.core.wallet.families.zcash;

import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/** Minimal scriptable ZcashBackendDelegate for core-module unit tests. */
public class FakeZcashBackend implements ZcashBackendDelegate {
    public long balanceZatoshi = 0L;
    /** Defaults to the whole balance. */
    public Long spendableZatoshi;
    public long transparentZatoshi = 0L;
    public long feeZatoshi = 2_000L;
    public Exception planError;
    public Exception sendError;
    public int sends;
    public boolean connected = true;
    public List<ZcashSdkTransaction> transactions = new ArrayList<>();
    public String lastRecipient;
    public long lastZatoshi;
    public String lastError;

    @Nullable private UpdateListener updateListener;

    @Override
    public void setUpdateListener(@Nullable UpdateListener listener) {
        this.updateListener = listener;
    }

    /** Test hook: simulate the SDK pushing new data. */
    public void fireUpdate() {
        if (updateListener != null) updateListener.onBackendUpdated();
    }

    @Override public void startSync() { }
    @Override public void stopSync() { }
    @Override public String getReceiveAddress() { return "u1" + fill(100); }
    @Override public String getTransparentAddress() { return "t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi"; }
    @Nullable @Override public String getSaplingAddress() { return "zs1" + fill(75); }
    @Override public long getBalanceZatoshi() { return balanceZatoshi; }
    @Override public long getSpendableZatoshi() {
        return spendableZatoshi != null ? spendableZatoshi : balanceZatoshi;
    }
    @Override public long getTransparentZatoshi() { return transparentZatoshi; }

    @Override
    public long estimateFee(String recipient, long zatoshi) throws Exception {
        if (planError != null) throw planError;
        if (zatoshi + feeZatoshi > getSpendableZatoshi()) throw new Exception("Not enough ZEC");
        return feeZatoshi;
    }

    @Override
    public long estimateMaxSendable(String recipient) throws Exception {
        if (getSpendableZatoshi() <= feeZatoshi) throw new Exception("Not enough ZEC");
        return getSpendableZatoshi() - feeZatoshi;
    }

    @Override
    public void shieldTransparentFunds(SendCallback cb) {
        if (sendError != null) cb.onError(sendError); else cb.onSuccess(fill(64).replace('q', 'c'));
    }
    @Override public boolean isConnected() { return connected; }
    @Override public boolean isLoading() { return false; }
    @Override public int getSyncProgressTenths() { return 1000; }
    @Override public List<ZcashSdkTransaction> getTransactions() { return transactions; }

    @Nullable @Override
    public String getLastErrorMessage() { return lastError; }

    @Override
    public void sendTo(String recipient, long zatoshi, @Nullable String memo, SendCallback cb) {
        lastRecipient = recipient;
        lastZatoshi = zatoshi;
        sends++;
        if (sendError != null) cb.onError(sendError); else cb.onSuccess(TX_ID);
    }

    public static final String TX_ID = fill(64).replace('q', 'a');

    private static String fill(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append('q');
        return b.toString();
    }
}
