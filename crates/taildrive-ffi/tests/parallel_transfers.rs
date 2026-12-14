use std::{
    net::{Ipv4Addr, SocketAddr},
    ops::Range,
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicU64, AtomicUsize, Ordering},
    },
    time::Duration,
};

use async_trait::async_trait;
use taildrive_ffi::{FfiError, TailDriveFfiClient, TransferObserver};
use taildrive_server::{
    App,
    config::Config,
    storage::{ByteStream, LocalFsStorage, StorageBackend, StorageError},
};
use tokio::{net::TcpListener, sync::oneshot, time::sleep};

const TOKEN: &str = "parallel-transfer-test-token";

struct CountingDelayedStorage {
    inner: LocalFsStorage,
    delay: Duration,
    active_publishes: AtomicUsize,
    max_active_publishes: AtomicUsize,
    active_opens: AtomicUsize,
    max_active_opens: AtomicUsize,
    overlap_seen: AtomicUsize,
}

impl CountingDelayedStorage {
    async fn new(root: &Path, delay: Duration) -> Arc<Self> {
        Arc::new(Self {
            inner: LocalFsStorage::new(root).await.expect("local storage"),
            delay,
            active_publishes: AtomicUsize::new(0),
            max_active_publishes: AtomicUsize::new(0),
            active_opens: AtomicUsize::new(0),
            max_active_opens: AtomicUsize::new(0),
            overlap_seen: AtomicUsize::new(0),
        })
    }

    fn record_overlap(&self) {
        if self.active_publishes.load(Ordering::SeqCst) > 0
            && self.active_opens.load(Ordering::SeqCst) > 0
        {
            self.overlap_seen.fetch_add(1, Ordering::SeqCst);
        }
    }
}

#[async_trait]
impl StorageBackend for CountingDelayedStorage {
    fn driver_name(&self) -> &'static str {
        "local-fs-delayed"
    }

    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        let cur = self.active_publishes.fetch_add(1, Ordering::SeqCst) + 1;
        self.max_active_publishes.fetch_max(cur, Ordering::SeqCst);
        self.record_overlap();
        sleep(self.delay).await;
        self.record_overlap();
        let res = self.inner.publish(key, staged).await;
        self.active_publishes.fetch_sub(1, Ordering::SeqCst);
        res
    }

    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        let cur = self.active_opens.fetch_add(1, Ordering::SeqCst) + 1;
        self.max_active_opens.fetch_max(cur, Ordering::SeqCst);
        self.record_overlap();
        sleep(self.delay).await;
        self.record_overlap();
        let res = self.inner.open(key, range).await;
        self.active_opens.fetch_sub(1, Ordering::SeqCst);
        res
    }

    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        self.inner.delete(key).await
    }

    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        self.inner.disk_free_bytes().await
    }
}

async fn start_server(
    dir: &Path,
    storage: Arc<CountingDelayedStorage>,
) -> (
    String,
    oneshot::Sender<()>,
    tokio::task::JoinHandle<std::io::Result<()>>,
) {
    let mut cfg = Config::new(dir);
    cfg.api_tokens = vec![TOKEN.to_owned()];
    cfg.bind = SocketAddr::from((Ipv4Addr::LOCALHOST, 0));
    cfg.quota_bytes = 512 * 1024 * 1024;
    cfg.free_floor_bytes = 0;

    let listener = TcpListener::bind(cfg.bind).await.expect("bind");
    let addr = listener.local_addr().expect("addr");
    let app = App::with_storage(cfg, storage).await.expect("app");
    let (tx, rx) = oneshot::channel();
    let task = tokio::spawn(async move {
        app.serve(listener, async {
            let _ = rx.await;
        })
        .await
    });
    (format!("http://{addr}"), tx, task)
}

fn deterministic_bytes(seed: u8, len: usize) -> Vec<u8> {
    (0..len)
        .map(|i| seed.wrapping_add(((i * 37) ^ (i >> 5)) as u8))
        .collect()
}

struct CancelAtBytes {
    limit: u64,
    seen: AtomicU64,
}

impl TransferObserver for CancelAtBytes {
    fn progress(&self, bytes: u64, _total: u64) -> bool {
        self.seen.fetch_max(bytes, Ordering::SeqCst);
        bytes < self.limit
    }
}

