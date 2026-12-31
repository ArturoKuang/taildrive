//! Reads an upload source, failing when the file is changed before it has been read.

use std::{
    fs::File,
    io::{ErrorKind, Read},
    path::Path,
    time::SystemTime,
};

use bytes::Bytes;

use crate::FfiError;

pub(crate) struct UploadSource {
    file: File,
    len: u64,
    modified: SystemTime,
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
        Ok(Self {
            len: metadata.len(),
            modified: metadata.modified()?,
            file,
        })
    }

    pub(crate) fn len(&self) -> u64 {
        self.len
    }

    /// Reads the next `len` bytes. When this succeeds, everything read so far belongs to the
    /// version of the file that was opened.
    pub(crate) fn read(&mut self, len: usize) -> Result<Bytes, FfiError> {
        let mut bytes = vec![0_u8; len];
        match self.file.read_exact(&mut bytes) {
            Err(error) if error.kind() == ErrorKind::UnexpectedEof => return Err(changed()),
            result => result?,
        }
        let metadata = self.file.metadata()?;
        if metadata.len() != self.len || metadata.modified()? != self.modified {
            return Err(changed());
        }
        Ok(bytes.into())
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
