//! Uploads that are repeated or saved late, against the real server. The condition that each one
//! carries must keep it from replacing a version it does not know.

use std::{
    net::{Ipv4Addr, SocketAddr},
    ops::Range,
    path::Path,
    sync::{Arc, Mutex},
    thread,
    time::Duration,
};

use async_trait::async_trait;
use taildrive_ffi::{FfiError, FileItem, TailDriveFfiClient, TransferObserver, UploadResult};
use taildrive_server::{
    App,
    config::Config,
    storage::{ByteStream, LocalFsStorage, StorageBackend, StorageError},
};
use tokio::{net::TcpListener, runtime::Runtime, sync::Notify, time::sleep};

const TOKEN: &str = "conditional-uploads-token";
const PATH: &str = "folder/file.bin";
/// Uploads up to 4 MiB take a single request.
const SIZES: [usize; 2] = [300_000, 5_000_000];

/// Saves one file of `size` bytes only when told to.
#[derive(Default)]
struct Held {
    size: Mutex<Option<u64>>,
    saving: Notify,
    go_on: Notify,
    saved: Notify,
}

struct Storage {
    inner: LocalFsStorage,
    held: Arc<Held>,
}

#[async_trait]
impl StorageBackend for Storage {
    fn driver_name(&self) -> &'static str {
        "held"
    }

    async fn publish(&self, key: &str, staged: &Path) -> Result<(), StorageError> {
        let size = std::fs::metadata(staged).expect("staged file").len();
        let held = {
            let mut wanted = self.held.size.lock().expect("size");
            wanted.take_if(|wanted| *wanted == size).is_some()
        };
        if held {
            self.held.saving.notify_one();
            self.held.go_on.notified().await;
        }
        let result = self.inner.publish(key, staged).await;
        if held {
            self.held.saved.notify_one();
        }
        result
    }

    async fn open(&self, key: &str, range: Range<u64>) -> Result<ByteStream, StorageError> {
        self.inner.open(key, range).await
    }

    async fn delete(&self, key: &str) -> Result<(), StorageError> {
        self.inner.delete(key).await
    }

    async fn disk_free_bytes(&self) -> Result<Option<u64>, StorageError> {
        Ok(None)
    }
}

struct Drive {
    runtime: Runtime,
    dir: tempfile::TempDir,
    address: SocketAddr,
    held: Arc<Held>,
}

impl Drive {
    fn start() -> Self {
        let runtime = Runtime::new().expect("runtime");
        let dir = tempfile::tempdir().expect("directory");
        let held = Arc::new(Held::default());
        let mut config = Config::new(dir.path().join("drive"));
        config.api_tokens = vec![TOKEN.to_owned()];
        config.bind = SocketAddr::from((Ipv4Addr::LOCALHOST, 0));
        config.free_floor_bytes = 0;
        let address = runtime.block_on(async {
            let listener = TcpListener::bind(config.bind).await.expect("bind");
            let address = listener.local_addr().expect("address");
            let inner = LocalFsStorage::new(dir.path().join("blobs")).await;
            let storage = Storage {
                inner: inner.expect("storage"),
                held: held.clone(),
            };
            let app = App::with_storage(config, Arc::new(storage)).await;
            let app = app.expect("server");
            tokio::spawn(async move { app.serve(listener, std::future::pending()).await });
            address
        });
        Self {
            runtime,
            dir,
            address,
            held,
        }
    }

    fn device(&self) -> Arc<TailDriveFfiClient> {
        let url = format!("http://{}", self.address);
        TailDriveFfiClient::new(url, Some(TOKEN.to_owned())).expect("client")
    }

    fn file(&self, content: u8, size: usize) -> String {
        let path = self.dir.path().join(format!("{content}-{size}"));
        std::fs::write(&path, vec![content; size]).expect("source");
        path.to_str().expect("UTF-8 path").to_owned()
    }

    /// Uploads `size` bytes of `content` in place of `known`, or as a new file.
    fn upload(&self, content: u8, size: usize, known: &Option<FileItem>) -> Upload {
        let device = self.device();
        device.upload_file(PATH.into(), self.file(content, size), etag(known))
    }

    /// Waits until the server is done with the upload that it held.
    fn wait_for_held(&self) {
        self.runtime.block_on(async {
            self.held.saved.notified().await;
            // The server commits right after this.
            sleep(Duration::from_millis(500)).await;
        });
    }

    fn stored(&self) -> FileItem {
        let list = self.device().list_files("folder".into(), None, None);
        let mut items = list.expect("listing").items;
        assert_eq!(items.len(), 1);
        items.remove(0)
    }
}

type Upload = Result<UploadResult, FfiError>;

fn etag(item: &Option<FileItem>) -> Option<String> {
    item.as_ref().map(|item| item.etag.clone().expect("ETag"))
}

