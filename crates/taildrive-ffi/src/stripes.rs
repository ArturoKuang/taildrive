//! Writes downloaded stripes to disk and hashes them in file order.

use std::{collections::BTreeMap, fs::File, io, os::unix::fs::FileExt, sync::mpsc as std_mpsc};

use bytes::Bytes;
use taildrive_core::hash::Sha256Hasher;
use tokio::sync::mpsc;

/// A stripe's index, its offset in the file, and its content.
pub(crate) type Stripe = (usize, u64, Bytes);

/// Maximum in-RAM out-of-order bytes held by the ordered streaming hasher before spilling
/// late-ordered stripes to disk read-back (strictly bounds peak RAM on straggler paths).
const MAX_HASHER_BUFFER_BYTES: usize = 32 * 1024 * 1024;

enum HashSlice {
    Mem(Bytes),
    OnDisk { offset: u64, len: usize },
}

/// Writes stripes at their offsets and passes each one on to the hasher.
pub(crate) fn write_stripes(
    file: &File,
    mut stripes: mpsc::Receiver<Stripe>,
    written_tx: std_mpsc::Sender<Stripe>,
) -> io::Result<()> {
    while let Some((idx, start, bytes)) = stripes.blocking_recv() {
        let mut written = 0usize;
        while written < bytes.len() {
            let n = file.write_at(&bytes[written..], start + written as u64)?;
            if n == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::WriteZero,
                    "failed to write download stripe",
                ));
            }
            written += n;
        }
        // Send after `write_at` completes so any spill-to-disk fallback always sees valid bytes.
        let _ = written_tx.send((idx, start, bytes));
    }
    Ok(())
}

/// Hashes stripes in file order. Returns how many it hashed and the digest.
pub(crate) fn hash_stripes(
    file: &File,
    stripes: std_mpsc::Receiver<Stripe>,
) -> io::Result<(usize, String)> {
    let mut hasher = Sha256Hasher::new();
    let mut expected_idx = 0usize;
    let mut pending: BTreeMap<usize, HashSlice> = BTreeMap::new();
    let mut buffered_bytes = 0usize;
    let mut spill_buf = Vec::new();

    while let Ok((idx, offset, bytes)) = stripes.recv() {
        if idx == expected_idx {
            hasher.update(&bytes);
            expected_idx += 1;
            while let Some(entry) = pending.remove(&expected_idx) {
                match entry {
                    HashSlice::Mem(b) => {
                        buffered_bytes = buffered_bytes.saturating_sub(b.len());
                        hasher.update(&b);
                    }
                    HashSlice::OnDisk { offset, len } => {
                        if spill_buf.len() < len {
                            spill_buf.resize(len, 0);
                        }
                        read_exact_at(file, &mut spill_buf[..len], offset)?;
                        hasher.update(&spill_buf[..len]);
                    }
                }
                expected_idx += 1;
            }
        } else if buffered_bytes + bytes.len() <= MAX_HASHER_BUFFER_BYTES {
            buffered_bytes += bytes.len();
            pending.insert(idx, HashSlice::Mem(bytes));
        } else {
            pending.insert(
                idx,
                HashSlice::OnDisk {
                    offset,
                    len: bytes.len(),
                },
            );
        }
    }
    Ok((expected_idx, hasher.finish()))
}

fn read_exact_at(file: &File, buf: &mut [u8], mut offset: u64) -> io::Result<()> {
    let mut filled = 0usize;
    while filled < buf.len() {
        let n = file.read_at(&mut buf[filled..], offset)?;
        if n == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "unexpected EOF while hashing spilled download stripe",
            ));
        }
        filled += n;
        offset += n as u64;
    }
    Ok(())
}
