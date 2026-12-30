package com.openwallet.wallet

import android.content.Context
import android.util.Log
import co.electriccoin.lightwallet.client.LightWalletClient
import co.electriccoin.lightwallet.client.model.BlockHeightUnsafe
import co.electriccoin.lightwallet.client.model.LightWalletEndpoint
import co.electriccoin.lightwallet.client.model.RawTransactionUnsafe
import co.electriccoin.lightwallet.client.model.Response
import com.openwallet.core.coins.YcashMain
import com.openwallet.core.wallet.families.zcash.TransparentCoins
import com.openwallet.core.wallet.families.zcash.ZcashBackendDelegate
import com.openwallet.core.wallet.families.zcash.ZcashSdkTransaction
import com.openwallet.wallet.ZcashSdkBackendImpl.HostPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

/**
 * Keeps the Ycash of one wallet seed up to date through a lightwalletd server.
 *
 * Transparent coins are kept here, and shielded (Sapling) coins by [shielded], which runs the Ycash
 * build of the Zcash SDK. A payment uses coins of one kind: transparent ones if they are enough and
 * the recipient is transparent, else shielded ones.
 *
 * The server sees this wallet's addresses, like an Electrum server does. It can't make the wallet
 * overpay, because signatures cover the value of each coin.
 *
 * Logs never contain addresses, amounts, transaction ids or keys.
 */
