//! A rejected upload is answered before its body arrives. Closing the socket at that point resets
//! the connection, and a client that is still sending never sees the answer.

use std::{
    pin::Pin,
    sync::Arc,
    task::{Context, Poll, ready},
    time::Duration,
};

use axum::body::{Body, BodyDataStream};
use bytes::Bytes;
use futures_util::{Stream, StreamExt};
use tokio::{
    runtime::Handle,
    sync::watch,
    time::{sleep, timeout},
};

/// Four parts of the largest size. Bigger rejected bodies are still cut off.
const MAX_DISCARD_BYTES: usize = 64 * 1024 * 1024;
const MAX_DISCARD_TIME: Duration = Duration::from_secs(30);
/// While the server stops, a client that sends nothing for this long is given up.
const STOPPING_MAX_SILENCE: Duration = Duration::from_secs(1);

/// Tells the tasks that throw rejected bodies away when the server stops.
#[derive(Clone)]
pub(crate) struct Discards(Arc<watch::Sender<bool>>);

impl Discards {
    pub(crate) fn new() -> Self {
        Self(Arc::new(watch::Sender::new(false)))
    }

    /// From now on, gives up rejected bodies that no longer arrive. Their clients may have vanished
    /// without the socket closing, and an open connection delays the shutdown. Dropping the body
    /// wakes the connection, which then closes.
    pub(crate) fn stop(&self) {
        self.0.send_replace(true);
    }
}

/// Streams a request body. If it is dropped early, the rest is read and thrown away.
pub(crate) struct UploadBody {
    body: Option<BodyDataStream>,
    discards: Discards,
}

impl UploadBody {
    pub(crate) fn new(body: Body, discards: &Discards) -> Self {
        Self {
            body: Some(body.into_data_stream()),
            discards: discards.clone(),
        }
    }
}

impl Stream for UploadBody {
    type Item = Result<Bytes, axum::Error>;

    fn poll_next(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<Option<Self::Item>> {
        let Some(body) = self.body.as_mut() else {
            return Poll::Ready(None);
        };
        let chunk = ready!(body.poll_next_unpin(cx));
        if !matches!(chunk, Some(Ok(_))) {
            self.body = None;
        }
        Poll::Ready(chunk)
    }
}

impl Drop for UploadBody {
    fn drop(&mut self) {
        if let Some(body) = self.body.take()
            && let Ok(runtime) = Handle::try_current()
        {
            runtime.spawn(timeout(
                MAX_DISCARD_TIME,
                discard(body, self.discards.0.subscribe()),
            ));
        }
    }
}

async fn discard(mut body: BodyDataStream, mut stopping: watch::Receiver<bool>) {
    let mut seen = 0;
    loop {
        let chunk = tokio::select! {
            chunk = body.next() => chunk,
            () = silent_while_stopping(&mut stopping) => return,
        };
        let Some(Ok(chunk)) = chunk else { return };
        seen += chunk.len();
        if seen > MAX_DISCARD_BYTES {
            return;
        }
    }
}

async fn silent_while_stopping(stopping: &mut watch::Receiver<bool>) {
    let _ = stopping.wait_for(|stopping| *stopping).await;
    sleep(STOPPING_MAX_SILENCE).await;
}
