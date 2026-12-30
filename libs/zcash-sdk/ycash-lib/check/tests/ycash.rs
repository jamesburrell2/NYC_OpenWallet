//! Checks the Ycash settings in `../patches` against real Ycash blocks and transactions, and
//! sends a made-up shielded coin from a wallet that has only seen those.

use std::convert::Infallible;
use std::num::NonZeroUsize;

use prost::Message;
use rand::{TryRng, rand_core::UnwrapErr, rngs::SysRng};
use sapling::{
    Rseed,
    note_encryption::{SaplingDomain, sapling_note_encryption},
    prover::mock::{MockOutputProver, MockSpendProver},
    value::{CommitmentSum, NoteValue},
};
use secrecy::SecretVec;
use transparent::{bundle::TxOut, sighash::TransparentAuthorizingContext};
use zcash_client_backend::{
    data_api::{
        Account, AccountBirthday, CoinbaseFilter, WalletCommitmentTrees, WalletRead, WalletWrite,
        chain::{BlockSource, error, scan_cached_blocks},
        wallet::{
            self, create_proposed_transactions,
            input_selection::{GreedyInputSelector, SpendPolicy},
            propose_shielding, propose_transfer,
        },
    },
    encoding::AddressCodec,
    fees::{DustOutputPolicy, SplitPolicy, StandardFeeRule, zip317::MultiOutputChangeStrategy},
    keys::UnifiedSpendingKey,
    proposal::MaxTransactionSize,
    proto::{
        compact_formats::{CompactBlock, CompactSaplingOutput, CompactTx},
        service::TreeState,
    },
    wallet::{OvkPolicy, WalletTransparentOutput},
    zip321::{Payment, TransactionRequest},
};
use zcash_client_sqlite::{WalletDb, util::SystemClock, wallet::init::init_wallet_db};
use zcash_note_encryption::Domain;
use zcash_primitives::transaction::{
    Authorization, Transaction, TransactionData, TxVersion,
    sighash::{PrecomputedSighashData, SignableInput},
};
use zcash_protocol::{
    ShieldedPool,
    consensus::{BlockHeight, BranchId, MAIN_NETWORK, NetworkConstants},
    value::Zatoshis,
};

#[path = "../../tree_sizes.rs"]
mod tree_sizes;
use tree_sizes::WithTreeSizes;

type Rng = UnwrapErr<SysRng>;

#[derive(Debug)]
struct Unchecked;
impl Authorization for Unchecked {
    type TransparentAuth = Unchecked;
    type SaplingAuth = sapling::bundle::Authorized;
    type OrchardAuth = orchard::bundle::Authorized;
}

// Shielded signatures don't cover the coins that transparent inputs spend, so none are needed
impl transparent::bundle::Authorization for Unchecked {
    type ScriptSig = transparent::address::Script;
}
impl TransparentAuthorizingContext<Zatoshis> for Unchecked {
    fn spent_outputs<'a>(
        &'a self,
    ) -> impl ExactSizeIterator<Item = (&'a transparent::bundle::OutPoint, &'a TxOut<Zatoshis>)>
    where
        Zatoshis: 'a,
    {
        std::iter::empty()
    }
}
impl transparent::bundle::MapAuth<transparent::bundle::Authorized, Unchecked> for Unchecked {
    fn map_script_sig(&self, s: transparent::address::Script) -> transparent::address::Script {
        s
    }
    fn map_authorization(&self, _: transparent::bundle::Authorized) -> Unchecked {
        Unchecked
    }
}

struct Blocks(Vec<CompactBlock>);
impl BlockSource for Blocks {
    type Error = Infallible;
    fn with_blocks<F, W>(
        &self,
        from: Option<BlockHeight>,
        limit: Option<usize>,
        mut f: F,
    ) -> Result<(), error::Error<W, Infallible>>
    where
        F: FnMut(CompactBlock) -> Result<(), error::Error<W, Infallible>>,
    {
        let from = from.map_or(0, u32::from) as u64;
        self.0
            .iter()
            .filter(|b| b.height >= from)
            .take(limit.unwrap_or(usize::MAX))
            .try_for_each(|b| f(b.clone()))
    }
}

fn data() -> serde_json::Value {
    serde_json::from_str(include_str!("ycash.json")).unwrap()
}

fn tree_state(v: &serde_json::Value) -> TreeState {
    TreeState {
        network: "main".into(),
        height: v["height"].as_u64().unwrap(),
        hash: v["hash"].as_str().unwrap().into(),
        time: v["time"].as_u64().unwrap() as u32,
        sapling_tree: v["tree"].as_str().unwrap().into(),
        ..Default::default()
    }
}

