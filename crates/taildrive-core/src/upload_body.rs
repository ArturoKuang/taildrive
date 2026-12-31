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
/// What a new connection's send buffer may hold: 128 KiB on macOS, up to 512 KiB on Android.
const INITIAL_BUFFER: u64 = 512 * 1024;
/// What the system lets that buffer grow to on a fast connection.
const MAX_BUFFER: u64 = 4 * 1024 * 1024;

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
        self.sent.add(self.data.len());
    }
}

/// How much of a body the socket has taken, and when it last took some.
struct Sent {
    started: Instant,
    bytes: AtomicU64,
    last_ms: AtomicU64,
}

impl Sent {
    fn new() -> Self {
        Self {
            started: Instant::now(),
            bytes: AtomicU64::new(0),
            last_ms: AtomicU64::new(0),
        }
    }

    fn add(&self, bytes: usize) {
        let elapsed = u64::try_from(self.started.elapsed().as_millis()).unwrap_or(u64::MAX);
        self.last_ms.fetch_max(elapsed, Ordering::Relaxed);
        self.bytes.fetch_add(bytes as u64, Ordering::Relaxed);
    }

    /// When the connection counts as stalled unless it moves before then.
    fn deadline(&self, stall: Duration) -> Instant {
        let elapsed = Duration::from_millis(self.last_ms.load(Ordering::Relaxed));
        let accepted = self.bytes.load(Ordering::Relaxed);
        self.started + elapsed + stall + drain_time(stall, accepted, elapsed)
    }
}

/// How long the connection may need to deliver what its send buffer holds after taking `accepted`
/// bytes in `elapsed`. The socket takes nothing new during that time, and after the last byte the
/// server cannot answer before it.
///
/// The size of the buffer is not known, so this assumes the largest one likely at that point, and
/// that it drains at the pace seen so far. Without a known pace, and at most, it allows twice
/// `stall` for [`INITIAL_BUFFER`] bytes, and proportionately less for fewer.
fn drain_time(stall: Duration, accepted: u64, elapsed: Duration) -> Duration {
    // The buffer grows with the connection, to about three quarters of everything taken so far.
    let buffered = ((INITIAL_BUFFER + 3 * accepted) / 4)
        .min(MAX_BUFFER)
        .min(accepted);
    let delivered = accepted - buffered;
    let at_slowest = stall.mul_f64(2.0 * (buffered as f64 / INITIAL_BUFFER as f64).min(1.0));
    if delivered == 0 {
        return at_slowest;
    }
    let at_pace = elapsed.as_secs_f64() * (buffered as f64 / delivered as f64);
    Duration::try_from_secs_f64(at_pace).map_or(at_slowest, |time| time.min(at_slowest))
}

/// Follows an upload body on its way to the socket.
pub(crate) struct UploadProgress {
    sent: Arc<Sent>,
}

impl UploadProgress {
    /// Runs `request`, failing once the connection makes no progress for `stall`, plus the time
    /// that data already in the send buffer may need.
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

    const STALL: Duration = Duration::from_secs(30);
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

    #[tokio::test(start_paused = true)]
    async fn a_slow_connection_is_not_stalled() {
        for (buffer, rate) in [(128 * KIB, 4 * KIB), (INITIAL_BUFFER, 6 * KIB)] {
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
    async fn a_silent_server_is_given_up_in_proportion_to_the_body() {
        for (length, most) in [(16, 31), (64 * KIB, 40), (MIB, 31), (16 * MIB, 31)] {
            let sent = Arc::new(Sent::new());
            let request = async {
                let body = Bytes::from(vec![7; usize::try_from(length).unwrap()]);
                let mut slices = pin!(slices(body, sent.clone()));
                while let Some(slice) = slices.next().await {
                    // 100 MiB/s
                    let time = slice.unwrap().len() as f64 / (100 * MIB) as f64;
                    tokio::time::sleep(Duration::from_secs_f64(time)).await;
                }
                std::future::pending::<Result<(), ClientError>>().await
            };
            let progress = UploadProgress { sent: sent.clone() };
            let error = progress.run(Some(STALL), request).await.unwrap_err();
            assert!(matches!(error, ClientError::UploadStalled(_)), "{error}");
            let last_sent = Duration::from_millis(sent.last_ms.load(Ordering::Relaxed));
            let waited = sent.started.elapsed() - last_sent;
            assert!(
                waited >= STALL && waited <= Duration::from_secs(most),
                "{length}: {waited:?}"
            );
        }
    }

    #[test]
    fn the_extra_time_is_bounded() {
        for accepted in [0, 1, 512 * KIB, 4 * MIB, 1024 * MIB, 1 << 50] {
            let drain = drain_time(STALL, accepted, Duration::from_secs(1 << 40));
            assert!(drain <= 2 * STALL, "{accepted}: {drain:?}");
        }
    }
}
