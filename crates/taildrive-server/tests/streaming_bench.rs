//! Quantitative end-to-end streaming benchmark comparing LocalFs and simulated S3 latency backends.
//! Run with:
//!   cargo test --release -p taildrive-server --test streaming_bench -- --ignored --nocapture

use std::{
    net::{Ipv4Addr, SocketAddr},
    ops::Range,
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};

use async_trait::async_trait;
use bytes::Bytes;
use futures_util::{StreamExt, future::join_all};
use reqwest::Client;
use taildrive_core::{
    client::{TailDriveClient, UploadBody},
    hash::sha256_hex,
};
use taildrive_server::{
    App,
    config::Config,
    storage::{ByteStream, LocalFsStorage, StorageBackend, StorageError},
};
use tokio::{net::TcpListener, sync::oneshot, time::sleep};

const TOKEN: &str = "bench-token";

struct LatencyS3Mock {
    inner: LocalFsStorage,
    open_latency: Duration,
    chunk_delay: Duration,
    open_calls: AtomicUsize,
}

impl LatencyS3Mock {
    async fn new(root: &Path, open_latency: Duration, chunk_delay: Duration) -> Arc<Self> {
        Arc::new(Self {
            inner: LocalFsStorage::new(root).await.expect("local storage"),
            open_latency,
            chunk_delay,
            open_calls: AtomicUsize::new(0),
        })
    }
}

