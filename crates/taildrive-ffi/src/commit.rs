//! Finds out whether the server saved a file when its reply does not arrive.

use std::{
    future::{Future, pending},
    pin::pin,
    time::Duration,
};

use taildrive_core::{
    client::{ClientError, TailDriveClient},
    models::UploadResponse,
    path::parent_path,
};
use tokio::time::{sleep, timeout};

use crate::{FfiError, control::StopSignal};

/// How long to look for the result of an upload that the server may be saving.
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
}

impl Uploaded<'_> {
    /// Awaits the reply to `put`, a single request with the whole file. If the upload is
    /// cancelled or the reply is lost once the server may be saving the file, this looks for
    /// the result a little longer. A conflict stands unless the server has this very content.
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
                Err(error) if is_answer(&error) => {
                    let present = self.present(&error).await;
                    return present.ok_or_else(|| stop.reason(error.into()));
                }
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
                    Err(error) if is_answer(&error) => return self.present(&error).await,
                    Err(_) => {}
                }
            }
            pending().await
        };
        let saved = async {
            loop {
                if let Some(response) = self.look_up().await {
                    return Some(response);
                }
                sleep(LOOKUP_INTERVAL).await;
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

    /// The saved file, if the server refused the upload only because it has this content already.
    /// That is what an upload gets that repeats an earlier attempt, when that one was saved but
    /// its reply was lost.
    async fn present(&self, refusal: &ClientError) -> Option<UploadResponse> {
        match refusal {
            ClientError::Api { body, .. } if body.error.code == "ERR_CONFLICT" => {
                self.look_up().await
            }
            _ => None,
        }
    }

    /// What the server would have replied, if the remote file has this content.
    pub(crate) async fn look_up(&self) -> Option<UploadResponse> {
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
