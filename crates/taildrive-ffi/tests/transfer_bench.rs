//! End-to-end upload & download throughput benchmark across:
//! 1. SHA-256 primitives (`sha2` vs `ring::digest::SHA256`)
//! 2. Direct single-PUT and FFI multipart upload (LocalFs + simulated S3 + simulated WAN RTT)
//! 3. FFI parallel & small-file download (LocalFs + simulated S3 + simulated WAN RTT)
//!
//! Run with:
//!   cargo test --release -p taildrive-ffi --test transfer_bench -- --ignored --nocapture

use std::{
    net::{Ipv4Addr, SocketAddr},
    ops::Range,
    path::Path,
    sync::Arc,
    time::{Duration, Instant},
};

use async_trait::async_trait;
use bytes::Bytes;
use sha2::Digest as _;
use taildrive_core::{
    client::{TailDriveClient, UploadBody},
    hash::sha256_hex,
};
use taildrive_ffi::TailDriveFfiClient;
use taildrive_server::{
    App,
    config::Config,
    storage::{ByteStream, LocalFsStorage, StorageBackend, StorageError},
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    sync::oneshot,
    time::sleep,
};

const TOKEN: &str = "transfer-bench-token";

struct LatencyS3Mock {
    inner: LocalFsStorage,
    op_latency: Duration,
}

impl LatencyS3Mock {
    async fn new(root: &Path, op_latency: Duration) -> Arc<Self> {
        Arc::new(Self {
            inner: LocalFsStorage::new(root).await.expect("local storage"),
            op_latency,
        })
    }
}

#[async_trait]
impl StorageBackend for LatencyS3Mock {
    fn driver_name(&self) -> &'static str {
        "s3-sim"
    }

    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        sleep(self.op_latency).await;
        self.inner.publish(key, staged).await
    }

    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        sleep(self.op_latency).await;
        self.inner.open(key, range).await
    }

    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        sleep(self.op_latency).await;
        self.inner.delete(key).await
    }

    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        Ok(None)
    }
}

async fn start_server(
    dir: &Path,
    storage: Option<Arc<dyn StorageBackend>>,
) -> (
    SocketAddr,
    oneshot::Sender<()>,
    tokio::task::JoinHandle<std::io::Result<()>>,
) {
    let mut cfg = Config::new(dir);
    cfg.api_tokens = vec![TOKEN.to_owned()];
    cfg.bind = SocketAddr::from((Ipv4Addr::LOCALHOST, 0));
    cfg.quota_bytes = 2 * 1024 * 1024 * 1024;
    cfg.free_floor_bytes = 0;

    let listener = TcpListener::bind(cfg.bind).await.expect("bind");
    let addr = listener.local_addr().expect("addr");
    let app = match storage {
        Some(s) => App::with_storage(cfg, s).await.expect("app"),
        None => App::new(cfg).await.expect("app"),
    };
    let (tx, rx) = oneshot::channel();
    let task = tokio::spawn(async move {
        app.serve(listener, async {
            let _ = rx.await;
        })
        .await
    });
    (addr, tx, task)
}

/// Simple TCP latency proxy that injects one-way delay on each connection's request/response flow
/// to simulate a Tailscale/Wi-Fi WAN link (e.g., 20 ms RTT, 250 Mbps per flow).
async fn start_wan_proxy(
    upstream: SocketAddr,
    one_way_delay: Duration,
    per_flow_bytes_per_sec: u64,
) -> (SocketAddr, oneshot::Sender<()>) {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
        .await
        .expect("proxy bind");
    let addr = listener.local_addr().expect("proxy addr");
    let (tx, mut rx) = oneshot::channel();
    tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = &mut rx => break,
                accepted = listener.accept() => {
                    let Ok((client, _)) = accepted else { break };
                    let _ = client.set_nodelay(true);
                    tokio::spawn(async move {
                        sleep(one_way_delay * 2).await; // TCP handshake RTT
                        let Ok(server) = TcpStream::connect(upstream).await else { return };
                        let _ = server.set_nodelay(true);
                        let (mut cr, mut cw) = client.into_split();
                        let (mut sr, mut sw) = server.into_split();
                        let up = tokio::spawn(async move {
                            pump_throttled(&mut cr, &mut sw, one_way_delay, per_flow_bytes_per_sec).await;
                        });
                        let down = tokio::spawn(async move {
                            pump_throttled(&mut sr, &mut cw, one_way_delay, per_flow_bytes_per_sec).await;
                        });
                        let _ = tokio::join!(up, down);
                    });
                }
            }
        }
    });
    (addr, tx)
}