class YcashBackendImpl(
    private val context: Context,
    seedBytes: ByteArray,
    private val servers: List<HostPort>,
    seedCreationTimeSeconds: Long = 0L,
) : ZcashBackendDelegate {

    /** A problem that is described in words for the user. */
    private class UserException(message: String) : Exception(message)

    /** The server didn't answer, or refused. */
    private class ServerException(val code: Int) : Exception("Server error $code")

    private class Mined(val raw: ByteArray, val height: Long)
    private class Pending(val raw: ByteArray, val spends: Set<String>, val change: Long, val expiry: Long, val time: Long)

    /** Which coins pay. */
    private enum class Source { TRANSPARENT, SHIELDED }

    /** A list of addresses that is extended while they are being used. */
    private class Chain(val coin: Int, val account: Int, val chain: Int) {
        val keys = mutableListOf<TransparentCoins.Key>()
        var lastUsed = -1
    }

    companion object {
        private const val TAG = "YcashBackend"
        /**
         * Ycash's own path, and that of Zcash: whoever held ZEC when the coins split in 2019 has
         * the same amount of YEC on their Zcash keys.
         */
        private val COIN_TYPES = listOf(347, 133)
        private const val GAP = 20
        private const val MAX_ACCOUNTS = 20
        private const val MAX_ADDRESSES = 2000
        private const val PARALLEL = 4
        private const val EXPIRY_BLOCKS = 40L
        /** Blocks that are read again, in case the chain was reorganised. */
        private const val REREAD_BLOCKS = 100L
        private const val SHOWN_DEPTH = 10
        private val POLL = 30.seconds
        private val MAX_RETRY = 300.seconds

        private const val NOT_RUNNING = "Ycash isn't running yet. Wait for it to sync."
        private const val NOT_ENOUGH = "There isn't enough spendable YEC for this amount and its fee."
        private const val SHIELD_FIRST = "Only shielded YEC can be sent to a \"ys1\" address. " +
            "Choose \"Shield transparent YEC\" in the menu first."
        private const val TWO_KINDS = "Part of your YEC is shielded and part of it is transparent. " +
            "One payment can only use one of them, so send a smaller amount."
        private const val CHECK_FIRST =
            "Check the transaction list before you send it again, because it may still go out."
        private const val OUTDATED =
            "Ycash had a network upgrade that this version of the app doesn't know. Update the app."
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var syncJob: Job? = null

    private val shielded = ZcashSdkBackendImpl(
        context, seedBytes, servers, seedCreationTimeSeconds, ZcashSdkBackendImpl.Chain.YCASH
    ).also { backend ->
        // Its payments can spend transparent coins, and appear in the same list
        backend.setUpdateListener { scope.launch { lock.withLock { if (synced) publish(true) } } }
    }

    /** Guards everything below it that isn't volatile. */
    private val lock = Mutex()
    private val coins = TransparentCoins(YcashMain.get(), YcashMain.CONSENSUS_BRANCH_ID, seedBytes)
    private val chains = mutableListOf<Chain>()
    private val mined = mutableMapOf<String, Mined>()
    private val pending = mutableMapOf<String, Pending>()
    private val blockTimes = mutableMapOf<Long, Long>()
    private var utxos = listOf<TransparentCoins.Coin>()
    private var tip = 0L
    private var historyTip = 0L

    @Volatile private var client: LightWalletClient? = null
    @Volatile private var address: String? = null
    @Volatile private var balance = 0L
    @Volatile private var spendable = 0L
    @Volatile private var transactions: List<ZcashSdkTransaction> = emptyList()
    @Volatile private var connected = false
    @Volatile private var loading = false
    @Volatile private var synced = false
    @Volatile private var lastError: String? = null
    @Volatile private var updateListener: ZcashBackendDelegate.UpdateListener? = null

    override fun setUpdateListener(listener: ZcashBackendDelegate.UpdateListener?) {
        updateListener = listener
    }

    private fun notifyUpdated() {
        runCatching { updateListener?.onBackendUpdated() }
            .onFailure { Log.w(TAG, "Update listener threw: ${it.javaClass.simpleName}") }
    }

    // ---- Sync ---------------------------------------------------------------

    override fun startSync() {
        shielded.startSync()
        if (syncJob?.isActive == true) return
        loading = true
        syncJob = scope.launch { stayConnected() }
    }

    override fun stopSync() {
        shielded.stopSync()
        syncJob?.cancel()
        syncJob = null
        connected = false
        loading = false
    }

    private suspend fun stayConnected() = coroutineScope {
        var next = 0
        var retry = POLL
        while (isActive) {
            val server = servers[next++ % servers.size]
            var opened: LightWalletClient? = null
            try {
                opened = LightWalletClient.new(
                    context, LightWalletEndpoint(server.host, server.port, isSecure = true))
                while (isActive) {
                    lock.withLock { refresh(opened) }
                    client = opened
                    val changed = !connected || !synced
                    connected = true
                    synced = true
                    loading = false
                    lastError = null
                    retry = POLL
                    if (changed) notifyUpdated()
                    delay(POLL)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "YEC sync failed on ${server.host}: ${t.javaClass.simpleName}")
                lastError = if (t is UserException) t.message
                    else "Unable to reach the Ycash server"
                connected = false
                loading = false
                notifyUpdated()
            } finally {
                client = null
                runCatching { opened?.dispose() }
            }
            delay(retry)
            retry = minOf(retry * 2, MAX_RETRY)
        }
    }

    private fun <T> Response<T>.orThrow(): T = when (this) {
        is Response.Success -> result
        is Response.Failure -> throw ServerException(code)
    }

    private suspend fun <T> Flow<Response<T>>.all(): List<T> = toList().map { it.orThrow() }

    private suspend fun checkServer(server: LightWalletClient): Long {
        val info = server.getServerInfo().orThrow()
        if (info.chainName != "main") throw UserException("The Ycash server is on another network")
        if (info.consensusBranchId.toLongOrNull(16) != YcashMain.CONSENSUS_BRANCH_ID.toLong()) {
            throw UserException(OUTDATED)
        }
        return info.blockHeightUnsafe.value
    }

    private suspend fun refresh(server: LightWalletClient) {
        val height = checkServer(server)
        if (height == tip) return
        if (height < tip - REREAD_BLOCKS) throw ServerException(0) // stuck server
        val first = historyTip == 0L
        if (first) discover(server, height)
        var found = fetchUtxos(server)
        if (!first && found.map { it.outpoint() }.toSet() != utxos.map { it.outpoint() }.toSet()) {
            readHistory(server, maxOf(historyTip - REREAD_BLOCKS, 1L), height)
            found = fetchUtxos(server) // new addresses may have been added
        }
        utxos = found
        tip = height
        pending.entries.removeAll { (id, p) -> id in mined || p.expiry < height }
        publish()
    }

    private suspend fun fetchUtxos(server: LightWalletClient): List<TransparentCoins.Coin> =
        chains.flatMap { it.keys }.map { it.address }.distinct().chunked(100).flatMap { part ->
            server.fetchUtxos(part, BlockHeightUnsafe(1)).all()
        }.mapNotNull { u ->
            val key = coins.keyFor(u.script)
            if (key == null || u.txid.size != 32 || u.valueZat <= 0) null
            else TransparentCoins.Coin(u.txid, u.index, u.valueZat, key)
        }.distinctBy { it.outpoint() }

    /** Finds the accounts and addresses that have been used. */
    private suspend fun discover(server: LightWalletClient, height: Long) {
        chains.clear()
        mined.clear()
        for (coin in COIN_TYPES) {
            for (account in 0 until MAX_ACCOUNTS) {
                val pair = listOf(TransparentCoins.EXTERNAL, TransparentCoins.CHANGE)
                    .map { Chain(coin, account, it) }
                chains += pair
                pair.forEach { extend(server, it, 1L, height) }
                if (pair.all { it.lastUsed < 0 }) break
            }
        }
        historyTip = height
    }

    /** Reads new transactions, and adds addresses when the last ones are used. */
    private suspend fun readHistory(server: LightWalletClient, from: Long, height: Long) {
        val old = mined.filterValues { it.height >= from }
        try {
            old.keys.forEach { mined.remove(it) }
            for (chain in chains.toList()) {
                chain.keys.withIndex().toList().chunked(PARALLEL).forEach { part ->
                    readAddresses(server, chain, part, from, height)
                }
                extend(server, chain, 1L, height)
            }
            historyTip = height
        } catch (t: Throwable) {
            mined.putAll(old.filterKeys { it !in mined })
            throw t
        }
    }

    /** Keeps [GAP] unused addresses after the last used one. */
    private suspend fun extend(server: LightWalletClient, chain: Chain, from: Long, height: Long) {
        while (chain.keys.size <= chain.lastUsed + GAP) {
            if (chain.keys.size >= MAX_ADDRESSES) throw UserException("Too many Ycash addresses")
            val start = chain.keys.size
            val added = (start until start + PARALLEL).map {
                IndexedValue(it, coins.key(chain.coin, chain.account, chain.chain, it))
            }
            readAddresses(server, chain, added, from, height)
            chain.keys += added.map { it.value }
        }
    }

    private suspend fun readAddresses(
        server: LightWalletClient, chain: Chain,
        keys: List<IndexedValue<TransparentCoins.Key>>, from: Long, height: Long
    ) = coroutineScope {
        val results = keys.map { (index, key) ->
            async {
                index to server.getTAddressTransactions(
                    key.address, BlockHeightUnsafe(from)..BlockHeightUnsafe(height)).all()
            }
        }.awaitAll()
        for ((index, txs) in results) {
            if (txs.isNotEmpty()) chain.lastUsed = maxOf(chain.lastUsed, index)
            for (tx in txs) {
                if (tx is RawTransactionUnsafe.MainChain) {
                    mined[TransparentCoins.txIdOf(tx.data)] = Mined(tx.data, tx.height.value)
                }
            }
        }
        for (at in results.flatMap { it.second }.filterIsInstance<RawTransactionUnsafe.MainChain>()
            .map { it.height.value }.distinct()) {
            if (at !in blockTimes) {
                blockTimes[at] = server.getBlockRange(BlockHeightUnsafe(at)..BlockHeightUnsafe(at))
                    .all().firstOrNull()?.time?.toLong() ?: 0L
            }
        }
    }

    /** The transparent coins that no payment is using. */
    private fun freeCoins(): List<TransparentCoins.Coin> {
        val used = pending.values.flatMap { it.spends }.toSet() +
                shielded.unmined.flatMap { TransparentCoins.spentBy(it) }
        return utxos.filter { it.outpoint() !in used }
    }

    /** Puts both kinds of transactions in one list, newest first. */
    private fun merge(own: List<ZcashSdkTransaction>): List<ZcashSdkTransaction> {
        // What moves between the kinds is in both lists, and only the shielded one knows it all
        val moves = (mined.mapValues { it.value.raw } + pending.mapValues { it.value.raw })
            .filterValues { TransparentCoins.isShielded(it) }.keys
        val other = shielded.getTransactions()
        val otherIds = other.map { it.hashAsString }.toSet()
        val kept = own.filter { it.hashAsString !in moves || it.hashAsString !in otherIds }
        val keptIds = kept.map { it.hashAsString }.toSet()
        return (kept + other.filter { it.hashAsString !in keptIds })
            .sortedByDescending { if (it.appearedAtChainHeight > 0) it.appearedAtChainHeight else Int.MAX_VALUE }
    }

    /** Updates what the screens show. */
    private fun publish(always: Boolean = false) {
        val main = chains.first { it.coin == COIN_TYPES[0] && it.chain == TransparentCoins.EXTERNAL }
        address = main.keys[main.lastUsed + 1].address

        val free = freeCoins()
        val all = pending.filterKeys { it !in mined }.map { (id, p) -> Triple(id, p.raw, -1L) } +
                mined.entries.sortedByDescending { it.value.height }
                    .map { (id, m) -> Triple(id, m.raw, m.height) }
        val list = merge(coins.history(all.map { it.second }).zip(all) { entry, (id, _, height) ->
            val outgoing = entry.net < 0
            ZcashSdkTransaction(
                YcashMain.get(), entry.txId,
                if (outgoing) maxOf(abs(entry.net) - entry.fee, 0L) else entry.net,
                if (outgoing) entry.fee else 0L,
                (if (height > 0) blockTimes[height] else pending[id]?.time) ?: 0L,
                height.toInt(), !outgoing, if (outgoing) entry.recipient else null,
            ).apply {
                if (height > 0) depthInBlocks = maxOf(tip - height + 1, 1L).toInt()
            }
        })
        // Change of a payment that isn't mined yet still belongs to the user
        val total = free.sumOf { it.value } +
                pending.filterKeys { it !in mined }.values.sumOf { it.change }
        val now = free.sumOf { it.value }
        val changed = total != balance || now != spendable || shown(list) != shown(transactions)
        balance = total
        spendable = now
        transactions = list
        if (changed || always) notifyUpdated()
    }

    private fun shown(list: List<ZcashSdkTransaction>) =
        list.map { listOf(it.hashAsString, minOf(it.depthInBlocks, SHOWN_DEPTH), it.valueZatoshi, it.confidenceType) }

    // ---- State --------------------------------------------------------------

    override fun getReceiveAddress(): String? = address
    override fun getTransparentAddress(): String? = address
    override fun getSaplingAddress(): String? = shielded.getSaplingAddress()
    override fun getBalanceZatoshi(): Long =
        balance + shielded.getBalanceZatoshi() - shielded.getTransparentZatoshi()
    override fun getSpendableZatoshi(): Long = maxOf(spendable, shielded.getSpendableZatoshi())
    override fun getTransparentZatoshi(): Long = minOf(spendable, shielded.getTransparentZatoshi())
    override fun isConnected(): Boolean = connected
    override fun isLoading(): Boolean = loading
    override fun getSyncProgressTenths(): Int = if (synced) shielded.getSyncProgressTenths() else 0
    override fun getBlocksLeft(): Long = shielded.getBlocksLeft()
    override fun isScanFailing(): Boolean = shielded.isScanFailing()
    override fun getLastErrorMessage(): String? = lastError ?: shielded.getLastErrorMessage()
    override fun getTransactions(): List<ZcashSdkTransaction> = transactions

    override fun rescanFrom(epochSeconds: Long) = shielded.rescanFrom(epochSeconds)

    // ---- Sending ------------------------------------------------------------

    private fun plan(recipient: String, zatoshi: Long): TransparentCoins.Plan = try {
        if (!synced) throw UserException(NOT_RUNNING)
        coins.plan(freeCoins(), recipient, zatoshi)
    } catch (e: TransparentCoins.NotEnoughException) {
        throw UserException(NOT_ENOUGH)
    } catch (e: IllegalArgumentException) {
        throw UserException("This Ycash payment couldn't be created. Check the address and amount.")
    }

    /** Chooses the coins for a payment. The lock must be held. */
    private fun sourceFor(recipient: String, zatoshi: Long): Source {
        val transparent = TransparentCoins.maxSendable(freeCoins())
        val private = shielded.getSpendableZatoshi()
        return when {
            YcashMain.isShielded(recipient) -> when {
                private > zatoshi -> Source.SHIELDED
                transparent >= zatoshi -> throw UserException(SHIELD_FIRST)
                else -> throw UserException(NOT_ENOUGH)
            }
            transparent >= zatoshi -> Source.TRANSPARENT
            private > zatoshi -> Source.SHIELDED
            transparent + private > zatoshi -> throw UserException(TWO_KINDS)
            else -> throw UserException(NOT_ENOUGH)
        }
    }

    override fun estimateFee(recipient: String, zatoshi: Long): Long {
        val fee = runBlocking(Dispatchers.IO) {
            if (!synced) throw UserException(NOT_RUNNING)
            lock.withLock {
                if (sourceFor(recipient, zatoshi) == Source.TRANSPARENT) plan(recipient, zatoshi).fee
                else null
            }
        }
        return fee ?: shielded.estimateFee(recipient, zatoshi)
    }

    override fun estimateMaxSendable(recipient: String): Long {
        val transparent = runBlocking(Dispatchers.IO) {
            if (!synced) throw UserException(NOT_RUNNING)
            lock.withLock { TransparentCoins.maxSendable(freeCoins()) }
        }
        val private = shielded.getSpendableZatoshi()
        if (YcashMain.isShielded(recipient)) {
            if (private <= 0 && transparent > 0) throw UserException(SHIELD_FIRST)
        } else if (transparent > 0 && transparent >= private) {
            return transparent
        }
        if (private <= 0) throw UserException(NOT_ENOUGH)
        return maxOf(shielded.estimateMaxSendable(recipient),
            if (YcashMain.isShielded(recipient)) 0L else transparent)
    }

    override fun shieldTransparentFunds(callback: ZcashBackendDelegate.SendCallback) {
        if (!synced) callback.onError(UserException(NOT_RUNNING))
        else shielded.shieldTransparentFunds(callback)
    }

    override fun sendTo(
        recipient: String,
        zatoshi: Long,
        memo: String?,
        callback: ZcashBackendDelegate.SendCallback,
    ) {
        scope.launch {
            val txId = try {
                if (!memo.isNullOrEmpty()) throw UserException("Ycash memos aren't supported yet")
                if (!synced) throw UserException(NOT_RUNNING)
                lock.withLock {
                    if (sourceFor(recipient, zatoshi) == Source.TRANSPARENT) send(recipient, zatoshi)
                    else null
                }
            } catch (e: CancellationException) {
                callback.onError(UserException("Ycash was stopped while sending. $CHECK_FIRST"))
                throw e
            } catch (e: UserException) {
                callback.onError(e)
                return@launch
            } catch (t: Throwable) {
                Log.e(TAG, "YEC send failed: ${t.javaClass.simpleName}")
                callback.onError(UserException("The Ycash payment failed. $CHECK_FIRST"))
                return@launch
            }
            if (txId == null) {
                shielded.sendTo(recipient, zatoshi, null, callback)
                return@launch
            }
            callback.onSuccess(txId)
            notifyUpdated()
        }
    }

    private suspend fun send(recipient: String, zatoshi: Long): String {
        val server = client ?: throw UserException(NOT_RUNNING)
        val height = try {
            checkServer(server)
        } catch (e: ServerException) {
            throw UserException("The Ycash server couldn't be reached. Nothing was sent.")
        }
        val plan = plan(recipient, zatoshi)
        val changes = chains.first { it.coin == COIN_TYPES[0] && it.chain == TransparentCoins.CHANGE }
        val expiry = height + EXPIRY_BLOCKS
        val raw = coins.sign(plan, changes.keys[changes.lastUsed + 1], expiry)
        val txId = TransparentCoins.txIdOf(raw)
        // Recorded before it's sent, so that these coins aren't used again if the answer is lost
        pending[txId] = Pending(
            raw, plan.outpoints().toSet(), plan.change, expiry, System.currentTimeMillis() / 1000L)
        when (val response = server.submitTransaction(raw)) {
            is Response.Success -> if (response.result.code != 0) {
                Log.e(TAG, "YEC rejected: code=${response.result.code}")
                pending.remove(txId)
                throw UserException("The Ycash network didn't accept this payment. Nothing was sent.")
            }
            is Response.Failure -> {
                Log.e(TAG, "YEC submit unanswered: code=${response.code}")
                publish()
                throw UserException("The Ycash server didn't answer. $CHECK_FIRST")
            }
        }
        publish()
        return txId
    }
}
