#!/usr/bin/env python3
"""Runs the wallet engine against a real NewYorkCoin node and ElectrumX server on a private chain.

    python3 regtest.py --nycd PATH --electrumx PATH_TO_electrumx_nyc -- swift test --filter RegtestTests

--nycd may be a command, such as "docker run ... nycd". The Python that runs this needs ElectrumX's
dependencies. No real coins are involved.
"""
import argparse, base64, json, os, shlex, shutil, subprocess, sys, tempfile, time, urllib.request

RPC, ELECTRUM = 28443, 28501

ELECTRUMX = """
import sys
sys.path.insert(0, sys.argv.pop(1))
from electrumx.lib import coins, tx as lib_tx
class Regtest(coins.Newyorkcoin):
    NET = 'regtest'
    P2PKH_VERBYTE = bytes([111])
    GENESIS_HASH = %r
    REORG_LIMIT = 100
    TX_COUNT = TX_COUNT_HEIGHT = TX_PER_BLOCK = 1
    PEERS = []
    # Regtest has SegWit from the start; the mainnet class can't read blocks with witness data yet.
    DESERIALIZER = lib_tx.DeserializerAuxPowSegWit
coins.NewyorkcoinRegtest = Regtest  # ElectrumX looks its coins up in that module
from electrumx.cli.electrumx_server import main
main()
"""


def rpc(method, *params, wallet=""):
    request = urllib.request.Request(f"http://127.0.0.1:{RPC}{wallet}", json.dumps(
        {"id": 1, "method": method, "params": params}).encode())
    request.add_header("Authorization", "Basic " + base64.b64encode(b"t:t").decode())
    try:
        with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(request, timeout=60) as reply:
            return json.load(reply)["result"]
    except urllib.error.HTTPError as error:
        raise RuntimeError(error.read().decode()) from None


def wait_for(what, check, seconds=30, log=None):
    end = time.time() + seconds
    while True:
        try:
            if check():
                return
        except (OSError, RuntimeError):
            pass
        if time.time() > end:
            if log:
                log.seek(0)
                print(log.read()[-3000:])
            sys.exit(f"timed out waiting for {what}")
        time.sleep(0.2)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--nycd", required=True)
    parser.add_argument("--electrumx", required=True)
    parser.add_argument("test", nargs="+")
    options = parser.parse_args()

    folder = tempfile.mkdtemp(prefix="nyc-regtest-")
    os.makedirs(folder + "/node")
    os.makedirs(folder + "/index")
    started = []
    try:
        started.append(subprocess.Popen(shlex.split(options.nycd.replace("DATADIR", folder + "/node")) + [
            f"-datadir={folder}/node", "-regtest", "-server", "-listen=0", "-txindex", "-rpcuser=t",
            "-rpcpassword=t", f"-rpcport={RPC}", "-fallbackfee=0"], stdout=subprocess.DEVNULL))
        wait_for("the node", lambda: rpc("getblockcount") == 0)
        rpc("createwallet", "w")
        miner = rpc("getnewaddress", "", "legacy")

        def to_regtest(address):
            """Rewrites a mainnet address with regtest's version byte."""
            sys.path.insert(0, options.electrumx + "/src")
            from electrumx.lib.hash import Base58
            return Base58.encode_check(bytes([111]) + Base58.decode_check(address)[1:])

        # The test phrase "abandon ... about", addresses 0, 1 and 19. RegtestTests.swift uses it too.
        first, second, third = map(to_regtest, [
            "RX7itEstNy571W2TQKvjF7igvcnLeGk2Wb", "RQVZXYzmyrhRBK9bJ3kRMRq5fB3PHHNPvG",
            "RQVUEzqtcgRRnpU7rfvVqrqMw5gCWUFRLh"])
        rpc("generatetoaddress", 1, first)       # a mining reward for the wallet
        rpc("generatetoaddress", 149, miner)
        rpc("sendtoaddress", first, 100)
        rpc("sendtoaddress", second, 250.5)
        rpc("sendtoaddress", third, 0.00000001)
        rpc("generatetoaddress", 1, miner)

        environment = dict(os.environ, COIN="Newyorkcoin", NET="regtest", DB_DIRECTORY=folder + "/index",
                           DAEMON_URL=f"http://t:t@127.0.0.1:{RPC}/", SERVICES=f"tcp://127.0.0.1:{ELECTRUM}",
                           PEER_DISCOVERY="", ALLOW_ROOT="1", COST_SOFT_LIMIT="0", COST_HARD_LIMIT="0")
        log = open(folder + "/electrumx.log", "w+")
        started.append(subprocess.Popen(
            [sys.executable, "-c", ELECTRUMX % rpc("getblockhash", 0), options.electrumx + "/src"],
            env=environment, stdout=log, stderr=log))

        def listening():
            import socket
            socket.create_connection(("127.0.0.1", ELECTRUM), 1).close()
            return True
        wait_for("ElectrumX", listening, log=log)

        recipient = rpc("getnewaddress", "", "legacy")
        from electrumx.lib.hash import Base58
        environment = dict(os.environ, NYC_REGTEST_PORT=str(ELECTRUM), NYC_REGTEST_GENESIS=rpc("getblockhash", 0),
                           NYC_REGTEST_RECIPIENT=Base58.encode_check(bytes([60]) + Base58.decode_check(recipient)[1:]))
        reward = rpc("getblock", rpc("getblockhash", 1), 2)["tx"][0]["vout"][0]["value"]
        environment["NYC_REGTEST_REWARD"] = str(round(reward * 10**8))
        # The test pays 300 and then 0.25. Nothing mines them, so both must be waiting in the node.
        result = subprocess.run(options.test, env=environment).returncode
        if result:
            log.seek(0)
            print(log.read()[-3000:])
            sys.exit(result)
        waiting = rpc("getrawmempool")
        assert len(waiting) == 2, f"expected the wallet's two payments in the mempool, found {waiting}"
        rpc("generatetoaddress", 1, miner)
        assert rpc("getrawmempool") == [], "the payments were not mined"
        received = float(rpc("getreceivedbyaddress", recipient))
        assert received == 300.25, f"the recipient got {received}"
        print("PASS: both payments were relayed and mined, with no fee, and the recipient got 300.25 NYC")
    finally:
        for process in reversed(started):
            process.terminate()
            try:
                process.wait(20)
            except subprocess.TimeoutExpired:
                process.kill()
        shutil.rmtree(folder, ignore_errors=True)


if __name__ == "__main__":
    main()