async fn pump_throttled<R, W>(
    reader: &mut R,
    writer: &mut W,
    one_way_delay: Duration,
    bytes_per_sec: u64,
) where
    R: AsyncReadExt + Unpin,
    W: AsyncWriteExt + Unpin,
{
    let mut buf = vec![0u8; 64 * 1024];
    let mut first = true;
    let start = Instant::now();
    let mut sent = 0u64;
    while let Ok(n) = reader.read(&mut buf).await {
        if n == 0 {
            let _ = writer.shutdown().await;
            break;
        }
        if first {
            first = false;
            sleep(one_way_delay).await;
        }
        if writer.write_all(&buf[..n]).await.is_err() {
            break;
        }
        sent += n as u64;
        if bytes_per_sec > 0 {
            let expected = Duration::from_secs_f64(sent as f64 / bytes_per_sec as f64);
            let elapsed = start.elapsed();
            if expected > elapsed {
                sleep(expected - elapsed).await;
            }
        }
    }
}

fn make_payload(size: usize) -> Vec<u8> {
    let mut buf = vec![0u8; size];
    for (idx, chunk) in buf.as_chunks_mut::<8>().0.iter_mut().enumerate() {
        *chunk = (idx as u64)
            .wrapping_mul(0x9E37_79B9_7F4A_7C15)
            .to_le_bytes();
    }
    buf
}

fn mibs(bytes: usize, dur: Duration) -> f64 {
    (bytes as f64 / (1024.0 * 1024.0)) / dur.as_secs_f64()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 6)]
