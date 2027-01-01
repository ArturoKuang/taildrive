//! Stops every part of a running transfer at once, including parts waiting on a dead connection.

use std::{
    future::Future,
    pin::pin,
    sync::{
        Arc,
        atomic::{AtomicU8, Ordering},
    },
    time::Duration,
};

use tokio::{
    sync::{Notify, OwnedSemaphorePermit, Semaphore},
    time::sleep,
};

use crate::{FfiError, transfer::TransferObserver};

/// How often the observer is asked whether to go on, besides whenever bytes move.
const POLL_INTERVAL: Duration = Duration::from_millis(250);

const CANCELLED: u8 = 1;
const ABORTED: u8 = 2;
const COMMITTING: u8 = 4;

#[derive(Default)]
pub(crate) struct StopSignal {
    /// One value, so that a transfer is either cancelled first or may have committed first.
    state: AtomicU8,
    notify: Notify,
}

impl StopSignal {
    /// The caller asked to stop, so guarded work ends with [`FfiError::Cancelled`].
    pub(crate) fn cancel(&self) {
        self.stop(CANCELLED);
    }

    /// One part failed, so the others end without an error that could hide the first one.
    pub(crate) fn abort(&self) {
        self.stop(ABORTED);
    }

    fn stop(&self, reason: u8) {
        self.state.fetch_or(reason, Ordering::AcqRel);
        self.notify.notify_waiters();
    }

    fn is(&self, flag: u8) -> bool {
        self.state.load(Ordering::Acquire) & flag != 0
    }

    pub(crate) fn is_cancelled(&self) -> bool {
        self.is(CANCELLED)
    }

    /// Call before sending what lets the server save the file. Fails if the transfer was
    /// cancelled, and then the server cannot have saved it.
    pub(crate) fn begin_commit(&self) -> Result<(), FfiError> {
        let begin = |state| (state & CANCELLED == 0).then_some(state | COMMITTING);
        self.state
            .try_update(Ordering::AcqRel, Ordering::Acquire, begin)
            .map_or(Err(FfiError::Cancelled), |_| Ok(()))
    }

    /// Whether the server may have saved the file, even if the transfer was cancelled since.
    pub(crate) fn may_have_committed(&self) -> bool {
        self.is(COMMITTING)
    }

    /// What to report for `error`, which may only be a consequence of being cancelled.
    pub(crate) fn reason(&self, error: FfiError) -> FfiError {
        if self.is_cancelled() {
            FfiError::Cancelled
        } else {
            error
        }
    }

    /// Fails after [`Self::cancel`], and returns true after [`Self::abort`].
    pub(crate) fn should_stop(&self) -> Result<bool, FfiError> {
        if self.is_cancelled() {
            return Err(FfiError::Cancelled);
        }
        Ok(self.is(ABORTED))
    }

    /// Returns once the transfer is cancelled.
    pub(crate) async fn cancelled(&self) {
        loop {
            // Register before checking so a stop in between is not missed.
            let mut stopped = pin!(self.notify.notified());
            stopped.as_mut().enable();
            if self.is_cancelled() {
                return;
            }
            stopped.await;
        }
    }

    /// Runs `work`, dropping it as soon as the transfer stops. Returns `None` after an abort.
    pub(crate) async fn guard<T>(
        &self,
        work: impl Future<Output = Result<T, FfiError>>,
    ) -> Result<Option<T>, FfiError> {
        let mut work = pin!(work);
        loop {
            // Register before checking the flags so a stop in between is not missed.
            let mut stopped = pin!(self.notify.notified());
            stopped.as_mut().enable();
            if self.should_stop()? {
                return Ok(None);
            }
            tokio::select! {
                result = &mut work => {
                    return result.map(Some).map_err(|error| self.reason(error));
                }
                () = stopped => {}
            }
        }
    }

    pub(crate) async fn acquire(
        &self,
        permits: &Arc<Semaphore>,
    ) -> Result<Option<OwnedSemaphorePermit>, FfiError> {
        let permit = permits.clone().acquire_owned();
        self.guard(async { permit.await.map_err(|_| FfiError::Cancelled) })
            .await
    }

    /// Runs `work` while asking `observer` whether to go on, so that a transfer can be cancelled
    /// when none of its connections move. `progress` returns the transferred and total bytes.
    pub(crate) async fn watch<T>(
        &self,
        observer: Option<&dyn TransferObserver>,
        progress: impl Fn() -> (u64, u64),
        work: impl Future<Output = T>,
    ) -> T {
        let Some(observer) = observer else {
            return work.await;
        };
        let mut work = pin!(work);
        loop {
            tokio::select! {
                biased;
                output = &mut work => return output,
                () = sleep(POLL_INTERVAL) => {
                    let (bytes, total) = progress();
                    if !self.is_cancelled() && !observer.progress(bytes, total) {
                        self.cancel();
                    }
                }
            }
        }
    }
}
