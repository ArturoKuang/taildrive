//! Upload request bodies, and the timeout that follows their progress.

use std::{future::Future, pin::Pin, pin::pin, time::Duration};

use bytes::Bytes;
use futures_util::{Stream, StreamExt, TryStreamExt, stream};
use reqwest::{Body, header::CONTENT_LENGTH};
use tokio::{sync::watch, time::timeout};

use crate::client::ClientError;

/// Largest slice handed to the transport at once. Each slice taken counts as progress.
const CHUNK_BYTES: usize = 256 * 1024;
/// Once the transport has taken the whole body, up to this much may still sit in its buffers.
const BUFFERED_BYTES: u64 = 1024 * 1024;
/// Slowest rate at which those buffers are expected to drain.
const MIN_DRAIN_BYTES_PER_SEC: u64 = 16 * 1024;

type BoxError = Box<dyn std::error::Error + Send + Sync>;

pub struct UploadBody {
    content_length: u64,
    sha256: String,
    chunks: Pin<Box<dyn Stream<Item = Result<Bytes, BoxError>> + Send>>,
}

impl UploadBody {
    pub fn from_bytes(bytes: Bytes) -> Self {
        let sha256 = crate::hash::sha256_hex(&bytes);
        Self::with_sha256(bytes, sha256)
    }

    /// Like [`Self::from_bytes`] for a caller that already knows the digest.
    pub fn with_sha256(bytes: Bytes, sha256: String) -> Self {
        let content_length = bytes.len() as u64;
        let chunks = stream::unfold(bytes, |mut rest| {
            let chunk = rest.split_to(rest.len().min(CHUNK_BYTES));
            std::future::ready((!chunk.is_empty()).then_some((Ok::<_, BoxError>(chunk), rest)))
        });
        Self::streaming(content_length, sha256, chunks)
    }

    pub fn streaming<S, E>(content_length: u64, sha256: String, stream: S) -> Self
    where
        S: Stream<Item = Result<Bytes, E>> + Send + 'static,
        E: Into<BoxError> + 'static,
    {
        Self {
            content_length,
            sha256,
            chunks: stream.map_err(Into::into).boxed(),
        }
    }

    /// Attaches the body to `request`. Send the result through [`UploadProgress::run`].
    pub(crate) fn attach(
        self,
        request: reqwest::RequestBuilder,
    ) -> (reqwest::RequestBuilder, UploadProgress) {
        let (taken, _) = watch::channel(0_u64);
        let progress = UploadProgress {
            content_length: self.content_length,
            taken: taken.clone(),
        };
        let body = if self.content_length == 0 {
            Body::default()
        } else {
            Body::wrap_stream(self.chunks.inspect_ok(move |chunk| {
                taken.send_modify(|total| *total += chunk.len() as u64);
            }))
        };
        let request = request
            .header(CONTENT_LENGTH, self.content_length)
            .header("x-content-sha256", self.sha256)
            .body(body);
        (request, progress)
    }
}

/// How much of an upload body the transport has taken.
pub(crate) struct UploadProgress {
    content_length: u64,
    taken: watch::Sender<u64>,
}

impl UploadProgress {
    /// Runs `request`, failing once the connection makes no progress for `stall`.
    ///
    /// reqwest's `read_timeout` cannot do this: it runs from the start of the request to the
    /// response headers, which caps the time to send the body however fast it is moving.
    pub(crate) async fn run<T>(
        self,
        stall: Option<Duration>,
        request: impl Future<Output = Result<T, ClientError>>,
    ) -> Result<T, ClientError> {
        let Some(stall) = stall else {
            return request.await;
        };
        let drain = Duration::from_millis(
            self.content_length.min(BUFFERED_BYTES) * 1000 / MIN_DRAIN_BYTES_PER_SEC,
        );
        let mut taken = self.taken.subscribe();
        let mut request = pin!(request);
        loop {
            let sending = *taken.borrow_and_update() < self.content_length;
            let limit = if sending { stall } else { stall + drain };
            tokio::select! {
                result = &mut request => return result,
                moved = timeout(limit, taken.changed()) => {
                    if moved.is_err() {
                        return Err(ClientError::UploadStalled(limit));
                    }
                }
            }
        }
    }
}
