//! Upload sessions that ended without a file, until the server says that they are gone.
//!
//! One that stays behind can make the server refuse the next upload to that path.

use std::{
    collections::VecDeque,
    sync::{Arc, Mutex, MutexGuard, PoisonError},
    time::Duration,
};

use futures_util::future::join_all;
use taildrive_core::client::{ClientError, TailDriveClient, retry};
use tokio::{sync::watch, time::timeout};

/// How long an upload that failed or was cancelled waits for the server to drop its session.
const DISCARD_WAIT: Duration = Duration::from_secs(3);
/// How long an upload waits for earlier sessions to be dropped. Then it takes its chance: only
/// the server knows whether they are really in the way.
const CLEAR_WAIT: Duration = Duration::from_secs(5);
/// How many sessions to remember, as when the server cannot be reached for a long time. It ends
/// those that are forgotten by itself, just later.
const MAX_LEFTOVERS: usize = 100;

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum Session {
    /// The server dropped it, so it never saved the file and never will.
    Dropped,
    /// It was gone already, because the server saved the file or the session expired.
    Gone,
    /// The server refuses to drop it, or has not answered yet.
    Unknown,
}

/// The outcome of asking the server to drop a session. `None` until there is one.
type Attempt = watch::Receiver<Option<Session>>;

struct Leftover {
    remote: String,
    upload_id: String,
    attempt: Attempt,
}

/// Sessions still to be dropped, oldest first.
#[derive(Default)]
pub(crate) struct Leftovers(Mutex<VecDeque<Leftover>>);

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
        let attempt = self.add(client, remote, upload_id);
        let session = timeout(DISCARD_WAIT, outcome(attempt)).await;
        session.unwrap_or(Session::Unknown)
    }

    /// Gives earlier sessions at `remote` a moment to go away. Asks again for those that the
    /// server did not drop, because it may have been out of reach, or the user signed out.
    pub(crate) async fn clear(self: &Arc<Self>, client: &TailDriveClient, remote: &str) {
        let mut attempts = Vec::new();
        for leftover in self.entries().iter_mut() {
            if leftover.remote == remote {
                let ended = leftover.attempt.borrow().is_some();
                if ended {
                    leftover.attempt = self.drop_session(client, &leftover.upload_id);
                }
                attempts.push(outcome(leftover.attempt.clone()));
            }
        }
        // After that they still go on in the background.
        let _ = timeout(CLEAR_WAIT, join_all(attempts)).await;
    }

    fn add(self: &Arc<Self>, client: &TailDriveClient, remote: &str, upload_id: &str) -> Attempt {
        // Locked until the entry is there, because the attempt removes it.
        let mut entries = self.entries();
        let attempt = self.drop_session(client, upload_id);
        if entries.len() == MAX_LEFTOVERS {
            entries.pop_front();
        }
        entries.push_back(Leftover {
            remote: remote.to_owned(),
            upload_id: upload_id.to_owned(),
            attempt: attempt.clone(),
        });
        attempt
    }

    /// Starts an attempt in the background. Only an answer that the session is gone removes it
    /// from the list.
    fn drop_session(self: &Arc<Self>, client: &TailDriveClient, upload_id: &str) -> Attempt {
        let (ended, attempt) = watch::channel(None);
        let (leftovers, client, upload_id) = (self.clone(), client.clone(), upload_id.to_owned());
        tokio::spawn(async move {
            let session = match retry(|| client.abort_upload(&upload_id)).await {
                Ok(()) => Session::Dropped,
                Err(ClientError::Api { status, .. }) if status.as_u16() == 404 => Session::Gone,
                Err(_) => Session::Unknown,
            };
            if session != Session::Unknown {
                let mut entries = leftovers.entries();
                entries.retain(|leftover| leftover.upload_id != upload_id);
            }
            ended.send_replace(Some(session));
        });
        attempt
    }

    fn entries(&self) -> MutexGuard<'_, VecDeque<Leftover>> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

async fn outcome(mut attempt: Attempt) -> Session {
    let session = attempt.wait_for(Option::is_some).await;
    session.map_or(Session::Unknown, |session| {
        session.unwrap_or(Session::Unknown)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn the_oldest_leftover_is_forgotten_first() {
        // No attempt gets to run, because this test never waits.
        let client = TailDriveClient::new("http://127.0.0.1", None).unwrap();
        let leftovers = Arc::new(Leftovers::default());
        for number in 0..=MAX_LEFTOVERS {
            leftovers.add(&client, "file", &number.to_string());
        }
        let entries = leftovers.entries();
        assert_eq!(entries.len(), MAX_LEFTOVERS);
        assert_eq!(entries[0].upload_id, "1");
    }
}