/// Runs `check` for uploads in one request and in parts, that create the file and that replace a
/// version. It gets a new server, the size, and the version that the uploads know.
fn for_every_upload(check: impl Fn(&Drive, usize, Option<FileItem>) + Sync) {
    thread::scope(|scope| {
        for size in SIZES {
            for replaces in [false, true] {
                let check = &check;
                scope.spawn(move || {
                    let drive = Drive::start();
                    let known = replaces.then(|| {
                        let first = drive.upload(b'0', 10, &None);
                        first.expect("first version").item
                    });
                    check(&drive, size, known);
                });
            }
        }
    });
}

fn assert_conflict(upload: Upload) {
    let error = upload.err();
    assert!(
        matches!(&error, Some(FfiError::Http { status: 409, code, .. }) if code == "ERR_CONFLICT"),
        "{error:?}"
    );
}

#[test]
fn repeating_an_upload_that_was_saved_succeeds() {
    for_every_upload(|drive, size, known| {
        let saved = drive.upload(b'1', size, &known).expect("upload").item;
        // As if the reply to the first attempt had been lost.
        let repeated = drive.upload(b'1', size, &known).expect("same content").item;
        assert_eq!(repeated.version, saved.version);
        assert_eq!(repeated.etag, saved.etag);
        assert_eq!(drive.stored().version, saved.version);
        // No upload session may be left in the way of the next version.
        let next = drive.upload(b'2', size + 1, &Some(repeated));
        assert_eq!(next.expect("next version").item, drive.stored());
    });
}

#[test]
fn repeating_an_upload_does_not_hide_a_change_made_since() {
    for_every_upload(|drive, size, known| {
        let saved = drive.upload(b'1', size, &known).expect("upload").item;
        let other = drive.upload(b'2', size, &Some(saved)).expect("other").item;
        assert_conflict(drive.upload(b'1', size, &known));
        assert_eq!(drive.stored(), other);
    });
}

#[test]
fn an_upload_that_lost_a_race_is_a_conflict() {
    for_every_upload(|drive, size, known| {
        let other = drive.upload(b'2', size, &known).expect("other").item;
        assert_conflict(drive.upload(b'1', size, &known));
        assert_eq!(drive.stored(), other);
    });
}

struct CancelWhen(Arc<Mutex<bool>>);

impl TransferObserver for CancelWhen {
    fn progress(&self, _bytes: u64, _total: u64) -> bool {
        !*self.0.lock().expect("flag")
    }
}

/// Cancels an upload while the server saves it, which goes on after `release`, if given.
fn cancel_while_saving(
    drive: &Drive,
    size: usize,
    known: &Option<FileItem>,
    release: Option<Duration>,
) -> Upload {
    *drive.held.size.lock().expect("size") = Some(size as u64);
    let cancelled = Arc::new(Mutex::new(false));
    let (device, source) = (drive.device(), drive.file(b'1', size));
    thread::scope(|scope| {
        let observer = Box::new(CancelWhen(cancelled.clone()));
        let upload = scope.spawn(|| {
            device.upload_with_progress(PATH.into(), source, etag(known), Some(observer))
        });
        drive.runtime.block_on(drive.held.saving.notified());
        *cancelled.lock().expect("flag") = true;
        if let Some(delay) = release {
            thread::sleep(delay);
            drive.held.go_on.notify_one();
        }
        upload.join().expect("upload thread")
    })
}

fn assert_cancelled(upload: Upload) {
    let error = upload.err();
    assert!(matches!(error, Some(FfiError::Cancelled)), "{error:?}");
}

#[test]
fn a_cancelled_upload_that_is_saved_late_does_not_replace_a_newer_one() {
    for_every_upload(|drive, size, known| {
        assert_cancelled(cancel_while_saving(drive, size, &known, None));

        // Another app or device, because this one waits for its own upload session to end.
        let newer = drive.upload(b'2', 200_000, &known).expect("newer").item;
        drive.held.go_on.notify_one();
        drive.wait_for_held();
        assert_eq!(drive.stored(), newer);
    });
}

/// The remote file has the content of this upload before and after. Whatever the server does with
/// the upload, a version that is reported must be the one that is there in the end.
#[test]
fn cancelling_a_repeated_upload_does_not_report_a_version_that_it_replaces() {
    for_every_upload(|drive, size, known| {
        drive.upload(b'1', size, &known).expect("upload");
        for release in [Some(Duration::from_millis(1200)), None] {
            let upload = cancel_while_saving(drive, size, &Some(drive.stored()), release);
            if release.is_none() {
                drive.held.go_on.notify_one();
            }
            drive.wait_for_held();
            match upload {
                Ok(result) => assert_eq!(result.item, drive.stored()),
                Err(error) => {
                    assert!(matches!(error, FfiError::Cancelled), "{error:?}");
                    assert!(release.is_none(), "the server has saved it in time");
                }
            }
        }
    });
}