/// Verifies every shielded signature of a transaction. The network's rules are the same.
fn check_signatures(tx: Transaction) -> bool {
    let data = tx.into_data();
    if data.sprout_bundle().is_some() {
        return false;
    }
    let bundle = data.sapling_bundle().unwrap().clone();
    let unsigned = TransactionData::<Unchecked>::from_parts(
        TxVersion::V4,
        data.consensus_branch_id(),
        data.lock_time(),
        data.expiry_height(),
        data.transparent_bundle().cloned().map(|b| b.map_authorization(Unchecked)),
        None,
        Some(bundle.clone()),
        None,
    )
    .unwrap();
    let hash = PrecomputedSighashData::new(unsigned, &())
        .unwrap()
        .signature_hash(&SignableInput::Shielded)
        .unwrap();
    for spend in bundle.shielded_spends() {
        spend.rk().verify(hash.as_ref(), spend.spend_auth_sig()).unwrap();
    }
    let spends: CommitmentSum = bundle.shielded_spends().iter().map(|s| s.cv()).sum();
    let outputs: CommitmentSum = bundle.shielded_outputs().iter().map(|o| o.cv()).sum();
    (spends - outputs)
        .into_bvk(i64::from(*bundle.value_balance()))
        .verify(hash.as_ref(), &bundle.authorization().binding_sig)
        .unwrap();
    true
}

#[test]
fn network_settings() {
    assert_eq!(MAIN_NETWORK.coin_type(), 347);
    let branch = BranchId::for_height(&MAIN_NETWORK, BlockHeight::from_u32(3_154_000));
    assert_eq!(branch, BranchId::Canopy);
    assert_eq!(u32::from(branch), 0x19bd2d2f);
    assert!(BranchId::try_from(0xe9ff75a6).is_err()); // Zcash's
}

#[test]
fn signatures_of_real_transactions_are_valid() {
    let checked = data()["txs"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|t| {
            let raw = hex::decode(t["raw"].as_str().unwrap()).unwrap();
            let height = BlockHeight::from_u32(t["h"].as_u64().unwrap() as u32);
            let tx = Transaction::read(&raw[..], BranchId::for_height(&MAIN_NETWORK, height)).unwrap();
            assert_eq!(tx.txid().to_string(), t["id"].as_str().unwrap());
            check_signatures(tx)
        })
        .count();
    println!("{checked} transactions checked");
    assert!(checked >= 20);
}

