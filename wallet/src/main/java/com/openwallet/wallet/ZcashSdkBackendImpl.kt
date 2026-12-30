package com.openwallet.wallet

import android.content.Context
import android.os.SystemClock
import android.util.Log
import cash.z.ecc.android.sdk.CloseableSynchronizer
import cash.z.ecc.android.sdk.SdkSynchronizer
import cash.z.ecc.android.sdk.Synchronizer
import cash.z.ecc.android.sdk.WalletInitMode
import cash.z.ecc.android.sdk.exception.InitializeException
import cash.z.ecc.android.sdk.model.Account
import cash.z.ecc.android.sdk.model.AccountBalance
import cash.z.ecc.android.sdk.model.AccountCreateSetup
import cash.z.ecc.android.sdk.model.AccountImportSetup
import cash.z.ecc.android.sdk.model.AccountPurpose
import cash.z.ecc.android.sdk.model.BlockHeight
import cash.z.ecc.android.sdk.model.FirstClassByteArray
import cash.z.ecc.android.sdk.model.Proposal
import cash.z.ecc.android.sdk.model.TransactionOverview
import cash.z.ecc.android.sdk.model.TransactionState
import cash.z.ecc.android.sdk.model.TransactionSubmitResult
import cash.z.ecc.android.sdk.model.Zatoshi
import cash.z.ecc.android.sdk.model.ZcashNetwork
import cash.z.ecc.android.sdk.model.Zip32AccountIndex
import cash.z.ecc.android.sdk.tool.DerivationTool
import co.electriccoin.lightwallet.client.LightWalletClient
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.Response
import com.openwallet.core.coins.CoinType
import com.openwallet.core.coins.YcashMain
import com.openwallet.core.coins.ZcashMain
import com.openwallet.core.wallet.families.zcash.ZcashBackendDelegate
import com.openwallet.core.wallet.families.zcash.ZcashSdkTransaction
import com.openwallet.core.wallet.families.zcash.ZcashServerSelector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.bitcoinj.core.TransactionConfidence.ConfidenceType
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the Zcash SDK for one wallet seed on Zcash or Ycash: keeps it connected to a working lightwalletd server,
 * finds the seed's accounts, and plans, creates and sends payments.
 *
 * Logs never contain addresses, amounts, transaction ids or keys.
 */
