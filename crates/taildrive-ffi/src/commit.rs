//! Decides whether an upload saved its file, for uploads in one request and in parts alike.
//!
//! - A success reply counts, also after the upload was cancelled.
//! - A refusal stands. The exception is one that says that another upload was first: if the server
//!   has the very content of this upload at that moment, there is nothing left to do. An upload
//!   gets such a refusal when it repeats an attempt that was saved but whose reply was lost.
//! - Without a reply, the stored content tells. It counts once this upload can no longer replace
//!   it: the server has ended its session, or its condition does not allow it to. Otherwise a
//!   repeated upload of the same content could report the version that it is about to replace.
//!
//! So the result always describes a stored version with the content of this upload, but not
//! always one that this upload stored. When an earlier attempt or another device did, `version`
//! and `updated_at` are from then. The apps may record it as their baseline either way: they
//! compare the SHA-256 and the ETag, which both depend on nothing but the content.

use std::{
    future::{Future, pending},
    pin::pin,
    time::Duration,
};

use taildrive_core::{
    client::{ClientError, TailDriveClient, WriteCondition},
    models::{FileItem, UploadResponse},
    path::parent_path,
};
use tokio::time::{sleep, timeout};

use crate::{FfiError, control::StopSignal, leftovers::Session};

/// How long to look for the result of an upload that the server may be saving. A server that has
/// not read anything yet gets this time too. The system takes a small file at once and delivers it
/// even after the client hangs up, so such an upload may still be saved, and to call it cancelled
/// would be worse than the wait.
const SETTLE_TIMEOUT: Duration = Duration::from_secs(3);
/// How long one look at the remote file may take.
const LOOKUP_TIMEOUT: Duration = Duration::from_secs(2);
const LOOKUP_INTERVAL: Duration = Duration::from_millis(500);
const PAGE: u16 = 1000;

/// A file whose content the server may have by now.
pub(crate) struct Uploaded<'a> {
    pub(crate) client: &'a TailDriveClient,
    pub(crate) remote: &'a str,
    pub(crate) sha256: &'a str,
    pub(crate) condition: WriteCondition<'a>,
}

impl Uploaded<'_> {
    /// Awaits the reply to `put`, a single request with the whole file. If the upload is
    /// cancelled or the reply is lost once the server may be saving the file, this looks for
    /// the result a little longer.
    pub(crate) async fn settle(
        &self,
        stop: &StopSignal,
        put: impl Future<Output = Result<UploadResponse, ClientError>>,
    ) -> Result<UploadResponse, FfiError> {
        let mut put = pin!(put);
        let lost = tokio::select! {
            biased;
            reply = &mut put => match reply {
                Ok(response) => return Ok(response),
                Err(error) if is_answer(&error) => return self.refused(stop, error).await,
                Err(error) => Some(error.into()),
            },
            () = stop.cancelled() => None,
        };
        let reply_is_lost = lost.is_some();
        let error = stop.reason(lost.unwrap_or(FfiError::Cancelled));
        if !stop.may_have_committed() {
            return Err(error);
        }
        let reply = async {
            if !reply_is_lost {
                match put.await {
                    Ok(response) => return Some(response),
                    Err(error) if is_answer(&error) => return self.refused(stop, error).await.ok(),
                    Err(_) => {}
                }
            }
            pending().await
        };
        let saved = async {
            loop {
                match self.look_up().await {
                    Some(response) if !self.may_replace(&response.item) => return Some(response),
                    _ => sleep(LOOKUP_INTERVAL).await,
                }
            }
        };
        let settled = async {
            tokio::select! {
                response = reply => response,
                response = saved => response,
            }
        };
        let settled = timeout(SETTLE_TIMEOUT, settled).await;
        settled.ok().flatten().ok_or(error)
    }

    /// Awaits the reply to `complete`, which has the server save a file that it has in parts.
    /// Without success this hangs up, so that the server does not start to save the file, and
    /// ends the session with `discard`. The server removes the session when it saves the file,
    /// and it cannot save the file without one.
    pub(crate) async fn settle_session(
        &self,
        stop: &StopSignal,
        complete: impl Future<Output = Result<UploadResponse, ClientError>>,
        discard: impl Future<Output = Session>,
    ) -> Result<UploadResponse, FfiError> {
        let lost = tokio::select! {
            biased;
            reply = complete => match reply {
                Ok(response) => return Ok(response),
                Err(error) if is_answer(&error) => {
                    discard.await;
                    return self.refused(stop, error).await;
                }
                Err(error) => error.into(),
            },
            () = stop.cancelled() => FfiError::Cancelled,
        };
        if discard.await != Session::Unknown
            && let Some(response) = self.look_up().await
        {
            return Ok(response);
        }
        Err(stop.reason(lost))
    }

    async fn refused(
        &self,
        stop: &StopSignal,
        refusal: ClientError,
    ) -> Result<UploadResponse, FfiError> {
        if came_second(&refusal)
            && let Some(response) = self.look_up().await
        {
            return Ok(response);
        }
        Err(stop.reason(refusal.into()))
    }

    /// Whether the condition of this upload lets it replace `stored`.
    fn may_replace(&self, stored: &FileItem) -> bool {
        match self.condition {
            WriteCondition::Overwrite => true,
            WriteCondition::CreateOnly => false,
            WriteCondition::IfMatch(tags) => {
                let tag = stored.etag.as_deref();
                tags.trim() == "*" || tag.is_none_or(|tag| tags.contains(tag))
            }
        }
    }

    /// What the server would have replied, if the remote file has this content.
    async fn look_up(&self) -> Option<UploadResponse> {
        let found = timeout(LOOKUP_TIMEOUT, self.find()).await;
        found.ok()?.ok()?
    }

    async fn find(&self) -> Result<Option<UploadResponse>, ClientError> {
        let head = self.client.head_file(self.remote).await?;
        let sha256 = head.headers().get("x-content-sha256");
        if sha256.is_none_or(|sha256| sha256.as_bytes() != self.sha256.as_bytes()) {
            return Ok(None);
        }
        let folder = parent_path(self.remote);
        let mut cursor = None;
        loop {
            let page = self
                .client
                .list_files(folder, cursor.as_deref(), Some(PAGE));
            let page = page.await?;
            let item = page.items.into_iter().find(|item| item.path == self.remote);
            if let Some(item) = item {
                if item.sha256.as_deref() != Some(self.sha256) {
                    return Ok(None);
                }
                let quota = self.client.health().await?.quota;
                return Ok(Some(UploadResponse { item, quota }));
            }
            cursor = page.next_cursor;
            if cursor.is_none() {
                return Ok(None);
            }
        }
    }
}

/// Whether the server itself replied, and so did not save the file. A gateway in front of it
/// reports a lost reply as 502 or 504.
fn is_answer(error: &ClientError) -> bool {
    match error {
        ClientError::Api { status, .. } | ClientError::UnexpectedStatus(status) => {
            !matches!(status.as_u16(), 502 | 504)
        }
        _ => false,
    }
}

/// Whether the server refused an upload because another one was first: the path has another
/// version than the condition names, or the file saved there has ended this upload's session.
fn came_second(refusal: &ClientError) -> bool {
    match refusal {
        ClientError::Api { body, .. } => {
            matches!(body.error.code.as_str(), "ERR_CONFLICT" | "ERR_NOT_FOUND")
        }
        _ => false,
    }
}