#[ignore]
async fn bench_upload_download_end_to_end() {
    // ------------------------------------------------------------------
    // 0. Raw SHA-256 microbenchmark: sha2 crate vs ring (BoringSSL asm)
    // ------------------------------------------------------------------
    let hash_size = 128 * 1024 * 1024usize;
    let hash_buf = make_payload(hash_size);

    let t0 = Instant::now();
    let d_sha2 = sha2::Sha256::digest(&hash_buf);
    let dur_sha2 = t0.elapsed();

    let t1 = Instant::now();
    let d_ring = ring::digest::digest(&ring::digest::SHA256, &hash_buf);
    let dur_ring = t1.elapsed();

    assert_eq!(d_sha2.as_slice(), d_ring.as_ref());
    println!("\n=== 0. SHA-256 PRIMITIVE (128 MiB) ===");
    println!(
        "sha2::Sha256:            {:7.1} MiB/s ({:.1} ms)",
        mibs(hash_size, dur_sha2),
        dur_sha2.as_secs_f64() * 1000.0
    );
    println!(
        "ring::digest::SHA256:    {:7.1} MiB/s ({:.1} ms)  [{:.2}x]",
        mibs(hash_size, dur_ring),
        dur_ring.as_secs_f64() * 1000.0,
        dur_sha2.as_secs_f64() / dur_ring.as_secs_f64()
    );

    // ------------------------------------------------------------------
    // 1. LocalFs End-to-End Upload & Download (Loopback + Real NVMe Disk)
    // ------------------------------------------------------------------
    {
        let server_dir = tempfile::tempdir().expect("server tempdir");
        let work_dir = tempfile::tempdir().expect("work tempdir");
        let (addr, tx, task) = start_server(server_dir.path(), None).await;
        let base = format!("http://127.0.0.1:{}", addr.port());

        let size_64 = 64 * 1024 * 1024usize;
        let payload_64 = make_payload(size_64);
        let expected_sha_64 = sha256_hex(&payload_64);
        let src_64 = work_dir.path().join("src_64.bin");
        std::fs::write(&src_64, &payload_64).expect("write src_64");

        // Direct single-PUT 64 MiB via TailDriveClient
        let core_client = TailDriveClient::new(&base, Some(TOKEN.to_owned())).expect("core client");
        let t_direct = Instant::now();
        core_client
            .put_file(
                "bench/direct_64.bin",
                UploadBody::from_bytes(Bytes::from(payload_64.clone())),
                Some("application/octet-stream"),
                None,
            )
            .await
            .expect("direct put");
        let dur_direct = t_direct.elapsed();

        // FFI upload_file 64 MiB (multipart)
        let ffi_base = base.clone();
        let src_64_s = src_64.to_string_lossy().into_owned();
        let (dur_ffi_up_64, dur_ffi_dl_cold_64, dur_ffi_dl_warm_64, dur_small_up, dur_small_dl) =
            tokio::task::spawn_blocking(move || {
                let ffi = TailDriveFfiClient::new(ffi_base, Some(TOKEN.to_owned())).expect("ffi");

                let t_up = Instant::now();
                let res = ffi
                    .upload_file("bench/ffi_64.bin".into(), src_64_s.clone(), None)
                    .expect("ffi upload 64");
                let dur_up = t_up.elapsed();
                assert_eq!(res.item.sha256.as_deref(), Some(expected_sha_64.as_str()));

                // Cold download (fresh file not yet in StreamEngine cache)
                let dst_cold = work_dir.path().join("dst_cold_64.bin");
                let t_dl1 = Instant::now();
                ffi.download_file(
                    "bench/ffi_64.bin".into(),
                    dst_cold.to_string_lossy().into_owned(),
                )
                .expect("ffi dl cold 64");
                let dur_dl1 = t_dl1.elapsed();
                assert_eq!(std::fs::metadata(&dst_cold).unwrap().len(), size_64 as u64);

                // Warm download
                let dst_warm = work_dir.path().join("dst_warm_64.bin");
                let t_dl2 = Instant::now();
                ffi.download_file(
                    "bench/ffi_64.bin".into(),
                    dst_warm.to_string_lossy().into_owned(),
                )
                .expect("ffi dl warm 64");
                let dur_dl2 = t_dl2.elapsed();

                // 16 x 256 KiB small files upload & download
                let small_data = make_payload(256 * 1024);
                let mut small_paths = Vec::new();
                for i in 0..16 {
                    let p = work_dir.path().join(format!("small_{i}.bin"));
                    std::fs::write(&p, &small_data).unwrap();
                    small_paths.push(p);
                }
                let t_su = Instant::now();
                for (i, p) in small_paths.iter().enumerate() {
                    ffi.upload_file(
                        format!("bench/small_{i}.bin"),
                        p.to_string_lossy().into_owned(),
                        None,
                    )
                    .expect("small up");
                }
                let dur_su = t_su.elapsed();

                let t_sd = Instant::now();
                for i in 0..16 {
                    let dst = work_dir.path().join(format!("small_dl_{i}.bin"));
                    ffi.download_file(
                        format!("bench/small_{i}.bin"),
                        dst.to_string_lossy().into_owned(),
                    )
                    .expect("small dl");
                }
                let dur_sd = t_sd.elapsed();

                (dur_up, dur_dl1, dur_dl2, dur_su, dur_sd)
            })
            .await
            .expect("blocking bench");

        println!("\n=== 1. LOCAL-FS LOOPBACK + NVME (64 MiB & 16x256 KiB) ===");
        println!(
            "Direct PUT 64 MiB:       {:7.1} MiB/s ({:.1} ms)",
            mibs(size_64, dur_direct),
            dur_direct.as_secs_f64() * 1000.0
        );
        println!(
            "FFI Upload 64 MiB:       {:7.1} MiB/s ({:.1} ms)",
            mibs(size_64, dur_ffi_up_64),
            dur_ffi_up_64.as_secs_f64() * 1000.0
        );
        println!(
            "FFI Download 64M (cold): {:7.1} MiB/s ({:.1} ms)",
            mibs(size_64, dur_ffi_dl_cold_64),
            dur_ffi_dl_cold_64.as_secs_f64() * 1000.0
        );
        println!(
            "FFI Download 64M (warm): {:7.1} MiB/s ({:.1} ms)",
            mibs(size_64, dur_ffi_dl_warm_64),
            dur_ffi_dl_warm_64.as_secs_f64() * 1000.0
        );
        println!(
            "16x256K Small Upload:    {:7.1} MiB/s ({:.1} ms total, {:.2} ms/file)",
            mibs(16 * 256 * 1024, dur_small_up),
            dur_small_up.as_secs_f64() * 1000.0,
            dur_small_up.as_secs_f64() * 1000.0 / 16.0
        );
        println!(
            "16x256K Small Download:  {:7.1} MiB/s ({:.1} ms total, {:.2} ms/file)",
            mibs(16 * 256 * 1024, dur_small_dl),
            dur_small_dl.as_secs_f64() * 1000.0,
            dur_small_dl.as_secs_f64() * 1000.0 / 16.0
        );

        let _ = tx.send(());
        let _ = task.await;
    }

    // ------------------------------------------------------------------
    // 2. Simulated Tailscale / WAN (20 ms RTT, 25 MiB/s per TCP flow) - 32 MiB
    // ------------------------------------------------------------------
    {
        let server_dir = tempfile::tempdir().expect("server tempdir");
        let work_dir = tempfile::tempdir().expect("work tempdir");
        let (server_addr, tx, task) = start_server(server_dir.path(), None).await;
        // 10 ms one-way = 20 ms RTT, 25 MiB/s (~200 Mbps) cap per single TCP stream
        let (proxy_addr, proxy_tx) =
            start_wan_proxy(server_addr, Duration::from_millis(10), 25 * 1024 * 1024).await;
        let base = format!("http://127.0.0.1:{}", proxy_addr.port());

        let size_32 = 32 * 1024 * 1024usize;
        let payload_32 = make_payload(size_32);
        let src_32 = work_dir.path().join("wan_32.bin");
        std::fs::write(&src_32, &payload_32).unwrap();

        let small_data = make_payload(128 * 1024);
        let src_small = work_dir.path().join("wan_small.bin");
        std::fs::write(&src_small, &small_data).unwrap();

        let (dur_up, dur_dl, dur_small_dl) = tokio::task::spawn_blocking(move || {
            let ffi = TailDriveFfiClient::new(base, Some(TOKEN.to_owned())).expect("ffi");

            let t_up = Instant::now();
            ffi.upload_file(
                "wan/file_32.bin".into(),
                src_32.to_string_lossy().into_owned(),
                None,
            )
            .expect("wan upload");
            let dur_up = t_up.elapsed();

            let dst_32 = work_dir.path().join("wan_32_dl.bin");
            let t_dl = Instant::now();
            ffi.download_file(
                "wan/file_32.bin".into(),
                dst_32.to_string_lossy().into_owned(),
            )
            .expect("wan download");
            let dur_dl = t_dl.elapsed();

            ffi.upload_file(
                "wan/small.bin".into(),
                src_small.to_string_lossy().into_owned(),
                None,
            )
            .expect("wan small up");
            let dst_small = work_dir.path().join("wan_small_dl.bin");
            let t_sd = Instant::now();
            ffi.download_file(
                "wan/small.bin".into(),
                dst_small.to_string_lossy().into_owned(),
            )
            .expect("wan small dl");
            let dur_sd = t_sd.elapsed();

            (dur_up, dur_dl, dur_sd)
        })
        .await
        .expect("wan bench");

        println!("\n=== 2. SIMULATED TAILSCALE / WAN (20 ms RTT, 25 MiB/s/flow, 32 MiB) ===");
        println!(
            "WAN Upload 32 MiB:       {:7.1} MiB/s ({:.1} ms)",
            mibs(size_32, dur_up),
            dur_up.as_secs_f64() * 1000.0
        );
        println!(
            "WAN Download 32 MiB:     {:7.1} MiB/s ({:.1} ms)",
            mibs(size_32, dur_dl),
            dur_dl.as_secs_f64() * 1000.0
        );
        println!(
            "WAN Small 128 KiB DL:    {:7.1} ms",
            dur_small_dl.as_secs_f64() * 1000.0
        );

        let _ = proxy_tx.send(());
        let _ = tx.send(());
        let _ = task.await;
    }

    // ------------------------------------------------------------------
    // 3. Simulated S3 / Garage (6 ms backend op latency) - 32 MiB
    // ------------------------------------------------------------------
    {
        let server_dir = tempfile::tempdir().expect("server tempdir");
        let work_dir = tempfile::tempdir().expect("work tempdir");
        let s3 = LatencyS3Mock::new(server_dir.path(), Duration::from_millis(6)).await;
        let (addr, tx, task) = start_server(server_dir.path(), Some(s3)).await;
        let base = format!("http://127.0.0.1:{}", addr.port());

        let size_32 = 32 * 1024 * 1024usize;
        let payload_32 = make_payload(size_32);
        let src_32 = work_dir.path().join("s3_32.bin");
        std::fs::write(&src_32, &payload_32).unwrap();

        let (dur_up, dur_dl) = tokio::task::spawn_blocking(move || {
            let ffi = TailDriveFfiClient::new(base, Some(TOKEN.to_owned())).expect("ffi");

            let t_up = Instant::now();
            ffi.upload_file(
                "s3/file_32.bin".into(),
                src_32.to_string_lossy().into_owned(),
                None,
            )
            .expect("s3 upload");
            let dur_up = t_up.elapsed();

            let dst_32 = work_dir.path().join("s3_32_dl.bin");
            let t_dl = Instant::now();
            ffi.download_file(
                "s3/file_32.bin".into(),
                dst_32.to_string_lossy().into_owned(),
            )
            .expect("s3 download");
            let dur_dl = t_dl.elapsed();
            (dur_up, dur_dl)
        })
        .await
        .expect("s3 bench");

        println!("\n=== 3. SIMULATED S3 / GARAGE (6 ms op latency, 32 MiB) ===");
        println!(
            "S3 Upload 32 MiB:        {:7.1} MiB/s ({:.1} ms)",
            mibs(size_32, dur_up),
            dur_up.as_secs_f64() * 1000.0
        );
        println!(
            "S3 Download 32 MiB:      {:7.1} MiB/s ({:.1} ms)",
            mibs(size_32, dur_dl),
            dur_dl.as_secs_f64() * 1000.0
        );

        let _ = tx.send(());
        let _ = task.await;
    }
}

