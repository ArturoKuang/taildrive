//! Stops every part of a running transfer at once, including parts waiting on a dead connection.

use std::{
    future::Future,
    pin::pin,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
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

#[derive(Default)]
pub(crate) struct StopSignal {
    cancelled: AtomicBool,
    aborted: AtomicBool,
    notify: Notify,
}

impl StopSignal {
    /// The caller asked to stop, so guarded work ends with [`FfiError::Cancelled`].
    pub(crate) fn cancel(&self) {
        self.cancelled.store(true, Ordering::Release);
        self.notify.notify_waiters();
    }

    /// One part failed, so the others end without an error that could hide the first one.
    pub(crate) fn abort(&self) {
        self.aborted.store(true, Ordering::Release);
        self.notify.notify_waiters();
    }

    pub(crate) fn is_cancelled(&self) -> bool {
        self.cancelled.load(Ordering::Acquire)
    }

    /// Fails after [`Self::cancel`], and returns true after [`Self::abort`].
    pub(crate) fn should_stop(&self) -> Result<bool, FfiError> {
        if self.is_cancelled() {
            return Err(FfiError::Cancelled);
        }
        Ok(self.aborted.load(Ordering::Acquire))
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
                result = &mut work => return match result {
                    Err(_) if self.is_cancelled() => Err(FfiError::Cancelled),
                    result => result.map(Some),
                },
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
