//! Both stores stage on the same disk. Their logical quotas remain independent.
//! A weak slot expires when the request finishes or its body is dropped.
use std::sync::{
    Arc, Weak,
    atomic::{AtomicU64, Ordering},
};
use tokio::sync::RwLock;

pub(crate) type Reservations = Arc<RwLock<Vec<Weak<Reservation>>>>;

pub(crate) struct Reservation {
    books: u64,
    quota: u64,
    pub(crate) disk_remaining: Arc<AtomicU64>,
}

#[derive(Default)]
pub(crate) struct Reserved {
    pub(crate) quota: u64,
    pub(crate) books: u64,
    pub(crate) disk: u64,
}

impl Reserved {
    pub(crate) fn collect(
        reservations: &mut Vec<Weak<Reservation>>,
        exclude: Option<&Arc<Reservation>>,
    ) -> Self {
        let mut total = Self::default();
        reservations.retain(|weak| {
            let Some(reservation) = weak.upgrade() else {
                return false;
            };
            if !exclude.is_some_and(|excluded| Arc::ptr_eq(excluded, &reservation)) {
                total.quota = total.quota.saturating_add(reservation.quota);
                total.books = total.books.saturating_add(reservation.books);
                total.disk = total
                    .disk
                    .saturating_add(reservation.disk_remaining.load(Ordering::Relaxed));
            }
            true
        });
        total
    }
}

pub(crate) fn reserve(
    slots: &mut Vec<Weak<Reservation>>,
    quota: u64,
    disk: u64,
) -> Arc<Reservation> {
    insert(slots, quota, 0, disk)
}

pub(crate) fn reserve_book(
    slots: &mut Vec<Weak<Reservation>>,
    books: u64,
    disk: u64,
) -> Arc<Reservation> {
    insert(slots, 0, books, disk)
}

fn insert(
    slots: &mut Vec<Weak<Reservation>>,
    quota: u64,
    books: u64,
    disk: u64,
) -> Arc<Reservation> {
    let reservation = Arc::new(Reservation {
        quota,
        books,
        disk_remaining: Arc::new(AtomicU64::new(disk)),
    });
    slots.push(Arc::downgrade(&reservation));
    reservation
}