struct TestObserver {
    max_bytes: Arc<std::sync::atomic::AtomicU64>,
    cancel_after: Option<u64>,
}

impl taildrive_ffi::TransferObserver for TestObserver {
    fn progress(&self, bytes: u64, _total: u64) -> bool {
        self.max_bytes
            .fetch_max(bytes, std::sync::atomic::Ordering::SeqCst);
        self.cancel_after.is_none_or(|cap| bytes < cap)
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn end_to_end_parallel_upload_and_download_all_sizes_and_cancellation() {
    use std::sync::atomic::{AtomicU64, Ordering};

    // 1. LocalFs: 0 B, 300 KiB, 14 MiB + 137 B, If-Match conflict, and upload cancellation
    {
        let server_dir = tempfile::tempdir().expect("server tempdir");
        let work_dir = tempfile::tempdir().expect("work tempdir");
        let (addr, tx, task) = start_server(server_dir.path(), None).await;
        let base = format!("http://127.0.0.1:{}", addr.port());

        let work_path = work_dir.path().to_path_buf();
        tokio::task::spawn_blocking(move || {
            let ffi = TailDriveFfiClient::new(base, Some(TOKEN.to_owned())).expect("ffi");

            for (name, size) in [
                ("empty.bin", 0usize),
                ("small.bin", 300 * 1024),
                ("multi.bin", 14 * 1024 * 1024 + 137),
            ] {
                let payload = make_payload(size);
                let expected_sha = sha256_hex(&payload);
                let src = work_path.join(format!("src_{name}"));
                let dst = work_path.join(format!("dst_{name}"));
                std::fs::write(&src, &payload).expect("write src");

                let up_max = Arc::new(AtomicU64::new(0));
                let up_obs = Box::new(TestObserver {
                    max_bytes: up_max.clone(),
                    cancel_after: None,
                });
                let res = ffi
                    .upload_with_progress(
                        format!("e2e/{name}"),
                        src.to_string_lossy().into_owned(),
                        None,
                        Some(up_obs),
                    )
                    .expect("upload");
                assert_eq!(res.item.size_bytes, size as u64);
                assert_eq!(res.item.sha256.as_deref(), Some(expected_sha.as_str()));
                assert_eq!(up_max.load(Ordering::SeqCst), size as u64);

                let dl_max = Arc::new(AtomicU64::new(0));
                let dl_obs = Box::new(TestObserver {
                    max_bytes: dl_max.clone(),
                    cancel_after: None,
                });
                ffi.download_with_progress(
                    format!("e2e/{name}"),
                    dst.to_string_lossy().into_owned(),
                    Some(dl_obs),
                )
                .expect("download");
                assert_eq!(dl_max.load(Ordering::SeqCst), size as u64);
                assert_eq!(std::fs::read(&dst).expect("read dst"), payload);
            }

            // If-Match mismatch on multipart upload of other content cleanly aborts & returns
            // 409 conflict. The stored version stays.
            let conflict_src = work_path.join("src_multi.bin");
            let mut other = std::fs::read(&conflict_src).expect("read src");
            let stored_sha = sha256_hex(&other);
            other[0] ^= 1;
            std::fs::write(&conflict_src, &other).expect("write other content");
            let err = ffi
                .upload_file(
                    "e2e/multi.bin".into(),
                    conflict_src.to_string_lossy().into_owned(),
                    Some("\"stale-etag\"".into()),
                )
                .err()
                .expect("expected conflict error");
            assert!(matches!(
                err,
                taildrive_ffi::FfiError::Http { status: 409, .. }
            ));
            let listing = ffi.list_files("e2e".into(), None, None).expect("list");
            let stored = listing.items.iter().find(|i| i.path == "e2e/multi.bin");
            let stored = stored.expect("stored file");
            assert_eq!(stored.sha256.as_deref(), Some(stored_sha.as_str()));

            // Mid-upload cancellation aborts the multipart session cleanly.
            let cancel_obs = Box::new(TestObserver {
                max_bytes: Arc::new(AtomicU64::new(0)),
                cancel_after: Some(512 * 1024),
            });
            let err = ffi
                .upload_with_progress(
                    "e2e/cancelled.bin".into(),
                    conflict_src.to_string_lossy().into_owned(),
                    None,
                    Some(cancel_obs),
                )
                .err()
                .expect("expected cancellation error");
            assert!(matches!(err, taildrive_ffi::FfiError::Cancelled));
        })
        .await
        .expect("e2e localfs");

        let _ = tx.send(());
        let _ = task.await;
    }

    // 2. Remote/S3-style backend: exercises parallel `buffered(8)` part assembly & GC
    {
        let server_dir = tempfile::tempdir().expect("server tempdir");
        let work_dir = tempfile::tempdir().expect("work tempdir");
        let s3 = LatencyS3Mock::new(server_dir.path(), Duration::from_millis(2)).await;
        let (addr, tx, task) = start_server(server_dir.path(), Some(s3)).await;
        let base = format!("http://127.0.0.1:{}", addr.port());

        let work_path = work_dir.path().to_path_buf();
        tokio::task::spawn_blocking(move || {
            let ffi = TailDriveFfiClient::new(base, Some(TOKEN.to_owned())).expect("ffi");
            let size = 10 * 1024 * 1024 + 55;
            let payload = make_payload(size);
            let src = work_path.join("s3_src.bin");
            let dst = work_path.join("s3_dst.bin");
            std::fs::write(&src, &payload).expect("write src");

            let uploaded = ffi
                .upload_file(
                    "remote/multi.bin".into(),
                    src.to_string_lossy().into_owned(),
                    None,
                )
                .expect("s3 upload");
            assert_eq!(uploaded.item.size_bytes, size as u64);

            ffi.download_file(
                "remote/multi.bin".into(),
                dst.to_string_lossy().into_owned(),
            )
            .expect("s3 download");
            assert_eq!(std::fs::read(&dst).expect("read dst"), payload);
        })
        .await
        .expect("e2e s3");

        let _ = tx.send(());
        let _ = task.await;
    }
}
