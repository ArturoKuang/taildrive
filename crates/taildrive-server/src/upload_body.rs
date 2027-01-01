//! A rejected upload is answered before its body arrives. Closing the socket at that point resets
//! the connection, and a client that is still sending never sees the answer.

use std::{
    pin::Pin,
    task::{Context, Poll, ready},
    time::Duration,
};

use axum::body::{Body, BodyDataStream};
use bytes::Bytes;
use futures_util::{Stream, StreamExt};
use tokio::{runtime::Handle, time::timeout};

/// Four parts of the largest size. Bigger rejected bodies are still cut off.
const MAX_DISCARD_BYTES: usize = 64 * 1024 * 1024;
const MAX_DISCARD_TIME: Duration = Duration::from_secs(30);

/// Streams a request body. If it is dropped early, the rest is read and thrown away.
pub(crate) struct UploadBody(Option<BodyDataStream>);

impl UploadBody {
    pub(crate) fn new(body: Body) -> Self {
        Self(Some(body.into_data_stream()))
    }
}

impl Stream for UploadBody {
    type Item = Result<Bytes, axum::Error>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        let Some(body) = self.0.as_mut() else {
            return Poll::Ready(None);
        };
        let chunk = ready!(body.poll_next_unpin(cx));
        if !matches!(chunk, Some(Ok(_))) {
            self.0 = None;
        }
        Poll::Ready(chunk)
    }
}

impl Drop for UploadBody {
    fn drop(&mut self) {
        if let Some(body) = self.0.take()
            && let Ok(runtime) = Handle::try_current()
        {
            runtime.spawn(timeout(MAX_DISCARD_TIME, discard(body)));
        }
    }
}

async fn discard(mut body: BodyDataStream) {
    let mut seen = 0;
    while let Some(Ok(chunk)) = body.next().await {
        seen += chunk.len();
        if seen > MAX_DISCARD_BYTES {
            return;
        }
    }
}