class ZcashSdkBackendImpl(
    private val context: Context,
    private val seedBytes: ByteArray,
    private val servers: List<HostPort>,
    private val seedCreationTimeSeconds: Long = 0L,
    private val chain: Chain = Chain.ZCASH,
) : ZcashBackendDelegate {

    /** A single lightwalletd endpoint to try (host, port). */
    data class HostPort(val host: String, val port: Int)

    /** What differs between the networks. */
    enum class Chain(
        val network: ZcashNetwork,
        val coin: CoinType,
        val alias: String,
        val prefs: String,
        /** The first block that can hold coins of a wallet seed. */
        val firstHeight: Long,
        /** Blocks take 75 instead of 150 seconds since this one. */
        val blossomHeight: Long,
    ) {
        ZCASH(ZcashNetwork.Mainnet, ZcashMain.get(), "openwallet_zec", "zec_sdk_prefs",
            419_200L, 653_600L),

        /** Its keys have a path of their own, so they can't have been used before it split off. */
        YCASH(ZcashNetwork.Ycash, YcashMain.get(), "openwallet_yec", "yec_sdk_prefs",
            570_000L, 1_100_000L);

        val title: String get() = coin.name
        val symbol: String get() = coin.symbol
    }

    /** Thrown when the on-disk SDK database can't be prepared for the current seed. */
    private class SeedDatabaseException(message: String) : Exception(message)

    /** A problem that is described in words for the user. */
    private class UserException(message: String) : Exception(message)

    private class Plan(val account: Account, val proposal: Proposal)

    companion object {
        private const val TAG = "ZcashSdkBackend"
        private const val KEY_INITIALIZED = "wallet_initialized"
        private const val KEY_SEED_FP = "seed_fingerprint"
        private const val KEY_BIRTHDAY = "birthday_height"
        /** The scan start that the user chose, in epoch seconds. Outlives the databases. */
        private const val KEY_SCAN_START = "scan_start_seconds"
        private const val ONE_DAY_SECONDS = 86_400L

        /**
         * Raised when existing databases must be rebuilt from the chain. SDK 2.2.7 didn't know the
         * network upgrades after NU6 or the Ironwood pool, so blocks it scanned since then may be
         * missing coins. Everything in the database comes from the chain and the seed.
         */
        private const val KEY_SCAN_GENERATION = "scan_generation"
        private const val SCAN_GENERATION = 5

        // Accounts to look for: each one is a separate ZIP 32 / BIP 44 account of the same seed.
        // The SDK itself finds the used transparent addresses inside each account.
        private const val KEY_ACCOUNT_COUNT = "zec_account_count"
        private const val INITIAL_ACCOUNTS = 3       // always scan at least this many
        private const val MAX_ACCOUNTS = 20          // hard cap (safety bound on discovery)

        /** Prefix; ends with the account's index. Holds "address:height" for each checked address. */
        private const val KEY_HISTORY_CHECKED = "transparent_history_"

        /** Prefix; ends with a height. The time of a block that the SDK didn't scan. */
        private const val KEY_BLOCK_TIME = "block_time_"
        private const val BLOCK_TIME_TIMEOUT = 15_000L
        private const val BLOCKS_LEFT_INTERVAL = 5_000L

        /** Most failures, such as one while the scan restarts, are over before this. */
        private const val SHOW_FAILURE_AFTER = 60_000L

        /** Servers asked at once. Asking all of them would show this device to more operators. */
        private const val PROBE_BATCH = 3
        private val PROBE_TIMEOUT = 10.seconds
        private val DISCONNECTED_LIMIT = 60.seconds
        private val MIN_RETRY = 10.seconds
        private val MAX_RETRY = 300.seconds
        private val PLAN_TIMEOUT = 60.seconds

        /** ZIP 317 fee floor since ZIP 2009: two actions at 1,000 zatoshi. */
        private const val MIN_FEE = 2_000L
        private const val MAX_FEE_GUESS = 2_048_000L
        private const val SHIELDING_THRESHOLD = 10_000L

        /** Depth beyond which another confirmation isn't worth redrawing the list for. */
        private const val SHOWN_DEPTH = 10

        private const val CHECK_FIRST =
            "Check the transaction list before you send it again, because it may still go out."
    }

    private val notRunning = "${chain.title} isn't running yet. Wait for it to sync."
    private val notEnough = "There isn't enough spendable ${chain.symbol} for this amount and its fee."

    // Final safety net: an uncaught exception in ANY coroutine launched on this scope
    // would otherwise reach the thread's default handler and crash the whole app. The
    // Zcash SDK sync flows can throw transiently (DB/network/closed synchronizer), so
    // degrade to a logged, user-visible error instead of a crash. (No PII: class name only.)
    private val crashGuard = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        Log.e(TAG, "Uncaught ${chain.symbol} sync coroutine error: ${throwable.javaClass.simpleName}")
        fail("${chain.symbol} sync error: ${throwable.javaClass.simpleName}")
    }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob() + crashGuard)
    private var syncJob: Job? = null
    @Volatile private var stopJob: Job? = null
    private val sendLock = Mutex()

    @Volatile private var synchronizer: CloseableSynchronizer? = null
    @Volatile private var cachedAddress: String? = null
    @Volatile private var cachedTAddress: String? = null
    @Volatile private var cachedSaplingAddress: String? = null
    @Volatile private var cachedViewingKey: String? = null
    @Volatile private var cachedBalance: Long = 0L
    @Volatile private var cachedSpendable: Long = 0L
    @Volatile private var cachedTransparent: Long = 0L
    @Volatile private var cachedTransactions: List<ZcashSdkTransaction> = emptyList()
    /** Transactions that aren't in a block yet, as far as their bytes are known. */
    @Volatile var unmined: List<ByteArray> = emptyList()
        private set
    @Volatile private var connected: Boolean = false
    @Volatile private var loading: Boolean = false
    @Volatile private var syncProgressTenths: Int = 0
    @Volatile private var blocksLeft: Long = -1L
    /** When scanning first failed without getting any further since, or 0. */
    @Volatile private var failingSince: Long = 0L
    @Volatile private var updateListener: ZcashBackendDelegate.UpdateListener? = null
    @Volatile private var lastError: String? = null

    /** When this session first saw a transaction that has no block time yet, by id. */
    private val firstSeen = ConcurrentHashMap<String, Long>()

    override fun getLastErrorMessage(): String? = lastError

    override fun setUpdateListener(listener: ZcashBackendDelegate.UpdateListener?) {
        updateListener = listener
    }

    private fun notifyUpdated() {
        runCatching { updateListener?.onBackendUpdated() }
            .onFailure { Log.w(TAG, "Update listener threw: ${it.javaClass.simpleName}") }
    }

    private fun fail(message: String) {
        lastError = message.take(200)
        connected = false
        loading = false
        notifyUpdated()
    }

    private fun prefs() = context.getSharedPreferences(chain.prefs, Context.MODE_PRIVATE)

    private fun seedFingerprint(): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(seedBytes)
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    // ---- Sync ---------------------------------------------------------------

    // Non-blocking: invoked from the service main thread; all work runs on Dispatchers.IO.
    override fun startSync() {
        if (syncJob?.isActive == true) return
        syncJob = scope.launch {
            stopJob?.join() // wait for any in-flight teardown before re-creating the synchronizer
            loading = true
            if (servers.isEmpty()) {
                // Should be unreachable: Constants.DEFAULT_COINS_SERVERS always lists ZEC servers.
                fail("No ${chain.title} servers configured")
                return@launch
            }
            stayConnected()
        }
    }

    /** Runs the synchronizer on a working server and moves to another one when it goes away. */
    private suspend fun stayConnected() = coroutineScope {
        var skip = 0
        var retry = MIN_RETRY
        while (isActive) {
            val usable = findServers()
            if (usable.isEmpty()) {
                fail("Unable to reach any ${chain.title} server")
            } else {
                val server = usable[skip % usable.size]
                try {
                    val sync = openSynchronizer(server)
                    try {
                        synchronizer = sync
                        lastError = null
                        retry = MIN_RETRY
                        Log.i(TAG, "Syncing with ${server.host}")
                        runUntilDisconnected(sync, server)
                        Log.w(TAG, "Lost ${server.host}")
                    } finally {
                        synchronizer = null
                        connected = false
                        runCatching { sync.close() }
                    }
                    notifyUpdated()
                } catch (e: CancellationException) {
                    throw e // never swallow coroutine cancellation
                } catch (e: SeedDatabaseException) {
                    fail(e.message ?: "${chain.title} database error")
                    return@coroutineScope // another server can't fix this
                } catch (t: Throwable) {
                    // Throwable, not Exception: dependency/linkage Errors (e.g. a library
                    // version conflict) must degrade to "connection failed", not kill the app.
                    Log.e(TAG, "${chain.symbol} failed on ${server.host}: ${t.javaClass.simpleName}")
                    fail("${chain.title} error: ${t.javaClass.simpleName}")
                }
                skip++
            }
            delay(retry)
            retry = minOf(retry * 2, MAX_RETRY)
        }
    }

    /** Asks the servers, a few at a time, until some are found that follow the network. */
    private suspend fun findServers(): List<HostPort> {
        val reports = mutableListOf<ZcashServerSelector.Report<HostPort>>()
        // A server behind the SDK's bundled checkpoint is stuck, even if it's the only one
        runCatching { BlockHeight.ofLatestCheckpoint(context, chain.network).value }
            .getOrNull()?.let { checkpoint ->
                for (batch in servers.chunked(PROBE_BATCH)) {
                    reports += coroutineScope { batch.map { async { probe(it) } }.awaitAll() }
                        .filterNotNull()
                    val usable = ZcashServerSelector.usable(reports.filter { it.height >= checkpoint })
                    if (usable.isNotEmpty()) return usable
                }
            }
        return emptyList()
    }

    private suspend fun probe(server: HostPort): ZcashServerSelector.Report<HostPort>? {
        var client: LightWalletClient? = null
        return try {
            client = LightWalletClient.new(
                context, LightWalletEndpoint(server.host, server.port, isSecure = true))
            when (val r = withTimeoutOrNull(PROBE_TIMEOUT) { client.getServerInfo() }) {
                is Response.Success -> ZcashServerSelector.Report(
                    server,
                    r.result.matchingNetwork(chain.network.networkName),
                    r.result.blockHeightUnsafe.value,
                )
                else -> null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "Probe of ${server.host} failed: ${t.javaClass.simpleName}")
            null
        } finally {
            runCatching { client?.dispose() }
        }
    }

    private suspend fun openSynchronizer(server: HostPort): CloseableSynchronizer {
        val stored = prefs()
        val storedFp = stored.getString(KEY_SEED_FP, null)
        val otherSeed = storedFp != null && storedFp != seedFingerprint()
        val outdated = stored.getBoolean(KEY_INITIALIZED, false) &&
                stored.getInt(KEY_SCAN_GENERATION, 0) != SCAN_GENERATION
        if (otherSeed || outdated) {
            Log.i(TAG, if (otherSeed) "Seed changed; erasing ${chain.symbol} database"
                else "${chain.symbol} database to be rebuilt from the chain")
            eraseDatabase()
            if (otherSeed) prefs().edit().remove(KEY_SCAN_START).commit()
        }
        val sync = try {
            newSynchronizer(server)
        } catch (e: InitializeException) {
            if (!prefs().getBoolean(KEY_INITIALIZED, false)) throw e
            Log.w(TAG, "${chain.symbol} database unusable (${e.javaClass.simpleName}); rebuilding from the chain")
            eraseDatabase()
            newSynchronizer(server)
        }
        try {
            val account = sortedAccounts(sync).firstOrNull()
                ?: throw SeedDatabaseException("The ${chain.title} database has no account")
            cachedAddress = sync.getUnifiedAddress(account)
            cachedTAddress = sync.getTransparentAddress(account)
            cachedSaplingAddress = runCatching { sync.getSaplingAddress(account) }.getOrNull()
            cachedViewingKey = account.ufvk
            // Address availability is user-visible state (receive screen enables the
            // Unified/Shielded tabs from it) — don't wait for the first balance emission.
            notifyUpdated()
            importAccounts(sync)
        } catch (t: Throwable) {
            runCatching { sync.close() }
            throw t
        }
        return sync
    }

    private suspend fun eraseDatabase() {
        val erased = runCatching {
            Synchronizer.erase(appContext = context, network = chain.network, alias = chain.alias)
        }.onFailure {
            if (it is CancellationException) throw it
            Log.e(TAG, "Failed to erase ${chain.symbol} database: ${it.javaClass.simpleName}")
        }.isSuccess
        if (!erased) {
            // Fail closed: initializing over a stale DB for a different seed
            // risks a corrupted balance/tx view. Retry on the next startSync().
            throw SeedDatabaseException("Failed to erase the old ${chain.title} database")
        }
        val scanStart = prefs().getLong(KEY_SCAN_START, 0L)
        prefs().edit().clear().putLong(KEY_SCAN_START, scanStart).commit()
        cachedBalance = 0L
        cachedSpendable = 0L
        cachedTransparent = 0L
        cachedTransactions = emptyList()
        unmined = emptyList()
    }

    private suspend fun newSynchronizer(server: HostPort): CloseableSynchronizer {
        val stored = prefs()
        val alreadyInitialized = stored.getBoolean(KEY_INITIALIZED, false)
        // creation time 0 = restored/unknown age; recent (<1 day) = genuinely new wallet
        // >1 day old and never seen by the SDK: an existing wallet adding ZEC, not a fresh one
        val ageSeconds = System.currentTimeMillis() / 1000L - seedCreationTimeSeconds
        val isNew = seedCreationTimeSeconds > 0L && ageSeconds in 0..ONE_DAY_SECONDS &&
                stored.getLong(KEY_SCAN_START, 0L) == 0L
        val initMode = when {
            alreadyInitialized -> WalletInitMode.ExistingWallet
            isNew -> WalletInitMode.NewWallet
            else -> WalletInitMode.RestoreWallet
        }
        val birthday = if (alreadyInitialized) storedBirthday() else estimateBirthday(isNew)
        val sync = Synchronizer.new(
            alias = chain.alias,
            birthday = birthday,
            context = context,
            lightWalletEndpoint = LightWalletEndpoint(server.host, server.port, isSecure = true),
            setup = AccountCreateSetup(
                accountName = "OpenWallet ${chain.symbol}",
                keySource = null,
                seed = FirstClassByteArray(seedBytes),
            ),
            walletInitMode = initMode,
            zcashNetwork = chain.network,
            isTorEnabled = false,
            isExchangeRateEnabled = false,
        )
        if (!alreadyInitialized) {
            stored.edit()
                .putBoolean(KEY_INITIALIZED, true)
                .putString(KEY_SEED_FP, seedFingerprint())
                .putInt(KEY_SCAN_GENERATION, SCAN_GENERATION)
                .putLong(KEY_BIRTHDAY, birthday.value)
                .commit()
        }
        return sync
    }

    private fun storedBirthday(): BlockHeight {
        val floor = BlockHeight.new(chain.firstHeight)
        return BlockHeight.new(maxOf(prefs().getLong(KEY_BIRTHDAY, floor.value), floor.value))
    }

    /**
     * The first block that can hold this seed's coins: from the date that the user chose, else from
     * the wallet's creation, else all of history.
     */
    private suspend fun estimateBirthday(isNew: Boolean): BlockHeight {
        val floor = BlockHeight.new(chain.firstHeight)
        val now = System.currentTimeMillis() / 1000L
        val start = prefs().getLong(KEY_SCAN_START, 0L).takeIf { it > 0L } ?: seedCreationTimeSeconds
        return when {
            isNew -> BlockHeight.ofLatestCheckpoint(context, chain.network)
            // A creation time in the future means that a clock was wrong: scan everything rather
            // than skip the wallet's history
            start !in 1..now -> floor
            else -> SdkSynchronizer.estimateBirthdayHeight(
                context,
                kotlin.time.Instant.fromEpochSeconds(start - ONE_DAY_SECONDS),
                chain.network,
            )
        }
    }

    private suspend fun sortedAccounts(sync: Synchronizer): List<Account> =
        sync.getAccounts().sortedBy { it.hdAccountIndex?.index ?: Long.MAX_VALUE }

    /**
     * Makes sure that accounts 0..(count-1) exist in the SDK. Account 0 is created with the
     * database; the rest are imported by their viewing key, and stay spendable because the
     * spending key is derived again for each payment. Returns whether all of them exist.
     */
    private suspend fun importAccounts(sync: Synchronizer): Boolean {
        val count = prefs().getInt(KEY_ACCOUNT_COUNT, INITIAL_ACCOUNTS).coerceIn(1, MAX_ACCOUNTS)
        val existing = sync.getAccounts()
        val seedFp = existing.firstNotNullOfOrNull { it.seedFingerprint } ?: return false
        val indexes = existing.mapNotNull { it.hdAccountIndex?.index }.toSet()
        val missing = (1 until count).filter { it.toLong() !in indexes }
        if (missing.isEmpty()) return true
        val ufvks = DerivationTool.getInstance(chain.network)
            .deriveUnifiedFullViewingKeys(seedBytes, chain.network, count)
        for (i in missing) {
            try {
                sync.importAccountByUfvk(
                    AccountImportSetup(
                        accountName = "${chain.symbol} account $i",
                        keySource = null,
                        purpose = AccountPurpose.Spending(seedFp, Zip32AccountIndex.new(i.toLong())),
                        ufvk = ufvks[i],
                        birthday = storedBirthday(),
                    )
                )
                Log.i(TAG, "Imported ${chain.symbol} account $i")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Usually needs more blocks first; tried again as the scan goes on
                Log.w(TAG, "Import of ${chain.symbol} account $i failed: ${e.javaClass.simpleName}")
                return false
            }
        }
        return true
    }

    /** After a full scan, looks one account further while the last one has been used. */
    private suspend fun expandAccounts(sync: Synchronizer) {
        val count = prefs().getInt(KEY_ACCOUNT_COUNT, INITIAL_ACCOUNTS)
        if (!importAccounts(sync) || count >= MAX_ACCOUNTS) return
        val last = sortedAccounts(sync).lastOrNull { it.hdAccountIndex != null } ?: return
        if (sync.getTransactions(last.accountUuid).first().isEmpty()) return
        prefs().edit().putInt(KEY_ACCOUNT_COUNT, count + 1).apply()
        importAccounts(sync)
    }

    /**
     * Loads old transparent payments. The scan itself only finds transparent coins that are still
     * unspent. [loaded] holds the accounts that were done since connecting.
     */
    private suspend fun loadTransparentHistory(sync: Synchronizer, loaded: MutableSet<Long>) {
        if (chain == Chain.YCASH) return // YcashBackendImpl keeps it
        // An older payment would make the SDK scan from there, against the user's choice of a start
        val since =
            if (prefs().getLong(KEY_SCAN_START, 0L) > 0L) storedBirthday() else BlockHeight.new(1L)
        for (account in sortedAccounts(sync)) {
            val index = account.hdAccountIndex?.index ?: continue
            if (index in loaded) continue
            val key = KEY_HISTORY_CHECKED + index
            val checked = prefs().getStringSet(key, null).orEmpty().mapNotNull { entry ->
                entry.substringAfter(':').toLongOrNull()
                    ?.let { entry.substringBefore(':') to BlockHeight.new(it) }
            }.toMap()
            val now = sync.refreshTransparentHistory(account, since, checked)
            if (now === checked) return // the chain's height isn't known yet; tried again later
            prefs().edit().putStringSet(key, now.map { "${it.key}:${it.value.value}" }.toSet()).apply()
            loaded += index
        }
    }

    /**
     * Gets the times of blocks that the SDK didn't scan, such as those before the scan's start.
     * Returns whether any of them is new.
     */
    private suspend fun loadBlockTimes(server: HostPort, heights: Set<Long>): Boolean {
        val missing = heights.filter { !prefs().contains(KEY_BLOCK_TIME + it) }
        if (missing.isEmpty()) return false
        val client = LightWalletClient.new(
            context, LightWalletEndpoint(server.host, server.port, isSecure = true))
        var found = false
        try {
            for (height in missing) {
                val at = BlockHeightUnsafe(height)
                val response = withTimeoutOrNull(BLOCK_TIME_TIMEOUT) {
                    client.getBlockRange(at..at).first()
                }
                val block = (response as? Response.Success)?.result
                if (block == null || block.height != height || block.time <= 0) continue
                prefs().edit().putLong(KEY_BLOCK_TIME + height, block.time.toLong()).apply()
                found = true
            }
        } finally {
            runCatching { client.dispose() }
        }
        return found
    }

    /** About when a block was mined, for as long as its exact time isn't known. */
    private fun estimateBlockTime(height: Long, tip: Long): Long {
        val fast = tip - maxOf(height, chain.blossomHeight)
        val slow = maxOf(chain.blossomHeight - height, 0L)
        return System.currentTimeMillis() / 1000L - maxOf(fast, 0L) * 75L - slow * 150L
    }

    /** Reports what the synchronizer finds. Returns once it has been disconnected for a while. */
    private suspend fun runUntilDisconnected(sync: Synchronizer, server: HostPort) = coroutineScope {
        val lost = CompletableDeferred<Unit>()
        sync.onProcessorErrorHandler = { error ->
            // Only the kind of error: its text can hold addresses or transactions
            Log.w(TAG, "${chain.symbol} scan failed: ${error?.javaClass?.simpleName}")
            if (failingSince == 0L) failingSince = SystemClock.elapsedRealtime()
            true // try again
        }
        val historyLoaded = mutableSetOf<Long>()
        val jobs = listOf(
            launch { collectGuarded("balance") {
                sync.walletBalances.collectLatest { if (it != null) onBalances(it.values) }
            } },
            launch { collectGuarded("transactions") {
                combine(sync.allTransactions, sync.networkHeight) { txs, height -> txs to height }
                    .collectLatest { (txs, height) -> onTransactions(sync, server, txs, height) }
            } },
            launch { collectGuarded("progress") {
                combine(sync.progress, sync.status) { progress, status ->
                    // "Synced" must mean that nothing is left to scan
                    if (status == Synchronizer.Status.SYNCED) 1000
                    else (progress.decimal * 1000f).toInt().coerceIn(0, 999)
                }.collectLatest { tenths ->
                    if (tenths != syncProgressTenths) {
                        syncProgressTenths = tenths
                        notifyUpdated()
                    }
                }
            } },
            launch { collectGuarded("blocks left") {
                sync.status.collectLatest { status ->
                    if (status == Synchronizer.Status.SYNCED) {
                        blocksLeft = 0L
                        failingSince = 0L
                    }
                    var shownFailing = isScanFailing()
                    while (status == Synchronizer.Status.SYNCING) {
                        val left = sync.getUnscannedBlockCount()
                        if (left < blocksLeft) failingSince = 0L
                        if (left != blocksLeft || isScanFailing() != shownFailing) {
                            blocksLeft = left
                            shownFailing = isScanFailing()
                            notifyUpdated()
                        }
                        delay(BLOCKS_LEFT_INTERVAL)
                    }
                }
            } },
            launch { collectGuarded("accounts") {
                sync.status.collectLatest { status ->
                    if (status == Synchronizer.Status.SYNCED) {
                        loadTransparentHistory(sync, historyLoaded)
                        expandAccounts(sync)
                    } else if (status == Synchronizer.Status.SYNCING) {
                        loadTransparentHistory(sync, historyLoaded)
                        while (!importAccounts(sync)) delay(DISCONNECTED_LIMIT)
                        loadTransparentHistory(sync, historyLoaded)
                    }
                }
            } },
            launch {
                sync.status.collectLatest { status ->
                    when (status) {
                        Synchronizer.Status.SYNCING, Synchronizer.Status.SYNCED ->
                            if (!connected) {
                                connected = true
                                loading = false
                                lastError = null
                                notifyUpdated()
                            }
                        Synchronizer.Status.INITIALIZING -> Unit // can be slow on a first run
                        Synchronizer.Status.DISCONNECTED,
                        Synchronizer.Status.STOPPED -> {
                            delay(DISCONNECTED_LIMIT)
                            lost.complete(Unit)
                        }
                    }
                }
            },
        )
        lost.await()
        jobs.forEach { it.cancelAndJoin() }
    }

    private fun spendable(b: AccountBalance) =
        b.sapling.available.value + b.orchard.available.value + b.ironwood.available.value

    private fun onBalances(balances: Collection<AccountBalance>) {
        val total = balances.sumOf {
            it.sapling.total.value + it.orchard.total.value + it.ironwood.total.value +
                    it.unshielded.value
        }
        val most = balances.maxOfOrNull { spendable(it) } ?: 0L
        val transparent = balances.sumOf { it.unshielded.value }
        // Only notify on actual change: during the initial scan the SDK emits
        // this flow per block batch; unconditional notifications flooded the
        // UI thread and the wallet autosave lock (ANR).
        val changed = total != cachedBalance || most != cachedSpendable ||
                transparent != cachedTransparent
        cachedBalance = total
        cachedSpendable = most
        cachedTransparent = transparent
        if (changed) notifyUpdated()
    }

    private suspend fun onTransactions(
        sync: Synchronizer, server: HostPort, txs: List<TransactionOverview>, height: BlockHeight?
    ) {
        showTransactions(sync, txs, height)
        val untimed = txs.filter { (it.blockTimeEpochSeconds ?: 0L) <= 0L }
            .mapNotNull { it.minedHeight?.value }.toSet()
        if (loadBlockTimes(server, untimed)) showTransactions(sync, txs, height)
    }

    private suspend fun showTransactions(
        sync: Synchronizer, txs: List<TransactionOverview>, height: BlockHeight?
    ) {
        val recipients = sync.getRecipients()
        val mapped = txs
            .sortedWith(compareByDescending<TransactionOverview> { it.minedHeight?.value ?: Long.MAX_VALUE }
                .thenByDescending { it.index ?: 0L })
            .map { tx ->
                mapTransaction(tx, recipients[tx.txId]?.firstNotNullOfOrNull { it.addressValue }, height)
            }
        unmined = txs.filter { it.minedHeight == null && it.transactionState != TransactionState.Expired }
            .mapNotNull { it.raw?.byteArray }
        val changed = mapped.map(::shownState) != cachedTransactions.map(::shownState)
        cachedTransactions = mapped
        if (changed) notifyUpdated()
    }

    /** Everything about a transaction that the list shows. */
    private fun shownState(tx: ZcashSdkTransaction) = listOf(
        tx.hashAsString, tx.confidenceType, minOf(tx.depthInBlocks, SHOWN_DEPTH),
        tx.valueZatoshi, tx.feeZatoshi, tx.timestamp, tx.toAddressStr)

    private fun mapTransaction(
        tx: TransactionOverview, recipient: String?, height: BlockHeight?
    ): ZcashSdkTransaction {
        val txId = tx.txId.txIdString()
        val mined = tx.minedHeight?.value
        val fee = tx.feePaid?.value ?: 0L
        val net = abs(tx.netValue.value)
        // App-wide convention: getTimestamp() is epoch SECONDS, as is blockTimeEpochSeconds
        val time = tx.blockTimeEpochSeconds?.takeIf { it > 0L }
            ?: mined?.let { prefs().getLong(KEY_BLOCK_TIME + it, 0L) }?.takeIf { it > 0L }
            ?: mined?.let { m -> height?.let { estimateBlockTime(m, it.value) } }
            ?: firstSeen.getOrPut(txId) { System.currentTimeMillis() / 1000L }
        val result = ZcashSdkTransaction(
            chain.coin,
            txId,
            if (tx.isSentTransaction) maxOf(net - fee, 0L) else net,
            if (tx.isSentTransaction) fee else 0L,
            time,
            mined?.toInt() ?: -1,
            !tx.isSentTransaction,
            if (tx.isSentTransaction) recipient else null,
        )
        if (mined != null && height != null) {
            result.depthInBlocks = maxOf(height.value - mined + 1, 1L).toInt()
        } else if (tx.transactionState == TransactionState.Expired) {
            result.confidenceType = ConfidenceType.DEAD
        }
        return result
    }

    /**
     * Runs one SDK flow collector, catching any transient error so a single flow failing
     * (DB/network hiccup, synchronizer closed mid-emit) neither crashes the app nor tears
     * down the sibling collectors. Cancellation is always rethrown. No PII is logged.
     */
    private suspend inline fun collectGuarded(name: String, block: () -> Unit) {
        while (true) {
            try {
                block()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(TAG, "${chain.symbol} $name collector error: ${t.javaClass.simpleName}")
                lastError = "${chain.symbol} $name error: ${t.javaClass.simpleName}".take(200)
                notifyUpdated()
                delay(MIN_RETRY)
            }
        }
    }

    override fun stopSync() {
        val jobToStop = syncJob
        syncJob = null
        connected = false
        loading = false
        // Teardown is async: the sync job closes its synchronizer when it is cancelled, and
        // startSync() joins stopJob before creating a new Synchronizer for the alias.
        stopJob = scope.launch { jobToStop?.cancelAndJoin() }
    }

    override fun rescanFrom(epochSeconds: Long) {
        // The record of a payment that isn't in a block yet can't be found again on the chain
        check(!sendLock.isLocked && cachedTransactions.none { it.confidenceType == ConfidenceType.PENDING }) {
            "Wait until your last payment is confirmed, then try again."
        }
        prefs().edit()
            .putLong(KEY_SCAN_START, epochSeconds)
            .putInt(KEY_SCAN_GENERATION, 0) // makes openSynchronizer() rebuild the databases
            .commit()
        stopSync()
        syncProgressTenths = 0
        blocksLeft = -1L
        failingSince = 0L
        startSync()
        notifyUpdated()
    }

    // Pure Unified Address; callers (ZcashSdkWallet) handle the t-address fallback so
    // the receive screen's "Unified" tab never silently shows a transparent address.
    override fun getReceiveAddress(): String? = cachedAddress
    override fun getTransparentAddress(): String? = cachedTAddress
    override fun getSaplingAddress(): String? = cachedSaplingAddress
    override fun getViewingKey(): String? = cachedViewingKey
    override fun getBalanceZatoshi(): Long = cachedBalance
    override fun getSpendableZatoshi(): Long = cachedSpendable
    override fun getTransparentZatoshi(): Long = cachedTransparent
    override fun isConnected(): Boolean = connected
    override fun isLoading(): Boolean = loading
    override fun getSyncProgressTenths(): Int = syncProgressTenths
    override fun getBlocksLeft(): Long = blocksLeft
    override fun isScanFailing(): Boolean = failingSince.let {
        it != 0L && SystemClock.elapsedRealtime() - it >= SHOW_FAILURE_AFTER
    }
    override fun getTransactions(): List<ZcashSdkTransaction> = cachedTransactions

    // ---- Sending ------------------------------------------------------------

    private fun requireSynchronizer() = synchronizer ?: throw UserException(notRunning)

    /** Accounts that can cover {@code atLeast}, in order, with their balance. */
    private suspend fun fundedAccounts(
        sync: Synchronizer, atLeast: Long
    ): List<Pair<Account, AccountBalance>> {
        val balances = sync.walletBalances.value ?: throw UserException(notRunning)
        return sortedAccounts(sync)
            .mapNotNull { account -> balances[account.accountUuid]?.let { account to it } }
            .filter { (_, balance) -> spendable(balance) >= atLeast }
    }

    /** Plans a payment from the first account that can make it. */
    private suspend fun plan(sync: Synchronizer, recipient: String, zatoshi: Long): Plan {
        val funded = fundedAccounts(sync, zatoshi + MIN_FEE)
        if (funded.isEmpty()) throw UserException(notEnough)
        // Since NU8, coins can't move into the Sapling pool from any other pool
        val usable = if (recipient.startsWith("zs1")) {
            funded.filter { (_, b) -> b.sapling.available.value >= zatoshi + MIN_FEE }
        } else funded
        if (usable.isEmpty()) {
            throw UserException("The Zcash network no longer lets this ZEC be sent to an old " +
                    "\"zs\" address. Ask the recipient for a \"u1\" or \"t\" address.")
        }
        var error: Exception? = null
        for ((account, _) in usable) {
            try {
                return Plan(account, sync.proposeTransfer(account, recipient, Zatoshi(zatoshi)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "${chain.symbol} proposal failed: ${e.javaClass.simpleName}")
                error = e
            }
        }
        val reason = error?.message.orEmpty()
        throw UserException(when {
            reason.contains("Insufficient balance") -> notEnough
            reason.contains("sync required", ignoreCase = true) ||
                    reason.contains("scan required", ignoreCase = true) -> notRunning
            else -> "This ${chain.title} payment couldn't be created. Check the address and try again."
        })
    }

    private fun <T> planBlocking(block: suspend (Synchronizer) -> T): T = runBlocking(Dispatchers.IO) {
        withTimeoutOrNull(PLAN_TIMEOUT) { block(requireSynchronizer()) }
            ?: throw UserException("${chain.title} is busy syncing. Try again in a moment.")
    }

    override fun estimateFee(recipient: String, zatoshi: Long): Long = planBlocking { sync ->
        plan(sync, recipient, zatoshi).proposal.totalFeeRequired().value
    }

    override fun estimateMaxSendable(recipient: String): Long = planBlocking { sync ->
        val sapling = recipient.startsWith("zs1")
        val most = fundedAccounts(sync, MIN_FEE + 1)
            .maxOfOrNull { (_, b) -> if (sapling) b.sapling.available.value else spendable(b) } ?: 0L
        // The fee depends on how many coins are spent, so raise the guess until a payment fits,
        // then use the exact fee of that payment.
        var guess = MIN_FEE
        while (guess <= MAX_FEE_GUESS && most > guess) {
            val fee = try {
                plan(sync, recipient, most - guess).proposal.totalFeeRequired().value
            } catch (e: UserException) {
                if (e.message != notEnough) throw e
                guess *= 2
                continue
            }
            if (fee >= guess) return@planBlocking most - guess
            return@planBlocking try {
                plan(sync, recipient, most - fee)
                most - fee
            } catch (e: UserException) {
                most - guess
            }
        }
        throw UserException(notEnough)
    }

    /** Signs and sends a plan. Returns the id of its last transaction. */
    private suspend fun execute(sync: Synchronizer, plan: Plan): String {
        val index = plan.account.hdAccountIndex
            ?: throw UserException("This ${chain.title} account can't be spent from")
        val spendingKey = DerivationTool.getInstance(chain.network).deriveUnifiedSpendingKey(
            seed = seedBytes,
            network = chain.network,
            accountIndex = index,
        )
        // Some payments take more than one transaction, and all of them must be sent
        val results = sync.createProposedTransactions(plan.proposal, spendingKey).toList()
        if (results.isEmpty()) throw UserException("No ${chain.title} transaction was created")
        val failure = results.filterIsInstance<TransactionSubmitResult.Failure>().firstOrNull()
        if (failure != null) {
            Log.e(TAG, "${chain.symbol} submit failed: grpc=${failure.grpcError} code=${failure.code}")
            throw UserException(
                (if (failure.grpcError) "The ${chain.title} server couldn't be reached. "
                else "The ${chain.title} network didn't accept this payment. ") + CHECK_FIRST)
        }
        if (results.any { it !is TransactionSubmitResult.Success }) {
            throw UserException("Only part of this payment was sent. $CHECK_FIRST")
        }
        Log.i(TAG, "${chain.symbol} sent in ${results.size} transaction(s)")
        return results.last().txIdString()
    }

    private fun launchSend(
        callback: ZcashBackendDelegate.SendCallback, block: suspend (Synchronizer) -> String
    ) {
        scope.launch {
            val txId = try {
                sendLock.withLock { block(requireSynchronizer()) }
            } catch (e: CancellationException) {
                callback.onError(UserException("${chain.title} was stopped while sending. $CHECK_FIRST"))
                throw e
            } catch (e: UserException) {
                callback.onError(e)
                return@launch
            } catch (t: Throwable) {
                Log.e(TAG, "${chain.symbol} send failed: ${t.javaClass.simpleName}")
                callback.onError(UserException("The ${chain.title} payment failed. $CHECK_FIRST"))
                return@launch
            }
            callback.onSuccess(txId)
        }
    }

    override fun sendTo(
        recipient: String,
        zatoshi: Long,
        memo: String?,
        callback: ZcashBackendDelegate.SendCallback,
    ) = launchSend(callback) { sync ->
        if (!memo.isNullOrEmpty()) throw UserException("${chain.title} memos aren't supported yet")
        execute(sync, plan(sync, recipient, zatoshi))
    }

    override fun shieldTransparentFunds(callback: ZcashBackendDelegate.SendCallback) =
        launchSend(callback) { sync ->
            val balances = sync.walletBalances.value ?: throw UserException(notRunning)
            var txId: String? = null
            for (account in sortedAccounts(sync)) {
                val transparent = balances[account.accountUuid]?.unshielded?.value ?: 0L
                if (transparent < SHIELDING_THRESHOLD) continue
                val proposal = sync.proposeShielding(account, Zatoshi(SHIELDING_THRESHOLD), "")
                    ?: continue
                txId = execute(sync, Plan(account, proposal))
            }
            txId ?: throw UserException("There is too little transparent ${chain.symbol} to shield")
        }
}
