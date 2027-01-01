//! Upload request bodies, and the timeout that follows their progress.

use std::{
    future::Future,
    pin::Pin,
    pin::pin,
    sync::{
        Arc,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};

use bytes::Bytes;
use futures_util::{Stream, StreamExt, TryStreamExt, future, stream};
use reqwest::{Body, header::CONTENT_LENGTH};
use tokio::time::{Instant, sleep_until};

use crate::client::ClientError;

/// Progress is counted in slices of this size, each when the socket has taken all of it. A
/// connection counts as moving while it takes at least one slice per timeout.
const SLICE_BYTES: usize = 16 * 1024;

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
        let chunks = stream::once(future::ready(Ok::<_, BoxError>(bytes)));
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
        let sent = Arc::new(Sent::new());
        let progress = UploadProgress { sent: sent.clone() };
        let body = if self.content_length == 0 {
            Body::default()
        } else {
            Body::wrap_stream(
                self.chunks
                    .map_ok(move |chunk| slices(chunk, sent.clone()))
                    .try_flatten(),
            )
        };
        let request = request
            .header(CONTENT_LENGTH, self.content_length)
            .header("x-content-sha256", self.sha256)
            .body(body);
        (request, progress)
    }
}

fn slices(
    mut chunk: Bytes,
    sent: Arc<Sent>,
) -> impl Stream<Item = Result<Bytes, BoxError>> + Send + 'static {
    stream::iter(std::iter::from_fn(move || {
        let data = chunk.split_to(chunk.len().min(SLICE_BYTES));
        let sent = sent.clone();
        (!data.is_empty()).then(|| Ok(Bytes::from_owner(Slice { data, sent })))
    }))
}

/// Part of a body. The transport drops it once the socket has taken its last byte.
struct Slice {
    data: Bytes,
    sent: Arc<Sent>,
}

impl AsRef<[u8]> for Slice {
    fn as_ref(&self) -> &[u8] {
        &self.data
    }
}

impl Drop for Slice {
    fn drop(&mut self) {
        self.sent.moved();
    }
}

/// When the socket last took a part of the body.
struct Sent {
    started: Instant,
    last_ms: AtomicU64,
}

impl Sent {
    fn new() -> Self {
        Self {
            started: Instant::now(),
            last_ms: AtomicU64::new(0),
        }
    }

    fn moved(&self) {
        let elapsed = u64::try_from(self.started.elapsed().as_millis()).unwrap_or(u64::MAX);
        self.last_ms.fetch_max(elapsed, Ordering::Relaxed);
    }

    /// When the connection counts as stalled unless it moves before then.
    fn deadline(&self, stall: Duration) -> Instant {
        self.started + Duration::from_millis(self.last_ms.load(Ordering::Relaxed)) + stall
    }
}

/// Follows an upload body on its way to the socket.
pub(crate) struct UploadProgress {
    sent: Arc<Sent>,
}

impl UploadProgress {
    /// Runs `request`, failing once the socket has taken nothing for `stall`.
    ///
    /// A slow connection looks just like a dead one while it delivers what the system has
    /// buffered, and after the last byte the server cannot answer before that. How much is
    /// buffered cannot be told, so `stall` must be long enough for all of it.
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
        let mut request = pin!(request);
        let mut deadline = self.sent.deadline(stall);
        loop {
            tokio::select! {
                result = &mut request => return result,
                () = sleep_until(deadline) => {}
            }
            let moved = self.sent.deadline(stall);
            if moved <= Instant::now() {
                return Err(ClientError::UploadStalled(stall));
            }
            deadline = moved;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    use crate::client::UPLOAD_MIN_STALL_TIMEOUT as STALL;

    const KIB: u64 = 1024;
    const MIB: u64 = 1024 * KIB;

    /// Sends a body over a connection that delivers `rate` bytes per second. Its send buffer
    /// reports room only once a third of it is free. The server answers the last byte at once.
    async fn upload_at(rate: u64, length: u64, buffer: u64) -> Result<(), ClientError> {
        let time_for = |bytes: u64| Duration::from_secs_f64(bytes as f64 / rate as f64);
        let sent = Arc::new(Sent::new());
        let body = Bytes::from(vec![7; usize::try_from(length).unwrap()]);
        let mut slices = pin!(slices(body, sent.clone()));
        let request = async {
            let mut buffered = 0;
            while let Some(slice) = slices.next().await {
                let slice = slice.unwrap();
                let mut rest = slice.len() as u64;
                while rest > buffer - buffered {
                    rest -= buffer - buffered;
                    tokio::time::sleep(time_for(buffer / 3)).await;
                    buffered = buffer - buffer / 3;
                }
                buffered += rest;
            }
            tokio::time::sleep(time_for(buffered)).await;
            Ok(())
        };
        UploadProgress { sent }.run(Some(STALL), request).await
    }

    /// From a new connection's buffer on macOS, 128 KiB, to the most that systems let it grow to.
    #[tokio::test(start_paused = true)]
    async fn a_slow_connection_is_not_stalled() {
        for (buffer, rate) in [
            (128 * KIB, KIB),
            (512 * KIB, 3 * KIB),
            (MIB, 6 * KIB),
            (4 * MIB, 24 * KIB),
        ] {
            for length in [KIB, 100 * KIB, 512 * KIB, 600 * KIB, MIB, 4 * MIB, 16 * MIB] {
                let result = upload_at(rate, length, buffer).await;
                assert!(
                    result.is_ok(),
                    "{length} bytes, buffer of {buffer}: {result:?}"
                );
            }
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_silent_server_is_given_up() {
        for length in [0, 16, MIB, 16 * MIB] {
            let sent = Arc::new(Sent::new());
            let request = async {
                let body = Bytes::from(vec![7; usize::try_from(length).unwrap()]);
                let mut slices = pin!(slices(body, sent.clone()));
                while slices.next().await.is_some() {
                    tokio::time::sleep(Duration::from_millis(1)).await;
                }
                std::future::pending::<Result<(), ClientError>>().await
            };
            let progress = UploadProgress { sent: sent.clone() };
            let error = progress.run(Some(STALL), request).await.unwrap_err();
            assert!(matches!(error, ClientError::UploadStalled(_)), "{error}");
            let last_sent = Duration::from_millis(sent.last_ms.load(Ordering::Relaxed));
            let waited = sent.started.elapsed() - last_sent;
            assert!(
                waited >= STALL && waited < STALL + Duration::from_secs(1),
                "{length}: {waited:?}"
            );
        }
    }
}
