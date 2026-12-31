//! A streaming response may open more blocks after its path has been replaced.
//! Pin only its immutable object key, never the metadata lock or a write permit.
use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
};

use super::{ApiResult, Drive, Entry, HeaderMap, OpenOutcome, StreamExt};

#[derive(Default)]
pub(super) struct Reads(Mutex<HashMap<String, Readers>>);

#[derive(Default)]
struct Readers {
    count: usize,
    retired: bool,
}

struct Lease {
    drive: Arc<Drive>,
    key: String,
}

impl Drive {
    // Called under reservations.read(), before a writer can retire the key.
    pub(super) async fn open_pinned(
        self: &Arc<Self>,
        entry: Entry,
        headers: &HeaderMap,
    ) -> ApiResult<OpenOutcome> {
        let opened = self.stream.open_entry(entry, headers).await?;
        let OpenOutcome::Stream(entry, range, body) = opened else {
            return Ok(opened);
        };
        let key = entry.key.clone().expect("opened stream has a key");
        self.reads
            .0
            .lock()
            .expect("read leases")
            .entry(key.clone())
            .or_default()
            .count += 1;
        let lease = Lease {
            drive: self.clone(),
            key,
        };
        let pinned = body.map(move |chunk| {
            let _hold = &lease;
            chunk
        });
        Ok(OpenOutcome::Stream(entry, range, Box::pin(pinned)))
    }
}

impl Reads {
    pub(super) fn defer_if_reading(&self, key: &str) -> bool {
        let mut reads = self.0.lock().expect("read leases");
        if let Some(readers) = reads.get_mut(key) {
            readers.retired = true;
            return true;
        }
        false
    }
}

impl Drop for Lease {
    fn drop(&mut self) {
        let mut reads = self.drive.reads.0.lock().expect("read leases");
        let readers = reads.get_mut(&self.key).expect("registered read lease");
        readers.count -= 1;
        if readers.count == 0 {
            let retired = readers.retired;
            reads.remove(&self.key);
            if retired {
                let drive = self.drive.clone();
                self.drive.tasks.spawn(async move {
                    drive.mark_and_collect_garbage().await;
                });
            }
        }
    }
}
