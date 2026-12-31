//! Writes downloaded stripes to disk and hashes them in file order.

use std::{
    collections::BTreeMap,
    fs::File,
    io,
    os::unix::fs::FileExt,
    sync::{Arc, mpsc as std_mpsc},
};

use bytes::Bytes;
use taildrive_core::hash::Sha256Hasher;
use tokio::{
    sync::mpsc,
    task::{JoinHandle, spawn_blocking},
};

/// A stripe's index, its offset in the file, and its content.
pub(crate) type Stripe = (usize, u64, Bytes);

/// Maximum in-RAM out-of-order bytes held by the ordered streaming hasher before spilling
/// late-ordered stripes to disk read-back (strictly bounds peak RAM on straggler paths).
const MAX_HASHER_BUFFER_BYTES: usize = 32 * 1024 * 1024;

enum HashSlice {
    Mem(Bytes),
    OnDisk { offset: u64, len: usize },
}

/// The two tasks that every stripe passes through: the writer, then the hasher.
pub(crate) struct StripeSink {
    writer: JoinHandle<io::Result<()>>,
    hasher: JoinHandle<io::Result<(usize, String)>>,
}

impl StripeSink {
    /// Starts both tasks and returns the queue that feeds them. `on_failed_write` runs as soon as
    /// a write fails, when no more stripes are accepted.
    pub(crate) fn start(
        file: Arc<File>,
        queue: usize,
        on_failed_write: impl FnOnce() + Send + 'static,
    ) -> (mpsc::Sender<Stripe>, Self) {
        let (write_tx, write_rx) = mpsc::channel(queue);
        let (hash_tx, hash_rx) = std_mpsc::channel();
        let written = file.clone();
        let writer = spawn_blocking(move || {
            write_stripes(&written, write_rx, hash_tx).inspect_err(|_| on_failed_write())
        });
        let hasher = spawn_blocking(move || hash_stripes(&file, hash_rx));
        (write_tx, Self { writer, hasher })
    }

    /// Call after dropping every sender. Returns once both tasks have ended and released the
    /// file, with the number of stripes hashed and the digest.
    pub(crate) async fn finish(self) -> io::Result<(usize, String)> {
        let (written, hashed) = tokio::join!(self.writer, self.hasher);
        written??;
        hashed?
    }
}

/// Writes stripes at their offsets and passes each one on to the hasher.
fn write_stripes(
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
fn hash_stripes(file: &File, stripes: std_mpsc::Receiver<Stripe>) -> io::Result<(usize, String)> {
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

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn a_failed_write_still_waits_for_the_hasher() {
        let file = Arc::new(tempfile::tempfile().unwrap());
        let (stripes, sink) = StripeSink::start(file.clone(), 4, || {});
        // Enough work to keep the hasher busy long after the write that fails.
        let content = Bytes::from(vec![7; 8 * 1024 * 1024]);
        for index in 0..8 {
            stripes.send((index, 0, content.clone())).await.unwrap();
        }
        stripes.send((8, u64::MAX, content)).await.unwrap();
        drop(stripes);
        sink.finish().await.unwrap_err();
        assert_eq!(Arc::strong_count(&file), 1, "a task still holds the file");
    }
}
