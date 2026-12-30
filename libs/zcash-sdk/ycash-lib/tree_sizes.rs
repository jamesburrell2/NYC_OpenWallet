//! Ycash's servers don't say how large the Sapling tree is after each block, which the scan needs
//! to know where a coin is in the tree. It follows from the tree before the first block.

use zcash_client_backend::{
    data_api::chain::{BlockSource, ChainState, error::Error},
    proto::compact_formats::{ChainMetadata, CompactBlock},
};
use zcash_protocol::consensus::BlockHeight;

/// The blocks of a source, starting right after `before`, with the tree sizes filled in.
pub struct WithTreeSizes<'a, S> {
    pub blocks: &'a S,
    pub before: &'a ChainState,
}

impl<S: BlockSource> BlockSource for WithTreeSizes<'_, S> {
    type Error = S::Error;

    fn with_blocks<F, W>(
        &self,
        from_height: Option<BlockHeight>,
        limit: Option<usize>,
        mut with_block: F,
    ) -> Result<(), Error<W, Self::Error>>
    where
        F: FnMut(CompactBlock) -> Result<(), Error<W, Self::Error>>,
    {
        let first = self.before.block_height() + 1;
        // The sizes are only known when nothing is left out
        let mut size = u32::try_from(self.before.final_sapling_tree().tree_size())
            .ok()
            .filter(|_| from_height == Some(first));
        let mut next = u64::from(u32::from(first));
        self.blocks.with_blocks(from_height, limit, |mut block| {
            let outputs = block.vtx.iter().map(|tx| tx.outputs.len()).sum::<usize>();
            size = size
                .filter(|_| block.height == next)
                .and_then(|s| s.checked_add(u32::try_from(outputs).ok()?));
            next += 1;
            if block.chain_metadata.is_none() {
                block.chain_metadata = size.map(|sapling_commitment_tree_size| ChainMetadata {
                    sapling_commitment_tree_size,
                    ..Default::default()
                });
            }
            with_block(block)
        })
    }
}