#[async_trait]
impl StorageBackend for LatencyS3Mock {
    fn driver_name(&self) -> &'static str {
        "s3-sim"
    }

    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        self.inner.publish(key, staged).await
    }

    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        self.open_calls.fetch_add(1, Ordering::Relaxed);
        sleep(self.open_latency).await;
        let stream = self.inner.open(key, range).await?;
        let delay = self.chunk_delay;
        if delay.is_zero() {
            return Ok(stream);
        }
        Ok(Box::pin(stream.then(move |item| async move {
            sleep(delay).await;
            item
        })))
    }

    async fn delete(&self, key: &str) -> Result<(), StorageError> {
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
    cfg.quota_bytes = 512 * 1024 * 1024;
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

fn make_payload(size: usize) -> Bytes {
    let mut buf = vec![0u8; size];
    for (idx, chunk) in buf.as_chunks_mut::<8>().0.iter_mut().enumerate() {
        *chunk = (idx as u64).to_le_bytes();
    }
    Bytes::from(buf)
}

async fn fetch_range(http: &Client, url: &str, range: Option<&str>) -> (Duration, Duration, usize) {
    let t0 = Instant::now();
    let mut req = http.get(url).bearer_auth(TOKEN);
    if let Some(r) = range {
        req = req.header("range", r);
    }
    let resp = req.send().await.expect("send");
    assert!(resp.status().is_success(), "status={}", resp.status());
    let mut stream = resp.bytes_stream();
    let mut total = 0usize;
    let mut ttfb = None;
    while let Some(chunk) = stream.next().await {
        let bytes = chunk.expect("chunk");
        if ttfb.is_none() && !bytes.is_empty() {
            ttfb = Some(t0.elapsed());
        }
        total += bytes.len();
    }
    (ttfb.unwrap_or_else(|| t0.elapsed()), t0.elapsed(), total)
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
#[ignore]
async fn bench_streaming_local_and_s3_sim() {
    let http = Client::builder()
        .no_proxy()
        .tcp_nodelay(true)
        .pool_max_idle_per_host(32)
        .build()
        .expect("http");

    // ------------------------------------------------------------------
    // 1. LocalFs 64 MiB video streaming benchmark
    // ------------------------------------------------------------------
    {
        let dir = tempfile::tempdir().expect("tempdir");
        let (addr, tx, task) = start_server(dir.path(), None).await;
        let base = format!("http://127.0.0.1:{}", addr.port());
        let client = TailDriveClient::new(&base, Some(TOKEN.to_owned())).expect("client");

        let size = 64 * 1024 * 1024usize;
        let data = make_payload(size);
        let sha = sha256_hex(&data);
        client
            .put_file(
                "videos/sample.mp4",
                UploadBody::from_bytes(data),
                Some("video/mp4"),
                None,
            )
            .await
            .expect("upload");

        let url = format!("{base}/v1/files/content?path=videos/sample.mp4&v={sha}");

        // HEAD x20
        let t_head = Instant::now();
        for _ in 0..20 {
            let r = http
                .head(&url)
                .bearer_auth(TOKEN)
                .send()
                .await
                .expect("head");
            assert!(r.status().is_success());
        }
        let head_avg_us = t_head.elapsed().as_micros() as f64 / 20.0;

        // Cold MP4 startup sequence: bytes=0-1 -> bytes=0-65535 -> tail moov (128 KiB) -> first 2 MiB mdat
        let (t1_ttfb, t1_tot, n1) = fetch_range(&http, &url, Some("bytes=0-1")).await;
        assert_eq!(n1, 2);
        // Simulate 15 ms client RTT parsing ftyp before requesting header + moov
        sleep(Duration::from_millis(15)).await;
        let (t2_ttfb, t2_tot, n2) = fetch_range(&http, &url, Some("bytes=0-65535")).await;
        assert_eq!(n2, 65536);
        let tail_range = format!("bytes={}-{}", size - 131_072, size - 1);
        let (t3_ttfb, t3_tot, n3) = fetch_range(&http, &url, Some(&tail_range)).await;
        assert_eq!(n3, 131_072);
        let (t4_ttfb, t4_tot, n4) = fetch_range(&http, &url, Some("bytes=65536-2162687")).await;
        assert_eq!(n4, 2 * 1024 * 1024);

        // Full 64 MiB sequential stream (average of 3 runs)
        let mut seq_mbps = Vec::new();
        let mut seq_ttfb_us = Vec::new();
        for _ in 0..3 {
            let (ttfb, dur, n) = fetch_range(&http, &url, None).await;
            assert_eq!(n, size);
            seq_ttfb_us.push(ttfb.as_micros() as f64);
            seq_mbps.push((size as f64 / (1024.0 * 1024.0)) / dur.as_secs_f64());
        }

        // 8 concurrent 16 MiB range streams
        let t_conc = Instant::now();
        let futs = (0..8).map(|i| {
            let http = http.clone();
            let url = url.clone();
            async move {
                let start = i * 8 * 1024 * 1024;
                let end = (start + 16 * 1024 * 1024 - 1).min(size - 1);
                let hdr = format!("bytes={start}-{end}");
                fetch_range(&http, &url, Some(&hdr)).await
            }
        });
        let results = join_all(futs).await;
        let conc_dur = t_conc.elapsed();
        let conc_bytes: usize = results.iter().map(|(_, _, n)| *n).sum();
        let conc_mbps = (conc_bytes as f64 / (1024.0 * 1024.0)) / conc_dur.as_secs_f64();
        let max_ttfb_ms = results
            .iter()
            .map(|(ttfb, _, _)| ttfb.as_secs_f64() * 1000.0)
            .fold(0.0_f64, f64::max);

        println!("\n=== LOCAL-FS (64 MiB MP4) ===");
        println!("HEAD avg latency:        {head_avg_us:.1} us");
        println!(
            "Cold MP4 probe 0-1:      ttfb={:.2} ms  tot={:.2} ms",
            t1_ttfb.as_secs_f64() * 1000.0,
            t1_tot.as_secs_f64() * 1000.0
        );
        println!(
            "MP4 header 0-64K:        ttfb={:.2} ms  tot={:.2} ms",
            t2_ttfb.as_secs_f64() * 1000.0,
            t2_tot.as_secs_f64() * 1000.0
        );
        println!(
            "MP4 moov tail 128K:      ttfb={:.2} ms  tot={:.2} ms",
            t3_ttfb.as_secs_f64() * 1000.0,
            t3_tot.as_secs_f64() * 1000.0
        );
        println!(
            "MP4 first 2 MiB mdat:    ttfb={:.2} ms  tot={:.2} ms",
            t4_ttfb.as_secs_f64() * 1000.0,
            t4_tot.as_secs_f64() * 1000.0
        );
        println!(
            "64 MiB seq stream:       {:.1} MB/s (runs: {:?}, ttfb_us: {:?})",
            seq_mbps.iter().sum::<f64>() / seq_mbps.len() as f64,
            seq_mbps
                .iter()
                .map(|v| format!("{v:.1}"))
                .collect::<Vec<_>>(),
            seq_ttfb_us
                .iter()
                .map(|v| format!("{v:.0}"))
                .collect::<Vec<_>>(),
        );
        println!("8x parallel streams:     {conc_mbps:.1} MB/s agg, max_ttfb={max_ttfb_ms:.2} ms");

        let _ = tx.send(());
        let _ = task.await;
    }

    // ------------------------------------------------------------------
    // 2. Simulated S3 / Garage (6 ms open latency per S3 GET)
    // ------------------------------------------------------------------
    {
        let dir = tempfile::tempdir().expect("tempdir");
        let s3 = LatencyS3Mock::new(dir.path(), Duration::from_millis(6), Duration::ZERO).await;
        let (addr, tx, task) = start_server(dir.path(), Some(s3.clone())).await;
        let base = format!("http://127.0.0.1:{}", addr.port());
        let client = TailDriveClient::new(&base, Some(TOKEN.to_owned())).expect("client");

        let size = 16 * 1024 * 1024usize;
        let data = make_payload(size);
        let sha = sha256_hex(&data);
        client
            .put_file(
                "videos/garage_movie.mp4",
                UploadBody::from_bytes(data),
                Some("video/mp4"),
                None,
            )
            .await
            .expect("upload");
        s3.open_calls.store(0, Ordering::Relaxed);

        let url = format!("{base}/v1/files/content?path=videos/garage_movie.mp4&v={sha}");

        // HEAD
        let t_head = Instant::now();
        let r = http
            .head(&url)
            .bearer_auth(TOKEN)
            .send()
            .await
            .expect("head");
        assert!(r.status().is_success());
        let head_ms = t_head.elapsed().as_secs_f64() * 1000.0;
        let head_opens = s3.open_calls.load(Ordering::Relaxed);

        // Cold MP4 player startup sequence with 15 ms client RTT gap
        let (t1_ttfb, t1_tot, _) = fetch_range(&http, &url, Some("bytes=0-1")).await;
        sleep(Duration::from_millis(15)).await;
        let (t2_ttfb, t2_tot, _) = fetch_range(&http, &url, Some("bytes=0-65535")).await;
        let tail_range = format!("bytes={}-{}", size - 131_072, size - 1);
        let (t3_ttfb, t3_tot, _) = fetch_range(&http, &url, Some(&tail_range)).await;
        let (t4_ttfb, t4_tot, _) = fetch_range(&http, &url, Some("bytes=65536-2162687")).await;
        let startup_backend_opens = s3.open_calls.load(Ordering::Relaxed);

        // 8 concurrent range requests at distinct offsets (tests global mutex vs RwLock!)
        let t_conc = Instant::now();
        let futs = (0..8).map(|i| {
            let http = http.clone();
            let url = url.clone();
            async move {
                let start = (i + 2) * 1024 * 1024;
                let end = start + 262_143;
                let hdr = format!("bytes={start}-{end}");
                fetch_range(&http, &url, Some(&hdr)).await
            }
        });
        let conc_results = join_all(futs).await;
        let conc_wall_ms = t_conc.elapsed().as_secs_f64() * 1000.0;
        let conc_max_ttfb_ms = conc_results
            .iter()
            .map(|(ttfb, _, _)| ttfb.as_secs_f64() * 1000.0)
            .fold(0.0_f64, f64::max);

        // Repeat scrub to same 8 offsets
        let t_scrub = Instant::now();
        let futs2 = (0..8).map(|i| {
            let http = http.clone();
            let url = url.clone();
            async move {
                let start = (i + 2) * 1024 * 1024;
                let end = start + 262_143;
                let hdr = format!("bytes={start}-{end}");
                fetch_range(&http, &url, Some(&hdr)).await
            }
        });
        let _ = join_all(futs2).await;
        let scrub_wall_ms = t_scrub.elapsed().as_secs_f64() * 1000.0;

        println!("\n=== SIMULATED S3 / GARAGE (6 ms open latency, 16 MiB MP4) ===");
        println!("HEAD latency:            {head_ms:.2} ms (backend opens: {head_opens})");
        println!(
            "Cold MP4 probe 0-1:      ttfb={:.2} ms  tot={:.2} ms",
            t1_ttfb.as_secs_f64() * 1000.0,
            t1_tot.as_secs_f64() * 1000.0
        );
        println!(
            "MP4 header 0-64K:        ttfb={:.2} ms  tot={:.2} ms",
            t2_ttfb.as_secs_f64() * 1000.0,
            t2_tot.as_secs_f64() * 1000.0
        );
        println!(
            "MP4 moov tail 128K:      ttfb={:.2} ms  tot={:.2} ms",
            t3_ttfb.as_secs_f64() * 1000.0,
            t3_tot.as_secs_f64() * 1000.0
        );
        println!(
            "MP4 first 2 MiB mdat:    ttfb={:.2} ms  tot={:.2} ms (total opens so far: {startup_backend_opens})",
            t4_ttfb.as_secs_f64() * 1000.0,
            t4_tot.as_secs_f64() * 1000.0
        );
        println!(
            "8x concurrent seeks:     wall={conc_wall_ms:.2} ms  max_ttfb={conc_max_ttfb_ms:.2} ms"
        );
        println!("8x repeat scrub seeks:   wall={scrub_wall_ms:.2} ms");

        let _ = tx.send(());
        let _ = task.await;
    }
}
