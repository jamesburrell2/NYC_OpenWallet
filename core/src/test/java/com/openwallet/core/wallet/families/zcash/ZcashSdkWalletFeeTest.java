package com.openwallet.core.wallet.families.zcash;

import com.openwallet.core.coins.CoinType;
import com.openwallet.core.coins.ZcashMain;
import com.openwallet.core.wallet.AbstractAddress;
import com.openwallet.core.wallet.SendRequest;
import com.openwallet.core.wallet.WalletAccount.WalletAccountException;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Note: {@code ZcashMain.get()} is a process-wide singleton; tests in this class must not mutate its state. */
public class ZcashSdkWalletFeeTest {
    private final CoinType type = ZcashMain.get();
    private ZcashSdkWallet wallet;
    private FakeZcashBackend backend;
    private AbstractAddress destination;

    @Before
    public void setUp() throws Exception {
        wallet = new ZcashSdkWallet(type, "zcash.main:0");
        backend = new FakeZcashBackend();
        wallet.setBackend(backend);
        destination = type.newAddress("t1duiEGg7b39nfQee3XaTY4f5McqfyJKhBi");
    }

    @Test
    public void sendAllLeavesOnlyTheExactFee() throws Exception {
        backend.balanceZatoshi = 1_000_000L;
        SendRequest req = wallet.getEmptyWalletRequest(destination);
        wallet.completeTransaction(req);
        assertEquals(998_000L, ((ZcashSdkTransaction) req.tx).getValueZatoshi());
        assertEquals(type.value(2_000L), req.tx.getFee());
        assertEquals(type.value(-1_000_000L), req.tx.getValue(wallet));
    }

    @Test(expected = WalletAccountException.class)
    public void sendAllRejectsBalanceThatOnlyCoversTheFee() throws Exception {
        backend.balanceZatoshi = 2_000L;
        wallet.getEmptyWalletRequest(destination);
    }

    @Test
    public void completeUsesTheFeeFromTheBackend() throws Exception {
        backend.balanceZatoshi = 100_000L;
        backend.feeZatoshi = 7_000L;
        SendRequest req = wallet.getSendToRequest(destination, type.value(93_000L));
        wallet.completeTransaction(req); // exact boundary
        assertEquals(type.value(7_000L), req.tx.getFee());
    }

    @Test(expected = WalletAccountException.class)
    public void completeRejectsAmountPlusFeeOverBalance() throws Exception {
        backend.balanceZatoshi = 100_000L;
        wallet.completeTransaction(wallet.getSendToRequest(destination, type.value(98_001L)));
    }

    @Test
    public void transparentCoinsAreNotTreatedAsSpendable() throws Exception {
        backend.balanceZatoshi = 100_000L;
        backend.spendableZatoshi = 10_000L;
        backend.transparentZatoshi = 90_000L;
        try {
            wallet.completeTransaction(wallet.getSendToRequest(destination, type.value(50_000L)));
            fail("Should be rejected");
        } catch (WalletAccountException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("transparent address"));
        }
    }

    @Test
    public void backendProblemReachesTheUser() throws Exception {
        backend.balanceZatoshi = 100_000L;
        backend.planError = new Exception("Can't pay this address");
        try {
            wallet.completeTransaction(wallet.getSendToRequest(destination, type.value(50_000L)));
            fail("Should be rejected");
        } catch (WalletAccountException e) {
            assertEquals("Can't pay this address", e.getMessage());
        }
    }
}