#[test]
fn ffi_supports_parallel_multifile_and_full_duplex_transfers() {
    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(4)
        .enable_all()
        .build()
        .expect("runtime");

    let server_dir = tempfile::tempdir().expect("server dir");
    let work_dir = tempfile::tempdir().expect("work dir");
    let storage = rt.block_on(CountingDelayedStorage::new(
        server_dir.path(),
        Duration::from_millis(35),
    ));
    let (base_url, shutdown_tx, server_task) =
        rt.block_on(start_server(server_dir.path(), storage.clone()));

    let client = TailDriveFfiClient::new(base_url, Some(TOKEN.to_owned())).expect("client");

    // 1. Seed 4 remote files in parallel (mix of small single-shot and >4 MiB multipart).
    let seed_specs: Vec<(String, Vec<u8>)> = vec![
        (
            "seed/small-1.bin".into(),
            deterministic_bytes(1, 300 * 1024),
        ),
        (
            "seed/small-2.bin".into(),
            deterministic_bytes(2, 512 * 1024),
        ),
        (
            "seed/large-1.bin".into(),
            deterministic_bytes(3, 5 * 1024 * 1024 + 77),
        ),
        (
            "seed/large-2.bin".into(),
            deterministic_bytes(4, 6 * 1024 * 1024 + 19),
        ),
    ];

    std::thread::scope(|scope| {
        let mut handles = Vec::new();
        for (idx, (remote, data)) in seed_specs.iter().enumerate() {
            let src = work_dir.path().join(format!("seed-{idx}.bin"));
            std::fs::write(&src, data).expect("write seed");
            let client = client.clone();
            let remote = remote.clone();
            handles.push(scope.spawn(move || {
                client
                    .upload_file(remote, src.to_string_lossy().into_owned(), None)
                    .expect("parallel seed upload")
            }));
        }
        for handle in handles {
            handle.join().expect("join seed upload");
        }
    });
    assert!(
        storage.max_active_publishes.load(Ordering::SeqCst) >= 2,
        "expected overlapping parallel uploads on storage backend"
    );

    // 2. Full-duplex simultaneous uploads AND downloads + concurrent cancellations on the same client.
    let duplex_uploads: Vec<(String, Vec<u8>)> = vec![
        (
            "duplex/up-small-1.bin".into(),
            deterministic_bytes(11, 200 * 1024),
        ),
        (
            "duplex/up-small-2.bin".into(),
            deterministic_bytes(12, 400 * 1024),
        ),
        (
            "duplex/up-large-1.bin".into(),
            deterministic_bytes(13, 5 * 1024 * 1024 + 55),
        ),
        (
            "duplex/up-large-2.bin".into(),
            deterministic_bytes(14, 5 * 1024 * 1024 + 99),
        ),
    ];
    let cancel_up_data = deterministic_bytes(99, 9 * 1024 * 1024);
    let cancel_up_src = work_dir.path().join("cancel-up.bin");
    std::fs::write(&cancel_up_src, &cancel_up_data).expect("write cancel up");

    std::thread::scope(|scope| {
        let mut upload_handles = Vec::new();
        let mut download_handles = Vec::new();

        for (idx, (remote, data)) in duplex_uploads.iter().enumerate() {
            let src = work_dir.path().join(format!("duplex-up-{idx}.bin"));
            std::fs::write(&src, data).expect("write duplex up");
            let client = client.clone();
            let remote = remote.clone();
            upload_handles.push(scope.spawn(move || {
                client
                    .upload_file(remote, src.to_string_lossy().into_owned(), None)
                    .expect("duplex upload")
            }));
        }

        for (idx, (remote, expected)) in seed_specs.iter().enumerate() {
            let dest = work_dir.path().join(format!("duplex-down-{idx}.bin"));
            let client = client.clone();
            let remote = remote.clone();
            let expected = expected.clone();
            download_handles.push(scope.spawn(move || {
                client
                    .download_file(remote, dest.to_string_lossy().into_owned())
                    .expect("duplex download");
                assert_eq!(std::fs::read(&dest).expect("read downloaded"), expected);
            }));
        }

        // Simultaneously cancel one upload and one download without harming sibling transfers.
        let cancel_up_client = client.clone();
        let cancel_up_path = cancel_up_src.to_string_lossy().into_owned();
        let cancel_up_handle = scope.spawn(move || {
            let obs = Box::new(CancelAtBytes {
                limit: 64 * 1024,
                seen: AtomicU64::new(0),
            });
            let res = cancel_up_client.upload_with_progress(
                "duplex/cancelled-up.bin".into(),
                cancel_up_path,
                None,
                Some(obs),
            );
            assert!(matches!(res, Err(FfiError::Cancelled)));
        });

        let cancel_down_client = client.clone();
        let cancel_down_dest = work_dir.path().join("cancelled-down.bin");
        let cancel_down_handle = scope.spawn(move || {
            let obs = Box::new(CancelAtBytes {
                limit: 64 * 1024,
                seen: AtomicU64::new(0),
            });
            let err = cancel_down_client
                .download_with_progress(
                    "seed/large-1.bin".into(),
                    cancel_down_dest.to_string_lossy().into_owned(),
                    Some(obs),
                )
                .expect_err("expected download cancel");
            assert!(matches!(err, FfiError::Cancelled));
            assert!(!cancel_down_dest.exists());
        });

        for handle in upload_handles {
            handle.join().expect("join duplex upload");
        }
        for handle in download_handles {
            handle.join().expect("join duplex download");
        }
        cancel_up_handle.join().expect("join cancel up");
        cancel_down_handle.join().expect("join cancel down");
    });

    assert!(
        storage.max_active_opens.load(Ordering::SeqCst) >= 2,
        "expected overlapping parallel downloads on storage backend"
    );
    assert!(
        storage.overlap_seen.load(Ordering::SeqCst) >= 1,
        "expected simultaneous full-duplex upload + download overlap"
    );

    // 3. Verify all duplex uploads landed intact by downloading them back in parallel.
    std::thread::scope(|scope| {
        let mut handles = Vec::new();
        for (idx, (remote, expected)) in duplex_uploads.iter().enumerate() {
            let dest = work_dir.path().join(format!("verify-{idx}.bin"));
            let client = client.clone();
            let remote = remote.clone();
            let expected = expected.clone();
            handles.push(scope.spawn(move || {
                client
                    .download_file(remote, dest.to_string_lossy().into_owned())
                    .expect("verify download");
                assert_eq!(std::fs::read(&dest).expect("read verified"), expected);
            }));
        }
        for handle in handles {
            handle.join().expect("join verify");
        }
    });

    let _ = shutdown_tx.send(());
    let _ = rt.block_on(server_task);
}
