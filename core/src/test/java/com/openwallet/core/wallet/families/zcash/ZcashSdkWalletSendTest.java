package com.openwallet.core.wallet.families.zcash;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.ZcashMain;
import com.openwallet.core.exceptions.TransactionBroadcastException;
import com.openwallet.core.wallet.AbstractAddress;
import com.openwallet.core.wallet.SendRequest;
import com.openwallet.core.wallet.Wallet;

import org.bitcoinj.core.TransactionConfidence.ConfidenceType;
import org.bitcoinj.crypto.KeyCrypterException;
import org.bitcoinj.crypto.KeyCrypterScrypt;
import org.junit.Before;
import org.junit.Test;
import org.spongycastle.crypto.params.KeyParameter;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ZcashSdkWalletSendTest {
    private final CoinType type = ZcashMain.get();
    private ZcashSdkWallet account;
    private FakeZcashBackend backend;
    private AbstractAddress destination;

    @Before
    public void setUp() throws Exception {
        account = new ZcashSdkWallet(type, "zcash.main:0");
        backend = new FakeZcashBackend();
        backend.balanceZatoshi = 100_000L;
        account.setBackend(backend);
        destination = type.newAddress("t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi");
    }

    private SendRequest prepare() throws Exception {
        SendRequest req = account.getSendToRequest(destination, type.value(50_000L));
        req.signTransaction = false;
        account.completeTransaction(req);
        return req;
    }

    @Test
    public void preparingAPaymentListsNothing() throws Exception {
        prepare();
        assertTrue(account.getTransactions().isEmpty());
        assertTrue(account.getPendingTransactions().isEmpty());
        assertTrue(account.isNew());
    }

    @Test
    public void sentPaymentIsListedOnceUnderItsRealId() throws Exception {
        assertTrue(account.broadcastTxSync(prepare().tx));
        assertEquals(1, backend.sends);
        ZcashSdkTransaction sent = account.getTransaction(FakeZcashBackend.TX_ID);
        assertNotNull(sent);
        assertEquals(ConfidenceType.PENDING, sent.getConfidenceType());
        assertEquals(type.value(-52_000L), sent.getValue(account));

        // Then the backend reports it as mined
        backend.transactions.add(new ZcashSdkTransaction(type, FakeZcashBackend.TX_ID, 50_000L,
                2_000L, 1L, 3_700_000, false, null));
        assertEquals(1, account.getTransactions().size());
        assertTrue(account.getPendingTransactions().isEmpty());
        assertEquals(ConfidenceType.BUILDING,
                account.getTransaction(FakeZcashBackend.TX_ID).getConfidenceType());
    }

    @Test
    public void failedPaymentIsReportedAndNotListed() throws Exception {
        backend.sendError = new Exception("The server refused the payment");
        SendRequest req = prepare();
        try {
            account.broadcastTxSync(req.tx);
            fail("Should fail");
        } catch (TransactionBroadcastException e) {
            assertEquals("The server refused the payment", e.getMessage());
        }
        assertTrue(account.getTransactions().isEmpty());
    }

    @Test
    public void findsBackendTransactionsById() {
        String id = FakeZcashBackend.TX_ID.replace('a', 'b');
        backend.transactions.add(
                new ZcashSdkTransaction(type, id, 1_000L, 0L, 1L, 3_700_000, true, null));
        assertNotNull(account.getTransaction(id));
        assertNull(account.getTransaction(FakeZcashBackend.TX_ID));
    }

    @Test
    public void shieldingReturnsTheTransactionId() throws Exception {
        assertEquals(64, account.shieldTransparentFunds().length());
        backend.sendError = new Exception("Nothing to shield");
        try {
            account.shieldTransparentFunds();
            fail("Should fail");
        } catch (TransactionBroadcastException e) {
            assertEquals("Nothing to shield", e.getMessage());
        }
    }

    @Test
    public void encryptedWalletChecksThePasswordBeforeSending() throws Exception {
        Wallet wallet = new Wallet(Arrays.asList(
                "abandon", "abandon", "abandon", "abandon", "abandon", "abandon",
                "abandon", "abandon", "abandon", "abandon", "abandon", "about"));
        wallet.createAccounts(Collections.singletonList(type), false, null);
        ZcashSdkWallet zec = (ZcashSdkWallet) wallet.getAccounts(type).get(0);
        zec.setBackend(backend);
        KeyCrypterScrypt crypter = new KeyCrypterScrypt();
        KeyParameter right = crypter.deriveKey("right");
        wallet.encrypt(crypter, right);

        SendRequest req = zec.getSendToRequest(destination, type.value(50_000L));
        for (KeyParameter wrong : new KeyParameter[] { null, crypter.deriveKey("wrong") }) {
            req.aesKey = wrong;
            try {
                zec.completeAndSignTx(req);
                fail("Should ask for the right password");
            } catch (KeyCrypterException expected) { }
        }
        // Some wrong keys decrypt the recovery phrase to other text by chance
        java.util.Random random = new java.util.Random(1);
        for (int i = 0; i < 3000; i++) {
            byte[] key = new byte[32];
            random.nextBytes(key);
            try {
                wallet.getSeedBytes(new KeyParameter(key));
                fail("Should reject every wrong key");
            } catch (KeyCrypterException expected) { }
        }
        req.aesKey = right;
        zec.completeAndSignTx(req);
    }
}
