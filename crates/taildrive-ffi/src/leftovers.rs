//! Upload sessions that ended without a file, until the server confirms that they are gone.
//!
//! The server allows one session per path. One that stays behind makes it refuse the next upload
//! to that path, and a late request to drop it could hit a session that the next upload shares.

use std::{
    collections::HashMap,
    sync::{Arc, Mutex, MutexGuard, PoisonError},
    time::Duration,
};

use taildrive_core::client::{ClientError, TailDriveClient, retry};
use tokio::{sync::OnceCell, time::timeout};

/// How long an upload that failed or was cancelled waits for the server to drop its session.
const DISCARD_WAIT: Duration = Duration::from_secs(3);

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Session {
    /// The server dropped it, so it never saved the file and never will.
    Dropped,
    /// It was gone already, because the server saved the file or the session expired.
    Gone,
    /// The server refuses to drop it, or has not answered yet.
    Unknown,
}

struct Leftover {
    upload_id: String,
    outcome: OnceCell<Session>,
}

/// Sessions still to be dropped, by remote path.
#[derive(Default)]
pub(crate) struct Leftovers(Mutex<HashMap<String, Arc<Leftover>>>);

impl Leftovers {
    /// Has the server drop a session and waits a moment for the outcome. If that takes longer it
    /// goes on in the background, because a server that is still busy with the session may
    /// forget the request when the client hangs up.
    pub(crate) async fn discard(
        self: &Arc<Self>,
        client: &TailDriveClient,
        remote: &str,
        upload_id: &str,
    ) -> Session {
        let leftover = Arc::new(Leftover {
            upload_id: upload_id.to_owned(),
            outcome: OnceCell::new(),
        });
        self.entries().insert(remote.to_owned(), leftover.clone());
        let (leftovers, client, remote) = (self.clone(), client.clone(), remote.to_owned());
        let dropping =
            tokio::spawn(async move { leftovers.drop_session(&client, &remote, &leftover).await });
        match timeout(DISCARD_WAIT, dropping).await {
            Ok(Ok(Ok(session))) => session,
            _ => Session::Unknown,
        }
    }

    /// Waits until no earlier session is in the way of an upload to `remote`.
    pub(crate) async fn clear(
        &self,
        client: &TailDriveClient,
        remote: &str,
    ) -> Result<(), ClientError> {
        let leftover = self.entries().get(remote).cloned();
        if let Some(leftover) = leftover {
            self.drop_session(client, remote, &leftover).await?;
        }
        Ok(())
    }

    /// Joins an attempt that is already under way. Fails if a later attempt may work.
    async fn drop_session(
        &self,
        client: &TailDriveClient,
        remote: &str,
        leftover: &Arc<Leftover>,
    ) -> Result<Session, ClientError> {
        let attempt = || async {
            match retry(|| client.abort_upload(&leftover.upload_id)).await {
                Ok(()) => Ok(Session::Dropped),
                Err(ClientError::Api { status, .. }) if status.as_u16() == 404 => Ok(Session::Gone),
                Err(error) if error.is_retryable() => Err(error),
                Err(_) => Ok(Session::Unknown),
            }
        };
        let session = *leftover.outcome.get_or_try_init(attempt).await?;
        let mut entries = self.entries();
        if entries
            .get(remote)
            .is_some_and(|entry| Arc::ptr_eq(entry, leftover))
        {
            entries.remove(remote);
        }
        Ok(session)
    }

    fn entries(&self) -> MutexGuard<'_, HashMap<String, Arc<Leftover>>> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }
}
