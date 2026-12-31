//! Reads an upload source, failing when the file is changed before it has been read.

use std::{
    fs::{File, Metadata},
    io::{self, ErrorKind, Read, Seek},
    path::Path,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use bytes::Bytes;
use taildrive_core::hash::Sha256Hasher;

use crate::{FfiError, control::StopSignal};

/// Linux and Android stamp files with a clock that advances every 1 to 10 ms.
const CLOCK_TICK: Duration = Duration::from_millis(20);
const COMPARE_BUFFER: usize = 1024 * 1024;

pub(crate) struct UploadSource {
    file: File,
    stamp: Stamp,
    /// Whether the content may have changed without the length and modification time showing it.
    suspect: bool,
}

impl UploadSource {
    pub(crate) fn open(path: &Path) -> Result<Self, FfiError> {
        let file = File::open(path)?;
        let metadata = file.metadata()?;
        if !metadata.is_file() {
            return Err(FfiError::Io {
                message: "upload source must be a regular file".into(),
            });
        }
        let stamp = Stamp::of(&metadata)?;
        Ok(Self {
            suspect: !stamp.reveals_edits_after(SystemTime::now()),
            stamp,
            file,
        })
    }

    pub(crate) fn len(&self) -> u64 {
        self.stamp.len
    }

    /// Reads the next `len` bytes. Fails if the length or modification time shows an edit since
    /// the file was opened. [`Self::confirm`] covers the edits that they do not show.
    pub(crate) fn read(&mut self, len: usize) -> Result<Bytes, FfiError> {
        let mut bytes = vec![0_u8; len];
        match self.file.read_exact(&mut bytes) {
            Err(error) if error.kind() == ErrorKind::UnexpectedEof => return Err(changed()),
            result => result?,
        }
        let now = Stamp::of(&self.file.metadata()?)?;
        if (now.len, now.modified) != (self.stamp.len, self.stamp.modified) {
            return Err(changed());
        }
        self.suspect |= now.changed != self.stamp.changed;
        Ok(bytes.into())
    }

    /// Call after reading the whole file and before the server saves it. When this succeeds, all
    /// that was read, which has the digest `sha256`, belongs to one version of the file.
    ///
    /// Timestamps settle this for most files. Where they cannot, the content is read once more
    /// and compared, because the change time also moves for tags and permissions.
    pub(crate) fn confirm(&mut self, sha256: &str, stop: &StopSignal) -> Result<(), FfiError> {
        if !self.suspect {
            return Ok(());
        }
        self.file.rewind()?;
        let mut hasher = Sha256Hasher::new();
        let mut buffer = vec![0_u8; COMPARE_BUFFER];
        loop {
            if stop.should_stop()? {
                return Err(FfiError::Cancelled);
            }
            match self.file.read(&mut buffer) {
                Ok(0) => break,
                Ok(read) => hasher.update(&buffer[..read]),
                Err(error) if error.kind() == ErrorKind::Interrupted => {}
                Err(error) => return Err(error.into()),
            }
        }
        if hasher.finish() != sha256 {
            return Err(changed());
        }
        Ok(())
    }
}

#[derive(Clone, Copy)]
struct Stamp {
    len: u64,
    modified: SystemTime,
    /// Moves with every edit, even one that restores the modification time.
    changed: Duration,
}

impl Stamp {
    fn of(metadata: &Metadata) -> io::Result<Self> {
        let modified = metadata.modified()?;
        #[cfg(unix)]
        let changed = {
            use std::os::unix::fs::MetadataExt;
            Duration::new(
                metadata.ctime().try_into().unwrap_or_default(),
                metadata.ctime_nsec().try_into().unwrap_or_default(),
            )
        };
        #[cfg(not(unix))]
        let changed = modified.duration_since(UNIX_EPOCH).unwrap_or_default();
        Ok(Self {
            len: metadata.len(),
            modified,
            changed,
        })
    }

    /// Whether every edit made after `now` is certain to move the change time.
    fn reveals_edits_after(&self, now: SystemTime) -> bool {
        // FAT keeps steps of 2 s and exFAT of 10 ms. Neither has a change time of its own, so
        // restoring the modification time hides an edit completely.
        let coarse = self.changed.subsec_nanos().is_multiple_of(1_000_000);
        let settled = (UNIX_EPOCH + self.changed + CLOCK_TICK) < now;
        settled && !coarse
    }
}

/// Shaped like a server error so that clients retry it and show its message. A transport error
/// would make them treat the server as unreachable, and an I/O error is never retried.
fn changed() -> FfiError {
    FfiError::Http {
        status: 409,
        code: "ERR_SOURCE_CHANGED".into(),
        message: "The file changed while it was being uploaded.".into(),
        retryable: true,
    }
}

#[cfg(test)]
mod tests {
    use taildrive_core::hash::sha256_hex;

    use super::*;

    #[test]
    fn only_fine_and_settled_change_times_are_trusted() {
        let now = UNIX_EPOCH + Duration::new(1_800_000_000, 123_456_789);
        let trusted = |changed| {
            let stamp = Stamp {
                len: 1,
                modified: now,
                changed,
            };
            stamp.reveals_edits_after(now)
        };
        assert!(trusted(Duration::new(1_799_999_999, 987_654_321)));
        // Whole seconds as on FAT, and hundredths as on exFAT.
        assert!(!trusted(Duration::new(1_700_000_000, 0)));
        assert!(!trusted(Duration::new(1_700_000_000, 240_000_000)));
        // Another edit in the same tick of the clock would get the same time.
        assert!(!trusted(Duration::new(1_800_000_000, 120_456_789)));
        // Set by a clock that runs ahead of this one.
        assert!(!trusted(Duration::new(1_800_000_009, 123_456_789)));
    }

    #[test]
    fn an_edit_that_no_timestamp_shows_is_found_by_its_content() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("file");
        let read = |edit: &[u8]| {
            std::fs::write(&path, b"AAAA").unwrap();
            let mut source = UploadSource::open(&path).unwrap();
            source.suspect = true;
            let first = source.read(2).unwrap();
            std::fs::write(&path, edit).unwrap();
            // As if both writes had landed in the same tick.
            source.stamp = Stamp::of(&source.file.metadata().unwrap()).unwrap();
            let last = source.read(2).unwrap();
            let digest = sha256_hex([first, last].concat());
            source.confirm(&digest, &StopSignal::default())
        };
        read(b"AAAA").unwrap();
        assert!(matches!(read(b"BBBB"), Err(FfiError::Http { .. })));
    }
}
