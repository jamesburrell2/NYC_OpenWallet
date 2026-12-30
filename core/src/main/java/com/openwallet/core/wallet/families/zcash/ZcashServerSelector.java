package com.openwallet.core.wallet.families.zcash;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Chooses which lightwalletd servers are fit to use from what each one reported. */
public final class ZcashServerSelector {
    /** About eight minutes of blocks. Servers further behind the best one are stuck or syncing. */
    static final long MAX_BLOCKS_BEHIND = 20;

    private ZcashServerSelector() { }

    /** What one server reported. {@code server} is whatever the caller uses to identify it. */
    public static final class Report<T> {
        final T server;
        final boolean mainnet;
        public final long height;

        public Report(T server, boolean mainnet, long height) {
            this.server = server;
            this.mainnet = mainnet;
            this.height = height;
        }
    }

    /** Returns the usable servers in their original order; empty if there is none. */
    public static <T> List<T> usable(Collection<Report<T>> reports) {
        long best = 0;
        for (Report<T> r : reports) {
            if (r.mainnet) best = Math.max(best, r.height);
        }
        List<T> result = new ArrayList<>();
        for (Report<T> r : reports) {
            if (r.mainnet && r.height > 0 && best - r.height <= MAX_BLOCKS_BEHIND) {
                result.add(r.server);
            }
        }
        return result;
    }
}