#[test]
fn scans_and_sends() {
    let data = data();
    let before = tree_state(&data["before"]);
    let after = tree_state(&data["after"]);
    let mut rng: Rng = UnwrapErr(SysRng);
    let mut db =
        WalletDb::for_path(":memory:", MAIN_NETWORK, SystemClock, UnwrapErr(SysRng)).unwrap();
    init_wallet_db(&mut db, None).unwrap();
    let seed = SecretVec::new(vec![7; 64]);
    let birthday = AccountBirthday::from_treestate(before.clone(), None).unwrap();
    let (account, usk): (_, UnifiedSpendingKey) =
        db.create_account("test", &seed, &birthday, None).unwrap();

    let blocks: Vec<CompactBlock> = data["blocks"]
        .as_array()
        .unwrap()
        .iter()
        .map(|b| CompactBlock::decode(&hex::decode(b.as_str().unwrap()).unwrap()[..]).unwrap())
        .collect();
    let first = BlockHeight::from_u32(blocks[0].height as u32);
    let last = BlockHeight::from_u32(blocks.last().unwrap().height as u32);
    db.update_chain_tip(last).unwrap();
    let count = blocks.len();
    let last_block = blocks.last().unwrap().clone();
    let state = before.to_chain_state().unwrap();
    scan_cached_blocks(&MAIN_NETWORK, &WithTreeSizes { blocks: &Blocks(blocks), before: &state }, &mut db, first, &state, count).unwrap();

    // The commitment tree must be the one that the network has
    let expected = after.to_chain_state().unwrap().final_sapling_tree().root();
    let root = db
        .with_sapling_tree_mut::<_, _, shardtree::error::ShardTreeError<_>>(|t| {
            t.root_at_checkpoint_id(&last)
        })
        .unwrap();
    assert_eq!(root, Some(expected));

    // A made-up block pays this wallet
    let ufvk = db.get_account(account).unwrap().unwrap().ufvk().unwrap().clone();
    let (_, to) = ufvk.sapling().unwrap().default_address();
    assert!(to.encode(&MAIN_NETWORK).starts_with("ys1"));
    let mut seed_bytes = [0; 32];
    rng.try_fill_bytes(&mut seed_bytes).unwrap();
    let note = to.create_note(NoteValue::from_raw(5_0000_0000), Rseed::AfterZip212(seed_bytes));
    let enc = sapling_note_encryption(None, note.clone(), [0; 512], &mut rng);
    let mut fake = vec![];
    for i in 1..=12u8 {
        let mut b = CompactBlock {
            height: last_block.height + u64::from(i),
            hash: vec![i; 32],
            prev_hash: if i == 1 { last_block.hash.clone() } else { vec![i - 1; 32] },
            time: last_block.time + 75 * u32::from(i),
            ..Default::default()
        };
        if i == 1 {
            b.vtx.push(CompactTx {
                index: 1,
                txid: vec![9; 32],
                outputs: vec![CompactSaplingOutput {
                    cmu: note.cmu().to_bytes().to_vec(),
                    ephemeral_key: SaplingDomain::epk_bytes(enc.epk()).0.to_vec(),
                    ciphertext: enc.encrypt_note_plaintext().0[..52].to_vec(),
                }],
                ..Default::default()
            });
        }
        fake.push(b);
    }
    db.update_chain_tip(last + 12).unwrap();
    let state = after.to_chain_state().unwrap();
    scan_cached_blocks(&MAIN_NETWORK, &WithTreeSizes { blocks: &Blocks(fake), before: &state }, &mut db, last + 1, &state, 12).unwrap();

    let change = MultiOutputChangeStrategy::new(
        StandardFeeRule::Zip317,
        None,
        ShieldedPool::Sapling,
        DustOutputPolicy::default(),
        SplitPolicy::with_min_output_value(
            NonZeroUsize::new(4).unwrap(),
            Zatoshis::const_from_u64(1000_0000),
        ),
    );
    let (taddr, _) = ufvk.p2pkh().map(|t| {
        use zcash_client_backend::keys::transparent::IncomingViewingKey;
        t.derive_external_ivk().unwrap().default_address()
    }).unwrap();
    assert!(taddr.encode(&MAIN_NETWORK).starts_with("s1"));
    for (recipient, send) in [
        (taddr.encode(&MAIN_NETWORK), false), (to.encode(&MAIN_NETWORK), true)] {
        let request = TransactionRequest::new(vec![Payment::new(
            recipient.parse().unwrap(),
            Some(Zatoshis::const_from_u64(1_0000_0000)),
            None,
            None,
            None,
            vec![],
        )
        .unwrap()])
        .unwrap();
        let proposal = propose_transfer::<_, _, _, _, Infallible>(
            &mut db,
            &MAIN_NETWORK,
            account,
            &GreedyInputSelector::new(),
            &change,
            request,
            wallet::ConfirmationsPolicy::default(),
            &SpendPolicy::default(),
            MaxTransactionSize::default(),
            None,
            None,
        )
        .unwrap();
        println!("fee {:?}", proposal.steps().first().balance().fee_required());
        if !send {
            continue;
        }
        let ids = create_proposed_transactions::<_, _, Infallible, _, Infallible, _>(
            &mut db,
            &MAIN_NETWORK,
            &SystemClock,
            &mut rng,
            &MockSpendProver,
            &MockOutputProver,
            &wallet::SpendingKeys::from_unified_spending_key(usk.clone()),
            OvkPolicy::Sender,
            &proposal,
            None,
        )
        .unwrap();
        let tx = db.get_transaction(*ids.first()).unwrap().unwrap();
        assert_eq!(tx.version(), TxVersion::V4);
        assert_eq!(u32::from(tx.consensus_branch_id()), 0x19bd2d2f);
        assert!(tx.orchard_bundle().is_none());
        let mut raw = vec![];
        tx.write(&mut raw).unwrap();
        println!("made {} bytes", raw.len());
        assert!(check_signatures(tx));
    }

    // Transparent coins can be moved to Sapling
    println!("{} {}", taddr.encode(&MAIN_NETWORK), to.encode(&MAIN_NETWORK));
    let coin = WalletTransparentOutput::from_parts(
        transparent::bundle::OutPoint::new([3; 32], 0),
        TxOut::new(Zatoshis::const_from_u64(2_0000_0000), taddr.script().into()),
        Some(last),
        None,
        None,
        None,
    )
    .unwrap();
    db.put_received_transparent_utxo(&coin).unwrap();
    let proposal = propose_shielding::<_, _, _, _, Infallible>(
        &mut db,
        &MAIN_NETWORK,
        &GreedyInputSelector::new(),
        &change,
        Zatoshis::const_from_u64(10_000),
        &[taddr.into()],
        account,
        wallet::ConfirmationsPolicy::default(),
        CoinbaseFilter::AllTransparentOutputs,
        MaxTransactionSize::default(),
        None,
    )
    .unwrap();
    let ids = create_proposed_transactions::<_, _, Infallible, _, Infallible, _>(
        &mut db,
        &MAIN_NETWORK,
        &SystemClock,
        &mut rng,
        &MockSpendProver,
        &MockOutputProver,
        &wallet::SpendingKeys::from_unified_spending_key(usk),
        OvkPolicy::Sender,
        &proposal,
        None,
    )
    .unwrap();
    let tx = db.get_transaction(*ids.first()).unwrap().unwrap();
    assert_eq!(tx.version(), TxVersion::V4);
    assert_eq!(tx.transparent_bundle().unwrap().vin().len(), 1);
    assert!(tx.transparent_bundle().unwrap().vout().is_empty());
    let value = i64::from(*tx.sapling_bundle().unwrap().value_balance());
    println!("shielded {}", -value);
    assert!((-2_0000_0000..-1_9990_0000).contains(&value));
    assert!(check_signatures(tx));
}
